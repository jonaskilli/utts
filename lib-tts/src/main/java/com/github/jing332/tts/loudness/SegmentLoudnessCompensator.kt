package com.github.jing332.tts.loudness

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * 段级响度限幅补偿（12-22 新增）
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
 * ## 为什么是「只补不压」
 *
 * 12-09 已定稿：逐笔归一会抹平「喊话 / 低语」的表现力，
 * 那时判的是「残余 2.4 dB 属引擎句间真实电平抖动，单条增益补不掉；不做逐笔归一」。
 * 本轮实测的 14 dB 已经远超当时的 2.4~7.4 dB 标定，属那个结论的**量变到质变**，
 * 但仍不做全段归一：只把「明显偏小」的段往上抬，偏大的一律不动。
 * ⇒ 大喊的段落还是大喊，低语的段落仍比正常低几 dB（只是不再低到「隔着门」）。
 *
 * ## 参数（12-22 用户拍板，别再自行放宽）
 * - 目标 [targetDb] 由调用方给（`SynthesizerConfig.loudnessTargetDb`，默认 -17 dBFS），
 *   与本仓学习口径**同一个目标**，不另立一套标准；
 * - 死区 1.5 dB：`目标 − 实测 ≤ 1.5` 就不动（含所有「偏大」的段）；
 * - 单段最多 +9 dB：这是本类**独立、更保守**的上限，与管线增益上限
 *   [SpeakerLoudnessManager.MAX_GAIN_DB]（9.54 dB，= [LoudnessAudioProcessor.MAX_GAIN] 3.0x）
 *   不是同一个数，也不要求相等：管线增益是「按发音人对齐均值」，本类只在出口补残差，
 *   单段补到 9 dB 已经足够（实测最差那一段需要 +11.8 dB，取 9 后成品到 -19.8 dB）；
 *   取更小值可以避免「把一句十分安静的低语硬拉成正常音量」破坏情绪表达。
 * - 语音占比 < 15% 或整段接近静音：跳过（放大底噪/呼吸声比小声音更难听）；
 * - 峰值保护：补偿后峰值不得超过 0.92（软限幅起点）。
 *   若成品峰值本就 > 0.92（例如固定增益已经把某段推到 0 dB），**不压**——直接跳过本段，
 *   把「固定增益推到顶」留给 tanh 兜底，不在这一层反向调小。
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
     * 段内 active 样本少于此数时退回「全段 RMS」口径。
     * 数值 = [SpeakerLoudnessManager.MIN_ANALYSIS_SAMPLES] / 6（同样取 4000/6=666），
     * 与在线学习侧的「usableActive」判据对齐。
     */
    private const val MIN_ACTIVE_SAMPLES = 666L

    /** 短于此样本数的段不处理：24kHz 时 20ms、48kHz 时 10ms（采样率由配置决定，不写死 24k）。 */
    private const val MIN_SAMPLES = 480L

    /** 死区：需要补的量不超过它就不动。 */
    private const val DEAD_ZONE_DB = 1.5f

    /** 单段最大补偿量（dB）。本类独立上限，见类注释「参数」第一条。 */
    const val DEFAULT_MAX_BOOST_DB = 9.0f

    /** 实际施加的下限：不足 0.5 dB 的处理没有听感收益，只有浮点误差风险。 */
    private const val MIN_APPLY_DB = 0.5f

    /** 语音占比门槛：低于它判为「气声/静音为主」，不放大。 */
    private const val MIN_VOICED_RATIO = 0.15f

    /** 软限幅起点，与 [LoudnessAudioProcessor.SOFT_LIMIT_THRESHOLD] 同值。 */
    private const val SOFT_LIMIT_THRESHOLD = 0.92f

    /** 软限幅压缩区宽度，与 LoudnessAudioProcessor 同曲线。 */
    private const val SOFT_LIMIT_RANGE = 0.08f

    /** 一次补偿的结果，供日志与排查用（字段都是「处理前实测值」+「实际施加量」）。 */
    data class Stats(
        /** 处理前的 voice-gated active RMS（dBFS），跳过的段也给出。 */
        val measuredDb: Float,
        /** 处理前峰值（线性 0~1）。 */
        val peak: Float,
        /** 处理前语音样本占比（0~1）。 */
        val voicedRatio: Float,
        /** 实际施加的增益（dB）；0 表示没动。 */
        val appliedDb: Float,
        /**
         * 非 null = 跳过的原因：
         * `bad-config`（目标/上限不是有限值）/ `boost-disabled`（上限 ≤0）/ `too-short` /
         * `silent` / `low-voiced` / `no-need`（含比目标大的段）/ `peak-limited`（峰值保护把可用量压到下限以下）。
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
     * @param maxBoostDb 单段最大补偿量（dB）。
     */
    fun compensate(
        pcm: ByteArray,
        targetDb: Float,
        maxBoostDb: Float = DEFAULT_MAX_BOOST_DB,
    ): Stats {
        // 配置层异常保护（12-22 复核提出）：targetDb/maxBoostDb 若是 NaN/Inf，
        // 下面 `(shaped * gain)` 会算出 NaN，最后的 `(NaN * 32767).toInt()` 在 JVM 上等于 0，
        // 整段音频会被静默清零、却仍然报 applied=true——比不补糟糕得多，所以先挡掉。
        if (!targetDb.isFinite() || !maxBoostDb.isFinite()) {
            return Stats(0f, 0f, 0f, 0f, "bad-config")
        }
        if (maxBoostDb <= 0f) {
            return Stats(0f, 0f, 0f, 0f, "boost-disabled")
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

        // 口径：active 样本够用就用 active RMS，否则退回全段 RMS。
        // ⚠️ 只与**在线学习采样器**（LoudnessSamplingAudioProcessor：固定 VOICE_GATE 绝对门限）同口径；
        // SpeakerLoudnessManager.readPcm16 用的是**相对峰值门限**（20ms 帧 RMS 的 P90×0.35），
        // 两者数值在安静段上会不同——这是有意为之：出口这里已经过固定增益，用绝对门限才不会
        // 随「这一段整体多大」漂移。
        val useActive = activeCount >= MIN_ACTIVE_SAMPLES
        val rms = sqrt(
            if (useActive) activeSum / activeCount else fullSum / totalSamples
        ).toFloat()
        val voicedRatio = if (totalSamples > 0) activeCount.toFloat() / totalSamples else 0f
        if (rms <= MIN_RMS) {
            return Stats(dbOf(rms), peak, voicedRatio, 0f, "silent")
        }
        val measuredDb = dbOf(rms)

        if (voicedRatio < MIN_VOICED_RATIO) {
            return Stats(measuredDb, peak, voicedRatio, 0f, "low-voiced")
        }

        // ---------- 期望补偿 ----------
        val needDb = targetDb - measuredDb
        // 只补不压：需要量为负（本段偏大）或落在死区内，一律不动
        if (needDb <= DEAD_ZONE_DB) {
            return Stats(measuredDb, peak, voicedRatio, 0f, "no-need")
        }
        var gainDb = min(needDb, maxBoostDb)

        // 峰值保护：补偿后峰值不得越过软限幅起点
        if (peak > 0f) {
            val peakLimitDb = dbOf(SOFT_LIMIT_THRESHOLD / peak)
            if (peakLimitDb < gainDb) gainDb = peakLimitDb
        }
        // 峰值保护把可用量压到施加下限（0.5 dB）以下 ⇒ 这一段已经接近顶满，本层不再补。
        // 注意触发面比「顶到 0 dB」宽：成品峰值落在 0.61~0.87 之间就可能算出 <0.5 dB 的可用余量，
        // 因为软限幅起点是 0.92。留着给管线里的 tanh 兜底，避免「越补越闷」。
        if (gainDb < MIN_APPLY_DB) {
            return Stats(measuredDb, peak, voicedRatio, 0f, "peak-limited")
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
