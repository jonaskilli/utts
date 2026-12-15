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
        /** **真正判死的那道闸**（毫秒）。
         *  取流 = engineTimeoutMs（引擎单次上限 = min(attemptBudgetMs(字数), 外层预算−5s)）；
         *  解码 = attemptLeftMs（含 DECODE_FLOOR_MS 下限）。
         *  ⚠️ 别填外层笔预算：12-11 起两者不再同值（前者按字数放宽，后者含重试链），
         *  填错会印出「超时 31.2s（上限 60s）」这种自相矛盾（12-10 用户已为同类矛盾问过一次）。 */
        val budgetMs: Long = 0,
        /** ===== 12-10（用户实问「20.1 秒超时了，但预算说是 58 秒，这是怎么回事」）=====
         *  超时那一刻**整段预算还剩多少**（毫秒），0 表示调用方没给段上下文。
         *  它和 [budgetMs] 是两个不同口径，必须分开印，否则日志自相矛盾：
         *    · [budgetMs]   = 这次尝试自己的上限（单次 deadline，本笔 20s 就到点）；
         *    · [segmentLeftMs] = 整段总闸还剩多少（段预算 60s，此刻还剩 59s）。
         *  真机指纹（01:20:58，段 5/111，67 字）：卡片上写着「预算 59s」，
         *  实际卡死在 20s —— 那 59s 是**整段**剩余，不是这次尝试的预算。
         *  两个数并排印出来，用户一眼就能分清「单次到点了」还是「整段要没时间了」。 */
        val segmentLeftMs: Long = 0,
        /** 本阶段期间进程被系统冻结/挂起的累计时长（毫秒），用于日志区分「真超时」与「跨冻结」。 */
        val frozenMs: Long = 0,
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
