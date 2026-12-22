package com.github.jing332.tts

import android.content.Context
import com.github.jing332.common.audio.AudioDecoder
import com.github.jing332.common.audio.AudioPlayer
import com.github.jing332.database.entities.systts.AudioParams
import com.github.jing332.database.entities.systts.SystemTtsV2
import com.github.jing332.database.entities.systts.source.TextToSpeechSource
import com.github.jing332.tts.loudness.SpeakerLoudnessManager
import com.github.jing332.tts.speed.SpeakerOutputVolumeManager
import com.github.jing332.tts.speed.SpeakerSpeedManager
import com.github.jing332.tts.speed.SpeedText
import com.github.jing332.tts.speech.EngineState
import com.github.jing332.tts.speech.plugin.engine.bridgeStreamFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import com.github.jing332.tts.util.ActiveTimeoutException
import com.github.jing332.tts.util.withActiveTimeout
import com.github.jing332.tts.util.withActiveTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** 试听会话状态：合成中(…) / 已出声播放中(■) / 空闲(▶)；与角色管理v9/v10按钮时机对齐 */
enum class PreviewState { IDLE, SYNTHESIZING, PLAYING }

/**
 * Silent preview session for plugin-owned UI (for example role management).
 *
 * It deliberately does not use MixSynthesizer: previews must not trigger BGM, speech-rule
 * processing, service logs, or normal reading queues. It does share the exact final resolver,
 * provider routing, decoding, loudness gain, and local parameter application.
 */
object TaggedTtsPreviewPlayer {
    private const val PREVIEW_TIMEOUT_MS = 30_000L

    /**
     * 新试听等旧试听收尾的上限（12-11 复核：不能无界等）。
     *
     * `previous.join()` 只在旧协程"能被打断"的前提下才会很快返回。而它内部有
     * **不可取消的阻塞调用**：合成后的 `stream.readBytes()`（插件桥接流没有超时，
     * 插件不写也不关时它会一直阻塞），cancel 打断不了它 ⇒ 旧 job 可能永不结束。
     * 无界 join 的后果是新试听"点了没反应"，唯一出口是先 stop() 再点。
     * 所以最多等这么久就放行：顺序在常态下仍然成立，最坏退回旧行为（并发一次，
     * 让插件单飞锁报一次「请等待当前请求完成」，外层重试自愈）。
     */
    private const val PREVIEW_JOIN_TIMEOUT_MS = 3_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private var job: Job? = null
    // 播放器复用（10-05 性能修，用户：连续试听卡顿/等很久）：原实现每次 play() 都
    // 「新建 AudioPlayer + release 旧实例」——ExoPlayer 的创建与拆毁都是主线程上的重活
    // （且 release 对从未用过的 Exo 实例会先惰性创建再销毁，纯白烧），连续试听=反复拆建。
    // 现在整个 object 复用一个实例：新会话只 stop() 静音旧会话；release 仅发生在显式 stop() 时。
    private var player: AudioPlayer? = null

    // 会话计数守卫：被新试听顶替时旧 job 的 finally 不得清掉新会话的 state
    private var focusSession = 0

    // 本次会话是否已真正出声(合成完毕进入播放)；JS 用它把按钮从…切到■,对齐v9时机
    @Volatile
    private var audible: Boolean = false

    // Compose 侧可观察状态：日志面板等 UI 直接收集渲染 ▶/…/■，与 JS 轮询 isPlaying/isAudible 同源
    private val _state = MutableStateFlow(PreviewState.IDLE)
    val state: StateFlow<PreviewState> = _state

    private fun toast(context: Context, msg: String) {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            android.widget.Toast.makeText(
                context.applicationContext, msg, android.widget.Toast.LENGTH_SHORT
            ).show()
        }
    }

    /**
     * [pluginParamsOverride]/[globalParamsOverride]（09-10）：预览调参弹窗的三层草稿覆盖——
     * 插件/全局层草稿未落库，传入则替代 DB 值/全局提供者参与本次试听的三层乘积，
     * 使「调滑杆→▶听→再调」不用先点应用即得完整终值效果；不传行为与旧版完全一致。
     */
    fun play(
        context: Context,
        entity: SystemTtsV2,
        text: String,
        pluginParamsOverride: AudioParams? = null,
        globalParamsOverride: AudioParams? = null,
    ) {
        synchronized(lock) {
            val previous = job
            previous?.cancel()
            player?.stop()
            audible = false
            _state.value = PreviewState.SYNTHESIZING
            // 复用播放器（10-05 性能修）：没有才建，新会话不拆旧实例（见 player 字段注释）
            val audioPlayer = player ?: AudioPlayer(context.applicationContext).also { player = it }
            focusSession++
            val session = focusSession
            job = scope.launch {
                // ===== 12-11（用户实报「连续试听两次，提示让上个声音先合成完」）=====
                // `job?.cancel()` 只置取消标志，旧协程要跑到挂起点才真正抛异常；而串行插件
                // （猫箱/豆包/千问/剪映）是**单飞锁**，新请求一旦比旧协程的清理先到，就撞
                // `请等待当前请求完成` —— 用户侧就是「点了没反应，还弹个莫名其妙的错」。
                // 连点两次试听、换音色快速试听都会踩到。
                // join 让「取消 → 旧协程在挂起点被打断并跑完 finally → 再发新请求」成为
                // 严格顺序。正常情况旧笔早就结束，join 立即返回，不增加等待。
                //
                // ⚠️ 12-11 复核订正：join 只保证**顺序**，并不能替插件复位顶层忙标志——
                // 曾试过「宿主关掉上一笔没人读的流逼插件自己复位」，复核实锤不成立：
                // 桥接流的 close 只在宿主侧置标志，插件往已关流写会被**静默丢弃**，
                // 它根本不感知 ⇒ 既不达目的，还会误伤试听与朗读共用的那个 provider 实例
                //（串行插件 key 只含 pluginId，两路共用同一实例）。该改法已回退。
                // 残留：连点三次的极窄窗口仍可能与更早那笔撞单飞锁，靠外层重试链自愈；
                // 真解（关闭时让 JS 侧收到错误 / 引擎内等忙标志放开）记在挂起清单。
                withActiveTimeoutOrNull(PREVIEW_JOIN_TIMEOUT_MS) {
                    previous?.join()
                }
                var previewSource: TextToSpeechSource? = null
                try {
                    val resolved = resolveTtsPlayback(
                        entity,
                        pluginParamsOverride = pluginParamsOverride,
                    )
                    if (resolved == null) {
                        toast(context, "试听失败：配置项解析失败")
                        return@launch
                    }
                    previewSource = resolved.configuration.source
                    val provider = CachedEngineManager.getEngineForPreview(context.applicationContext, resolved.configuration.source)
                    if (provider == null) {
                        toast(context, "试听失败：目标插件未启用或不存在")
                        return@launch
                    }
                    if (provider.state != EngineState.Initialized) provider.onInit()

                    // Local direct-play engines already apply their final parameters themselves.
                    if (provider.isSyncPlay(resolved.configuration.source)) {
                        audible = true
                        _state.value = PreviewState.PLAYING
                        provider.syncPlay(
                            resolved.providerParams(text, PREVIEW_TIMEOUT_MS),
                            resolved.configuration.source,
                        )
                        return@launch
                    }

                    val stream = withActiveTimeout(PREVIEW_TIMEOUT_MS) {
                        provider.getStream(
                            resolved.providerParams(text, PREVIEW_TIMEOUT_MS),
                            resolved.configuration.source,
                        )
                    }
                    val bridgeFormat = stream.bridgeStreamFormat()
                    val bytes = stream.readBytes()
                    if (bytes.isEmpty()) {
                        toast(context, "试听失败：合成返回空音频")
                        return@launch
                    }
                    // 非空音频已经拿到：通知清理器该音源可用（清失败计数 + 作为同插件见证）。
                    runCatching {
                        PreviewAudioEvents.onSuccess?.invoke(entity, resolved.configuration.source)
                    }

                    val declaredPcm = bridgeFormat?.encoding?.startsWith("pcm", ignoreCase = true) == true
                    val local = resolved.localPlaybackParams
                    // 与 DefaultResultProcessor 的三层补偿严格同源（12-06 用户令「同源吧」）。
                    // 这里原先只施加响度增益，漏了语速统一与总音量——后果是「试听听到的」与
                    // 「角色卡实际朗读听到的」不一致：试听放的是发音人原始语速（差可达数倍），
                    // 「全局音频参数」里的整体音量也听不到。角色卡试听走的正是本类。
                    //
                    // ⚠️ 12-06 二次修（关键）：原先「响度增益 × 总音量」被塞进 ExoPlayer 的
                    // volume——可它取值范围被硬约束在 0.0~1.0，只能衰减不能放大，真朗读里
                    // +3 倍、+2 倍的放大在试听里全被夹回 1.0 听不到（「调三倍不够」）。现改为
                    // 交给 PCM 域处理器（setPcmGain → 与朗读链同一套 Loudness/OutputVolume 处理器），
                    // 放大做在采样本身上，与真朗读真正同源。ExoPlayer volume 仍传 local.volume（恒 1.0）。
                    val loudnessGain = SpeakerLoudnessManager.infoFor(resolved.configuration).gain
                    // 12-10：全局层草稿覆盖——三层里只有全局层没有自己的 override 通道，
                    // 拖「全局」滑杆后点 ▶ 之前听到的还是应用前的值（用户实报）。这里把草稿的
                    // 语速/音量/音高分别喂给三个 provider 的 override 参数。
                    val g = globalParamsOverride
                    val speedInfo = SpeakerSpeedManager.speedFor(resolved.configuration, g?.speed)
                    // 12-09：三层手调乘在拉平之后，且与朗读/弹窗试听同一份装配公式。
                    // 同时修一处旧 bug：下面 play() 传的是 local.speed（未乘拉平），
                    // 白算了个 localSpeed 却没用上，导致角色卡试听放的是原始语速。
                    val composedSpeed = SpeakerRateComposer.speed(resolved.configuration, speedInfo.speed)
                    val composedVolume = SpeakerRateComposer.volume(
                        resolved.configuration, SpeakerOutputVolumeManager.currentVolume(g?.volume)
                    )
                    val composedPitch = SpeakerRateComposer.pitch(resolved.configuration, g?.pitch)
                    audioPlayer.setPcmGain(loudnessGain, composedVolume)

                    // 11-10 用户令：混响整体下线（试听链不再解码重混，直接播原始音频）
                    // 12-22 试听标定：与 AuditionDialog 同一思路，播完量一次原始语速。
                    audioPlayer.resetSpeedSampling()
                    if (resolved.configuration.shouldDecode() && !declaredPcm) {
                        audible = true
                        _state.value = PreviewState.PLAYING
                        audioPlayer.play(bytes, composedSpeed, 1f, composedPitch)
                    } else {
                        val sampleRate = if (declaredPcm) {
                            bridgeFormat!!.sampleRate
                        } else {
                            AudioDecoder.getSampleRateAndMime(bytes).first
                                .takeIf { it > 0 }
                                ?: resolved.configuration.audioFormat.sampleRate
                        }
                        audible = true
                        _state.value = PreviewState.PLAYING
                        audioPlayer.play(bytes, sampleRate, composedSpeed, 1f, composedPitch)
                    }
                    // 播完入库（play 挂起，返回即播完）；直通路径量到 0 时跳过。
                    val seenSeconds = audioPlayer.sampledActiveSeconds()
                    if (seenSeconds > 0f) {
                        val chars = SpeedText.countEffectiveChars(text)
                        if (chars > 0) {
                            SpeakerSpeedManager.recordMeasured(resolved.configuration, chars, seenSeconds)
                        }
                    }
                } catch (e: ActiveTimeoutException) {
                    // 合成真超时（10-05 修：它属于 CancellationException 子类，原先被
                    // 下面的通用取消分支静默吞掉——用户等 30 秒后毫无反馈，像死了一样）。
                    // 仅当本会话仍是当前会话时才报，被新试听顶替时不打扰
                    if (synchronized(lock) { focusSession == session }) {
                        toast(context, "试听失败：合成超时（30 秒）")
                    }
                } catch (_: CancellationException) {
                    // Replacing/stopping a preview is normal.
                } catch (e: Exception) {
                    // 被新试听顶替的旧会话被中断时会抛各种 IO/写失败异常（AudioTrack.write 阻塞
                    // 不响应取消）——此时由新会话接管，保持安静。10-05 播放器改复用后，身份检查
                    // （player === audioPlayer 恒真）失效，改用会话号：只有仍是当前会话才报错，
                    // 真实合成错误才不会被吞。
                    val stillCurrent = synchronized(lock) { focusSession == session }
                    if (stillCurrent) {
                        // 只有当前会话的真实失败才上报；被新试听顶替的旧会话失败不计数。
                        val source = previewSource
                        if (source != null) {
                            runCatching {
                                PreviewAudioEvents.onFailure?.invoke(
                                    entity, source, e, "preview-${entity.id}-$session"
                                )
                            }
                        }
                        toast(context, "试听失败：${e.message ?: e.javaClass.simpleName}")
                    }
                } finally {
                    // 被新试听顶替时 session 不匹配，由新会话接管，不得清掉新会话的 state
                    if (focusSession == session) {
                        _state.value = PreviewState.IDLE
                    }
                }
            }
        }
    }


    /**
     * 点击即置「合成中」（10-05 照 v10 口径：按钮点下立即变「…」，不等 play() 内部置位）。
     * v10 明写 `btn.setText("…")` 在点击处理里；本项目原靠 play() 异步置 SYNTHESIZING，
     * 而调用侧要先 withIO 查库才调 play —— 那段空窗 state 仍是旧 IDLE，刚点的行先闪 ▶
     * 再变 …（「试听状态不准」根因）。点击处先调本方法，UI 立刻反映；play() 会再置一次（幂等）。
     * 若最终没走到 play（无匹配配置项），调用方须 stop() 复位，别把 state 留在 SYNTHESIZING。
     */
    fun markSynthesizing() {
        synchronized(lock) { _state.value = PreviewState.SYNTHESIZING }
    }

    fun stop() {
        synchronized(lock) {
            job?.cancel()
            job = null
            audible = false
            _state.value = PreviewState.IDLE
            // 只停不拆（10-05 性能修）：播放器实例常驻复用，避免 stop→play 快速切换时
            // 反复走 ExoPlayer/AudioTrack 的创建销毁；实例持 applicationContext，无常驻泄漏
            player?.stop()
            focusSession++
        }
    }

    /** 播放会话是否仍存活(合成中或播放中)；供 JS 侧轮询以在播完后复位按钮。 */
    fun isPlaying(): Boolean = synchronized(lock) { job?.isActive == true }

    /** 本次会话是否已真正出声(合成完毕进入播放)；供 JS 把按钮从…切到■,对齐v9时机。 */
    fun isAudible(): Boolean = synchronized(lock) { audible }

    /**
     * 阻塞等待到真正出声(供JS后台线程同步调用,v9式单线程模型)。
     * 会话在出声前死亡(合成失败/被停止)→返回false;超时→返回当前状态。
     */
    fun awaitAudible(timeoutMs: Long): Boolean {
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < timeoutMs) {
            if (!isPlaying()) return isAudible()
            if (isAudible()) return true
            Thread.sleep(100)
        }
        return isAudible()
    }

    /** 阻塞等待会话结束(播完/失败/被停止)；超时返回false。 */
    fun awaitDone(timeoutMs: Long): Boolean {
        val start = System.currentTimeMillis()
        while (isPlaying()) {
            if (System.currentTimeMillis() - start >= timeoutMs) return false
            Thread.sleep(100)
        }
        return true
    }
}
