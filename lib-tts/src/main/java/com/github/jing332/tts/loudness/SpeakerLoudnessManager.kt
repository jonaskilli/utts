package com.github.jing332.tts.loudness

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import com.github.jing332.database.entities.systts.source.LocalTtsSource
import com.github.jing332.database.entities.systts.source.PluginTtsSource
import com.github.jing332.tts.SpeakerKeys
import com.github.jing332.tts.synthesizer.TtsConfiguration
import io.github.oshai.kotlinlogging.KotlinLogging
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * 发言人响度均衡管理器（12-06 重建：固定目标 + 开环测量）
 *
 * 目标：让**所有发音人出口响度一致**（有声书场景：旁白与各角色交替出现，
 * 任何相邻段响度必须一样，否则一高一低极难听）。插件自带的句内情绪起伏不管。
 *
 * ## 与旧实现的三处根本差别
 *
 * 1. **目标改为固定绝对值** [TARGET_DBFS]，不再取「已学发音人的中位数」。
 *    旧口径下池子构成一变（新增/淘汰发音人）目标就漂移，所有发音人的增益跟着变。
 *
 * 2. **测量点移到「用户手调之后、响度增益之前」**（见 DefaultResultProcessor 的
 *    loudnessPcmCollector），这是最关键的一条。旧实现测的是「增益之后」的成品，
 *    导致 ①自己量自己形成负反馈环，数学上只能补到缺口的 c/(2c+4)（学满 32 次也仅 47%）；
 *    ②用户手调被算进「发音人响度」，手调每加 1dB 被自动吃掉 0.47dB。
 *    移到手调之后则手调被**吸收**：不管用户调多大、调没调，测量值都反映
 *    「现在实际有多响」，增益把它拉到固定目标 ⇒ **出口恒等于目标值，手调无需清空**。
 *
 * 3. **持续稀疏学习**：前 [FULL_LEARN_SAMPLES] 段全学（快速稳定），
 *    之后每 [SPARSE_LEARN_INTERVAL] 段采 1 段持续微调。
 *    旧实现学满 32 段永久冻结，发音人响度漂移（换句子/用户改手调）就永远对不上；
 *    实测（396 段真实音频蒙特卡洛）：固定学 5 次残差 P90=3.30dB，
 *    稀疏持续学习 P90=1.38dB，且分析开销比每段都采省 87%。
 *
 * 4. **无发音人数量上限**（旧 MAX_STATS=240 硬截断，学满就挤掉最旧的；
 *    而学满 32 次的记录 updatedAt 永久冻结，淘汰时永远第一个被挤掉，样本全白费）。
 *    改为超出 [MAX_STATS] 时优先淘汰「学习次数最少 + 最久没更新」的记录。
 *
 * 数据存储：单一文件 Download/chajian/mingwuyan/loudness_stats.json（用户可见、可直接查看），
 * 文件内字段为中文易读格式，带 [SCHEMA_VERSION] 版本号；版本不符自动作废旧数据重学。
 */
object SpeakerLoudnessManager {
    private val logger = KotlinLogging.logger("SpeakerLoudnessManager")

    private const val MIN_RMS = 0.001f

    /**
     * 语音判定门限的「相对」口径（12-08 换）。
     *
     * ## 为什么不再用固定绝对门限 0.012
     *
     * 旧实现用固定 0.012（≈ -38 dBFS）判「这一帧算不算语音」。对一句里弱音多、起伏大的
     * 音色（微软 OHD 家族最典型），大量低电平语音帧被排除在平均之外 ⇒ 测出来的
     * 「平均响度」虚高 ⇒ 补的增益不够 ⇒ **App 显示已到 -17 dB，用户实际听着小**。
     *
     * 12-08 全库实测（650 段精确归属的成品 wav，25 个音色）：
     * - 云希OHD 语音帧占比仅 34%（一般音色 60%），固定门限比相对门限多报 1.66dB；
     * - 全库「语音帧占比越低 → 成品比目标越低」相关性 r = +0.545；
     * - 云希OHD 成品实测 -19.8dB（目标 -17），晓晓OHD -18.7dB。
     *
     * 换成相对门限（峰值分位 × 比例）后，弱音帧重新计入，测出来的就是真实能量。
     * ⚠️ 这是「测量口径」的变化，**必须与 schema 一起升版本**：旧记录是按固定门限学的，
     * 留着会让同一音色新旧数据混在一起。
     */
    private const val GATE_RELATIVE_TO_PEAK = 0.35f

    /** 参考峰值取帧 RMS 的哪一分位（90 分位比最大值抗单点爆音） */
    private const val PEAK_PERCENTILE = 90f

    /** 帧长（样本数）。响度分析与语速采样器统一用 20ms 帧；解码后按 24k 计 = 480。 */
    private const val FRAME_SAMPLES = 480

    /** 旧口径的固定门限，仅作为相对门限的下限兜底 */
    private const val VOICE_GATE = 0.012f
    private const val MIN_ANALYSIS_SAMPLES = 4_000
    private const val MAX_ANALYSIS_SAMPLES = 960_000

    /**
     * 固定目标响度（dBFS，voice-gated active RMS 口径，与 [VOICE_GATE] 同口径）。
     *
     * 取值依据（12-06 用用户手机 593 个真实缓存成品实测）：
     * - 当前实际听到的 active RMS 中位 ≈ -13.2 dBFS
     * - 拉到 -17 的整体音量变化 ≈ -3.8dB（手机音量调一格即可回来）
     * - 软限幅仅在 7 个发音人介入，硬削波 2 个 —— 干净
     * - 拉到 -15 及以上则 40+ 发音人触软限幅、16 个硬削波（峰值中位已 -0.7dBFS，抬不动）
     */
    private const val TARGET_DBFS = -17.0f

    /** 目标响度可调区间（dBFS）。下限防过小听不清，上限防把峰值余量吃光导致削波 */
    private const val MIN_TARGET_DBFS = -24.0f
    private const val MAX_TARGET_DBFS = -10.0f

    /**
     * 增益硬量程（±dB）。**上限 9.54 dB（= 3.0 倍，用户 12-06 定）**。
     *
     * 用户原话：「以前有的音量需要调到三倍」，随后拍板「上限改为 3 倍」。
     *
     * ## 一稿的两个问题（都已修）
     *
     * 1. **上层比下层宽松，调了被静默砍掉**（主因）：本类原允许 +10 dB（3.16 倍），
     *    但下游 [LoudnessAudioProcessor.setGain] 只放行 0.35~2.4 倍，
     *    2.4 倍 = +7.6 dB。用户调 3 倍实际只得到 2.4 倍，而且不报错、不提示。
     *    现在两层统一到 3.0 倍，改一边必须同步另一边。
     * 2. **量程确实不够**：千嶂-对话男声实测 active RMS -26.4 dB，
     *    目标 -15 dB 需 +11.4 dB（3.7 倍）。3 倍封顶后仍差 1.9 dB，
     *    属于用户明示接受的范围（宁可不失真也不要继续放大）。
     *
     * ## 为什么 3 倍是上限（实测）
     *
     * 拿千嶂原始音频（active RMS -25.0 dB、峰值仅 21%）逐级放大并过 tanh 软限幅：
     *
     * | 增益 | 倍率 | 输出 RMS | 峰值 | 硬削波 |
     * |-----|------|---------|------|--------|
     * | +7.60 dB | 2.40x（旧夹点） | -18.6 dB | 50% | 0% |
     * | +9.54 dB | 3.00x（新上限） | -16.9 dB | 63% | 0% |
     * | +11.40 dB | 3.72x（千嶂所需） | -15.2 dB | 78% | 0% |
     *
     * 3 倍时峰值 63%、硬削波 0，余量健康。上限取用户拍板的 3 倍；
     * 千嶂这类极轻发音人仍差 0.8~1.9 dB（视测量口径），属可接受的尾差。
     *
     * ⚠️ 12-07 默认目标由 -15 改回 -17 后，上表里「目标 -15 dB 需 +11.4 dB」这个最坏例子
     * 按新目标只需 **+9.4 dB（2.95 倍）**，正好落在 3 倍上限之内——
     * 也就是说默认口径下 3 倍已经够用，那 0.8~1.9 dB 的尾差只在用户把目标调高到 -15 时才出现。
     *
     * ⚠️ 必须与 [LoudnessAudioProcessor.MAX_GAIN] 同源（那边是线性 3.0f）。
     */
    private const val MAX_GAIN_DB = 9.54f

    /** 前多少段全学（每段都分析），快速把发音人响度测准 */
    private const val FULL_LEARN_SAMPLES = 5

    /** 全学结束后，每多少段抽 1 段继续学（持续自适应，应对响度漂移） */
    private const val SPARSE_LEARN_INTERVAL = 8

    /** 统计记录数软上限：超出时按「学习次数少 + 久未更新」淘汰，给新发音人腾位置 */
    private const val MAX_STATS = 2000

    /**
     * 同插件均值预热需要的最少兄弟样本数。
     *
     * 取 2：同插件音色基准实测极差仅 1.1 dB，2 个样本的均值已足够稳；
     * 取 3 会让「某插件只有 2 个音色已学」时永远不预热，而那种情况恰恰最需要先验。
     */
    private const val WARMUP_MIN_SIBLINGS = 2

    /** 学习数据 schema 版本：算法口径变化时自增，版本不符的历史文件直接作废重学 */
    private const val SCHEMA_VERSION = 3

    /** 文件内记录 schema 版本的顶层键（不参与发音人条目遍历） */
    private const val FILE_SCHEMA_KEY = "_格式版本"

    /**
     * 加权平均的权重上限（等效时间常数约 9 段）。
     * 旧值 48 意味着新样本只占 1/49，响度漂移后几乎追不上。
     */
    private const val MAX_AVERAGE_WEIGHT = 8

    /**
     * 小样本收缩时「同插件先验」的等效样本数（12-09 新增）。
     *
     * 越大越保守（先验压得越久、越不容易被单段带偏），越小越信自己。
     * 取 2 的依据：真机反推的李铁手案例里，第 1 句原始值比兄弟先验响 2.4 dB，
     * 权重 2 能把第 2 段的过度压缩从 -3.7 dB 收到 -2.1 dB；
     * 而样本到 5 条时自身权重已占 5/7，先验自然淡出，不会压制真实差异。
     */
    private const val PRIOR_SHRINK_WEIGHT = 2f

    /**
     * 完全没有兄弟先验时的首样本置信度（12-09 新增）：只施加这个比例的纠正。
     *
     * 0.5 = 第一段只走一半（后续段补足）。理由：单样本残差实测 P90 3.3 dB，
     * 全强度会把一次性异常误差原样播出去；而 0.5 仍能让第一段就明显靠近目标，
     * 不违背「前几句就开始拉」的诉求。
     */
    private const val FIRST_SAMPLE_CONFIDENCE = 0.5f

    /**
     * 学习数据文件：/storage/emulated/0/Download/chajian/mingwuyan/loudness_stats.json
     * 不放 chajian 根目录（用户要求），归入 mingwuyan 插件子目录。这是唯一存储，用户可直接查看。
     */
    private const val FILE_BASE_DIR = "/storage/emulated/0/Download/chajian"
    private const val FILE_DIR_NAME = "mingwuyan"
    private const val FILE_NAME = "loudness_stats.json"
    /** 旧版本路径（chajian 根目录）：仅用于一次性迁移到新位置 */
    private val legacyFile = File("/storage/emulated/0/Download/chajian", FILE_NAME)

    private val lock = Any()
    private var cachedStats: MutableMap<String, LoudnessStat> = linkedMapOf()
    private var fileLoaded = false
    private val analyzingKeys = mutableSetOf<String>()

    private var enabledProvider: () -> Boolean = { false }

    /** 目标响度 provider（dBFS，默认 -17）；设置页可调 */
    private var targetDbProvider: () -> Float = { TARGET_DBFS }

    /** 每个发音人已跳过的段数（用于稀疏采样：前 N 段全学，之后每 M 段抽 1 段） */
    private val sparseCounters = mutableMapOf<String, Int>()

    /**
     * 上次判过的请求：(发音人key, reqId, 结论)。
     * 用于「同一笔请求的多次重试只判一次」，见 [needsAnalysis] 注释。
     */
    private var lastAnalysisReq: Triple<String, String, Boolean>? = null

    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())

    data class LoudnessInfo(
        val speakerKey: String,
        val gain: Float,
        val learned: Boolean
    )

    /**
     * 内部统计：保留 dB 等数值用于增益计算。
     * [displayName] 为用户可见发音人名，写文件时作为顶层 key 展示。
     * [pluginId] 是该音色所属插件（12-22 起主键只留音色标识，插件 ID 降级成字段，
     * 只服务「同插件兄弟先验」与排障展示——插件改 ID 不再让学习记录变孤儿）。
     */
    private data class LoudnessStat(
        val count: Int,
        val activeRmsDb: Float,
        val fullRmsDb: Float,
        val peak: Float,
        val voicedRatio: Float,
        val updatedAt: Long,
        val displayName: String = "",
        val pluginId: String = "",
    )

    private data class AudioAnalysis(
        val activeRms: Float,
        val fullRms: Float,
        val peak: Float,
        val voicedRatio: Float,
        val samples: Int
    )

    private data class PcmStats(
        val fullSumSquares: Double,
        val activeSumSquares: Double,
        val peak: Float,
        val samples: Int,
        val activeSamples: Int
    )

    /**
     * 初始化，需在 Application 中调用。
     * @param context Android Context（保留以备将来按 context 解析存储路径）
     * @param enabledProvider 响度均衡是否启用的 provider
     * @param targetDbProvider 目标响度 provider（dBFS，默认 [TARGET_DBFS] = -17dBFS）。
     *        设置页可调；为避免用户在极端值上把音质拉坏，这里收敛到 -24 ~ -10 之间。
     */
    @Suppress("UNUSED_PARAMETER")
    fun init(
        context: Context,
        enabledProvider: () -> Boolean,
        targetDbProvider: () -> Float,
    ) {
        this.enabledProvider = enabledProvider
        this.targetDbProvider = targetDbProvider
        loadFromFileLocked()
    }

    /** 当前目标响度（dBFS），已收敛到安全区间 */
    private fun targetDb(): Float = targetDbProvider().coerceIn(MIN_TARGET_DBFS, MAX_TARGET_DBFS)

    /**
     * 根据发音人配置计算增益（12-06 重建：固定目标，全量修正）。
     *
     * 公式极简：`gain = 目标响度 - 已学响度`。
     *
     * ## 为什么不再乘置信度阻尼
     * 旧实现乘了 `count/(count+4)` 与发音人池置信度两道阻尼。在**开环**测量下这是对的，
     * 但在旧的**闭环**（测增益之后）下，阻尼会形成不动点 `g = k*(target - true - g)`
     * ⇒ 收敛到 `k/(1+k)`，学满 32 次也只有 47%，**永远差一半**。
     * 现在测量点在手调之后、增益之前（开环），实测值不含待求的 g，
     * 直接令 `g = target - measured` 即可一次到位，不需要阻尼。
     * 低样本噪声（1 段时约 ±1.5dB）由「前 5 段全学 + 之后稀疏持续学」自然收敛。
     *
     * ## 为什么去掉 peakGuard
     * 旧 `peakGuard = 0.96/peak` 会卡住高音量发音人（用户 240 个发音人里 51 个峰值≥90%，
     * 基本一点都放不动）。现在目标 -17dBFS 留了大量峰值余量（实测硬削波仅 1 个），
     * 且 LoudnessAudioProcessor 自带 0.92 以上 tanh 软限幅兜底，不需要再预先掐增益。
     *
     * ## 同插件均值预热（12-06 三稿，治「每个新发音人都从 1.0 重头学」）
     *
     * 真正的冷启动（该发音人一条样本都没有）原来直接给 gain=1.0（不猜），
     * 于是新发音人的**头 5 段是原始音量**，用户听感就是「换了音色又要重新校对一遍」。
     *
     * 现在的做法：先用**同插件其它发音人的已学均值**当先验，算一个初始增益；
     * 之后照旧按自己的测量值持续学习覆盖。预热不改变学习节奏，只是把第一段的起点调近。
     *
     * 依据（12-09 用 50 条已学记录重新标定，取代 12-06 的旧结论）：
     * - **插件内**：极差中位 4.0 dB，最大 7.4 dB（微软翻译 8 个音色：-17.8 ~ -25.2 dB）；
     *   最小 0.3 dB（通义千问 2 个音色）。分插件：千问 0.3 / 阅音吧 2.6 / 讯飞 3.3 /
     *   一起一起 4.0 / nami 4.3 / 腾讯弹幕 6.3 / 微软 7.4。
     * - **跨插件**：全体极差 12.7 dB（-12.5 ~ -25.2 dB）。
     * ⇒ 用插件均值当起点，**最坏偏约 3.7 dB（半极差）**；仍远好于「一律 1.0」
     *   （后者对 -25.2 dB 的发音人要差 8.2 dB 才到目标）。
     *
     * ⚠️ 12-06 原先写的是「同插件极差仅 1.1 dB（讯飞 3 个音色 -13.8/-13.0/-14.1）」——
     * 那是**只测了 3 个音色的特例**，音色铺开（讯飞 12 个、微软 8 个）后不成立，勿再引用。
     * 先验只是冷启动那一段的起点，所以这 3.7 dB 不会长期污染学习值；
     * 若要再准，方向是按「同插件同性别/同音色族」分组取均值，而不是全插件一锅。
     *
     * 安全约束：
     * - 只有**同插件已学发音人 ≥ [WARMUP_MIN_SIBLINGS] 个**才预热，单个样本不算「均值」。
     * - 预热同样受 [MAX_GAIN_DB] 量程约束，不会因先验而超量放大。
     * - 局部/系统 TTS 不走插件分组（[SpeakerKeys.pluginIdOf] 对非插件返回空串），行为不变。
     *
     * @param config 当前 TTS 配置
     * @return 增益信息；learned=false 表示用的是先验（或完全没有先验时按 1.0）
     */
    fun infoFor(config: TtsConfiguration?): LoudnessInfo {
        if (config == null || !enabledProvider()) {
            return LoudnessInfo(speakerKey(config), 1f, false)
        }
        val key = speakerKey(config)
        val stat = stats()[key]
        if (stat == null) {
            // 冷启动：该发音人还没有任何样本。
            // 先用同插件已学发音人的均值作先验（见上方「同插件均值预热」注释），
            // 没有足够兄弟样本时才退回 1.0（不猜）。本段播完就开始按自己的真实值学习。
            val priorDb = siblingLoudnessPriorDb(SpeakerKeys.pluginIdOf(config), key)
            if (priorDb == null || !priorDb.isFinite()) {
                return LoudnessInfo(key, 1f, false)
            }
            val warmupDb = (targetDb() - priorDb).coerceIn(-MAX_GAIN_DB, MAX_GAIN_DB)
            return LoudnessInfo(key, dbToGain(warmupDb), false)
        }
        val measuredDb = stat.dbForGain()
        if (!measuredDb.isFinite()) return LoudnessInfo(key, 1f, false)

        // 12-09：样本少时把估计值往同插件先验**收缩**，抑制「单段异常值带偏后续段落」。
        // 真机反推案例（nami 李铁手，兄弟先验 -15.7 dB）：第 1 句引擎原始 -13.3 dB（偏响），
        // 旧算法直接把它当均值 ⇒ 第 2 句吃 -3.7 dB，原始 -17.0 的句子被打到 -20.7 dB（听感「没拉高」）；
        // 收缩后第 2 句估计值 -14.9 dB ⇒ 只吃 -2.1 dB，同一句落到 -19.1 dB。
        // 注意：**不是延后生效**——第 1 句仍然立刻按先验施加增益，这里只是让后续几段的估计更稳。
        val estDb = shrinkTowardSiblingPrior(key, SpeakerKeys.pluginIdOf(config), measuredDb, stat.count)
        var correctionDb = (targetDb() - estDb).coerceIn(-MAX_GAIN_DB, MAX_GAIN_DB)

        // 没有兄弟先验时（新插件/首个音色）退化成「单样本直采」：只施加一部分纠正。
        // 依据：单样本残差实测 P90 3.3 dB，全强度会把一次性异常误差原样带进播放；
        // 第 2 段起（count≥2）恢复全强度，所以仍在前几句内收敛，不牺牲「早拉」。
        if (stat.count <= 1 && siblingLoudnessPriorDb(SpeakerKeys.pluginIdOf(config), key) == null) {
            correctionDb *= FIRST_SAMPLE_CONFIDENCE
        }

        val gain = dbToGain(correctionDb)
        return LoudnessInfo(key, gain, true)
    }

    /**
     * 把「自己的实测均值」往「同插件其它发音人的均值」收缩（经验贝叶斯式的小样本平滑）。
     *
     * `估计值 = (自身均值 × 自身样本数 + 先验 × 先验权重) / (自身样本数 + 先验权重)`
     *
     * - 自身样本数取 [MAX_AVERAGE_WEIGHT] 封顶（与 [recordLocked] 的均值权重同源，避免两处口径打架）；
     * - 没有兄弟先验（兄弟 < [WARMUP_MIN_SIBLINGS]）时**原样返回**，行为与改动前完全一致；
     * - 先验权重 [PRIOR_SHRINK_WEIGHT] = 2 ⇒ 1 个样本时自身只占 1/3、2 个占 1/2、5 个占 5/7，
     *   样本攒够后先验自动淡出，不会长期压制真实差异。
     */
    private fun shrinkTowardSiblingPrior(
        key: String,
        pluginId: String,
        measuredDb: Float,
        count: Int,
    ): Float {
        val prior = siblingLoudnessPriorDb(pluginId, key) ?: return measuredDb
        val w = count.coerceAtMost(MAX_AVERAGE_WEIGHT).toFloat()
        return (measuredDb * w + prior * PRIOR_SHRINK_WEIGHT) / (w + PRIOR_SHRINK_WEIGHT)
    }

    /**
     * 同插件已学发音人的响度均值（dBFS）；不足 [WARMUP_MIN_SIBLINGS] 个时返回 null。
     *
     * 只对插件型发音人生效（[pluginId] 非空），本地/系统 TTS 返回 null（行为与改动前一致）。
     *
     * 实现细节（12-22 起）：按记录的 [LoudnessStat.pluginId] 字段聚合，**排除自己**——
     * 插件 ID 已不进主键（见 [SpeakerKeys]），所以不能再靠 key 前缀分组；
     * 冷启动时自己不可能已在表里，但保留排除逻辑可防未来有人在半学状态下复用。
     * 用算术平均而非中位数：同插件音色差异实测仅 1.1 dB，样本通常只有 2~4 个，
     * 均值对小数样本更稳（中位数在 2 个样本时等于两者中点，没有额外收益）。
     */
    private fun siblingLoudnessPriorDb(pluginId: String, key: String): Float? {
        if (pluginId.isBlank()) return null
        var sum = 0f
        var n = 0
        // 用显式 for 而不是 forEach + return@forEach：后者依赖标签的隐式作用域，
        // 在本仓历史上出过「以为跳过一项、实际直接返回整个函数」的误读，显式循环不留歧义。
        for ((k, v) in stats()) {
            if (k == key || v.pluginId != pluginId) continue
            val db = v.dbForGain()
            if (!db.isFinite()) continue
            sum += db
            n++
        }
        return if (n >= WARMUP_MIN_SIBLINGS) sum / n else null
    }

    fun learnedSpeakerCount(): Int = stats().size

    /**
     * 本段是否需要分析（稀疏采样策略）。
     *
     * 前 [FULL_LEARN_SAMPLES] 段全学（快速把响度测准）；之后每 [SPARSE_LEARN_INTERVAL] 段
     * 抽 1 段继续微调，应对发音人响度漂移（换句子/换情绪/用户改手调）。
     *
     * 旧实现是「学满 32 段永久停止」，问题是响度漂移后永远对不上：
     * 实测固定学 5 次残差 P90=3.30dB，稀疏持续学习 P90=1.38dB。
     *
     * ## 计数器为什么用 reqId 去重
     * 本方法在 `AbstractMixSynthesizer.requestAndProcess` 里**每次调用都会执行**，
     * 而失败重试（`retry()`）是递归回到 `requestAndProcess` 的，`reqId` 原样透传
     * （见 `RequestPayload.reqId` 注释）。若不按 reqId 去重，同一次「请求音频」
     * 重试 3 次就会把稀疏计数器推进 3 格，实际采样率远低于 1/8。
     * ⇒ 每段只推进一次：记住上次判过的 reqId，同一个直接返回上次结论。
     *
     * 注意：计数器必须在这里推进，**不能改成"记录成功才推进"**——本方法是采样唯一闸门，
     * 只有它返回 true 才会走到记录，把推进挂在记录上就自我阻塞（计数器永远停 0，
     * 过了前 5 段之后再也不会学）。本轮真踩过这个坑，勿再改回去。
     */
    fun needsAnalysis(config: TtsConfiguration?, reqId: String = ""): Boolean {
        if (config == null || !enabledProvider()) return false
        val key = speakerKey(config)
        return synchronized(lock) {
            // 同一笔请求（含其全部重试）只判一次
            if (reqId.isNotEmpty()) {
                lastAnalysisReq?.let { (lastKey, lastReq, lastResult) ->
                    if (lastReq == reqId && lastKey == key) return@synchronized lastResult
                }
            }
            val stat = stats()[key]
            val result = if (stat == null || stat.count < FULL_LEARN_SAMPLES) {
                // 还没学够：前 FULL_LEARN_SAMPLES 段无条件全学
                true
            } else {
                // 之后按稀疏节奏：每 SPARSE_LEARN_INTERVAL 段采 1 段
                val skipped = (sparseCounters[key] ?: 0) + 1
                if (skipped >= SPARSE_LEARN_INTERVAL) {
                    sparseCounters[key] = 0
                    true
                } else {
                    sparseCounters[key] = skipped
                    false
                }
            }
            if (reqId.isNotEmpty()) lastAnalysisReq = Triple(key, reqId, result)
            result
        }
    }

    fun reset() {
        synchronized(lock) {
            cachedStats = linkedMapOf()
            sparseCounters.clear()
            lastAnalysisReq = null
            fileLoaded = true
            deleteFileLocked()
        }
    }

    /** 计算某个发音人当前应施加的增益倍数（dB 版，供设置页显示/调试用） */
    fun currentGainDb(config: TtsConfiguration?): Float? {
        val info = infoFor(config)
        return if (info.learned) 20f * log10(info.gain.coerceAtLeast(0.01f)) else null
    }

    /**
     * 分析音频文件并记录响度统计
     * @param file 音频文件
     * @param config TTS 配置（用于生成发言人 key）
     */
    fun analyzeAndRecord(file: File, config: TtsConfiguration?) {
        if (!enabledProvider() || !file.exists() || file.length() <= 0L) return
        val key = speakerKey(config)
        if (!beginAnalysis(key)) return
        try {
            val analysis = runCatching { analyze(file) }
                .onFailure { logger.warn(it) { "loudness analyze failed: $key" } }
                .getOrNull() ?: return
            if (analysis.samples < MIN_ANALYSIS_SAMPLES ||
                (analysis.activeRms <= MIN_RMS && analysis.fullRms <= MIN_RMS)
            ) return
            recordLocked(
                key = key,
                activeRms = analysis.activeRms,
                fullRms = analysis.fullRms,
                peak = analysis.peak,
                voicedRatio = analysis.voicedRatio,
                displayName = config?.speechInfo?.displayName.orEmpty(),
                pluginId = SpeakerKeys.pluginIdOf(config),
            )
        } finally {
            synchronized(lock) { analyzingKeys.remove(key) }
        }
    }

    /**
     * 直接分析 PCM byte 数组并记录（用于流式模式下已缓存的 PCM）
     */
    fun analyzePcmAndRecord(pcm: ByteArray, config: TtsConfiguration?) {
        if (!enabledProvider() || pcm.size < MIN_ANALYSIS_SAMPLES * 2) return
        val key = speakerKey(config)
        if (!beginAnalysis(key)) return
        try {
            val buffer = ByteBuffer.wrap(pcm)
            val result = readPcm16(buffer, MAX_ANALYSIS_SAMPLES)
            if (result.samples < MIN_ANALYSIS_SAMPLES) return
            val fullRms = sqrt(result.fullSumSquares / result.samples).toFloat()
            val usableActive = result.activeSamples.takeIf { it >= MIN_ANALYSIS_SAMPLES / 6 } ?: 0
            val activeRms = if (usableActive > 0) {
                sqrt(result.activeSumSquares / usableActive).toFloat()
            } else fullRms
            if (activeRms <= MIN_RMS && fullRms <= MIN_RMS) return
            val voicedRatio = (result.activeSamples.toFloat() / result.samples.toFloat()).coerceIn(0f, 1f)
            recordLocked(
                key = key,
                activeRms = activeRms,
                fullRms = fullRms,
                peak = result.peak,
                voicedRatio = voicedRatio,
                displayName = config?.speechInfo?.displayName.orEmpty(),
                pluginId = SpeakerKeys.pluginIdOf(config),
            )
        } finally {
            synchronized(lock) { analyzingKeys.remove(key) }
        }
    }

    /**
     * 直接从采样处理器（[com.github.jing332.common.audio.exo.LoudnessSamplingAudioProcessor]）
     * 的累加结果记录，用于新开环采集路径。
     *
     * 与 [analyzePcmAndRecord] 的区别：那边要把整段 PCM 复制到 ByteArray 再算，
     * 这边采样处理器在旁路累加时已算好，省一次大块内存拷贝（单段可达数 MB）。
     * 统计口径完全一致（同 voice gate / 同 active RMS 公式）。
     */
    fun recordSampled(
        activeRms: Float,
        fullRms: Float,
        peak: Float,
        voiceRatio: Float,
        sampleCount: Long,
        config: TtsConfiguration?,
    ) {
        if (!enabledProvider()) return
        if (sampleCount < MIN_ANALYSIS_SAMPLES) return
        if (activeRms <= MIN_RMS && fullRms <= MIN_RMS) return
        val key = speakerKey(config)
        if (!beginAnalysis(key)) return
        try {
            recordLocked(
                key = key,
                activeRms = activeRms,
                fullRms = fullRms,
                peak = peak,
                voicedRatio = voiceRatio.coerceIn(0f, 1f),
                displayName = config?.speechInfo?.displayName.orEmpty(),
                pluginId = SpeakerKeys.pluginIdOf(config),
            )
        } finally {
            synchronized(lock) { analyzingKeys.remove(key) }
        }
    }

    /**
     * 统一的记录入口（两条分析路径共用，避免逻辑漂移）。
     *
     * 加权平均用**固定上限权重** [MAX_AVERAGE_WEIGHT] 而非旧版的 48：
     * 权重上限决定「多久能跟上漂移」——W=48 意味着新样本只占 1/49，几乎不更新；
     * W=8 时新样本占 1/9，时间常数约 9 段，既能抗噪又能跟上响度变化（换句子/用户改手调）。
     * 这与稀疏持续采样配合，实测残差中位 0.57dB / P90 1.38dB。
     */
    private fun recordLocked(
        key: String,
        activeRms: Float,
        fullRms: Float,
        peak: Float,
        voicedRatio: Float,
        displayName: String,
        pluginId: String,
    ) {
        synchronized(lock) {
            val map = stats().toMutableMap()
            val old = map[key]
            val w = old?.count?.coerceAtMost(MAX_AVERAGE_WEIGHT) ?: 0
            val activeRmsDb = if (old == null) rmsToDb(activeRms)
            else ((old.activeRmsDb * w) + rmsToDb(activeRms)) / (w + 1)
            val fullRmsDb = if (old == null) rmsToDb(fullRms)
            else ((old.fullRmsDb * w) + rmsToDb(fullRms)) / (w + 1)
            val peakAvg = if (old == null) peak
            else ((old.peak * w) + peak) / (w + 1)
            val voicedAvg = if (old == null) voicedRatio
            else ((old.voicedRatio * w) + voicedRatio) / (w + 1)

            // 12-09：同一 key 被不同发音人名写入 ⇒ 说明该插件上报的音色标识不唯一
            // （实测火山翻译全部上报 custom，四个音色抢一条记录，`发音人` 字段被最后写入者覆盖）。
            // 键侧已在 [SpeakerKeys] 对退化 ID 做了兜底；这里留一条告警，防止将来别的插件再坍缩时无人察觉。
            //
            // ===== 12-12 修误报：只在「音色标识本身就是退化占位串」时才告警 =====
            // 用户 12-12 报「才读了几段就一直出」——实测该告警 4 次全部来自同一个 key：
            //   plugin|maoxiang.catbox.official324.nologin.mix.v1|zh_female_vv_uranus_bigtts
            // 而 `zh_female_vv_uranus_bigtts` 是**真实且唯一**的音色 ID，不是 custom 一类占位串。
            // 成因：同一音色被建了两份配置（显示名「女声/VV」与「Vivi 2.0」），
            // 朗读时两段交替写同一 key，displayName 就在两个名字间来回翻转 ⇒ 每段刷一条 WARN。
            // 这**不是坍缩**：物理上是同一个声音，响度学习共用一条记录恰恰是对的；
            // 真正的坍缩（12-09 火山翻译那次）是 voice 退化成 `custom`，四个音色混成一条。
            // ⇒ 判据必须同时满足「voice 段是占位串」，否则真实 ID 的多配置共用会被误报。
            val prevName = old?.displayName.orEmpty()
            // 12-22：key 已只剩音色标识本身，直接判即可（旧格式由 SpeakerKeys 统一剥前缀）。
            val degenerate = SpeakerKeys.isDegenerateVoicePart(key)
            if (degenerate && prevName.isNotBlank() && displayName.isNotBlank() && prevName != displayName) {
                logger.warn {
                    "发音人key坍缩嫌疑：key=$key 已有发音人=$prevName，本次写入=$displayName" +
                        "（该插件的音色标识可能不唯一，请查 SpeakerKeys.DEGENERATE_VOICE_IDS）"
                }
            }

            map[key] = LoudnessStat(
                count = ((old?.count ?: 0) + 1).coerceAtMost(9999),
                activeRmsDb = activeRmsDb,
                fullRmsDb = fullRmsDb,
                peak = peakAvg.coerceIn(0f, 1f),
                voicedRatio = voicedAvg.coerceIn(0f, 1f),
                updatedAt = System.currentTimeMillis(),
                displayName = displayName.takeIf { it.isNotBlank() } ?: old?.displayName ?: "",
                // 插件 ID 变了只更新字段，不影响主键认领；空值不覆盖已有值。
                pluginId = pluginId.takeIf { it.isNotBlank() } ?: old?.pluginId ?: "",
            )
            cachedStats = trimLocked(map)
            persistLocked()
        }
    }

    /**
     * 超出 [MAX_STATS] 时淘汰：优先丢「学习次数少 + 久未更新」的记录，保留学得扎实的。
     *
     * 旧实现在此按 `updatedAt` 降序截断，而**学满就停的发音人 updatedAt 永久冻结**，
     * 于是它们永远排最后、永远第一个被挤掉，攒下来的 32 次样本全白费。
     * 现在改为双键排序：学习次数是主键，更新时间是次键。
     */
    private fun trimLocked(map: MutableMap<String, LoudnessStat>): MutableMap<String, LoudnessStat> {
        if (map.size <= MAX_STATS) return map
        return map.entries
            .sortedWith(
                compareByDescending<Map.Entry<String, LoudnessStat>> { it.value.count }
                    .thenByDescending { it.value.updatedAt }
            )
            .take(MAX_STATS)
            .associate { it.key to it.value }
            .toMutableMap()
    }

    /**
     * 开始一次分析：同一发音人并发去重。
     *
     * 去掉了旧的「学满 32 段就 false」上限——采样节奏改由 [needsAnalysis] 的
     * 稀疏策略控制（前 5 段全学 + 之后每 8 段抽 1 段）。
     */
    private fun beginAnalysis(key: String): Boolean {
        return synchronized(lock) {
            analyzingKeys.add(key)
        }
    }

    /**
     * 基于发音人特征生成 key，不随配置 id 变化。
     *
     * 12-09 收拢到 [SpeakerKeys]（与语速管理器同一实现）：原先两处各写一份同款拼键，
     * 改一处漏一处就会出现「响度按音色A学、语速按音色A+B学」的错位。
     *
     * ⚠️ 退化音色 ID（`custom` / 空 / `unknown` 一类）不再原样进 key——那种插件下
     * 多个发音人会抢同一条学习记录（实测火山翻译 4 个音色并成一条）。
     * 细节与判据见 [SpeakerKeys] 的类注释。
     */
    fun speakerKey(config: TtsConfiguration?): String = SpeakerKeys.of(config)

    private fun stats(): MutableMap<String, LoudnessStat> {
        synchronized(lock) {
            if (!fileLoaded) loadFromFileLocked()
            return cachedStats
        }
    }

    /**
     * 从 Download/chajian/mingwuyan/loudness_stats.json 读取数据到内存缓存。
     * 文件不存在或解析失败时回退为空数据，不影响播放。
     *
     * **版本闸门**：文件内 [FILE_SCHEMA_KEY] 与本版 [SCHEMA_VERSION] 不符时整份作废重学。
     * 旧文件记录的是「响度增益施加之后」的测量值（闭环口径），新算法需要
     * 「用户手调之后、响度增益之前」的测量值（开环口径）。两者标准不同，
     * 旧数据无法换算也无法使用——不做版本闸门会拿污染数据算增益，比重新学更糟。
     */
    private fun loadFromFileLocked() {
        fileLoaded = true
        runCatching {
            val dir = File(FILE_BASE_DIR, FILE_DIR_NAME)
            val file = File(dir, FILE_NAME)
            // 清理历史遗留的 .v{N}.bak 备份（12-06 用户令口径变更：旧版本数据直接作废不保留）。
            // 早期版本曾把不兼容的旧数据改名成 loudness_stats.json.v1.bak 留在原地，
            // 对用户只是占地方、还会让人误以为「旧的 240 条还在」。这里顺手清掉，
            // 已升级过、目录里还躺着备份的设备下次启动即可自愈（幂等，无备份时零开销）。
            runCatching {
                dir.listFiles()?.forEach { f ->
                    if (f.isFile && f.name.startsWith("$FILE_NAME.v") && f.name.endsWith(".bak")) {
                        if (f.delete()) logger.info { "stale loudness backup removed: ${f.name}" }
                    }
                }
            }.onFailure { logger.warn(it) { "stale loudness backup cleanup failed" } }
            if (!file.exists()) {
                // 一次性迁移：旧版放在 chajian 根目录，搬进 mingwuyan 子目录避免学习数据丢失
                if (legacyFile.exists()) {
                    file.parentFile?.mkdirs()
                    if (legacyFile.renameTo(file)) {
                        logger.info { "loudness stats migrated to $file" }
                    }
                }
            }
            if (!file.exists()) {
                cachedStats = linkedMapOf()
                return@runCatching
            }
            val raw = file.readText()
            val root = JSONObject(raw)
            val fileVersion = root.optInt(FILE_SCHEMA_KEY, 1)
            if (fileVersion != SCHEMA_VERSION) {
                logger.info {
                    "loudness stats schema mismatch: file=$fileVersion expected=$SCHEMA_VERSION，" +
                            "discard and re-learn (${root.length() - 1} records)"
                }
                // 直接作废，不留 .bak 备份。
                // 12-06 用户令：「旧 240 条备份要删除」——口径数据跨版本后算法不同，
                // 备份既不能回灌也不能参与计算，只会躺在用户可见目录里让人以为数据还在。
                // （曾短暂实现为「改名成 .v{N}.bak 保留」，已被此决定推翻。）
                runCatching {
                    if (file.exists() && file.delete()) {
                        logger.info { "loudness stats discarded: ${file.absolutePath}" }
                    }
                }.onFailure { logger.warn(it) { "loudness stats discard failed" } }
                cachedStats = linkedMapOf()
                return@runCatching
            }
            val parsed = parse(root)
            cachedStats = parsed.stats
            // 只要这次读档改动了表（迁键 / 合并同音色 / 剔除退化记录），就当场写回。
            // 只改内存的话，磁盘文件里还是老键 `plugin|<插件ID>|<音色>`，下次启动又整表
            // 迁移一遍、再打一模一样的日志（用户 12-22：「都已经变过了就没必要出现」——
            // 根因就是从来没落盘）。写回后老键消失，这些日志只出现真正变过的那一次。
            // synchronized 可重入：从 stats()/init() 进来时不会死锁。
            if (parsed.migrated > 0 || parsed.merged > 0 || parsed.dropped > 0) {
                // 写回失败不能连累内存表：外层 runCatching 一旦捕获，会把刚解析出来的
                // 学习数据整表作废（onFailure 里 cachedStats = 空），等于为了迁键丢数据。
                runCatching { synchronized(lock) { persistLocked() } }
                    .onFailure { logger.warn(it) { "loudness stats writeback after key migration failed" } }
            }
        }.onFailure {
            logger.warn(it) { "loudness load from file failed" }
            cachedStats = linkedMapOf()
        }
    }

    /** parse 的产物：内存表 + 本次真正发生的迁移计数（> 0 就要把结果写回文件）。 */
    private class ParsedStats(
        val stats: MutableMap<String, LoudnessStat>,
        val migrated: Int,
        val merged: Int,
        val dropped: Int,
    )

    /**
     * 解析已打开的 JSON root。只读中文易读格式；版本闸门已在 [loadFromFileLocked] 做过，
     * 因此这里不再兼容旧英文格式（旧格式一律走版本不符作废路径）。
     */
    private fun parse(root: JSONObject): ParsedStats {
        val result = linkedMapOf<String, LoudnessStat>()
        var staleDropped = 0
        var migrated = 0
        var merged = 0
        root.keys().forEach { key ->
            if (key == FILE_SCHEMA_KEY) return@forEach
            val obj = root.optJSONObject(key) ?: return@forEach
            val displayNameCn = obj.optString("发音人", "")
            val count = obj.optInt("学习次数", 0)
            val activeRmsDb = parseDb(obj.optString("平均响度", ""))
            val peak = parsePercent(obj.optString("峰值音量", ""))
            val voicedRatio = parsePercent(obj.optString("语音占比", ""))
            val updatedAt = parseTime(obj.optString("最后更新", ""))
            // 内存 map 必须用 speakerKey 作 key（与 infoFor/needsAnalysis 查找一致），
            // 文件顶层是展示用的 displayKey，真正的 speakerKey 存在 _内部key 字段。
            val rawKey = obj.optString("_内部key", "").ifBlank { key }
            // 12-22 迁移：旧格式 `plugin|<插件ID>|<音色标识>` → 主键只留音色标识，
            // 插件 ID 降级成 [LoudnessStat.pluginId] 字段（只服务同插件兄弟先验与排障）。
            // 这样插件改 ID 时学习记录不会再变孤儿；真机实锤过 ai.breezeblue.tts 与
            // ai.breezeblue.tts.pro 两组记录并存（同一插件改过一次 ID，数据被劈成两半）。
            // 不升 SCHEMA_VERSION：升版会整表作废重学，那才是真的丢数据。
            val speakerKeyOfRecord = SpeakerKeys.voiceOfAny(rawKey)
            val pluginIdOfRecord = obj.optString("_插件", "")
                .ifBlank { SpeakerKeys.pluginIdOfAny(rawKey) }
            // 12-09：丢掉音色标识退化的历史记录（实测 translate 的 `…|custom` 一条混了 4 个音色）。
            // 键兜底上线后这类 key 再也拼不出来，留着只占名额、还每次写盘被搬回去。
            if (SpeakerKeys.isStaleKey(rawKey)) {
                staleDropped++
                return@forEach
            }
            if (count > 0 && activeRmsDb.isFinite()) {
                val fresh = LoudnessStat(
                    count, activeRmsDb, activeRmsDb, peak, voicedRatio, updatedAt,
                    displayNameCn, pluginIdOfRecord,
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
        }
        if (staleDropped > 0) {
            logger.info { "loudness stats: dropped $staleDropped stale record(s) with degenerate voice id" }
        }
        if (migrated > 0 || merged > 0) {
            logger.info {
                "loudness stats: key migrated to voice-only, $migrated record(s) converted, " +
                        "$merged merged (plugin id no longer part of the key)"
            }
        }
        return ParsedStats(result, migrated, merged, staleDropped)
    }

    /**
     * 同一音色的两条记录合并（12-22 键迁移专用：老格式下不同插件 ID 会把同一音色劈成两条）。
     *
     * 合并规则按「可信度加权」：
     * - 次数相加（封顶与学习路径一致）；
     * - 响度/语音占比按各自次数加权平均；
     * - 峰值取较大值（宁可保守，别把真实峰值抹低后误判"还有余量"）；
     * - 展示名与插件 ID 取较新那条的（人读的名字才跟得上用户当前配置）。
     */
    private fun mergeSameVoice(a: LoudnessStat, b: LoudnessStat): LoudnessStat {
        val na = a.count.toFloat()
        val nb = b.count.toFloat()
        val total = (na + nb).coerceAtLeast(1f)
        val newer = if (b.updatedAt >= a.updatedAt) b else a
        return LoudnessStat(
            count = (a.count + b.count).coerceAtMost(9999),
            activeRmsDb = (a.activeRmsDb * na + b.activeRmsDb * nb) / total,
            fullRmsDb = (a.fullRmsDb * na + b.fullRmsDb * nb) / total,
            peak = maxOf(a.peak, b.peak),
            voicedRatio = (a.voicedRatio * na + b.voicedRatio * nb) / total,
            updatedAt = maxOf(a.updatedAt, b.updatedAt),
            displayName = newer.displayName,
            pluginId = newer.pluginId,
        )
    }

    /**
     * 把内存数据以中文易读格式写入 Download/chajian/mingwuyan/loudness_stats.json。
     * 这是唯一存储，整体覆盖写入；失败仅记录日志，不影响播放（内存缓存仍有效）。
     */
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
                    put("平均响度", "%.1f dB".format(stat.activeRmsDb))
                    put("峰值音量", "%.0f%%".format(stat.peak * 100))
                    put("语音占比", "%.0f%%".format(stat.voicedRatio * 100))
                    put("最后更新", timeFormat.format(Date(stat.updatedAt)))
                    // 内部 key＝音色标识（12-22 起不含插件 ID），用于重启后重建 speakerKey 映射
                    put("_内部key", key)
                    // 插件 ID 只作参考/分组，空值不写（local/系统 TTS 没有插件 ID）
                    if (stat.pluginId.isNotBlank()) put("_插件", stat.pluginId)
                })
            }
            file.writeText(root.toString(2))
        }.onFailure { logger.warn(it) { "loudness persist to file failed" } }
    }

    private fun deleteFileLocked() {
        runCatching {
            val file = File(FILE_BASE_DIR, FILE_DIR_NAME + "/" + FILE_NAME)
            if (file.exists()) file.delete()
        }.onFailure { logger.warn(it) { "loudness delete file failed" } }
    }

    /**
     * 顶层展示 key：优先用 displayName，为避免重名带上 voice 后缀。
     * 例："晓晓 (zh-CN-XiaoxiaoNeural)"
     */
    private fun buildDisplayKey(displayName: String, speakerKey: String): String {
        val voice = SpeakerKeys.voiceOfAny(speakerKey)
        return if (displayName.isBlank()) {
            voice
        } else if (voice.isBlank()) {
            displayName
        } else {
            "$displayName ($voice)"
        }
    }

    private fun parseDb(s: String): Float {
        if (s.isBlank()) return Float.NaN
        val num = s.replace("dB", "", ignoreCase = true).trim()
        return num.toFloatOrNull() ?: Float.NaN
    }

    private fun parsePercent(s: String): Float {
        if (s.isBlank()) return 0f
        val num = s.replace("%", "", ignoreCase = true).trim()
        return (num.toFloatOrNull() ?: 0f) / 100f
    }

    private fun parseTime(s: String): Long {
        if (s.isBlank()) return 0L
        return runCatching { timeFormat.parse(s)?.time ?: 0L }.getOrDefault(0L)
    }

    private fun analyze(file: File): AudioAnalysis? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        return try {
            extractor.setDataSource(file.absolutePath)
            var trackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val candidate = extractor.getTrackFormat(i)
                val mime = candidate.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    format = candidate
                    break
                }
            }
            if (trackIndex < 0 || format == null) return null
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            extractor.selectTrack(trackIndex)
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()
            decode(codec, extractor)
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            extractor.release()
        }
    }

    private fun decode(codec: MediaCodec, extractor: MediaExtractor): AudioAnalysis? {
        val info = MediaCodec.BufferInfo()
        var inputEnded = false
        var outputEnded = false
        // 12-09 复核修：先**攒整段 PCM**再分析，与 analyzePcmAndRecord 走同一条
        // readPcm16 路径（全局 90 分位门限、全局能量）。旧实现按输出块分别算门限，
        // 同一段音频两条路径读数不同，正是 12-08「相对门限」要消掉的偏差。
        // 上限沿用 MAX_ANALYSIS_SAMPLES（16000Hz 约 60 秒），不再另设口径。
        val pcmAccum = java.io.ByteArrayOutputStream(MAX_ANALYSIS_SAMPLES * 2)
        while (!outputEnded && pcmAccum.size() < MAX_ANALYSIS_SAMPLES * 2) {
            if (!inputEnded) {
                val inputIndex = codec.dequeueInputBuffer(10_000)
                if (inputIndex >= 0) {
                    val input = codec.getInputBuffer(inputIndex)
                    input?.clear()
                    val size = input?.let { extractor.readSampleData(it, 0) } ?: -1
                    if (size < 0) {
                        codec.queueInputBuffer(inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputEnded = true
                    } else {
                        codec.queueInputBuffer(inputIndex, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            when (val outputIndex = codec.dequeueOutputBuffer(info, 10_000)) {
                MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
                else -> if (outputIndex >= 0) {
                    val buffer = codec.getOutputBuffer(outputIndex)
                    if (buffer != null && info.size > 0) {
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        // ===== 12-09 复核修：与 PCM 直读路径统一口径 =====
                        // 旧实现把 readPcm16 用在**每个 MediaCodec 输出块**上：帧 RMS 的
                        // 90 分位基准与门限都按块重算 ⇒ 同一段音频「文件解码 vs PCM 直读」
                        // 读出两个数，正是 12-08「相对门限」要消掉的那类偏差。
                        // 现在只**累积字节**，循环结束后整段一次性走 readPcm16，
                        // 与 analyzePcmAndRecord 走完全相同的代码路径（全局分位、全局能量）。
                        val chunk = ByteArray(info.size)
                        buffer.get(chunk)
                        pcmAccum.write(chunk)
                    }
                    outputEnded = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    codec.releaseOutputBuffer(outputIndex, false)
                }
            }
        }
        // 累积完成：整段一次性交给 readPcm16（与 PCM 直读同一入口、同一口径）
        val pcm = pcmAccum.toByteArray()
        if (pcm.isEmpty()) return null
        val result = readPcm16(java.nio.ByteBuffer.wrap(pcm), MAX_ANALYSIS_SAMPLES)
        if (result.samples <= 0) return null
        val usableActiveSamples =
            result.activeSamples.takeIf { it >= MIN_ANALYSIS_SAMPLES / 6 } ?: 0
        val fullRms = sqrt(result.fullSumSquares / result.samples).toFloat()
        val activeRms = if (usableActiveSamples > 0) {
            sqrt(result.activeSumSquares / usableActiveSamples).toFloat()
        } else fullRms
        return AudioAnalysis(
            activeRms = activeRms,
            fullRms = fullRms,
            peak = result.peak,
            voicedRatio = (result.activeSamples.toFloat() / result.samples.toFloat())
                .coerceIn(0f, 1f),
            samples = result.samples
        )
    }

    /**
     * 读取 PCM 并统计响度（12-08 改为**相对门限**）。
     *
     * 两遍扫描：①先用全部样本估计「语音帧电平」的上限基准（帧 RMS 的 [PEAK_PERCENTILE] 分位）；
     * ②门限 = 基准 × [GATE_RELATIVE_TO_PEAK]，且不低于 [VOICE_GATE] 兜底；再累计
     * 语音帧能量与语音帧占比。
     *
     * 为什么两遍：单遍时门限只能靠全段 RMS 之类的粗糙基准，遇到「开头静音垫长、
     * 句中起伏大」的音色仍会漏算。两遍的代价只是多算一次平方，可以忽略。
     * 帧长 20ms，与语速采样器（SpeedSamplingAudioProcessor）保持同一粒度。
     */
    private fun readPcm16(buffer: ByteBuffer, maxSamples: Int): PcmStats {
        // ⚠️ 12-09 复核删：原有一行 `val start = buffer.position()` 从没被用过
        // （分析完也不需要回退 position——调用方要么用整个 buffer，要么用完即弃）。
        // —— 第一遍：收集帧 RMS（用于确定相对门限）——
        val frameRms = ArrayList<Float>(256)
        val frameSqSums = ArrayList<Double>(256)
        var frameSquares = 0.0
        var frameCount = 0
        var samples = 0
        var peak = 0f
        var sumSquares = 0.0
        val frameSamples = FRAME_SAMPLES
        while (samples < maxSamples) {
            val remaining = buffer.remaining()
            if (remaining < 2) break
            val lo = buffer.get().toInt() and 0xFF
            val hi = buffer.get().toInt()
            val value = ((hi shl 8) or lo).toShort().toInt() / 32768f
            val abs = kotlin.math.abs(value)
            if (abs > peak) peak = abs
            val sq = (value * value).toDouble()
            sumSquares += sq
            frameSquares += sq
            frameCount++
            samples++
            if (frameCount >= frameSamples) {
                frameRms.add(sqrt(frameSquares / frameCount).toFloat())
                frameSqSums.add(frameSquares)
                frameSquares = 0.0
                frameCount = 0
            }
        }
        if (frameCount > 0) {
            frameRms.add(sqrt(frameSquares / frameCount).toFloat())
            frameSqSums.add(frameSquares)
        }

        // 相对门限：帧 RMS 的分位基准 × 比例，并保留绝对地板兜底
        var activeGate = VOICE_GATE
        if (frameRms.size > 1) {
            val sorted = frameRms.sorted()
            val idx = (((sorted.size - 1) * PEAK_PERCENTILE / 100f)).toInt().coerceIn(0, sorted.size - 1)
            activeGate = maxOf(sorted[idx] * GATE_RELATIVE_TO_PEAK, VOICE_GATE)
        }

        // 直接按帧结算：语音帧的平方和累加，帧长一致 ⇒ 不需要再解码一遍。
        // frameSqSums[i] 与 frameRms[i] 一一对应（末尾不足一帧的那个也计入了）。
        var activeSumSquares = 0.0
        var activeSamples = 0
        for (i in frameRms.indices) {
            if (frameRms[i] >= activeGate) {
                activeSumSquares += frameSqSums[i]
                // 帧样本数：满帧为 frameSamples，最后一帧可能不足
                val isLast = i == frameRms.size - 1
                val n = if (isLast) (samples - frameSamples * (frameRms.size - 1)) else frameSamples
                activeSamples += n
            }
        }
        return PcmStats(sumSquares, activeSumSquares, peak, samples, activeSamples)
    }

    private fun LoudnessStat.dbForGain(): Float {
        return activeRmsDb.takeIf { it.isFinite() } ?: fullRmsDb
    }

    private fun rmsToDb(rms: Float): Float = 20f * log10(rms.coerceAtLeast(MIN_RMS))
    private fun dbToGain(db: Float): Float = 10f.pow(db / 20f)
}
