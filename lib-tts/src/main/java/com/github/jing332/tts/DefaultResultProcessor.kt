package com.github.jing332.tts

import android.content.Context
import com.github.jing332.tts.util.ActiveClock
import com.github.jing332.tts.util.delayActive
import com.github.jing332.tts.util.withActiveTimeoutOrNull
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
import com.github.jing332.common.audio.exo.SampleRateResampleProcessor
import com.github.jing332.common.utils.rootCause
import com.github.jing332.common.utils.toByteArray
import com.github.jing332.database.entities.systts.source.LocalTtsSource
import com.github.jing332.database.entities.systts.source.PluginTtsSource
import com.github.jing332.tts.util.AudioTailChecker
import com.github.jing332.tts.error.StreamProcessorError
import com.github.jing332.tts.error.StreamProcessorError.AudioDecoding
import com.github.jing332.tts.speech.plugin.engine.JsBridgeInputStream
import com.github.jing332.tts.speech.plugin.engine.bridgeStreamFormat
import com.github.jing332.tts.speed.SpeakerOutputVolumeManager
import com.github.jing332.tts.speed.SpeakerSpeedManager
import com.github.jing332.tts.speed.SpeedText
import com.github.jing332.tts.loudness.SpeakerLoudnessManager
import com.github.jing332.tts.loudness.SegmentLoudnessCompensator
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
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import kotlin.jvm.Throws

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
         *
         * ===== 12-10 晚：20 秒 → 4 秒（用户实报「一哑 17 分钟、日志全是成功+超时」）=====
         * 上一版 20 秒有个致命巧合：**外层每一笔的预算也正好是 20 秒**（设置页「请求超时」
         * 默认值，见 AbstractMixSynthesizer.penBudgetMs）。两层同值 ⇒ 外层永远先到，
         * 这个自愈分支**从来没有机会执行**，等于没有。
         *
         * 真机铁证（12-10 11:03:20–11:20:50，17.5 分钟）：
         *   `fetch begin` 8 次、`JsBridgeInputStream close`（插件音频已合成完）8 次、
         *   成功行 8 条（79.6/70.1/108.9/83.3KB 都是真音频），而 `req=`（真正进解码）**0 次**。
         * 全部卡在这一行 `lock.lock()` 上，每笔干等 20 秒被判死，一路哑到用户手动重启 App；
         * 重启后同一段 `close`→`req=` 只用 5ms，126 笔零失败。
         *
         * 现在取 4 秒：正常等锁 <100ms（实测 3~20ms），4 秒已是 40 倍余量；真挂死时
         * 4 秒就能自愈（换新锁 + 弃解码器），后面的段立刻恢复，不再整段整段地白等。
         * 代价：极端慢机上偶发一次自愈（多一次换锁），远小于「一哑十几分钟」。
         */
        private const val LOCK_WAIT_TIMEOUT_MS = 12_000L

        /**
         * 12-10 晚复核修（must-fix）：**持锁者已经持了多久**才算「挂死」。
         *
         * 为什么不能只看「我等了多久」：等锁时间 = **前面 N 笔持锁解码的排队总时长**，
         * 不是「挂死」的证据。正常解码+后处理 0.28–1.0 秒/笔，并发上限 8（设置页
         * 「播放并发数」1..8），最坏排队 ≈ 7×1.1s ≈ 7.7 秒。
         * 上一版把等锁超时设 4 秒 ⇒ **健康系统也会被判挂死** ⇒ 触发自愈换锁，
         * 而正在解码那笔仍持有旧共享处理器（sonic/loudness/speed… 都是类字段），
         * 两笔同用一批实例 ⇒ 解码再次永久挂住（正是 KDoc 里记的「两笔并发 flush 互清」）。
         * 表现会是「偶发空音频/断续」甚至再哑一次，与「变快」相反。
         *
         * 现在两个判据必须同时成立才自愈：
         *   ① 我等锁超时（[LOCK_WAIT_TIMEOUT_MS]，12 秒，外层 20 秒内）；
         *   ② 持锁者已经连续持有 ≥ 本值（8 秒）——正常一笔远达不到，只有真挂死才会。
         */
        private const val HOLD_SUSPECT_MS = 8_000L

        /**
         * 12-10 夜：**读流**独立超时相对「设置页请求超时」的让位量（毫秒）。
         *
         * 读流（`ins.readBytes()`）是阻塞读，插件不写字节时无人能打断它——原来只有外层
         * `withActiveTimeout(本笔预算)` 能收场，而那已经到点了，retry/兜底一次都轮不到。
         * 真机两笔 0 字节（19984ms / 19843ms）就是这样白等满 20 秒的。
         * 让出 5 秒后：读流先超时 → 干净失败 → 外层还有余量跑重试/兜底。
         */
        private const val READ_TIMEOUT_RESERVE_MS = 5_000L

        /** 读流超时的下限（毫秒）：设置页超时调得很小时，别把正常慢链路砍死。 */
        private const val MIN_READ_TIMEOUT_MS = 8_000L

        /**
         * 12-11：watchdog 到点 close 之后，`withActiveTimeoutOrNull` 再给的收场余量（毫秒）。
         *
         * close 是**异步唤醒**：`JsBridgeInputStream.close` 只是 notifyAll，被唤醒的
         * `read()` 还要回到 readBytes 循环里再走一轮才能返回。给它一点余量，让
         * 「靠 close 收场」成为常规路径，而不是又落回「外层预算到点才收场」
         * ——后者报出来的预算数字是外层的，排查时会指错方向。
         */
        private const val READ_TIMEOUT_GRACE_MS = 800L

        /**
         * 12-11：读流预算的**绝对下限**（毫秒）。
         *
         * 复核指出取流很慢时（如 12s）「requestTimeout − 取流 − 宽限」会逼近 0，
         * 那时压成 0 或负数等于「一进读流就判死」，把「取流慢」伪装成「读流超时」。
         * 留 1.5s：够缓存命中/极快引擎交音频，又不至于把外层预算顶穿。
         */
        private const val MIN_READ_TIMEOUT_FLOOR_MS = 1_500L

        /**
         * 尾音检测开启时，把成品 PCM 分块交给调用方的大小（字节）。
         * 96KB ＝ 24kHz·16bit·单声道 2 秒；与旧实现「处理器每轮输出一块」的量级同阶，
         * 不改变 SystemTtsService 侧 `audioAvailable` 的分片节奏。
         */
        private const val TAIL_FLUSH_CHUNK_BYTES = 96_000

    }

    /**
     * 这一次请求要不要做尾音检测；要则返回检测参数。
     *
     * 不检测的三类（都是「尾音天生不自然」或「没有尾音」的音频，检测只会误判）：
     *  1. 开关关闭；
     *  2. **流式播放模式**：`streamPlayEnabled` 下是边下边解边播，没有「整段末尾」可判，
     *     强行缓冲等于把流式变成非流式（首句出声延迟会退回到整段合成时长）；
     *  3. **本地音效 / 本地 TTS**（[LocalTtsSource]）：音效本来就是硬切素材，
     *     本地 TTS 的音频不可重合成也无网络截断风险。
     *
     * 另外极短文本（去标点后少于 2 个字，如「哦」「嗯」）不检测：
     * 这类音频全程只占一两个包络窗，规则 2/3 的「贴尾」判据没有统计意义，
     * 而它们本来也没有可感知的尾音。
     */
    private fun tailCheckConfigFor(request: RequestPayload): AudioTailChecker.Config? {
        if (!context.cfg.tailCheckEnabled()) return null
        if (context.cfg.streamPlayEnabled()) return null
        if (request.config.source is LocalTtsSource) return null
        val effectiveChars = request.text.count { it.isLetterOrDigit() }
        if (effectiveChars < 2) return null
        return AudioTailChecker.Config(
            audibleAboveFloorDb = context.cfg.tailCheckAudibleDb(),
            hardCutAboveFloorDb = context.cfg.tailCheckHardCutDb(),
            minDurationMs = context.cfg.tailCheckMinDurationMs(),
        )
    }

    /**
     * 这一次请求要不要做段级响度补偿。
     *
     * 排除条件与 [tailCheckConfigFor] 同源（两者都要「整段成品」才能干活），但**开关互相独立**：
     * 关掉尾音检测不该连带关掉响度补偿，反之亦然（12-22 用户令）。
     *
     * 三类不做：
     *  1. **流式播放**：边下边解边播，根本没有「整段成品」可量；一旦为了补偿去缓冲整段，
     *     流式就退化成整段合成——首句出声延迟会退回整段时长，这是 12-22 复核抓到的回归，
     *     必须由这里挡住（不能只写在文档里）。
     *  2. **本地音效 / 本地 TTS**（[LocalTtsSource]）：音效是固定素材、有自己的设计音量，
     *     本地 TTS 也没有服务端电平抖动，补了就是改素材。
     *  3. **去标点后不足 2 个字的极短句**（「哦」「嗯」）：整段只有一两个包络窗，
     *     语音占比与 RMS 都测不准，补上去容易过冲。
     */
    private fun segmentLoudnessAllowed(request: RequestPayload): Boolean {
        if (!context.cfg.segmentLoudnessEnabled()) return false
        if (context.cfg.streamPlayEnabled()) return false
        if (request.config.source is LocalTtsSource) return false
        return request.text.count { it.isLetterOrDigit() } >= 2
    }

    /**
     * 本段句尾固定静音的毫秒数（12-26 分档）。
     *
     * 本地音效/本地 TTS（[LocalTtsSource]）跳过：那是固定素材，不能给它硬塞尾垫。
     * 其余按 [TailSilenceTier] 的段尾标点分档从设置里取值；返回 0 = 本段不做固定
     * （处理器回退到按原长还原）。
     */
    private fun silenceRestoreTailMs(request: RequestPayload): Int {
        if (request.config.source is LocalTtsSource) return 0
        return TailSilenceTier.fixedMsFor(
            text = request.text,
            sentenceMs = context.cfg.tailFixedSentenceMs(),
            clauseMs = context.cfg.tailFixedClauseMs(),
            noPunctMs = context.cfg.tailFixedNoPunctMs(),
        ).coerceAtLeast(0)
    }

    /**
     * 段级响度拉平（12-22 新增，12-23 改为双向全量）：对整段成品 PCM 就地乘一个**整段常数**增益，
     * 偏小放大、偏大压小，直接拉到目标响度。
     *
     * ## 为什么不是 [SpeakerLoudnessManager] 的活
     * 响度均衡是「按发音人一条固定增益」，对齐的是均值；同一发音人**句间方差**
     * 它结构上补不了（常数乘同一个数不改变方差）。实测磁性俊宇同章 7 句极差 14 dB，
     * 均值却已经对齐（77 段成品中位 -18.3 dB，目标 -17）——差的全是方差。
     * 参数与判据见 [SegmentLoudnessCompensator] 的类注释。
     *
     * ## 为什么放在出口而不是管线里
     * 管线里的增益是**开环**的：采样点在它之前，所以增益不进学习环（12-06 的根因修复）。
     * 本方法在出口，量的是**已经加过固定增益的成品**，直接跟目标比、当场补差值，
     * 因此不需要改学习口径，也不会污染任何已学数据。
     *
     * ## 为什么不加渐变
     * 段内是常数增益、没有跳变；段与段之间本来就是各自独立的 wav。
     * 加淡入反而会把「首采样本为 0」这个特性破坏掉（12-18 结论）。
     */
    private fun applySegmentLoudness(pcm: ByteArray, text: String) {
        val targetDb = context.cfg.loudnessTargetDb()
        val stats = SegmentLoudnessCompensator.compensate(pcm, targetDb)
        // 数字先格式化再插值：正文含 `%` 时对整串 format() 会抛 IllegalFormatException
        val peakPct = "%.0f".format(stats.peak * 100f)
        val voicedPct = "%.0f".format(stats.voicedRatio * 100f)
        val measured = "%.1f".format(stats.measuredDb)
        val target = "%.1f".format(targetDb)
        val tail = if (stats.applied) {
            val applied = "%.1f".format(stats.appliedDb)
            val result = "%.1f".format(stats.resultDb)
            val sign = if (stats.appliedDb >= 0f) "+" else ""
            " 补偿=${sign}${applied}dB → 估算成品=${result}dB"
        } else {
            val reason = stats.skipped.orEmpty()
            " 未补偿($reason)"
        }
        logger.debug {
            "段级响度: 实测=${measured}dB 峰值=${peakPct}% 语音占比=${voicedPct}% " +
                "目标=${target}dB$tail：${text.take(20)}"
        }
    }

    /** 当前持锁方从何时开始持有（ActiveClock；0 = 无人持锁）。见 [HOLD_SUSPECT_MS]。 */
    @Volatile
    private var holdSince: Long = 0L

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
    /**
     * 静音还原（12-26）：Sonic 是整段变速，会把句中停顿与首尾静音垫一起缩放。
     * 本处理器挂在**总线最末端**：句中「连续 ≥250ms 的停顿」按 speed 反算回原长，
     * **段尾静音则按段尾标点分档固定**（12-26 晚用户定：「还是得固定时长，现在间隙太短了」；
     * 默认句末 600ms / 逗号类 320ms / 无标点 260ms，三档都能在设置页调）——
     * 前者的诉求是「语速别改停顿」（用户：「快了静音区也快，慢了一块慢」），
     * 后者的诉求是「气口长度别随音色/引擎飘、也别逗号处断太开」。
     * 口径见 SilenceRateRestoreAudioProcessor 类注释与 [TailSilenceTier]。
     */
    private val silenceRestoreProcessor by lazy {
        com.github.jing332.common.audio.exo.SilenceRateRestoreAudioProcessor()
    }
    /** 本笔管线是否挂了静音还原（只用于段尾诊断日志，不参与处理） */
    @Volatile
    private var silenceRestoreAttached = false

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
        // 阻塞读没有挂起点：外层 withActiveTimeout 到点只把协程标记成已取消，打断不了这次读，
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
            // ===== 12-10 晚取证（只加日志，不改任何行为）=====
            // 真机 12-10 全天 15 笔死在同一形态：插件的 WS 三条消息全发完、`JsBridgeInputStream
            // close` 也打了，但锁内那条 `req=` **永不出现**，一路干等 20 秒外层超时。
            // 11:26:43 / 11:27:06 / 18:01:52 / 18:02:13 都是它，且 18:01 那次是
            // `concurrency=1, segments=1`（单笔、零并发）——已排除并发假设。
            //
            // 卡点只可能在三段之一，这条日志（连同下面 readBytes begin/done）把三段分开：
            //   ① 有 close、无 readBytes begin ⇒ 卡在取流返回前的 handleAudioResult
            //      （URL 下载 / NativeResponse 的 body 流，外层 closeOnCancel 关的是 ins，
            //       关不到真正在读的那条流）；
            //   ② 有 readBytes begin、无 done ⇒ 卡在阻塞读本身（服务器不给完数据）；
            //   ③ 有 done、无 req= ⇒ 卡在 dispatchOrdered（段序闸门排队）。
            // 流类型是关键线索：JsBridgeInputStream 是桥接流（close 能唤醒），
            // 其余（OkHttp body / ByteArrayInputStream）close 唤不醒阻塞读。
            logger.debug { "fetch stream: kind=${ins.javaClass.simpleName}" }
            // 桥接流的 PCM 格式声明必须在 getAudioStream 包装/读尽前取出(非流式模式会重建流)
            // 12-20：ins 经 LatchedInputStream 保活包装后不再是 JsBridgeInputStream 本体，
            // 直接 as? 取不到 streamStart 的裸 PCM 声明 ⇒ 裸 PCM 走 ExoPlayer 嗅探必报
            // UnrecognizedInputFormatException（BreezeBlue 每句解码失败）。改走沿包装层取。
            val bridgePcmFormat = ins.bridgeStreamFormat()
            val fetched = getAudioStream(ins, request, requestCostMs)
                .onFailure { return Err(it) }
                .value
            val stream = fetched.stream

            // 12-21：统计真正交给播放端的 PCM 字节数。流式播放模式没有
            // ReadAllFromStream 成功事件，成功后用 AudioDelivered 静默事件告诉服务层
            // “该插件有可用音色”，供空音频配置清理的见证闸使用。
            var deliveredBytes = 0
            val countingCallback = PcmAudioDataListener { pcm ->
                if (pcm.remaining() > 0) deliveredBytes += pcm.remaining()
                callback.receive(pcm)
            }

            // 12-20：成功事件必须等解码/后处理真正成功后再发。
            // 旧实现 getAudioStream 读完字节就发 ReadAllFromStream（=「获取成功」），
            // 解码失败时日志页已把这张卡定格成「成功」，随后重试/兜底的行反而散在卡外；
            // 真机 06:18:38 老马那句就是「获取成功 240KB」后连续两次解码失败。
            // 现在只有 processStreamLocked 返回 Ok 才发；失败走 onFailure 的 ErrorEvent。
            // 零字节成功（size=0）照旧发事件：服务层靠它摘在途表（12-06 口径），
            // 只是不落「获取成功」行；流式播放模式旧实现本就不发，这里同样不发。
            fun dispatchSuccess(
                result: Result<Unit, StreamProcessorError>,
            ): Result<Unit, StreamProcessorError> {
                if (result.isOk && fetched.emitSuccess) {
                    dispatchOrdered(
                        NormalEvent.ReadAllFromStream(request, fetched.size, fetched.costMs),
                        request,
                    )
                } else if (result.isOk && deliveredBytes > 0) {
                    dispatchOrdered(
                        NormalEvent.AudioDelivered(request, deliveredBytes),
                        request,
                    )
                }
                return result
            }

            // 先抓住"这一次要用的那把锁"：下面若发生自愈换锁，unlock 必须开同一把
            val lock = processMutex
            val acquired = withActiveTimeoutOrNull(LOCK_WAIT_TIMEOUT_MS) { lock.lock() } != null
            if (acquired) holdSince = ActiveClock.now()
            if (!acquired) {
                // ===== 12-10 晚复核修（must-fix）：先分清「排队久」还是「真挂死」=====
                // 只按「我等了多久」判挂死会误杀健康系统（并发 8 时排队本身就要 7.7 秒）。
                // 只有持锁者已连续持有 ≥ HOLD_SUSPECT_MS 才认定挂死；否则如实报超时、
                // 不自愈、不换锁——换锁会让两笔同用一批共享处理器，反而更容易再挂。
                val heldFor = holdSince.let {
                    if (it <= 0L) -1L else ActiveClock.now() - it
                }
                if (heldFor in 0 until HOLD_SUSPECT_MS) {
                    logger.warn {
                        "等锁 ${LOCK_WAIT_TIMEOUT_MS}ms 超时，但持锁方只持有 ${heldFor}ms" +
                            "（仍在正常解码/排队）→ **不自愈**，本笔如实报超时：" +
                            request.text.take(30)
                    }
                    return Err(
                        StreamProcessorError.HandleError(
                            IllegalStateException(
                                "decode lock busy (waited ${LOCK_WAIT_TIMEOUT_MS}ms, " +
                                    "holder alive ${heldFor}ms)"
                            )
                        )
                    )
                }
                // ===== 12-10 晚：自愈后**当场重试一次解码**，不再「本段放弃」=====
                // 旧版这里直接 return Err ⇒ 音频明明已经在手（上面 getAudioStream 刚读完
                // 字节、还发过「获取成功」行），却整笔判失败 → 切兜底 → 日志上出现
                // 「成功 + 失败 + 兜底成功」三行，用户实报「看着乱七八糟」。
                //
                // 关键事实：自愈发生时 stream 还**没有被消费**（卡在 lock.lock()，
                // processStreamLocked 一次都没进），而 getAudioStream 返回的是
                // ByteArrayInputStream——可以原样再读一遍，重试成本为零，不用重新请求引擎。
                // 所以换完锁/换完解码器就再抢一次：绝大多数情况这一次立刻成功，
                // 日志只剩「成功」+ 一行「已自愈」，不再有互相矛盾的终局。
                logger.error {
                    "解码锁等待超时 ${LOCK_WAIT_TIMEOUT_MS}ms —— 判定持锁方挂死，执行自愈：" +
                        "换新锁 + 重建解码器后**当场重试本笔**（音频已在手，不重新请求引擎）" +
                        "（req=${request.text.take(40)}）"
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
                val retryLock = processMutex
                val retryAcquired =
                    withActiveTimeoutOrNull(LOCK_WAIT_TIMEOUT_MS) { retryLock.lock() } != null
                if (retryAcquired) {
                    holdSince = ActiveClock.now()
                    logger.warn { "自愈后重试解码：已拿到新锁，接着解这一笔（不再判失败）" }
                    val result = try {
                        processStreamLocked(
                            stream = stream,
                            bridgePcmFormat = bridgePcmFormat,
                            request = request,
                            targetSampleRate = targetSampleRate,
                            callback = countingCallback,
                            requestCostMs = requestCostMs,
                            sourceSize = fetched.size,
                            sourceCostMs = fetched.costMs,
                        )
                    } finally {
                        retryLock.unlock()
                        holdSince = 0L
                    }
                    // 解锁后再派发成功事件：事件处理里有日志落盘，别占着全局解码锁做 IO
                    return dispatchSuccess(result)
                }
                // 连新锁都拿不到（极端：自愈期间又有一笔卡死）——仍如实报失败
                logger.error { "自愈后重试仍拿不到解码锁，本笔放弃（req=${request.text.take(40)}）" }
                return Err(
                    StreamProcessorError.HandleError(
                        IllegalStateException(
                            "decode pipeline lock timeout (${LOCK_WAIT_TIMEOUT_MS}ms, retried)"
                        )
                    )
                )
            }
            val result = try {
                processStreamLocked(
                    stream = stream,
                    bridgePcmFormat = bridgePcmFormat,
                    request = request,
                    targetSampleRate = targetSampleRate,
                    callback = countingCallback,
                    requestCostMs = requestCostMs,
                    sourceSize = fetched.size,
                    sourceCostMs = fetched.costMs,
                )
            } finally {
                // 解的一定是上面锁住的那把：自愈换锁后 processMutex 已不是它，不能解新的
                lock.unlock()
                holdSince = 0L
            }
            // 解锁后再派发成功事件：事件处理里有日志落盘，别占着全局解码锁做 IO
            return dispatchSuccess(result)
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
        // 取流阶段原始字节数与耗时：仅尾音打回时用于还原「获取成功」日志
        sourceSize: Int = 0,
        sourceCostMs: Long = 0,
    ): Result<Unit, StreamProcessorError> {
        val config = request.config
        logger.debug {
            "req=${request.text}, sampleRate=${config.audioFormat.sampleRate}, targetSampleRate=${targetSampleRate}"
        }


        // ===== 12-21 尾音检测 =====
        // 开启时先把「原始解码 PCM」（判尾音用，与 U阅 同口径：必须在变速/去静音之前量）
        // 和「处理后的成品 PCM」（合格才交给调用方）各自缓冲起来。
        // 不合格就整次丢弃、不写任何缓存，由 AbstractMixSynthesizer 同音色打回重合成。
        //
        // ===== 12-22 段级响度拉平（12-23 改为双向全量）=====
        // 成品 PCM 还需要在同一次缓冲里再做一次「段级」增益：按发音人一条固定增益
        // 只能对齐均值、对不齐方差（磁性俊宇同章 7 句极差 14 dB，见 SegmentLoudnessCompensator）。
        // 两件事共用同一个 `pendingOutput` 缓冲，所以缓冲条件改成「两者任一需要」——
        // 关掉尾音检测也不应连带关掉响度补偿，反之亦然。
        val tailCheckCfg = tailCheckConfigFor(request)
        val tailCheckActive = tailCheckCfg != null
        val segmentLoudnessActive = segmentLoudnessAllowed(request)
        val rawTailBuffer = if (tailCheckActive) ByteArrayOutputStream() else null
        val pendingOutput = if (tailCheckActive || segmentLoudnessActive) ByteArrayOutputStream() else null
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
            fun ensurePipeline(attachSampler: Boolean = false, attachSpeedSampler: Boolean = false) {
                if (processor != null) return
                val needsSonic = effectiveSpeed != 1f || effectiveVolume != 1f || effectivePitch != 1f
                // 只有真的改了语速才需要还原静音长度（纯音量/音高变化不动时长）
                val needsSilenceRestore = effectiveSpeed != 1f
                // 句尾固定静音（12-26 分档）：按段尾标点选档；本地音效/本地 TTS 跳过（固定素材不动）。
                // 即使本笔没变速，也要挂处理器去截/补段尾垫（处理器在 speed==1 且 tailFixedMs>0 时会
                // 走分类路径、只改段尾，句中停顿原样透传）。
                val tailFixMs = silenceRestoreTailMs(request)
                val needsTailFix = tailFixMs > 0
                // 供段尾诊断日志判断「本笔到底挂没挂静音还原」，避免读到上一笔残留的计数
                silenceRestoreAttached = needsSilenceRestore || needsTailFix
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
                    // ↓ 静音还原：**必须在 Sonic 与响度采集之后**（要还原的是 Sonic 变速后的长度，
                    //   且不能扰动响度学习的电平统计）；放在重采样前，避免与采样率变换交叉。
                    //   类注释见 SilenceRateRestoreAudioProcessor。
                    if (needsSilenceRestore || needsTailFix) silenceRestoreProcessor else null,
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
                // 静音还原倍率与 Sonic 同源：还原后长度 = Sonic 输出长度 × effectiveSpeed；
                // 段尾固定时长按本段段尾标点分档给值（0 = 本笔不做固定）。
                if (needsSilenceRestore || needsTailFix) silenceRestoreProcessor.apply {
                    speed = effectiveSpeed
                    this.tailFixedMs = tailFixMs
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


            /**
             * 把一块成品音频交给调用方。
             * ⚠️ [out] 会被读空（`toByteArray()` 推进 position），与改动前 `callback.receive(p.output)`
             * 的消费语义一致。
             */
            fun emit(out: ByteBuffer) {
                val bytes = out.toByteArray()
                if (pendingOutput != null) {
                    // 成品先攒着（尾音检测 / 段级响度补偿任一开启都会走到这）：
                    // 尾音检测通过后按 [TAIL_FLUSH_CHUNK_BYTES]（96KB，偶数、必落在样本边界）
                    // **分块**交给调用方——不是一次性 receive，为的是不改变
                    // SystemTtsService 侧 audioAvailable 的分片节奏；不合格时整次丢弃
                    // （调用方收到 TailAbrupt 后走重合成），避免半截音频先写进 U阅 的临时文件。
                    // 段级响度补偿同样要求整段：先量完本段响度、再统一施加增益。
                    if (bytes.isNotEmpty()) pendingOutput.write(bytes)
                    return
                }
                if (bytes.isEmpty()) {
                    callback.receive(ByteBuffer.wrap(bytes))
                    return
                }
                callback.receive(ByteBuffer.wrap(bytes))
            }

            fun handle(pcm: ByteBuffer?) {
                // 尾音检测采集原始解码 PCM（在任何处理管线之前）。duplicate 不影响主链路消费。
                if (rawTailBuffer != null && pcm != null) {
                    val dup = pcm.duplicate()
                    val len = dup.remaining()
                    if (len > 0) {
                        val arr = ByteArray(len)
                        dup.get(arr)
                        rawTailBuffer.write(arr)
                    }
                }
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
                // 静音还原诊断（12-26）：本笔有几段 ≥250ms 的句中停顿被还原成原长、共缩短多少秒；
                // tail= 是段尾相对该档固定值的改动量（正 = 砍掉的多余尾垫，负 = 补长）。
                // 挂了还原就都打一行，便于核对「句中停顿不跟语速、句尾按标点固定」是否生效。
                silenceRestoreProcessor.let { restore ->
                    if (silenceRestoreAttached) {
                        logger.debug {
                            "静音还原: runs=${restore.restoredRuns} 还原=%.2fs tail=%+dms fix=%dms speed=%.3f".format(
                                restore.restoredSeconds,
                                restore.tailDeltaMs,
                                restore.tailFixedMs,
                                restore.speed,
                            )
                        }
                    }
                }
            } catch (e: ExoPlaybackException) {
                logger.error(e) { "streaming error" }
                return if (e.type == ExoPlaybackException.TYPE_SOURCE)
                    Err(StreamProcessorError.AudioSource(e.rootCause))
                else
                    Err(StreamProcessorError.AudioDecoding(e))
            }

            // ===== 尾音检测（在响度/语速学习之前）=====
            // 不合格：丢弃本次成品 PCM，返回 TailAbrupt 交给合成器打回重试；
            // 合格：把缓冲的成品按块发给调用方（与未开启时的输出内容一致）。
            //
            // ⚠️ 12-22 顺序定死「先判尾音、后做段级响度补偿」：
            //   ① 尾音用 rawTailBuffer 判定，与成品是否补偿过无关；
            //   ② 不合格时 TailAbrupt 里带的 pcm 是**未补偿**的成品——它真正的用途是
            //      「打回用尽后的兜底音频」（见 AbstractMixSynthesizer 的 bestTailPcm），
            //      保持与 12-21 完全一致的语义，别让补偿值混进兜底链路。
            if (pendingOutput != null) {
                val output = pendingOutput.toByteArray()
                if (tailCheckActive && tailCheckCfg != null && rawTailBuffer != null) {
                    val raw = rawTailBuffer.toByteArray()
                    val result = AudioTailChecker.check(raw, inputSampleRate, inputChannelCount, tailCheckCfg)
                    if (result.abrupt && output.isNotEmpty()) {
                        // ⚠️ 数字先格式化再插值：正文里若含 `%`，对拼接后的整串调 `format()` 会抛
                        // IllegalFormatException（小说正文出现百分号并不罕见）。
                        val tailLvl = "%.1f".format(result.tailLevelDb)
                        logger.warn {
                            "尾音检测不合格（reason=${result.reason}, 末尾电平=${tailLvl}dBFS, " +
                                "时长=${result.durationMs}ms, 输出=${output.size}B）：${request.text.take(30)}"
                        }
                        // 丢弃本次的响度/语速采样，避免被拒的音频污染学习值
                        if (samplerAttached) loudnessSamplingProcessor.resetStats()
                        if (needsSpeedAnalysis) speedSamplingProcessor.resetStats()
                        return Err(
                            StreamProcessorError.TailAbrupt(
                                tailLevelDb = result.tailLevelDb,
                                reason = result.reason,
                                pcm = output,
                                sourceSize = sourceSize,
                                costMs = sourceCostMs,
                            )
                        )
                    }
                    run {
                        val tailLvl = "%.1f".format(result.tailLevelDb)
                        logger.debug {
                            "尾音检测通过（reason=${result.reason}, 末尾电平=${tailLvl}dBFS, " +
                                "时长=${result.durationMs}ms）：${request.text.take(30)}"
                        }
                    }
                }

                // ===== 12-22 段级响度拉平（12-23 改为双向全量，就地改写 output）=====
                if (segmentLoudnessActive && output.isNotEmpty()) {
                    applySegmentLoudness(output, request.text)
                }

                if (output.isEmpty()) {
                    callback.receive(ByteBuffer.wrap(output))
                } else {
                    var off = 0
                    while (off < output.size) {
                        val len = minOf(TAIL_FLUSH_CHUNK_BYTES, output.size - off)
                        callback.receive(ByteBuffer.wrap(output, off, len))
                        off += len
                    }
                }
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

            // 记录语速：字数 / 首尾跨度时长（秒）。
            // 字数取本段请求文本的有效字数（去空白与标点），跨度由前端采样器统计，
            // 用**原始解码采样率**换算——采样器在最前端（Sonic 之前），此时尚未重采样。
            // 12-26（schema 10）：分母换回**首尾跨度**（扣首尾静音垫、含句中真实停顿），
            // 使分母口径与「含停顿的听感节奏」一致，不再用标点数估算停顿。
            if (needsSpeedAnalysis) {
                val chars = SpeedText.countEffectiveChars(request.text)
                val pauseMarks = SpeedText.countPauseMarks(request.text)
                // 12-26（schema 11）：跨度里再剔掉句中异常长静音（卡顿/插件长空白），
                // 否则长静音会把 cps 压低、把拉平倍率顶高（柔小雅曾被推到 1.39）。
                val span = speedSamplingProcessor.spanInfo(inputSampleRate)
                SpeakerSpeedManager.recordMeasured(
                    config = config,
                    chars = chars,
                    spanSeconds = span.spanSeconds,
                    pauseMarks = pauseMarks,
                    longGapSeconds = span.longGapSeconds,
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
     * ===== 12-11（用户令「所有卡都要这样，只要是需要出结果的卡」）=====
     * **改为直发**：与 `AbstractMixSynthesizer.event` 同一决定（那边有完整取证）。
     * 成功子行（ReadAllFromStream）原来要走闸门等该段按序回填，于是「1.5 秒就合成完的
     * 一句话」其成功卡会被压到整批结束才出现（真机 01:21:01.799，比真实成功晚 22 秒）。
     * 用户要的是卡出现时机真实、结果到了就换丸，因此这里不再经过闸门。
     *
     * [request] 形参保留：调用点仍用「属于哪一段」表达语义，恢复闸门时无需改调用链。
     */
    private fun dispatchOrdered(event: NormalEvent, request: RequestPayload) {
        context.event?.dispatch(event)
    }

    /**
     * 12-20：取流结果附带字节数与耗时，供解码成功后补发「获取成功」事件。
     * 流式播放模式不在此处读尽字节（size=0），与旧行为一致：不发成功事件。
     */
    private data class FetchedStream(
        val stream: InputStream,
        val size: Int,
        val costMs: Long,
        val emitSuccess: Boolean,
    )

    private suspend fun getAudioStream(
        ins: InputStream,
        request: RequestPayload,
        requestCostMs: Long = 0,
    ): Result<FetchedStream, StreamProcessorError> = if (context.cfg.streamPlayEnabled()) {
        dispatchOrdered(NormalEvent.HandleStream(request), request)
        Ok(FetchedStream(ins, 0, 0, emitSuccess = false))
    } else {
        try {
            ins.use {
                // 12-10 晚取证：begin 有、done 没有 = 卡在阻塞读本身（见 processStream 里的判据说明）。
                // 这两行只在非流式模式打，量很小（每笔两条），不影响日志体积判断。
                logger.debug { "readBytes begin: kind=${ins.javaClass.simpleName}" }
                // ===== 12-10 夜（用户实报「等满 20 秒才失败，白等一次重试」）=====
                // 读流原来**没有任何独立超时**：`ins.readBytes()` 是阻塞读，
                // 插件不写字节就一直挂着，唯一能打断它的是外层 `withActiveTimeout(fetchBudgetMs)`。
                // 而外层判的是「本笔总预算」（设置页 20s），到点直接整笔判死 ⇒
                // retry()/兜底分支还没轮到就被取消。真机铁证（12-10 23:16 场次两笔）：
                //   readBytes done: size=0, cost=19984ms   ← 等了整整 20 秒，一个字节都没来
                //   readBytes done: size=0, cost=19843ms
                // 两笔都是「插件侧不产出」，却各自白烧 20 秒，随后才切兜底。
                //
                // 现在给读流单独一层更短的超时：它先到点、干净地关流返回失败，
                // 于是外层还有余量去跑 retry/兜底（这正是 a40ce8f6 给引擎侧让 5s 的同一思路，
                // 只是那次让的是 JS 调用，让不到这个阻塞读上）。
                // 取值：设置页超时 − 5s（默认 20s ⇒ 15s），下限 8s。
                // 实测背书（本文件上方注释记录的 148 笔成功读流）：最长 5780ms、中位 1339ms，
                // 15s 是 2.6 倍余量；下限 8s 也仍有 1.4 倍。
                //
                // ===== 12-11（用户实报「12110050 装了还是白等 20 秒」）=====
                // 上面那道「独立超时」**在真机上等于没生效**，取证如下：
                //   · 全份 debug.log 里没有一条 `readBytes 超时 15000ms`；
                //   · 抛出来的仍是外层那份 `Timed out waiting for 19982 ms`。
                // 成因是本文件 12-09 那条注释自己写过的：**阻塞读没有挂起点**。
                // `withActiveTimeoutOrNull(N) { it.readBytes() }` 到点只是给协程打上「已取消」，
                // 打断不了正卡在 `read()` 里的线程；协程要等 `read()` 自己返回才能看到取消。
                // 而插件这个 JsBridgeInputStream 的上游不写字节，`read()` 就永不返回
                // ⇒ 15s 那层的取消永远没有落点，一路耗到外层 20s 才由**关流**收场，
                // 报出来的自然还是外层的预算数字。
                //
                // 正确形态（与 processStream 里 `closeOnCancel` 同一套）：**到点主动 close 底层流**。
                // close 会唤醒阻塞中的 `read()`（JsBridgeInputStream.close 里 notifyAll），
                // 于是 15s 真的先到、本笔干净地判「读流超时」失败，外层还剩 5s 去跑 retry/兜底。
                // 只 close 不依赖取消投递，也不碰内部 API。
                // ===== 12-11 复核修（must-fix）：读流预算必须**随取流耗时收缩** =====
                // 复核指出：外层本笔预算是 `attemptBudgetMs − 已用`，而「已用」包含**取流**那段
                // （requestCostMs）。取流一旦超过 5s，`requestTimeout − 5s = 15s` 就**晚于**外层
                // 剩余量，watchdog 根本到不了点 ⇒ 又回到「外层 20s 收场、报外层预算数字」，
                // 12-11 要修的日志口径在最坏情形下原样复现；且每笔烧满 20s 时
                // 3 笔 × 20s + 2 次重试延迟 = 62s > 段闸 60s ⇒ **兜底那一次被掐掉**。
                //
                // 修法：把读流预算夹到「本笔剩余」以内——
                //   · 上界1：requestTimeout − 5s（默认 15s，给重试/兜底让位）；
                //   · 上界2：requestTimeout − 取流耗时 − 宽限 − 200ms（保证内层先到点）。
                // 取流 0s ⇒ 15s；取流 6s ⇒ 13.0s；取流 12s ⇒ 7.0s（下限 1.5s 兜住极端）。
                // 用 requestTimeout 当「本笔预算」的代理是**保守**的：长句时
                // attemptBudgetMs 会比它更大（3s+250ms/字），代理只会让内层更早到点，
                // 不会晚于外层——正是我们要的方向。
                // 12-11（复核 P1 修）：本笔预算必须与主链路**同一个公式**。
                // 原来这里直接拿 `request.params.requestTimeout`（＝设置值 20s）当代理，
                // 而主链路已按字数放宽到 26–38.5s ⇒ 两处口径分家：取流花掉 18.8s 时
                // 这里只剩 1s、被夹到 1.5s 地板，一个字节没等到就判死
                //（12-11 18:20:29 那条「源错误 read timeout 1500ms」）。
                // 现在两侧都走 com.github.jing332.tts.synthesizer.AttemptBudget。
                val attemptMs = com.github.jing332.tts.synthesizer.AttemptBudget
                    .of(request.params.requestTimeout, request.text.length)
                val readBudgetMs = minOf(
                    (attemptMs - READ_TIMEOUT_RESERVE_MS)
                        .coerceAtLeast(MIN_READ_TIMEOUT_MS),
                    (attemptMs - requestCostMs
                        - READ_TIMEOUT_GRACE_MS - 200L)
                        .coerceAtLeast(MIN_READ_TIMEOUT_FLOOR_MS),
                )
                var readResult: ByteArray? = null
                // ===== 12-11 复核修：两个 AtomicBoolean 换成**状态机**，消除误杀窗口 =====
                // 复核指出原写法缺互斥：watchdog 一旦通过 `if (!readDone.get())` 就没有
                // 「再复查并撤回」的路径，恰好在 15.000s 边缘读完的那笔，误杀与否取决于
                // 两个线程谁先跑那两条指令。
                // 现在用 CAS 让「认领超时」与「标记读完」互斥，谁先成功谁算数：
                //   0 = 读中，1 = 已认领超时（watchdog 赢），2 = 已读完（读者赢）
                val READ_READING = 0
                val READ_TIMEOUT_CLAIMED = 1
                val READ_FINISHED = 2
                val readState = java.util.concurrent.atomic.AtomicInteger(READ_READING)
                // 12-15：改 ActiveClock 计时——原来用 measureTimeMillis（墙钟），
                // 读流期间撞进程冻结会把「获取成功 · X.Xs」印成几千秒，
                // 与「冻结不计入」的口径冲突（用户已经为 5699s 报过一次）。
                val costStartMs = ActiveClock.now()
                val cost = run {
                    // watchdog：到点**先 close 底层流**（唯一能打断阻塞读的手段），再置状态。
                    // UNDISPATCHED：起协程的那一刻就进 block，保证 delay 已真正挂上。
                    val watchdog =
                        CoroutineScope(coroutineContext).launch(start = CoroutineStart.UNDISPATCHED) {
                            delayActive(readBudgetMs)
                            // CAS 失败 = 读已经先读完 ⇒ 到点也不算超时，绝不误杀
                            if (readState.compareAndSet(READ_READING, READ_TIMEOUT_CLAIMED)) {
                                // close 幂等（ins.use 收尾还会再关一次），这里只负责叫醒
                                // 卡在 read() 里的线程；上游不写字节时它会一直等下去。
                                runCatching { ins.close() }
                            }
                        }
                    // 自己打断时抛出的异常要单独接住：watchdog 关流会让阻塞中的 read()
                    // 抛 IOException("stream closed")，那不是真错误而是我们**主动**打断的，
                    // 必须按「读流超时」报，不能落成一条 readBytes error（会指错方向）。
                    // 但真错误必须原样上抛（否则「插件报错」会被伪装成「读流超时」），
                    // 取消（CancellationException）更要原样上抛——那是用户点停止/破窗在跑。
                    var readError: Throwable? = null
                    try {
                        readResult = withActiveTimeoutOrNull(readBudgetMs + READ_TIMEOUT_GRACE_MS) {
                            try {
                                ins.readBytes()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                readError = e
                                null
                            } finally {
                                // 读者赢：若 watchdog 还没认领超时，就把它按死（它随后 CAS 必失败）
                                readState.compareAndSet(READ_READING, READ_FINISHED)
                            }
                        }
                    } finally {
                        // 读完/失败都要撤掉计时器，否则它会在流关掉之后再去 close 一次
                        watchdog.cancel()
                    }
                    // 已认领超时 ⇒ 关流引发的异常属于「我们自己打断」，不当作真错误上抛
                    if (readState.get() != READ_TIMEOUT_CLAIMED) readError?.let { throw it }
                    ActiveClock.now() - costStartMs
                }
                // 判失败：外层 null（取消没落到读上）或 watchdog 已认领超时。
                // ⚠️ 不能只判 null：watchdog 关流后 read() 会返回 -1，readBytes 可能正常返回
                // **空数组甚至半截数据** ⇒ 会被当成「读到 0 字节」继续往下走，最后落一条
                // 「获取成功：0 字节」的成功子行——把失败记成成功，正是 12-08 修过的老毛病。
                // 到点即判死（半截音频比没有更糟：会念一半就断）。状态机保证「读先完成」的
                // 那笔不会被误杀，所以这里不必再留「刚好读完同时到点」的妥协。
                val bytes = readResult
                if (bytes == null || readState.get() == READ_TIMEOUT_CLAIMED) {
                    // 超时 = 插件在这段时间里一个字节都没给。如实报「读流超时」，
                    // 与「引擎合成慢」区分开——这句话直接指向插件/网络，不是解码问题。
                    //
                    // ⚠️ 这里**不发** ReadAllFromStream：那条事件在服务层的语义是
                    // 「本笔读到了 N 字节」并会落一行「获取成功：0 字节」成功子行，
                    // 而本笔其实要判失败——把失败笔记成成功正是 12-08 修过的老毛病。
                    // 失败由上层 processResult.onFailure → ErrorEvent.ResultProcessor 如实报出。
                    logger.error {
                        "readBytes 超时 ${readBudgetMs}ms（插件未返回任何数据）: " +
                            request.text.take(30)
                    }
                    return Err(
                        StreamProcessorError.AudioSource(
                            java.io.IOException(
                                "read timeout ${readBudgetMs}ms (plugin returned no data)"
                            )
                        )
                    )
                }
                logger.debug { "readBytes done: size=${bytes.size}, cost=${cost}ms" }
                // 请求段(插件内部下载) + 读流段(body下载) 相加：
                // ByteArray型插件前段为主、流式插件后段为主，两种形态都得到完整真实耗时。
                // 12-20：这里只返回数据，成功事件等解码/后处理返回 Ok 后再发（见 processStream）。
                Ok(
                    FetchedStream(
                        ByteArrayInputStream(bytes),
                        bytes.size,
                        requestCostMs + cost,
                        // 12-23：命中分笔缓存时本笔没请求过引擎，连「请求音频」主行都没发，
                        // 这里再落一条「获取成功」就成了无主裸行（11-16 用户实报过）。
                        // 改成走 AudioDelivered（静默事件），服务层照旧收尾，只是不落行。
                        emitSuccess = !request.fromCache,
                    )
                )
            }
        } catch (e: CancellationException) {
            // 12-20：用户停止/翻页/破窗的取消不是失败——内层已原样上抛，这里不能再被
            // 外层 catch(Exception) 接住打成 ERROR「readBytes error」（会多出 3 条假失败）。
            throw e
        } catch (e: Exception) {
            logger.error(e) { "readBytes error" }
            Err(StreamProcessorError.AudioSource(e.cause ?: e))
        }
    }

    override suspend fun destroy() {
        _decoder?.destroy()
        _decoder = null
    }


}
