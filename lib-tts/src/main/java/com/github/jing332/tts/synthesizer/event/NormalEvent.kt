package com.github.jing332.tts.synthesizer.event

import com.github.jing332.tts.synthesizer.BgmSource
import com.github.jing332.tts.synthesizer.RequestPayload

sealed interface NormalEvent : Event {
    data class Request(
        val request: RequestPayload,
        val retries: Int,
    ) : NormalEvent

    data class ReadAllFromStream(
        val request: RequestPayload,
        val size: Int,
        val costTime: Long,
    ) : NormalEvent

    data class HandleStream(
        val request: RequestPayload,
    ) : NormalEvent

    data class DirectPlay(val request: RequestPayload) : NormalEvent
    data class StandbyTts(
        val request: RequestPayload,
        val fromTag: String = "",
        val toTag: String = "",
        val reason: String = "retry",

        /**
         * 12-14（用户：「备用是标签一样，但发音人不一样；兜底是换标签」）：
         * 备用与兜底的 fromTag/toTag 恰好相反——
         *   · 备用：tag 不变（tag 相同），**只有 source.voice 变了**
         *   · 兜底：tag 变了（换成 duihuaA/duihuaB），voice 也跟着变
         * 所以只报 tag 时，备用会显示成「女青年01 → 女青年01」，读不出换了什么。
         * 补上前后两个发音人，日志才能说清「换的是谁」。
         */
        val fromVoice: String = "",
        val toVoice: String = "",

        /** 切换到的是性别/中性兜底（而非用户显式备用），日志用词不同 */
        val isFallback: Boolean = false,
    ) : NormalEvent
    // 11-30 00:5x（用户实报「日志一堆乱行」）：补**请求上下文**（bookName/
    // chapterTitle/reqId/paraIndex）。此前这条事件不带 request，服务层走 logW
    // 时 MDC 早已清空 ⇒ 落盘成 `| § |  |  |` 的无主裸行，只能沉在页面底部，
    // 既挂不回卡片也看不出是哪章哪段（真机 23:17:2x 有 10 条这样的行）。
    data class RequestCountEnded(
        val request: RequestPayload? = null,
    ) : NormalEvent

    data class BgmCurrentPlaying(val source: BgmSource) : NormalEvent
}