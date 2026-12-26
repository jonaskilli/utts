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
 * 3. 这段停顿在 Sonic 输出里已经是「原长 ÷ speed」——把它还原为 **原长**：
 *    `新长度 = 当前长度 × speed`（speed<1 是压慢，还原后变短；>1 是推快，还原后变长）；
 * 4. 还原后的内容用数字静音（全 0）填充：这类停顿本来就是 TTS 垫的空白，
 *    换成纯 0 不会有任何可闻差异（底噪在门限以下）；
 * 5. 其余字节（发声段、<250ms 的短间隙）**原样透传**，一个字节都不改。
 *
 * ## 位置与顺序
 *
 * 处理链：`降混 → 语速采样 → 静音跳过 → Sonic → 响度采集 → 响度增益 → 总音量 → [本处理器] → 重采样`
 *
 * - **必须在 Sonic 之后**：它要还原的是 Sonic 变速后的静音长度；
 * - **必须在响度采集之后**：响度学习量的是 Sonic 出口的真实电平，不能被这里插入的静音影响；
 * - 只在「本笔实际有变速」（effectiveSpeed != 1）时才挂进管线，其余时候零开销。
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

    /** 本笔还原的停顿段数（仅诊断用，段首复位） */
    @Volatile
    var restoredRuns: Int = 0
        private set

    /** 本笔还原掉的静音总秒数（正 = 静音被缩短回原长） */
    @Volatile
    var restoredSeconds: Float = 0f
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
        // 没变速就纯透传：不做任何分类，省 CPU 也避免无谓改动
        if (speed == 1f) {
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
            if (isVoicedFrame(merged, off, frameBytes)) {
                anyVoiced = true
                flushRun(out)
                out.write(merged, off, frameBytes)
            } else {
                run.write(merged, off, frameBytes)
                runFrames++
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
        // 段尾：先放还没提交的静音段（还原成原长），再放不足一帧的尾巴。
        // 两者时序上就是「静音在前、残帧在后」——残帧只有在段尾是发声时才存在，
        // 而那时静音段早已被发声帧冲掉，不会出现顺序错乱。
        val out = ByteArrayOutputStream()
        if (!anyVoiced) {
            // 12-26 复核修：本笔一帧发声都没识别到（总音量压得很低、插件很轻、或整段就是静音）。
            // 这时若走 flushRun 会把整段当「静音」按 speed 重排成长度并填 0 —— 一听就是整段没声。
            // 原样放出：一字节不动，长度也保持 Sonic 给的。
            val raw = run.toByteArray()
            run.reset()
            runFrames = 0
            if (raw.isNotEmpty()) out.write(raw, 0, raw.size)
        } else {
            flushRun(out)
        }
        val rest = carry.toByteArray()
        carry.reset()
        if (rest.isNotEmpty()) out.write(rest, 0, rest.size)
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
        pendingTail = null
        restoredRuns = 0
        restoredSeconds = 0f
    }

    /** 一段静音结束（后面接语音，或到 EOS）：按 [speed] 还原长度后写进 [out]。 */
    private fun flushRun(out: ByteArrayOutputStream) {
        if (runFrames == 0) return
        val raw = run.toByteArray()
        run.reset()
        val frames = runFrames
        runFrames = 0
        if (frames * FRAME_MS < MIN_RUN_MS) {
            // 短间隙（字间连读、辅音闭塞）不碰：长度保持 Sonic 给的，避免把正常的语音流切碎
            out.write(raw, 0, raw.size)
            return
        }
        val naturalFrames = (frames * speed).roundToInt().coerceAtLeast(0)
        restoredRuns++
        restoredSeconds += (frames - naturalFrames) * FRAME_MS / 1000f
        if (naturalFrames > 0) out.write(ByteArray(naturalFrames * bytesPerFrame))
    }

    /**
     * 一帧是否算「发声」：20ms 帧 RMS 与「相对峰值 −30dB + 绝对地板」比较。
     * 峰值取历史最大并缓慢衰减（[PEAK_DECAY]/帧），既跟得上音量变化，又不被单个爆点顶死。
     */
    private fun isVoicedFrame(buf: ByteArray, off: Int, len: Int): Boolean {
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
        val rms = if (n > 0) sqrt(sum / n).toFloat() else 0f
        peakRms = if (rms > peakRms) rms else peakRms * PEAK_DECAY
        val gate = max(peakRms * GATE_RATIO, FLOOR_RMS)
        return rms >= gate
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
