package com.github.jing332.tts.speed

/**
 * 语速统计的文本口径。
 *
 * 12-22 从 [com.github.jing332.tts.DefaultResultProcessor] 的私有函数提出来：
 * 试听链（AuditionDialog / TaggedTtsPreviewPlayer）现在也要测速，
 * **两处必须用同一份口径**，否则试听标定出来的值接进朗读时不可比
 * （试听把标点算进字数、朗读不算，同一句话会测出两个语速）。
 *
 * 与朗读规则的口径无关，纯粹为语速统计服务。
 */
object SpeedText {

    /**
     * 有效字数：只数会发音的字符。
     *
     * 为什么必须跳过标点：一段话里标点占比能到 15%，若不剔掉，
     * 标点多的段落被算成"语速慢"，而标点多少取决于文本内容而非发音人，
     * 会污染测量。
     */
    fun countEffectiveChars(text: String): Int {
        var n = 0
        for (ch in text) {
            when {
                ch.isWhitespace() -> Unit
                // 中文标点 & 常见英文标点/符号区间
                ch in '\u3000'..'\u303F' -> Unit      // CJK 标点
                ch in '\uFF00'..'\uFF0F' -> Unit      // 全角标点（！＂＃…／）
                ch in '\uFF1A'..'\uFF20' -> Unit      // 全角标点（：；＜＝＞？＠）
                ch in '\uFF3B'..'\uFF40' -> Unit
                ch in '\uFF5B'..'\uFF65' -> Unit
                ch.isLetterOrDigit() -> n++
                // 其余视为符号（emoji、数学符号等），不计
                else -> Unit
            }
        }
        return n
    }

    /**
     * 数本段文本中会引发停顿的标点数（12-07 标点补偿用）。
     *
     * 只数真正让 TTS 引擎停顿的记号：逗号/顿号（短停）与句号/问号/叹号/分号/冒号（长停）。
     * 引号、书名号、括号本身不产生停顿，不数；省略号、破折号各按 1 个计（成对符号
     * ——「……」「——」在字符串里是多个相同字符——靠相邻去重压成 1）。
     *
     * 与 [countEffectiveChars] 不同：那边是「不发音就不数」，这边是「不引发停顿就不数」。
     * 实验依据：等字数对照里，停顿差几乎全部由这几个记号解释（每层标点段时长
     * 悦读 +1.6~1.8s、千问 +0.4~0.8s，与记号数线性）。
     */
    fun countPauseMarks(text: String): Int {
        var n = 0
        var prevWasRun = false   // 省略号/破折号的连续字符只记 1 次
        for (ch in text) {
            val isRun = ch == '…' || ch == '—'
            when {
                isRun -> if (!prevWasRun) n++
                ch == '，' || ch == '、' || ch == ',' ||
                ch == '。' || ch == '；' ||
                ch == '？' || ch == '！' || ch == '：' ||
                ch == '?' || ch == '!' || ch == ';' || ch == ':' -> n++
            }
            prevWasRun = isRun
        }
        return n
    }
}
