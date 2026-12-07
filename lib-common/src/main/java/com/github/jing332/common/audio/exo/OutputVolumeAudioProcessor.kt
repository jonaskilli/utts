package com.github.jing332.common.audio.exo

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer

/**
 * 用户总音量处理器（12-06 新增）
 *
 * ## 它是"总调节"，不是均衡的一部分
 *
 * 本项目的音频有三层概念，必须分清（用户 12-06 明确要求「拉平后还能整体调」）：
 *
 * 1. **插件层**：插件内部的语速/音量/音高（部分插件自己处理）。
 * 2. **平衡层**：响度均衡、语速均衡——**自动**把各发音人的差异抹平，出口一致。
 * 3. **总调节层**（本处理器 + 语速的 speedUserScale）：用户在"已经一致"的基础上
 *    整体调大/调小。因为对所有发音人是**同一个乘数**，一致性不会被破坏。
 *
 * ## 为什么必须放在响度增益之后（不能塞进 Sonic）
 *
 * 处理链顺序是：
 * ```
 * 降混 → 静音跳过 → Sonic(旧手调) → 响度采集 → 响度增益 → [本处理器] → 重采样
 * ```
 * 如果总音量放在 Sonic（响度增益之前），它会被响度均衡**吸收**——
 * 均衡量到"被调大后的音量"，然后把它拉回目标值，用户调了等于没调。
 * 这正是旧「全局音频参数」听起来不生效的原因之一。
 * 放在响度增益之后，就是单纯的末端倍率，调多少听到多少。
 *
 * ## 与 ExoPlayer.volume 的区别
 *
 * 主朗读链最终走 AudioTrack（PcmAudioPlayer），没有音量接口；
 * 本处理器在 PCM 层做乘法，对两条播放路径（AudioTrack / Exo）都通用。
 */
@OptIn(UnstableApi::class)
class OutputVolumeAudioProcessor : BaseAudioProcessor() {

    /** 目标音量倍率，1.0 = 不处理；0 会静音，这里下限由外部夹住 */
    @Volatile
    private var targetVolume = 1f

    private var currentVolume = 1f
    private var rampSamplesRemaining = 0

    /**
     * 设置总音量，会在 [RAMP_SAMPLES] 个采样内平滑过渡，
     * 避免拖动滑杆时出现"啪"的爆音（音量跳变会产生阶跃）。
     */
    fun setVolume(volume: Float) {
        val next = volume.coerceIn(MIN_VOLUME, MAX_VOLUME)
        if (kotlin.math.abs(next - targetVolume) < 0.001f) return
        targetVolume = next
        rampSamplesRemaining = RAMP_SAMPLES
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        return inputAudioFormat
    }

    override fun isActive(): Boolean = true

    override fun queueInput(inputBuffer: ByteBuffer) {
        val output = replaceOutputBuffer(inputBuffer.remaining())
        while (inputBuffer.remaining() >= 2) {
            val lo = inputBuffer.get().toInt() and 0xFF
            val hi = inputBuffer.get().toInt()
            val sample = ((hi shl 8) or lo).toShort().toInt()
            val v = nextVolume()
            val scaled = sample * v
            // 12-07：末端软限幅。超出软拐点才走 tanh，正常电平零开销。
            val limited = if (scaled > SOFT_LIMIT_SAMPLE || scaled < -SOFT_LIMIT_SAMPLE) {
                softLimit(scaled)
            } else {
                scaled
            }
            val out = limited.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            output.put((out and 0xFF).toByte())
            output.put(((out shr 8) and 0xFF).toByte())
        }
        // 奇数剩余字节直接透传
        while (inputBuffer.hasRemaining()) {
            output.put(inputBuffer.get())
        }
        output.flip()
    }

    /**
     * 末端 tanh 软限幅，与 [LoudnessAudioProcessor.softLimit] **同一条曲线、同一口径**
     * （0.92 以下完全透明，0.92~1.0 用 tanh 平滑压缩），只是这里在 16bit 采样的数值域上算。
     *
     * 为什么必须在这里再做一次：上游那个软限幅在本处理器**之前**，管不到总音量的乘法结果，
     * 而本处理器之后只剩线性重采样——不做的话 2 倍档就是成片平顶（见 [MAX_VOLUME] 注释）。
     */
    private fun softLimit(sampleValue: Float): Float {
        val absValue = kotlin.math.abs(sampleValue)
        val sign = if (sampleValue < 0f) -1f else 1f
        val excess = absValue - SOFT_LIMIT_SAMPLE
        val limited = SOFT_LIMIT_SAMPLE +
            (SOFT_LIMIT_RANGE_SAMPLES * kotlin.math.tanh((excess / SOFT_LIMIT_RANGE_SAMPLES).toDouble()).toFloat())
        return sign * limited.coerceAtMost(FULL_SCALE_SAMPLE)
    }

    /** 线性插值过渡：每个采样把 currentVolume 向 targetVolume 推进 */
    private fun nextVolume(): Float {
        val remaining = rampSamplesRemaining
        if (remaining <= 0) {
            currentVolume = targetVolume
            return currentVolume
        }
        currentVolume += (targetVolume - currentVolume) / remaining
        rampSamplesRemaining = remaining - 1
        return currentVolume
    }

    override fun onFlush() {
        currentVolume = targetVolume
        rampSamplesRemaining = 0
    }

    override fun onReset() {
        targetVolume = 1f
        currentVolume = 1f
        rampSamplesRemaining = 0
    }

    companion object {
        /** 音量下限：留一点声，避免用户误拖到完全静音以为出故障 */
        private const val MIN_VOLUME = 0.05f

        /**
         * 音量上限：2.0 倍，**与设置页滑杆区间（0.3~2.0）严格一致**。
         *
         * ⚠️ 12-07 独立复核揪出「注释与实现相反」，已订正：
         * 原注释写「响度目标已留余量，超过会触软限幅兜底」，但那个软限幅在
         * [LoudnessAudioProcessor] 里——**在本处理器上游**，管不到这里的乘法结果；
         * 本处理器之后只剩线性重采样。当时实现只有 `coerceIn(Short 范围)`，
         * 那是**硬削波**：目标 -17 dBFS 下峰值余量只有 2~3 dB，滑杆拖到约 1.5 倍
         * 就会成片平顶，听感发炸/破音。
         * 现在本处理器自己补了末端 tanh 软限幅（同曲线 0.92 起压），
         * 所以 2 倍档仍可推，峰值是被平滑压缩而不是削平。
         * 不降这个上限的原因：滑杆能拖到 2.0，降低上限就成了「调了被静默砍掉」。
         */
        private const val MAX_VOLUME = 2.0f

        /** 渐变样本数：约 100ms @16k */
        private const val RAMP_SAMPLES = 1_600

        /** 16bit 满幅（软限幅的天花板） */
        private const val FULL_SCALE_SAMPLE = 32768f

        /**
         * 软限幅拐点：满幅的 0.92（≈ -0.72 dBFS），与 [LoudnessAudioProcessor]
         * 的 `SOFT_LIMIT_THRESHOLD = 0.92f` 同口径，改一处必须同步另一处。
         */
        private const val SOFT_LIMIT_SAMPLE = FULL_SCALE_SAMPLE * 0.92f

        /** 软限幅量程：满幅的 0.08，对应上游 `SOFT_LIMIT_RANGE = 0.08f` */
        private const val SOFT_LIMIT_RANGE_SAMPLES = FULL_SCALE_SAMPLE * 0.08f
    }
}
