package com.github.jing332.tts

/**
 * 句尾固定静音的分档判定（12-26 新增，配合语速拉平）。
 *
 * ## 为什么要分档
 *
 * 句尾静音固定成同一时长后，气口不再随语速/音色/引擎飘；但「一刀切」还有个明显问题：
 * 朗读规则/切句经常在逗号处断段（`StringUtils.splitSentences` 会按逗号切句），那里也吃满
 * 句末时长会断得过开。本对象只看**本段文本的段尾标点**，选出该用哪一档：
 *
 * - 句末（。！？… . ! ?）：默认 600ms；
 * - 句中逗号类（，、；：— , ; :）：默认 320ms；
 * - 无标点（续接句、纯音效标记等）：默认 260ms。
 *
 * 三个值由设置页「句尾静音」读写，0 = 该档不做固定（回退到按原长还原）。
 *
 * ## 判定口径
 *
 * 1. 先剥掉末尾空白（重试会在末尾追加空格）；
 * 2. 再剥掉收尾引号/括号（」』”’）]），否则 `"带她走吧。"` 这种段尾是引号，会误落无标点档；
 * 3. 取剩余最后一个字符比对三档字符集。
 */
object TailSilenceTier {

    private const val SENTENCE_PUNCT = "。！？!?…"
    private const val CLAUSE_PUNCT = "，、；：,;:—"
    private const val TRAILING_CLOSERS = "」』”’）)]】》〉\"'"

    /**
     * 本段句尾应固定的静音毫秒数。
     *
     * @param text 本段请求文本（request.text）
     * @param sentenceMs 句末档（毫秒，0=该档不固定）
     * @param clauseMs 逗号类档（毫秒，0=该档不固定）
     * @param noPunctMs 无标点档（毫秒，0=该档不固定）
     * @return 选中的固定毫秒数；0 表示本段不做固定
     */
    fun fixedMsFor(
        text: String,
        sentenceMs: Int,
        clauseMs: Int,
        noPunctMs: Int,
    ): Int {
        var s = text.trimEnd()
        while (s.isNotEmpty() && s.last() in TRAILING_CLOSERS) s = s.dropLast(1)
        if (s.isEmpty()) return noPunctMs
        val last = s.last()
        return when {
            last in SENTENCE_PUNCT || last == '.' -> sentenceMs
            last in CLAUSE_PUNCT || last == '-' -> clauseMs
            else -> noPunctMs
        }
    }
}
