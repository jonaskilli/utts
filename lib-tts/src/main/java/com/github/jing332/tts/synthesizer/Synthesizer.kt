package com.github.jing332.tts.synthesizer

import com.github.jing332.tts.error.SynthesisError
import com.github.michaelbull.result.Result


interface Synthesizer {
    val isSynthesizing: Boolean
    suspend fun init()
    suspend fun destroy()


    suspend fun synthesize(
        params: SystemParams,
        forceConfigId: Long? = null,
        callback: SynthesisCallback,
        // 11-14：段落位置（用户令「每个请求音频日志都标 1/5」）。U阅 每段一次请求
        // 时随入口传入，一路透传到日志行；-1/0 = 调用方没带，全链不标。
        paraIndex: Int = -1,
        paraTotal: Int = 0,
        // 11-15（任务书-U阅批量提交多段）：一次请求内带多段并并行合成。
        // 为空 = 走原有的「单段 params.text」路径，行为完全不变。
        // 为何必须是「一笔多段」而不是「多笔并发」：onSynthesizeText 开头的破窗
        // 会让新请求取消旧请求，多笔并发必互相掐断（详见 BatchSegment 注释）。
        batchSegments: List<BatchSegment>? = null,
    ): Result<Unit, SynthesisError>
}

interface SynthesisCallback {
    fun onSynthesizeStart(sampleRate: Int)
    fun onSynthesizeAvailable(audio: ByteArray)

    /**
     * 12-09（U阅「点卡起读」）：**一笔的音频到此结束**。
     *
     * ## 为什么要这个回调
     *
     * 一个正文段被朗读规则按发音人/引号拆成 2~3 笔（同一个 paraIndex），
     * 它们被合成进**同一个音频文件**。用户在日志页点第 2 张卡想从那一笔起听，
     * 但调用方（U阅）拿到的只有一个整段文件，不知道第 2 笔从第几毫秒开始。
     *
     * 本回调把「每笔的结束位置」告诉调用方（调用方自己累计 onSynthesizeAvailable
     * 的字节数即得起点），调用方据此在播放时 seek，即可从任意一笔起播。
     *
     * ## 语义约定
     *
     * - 只在**一笔的全部音频已交完**后调用一次，index 从 0 递增，与
     *   [com.github.jing332.tts.synthesizer.TextSegment] 在本次请求内的顺序一致。
     * - 段间停顿（segmentPauseMs）算在**前一笔**里：调用方在收到本回调时
     *   记下的字节数就是下一笔的起点，停顿归前一笔不会让起点偏。
     * - 默认空实现：老调用方（第三方 App / 旧 U阅）不实现也不受影响。
     */
    fun onSegmentBoundary(index: Int, text: String) {}
}
