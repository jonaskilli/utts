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
 * 语速 = 字数 / 语音时长（字/秒）。两个细节：
 * - **必须扣掉静音**：TTS 输出前后常有静音垫，直接拿总时长算会把所有人都拉成一样慢。
 *   这里用响度那套同一口径的 voice gate（幅度 ≥ [VOICE_GATE]）统计「语音时长」。
 * - **字数按有效字符计**：去掉空白与标点，只数真正发音的字。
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

    /** 语音门限：低于此幅值视为静音，不计入语音时长（与响度均衡同口径） */
    private const val VOICE_GATE = 0.012f

    /** 一段音频至少要有这么多语音样本才承认这次测量（约 0.02s @16k，防抖） */
    private const val MIN_VOICED_SAMPLES = 320L

    /**
     * 固定目标语速：字/秒。
     *
     * ⚠️ **取值性质：经验估计，不是实测**（12-06 如实标注）。
     *
     * 曾试图用「用户手机真实缓存 + 日志文本」配对实测量出分布，但没有做成：
     * 缓存文件名 = `md5(engine|voice|rate|content)[8:24]`（权威算法见 U阅 的
     * `io.legado.app.service.TtsCacheFileName`），反推需要精确的 engine 字符串与章名，
     * 而日志里没有这两项——468 个缓存文件撞 436 条日志文本，零命中。
     * 所以 5.0 的来源只是中文有声书的常见区间（约 4~5.5 字/秒）取中位，
     * 与响度目标 -15dB 那种「量了 272 个真实成品」的实测**不是一个证据等级**。
     *
     * 校准办法（12-06 定了这条路线）：装上后播几段，读
     * `Download/chajian/mingwuyan/speed_stats.json` 里各发音人的真实字/秒，
     * 看分布再定这个值。在那之前用户可自己在设置里调「对齐到」。
     *
     * 选 5.0 作为起点的合理性：中位水平，多数发音人只需小幅调整；
     * 极端慢的（3 字/秒）会被加速 1.67 倍、极快的（7 字/秒）压到 0.71 倍，
     * 都在 Sonic 的舒适区内（超过 2 倍才明显失真）。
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

    /** 统计记录数软上限：超出按「学习次数少 + 久未更新」淘汰 */
    private const val MAX_STATS = 2000

    /** 学习数据 schema 版本 */
    private const val SCHEMA_VERSION = 1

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
     * 未学过（冷启动）时只返回用户总调节——先按基准播一段，学完立即到位。
     */
    fun speedFor(config: TtsConfiguration?): SpeedInfo {
        if (config == null || !enabledProvider()) {
            return SpeedInfo(speakerKey(config), 1f, false)
        }
        val key = speakerKey(config)
        val user = userSpeedProvider().takeIf { it > 0f } ?: 1f
        val stat = stats()[key]
        if (stat == null || stat.charsPerSec <= 0f) {
            return SpeedInfo(key, user, false)
        }
        val flatten = (targetCharsPerSec() / stat.charsPerSec).coerceIn(MIN_GAIN, MAX_GAIN)
        return SpeedInfo(key, flatten * user, true)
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
        if (chars < 2 || voicedSeconds <= 0.05f) return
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
