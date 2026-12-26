package com.github.jing332.tts.loudness

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * 段级响度拉平（12-22 新增；12-23 改为双向全量）
 *
 * ## 它补的是 [SpeakerLoudnessManager] 结构上补不了的那一块
 *
 * 响度均衡是**按发音人一条固定增益**：同一个音色所有句子乘同一个数。
 * 这在「句间电平稳定」的引擎上够用，但对**句间本抖动大**的音色无解——
 * 一条常数增益只能对齐均值，对不齐方差。
 *
 * 12-22 真机实测（豆包 磁性俊宇，同一章连续 7 句，成品 wav 实测 voice-gated active RMS）：
 * ```
 * 你听我解释            -16.8 dB   peak  -0.7 dB
 * 当时我看到我哥过来了…  -14.8 dB   peak  -0.8 dB
 * 如果没有别人救你…      -21.3 dB   peak  -8.1 dB
 * 这次真的伤了你心了…    -28.8 dB   peak -15.2 dB   ← 听着「隔着门」
 * 你把门开开            -15.8 dB   peak   0.0 dB   ← 已顶到 0 dB
 * 打我吧，我给你打…      -16.2 dB   peak   0.0 dB   ← 已顶到 0 dB
 * 求你，别不吃东西…      -23.9 dB   peak  -9.1 dB   ← 听着「隔着门」
 * ```
 * 极差 **14.0 dB**。该音色学习记录：均值 -26.6 dB、学习 21 次、语音占比 32%、
 * 峰值 26%；同插件 142 个兄弟音色均值 -17.0 dB ⇒ 当前固定增益已 +7.68 dB（2.42 倍）。
 * 也就是说：**均值已经对齐了（77 段成品中位 -18.3 dB），剩下全是方差**。
 *
 * 同一天同一音色 77 段成品的分布：-28.8 ~ -14.7 dB，σ=2.48；
 * 其它音色 σ 只有 0.9~1.5 ⇒ 这不是全局算法缺陷，是**这个音色把情绪写进了音量**。
 *
 * ## 12-23 起：双向全量拉平
 *
 * 用户令「目标就是拉平，不管语速还是音量，影响到拉平的除非必要都不要保留」：
 * 取消「只补不压」、死区、单段 +9 dB 上限与峰值保护，按 `目标 − 实测` 直接乘整段常数增益
 * （偏小的段放大、偏大的段压小）。
 * 只保留测量有效性（段太短 / 静音 / 语音占比过低）与 NaN/Inf 防护。
 *
 * ## 与 [LoudnessAudioProcessor] 的关系（别混）
 * - [LoudnessAudioProcessor]：管线内，**整段一个常数增益**，带 1600 样本渐变，
 *   位置在开环采样器之后（所以不污染学习）；
 * - 本类：管线**出口**，对整段成品 PCM 再乘一个**整段常数**增益。
 *   因此**不需要渐变**：段内没有跳变，段与段之间本来就是独立文件。
 *   ⚠️ 不要在这里加淡入——wav 首采样本本来就是 0（12-18 结论）。
 *
 * 补偿值**不进学习环**：学习采样点在管线内（本类之前），本类只改交付字节。
 */
object SegmentLoudnessCompensator {

    /** 语音门限：与 [SpeakerLoudnessManager.VOICE_GATE]、
     * [com.github.jing332.common.audio.exo.LoudnessSamplingAudioProcessor] 同值（-38.4 dBFS）。 */
    private const val VOICE_GATE = 0.012f

    /** 与 SpeakerLoudnessManager.MIN_RMS 同值：低于此视为整段无内容。 */
    private const val MIN_RMS = 0.001f

    /**
     * 段内 active 样本少于此数时不补偿（返回 `too-short`）。
     * 数值 = [SpeakerLoudnessManager.MIN_ANALYSIS_SAMPLES] / 6（同样取 4000/6=666），
     * 与在线学习侧的「usableActive」判据对齐。
     * 12-26：不再退回「全段 RMS」兜底——极短句首尾静音垫占比大，会把静音垫长短算成音量。
     */
    private const val MIN_ACTIVE_SAMPLES = 666L

    /** 短于此样本数的段不处理：24kHz 时 20ms、48kHz 时 10ms（采样率由配置决定，不写死 24k）。 */
    private const val MIN_SAMPLES = 480L

    /** 语音占比门槛：低于它判为「气声/静音为主」，不放大。 */
    private const val MIN_VOICED_RATIO = 0.15f

    /** 软限幅起点，与 [LoudnessAudioProcessor.SOFT_LIMIT_THRESHOLD] 同值。 */
    private const val SOFT_LIMIT_THRESHOLD = 0.92f

    /** 软限幅压缩区宽度，与 LoudnessAudioProcessor 同曲线。 */
    private const val SOFT_LIMIT_RANGE = 0.08f

    /** 一次补偿的结果，供日志与排查用（字段都是「处理前实测值」+「实际施加量」）。 */
    data class Stats(
        /** 处理前的 voice-gated active RMS（dBFS），跳过的段也给出；
         * 因有效语音样本不足而跳过时给出全段 RMS，仅用于日志诊断、不参与增益计算。 */
        val measuredDb: Float,
        /** 处理前峰值（线性 0~1）。 */
        val peak: Float,
        /** 处理前语音样本占比（0~1）。 */
        val voicedRatio: Float,
        /** 实际施加的增益（dB）；0 表示没动。 */
        val appliedDb: Float,
        /**
         * 非 null = 跳过的原因：
         * `bad-config`（目标不是有限值）/ `too-short`（段太短或有效语音样本不足）/ `silent` / `low-voiced`。
         */
        val skipped: String?,
    ) {
        val applied: Boolean get() = skipped == null

        /** 补偿后该段估算响度（dBFS）；跳过时等于实测值。 */
        val resultDb: Float get() = measuredDb + appliedDb
    }

    /**
     * 就地修改 [pcm]（小端 16bit 单声道/多声道交织均按样本逐个处理），返回处理统计。
     *
     * @param pcm 成品 PCM 字节；会被**就地**改写（调用方传的是 `toByteArray()` 的新数组，
     *   不会污染待写缓存之外的任何缓冲）。
     * @param targetDb 目标响度（dBFS，voice-gated active RMS 口径）。
     */
    fun compensate(
        pcm: ByteArray,
        targetDb: Float,
    ): Stats {
        // 配置层异常保护：targetDb 若是 NaN/Inf，下面 `(shaped * gain)` 会算出 NaN，
        // 整段音频会被静默清零、却仍然报 applied=true——比不补糟糕得多，所以先挡掉。
        if (!targetDb.isFinite()) {
            return Stats(0f, 0f, 0f, 0f, "bad-config")
        }
        val totalSamples = pcm.size / 2L
        if (totalSamples < MIN_SAMPLES) {
            return Stats(0f, 0f, 0f, 0f, "too-short")
        }

        // ---------- 第一遍：只测不改 ----------
        var fullSum = 0.0
        var activeSum = 0.0
        var activeCount = 0L
        var peak = 0f
        var i = 0
        while (i + 1 < pcm.size) {
            val s = readSample(pcm, i) / 32768f
            i += 2
            val a = abs(s)
            if (a > peak) peak = a
            fullSum += (s * s).toDouble()
            if (a >= VOICE_GATE) {
                activeSum += (s * s).toDouble()
                activeCount++
            }
        }

        val voicedRatio = if (totalSamples > 0) activeCount.toFloat() / totalSamples else 0f
        // 有效语音样本不足时不补偿：旧实现会退回「全段 RMS」兜底，而极短句首尾静音垫占比大，
        // 那样等于把静音垫的长短当成音量去拉平。宁可这一段不动，也不把静音算成音量。
        // 口径仍与在线学习采样器（LoudnessSamplingAudioProcessor 固定 VOICE_GATE 绝对门限）一致。
        if (activeCount < MIN_ACTIVE_SAMPLES) {
            // 日志的「实测」沿用全段 RMS（仅用于诊断，不参与任何增益计算）。
            return Stats(dbOf(sqrt(fullSum / totalSamples).toFloat()), peak, voicedRatio, 0f, "too-short")
        }
        val rms = sqrt(activeSum / activeCount).toFloat()
        if (rms <= MIN_RMS) {
            return Stats(dbOf(rms), peak, voicedRatio, 0f, "silent")
        }
        val measuredDb = dbOf(rms)

        if (voicedRatio < MIN_VOICED_RATIO) {
            return Stats(measuredDb, peak, voicedRatio, 0f, "low-voiced")
        }

        // ---------- 期望补偿 ----------
        // 12-23：双向全量拉平，不再留死区、不再只补不压、不再封顶单段增益或做峰值保护。
        val gainDb = targetDb - measuredDb
        if (!gainDb.isFinite()) {
            return Stats(measuredDb, peak, voicedRatio, 0f, "bad-config")
        }

        // ---------- 第二遍：施加 ----------
        val gain = 10f.pow(gainDb / 20f)
        i = 0
        while (i + 1 < pcm.size) {
            val s = readSample(pcm, i) / 32768f
            val shaped = softLimit(s * gain)
            val q = (shaped * 32767f).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            pcm[i] = (q and 0xFF).toByte()
            pcm[i + 1] = ((q shr 8) and 0xFF).toByte()
            i += 2
        }

        return Stats(measuredDb, peak, voicedRatio, gainDb, null)
    }

    private fun readSample(pcm: ByteArray, offset: Int): Int {
        val lo = pcm[offset].toInt() and 0xFF
        val hi = pcm[offset + 1].toInt()
        return ((hi shl 8) or lo).toShort().toInt()
    }

    private fun dbOf(v: Float): Float = 20f * log10(v.coerceAtLeast(1e-6f))

    /** tanh 软限幅：0.92 以下完全透明，与 [LoudnessAudioProcessor.softLimit] 同曲线。 */
    private fun softLimit(value: Float): Float {
        val absValue = abs(value)
        if (absValue <= SOFT_LIMIT_THRESHOLD) return value
        val sign = if (value < 0f) -1f else 1f
        val excess = absValue - SOFT_LIMIT_THRESHOLD
        val limited = SOFT_LIMIT_THRESHOLD +
            (SOFT_LIMIT_RANGE * tanh((excess / SOFT_LIMIT_RANGE).toDouble()).toFloat())
        return sign * limited.coerceAtMost(1f)
    }
}
