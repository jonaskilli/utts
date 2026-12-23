package com.github.jing332.tts.synthesizer

// roleName: 本片段的实时角色名（朗读规则分析，用户 09-08 定稿日志只认它），空串=无
// failoverFromTag: 本请求是「重试失败切换」从哪个标签转过来的，null=正常请求
// bookName / chapterTitle: 朗读规则 v1.7 透传的书名与章标题（用户 11-10「日志分小说、分章节」），
// 空串=旧规则或定位失败，日志不画书条/章节签
data class RequestPayload(
    val params: SystemParams,
    val config: TtsConfiguration,
    val roleName: String = "",
    val failoverFromTag: String? = null,
    val bookName: String = "",
    val chapterTitle: String = "",
    // 11-13：请求实例 id。一次「请求音频」生成一个，其成功/失败/取消子行沿用同一个值，
    // 日志页据此把子行挂回自己的卡（并发交错时不再按就近顺序错配）。
    // 重试/切备用的递归调用必须原样透传，否则同一条失败链会拆成两张卡。
    val reqId: String = "",
    // 11-14：段落位置（用户令「每个请求音频日志都标 1/5 这种段落标记」）。
    // 来源=U阅 synthesizeToFile 的 Bundle（paraIndex 0-based / paraTotal 本章总段数），
    // 经 SystemTtsService 读出随 MDC 落盘。两者皆 -1/0 = 旧版 U阅没带，日志不标段号。
    val paraIndex: Int = -1,
    val paraTotal: Int = 0,
    // 12-10（用户令「一段被切成三笔，段号都是 47/100 不合适，47 后要加序号」）：
    // 段内笔序（1-based）与本段总笔数，由 TextProcessor 分句时打上，透传到日志列。
    // 0/0 = 旧调用方/单笔未分段 → 日志不标笔序（与改前逐字节一致）。
    // ⚠️ 不能用 segmentKey 代替：批量提交多段时 segmentKey 是"批次位置"，不是"段内笔序"。
    val paraSeq: Int = 0,
    val paraSeqTotal: Int = 0,
    // 11-16（段序保序）：本笔所属的**段序闸门**与段下标。
    //
    // null = 未开并发/单段路径 → 事件直发，行为与改动前逐字节一致。
    // 非 null = 并发批次：本笔的事件先进闸门按段下标缓冲，等「按序回填」推进到该段
    // 才放行 ⇒ 日志行序恒等于段序，不再受「谁先合成完」影响。
    //
    // ⚠️ 之所以挂在载荷上而不是用合成器的成员变量：worker 是并发协程，
    // 「当前在处理第几段」若存共享字段，两路并发会互相覆盖——正是 11-16 上午
    // 刚修掉的 currentParaIndex 串值同型缺陷。载荷是不可变的，每笔各带各的。
    val eventGate: SegmentEventGate? = null,
    val segmentKey: Int = -1,
    // 12-23：本笔音频来自「分笔原始音频缓存」，没有真的请求过引擎。
    //
    // 用来压掉「获取成功」子行：命中时连「请求音频」主行都不发（11-22 用户定稿
    // 「备过的段不需要有动静」），若仍发成功行，日志页就只剩一条无主的裸「获取成功」
    // （11-16 用户实报过的同一类事故）。压掉之后处理器改发 NormalEvent.AudioDelivered
    // （静默事件，服务层照旧做「标记已成功 + 摘在途表 + 记插件见证」），
    // 账目不受影响，只是不落日志行。
    val fromCache: Boolean = false,
) {
    val text: String
        get() = params.text
}
