package com.github.jing332.tts

import com.github.jing332.database.entities.systts.source.PluginTtsSource
import com.github.jing332.tts.speed.SpeakerGlobalPitchTrim
import com.github.jing332.tts.synthesizer.TtsConfiguration

/**
 * 最终语速/音量/音高倍率的**唯一装配处**（12-09 三层手调恢复时收拢）。
 *
 * 朗读（DefaultResultProcessor）与试听（AuditionDialog）必须走同一份公式——
 * 12-06 就吃过「试听只施加响度、漏了语速统一」的亏，用户拿试听判断效果被误导。
 *
 * 公式（**三层手调一律乘在拉平之后**，用户 12-09 令）：
 *
 * | 维度 | 倍率 |
 * |---|---|
 * | 语速 | 拉平增益×用户总调节（[balanceSpeed]，不夹）× 插件层 × 配置项层（手动层夹 0.5~2.0） |
 * | 音量 | 响度增益（外部施加，不夹）× 全局总音量（不夹）× 插件层 × 配置项层（手动层夹 0.5~2.0） |
 * | 音高 | 全局层 × 插件层 × 配置项层（无拉平，默认 1.0） |
 *
 * 层归属（别接错，恢复 UI 时踩过一次）：
 * - **插件层** = `Plugin.audioParams`（plugin 表那一列），**不是** `PluginTtsSource.speed`
 *   —— 后者是引擎侧参数（插件会把它传给云端），与"本机微调"是两回事。
 * - **配置项层** = `config.audioParams`。
 * - **全局层** 语速/音量分别走 `speedUserScale` / `volumeUserScale`（已在 [balanceSpeed] /
 *   [outputVolume] 里乘过），音高走 [SpeakerGlobalPitchTrim]。
 */
object SpeakerRateComposer {

    /**
     * 三层手调倍率的滑杆区间（UI 用）。
     *
     * 12-23：**不再夹拉平增益**——`balanceSpeed` 是自动拉平的结果，夹它会把拉平算出的
     * 倍率砍回区间内（用户令：影响到拉平的除非必要都不要保留）。这里只用来限制手动层。
     */
    const val MIN_RATE = 0.5f
    const val MAX_RATE = 2.0f

    private fun pluginParams(config: TtsConfiguration) =
        (config.source as? PluginTtsSource)?.plugin?.audioParams

    /** 最终语速倍率（已含拉平增益与用户总调节；拉平倍率不夹） */
    fun speed(config: TtsConfiguration, balanceSpeed: Float): Float {
        val p = pluginParams(config)?.speed ?: 1f
        // 手动层（插件×配置项）仍按滑杆区间夹；拉平增益与用户总调节不夹，
        // 否则目标/实测算出的倍率会被截断，拉不到目标语速。
        val manual = (p * config.audioParams.speed).coerceIn(MIN_RATE, MAX_RATE)
        return balanceSpeed * manual
    }

    /** 最终音量倍率（已含全局总音量；响度增益由调用方单独施加；拉平增益不夹） */
    fun volume(config: TtsConfiguration, outputVolume: Float): Float {
        val p = pluginParams(config)?.volume ?: 1f
        val manual = (p * config.audioParams.volume).coerceIn(MIN_RATE, MAX_RATE)
        return outputVolume * manual
    }

    /**
     * 最终音高倍率。
     *
     * [globalPitchOverride] 传非空 = 用「滑杆草稿」的全局音高代替已应用值（试听链用）；
     * 语速/音量的同类覆盖分别走 [SpeakerSpeedManager.speedFor] 的 userOverride 与
     * [SpeakerOutputVolumeManager.currentVolume] 的 override —— 三层里只有全局层需要 override，
     * 配置项层与插件层本来就有自己的 override 通道（配置项写副本、插件层传 pluginParamsOverride）。
     */
    fun pitch(config: TtsConfiguration, globalPitchOverride: Float? = null): Float {
        val p = pluginParams(config)?.pitch ?: 1f
        return (SpeakerGlobalPitchTrim.current(globalPitchOverride) * p * config.audioParams.pitch)
            .coerceIn(MIN_RATE, MAX_RATE)
    }

    /** 供诊断日志：一次取齐三层来源 */
    fun describe(config: TtsConfiguration, balanceSpeed: Float): String {
        val p = pluginParams(config)
        return "balance=%.3f × plugin=%.2f/%.2f/%.2f × cfg=%.2f/%.2f/%.2f".format(
            balanceSpeed,
            p?.speed ?: 1f, p?.volume ?: 1f, p?.pitch ?: 1f,
            config.audioParams.speed, config.audioParams.volume, config.audioParams.pitch
        )
    }
}
