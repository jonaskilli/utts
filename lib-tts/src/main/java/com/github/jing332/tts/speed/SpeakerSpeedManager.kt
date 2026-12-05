package com.github.jing332.tts.speed

import com.github.jing332.database.entities.systts.source.LocalTtsSource
import com.github.jing332.database.entities.systts.source.PluginTtsSource
import com.github.jing332.tts.synthesizer.TtsConfiguration
import io.github.oshai.kotlinlogging.KotlinLogging
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 语速均衡管理器（12-06 新增，架构：固定目标 + 开环测量 + 稀疏持续学习）
 *
 * ## 要解决什么
 *
 * 用户原话：「语速肯定要先像响度一样拉平，再起调整体」。不同发音人的基准语速差异很大
 * （讯飞各音色、克隆声、各插件之间实测能差 15% 以上），逐条手调配置项太烦。
 * 所以要做两件事，**分两层，不能混**：
 *
 * 1. **拉平层**（本类）：把每个发音人的实际语速自动拉到同一个固定目标。
 * 2. **总调节层**（设置页单根滑杆）：用户觉得整体快/慢时，只动这一根。
 *
 * 两层相乘得到最终语速：`最终 = 拉平增益 × 用户总调节`。
 * 这正是用户要的「先拉平，再起调整体」——总调节不会破坏拉平效果，
 * 因为它对所有发音人是**同一个乘数**，拉平后的相等关系仍然保持。
 *
 * ## 和响度均衡的关键区别（为什么语速这套更简单）
 *
 * 响度那套必须把测量点卡在「Sonic 之后、响度增益之前」，因为音量的手调必须被吸收。
 * 语速没有这个问题：**语速的测量点在解码输出、一切处理之前**，天然开环，不可能形成自反馈。
 * 原因：语速不是靠音量那种乘性的东西，而是靠时长/字数比 —— 只要量的是**原始音频**，
 * 就与下游施加的任何 Sonic 变速无关，怎么测都不会闭环。
 *
 * ## 测量口径
 *
 * 语速 = 有效字数 / 语音时长（字/秒）。两个细节：
 * - **必须扣掉静音**：TTS 输出前后常有静音垫，直接拿总时长算会把所有人都拉成一样慢。
 *   12-06 二稿起，语音时长由 [SpeedSamplingAudioProcessor] 用**相对峰值门限**
 *   （20ms 帧 RMS，参考峰值取 95 百分位，门限 = 峰值 -25dB）统计。
 *   ⚠️ 一稿用的是**固定绝对门限** 0.012，真机实测把「响度差异」误算成了「语速差异」：
 *   安静发音人（千嶂 -26.4dB）的语音时长被少算到一半，字/秒被高估 2 倍以上，
 *   拉平增益被夹到下限 ⇒ 整段按 0.55 倍播，慢一倍。详见该处理器类注释的实测数据。
 * - **字数按有效字符计**：去掉空白与标点，只数真正发音的字。
 * - **短段不学**：有效字数 < [MIN_MEASURE_CHARS] 的段不参与测量（比值噪声太大）。
 *
 * ## 学习节奏（与响度同款）
 *
 * 前 [FULL_LEARN_SAMPLES] 段全学，之后每 [SPARSE_LEARN_INTERVAL] 段抽 1 段持续学。
 * 加权平均权重上限 [MAX_AVERAGE_WEIGHT]，让新样本能追上漂移
 * （发音人换情绪/换插件版本/用户改了插件内语速，都会让基准漂移）。
 *
 * ## 存储
 *
 * 与响度同目录：Download/chajian/mingwuyan/speed_stats.json，中文可读字段，
 * 带 schema 版本号。**版本不符直接作废重学，不留备份**（12-06 用户令）。
 */
object SpeakerSpeedManager {
    private val logger = KotlinLogging.logger("SpeakerSpeedManager")

    /**
     * 一次测量最少要有的有效字数。
     *
     * 12-06 二稿新增：短段（「滚。」「嗯。」这类）字数太少，字数/时长 的比值噪声极大
     * ——多一个字的差异就能把字/秒拉偏 30% 以上。真机数据里 1~6 字的段测出 0.95~8.03
     * 字/秒的离散值，直接污染加权平均。8 字以下的段**不参与测量**（仍然正常播放，
     * 只是不学），把采样留给真正有统计意义的句子。
     */
    private const val MIN_MEASURE_CHARS = 8

    /**
     * 固定目标语速：字/秒。
     *
     * ## 5.0 的来源（12-06 二稿已用真机数据校准过，不再是纯经验值）
     *
     * 二稿拿手机上的**真实成品**做了实测：把 audio-cache 里的 wav 与 U阅 日志的
     * 段落文本按「提交时间 ↔ 文件写入时间」配对，用新的相对门限口径量出
     * 佩兰（旁白，16 段）的实际字/秒：**中位 5.40**，主体区间 4.41~6.31。
     * 另有一段 14 字的章标题（「053 裴砚宁以前疑似猥亵妇女？」）测得 8.24，
     * 比中位高 50% —— 短句的起止停顿占比更高，不是发音人变快，属离群值：
     * 它没有被 [MIN_MEASURE_CHARS] 挡住（14 > 8），而是由 [OUTLIER_RATIO] 在
     * 并入加权平均时剔除。
     *
     * ⚠️ 口径一致性（改这里必须同步改实现）：本值按**首尾跨度**口径校准
     * （第一个语音帧到最后一个语音帧，含句中停顿）。若实现改成「超门限帧总数」口径，
     * 实测值会比本基准大 31%（帧数口径中位 7.34），增益整体偏小 ⇒ 所有人被额外减速三成。
     *
     * 所以 5.0 落在用户实际听感区间的偏下沿 —— 即**拉平后整体略快于现在的旁白**，
     * 与用户「中文有声书舒适区间 4~5.5 字/秒」的判断一致。保持 5.0 不动：
     * 换值会让所有已学发音人的增益整体平移，而二稿真正要修的是测量口径。
     *
     * ## 一稿为什么被推翻（不要退回旧口径）
     *
     * 一稿的 5.0 是纯经验估计，且当时**无法实测**（缓存文件名是
     * md5(engine|voice|rate|content)，日志缺 engine 与章名，468 个文件撞 436 条文本零命中）。
     * 二稿改用「时间配对」绕过了文件名反推，所以现在这个值有实测支撑。
     *
     * 极端情况的量程：3 字/秒的会被加速 1.67 倍、7 字/秒的被压到 0.71 倍，
     * 都在 Sonic 舒适区内（超过 2 倍才明显失真）。
     */
    private const val TARGET_CHARS_PER_SEC = 5.0f

    /** 目标语速可调区间：低于 3 太拖沓，高于 8 人耳已跟不上且 Sonic 失真明显 */
    private const val MIN_TARGET = 3.0f
    private const val MAX_TARGET = 8.0f

    /**
     * 拉平增益的硬量程（±倍率范围）。
     * 下限定 0.55（最多放慢到 55%）、上限定 1.9（最多加速到 1.9 倍）——
     * 超出这个区间 Sonic 的变速不变调会有明显金属感/吞字，宁可少补一点。
     */
    private const val MIN_GAIN = 0.55f
    private const val MAX_GAIN = 1.9f

    /** 前多少段全学（每段都测），快速把发音人语速测准 */
    private const val FULL_LEARN_SAMPLES = 5

    /** 全学结束后，每多少段抽 1 段继续学 */
    private const val SPARSE_LEARN_INTERVAL = 8

    /** 近期请求去重窗口大小（并发预取下要能记住多笔，单槽不够） */
    private const val RECENT_REQ_CAPACITY = 16

    /** 加权平均的权重上限（等效时间常数约 9 段，与响度均衡一致） */
    private const val MAX_AVERAGE_WEIGHT = 8

    /**
     * 异常样本剔除阈值：新样本与已学值之比超出该倍数（或取倒数）就丢弃。
     *
     * 真机实测同发音人正常段间波动在 ±20% 内（4.4~6.3 字/秒），
     * 而章标题类短段能测出高 50% 的离群值。取 2.0 足够宽松，只拦真正的异常。
     */
    private const val OUTLIER_RATIO = 2.0f

    /** 统计记录数软上限：超出按「学习次数少 + 久未更新」淘汰 */
    private const val MAX_STATS = 2000

    /** 学习数据 schema 版本。**2 = 相对门限口径**（12-06 二稿），1 的数据全部作废 */
    private const val SCHEMA_VERSION = 2

    /**
     * 同插件均值预热需要的最少兄弟样本数（与 SpeakerLoudnessManager 同值）。
     *
     * 取 2：同插件音色语速实测极差仅 0.96 字/秒，2 个样本的均值已足够稳；
     * 取 3 会让「某插件只有 2 个音色已学」时永远不预热，而那种情况恰恰最需要先验。
     */
    private const val WARMUP_MIN_SIBLINGS = 2

    private const val FILE_SCHEMA_KEY = "_格式版本"

    private const val FILE_BASE_DIR = "/storage/emulated/0/Download/chajian"
    private const val FILE_DIR_NAME = "mingwuyan"
    private const val FILE_NAME = "speed_stats.json"

    private val lock = Any()
    private var cachedStats: MutableMap<String, SpeedStat> = linkedMapOf()
    private var fileLoaded = false
    private val analyzingKeys = mutableSetOf<String>()

    private var enabledProvider: () -> Boolean = { false }

    /** 目标语速 provider（字/秒），设置页可调 */
    private var targetProvider: () -> Float = { TARGET_CHARS_PER_SEC }

    /** 用户总调节（倍率）：拉平之后再乘这一个，1.0 = 不调 */
    private var userSpeedProvider: () -> Float = { 1f }

    private val sparseCounters = mutableMapOf<String, Int>()

    /**
     * 近期已判过的请求：(reqId → 结论)，容量 [RECENT_REQ_CAPACITY] 的 LRU。
     *
     * ⚠️ 原实现是**单槽** `Triple`（12-06 复核发现的问题）：
     * 预取并发下 A 段判完 → B 段判完覆盖槽位 → A 段重试回来时 reqId 已失配
     * ⇒ 又推进一次 sparseCounters ⇒ 实际采样率低于设计的 1/8。
     * 单个槽位只能记住「最近一次」，而并发场景下「最近一次」往往不是「当前这次」。
     * 改成有界 LRU（LinkedHashMap accessOrder=true）后，重试只要还在窗口内就能命中。
     */
    /** 已记录过的请求键（防重试重复计量），与 [recentReqs] 分开维护语义 */
    private val recordedReqs = LinkedHashSet<String>()

    private val recentReqs = object : LinkedHashMap<String, Boolean>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean {
            return size > RECENT_REQ_CAPACITY
        }
    }

    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())

    data class SpeedInfo(
        val speakerKey: String,
        /** 最终应施加的 Sonic 变速倍率（已含拉平与用户总调节） */
        val speed: Float,
        /** 是否已学到该发音人的数据 */
        val learned: Boolean,
    )

    private data class SpeedStat(
        /** 学习次数 */
        val count: Int,
        /** 已学语速（字/秒） */
        val charsPerSec: Float,
        /** 最后更新时间戳 */
        val updatedAt: Long,
        /** 展示名 */
        val displayName: String,
    )

    fun init(
        enabledProvider: () -> Boolean,
        targetProvider: () -> Float,
        userSpeedProvider: () -> Float,
    ) {
        this.enabledProvider = enabledProvider
        this.targetProvider = targetProvider
        this.userSpeedProvider = userSpeedProvider
        loadFromFileLocked()
    }

    private fun targetCharsPerSec(): Float =
        targetProvider().coerceIn(MIN_TARGET, MAX_TARGET)

    /**
     * 计算当前配置应施加的最终变速倍率。
     *
     * 公式：`拉平增益 × 用户总调节`
     * - 拉平增益 = 目标语速 / 已学语速，夹在 [MIN_GAIN, MAX_GAIN]
     * - 用户总调节直接相乘，**不夹**（它是用户显式要的，夹了反而不跟手）
     *
     * 未学过（冷启动）时**先用同插件已学音色的均值作先验**（12-06 三稿），
     * 让新音色第一段就接近到位，而不是按原始语速播 5 段；
     * 拿不到先验（同插件已学不足 2 个 / 非插件型）才只返回用户总调节。
     */
    fun speedFor(config: TtsConfiguration?): SpeedInfo {
        if (config == null || !enabledProvider()) {
            return SpeedInfo(speakerKey(config), 1f, false)
        }
        val key = speakerKey(config)
        val user = userSpeedProvider().takeIf { it > 0f } ?: 1f
        val stat = stats()[key]
        if (stat == null || stat.charsPerSec <= 0f) {
            // 冷启动：该发音人还没学过。
            // 与响度同款先验（12-06 三稿）：同插件其它音色的基准通常接近，先用它们的均值
            // 算一个初始拉平增益，避免新音色头 5 段按原始语速播、让用户觉得「每次都要重新校对」。
            // 之后照旧按自己的测量值持续学习覆盖。详见 [siblingCpsPrior]。
            val priorCps = siblingCpsPrior(key)
            if (priorCps == null || priorCps <= 0f) {
                return SpeedInfo(key, user, false)
            }
            val warmup = (targetCharsPerSec() / priorCps).coerceIn(MIN_GAIN, MAX_GAIN)
            return SpeedInfo(key, warmup * user, false)
        }
        val flatten = (targetCharsPerSec() / stat.charsPerSec).coerceIn(MIN_GAIN, MAX_GAIN)
        return SpeedInfo(key, flatten * user, true)
    }

    /**
     * 同插件已学发音人的语速均值（字/秒）；不足 [WARMUP_MIN_SIBLINGS] 个时返回 null。
     *
     * 依据（真机实测）：讯飞配音插件下 3 个音色实测 7.67 / 7.86 / 6.90 字/秒，
     * **插件内极差仅 0.96 字/秒**（约 13%），而跨插件能到 3 倍以上。
     * 所以同插件均值是个好先验：取 7.67 作起点，最多偏 0.77（10%），
     * 远好于「一律不猜」（对 12.98 的发音人会偏 150% 以上）。
     *
     * 只对插件型发音人生效；本地/系统 TTS 返回 null，行为与改动前一致。
     */
    private fun siblingCpsPrior(key: String): Float? {
        if (!key.startsWith("plugin|")) return null
        val prefix = key.substringBeforeLast('|') + "|"
        var sum = 0f
        var n = 0
        // 用显式 for 而不是 forEach + return@forEach：后者依赖标签的隐式作用域，
        // 在本仓历史上出过「以为跳过一项、实际直接返回整个函数」的误读，显式循环不留歧义。
        for ((k, v) in stats()) {
            if (k == key || !k.startsWith(prefix)) continue
            if (v.charsPerSec <= 0f) continue
            sum += v.charsPerSec
            n++
        }
        return if (n >= WARMUP_MIN_SIBLINGS) sum / n else null
    }

    fun learnedSpeakerCount(): Int = stats().size

    /** 去重键：发音人 + 请求 id（不同发音人的同一 reqId 不应互相命中） */
    private fun reqKey(speakerKey: String, reqId: String): String = "$speakerKey#$reqId"


    /**
     * 本段是否需要测量（稀疏采样）。
     *
     * 与响度均衡同款：前 [FULL_LEARN_SAMPLES] 段全测，之后每 [SPARSE_LEARN_INTERVAL] 段抽 1 段。
     * 计数器按 reqId 去重——本方法在每次请求（含失败重试）都会执行，
     * 不去重的话重试会白推进计数器，实际采样率远低于设计值。
     */
    fun needsAnalysis(config: TtsConfiguration?, reqId: String = ""): Boolean {
        if (config == null || !enabledProvider()) return false
        val key = speakerKey(config)
        return synchronized(lock) {
            // 同一笔请求（含其全部重试）只判一次：查有界 LRU，不是单槽
            if (reqId.isNotEmpty()) {
                recentReqs[reqKey(key, reqId)]?.let { return@synchronized it }
            }
            val stat = stats()[key]
            val result = if (stat == null || stat.count < FULL_LEARN_SAMPLES) {
                true
            } else {
                val skipped = (sparseCounters[key] ?: 0) + 1
                if (skipped >= SPARSE_LEARN_INTERVAL) {
                    sparseCounters[key] = 0
                    true
                } else {
                    sparseCounters[key] = skipped
                    false
                }
            }
            if (reqId.isNotEmpty()) recentReqs[reqKey(key, reqId)] = result
            result
        }
    }

    /**
     * 记录一次测量结果。
     *
     * @param chars 本段有效字数（已去空白与标点）
     * @param voicedSeconds 本段语音时长（秒，已扣静音）
     */
    fun recordMeasured(
        config: TtsConfiguration?,
        chars: Int,
        voicedSeconds: Float,
        reqId: String = "",
    ) {
        if (config == null || !enabledProvider()) return
        if (voicedSeconds <= 0.05f) return
        // 短段不学（12-06 二稿）：字数太少时 字数/时长 的比值噪声极大。
        // 真机实测 1~6 字的段测出 0.95~8.03 字/秒，直接把加权平均带偏。
        // 注意这里**在去重登记之前**返回：短段既不学，也不该占用 reqId 名额。
        if (chars < MIN_MEASURE_CHARS) return
        val key = speakerKey(config)
        // 同一笔请求（含重试）只记一次，否则重试会把同一段音频重复计入加权平均
        if (reqId.isNotEmpty()) {
            val duplicated = synchronized(lock) { !recordedReqs.add(reqKey(key, reqId)) }
            if (duplicated) return
            // 有界：超出容量丢最早的（LinkedHashSet 保插入序）
            synchronized(lock) {
                while (recordedReqs.size > RECENT_REQ_CAPACITY) {
                    recordedReqs.remove(recordedReqs.first())
                }
            }
        }
        val cps = chars / voicedSeconds
        // 物理合理区间外的测量直接丢弃（多为音频异常/静音识别失败）
        if (cps < 1.0f || cps > 20f) {
            logger.debug { "speed measure out of range: cps=$cps chars=$chars dur=$voicedSeconds" }
            return
        }
        // 诊断行（12-06 二稿新增）：排障时能直接从日志核对「测到多少 / 施加多少倍率」。
        // 一稿缺这一行，导致「统一后反而更慢」只能靠事后反推缓存音频才发现。
        logger.debug {
            "speed learn: speaker=${displayNameOf(config)} cps=%.2f chars=%d voiced=%.2fs"
                .format(cps, chars, voicedSeconds)
        }
        recordLocked(key, cps, displayNameOf(config))
    }

    fun reset() {
        synchronized(lock) {
            cachedStats = linkedMapOf()
            sparseCounters.clear()
            recentReqs.clear()
            recordedReqs.clear()
            fileLoaded = true
            deleteFileLocked()
        }
    }

    /** 某个发音人当前的拉平增益（倍率，不含用户总调节）；未学过返回 null */
    fun flattenGainFor(config: TtsConfiguration?): Float? {
        if (config == null) return null
        val stat = stats()[speakerKey(config)] ?: return null
        if (stat.charsPerSec <= 0f) return null
        return (targetCharsPerSec() / stat.charsPerSec).coerceIn(MIN_GAIN, MAX_GAIN)
    }

    /** 某个发音人已学语速（字/秒），供设置页/调试展示 */
    fun measuredCharsPerSec(config: TtsConfiguration?): Float? {
        if (config == null) return null
        return stats()[speakerKey(config)]?.charsPerSec
    }

    private fun recordLocked(key: String, charsPerSec: Float, displayName: String) {
        synchronized(lock) {
            val map = stats().toMutableMap()
            val old = map[key]
            // 异常样本保护（12-06 二稿）：与已学值偏离过大的一次测量不并入平均。
            // 真机实测里章标题类短段（「053 裴砚宁以前疑似猥亵妇女？」14 字）测出 8.24 字/秒，
            // 比同发音人旁白中位 5.4 高出 50%——不是发音人变快了，是短句的起止停顿占比更高。
            // 阈值取 2.0 倍：正常的段间波动实测在 4.4~6.3 之间（±20%），2 倍已足够宽松，
            // 只拦真正的离群值。冷启动（old == null）时不拦，否则永远学不到第一个值。
            if (old != null && old.charsPerSec > 0f) {
                val ratio = charsPerSec / old.charsPerSec
                if (ratio > OUTLIER_RATIO || ratio < 1f / OUTLIER_RATIO) {
                    logger.debug {
                        "speed sample rejected as outlier: speaker=${displayName.ifBlank { key }} " +
                                "sample=%.2f learned=%.2f ratio=%.2f"
                                    .format(charsPerSec, old.charsPerSec, ratio)
                    }
                    return
                }
            }
            val w = old?.count?.coerceAtMost(MAX_AVERAGE_WEIGHT) ?: 0
            val avg = if (old == null) charsPerSec
            else ((old.charsPerSec * w) + charsPerSec) / (w + 1)
            map[key] = SpeedStat(
                count = ((old?.count ?: 0) + 1).coerceAtMost(9999),
                charsPerSec = avg,
                updatedAt = System.currentTimeMillis(),
                displayName = displayName.takeIf { it.isNotBlank() } ?: old?.displayName ?: "",
            )
            cachedStats = trimLocked(map)
            persistLocked()
        }
    }

    /** 超出上限时淘汰「学习次数少 + 久未更新」的记录 */
    private fun trimLocked(map: MutableMap<String, SpeedStat>): MutableMap<String, SpeedStat> {
        if (map.size <= MAX_STATS) return map
        return map.entries
            .sortedWith(
                compareByDescending<Map.Entry<String, SpeedStat>> { it.value.count }
                    .thenByDescending { it.value.updatedAt }
            )
            .take(MAX_STATS)
            .associate { it.key to it.value }
            .toMutableMap()
    }

    fun speakerKey(config: TtsConfiguration?): String {
        if (config == null) return "unknown"
        val source = config.source
        return when (source) {
            is PluginTtsSource -> "plugin|${source.pluginId}|${source.voice}"
            is LocalTtsSource -> "local|${source.engine}|${source.voice}"
            else -> "tts|${source.javaClass.simpleName}|${source.voice}"
        }
    }

    private fun displayNameOf(config: TtsConfiguration?): String {
        if (config == null) return ""
        return when (val source = config.source) {
            is PluginTtsSource -> source.voice
            is LocalTtsSource -> source.voice
            else -> source.voice.takeIf { it.isNotBlank() } ?: source.javaClass.simpleName
        }
    }

    private fun stats(): MutableMap<String, SpeedStat> {
        if (!fileLoaded) synchronized(lock) { if (!fileLoaded) loadFromFileLocked() }
        return cachedStats
    }

    private fun loadFromFileLocked() {
        fileLoaded = true
        runCatching {
            val dir = File(FILE_BASE_DIR, FILE_DIR_NAME)
            val file = File(dir, FILE_NAME)
            // 清理历史遗留的 .v{N}.bak 备份（与响度同口径：旧版本数据直接作废不保留）
            runCatching {
                dir.listFiles()?.forEach { f ->
                    if (f.isFile && f.name.startsWith("$FILE_NAME.v") && f.name.endsWith(".bak")) {
                        if (f.delete()) logger.info { "stale speed backup removed: ${f.name}" }
                    }
                }
            }.onFailure { logger.warn(it) { "stale speed backup cleanup failed" } }
            if (!file.exists()) {
                cachedStats = linkedMapOf()
                return@runCatching
            }
            val root = JSONObject(file.readText())
            val fileVersion = root.optInt(FILE_SCHEMA_KEY, 1)
            if (fileVersion != SCHEMA_VERSION) {
                logger.info {
                    "speed stats schema mismatch: file=$fileVersion expected=$SCHEMA_VERSION, discard and re-learn"
                }
                runCatching { if (file.delete()) logger.info { "speed stats discarded: ${file.absolutePath}" } }
                cachedStats = linkedMapOf()
                return@runCatching
            }
            cachedStats = parse(root)
        }.onFailure {
            logger.warn(it) { "speed load from file failed" }
            cachedStats = linkedMapOf()
        }
    }

    private fun parse(root: JSONObject): MutableMap<String, SpeedStat> {
        val result = linkedMapOf<String, SpeedStat>()
        root.keys().forEach { key ->
            if (key == FILE_SCHEMA_KEY) return@forEach
            val obj = root.optJSONObject(key) ?: return@forEach
            val inner = obj.optString("_内部key", "").takeIf { it.isNotBlank() } ?: return@forEach
            result[inner] = SpeedStat(
                count = obj.optInt("学习次数", 0),
                charsPerSec = obj.optString("语速", "").removeSuffix(" 字/秒").toFloatOrNull() ?: 0f,
                updatedAt = obj.optLong("_更新时间戳", 0L),
                displayName = obj.optString("发音人", ""),
            )
        }
        return result
    }

    private fun persistLocked() {
        runCatching {
            val dir = File(FILE_BASE_DIR, FILE_DIR_NAME)
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, FILE_NAME)
            if (cachedStats.isEmpty()) {
                if (file.exists()) file.delete()
                return@runCatching
            }
            val root = JSONObject()
            root.put(FILE_SCHEMA_KEY, SCHEMA_VERSION)
            cachedStats.forEach { (key, stat) ->
                val displayKey = buildDisplayKey(stat.displayName, key)
                root.put(displayKey, JSONObject().apply {
                    put("发音人", stat.displayName.ifBlank { key.substringAfterLast('|') })
                    put("学习次数", stat.count)
                    put("语速", "%.2f 字/秒".format(stat.charsPerSec))
                    put("最后更新", timeFormat.format(Date(stat.updatedAt)))
                    put("_内部key", key)
                    put("_更新时间戳", stat.updatedAt)
                })
            }
            file.writeText(root.toString(2))
        }.onFailure { logger.warn(it) { "speed persist to file failed" } }
    }

    private fun deleteFileLocked() {
        runCatching {
            val file = File(FILE_BASE_DIR, FILE_DIR_NAME + "/" + FILE_NAME)
            if (file.exists()) file.delete()
        }.onFailure { logger.warn(it) { "speed delete file failed" } }
    }

    /** 顶层展示 key：优先 displayName，重名时带 voice 后缀区分 */
    private fun buildDisplayKey(displayName: String, speakerKey: String): String {
        val voice = speakerKey.substringAfterLast('|')
        return if (displayName.isBlank()) voice.ifBlank { speakerKey }
        else "$displayName ($voice)"
    }
}
