package com.github.jing332.common.utils

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.regex.Pattern
import kotlin.math.ln
import kotlin.math.pow

object StringUtils {
    const val WARNING_EMOJI = """⚠️"""

    private val silentPattern by lazy { Pattern.compile("[\\s\\p{C}\\p{P}\\p{Z}\\p{S}]") }
    /**
     * 切句正则（11-14 用户令升级：补齐省略号）。
     *
     * ## 为什么不是简单往字符集里塞 `…`
     *
     * 省略号是**多字符**：中文正常写法是 `……`（两个 U+2026），
     * 也有单个 `…`、以及误打成三个句号的 `。。。`。
     * 若只把 `…` 塞进 `[。？?！!;；]`，`……` 会被当成**两个独立句末**，
     * 中间被切一刀，切出 `他想了很久…` + `…最后还是走了` 两个碎片——
     * 正是用户明确反对的「连续符号不能这样」。
     *
     * 故改用分组：`…+` 把一串省略号匹配成**一整块**，`。{3,}` 把三连以上句号
     * 也当省略号一整块。Matcher 的 `group()` 返回整串，拼接回去后分隔符完整。
     *
     * ## 与 U阅「长段拆分」的口径对齐（但保留差异）
     *
     * U阅 那边 `MARK_SENTENCES_END = "？。！?!~；;…"`，额外认 `~`（波浪号，
     * 网文「那我就当你同意啦~」常见）。UTTS 这边用户只要求补省略号，
     * **`~` 不加**：它是语气符号，断在它后面会让「啦~」和后半句割开。
     *
     * ## 半角 `...` / `......` 有意不认
     *
     * 用户定稿。实测另一本书《陆鸣》12 处半角点号有 11 处本就位于段落末尾
     * （多半是单独成行的分节符 `...`），不切也不影响；唯一在句中的那处
     * 不切也不会造成长段。宁可不切，也不引入新的切点风险。
     *
     * ⚠️ 分号 `；;` 保持原样（11-13 起就在，与 U阅 一致），本次未动。
     */
    private val splitSentencesRegex by lazy {
        Pattern.compile("[。？?！!;；]|…+|。{3,}")
    }

    fun formattedDate(): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())

    /**
     *  是否为不发音的字符串
     */
    fun isSilent(s: String): Boolean {
        return silentPattern.matcher(s).replaceAll("").isEmpty()
    }

    /**
     * 分割长句并保留分隔符
     */
    fun splitSentences(s: String): List<String> {
        val m = splitSentencesRegex.matcher(s)
        val list = splitSentencesRegex.split(s)
        //保留分隔符
        if (list.isNotEmpty()) {
            var count = 0
            while (count < list.size) {
                if (m.find()) {
                    list[count] += m.group()
                }
                count++
            }
        }

        // 11-13 实锤修复（用户实报「对话的右引号日志里都没有」）：按句号/问号等切分后，
        // 紧随其后的收尾引号（”』」）会被切到**下一片**的开头——例如
        //   “带她走吧。”     → ["“带她走吧。", "”"]
        //   “不行。”刘桂珍说，→ ["“不行。", "”刘桂珍说，"]
        // 而下面的 filter 会把只剩引号的一片整片丢掉（replace("”","") 后为空），
        // 于是右引号彻底消失；后一种还会在下片留下一个孤立的 ” 被念出来。
        // 修法：把每片开头的收尾引号剥下来，补回上一片末尾；剥空的片自然被过滤。
        val closers = "”』」’\""
        val merged = ArrayList<String>(list.size)
        for (raw in list) {
            var piece = raw
            if (merged.isNotEmpty()) {
                var k = 0
                while (k < piece.length && closers.indexOf(piece[k]) >= 0) k++
                if (k > 0) {
                    merged[merged.size - 1] = merged.last() + piece.substring(0, k)
                    piece = piece.substring(k)
                }
            }
            merged.add(piece)
        }

        // 11-14 用户实报（问「一句话后面有三个感叹号，这种它是怎么分割的？」）：
        // 旧写法 `filter { it.replace("”","").isNotBlank() }` 只挡住"纯右引号"的碎片，
        // **只含标点的碎片会漏过**——`好啊！！！` 被切成 ["好啊！", "！", "！"]，
        // 后两片各触发一次独立合成请求，念出来是两个孤立的"叹号"。
        // 不只看感叹号：`？？？`、`……`、`！！！？` 全中招，且每种都是白花几次 API。
        //
        // 修法：把"只含标点/空白"的碎片**并回前一片**，而不是留下或丢弃。
        //   · 并回而不是丢弃 —— 标点本身不发音，但它是语气的一部分，丢掉会让
        //     日志里的正文与实际朗读对不上（用户此前就因"右引号消失"报过同类问题）；
        //   · 排除右引号单列处理的情况已经在上面处理过，这里只看纯标点。
        // 判据用 Character 类别：任何 letter/digit 都算"有内容"，否则是纯标点。
        val punctuationOnly = { s: String ->
            s.none { c -> c.isLetterOrDigit() }
        }
        val cleaned = ArrayList<String>(merged.size)
        for (piece in merged) {
            if (piece.isBlank()) continue
            if (cleaned.isNotEmpty() && punctuationOnly(piece)) {
                // 纯标点碎片：并回上一片（"好啊！" + "！" → "好啊！！"）
                cleaned[cleaned.size - 1] = cleaned.last() + piece
            } else if (cleaned.isNotEmpty() && punctuationOnly(cleaned.last())) {
                // 上一片是纯标点（极少见，如开头的省略号）：把本片接上去
                cleaned[cleaned.size - 1] = cleaned.last() + piece
            } else {
                cleaned.add(piece)
            }
        }
        return cleaned.filter { it.replace("”", "").isNotBlank() }
    }

    /**
     * 限制字符串长度
     */
    fun String.limitLength(maxLength: Int = 20, suffix: String = ""): String {
        return if (length >= maxLength)
            substring(0, maxLength) + suffix
        else this
    }

}

/**
 * json字符串头尾加[ ]
 */
fun String.toJsonListString(): String {
    var s = this.trim().removeSuffix(",")
    if (!s.startsWith("[")) s = "[$s"
    if (!s.endsWith("]")) s += "]"
    return s
}


/**
 * 字符串中汉字数量
 */
fun String.lengthOfChinese(): Int {
    var count = 0
    val c: CharArray = toCharArray()
    for (i in c.indices) {
        val len = Integer.toBinaryString(c[i].code)
        if (len.length > 8) count++
    }
    return count
}

/**
 * 转为html粗体标签
 */
fun String.toHtmlBold(): String {
    return "<b>$this</b>"
}

fun String.toHtmlItalic(): String {
    return "<i>$this</i>"
}

fun String.toHtmlSmall(): String {
    return "<small>$this</small>"
}

fun String.appendHtmlBr(count: Int = 1): String {
    val strBuilder = StringBuilder(this)
    for (i in (1..count)) {
        strBuilder.append("<br>")
    }
    return strBuilder.toString()
}

fun String.toNumberInt(): Int {
    return this.replace(Regex("[^0-9]"), "").toIntOrNull() ?: 0
}

fun String.bytesToReadable(bytes: Long): String {
    val kb = 1024
    val mb = kb * 1024
    val gb = mb * 1024

    return when {
        bytes < mb -> "${"%.2f".format(bytes.toDouble() / kb)} KB"
        bytes < gb -> "${"%.2f".format(bytes.toDouble() / mb)} MB"
        else -> "$bytes B"
    }
}

/**
 * @return first char upper case
 */
fun String.firstCharUpperCase(): String {
    return replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString() }
}

/**
 *  Input 3166 alpha-2 [Locale.getCountry]
 */
fun String.toCountryFlagEmoji(): String {
    if (this.length != 2) {
        return this
    }
    if (!this[0].isLetter() || !this[1].isLetter()) {
        return this
    }
    val firstLetter = Character.codePointAt(this.uppercase(), 0) - 0x41 + 0x1F1E6
    val secondLetter = Character.codePointAt(this.uppercase(), 1) - 0x41 + 0x1F1E6
    return String(Character.toChars(firstLetter)) + String(Character.toChars(secondLetter))
}

fun String.limitLength(max: Int): String {
    return if (this.length > max) this.substring(0, max) else this
}

/**
 * 显示名限长的统一截断（10-06 用户拍板默认 15 字，各处共享）：
 * 超长按**码点**取前 [max] 个（emoji/代理对不腰斩），再清尾——
 * ① 段回退：名字是 `主名 | 属性|属性` 结构时，截断落在最后一个竖线段中间
 *    会留半截尾巴（如「MINI_M」），回退到上一个段界；回退后剩余不足 6 字
 *    （信息太少）或正好切在段界（无残段）则不回退。
 *    半角 | 与全角｜都认——日志侧显示前会把半角转全角，其余处保持半角；
 * ② 剪掉悬空竖线/空格与切剩的半个代理对。
 * **不补省略号**（10-06 用户令：… 占一字宽，去掉可多显示一个字；截断落在
 * 段界上观感即"完整的短名"）。[suffix] 保留给确需提示截断的调用方。
 * 与旧 [limitLength] 的差异：旧版按 UTF-16 char 切、不清尾。
 */
fun String.limitDisplayLength(max: Int, suffix: String = ""): String {
    if (length <= max) return this
    // 码点数守卫：emoji 占比高的字符串 UTF-16 长度会超 max、码点数却不足，
    // 直接 offsetByCodePoints(0, max) 越界崩溃（JS 原型测试没暴露这坑）
    if (codePointCount(0, length) <= max) return this
    val cut = offsetByCodePoints(0, max)   // 按码点切，emoji 不腰斩
    var head = substring(0, cut)
    val lastBar = maxOf(head.lastIndexOf('|'), head.lastIndexOf('｜'))
    if (lastBar > 0 && lastBar < head.length - 1) {
        val kept = head.substring(0, lastBar)
        if (kept.length >= 6) head = kept
    }
    head = head.trimEnd(' ', '|', '｜')
    while (head.isNotEmpty() && Character.isHighSurrogate(head.last())) {
        head = head.dropLast(1)
    }
    if (head.isEmpty()) head = substring(0, cut)
    return head + suffix
}

/**
 * 插件名显示用的截断。**主规则是限宽**（空间有限），符号只是收尾规则。
 *
 * ## 预算（用户 11-10 定稿，别擅自改）
 *
 * 8 个半角单位 = 中文 4 字 / 英文 8 字母 / 混排按实宽累加。
 * 用户原话「我限制字数，只是因为空间有限」——4 字是空间约束，不是审美偏好，
 * 所以既不能放宽到 6 字，也不能给英文 12 个字符。
 *
 * ## 符号规则（用户 11-10「后面跟的内容如果遇到符号怎么处理」）
 *
 * 截断**撞上**符号时，符号及其后的内容一律不要——宁可短，不留半截怪形状：
 *   · 「本悦读_v12」  宽 8 → 本悦读_v1 → 撞 `_` → **本悦读**（不是「本悦读_v1」）
 *   · 「剪映_v12」   宽 8 → 剪映_v12   → 撞 `_` → **剪映**
 *   · 「讯飞（Pro）」  宽 8 → 讯飞（Pr   → 撞 `（`→ **讯飞**
 *   · 「火山翻译(2026)」宽 8 → 火山翻译(2 → 撞 `(` → **火山翻译**
 *
 * 只在**预算范围内**找符号：符号落在 4 字之外时宽度已经先截断，不额外影响。
 *
 * ## 哪些不算符号（关键，改之前先看真实插件名列表）
 *
 * - **空格**：`BreezeBlue 微风蓝 TTS`、`Fish Audio官网音色广场` —— 空格是名字分隔，
 *   切在空格会把中文名整个丢掉（只剩「BreezeBlue」「Fish」）。
 * - **英文点 `.`**：`mr.wang & JRead` 的 `.` 是域名式写法，切了只剩「mr」。
 * - **连字符 `-`**：`通义千问-完全版`、`豆包-猫箱` 的 `-` 连接两个有效词。
 *
 * 只把括号类、下划线、点 `·`、竖线、冒号顿号这类**纯分隔**符号当切点。
 *
 * 不补省略号（插件牌是标签不是句子，10-06 口径）。
 */
fun String.limitByDisplayWidth(budget: Int = 8): String {
    if (isEmpty()) return this

    fun widthOf(c: Char): Int {
        val b = Character.UnicodeBlock.of(c)
        val wide = b == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
                b == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A ||
                b == Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION ||
                b == Character.UnicodeBlock.HALFWIDTH_AND_FULLWIDTH_FORMS ||
                b == Character.UnicodeBlock.HIRAGANA ||
                b == Character.UnicodeBlock.KATAKANA ||
                b == Character.UnicodeBlock.HANGUL_SYLLABLES
        return if (wide) 2 else 1
    }

    // ① 先按预算取候选（中文 4 字 / 英文 8 字母）
    var acc = 0
    val sb = StringBuilder()
    for (c in this) {
        val w = widthOf(c)
        if (acc + w > budget) break
        sb.append(c); acc += w
    }
    var out = sb.toString()

    // ② 候选里撞上符号 → 截到符号之前（符号后内容一律不要）
    //    刻意不含空格、英文点 '.'、连字符 '-'：它们常是名字本身的一部分
    val cutChars = "（(【[《<「{）)】]》>」}｜|_·．。：:;；~～、，,"
    val cutIndex = out.indexOfFirst { it in cutChars }
    if (cutIndex > 0) out = out.substring(0, cutIndex)

    // ③ 清掉末尾悬空的符号/空白
    out = out.trimEnd(' ', '\u3000', '_', '-', '·', '|', '｜', '.', '。', ':', '：', ';', '；')
    return out.ifEmpty { substring(0, minOf(length, 1)) }
}

/**
 * 显示名的「段边界」字符（12-15 统一，唯一出处）。
 *
 * 12-06 起只认竖线/间隔点（`｜|·・`），12-15 用户实拍「爱小川-对话男」「爱小荷-阅读女声-大模」
 * 后扩到**整套分隔与尾符号**：连字符、空白、斜线、逗号、括号、引号等都算段界。
 *
 * 为什么要和角色列表共用一套：同一件事（显示名被切断时丢掉半截段）在两处必须同一判据，
 * 否则「爱小川-对话男青年53」在日志里留半截、在角色卡里只剩「爱小川」——用户会当成两个 bug。
 * 容器不同只决定**切在哪**（日志=字数预算、角色卡=实测像素宽），不决定**怎么退**。
 *
 * 判据只看“这个字是不是段界”，不看它本身好不好看；完整段一律不受影响。
 */
fun isDisplayNameSeparator(c: Char): Boolean =
    c.isWhitespace() || c in "|｜·・,，、.。:：;；-—–~～/\\_*+#'\"“”‘’()（）[]【】<>《》"

/** [limitByNameWidth] 认定的成对括号：全角 + 半角。 */
private val NAME_BRACKET_PAIRS = listOf('（' to '）', '(' to ')')

/**
 * 12-06：**显示名**（音色名）专用截断——按显示宽度限宽，只丢「显示不全」的段。
 *
 * ## 用户口径（12-06 两轮原话，改动前先看这两句）
 * ①「假如字数15字，但是分隔号或者括号或分隔点后的内容显示不全就不要了，显示全的保留。你参考插件截断」
 * ②「半截括号也不要，这个跟｜女青年只显示｜女一样，（pro）只显示（p 这肯定不允许」
 *
 * ## 为什么不直接用插件名的 [limitByDisplayWidth]
 * 两者**不可互换**：
 * - 插件名走「遇符号即切」，符号后一律不要。插件名短、符号多是版本号/备注
 *   （`剪映_v12`、`讯飞（Pro）`），砍了不心疼。
 * - 显示名不能这么砍：`清朗宇澄 男｜青年｜帅气`、`苏苏老师-Pro+｜女｜成熟知性` 里
 *   竖线后是**有效信息**，一刀切会白丢；而 `聆小珊(新闻)` 的括号是名字本体。
 *   所以这里换成「只看这一段完不完整」，而不是「见符号就砍」。
 *
 * ## 预算
 * [charBudget] 按「字」给（默认 15，跟随设置「限制显示名称长度」滑杆，0=不限），
 * 内部换算成显示宽度 = charBudget × 2（一个全角字 = 2 宽）。这样中文仍是 N 字、
 * 英文/符号能多显示约一倍字母——正是用户要的「允许它有更多的字」。
 *
 * ## 三步（顺序不能换）
 * ① 按显示宽度取候选；**放得下就原样返回**（完整括号、完整竖线段一律不动）。
 * ② 段界（12-06 只有竖线/间隔点，12-15 起见 [isDisplayNameSeparator]：连字符、空白、
 *    斜线、逗号、括号…一律算段界）：候选最后一段若在原文里还没到头（被切断），整段连同段界丢掉。
 * ③ 括号：候选里出现**没闭合**的括号（被切断），从这个括号起整段丢掉。
 * ④ 清末尾悬空符号；**不补省略号**（与插件名口径一致，10-06 定案）。
 *
 * ## 例子（预算 15 字 = 宽 30）
 * ```
 * 苏苏老师-Pro+｜女｜成熟知性｜解说/普通话/…  → 苏苏老师-Pro+｜女｜成熟知性
 * 温柔桃子（经典版）｜女｜青年｜温柔            → 温柔桃子（经典版）｜女｜青年
 * 清朗宇澄 男｜青年｜帅气                      → 原样（宽 23 放得下）
 * 聆小珊(新闻)                                 → 原样（宽 12 放得下）
 * 古风侠女-超拟人(Pro)  预算 9 字              → 古风侠女-超拟人（(Pro) 被切断，整段丢）
 * 聆小珊(新闻)          预算 5 字              → 聆小珊（(新闻) 被切断，整段丢）
 * ```
 */
fun String.limitByNameWidth(charBudget: Int = 15): String {
    if (isEmpty() || charBudget <= 0) return this

    fun widthOf(c: Char): Int {
        val b = Character.UnicodeBlock.of(c)
        val wide = b == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
                b == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A ||
                b == Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION ||
                b == Character.UnicodeBlock.HALFWIDTH_AND_FULLWIDTH_FORMS ||
                b == Character.UnicodeBlock.HIRAGANA ||
                b == Character.UnicodeBlock.KATAKANA ||
                b == Character.UnicodeBlock.HANGUL_SYLLABLES
        return if (wide) 2 else 1
    }

    // ① 按显示宽度取候选
    val budget = charBudget * 2
    var acc = 0
    val sb = StringBuilder()
    for (c in this) {
        val w = widthOf(c)
        if (acc + w > budget) break
        sb.append(c); acc += w
    }
    var out = sb.toString()
    // 放得下 → 原样返回。这一句是「显示全的保留」的全部实现，
    // 少了它会把完整括号/完整竖线段也一起砍掉。
    if (out.length >= length) return this

    // ② 段界（竖线/间隔点/连字符/空白…，见 isDisplayNameSeparator）：
    //    被切断的那一段整段丢掉（反复直到最后一段是完整的）
    fun segmentEnd(from: Int): Int {
        for (i in from until length) if (isDisplayNameSeparator(this[i])) return i
        return length
    }
    while (true) {
        val p = out.indexOfLast { isDisplayNameSeparator(it) }
        if (p <= 0) break
        val shown = out.substring(p + 1)
        val whole = substring(p + 1, segmentEnd(p + 1))
        if (whole.length == shown.length) break
        out = out.substring(0, p)
    }

    // ③ 括号被切断 → 从该括号起整段丢掉（半截括号绝对不允许：`(Pro)` 不能显示成 `(P`）
    for ((open, close) in NAME_BRACKET_PAIRS) {
        val i = out.lastIndexOf(open)
        if (i >= 0) {
            val tail = out.substring(i)
            if (tail.count { it == open } > tail.count { it == close }) out = out.substring(0, i)
        }
    }

    // ④ 代理对守卫：`for (c in this)` 是按 16-bit Char 迭代的，截断点可能正好落在
    // emoji 中间，留下一个孤立的高位代理 ⇒ 渲染成乱码方块。与 limitDisplayLength
    // 的守卫同款（StringUtils.kt:250）。
    // ⚠️ 同事的 limitByDisplayWidth 有同款缺陷，本次**没动它**——插件名极少带 emoji，
    // 改它属于另一笔口径变更，等需要时再说。
    while (out.isNotEmpty() && Character.isHighSurrogate(out.last())) {
        out = out.dropLast(1)
    }

    // ⑤ 清末尾悬空符号
    out = out.trimEnd(
        ' ', '\u3000', '_', '-', '·', '|', '｜', '.', '。', ':', '：', ';', '；', '，', ',', '、'
    )
    return out.ifEmpty { substring(0, minOf(length, 1)) }
}

fun String.fromCookie(): Map<String, String> {
    val map = mutableMapOf<String, String>()
    val cookies = this.split(";")

    for (cookie in cookies) {
        val parts = cookie.split("=")
        if (parts.size == 2) {
            map[parts[0].trim()] = parts[1].trim()
        }
        if (parts.size == 1) {
            map[parts[0].trim()] = ""
        }
    }

    return map
}


fun Int.sizeToReadable(locale: Locale = Locale.getDefault()): String =
    this.toLong().sizeToReadable(locale)

fun Long.sizeToReadable(locale: Locale = Locale.getDefault()): String {
    val bytes = this
    val unit = 1024
    if (bytes < unit) return "$bytes B"
    val exp = (ln(bytes.toDouble()) / ln(unit.toDouble())).toInt()
    // K/M 不带 i（10-10 用户令：KiB 生僻，通用写法 KB/MB）；换算仍按 1024
    val pre = "KMGTPE"[exp - 1]
    return String.format(locale, "%.1f %sB", bytes / unit.toDouble().pow(exp.toDouble()), pre)
}
