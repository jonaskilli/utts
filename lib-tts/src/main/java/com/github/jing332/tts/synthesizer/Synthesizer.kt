package com.github.jing332.tts.synthesizer

import com.github.jing332.tts.error.SynthesisError
import com.github.michaelbull.result.Result


interface Synthesizer {
    val isSynthesizing: Boolean
    suspend fun init()
    suspend fun destroy()


    suspend fun synthesize(
        params: SystemParams,
        forceConfigId: Long? = null,
        callback: SynthesisCallback,
        // 11-14：段落位置（用户令「每个请求音频日志都标 1/5」）。U阅 每段一次请求
        // 时随入口传入，一路透传到日志行；-1/0 = 调用方没带，全链不标。
        paraIndex: Int = -1,
        paraTotal: Int = 0,
        // 11-15（任务书-U阅批量提交多段）：一次请求内带多段并并行合成。
        // 为空 = 走原有的「单段 params.text」路径，行为完全不变。
        // 为何必须是「一笔多段」而不是「多笔并发」：onSynthesizeText 开头的破窗
        // 会让新请求取消旧请求，多笔并发必互相掐断（详见 BatchSegment 注释）。
        batchSegments: List<BatchSegment>? = null,
        // 11-20：本笔是「后台预加载」——不落日志页、不占播放槽位，但仍正常出音频。
        // 与 batchSegments（批量预热，只回静音）的区别见 RequestSnapshot.preloadOnly。
        emitHitLog: Boolean = true,
        isPreload: Boolean = false,
        // 11-21（书章随请求走）：调用方（U阅）随请求带来的书名/章名，**优先于**
        // 朗读规则 JS 自己定位的结果。根因：JS 的 resolveBookChapter 定位失败时
        // 「沿用上次章名」，多引擎线程并发下预加载笔会串章（真机 17:00:50 实锤：
        // 245 章的段 66/81 被标成 244 章）。请求级值非空时直接覆盖 TextSegment，
        // 日志/排序/吸顶全部跟着请求事实走。空串=调用方没带（旧版/第三方），
        // 行为与以前完全一致（继续用 JS 的值）。
        bookName: String = "",
        chapterTitle: String = "",
    ): Result<Unit, SynthesisError>
}

interface SynthesisCallback {
    fun onSynthesizeStart(sampleRate: Int)
    fun onSynthesizeAvailable(audio: ByteArray)

    // ===== 12-01 04:2x（治「ok=0 也回 -100」的信号通道）=====
    //
    // ## 背景（05/06 批装机复盘，12-01 03:05–03:14 场）
    // 批量预热在合成器里跑完 `preloadSegments` 后，服务层需要知道**产出数**才能决定
    // 回 -100（整批已备，U阅 记账不重提）还是 -8（有缺口，U阅 按让路重提）。
    // 旧链路里产出数困在合成器内部，服务层只判「是不是批量请求」⇒ 5 批 ok=0 被
    // 盖章「已完成」，覆盖的 9 个播放段永失预热、播放时现合成。
    //
    // ## 为什么走回调而不是改 synthesize 返回值
    // 回调对象由服务层**每笔请求现场创建**，实现体把数值记进本笔协程的局部变量
    // ⇒ 归属天然正确（3 路预热并发互不串值）；改返回类型则要动接口 + 全部实现方
    // + 测试台，牵连大。默认空实现：旧调用方/测试台零改动。
    //
    // ⚠️ 时序保证：本回调在**整批跑完后、静音占位写出前**触发一次；服务层在读
    // 收尾处（catch 后的分流块）必然已收到。
    fun onPreloadBatchOutcome(collected: Int, total: Int) {}
}
