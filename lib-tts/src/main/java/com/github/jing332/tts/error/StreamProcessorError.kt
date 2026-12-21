package com.github.jing332.tts.error

sealed interface StreamProcessorError {
    data class HandleError(val error: Throwable) : StreamProcessorError
    data class AudioSource(val error: Throwable) : StreamProcessorError
    data class AudioDecoding(val error: Throwable) : StreamProcessorError

    /**
     * 尾音检测不合格（合成音频末尾戛然而止，多半是服务端截断）。
     *
     * 与其它三类不同：这条不是「失败」，而是**打回重合成**的信号。
     * AbstractMixSynthesizer 会把它从正常失败链里摘出来，按同音色重试
     * （不消耗原请求重试预算、不切备用音色），打回次数用尽后选用尾音最好的一次。
     *
     * @property tailLevelDb 尾部终止处电平（dBFS，越低越接近静音、越完整）
     * @property reason 命中规则（rule1/rule2/rule3）
     * @property pcm 本次已处理好的成品 PCM（打回用尽时可能被择优发出）
     * @property sourceSize 本次取到的原始编码字节数（仅用于「获取成功」日志还原）
     * @property costMs 本次取流+解码的真实耗时（同上）
     */
    class TailAbrupt(
        val tailLevelDb: Double,
        val reason: String,
        val pcm: ByteArray,
        val sourceSize: Int,
        val costMs: Long,
    ) : StreamProcessorError
}
