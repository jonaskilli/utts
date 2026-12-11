package com.github.jing332.tts.synthesizer

/**
 * 「单次尝试预算」的唯一公式（12-11 抽出来共用）。
 *
 * ## 为什么要抽成一个对象
 *
 * 这个公式原本只写在 [AbstractMixSynthesizer.attemptBudgetMs] 里，管「一笔最多花多久」；
 * 但**读流看门狗**（[com.github.jing332.tts.DefaultResultProcessor] 的 readBudgetMs）也需要
 * 同一个「本笔预算」概念——它当时直接拿了 `params.requestTimeout`（＝设置页那个值）当代理，
 * 于是两处口径分家：主链路按字数放宽到 26–38.5s，读流那边还锚在 20s。
 *
 * 12-11 复核实锤后果（用户报的那条「源错误 read timeout 1500ms」）：
 * 取流花了 18.8s、按 20s 算只剩 1s ⇒ 被夹到 1.5s 地板 ⇒ 一个字节都没等到就判死；
 * 而按 113 字应给 31.2s，读流本可得约 11s。**注释说"顺带修好"是假的**，只改引擎闸不够。
 *
 * ## 口径（用户可见文案 = 设置页「请求超时」副标题）
 *
 * `max(设置值, 3s + 250ms × 字数)`，封顶 50s。短笔恒等于设置值，长笔按字数放宽。
 * ⚠️ 改这里必须同步设置页文案（`request_timeout_summary`），两处不许各拍一个数。
 */
object AttemptBudget {
    /** 基础开销：一次请求无论多短都要花的启动/建连时间 */
    const val BASE_MS: Long = 3_000L

    /** 每个有效字给的时间（实测斜率约 130–150ms/字，这里留约 1.7 倍余量） */
    const val PER_CHAR_MS: Long = 250L

    /** 单次尝试硬上限（与设置页滑杆上限同一个数） */
    const val CEIL_MS: Long = 50_000L

    /**
     * @param settingMs 设置页「请求超时」（毫秒）
     * @param charCount 本笔字数
     */
    fun of(settingMs: Long, charCount: Int): Long =
        maxOf(settingMs, BASE_MS + charCount.coerceAtLeast(0) * PER_CHAR_MS)
            .coerceAtMost(CEIL_MS)
}
