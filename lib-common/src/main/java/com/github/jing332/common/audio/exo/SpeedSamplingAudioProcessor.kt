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
 * 语速测量采样处理器（纯旁路，不改音频一个字节）
 *
 * 在解码输出最前端（一切变速/响度处理之前）量「语速分母时长」，因此天然开环：
 * 下游 Sonic 变速或响度补偿都不会反过来污染测量值。
 *
 * ## 口径实现（20ms 帧 + 平滑 + 相对门限 + 补洞）
 * 1. 按 20ms 切帧算 RMS（线性幅度）；
 * 2. 3 帧（60ms）滑动平均，抹平单帧毛刺；
 * 3. 参考峰值 = 平滑后帧 RMS 的 90 分位（抗单点爆音），门限 = max(参考峰值×-30dB, 绝对地板 0.003)；
 * 4. 首末语音之间 ≤120ms 的静音缺口桥接补洞（避免极短气口切碎时长）。
 *
 * 提供两种分母（共用上述帧统计）：
 * - [voicedSeconds]：**首尾跨度**——第一个超门限帧到最后一个超门限帧的跨度，
 *   已扣首尾静音垫、**保留句中真实停顿**。12-26 起正式语速入库用它（schema 10）。
 * - [activeSeconds]：**活跃帧总时长**——只累加补洞后的超门限帧数，不含句中停顿。
 *   12-08 ~ 12-26 曾用作入库分母；跨度入库后当前无在线调用方，保留供对照调试。
 *
 * ## 12-26 二次修订（schema 11）：句中长静音不算进跨度
 * 跨度口径原本把句中停顿全部算进分母，遇到「卡顿 / 长停顿 / 插件塞进来的长静音」这类
 * 异常静音就会把读数压低：真机一例 45 字 / 18.88s（其中约 9s 是静音）算出 2.38 字/秒，
 * 中位数被拖到 3.46，拉平倍率变成 1.39——这个音色被硬生生加速 39%，听感明显「赶」。
 * 现在**首末语音之间、连续超过 [LONG_GAP_MS] 的静音段整段剔出分母**：
 * 正常换气/逗号停顿（几十~几百 ms）照旧计入，只有异常长静音被忽略。
 * 剔除量随 [SpanInfo.longGapSeconds] 返回，供诊断行与原始样本留档。
 *
 * 实测不变性（12-26 真机 764 段）：门限 -20/-25/-30dB 跨度差异中位 0.3%；
 * 音量衰减 6~18dB 跨度漂移中位 0.63%。仅 1~6 字极短句的轻音尾在大幅衰减时会被门限切掉，
 * 而 <18 字短句一律走累加池，不单独入库。
 *
 * 只在需要测量的段进入管线（`SpeakerSpeedManager.needsAnalysis`），其余时候零开销。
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
     * 首尾跨度时长（秒）：从**第一个**超门限帧到**最后一个**超门限帧的跨度，
     * 已扣首尾静音垫、保留句中真实停顿。
     *
     * 当前正式入库分母（12-26 起）：正式朗读链传本链原始解码采样率调用。
     */
    fun voicedSeconds(sampleRate: Int): Float = spanInfo(sampleRate).spanSeconds

    /**
     * 跨度统计结果。
     *
     * @param spanSeconds 入库用的跨度分母（秒）：首末语音帧跨度减去被剔除的句中长静音
     * @param longGapSeconds 被剔除的句中长静音总秒数（诊断/留档用；0 = 本段没有异常长静音）
     */
    data class SpanInfo(val spanSeconds: Float, val longGapSeconds: Float)

    /**
     * 跨度的完整统计（12-26 schema 11）：首末语音帧跨度，**剔除句中连续超过
     * [LONG_GAP_MS] 的异常长静音**（卡顿、插件塞的长静音），正常换气/逗号停顿保留。
     *
     * 为什么剔除整段而不是截到门限：长静音与「这个发音人说话多快」无关，留着它只会让
     * 该音色的 cps 系统性偏低、拉平倍率偏高（就是柔小雅被加速 39% 的原因）。
     */
    fun spanInfo(sampleRate: Int): SpanInfo {
        if (sampleRate <= 0) return SpanInfo(0f, 0f)
        val (frames, referencePeak) = smoothedFrames()
        if (frames.isEmpty() || referencePeak < FLOOR_RMS) return SpanInfo(0f, 0f)
        val gate = maxOf(referencePeak * GATE_RATIO, FLOOR_RMS)
        val filled = fillShortGaps(BooleanArray(frames.size) { frames[it] >= gate })
        var first = -1
        var last = -1
        for (i in filled.indices) {
            if (filled[i]) {
                if (first < 0) first = i
                last = i
            }
        }
        if (first < 0) return SpanInfo(0f, 0f)
        val frameSeconds = samplesPerFrame.toFloat() / sampleRate.toFloat()
        // 逐段扫首末之间的静音run，超门限的整段剔除
        var excludedFrames = 0
        var i = first
        while (i <= last) {
            if (filled[i]) {
                i++
                continue
            }
            var j = i
            while (j <= last && !filled[j]) j++
            val runFrames = j - i
            if (runFrames * FRAME_MS > LONG_GAP_MS) excludedFrames += runFrames
            i = j
        }
        val keptFrames = (last - first + 1) - excludedFrames
        return SpanInfo(keptFrames * frameSeconds, excludedFrames * frameSeconds)
    }

    /** 同 [voicedSeconds]，用 [onConfigure] 记录的采样率（试听链解码后采样率只有 ExoPlayer 知道）。 */
    fun voicedSeconds(): Float =
        if (configuredSampleRate > 0) voicedSeconds(configuredSampleRate) else 0f

    /** 同 [spanInfo]，用 [onConfigure] 记录的采样率。 */
    fun spanInfo(): SpanInfo =
        if (configuredSampleRate > 0) spanInfo(configuredSampleRate) else SpanInfo(0f, 0f)

    /**
     * **活跃帧总时长**（秒）——只累加「超门限且补洞后」的帧数，不含句中停顿与首尾静音垫。
     * 12-08 ~ 12-26 曾作入库分母（schema 9）；12-26 起入库改回 [voicedSeconds] 跨度口径，
     * 此方法保留供离线/调试对照，当前无在线调用方。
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

        /**
         * 句中长静音门限（毫秒）：首末语音之间连续静音超过它，整段剔出跨度分母（schema 11）。
         * 1000ms 明显高于正常换气（<200ms）与逗号/句号停顿（200~600ms），
         * 只有卡顿、超长停顿、插件塞进来的空白才会超过。
         */
        private const val LONG_GAP_MS = 1000

        /** 绝对地板：整段几乎无声时不算「有语音」，避免放大底噪 */
        private const val FLOOR_RMS = 0.003f

        /** 单段最多统计 30 秒 @32kHz，防止异常长音频吃 CPU */
        private const val MAX_SAMPLES = 960_000L
    }
}
