package com.github.jing332.tts.synthesizer

data class SystemParams(
    val text: String = "",
    val speed: Float = 1f,
    val volume: Float = 1f,
    val pitch: Float = 1f,
    val requestTimeout: Long = 5000L,
    // 12-05：调用方随请求带来的书/章（U阅 Bundle 的 book_name/chapter_title，
    // 与同一个 Bundle 里的 para_index/para_total **同一次采样**）。
    //
    // 为什么要它们：RequestPayload 的 paraIndex/paraTotal 来自 Bundle（调用方事实），
    // 而 bookName/chapterTitle 一直来自**朗读规则解析结果**——两者不同源，
    // 于是「章名段」（每章第 0 段，正文就是章标题）会被规则沿用成上一章，
    // 真机 12-05 21:15 实录：026 的章名卡记到 025 名下、每章列表从 2/M 开始。
    // 本字段非空时由 AbstractMixSynthesizer 覆盖规则值（空串仍用规则值，兼容旧调用方）。
    //
    // ⚠️ 与 paraIndex 不同，这里**不新增一路独立参数**：params 会被逐段 copy
    //（`params.copy(text = segment.text)`），放在 params 上天然跟着每个片段走，
    // 不必改 synthesize/executeSynthesis/produceSegments 四层签名。
    val bookName: String = "",
    val chapterTitle: String = "",
    // 12-14：本笔是否**跨章备货**（预下载，用户还没听到）。
    //
    // 来源=U阅 Bundle 的 `is_preload`（只有跨章备货链传 true）。用途只有一处：
    // 朗读规则 handleText 第 3 参 `_isPreloadRequest`——规则据此**不打**【书章就绪】
    //（v1.7.21 起就有这条口径；12-04 拆预热子系统时链路被切断，规则永远收到 false，
    //  于是备货笔照样宣告下一章，用户看到「还在第12章、日志已报第13章」）。
    // **不改变音频内容**，也刻意不写进日志 MDC（那是另一件事，见 SystemTtsService
    // PARAM_IS_PRELOAD 注释）。
    // 默认 false：播放笔/旧版 U阅/第三方调用方一律走原行为，逐字节不变。
    val isPreload: Boolean = false,
)

/**
 * 批量合成里的一段（2026-11-15，任务书-U阅批量提交多段）。
 *
 * ## 为什么需要它
 *
 * 现状是「U阅 一段一次请求」：`SystemTtsService.onSynthesizeText` 收一段文本 →
 * `synthesize()` → 内部切句 → 串行合成。而 `onSynthesizeText` 开头有**强力破窗**
 * （新请求取消旧请求），所以「U阅 并发提交多笔」走不通，第 2 笔必掐第 1 笔。
 *
 * 要并行只能一笔请求内带多段：调用方用 `PARAM_BATCH_JSON` 传段列表，
 * 合成器把各段分别过一遍文本处理器拿到逐段音色，再交给已有的
 * `produceSegments()`（内含 `prefetchConcurrency` + 引擎实例池）并行合成。
 *
 * ## 为什么不带音色
 *
 * 音色由 UTTS 自己的朗读规则引擎按角色分配（`TextProcessor` 的 isMultiVoice 分支），
 * 调用方（U阅）从不指定音色——实测 `forceConfigId` 96/96 全为 null。
 * 所以这里只带文本与段号，音色在合成器内部由规则引擎决定。
 *
 * @property text 该段正文（已含调用方的规则替换结果）
 * @property paraIndex 段号（0-based，与单段请求的 `para_index` 同口径），-1=调用方没带
 */
data class BatchSegment(
    val text: String,
    val paraIndex: Int = -1,
)
