package com.github.jing332.tts_server_android.compose.systts

/**
 * 12-21 二次：日志时间串 `yyyy-MM-dd HH:mm:ss.SSS` → 毫秒（**UTC 视角**，只用于差值/排序比较，
 * 不是真实本地时刻）。两份实现合并到这里一份：日志页建组 [LogGroups.build] 与
 * [com.github.jing332.tts_server_android.compose.systts.TtsLogViewModel] 的磁盘回读窗口
 * 用的是同一个格式，过去各自写了一份（VM 那份还是每行 new SimpleDateFormat）。
 *
 * ## 为什么手写
 * 真机语料（10,824 行，本机 ARM 实测）：`SimpleDateFormat` 新建+解析 = **61 ms**，
 * 而同一批数据手写定长解析 ≈ **10 ms**；VM 里那份还会被算两次（窗口起点 + 排序键）
 * ⇒ 单次约 90~120 ms 纯浪费。格式固定且定长，正则/格式化器都不必要。
 *
 * 解析失败返回 [Long.MIN_VALUE]（调用方各自决定怎么兜底：建组侧判「不参与时间窗」，
 * 回读侧当「无时间戳」沉到末尾）。
 */
internal fun parseLogTimeMs(s: String): Long {
    if (s.length < 19) return Long.MIN_VALUE
    fun digit(i: Int): Int {
        val c = s[i]
        return if (c in '0'..'9') c - '0' else -1
    }
    val y = digit(0) * 1000 + digit(1) * 100 + digit(2) * 10 + digit(3)
    val mo = digit(5) * 10 + digit(6)
    val d = digit(8) * 10 + digit(9)
    val h = digit(11) * 10 + digit(12)
    val mi = digit(14) * 10 + digit(15)
    val se = digit(17) * 10 + digit(18)
    if (s[4] != '-' || s[7] != '-' || s[10] != ' ' || s[13] != ':' || s[16] != ':') {
        return Long.MIN_VALUE
    }
    if (y !in 1970..2100 || mo !in 1..12 || d !in 1..31 || h !in 0..23 || mi !in 0..59 || se !in 0..59) {
        return Long.MIN_VALUE
    }
    val ms = if (s.length >= 23 && s[19] == '.') {
        val m = digit(20) * 100 + digit(21) * 10 + digit(22)
        if (m < 0) 0 else m
    } else 0
    val epochDay = runCatching { java.time.LocalDate.of(y, mo, d).toEpochDay() }
        .getOrElse { return Long.MIN_VALUE }
    return epochDay * 86_400_000L + h * 3_600_000L + mi * 60_000L + se * 1_000L + ms
}

/**
 * 同 [parseLogTimeMs]，但失败给 `0L`（磁盘回读侧的旧语义：0 = 「没有时间戳」）。
 * 保留这两个入口是为了让调用方各自读到"失败"的明确含义，不必在每处比较里记住 MIN_VALUE。
 */
internal fun parseLogTimeMsOrZero(s: String): Long =
    parseLogTimeMs(s).let { if (it == Long.MIN_VALUE) 0L else it }
