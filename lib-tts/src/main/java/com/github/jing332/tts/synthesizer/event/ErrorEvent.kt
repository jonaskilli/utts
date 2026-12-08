package com.github.jing332.tts.synthesizer.event

import com.github.jing332.tts.error.StreamProcessorError
import com.github.jing332.tts.error.TextProcessorError
import com.github.jing332.tts.synthesizer.RequestPayload

sealed class ErrorEvent(open val cause: Throwable? = null) : Event {

    data class Request(
        val request: RequestPayload,
        override val cause: Throwable?,
    ) : ErrorEvent(cause)

    data class DirectPlay(val payload: RequestPayload, override val cause: Throwable) :
        ErrorEvent(cause)

    /**
     * 12-09：带上**实际等了多久**与**本次预算**。
     *
     * 原来服务层只能印 `SysTtsConfig.requestTimeout`（设置值），于是日志里永远是
     * 「超时：20秒」——读起来像"等了 20 秒"，实际可能是 15.1 秒就判死了（取流 14.1 + 解码 1.0），
     * 也可能是重试那次只等了 3.85 秒（段 deadline 已尽）。排障要看的是实际值。
     *
     * 默认 0 = 老调用方/无上下文，服务层退回印设置值（行为与旧版一致）。
     */
    data class RequestTimeout(
        val request: RequestPayload,
        /** 本次尝试从发起/开始处理到判超时的真实毫秒数 */
        val elapsedMs: Long = 0,
        /** 判超时用的那份预算（毫秒）：取流取 min(笔公式预算, 段剩余)，解码取剩余 */
        val budgetMs: Long = 0,
    ) : ErrorEvent()

    data class TextProcessor(
        val error: TextProcessorError,
    ) : ErrorEvent()

    data class Repository(
        override val cause: Throwable?,
    ) : ErrorEvent(cause)

    data class ResultProcessor(
        val request: RequestPayload,
        val error: StreamProcessorError,
    ) : ErrorEvent()

    data object ConfigEmpty : ErrorEvent()

    data class BgmLoading(override val cause: Throwable?) : ErrorEvent(cause)


}