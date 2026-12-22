package com.github.jing332.tts_server_android.service.systts

/**
 * ===== 12-22：不可朗读文本闸（纯符号段 / 只剩标签 / 只剩宿主占位符）=====
 *
 * 现场（真机 system_tts.log 12-22 08:04–09:30）：阅读端把纯符号段送进了引擎，共 18 笔正文是
 * `<b>…… </b><br><font color="#00FFFF">…` —— 剥掉标签后一个可读字符都不剩。
 * 这类文本没有语义，本悦读线路要么回空音频（「阶段=音频；没有返回音频」），要么回一段空响，
 * 阅读端把两种情况都当**失败**：重试 → 兜底音色 → 对「……」念出兜底声音；同一段还会被反复重提。
 *
 * 判据与阅读端（Legado `AppPattern.stripToSpeakable/isNotReadAloud`）同口径，**两边各一份**：
 * 阅读端负责「根本不产生请求」，这里负责「万一漏网也不打线路」。两处是同一个语义的两道闸，
 * 不是两套规则——改判据必须两边同改。
 *
 * 什么算可读字符：Unicode 的字母（汉字、英文、假名…）与数字。
 * 纯标点（「……」「——」「***」）、纯空白、纯 emoji、纯标签、纯 HTML 实体都不算。
 * 注意：**数字算可读**（「1984 年」必须念），所以这不是「短段过滤」。
 */
object UnspeakableText {
    // 12-22 复核修：与 U阅 `AppPattern.htmlTagRegex` 逐字一致（原本 `<[^>]*>` 更宽，
    // 会把「<系统>」「5<7 且 8>3」这类字面量也剥掉→静音，而 App 侧判可读→照样送引擎）。
    private val tagBlock = Regex("<[a-zA-Z/!][^>]*>")
    private val inlineJson = Regex("\\{\\s*\"[^{}]*\\}")
    private val htmlEntity = Regex("&[a-zA-Z#0-9]+;")
    private val hostPlaceholder = Regex("[袮꧁]")
    private val readable = Regex("[\\p{L}\\p{N}]")

    /** 剥掉标签、书源内嵌 JSON、HTML 实体、宿主占位符，只留真正会被念出来的字。 */
    fun strip(text: String): String = text
        .replace(tagBlock, "")
        .replace(inlineJson, "")
        .replace(htmlEntity, "")
        .replace(hostPlaceholder, "")

    /**
     * 这段文本是否「不该送线路」。
     *
     * 热路径优化：不含 `<` `{` `&` `袮` `꧁` 的文本（绝大多数正文）跳过剥标签，直接判字符类，
     * 免得多贴三份正则的开销——每段都要问一次，别让普通正文替纯符号段付钱。
     */
    fun isUnspeakable(text: String): Boolean {
        if (!text.contains('<') && !text.contains('{') && !text.contains('&') &&
            !text.contains('\u88ae') && !text.contains('\ua9c1')
        ) return !readable.containsMatchIn(text)
        return !readable.containsMatchIn(strip(text))
    }
}
