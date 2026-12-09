package com.github.jing332.tts_server_android.conf

import com.github.jing332.database.entities.systts.AudioParams

/**
 * 三层音频参数（配置项 × 插件 × 全局）的**只读展示口径**，供卡片参数行、日志参数段等使用。
 *
 * ## 为什么单独抽出来
 *
 * 12-09 恢复三层后，全局层的语速/音量**不再是** `SysTtsConfig.audioParamsSpeed/Volume`
 * （那两个字段已无消费方，只在启动清理器里归 1.0），而是「拉平之后的总调节」
 * `speedUserScale/volumeUserScale`；音高走 `audioParamsPitch`（由 SpeakerGlobalPitchTrim 注入）。
 * 展示口径必须与播放链路同一份来源，否则卡片/日志显示的是"不生效的数"——
 * 12-06 之前的旧写法就踩过这个坑（读 audioParamsSpeed/Volume）。
 *
 * 真正施加处仍是 `SpeakerRateComposer`（lib-tts）；本文件只负责"给界面看的乘积"，不参与播放。
 */
fun globalAudioParams(): AudioParams = AudioParams(
    speed = SysTtsConfig.speedUserScale,
    volume = SysTtsConfig.volumeUserScale,
    pitch = SysTtsConfig.audioParamsPitch,
)

/** 单层值里 0f 表示"跟随"（[AudioParams.FOLLOW]），乘算中等价于 1f。 */
private fun layerValue(v: Float): Float = if (v == 0f) 1f else v

/**
 * 终值 = 配置项层 × 插件层 × 全局层。
 *
 * **不含**拉平增益：拉平（语速/响度均衡）是每个发音人自动算的，不属于"用户调的参数"，
 * 弹窗终值行、卡片参数行、日志参数段一律按这三个手调层显示。
 *
 * [plugin] 传 null/空 = 无插件层（本地 TTS、或插件未注入）。
 */
fun finalAudioParams(cfg: AudioParams, plugin: AudioParams?): AudioParams {
    val p = plugin ?: AudioParams()
    val g = globalAudioParams()
    return AudioParams(
        speed = layerValue(cfg.speed) * layerValue(p.speed) * layerValue(g.speed),
        volume = layerValue(cfg.volume) * layerValue(p.volume) * layerValue(g.volume),
        pitch = layerValue(cfg.pitch) * layerValue(p.pitch) * layerValue(g.pitch),
    )
}
