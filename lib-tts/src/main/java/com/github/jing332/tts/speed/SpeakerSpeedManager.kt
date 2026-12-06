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
 * 语速均衡管理器（12-06 新增；三审改为「原速为主 + 死区轻拉 + 开环测量」）
 *
 * ## 要解决什么（12-06 三审：原速为主 + 死区轻拉）
 *
 * 用户诉求：尽量保留各发音人原本语速，只有「格外偏慢/偏快」的才统一，另加一根总滑杆。
 * 之前「把每个发音人一律拉到同一个固定字/秒」是错的——字/秒相等 ≠ 听感一样快，
 * 短对话测量还飘，硬拉反而把正常语速压坏。现在分两层：
 *
 * 1. **死区层**（本类）：实测语速落在舒适带（中心 × 0.9 ~ × 1.2）内 → 原速不动（增益 1.0）；
 *    只有明显超出才朝边界轻拉一把（增益夹 0.85~1.30），绝不重压。见 [deadBandGain]。
 * 2. **总调节层**（设置页单根滑杆）：整体快/慢，对所有发音人同一个乘数。
 *
 * 两层相乘：`最终 = 死区增益 × 用户总调节`。总调节是同一乘数，不破坏死区后的相对关系。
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
 *   （20ms 帧 RMS，参考峰值取 90 百分位、门限 = 峰值 -30dB，并加 3 帧平滑与 ≤120ms 补洞）统计。
 *   ⚠️ 一稿用的是**固定绝对门限** 0.012，真机实测把「响度差异」误算成了「语速差异」：
 *   安静发音人（千嶂 -26.4dB）的语音时长被少算到一半，字/秒被高估 2 倍以上，
 *   拉平增益被夹到下限 ⇒ 整段按 0.55 倍播，慢一倍。详见该处理器类注释的实测数据。
 * - **字数按有效字符计**：去掉空白与标点，只数真正发音的字。
 * - **短段不学**：有效字数 < [MIN_MEASURE_CHARS] 的段不参与测量（比值噪声太大）。
 *
 * ## 学习节奏（与响度同款）
 *
 * 前 [FULL_LEARN_SAMPLES] 段全学，之后每 [SPARSE_LEARN_INTERVAL] 段抽 1 段持续学。
 * 每个发音人保存最近 [MAX_SAMPLE_BUFFER] 条原始样本，**当前语速取这些样本的中位数**
 * （12-06 三审：由加权平均改为中位数，天然抗个别虚高读数），让新样本能追上漂移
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
     * 12-06 二稿新增、三审由 8 提到 20：短段（「滚。」「嗯。」这类）字数太少，字数/时长
     * 的比值噪声极大；更关键的是 8~18 字的短对话会因句首/句尾轻音被门限切掉而把字/秒
     * 虚高到 8+（真机同一「播客男声」逐条 4.3~8.3 乱跳）。20 字以下的段**不参与测量**
     * （仍然正常播放，只是不学），把采样留给真正有统计意义的整句。
     */
    private const val MIN_MEASURE_CHARS = 20

    /**
     * 一次测量最少要有的语音时长（秒）。太短的段占比噪声大，同样不学。
     * 与 [MIN_MEASURE_CHARS] 双门槛：字数或时长任一不达标都不学。
     */
    private const val MIN_MEASURE_SECONDS = 1.5f

    /**
     * 舒适带中心语速：字/秒（死区中心；5.0 → 舒适带 4.5~6.0）。
     *
     * ## 5.0 的来源（12-06 二稿已用真机数据校准过，不再是纯经验值）
     *
     * 二稿拿手机上的**真实成品**做了实测：把 audio-cache 里的 wav 与 U阅 日志的
     * 段落文本按「提交时间 ↔ 文件写入时间」配对，用新的相对门限口径量出
     * 佩兰（旁白，16 段）的实际字/秒：**中位 5.40**，主体区间 4.41~6.31。
     * 另有一段 14 字的章标题（「053 裴砚宁以前疑似猥亵妇女？」）测得 8.24，
     * 比中位高 50% —— 短句的起止停顿占比更高，不是发音人变快，属离群值。
     * 12-06 三审后这类短句（<[MIN_MEASURE_CHARS] 字）直接不学；更长的离群值再由
     * 中位数与 [OUTLIER_RATIO] 兜底剔除。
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
     * 死区（舒适带）：以 [targetCharsPerSec] 为中心，上下各留一段不动的区间。
     * 带内一律按原速播（增益 1.0）；只有超出带子才朝边界轻拉一把。
     * 中心 5.0 时 = 4.5 ~ 6.0 字/秒，落在「中文有声书 4~5.5、正常对话 4~6」的舒适区。
     */
    private const val BAND_LO_RATIO = 0.9f   // 下沿 = 中心 × 0.9（5.0 → 4.5）
    private const val BAND_HI_RATIO = 1.2f   // 上沿 = 中心 × 1.2（5.0 → 6.0）

    /**
     * 死区增益的夹幅（避免重压/猛拉产生 Sonic 金属感、吞字）。
     * 明显偏快的最多只压到 85%、明显偏慢的最多只提到 130%，超出也到此为止——
     * 「只拉一把」，保留原音色，不再像旧的 0.55~1.9 那样大幅改动。
     */
    private const val GAIN_SLOW_LIMIT = 0.85f
    private const val GAIN_FAST_LIMIT = 1.30f

    /** 前多少段全学（每段都测），快速把发音人语速测准 */
    private const val FULL_LEARN_SAMPLES = 5

    /** 全学结束后，每多少段抽 1 段继续学 */
    private const val SPARSE_LEARN_INTERVAL = 8

    /** 近期请求去重窗口大小（并发预取下要能记住多笔，单槽不够） */
    private const val RECENT_REQ_CAPACITY = 16

    /** 每个发音人保留的原始语速样本条数上限（取中位数用；约等于 15 段的时间常数） */
    private const val MAX_SAMPLE_BUFFER = 15

    /**
     * 异常样本剔除阈值：新样本与「已学中位数」之比超出该倍数（或取倒数）就丢弃。
     *
     * 12-06 三审由 2.0 收紧到 1.5：旧值太松，短句虚高的 8 分读数（比中位高 50%+）
     * 能钻进来把中位数也带偏。只在已积累 ≥3 个样本时启用，样本少时靠中位数本身抗离群。
     */
    private const val OUTLIER_RATIO = 1.5f

    /** 统计记录数软上限：超出按「学习次数少 + 久未更新」淘汰 */
    private const val MAX_STATS = 2000

    /** 学习数据 schema 版本。**3 = 样本列表+中位数**（12-06 三审）；1/2 的数据全部作废重学 */
    private const val SCHEMA_VERSION = 3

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
        /** 学习次数（累计） */
        val count: Int,
        /** 最近的原始语速样本（字/秒，最多 [MAX_SAMPLE_BUFFER] 条）；当前采用值取其中位数 */
        val samples: List<Float>,
        /** 最后更新时间戳 */
        val updatedAt: Long,
        /** 展示名 */
        val displayName: String,
    ) {
        /** 当前采用的语速 = 样本中位数（天然抗个别离群/虚高读数） */
        val charsPerSec: Float = medianOf(samples)
    }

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
     * 死区控制律：给一个「实测字/秒」，算应施加的拉平增益（12-06 三审）。
     * - 带内 [lo, hi]（中心 × 0.9 ~ × 1.2）→ 1.0，原速不动；
     * - 高于 hi → 压到 hi（增益 = hi/rate，夹在 [GAIN_SLOW_LIMIT, 1.0]）；
     * - 低于 lo → 提到 lo（增益 = lo/rate，夹在 [1.0, GAIN_FAST_LIMIT]）。
     */
    private fun deadBandGain(rateCps: Float): Float {
        if (rateCps <= 0f) return 1f
        val center = targetCharsPerSec()
        val lo = center * BAND_LO_RATIO
        val hi = center * BAND_HI_RATIO
        return when {
            rateCps > hi -> (hi / rateCps).coerceIn(GAIN_SLOW_LIMIT, 1f)
            rateCps < lo -> (lo / rateCps).coerceIn(1f, GAIN_FAST_LIMIT)
            else -> 1f
        }
    }

    /**
     * 计算当前配置应施加的最终变速倍率（12-06 三审：死区控制律，以原速为主）。
     *
     * 公式：`死区增益 × 用户总调节`
     * - 死区增益见 [deadBandGain]：实测在舒适带内 → 1.0 原速；超出才朝边界轻拉，夹 0.85~1.30。
     * - 用户总调节直接相乘，**不夹**（用户显式要的，夹了不跟手）。
     *
     * 未学过（冷启动）时先用同插件已学音色的均值作先验，走同一个死区函数；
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
            // 冷启动：该发音人还没学过。用同插件其它音色的均值作先验，走同一个死区函数，
            // 避免新音色头几段按原始语速播、让用户觉得「每次都要重新校对」。详见 [siblingCpsPrior]。
            val priorCps = siblingCpsPrior(key)
            if (priorCps == null || priorCps <= 0f) {
                return SpeedInfo(key, user, false)
            }
            return SpeedInfo(key, deadBandGain(priorCps) * user, false)
        }
        val flatten = deadBandGain(stat.charsPerSec)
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
        if (voicedSeconds < MIN_MEASURE_SECONDS) return
        // 短段不学（12-06 二稿；三审把门槛提到 20 字 + 1.5 秒）：字数太少时 字数/时长
        // 的比值噪声极大。真机实测 1~6 字的段测出 0.95~8.03 字/秒；8~18 字的短对话也会
        // 因句首尾轻音被切而虚高到 8+。这类段**不参与学习**（仍正常播放，只是不学）。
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

    /** 某个发音人当前的拉平增益（死区控制律，倍率，不含用户总调节）；未学过返回 null */
    fun flattenGainFor(config: TtsConfiguration?): Float? {
        if (config == null) return null
        val stat = stats()[speakerKey(config)] ?: return null
        if (stat.charsPerSec <= 0f) return null
        return deadBandGain(stat.charsPerSec)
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
            // 异常样本保护（12-06 三审）：已积累 ≥3 个样本时，用「中位数」做基准，偏离超过
            // [OUTLIER_RATIO]（1.5 倍）就丢弃。样本不足时先收下（首样本必须收，否则学不到），
            // 后续靠「取中位数」本身抗个别离群。
            if (old != null && old.samples.size >= 3 && old.charsPerSec > 0f) {
                val ratio = charsPerSec / old.charsPerSec
                if (ratio > OUTLIER_RATIO || ratio < 1f / OUTLIER_RATIO) {
                    logger.debug {
                        "speed sample rejected as outlier: speaker=${displayName.ifBlank { key }} " +
                                "sample=%.2f learnedMedian=%.2f ratio=%.2f"
                                    .format(charsPerSec, old.charsPerSec, ratio)
                    }
                    return
                }
            }
            // 追加样本、只保留最近 [MAX_SAMPLE_BUFFER] 条；当前语速 = 中位数（见 SpeedStat.charsPerSec）
            val newSamples = ArrayList<Float>(old?.samples ?: emptyList())
            newSamples.add(charsPerSec)
            while (newSamples.size > MAX_SAMPLE_BUFFER) newSamples.removeAt(0)
            map[key] = SpeedStat(
                count = ((old?.count ?: 0) + 1).coerceAtMost(9999),
                samples = newSamples,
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
            // 优先读「样本」数组（v3 起）；缺失则回退旧「语速」单值（仅作容错，正常不会走到）
            val arr = obj.optJSONArray("样本")
            val samples = ArrayList<Float>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val f = arr.optDouble(i, Double.NaN)
                    if (!f.isNaN()) samples.add(f.toFloat())
                }
            }
            if (samples.isEmpty()) {
                val one = obj.optString("语速", "").removeSuffix(" 字/秒").toFloatOrNull()
                if (one != null && one > 0f) samples.add(one)
            }
            if (samples.isEmpty()) return@forEach
            result[inner] = SpeedStat(
                count = obj.optInt("学习次数", 0),
                samples = samples,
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
                    put("样本", org.json.JSONArray().apply { stat.samples.forEach { put(it.toDouble()) } })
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

/** 中位数（空列表返回 0）。用于把「最近的原始语速样本」压成一个抗离群的采用值。 */
private fun medianOf(values: List<Float>): Float {
    if (values.isEmpty()) return 0f
    val s = values.sorted()
    val n = s.size
    return if (n % 2 == 1) s[n / 2]
    else (s[n / 2 - 1] + s[n / 2]) / 2f
}
