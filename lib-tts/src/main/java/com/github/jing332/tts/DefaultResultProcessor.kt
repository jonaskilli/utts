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
import kotlinx.coroutines.sync.withLock
import com.github.jing332.common.audio.exo.SampleRateResampleProcessor
import com.github.jing332.common.utils.rootCause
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
            val effectiveSpeed = speedInfo.speed
            // 诊断行（12-06 二稿）：把「最终施加的语速倍率」与「是否已学到该发音人」打进日志。
            // 一稿缺这行，出现「统一后反而更慢」时只能靠事后反推缓存音频才定位到门限问题。
            logger.debug {
                "speed apply: speaker=${speedInfo.speakerKey} speed=%.3f learned=%s"
                    .format(effectiveSpeed, speedInfo.learned)
            }
            val effectiveVolume = 1f   // 音量改由「响度均衡 + 总音量」接管
            val effectivePitch = 1f    // 音高不再暴露
            val needsLoudness = loudnessInfo.gain != 1f
            // 用户总音量（拉平之后）：1.0 = 不处理，避免无谓的处理器开销
            val outputVolume = SpeakerOutputVolumeManager.currentVolume()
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

            // 记录语速（12-06）：字数 / 语音时长（秒）。
            // 字数取本段请求文本的有效字数（去空白与标点），语音时长由前端采样器统计，
            // 用**原始解码采样率**换算——采样器在最前端，此时尚未重采样。
            if (needsSpeedAnalysis) {
                val chars = countEffectiveChars(request.text)
                val voicedSeconds = speedSamplingProcessor.voicedSeconds(inputSampleRate)
                SpeakerSpeedManager.recordMeasured(
                    config = config,
                    chars = chars,
                    voicedSeconds = voicedSeconds,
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
}
