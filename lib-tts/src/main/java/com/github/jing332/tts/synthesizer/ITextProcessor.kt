package com.github.jing332.tts.synthesizer

import android.content.Context
import com.github.michaelbull.result.Result

interface ITextProcessor {
    fun init(
        context: Context,
        configs: Map<Long, TtsConfiguration>,
    ): Result<Unit, com.github.jing332.tts.error.TextProcessorError>

    fun process(
        text: String,
        forceConfig: TtsConfiguration? = null,
        // 11-14：本笔请求的段落位置（U阅 Bundle 带 paraIndex/paraTotal，见 SystemParams
        // 之外的独立参数）。产出的每个 TextSegment 原样带上，最终随「请求音频」日志落盘，
        // 日志页据此给**每张请求卡**标「N/M」。默认 -1/0 = 调用方没带，不标。
        paraIndex: Int = -1,
        paraTotal: Int = 0,
        // 12-11（根治串书第 1 步）：本笔的**书名**，由 U阅 的请求带上来
        //（SystemParams.bookName）。朗读规则据此决定角色表槽位与落盘目标，
        // 不再去读共享的 data.json 判「当前书」——那会被「后台为别的书保存 TTS JSON」
        // 瞬态改掉，两本书交替朗读时必然把 A 的角色写进 B 的表。
        // 默认 ""＝调用方没带（第三方/旧路径），规则侧回退旧逻辑，行为不变。
        bookName: String = "",
    ): Result<List<TextSegment>, com.github.jing332.tts.error.TextProcessorError>
}