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

        /** 切换到的是性别/中性兜底（而非用户显式备用），日志用词不同 */
        val isFallback: Boolean = false,
    ) : NormalEvent
    // 11-18：带 isPreload——预热与播放的重试上限文案分叉（用户令）：
    // 预热=「由实时合成兜底」，播放=「跳过」照旧。
    //
    // 11-30 00:5x（用户实报「日志一堆乱行」）：补**请求上下文**（bookName/
    // chapterTitle/reqId/paraIndex）。此前这条事件不带 request，服务层走 logW
    // 时 MDC 早已清空 ⇒ 落盘成 `| § |  |  |` 的无主裸行，只能沉在页面底部，
    // 既挂不回卡片也看不出是哪章哪段（真机 23:17:2x 有 10 条这样的行）。
    // 传 request 后服务层用 putRequestMdc 补齐，与「预合成失败」行同口径。
    data class RequestCountEnded(
        val isPreload: Boolean = false,
        val request: RequestPayload? = null,
    ) : NormalEvent

    data class BgmCurrentPlaying(val source: BgmSource) : NormalEvent
}