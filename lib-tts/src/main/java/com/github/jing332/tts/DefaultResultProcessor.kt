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
import com.github.jing332.common.audio.exo.ProbeTapAudioProcessor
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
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

        // ===== 12-09 晚：出口守卫整段删除，改为两级探针（证据见 emit() 上方注释）=====
        //
        // 为什么删：v1849 装到真机上重读同一章，**两道守卫一次都没拦住**——
        // debug.log 里「首块重复已丢弃」0 条、「起音咔哒已淡入」3 条，结巴原样还在。
        // 复核本轮 17 个 wav（共 30 笔，含旁白 12 笔）后确认：
        //  · 逐样本重复 5 个文件 11 处，**全部落在对话笔**（讯飞/火山 插件流），
        //    旁白 30 笔 0 处；重复间隔恒为 4800 样本 = 100.0ms；最响 -3.0dB（听得见）。
        //  · 上一版守卫有三个必然漏的错：窗口是「整个文件前 600ms」（9/11 命中在窗口外）、
        //    判据是「相邻两块」（真实重复在 100ms 之前）、观测 CRC 按可变块长（对不上 100ms 周期）。
        // ⇒ 出口打补丁是错的层。这里只留探针，把「哪一层」先钉死。

        /** 判「有声音」的最小峰值：排除数字静音区段（静音在任何滞后下都「相同」）。 */
        private const val PROBE_MIN_PEAK = 1024

        /** 至少连续多久逐字节相同才记账：10ms。自然语音做不到（基音周期只有 4~8ms）。 */
        private const val PROBE_MIN_RUN_MS = 10

        /** 探针只记这么多字节（10 秒 @48k），防止异常长笔吃内存。 */
        private const val PROBE_MAX_BYTES = 10 * 48000 * 2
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
        // ===== 12-09 夜（真机 18:40 段62 整条链 5 分钟静音的正解）=====
        // 现象：千问那笔 socket 连上后一个字节都没写出（插件侧单 socket+全局回调+零超时，
        // 并发时被上一笔的 restart/共享标志吞掉）。而取流是在**锁内**做的 readBytes，
        // 阻塞读没有挂起点：外层 withTimeout 到点只把协程标记成已取消，打断不了这次读，
        // 于是 finally 的 unlock 永远轮不到 ⇒ 进程级全局解码锁被永久占用，
        // 之后每一笔都停在等锁（日志：18:40:52.490 起再无 req= / speed apply），
        // 段段空音频，一路哑到重启 App。
        //
        // 两处改动：
        // ① **取流挪到加锁之前**——锁只保护解码管线，一笔取流挂住不该殃及其他笔；
        // ② **取消时关掉底层流**——用公开 API 起一个 awaitCancellation 子协程，
        //    父协程一取消它就 cancel、finally 里 close() 唤醒阻塞读（约定：不用内部 API）。
        //    只把 ins.close() 写在调用方的 catch 里是不够的：那行和阻塞读在同一个协程体内，
        //    永远执行不到。
        val closeOnCancel =
            CoroutineScope(coroutineContext).launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    runCatching { ins.close() }
                }
            }
        try {
            // 取流阶段落一条独立标记：取流挂死时（插件不写字节）只有这行能证明"它进来了"，
            // 锁内那条 req= 要等解码开始才打，挂死时看不到。
            logger.debug { "fetch begin: ${request.text.take(30)}" }
            // 桥接流的 PCM 格式声明必须在 getAudioStream 包装/读尽前取出(非流式模式会重建流)
            val bridgePcmFormat = (ins as? JsBridgeInputStream)?.streamFormat
            val stream = getAudioStream(ins, request, requestCostMs)
                .onFailure { return Err(it) }
                .value

            // 先抓住"这一次要用的那把锁"：下面若发生自愈换锁，unlock 必须开同一把
            val lock = processMutex
            val acquired = withTimeoutOrNull(LOCK_WAIT_TIMEOUT_MS) { lock.lock() } != null
            if (!acquired) {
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
                        IllegalStateException(
                            "decode pipeline lock timeout (${LOCK_WAIT_TIMEOUT_MS}ms)"
                        )
                    )
                )
            }
            try {
                return processStreamLocked(
                    stream = stream,
                    bridgePcmFormat = bridgePcmFormat,
                    request = request,
                    targetSampleRate = targetSampleRate,
                    callback = callback,
                    requestCostMs = requestCostMs,
                )
            } finally {
                // 解的一定是上面锁住的那把：自愈换锁后 processMutex 已不是它，不能解新的
                lock.unlock()
            }
        } finally {
            closeOnCancel.cancel()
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
        // 12-09 夜：取流已在锁外完成，这里只收「已经拿到手的音频流」+ 桥接流格式声明
        stream: InputStream,
        bridgePcmFormat: JsBridgeInputStream.StreamFormat?,
        request: RequestPayload,
        targetSampleRate: Int,
        callback: PcmAudioDataListener,
        requestCostMs: Long,
    ): Result<Unit, StreamProcessorError> {
        val config = request.config
        logger.debug {
            "req=${request.text}, sampleRate=${config.audioFormat.sampleRate}, targetSampleRate=${targetSampleRate}"
        }

        try {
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

            // ===== 12-09 晚第二批：管线内逐级探针（定到具体哪一级引入 100ms 重复）=====
            var probeTaps: List<ProbeTapAudioProcessor> = emptyList()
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
                // 探针：每级之后插一个纯旁路 tap（一个字节不改），笔尾逐级扫 100ms 滞后重复。
                // tap 恒定插满 ⇒ pipelines 永不为空，原先「无处理器则直通 emit」的 p==null 支路
                // 本版不会走到（tap 就是直通，输出完全等价）。定位完成后把 tap 整段删掉。
                val tapEntry = ProbeTapAudioProcessor().also { it.tag = "1-入口(降混/采样后)" }
                val tapSkip = ProbeTapAudioProcessor().also { it.tag = "2-静音跳过之后" }
                val tapSonic = ProbeTapAudioProcessor().also { it.tag = "3-Sonic之后" }
                val tapLoud = ProbeTapAudioProcessor().also { it.tag = "4-响度之后" }
                val tapVol = ProbeTapAudioProcessor().also { it.tag = "5-总音量之后(重采样前)" }
                probeTaps = listOf(tapEntry, tapSkip, tapSonic, tapLoud, tapVol)

                val pipelines = listOf(
                    if (inputChannelCount > 1) DownmixAudioProcessor() else null,
                    if (attachSpeedSampler) speedSamplingProcessor else null,
                    tapEntry,
                    if (context.cfg.silenceSkipEnabled()) skipAudioProcessor else null,
                    tapSkip,
                    if (needsSonic) sonicAudioProcessor else null,
                    tapSonic,
                    // ↓ 开环采集点：量「手调之后、增益之前」的真实响度
                    if (attachSampler) loudnessSamplingProcessor else null,
                    if (needsLoudness) loudnessAudioProcessor else null,
                    tapLoud,
                    // ↓ 用户总音量：**必须在响度增益之后**——放前面会被均衡吸收吃掉。
                    // 位置详见 OutputVolumeAudioProcessor 类注释。
                    if (needsOutputVolume) outputVolumeAudioProcessor else null,
                    tapVol,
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

            // ===== 12-09 晚：出口守卫已废，此处只留两级探针 =====
            //
            // 12-09 白天那版曾在 emit() 上加过「相邻块去重 + 起音 6ms 余弦淡入」两道守卫，
            // 取值都有真机 wav 取证（重复周期恰好 4800 样本 = 100.0ms、起音 <1ms 从 0 跳到 0.98）。
            // 但当晚装上 v1849 重读同一章，**两道守卫一次都没拦住**（日志 0 / 3 次），
            // 复核 30 笔新 wav 后确认三处设计错：
            //  ① 窗口是「整个文件前 600ms」，而一笔文件里有多笔，11 处命中里 9 处落在窗口外；
            //  ② 判据是「相邻两块逐字节相同」，而真实重复是「100ms 之前那块又来一次」，块边界对不上；
            //  ③ 观测 CRC 按可变块长取，天生不可能显示 100ms 周期的重复。
            // 结论：这是**症状层**，删掉。先用下面这把同一口径的尺子在两级各量一次，把层钉死：
            //   dec-in（解码回调进来、管线之前，输入采样率）  ← 重复⇒取流/解码那层
            //   emit  （管线出去、交给调用方，目标采样率）    ← 只在 emit 重复⇒管线那层
            // 判据与取证脚本 `音频样本/首块重复检测.py` 完全同口径：滞后 100ms、连续 ≥10ms
            // 逐字节相同、且这段有声音（峰值 ≥ PROBE_MIN_PEAK）。
            val guardRate = targetSampleRate.coerceAtLeast(1)
            var gEmittedSamples = 0L       // 已放行样本数（输出时间轴游标，只用于日志时间戳）
            var gEmitCount = 0             // 本笔已 emit 的块数（只用于前几块的观测日志）

            // ===== 12-09 晚：两级探针的攒样缓冲 =====
            // dec-in = 解码回调进来、管线之前（输入采样率）；emit = 管线出去（目标采样率）。
            // 同一段在 dec-in 就重复 ⇒ 取流/解码那层；只在 emit 重复 ⇒ 管线那层。
            val probeIn = java.io.ByteArrayOutputStream()
            val probeOut = java.io.ByteArrayOutputStream()

            /** 把一块 PCM 的**副本**攒进探针（不动原 buffer 的 position）。 */
            fun probeAppend(dst: java.io.ByteArrayOutputStream, src: ByteBuffer) {
                if (dst.size() >= PROBE_MAX_BYTES) return
                val d = src.duplicate()
                val tmp = ByteArray(d.remaining())
                d.get(tmp)
                dst.write(tmp, 0, tmp.size)
            }

            /**
             * 全笔扫一遍「与 100ms 前逐字节相同」的区段并落日志。
             *
             * 判据与取证脚本 `音频样本/首块重复检测.py` 同一口径：滞后恒取 100ms，
             * 连续 ≥10ms 逐字节相同且这段有声音（峰值 ≥ PROBE_MIN_PEAK）。
             * 自然语音不可能在 10ms 以上跨度里位位相同，所以没有假阳性；
             * 反过来只要有重复块，必然命中。
             */
            fun scanLagDup(buf: ByteArray, rate: Int, level: String) {
                if (rate <= 0 || buf.size < 4096) return
                val lagBytes = (rate / 10) * 2                       // 100ms，16bit 单声道
                val minRun = ((rate / 1000) * PROBE_MIN_RUN_MS) * 2  // 10ms
                if (lagBytes <= 0 || minRun <= 0) return
                var p = 0
                var hits = 0
                while (p + lagBytes + minRun <= buf.size) {
                    var run = 0
                    var peak = 0
                    // 逐样本（2 字节）比对，保持 16bit 对齐。
                    // ⚠️ 高低两个字节都要比：只比低字节会大量假阳性
                    //（语音低字节相同的概率远高于整样本相同，实测 16bit 低字节相关性强）。
                    while (p + lagBytes + run + 1 < buf.size &&
                        buf[p + run] == buf[p + lagBytes + run] &&
                        buf[p + run + 1] == buf[p + lagBytes + run + 1]
                    ) {
                        val lo = buf[p + run].toInt() and 0xFF
                        val hi = buf[p + run + 1].toInt()
                        val v = kotlin.math.abs(((hi shl 8) or lo).toShort().toInt())
                        if (v > peak) peak = v
                        run += 2
                    }
                    if (run >= minRun && peak >= PROBE_MIN_PEAK) {
                        hits++
                        logger.debug {
                            "探针重复[$level] 起 ${p * 1000L / (rate * 2)}ms" +
                                " 与100ms前逐字节相同 ${run * 1000L / (rate * 2)}ms" +
                                " 峰值=$peak/32767 text=${request.text.take(20)}"
                        }
                        p += run
                    } else {
                        p += 2
                    }
                }
                if (hits > 0) {
                    logger.debug {
                        "探针重复[$level] 共 $hits 段 rate=$rate text=${request.text.take(20)}"
                    }
                }
            }

            /**
             * 把一块成品音频交给调用方；顺带把这份成品攒进 emit 级探针。
             * ⚠️ [out] 会被读空（`toByteArray()` 推进 position），与改动前 `callback.receive(p.output)`
             * 的消费语义一致。
             */
            fun emit(out: ByteBuffer) {
                val bytes = out.toByteArray()
                if (bytes.isEmpty()) {
                    callback.receive(ByteBuffer.wrap(bytes))
                    return
                }
                val sampleStart = gEmittedSamples
                probeAppend(probeOut, ByteBuffer.wrap(bytes))

                // 观测点（12-09 保留）：每笔前 3 块的「块长 + CRC32」。
                // ⚠️ 已知局限：这三行的块长是可变的，**对不上** 100ms 周期的重复块，
                // 所以它只能证明「前 3 块互不相同」，不能用来否定重复。定层靠 scanLagDup。
                if (gEmitCount < 3) {
                    gEmitCount++
                    val crc = java.util.zip.CRC32().apply { update(bytes) }.value
                    logger.debug {
                        "emit#$gEmitCount ${bytes.size}B crc=${java.lang.Long.toHexString(crc)}" +
                            " @${sampleStart * 1000 / guardRate}ms text=${request.text.take(20)}"
                    }
                }

                gEmittedSamples += bytes.size / 2
                callback.receive(ByteBuffer.wrap(bytes))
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
                val p = processor
                if (p == null) {
                    if (pcm != null) emit(pcm)
                    return
                }

                if (pcm != null) probeAppend(probeIn, pcm)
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
                // 笔尾：两级各扫一次（纯内存比对，一笔几毫秒）
                scanLagDup(probeIn.toByteArray(), inputSampleRate, "dec-in")
                probeTaps.forEach { tap ->
                    scanLagDup(tap.snapshot(), if (tap.rate > 0) tap.rate else inputSampleRate, tap.tag)
                }
                scanLagDup(probeOut.toByteArray(), targetSampleRate, "emit")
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
