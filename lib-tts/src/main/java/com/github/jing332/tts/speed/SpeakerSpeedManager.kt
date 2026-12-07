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
 * 1. **死区层**（本类）：实测语速落在舒适带（12-07 收到中心 × 0.96 ~ × 1.08）内 → 原速不动（增益 1.0）；
 *    只有明显超出才朝边界轻拉一把（增益夹 [GAIN_SLOW_LIMIT] 0.75 ~ [GAIN_FAST_LIMIT] 1.45），绝不重压。
 *    （旧注释写的 0.9~1.2 带宽、0.85~1.30 夹幅都是 12-06 的旧值，12-07 已收紧/放宽，勿再引用）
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
     * 12-06 二稿新增、三审提到 20。12-07 标点实验后定 28：
     * 本会话 92 笔真实样本里，20~30 字档标准差 0.43（虚高重灾区），30~40 字档仅 0.05，
     * ≥28 字合格率约 55% —— 攒 5 个样本约 10 段（15 秒朗读）。
     * 曾定 40（合格率 25%、需 20 段半分钟），用户 12-07 明确「希望尽快改变，
     * 后续细调」，28 是「够稳又够快」的甜点值。低于 28 的段**不参与测量**
     * （仍然正常播放，只是不学），把采样留给真正有统计意义的整句。
     */
    private const val MIN_MEASURE_CHARS = 28

    /**
     * 一次测量最少要有的语音时长（秒）。太短的段占比噪声大，同样不学。
     * 与 [MIN_MEASURE_CHARS] 双门槛：字数或时长任一不达标都不学。
     */
    private const val MIN_MEASURE_SECONDS = 1.5f

    /**
     * 舒适带中心语速：字/秒（死区中心；5.0 → 舒适带 4.8~5.4）。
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
     * ⚠️ 口径一致性（改这里必须同步改实现）：
     * - 12-06 二稿校准时按**首尾跨度**口径（第一个语音帧到最后一个语音帧，含句中停顿）；
     * - **12-07 标点实验后口径升级**：v4 学习的是**纯语速**（首尾跨度 − 标点数×插件停顿系数），
     *   实验标定悦读 0.24、千问 0.12 秒/标点。同一批佩兰数据按 v4 口径回算：
     *   零标点段 4.78/4.55 → 纯语速与跨度口径基本一致（零标点段无补偿），
     *   高标点段 4.09→约 4.5+。**纯语速的目标值与旧跨度口径的 5.0 含义不同**——
     *   普通正文（标点密度约 0.11）下跨度口径的 5.0 约等于纯语速口径的 5.3。
     *   ⚠️ 用户需在装机后按听感重调设置页目标值（可能 5.0 → 5.3 附近），
     *   这是听感决定，不写死在代码里。
     *
     * 所以 5.0 落在用户实际听感区间的偏下沿 —— 即**拉平后整体略快于现在的旁白**，
     * 与用户「中文有声书舒适区间 4~5.5 字/秒」的判断一致。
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
     * 12-07 会话定稿：带宽从 0.9~1.2 收到 0.96~1.08（中心 5.0 时 = 4.8 ~ 5.4）。
     * 依据：标点实验证明旧带宽下「拉平」对带内发音人根本不发生（7 个在用音色只动了 3 个，
     * 拉平后极差仍 1.50 字/秒）；收紧后极差 0.60，且夹幅同步放宽到 0.75~1.45 保证够得着。
     * 12-06 旧值 0.9/1.2 的出处与论证见 git 历史（本注释不留假信息）。
     */
    private const val BAND_LO_RATIO = 0.96f  // 下沿 = 中心 × 0.96（5.0 → 4.8；12-07 会话定稿：两头都往中心收）
    private const val BAND_HI_RATIO = 1.08f  // 上沿 = 中心 × 1.08（5.0 → 5.4）

    /**
     * 死区增益的夹幅（避免重压/猛拉产生 Sonic 金属感、吞字）。
     *
     * 12-07 与死区带宽一起收紧：带宽从 4.5~6.0 收到 4.8~5.4 后，
     * 千问（纯语速约 6.7）需要 0.80、悦读听川（约 3.9）需要 1.24，
     * 旧的 0.85~1.30 两头都够不着，故放宽到 0.75~1.45。
     * Sonic 变速在 0.75~1.45 内仍属轻度（旧一稿的 0.55~1.9 才是重压）。
     */
    private const val GAIN_SLOW_LIMIT = 0.75f
    private const val GAIN_FAST_LIMIT = 1.45f

    /** 前多少段全学（每段都测），快速把发音人语速测准 */
    private const val FULL_LEARN_SAMPLES = 5

    /** 全学结束后，每多少段抽 1 段继续学 */
    private const val SPARSE_LEARN_INTERVAL = 8

    /** 近期请求去重窗口大小（并发预取下要能记住多笔，单槽不够） */
    private const val RECENT_REQ_CAPACITY = 16

    /** 每个发音人保留的纯语速样本条数上限（取中位数用；12-07 由 15 收到 12，追漂移更快） */
    private const val MAX_SAMPLE_BUFFER = 12

    /**
     * 异常样本剔除阈值：新样本与「已学中位数」之比超出该倍数（或取倒数）就丢弃。
     *
     * 12-06 三审由 2.0 收紧到 1.5：旧值太松，短句虚高的 8 分读数（比中位高 50%+）
     * 能钻进来把中位数也带偏。只在已积累 ≥3 个样本时启用，样本少时靠中位数本身抗离群。
     */
    private const val OUTLIER_RATIO = 1.5f

    /** 统计记录数软上限：超出按「学习次数少 + 久未更新」淘汰 */
    private const val MAX_STATS = 2000

    /** 学习数据 schema 版本。**4 = 样本改存 (字数,时长,标点数) 三元组**（12-07 标点实验）；1~3 全部作废重学 */
    private const val SCHEMA_VERSION = 4

    /**
     * 同插件基准需要的最少已学音色数。
     *
     * 12-07 从 2 降到 1（用户令「语速尽快改变」）：千问内部极差 0.02、微软 0.12、
     * 火山 0.07——插件内一个音色的读数就能代表全插件，第 2 个音色第 1 段即正确速度。
     *
     * ⚠️ **12-07 独立复核推翻原来的说法**：原文写「内部差异大的插件（讯飞极差 2.5、
     * 音恋 2.5）由 [coherentPluginCps] 的极差判据自动挡住」——**那是假信息**。
     * 只有 1 个样本时 `max - min` 恒为 0，极差判据**永远不成立**，照样返回单值当插件基准。
     * 实算：悦读内 佩兰 4.78 / 沐阳 6.91，极差 2.1 > 0.6，**当前在用的插件本身就不一致**；
     * 只学过佩兰时切到沐阳，第 1 段会拿到 1.2 倍增益（正确应为 0.83），快约 20%，
     * 第 2 段样本进来后一步跳回，听感是「突跳」而不是「慢慢纠正」。
     *
     * ⇒ 现在的做法：**保留 1 个兄弟就出先验**（不违背用户令），但该基准无法验证
     * 「插件内一致」时按 [PRIOR_DAMP_SINGLE] 半强度使用——宁可只改一半，
     * 也不要把另一个音色的语速硬套上来。
     */
    private const val WARMUP_MIN_SIBLINGS = 1

    /**
     * 未经校验的插件基准（插件内只有 1 个已学音色）的可用强度。
     *
     * 0.5 = 增益向 1.0 折半：真值若偏快 20%，实际只偏约 10%，且方向仍对（比不猜强）；
     * 一旦第 2 个音色学出来、极差判据生效，就恢复全强度。
     */
    private const val PRIOR_DAMP_SINGLE = 0.5f

    /**
     * 标点停顿补偿系数（秒/标点）——12-07 标点实验真机标定。
     *
     * 实验：同一发音人读等字数、只变标点密度的六段文本，
     * 每层标点的段间时长差反推每标点停顿：
     * - 悦读（readin）：约 0.24 秒/标点
     * - 千问（qianwen）：约 0.12 秒/标点（句间停顿约为悦读的一半）
     * - 其余插件未标定，用默认 0.18（两实测值的中间值）起步，随学习自然覆盖
     *
     * ⚠️ 这是「插件级」属性不是发音人级：停顿风格由插件的合成引擎决定。
     * 只用于**测量补偿**（从语音时长里扣掉停顿，得到纯语速），
     * 不改变实际播放——播放时的停顿仍是插件自己的。
     */
    private const val DEFAULT_PAUSE_PER_MARK = 0.18f

    /** 同插件音色纯语速极差低于该值（字/秒）→ 判定「插件内一致」，启用插件基准双层制 */
    private const val PLUGIN_COHERENT_RANGE = 0.6f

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
        /**
         * 最近的原始语速样本（**已扣标点停顿后的纯语速**，字/秒，最多 [MAX_SAMPLE_BUFFER] 条）。
         *
         * 12-07 标点实验（等字数、只变标点的六段对照）证实：v3 口径的 cps 把句中标点
         * 停顿全算进了分母——同一发音人标点每多一层，cps 就掉 0.35 左右（佩兰
         * 4.78→4.44→4.09，沐阳 6.91→6.52→6.23，两组阶梯完全同构）。
         * 这是把「文本属性」误当成「发音人属性」。v4 起样本存**扣停顿后的纯语速**，
         * 停顿时长按标点数 × 插件系数从语音时长里扣（见 [pauseSecondsPerMark]）。
         */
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
     * 计算当前配置应施加的最终变速倍率（12-07：双层制 + 死区，作用于纯语速）。
     *
     * 公式：`死区增益 × 用户总调节`
     * - 死区增益见 [deadBandGain]：实测纯语速在舒适带内 → 1.0 原速；超出才朝边界轻拉。
     * - 用户总调节直接相乘，**不夹**（用户显式要的，夹了不跟手）。
     *
     * 取值双层（12-07 会话定稿）：
     * 1. **插件基准**：该插件已学音色 ≥2 个、且纯语速极差 < [PLUGIN_COHERENT_RANGE] 时，
     *    以插件均值作为该插件所有音色的基准（同插件发音人语速天然接近——千问内极差 0.02、
     *    火山 0.07、微软 0.12，逐个音色各自学等于同一件事测 N 遍）。
     *    例外插件（讯飞内极差 2.5、音恋 2.5）自动不满足极差条件，退回逐人。
     * 2. **逐人基准**：不满足插件基准条件时，按该发音人自己的样本中位数（原 v3 行为）。
     *
     * 未学过且拿不到插件基准（冷启动）时，退回同插件均值先验 → 用户总调节。
     */
    fun speedFor(config: TtsConfiguration?): SpeedInfo {
        if (config == null || !enabledProvider()) {
            return SpeedInfo(speakerKey(config), 1f, false)
        }
        val key = speakerKey(config)
        val user = userSpeedProvider().takeIf { it > 0f } ?: 1f
        val stat = stats()[key]
        val pluginCps = coherentPluginCps(key)
        val effectiveCps = pluginCps ?: stat?.charsPerSec?.takeIf { it > 0f }
        if (effectiveCps == null || effectiveCps <= 0f) {
            // 该发音人没学过、同插件也没有可用的兄弟读数：不猜，按原始语速播。
            return SpeedInfo(key, user, false)
        }
        var flatten = deadBandGain(effectiveCps)
        // 12-07 复核修正：pluginCps 来自**别人的**读数且插件内只有它一个样本时，
        // 「插件内一致」这个前提无法验证（单样本极差恒为 0）⇒ 半强度使用。
        // 该发音人自己学过（stat != null）时不衰减：此时 pluginCps 就是它自己的值。
        if (stat == null && pluginSampleCount(key) < 2) {
            flatten = 1f + (flatten - 1f) * PRIOR_DAMP_SINGLE
        }
        return SpeedInfo(key, flatten * user, stat != null)
    }

    /**
     * 该发音人的有效基准纯语速：插件基准优先，逐人次之，都没有返回 null。
     * 插件基准的判定见 [coherentPluginCps]（≥[WARMUP_MIN_SIBLINGS] 个音色；
     * 只有 1 个时无法验证一致性，由 [speedFor] 半强度使用）。
     */
    private fun effectiveCpsFor(key: String, stat: SpeedStat?): Float? {
        val pluginCps = coherentPluginCps(key)
        if (pluginCps != null) return pluginCps
        return stat?.charsPerSec?.takeIf { it > 0f }
    }

    /** 同插件已学音色数（含自己），用于判断插件基准是否经过「极差」校验 */
    private fun pluginSampleCount(key: String): Int {
        if (!key.startsWith("plugin|")) return 0
        val prefix = key.substringBeforeLast('|') + "|"
        var n = 0
        for ((k, v) in stats()) {
            if (k.startsWith(prefix) && v.charsPerSec > 0f) n++
        }
        return n
    }

    /**
     * 插件级基准纯语速（字/秒）：同插件已学 ≥[WARMUP_MIN_SIBLINGS] 个音色、
     * 且它们的中位数极差 < [PLUGIN_COHERENT_RANGE]（插件内一致）时返回均值，否则 null。
     *
     * 依据（12-07 会话实测）：千问 2 音色 6.57/6.55（极差 0.02）、火山 0.07、微软 0.12
     * ——这些插件逐个音色学是浪费；讯飞 2.52、音恋 2.54 ——这两家必须逐人。
     *
     * ⚠️ 极差判据**至少要有 2 个样本才有判别力**（1 个样本 max-min 恒为 0）。
     * 所以只有 1 个兄弟时本函数仍会返回该单值，但调用侧 [speedFor] 会把它折半使用。
     */
    private fun coherentPluginCps(key: String): Float? {
        if (!key.startsWith("plugin|")) return null
        val prefix = key.substringBeforeLast('|') + "|"
        val medians = ArrayList<Float>()
        for ((k, v) in stats()) {
            if (!k.startsWith(prefix)) continue
            val m = v.charsPerSec
            if (m > 0f) medians.add(m)
        }
        if (medians.size < WARMUP_MIN_SIBLINGS) return null
        val range = medians.max() - medians.min()
        if (range > PLUGIN_COHERENT_RANGE) return null
        return medians.sum() / medians.size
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
     * @param voicedSeconds 本段语音时长（秒，已扣首尾静音；**含句中标点停顿**）
     * @param pauseMarks 本段标点数（逗号/句号等会引发停顿的记号数，用于扣停顿得纯语速）
     * @param reqId 重试去重键
     */
    fun recordMeasured(
        config: TtsConfiguration?,
        chars: Int,
        voicedSeconds: Float,
        pauseMarks: Int = 0,
        reqId: String = "",
    ) {
        if (config == null || !enabledProvider()) return
        if (voicedSeconds < MIN_MEASURE_SECONDS) return
        // 短段不学（12-06 二稿；12-07 定稿门槛 = [MIN_MEASURE_CHARS] 28 字 + 1.5 秒）：
        // 字数太少时 字数/时长 的比值噪声极大。真实样本实测 20~30 字档标准差 0.43、
        // 30~40 字档只有 0.05，所以门槛落在 28（曾定 40，合格率仅 25%，用户令「尽快到位」后回调）。
        // ⚠️ 原文写「门槛提到 40 字」，与常量 28 不符，12-07 复核发现后订正。
        // 这类段**不参与学习**（仍正常播放，只是不学）。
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
        // 标点停顿补偿（12-07 标点实验）：句中标点停顿被「首尾跨度」口径算进了语音时长，
        // 同一人标点每多一层 cps 掉 0.35（两组等字数实验都复现）。从分母扣掉
        // 「标点数 × 插件系数」得到纯语速，把文本属性从发音人属性里剥离。
        // 下限保护：补偿不能把时长扣成负数或过小（标点极多的段），至少留 0.5 秒。
        val pauseSec = (pauseMarks * pauseSecondsPerMark(key)).coerceAtMost(voicedSeconds - 0.5f)
        val pureVoiced = (voicedSeconds - pauseSec).coerceAtLeast(0.5f)
        val cps = chars / pureVoiced
        // 物理合理区间外的测量直接丢弃（多为音频异常/静音识别失败）
        if (cps < 1.0f || cps > 20f) {
            logger.debug { "speed measure out of range: cps=$cps chars=$chars dur=$voicedSeconds pause=$pauseSec" }
            return
        }
        // 诊断行：排障时能直接从日志核对「测到多少 / 施加多少倍率」。
        // v4 起记录扣停顿前后的两个值，方便与旧口径数据对照。
        logger.debug {
            "speed learn: speaker=${displayNameOf(config)} cps=%.2f chars=%d voiced=%.2fs pause=%.2fs pure=%.2fs"
                .format(cps, chars, voicedSeconds, pauseSec, pureVoiced)
        }
        recordLocked(key, cps, displayNameOf(config))
    }

    /**
     * 该发音人所属插件的标点停顿系数（秒/标点）。
     * 插件级属性；未标定的插件用 [DEFAULT_PAUSE_PER_MARK]。
     * 12-07 真机标定：悦读 0.24、千问 0.12，其余默认。
     */
    private fun pauseSecondsPerMark(speakerKey: String): Float {
        if (!speakerKey.startsWith("plugin|")) return DEFAULT_PAUSE_PER_MARK
        val pluginId = speakerKey.split('|').getOrNull(1) ?: return DEFAULT_PAUSE_PER_MARK
        return when {
            pluginId.startsWith("readin.") -> 0.24f
            pluginId.startsWith("qianwen.") -> 0.12f
            else -> DEFAULT_PAUSE_PER_MARK
        }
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
        val key = speakerKey(config)
        val cps = effectiveCpsFor(key, stats()[key]) ?: return null
        return deadBandGain(cps)
    }

    /** 某个发音人已学语速（字/秒，插件基准优先），供设置页/调试展示 */
    fun measuredCharsPerSec(config: TtsConfiguration?): Float? {
        if (config == null) return null
        val key = speakerKey(config)
        return effectiveCpsFor(key, stats()[key])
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
            // v4：样本是「纯语速」（已扣标点停顿），写入端只存纯语速单值数组。
            // 读取端保留对旧「语速」单值的容错（正常不会走到：版本不符时整个文件已作废）。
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
                    put("口径", "纯语速(已扣标点停顿)")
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
