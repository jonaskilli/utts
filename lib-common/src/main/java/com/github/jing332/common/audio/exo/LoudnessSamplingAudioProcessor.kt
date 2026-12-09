package com.github.jing332.common.audio.exo

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer

/**
 * 响度采样处理器（12-06 新增，响度均衡开环测量的关键件）
 *
 * ## 为什么需要它
 *
 * 响度均衡要「把所有发音人拉到同一个固定响度」，就必须量到**用户手调之后、
 * 均衡增益之前**的响度。这句话里的两个边界都很关键：
 *
 * - **必须在手调之后**：这样用户手调被"吸收"——不管他把音量调成 1.4 还是 0.6，
 *   量到的都是"现在实际有多响"，均衡再把它拉到目标值，出口恒等于目标。
 *   如果量在手调之前，均衡先把原始音频拉到目标、随后再乘用户手调，
 *   结果又参差不齐了（用户手调本就是为了补偿差异）。
 * - **必须在均衡增益之前**：否则量到的是已经加过增益的成品，自己量自己形成
 *   负反馈环，数学上只能补到缺口的 `c/(2c+4)`（学满 32 次也只有 47%），
 *   且用户手调每加 1dB 会被自动吃掉 0.47dB。
 *
 * 旧实现把采集点放在管线**最末端的输出**（`processor.output`），两条都违背，
 * 这是「开了响度均衡还是得全靠手调」的根因。
 *
 * ## 实现方式
 *
 * 纯旁路：不改一个字节，原样透传输入缓冲，同时把样本喂给累加器。
 * 只有需要学习的那一段才启用（由 SpeakerLoudnessManager.needsAnalysis 控制，
 * 前 5 段全采、之后每 8 段采 1 段），其余时候整个处理器不进入管线，零开销。
 *
 * 统计口径与 SpeakerLoudnessManager 内部完全一致（voice gate + active RMS），
 * 避免两处口径漂移。
 */
@OptIn(UnstableApi::class)
class LoudnessSamplingAudioProcessor : BaseAudioProcessor() {

    /** 语音门限：低于此幅值的样本视为静音，不计入 active RMS（与管理器同值） */
    private val voiceGate = 0.012f

    /** 累加器：全段平方和、语音段平方和、峰值、样本计数、语音样本计数 */
    @Volatile
    private var fullSumSquares = 0.0

    @Volatile
    private var activeSumSquares = 0.0

    @Volatile
    private var peak = 0f

    @Volatile
    private var samples = 0L

    @Volatile
    private var activeSamples = 0L

    fun resetStats() {
        synchronized(this) {
            fullSumSquares = 0.0
            activeSumSquares = 0.0
            peak = 0f
            samples = 0L
            activeSamples = 0L
        }
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        return inputAudioFormat
    }

    override fun isActive(): Boolean = true

    /**
     * 纯旁路：先把这一块样本累加进统计，再原样透传给下游。
     * 注意不能改动 inputBuffer 的位置语义（下游还要读），这里用 duplicate() 读副本。
     */
    override fun queueInput(inputBuffer: ByteBuffer) {
        // 空输入必须早退（12-09 真机定因）：短句经 Sonic 变速后首块吐不出样本，
        // 管线把共享的 AudioProcessor.EMPTY_BUFFER 原样送进来；此时本处理器的
        // `buffer` 字段还是同一个 EMPTY_BUFFER 实例，`replaceOutputBuffer(0)`
        // 又把它原样返回 ⇒ 下面的 `output.put(inputBuffer)` 变成「拷到自己」，
        // JDK 会抛 IllegalArgumentException: The source buffer is this buffer
        // ⇒ 整笔解码被当成 ExoPlaybackException，短对白段每次重试都必挂。
        // 空输入本来就没有字节要透传，清空输出即可。
        //
        // ⚠️ 12-10 根因修（「卡卡的」）：这里原先只写 `replaceOutputBuffer(0); return`，
        // **漏了 flip()**，于是 limit 停在 capacity ⇒ 整块旧数据被当有效输出外泄。
        // 机理（media3 1.8.0 字节码已核对）：
        //   BaseAudioProcessor.replaceOutputBuffer(size) 在 `buffer.capacity() >= size`
        //   时不重新分配，而是 `buffer.clear()` —— clear() 令 **limit = capacity**
        //   （不是 size），且 **不擦除旧数据**。空输入时 size=0，所以必定走复用分支。
        //   没有 flip() 就意味着 limit 仍是 capacity，getOutput() 把整块 capacity
        //   交给下一级：开头是上一块语音的残留（重复），尾部是 allocateDirect 的精确零
        //   ⇒ 听感「一段声音被挖掉换成静音」，即用户报的「卡卡的」。
        // 而 AudioProcessingPipeline.processData 在送入 buffer 为空时会传共享的
        // AudioProcessor.EMPTY_BUFFER，所以这条分支**每次空输入都会走到**，不是偶发。
        // 真机指纹完全吻合：零洞长度恒定（1440 样本 @48k = 该块 capacity），起点随机。
        // flip() 后 limit=0，下游拿到空缓冲；顺带 hasRemaining=false，消掉自锁风险。
        if (!inputBuffer.hasRemaining()) {
            replaceOutputBuffer(0).flip()
            return
        }

        val dup = inputBuffer.duplicate()
        accumulate(dup)

        // 原样透传：直接接管输入，输出与输入完全一致
        val output = replaceOutputBuffer(inputBuffer.remaining())
        output.put(inputBuffer)
        inputBuffer.position(inputBuffer.limit())
        output.flip()
    }

    private fun accumulate(buf: ByteBuffer) {
        var fs = fullSumSquares
        var asq = activeSumSquares
        var pk = peak
        var n = samples
        var an = activeSamples
        val limit = MAX_SAMPLES.toLong()
        while (buf.remaining() >= 2 && n < limit) {
            val lo = buf.get().toInt() and 0xFF
            val hi = buf.get().toInt()
            val v = ((hi shl 8) or lo).toShort().toInt() / 32768f
            val abs = if (v < 0f) -v else v
            if (abs > pk) pk = abs
            fs += (v * v).toDouble()
            if (abs >= voiceGate) {
                asq += (v * v).toDouble()
                an++
            }
            n++
        }
        synchronized(this) {
            fullSumSquares = fs
            activeSumSquares = asq
            peak = pk
            samples = n
            activeSamples = an
        }
    }

    /** 语音段 active RMS（线性幅度，0~1）；样本不足或全静音时返回 0 */
    fun activeRms(): Float {
        synchronized(this) {
            val usable = if (activeSamples >= MIN_ACTIVE_SAMPLES) activeSamples else 0L
            if (usable > 0L) return kotlin.math.sqrt(activeSumSquares / usable).toFloat()
            if (samples <= 0L) return 0f
            return kotlin.math.sqrt(fullSumSquares / samples).toFloat()
        }
    }

    /** 全段 RMS（含静音），仅用于兜底判断 */
    fun fullRms(): Float {
        synchronized(this) {
            if (samples <= 0L) return 0f
            return kotlin.math.sqrt(fullSumSquares / samples).toFloat()
        }
    }

    fun peakAmplitude(): Float = peak

    fun sampleCount(): Long = samples

    /**
     * 注意：**不**在 onFlush 里复位累加器。
     *
     * AudioProcessingPipeline.flush() 会在数据流过之后也可能被调用（seek/格式变更等），
     * 若在此清空就会把已累加的样本丢掉。复位时机统一由调用方在**段首**显式
     * [resetStats]（DefaultResultProcessor 在 processStream 开始时调用）。
     */
    override fun onReset() {
        super.onReset()
        resetStats()
    }

    /** 语音活动占比 = 语音样本数 / 总样本数（0~1），与旧统计口径一致 */
    fun voicedRatio(): Float {
        synchronized(this) {
            if (samples <= 0L) return 0f
            return (activeSamples.toFloat() / samples.toFloat()).coerceIn(0f, 1f)
        }
    }

    companion object {
        /** 与 SpeakerLoudnessManager.MIN_ANALYSIS_SAMPLES 一致 */
        private const val MIN_ACTIVE_SAMPLES = 666L

        /** 单段最多统计 30 秒 @32kHz，防止异常长音频吃 CPU */
        private const val MAX_SAMPLES = 960_000
    }
}
