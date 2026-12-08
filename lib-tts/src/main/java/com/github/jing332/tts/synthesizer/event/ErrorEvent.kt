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
     * 12-09：带上**实际等了多久**与**当时实际生效的预算**。
     *
     * 两者都针对「**被超时的那一段**」：取流超时 → 取流用时/取流预算；
     * 解码超时 → 解码用时/解码预算。不要混用整笔用时，否则日志里
     * 「用时 15.1s（预算 3.0s）」这种对不上的组合会让人读不懂。
     *
     * 原来服务层只能印 `SysTtsConfig.requestTimeout`（设置值），于是日志里永远是
     * 「超时：20秒」——读起来像"等了 20 秒"，实际可能是 15.1 秒就判死了（取流 14.1 + 解码 1.0），
     * 也可能是重试那次只等了 3.85 秒（段 deadline 已尽）。排障要看的是实际值。
     *
     * 默认 0 = 老调用方/无上下文，服务层退回印设置值（行为与旧版一致）。
     */
    data class RequestTimeout(
        val request: RequestPayload,
        /** 被超时阶段的真实用时（毫秒）：取流=取流耗时；解码=解码耗时 */
        val elapsedMs: Long = 0,
        /** 当时**实际传给 withTimeout** 的那份预算（毫秒）。
         *  取流 = penBudgetMs（min(笔公式预算, 段剩余)）；
         *  解码 = attemptLeftMs（含 DECODE_FLOOR_MS 下限）。
         *  ⚠️ 别填公式预算：段 deadline 将尽时公式预算远大于实际生效值，
         *  日志会印出「预算 20s」而实际只给 3s，对不上。 */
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