package com.github.jing332.tts

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessingPipeline
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.audio.SilenceSkippingAudioProcessor
import com.github.jing332.common.audio.AudioDecoder.Companion.readPcmChunk
import com.github.jing332.common.audio.exo.DownmixAudioProcessor
import com.github.jing332.common.audio.exo.ExoAudioDecoder
import com.github.jing332.common.audio.exo.LoudnessAudioProcessor
import com.github.jing332.common.audio.exo.OutputVolumeAudioProcessor
import com.github.jing332.common.audio.exo.SpeedSamplingAudioProcessor
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import com.github.jing332.common.audio.exo.SampleRateResampleProcessor
import com.github.jing332.common.utils.rootCause
import com.github.jing332.common.utils.toByteArray
import com.github.jing332.database.entities.systts.source.PluginTtsSource
import com.github.jing332.tts.error.StreamProcessorError
import com.github.jing332.tts.error.StreamProcessorError.AudioDecoding
import com.github.jing332.tts.speech.plugin.engine.JsBridgeInputStream
import com.github.jing332.tts.speed.SpeakerOutputVolumeManager
import com.github.jing332.tts.speed.SpeakerSpeedManager
import com.github.jing332.tts.loudness.SpeakerLoudnessManager
import com.github.jing332.tts.synthesizer.IResultProcessor
import com.github.jing332.tts.synthesizer.PcmAudioDataListener
import com.github.jing332.tts.synthesizer.RequestPayload
import com.github.jing332.tts.synthesizer.TtsConfiguration
import com.github.jing332.tts.synthesizer.event.NormalEvent
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.onFailure
import com.google.common.collect.ImmutableList
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlin.coroutines.coroutineContext
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import kotlin.jvm.Throws
import kotlin.system.measureTimeMillis

internal class DefaultResultProcessor(
    private val context: SynthesizerContext,
) : IResultProcessor {
    companion object {
        val logger = KotlinLogging.logger("DefaultResultProcessor")

        /**
         * 12-06：等解码锁的超时（毫秒）。
         *
         * 取值依据：正常一段的解码+后处理实测 0.28–1.0 秒（19:03 那批 45 段中位 2.96 秒
         * 是**整段含网络**的耗时，纯解码部分只占零头）。20 秒 = 正常值的 20 倍以上，
         * 慢链路（大音频、低端机）也不会误判，而真挂死最多让用户多等这么久就跳出来。
         */
        private const val LOCK_WAIT_TIMEOUT_MS = 20_000L

        /**
         * 12-09 夜：插件流**首帧看门狗**（毫秒）。
         *
         * 千问插件（qianwen.tts.clowq v6）是「一个模块一份 WebSocket + 一份全局回调 + 零超时」，
         * 并发 3 时会重开对方的 socket（`ws.close(1000,'restart')`）并覆盖对方的 callback；
         * 一旦收尾被共享标志（isFinished/_closingByUs）吞掉，那一笔就**不写音频、不报错、不 close**，
         * 桥接流既不出字节也不给 EOF ⇒ 消费者永远等（真机 18:40:52.488 起 5 分钟全静音）。
         * 插件侧没有任何 setTimeout 可依赖，所以逃生口必须架在宿主侧：
         * 开始读之后 [FIRST_BYTE_WATCHDOG_MS] 内一个字节都没收到，就判「插件静默挂住」，
         * 置错误并关流，让 readBytes 立刻返回/抛错，本笔快速失败放锁，后面的笔照常跑。
         *
         * 取值 10 秒的依据：正常插件首帧实测 0.3~3 秒（讯飞 ~0.3s、猫箱自带 3s 首帧看门狗、
         * 千问首次 ~0.3s）；长段（132 字）整笔 17 秒里首帧也只占 0.3s 量级。
         * 10 秒 ≡ 正常值的 3 倍以上，且严格小于单次尝试默认上限 20 秒 ⇒ 一定跑在预算前面。
         */
        private const val FIRST_BYTE_WATCHDOG_MS = 10_000L

        // ===== 12-09：两处听感问题的守卫参数（取值都有真机 wav 取证，见 emit() 注释）=====

        /** 守卫只管每一笔的前这么多毫秒；之后零开销、一个样本不碰。 */
        private const val GUARD_WINDOW_MS = 600

        /** 起音淡入长度：6ms 余弦。实测起音瞬态只有 0.2~0.6ms，6ms 足够压掉；
         *  正常缓起音不会被触发（判据见 ONSET_SUSPECT_PEAK）。 */
        private const val ONSET_FADE_MS = 6

        /** 判「有声」的门限：0.05 × 32767。与取证脚本同一口径。 */
        private const val ONSET_LEVEL = 1638

        /**
         * 起音可疑门限：**第一个有声样本本身**就 ≥ 0.25 × 32767。
         *
         * 为什么不用「前 1ms 内出现过峰值」：真正的爆破音（大/爸/哥）是从 0.05 慢慢爬到
         * 0.3 的，首个有声样本到不了 0.25；而解码起音瞬态是一步从 0 跳到 0.98/0.57。
         * 只认后者，才不会把字头当噪声削掉。
         */
        private const val ONSET_SUSPECT_PEAK = 8192
    }

    private var _decoder: ExoAudioDecoder? = null

    /**
     * 12-06：存一份 Context，供锁看门狗自愈时**重建解码器**用。
     *
     * 为什么必须存：`init(context)` 只由 AbstractMixSynthesizer 在服务初始化流程里调
     * **一次**（AbstractMixSynthesizer.kt:762），没有第二条重建路径。所以自愈时若只是
     * `_decoder = null`，下一笔请求访问 [mDecoder] 会抛「decoder not init」——
     * 那比原来的卡死更糟（卡死是安静，这个是每一笔都硬失败）。
     * 保存 context 后可以在自愈当场把新解码器建好。
     */
    private var appContext: Context? = null
    private val mDecoder: ExoAudioDecoder
        get() = _decoder ?: throw IllegalStateException("decoder not init")

    override suspend fun init(context: Context) {
        appContext = context
        _decoder = ExoAudioDecoder(context)
    }

    @Throws(ExoPlaybackException::class)
    private suspend fun decode(
        ins: InputStream,
        tts: TtsConfiguration,
        bridgePcmFormat: JsBridgeInputStream.StreamFormat?,
        onFormatDetected: (sampleRate: Int, channelCount: Int) -> Unit = { _, _ -> },
        onRead: (ByteBuffer) -> Unit,
    ) {

        // 插件经 getAudioV2 桥 callback.streamStart 声明的裸 PCM 流(MiMo/硅基 CosyVoice2 等):
        // 字节无容器头,与配置的 isNeedDecode 声明可能矛盾(此类插件常误标 true,送去
        // extractor 嗅探会报 UnrecognizedInputFormatException)。有 PCM 声明时强制直通,
        // 并用声明格式回调纠正采样率/声道(jread 导入的占位值一并纠正)。
        val declaredPcm =
            bridgePcmFormat != null &&
                    bridgePcmFormat.encoding?.startsWith("pcm", ignoreCase = true) == true
        if (declaredPcm) {
            onFormatDetected(bridgePcmFormat!!.sampleRate, bridgePcmFormat.channels)
        }

        if (tts.shouldDecode() && !declaredPcm) {
            mDecoder.onAudioFormatDetected = onFormatDetected
            mDecoder.callback = ExoAudioDecoder.Callback { byteBuffer ->
                onRead(byteBuffer)
            }

            if (context.cfg.streamPlayEnabled())
                mDecoder.doDecode(ins)
            else
                ins.use {
                    mDecoder.doDecode(ins.readBytes())
                }


        } else {
            ins.readPcmChunk { onRead(ByteBuffer.wrap(it)) }
        }

    }

    @OptIn(UnstableApi::class)
    private fun silenceSkippingAudioProcessor(
    ): SilenceSkippingAudioProcessor {
        val p = SilenceSkippingAudioProcessor(
            SilenceSkippingAudioProcessor.DEFAULT_MINIMUM_SILENCE_DURATION_US,
            SilenceSkippingAudioProcessor.DEFAULT_SILENCE_RETENTION_RATIO,
            SilenceSkippingAudioProcessor.DEFAULT_MAX_SILENCE_TO_KEEP_DURATION_US,
            SilenceSkippingAudioProcessor.DEFAULT_MIN_VOLUME_TO_KEEP_PERCENTAGE,
            SilenceSkippingAudioProcessor.DEFAULT_SILENCE_THRESHOLD_LEVEL
        )
        p.setEnabled(true)
        return p
    }

    private val sonicAudioProcessor by lazy { com.github.jing332.common.audio.exo.SonicAudioProcessor() }
    private val skipAudioProcessor by lazy { silenceSkippingAudioProcessor() }
    private val loudnessAudioProcessor by lazy { LoudnessAudioProcessor() }

    /**
     * 开环响度采样器（12-06）：纯旁路，插在 Sonic 之后、响度增益之前。
     * 只在需要学习的那一段入管线；共享实例同样受 [processMutex] 串行保护。
     */
    private val loudnessSamplingProcessor by lazy {
        com.github.jing332.common.audio.exo.LoudnessSamplingAudioProcessor()
    }

    /**
     * 语速采样处理器（12-06 新增）：纯旁路，只统计「语音样本数」，供上层换算语音时长。
     * 位置与响度采集器不同——它在管线**最前端**（一切处理之前），
     * 见 ensurePipeline 处的注释。共享实例同样受 [processMutex] 串行保护。
     */
    private val speedSamplingProcessor by lazy { SpeedSamplingAudioProcessor() }

    /**
     * 用户总音量处理器（12-06 新增）：拉平之后的整体音量倍率。
     * 必须在 LoudnessAudioProcessor **之后**，否则会被响度均衡吸收。
     */
    private val outputVolumeAudioProcessor by lazy { OutputVolumeAudioProcessor() }

    // 11-13 S4 死锁根修：预取并发下 N 个 fetcher 同时进入 processStream，而本类是
    // 进程级单例（MixSynthesizer.global → streamProcessor 单例），内部的
    // ExoAudioDecoder / sonic / skip / loudness 处理器全是共享实例——
    // 两笔 seg 并发解码时 ensurePipeline() 的 flush() 会清掉对方管线内已 queue
    // 的输入与 EOF，双方互相踩踏 → decode 永挂 → channel 不 close →
    // U阅 synthesizeToFile 永等 onDone（日志铁证：10:02:30.692 两笔
    // audio format detected 后 18 分钟零日志，两笔音频均已 SUCCESS 到手）。
    // 并发收益本就集中在网络下载阶段（83KB/s 主导），解码是 CPU 快路径，
    // 串行化只损失毫秒级重叠；此处加锁根除互踩，与回填按序消费天然兼容。
    //
    // ===== 12-06：val → var（锁看门狗的自愈用，见 processStream 包装）=====
    // 19:06:21 真机实锤：这把锁被**一笔挂死的解码**永久占住，此后 13 分钟本类
    // 一行日志都没有——全池排队，换发音人也没用（锁是进程级单例，与配置无关）。
    // 加锁只把「两笔互踩」换成了「一笔挂死、全体陪葬」，所以必须有出口：
    // 等锁超时就换成一把新锁，让后续请求立刻能跑，不再无限排队。
    @Volatile
    private var processMutex = Mutex()

    /**
     * 12-06：解码管线的**锁看门狗 + 自愈**（真机 19:06 那场卡死的正解）。
     *
     * ## 它防的是什么
     * 19:06:21.050 起本类 13 分钟零日志：一笔解码进了 [processStreamLocked] 却永不返回，
     * 把进程级单例锁 [processMutex] 永久占住，后面每一笔都堵在门外 ⇒ 音频合成完全停摆
     * ⇒ U阅 每段等满 96 秒看门狗、重试 3 次仍失败 ⇒ 用户听到的是十几分钟静音，
     * 且**换发音人也没用**（锁与配置无关）。加锁本身是对的（防两笔互踩），
     * 缺的是「持锁方挂死时怎么逃生」。
     *
     * ## 逃生策略（三步，顺序不能换）
     * 1. **等锁超时**（[LOCK_WAIT_TIMEOUT_MS]）——不陪挂死的锁无限等；
     * 2. **换一把新锁**——把 `processMutex` 指向新实例。挂死那笔解的是**旧**锁，
     *    与新的互不影响，于是后续请求立刻能跑，不再全体陪葬；
     * 3. **换掉解码器实例**——用 [appContext] **当场新建一个** ExoAudioDecoder。
     *    旧实例直接丢弃引用、**刻意不调 destroy**：它很可能正被挂死那笔用着，
     *    跨线程 destroy 正在使用的 media3 解码器属于未定义行为，宁可泄漏一个实例，
     *    也不要冒崩溃风险（这种病态事件本身极罕见）。
     *    ⚠️ 这里**不能只置 null**：`init()` 只在服务初始化时调一次，没有第二条重建路径，
     *    置 null 会让后续每一笔都抛「decoder not init」，比原来的卡死更糟
     *    （12-06 自查发现并修正——初稿就是这么写的）。
     *
     * ## 本段怎么收场
     * 超时这一段直接返回错误（不假装成功）。U阅 会重试，重试落在新锁 + 新解码器上，
     * 通常一次就过。代价是**牺牲一段**（用户最多多等 20 秒），换整条链不再死。
     */
    @OptIn(UnstableApi::class)
    override suspend fun processStream(
        ins: InputStream,
        request: RequestPayload,
        targetSampleRate: Int,
        callback: PcmAudioDataListener,
        requestCostMs: Long,
    ): Result<Unit, StreamProcessorError> {
        // 先抓住"这一次要用的那把锁"：下面若发生自愈换锁，unlock 必须开同一把
        val lock = processMutex
        // ===== 12-09 夜（真机 18:40 段62 整条链哑掉的正解）=====
        // 锁内要 readBytes() 读插件流，这是**非挂起阻塞读**：读不到数据就停在
        // JsBridgeInputStream.read 的 wait(1000) 循环里。此时外层 withTimeout(笔预算) 到点
        // 只会把协程标记为已取消，**打断不了这次阻塞读**，于是
        //   ① 下面 finally 的 lock.unlock() 永远轮不到 ⇒ 进程级全局解码锁被永久占用；
        //   ② 调用方 catch 里那句 stream.close() 也执行不到（同一个协程仍在体内阻塞）。
        // 结果：千问那笔 socket 连上却一个字节没写出 ⇒ 之后每一笔都停在等锁，
        // 每笔等满 20s 被预算杀掉、段段空音频，直到重启 App（18:40:52→18:45 全程无 req=）。
        // 接上「取消 → 立刻关闭底层流」：invokeOnCancellation 由取消方线程当场回调，
        // 不依赖被取消协程的挂起点；close() 唤醒 wait 并让 readBytes 返回，
        // 协程随后在下一个挂起点抛 CancellationException，finally 正常放锁。
        // 注意：Job 上没有 invokeOnCancellation（那是 CancellableContinuation 的）；Job 的
        // 「取消时回调」是 invokeOnCompletion(onCancelling = true)，由取消方线程当场执行。
        val cancelCloseHandle =
            coroutineContext[Job]?.invokeOnCompletion(onCancelling = true) {
                runCatching { ins.close() }
            }
        val acquired = withTimeoutOrNull(LOCK_WAIT_TIMEOUT_MS) { lock.lock() } != null
        if (!acquired) {
            cancelCloseHandle?.dispose()
            logger.error {
                "解码锁等待超时 ${LOCK_WAIT_TIMEOUT_MS}ms —— 判定持锁方挂死，执行自愈：" +
                    "换新锁 + 丢弃解码器引用。本段放弃（req=${request.text.take(40)}）"
            }
            // 自愈：只在"当前锁还是我等的这把"时才换，避免并发超时时互相顶掉对方换好的新锁
            if (processMutex === lock) processMutex = Mutex()
            // 换一个新解码器（**不能只置 null**：init() 只在服务初始化时调一次，
            // 没有第二条重建路径，置 null 会让后续每一笔都抛「decoder not init」）。
            // 旧实例不 destroy，理由见 KDoc 第 3 步。
            _decoder = appContext?.let { ctx ->
                runCatching { ExoAudioDecoder(ctx) }
                    .onFailure { logger.error(it) { "自愈重建解码器失败，本实例将不可用" } }
                    .getOrNull()
            }
            return Err(
                StreamProcessorError.HandleError(
                    IllegalStateException("decode pipeline lock timeout (${LOCK_WAIT_TIMEOUT_MS}ms)")
                )
            )
        }
        try {
            return processStreamLocked(ins, request, targetSampleRate, callback, requestCostMs)
        } finally {
            // 解的一定是上面锁住的那把：自愈换锁后 processMutex 已不是它，不能解新的
            lock.unlock()
            cancelCloseHandle?.dispose()
        }
    }

    /**
     * @throw [CancellationException]
     *
     * 12-06：原 [processStream] 的函数体整体搬到这里，只把 `processMutex.withLock { … }`
     * 换成「由调用方持锁」——这样看门狗才有地方插，而函数体本身一字未改。
     */
    @OptIn(UnstableApi::class)
    private suspend fun processStreamLocked(
        ins: InputStream,
        request: RequestPayload,
        targetSampleRate: Int,
        callback: PcmAudioDataListener,
        requestCostMs: Long,
    ): Result<Unit, StreamProcessorError> {
        val config = request.config
        logger.debug {
            "req=${request.text}, sampleRate=${config.audioFormat.sampleRate}, targetSampleRate=${targetSampleRate}"
        }

        // 12-09 夜：插件桥接流的首帧看门狗（只在 JsBridgeInputStream 上架；HTTP 流有自己的读超时）
        (ins as? JsBridgeInputStream)?.armFirstByteWatchdog(FIRST_BYTE_WATCHDOG_MS)

        try {
            // 桥接流的 PCM 格式声明必须在 getAudioStream 包装/读尽前取出(非流式模式会重建流)
            val bridgePcmFormat = (ins as? JsBridgeInputStream)?.streamFormat
            val stream = getAudioStream(ins, request, requestCostMs).onFailure { return Err(it) }.value

            // 响度均衡：始终开启，计算当前发音人的增益
            val loudnessInfo = SpeakerLoudnessManager.infoFor(config)
            // 语速均衡：拉平增益 × 用户总调节，两层相乘（见 SpeakerSpeedManager 类注释）
            val speedInfo = SpeakerSpeedManager.speedFor(config)

            // 12-06 重构：parameterRoute 的接管判定已无消费方——
            // 旧的「插件是否自己处理某项参数，本机就跳过该维度」逻辑随三层手调模型一并作废。
            // 语速/音量现在都是「测量后的补偿」而非「手调」，必须对每个发音人都施加，
            // 详见下方 effectiveSpeed 处的注释。
            //
            // ===== 12-06 音频参数全面重构：三层旧手调全部作废 =====
            // 用户令：「以前设的语速音量音高都不要了，全都重新靠新设计」
            //        「配置项和插件还有全局音频参数设置都不要了」
            //
            // 旧模型 = 插件层 × 配置项层 × 全局层，三层相乘，全靠用户手调 →
            // 每个发音人都要单独调，且差异永远调不齐（乘同一个数不改变差异）。
            //
            // 新模型 = 均衡层（自动，各发音人增益不同）+ 总调节层（手动，所有人同一个数）：
            //   语速：SpeakerSpeedManager.speedFor —— 拉平增益 × 语速调节
            //   音量：响度均衡（拉平）+ SpeakerOutputVolumeManager（总音量，拉平之后）
            //   音高：不再暴露、恒 1.0（无拉平需求，也没有人报障需要调）
            //
            // ⚠️ 这里**不再读 config.audioParams 的任何值**——这是"去根"的关键：
            // 即使老用户库里还残留着当年调过的 0.8/1.4 等值（字段仍在，见 AudioParams 注释），
            // 也一律不参与计算，否则"旧设置不要了"就没落实，而是变成了隐形的老值生效。
            //
            // 关于 pluginSpeed：旧的 `pluginHandlesSpeed` 表示「该插件在内部自己做了变速」，
            // 语义是"本机别再叠加，否则双重生效"。旧模型下它意味着「本机手调对该插件无效」。
            // 在新模型下这个语义必须改：
            //   语速均衡不是"手调"，而是**测量后的补偿**——它是按发音人逐个测出来的，
            //   目标是所有发音人一致。如果因为插件自己处理过语速就整条跳过，
            //   那这类插件永远不会被拉平，用户看到的正是"有的发音人可以拉平、有的不行"。
            //   正确做法：均衡照常施加（它加的是"还差多少"），
            //   而**用户总调节**也同样照加——两者都是乘性倍率，与插件内部怎么处理无关。
            //   唯一保留的语义是：不把配置项里的旧 speed 值传下去（已不存在）。
            // ===== 12-09 用户令：三层手调加回来，但改为「乘在拉平之后」=====
            // 形式与位置照旧（插件层 / 配置项层 / 全局层，各有语速·音量·音高），
            // 但它们不再是"替代拉平"的手调，而是**拉平之后的个体微调**：
            //   语速 = 拉平增益 × 全局总调节 × 插件层 × 配置项层
            //   音量 = 响度增益 × 全局总音量 × 插件层 × 配置项层
            //   音高 = 插件层 × 配置项层（无拉平，恒 1.0 起步）
            // 旧模型的问题（"乘同一个数不改变差异"）在这里不成立：拉平先做，微调只管个体。
            // 旧值已在启动时由 LegacyAudioParamsCleaner V2 清零（含 source 里的三项），
            // 所以这里读到的默认都是 1.0，用户不动就完全等于改动前。
            // 三层手调一律乘在拉平之后，装配公式收拢到 SpeakerRateComposer（与试听同源）。
            val outputVolume = SpeakerOutputVolumeManager.currentVolume()
            val effectiveSpeed = SpeakerRateComposer.speed(config, speedInfo.speed)
            // ⚠️ 全局总音量**不**进这里：它由下方 outputVolumeAudioProcessor 单独施加一次。
            // 12-09 恢复三层时曾写成 volume(config, outputVolume)，于是 Sonic 乘一次、
            // OutputVolume 又乘一次 ⇒ 全局滑杆 0.5 实际变 0.25（复核 r2 揪出，撤回）。
            // 这里只取「插件层 × 配置项层」，与 12-06 之前 effectiveVolume=1f 的分工一致。
            val effectiveVolume = SpeakerRateComposer.volume(config, 1f)
            val effectivePitch = SpeakerRateComposer.pitch(config)
            // 诊断行：最终倍率 + 各层来源，出问题一眼看出是哪一层在动。
            logger.debug {
                "speed apply: speaker=${speedInfo.speakerKey} speed=%.3f (%s) learned=%s"
                    .format(effectiveSpeed, SpeakerRateComposer.describe(config, speedInfo.speed), speedInfo.learned)
            }
            val needsLoudness = loudnessInfo.gain != 1f
            // 用户总音量（拉平之后）：1.0 = 不处理，避免无谓的处理器开销
            val needsOutputVolume = outputVolume != 1f

            // 真实输入采样率：优先用解码器从音频头探测的值（mp3/wav 等自描述格式）。
            // 配置采样率对多采样率音源（如本地音效，各音频文件速率不同）和占位导入值（jread 写 16000）天然不准，
            // 统一以音频头为准；裸 PCM 无头可读，回退配置值（此时配置值是唯一事实）
            var inputSampleRate = config.audioFormat.sampleRate
            // 真实声道数：音频头探测（立体声音源按单声道消费时长会翻倍，表现为慢速）
            var inputChannelCount = 1

            // 管线推迟到拿到真实输入采样率后再装配（解码路径在首段 PCM 输出前就会回调真实格式）
            var processor: AudioProcessingPipeline? = null
            fun ensurePipeline(attachSampler: Boolean = false, attachSpeedSampler: Boolean = false) {
                if (processor != null) return
                val needsSonic = effectiveSpeed != 1f || effectiveVolume != 1f || effectivePitch != 1f
                // 注意：Sonic 的 rate 是"变速变调"参数（时长与音调一起变），不能拿来当重采样器——
                // 采样率转换交给末尾的线性插值重采样器（时长音调不变），否则语速/音调错误
                // 多声道音源先降混为单声道（向系统声明的是单声道），其余处理器只处理单声道
                //
                // 采集点位置（12-06 关键）：必须夹在 Sonic（用户手调）之后、
                // LoudnessAudioProcessor（自动增益）之前——理由见上面 handle() 前的注释。
                //
                // 语速采集器（speedSamplingProcessor）位置不同：放在**最前端**，
                // 即一切处理（降混/静音跳过/Sonic/增益）之前。因为语速均衡要量的是
                // 「这个发音人本身说得多快」，而 Sonic 的变速会把测量值污染成
                // 「变速之后的速度」——那样拉平增益就会被学进自己，形成自我抵消。
                // 放最前端天然开环：下游施加任何变速都不影响这里量到的原始语速。
                // ⚠️ 语速采集器必须排在 DownmixAudioProcessor **之后**（12-06 自查修正）。
                // 它按「每 2 字节一个样本」计数，隐含单声道假设。若排在降混之前而输入是立体声，
                // 每帧 4 字节会被当成 2 个样本 ⇒ 时长算成真实值的 2 倍 ⇒ 字/秒只得真值一半
                // ⇒ 增益 2 倍 ⇒ 实际播放变 2 倍速，且学到的错值会自我固化。
                // 降混只改声道数、不改时长，所以放在它之后测得的仍是不含任何变速的原始语速，
                // 开环性完全不受影响。
                val pipelines = listOf(
                    if (inputChannelCount > 1) DownmixAudioProcessor() else null,
                    if (attachSpeedSampler) speedSamplingProcessor else null,
                    if (context.cfg.silenceSkipEnabled()) skipAudioProcessor else null,
                    if (needsSonic) sonicAudioProcessor else null,
                    // ↓ 开环采集点：量「手调之后、增益之前」的真实响度
                    if (attachSampler) loudnessSamplingProcessor else null,
                    if (needsLoudness) loudnessAudioProcessor else null,
                    // ↓ 用户总音量：**必须在响度增益之后**——放前面会被均衡吸收吃掉。
                    // 位置详见 OutputVolumeAudioProcessor 类注释。
                    if (needsOutputVolume) outputVolumeAudioProcessor else null,
                    if (inputSampleRate != targetSampleRate)
                        SampleRateResampleProcessor(inputSampleRate, targetSampleRate) else null,
                ).filterNotNull()
                if (pipelines.isEmpty()) return

                val p = AudioProcessingPipeline(ImmutableList.copyOf(pipelines))
                p.configure(
                    AudioProcessor.AudioFormat(
                        inputSampleRate,
                        inputChannelCount,
                        C.ENCODING_PCM_16BIT
                    )
                )

                if (needsSonic) {
                    sonicAudioProcessor.apply {
                        speed = effectiveSpeed
                        volume = effectiveVolume
                        pitch = effectivePitch
                    }
                }

                // ⚠️ flush() 必须在 setGain/setVolume **之前**（12-06 复核修正）。
                // 两个处理器的 setGain/setVolume 会置 rampSamplesRemaining = RAMP_SAMPLES（1600），
                // 而 onFlush() 实现是 `currentGain = targetGain; rampSamplesRemaining = 0`——
                // 即「立刻到位、取消渐变」。原先顺序是 set 在前、flush 在后，
                // ⇒ 刚设好的 1600 样本渐变被当场压平，等于 ramp 完全失效，全部硬跳变。
                // 现在先 flush 清场，再设值，渐变得以保留。
                p.flush()

                if (needsLoudness) {
                    loudnessAudioProcessor.setGain(loudnessInfo.gain)
                }

                if (needsOutputVolume) {
                    outputVolumeAudioProcessor.setVolume(outputVolume)
                }

                processor = p
            }


            // 响度学习（12-06 重建）：采集点必须在「用户手调之后、响度增益之前」
            //
            // 旧实现把采集放在 handle() 里读 processor.output —— 那是管线**最末端**、
            // 增益已经加过的成品。两个后果：
            //   ① 自己量自己 → 负反馈环，理论收敛上限 c/(2c+4)（学满 32 段也仅 47%），
            //      永远差一半，这是「开了均衡还得全靠手调」的主因；
            //   ② 用户手调也被算进「发音人响度」→ 手调每加 1dB 被自动吃掉 0.47dB。
            // 现在改为在管线里 Sonic 之后、LoudnessAudioProcessor 之前插一个纯旁路
            // 采样处理器：量到的是「手调之后实际有多响」，增益把它拉到固定目标，
            // 手调被吸收 ⇒ 出口恒等于目标值，手调无需清空、随时改都生效。
            val needsLoudnessAnalysis = SpeakerLoudnessManager.needsAnalysis(config, request.reqId)
            if (needsLoudnessAnalysis) loudnessSamplingProcessor.resetStats()
            var samplerAttached = false

            // 语速测量（12-06）：与响度同款稀疏节奏，但采样器位置在最前端（见管线注释）。
            // 记录内容 = 本段字数 / 语音时长，由 SpeakerSpeedManager 换算成「字/秒」并学习。
            val needsSpeedAnalysis = SpeakerSpeedManager.needsAnalysis(config, request.reqId)
            if (needsSpeedAnalysis) speedSamplingProcessor.resetStats()

            // ===== 12-09：首块去重 + 起音除咔哒（两处听感问题，真机 wav 波形取证）=====
            //
            // ## 取证口径（不是推测，是逐样本比对缓存 wav；157 个样本，2026-12-09）
            // ① 「第一个字读两遍」：同一块 PCM 被连续写入 2~3 次。
            //    实例 8e87ee…_0f5db9ed 的笔2（对话「“大嫂，我们要温柔啊！温柔！”」）起点
            //    4.219s 处 x[t]==x[t+4800]（4800 样本 = 100.0ms @48kHz）连续成立 200ms；
            //    全部命中笔的重复周期都**恰好 100.0ms** 且逐字节相同。
            //    ⇒ 真语音不可能让相邻两块位位相同，这个判据不需要猜。
            // ② 「句首刺啦」：个别笔的第一个有声样本直接从 0 跳到 0.98 / 0.57（<1ms 满幅
            //    突发，前后都是数字静音）——典型的解码起音瞬态。167 笔里命中 3 笔，
            //    与用户说的「有时候、某些句子开头」吻合。
            //
            // ## 为什么放在这里的「出口」而不是往上游改
            // 重复块与起音瞬态都出现在**一笔音频的开头**，而一笔的音频到 callback 为止只有
            // 这一个 choke point（p==null 与正常两路都要经过 emit）。改成出口守卫后：
            //  · 不动解码器/处理器/管线，不影响语速·响度学习与旁挂表字节计数；
            //  · 只在每笔前 GUARD_WINDOW_MS 内工作，之后零开销；
            //  · 每次触发都落 debug 日志 ⇒ 这就是「先说清触发率」的观测点：
            //    日后若日志里几乎不出现，说明根因在更上游（取流/解码），要往那边查。
            val guardRate = targetSampleRate.coerceAtLeast(1)
            val guardWindowSamples = guardRate * GUARD_WINDOW_MS / 1000L
            val guardWindowBytes = guardWindowSamples * 2
            val fadeLenSamples = (guardRate * ONSET_FADE_MS / 1000).coerceAtLeast(1)
            var gEmittedSamples = 0L       // 已放行样本数（输出时间轴游标）
            var gGuardBudget = -1L         // 守卫窗口剩余预算（字节）；-1 = 本笔还没开始
            var gPrev: ByteArray? = null   // 相邻块去重的上一块（只留窗口内的一块）
            var gDrops = 0
            var gOnsetResolved = false     // 起音已判定（找到起音样本或判定无需处理）
            var gFadeFrom = -1L            // 淡入起点（样本），-1 = 不淡入
            var gEmitCount = 0             // 本笔已 emit 的块数（只用于前几块的观测日志）

            fun pcm16At(buf: ByteArray, i: Int): Int =
                ((buf[2 * i + 1].toInt() shl 8) or (buf[2 * i].toInt() and 0xFF)).toShort().toInt()

            fun pcm16Write(buf: ByteArray, i: Int, v: Int) {
                val c = v.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                buf[2 * i] = (c and 0xFF).toByte()
                buf[2 * i + 1] = ((c shr 8) and 0xFF).toByte()
            }

            /** 块内峰值（|sample| 最大），用于判「这块到底有没有声音」 */
            fun peakOf(buf: ByteArray): Int {
                var peak = 0
                for (i in 0 until buf.size / 2) {
                    val v = Math.abs(pcm16At(buf, i))
                    if (v > peak) peak = v
                }
                return peak
            }

            /** 起音余弦淡入（可能跨块；越界部分原样返回） */
            fun applyOnsetFade(bytes: ByteArray, sampleStart: Long): ByteArray {
                val end = gFadeFrom + fadeLenSamples
                if (sampleStart >= end || sampleStart + bytes.size / 2 <= gFadeFrom) return bytes
                val out = bytes.copyOf()
                for (i in 0 until out.size / 2) {
                    val abs = sampleStart + i
                    if (abs < gFadeFrom || abs >= end) continue
                    val gain = 0.5 - 0.5 * Math.cos(Math.PI * (abs - gFadeFrom).toDouble() / fadeLenSamples)
                    pcm16Write(out, i, (pcm16At(out, i) * gain).toInt())
                }
                return out
            }

            /**
             * 把一块成品音频交给调用方，路上做两道「每笔开头」守卫。
             * ⚠️ [out] 会被读空（`toByteArray()` 推进 position），与改动前 `callback.receive(p.output)`
             * 的消费语义一致。
             */
            fun emit(out: ByteBuffer) {
                val bytes = out.toByteArray()
                if (bytes.isEmpty()) {
                    callback.receive(ByteBuffer.wrap(bytes))
                    return
                }
                gGuardBudget -= bytes.size
                val inWindow = gGuardBudget > 0
                val sampleStart = gEmittedSamples

                // 观测点（12-09）：每笔前 3 块的「块长 + CRC32」落 debug 日志。
                // 日后一旦再出现首块重复，看日志就能定死是哪一层：
                //  · 日志里同一 CRC 出现两次 ⇒ 重复发生在 UTTS 的 emit 之前（取流/解码/管线）
                //  · 日志里每块只出现一次、wav 里却有两份 ⇒ 重复发生在 emit 之后（写盘一侧）
                // 正常一笔只会多出 3 行 debug，不影响主日志体积。
                if (gEmitCount < 3) {
                    gEmitCount++
                    val crc = java.util.zip.CRC32().apply { update(bytes) }.value
                    logger.debug {
                        "emit#$gEmitCount ${bytes.size}B crc=${java.lang.Long.toHexString(crc)}" +
                            " @${sampleStart * 1000 / guardRate}ms text=${request.text.take(20)}"
                    }
                }

                // ① 相邻两块逐字节相同 ⇒ 丢掉后一块
                //    额外要求「有声音」：连续两块静态静音也会逐字节相同，那种丢了只是把气口缩短，
                //    但没必要动它——所以要求峰值 ≥ 0.125 才认定为重复的语音块。
                if (inWindow) {
                    val prev = gPrev
                    if (prev != null && prev.size == bytes.size && prev.contentEquals(bytes) &&
                        peakOf(bytes) >= 4096
                    ) {
                        gDrops++
                        logger.debug {
                            "首块重复已丢弃 ${bytes.size}B @${sampleStart * 1000 / guardRate}ms" +
                                "（本笔第 $gDrops 次）text=${request.text.take(20)}"
                        }
                        return
                    }
                    gPrev = bytes
                }

                // ② 可疑起音 ⇒ 从起音样本起 ONSET_FADE_MS 余弦淡入（普通缓起音一个样本不动）
                if (inWindow && !gOnsetResolved) {
                    val n = bytes.size / 2
                    var onset = -1
                    for (i in 0 until n) {
                        if (Math.abs(pcm16At(bytes, i)) >= ONSET_LEVEL) {
                            onset = i
                            break
                        }
                        if (sampleStart + i >= guardWindowSamples / 2) break
                    }
                    if (onset >= 0) {
                        val first = Math.abs(pcm16At(bytes, onset))
                        if (first >= ONSET_SUSPECT_PEAK) {
                            gFadeFrom = sampleStart + onset
                            logger.debug {
                                "起音咔哒已淡入 ${ONSET_FADE_MS}ms：起音@${gFadeFrom * 1000 / guardRate}ms" +
                                    " 首个有声样本=$first/32767 text=${request.text.take(20)}"
                            }
                        }
                        gOnsetResolved = true
                    }
                }

                val payload = if (gFadeFrom >= 0) applyOnsetFade(bytes, sampleStart) else bytes
                gEmittedSamples += bytes.size / 2
                callback.receive(ByteBuffer.wrap(payload))
            }

            fun handle(pcm: ByteBuffer?) {
                // 语速采样器一旦本段需要就始终挂上（它要统计整段语音时长，不能中途摘）
                val attachSpeedSampler = needsSpeedAnalysis
                val attachSampler = needsLoudnessAnalysis && !samplerAttached
                if (attachSampler) samplerAttached = true
                if (attachSampler || attachSpeedSampler) {
                    // 采样器只在需要学习的这一段入管线，其余时候零开销
                    ensurePipeline(attachSampler = attachSampler, attachSpeedSampler = attachSpeedSampler)
                } else {
                    ensurePipeline()
                }
                if (gGuardBudget < 0) gGuardBudget = guardWindowBytes.toLong()
                val p = processor
                if (p == null) {
                    if (pcm != null) emit(pcm)
                    return
                }

                if (pcm == null) {
                    p.queueEndOfStream()
                    emit(p.output)
                } else {
                    while (pcm.hasRemaining()) {
                        p.queueInput(pcm)
                        emit(p.output)
                    }
                }
            }

            try {
                decode(
                    ins = stream,
                    tts = config,
                    bridgePcmFormat = bridgePcmFormat,
                    onFormatDetected = { detected, channels ->
                        // 解码器从音频头解析出的真实格式（首段 PCM 前回调）：多采样率音源（本地音效等）
                        // 各音频文件速率/声道不同，固定配置值天然不准，统一以音频头为准
                        logger.debug {
                            "audio format detected: rate=$detected ch=$channels (config rate=${config.audioFormat.sampleRate})"
                        }
                        inputSampleRate = detected
                        inputChannelCount = channels
                    },
                    onRead = { pcm -> handle(pcm = pcm) })
                handle(null)
            } catch (e: ExoPlaybackException) {
                logger.error(e) { "streaming error" }
                return if (e.type == ExoPlaybackException.TYPE_SOURCE)
                    Err(StreamProcessorError.AudioSource(e.rootCause))
                else
                    Err(StreamProcessorError.AudioDecoding(e))
            }

            // 记录响度：采样器在管线中已算好累加值（手调后、增益前），这里只取结果。
            // 不再复制整段 PCM（旧实现用 ByteArrayOutputStream 攒下数 MB 再分析）。
            if (samplerAttached) {
                SpeakerLoudnessManager.recordSampled(
                    activeRms = loudnessSamplingProcessor.activeRms(),
                    fullRms = loudnessSamplingProcessor.fullRms(),
                    peak = loudnessSamplingProcessor.peakAmplitude(),
                    voiceRatio = loudnessSamplingProcessor.voicedRatio(),
                    sampleCount = loudnessSamplingProcessor.sampleCount(),
                    config = config,
                )
                loudnessSamplingProcessor.resetStats()
            }

            // 记录语速（12-06）：字数 / 语音时长（秒）。
            // 字数取本段请求文本的有效字数（去空白与标点），语音时长由前端采样器统计，
            // 用**原始解码采样率**换算——采样器在最前端，此时尚未重采样。
            // 12-07 标点补偿：pauseMarks = 会引发停顿的标点数，管理器按
            // 「标点数 × 插件系数」从语音时长里扣掉停顿再算纯语速（标点实验定稿）。
            if (needsSpeedAnalysis) {
                val chars = countEffectiveChars(request.text)
                val pauseMarks = countPauseMarks(request.text)
                // 12-08：分母改用**活跃帧总时长**（不含句中气口与首尾静音垫），
                // 理由见 SpeedSamplingAudioProcessor.activeSeconds 的注释——
                // 跨度口径让气口多的音色语速被系统性低估，且逼得门槛定到 28 字。
                val voicedSeconds = speedSamplingProcessor.activeSeconds(inputSampleRate)
                SpeakerSpeedManager.recordMeasured(
                    config = config,
                    chars = chars,
                    voicedSeconds = voicedSeconds,
                    pauseMarks = pauseMarks,
                    // 传 reqId：重试会递归回到 requestAndProcess 并重复走到这里，
                    // 不加这个参数会把同一段音频的测量重复计入加权平均（12-06 复核指出）
                    reqId = request.reqId,
                )
                speedSamplingProcessor.resetStats()
            }

        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Err(StreamProcessorError.HandleError(e))
        }

        return Ok(Unit)
    }

    /**
     * 11-16（段序保序）：派发一条**属于某段**的事件。
     *
     * 并发批次里该段的 RequestPayload 带着闸门，事件先进闸门按段下标缓冲，
     * 等按序回填推进到该段再放行 ⇒ 日志行序恒等于段序。
     * 单段/非并发路径 eventGate 为 null，直发，行为与改动前一致。
     */
    private fun dispatchOrdered(event: NormalEvent, request: RequestPayload) {
        val gate = request.eventGate
        if (gate != null) gate.push(request.segmentKey, event)
        else context.event?.dispatch(event)
    }

    private suspend fun getAudioStream(
        ins: InputStream,
        request: RequestPayload,
        requestCostMs: Long = 0,
    ): Result<InputStream, StreamProcessorError> = if (context.cfg.streamPlayEnabled()) {
        dispatchOrdered(NormalEvent.HandleStream(request), request)
        Ok(ins)
    } else {
        try {
            ins.use {
                val bytes: ByteArray
                val cost = measureTimeMillis { bytes = it.readBytes() }
                // 请求段(插件内部下载) + 读流段(body下载) 相加：
                // ByteArray型插件前段为主、流式插件后段为主，两种形态都得到完整真实耗时
                dispatchOrdered(
                    NormalEvent.ReadAllFromStream(request, bytes.size, requestCostMs + cost),
                    request,
                )

                Ok(ByteArrayInputStream(bytes))
            }
        } catch (e: Exception) {
            logger.error(e) { "readBytes error" }
            Err(StreamProcessorError.AudioSource(e.cause ?: e))
        }
    }

    override suspend fun destroy() {
        _decoder?.destroy()
        _decoder = null
    }

    /**
     * 统计「有效字数」：语速测量的分子。
     *
     * 只数真正会发音的字符，规则：
     * - 跳过所有空白（半角/全角空格、换行、制表）
     * - 跳过标点与符号（它们不占发音时间，或只占极短停顿）
     * - 其余字符（汉字、字母、数字）各计 1
     *
     * 为什么必须跳过标点：一段话里标点占比能到 15%，若不剔掉，
     * 标点多的段落被算成"语速慢"，而标点多少取决于文本内容而非发音人，
     * 会污染测量。这里与朗读规则的口径无关，纯粹为语速统计服务。
     */
    private fun countEffectiveChars(text: String): Int {
        var n = 0
        for (ch in text) {
            when {
                ch.isWhitespace() -> Unit
                // 中文标点 & 常见英文标点/符号区间
                ch in '\u3000'..'\u303F' -> Unit      // CJK 标点
                ch in '\uFF00'..'\uFF0F' -> Unit      // 全角标点（！＂＃…／）
                ch in '\uFF1A'..'\uFF20' -> Unit      // 全角标点（：；＜＝＞？＠）
                ch in '\uFF3B'..'\uFF40' -> Unit
                ch in '\uFF5B'..'\uFF65' -> Unit
                ch.isLetterOrDigit() -> n++
                // 其余视为符号（emoji、数学符号等），不计
                else -> Unit
            }
        }
        return n
    }

    /**
     * 数本段文本中会引发停顿的标点数（12-07 标点补偿用）。
     *
     * 只数真正让 TTS 引擎停顿的记号：逗号/顿号（短停）与句号/问号/叹号/分号/冒号（长停）。
     * 引号、书名号、括号本身不产生停顿，不数；省略号、破折号各按 1 个计（成对符号
     * ——「……」「——」在字符串里是多个相同字符——靠相邻去重压成 1）。
     *
     * 与 [countEffectiveChars] 不同：那边是「不发音就不数」，这边是「不引发停顿就不数」。
     * 实验依据：等字数对照里，停顿差几乎全部由这几个记号解释（每层标点段时长
     * 悦读 +1.6~1.8s、千问 +0.4~0.8s，与记号数线性）。
     */
    private fun countPauseMarks(text: String): Int {
        var n = 0
        var prevWasRun = false   // 省略号/破折号的连续字符只记 1 次
        for (ch in text) {
            val isRun = ch == '…' || ch == '—'
            when {
                isRun -> if (!prevWasRun) n++
                ch == '，' || ch == '、' || ch == ',' ||
                ch == '。' || ch == '；' ||
                ch == '？' || ch == '！' || ch == '：' ||
                ch == '?' || ch == '!' || ch == ';' || ch == ':' -> n++
            }
            prevWasRun = isRun
        }
        return n
    }
}
