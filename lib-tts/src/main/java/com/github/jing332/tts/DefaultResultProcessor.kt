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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.github.jing332.common.audio.exo.SampleRateResampleProcessor
import com.github.jing332.common.utils.rootCause
import com.github.jing332.tts.error.StreamProcessorError
import com.github.jing332.tts.error.StreamProcessorError.AudioDecoding
import com.github.jing332.tts.speech.plugin.engine.JsBridgeInputStream
import com.github.jing332.tts.speech.plugin.parameterRoute
import com.github.jing332.database.entities.systts.source.PluginTtsSource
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
    }

    private var _decoder: ExoAudioDecoder? = null
    private val mDecoder: ExoAudioDecoder
        get() = _decoder ?: throw IllegalStateException("decoder not init")

    override suspend fun init(context: Context) {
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

    // 11-13 S4 死锁根修：预取并发下 N 个 fetcher 同时进入 processStream，而本类是
    // 进程级单例（MixSynthesizer.global → streamProcessor 单例），内部的
    // ExoAudioDecoder / sonic / skip / loudness 处理器全是共享实例——
    // 两笔 seg 并发解码时 ensurePipeline() 的 flush() 会清掉对方管线内已 queue
    // 的输入与 EOF，双方互相踩踏 → decode 永挂 → channel 不 close →
    // U阅 synthesizeToFile 永等 onDone（日志铁证：10:02:30.692 两笔
    // audio format detected 后 18 分钟零日志，两笔音频均已 SUCCESS 到手）。
    // 并发收益本就集中在网络下载阶段（83KB/s 主导），解码是 CPU 快路径，
    // 串行化只损失毫秒级重叠；此处加锁根除互踩，与回填按序消费天然兼容。
    private val processMutex = Mutex()

    /**
     * @throw [CancellationException]
     */
    @OptIn(UnstableApi::class)
    override suspend fun processStream(
        ins: InputStream,
        request: RequestPayload,
        targetSampleRate: Int,
        callback: PcmAudioDataListener,
        requestCostMs: Long,
    ): Result<Unit, StreamProcessorError> = processMutex.withLock {
        val config = request.config
        logger.debug {
            "req=${request.text}, sampleRate=${config.audioFormat.sampleRate}, targetSampleRate=${targetSampleRate}"
        }

        try {
            // 桥接流的 PCM 格式声明必须在 getAudioStream 包装/读尽前取出(非流式模式会重建流)
            val bridgePcmFormat = (ins as? JsBridgeInputStream)?.streamFormat
            val stream = getAudioStream(ins, request, requestCostMs).onFailure { return Err(it) }.value

            // 响度均衡：始终开启，计算当前发音人的增益
            val loudnessInfo = SpeakerLoudnessManager.infoFor(config)

            val pluginSource = config.source as? PluginTtsSource
            val route = parameterRoute(
                pluginId = pluginSource?.pluginId.orEmpty(),
                legacySpeed = config.pluginHandlesSpeed,
                legacyVolume = config.pluginHandlesVolume,
                legacyPitch = config.pluginHandlesPitch,
            )
            // 接管路由已废除（09-10）：人工已知表已删、库标记恒 false，恒走本机处理；
            // ≤0 视为未设置，按 1.0 处理
            val effectiveSpeed = if (route.pluginSpeed || config.audioParams.speed <= 0f) 1f else config.audioParams.speed
            val effectiveVolume = if (route.pluginVolume || config.audioParams.volume <= 0f) 1f else config.audioParams.volume
            val effectivePitch = if (route.pluginPitch || config.audioParams.pitch <= 0f) 1f else config.audioParams.pitch
            val needsLoudness = loudnessInfo.gain != 1f

            // 真实输入采样率：优先用解码器从音频头探测的值（mp3/wav 等自描述格式）。
            // 配置采样率对多采样率音源（如本地音效，各音频文件速率不同）和占位导入值（jread 写 16000）天然不准，
            // 统一以音频头为准；裸 PCM 无头可读，回退配置值（此时配置值是唯一事实）
            var inputSampleRate = config.audioFormat.sampleRate
            // 真实声道数：音频头探测（立体声音源按单声道消费时长会翻倍，表现为慢速）
            var inputChannelCount = 1

            // 管线推迟到拿到真实输入采样率后再装配（解码路径在首段 PCM 输出前就会回调真实格式）
            var processor: AudioProcessingPipeline? = null
            fun ensurePipeline(attachSampler: Boolean = false) {
                if (processor != null) return
                val needsSonic = effectiveSpeed != 1f || effectiveVolume != 1f || effectivePitch != 1f
                // 注意：Sonic 的 rate 是"变速变调"参数（时长与音调一起变），不能拿来当重采样器——
                // 采样率转换交给末尾的线性插值重采样器（时长音调不变），否则语速/音调错误
                // 多声道音源先降混为单声道（向系统声明的是单声道），其余处理器只处理单声道
                //
                // 采集点位置（12-06 关键）：必须夹在 Sonic（用户手调）之后、
                // LoudnessAudioProcessor（自动增益）之前——理由见上面 handle() 前的注释。
                val pipelines = listOf(
                    if (inputChannelCount > 1) DownmixAudioProcessor() else null,
                    if (context.cfg.silenceSkipEnabled()) skipAudioProcessor else null,
                    if (needsSonic) sonicAudioProcessor else null,
                    // ↓ 开环采集点：量「手调之后、增益之前」的真实响度
                    if (attachSampler) loudnessSamplingProcessor else null,
                    if (needsLoudness) loudnessAudioProcessor else null,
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

                if (needsLoudness) {
                    loudnessAudioProcessor.setGain(loudnessInfo.gain)
                }

                p.flush()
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

            fun handle(pcm: ByteBuffer?) {
                val attachSampler = needsLoudnessAnalysis && !samplerAttached
                if (attachSampler) samplerAttached = true
                if (attachSampler) {
                    // 采样器只在需要学习的这一段入管线，其余时候零开销
                    ensurePipeline(attachSampler = true)
                } else {
                    ensurePipeline()
                }
                val p = processor
                if (p == null) {
                    if (pcm != null) callback.receive(pcm)
                    return
                }

                if (pcm == null) {
                    p.queueEndOfStream()
                    callback.receive(p.output)
                } else {
                    while (pcm.hasRemaining()) {
                        p.queueInput(pcm)
                        callback.receive(p.output)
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
}
