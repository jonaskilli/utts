package com.github.jing332.common.audio.exo

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 静音不随语速缩放（12-26 新增，配合语速拉平）
 *
 * ## 要解决什么（用户 12-26 原话）
 *
 * 「快了静音区也快，慢了一块慢」——Sonic 是**整段**变速：一个被压慢到 0.71 倍的声音，
 * 连它句尾那 0.3s 的静音垫也一起被拉长到 0.42s，句间气口整体发胀；反过来被推快的音色，
 * 气口又被一起压短。结果就是「静音区跟着语速走」，节奏被两端一起放大。
 *
 * 语速应当只改变**说话本身**的长度，静音（换气、逗号停顿、句尾垫）应保持原长：
 * 人说话快慢不同，但「停一下」的实际时长不会跟着变 40%。
 *
 * ## 做法（放在 Sonic 之后，只改静音段长度）
 *
 * 1. 按 20ms 切帧、算 RMS，用「相对峰值 −30dB + 绝对地板」判语音/静音（与语速采样器同口径）；
 * 2. 连续静音达到 [MIN_RUN_MS]（250ms，明显长于辅音闭塞与字间连读）才算「一段停顿」；
 * 3. **句中停顿**还原为 **原长**：`新长度 = 当前长度 × speed`（speed<1 是压慢，还原后变短；
 *    >1 是推快，还原后变长），内容用数字静音（全 0）填充——这类停顿本来就是 TTS 垫的空白，
 *    换成纯 0 不会有任何可闻差异（底噪在门限以下）；
 * 4. **句尾静音固定为调用方给的 [tailFixedMs]**（12-26 二次定口径，用户：「还是得固定时长」）：
 *    引擎给的尾垫长短不一（200ms~1s），按「原长」还原会让句间气口随音色/引擎漏出来——
 *    同一个气口，快音色听到 0.38s、慢音色听到 0.46s。段尾改成直接截/补成同一个墙钟时长，
 *    与语速、引擎都无关。调用方按段尾标点分三档给值（句末 / 逗号 / 无标点，设置页可调）；
 *    [tailFixedMs] <= 0 表示本档关闭固定，回退到「按原长还原」。
 *    唯一例外：尾段里**真有可闻内容**（音效余韵、气声尾，帧峰值达到 [FLOOR_RMS]）时原样保留，
 *    绝不截断；
 * 5. 其余字节（发声段、<250ms 的短间隙）**原样透传**，一个字节都不改。
 *
 * ## 为什么句尾取固定值（12-26 晚，用户实测反馈）
 *
 * 「还原成原长」上线后句间气口明显偏短：真机那个音色被拉平到 0.77 倍，过去 Sonic 会把
 * 约 0.46s 的尾垫一起拉成 0.60s，还原后只剩 0.46s。固定成设置值且按标点分档（句末默认
 * 600ms、逗号 320ms、无标点 260ms），既回到听惯的气口，又不让逗号处断得过开；对所有音色
 * 一致——这才是「固定时长」：气口不再跟着语速、也不再跟着引擎走。
 *
 * 需要更长气口时用设置里的「段间停顿」（固定墙钟，插在合成层，不经过本处理器，可叠加）。
 *
 * ## 位置与顺序
 *
 * 处理链：`降混 → 语速采样 → 静音跳过 → Sonic → 响度采集 → 响度增益 → 总音量 → [本处理器] → 重采样`
 *
 * - **必须在 Sonic 之后**：它要还原的是 Sonic 变速后的静音长度；
 * - **必须在响度采集之后**：响度学习量的是 Sonic 出口的真实电平，不能被这里插入的静音影响；
 * - 在「本笔实际有变速」（effectiveSpeed != 1）或「本段有固定句尾时长」（tailFixedMs > 0）时
 *   才挂进管线；两者都没有时零开销（本地音效/本地 TTS 不挂）。
 *
 * ## 为什么不直接让 Sonic 只处理发声段
 *
 * Sonic 是流式的（内部有 0.5s 级的输入/输出缓冲），中途把静音从输入里摘出去会让它输出的
 * 时序与输入错位——那正是 12-07~12-10 段首重复、段尾砍断一类事故的温床。
 * 本处理器只在**输出侧**改静音段长度，不碰 Sonic 的输入流，也就不会打乱它的时序。
 */
@OptIn(UnstableApi::class)
class SilenceRateRestoreAudioProcessor : BaseAudioProcessor() {

    /**
     * 本笔施加在发声上的语速倍率（1.0 = 不变速；<1 压慢，>1 推快）。
     * 由调用方在 `configure` 之后、`queueInput` 之前设置。
     */
    @Volatile
    var speed: Float = 1f

    /**
     * 本笔段尾固定静音（毫秒），由调用方按段尾标点分档给值（12-26 二次定口径）。
     *
     * `<= 0` = 本笔不做固定（例如本地音效/本地 TTS，或设置里把该档调到 0）：
     * 有变速时回退到「按原长还原」，不变速时整笔纯透传。
     */
    @Volatile
    var tailFixedMs: Int = 0

    /** 本笔还原的停顿段数（仅诊断用，段首复位） */
    @Volatile
    var restoredRuns: Int = 0
        private set

    /** 本笔还原掉的静音总秒数（正 = 静音被缩短回原长） */
    @Volatile
    var restoredSeconds: Float = 0f
        private set

    /** 本笔段尾静音相对「固定值」被改动的毫秒数（正 = 砍掉的多余尾垫，负 = 补长，仅诊断） */
    @Volatile
    var tailDeltaMs: Int = 0
        private set

    private var sampleRate = 24_000
    private var channels = 1
    private var samplesPerFrame = 480
    private var bytesPerFrame = 960

    private var peakRms = 0f
    /** 本笔是否出现过任何一帧「发声」（复核 12-26：整段都没过门限时绝不能清零） */
    private var anyVoiced = false

    /** 不足一帧的尾巴（跨 queueInput 调用保留，EOS 时原样放出） */
    private val carry = ByteArrayOutputStream()
    /** 当前候选停顿段的原始字节（尚未提交） */
    private val run = ByteArrayOutputStream()
    private var runFrames = 0
    /** 本段停顿里最大的单帧 RMS（判断尾巴是「真静音」还是「有残响/音效尾」） */
    private var runPeakRms = 0f
    /** EOS 时要补发的静音（getOutput 里吐） */
    private var pendingTail: ByteArray? = null

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        sampleRate = inputAudioFormat.sampleRate
        channels = inputAudioFormat.channelCount.coerceAtLeast(1)
        samplesPerFrame = (sampleRate * FRAME_MS / 1000).coerceAtLeast(1)
        bytesPerFrame = samplesPerFrame * 2 * channels
        resetState()
        return inputAudioFormat
    }

    override fun isActive(): Boolean = true

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) {
            replaceOutputBuffer(0).flip()
            return
        }
        // 没变速且不需要固定尾垫就纯透传：不做任何分类，省 CPU 也避免无谓改动
        if (speed == 1f && tailFixedMs <= 0) {
            val passthrough = replaceOutputBuffer(inputBuffer.remaining())
            passthrough.put(inputBuffer)
            inputBuffer.position(inputBuffer.limit())
            passthrough.flip()
            return
        }

        val carryBytes = carry.toByteArray()
        carry.reset()
        val merged = ByteArray(carryBytes.size + inputBuffer.remaining())
        carryBytes.copyInto(merged, 0)
        val bodyOffset = carryBytes.size
        inputBuffer.get(merged, bodyOffset, merged.size - bodyOffset)
        inputBuffer.position(inputBuffer.limit())

        val frameBytes = bytesPerFrame
        val fullFrames = merged.size / frameBytes
        val out = ByteArrayOutputStream(merged.size + bytesPerFrame * 8)
        var off = 0
        for (f in 0 until fullFrames) {
            val rms = frameRms(merged, off, frameBytes)
            peakRms = if (rms > peakRms) rms else peakRms * PEAK_DECAY
            val gate = max(peakRms * GATE_RATIO, FLOOR_RMS)
            if (rms >= gate) {
                anyVoiced = true
                flushRun(out)
                out.write(merged, off, frameBytes)
            } else {
                run.write(merged, off, frameBytes)
                runFrames++
                if (rms > runPeakRms) runPeakRms = rms
            }
            off += frameBytes
        }
        if (off < merged.size) carry.write(merged, off, merged.size - off)

        val bytes = out.toByteArray()
        val outputBuffer = replaceOutputBuffer(bytes.size)
        outputBuffer.put(bytes)
        outputBuffer.flip()
    }

    override fun getOutput(): ByteBuffer {
        val base = super.getOutput()
        if (base !== AudioProcessor.EMPTY_BUFFER) return base
        val tail = pendingTail ?: return AudioProcessor.EMPTY_BUFFER
        pendingTail = null
        val buffer = replaceOutputBuffer(tail.size)
        buffer.put(tail)
        buffer.flip()
        return buffer
    }

    override fun isEnded(): Boolean = super.isEnded() && pendingTail == null

    override fun onQueueEndOfStream() {
        // 段尾（12-26 二次定口径）：尾垫不再按原长还原，而是统一成 [tailFixedMs] 的墙钟静音
        //（值由调用方按段尾标点分档给出；<=0 时回退到按原长还原）。
        //
        // ⚠️ 顺序不能一律「静音在前、残帧在后」：不足一帧的残帧（carry）在流里永远排在
        // 停顿段之后。段尾如果是发声帧收尾（runFrames == 0），残帧就是最后那不到 20ms 的
        // **发声**，必须先于固定尾垫放出，否则那截话会被推到固定静音之后（听着像尾巴丢了）。
        val out = ByteArrayOutputStream()
        if (!anyVoiced) {
            // 12-26 复核修：本笔一帧发声都没识别到（总音量压得很低、插件很轻、或整段就是静音）。
            // 这时若走 flushRun 会把整段当「静音」按 speed 重排成长度并填 0 —— 一听就是整段没声。
            // 原样放出：一字节不动，长度也保持 Sonic 给的。
            val raw = run.toByteArray()
            run.reset()
            runFrames = 0
            runPeakRms = 0f
            if (raw.isNotEmpty()) out.write(raw, 0, raw.size)
            val rest = carry.toByteArray()
            carry.reset()
            if (rest.isNotEmpty()) out.write(rest, 0, rest.size)
        } else if (runFrames == 0) {
            // 以发声收尾：残帧（发声）在前，固定尾垫在后
            val rest = carry.toByteArray()
            carry.reset()
            if (rest.isNotEmpty()) out.write(rest, 0, rest.size)
            writeFixedTail(out)
        } else {
            // 以静音收尾：固定尾垫（丢弃原尾垫字节）在前，残帧（静音）在后
            writeFixedTail(out)
            val rest = carry.toByteArray()
            carry.reset()
            if (rest.isNotEmpty()) out.write(rest, 0, rest.size)
        }
        val bytes = out.toByteArray()
        if (bytes.isNotEmpty()) pendingTail = bytes
        super.onQueueEndOfStream()
    }

    override fun onFlush() {
        super.onFlush()
        resetState()
    }

    private fun resetState() {
        peakRms = 0f
        anyVoiced = false
        carry.reset()
        run.reset()
        runFrames = 0
        runPeakRms = 0f
        pendingTail = null
        restoredRuns = 0
        restoredSeconds = 0f
        tailDeltaMs = 0
    }

    /** 句中停顿结束（后面接语音）：按 [speed] 还原成原长后写进 [out]。 */
    private fun flushRun(out: ByteArrayOutputStream) {
        if (runFrames == 0) return
        val raw = run.toByteArray()
        run.reset()
        val frames = runFrames
        runFrames = 0
        runPeakRms = 0f
        if (frames * FRAME_MS < MIN_RUN_MS || speed == 1f) {
            // 短间隙（字间连读、辅音闭塞）不碰：长度保持 Sonic 给的，避免把正常的语音流切碎。
            // speed == 1f 时也没东西要还原：原样透传，别把门限以下的底噪换成纯 0。
            out.write(raw, 0, raw.size)
            return
        }
        val naturalFrames = (frames * speed).roundToInt().coerceAtLeast(0)
        restoredRuns++
        restoredSeconds += (frames - naturalFrames) * FRAME_MS / 1000f
        if (naturalFrames > 0) out.write(ByteArray(naturalFrames * bytesPerFrame))
    }

    /**
     * 段尾静音：统一成 [tailFixedMs] 的数字静音；<=0 时回退到按 [speed] 还原原长。
     *
     * 例外（12-26 定）：尾段里若有**可闻内容**——音效余韵、气声尾、插件垫的轻音——帧峰值
     * 达到 [FLOOR_RMS] 就原样保留，既不截断也不清零；宁可气口不齐，也不能剪掉声音。
     */
    private fun writeFixedTail(out: ByteArrayOutputStream) {
        if (tailFixedMs <= 0) {
            // 本档关闭固定（本地音效/本地 TTS，或用户调到 0）：保持旧行为（有变速时还原原长）
            flushRun(out)
            return
        }
        val raw = run.toByteArray()
        val frames = runFrames
        val runPeak = runPeakRms
        run.reset()
        runFrames = 0
        runPeakRms = 0f
        if (frames > 0 && runPeak >= FLOOR_RMS) {
            // 尾巴里有真内容：原样放出，长度保持 Sonic 给的
            out.write(raw, 0, raw.size)
            return
        }
        val fixedFrames = (tailFixedMs.toFloat() / FRAME_MS).roundToInt().coerceAtLeast(0)
        out.write(ByteArray(fixedFrames * bytesPerFrame))
        tailDeltaMs = (frames - fixedFrames) * FRAME_MS
    }

    /** 单帧 RMS（20ms 帧，样本按 /32768f 归一化）。 */
    private fun frameRms(buf: ByteArray, off: Int, len: Int): Float {
        var sum = 0.0
        var n = 0
        var i = off
        val end = off + len
        while (i + 1 < end) {
            val lo = buf[i].toInt() and 0xFF
            val hi = buf[i + 1].toInt()
            val v = (((hi shl 8) or lo).toShort()).toInt() / 32768f
            sum += (v * v).toDouble()
            n++
            i += 2
        }
        return if (n > 0) sqrt(sum / n).toFloat() else 0f
    }

    companion object {
        /** 帧长（毫秒） */
        private const val FRAME_MS = 20

        /** 视为停顿的最短连续静音（毫秒）：短于此的间隙属于语音内部，不动 */
        private const val MIN_RUN_MS = 250

        /** 相对峰值门限：−30dB（与语速采样器同口径） */
        private const val GATE_BELOW_PEAK_DB = -30.0
        private val GATE_RATIO = 10.0.pow(GATE_BELOW_PEAK_DB / 20.0).toFloat()

        /** 绝对地板：整段都极轻时不算发声，避免把底噪当语音 */
        private const val FLOOR_RMS = 0.003f

        /** 峰值逐帧衰减系数（0.995 ≈ 半衰期 2.8s） */
        private const val PEAK_DECAY = 0.995f
    }
}
