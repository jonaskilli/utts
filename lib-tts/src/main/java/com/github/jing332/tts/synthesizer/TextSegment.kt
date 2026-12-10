package com.github.jing332.tts.synthesizer

// roleName: 朗读规则实时分析出的角色名（用户 09-08 定稿：日志只认实时名），
// 非多角色片段/旧规则为空串
// bookName / chapterTitle: 朗读规则 v1.7 起透传的书名与章标题（用户 11-10 令「日志分小说、分章节」）。
// 旧规则不返回这两个字段时为空串，日志按「无书章」处理，行为与以前完全一致。
data class TextSegment(
    val text: String,
    val tts: TtsConfiguration,
    val roleName: String = "",
    val bookName: String = "",
    val chapterTitle: String = "",
    // 11-14：段落位置（用户令「每个请求音频日志都标 1/5 这种段落标记」）。
    // 由调用方（U阅）随请求传入，本类只透传；-1/0=没带，日志不标。
    val paraIndex: Int = -1,
    val paraTotal: Int = 0,
    // 11-30 19:2x：原始段落文本的哈希（trim 后 MD5）。
    // 用途：预合成索引的**一致性校验**——正文改过/换书同名章时不能拿旧音频糊弄。
    val paraTextHash: String = "",
    // 12-10（用户令「一段被分成三笔，段号都是 47/100 不合适，要在 47 后加序号」）：
    // 段内笔序（1-based）与本段总笔数。**由 TextProcessor 在分句那一刻打上**——只有那里
    // 知道「这一段被切成了几笔、这是第几笔」；下游（重试/兜底递归）原样透传，不许重算。
    // 0/0 = 旧调用方或未经 TextProcessor（不标笔序，日志与改前一致）。
    val paraSeq: Int = 0,
    val paraSeqTotal: Int = 0,
) {}
