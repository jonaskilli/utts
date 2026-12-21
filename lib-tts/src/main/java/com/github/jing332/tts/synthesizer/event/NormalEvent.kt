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

    /**
     * 12-21：流式播放模式成功交付了非空 PCM。
     * 该模式不发 [ReadAllFromStream]（日志页「获取成功」口径保持不变），
     * 这条静默事件只用于服务层记录「该插件有可用音色」的见证，不写日志行。
     */
    data class AudioDelivered(
        val request: RequestPayload,
        val size: Int,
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
         *   · 备用：tag 不变（tag 相同），**只有发音人变了**
         *   · 兜底：tag 变了（换成 duihuaA/duihuaB）
         * 所以只报 tag 时，备用会显示成「女青年01 → 女青年01」，读不出换了什么。
         *
         * ⚠️ 用 `speechInfo.displayName`（如「晓晓」）而**不是** `source.voice`
         * （如 `zh-CN-XiaoxiaoNeural`）——用户看日志要的是发音人名，不是引擎内部标识。
         * displayName 由 TextProcessor.setup 从 SystemTtsV2.displayName 填入，
         * 经 init 一路传到合成器的 mConfigs，此处取得到。
         */
        val fromSpeaker: String = "",
        val toSpeaker: String = "",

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

    /**
     * 12-21：尾音检测打回重合成（合成音频末尾戛然而止，多半是服务端截断）。
     *
     * 单独一条事件而不是复用「重试」：两者语义不同——重试是「没合成出来」，
     * 尾音打回是「合成出来了但收尾被切」，且它不消耗重试预算、不换音色。
     * 服务层据此在日志页落一条 WARN 子行（带 MDC，能挂回自己那张卡）。
     */
    data class TailRetry(
        val request: RequestPayload,
        /** 本次是第几次打回（1-based） */
        val attempt: Int,
        /** 最多打回几次 */
        val maxAttempt: Int,
        /** 命中的判定规则：rule1/rule2/rule3 */
        val reason: String,
        /** 末尾终止电平（dBFS，越低越接近静音） */
        val tailLevelDb: Double,
    ) : NormalEvent

    /** 12-21：尾音打回次数用尽、仍不合格，最终选用历次里尾音最好的那次交付 */
    data class TailGiveUp(
        val request: RequestPayload,
        val maxAttempt: Int,
        val tailLevelDb: Double,
    ) : NormalEvent
}
