package com.github.jing332.tts.speed

import com.github.jing332.tts.SpeakerKeys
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
 * 语速均衡管理器（12-06 新增；12-23 起「直接拉到目标 + 开环测量」；12-26 起用首尾跨度尺子、默认目标 4.8）
 *
 * ## 要解决什么（12-23：直接拉到目标，不再留死区）
 *
 * 用户诉求（12-23 定稿）：「目标就是拉平，不管语速还是音量，影响到拉平的除非必要都不要保留」。
 * 因此取消舒适带死区、强度折减与增益夹幅，每个发音人都直接拉到目标语速，另加一根总滑杆。
 *
 * 1. **拉平层**（本类）：实测语速直接拉到目标值（增益 = 目标 / 实测，不设上下限、不留死区；
 *    12-23 用户令「所有声音不管咋样都要拉平到一个合适的值」，12-26 默认目标跨度 4.8）。
 *    个人已有样本按个人中位数拉；个人无样本时冷启动借同插件 ≥2 个已学音色均值拉第一句。
 * 2. **总调节层**（设置页单根滑杆）：整体快/慢，对所有发音人同一个乘数。
 *
 * 两层相乘：`最终 = 拉平增益 × 用户总调节`。总调节是同一乘数，不破坏拉平后的相对关系。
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
 * 语速 = 有效字数 / 首尾跨度时长（字/秒，12-26 schema 10 起；schema 11 起跨度内再剔除
 * 句中连续 >1s 的异常长静音）。要点：
 * - **分母扣首尾静音垫、保留句中真实停顿**：由采样器用相对峰值门限
 *   （20ms 帧 RMS，P90 参考峰值 −30dB，3 帧平滑与 ≤120ms 补洞）取第一个到最后一个语音帧跨度。
 *   门限必须用相对峰值（不能用固定绝对门限，否则响度差异会被误算成语速差异）。
 * - **句中异常长静音不参与**：卡顿/插件塞的长空白会把读数压低、把拉平倍率顶高，
 *   schema 11 起整段剔出分母（见 `SpeedSamplingAudioProcessor.spanInfo`）。
 * - **字数按有效字符计**：去掉空白与标点，只数真正发音的字。
 * - **短段先攒再学**：有效字数 < [MIN_MEASURE_CHARS] 的段进短段累加器，攒够字数且跨度时长 ≥1.5s 才结算。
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
     * 单段直接结算的最少有效字数（<18 字进短段累加器）。
     *
     * 门槛历史：12-06 定 20，12-07 提 28，12-08 降到 18（配合同日引入的短段累加器）。
     * 换回首尾跨度尺子后，短句因含停顿跨度偏大，但短句单句时长测量噪声与句尾轻音敏感问题仍在，
     * 因此保留「短句攒够 ≥18 字再入库」，不用单句短测量直接刷新个人中位数。
     */
    private const val MIN_MEASURE_CHARS = 18

    /**
     * 一次测量最少要有的跨度时长（秒）。太短的段测量噪声大，不作单独样本。
     * 长段（≥[MIN_MEASURE_CHARS] 字）：单段跨度须达到本门槛才学；
     * 短段（<[MIN_MEASURE_CHARS] 字）：一律先进累加器，攒够 ≥18 字且累计跨度 ≥1.5s 才结算。
     */
    private const val MIN_MEASURE_SECONDS = 1.5f

    /**
     * 目标语速：字/秒（跨度口径：字数 ÷ 首尾跨度时长，含句中停顿、扣首尾静音垫）。
     *
     * ## 当前尺子（12-26 用户拍板换回跨度口径）
     *
     * 分母 = `SpeedSamplingAudioProcessor.voicedSeconds`：第一个超门限语音帧到最后一个
     * 超门限语音帧的跨度（20ms 帧 RMS + 60ms 平滑 + 相对峰值 -30dB 门限 + ≤120ms 短气口补洞），
     * 已扣首尾静音垫、保留句中真实停顿。
     * 为什么换回它：活跃帧口径把停顿全剔出分母，两个「发声速度相同但停顿习惯不同」的音色
     * 指标一样齐、听着节奏却差 20%~40%（12-26 真机 764 段实测停顿占跨度中位 15.5%）。
     * 实测验证（764 段）：门限 -20/-25/-30dB 跨度差异中位 0.3%，音量衰减 6~18dB 跨度漂移中位 0.63%。
     *
     * ## 4.8 的来源（跨度口径，不再是活跃帧的 5.3）
     *
     * 客观参照：小说叙事舒适甜区约 270~280 字/分钟 = 4.5~4.7 字/秒（新闻联播 280~300 字/分
     * 属高密度播报，长期听小说偏紧）；各 TTS 插件原生默认跨度中位：剪映约 4.58、本悦读 4.76、
     * 火山 4.77、豆包约 5.30（偏快异类）。
     * 刻度对照（实测真机拉平后 wav）：旧活跃目标 5.3（叠全局 1.1 后成品活跃 5.78）对应
     * 跨度中位 4.83。12-26 用户听感拍板：4.7 偏慢，默认改定 4.8（≈288 字/分），与旧成品 4.83
     * 基本一致（只慢 0.6%），且不再需要后调全局。
     * 全局总调节保持默认 1.0，成品即 4.8 跨度字/秒；若叠全局 1.1 会到 5.28（不推荐）。
     *
     * ⚠️ 本常量只是 [targetProvider] 未注入时的兜底默认，运行时真实目标是
     * `SystemTtsConfig.speedTargetCharsPerSec`，两处必须同为 **4.8f**（同源，改一处必须同步改另一处）。
     * 已存设备 prefs 里的旧 5.3（或旧跨度 4.5/4.7）由 `SpeedTargetSpanMigration` 一次性迁移为 4.8。
     *
     * 历史沿革（只记结论，细节见《语速与响度拉平机制复盘-20261226》）：
     * 12-06 跨度口径定 5.0 → 12-08 改活跃帧口径（分母不含停顿） → 12-22 活跃口径维持 5.0
     * → 12-23 活跃口径改 5.3 → 12-26 换回跨度口径定 4.5 → 同日改定 4.7 → 同日按听感改定 4.8（拉平即成品）。
     */
    private const val TARGET_CHARS_PER_SEC = 4.8f

    /** 目标语速可调区间：低于 3 太拖沓，高于 8 人耳已跟不上且 Sonic 失真明显 */
    private const val MIN_TARGET = 3.0f
    private const val MAX_TARGET = 8.0f

    // 12-23 用户令「目标就是拉平，不管语速还是音量，影响到拉平的除非必要都不要保留」：
    // 取消舒适带死区（原 0.970~1.030）、拉平强度系数（原 1.0）、增益上下限（原 0.75~1.45）、
    // 插件先验半强度（原 0.5）与离群样本剔除（原 1.5 倍）。
    // 现在一律按「目标 / 实测」直接算增益，不做任何折减或夹幅；
    // 只保留测量有效性（字数/时长门槛、1~20 字/秒合理区间）与 NaN/Inf 防护。

    /**
     * 前多少段全学（每段都测），快速把发音人语速测准。
     * 12-22 由 5 提到 10，12-23 回到 5：第一个样本就按 1.0 拉满后冷战期没必要拖到 10 段。
     */
    private const val FULL_LEARN_SAMPLES = 5

    /** 全学结束后，每多少段抽 1 段继续学 */
    private const val SPARSE_LEARN_INTERVAL = 8

    /** 近期请求去重窗口大小（并发预取下要能记住多笔，单槽不够） */
    private const val RECENT_REQ_CAPACITY = 16

    /** 每个发音人保留的语速样本条数上限（取中位数用；12-07 由 15 收到 12，追漂移更快） */
    private const val MAX_SAMPLE_BUFFER = 12

    /** 统计记录数软上限：超出按「学习次数少 + 久未更新」淘汰 */
    private const val MAX_STATS = 2000

    /**
     * 学习数据 schema 版本。
     *
     * - **4** = 样本改存纯语速（12-07 标点实验）
     * - **5** = 新增 `原始样本` 三元组 [字数, 语音时长, 标点数]，供停顿系数自学习
     * - **6** = 默认停顿系数 0.18 → 0.24（12-07 深夜，380 个 wav 实测每标点 273ms）。
     *   **必须升版本**：`样本` 里存的是按「旧系数」扣完停顿算出的纯语速，
     *   系数一改，旧样本的口径就与新算法不一致（旧值系统性偏高），
     *   混着用会让拉平增益整体偏掉。旧数据一律作废重学。
     * - **7** = 默认停顿系数 0.24 → 0.273（12-08，D 组实测值不再打折）。
     *   ⚠️ **12-09 复核指出：这条理由已失效**。7 当时的论证是「旧样本按 0.24 扣过停顿，
     *   改系数会让纯语速偏低 1~2%」——但同一天晚些时候代码就改成用**活跃帧总时长**
     *   当分母（`cps = 字数 ÷ 活跃帧秒`，见 [recordSample]），**根本不扣停顿**，
     *   于是 0.24→0.273 对入库语速零影响。7 事实上只剩「顺带清掉历史数据」的作用，
     *   别再拿它当「系数与样本口径耦合」的证据。
     * - **8** = 语速判据改为**跨度语速**（12-08 d3b3b0a2）：同插件基准与拉平增益的
     *   分母换了，旧样本的语义与新判据不同，必须重学。
     * - **9** = 分母改成**活跃帧总时长**（12-08 be8f80c7，门槛 28→18）。
     * - **10** = 分母换回**首尾跨度时长**（12-26，含句中真实停顿、扣首尾静音垫，目标 4.7）。
     *   旧记录是活跃口径（比跨度口径高 15~20%），混用会整体压慢，必须作废重学语速。
     * - **11** = 跨度分母里**剔除句中连续 >1s 的异常长静音**（12-26 二次修订）。
     *   卡顿/插件长空白会被算进跨度、把 cps 压低、把拉平倍率顶高（真机柔小雅被推到 1.39），
     *   分母定义一变就必须作废重学，否则新旧样本混在同一列表里。
     *
     * ⚠️ 规律：**凡是改了「分子或分母的定义」，就必须升版本**；只改常量系数而未改口径则不必。
     */
    private const val SCHEMA_VERSION = 11

    /**
     * 冷启动借用同插件先验所需的最少已学音色数。
     *
     * 12-26 定稿（用户原话）：「第一句我希望先按插件均值拉，比如豆包语速很快，那我不能
     * 每次用它的声音第一句都快吧……可以第一句先按均值拉，后来都按这个声音实际去进化。」
     * - 只借给**自己一条样本都没有**的新音色：第一句用同插件已学音色语速均值先拉，
     *   避免豆包这类整体偏快的插件新角色第一句裸奔过快；
     * - 插件内音色本来就有快有慢，因此**不设插件内极差门槛**（原 0.6 极差门槛导致豆包极差 5.09
     *   永远借不到均值），均值只作起点，不在乎个体偏离均值多少；
     * - 取 ≥2 个已学音色求均值：只有 1 个兄弟时它未必代表插件整体（12-07 曾把门槛降到 1，
     *   配合极差 0 恒成立反而造成「单音色代表全插件、1 个样本极差恒 0」的问题）。
     * - 一旦该发音人有了**哪怕 1 条自己的样本**，立即 100% 用自己的样本中位数，
     *   插件均值不再插手、绝不覆盖个人读数（「后来都按这个声音实际去进化」）。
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
     * 短段累加器：发音人 key → 未凑够 [MIN_MEASURE_CHARS] 的累积量。
     *
     * 见 [recordMeasured] 的「短段累积」段。对话角色（主角中位 6 字）靠它才能学到语速：
     * 82 段里只有 8% 够 28 字，累加后几乎每 5 段就能产出一个样本。
     * 只在内存、不落盘（重启重攒，只少一个样本，不影响正确性）。
     */
    private val accumulators = mutableMapOf<String, ShortSegmentAccumulator>()

    /** 已记录过的请求键（防重试重复计量），与 [recentReqs] 分开维护语义 */
    private val recordedReqs = LinkedHashSet<String>()

    /** 近期已判过的请求 LRU（容量 [RECENT_REQ_CAPACITY]）：多笔并发下重试不重复推进稀疏计数器 */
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
         * 最近的原始语速样本（字/秒，最多 [MAX_SAMPLE_BUFFER] 条，取中位数作个人基准）。
         *
         * 口径随 SCHEMA_VERSION 走：schema 9 存的是字数÷活跃帧秒，schema 10 起存字数÷首尾跨度秒
         * （含句中停顿），schema 11 起该跨度已剔除句中 >1s 的长静音。升 schema 会整表作废重学，不同尺度的读数不会混进同一列表。
         */
        val samples: List<Float>,
        /** 最后更新时间戳 */
        val updatedAt: Long,
        /** 展示名 */
        val displayName: String,
        /**
         * 原始测量四元组（12-07 新增；schema 10 起为跨度口径留档，schema 11 起带剔除量）。
         *
         * 每个元素 = (有效字数, 跨度秒, 标点数, 剔除的长静音秒数)。与 [samples] 并列保存、等长同步滚动
         * （都受 [MAX_SAMPLE_BUFFER] 限制）。
         * - [samples] 是入库用的跨度语速（字数 ÷ 首尾跨度秒），用于拉平；
         * - 本字段仅作原始测量留档与排查看明细，**不参与任何计算**（旧「停顿系数自学习」已删除）。
         */
        val rawSamples: List<RawSample> = emptyList(),
        /**
         * 该音色所属插件 ID（12-22 起主键只留音色标识，插件 ID 降级成字段，
         * 只服务排障与按插件分组展示）。
         */
        val pluginId: String = "",
    ) {
        /** 当前采用的语速 = 样本中位数（天然抗个别离群/虚高读数） */
        val charsPerSec: Float = medianOf(samples)
    }

    /**
     * 一条原始测量留档：字数、时长秒数、标点数、剔除的句中长静音秒数。
     * schema 10 起时长为首尾跨度秒（含句中停顿）；schema 11 起该秒数已剔除 >1s 的长静音。
     * 随记录持久化保存在 JSON 的 `原始样本` 字段，仅作留档排查用，不参与语速计算。
     */
    data class RawSample(
        val chars: Int,
        val voicedSeconds: Float,
        val pauseMarks: Int,
        /** 被剔除的句中长静音秒数（schema 11 起；旧文件读成 0） */
        val longGapSeconds: Float = 0f,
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
     * 拉平增益：给一个「实测字/秒」，直接算出把语速拉到目标值所需的倍率（12-23 用户令）。
     *
     * 公式：`目标 / 实测`，不设舒适带、不做强度折减、不夹上下限。
     * 只挡非法输入（非正数、NaN/Inf），避免算出非法倍率把音频处理链搞崩。
     */
    private fun flattenGain(rateCps: Float): Float {
        if (!rateCps.isFinite() || rateCps <= 0f) return 1f
        val center = targetCharsPerSec()
        if (center <= 0f) return 1f
        return center / rateCps
    }

    /**
     * 计算当前配置应施加的最终变速倍率（12-23：直接拉到目标 + 用户总调节）。
     *
     * 公式：`拉平增益 × 用户总调节`
     * - 拉平增益见 [flattenGain]：实测语速直接拉到目标值。
     * - 用户总调节直接相乘，**不夹**（用户显式要的，夹了不跟手）。
     *
     * 取值规则（12-26 用户定稿：第一句按插件均值拉，有了个人数据后按个人实际进化）：
     * 1. **个人已学（哪怕只学到 1 个样本）**：永远用该发音人自己的样本中位数，直接拉到目标；
     * 2. **个人未学（冷启动第一句）**：用同插件已学 ≥[WARMUP_MIN_SIBLINGS] 个音色语速的**算术均值**
     *    作先验拉平（不设插件内极差门槛，豆包这类整体快但个体差异大的插件同样适用）；
     * 3. **连插件先验也没有**（该插件一个音色都没学过，或不足 [WARMUP_MIN_SIBLINGS] 个）：不瞎猜，
     *    返回用户总调节（倍率 user），本段合成完即开始记录自己的样本。
     */
    fun speedFor(config: TtsConfiguration?, userOverride: Float? = null): SpeedInfo {
        // 用户总调节（全局层）优先取 override —— 试听链要能听见「滑杆草稿」而不必先点应用
        //（用户 12-10：拖完滑杆点 ▶/🎧 就该听到草稿值）。override=null 时读已应用的配置。
        val user = (userOverride ?: userSpeedProvider()).takeIf { it > 0f } ?: 1f
        if (config == null) {
            return SpeedInfo(speakerKey(config), 1f, false)
        }
        if (!enabledProvider()) {
            // 12-10 订正：均衡关闭只该停掉「按发音人拉平」，**不该连带把用户的整体语速关掉**。
            // 旧写法这里返回 1f ⇒ 关掉语速均衡时全局语速滑杆完全无效（拖了没反应）。
            return SpeedInfo(speakerKey(config), user, false)
        }
        val key = speakerKey(config)
        val pluginId = SpeakerKeys.pluginIdOf(config)
        val stat = stats()[key]
        val personalCps = stat?.charsPerSec?.takeIf { it > 0f }
        val effectiveCps = personalCps ?: pluginMeanCps(pluginId)
        if (effectiveCps == null || effectiveCps <= 0f) {
            // 该发音人没学过、同插件也没有可用的兄弟读数：不猜，按原始语速播。
            return SpeedInfo(key, user, false)
        }
        // 不折减、直接按 [flattenGain] 拉满：第一句借插件均值拉满，有了自己的读数后按个人中位拉满。
        val flatten = flattenGain(effectiveCps)
        return SpeedInfo(key, flatten * user, stat != null)
    }

    /**
     * 同插件已学音色语速的**算术均值**（字/秒），仅作冷启动先验。
     * 已学音色数 < [WARMUP_MIN_SIBLINGS] 时返回 null；不看音色间极差（个体差异交给个人实测纠正）。
     */
    private fun pluginMeanCps(pluginId: String): Float? {
        if (pluginId.isBlank()) return null
        val medians = ArrayList<Float>()
        for (v in stats().values) {
            if (v.pluginId != pluginId) continue
            val m = v.charsPerSec
            if (m > 0f) medians.add(m)
        }
        if (medians.size < WARMUP_MIN_SIBLINGS) return null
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
     * @param spanSeconds 本段首尾跨度时长（秒，已扣首尾静音垫、**含句中真实停顿**、
     *        **剔除句中 >1s 的异常长静音**，来自采样器 `SpeedSamplingAudioProcessor.spanInfo`）
     * @param pauseMarks 本段标点数（只随原始样本留档与打诊断日志，不参与入库语速）
     * @param longGapSeconds 本段被剔除的句中长静音秒数（只留档与打诊断日志，不参与语速计算）
     * @param reqId 重试去重键
     */
    fun recordMeasured(
        config: TtsConfiguration?,
        chars: Int,
        spanSeconds: Float,
        pauseMarks: Int = 0,
        longGapSeconds: Float = 0f,
        reqId: String = "",
    ) {
        if (config == null || !enabledProvider()) return
        val key = speakerKey(config)
        // 同一笔请求（含重试）只记一次，否则重试会把同一段音频重复计入加权平均。
        // ⚠️ 去重必须放在**所有 return 之前**：累加路径也要去重，否则重试会把同一段
        // 重复累加进累加器，凭空把短段的字数和时长都放大。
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
        if (chars <= 0 || spanSeconds <= 0f) return

        // ===== 短段累积（12-07 深夜，用户指出「主角对话学不够」）=====
        //
        // ## 问题（真机实测，三章 668 段）
        // 门槛 [MIN_MEASURE_CHARS] 28 字对**旁白**合适（佩兰 30 字、旁白女声 35 字），
        // 但对**对话角色**是死路——中文对话天然是一问一答的短句：
        //
        // | 角色 | 段数 | 字数中位 | ≥28 字达标率 |
        // |------|------|---------|-------------|
        // | 旁白 | 493 | 21 | 37% |
        // | **主角 女青年29** | **82** | **6** | **8%** |
        // | 男青年17 | 42 | 8 | 4% |
        // | 男青年18 | 37 | 6 | 2% |
        //
        // 主角念了 82 段，却只学到 5 段（还是碰运气刚好够 28 字的那些）。
        // 5 个样本不足以支撑稳定中位数 ⇒ 主角的拉平增益本身就不可靠。
        // 实测降到 18 字也只从 8% 提到 10%，因为对话中位 6 字离 18 还差三倍。
        //
        // ## 解法：同一音色的多个短段累加成一个样本
        // 短段不丢弃，累加 (字数, 语音时长, 标点数)，凑够 [MIN_MEASURE_CHARS] 再算一次 cps。
        // 5 段 × 6 字 = 30 字，等价于一个「30 字的样本」，噪声水平与单段长句相当
        // （时长测量误差 δ 是绝对量，累加时长同样累加，比值误差不随段数变差）。
        // 这样：①对话角色能真正学到；②不降低单段门槛，旁白长句的学习行为完全不变。
        //
        // 12-26 修顺序倒置：原先在进累加器**之前**就判 `时长 < 1.5s return`，
        // 把短对话里不足 1.5s 的单句（实测真机占 <18 字短句的 28.7%）直接扔掉，永远进不了累加池。
        // 现在短句一律先累加，凑够 [MIN_MEASURE_CHARS] 且累计跨度达到 [MIN_MEASURE_SECONDS]
        // 才结算一个样本（1.5s 是「一次测量的最短样本时长」，不是「单句入场券」）。
        if (chars < MIN_MEASURE_CHARS) {
            val acc = synchronized(lock) {
                val a = accumulators.getOrPut(key) { ShortSegmentAccumulator() }
                a.chars += chars
                a.spanSeconds += spanSeconds
                a.pauseMarks += pauseMarks
                a.longGapSeconds += longGapSeconds
                a.segments += 1
                if (a.chars >= MIN_MEASURE_CHARS && a.spanSeconds >= MIN_MEASURE_SECONDS) {
                    accumulators.remove(key)
                    FlushedSample(a.chars, a.spanSeconds, a.pauseMarks, a.longGapSeconds)
                } else null
            }
            if (acc == null) {
                // 还没攒够：本段不产生样本，等下一段继续累加。
                logger.debug {
                    "speed acc: speaker=${displayNameOf(config)} chars=$chars span=%.2fs (pending)"
                        .format(spanSeconds)
                }
                return
            }
            // 攒够了：用累加后的总量算一个样本（口径与单段完全一致）
            // ⚠️ 不要把整行交给 format()：发音人名里可能出现 `%`，format 会抛 IllegalFormatException。
            logger.debug {
                val gap = if (acc.longGapSeconds > 0f) {
                    " gap=" + "%.2fs".format(Locale.US, acc.longGapSeconds)
                } else ""
                "speed acc flush: speaker=${displayNameOf(config)} chars=${acc.chars} " +
                    "span=" + "%.2fs".format(Locale.US, acc.spanSeconds) +
                    " marks=${acc.pauseMarks}" + gap
            }
            return recordSample(key, config, acc.chars, acc.spanSeconds, acc.pauseMarks, acc.longGapSeconds)
        }
        // 长段（≥门槛）：单段直接算一个样本。
        if (spanSeconds < MIN_MEASURE_SECONDS) return
        return recordSample(key, config, chars, spanSeconds, pauseMarks, longGapSeconds)
    }

    /**
     * 用 (字数, 跨度时长, 标点数) 三元组算「跨度语速」并入库。
     *
     * 单段长句和「多个短段累加后的总量」都走这里，保证两条路径**口径完全一致**
     * （累加出的样本与单段长句的样本必须可直接比较）。
     */
    private fun recordSample(
        key: String,
        config: TtsConfiguration,
        chars: Int,
        spanSeconds: Float,
        pauseMarks: Int,
        longGapSeconds: Float,
    ) {
        // 12-26 跨度口径（schema 10；schema 11 再剔除句中 >1s 长静音）：分母 = 首尾跨度时长
        // （扣首尾静音垫、含句中真实停顿），不再用标点数×系数估算扣停顿，也不再用活跃帧时长。
        val cps = chars / spanSeconds.coerceAtLeast(0.5f)
        // 物理合理区间外的测量直接丢弃（多为音频异常/静音识别失败）
        if (cps < 1.0f || cps > 20f) {
            logger.debug { "speed measure out of range: cps=$cps chars=$chars span=$spanSeconds" }
            return
        }
        // 诊断行：cps= 入库的跨度语速；span= 首尾跨度分母（秒）。
        // 换尺子后字段名标成 span=，与 12-22~12-26 活跃口径的 active= 日志区分开，避免排障看错尺子。
        // 12-26 schema 11：本段若有被剔掉的句中长静音，行尾追加 gap=（秒），便于核对剔除是否生效。
        // ⚠️ 不要把整行交给 format()：发音人名里可能出现 `%`，format 会抛 IllegalFormatException。
        logger.debug {
            val gap = if (longGapSeconds > 0f) " gap=" + "%.2fs".format(Locale.US, longGapSeconds) else ""
            "speed learn: speaker=${displayNameOf(config)} cps=" + "%.2f".format(Locale.US, cps) +
                " chars=$chars span=" + "%.2fs".format(Locale.US, spanSeconds) + gap
        }
        // 同时存原始四元组留档（字数、跨度秒、标点数、剔除的长静音秒数），供排查看明细。
        recordLocked(
            key = key,
            charsPerSec = cps,
            displayName = displayNameOf(config),
            raw = RawSample(
                chars = chars,
                voicedSeconds = spanSeconds,
                pauseMarks = pauseMarks,
                longGapSeconds = longGapSeconds,
            ),
            pluginId = SpeakerKeys.pluginIdOf(config),
        )
    }

    /**
     * 短段累加器（12-07 深夜新增，见 [recordMeasured] 里的「短段累积」段）。
     *
     * 累积 (字数, 语音时长, 标点数) 三项；字数够门槛就 flush 成一个样本并清空。
     * ⚠️ 必须三项一起累加：只累字数会让分母（时长）缺项，算出的 cps 虚高。
     * 只存内存不落盘：进程重启后重新攒，代价只是少学一个样本，不影响正确性。
     */
    private class ShortSegmentAccumulator {
        var chars: Int = 0
        var spanSeconds: Float = 0f
        var pauseMarks: Int = 0
        /** 累加期内被剔除的句中长静音秒数（只留档，不参与语速计算） */
        var longGapSeconds: Float = 0f
        var segments: Int = 0
    }

    /** 短段累加器结算出来的一个样本（口径与单段长句完全一致）。 */
    private data class FlushedSample(
        val chars: Int,
        val spanSeconds: Float,
        val pauseMarks: Int,
        val longGapSeconds: Float,
    )

    fun reset() {
        synchronized(lock) {
            cachedStats = linkedMapOf()
            sparseCounters.clear()
            recentReqs.clear()
            recordedReqs.clear()
            // 累加器里的未完成累积也要清：用户点「清空学习数据」的语义是从头学，
            // 留着半截累积会让第一批样本混入清空前的时长。
            accumulators.clear()
            fileLoaded = true
            deleteFileLocked()
        }
    }

    private fun recordLocked(
        key: String,
        charsPerSec: Float,
        displayName: String,
        raw: RawSample? = null,
        pluginId: String = "",
    ) {
        synchronized(lock) {
            val map = stats().toMutableMap()
            val old = map[key]
            // 12-23：不再按「与已学中位数相差 1.5 倍就丢弃」剔除样本（用户令：影响到拉平的
            // 除非必要都不要保留）。真实语速变化（换情绪、换插件版本）不再被误杀；
            // 个别异常读数交给中位数本身抗离群。
            // 12-09：同一 key 被不同发音人名写入 ⇒ 该插件上报的音色标识不唯一，
            // 多个音色的语速会被并成同一条均值（实测火山翻译 4 个音色全报 custom）。
            // 键侧兜底见 [SpeakerKeys]；此处告警用于发现别的插件再坍缩。
            //
            // ===== 12-12 修误报（与 SpeakerLoudnessManager 同步）=====
            // 真实音色 ID 被两份配置共用（显示名「女声/VV」与「Vivi 2.0」）时，
            // displayName 会在两个名字间来回翻转 ⇒ 每段刷一条 WARN，但那不是坍缩。
            // 判据必须同时满足「voice 段是不带 # 的退化占位串」才告警。
            val prevName = old?.displayName.orEmpty()
            // 12-22：key 已只剩音色标识本身，直接判即可（旧格式由 SpeakerKeys 统一剥前缀）。
            if (SpeakerKeys.isDegenerateVoicePart(key) &&
                prevName.isNotBlank() && displayName.isNotBlank() && prevName != displayName
            ) {
                logger.warn {
                    "速度key坍缩嫌疑：key=$key 已有发音人=$prevName，本次写入=$displayName"
                }
            }

            // 追加样本、只保留最近 [MAX_SAMPLE_BUFFER] 条；当前语速 = 中位数（见 SpeedStat.charsPerSec）
            val newSamples = ArrayList<Float>(old?.samples ?: emptyList())
            newSamples.add(charsPerSec)
            while (newSamples.size > MAX_SAMPLE_BUFFER) newSamples.removeAt(0)
            // 原始三元组与 samples 同步滚动（等长），仅作留档。
            val newRaw = ArrayList<RawSample>(old?.rawSamples ?: emptyList())
            if (raw != null) newRaw.add(raw)
            while (newRaw.size > MAX_SAMPLE_BUFFER) newRaw.removeAt(0)
            map[key] = SpeedStat(
                count = ((old?.count ?: 0) + 1).coerceAtMost(9999),
                samples = newSamples,
                updatedAt = System.currentTimeMillis(),
                displayName = displayName.takeIf { it.isNotBlank() } ?: old?.displayName ?: "",
                rawSamples = newRaw,
                pluginId = pluginId.takeIf { it.isNotBlank() } ?: old?.pluginId ?: "",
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

    /**
     * 与响度管理器共用 [SpeakerKeys]，见该类注释（退化音色 ID 的兜底同理）。
     */
    fun speakerKey(config: TtsConfiguration?): String = SpeakerKeys.of(config)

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
            val parsed = parse(root)
            cachedStats = parsed.stats
            // 与响度侧同一根因：键迁移只改内存、不写回，磁盘上还是老键 `plugin|<插件ID>|<音色>`，
            // 于是每次启动都整表迁移一遍、再打一条同样的 "speed stats: key migrated" 日志。
            // 迁移发生时就落盘，老键随之消失，这条日志只在真正迁移的那一次出现。
            // synchronized 可重入：从 stats()/init() 进来时不会死锁。
            if (parsed.migrated > 0 || parsed.merged > 0 || parsed.dropped > 0) {
                // 写回失败不能连累内存表：外层 runCatching 一旦捕获，会把刚解析出来的
                // 学习数据整表作废（onFailure 里 cachedStats = 空），等于为了迁键丢数据。
                runCatching { synchronized(lock) { persistLocked() } }
                    .onFailure { logger.warn(it) { "speed stats writeback after key migration failed" } }
            }
        }.onFailure {
            logger.warn(it) { "speed load from file failed" }
            cachedStats = linkedMapOf()
        }
    }

    /** parse 的产物：内存表 + 本次真正发生的迁移计数（> 0 就要把结果写回文件）。 */
    private class ParsedSpeedStats(
        val stats: MutableMap<String, SpeedStat>,
        val migrated: Int,
        val merged: Int,
        val dropped: Int,
    )

    private fun parse(root: JSONObject): ParsedSpeedStats {
        val result = linkedMapOf<String, SpeedStat>()
        var staleDropped = 0
        var migrated = 0
        var merged = 0
        root.keys().forEach { key ->
            if (key == FILE_SCHEMA_KEY) return@forEach
            val obj = root.optJSONObject(key) ?: return@forEach
            val rawKey = obj.optString("_内部key", "").takeIf { it.isNotBlank() } ?: return@forEach
            // 12-09：同响度侧，丢掉音色标识退化的历史记录（键兜底上线后这类 key 再也拼不出来）。
            if (SpeakerKeys.isStaleKey(rawKey)) {
                staleDropped++
                return@forEach
            }
            // 12-22 迁移：旧格式 `plugin|<插件ID>|<音色标识>` → 主键只留音色标识，
            // 插件 ID 降级成 [SpeedStat.pluginId] 字段（供冷启动同插件均值先验分组，见 [pluginMeanCps]）。
            // 不升 SCHEMA_VERSION：升版会整表作废重学。
            val speakerKeyOfRecord = SpeakerKeys.voiceOfAny(rawKey)
            val pluginIdOfRecord = obj.optString("_插件", "")
                .ifBlank { SpeakerKeys.pluginIdOfAny(rawKey) }
            // 样本 = 跨度语速（字数 ÷ 首尾跨度时长，含句中停顿、剔除 >1s 长静音；schema 11 起）。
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
            // v5：原始三元组 [字数, 时长秒, 标点数]；schema 11 起第 4 项 = 剔除的长静音秒数。
            // 仅作留档，不参与语速计算。
            // 旧文件（v4 及更早）没有这个字段 ⇒ 解析为空列表，不影响拉平本身。
            val raw = ArrayList<RawSample>()
            obj.optJSONArray("原始样本")?.let { ra ->
                for (i in 0 until ra.length()) {
                    val trio = ra.optJSONArray(i) ?: continue
                    val ch = trio.optInt(0, 0)
                    val vo = trio.optDouble(1, 0.0).toFloat()
                    val mk = trio.optInt(2, 0)
                    val gap = trio.optDouble(3, 0.0).toFloat()
                    if (ch > 0 && vo > 0f) raw.add(RawSample(ch, vo, mk, gap))
                }
            }
            val fresh = SpeedStat(
                count = obj.optInt("学习次数", 0),
                samples = samples,
                updatedAt = obj.optLong("_更新时间戳", 0L),
                displayName = obj.optString("发音人", ""),
                rawSamples = raw,
                pluginId = pluginIdOfRecord,
            )
            val old = result[speakerKeyOfRecord]
            if (old == null) {
                result[speakerKeyOfRecord] = fresh
                if (SpeakerKeys.isLegacyKey(rawKey)) migrated++
            } else {
                result[speakerKeyOfRecord] = mergeSameVoice(old, fresh)
                merged++
            }
        }
        if (staleDropped > 0) {
            logger.info { "speed stats: dropped $staleDropped stale record(s) with degenerate voice id" }
        }
        if (migrated > 0 || merged > 0) {
            logger.info {
                "speed stats: key migrated to voice-only, $migrated record(s) converted, " +
                        "$merged merged (plugin id no longer part of the key)"
            }
        }
        return ParsedSpeedStats(result, migrated, merged, staleDropped)
    }

    /**
     * 同一音色的两条记录合并（12-22 键迁移专用：老格式下不同插件 ID 会把同一音色劈成两条）。
     *
     * 样本按时间顺序拼接、只保留最近 [MAX_SAMPLE_BUFFER] 条；原始三元组与样本等长同步截断
     * （[SpeedStat.rawSamples] 的注释写明两者必须等长）。
     */
    private fun mergeSameVoice(a: SpeedStat, b: SpeedStat): SpeedStat {
        val newer = if (b.updatedAt >= a.updatedAt) b else a
        val merged = ArrayList<Float>(a.samples.size + b.samples.size)
        merged.addAll(a.samples)
        merged.addAll(b.samples)
        while (merged.size > MAX_SAMPLE_BUFFER) merged.removeAt(0)
        val mergedRaw = ArrayList<RawSample>(a.rawSamples.size + b.rawSamples.size)
        mergedRaw.addAll(a.rawSamples)
        mergedRaw.addAll(b.rawSamples)
        while (mergedRaw.size > merged.size) mergedRaw.removeAt(0)
        return SpeedStat(
            count = (a.count + b.count).coerceAtMost(9999),
            samples = merged,
            updatedAt = maxOf(a.updatedAt, b.updatedAt),
            displayName = newer.displayName,
            rawSamples = mergedRaw,
            pluginId = newer.pluginId,
        )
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
                    put("发音人", stat.displayName.ifBlank { SpeakerKeys.voiceOfAny(key) })
                    put("学习次数", stat.count)
                    put("语速", "%.2f 字/秒".format(Locale.US, stat.charsPerSec))
                    put("样本", org.json.JSONArray().apply { stat.samples.forEach { put(it.toDouble()) } })
                    // 12-26 起（schema 10）入库 = 字数 ÷ 首尾跨度时长（含句中真实停顿）；
                    // schema 11 再剔除句中连续 >1s 的异常长静音。
                    put("口径", "跨度语速(含句中停顿、剔除>1s长静音：字数÷跨度时长)")
                    // 原始四元组留档：[字数, 跨度秒, 标点数, 剔除的长静音秒数]（仅排查参考，不参与入库语速）。
                    // 用扁平数组而非对象数组，文件更紧凑、用户直接看也易读。
                    //
                    // ⚠️ 必须显式指定 Locale.US（12-07 复核指出）：
                    // 旧写法 `"%.3f".format(x)` 用的是系统默认 Locale，而它随后被
                    // `.toDouble()` 解析回数值——在 de/fr 等「小数点是逗号」的地区，
                    // format 先写出 "1,234"，toDouble() 再抛 NumberFormatException，
                    // 整个 persistLocked() 落盘失败（被 runCatching 静默吞掉）。
                    // 表现＝该地区设备语速数据永不落盘、每次重启归零。
                    // 解析侧同样改用 Locale.US，读写口径必须一致。
                    put("原始样本", org.json.JSONArray().apply {
                        stat.rawSamples.forEach { r ->
                            put(org.json.JSONArray().apply {
                                put(r.chars)
                                put(String.format(Locale.US, "%.3f", r.voicedSeconds).toDouble())
                                put(r.pauseMarks)
                                put(String.format(Locale.US, "%.3f", r.longGapSeconds).toDouble())
                            })
                        }
                    })
                    put("最后更新", timeFormat.format(Date(stat.updatedAt)))
                    // 内部 key＝音色标识（12-22 起不含插件 ID），用于重启后重建 speakerKey 映射
                    put("_内部key", key)
                    // 插件 ID 只作参考/冷启动分组（同插件均值先验见 pluginMeanCps），空值不写
                    if (stat.pluginId.isNotBlank()) put("_插件", stat.pluginId)
                    put("_更新时间戳", stat.updatedAt)
                })
            }
            writeAtomic(file, root.toString(2))
        }.onFailure { logger.warn(it) { "speed persist to file failed" } }
    }

    /**
     * 原子写盘：先写同目录 `.tmp` 临时文件再改名覆盖目标文件。
     * 防止直接覆盖写到一半进程被杀留下半截 JSON，下次启动解析失败把整份学习记录清空重学。
     */
    private fun writeAtomic(target: File, text: String) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(target)) {
            target.delete()
            if (!tmp.renameTo(target)) tmp.delete()
        }
    }

    private fun deleteFileLocked() {
        runCatching {
            val file = File(FILE_BASE_DIR, FILE_DIR_NAME + "/" + FILE_NAME)
            if (file.exists()) file.delete()
        }.onFailure { logger.warn(it) { "speed delete file failed" } }
    }

    /** 顶层展示 key：优先 displayName，重名时带 voice 后缀区分 */
    private fun buildDisplayKey(displayName: String, speakerKey: String): String {
        val voice = SpeakerKeys.voiceOfAny(speakerKey)
        return if (displayName.isBlank()) voice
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
