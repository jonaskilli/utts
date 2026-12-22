package com.github.jing332.tts.util

import kotlin.math.log10
import kotlin.math.sqrt

/**
 * 合成音频「尾音戛然而止」检测。
 *
 * 移植自 U阅 的 AudioDecodeUtil.detectAbruptTail（规则 1/3 与全部阈值同源），
 * 只依赖纯 Kotlin —— 不碰 Android 解码器，方便离线单测与在 lib-tts 复用。
 * ⚠️ **规则 2 已分叉（12-22）**：本仓规则 2 额外要求「最后可听窗到下一窗骤降 ≥30dB」，
 * 只判硬切后补静音的形态；U阅 侧 `detectAbruptTail` 仍是旧判据（贴尾 3 窗 + ≥-42dBFS），
 * 会把自然衰减收尾误判成截断。**别再把两侧当成同一套规则同步改动**。
 *
 * 检测对象是**原始解码 PCM**（16bit 小端、可按声道数交错），在变速/去静音/
 * 响度均衡之前量。理由与 U阅 一致：自然收尾有衰减拖尾，末窗电平会降到远低于语音电平；
 * 服务端硬切则停在可听电平处直接归零（或补一小段静音掩盖）。
 *
 * 三条规则（任一命中即判 abrupt）：
 *  1. 未淡出：文件真正结尾仍 ≥ 绝对阈值（默认 -60 dBFS，随 hardCutAboveFloorDb 偏移）
 *  2. 静音填充掩盖截断：最后可听窗后确实跟着 1~3 窗静音，且该窗 ≥ -42 dBFS 并到下一窗骤降 ≥30 dB（自然衰减不算）
 *  3. 截断尾字：末尾 4 窗内仍有 ≥ -35 dBFS 的开朗窗，且到下一窗骤降 ≥30 dB
 *
 * 短于 minDurationMs 的音频豁免（短句尾音占比大，误判率高）。
 */
object AudioTailChecker {
    /** 尾音检测参数（与 SynthesizerConfig / 设置页同名项一一对应） */
    data class Config(
        val audibleAboveFloorDb: Double = 5.0,
        val hardCutAboveFloorDb: Double = 8.0,
        val minDurationMs: Int = 200,
    )

    /**
     * 检测结论。
     * @property abrupt 是否判定戛然而止
     * @property tailLevelDb 尾部终止处电平（dBFS，末尾真实电平与最后可听窗取大者）。
     *   越低（越接近静音）说明尾音淡出越完整；打回次数用尽时用它择优。
     * @property reason 命中原因/跳过原因（日志用）：ok / rule1 / rule2 / rule3 / short / silent / skip
     * @property durationMs 按采样率换算的音频时长
     */
    data class Result(
        val abrupt: Boolean,
        val tailLevelDb: Double,
        val reason: String,
        val durationMs: Long,
    )

    /** 包络窗长（毫秒） */
    private const val WINDOW_MS = 10

    /** 末完整窗之后的残余段参与判定所需的最小长度（毫秒） */
    private const val MIN_TAIL_MS = 2

    /** 绝对静音基准（dBFS）：hardCutAboveFloorDb=8 时对应 -60 dBFS */
    private const val END_SILENT_BASE_DB = -60.0

    /** 规则2：贴尾可听窗的绝对电平门槛（dBFS） */
    private const val PAD_LOUD_DB = -42.0
    /** 规则2：最后一个可听窗距文件末尾的最大窗数（3 窗 = 30ms） */
    private const val PAD_WINDOWS = 3
    /** 规则2：最后可听窗到下一窗的最小骤降（dB）——用来排除自然衰减收尾 */
    private const val PAD_DROP_DB = 30.0

    /** 规则3：响亮窗绝对电平门槛（dBFS） */
    private const val TRUNCATE_LOUD_DB = -35.0
    /** 规则3：响亮窗距文件末尾的最大窗数（4 窗 = 40ms） */
    private const val TRUNCATE_WINDOWS = 4
    /** 规则3：响亮窗到下一窗的最小骤降（dB） */
    private const val TRUNCATE_DROP_DB = 30.0

    private const val SILENCE_FLOOR_DB = -240.0
    private const val EPS = 1e-12

    /**
     * 检测一段 PCM 的尾音是否戛然而止。
     *
     * @param pcm 16bit 小端 PCM（可多声道交错）
     * @param sampleRate 采样率（Hz，按帧计）
     * @param channels 声道数（≥1）
     * @param cfg 检测参数
     */
    fun check(pcm: ByteArray, sampleRate: Int, channels: Int, cfg: Config): Result {
        if (sampleRate <= 0 || channels <= 0 || pcm.size < 4) {
            return Result(false, SILENCE_FLOOR_DB, "skip", 0)
        }
        val frameBytes = 2 * channels
        val totalFrames = pcm.size / frameBytes
        val durationMs = totalFrames * 1000L / sampleRate
        if (durationMs < cfg.minDurationMs) {
            return Result(false, SILENCE_FLOOR_DB, "short", durationMs)
        }

        val winFrames = (sampleRate * WINDOW_MS / 1000).coerceAtLeast(1)
        val framesPerWin = winFrames * frameBytes
        val n = pcm.size / framesPerWin
        if (n < 3) {
            return Result(false, SILENCE_FLOOR_DB, "skip", durationMs)
        }

        // 每个 10ms 完整窗的 RMS（按采样点归一化，与声道数无关）
        val samplesPerWin = winFrames * channels
        val envLin = DoubleArray(n)
        for (i in 0 until n) {
            var sum = 0.0
            var pos = i * framesPerWin
            val end = pos + framesPerWin
            while (pos + 1 < end) {
                val v = readSample(pcm, pos) / 32768.0
                sum += v * v
                pos += 2
            }
            envLin[i] = sqrt(sum / samplesPerWin)
        }

        // 末完整窗之后的残余段（不足一个窗）：自然结束的淡出落在残余段里；硬切的残余段仍在响。
        // 残余段太短（<2ms）统计不稳，不纳入。
        val remBytes = pcm.size - n * framesPerWin
        val remFrames = remBytes / frameBytes
        val minTailFrames = sampleRate * MIN_TAIL_MS / 1000
        val partialPresent = remFrames >= minTailFrames
        var partialDb = SILENCE_FLOOR_DB
        if (partialPresent) {
            val base = n * framesPerWin
            var sum = 0.0
            var pos = base
            var sampleCount = 0
            while (pos + 1 < pcm.size) {
                val v = readSample(pcm, pos) / 32768.0
                sum += v * v
                sampleCount++
                pos += 2
            }
            if (sampleCount > 0) {
                partialDb = toDb(sqrt(sum / sampleCount))
            }
        }

        val envDb = DoubleArray(n) { toDb(envLin[it]) }
        val floorIdx = ((n - 1) * 0.05).toInt()
        val sortedEnv = envLin.copyOf()
        sortedEnv.sort()
        val floorDb = toDb(sortedEnv[floorIdx])

        // 整段找不到任何可听内容（近似全静音）→ 不判
        val audibleDb = floorDb + cfg.audibleAboveFloorDb
        var lastAudible = -1
        for (i in n - 1 downTo 0) {
            if (envDb[i] > audibleDb) {
                lastAudible = i
                break
            }
        }
        if (lastAudible < 0) {
            return Result(false, SILENCE_FLOOR_DB, "silent", durationMs)
        }

        // 真正结尾电平：有残余段时用残余段（淡出）真实值，否则用末完整窗。
        val endSignal = if (partialPresent) partialDb else envDb[n - 1]
        // 规则1 取「末两完整窗 + 真正结尾」的最小值，避免被单窗噪声抬高。
        val tailMin = minOf(envDb[n - 1], envDb[n - 2], endSignal)
        // 尾音质量分：越低说明收尾越接近静音（打回用尽时择优用）。
        val tailTerminus = maxOf(endSignal, envDb[lastAudible])

        // 规则1「未淡出」：hardCutAboveFloorDb=8 → -60 dBFS；调小更严格 → 阈值抬高
        val endSilentDb = END_SILENT_BASE_DB - (cfg.hardCutAboveFloorDb - 8.0)
        if (tailMin >= endSilentDb) {
            return Result(true, tailTerminus, "rule1", durationMs)
        }

        // 规则2「填充掩盖的截断」：最后可听窗之后确实跟着静音（gap 1~3 窗），且该窗
        // 仍明显可闻、到下一窗骤降 ≥30 dB（硬切后补静音）。旧判据只看「贴尾 + 电平」，
        // 会把自然衰减到句尾、末窗刚好还在 -42 dBFS 附近的正常收尾误判成截断。
        val tailGap = n - 1 - lastAudible
        if (tailGap in 1..PAD_WINDOWS &&
            envDb[lastAudible] >= PAD_LOUD_DB &&
            envDb[lastAudible] - envDb[lastAudible + 1] >= PAD_DROP_DB
        ) {
            return Result(true, tailTerminus, "rule2", durationMs)
        }

        // 规则3「截断尾字」：末尾 4 窗内有 ≥-35dBFS 的响亮窗，且到下一窗骤降 ≥30dB
        var lastLoud = -1
        for (i in n - 1 downTo 0) {
            if (envDb[i] >= TRUNCATE_LOUD_DB) {
                lastLoud = i
                break
            }
        }
        if (lastLoud >= 0 &&
            (n - 1 - lastLoud) <= TRUNCATE_WINDOWS &&
            lastLoud + 1 < n &&
            (envDb[lastLoud] - envDb[lastLoud + 1]) >= TRUNCATE_DROP_DB
        ) {
            return Result(true, tailTerminus, "rule3", durationMs)
        }

        return Result(false, tailTerminus, "ok", durationMs)
    }

    private fun readSample(pcm: ByteArray, pos: Int): Int {
        val lo = pcm[pos].toInt() and 0xFF
        val hi = pcm[pos + 1].toInt()
        var s = lo or (hi shl 8)
        if (s > 32767) s -= 65536
        return s
    }

    private fun toDb(linear: Double): Double =
        if (linear <= 0.0) SILENCE_FLOOR_DB
        else maxOf(SILENCE_FLOOR_DB, 20.0 * log10(linear + EPS))
}
