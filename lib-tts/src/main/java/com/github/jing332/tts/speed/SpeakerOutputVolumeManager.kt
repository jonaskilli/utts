package com.github.jing332.tts.speed

/**
 * 输出总音量（拉平之后的整体音量调节）的跨模块中转。
 *
 * ## 为什么要单独一个对象
 *
 * 音量总调节的值存在 app 模块（SharedPreferences），而消费点在 lib-tts 的处理链里。
 * 两者之间用 provider 回调连起来（同 SpeakerSpeedManager / SpeakerGlobalPitchTrim 的做法），
 * lib-tts 不反向依赖 app 模块。
 *
 * ## 它与响度均衡的关系（三层必须分清）
 *
 * ```
 * 插件层参数  →  均衡层(自动拉平，各发音人增益不同)  →  总调节层(用户手动，所有人同一个数)
 * ```
 *
 * 本对象只管第三层。位置在响度增益**之后**（OutputVolumeAudioProcessor），
 * 因为放在前面会被响度均衡当成"发音人原始音量"学进去，用户调了等于没调。
 */
object SpeakerOutputVolumeManager {

    /** 音量倍率 provider（默认 1.0 = 不调）；由 App 启动时注入真实配置 */
    private var volumeProvider: () -> Float = { 1f }

    fun init(volumeProvider: () -> Float) {
        this.volumeProvider = volumeProvider
    }

    /**
     * 当前应施加的总音量倍率。
     *
     * ≤0 视为无效（用户拖到 0 会完全静音且难以理解），按 1.0 处理；
     * 上限由 OutputVolumeAudioProcessor 内部夹到 2.0。
     */
    fun currentVolume(override: Float? = null): Float =
        (override ?: volumeProvider()).takeIf { it > 0f } ?: 1f
}
