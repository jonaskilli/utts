package com.github.jing332.tts.speech.plugin

import android.content.Context
import com.github.jing332.database.entities.plugin.Plugin
import com.github.jing332.database.entities.systts.source.PluginTtsSource
import com.github.jing332.tts.CachedEngineManager
import com.github.jing332.tts.speech.EngineState
import com.github.jing332.tts.speech.TextToSpeechProvider
import com.github.jing332.tts.speech.plugin.engine.TtsPluginEngineV2
import com.github.jing332.tts.synthesizer.SystemParams
import com.github.jing332.tts.util.ActiveClock
import com.github.jing332.tts.util.isActiveTimeout
import kotlinx.coroutines.CancellationException
import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.InputStream

open class PluginTtsProvider(
    val context: Context,
    val plugin: Plugin,
    /**
     * 引擎实例池槽位（2026-11-15，任务书-UTTS引擎实例池）。
     * 0 = 不分池（默认，与旧行为一致）；>0 = 该 provider 独占一个 Rhino 引擎实例。
     * 由 CachedEngineManager 在可池化插件上按轮转分配。
     */
    val engineSlot: Int = 0,
) : TextToSpeechProvider<PluginTtsSource>() {

    private val logger = KotlinLogging.logger("PluginTtsProvider")

    private var mEngine: TtsPluginEngineV2? = null

    var engine: TtsPluginEngineV2?
        get() = mEngine
        set(value) {
            mEngine = value
        }

    override var state: EngineState = EngineState.Uninitialized()

    /**
     * 取一个**能用**的引擎实例；手里这个已经死了就当场作废重建。
     *
     * 11-23（真机 02:37:22 / 18:26:17 两场实锤，两个不同插件/插件版本都中）：
     * 有一类失败是「请求发出 5~8ms 就抛 Object `PluginJS` not found，没有任何网络往返」。
     * 这不是网络也不是插件逻辑，而是 provider 手里握着一个**已被销毁**的 Rhino 实例
     *（destroy() 只把 scope 置空，对象还在），而 `state` 早在 onInit 时被置成
     * Initialized ⇒ 后面的请求不会再走 onInit，于是每笔都在同一个死实例上秒炸，
     * 只能靠整笔失败 + 重试链重建引擎来脱身（用户侧就是一句「朗读引擎失效」）。
     *
     * 修法：**用之前先验活**（scope 在、PluginJS 在），不活就地从管理器重建。
     * 代价只在真正坏掉时付一次重建（1~4s），换来的是不再冒出假的失败行。
     */
    private fun ensureUsableEngine(): TtsPluginEngineV2? {
        val current = mEngine
        if (current != null && current.isUsable()) return current
        if (current != null) {
            // ===== 12-02 03:3x（用户令）：WARN → DEBUG =====
            //
            // 这是**自愈保护**，不是故障：发现引擎不可用就地重建，实测 12ms 内
            // 重建完并正常发请求（12-01 23:11:47 场，整场 5 小时仅 1 次）。
            // 挂在 WARN 会让每次正常惰性初始化都在日志里留一条黄线，误导成
            // 「引擎出问题了」——用户明确要求降级。
            // 真故障仍能看见：重建后若请求失败，会走既有的失败/重试链打 ERROR。
            logger.debug {
                "engine unusable at use time, rebuilding: ${plugin.pluginId} slot=$engineSlot"
            }
        }
        state = EngineState.Uninitialized()
        mEngine = TtsPluginEngineManager.get(context, plugin, engineSlot)
        state = EngineState.Initialized
        return mEngine
    }

    override suspend fun getStream(params: SystemParams, source: PluginTtsSource): InputStream {
        val route = parameterRoute(
            pluginId = plugin.pluginId,
            legacySpeed = plugin.pluginHandlesSpeed,
            legacyVolume = plugin.pluginHandlesVolume,
            legacyPitch = plugin.pluginHandlesPitch,
        )
        // audioParams 是唯一用户调节层；仅把插件声明负责的维度发给插件，
        // 本机负责的维度发送中性值，避免插件与本机重复处理。
        val speed = if (route.pluginSpeed) params.speed else 1f
        val volume = if (route.pluginVolume) params.volume else 1f
        val pitch = if (route.pluginPitch) params.pitch else 1f

        // source.data mapping to ttsrv.tts.data for javascript：
        // 2026-11-15（引擎实例池）改为随 getAudio 传入、在引擎锁内赋值。
        // 原来在这里（锁外）赋值，池化后同一实例被不同音色复用时会被后一路覆盖 → 串音。
        // ===== 12-11 观测（用户授权「想加观测日志可以加」）=====
        // 插件取音频到底花了多久、闸是多少、文本多长——这三项以前只能靠 debug.log
        // 里「start request」与「fetch begin」两行**跨线程对时间**去推，配对还容易错。
        // 现在这两行由本 provider 自己打：完成一笔一行 DEBUG（debug.log，不上日志页），
        // 超时一笔一行 WARN（含实际等待）——C 类「短段整笔卡死」下次可直接看数值。
        val t0 = ActiveClock.now()
        return try {
            val engine = ensureUsableEngine()
            engine?.getAudio(
                text = params.text,
                locale = source.locale,
                voice = source.voice,
                rate = speed,
                volume = volume,
                pitch = pitch,
                source = source,
                timeoutMs = params.requestTimeout
            )?.also {
                logger.debug {
                    "getAudio 完成 ${ActiveClock.now() - t0}ms" +
                        "（字数=${params.text.length}, 单次上限=${params.requestTimeout}ms, " +
                        "plugin=${plugin.pluginId}, voice=${source.voice}）"
                }
            } ?: throw IllegalStateException("Engine not initialized: ${plugin.pluginId}")
        } catch (e: CancellationException) {
            // ===== 11-13 晚：取消后「作废引擎 or 保留引擎」折中（用户选定）=====
            //
            // 背景：11-13 白天实装「取消即作废引擎」，治好了「请等待当前请求完成 /
            // Object PluginJS not found / WS Broken pipe」那套重试风暴，代价是
            // **每次用户跳段/翻页都要重建引擎**。真机日志实测重建开销可观：
            // 用户 7 分钟里 15 次 Engine timeout destroy，其中 8 次紧跟 -3（取消）之后，
            // 每次重建 1~4 秒，期间新请求只能排队 —— 用户体感就是"跳段后要等一下才出声"。
            //
            // 折中：按取消的**来路**分档，只对"脏风险高"的那类作废引擎。
            //   · 超时（12-15 起是 ActiveTimeoutException，withActiveTimeout 抛出，
            //     CancellationException 的子类）→ 插件本身处理慢/卡住，引擎内部
            //     状态高度可疑：**照旧作废重建**，与旧行为完全一致。
            //     ⚠️ 外层笔/段预算到点时取消儿子任务用的是私有 ActiveTimeoutSignal，
            //     **不在 isActiveTimeout 白名单里** ⇒ 那条路走下面的「其它取消」，不销毁引擎。
            //   · 其它取消 = 用户主动停止/翻页/跳段、U阅 stop()、破窗重发 →
            //     这是我们自己的调度掐断的，插件通常停在干净位置：**只重置 state，
            //     保留引擎**，下一笔直接用，省掉 1~4 秒重建。
            //
            // 保留档的兜底自愈：万一下一笔真撞上脏状态，合成会失败 → 正常重试链
            // 递增 retries → 重试前也会 removeEngine 重建（见 AbstractMixSynthesizer
            // 的 retry()），等价于旧行为、只多花一次重试；不会比"每次都重建"更差地卡死。
            //
            // 想恢复旧行为（一律作废）：删掉下面的 isTimeout 判断，回到无条件 removeEngine。
            val isTimeout = e.isActiveTimeout()
            // 12-11 复核 P5：本 provider 只会在「内层（引擎/插件）自己超时」时收到
            // 超时异常；若**外层**预算先到（段尾那种 outer<3s 的笔），传进来的是普通取消
            // ⇒ 超时那行 WARN 不会打，debug.log 里就没有配对数值。
            // 这里补一行 DEBUG（不打 WARN，避免把「外层收尾」误报成插件超时）。
            if (!isTimeout) logger.debug {
                "getAudio 被取消 ${ActiveClock.now() - t0}ms" +
                    "（字数=${params.text.length}, 单次上限=${params.requestTimeout}ms, " +
                    "plugin=${plugin.pluginId}）"
            }
            // 12-11 观测：这一笔到底等了多久才被判死（与上面完成行同一口径，直接可比）。
            if (isTimeout) logger.warn {
                "getAudio 超时 ${ActiveClock.now() - t0}ms" +
                    "（字数=${params.text.length}, 单次上限=${params.requestTimeout}ms, " +
                    "plugin=${plugin.pluginId}, voice=${source.voice}）"
            }
            state = EngineState.Uninitialized()
            if (isTimeout) {
                runCatching { CachedEngineManager.removeEngine(source) }
            }
            throw e
        } catch (e: Exception) {
            // 发生网络或其他异常时，重置引擎状态并强制销毁
            // 确保下次请求重新执行 onInit()，实现网络恢复后的自愈
            state = EngineState.Uninitialized()
            onDestroy()
            throw e
        }
    }

    override suspend fun onInit() {
        state = EngineState.Initializing
        if (mEngine == null)
            mEngine = TtsPluginEngineManager.get(context, plugin, engineSlot)

        state = EngineState.Initialized
    }

    override fun onStop() {
        super.onStop()
        mEngine?.onStop()
    }

    override fun onDestroy() {
        state = EngineState.Uninitialized()
        mEngine?.onStop()
        // 只清自己那一份实例：池化时若按 pluginId 全清，销毁一路会带走其它路的引擎，
        // 正在并行的另外几段会突然失去引擎（「Object PluginJS not found」）。
        // 整池清理走 CachedEngineManager.removeEngine/removeByPluginId。
        TtsPluginEngineManager.removeOne(plugin.pluginId, engineSlot)
        mEngine = null
    }
}
