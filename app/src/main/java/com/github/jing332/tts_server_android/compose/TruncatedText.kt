package com.github.jing332.tts_server_android.compose

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import com.github.jing332.common.utils.trimDisplayNameTail

/**
 * **按完整字符截断**的 AnnotatedString 文本（11-10 用户令，反复强调「不要省略号，
 * 超过就截断」，并实拍「字显示不全、不是完整的汉字」）。
 *
 * ## 为什么不能用 TextOverflow.Clip
 *
 * Clip 是**按像素**裁剪：汉字 13sp 宽且非整像素对齐，裁在字中间就留下半个字。
 * 用户看到的「第二个字右侧不完整」正是它。
 *
 * ## 做法
 *
 * [TextMeasurer] 量宽，按**码点**累加，超宽就停在**上一个完整字符**之前，不补省略号。
 * 二分查找让每行测量次数稳定 log2(n)，长列表滚动不掉帧。码点切分保证 emoji 不被劈开。
 */
@Composable
fun TruncatedAnnotatedText(
    text: AnnotatedString,
    style: TextStyle,
    color: Color,
    maxWidth: Dp,
    modifier: Modifier = Modifier,
) {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val shown = remember(text, style, maxWidth, density) {
        val plain = text.text
        val cps = plain.codePoints().toArray()
        if (cps.isEmpty() || maxWidth == Dp.Infinity) return@remember text
        val maxPx = with(density) { maxWidth.toPx() }
        fun plainWidth(count: Int): Float =
            measurer.measure(String(cps, 0, count), style, maxLines = 1, softWrap = false)
                .size.width.toFloat()
        if (plainWidth(cps.size) <= maxPx) return@remember text
        var lo = 0
        var hi = cps.size
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (plainWidth(mid) <= maxPx) lo = mid else hi = mid - 1
        }
        if (lo <= 0) return@remember AnnotatedString("")
        // 按码点算出 UTF-16 下标后再切，**同时保留 span 样式**：
        // 直接 AnnotatedString(截断后的字符串) 会把红色 ⚠ 这类 span 丢掉，
        // 用 subSequence 才能带着样式一起裁（AnnotatedString.subSequence 保留区间内的 span）。
        val cutEnd = plain.offsetByCodePoints(0, lo)
        // 怎么退**不在这里写**（11-11「截断后末尾符号不留」、12-15「半截段不留」都在那边）：
        // 交给 lib-common 的 String.trimDisplayNameTail（唯一出处），与日志显示名的
        // limitByNameWidth 同一个函数——本文件只负责「切在哪」＝按像素二分。
        // 它做三件事：半截段整段丢（12-15 用户令「后半截没显示全就只显示前半截」）、
        // 退悬空尾巴、半截括号整段丢（12-06 用户令②）。
        // finalEnd == 0 是合法结果（首字即括号、宽度只够半个括号）⇒ 渲染空串，
        // 绝不退回 cutEnd（那正是「（p」半截括号的来源）。
        val finalEnd = plain.trimDisplayNameTail(cutEnd)
        text.subSequence(0, finalEnd)
    }
    Text(
        text = shown,
        style = style,
        color = color,
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.Clip,   // 已按整字算好，这里只兜底
        modifier = modifier,
    )
}
