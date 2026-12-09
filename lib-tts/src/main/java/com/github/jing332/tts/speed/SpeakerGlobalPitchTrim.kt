package com.github.jing332.tts.speed

/**
 * 全局层「音高」微调（12-09 三层参数恢复时补的最小件）。
 *
 * 三层模型里语速/音量各有归属：
 * - 语速全局 → 已在 [SpeakerSpeedManager] 的「用户总调节」（speedUserScale）里乘过；
 * - 音量全局 → 已在 [SpeakerOutputVolumeManager]（volumeUserScale）里乘过；
 * - 音高没有对应层（12-06 之后恒定 1.0），所以这里补一个 provider，
 *   由 App 启动时注入 `SysTtsConfig.audioParamsPitch`。
 *
 * 只做倍率透传，不夹幅（夹幅在 DefaultResultProcessor 的 MIN/MAX_FINAL_RATE 统一做）。
 */
object SpeakerGlobalPitchTrim {

    /** 默认 1.0 = 不调 */
    private var provider: () -> Float = { 1f }

    fun init(provider: () -> Float) {
        this.provider = provider
    }

    fun current(override: Float? = null): Float =
        (override ?: provider()).takeIf { it > 0f } ?: 1f
}
