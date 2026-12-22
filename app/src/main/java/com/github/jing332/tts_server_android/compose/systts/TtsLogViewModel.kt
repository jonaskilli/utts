package com.github.jing332.tts_server_android.compose.systts

import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.drake.net.utils.withMain
import com.github.jing332.common.LogEntry
import com.github.jing332.common.LogLevel
import com.github.jing332.common.toLogLevel
import com.github.jing332.common.utils.runOnUI
import com.github.jing332.script.runtime.console.Console
import com.github.jing332.database.dbm
import com.github.jing332.tts_server_android.SysttsLogger
import com.github.jing332.tts_server_android.service.systts.help.ChapterOrderFile
import com.github.jing332.tts_server_android.constant.AppConst
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat

class TtsLogViewModel : ViewModel() {
    companion object {
        const val TAG = "TtsLogViewModel"

        /** 12-21 二次：性能回读埋点的统一 tag（一次进页一行，`adb logcat -s PerfLog`） */
        const val PERF_TAG = "PerfLog"

        /**
         * 埋点同时落两处：logcat（`adb logcat -s PerfLog`）+ logback 文件（debug.log，
         * logger 名 PerfLog）。只走 android.util.Log 时日志文件里查不到（logback 只收
         * 自己的 logger 事件），没有 adb 的环境就取不到数据——两处都打才稳。
         */
        private val perfLogger = io.github.oshai.kotlinlogging.KotlinLogging.logger(PERF_TAG)

        fun perfLog(msg: String) {
            android.util.Log.i(PERF_TAG, msg)
            runCatching { perfLogger.info { msg } }
        }

        /**
         * 12-09 夜：错误视图「整卡筛出」的孤儿行时间窗判据专用格式化器。
         * SimpleDateFormat 非线程安全 —— 只在 filteredLogs（UI 线程）用，别拿到 pull() 线程。
         */
        private val ERROR_FILTER_FMT =
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US)

        /** 完整时间戳（logback 主日志 / console 文本日志）：`2026-11-19 00:38:56.648` */
        private val TS_FULL = Regex("^\\d{4}-\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d\\.?\\d*")

        /** 短时间戳（U阅 appLog 同款）：`11-19 00:38:56` */
        private val TS_SHORT = Regex("^\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d")

        /** 主日志时间列：`2026-11-19 00:38:56.648`（毫秒必须三位，与 logback 落盘一致） */
        private val RE_TIME_FULL = Regex("^\\d{4}-\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d\\.\\d{3}$")

        /** 日志级别列：`INFO` / `WARN`（logback `%-5level`，已 trim） */
        private val RE_LEVEL = Regex("^[A-Z]+$")

        /** reqId 列：`r` + 2~23 位小写字母数字（落盘格式见 SysttsFilter 的 MDC） */
        private val RE_REQID = Regex("^r[0-9a-z]{2,23}$")

        /** 12-10：笔序列哨兵 `n0`、`n2`（n=无笔序/单笔段，n<k>=本段第 k 笔）。 */
        private val RE_SEQ = Regex("^n\\d{1,3}$")

        /**
         * 单次 `pull()` 读**主日志全家族**（最新一份 + 滚动备份）的字节总预算（12-08）。
         *
         * 取 12MB：logback 的 `SystemTTS` appender 是 `maxFileSize=10MB`，12 正好覆盖
         * 「最新一份无论多大都整份读进来」；真超了只读尾部，并按 readLogLines 的注释丢掉
         * 被截断的半行（配合下面的行数窗口，等价于只保留最新那部分）。
         *
         * ⚠️ 这是**整次 pull 的总量**，不是「每份文件各 12MB」。12-08 首版按份数均分、
         * 最新一份再单独吃满 12MB，独立复核实测那等于单次读 24MB、峰值 80~110MB
         * （本机有过堆紧张前科），且均分在分布不均时会白丢本来读得下的旧历史
         * ⇒ 改为「一个池子、最新优先」，见 pullInner()。
         * console 两份（plugin/speech_rule）由写入端 `CONSOLE_LOG_MAX_BYTES = 4MB` 自己封顶，
         * 走 readLogLines 的默认上限也不会超。
         */
        private const val MAX_LOG_READ_BYTES = 12L * 1024 * 1024

        /**
         * logback 滚动备份的文件名判别（12-08 复核后加）。
         *
         * 必须用**锚定正则**而不是 `startsWith("system_tts_")`：后者是黑名单式判据，
         * 只硬编码排除了 `system_tts_child.log` 一个名字，将来任何同前缀旁路文件
         *（child 改名、手工拷贝的备份）都会被当成滚动备份整份读进来，其行与主日志同源
         * ⇒ 日志页成批重复。
         *
         * 格式来源：`assets/logback.xml` 的 `${LOG_DIR}/system_tts_%d{yyyy-MM-dd}.%i.log`。
         * 该正则天然不匹配 `system_tts.log`（最新那份）与 `system_tts_child.log`。
         */
        private val RE_ROTATED_BACKUP = Regex("""^system_tts_\d{4}-\d{2}-\d{2}\.\d+\.log$""")

        // ===== 12-08（用户实报「重启后进日志页要空白几秒才显示」）：解析正则只编译一次 =====
        //
        // ## 现场
        // 重启 App 后**首次**进日志页，列表要空白几秒才有内容（切栏不复现——VM 挂在页面
        // 生命周期上，只有进程重启才重建 → 才重新 pull）。
        //
        // ## 根因：主日志逐行解析，而正则写在函数体里
        // `pull()` 回读三份日志共 2408 行（system_tts 尾 1500 + plugin 767 + speech_rule 141）；
        // console 两份走 `toConsoleEntry`（split，便宜），主日志 1500 行走 `toLogEntry`。
        // 那四条正则原本写在**函数体内**（`Regex("…").find(line)`），而 Kotlin 的
        // `Regex(pattern)` 每次都 `Pattern.compile`，**没有任何编译缓存**
        // ⇒ 每行都要重新编译 1~3 条重正则，再拿去做带回溯的匹配。
        //
        // ## 实测（本机同款 ARM，拿真机 system_tts.log 的尾 1500 行跑同一批数据）
        //   · 每行重新 compile + 匹配：**1728 ms**
        //   · 同一正则预先编译好、只匹配：**1222 ms**（⇒ 编译约占 30%）
        //   · 单次编译 0.34~0.75 ms ⇒ 1500~2400 次编译 = 0.5~1.8 s 纯编译开销
        //   · 把 .*? 收成 [^|]* 消掉回溯：1135 ms → **145 ms**（快 8 倍，命中数完全一致）
        // Python re 是 C 实现；Android 的 `java.util.regex` 同类模式一般还要慢 2~5 倍
        // ⇒ 用户看到的「几秒」就是这一段。
        //
        // ## 修法（两级，行为逐字不变）
        // ① 四条正则提成下面的常量，进程内只编译一次；
        // ② 占绝对多数的「带 § 书章」行走 [fastMainLogEntry] 的 split 快路径——**不碰正则**；
        //    真机 system_tts.log 实测 1500/1500 行都是这种。
        // ③ 少数残留行（MDC 全空的系统行、09-08 老格式、纯三段旧格式）才落到常量正则兜底，
        //    量级只有几十条，编译一次后不再重复付出。
        private val RE_LOG_11 = Regex(
            "^(\\d{4}-\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d\\.\\d{3}) \\|\\s*([A-Z]+)\\s*\\|\\s*(\\d*)\\s*\\|\\s*(.*?)\\s*\\|\\s*§(.*?)\\s*\\|\\s*(.*?)\\s*\\|\\s*(r[0-9a-z]{2,23}|)\\s*\\|\\s*(\\d*)\\s*\\|\\s*(\\d*)\\s*\\|\\s*(true|)\\s*\\|\\s*(.*)$"
        )
        /** 12-10：12 段式（末尾 isPreload 之后多一列 paraSeq）。只在段数命中时使用。 */
        private val RE_LOG_12 = Regex(
            "^(\\d{4}-\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d\\.\\d{3}) \\|\\s*([A-Z]+)\\s*\\|\\s*(\\d*)\\s*\\|\\s*(.*?)\\s*\\|\\s*§(.*?)\\s*\\|\\s*(.*?)\\s*\\|\\s*(r[0-9a-z]{2,23}|)\\s*\\|\\s*(\\d*)\\s*\\|\\s*(\\d*)\\s*\\|\\s*(true|)\\s*\\|\\s*(n\\d*)\\s*\\|\\s*(.*)$"
        )
        private val RE_LOG_7 = Regex(
            "^(\\d{4}-\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d\\.\\d{3}) \\|\\s*([A-Z]+)\\s*\\|\\s*(\\d*)\\s*\\|\\s*(.*?)\\s*\\|\\s*§(.*?)\\s*\\|\\s*(.*?)\\s*\\|\\s*(.*)$"
        )
        private val RE_LOG_5 = Regex(
            "^(\\d{4}-\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d\\.\\d{3}) \\|\\s*([A-Z]+)\\s*\\|\\s*(\\d+)\\s*\\|\\s*(.*?)\\s*\\|\\s*(.*)$"
        )
        private val RE_LOG_MDC_EMPTY = Regex(
            "^(\\d{4}-\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d\\.\\d{3}) \\|\\s*([A-Z]+)\\s*\\|\\s*\\|\\s*\\|\\s*(.*)$"
        )

        /** 失败指纹用：去 HTML 标签（`<font …>` / `<br>` 等） */
        private val RE_HTML_TAG = Regex("<[^>]*>")

        /** 失败指纹用：插件内部重试序号 `[0]` / `[1]`（不是失败原因，须去掉才折得起来） */
        private val RE_RETRY_SEQ = Regex("\\[\\d+]")

        // 内存日志滑动窗口上限：旧值50万条，插件日志每条可达数KB，长会话直接吃满256MB堆
        // （装机实测 OOM：画列表项时连80字节都分配失败）。完整历史仍由磁盘
        // cache/log/system_tts.log 承载，内存只保最近段。超限后按批裁最旧，不清空全部
        //
        // 12-08（用户令「日志要全部显示」）：20000 → 40000。来由是让**内存窗口 ≥ 单份文件上限**——
        // logback 的 SystemTTS appender 是 maxFileSize=10MB 按天+按大小滚动，主日志行平均
        // 约 250B ⇒ 单份文件最多约 4 万行。取同量级后，「文件里有的」就不会被内存窗口先裁掉。
        // ⚠️ 修正一条早前写错的因果：真正截掉书的**不是**这个内存窗口，而是回读时写死的
        // `takeLast(1500)`（已删除，见 readLogLines）——20000 > 1500，所以那时候内存窗口
        // 永远轮不到裁剪。这次改成整份读之后，倒灌量首次真正触到内存上限，才把 40000 顶到位。
        // 仍只作用于**主日志**：插件/朗读规则走各自的 AUX_MAX=500 缓冲，不占这里。
        // 12-08 实测（真机 system_tts.log 2960 行 / 675KB）：均长 160B、单条最长 363B，
        // ⇒ 按 10MB 满盘推算约 4.6 万行 / 正文约 7MB。Kotlin String 在 Java 9+ 是
        // 紧凑字符串（ASCII 1B、中文 2B），4 万条 × (对象头 ~16B + 均长 160B) ≈ 7~9MB，
        // 加上 SnapshotStateList 的引用数组 ~0.5MB ⇒ 约 10MB 常驻，远低于 256MB 堆。
        // 不在往 4 万以上加：这一步是「文件里有的都装得下」，再高只是白占内存。
        const val MAX_LOGS = 40000

        // 裁剪批量：让 size 长到 MAX+PRUNE_BATCH 再一次裁回 MAX，均摊掉逐条删头部的数组搬移开销
        const val PRUNE_BATCH = 1000

        // 插件/朗读规则日志独立缓冲上限（用户 09-08：不再混入主列表刷屏/挤占窗口）。
        // 条数 500 + 字符总量熔断 30 万（双保险：单条可长达数KB~十几KB，纯条数上限挡不住堆积）
        const val AUX_MAX = 500

        // 独立缓冲裁剪批量
        const val AUX_PRUNE = 100

        // 独立缓冲字符总量熔断线（message 字符数合计；超限按最旧裁，UTF-16 下约 0.6MB/缓冲）
        const val AUX_CHAR_BUDGET = 300_000L

        /**
         * 11-28：console 日志与主日志对齐时间窗时的**向前余量**。
         *
         * 同一秒内正文行与规则行谁先落盘不确定（规则跑在合成前，但落盘线程不同），
         * 硬按毫秒切会把「正文在、它对应的规则行被切掉」这种边界切反。
         * 2 秒足够覆盖落盘抖动，又不会把上一章的旧规则行放回来。
         */
        const val CONSOLE_WINDOW_SLACK_MS = 2_000L

        // 主流程日志监听器是否已全局注册（见 RouteSink 注释：防重复注册导致同一条日志多份）
        private val registered = java.util.concurrent.atomic.AtomicBoolean(false)

        // 支持的日志级别
        val LOG_LEVELS = listOf(
            LogLevel.ERROR,
            LogLevel.WARN,
            LogLevel.INFO,
            LogLevel.SUCCESS,
            LogLevel.DEBUG,
            LogLevel.TRACE
        )

        // 11-11 用户令：日志目录搬到 Download/chajian/log（文件管理器直接可见）；11-23 归拢到 chajian/uyue-utts/logs/utts。
        // 统一取 AppConst.logDir——它内部带可写探测，权限没给时自动退回旧私有目录。
        // ⚠️ 别在这里再写死 "cache/log"：那样会和 logback、子行、console 四处分叉。
        val file = File(AppConst.logDir, "system_tts.log")
    }

    val logs = mutableStateListOf<LogEntry>()

    /**
     * 磁盘回读是否**已经跑完一次**（12-21 二次）。
     *
     * 界面用它区分两个都"空列表"的状态：
     *  · `false` = 还在读盘 ⇒ 显示圆圈 + 「正在加载日志…」（与配置列表同观感）；
     *  · `true` 且列表仍空 = 确实没有日志 ⇒ 才写「列表为空」。
     * 过去两者共用空态分支，真机上就是「明明有 1.17 万行，页面先写几秒"列表为空"」。
     */
    val loadedOnce = mutableStateOf(false)

    // 插件/朗读规则日志独立缓冲（防刷屏/防OOM，09-08 保留）：始终记录、不挤占主列表窗口；
    // 勾选"插件日志/朗读规则日志"= 在主时间流中追加显示该缓冲（用户 09-09：恢复 09-08 改前的
    // 混排行为——看过程必须与"请求音频/获取成功"等结果流对照，"切换显示"把两者切断了）
    val pluginLogs = mutableStateListOf<LogEntry>()
    val speechRuleLogs = mutableStateListOf<LogEntry>()

    // 日志级别筛选（存储选中的日志级别 Int 值）
    val selectedLevels = mutableStateListOf<Int>()

    // @Deprecated 11-11：筛选弹窗整体删除，弹窗状态已无消费者。保留字段是为了避免
    // 其它分支/并行改动引用它时编译报错，下批确认无引用后连同 LogFilterDialog.kt 一起清。
    @Deprecated("筛选已挪进日志页吸顶区（11-11），此状态不再使用")
    val showFilterDialog = mutableStateOf(false)

    // 调试模式开关 - 在主时间流中追加/隐藏插件日志（默认隐藏，用户手动开启）
    val showPluginLogs = mutableStateOf(false)

    // 调试模式开关 - 在主时间流中追加/隐藏朗读规则日志（默认隐藏，用户手动开启）
    val showSpeechRuleLogs = mutableStateOf(false)

    // ===== 书 / 章范围（11-10 用户令「日志分小说、分章节」）=====
    // 语义：空值=不限；scopeBook 非空=只看该书；scopeChapter 非空=只看该章。
    // ⚠️ 这里的「切书」只切**日志查看范围**，绝不写 cunfang.txt、不动角色管理的当前书
    //（用户 11-10 明确：「切书就在日志里生效」）——所以状态只活在内存里、不持久化：
    // 重进日志页回到「全部」，避免上次的筛选把人困在一本书里看不到新日志。
    val scopeBook = mutableStateOf<String?>(null)
    val scopeChapter = mutableStateOf<String?>(null)

    /** 日志里出现过的书（按首次出现顺序，供切换弹窗列表用） */
    val knownBooks: List<String>
        get() = logs.asSequence()
            .mapNotNull { it.bookName.takeIf { b -> b.isNotBlank() } }
            .distinct()
            .toList()

    /**
     * 某本书下出现过的章，带每章条数。
     *
     * ⚠️ 排序口径（11-11 用户问「章节顺序不会错吧」后修正）：
     * 原来按「首次出现在日志流里的顺序」——顺序朗读时正确，**跳章就乱**
     * （先听第 15 章再回第 3 章 → 列表变成 15、3、4…）。
     * 现在改为按 `chajian/<ruleId>/data.json` 的书内真实章序排（与朗读规则判断章节同源），
     * 日志里没见过但书里有的章不列；书内序里找不到的章（旧日志/改过名）保序追在末尾。
     * 数据文件读不到时自动退回「首次出现顺序」，不会因此让列表变空。
     */
    fun chaptersOf(book: String): List<Pair<String, Int>> {
        val counts = logs.asSequence()
            .filter { it.bookName == book }
            .mapNotNull { it.chapterTitle.takeIf { c -> c.isNotBlank() } }
            .toList()
            .groupingBy { it }
            .eachCount()
        if (counts.isEmpty()) return emptyList()
        val seenOrder = LinkedHashSet<String>()
        logs.forEach { if (it.bookName == book && it.chapterTitle.isNotBlank())
            seenOrder.add(it.chapterTitle) }

        // 真实章序：读 data.json（内部按 mtime/size 缓存，切书前只读一次）
        val ruleId = runCatching {
            dbm.speechRuleDao.getAllEnabledWithoutCode().firstOrNull()?.ruleId
        }.getOrNull().orEmpty()
        val bookOrder = if (ruleId.isBlank()) emptyList()
        else runCatching {
            ChapterOrderFile.readChapterOrder(ruleId)
        }.getOrDefault(emptyList())

        val ordered = ChapterOrderFile.sortByBookOrder(bookOrder, seenOrder.toList())
        return ordered.mapNotNull { name ->
            counts[name]?.let { name to it }
        }
    }

    /**
     * 「按正文顺序排」（11-21 14:2x 用户拍板）用的章序数据：书名 → 章名列表（书内真实序）。
     * 与 chaptersOf 同源（ChapterOrderFile/data.json），供 LogGroups.build 的排序键用。
     * 只在朗读规则可用时返回单书映射；规则/文件不可用返回 null → build 退回时间原序。
     */
    fun chapterOrderMap(): Map<String, List<String>>? {
        val ruleId = runCatching {
            dbm.speechRuleDao.getAllEnabledWithoutCode().firstOrNull()?.ruleId
        }.getOrNull().orEmpty()
        if (ruleId.isBlank()) return null
        val order = runCatching { ChapterOrderFile.readChapterOrder(ruleId) }
            .getOrDefault(emptyList())
        if (order.isEmpty()) return null
        val book = runCatching { ChapterOrderFile.readBookName(ruleId) }.getOrDefault("")
        return if (book.isBlank()) null else mapOf(book to order)
    }

    /** 清掉书章范围（筛选弹窗「全部书籍」/ 切书后回到不限） */
    fun clearScope() {
        scopeBook.value = null
        scopeChapter.value = null
    }

    // DEBUG(D) 级开关（default = false，见 SystemTtsConfig.isDebugLogEnabled 的 initialValue）。
    // 12-21 用户口径：「debug 日志我本来就不看，都是 AI 分析才用到」——分析读的是磁盘文件
    //（system_tts.log / debug.log），与页面无关。所以关闭时 D 级行**在装载阶段就不进内存**，
    // 不再"先塞进列表再在显示层滤掉"（真机主日志 1.17 万行里 6373 行是 D 级，占 54%）。
    // 打开（目前 UI 无入口，仅配置项）时照常全量装载。
    // ⚠️ 若将来把开关加回界面：打开后必须**重读磁盘**（历史 D 级行在装载期已丢弃），
    // 现成做法是清空 logs 后再次 pull()。
    val showDebugLogs = com.github.jing332.tts_server_android.conf.SystemTtsConfig.isDebugLogEnabled

    /**
     * 主列表的装载闸（12-21）：DEBUG 关闭时 D 级行一律不进 `logs`。
     *
     * 这不是显示层过滤，而是**入列前**就拒收——`computeFilteredLogs` 的
     * 「空级别选择 = keep 恒真」快路径正依赖这条不变量（省掉一次上万条复制）。
     * 所有向主列表塞行的入口都必须过这道闸：pullInner 装载、routeEntry 实时流、
     * add(line)、旧子行文件一次性迁移。
     */
    private fun acceptsMainList(e: LogEntry): Boolean =
        showDebugLogs.value || e.level != LogLevel.DEBUG

    // 与系统日志同款时间戳格式：合并排序按字符串比较即可保持时序（等宽、字典序=时间序）
    private val auxTimeFormatter =
        java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US)

    val filteredLogs: List<LogEntry>
        get() = filteredLogsCache.value

    // ===== 12-11 晚（用户实报「朗读中上下滑卡顿，停读后顺滑」）=====
    // 这份列表原先是个纯 getter：朗读中每落一行日志，界面上好几处 derivedStateOf
    //（displayLogs / matchCount / bodyMatchCount …）各调它一次，每次都要从头跑
    //「合并 + sortedBy + 整卡归组」（主日志上限 40000 行）。合成每一笔落 3 行左右，
    // 于是同一份结果每秒被重算十几次，主线程被吃掉几十毫秒 ⇒ 手指上就是「滑不动」。
    // 用 derivedStateOf 缓存：依赖的 state（logs / 开关 / 级别）没变就只算一次，
    // 谁读都拿同一份 —— 语义完全不变，只是不再重复劳动。
    // by lazy：等下面那些 mutableStateOf 都初始化完，第一次被读时才建。
    private val filteredLogsCache by lazy { derivedStateOf { computeFilteredLogs() } }

    /** 原 filteredLogs 的 getter 体，原样搬到这里（返回值语义一字未改）。 */
    private fun computeFilteredLogs(): List<LogEntry> {
            // 勾选=全量混排（用户 09-09）：主列表与勾选的辅助缓冲按时间戳合并。
            // 不勾选=不混入（用户 10-03 拍板，推翻 09-09 的 ERROR/WARN 旁路放行）：
            // 插件/规则的黄警红错常年混在主时间流里搅乱主日志。唯一例外=朗读规则的
            // ERROR 红字仍放行（10-03 二次拍板）——「无可用API密钥/请求失败/降级兜底」
            // 这类规则侧报障是排障主线索；WARN 黄字与插件日志（含 ERROR）一律不混。
            // app 侧失败文案（获取失败/源错误/超时）本就在主日志，报障链不中断
            val showPlugin = showPluginLogs.value
            val showRule = showSpeechRuleLogs.value
            val levels = selectedLevels
            // DEBUG 开关关闭时：主列表的 D 级一并隐藏（插件/规则缓冲只在勾选时参与）
            val showDebug = showDebugLogs.value
            fun keep(e: LogEntry) =
                // 11-18 二改（用户令，推翻同日正交化）：「错误」=收窄**全部行**——
                // 主日志、朗读规则、插件一视同仁，勾错误后只留 ERROR/WARN。
                // 此前「混入行豁免级别过滤」会让规则 INFO 在错误视图里继续刷屏，与用户
                // 「点击错误应该只显示错误的筛选」的预期相反。混入开关=来源开关（勾了
                // 才把规则/插件缓冲**并进**列表），级别筛选=对合并后的列表整体收窄。
                // DEBUG 开关独立生效（关掉就看不到 D 级，混入行也一样）。
                (levels.isEmpty() || e.level in levels) &&
                    (showDebug || e.level != LogLevel.DEBUG)

            val pluginPart = if (showPlugin) pluginLogs else emptyList<LogEntry>()
            val rulePart =
                if (showRule) speechRuleLogs
                else speechRuleLogs.filter { it.level == LogLevel.ERROR }

            // 都不勾（或勾了但缓冲为空）：纯主列表直通，不建列表不排序
            if (pluginPart.isEmpty() && rulePart.isEmpty()) {
                // ===== 12-09 夜（用户令「筛选错误的时候，把这个卡筛选出来」）=====
                // 「错误」视图不再只留 ERROR/WARN **行**，而是留**含失败的整张卡**
                //（请求音频卡头 + 过程行 + 失败行 + 重试行）。
                // 旧口径（11-18「错误=收窄全部行」）会让卡头「请求音频」这条 INFO 行被滤掉，
                // 卡就组不起来、每行落成孤立裸行——用户实拍 18:44:46 的两张卡正是这样：
                // 只剩「超时：4.0s（预算 4s）」+ 正文，看不出这是哪一段、第几笔、为什么。
                // 判据与卡模型同源：同 reqId（一次请求的全部行）、或同段号键
                //（书+章+段，兜住并发下换发音人的另一笔）、或同行无归属的过程行
                //（空音频占位/使用兜底发音人，落盘时 MDC 为空）。
                if (isErrorsOnlyView(levels))
                    return inheritMissingBookChapter(keepWholeFailedCards(logs, showDebug))
                // 12-21：默认视图且无任何过滤条件时，耗时全在 `filter { keep(it) }` 复制
                // 上万条引用上（真机主日志 1.17 万行 / 6300 条空书章行，走这里的频率极高：
                // 每次进日志页、每次新日志到达的合并）。条件都放行时它就是恒真过滤，
                // 直接跳到补书章这一步（其内部全有书章时也会原样返回）。
                // 12-21 二改：DEBUG 关闭时 D 级行压根不在列表里（见 routeEntry / pullInner
                // 的装载期闸），所以空级别选择时 keep 必然恒真，不必再判 showDebug。
                if (levels.isEmpty()) {
                    // 12-21 二改（复核）：快路径必须交**独立实例**。inheritMissingBookChapter
                    // 在全有书章/全无书章时会原样返回传入的列表——那就是 vm 自持、会被原地
                    // 追加的 SnapshotStateList。下游靠「列表实例变了没」判要不要重建归组
                    // （TtsLogScreen 合批循环 src !== cur.logs、LogUiBuildCache 的 c.logs === src），
                    // 同一个活实例原地增删会被当成「没变化」，旧归组就配给了新内容。
                    // toList() 只复制引用（1.1 万条 ≈ 90KB、亚毫秒），换掉这个隐患很值。
                    val fast = inheritMissingBookChapter(logs)
                    return if (fast === logs) fast.toList() else fast
                }
                return inheritMissingBookChapter(logs.filter { keep(it) })
            }

            val source = ArrayList<LogEntry>(logs.size + pluginPart.size + rulePart.size)
            source.addAll(logs)
            source.addAll(pluginPart)
            source.addAll(rulePart)
            // 稳定排序：同毫秒内保持各缓冲内的到达顺序
            val merged = source.sortedBy { it.time }
            if (isErrorsOnlyView(levels))
                return inheritMissingBookChapter(keepWholeFailedCards(merged, showDebug))
            return inheritMissingBookChapter(merged.filter { keep(it) })
            // 注：搜索词不做过滤——搜索是定位(跳转+高亮)，由 TtsLogScreen/LogScreen 处理，
            // 保留完整列表便于查看匹配项的前后文
    }

    /** 是否处于「只看错误」态（ERROR+WARN 两档同选，与 isErrorsOnly() 同源） */
    private fun isErrorsOnlyView(levels: List<Int>): Boolean =
        levels.size == 2 && levels.contains(LogLevel.ERROR) && levels.contains(LogLevel.WARN)

    /**
     * 12-09 夜：**错误视图 = 含失败的整张卡**（用户令「把这个卡筛选出来」）。
     *
     * ## 为什么不能只筛行
     * 卡头「请求音频」是 INFO 行（`SystemTtsService.kt:1549` 唯一出口），
     * 「获取成功」是 SUCCESS 子行。只留 ERROR/WARN 就等于只留卡里的失败那一行，
     * 卡头/过程行全被滤掉 ⇒ `LogGroups.build` 组不起来 ⇒ 每行落成裸行。
     * 用户看到的「一段散成好几张卡、每张只有一行超时」就是这么来的。
     *
     * ## 保留判据（三个并集）
     *   ① 失败行本身（ERROR/WARN，且 DEBUG 开关放行）；
     *   ② 与失败行**同 reqId** 的全部行 —— 一次请求从卡头到收尾是同一个 reqId，
     *      这是最精确的「整张卡」边界（并发交错也不会拉错卡）；
     *   ③ 与失败行**同段号键**（书+章+段号）且**自身没有 reqId** 的行 —— 只兜
     *      落盘时 reqId 为空的老格式行/子行占位。12-10 白收窄：旧写法连「自带
     *      reqId、属于另一笔请求」的同段行也一并捞，等于把同段另一张**成功卡**
     *      拖进错误视图（重读同一段、预加载与播放同段各一笔都会命中）。
     * 孤儿过程行（空音频占位 / 使用兜底发音人：落盘时 MDC 为空，既无 reqId 也无段号）
     * 只能按「同书同章 + 与某条失败行相距 120 秒内」认领——**不能只按同书同章**，
     * 那会把整章几十条无关行全拉进错误视图。
     *
     * ## 一条失败都没有
     * 返回空列表（错误视图就该空着，界面走 `empty_errors_only` 占位）。**别退回「只剔 DEBUG」**
     * ——那等于整份日志原样返回，正是 12-10 用户报「筛选错误，出来的都是正确的卡」的根因。
     */
    private fun keepWholeFailedCards(input: List<LogEntry>, showDebug: Boolean): List<LogEntry> {
        // 12-21 复核：空表也交独立实例——透传 vm 自持的 SnapshotStateList 会让下游
        // 「列表实例变了没」的判等在原地追加时失效（内容为空时无害，但别留第二种特例）。
        if (input.isEmpty()) return emptyList()
        val failReqIds = HashSet<String>()
        val failSegKeys = HashSet<String>()
        // 失败行的 (书,章) → 该章内失败行的时间戳（毫秒），给孤儿过程行判 120 秒窗
        val failTimesInChapter = HashMap<String, MutableList<Long>>()
        var anyFail = false
        input.forEach { e ->
            if (e.level != LogLevel.ERROR && e.level != LogLevel.WARN) return@forEach
            anyFail = true
            if (e.reqId.isNotEmpty()) failReqIds.add(e.reqId)
            if (e.paraIndex >= 0 && e.bookName.isNotBlank()) failSegKeys.add(segKeyOf(e))
            if (e.bookName.isNotBlank()) {
                val k = e.bookName + "\u0000" + e.chapterTitle
                failTimesInChapter.getOrPut(k) { ArrayList() }.add(timeMsOf(e.time))
            }
        }
        // ===== 12-10 白天修（用户实报「筛选错误，出来的都是正确的卡」的真正根因）=====
        // 上一版（f3196b33）只堵了「孤儿过程行」那条路，这里才是主路：
        // 旧写法 `input.filter { showDebug || it.level != DEBUG }` **只排除 DEBUG**，
        // 等于把 INFO/SUCCESS 整份日志原样返回——注释写的是「只留 ERROR/WARN」，
        // 实现却差了十万八千里（注释与实现不符，本次一并订正）。
        // 真机实证（2026-12-10 09:17~09:36 的 system_tts.log，1059 行 / 1192 条）：
        // **ERROR/WARN 一条都没有**，于是「错误」视图 = 全部 1192 条 ⇒ 屏幕上
        // 09:23:22~09:23:29 那串 41~44/111 的成功卡全都是这条兜底漏出来的。
        // 正确口径：错误视图只留 ERROR/WARN 行（没有失败 ⇒ 空列表，界面走空态占位）。
        if (!anyFail)
            return input.filter { it.level == LogLevel.ERROR || it.level == LogLevel.WARN }

        val out = ArrayList<LogEntry>(input.size)
        input.forEach { e ->
            val levelKeep = (e.level == LogLevel.ERROR || e.level == LogLevel.WARN) &&
                (showDebug || e.level != LogLevel.DEBUG)
            val byReq = e.reqId.isNotEmpty() && failReqIds.contains(e.reqId)
            // 同段号兜底：**只兜没有 reqId 的行**（旧格式行 / 子行占位）。
            // 12-10 白：自带 reqId 却不属于任何失败请求的行，属于**另一笔请求 = 另一张卡**，
            // 哪怕书章段号完全相同也不该进错误视图——否则「这一段先前失败过、后来重读成功」
            // 的成功卡会整张被捞进来（用户报的「出来的都是正确的卡」的另一条来路）。
            // 重试/切备用是**复用同一个 reqId**（SystemTtsService 重登录注释），
            // 所以失败卡的收尾行仍由 byReq 兜住，不会因收窄而丢行。
            val bySeg = e.reqId.isEmpty() && e.paraIndex >= 0 && e.bookName.isNotBlank() &&
                failSegKeys.contains(segKeyOf(e))
            // 孤儿过程行：**只有真正缺归属的**（落盘时 reqId 与段号都为空：空音频占位 /
            // 使用兜底发音人）才允许按「同书同章 + 120 秒内有失败行」认领，判据与
            // LogGroups.attachProcessRow 同源。
            // ===== 12-10 修（用户实报「筛选错误，正确的也选出来了」）=====
            // 旧写法只有 !byReq && !bySeg，漏了这个前提：任何**自带 reqId+段号、只是没失败**
            // 的正常行（成功卡整条）都会因「同章 120 秒内有某条失败」被一并捞进错误视图。
            // 真机实证：01:20 段里 01:20:02/09/17/22 四张成功卡（各 1~4/111）全被带出，
            // 只因同章 01:20:38 有一条失败。加 orphanRow 前提后成功卡不再入选。
            val orphanRow = e.reqId.isEmpty() && e.paraIndex < 0
            val byOrphan = !byReq && !bySeg && orphanRow && e.bookName.isNotBlank() &&
                failTimesInChapter[e.bookName + "\u0000" + e.chapterTitle]
                    ?.any { kotlin.math.abs(it - timeMsOf(e.time)) <= 120_000L } == true
            if (levelKeep || byReq || bySeg || byOrphan) out.add(e)
        }
        return out
    }

    private fun segKeyOf(e: LogEntry): String =
        e.bookName + "\u0000" + e.chapterTitle + "\u0000" + e.paraIndex

    /** 时间串 → 毫秒（`yyyy-MM-dd HH:mm:ss.SSS`；解析失败返回 Long.MIN_VALUE，永不匹配） */
    private fun timeMsOf(t: String): Long =
        runCatching { ERROR_FILTER_FMT.parse(t)?.time ?: Long.MIN_VALUE }
            .getOrDefault(Long.MIN_VALUE)

    /**
     * 11-28 晚（用户实报「又是没放对位置的日志」）：给**缺书章的行**按时间就近继承书章。
     *
     * ## 为什么要做在这一层，而不是 `LogGroups.build` 里
     * 筛选（`TtsLogScreen.displayLogs` 的 `bookName == b`）发生在 build **之前**，
     * build 拿到的已经是筛过的列表。若继承只在 build 里做，磁盘上的旧行一旦按章筛选
     * 就**直接消失**（判据看的是原始 `bookName`，那时还是空的）。
     * 本方法是所有下游（筛选 / build / 吸顶 / 计数）的共同上游，做在这里才一次到位。
     *
     * ## 哪些行会缺书章（真机 system_tts.log 2145 行里有 27 条）
     * 两类，都是**落盘时没有 MDC 上下文**，不是「没有归属」：
     *   · `Synthesize Interrupted`：在 `catch` 里打，此时 normalEvent 的 finally 已清 MDC；
     *   · `使用兜底发音人`：`NormalEvent.StandbyTts` 是独立事件，不在任何 MDC 作用域里；
     *   · 另有会话级事件（initialize / service destroy / close ×19）——它们确实无归属。
     * 前两类在源头补 MDC 后**新行**会自带书章；本方法兜的是**磁盘上已有的历史行**
     * （用户不会清日志，历史行还要能按章筛选、按章定位）。
     *
     * ## 继承口径
     * 时间上最近的带书章行：**前一条优先**，前面没有（冷启动头部）才用后一条。
     * 真机验证（2026-11-28 那份日志）：三条错位行全部归位——
     *   `17:48:39.758` → 第34章（紧跟同段成功行 8ms）、
     *   `18:11:08.553` → 第35章（同上）、
     *   `18:21:01.624` → 第35章（夹在同段预合成失败与请求行之间）。
     *
     * ## 为什么不整段沉底（上一版的做法）
     * 沉底把「正文中间的行」挪到页面末尾，正是用户这次报的问题；而塞进全局回落章
     * 又会把页首的启动行塞给最后读的那一章（上一版修掉的「整块跑到最前」）。
     * 两者都是拿**全局**答案填**局部**空缺，必然有一头错。就近继承是局部的，两头都对。
     *
     * 整份日志一条带书章的行都没有时（空日志/全被裁掉），原样返回，不做任何猜测。
     */
    private fun inheritMissingBookChapter(list: List<LogEntry>): List<LogEntry> {
        if (list.isEmpty()) return list
        // 快路径：全都有书章（绝大多数情况，含勾选插件/规则混排后）→ 不复制任何对象
        if (list.none { it.bookName.isBlank() }) return list
        val n = list.size
        val books = arrayOfNulls<String>(n)
        val chapters = arrayOfNulls<String>(n)
        // 前向：记住最近一条带书章的行
        var lb = ""
        var lc = ""
        for (i in 0 until n) {
            val e = list[i]
            if (e.bookName.isNotBlank()) {
                lb = e.bookName
                lc = e.chapterTitle
            }
            books[i] = lb
            chapters[i] = lc
        }
        // 反向补空：前面没有任何带书章的行时（冷启动头部），用后面最近的
        var rb = ""
        var rc = ""
        for (i in n - 1 downTo 0) {
            val e = list[i]
            if (e.bookName.isNotBlank()) {
                rb = e.bookName
                rc = e.chapterTitle
            }
            if (books[i].isNullOrBlank()) {
                books[i] = rb
                chapters[i] = rc
            }
        }
        if (books.none { !it.isNullOrBlank() }) return list // 整份都推不出 → 原样返回
        return list.mapIndexed { i, e ->
            if (e.bookName.isNotBlank()) e
            else {
                val b = books[i].orEmpty()
                val c = chapters[i].orEmpty()
                if (b.isBlank() && c.isBlank()) e else e.copy(bookName = b, chapterTitle = c)
            }
        }
    }

    // 按类型路由日志到对应缓冲（主列表 / 插件缓冲 / 规则缓冲）。
    // 双保险裁剪：条数上限 + 字符总量熔断（超长条目堆积时按最旧裁，与条数无关）
    private val pluginChars = java.util.concurrent.atomic.AtomicLong()
    private val ruleChars = java.util.concurrent.atomic.AtomicLong()

    // Console 通道（插件 JS / 朗读规则 JS）的 LogEntry 不带 time，到达时补打时间戳，
    // 供勾选后与主列表按时间混排（logback 通道的日志自带时间戳，走 else 分支不覆盖）
    /**
     * 给 console 日志（插件/朗读规则）补书章（11-11 新增）。
     *
     * 这两类日志由 Console.write 产生，只有 level/message，没有书章；
     * 日志页按书过滤时 `filter { it.bookName == b }` 会把它们全部丢掉。
     * 这里用 SysttsLogger 记录的"当前书章"补上（规则分析阶段 MDC 里还没有书章，
     * 所以不能从 MDC 取）。
     *
     * 已经是带书章的条目不覆盖（幂等）；上下文为空时保持原样，退化为旧行为。
     */
    private fun stampBookChapter(entry: LogEntry): LogEntry {
        if (entry.bookName.isNotBlank()) return entry
        // 11-22 02:4x（用户实报「书章就绪那行位置不对」）：自描述行用自己的书章。
        // 「【书章就绪】书 · 章」自带权威书章（规则刚从 data.json 解析出来），
        // 比上下文猜的准——跨章第一笔播放请求还没落日志时，上下文仍是上一章，
        // 会把这条章首宣告排到上一章末尾。段号置 -1=章首，排在它宣告那一章正文之前。
        // 与 persistConsole（落盘路径）同一口径，两路同源。详见 SysttsLogger.parseChapterReadyLine。
        SysttsLogger.parseChapterReadyLine(entry.message)?.let { (book, chapter) ->
            return entry.copy(bookName = book, chapterTitle = chapter, paraIndex = -1)
        }
        val (book, chapter) = SysttsLogger.currentBookChapter()
        if (book.isBlank()) return entry
        // 11-21 14:5x（用户终裁「全按正文顺序 100% 不串」）：console 日志（插件/
        // 朗读规则）补上当前段号——排序键需要 paraIndex 才能把它插进正确段的位置，
        // 否则只能堆章尾。段号随书章上下文同生命周期（主流程请求行推进）。
        val para = SysttsLogger.currentParaIndex()
        return entry.copy(bookName = book, chapterTitle = chapter, paraIndex = para)
    }

    @Synchronized
    private fun stampTime(entry: LogEntry): LogEntry =
        if (entry.time.isEmpty())
            entry.copy(time = auxTimeFormatter.format(System.currentTimeMillis()))
        else entry

    // 「相邻」判据必须看**到达序**，不是各缓冲自己的末条（10-12 用户实拍实锤）：
    // 插件/朗读规则日志走独立缓冲，缓冲内相邻 ≠ 屏幕上相邻——千问插件持续 404 时，
    // 34 个**不同句子**各失败一次，在插件缓冲里是连续 34 条同指纹 ⇒ 被折成「失败 ×34」
    //（截图 11:48:50–11:49:47），而屏幕上这 34 条之间夹着 源错误/重试/切备用/成功。
    // 这里记住到达序上最后一次落库的条目与它属于哪条缓冲：插件/规则只在「上一条就是本缓冲末条」
    // 时才允许折叠；主流程任何一条进来都把相邻打断。
    private var lastArrival: LogEntry? = null
    private var lastArrivalKind: Int = -1 // 0=主流程 1=插件 2=朗读规则

    private fun routeEntry(entry: LogEntry) {
        val isPlugin = entry.isPluginLog
        val isRule = entry.isSpeechRuleLog
        when {
            isPlugin || isRule -> {
                val stamped = stampTime(entry)
                val target = if (isPlugin) pluginLogs else speechRuleLogs
                val chars = if (isPlugin) pluginChars else ruleChars
                val kind = if (isPlugin) 1 else 2
                // 相邻同因合并（10-11 用户令「相同原因的失败视为相同，日志可以×2、×3」）：
                // 与末条同指纹则并入计数，不再新增条目。10-05 曾因「×2 让人困惑」撤掉折叠，
                // 但那时的真根因是 SysttsLogger 监听器重复注册（同一条日志被投递两遍，
                // 已在 1bf6a74 修为 RouteSink 单例）——现在折叠反映的是真实重复次数。
                // ⚠️ 只有「屏幕上相邻」才折（10-12）：见上方 lastArrival 注释
                val contiguous = lastArrivalKind == kind && lastArrival === target.lastOrNull()
                val merged = if (contiguous) mergeInto(target, stamped) else null
                if (merged == null) {
                    target.add(stamped)
                    chars.addAndGet(stamped.message.length.toLong())
                } else {
                    // 并入末条：先扣旧串长度、再加新串长度（message 保留首条原文，
                    // 只更新计数与末条时间，避免长度记账漂移）。
                    // ⚠️ chars 是 AtomicLong，addAndGet 只收 Long——两个 Int 相减必须显式 toLong()
                    //（CI 38138740502 实锤：Argument type mismatch: actual Int, but Long was expected）
                    chars.addAndGet((merged.newLen - merged.oldLen).toLong())
                }
                lastArrival = target.lastOrNull()
                lastArrivalKind = kind
                // 条数裁剪
                val overflow = target.size - AUX_MAX
                if (overflow >= AUX_PRUNE) {
                    repeat(overflow) {
                        val removed = target.removeAt(0)
                        chars.addAndGet(-removed.message.length.toLong())
                    }
                }
                // 字符总量熔断（防超长条目堆积）
                while (chars.get() > AUX_CHAR_BUDGET && target.size > 1) {
                    val removed = target.removeAt(0)
                    chars.addAndGet(-removed.message.length.toLong())
                }
            }
            else -> {
                // 主流程日志同样折叠（10-11 用户令「不管是插件还是朗读规则还是正常的日志」）：
                // 应用层失败链重试风暴同因刷屏也收成一条 ×N。
                // 主流程沿用「重试行不打断相邻」的老口径（同一次请求内的重试链要折出 ×2）
                // 12-21：DEBUG 关闭时 D 级行根本不进主列表（历史行在 pullInner 装载期已滤掉，
                // 这里挡住实时流入的 console.debug）。分析用的磁盘文件不受影响。
                if (!acceptsMainList(entry)) return
                val merged = mergeInto(logs, entry)
                if (merged == null) {
                    logs.add(entry)
                }
                lastArrival = logs.lastOrNull()
                lastArrivalKind = 0
                val overflow = logs.size - MAX_LOGS
                if (overflow >= PRUNE_BATCH) {
                    repeat(overflow) { logs.removeAt(0) }
                }
            }
        }
    }

    /** 合并结果：新长度与旧长度之差（供字符记账） */
    private class MergeResult(val oldLen: Int, val newLen: Int)

    /** 重试行判据（「开始第 N 次重试」）：折叠时它不算「打断相邻」的日志 */
    private fun isRetryRow(e: LogEntry): Boolean =
        e.level == LogLevel.WARN && e.message.contains("次重试")

    /**
     * 相邻同因合并（10-11 用户令）：
     * 与本条**同级别**、且**原因指纹相同**的最近一条失败/警告，把本条并入它——
     * 计数 +1、记下末条时间（行头显示「首末完整时间」），message 保留首条原文。
     * 返回 null 表示未合并（调用方照常 add）。
     *
     * 「相邻」的口径（关键）：**重试行不打断相邻**。真实失败链是
     *   请求音频 → 获取失败 → 「开始第 1 次重试」 → 获取失败 → 到达上限 → 切兜底 → 成功
     * 两次「获取失败」中间夹着重试行；若按字面严格相邻，用户要的 ×2 永远折不出来
     *（10-11 模拟实锤：严格口径下两条获取失败各 ×1）。重试行属于同一条失败链的
     * 过程噪声，故向后越过它去找上一条失败；合并时把被越过的重试行一并吸收
     *（次数已由 ×N 表达，留着重试行反而是同一件事说两遍）。
     * 非重试行的其他日志（切备用/成功/请求音频）照旧打断相邻——这正是用户要的
     *「相邻」的本意：不跨事件合并。
     *
     * 指纹口径（`failureFingerprint`）：去 HTML 标签 → 去首尾空白 → 去掉插件内部
     * 重试序号 `[0]`/`[1]`（序号不是失败原因，不去掉则同一次失败的各次重试会被
     * 当成不同原因而折不起来）。数字本身保留：HTTP-404 与 HTTP-401 是不同原因。
     */
    private fun mergeInto(target: MutableList<LogEntry>, entry: LogEntry): MergeResult? {
        if (entry.level != LogLevel.ERROR && entry.level != LogLevel.WARN) return null
        // ===== 12-22：带 reqId 的失败/重试行**不折叠** =====
        // 主流程的 ERROR（源错误/超时）与 WARN（开始第 N 次重试/预热失败）都带
        // reqId，它们是请求卡失败链的一环：LogScreen 把每条 ERROR 当一次失败、
        // 按「第 N 次」逐条编号渲染（12-09/12-12 定案「失败原因逐条列」）。
        // 若在这里把相邻同因两条折成一条 repeatCount，卡上就只剩一次失败原因、
        // 「失败 ×2」缩成「失败」——正是用户报「重试如果获取失败了，那不是得
        // 显示失败吗」的隐形杀手（本轮实锤：源错误两条只差一个尾随空格才侥幸
        // 没被折叠）。折叠只保留给插件/朗读规则裸行刷屏：Console 通道日志没有
        // reqId、也不进请求卡，×N 语义由裸行行尾「（×N）」表达。
        if (entry.reqId.isNotEmpty()) return null
        val fp = failureFingerprint(entry.message) ?: return null
        // 向后越过重试行，找最近一条非重试日志
        var i = target.lastIndex
        while (i >= 0 && isRetryRow(target[i])) i--
        if (i < 0) return null
        val last = target[i]
        if (last.level != entry.level) return null
        if (fp != failureFingerprint(last.message)) return null
        val oldLen = last.message.length
        val merged = last.copy(
            repeatCount = last.repeatCount + 1,
            // 末条时间：首末范围用。末条本身也可能是合并来的，它的 endTime 已是更新的那个
            endTime = entry.time.ifEmpty { last.endTime },
        )
        target[i] = merged
        // 吸收被越过的重试行（i 之后的都只可能是重试行——上面循环保证了这一点）
        if (i < target.lastIndex) {
            repeat(target.size - 1 - i) { target.removeAt(target.lastIndex) }
        }
        return MergeResult(oldLen, merged.message.length)
    }

    /** 失败原因指纹（同因判据）；空正文返回 null=不参与合并 */
    private fun failureFingerprint(message: String): String? {
        // 12-08：两条正则改用常量（原写法在函数体里 `Regex("…")`，每调用一次重编译一次；
        // 本方法在每条 WARN/ERROR 进来时被调 1~2 次，是回读期的第二处编译开销）
        val s = message
            .replace(RE_HTML_TAG, "")
            .replace(RE_RETRY_SEQ, "") // 插件内部重试序号 [0]/[1]
            .trim()
        return s.ifEmpty { null }
    }
    
    // 11-15：`toggleLevel()` 随分级筛选条一起删除——它的唯一调用点就在那条筛选条自己的
    // 胶囊里（自指死链），级别筛选从未有过真正的入口。`selectedLevels` 保留为
    // 「只看错误」三态开关的存储底座（showAllLevels / showErrorsOnly / isErrorsOnly）。
    
    fun clearFilter() {
        selectedLevels.clear()
    }

    /** 显示范围=全部（用户 09-08 简化：级别键退役，只留三态） */
    fun showAllLevels() {
        selectedLevels.clear()
    }

    /** 显示范围=只看错误+警告（排障态） */
    fun showErrorsOnly() {
        selectedLevels.clear()
        selectedLevels.add(LogLevel.ERROR)
        selectedLevels.add(LogLevel.WARN)
    }

    /** 当前是否为"只看错误"态 */
    fun isErrorsOnly(): Boolean =
        selectedLevels.toList() == listOf(LogLevel.ERROR, LogLevel.WARN)

    /**
     * 清空日志。
     *
     * ⚠️ 11-10 修「清空后继续朗读，日志出现一片红，重启 TTS 才正常」：
     * 旧实现在这里 `f.delete()` 掉了 `system_tts_*.log` 等滚动备份——那是 **logback 的
     * RollingFileAppender 正在持有的文件**。删掉后它的句柄失效，之后每次写日志都抛异常；
     * 异常又被当成一条 ERROR 日志写回日志界面，于是自激成一片红，直到服务重启、
     * logback 重新打开文件才恢复——与用户「重启 TTS 就好了」的观察完全吻合。
     *
     * 现在的口径：
     * ① 主文件只用 **截断**（FileWriter(false) 保留 inode，logback 句柄继续有效），**绝不 delete**；
     * ② 滚动备份与 debug/crash 文件一律不动，交给各自的滚动策略老化
     *   （system_tts 10MB/1天、debug 10MB/2份、crash 2MB/3份，本来就会自己清理）；
     * ③ 清空本身失败不再回灌进日志列表（那会制造新的红字），只写 Logcat。
     *
     * ⚠️ 11-11 二次修（用户实报「我都已经全都删除了，还冒出莫名其妙的获取成功日志」）：
     * ①只截断了主文件，但页面回读还有 **三个** 文件：
     *   `system_tts_child.log`（11-11 合并回主日志前的旧成功子行文件；升级用户盘上可能还有）、
     *   `plugin.log` / `speech_rule.log`（pullConsoleFile 读）。
     * 内存清了、这几份没清 ⇒ 下次进日志页（或 VM 重建、切书重载）pull() 又把旧行读回来，
     * 表现就是"删掉的成功日志又自己冒出来"，而且**只有成功子行、没有对应的请求行**
     *（请求行在主文件里，已被截断）——正是用户看到的那片孤立「获取成功」。
     * ②这三份都不是 logback 持有的句柄（子行是每次 FileWriter(append) 现开现关，
     *   console 是 persistConsole 里同款写法），因此同样用**截断**而不是 delete，
     *   既清干净也不会让写入端句柄失效。
     */
    fun clear() {
        logs.clear()
        pluginLogs.clear()
        speechRuleLogs.clear()
        // 主日志 + 三份回读来源一起截断：清空必须是"清空所有会被读回来的东西"，
        // 只清主文件等于给下次进页面留了一份"复活数据"。
        clearAuxFile(file)
        // 旧版遗留文件：已合并回主日志后不再产生新内容，但升级用户盘上可能还有，
        // 顺手清掉（留着只会让人以为"还有个文件没用上"）
        clearAuxFile(File(file.parentFile, "system_tts_child.log"))
        clearAuxFile(consoleFile(isPlugin = true))
        clearAuxFile(consoleFile(isPlugin = false))
        // ⚠️ 11-11 复盘补漏：弹窗里还列着「调试日志」「崩溃日志」和一堆轮转旧文件，
        // 但清空**从来没碰过它们**——用户在弹窗里看得见、点全部清空却清不掉，
        // 正是「清空只清一半」这个毛病的又一次。这里把目录里其余文件也一并处理。
        clearOtherLogFiles(
            liveNames = listOf(
                file.name, "system_tts_child.log", "plugin.log", "speech_rule.log"
            )
        )
    }

    /**
     * 清掉日志目录里除 [liveNames] 以外的文件（11-11 复盘补漏）。
     *
     * 分两种：logback 正持句柄的（debug.log / crash.log）**截断**；其余（轮转出来的
     * *_日期.log 备份）**直接删**——它们已经是"另一个文件"，logback 早切换过去了，
     * 留着只是占地方。
     */
    private fun clearOtherLogFiles(liveNames: List<String>) {
        val dir = file.parentFile ?: return
        val live = liveNames.toSet()
        val heldByLogback = setOf("debug.log", "crash.log")
        runCatching {
            dir.listFiles()?.forEach { f ->
                if (!f.isFile || f.name in live) return@forEach
                runCatching {
                    if (f.name in heldByLogback) FileWriter(f, false).use { it.write(CharArray(0)) }
                    else f.delete()
                }
            }
        }.onFailure { Log.e(TAG, "clearOtherLogFiles: ", it) }
    }

    /**
     * 按书清理日志（11-15 晚用户令：吸顶区书框右端加红叉，点了就清这本）。
     *
     * 三处一起改，少一处就"清不干净、下次进页面又冒出来"：
     *  1. 内存：logs/pluginLogs/speechRuleLogs 里匹配的条目移除，页面立刻少掉；
     *  2. 磁盘 plugin.log / speech_rule.log：现开现关写的，直接读→过滤→重写；
     *  3. 磁盘 system_tts.log：logback 持着句柄。先把它从 root logger 摘下来
     *     （appender.stop() 会关掉文件），过滤重写完成后再 start() + addAppender 挂回。
     *     摘挂之间只有几十毫秒，这期间的日志会走 logcat/debug.log、不进 system_tts.log
     *     —— 丢的是"按下红叉这一下"的几行，换来的是能安全重写（不停写就只能整份清空）。
     */
    fun clearByBook(book: String) = clearMatchingLogs(book, null)

    /** 按章清理日志（章框右端红叉）。 */
    fun clearByChapter(book: String, chapter: String) = clearMatchingLogs(book, chapter)

    private fun clearMatchingLogs(book: String, chapter: String?) {
        val hit: (String, String) -> Boolean = { b, c ->
            b == book && (chapter == null || c == chapter)
        }
        viewModelScope.launch(Dispatchers.IO) {
            withMain {
                logs.removeAll { hit(it.bookName, it.chapterTitle) }
                pluginLogs.removeAll { hit(it.bookName, it.chapterTitle) }
                speechRuleLogs.removeAll { hit(it.bookName, it.chapterTitle) }
            }
            listOfNotNull(consoleFile(isPlugin = true), consoleFile(isPlugin = false))
                .forEach { rewriteFiltered(it, hit) }
            rewriteMainFiltered(hit)
        }
    }

    /** 主日志「按书/章过滤重写」：摘 appender → 重写 → 挂回（见 clearByBook 注释）。 */
    private fun rewriteMainFiltered(hit: (String, String) -> Boolean) {
        runCatching {
            val ctx = org.slf4j.LoggerFactory.getILoggerFactory()
                as? ch.qos.logback.classic.LoggerContext
            val root = ctx?.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)
            val app = root?.getAppender("SystemTTS")
            if (root == null || app == null) {
                // 拿不到 logback 句柄（配置被改/换了实现）：退回直接重写，宁可可能丢后续写入
                rewriteFiltered(file, hit)
                return
            }
            root.detachAppender(app)
            runCatching { app.stop() }
            try {
                rewriteFiltered(file, hit)
            } finally {
                runCatching {
                    // ⚠️ 12-16 修「删掉某本书的日志后，之后朗读日志不再生成」：
                    // `app.stop()` 会连带把 rollingPolicy / triggeringPolicy 一起停掉
                    // （RollingFileAppender.stop 里各调用一次 stop()），而
                    // RollingFileAppender.start() 第一步就检查 triggeringPolicy.isStarted()，
                    // 没启动就直接 return（WARN "TriggeringPolicy has not started.
                    // RollingFileAppender will not start"）⇒ 挂回去的 appender 仍是 stopped 状态，
                    // 之后每条 system_tts 日志都被丢弃，system_tts.log 永远停在删除那一刻。
                    // 按 logback 正常装配顺序：先把两个 policy 重新 start()，再 start() appender。
                    // （JVM 上用 logback 1.5.7 复现：不先起 policy 时 app.isStarted 仍为 false、
                    // 重写后的文件 0 字节；先起 policy 后 true、"after" 行正常落盘。）
                    val rfa = app as? ch.qos.logback.core.rolling.RollingFileAppender<*>
                    rfa?.rollingPolicy?.takeIf { !it.isStarted }?.start()
                    rfa?.triggeringPolicy?.takeIf { !it.isStarted }?.start()
                    app.start()
                    root.addAppender(app)
                    if (!app.isStarted) Log.e(TAG, "SystemTTS appender 重启后仍未启动")
                }.onFailure { Log.e(TAG, "重新挂回 SystemTTS appender 失败: ", it) }
            }
        }.onFailure { Log.e(TAG, "rewriteMainFiltered: ", it) }
    }

    /**
     * 文本日志过滤重写（plugin/speech_rule/主日志通用）。
     * 行格式：`时间 | 级别 | configId | 角色 | §书名 | 章名 | 正文`；正文里可能有 " | "，
     * 所以 split 必须 limit=7，把正文整段留给最后一段。
     */
    private fun rewriteFiltered(f: File, hit: (String, String) -> Boolean) {
        runCatching {
            if (!f.exists() || f.length() == 0L) return
            val kept = f.readLines().filterNot { line ->
                val p = line.split(" | ", limit = 7)
                if (p.size < 7) return@filterNot false
                hit(p[4].trim().removePrefix("§"), p[5].trim())
            }
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(if (kept.isEmpty()) "" else kept.joinToString("\n", postfix = "\n"))
            if (!tmp.exists()) return
            if (!tmp.renameTo(f)) {
                f.delete()
                tmp.renameTo(f)
            }
        }.onFailure { Log.e(TAG, "rewriteFiltered(${f.name}): ", it) }
    }

    /**
     * 单删一个日志文件（11-11 用户令「每一项可以单独删除」）。
     *
     * ## 为什么分两种处理
     * **logback 正持着句柄的文件**（system_tts.log / debug.log / crash.log）只能截断：
     * 一旦 delete，RollingFileAppender 的句柄失效，之后每次写都抛异常，异常又被当 ERROR
     * 回灌日志界面 → 自激成一片红，直到重启（11-10 踩过，代价是用户以为坏了）。
     * 其余文件（子行、console、轮转出来的备份）都是「每次现开现关」的写法，直接删掉干净利落，
     * 不会留下 0 字节的空壳占着列表。
     *
     * ## 删完要重读
     * 内存里三个缓冲是磁盘的投影，单删一个文件后立刻清空+重新 pull，
     * 保证界面显示的就是磁盘上真实剩下的东西（而不是删了还挂在列表里）。
     */
    fun clearFile(f: File) {
        if (!f.exists()) return
        val heldByLogback = f.name == "system_tts.log" ||
            f.name == "debug.log" ||
            f.name == "crash.log"
        runCatching {
            if (heldByLogback) FileWriter(f, false).use { it.write(CharArray(0)) }
            else f.delete()
        }.onFailure { Log.e(TAG, "clearFile: ", it) }

        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                withMain {
                    logs.clear()
                    pluginLogs.clear()
                    speechRuleLogs.clear()
                }
                pull()
            }.onFailure { Log.e(TAG, "clearFile reload: ", it) }
        }
    }

    /** 截断一个日志文件（保留 inode，不用 delete——写入端句柄继续有效） */
    private fun clearAuxFile(f: File?) {
        if (f == null) return
        runCatching {
            if (f.exists()) FileWriter(f, false).use { it.write(CharArray(0)) }
        }.onFailure {
            // 只进 Logcat：这里若 logs.add(ERROR)，用户会看到「清空失败」的假红字，
            // 而真正的原因（文件被占用等）他既看不懂也没法处理
            Log.e(TAG, "clear: ", it)
        }
    }


    /**
     * 主日志「带 § 书章」行的 split 快路径（12-08 新增，治「重启后进日志页空白几秒」）。
     *
     * ## 为什么可以不走正则
     * logback 的 SystemTTS appender 是按固定列宽写的（见 assets/logback.xml 的 pattern）：
     * ```
     * time | LEVEL | configId | roleName | §book | chapter | reqId | para | paraTotal | isPreload | msg
     * ```
     * 「正文永远在最后一列、中间列都不会含 ` | `」是这个格式的既定契约——所以**按 ` | ` 切**，
     * 给最后一列设 limit，就能无损还原，不需要非贪婪匹配 + 回溯。
     *
     * ## 与原来那四条正则的**判据逐条对齐**（不许放宽，放宽会吃掉别的格式）
     * · 时间列必须严格是 `yyyy-MM-dd HH:mm:ss.SSS`（原正则的 `\\.\\d{3}` 是硬要求）；
     * · 级别列必须全大写字母（原正则 `[A-Z]+`）；
     * · configId 列可空、非空时必须是数字（原正则 `(\\d*)`）；
     * · 第 5 列必须带 `§` 书章标记（原正则的 `§` 是这一族的唯一判别）；
     * · 11 段式要**先校验 reqId / para / paraTotal / isPreload 四列**（reqId 为空或以 r 开头
     *   且长 3~24、para/paraTotal 为数字或空、isPreload 为 true 或空），校验不过就当 7 段式；
     *   10 段式（11-21 之前的九段式，无 isPreload）同理校验前三列。这正是原代码
     *   「r1 先于 r2、且 r1 靠这几列认出来」的等价实现，避免把
     *   「正文里含 ` | ` 的 7 段式行」误吞成 11 段式。
     * · 其余段数（<7）一律返回 null，交回 [toLogEntry] 尾部的常量正则兜底——**宁可慢一点，也不猜**。
     *
     * ## 已记账的坑（12-08 首版踩过，别再改回去）
     * 首版是「先定位 §、再切 § 之前那截当头部」。它在 configId 与 roleName **同时为空**的行上
     * 翻车（`… | DEBUG |  |  | §书 …`）：两个空列连成 ` |  | `，分隔符的尾空格与后一个分隔符
     * 的首空格粘在一起，从头里切出来的第 4 列就丢了 ⇒ 整行被判「非 4 段」放弃。
     * 真机 system_tts.log 1500 行里 **1383 行**是这种，快路径命中率只剩 7.8%（字段仍全对，
     * 但性能目标没达成）。整行 split 没有这个问题——空字段是如实切出来的。
     */
    private fun fastMainLogEntry(line: String, indent: Int): LogEntry? {
        // ⚠️ 必须**整行**切，不能「先截到 § 再切头部」：logback 的 pattern 里 configId 与
        // roleName 常常同时为空，落盘成 `… | DEBUG |  |  | §书 …`——两个空列连在一起
        // （` |  | `）。若从 § 往前找那根竖线，分隔符自带的尾空格与前一个分隔符的首空格
        // 会粘成一段，头部的第 4 列（roleName）就丢了，整行被判成「非 4 段」而放弃。
        // （12-08 实测：system_tts.log 1500 行里 1383 行是这种，快路径只剩 7.8% 命中。）
        // 整行 split 没有这个问题：`"a | b |  |  | c".split(" | ")` 的空字段是如实切出来的。
        // limit=11 = 11 段式的列数上限；「正文永远在最后一列」保证正文里的 ` | ` 不会被切开。
        // 12-10：limit 从 11 提到 12——logback pattern 末尾多了一列 %X{paraSeq}。
        // 老行（11 列及更少）不受影响：段数判据仍是「先认 12 段式、再 11 段式、再 10 段式」。
        val p = line.split(" | ", limit = 12)
        if (p.size < 7) return null
        val time = p[0].trim()
        if (!RE_TIME_FULL.matches(time)) return null
        val level = p[1].trim()
        if (!RE_LEVEL.matches(level)) return null
        val configIdSeg = p[2].trim()
        if (configIdSeg.isNotEmpty() && configIdSeg.toLongOrNull() == null) return null
        // 第 5 列（0-based 4）必须是 § 书章标记；不是就说明这不是主日志新格式行（MDC 全空
        // 系统行、09-08 老格式等），交回下方常量正则兜底
        if (!p[4].startsWith("§")) return null
        val configId = configIdSeg.toLongOrNull() ?: 0L
        val roleName = p[3].trim()
        val bookName = p[4].substring(1)
        val chapterTitle = p[5].trim()

        fun build(
            message: String,
            reqId: String = "",
            paraIndex: Int = -1,
            paraTotal: Int = 0,
            isPreload: Boolean = false,
            paraSeq: Int = 0,
        ): LogEntry = LogEntry(
            level = level.toLogLevel(),
            time = time,
            message = message,
            configId = configId,
            roleName = roleName,
            bookName = bookName,
            chapterTitle = chapterTitle,
            reqId = reqId,
            paraIndex = paraIndex,
            paraTotal = paraTotal,
            paraSeq = paraSeq,
            isPreload = isPreload,
            indent = indent,
        )

        // 12 段式：12-10 起（isPreload 之后再一列 paraSeq）。判据与 11 段式逐条同源，
        // **只多要求一列 paraSeq 为数字或空**；校验不过就继续往下当 11 段式处理。
        // 这样老日志（11 列）走得通，正文里含 ` | ` 的行也不会被误吞（与 11 段式同风险等级）。
        if (p.size == 12) {
            val reqId = p[6].trim()
            val paraSeg = p[7].trim()
            val totalSeg = p[8].trim()
            val preloadSeg = p[9].trim()
            val seqSeg = p[10].trim()
            // ⚠️ 笔序列必须是 `n<数字>` 哨兵（写法见 SystemTtsService 的 withRequestMdc）。
            // **不许放宽成「空或数字」**：那样「老 11 列行 + 正文第一个 ` | ` 前恰好是纯整数」
            // 会被误认成 12 段式，正文丢掉前面那截（12-10 复核给的实锤样例）。
            val ok = (reqId.isEmpty() || RE_REQID.matches(reqId)) &&
                (paraSeg.isEmpty() || paraSeg.toIntOrNull() != null) &&
                (totalSeg.isEmpty() || totalSeg.toIntOrNull() != null) &&
                (preloadSeg.isEmpty() || preloadSeg == "true") &&
                RE_SEQ.matches(seqSeg)
            if (ok) return build(
                message = p[11],
                reqId = reqId,
                paraIndex = paraSeg.toIntOrNull() ?: -1,
                paraTotal = totalSeg.toIntOrNull() ?: 0,
                isPreload = preloadSeg == "true",
                paraSeq = seqSeg.drop(1).toIntOrNull() ?: 0,
            )
        }
        // 11 段式：11-21 起（末尾多一列 isPreload）。四列都要自洽才认——这与原代码
        // 「r1 先于 r2、且 r1 靠 reqId/para 三列认出来」是同一个判据，不许放宽：
        // 放宽会把「正文里含 ` | ` 的 7 段式行」误吞成 11 段式。
        //
        // ⚠️ 12-10：`p.size == 12` 但上面 12 段式校验没过时，**必须重按 11 列再切一次**。
        // 原因：老 11 段式行若正文里带 ` | `，limit=12 会把它切成 12 段（第 11 段成了正文开头），
        // 只判 `p.size == 11` 就会直接漏到 7 段式兜底，正文前面糊上几根空列。
        // 真机样本：`… |  |  |  |  | 消息里 | 有竖线` 这类 MDC 全空行。
        val p11 = if (p.size == 12) line.split(" | ", limit = 11) else p
        if (p11.size == 11) {
            val reqId = p11[6].trim()
            val paraSeg = p11[7].trim()
            val totalSeg = p11[8].trim()
            val preloadSeg = p11[9].trim()
            val ok = (reqId.isEmpty() || RE_REQID.matches(reqId)) &&
                (paraSeg.isEmpty() || paraSeg.toIntOrNull() != null) &&
                (totalSeg.isEmpty() || totalSeg.toIntOrNull() != null) &&
                (preloadSeg.isEmpty() || preloadSeg == "true")
            if (ok) return build(
                message = p11[10],
                reqId = reqId,
                paraIndex = paraSeg.toIntOrNull() ?: -1,
                paraTotal = totalSeg.toIntOrNull() ?: 0,
                isPreload = preloadSeg == "true",
            )
        }
        // 九段式（11-21 加 isPreload 之前的历史行）：10 列，最后是正文
        // 10 段式（11-21 加 isPreload 之前的历史行）。
        // 12-10 复核指出：原来这里写「若 p11.size==12 再按 10 列重切」是**死代码**
        // （p.size==12 时 limit=11 必得 11 段），已删——直接用 p11 判段数。
        if (p11.size == 10) {
            val reqId = p11[6].trim()
            val paraSeg = p11[7].trim()
            val totalSeg = p11[8].trim()
            val ok = (reqId.isEmpty() || RE_REQID.matches(reqId)) &&
                (paraSeg.isEmpty() || paraSeg.toIntOrNull() != null) &&
                (totalSeg.isEmpty() || totalSeg.toIntOrNull() != null)
            if (ok) return build(
                message = p11[9],
                reqId = reqId,
                paraIndex = paraSeg.toIntOrNull() ?: -1,
                paraTotal = totalSeg.toIntOrNull() ?: 0,
            )
        }
        // 其余（7~9 段，或上面校验没过的）：一律按 r2 的 7 段式解释——
        // `§书 | 章 | 正文`，正文从第 7 列起全量重组（正文里含的 ` | ` 原样拼回）。
        // limit=11 保证只有最后一列含 ` | `，join 回去与原文逐字相同。
        // 7 段兜底：**重新按 limit=7 切**再重组正文。
        // 12-10 引入 12 列切分后，直接用 p.drop(6) 会把中间几个空列糊进正文
        // （实测：` |  |  |  | 消息里 | 有竖线`）。limit=7 保证只有最后一列含 ` | `。
        return build(
            message = line.split(" | ", limit = 7).drop(6).joinToString(" | ")
        )
    }

    /**
     * 12-21 二次：**解析前**按字面判断「这一行的级别列是 DEBUG」。
     *
     * 只为省掉"解析出来又丢掉"的成本：DEBUG 关掉时（默认），真机 1.17 万行里 6373 行
     * 是插件 console.debug，占全部解析量的一半以上。判据是 logback pattern
     * `%d{…} | %-5level | …` 的定长列：时间 23 字符（下标 0~22）+ ` | `(23~25)
     * ⇒ 级别从 26 起恰好 5 字符（`%-5level`），31~33 是第二个 ` | `。
     * 真机 10,824 行语料逐行比对：与 ` | DEBUG | ` 字面判据 **0 处不一致**。
     *
     * 只做保守判断：认不出（列位置不对、老格式、正文含 ` | ` 打乱）就返回 false，
     * 交给正常解析——**宁可多解析一行，也不能错丢一行**。
     */
    private fun rawLineIsDebug(line: String): Boolean {
        if (line.length < 34) return false
        if (line[4] != '-' || line[7] != '-' || line[10] != ' ' || line[13] != ':' || line[16] != ':') return false
        if (line[23] != ' ' || line[24] != '|' || line[25] != ' ') return false
        if (line[31] != ' ' || line[32] != '|' || line[33] != ' ') return false
        return line.regionMatches(26, "DEBUG", 0, 5)
    }

    private fun toLogEntry(line: String): LogEntry {
        // 11-13 修「获取成功」孤行（用户实报：上一行请求音频已有成功标志，下一行又
        // 单独一条获取成功）：logS 落盘时 indent **没写进行格式**（见
        // SystemTtsService.logS 的 FileWriter 段），回读解析不出子行标记 →
        // LogScreen 的 indent>0 分支进不去 → 配置项也是空（configId 留空占位）→
        // 既不进组也不开卡，落成独立裸行。live 内存路径带 indent=1 显示正常，
        // 只有历史行/重启后/清空重读可见此问题。
        // 修法（最小侵入）：「获取成功：」前缀只由 logS(SUCCESS, indent=1) 产生，
        // 回读时据此还原子行身份；若日后新增其他子行前缀，走落盘格式加字段的路。
        //
        // 11-16 用户实报（截图）：前几段明明已经播完，卡片上却一直挂着「请求中」。
        // 根因＝**前缀集合没跟着 11-15 的新前缀更新**：
        //   11-15 晚「缓存命中也出日志卡」把命中行的前缀改成了
        //   `获取成功（缓存）：`（SystemTtsService 1342 注释），而这里只认
        //   `获取成功：`（后面紧跟全角冒号）。命中行于是**不带 indent** →
        //   `groupHasSuccessSub`（要求 indent>0）判不出成功子行 →
        //   LogScreen 的 markPending 认定「本组至今没有结局」→ 挂「请求中」。
        // 真机实锤（04:17 那批）：被判「请求中」的卡 = 段 0/1/2/2/3，
        // 与 `获取成功（缓存）` 的 5 行**逐一对应**；现场合成的 16 行无一误判。
        // 修法：前缀判据覆盖两种写法（命中行同样由 logS(SUCCESS, indent=1) 产生，
        // 只是文案不同），仍然只认"获取成功"这一族，不扩大到其它 SUCCESS。
        // 11-16 终稿：前缀定「（预合成）」；历史前缀「（缓存）」「（本地缓存）」
        // 「（UTTS缓存）」一并认——旧日志文件里的成功行也要能还原成子行
        //（否则「请求中」误挂复发）
        val isAcquiredSuffix = line.contains("获取成功：") ||
            line.contains("获取成功（预热）：") ||
            line.contains("获取成功（预合成）：") ||
            line.contains("获取成功（UTTS缓存）：") ||
            line.contains("获取成功（本地缓存）：") || line.contains("获取成功（缓存）：") ||
            // ===== 11-23（真机 18:26 截图实锤）：子行文案族补全 =====
            // 「开始第 N 次重试」（logW 落盘）与「〖已取消〗」（logCanceled → logS(indent=1)）
            // 同样是子行，但上面的回读判据只认「获取成功」族 ⇒ 清空日志/重启回读后
            // 它们全掉成 indent=0 的无主裸行：屏幕上就是一条「预合成 + 开始第 1 次重试」
            // 悬在卡片外面，既看不出是哪一段的重试，也不属于任何卡。
            // 只补这两种；失败行（源错误/获取失败）**不在此列**——它是卡片主体，
            // 由 LogScreen 的 absorbError 单独吸收，标成子行反而会把老版式拆坏。
            (line.contains("开始第 ") && line.contains("次重试")) ||
            // 12-21 尾音检测打回的过程行（与实时路径同口径：都是同笔请求的子行，
            // 由 LogScreen 的 isTailCheckProcessRow 分支挂进本卡成员区）
            line.contains("尾音被打断（") ||
            line.contains("次重合成仍被打断") ||
            line.contains("尾音不合格（") ||
            line.contains(com.github.jing332.tts_server_android.service.systts.SystemTtsService.CANCEL_CHILD_MARKER)
        // ===== 12-08：先走 split 快路径 =====
        // 真机 system_tts.log 实测 1500/1500 行都带 § 书章，全被下面接住；
        // 不命中（MDC 全空的系统行 / 09-08 老格式 / 纯三段旧格式）才落到常量正则兜底。
        fastMainLogEntry(line, if (isAcquiredSuffix) 1 else 0)?.let { return it }

        // 11-13：带请求实例 id 的新格式（本次改造）——
        //   time | LEVEL | configId | roleName | §book | chapter | reqId | message
        // reqId 列可为空（旧行/无关联行）。判别：§ 段之后的第一个 " | " 分出的第 3 段
        // 是一个短 token（r+字母数字，或无字符）。为免误判正文里的 " | "，只认
        // 「以 r 开头且长度 3~24 的字母数字」或空串——不匹配就落回下面的老格式。
        // 11-14：再补 paraIndex/paraTotal 两段（用户令「每个请求音频日志都标 1/5」）。
        // 两段可为空（旧格式行/子行占位）——reqId 后允许接「 |  |  | 正文」或
        // 「 | 数字 | 数字 | 正文」；为兼容 reqId 老格式（reqId 后直接是正文），
        // para 两段整体可选：先试八段新式，不中再落回六段老式。
        // 12-08：正则改为常量（原先写在函数体里，每行都重编译一次，见 companion 里的实测数据）
        // 12-10：12 段式先认（比 11 段式多一列 paraSeq；11 段式正则的 `(.*)$` 会把
        // 「数字 | 正文」整段吞成正文，故必须先试 12 段式，否则新行的笔序列会变成正文开头）。
        RE_LOG_12.find(line)?.let { m ->
            return LogEntry(
                level = m.groupValues[2].toLogLevel(),
                time = m.groupValues[1],
                message = m.groupValues[12],
                configId = m.groupValues[3].toLongOrNull() ?: 0L,
                roleName = m.groupValues[4],
                bookName = m.groupValues[5],
                chapterTitle = m.groupValues[6],
                reqId = m.groupValues[7],
                paraIndex = m.groupValues[8].toIntOrNull() ?: -1,
                paraTotal = m.groupValues[9].toIntOrNull() ?: 0,
                isPreload = m.groupValues[10] == "true",
                paraSeq = m.groupValues[11].removePrefix("n").toIntOrNull() ?: 0,
                indent = if (isAcquiredSuffix) 1 else 0,
            )
        }
        RE_LOG_11.find(line)?.let { m ->
            return LogEntry(
                level = m.groupValues[2].toLogLevel(),
                time = m.groupValues[1],
                message = m.groupValues[11],
                configId = m.groupValues[3].toLongOrNull() ?: 0L,
                roleName = m.groupValues[4],
                bookName = m.groupValues[5],
                chapterTitle = m.groupValues[6],
                reqId = m.groupValues[7],
                paraIndex = m.groupValues[8].toIntOrNull() ?: -1,
                paraTotal = m.groupValues[9].toIntOrNull() ?: 0,
                // 11-21：预加载标记（第 10 段）。九段式（paraTotal 止）的旧日志行
                // 不会命中本正则（段数不足），继续走下方老格式兜底，历史文件不丢。
                isPreload = m.groupValues[10] == "true",
                indent = if (isAcquiredSuffix) 1 else 0,
            )
        }
        // 带书章的新格式（11-10，v1.7 规则）：
        //   time | LEVEL | configId | roleName | §bookName | chapterTitle | message
        // 判别靠 bookName 前的固定标记 §：旧日志行里没有这一节，不会误判；正文里的 " | "
        // 也不会被当成字段分隔（message 永远是最后一段，非贪婪匹配 book/chapter 即可）。
        // ⚠️ 必须排在最前：这行的前半段与 09-08 老格式长得一样，先跑老正则会把它啃掉。
        RE_LOG_7.find(line)?.let { m ->
            return LogEntry(
                level = m.groupValues[2].toLogLevel(),
                time = m.groupValues[1],
                message = m.groupValues[7],
                configId = m.groupValues[3].toLongOrNull() ?: 0L,
                roleName = m.groupValues[4],
                bookName = m.groupValues[5],
                chapterTitle = m.groupValues[6],
                indent = if (isAcquiredSuffix) 1 else 0,
            )
        }
        // 新格式（09-08）：time | LEVEL | configId | roleName | message —— configId/roleName
        // 随 MDC 落盘，重启后旧日志行仍可点开快捷面板；configId 恒为数字作判别，兼容旧三段格式
        RE_LOG_5.find(line)?.let { m ->
            return LogEntry(
                level = m.groupValues[2].toLogLevel(),
                time = m.groupValues[1],
                message = m.groupValues[5],
                configId = m.groupValues[3].toLongOrNull() ?: 0L,
                roleName = m.groupValues[4],
                indent = if (isAcquiredSuffix) 1 else 0,
            )
        }
        // MDC 全空的变体（无 configId 的系统级日志）：configId/roleName 落盘为空段，
        // 形如 time | LEVEL |  |  | message。上面的数字判别匹配不上，若掉进旧三段解析
        // 会把空段拼进 message（用户 09-09：屏幕上出现「D | | xxx」竖杠）；单独吃掉空段
        RE_LOG_MDC_EMPTY.find(line)?.let { m ->
            return LogEntry(
                level = m.groupValues[2].toLogLevel(),
                time = m.groupValues[1],
                message = m.groupValues[3],
                indent = if (isAcquiredSuffix) 1 else 0,
            )
        }
        // 旧格式：time | LEVEL | message（message 可含 " | "，需全量重组）
        return line.split(" | ").let {
            val time = it[0]
            val level = it[1]
            val message = it.drop(2).joinToString(" | ")
            LogEntry(
                level = level.toLogLevel(), time = time, message = message,
                indent = if (isAcquiredSuffix) 1 else 0,
            )
        }
    }

    // 日志目录路径。注意：成员 file 是日志文件本身（<日志目录>/system_tts.log），
    // 上游此处直接返回 file.absolutePath，导致调用方 File(logDir()).listFiles() 恒为 null
    // （listFiles 对非目录返回 null）→ 日志文件列表永远显示"日志目录为空"（用户 09-13 报）
    //
    // 11-11 用户令：目录改由 AppConst.logDir 决定（现为 Download/chajian/uyue-utts/logs/utts，权限不足自动回退），
    // 这里不再从 file 反推——反推在"目录被判定不可写"时会指到兜底目录之外。
    fun logDir(): String = AppConst.logDir.absolutePath

    // 主流程日志的分发落点。⚠️ 必须是「固定单例回调 + 可变目标」，不能每次 init 直接
    // SysttsLogger.register { routeEntry(...) }：
    // SysttsLogger 内部是 CopyOnWriteArraySet<LogListener>，而每次 register 传入的都是新的
    // lambda 实例（equals 不成立）⇒ **重复注册不会被去重**，监听器只增不减；且旧 lambda
    // 捕获的是旧 VM ⇒ 同一条日志被投递 N 次，表现成「日志里同一行出现两遍」（用户 10-05
    // 看到的 ×2 即此；×N 折叠只是把症状合了起来，根因在此）。
    // 现在：监听器**全局只注册一次**（见 registered 标志），回调只做一件事——把日志交给
    // 当前活着的那份 VM。
    private object RouteSink {
        @Volatile
        var target: TtsLogViewModel? = null

        fun emit(entry: LogEntry) {
            val vm = target ?: return
            runOnUI { vm.routeEntry(entry) }
        }
    }

    init {
        // 无论本 VM 是第几次创建，都把自己登记为当前分发目标（旧 VM 由 onCleared 摘除）
        RouteSink.target = this
        try {
            viewModelScope.launch(Dispatchers.IO) {
                pull()

                // 主流程日志监听器：全局幂等注册（这是修掉"同一条日志出现两遍"的关键）
                if (registered.compareAndSet(false, true)) {
                    SysttsLogger.register { log -> RouteSink.emit(log) }
                }

                // 插件/朗读规则日志监听器：Console 侧是**单值静态赋值**（覆盖语义），
                // 每次重新指向当前 VM 即可，不存在累加问题。
                //
                // ⚠️ 11-11 修（用户实报「每本书选择朗读规则和插件也不显示相关日志」）：
                // console 日志不带书章字段，按书过滤时会被整体丢弃。这里用
                // SysttsLogger 记的"当前书章上下文"补上，使其与主日志同属一本书。
                Console.globalPluginLogListener = { logEntry ->
                    val stamped = stampBookChapter(logEntry)
                    runOnUI { routeEntry(stamped) }
                }
                Console.globalSpeechRuleLogListener = { logEntry ->
                    val stamped = stampBookChapter(logEntry)
                    runOnUI { routeEntry(stamped) }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "init: ", e)
        }
    }

    /** 本 VM 退出时摘掉分发目标，避免已销毁的 VM 继续接收（并让下一个 VM 接手） */
    override fun onCleared() {
        if (RouteSink.target === this) RouteSink.target = null
        super.onCleared()
    }

    fun add(line: String) {
        try {
            val logEntry = toLogEntry(line)
            if (!acceptsMainList(logEntry)) return
            logs.add(logEntry)
        } catch (e: Exception) {
            Log.e(TAG, "add: ", e)
        }
    }

    /**
     * `pull()` 的并发挡板（12-08 复核后加）。
     *
     * `pull()` 有两个调用点（VM 初始化、日志页「清空」后重读），都在
     * `viewModelScope.launch(Dispatchers.IO)` 里，原实现没有任何互斥。本批把读入量
     * 从「尾 1500 行」放开到「最多 12MB / 上万行」，单次耗时从几十毫秒涨到数百毫秒以上
     * ⇒ 用户点「清空」撞上 in-flight pull 从理论竞态变成高概率事件，表现是整份历史
     * 被加两遍（清空后又冒出来、且多一份）。
     *
     * 用「已在跑就直接跳过」而不是排队的 Mutex：重入没有意义——读的是同一份磁盘内容，
     * 在跑的那次跑完自然会补上。
     */
    private val pulling = java.util.concurrent.atomic.AtomicBoolean(false)

    @Suppress("DEPRECATION")
    suspend fun pull() {
        if (!pulling.compareAndSet(false, true)) return
        // 12-21 二次：真的开始重读了，界面回到"加载中"（清空后重读也是同一条路）。
        loadedOnce.value = false
        try {
            pullInner()
        } finally {
            pulling.set(false)
            // 12-21 二次：界面靠这个标记区分「磁盘还没读完」与「读完了确实没有日志」。
            // 放在 finally：读盘失败也要放开——否则页面会永远停在加载圈上。
            loadedOnce.value = true
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun pullInner() {
        // ===== 11-28（用户实报「全部日志里朗读规则日志都挤在顶部」）：三份日志**同一时间窗** =====
        //
        // ## 现场
        // 主日志 system_tts.log 846KB/2927 行、规则日志 speech_rule.log 42KB/233 行。
        // 两条回读各用「尾 1500 行」：主日志被截到 06:43:06.996 起，而规则日志只有 233 行
        // ⇒ **全量**装入，回到 05:13。于是规则日志凭空多出 1.5 小时的历史，
        // 而第22/23/25 章的主日志正文早被截掉 ⇒ 那几章只剩规则行，
        // 排序成「书→章→段」后就成了页顶三块纯规则堆叠（复现：首页 60 行里 60 条全是
        // 第22/23 章的规则日志，正文要到第 181 行才出现）。
        //
        // ## 修法：先定主日志的窗口起点，规则/插件行早于它的**丢掉**
        // 规则日志不是独立内容，它的意义是「解释当时的合成」——没有对应正文的规则行
        // 留着只会误导。丢掉旧的那部分，剩下的自然贴着正文落位。
        // 留 [CONSOLE_WINDOW_SLACK_MS] 的余量：同一秒内正文可能比规则行晚落盘几十毫秒，
        // 硬切会把「正文在、规则行没了」的边界切反。
        var windowStartMs = 0L
        val entriesBuf = ArrayList<LogEntry>(4096)
        // ===== 12-21 二次：把「几秒」拆成分段耗时，别猜 =====
        //
        // 用户实报「重启 TTS 后点开日志页，从零到有几秒钟」。离线语料实测
        //（10,824 行，本机 ARM）：正则判新行 7ms + split 解析 58ms + 时间戳解析
        // 61ms（旧实现每行 new SimpleDateFormat）⇒ **解析总共两三百毫秒，撑不起"几秒"**。
        // 所以耗时只可能在：读盘、排序、折叠、主线程发布、LogGroups.build、首帧组合。
        // 这几段各自打一行 PerfLog（一次进页一行，噪声可接受），真机跑一次就能定位，
        // 不必再靠估算反复试。
        val perfT0 = SystemClock.elapsedRealtime()
        var perfRead = 0L
        var perfParse = 0L
        var perfSort = 0L
        var perfFold = 0L
        var perfPublish = 0L
        var perfRawLines = 0
        // DEBUG 关掉时 D 级行**解析前**就丢：真机 1.17 万行里 6373 行（54%）是插件
        // console.debug，原先要先把它们完整 parse 成 LogEntry、再在归列前过滤掉——
        // 等于为不看的内容付全部解析成本。这里按级别列的字面判一下（` | DEBUG | `）。
        val wantDebug = showDebugLogs.value

        // 读 + 解析一份文件，并累计分段耗时（局部函数直接改上面的 var）。
        fun readAndParse(f: File, take: Long): List<LogEntry> {
            val t0 = SystemClock.elapsedRealtime()
            val raw = mergeContinuationLines(readLogLines(f, take))
            val t1 = SystemClock.elapsedRealtime()
            val out = ArrayList<LogEntry>(raw.size)
            for (line in raw) {
                if (!wantDebug && rawLineIsDebug(line)) continue
                val e = runCatching { toLogEntry(line) }.getOrNull() ?: continue
                out.add(e)
            }
            val t2 = SystemClock.elapsedRealtime()
            perfRead += t1 - t0
            perfParse += t2 - t1
            perfRawLines += raw.size
            return out
        }

        runCatching {
            // ===== 12-08：主日志 = 「最新一份 + 滚动备份里仍在上限内的部分」=====
            //
            // logback 的 SystemTTS appender 是 SizeAndTimeBased，maxFileSize=10MB：
            // 朗读量大时**一天之内**就会滚动出 system_tts_2026-12-08.0.log 这样的备份，
            // 而新文件从零开始写。只读 system_tts.log 的话，滚动那一刻之前的整段历史
            //（包括刚读完的那本书）会**整段消失**——和「1500 行窗口」是同一类毛病的另一个成因，
            // 所以这次连钉子一起拔。
            //
            // 读法：**一个共享预算、最新优先**——先给最新一份留足额度，剩下的按「新 → 旧」
            // 分给滚动备份；拼起来后按时间归并排序（读盘顺序不能当显示顺序：跨文件边界处必定交错）。
            // ⚠️ 不回头合并 system_tts_child.log——那是 11-11 已废弃的旧子行文件，
            // 由 pullOneLegacyChildFile 单独做一次性迁移，混进来会重复。
            //
            // 12-08 复核后改（首版是两个问题）：①首版「备份按份数均分 12MB + 最新一份再单独
            // 吃满 12MB」⇒ 单次实际读 24MB、峰值 80~110MB；②均分在分布不均时会**白丢**本来
            // 读得下的历史（某份 10MB 而份额只有 6MB，就白丢 4MB，且不换任何内存收益）。
            // 现在总预算恒定 [MAX_LOG_READ_BYTES]，且**最新的内容绝对优先**。
            val liveLen = if (file.exists()) minOf(file.length(), MAX_LOG_READ_BYTES) else 0L
            var remaining = (MAX_LOG_READ_BYTES - liveLen).coerceAtLeast(0L)
            val oldFiles = rotationBackups("system_tts.log").asReversed() // 新 → 旧
            for (f in oldFiles) {
                if (remaining <= 0L) break
                val take = minOf(f.length(), remaining)
                remaining -= take
                entriesBuf += readAndParse(f, take)
            }
            if (file.exists()) {
                entriesBuf += readAndParse(file, MAX_LOG_READ_BYTES)
            }
            // 多文件拼装后必须重新按时间归并：稳定排序，同毫秒保持「旧备份 → 新文件」的盘上先后。
            // ⚠️ 解析不出时间的行要**沉到末尾**：parseLogTimeMsOrZero 失败返回 0L，直接 sortedBy
            // 会把它们排到所有正常行之前 ⇒ 真机表现是页面最上方冒出几条无时间戳的碎行。
            // 12-08 复核指出真实命中源：逗号毫秒 `yyyy-MM-dd HH:mm:ss,123`、以及无毫秒的
            // 19 字符时间戳——它们过了长度检查但 isLenient=false 必然解析失败。
            val sortT0 = SystemClock.elapsedRealtime()
            val entries = if (oldFiles.isEmpty()) entriesBuf
            else entriesBuf.sortedBy {
                parseLogTimeMsOrZero(it.time).let { t -> if (t > 0L) t else Long.MAX_VALUE }
            }
            perfSort = SystemClock.elapsedRealtime() - sortT0
            if (entries.isNotEmpty()) {
                // 窗口起点 = 主日志这次装入的**最早**时间（不是首条时间）。
                //
                // 为什么取 min 而不是 firstOrNull：主日志由并发合成线程写，
                // 严格说不能保证文件内时间单调（本场 1500 行实测 0 处乱序，
                // 但并发度>1 时理论上可能出现）。若首条恰是一条时间略晚的行，
                // 窗口起点就会偏晚 ⇒ 规则行被多切掉几条。取 min 成本可忽略，
                // 且语义正确：窗口就是「这次装入了哪些时间范围的行」。
                val times = entries.map { parseLogTimeMsOrZero(it.time) }.filter { it > 0L }
                windowStartMs = times.minOrNull() ?: 0L
                // 先截到内存窗口上限（保留**最新**的 [MAX_LOGS] 条）再入列。
                // 否则 routeEntry 逐条追加时会反复触发 pushEntry 的 `repeat(overflow){ removeAt(0) }`
                // 批量裁剪——越界上万条就是 O(n²) 的数组搬移。本批把读入量从 1500 行放开到
                // 上万行之后，这笔开销第一次变得真实。截断只是提前做窗口本来就要做的事。
                val toAdd = if (entries.size > MAX_LOGS) {
                    entries.subList(entries.size - MAX_LOGS, entries.size)
                } else {
                    entries
                }
                // 12-21：DEBUG 关闭（默认）时 D 级行**不进内存**。真机 1.17 万行里 6373 行
                // 是插件 console.debug（getAudio 请求 / segmap 写入 / close），用户不看、
                // 也不该占列表与归组的开销；分析读磁盘文件，不受影响。
                val picked = if (wantDebug) toAdd else toAdd.filter { acceptsMainList(it) }
                // 12-21：上万条主日志先在本协程（IO 线程）完成「相邻同因折叠」，
                // 再在主线程一次性 `addAll` 入列。
                //
                // 旧写法 `withMain { toAdd.forEach { routeEntry(it) } }` 在主线逐条写
                // SnapshotStateList：11700 次写入 + 失效通知，是点开日志页「转圈 ~3 秒」
                // 的主因之一（另见 TtsLogScreen 首帧同步 LogGroups.build）。
                // 折叠逻辑与 routeEntry 主流程分支一致（mergeInto / isRetryRow / 指纹），
                // 只是落进普通 ArrayList；`logs` 为空（首次进页 / 清空后重读）时语义
                // 与逐条完全等价（toAdd 已 ≤ MAX_LOGS，旧循环也不会触发批量裁剪）。
                // 非空时（页面存活期间点清空重读等）仍走旧路径，保持与现有相邻折叠一致。
                val foldT0 = SystemClock.elapsedRealtime()
                val folded = ArrayList<LogEntry>(picked.size)
                for (e in picked) {
                    if (mergeInto(folded, e) == null) folded.add(e)
                }
                perfFold = SystemClock.elapsedRealtime() - foldT0
                val pubT0 = SystemClock.elapsedRealtime()
                withMain {
                    if (logs.isEmpty()) {
                        // 12-21 二轮：整批入列放进一个可变快照事务里。
                        // 直接 addAll 会对 SnapshotStateList 逐条写状态、逐条发失效通知
                        // （4452 条实测 publish=170ms，几乎全花在这）；事务内合并后只应用一次。
                        androidx.compose.runtime.snapshots.Snapshot.withMutableSnapshot {
                            logs.addAll(folded)
                            lastArrival = logs.lastOrNull()
                            lastArrivalKind = 0
                        }
                    } else {
                        picked.forEach { routeEntry(it) }
                    }
                }
                perfPublish = SystemClock.elapsedRealtime() - pubT0
            }
        }.onFailure {
            logs.add(LogEntry(level = LogLevel.ERROR, message = it.stackTraceToString()))
            Log.e(TAG, "pull: ", it)
        }

        // 旧版成功子行文件的**一次性迁移**（11-11 用户定案合并回主日志后）。
        //
        // 历史：11-10~11-11 之间，logS 把「获取成功」写进独立的 system_tts_child.log，
        // 页面靠这里回读。现在写入端已改回主日志，这个文件不再产生新内容；
        // 但**升级上来的用户磁盘上还留着它**，直接不理会让"最近的历史成功行"凭空消失。
        // 所以这里读一次、把里面的行并进主日志，然后清空该文件（不是删——见下方注释），
        // 下次启动文件已是空的，不会重复并入。
        // 11-11 用户定案：成功子行已合并回主日志，不再单独回读 child 文件。
        // 若旧版本留下过 system_tts_child.log，pullOneLegacyChildFile 只读一次并迁进主日志，
        // 之后自然老化（不再写入），不会长期留着一份重复数据。
        pullOneLegacyChildFile()
        // 插件 / 朗读规则日志回读（11-10 用户令「希望能够保存下来」）：
        // 这两个文件由 SysttsLogger.persistConsole 追加，格式 time | LEVEL | message
        //（无 configId/roleName，也不带 § 书章段）。单独解析成本很低，不必并进上面的主解析。
        consoleFile(isPlugin = true)?.let { pullConsoleFile(it, isPlugin = true, windowStartMs = windowStartMs) }
        consoleFile(isPlugin = false)?.let { pullConsoleFile(it, isPlugin = false, windowStartMs = windowStartMs) }

        // 一次进页一行：`adb`/debug.log 里按 PerfLog 过滤即可看到各段真实毫秒数。
        // 留着不是临时埋点——日后"慢"再来问，先读这一行，不必重新猜一遍。
        perfLog(
            "pull total=${SystemClock.elapsedRealtime() - perfT0}ms read=${perfRead}ms " +
                "parse=${perfParse}ms raw=$perfRawLines sort=${perfSort}ms fold=${perfFold}ms " +
                "publish=${perfPublish}ms debug=$wantDebug"
        )
    }

    /**
     * 把旧版遗留的 system_tts_child.log 并入主日志，并把该文件清空（11-11）。
     *
     * 只需跑一次：并入后立刻清空文件，下次启动 `f.length() == 0` 直接跳过。
     * **不清空而是删除**会有两个问题：① 写入端若还有残留调用会重新建文件；
     * ② 用户在文件列表里点它会"文件不存在"。
     *
     * 并入顺序仍按时间排序（旧子行时间戳夹在主日志行之间，直接 append 会堆到末尾）。
     */
    private suspend fun pullOneLegacyChildFile() {
        val f = runCatching { File(file.parentFile, "system_tts_child.log") }.getOrNull() ?: return
        if (!f.exists() || f.length() == 0L) return
        runCatching {
            val childEntries = mergeContinuationLines(readLogLines(f)).mapNotNull { line ->
                runCatching { toLogEntry(line) }.getOrNull()
            }
            if (childEntries.isEmpty()) return@runCatching
            withMain {
                // 与已有条目按时间合并：稳定排序（Kotlin sortedBy 是稳定的），
                // 同毫秒时保持原有先后，不会把主行/子行的相对次序打乱。
                //
                // ⚠️ logs 是 SnapshotStateList，直接 clear()+addAll() 会触发两次重组、
                // 列表闪一下。这里**原地补位**：按合并后的顺序逐个比对，
                // 已有元素就地覆盖（不触发变更通知）、缺的位置再插入。
                // 12-21：同样过 DEBUG 闸（旧子行文件里也可能带 D 级行）
                val merged = (logs.toList() + childEntries.filter { acceptsMainList(it) })
                    .sortedBy { it.time }
                merged.forEachIndexed { i, entry ->
                    if (i < logs.size) {
                        if (logs[i] != entry) logs[i] = entry
                    } else {
                        logs.add(entry)
                    }
                }
            }
            // 并入完成立刻清空源文件：保证"只迁一次"。
            // 用截断不用 delete（写入端可能还持有引用；删了下次又建个空的，反而多一次判断）。
            runCatching { FileWriter(f, false).use { it.write(CharArray(0)) } }
        }.onFailure {
            Log.e(TAG, "pullOneLegacyChildFile: ", it)
        }
    }

    /** 插件 / 朗读规则日志文件路径（与 SysttsLogger.persistConsole 同址） */
    private fun consoleFile(isPlugin: Boolean): File? = runCatching {
        File(file.parentFile, if (isPlugin) "plugin.log" else "speech_rule.log")
    }.getOrNull()

    /**
     * 回读 plugin.log / speech_rule.log。
     *
     * @param windowStartMs 主日志这次装入的最早时间（ms）。>0 时**丢掉早于它的行**，
     *   与主日志共用同一时间窗——这是 11-28「朗读规则日志都挤在顶部」的修法。
     *   0 = 主日志没读到/解析不出时间 ⇒ 不裁（退回旧行为，宁可多显示）。
     */
    private suspend fun pullConsoleFile(f: File, isPlugin: Boolean, windowStartMs: Long = 0L) {
        if (!f.exists()) return
        runCatching {
            // 11-19：先合并多行消息（规则打的 AI 原始 JSON 是多行，散开后会变成一堆残条目）
            var entries = mergeContinuationLines(readLogLines(f)).mapNotNull { line ->
                runCatching { toConsoleEntry(line, isPlugin) }.getOrNull()
            }
            // ===== 11-28（用户实报「朗读规则日志都挤在顶部」）=====
            //
            // 【11-28 当时的成因，12-08 已随整份读消灭；本段仍保留是因为「时间窗对齐」
            // 这件事本身仍然必要——三份文件的行数差依然存在，只是不再由 1500 行硬截造成】
            // 主日志被「尾 1500 行」截断（本场 846KB/2927 行 ⇒ 只回到 06:43:06），
            // 而规则日志只有 233 行 ⇒ 全量装入、回到 05:13。规则日志于是比正文**多出
            // 1.5 小时历史**，其中第22/23/25 章连一条正文都没有 ⇒ 排序后成了页顶
            // 三块纯规则堆叠（复现：首页 60 行全是规则日志，正文到第 181 行才出现）。
            //
            // 这里丢掉「正文窗口之前的规则行」：规则日志的意义是解释当时的合成，
            // 没有对应正文的规则行留着只会误导。剩下的自然贴着正文落位。
            //
            // ⚠️ 必须是**掐掉连续前缀**，不能 `filter` 掉所有旧行。
            // `routeEntry` 有「屏幕上相邻且同指纹 ⇒ 合并成 ×N」的折叠逻辑（见该方法注释），
            // 若从中间掏掉若干行，本来不相邻的两条同因行会**变成相邻**而被误合并成
            // 「同样原因 ×N」——凭空造出一次不存在的重复。规则日志本就按时间追加，
            // 旧行必然集中在文件头部，掐前缀即可，既不造假相邻也不会漏新行。
            // （本场实测：233 条全量 / 80 条保留，相邻同指纹对数前后都是 0；
            //   但这是数据侥幸，不构成可以偷懒的理由。）
            var startIdx = 0
            if (windowStartMs > 0L) {
                val cutoff = windowStartMs - CONSOLE_WINDOW_SLACK_MS
                while (startIdx < entries.size) {
                    val ms = parseLogTimeMsOrZero(entries[startIdx].time)
                    // ms==0（没时间戳）视为无法判断 ⇒ 停在这里，剩下的全保留
                    if (ms == 0L || ms >= cutoff) break
                    startIdx++
                }
                if (startIdx > 0) {
                    entries = entries.subList(startIdx, entries.size)
                }
            }
            withMain { entries.forEach { routeEntry(it) } }
        }.onFailure {
            Log.e(TAG, "pullConsoleFile: ", it)
        }
    }

    /**
     * 解析 console 日志行。两种格式并存：
     *
     * **旧**（11-10 起）：`time | LEVEL | message`
     * **新**（11-11 起）：`time | LEVEL | configId | roleName | §book | chapter | message`
     *
     * 为什么要加新格式：旧格式不带书章，重启回读后这些行 bookName 为空，
     * 日志页按书过滤时被整体丢弃（用户实报"选择朗读规则和插件也不显示相关日志"）。
     *
     * 判别靠第 5 段是否以 `§` 开头——旧格式的 message 是任意文本，但
     * `§`(U+00A7) 极少出现在日志正文开头，且新格式一定带这个固定标记，判据可靠。
     * 两种格式都必须支持：升级后磁盘上还留着大量旧行。
     */
    private fun toConsoleEntry(line: String, isPlugin: Boolean): LogEntry {
        val parts = line.split(" | ")
        val level = parts.getOrNull(1)?.toLogLevel() ?: LogLevel.INFO
        val time = parts.getOrNull(0) ?: ""
        // 新格式：第 4 段（0-based）以 § 开头
        val bookMarkIdx = 4
        val hasBook = parts.size > bookMarkIdx && parts[bookMarkIdx].startsWith("§")
        return if (hasBook) {
            // 11-21 22:5x：第 7 段（0-based 6）可选为段号列——persistConsole 落盘
            // 「…§book | chapter | para | message」。判别：纯数字即段号，message 从
            // 第 8 段起重组。
            // ===== 11-24 04:0x（用户实拍「【书章就绪】第7章 那行跑到第7章章末」）=====
            // 上面这条判据漏了**段号列存在但为空**的形态：persistConsole 对「无段号」的行
            //（就绪行 paraIndex=-1、跨章预标注、无段号时的姓名分析等）写的是空串，
            // 落盘成 `… | 第7章 陪衬 |  | [SpeechRule] …`。旧代码只看「能否解析成数字」，
            // 空串解析失败 ⇒ 退回 drop(6) ⇒ 正文前面多粘一段 " | "，message 变成
            // `" | [SpeechRule] 【书章就绪】…"`。两个后果都要命：
            //   ① 界面上这条消息开头多一根竖线（截图里 `|[SpeechRule] …` 就是它）；
            //   ② SysttsLogger.isChapterReadyLine 要求以 `[SpeechRule] ` 开头 ⇒ 回读后的
            //      就绪行认不出来，LogScreen 排序拿不到 seg=-1 的章首例外，按
            //      「沿用同章最近段号 / MAX」兜底 ⇒ **排到本章末尾**。用户看到的正是
            //      「第7章 就绪行夹在第7章末段与第8章开头之间」。
            // 判据改成三档：段号列有数字 → 新格式(带段号)，第 8 段起；
            //              段号列为空且总段数 > 7 → 新格式(无段号)，正文仍在第 8 段；
            //              其余 → 11-11 起的旧新格式（无段号列），正文在第 7 段。
            val paraSeg = parts.getOrNull(6) ?: ""
            val para = paraSeg.toIntOrNull()
            val msgStart = when {
                para != null -> 7
                paraSeg.isEmpty() && parts.size > 7 -> 7
                else -> 6
            }
            LogEntry(
                level = level,
                time = time,
                bookName = parts[bookMarkIdx].removePrefix("§"),
                chapterTitle = parts.getOrNull(5) ?: "",
                paraIndex = para ?: -1,
                // message 从段号列之后起，可含 " | "，全量重组
                message = parts.drop(msgStart).joinToString(" | "),
                isPluginLog = isPlugin,
                isSpeechRuleLog = !isPlugin,
            )
        } else {
            LogEntry(
                level = level,
                time = time,
                message = parts.drop(2).joinToString(" | "),
                isPluginLog = isPlugin,
                isSpeechRuleLog = !isPlugin,
            )
        }
    }

    /**
     * 把「物理行」还原成「逻辑消息」：一条日志可能跨多行（规则打的 AI 原始 JSON、
     * 崩溃堆栈、插件异常都是多行的），落盘时是一条消息里含 '\n'，读回来却成了多个物理行。
     *
     * ⚠️ 不合并的后果（11-19 用户实拍）：一条 `【别名校验-日志】序号01格式错误，AI返回内容：`
     * 被拆成 `[`、`"isAlias": false,`、`"mainName": null,`…… 多个**独立条目**散在列表里，
     * 既看不出它们属于同一条消息，`toConsoleEntry` 还会把残行走「旧格式」兜底分支，
     * 连级别/书章都丢了。
     *
     * 判据：**行首是否带时间戳**（`yyyy-MM-dd HH:mm:ss.SSS` 或 `MM-dd HH:mm:ss`）。
     * 带时间戳 = 新消息开头；不带 = 上一条消息的续行，用 '\n' 接回去。
     * 只在「已经有一条消息」时合并——文件头部被截断产生的孤立续行直接丢弃（那半条
     * 本来就缺开头，拼不出完整消息）。
     */
    private fun mergeContinuationLines(lines: List<String>): List<String> {
        if (lines.isEmpty()) return lines
        val out = ArrayList<String>(lines.size)
        val sb = StringBuilder()
        for (line in lines) {
            val isNewMessage = line.length >= 19 &&
                (TS_FULL.containsMatchIn(line) || TS_SHORT.containsMatchIn(line))
            if (isNewMessage) {
                if (sb.isNotEmpty()) out.add(sb.toString())
                sb.setLength(0)
                sb.append(line)
            } else if (sb.isNotEmpty()) {
                // 续行：接回上一条消息（保留原始缩进与换行）
                sb.append('\n').append(line)
            }
            // else：文件头部被截断的孤立续行，丢弃
        }
        if (sb.isNotEmpty()) out.add(sb.toString())
        return out
    }

    /**
     * 主日志的 logback 滚动备份（`system_tts_2026-12-08.0.log` / `system_tts_2026-12-08.1.log`），
     * 按**修改时间从旧到新**返回，且总量不超过 [MAX_LOG_READ_BYTES]。
     *
     * 只认 [RE_ROTATED_BACKUP]（`system_tts_2026-12-08.0.log` 这种锚定格式），
     * 因此 `system_tts.log`（最新那份）与 `system_tts_child.log`（11-11 已废弃的旧子行文件，
     * 有单独的迁移流程）都不会被选中——12-08 复核指出：原先的 `startsWith("system_tts_")`
     * 是黑名单式判据，将来同前缀的旁路文件会被误读成备份、与主日志重复。
     */
    private fun rotationBackups(liveName: String): List<File> {
        val dir = file.parentFile ?: return emptyList()
        val all = runCatching {
            dir.listFiles { f ->
                f.isFile && f.name != liveName && RE_ROTATED_BACKUP.matches(f.name)
            }
        }.getOrNull() ?: return emptyList()
        val sorted = all.sortedBy { it.lastModified() } // 旧 → 新
        // 从最新往回累加预算，装不下的（更旧的那些）直接丢掉
        val picked = ArrayDeque<File>()
        var used = 0L
        for (f in sorted.asReversed()) {
            val len = f.length()
            if (len <= 0L) continue
            if (used + len > MAX_LOG_READ_BYTES) break
            used += len
            picked.addFirst(f)
        }
        return picked.toList()
    }

    /**
     * 读取日志文件的行（12-08 改：**整份读进来，不再只读尾部 1500 行**）。
     *
     * ## 为什么改（用户实报「强占男配肥村姑读了三章，TTS 日志消失了，日志也没超载吧」）
     * 文件完好（2960 行 / 659 KB，logback 上限 10 MB），那本书的 832 行就在第 1~1044 行。
     * 但旧实现写死 `takeLast(1500)`：窗口 = 第 1461~2960 行、起点 03:19:34，
     * **03:19 之前的一切都不加载** ⇒ 用户看到的就是「读过的书整本消失」。
     * 1500 是固定**条数**、不是体积判断：文件一越过 1500 行，最前面就开始掉，
     * 且每多读一小时前面就少一小时——只会越来越严重。
     *
     * ## 为什么现在敢整份读
     * · 解析已换 split 快路径（见 companion 的实测：1500 行 1728 ms → 3.9 ms，约 440×），
     *   解析不再是瓶颈；真正会拖慢的是**渲染侧**，那批逐次重编译的正则本批一并提成常量。
     * · 单份文件本身有上限：logback `SystemTTS` appender 是 `maxFileSize=10MB`
     *   + `maxHistory=1`（按天+按大小滚动）⇒ 当前这份文件不会无限增长。
     *   [MAX_LOG_READ_BYTES] 取 12MB 覆盖它，剩下的余量是防御（真超了也只读尾部）。
     * · 不再有 `takeLast(N)`：窗口只由**字节上限**决定，与行数无关。
     *
     * ## 保留的 OOM 防线（注释不是摆设，别再退回 readLines()）
     * 旧注释记的 OOM 爆点是「file.readLines() 把整个文件一次性载入、且当时无大小上限」。
     * 这里仍用 RandomAccessFile 定位 + 一次 ByteArray，分配量 = min(文件大小, 12MB)，
     * **有界**；不做「逐行 add 到 ArrayList」那种把中间态也留住的写法。
     */
    private fun readLogLines(file: File, maxBytes: Long = MAX_LOG_READ_BYTES): List<String> {
        val fileLen = file.length()
        if (fileLen <= 0L) return emptyList()
        val readLen = minOf(fileLen, maxBytes).toInt()
        val buf = ByteArray(readLen)
        java.io.RandomAccessFile(file, "r").use { raf ->
            raf.seek(fileLen - readLen)
            raf.readFully(buf)
        }
        val text = String(buf, Charsets.UTF_8)
        // 起点不在文件头（只有文件大于上限才会发生）：首行是被截断的半行，丢掉
        val body = if (readLen < fileLen) {
            val nl = text.indexOf('\n')
            if (nl < 0) return emptyList() else text.substring(nl + 1)
        } else text
        return body.split('\n').filter { it.isNotBlank() }
    }
}
