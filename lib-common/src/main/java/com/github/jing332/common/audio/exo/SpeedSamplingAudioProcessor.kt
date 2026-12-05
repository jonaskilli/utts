package com.github.jing332.common.audio.exo

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer

/**
 * 语速测量采样处理器（12-06 新增，语速均衡的关键件）
 *
 * ## 它量什么
 *
 * 纯旁路，统计这一段 PCM 里**语音部分的样本数**，供上层除以采样率得到「语音时长」，
 * 再配合文本字数算出「字/秒」。
 *
 * ## 为什么必须要它、而不是直接用音频总时长
 *
 * TTS 输出普遍带首尾静音垫（尤其插件链路，实测有明显留白）。若直接用
 * `总样本数 / 采样率` 当分母，静音也被算进"说话时间"，所有人都被算得更慢，
 * 且静音长度因引擎而异 —— 会把本来语速相同的两个发音人拉开差距。
 * 所以必须只数**语音样本**，与响度均衡用同一套 voice gate 口径（[VOICE_GATE]）。
 *
 * ## 为什么放在管线最前端（解码输出处）
 *
 * 语速测量要的是「这个发音人本身说得多快」。放在一切处理之前，测到的就是引擎原始输出：
 * - 天然开环：下游不论施加多大 Sonic 变速，都不可能反过来影响这个测量值，
 *   不存在响度那套「自己量自己」的负反馈问题。
 * - 语义清楚：测的是"发音人基准语速"，而不是"叠加了用户手调之后的语速"——
 *   后者会把用户的总调节也学进去，形成自我抵消。
 *
 * ## 开销
 *
 * 只在需要测量的段进入管线（由 SpeakerSpeedManager.needsAnalysis 控制，
 * 前 5 段全测、之后每 8 段测 1 段），其余时候零开销。累加也是纯整数运算。
 */
@OptIn(UnstableApi::class)
class SpeedSamplingAudioProcessor : BaseAudioProcessor() {

    /** 语音门限：低于此幅值视为静音，不计入语音时长（与响度均衡同口径） */
    private val voiceGate = 0.012f

    /** 语音样本计数（幅度达到门限的样本） */
    @Volatile
    private var voicedSamples = 0L

    /** 总样本数 */
    @Volatile
    private var totalSamples = 0L

    fun resetStats() {
        synchronized(this) {
            voicedSamples = 0L
            totalSamples = 0L
        }
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        return inputAudioFormat
    }

    override fun isActive(): Boolean = true

    /** 纯旁路：统计后原样透传，不改一个字节 */
    override fun queueInput(inputBuffer: ByteBuffer) {
        val dup = inputBuffer.duplicate()
        accumulate(dup)

        val output = replaceOutputBuffer(inputBuffer.remaining())
        output.put(inputBuffer)
        inputBuffer.position(inputBuffer.limit())
        output.flip()
    }

    private fun accumulate(buf: ByteBuffer) {
        var vs = voicedSamples
        var ts = totalSamples
        val limit = MAX_SAMPLES
        while (buf.remaining() >= 2 && ts < limit) {
            val lo = buf.get().toInt() and 0xFF
            val hi = buf.get().toInt()
            val v = ((hi shl 8) or lo).toShort().toInt() / 32768f
            val abs = if (v < 0f) -v else v
            if (abs >= voiceGate) vs++
            ts++
        }
        synchronized(this) {
            voicedSamples = vs
            totalSamples = ts
        }
    }

    /** 语音样本数（已扣静音） */
    fun voicedSampleCount(): Long = voicedSamples

    /** 总样本数 */
    fun totalSampleCount(): Long = totalSamples

    /**
     * 语音时长（秒）。
     *
     * 样本数按**采样率**换算——注意必须用管线配置的采样率，不是目标重采样率，
     * 因为本处理器在最前端，此时仍是最原始的解码采样率。
     */
    fun voicedSeconds(sampleRate: Int): Float {
        if (sampleRate <= 0) return 0f
        return (voicedSamples.toFloat() / sampleRate.toFloat())
    }

    /**
     * 注意：**不**在 onFlush 里复位累加器（与 LoudnessSamplingAudioProcessor 同因）——
     * flush 会在数据流过后也可能被调用，清空会丢掉已累加样本。
     * 复位时机统一由调用方在段首显式 [resetStats]。
     */
    override fun onReset() {
        super.onReset()
        resetStats()
    }

    companion object {
        /** 单段最多统计 30 秒 @32kHz，防止异常长音频吃 CPU */
        private const val MAX_SAMPLES = 960_000L
    }
}
