package com.github.jing332.common.audio.exo

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * 语速测量采样处理器（12-06 新增；12-06 二稿把门限改为相对门限）
 *
 * ## 它量什么
 *
 * 纯旁路，统计这一段 PCM 里**语音部分的时长**，供上层除以有效字数得到「字/秒」。
 *
 * ## 一稿的致命缺陷（真机实测，不要再改回绝对门限）
 *
 * 一稿用**固定绝对门限** 0.012（≈ -38 dBFS）判定「这个样本算不算语音」。
 * 这在真机上直接造成「统一语速后有的快有的慢、甚至更慢」，实测证据：
 *
 * - 各发音人响度差异极大：千嶂 -26.4 dB、佩兰 -13.4 dB（差 13 dB，见 loudness_stats.json）；
 * - 把同一段音频分别衰减 6/12/18 dB，绝对门限算出的语音时长掉到
 *   **0.87 / 0.68 / 0.40 倍**（相对门限恒为 1.000 倍）；
 * - 于是安静发音人的语音时长被少算一半以上 ⇒ 字/秒被高估 2 倍以上
 *   ⇒ 拉平增益 = 目标 / 实测 被 MIN_GAIN 夹到底 ⇒ 整段按 0.55 倍播，**慢一倍**；
 * - 手机 speed_stats.json 与推算吻合：千嶂学成 12.98 字/秒，实际约 4 字/秒。
 *
 * 结论：**任何固定绝对幅度门限都会把「响度差异」误算成「语速差异」**，
 * 而响度差异恰恰是这套链路里最大的变量。
 *
 * ## 现在口径：20ms 帧 RMS + 平滑 + 相对峰值门限 + 补洞（12-06 三审）
 *
 * 1. 按 20ms 切帧，算每帧 RMS（线性幅度）；
 * 2. 对帧 RMS 做 3 帧（60ms）滑动平均，抹平单帧毛刺、填平极短气口；
 * 3. 参考峰值取平滑后帧 RMS 的 [PEAK_PERCENTILE] 百分位（90），比取绝对最大更抗单点爆音；
 * 4. 门限 = 参考峰值 × 10^([GATE_BELOW_PEAK_DB]/20)（−30dB），且不低于绝对地板 [FLOOR_RMS]；
 * 5. **第一个超门限帧 → 最后一个超门限帧的跨度** = 语音时长（扣首尾静音垫，保留句中停顿）；
 * 6. 补洞：首末之间 ≤[GAP_FILL_MS]（120ms）的静音缺口桥接成语音，避免句中小气口被当成边界。
 *
 * ⚠️ 第 5 步仍是「首尾跨度」不是「超门限帧总数」：两者差 31%（真机 16 段实测，
 * 跨度口径中位 5.50 字/秒 vs 帧数口径 7.34）。目标值 5.0 是按跨度口径校准的，
 * 换成帧数口径会让增益整体偏小三成 ⇒ 所有人被额外减速。详见 [voicedSeconds]。
 *
 * ## 12-06 三审：为什么从「−25dB/无平滑/无补洞」改成现在这样
 *
 * 上一稿在**短对话句**上系统性把语音时长量短：句首/句尾的轻音、连读气口低于 −25dB
 * 门限被切掉，跨度只量到实说的一半 ⇒ 字/秒虚高。真机实测同一「播客男声」逐条在
 * 4.3~8.3 字/秒之间乱跳（18 字有时只记到 2.2 秒），平均被抬到 6.58，于是正常语速被
 * 误判「偏快」而压慢。改宽门限(−30dB)+平滑+补洞后，只在「该算语音却被误切」处补回来，
 * 干净音频几乎不动：真机 4 段佩兰校验 新/旧口径 ≈ 0.99，故目标值维持 5.0（4.9~5.0 均可）。
 *
 * 实测不变性（同一段音频衰减 6/12/18/24 dB，结果之比）：
 * 1.000 / 1.000 / 0.998 / 0.996 —— **音量怎么变，量出来的语速都不变**。
 *
 * ## 为什么放在管线最前端（解码输出处）
 *
 * 语速测量要的是「这个发音人本身说得多快」。放在一切处理之前，测到的就是引擎原始输出：
 * - 天然开环：下游不论施加多大 Sonic 变速，都不可能反过来影响这个测量值；
 * - 语义清楚：测的是"发音人基准语速"，而不是"叠加了补偿之后的语速"。
 *
 * 相对门限与「放最前端」不冲突：门限只跟本段自身的相对幅度有关、与绝对响度无关，
 * 所以即使排在响度均衡之前测，也不会被响度补偿带偏。
 *
 * ## 开销
 *
 * 只在需要测量的段进入管线（由 SpeakerSpeedManager.needsAnalysis 控制，
 * 前 5 段全测、之后每 8 段测 1 段），其余时候零开销。
 */
@OptIn(UnstableApi::class)
class SpeedSamplingAudioProcessor : BaseAudioProcessor() {

    /** 每帧应累加的样本数（按采样率换算，onConfigure 时确定） */
    @Volatile
    private var samplesPerFrame = 320

    /** 当前帧的平方和 */
    private var frameSumSquares = 0.0

    /** 当前帧已累加样本数 */
    private var frameSamples = 0

    /** 已完成的帧 RMS（线性幅度 0~1） */
    private val frameRms = ArrayList<Float>(256)

    /** 总样本数（含静音），用于兜底与上限保护 */
    @Volatile
    private var totalSamples = 0L

    /** 最近一次 [onConfigure] 的采样率；0 表示还没配置过 */
    private var configuredSampleRate = 0

    fun resetStats() {
        synchronized(this) {
            frameSumSquares = 0.0
            frameSamples = 0
            frameRms.clear()
            totalSamples = 0L
        }
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        // 帧长随采样率换算：20ms 的样本数。上限保护：极端采样率也不会退化成 0
        samplesPerFrame = (inputAudioFormat.sampleRate * FRAME_MS / 1000).coerceAtLeast(1)
        // 12-22：记下本链实际配置的采样率，给「不知道自己采样率」的调用方用
        //（试听链播放的是编码音频时，解码后的采样率只有 ExoPlayer 知道）。
        configuredSampleRate = inputAudioFormat.sampleRate
        resetStats()
        return inputAudioFormat
    }

    override fun isActive(): Boolean = true

    /** 纯旁路：统计后原样透传，不改一个字节 */
    override fun queueInput(inputBuffer: ByteBuffer) {
        // 空输入必须早退（与 LoudnessSamplingAudioProcessor 同一个坑，12-09 一并修）：
        // 管线会送共享的 AudioProcessor.EMPTY_BUFFER，而自身 `buffer` 若还没分配过
        // 就是同一个实例，`output.put(inputBuffer)` 会抛
        // IllegalArgumentException: The source buffer is this buffer。
        //
        // ⚠️ 12-10 根因修（「卡卡的」，详见 LoudnessSamplingAudioProcessor 同处注释）：
        // 原写法 `replaceOutputBuffer(0); return` **漏了 flip()**。media3 的
        // replaceOutputBuffer 在 capacity 够用时是 `buffer.clear()`（limit=capacity、
        // 不擦旧数据），没有 flip() ⇒ limit 停在 capacity ⇒ getOutput() 把整块旧内容
        // （上一块残留 + allocateDirect 的精确零）当有效数据外泄。
        // 听感即「声音被挖掉一块」，也是零洞长度恒为该块 capacity、起点随机的原因。
        if (!inputBuffer.hasRemaining()) {
            replaceOutputBuffer(0).flip()
            return
        }

        val dup = inputBuffer.duplicate()
        accumulate(dup)

        val output = replaceOutputBuffer(inputBuffer.remaining())
        output.put(inputBuffer)
        inputBuffer.position(inputBuffer.limit())
        output.flip()
    }

    private fun accumulate(buf: ByteBuffer) {
        val perFrame = samplesPerFrame
        var s = frameSumSquares
        var n = frameSamples
        var total = totalSamples
        val pending = ArrayList<Float>(8)
        while (buf.remaining() >= 2 && total < MAX_SAMPLES) {
            val lo = buf.get().toInt() and 0xFF
            val hi = buf.get().toInt()
            val v = ((hi shl 8) or lo).toShort().toInt() / 32768f
            s += (v * v).toDouble()
            n++
            total++
            if (n >= perFrame) {
                pending.add(sqrt(s / n).toFloat())
                s = 0.0
                n = 0
            }
        }
        synchronized(this) {
            frameSumSquares = s
            frameSamples = n
            totalSamples = total
            frameRms.addAll(pending)
        }
    }

    /**
     * 语音时长（秒）：从**第一个**超门限帧到**最后一个**超门限帧的跨度，
     * 已扣掉首尾静音垫，保留句中停顿。
     *
     * ⚠️ 为什么是「首尾跨度」而不是「超门限帧的总数」（12-06 二稿踩过）：
     * 两种口径差 31%（真机 16 段佩兰旁白实测：跨度口径中位 5.50 字/秒，
     * 帧数口径中位 7.34 字/秒）。目标值 5.0 是按**跨度口径**校准的
     * （与「中文有声书 4~5.5 字/秒」这一常见说法同口径，那个区间也是按整段时长算的）。
     * 若实现用帧数口径，实测值会比校准基准大 31%，增益 = 目标/实测 就整体偏小 31%
     * ⇒ 所有人被额外减速三成，正是用户报的「统一后反而更慢」。
     * **两处必须同口径**，改这里就要同步重校准目标值。
     *
     * @param sampleRate 管线输入采样率（本处理器在最前端，即最原始的解码采样率）
     */
    fun voicedSeconds(sampleRate: Int): Float {
        if (sampleRate <= 0) return 0f
        val raw = ArrayList<Float>(frameRms.size + 1)
        val leftoverSum: Double
        val leftoverCount: Int
        synchronized(this) {
            raw.addAll(frameRms)
            leftoverSum = frameSumSquares
            leftoverCount = frameSamples
        }
        // 末尾不足一帧的余量也参与统计，否则短段会被整帧截掉
        if (leftoverCount > 0) raw.add(sqrt(leftoverSum / leftoverCount).toFloat())
        if (raw.isEmpty()) return 0f

        // 3 帧（60ms）滑动平均：抹平单帧毛刺、填平极短气口（边缘用可用邻居平均，不补零）
        val frames = FloatArray(raw.size)
        for (i in raw.indices) {
            var sum = 0f
            var cnt = 0
            for (j in (i - SMOOTH_RADIUS)..(i + SMOOTH_RADIUS)) {
                if (j in raw.indices) {
                    sum += raw[j]
                    cnt++
                }
            }
            frames[i] = sum / cnt
        }

        // 参考峰值取分位数（90），抗单点爆音
        val sorted = frames.sortedArray()
        val idx = (((sorted.size - 1) * PEAK_PERCENTILE).toInt()).coerceIn(0, sorted.size - 1)
        val referencePeak = sorted[idx]
        if (referencePeak < FLOOR_RMS) return 0f
        val gate = maxOf(referencePeak * GATE_RATIO, FLOOR_RMS)

        // 超门限帧
        val voiced = BooleanArray(frames.size) { frames[it] >= gate }
        // 补洞：把首末之间 ≤GAP_FILL_MS 的静音缺口桥接成语音（避免句中小气口被当成边界）
        val filled = voiced.copyOf()
        var lastVoiced = -1
        for (i in voiced.indices) {
            if (!voiced[i]) continue
            if (lastVoiced >= 0 && (i - lastVoiced - 1) in 1..GAP_FILL_FRAMES) {
                for (k in (lastVoiced + 1) until i) filled[k] = true
            }
            lastVoiced = i
        }

        var first = -1
        var last = -1
        for (i in filled.indices) {
            if (filled[i]) {
                if (first < 0) first = i
                last = i
            }
        }
        if (first < 0) return 0f
        val frameSeconds = samplesPerFrame.toFloat() / sampleRate.toFloat()
        return (last - first + 1) * frameSeconds
    }
    /**
     * 12-08 新增：**活跃帧总时长**（秒）——只累加「超门限且补洞后」的帧，不含句中气口与首尾静音垫。
     *
     * ## 为什么需要（与 [voicedSeconds] 的分工）
     *
     * [voicedSeconds] 量的是「第一个语音帧 → 最后一个语音帧」的**跨度**，句中的换气、
     * 气口全被算进语音时长。用它当语速分母时，气口多的音色语速被系统性低估
     * （12-08 实测：播客男声短段跨度 3.22 vs 活跃 3.92；云希OHD 每标点真静音 506ms）。
     * 更糟的是**短段的静音垫占比大**（4~8 字的对话句），跨度口径下读数能掉到 2.4，
     * 于是语速门槛（[MIN_MEASURE_CHARS]）不得不定到 28 字把短段全挡在外面，
     * 结果对白多的角色攒不出样本。
     *
     * 改成活跃帧总时长当分母后：静音垫与气口**根本不进分母**，短段的读数回归正常
     * （12-08 实测：短段与长段读数差从 0.85 字/秒缩到 0.5），门槛也就能放宽到 18 字。
     *
     * 帧统计、平滑、相对门限、补洞全部与 [voicedSeconds] 共用同一套，只差最后一步求和。
     */
    fun activeSeconds(sampleRate: Int): Float {
        if (sampleRate <= 0) return 0f
        val (frames, referencePeak) = smoothedFrames()
        if (frames.isEmpty() || referencePeak < FLOOR_RMS) return 0f
        val gate = maxOf(referencePeak * GATE_RATIO, FLOOR_RMS)
        val voiced = BooleanArray(frames.size) { frames[it] >= gate }
        val filled = fillShortGaps(voiced)
        var count = 0
        for (b in filled) if (b) count++
        if (count == 0) return 0f
        return count * samplesPerFrame.toFloat() / sampleRate.toFloat()
    }

    /**
     * 同 [activeSeconds]，但用本链 [onConfigure] 时记录的采样率。
     * 试听链播放编码音频时拿不到解码后采样率，走这个重载（12-22）。
     */
    fun activeSeconds(): Float =
        if (configuredSampleRate > 0) activeSeconds(configuredSampleRate) else 0f

    /** 取帧 RMS（含末尾余量）并做 3 帧平滑，返回 (平滑后帧, 参考峰值)。[voicedSeconds] 与 [activeSeconds] 共用。 */
    private fun smoothedFrames(): Pair<FloatArray, Float> {
        val raw = ArrayList<Float>(frameRms.size + 1)
        val leftoverSum: Double
        val leftoverCount: Int
        synchronized(this) {
            raw.addAll(frameRms)
            leftoverSum = frameSumSquares
            leftoverCount = frameSamples
        }
        if (leftoverCount > 0) raw.add(sqrt(leftoverSum / leftoverCount).toFloat())
        if (raw.isEmpty()) return FloatArray(0) to 0f
        val frames = FloatArray(raw.size)
        for (i in raw.indices) {
            var sum = 0f
            var cnt = 0
            for (j in (i - SMOOTH_RADIUS)..(i + SMOOTH_RADIUS)) {
                if (j in raw.indices) {
                    sum += raw[j]
                    cnt++
                }
            }
            frames[i] = sum / cnt
        }
        val sorted = frames.sortedArray()
        val idx = (((sorted.size - 1) * PEAK_PERCENTILE).toInt()).coerceIn(0, sorted.size - 1)
        return frames to sorted[idx]
    }

    /** 补洞：把 ≤[GAP_FILL_MS] 的静音缺口桥接成语音，避免句中小气口被当成边界。 */
    private fun fillShortGaps(voiced: BooleanArray): BooleanArray {
        val filled = voiced.copyOf()
        var lastVoiced = -1
        for (i in voiced.indices) {
            if (!voiced[i]) continue
            if (lastVoiced >= 0 && (i - lastVoiced - 1) in 1..GAP_FILL_FRAMES) {
                for (k in (lastVoiced + 1) until i) filled[k] = true
            }
            lastVoiced = i
        }
        return filled
    }

    /** 总样本数 */
    fun totalSampleCount(): Long = totalSamples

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
        /** 帧长（毫秒） */
        private const val FRAME_MS = 20

        /** 参考峰值取该百分位（0~100），抗单点爆音 */
        private const val PEAK_PERCENTILE = 90f

        /** 门限比参考峰值低多少 dB，低于此视为静音（−30：多纳入句首尾轻音，见类文档三审） */
        private const val GATE_BELOW_PEAK_DB = -30.0

        /** 门限相对参考峰值的线性倍率 */
        private val GATE_RATIO =
            10.0.pow(GATE_BELOW_PEAK_DB / 20.0).toFloat()

        /** 帧 RMS 滑动平均半径（帧）：1 = 3 帧窗口（60ms） */
        private const val SMOOTH_RADIUS = 1

        /** 补洞窗口（毫秒）：首末之间短于此的静音缺口桥接成语音 */
        private const val GAP_FILL_MS = 120

        /** 补洞窗口折算帧数 */
        private const val GAP_FILL_FRAMES = GAP_FILL_MS / FRAME_MS

        /** 绝对地板：整段几乎无声时不算「有语音」，避免放大底噪 */
        private const val FLOOR_RMS = 0.003f

        /** 单段最多统计 30 秒 @32kHz，防止异常长音频吃 CPU */
        private const val MAX_SAMPLES = 960_000L
    }
}
