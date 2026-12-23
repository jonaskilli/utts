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
 * 语速均衡管理器（12-06 新增；三审改为「原速为主 + 死区轻拉 + 开环测量」）
 *
 * ## 要解决什么（12-06 三审：原速为主 + 死区轻拉）
 *
 * 用户诉求：尽量保留各发音人原本语速，只有「格外偏慢/偏快」的才统一，另加一根总滑杆。
 * 之前「把每个发音人一律拉到同一个固定字/秒」是错的——字/秒相等 ≠ 听感一样快，
 * 短对话测量还飘，硬拉反而把正常语速压坏。现在分两层：
 *
 * 1. **死区层**（本类）：实测语速落在舒适带（**目标 × 0.970 ~ × 1.030**，12-08 标定；
 *    目标默认 5.0 字/秒 ⇒ 4.85 ~ 5.15）内 → 原速不动（增益 1.0）；
 *    只有明显超出才朝边界轻拉一把（增益夹 [GAIN_SLOW_LIMIT] 0.75 ~ [GAIN_FAST_LIMIT] 1.45），绝不重压。
 *    （12-09 试把压慢一侧收到 0.90，用户当天澄清「千问拉平后很好」⇒ 已撤回，见常量注释。）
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
     * ## 12-08 由 28 降到 18（分母换成活跃帧后）
     *
     * 28 这个值当年是为了挡**短段的静音垫**：跨度口径下，4~8 字的对话句里开头静音垫
     * 占比极大，读数能掉到 2.4 字/秒（12-08 实测播客男声 5 字段跨度 7.35、12 字段 6.59，
     * 中间却夹着 2.01），于是宁可只学长句。
     *
     * 分母换成 [SpeedSamplingAudioProcessor.activeSeconds]（只算出声帧）后，静音垫根本
     * 不进分母，短段的读数回归正常。12-08 实测同一批 wav：
     *
     * | 门槛 | 若初 | 夏舒 | 班主 | 佩兰 | 播客男声 |
     * |---|---|---|---|---|---|
     * | ≥28 | 105段 6.5 | 26段 5.5 | 16段 5.1 | 20段 6.0 | **3段** 4.3 |
     * | ≥18 | 166段 6.5 | 35段 5.4 | 27段 5.1 | 30段 6.0 | **6段** 4.1 |
     *
     * 读数几乎不变（差异在 ±0.1 内），但样本数翻倍；对白多的角色（播客男声、古风侠女、
     * 晓晓OHD）从「攒不出样本」变成「学得动」。再往下降（10 字）不建议：播客男声 10 字段
     * 标准差 2.41，噪声盖过信号。
     *
     * 历史：12-06 定 20，12-07 提到 28（当时 20~30 字档标准差 0.43 是虚高重灾区）。
     * 那次统计的偏差源正是跨度口径的静音垫，换成活跃帧后前提不再成立。
     */
    private const val MIN_MEASURE_CHARS = 18

    /**
     * 一次测量最少要有的语音时长（秒）。太短的段占比噪声大，同样不学。
     * 与 [MIN_MEASURE_CHARS] 双门槛：字数或时长任一不达标都不学。
     */
    private const val MIN_MEASURE_SECONDS = 1.5f

    /**
     * ⚠️ 以下 12-06 的论证已被 12-08 口径变更取代（纯语速 → 跨度语速，中心 5.0 → 4.95），
     * 仅作历史，勿据它改回 5.0。现行数值与论证见下一个注释块。
     *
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
     *
     * ## 12-08 口径变更：入库语速从「纯语速」改为「跨度语速」，中心 5.0 → 4.95（跨度口径）→ 5.10（活跃帧口径定案）
     *
     * ### 为什么换口径（真机实测，`/sdcard/DSH Go/音频样本` 650 段精确归属）
     *
     * 用户 12-08 逐音色报听感，把「跨度节奏」这一列当成了尺子：
     *
     * | 音色 | 每标点真静音 | 纯语速 | 跨度语速 | 用户听感 |
     * |---|---|---|---|---|
     * | 本悦读 班主 | 246ms | 4.45 | 4.75 | 正好 |
     * | 本悦读 夏舒 | 243ms | 5.01 | 4.86 | 略慢一点 |
     * | 本悦读 佩兰 | 391ms | 5.16 | 4.98 | 正好 |
     * | 微软 云希OHD | 506ms | 6.76 | 4.57 | 有点慢 |
     * | 千问 若初 | 144ms | 6.65 | 5.98 | 太快 |
     *
     * 听感排序完全跟**跨度**走，跟纯语速排序冲突（班主纯语速最低 4.45 却「正好」；
     * 云希纯语速最高 6.76 却「偏慢」）。原因是纯语速把「标点数 × 系数」的估算停顿
     * 扣掉了：气口短的音色扣得准，气口长的音色（OHD 每标点 500ms、是班主的 2 倍）
     * 纯语速被系统性抬高 ⇒ 被判「偏快」再压慢 ⇒ 越压越慢（云希压 0.899 后跨度只剩 4.11）。
     *
     * 所以入库值改用 `chars ÷ voicedSeconds`（首末跨度，不扣任何停顿），
     * 判据与听感同一个量纲，**不再需要任何按音色/插件的豁免名单**。
     *
     * ### 4.95 与 4.80~5.10 的来源
     *
     * 从上表反推：4.75、4.98 属「正好」，4.86 已「略慢」，5.33（若初现被压后）已「太快」
     * ⇒ 中心 4.95、带 4.80~5.10（下沿紧、上沿更紧，因为用户对「快」更敏感）。
     * ⚠️ 上面这两个数是**跨度口径**下的；分母最终换成活跃帧后又微调到 5.10 / 4.95~5.25，
     * 见 [TARGET_CHARS_PER_SEC] 处的第二段注释。
     * 12-06 的 5.0 是纯语速口径的旧值，口径换了必须一起换，否则等于整体再压 4%。
     *
     * 极端量程：3.46 字/秒的会被加速 1.39 倍、7.2 的被压到 0.71 倍，仍在 Sonic 舒适区。
     */

    /**
     * ⚠️ 12-08 第二次口径变更：分母再换成**活跃帧总时长**后，读数比跨度口径系统性高约 3%
     * （实测若初 5.94→6.45、夏舒 4.75→5.35、班主 4.55→5.09），中心随之从 4.95 微调到 5.10：
     * 用户标定的「正好」点是 班主 5.09 / 佩兰 6.01 / 夏舒 5.35（活跃帧口径），
     * 4.95 是老口径下的数字，直接套用新口径等于整体再慢 3%。
     * 带宽保持同一相对比例 0.970 / 1.030 ⇒ 目标 5.10 时 = 4.95 ~ 5.25。
     *
     * ⚠️ 本常量**只是 [targetProvider] 未注入时的兜底默认**。运行时真实目标是设置项
     * `SystemTtsConfig.speedTargetCharsPerSec`。两处都是 **5.0**（同源，改一处必须
     * 同时改另一处）；此前兜底 5.10 / 设置项 5.0 各自为政，线上带宽因此是 4.85 ~ 5.15，
     * 引用带宽数字时按「目标 × 比例」换算即可，不要再抄旧的 4.95~5.25。
     *
     * ## 12-22 试过 5.8 / 5.5 / 5.35，最终被用户否掉，回到 5.0
     *
     * 起因：用户报「豆包官方插件拉平后比正常语速还慢，每次都得手动调」。豆包实测
     * 施加 0.874（压 12.6%），阅音吧 1.036（几乎不动）——我据此先抬到 5.8（按库里
     * 377 个发音人的中位 5.91），被否：「以前我按 5.0 走了那么久，现在改为 5.8 你不觉得
     * 有问题吗？5.5 速度就已经够快了」；改 5.5、再改 5.35，用户最终仍选 5.0，理由是
     * **不能因为一个插件（豆包）慢就把全局调快**，其他插件本来就有的快有的慢有的合适。
     *
     * 数据支持他这个判断（12-22 各插件学到的语速中位）：
     * 豆包 6.24（n=130）、讯飞配音 6.01、腾讯弹幕 6.01、微软翻译 5.86、火山翻译 5.65、
     * 阅音吧 5.63、纳米 5.48、剪映 5.42。豆包是全库最快的那个、离 5.0 最远，
     * 所以同一把尺子下它被压得最狠（18%），其他在 8~15%。**这是拉平的正常结果，
     * 不是目标值错了**；要单独照顾豆包，只能给它自己加插件语速（乘在拉平之后），
     * 不能抬全局——抬了就是把所有原本合适的音色一起调快（这正是被否掉的做法）。
     */
    private const val TARGET_CHARS_PER_SEC = 5.0f

    /** 目标语速可调区间：低于 3 太拖沓，高于 8 人耳已跟不上且 Sonic 失真明显 */
    private const val MIN_TARGET = 3.0f
    private const val MAX_TARGET = 8.0f

    /**
     * 死区（舒适带）：以 [targetCharsPerSec] 为中心，上下各留一段不动的区间。
     *
     * 带内一律按原速播（增益 1.0）；只有超出带子才朝边界轻拉一把。
     *
     * **现行带宽 = 目标 × 0.970 ~ × 1.030**（不是绝对值，随「语速统一到」滑动）。
     * 目标默认 5.0 字/秒 ⇒ 带 = 4.85 ~ 5.15。
     *
     * 历史沿革（**旧值一律勿再引用**）：12-06 是 0.9~1.2、12-07 收到 0.96~1.08、
     * 12-08 口径换成活跃帧语速后重新标定为现在的 0.970/1.030，并同步把夹幅放宽到 0.75~1.45
     * （旧夹幅 0.85~1.30 两头都够不着）；12-09 试收 0.90 当天撤回，仍为 0.75。
     */
    private const val BAND_LO_RATIO = 0.970f  // 下沿 = 目标 × 0.970（目标 5.0 时 4.85）
    private const val BAND_HI_RATIO = 1.030f  // 上沿 = 目标 × 1.030（目标 5.0 时 5.15）

    /**
     * 死区增益的夹幅（避免重压/猛拉产生 Sonic 金属感、吞字）。
     *
     * ## 压慢一侧：保持 0.75（12-09 曾试收 0.90，当天被用户否掉并撤回）
     *
     * 12-09 用户先说「我是对拉平效果不满意，有些拉太慢了」，我据此把下限从 0.75 收到 0.90
     * （最多压 10%）。**随后用户澄清：他吐槽的是个别音色，千问恰恰是拉平的正面样板**——
     * 原话「千问原来很快，现在拉平之后速度很好，根治的很好」。
     * 千问（沐阳 7.07）正是撞 0.75 下限、被砍 25% 到 5.30 的那一档；收到 0.90 会把它放回 6.36，
     * 等于把用户满意的效果否掉。**故 0.75 保持不变，撤回收紧。**
     *
     * 结论（别再重复这个错误）：**下限夹幅不是「太慢」的根因**。0~25% 的压缩对
     * 「原生特别快」的音色是正收益（他们本来就需要狠压）；真正听着慢的是**停顿占比高**的音色
     * （艾米丽 33.5% / 云晓 21.5% / 佩兰 15.1% vs 千问 6.9%），那种慢来自引擎的标点停顿，
     * 缩放是等比改变、比例不变 ⇒ 变速这条路治不了，只能手调该配置语速或换音色。
     *
     * ## 提快一侧：保持 1.45（用户没反馈过「慢的音色被拉太快」）
     *
     * 历史：12-06 是 0.85~1.30；12-07 放宽到 0.75~1.45（千问约 6.7 需 0.80、
     * 悦读听川约 3.9 需 1.24，旧夹幅两头都够不着）。Sonic 在 0.75~1.45 内属轻度。
     */
    private const val GAIN_SLOW_LIMIT = 0.75f
    private const val GAIN_FAST_LIMIT = 1.45f

    /**
     * 拉平强度系数。
     *
     * **现行值 1.0（12-08 起）**：口径已从「纯语速」换成「跨度语速」，偏差不再被
     * 「气口多」放大，偏离幅度本身就小了（千问 5.98→5.10 只需 0.85 倍），
     * 且用户 12-08 明确要求「千问太快，肯定要改」⇒ 需要全强度才够得着。
     *
     * 施加的最终增益 = `1 + (死区目标增益 - 1) × 本系数`。
     * 1.0 = 全强度；0.5 = 只拉一半；0 = 完全不拉、全部保留原速。
     *
     * ## 以下 12-07 的「减半」论证仅作历史（纯语速口径下成立，口径已换，勿再据此改回 0.5）
     *
     * 用户 12-07 听完三章的原话：「阳光甜妹拉的过慢，旁白女声拉的过快」。
     * 我先后试过错的方向（改目标中心、收窄死区），用户当场指出
     * 「等于把提出的两个声音修改都变得更偏了」——**收窄死区只会让偏慢的更快、偏快的更慢**。
     *
     * 真正的共同根因是**拉得过头**，不是目标值不对：
     *
     * | 音色 | 原速 | 全强度出口 | 减半出口 |
     * |------|------|-----------|---------|
     * | 旁白女声（嫌快） | 3.97 | 4.80（**+21%**） | **4.38（+10%）** |
     * | 阳光甜妹（嫌慢） | 6.30 | 5.40（**-14%**） | **5.85（-7%）** |
     *
     * 一个 +21%、一个 -14%，都在往用户不适的方向用力；减半后两个抱怨同时减半。
     * 这与本类最初的设计意图一致（「尽量保留各发音人原本语速」「绝不重压」），
     * 当时的全强度实现反而背离了它。
     *
     * ⚠️ 别把这条读成「目标中心永远不能动」。12-07 之所以调中心没用，是因为当时
     * **两个抱怨方向相反**（一个嫌快、一个嫌慢），任何单一中心都必然让一边更糟；
     * 12-22 的抱怨是**单向**的（豆包等一批都嫌慢），往上抬中心正是顺着抱怨方向，
     * 与这条教训不冲突。判据是「抱怨有没有相反方向」，不是「中心碰不得」。
     *
     * ## 为什么不直接调小死区带宽或目标中心
     *
     * 带宽/中心影响的是「朝哪个方向拉」，强度影响的是「拉多少」。
     * 用户的两个抱怨方向相反（一个嫌快、一个嫌慢），**任何单一中心值都不可能同时满足**——
     * 把中心调低会让旁白女声好转但阳光甜妹更慢；调高则反过来。
     * 只有降低强度能同时缓解两头。
     */
    private const val FLATTEN_STRENGTH = 1.0f
    // 12-22 定稿（**强度保持 1.0，别再往下调**）：
    // 用户当天的标准是「所有音色拉完后都要落在 4.85~5.15，太快太慢都不能容忍」。
    // 半分强度只能把 6.24 拉到 5.70，**仍在带外** —— 治「拉过头」不能靠减强度，
    // 那等于让所有没进带的音色继续跑在带外。
    //
    // 「拉过头」的真实成因是**估计值偏**，不是强度大：单次测量相对误差中位 3.8%、
    // P90 12.5%（377 个音色里 163 个只有 1~4 个样本）。gain = 目标/估计，
    // 估计高 15% ⇒ 实际速度就低 15%，这才是「豆包格外慢」的来源。
    // 12-22 已改为从源头治：①样本不足时按 [applyTier] 分档施加（12-23 起，不再完全不施加）；
    // ②[FULL_LEARN_SAMPLES] 10→5（12-23），冷战期更快测准；③试听链也在学，配角色时就标定。
    // 12-07 那次「减半后两个抱怨同时减半」是纯语速口径下的现象，别据此再改这个值。

    /**
     * 前多少段全学（每段都测），快速把发音人语速测准。
     * 12-22 由 5 提到 10，12-23 又回到 5：分档施加后第一段就会开始调，
     * 没必要把冷战期拖到 10 段（用户反馈「要好几句才调整」受不了）。
     */
    private const val FULL_LEARN_SAMPLES = 5

    /**
     * 达到这么多个样本后按 [FLATTEN_STRENGTH] 拉满；少于这个数按 [applyTier] 分档施加。
     *
     * 12-22 曾规定「样本 < 3 完全不施加」，12-23 用户反馈「没办法接受语速调的太慢，
     * 要出来好几句才能调整」——本机学习表 385 个音色里 98 个学习次数 <3，这些音色
     * 一直按原速播、偏慢的一直慢着。现改为：1 个样本拉一半、2 个样本拉 3/4、≥3 拉满。
     * 依据仍是单次测量误差中位 3.8%、P90 12.5%：第一档只给半强度，测偏时也不至于拉反太多。
     */
    private const val MIN_SAMPLES_TO_APPLY = 3

    /**
     * 样本不足 [MIN_SAMPLES_TO_APPLY] 时的施加档位（12-23 新增）。
     * 1 → 0.5、2 → 0.75、≥3 → 1；count=0（异常数据）→ 0，保持原速。
     * 只缩「偏离 1.0 的幅度」，带内增益 1.0 映射后仍是 1.0。
     */
    private fun applyTier(count: Int): Float = when {
        count >= MIN_SAMPLES_TO_APPLY -> 1f
        count == 2 -> 0.75f
        count == 1 -> 0.5f
        else -> 0f
    }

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
     *   当分母（`cps = 字数 ÷ 活跃帧秒`，见 [record]），**根本不扣停顿**，
     *   于是 0.24→0.273 对入库语速零影响。7 事实上只剩「顺带清掉历史数据」的作用，
     *   别再拿它当「系数与样本口径耦合」的证据。
     * - **8** = 语速判据改为**跨度语速**（12-08 d3b3b0a2）：同插件基准与拉平增益的
     *   分母换了，旧样本的语义与新判据不同，必须重学。
     * - **9** = 分母改成**活跃帧总时长**（12-08 be8f80c7，门槛 28→18、中心 5.00→5.10），
     *   这是真正改变样本口径的一次：旧值把气口与静音垫算进分母，系统性偏低。
     *
     * ⚠️ 踩过的坑：12-07 只改系数没升版本，靠「升 5」顺带解决；
     * 12-08 的 6→7 则属**理由失效但无害**（见上）。真正的规律是：
     * **凡是改了「分子或分母的定义」，就必须升版本**；只改常量系数而未改口径则不必。
     */
    private const val SCHEMA_VERSION = 9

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
     * 标点停顿补偿系数（秒/标点）——**插件级属性，各插件不同，不可统一**。
     *
     * ## 为什么必须分插件（12-07 深夜用户两次纠正）
     *
     * ① 我先想把默认值统一从 0.18 提到 0.30 来"修正系统性偏小"，用户质疑
     *    「你是要不同的插件声音停顿时长都要一样吗」——**统一就是错的**，
     *    停顿风格由插件合成引擎决定，各引擎句读长短本就不同。
     * ② 随后我又把实测数据称为"弱数据"、主张保留 0.18。用户指出
     *    「你不是新分析的把这个停顿推翻了吗」——**这次是我错**：
     *    0.18 的原始依据是「悦读 0.24 与千问 0.12 的中间值」（见 git 1c84a097），
     *    **对讯飞/火山/豆包没有任何测量，是零样本取中**。
     *    用「零样本的中间值」否决「24 段实测」，逻辑上站不住。
     *
     * ## 三组数据与可靠性（务必分清）
     *
     * **A. 受控对照实验（最硬）**：同文本只改标点密度，由段间时长差反推：
     * - 悦读 readin = 0.24、千问 qianwen = 0.12。**这两个值不动。**
     *
     * **B. 实测反推（本轮新增）**：检验法＝「系数正确 ⇒ 同音色内语速与标点密度无关」。
     * 必须**先剔除音色间均值差异**再算残差相关，否则插件内音色差异会掩盖标点效应
     * （我第一次没剔除，得出"讯飞最优 0.00"的错误结论）。
     *
     * | 插件 | 段数 | 音色数 | 最优系数 | |r| | 置信度 |
     * |------|------|--------|---------|-----|--------|
     * | 讯飞 peiyin | 24 | 5 | **0.30** | 0.013 | **高**（样本最足、拟合最好）|
     * | 千问 qianwen | 12 | 2 | 0.51 | 0.021 | 中（但 A 组 0.12 优先）|
     * | 悦读 readin | 10 | 2 | 0.39 | 0.037 | 中（但 A 组 0.24 优先）|
     * | 火山 translate | 8 | 2 | **0.21** | 0.052 | 低 |
     * | 豆包 doubao | 8 | **1** | 0.06 | 0.233 | **极低（单音色，剔除均值后无意义）** |
     *
     * **C. 零样本取中（最弱）**：原 0.18 —— 只是 0.24 与 0.12 的平均，无任何测量依据。
     *
     * **D. 音频实测（12-07 深夜新增，直接量 PCM）**：380 个真实 wav / 2717 秒，
     * 逐帧 20ms RMS 找停顿。**严格只取首尾有声帧之间的停顿**（排除 TTS 自带的首尾静音垫
     * ——首静音中位 100ms、尾静音中位 260ms，那部分不是标点造成的，混进去会把系数算大一倍）：
     * 句中标点停顿合计 **440.9 秒 / 1618 个标点 = 每标点 273ms**。
     *
     * ⚠️ 首次统计犯的错（用户指出「段间符号的停顿时间，你统计的有误」）：
     * 一开始把首尾静音垫也当停顿，得出 260ms、17% 之类的数，与系数口径对不上。
     * 修正后 273ms 才是与「从语音时长里扣 marks×coef」同口径的值。
     * 对照：0.12→120ms、0.18→180ms、0.21→210ms、0.24→240ms、0.30→300ms。
     * **273ms 说明 0.18 明显偏小、0.30 最接近**，与 B 组给讯飞 0.30 的结论一致。
     *
     * ## 本轮处置（12-07 深夜第二版）
     * - readin 0.24 / qianwen 0.12：**A 组受控实验优先，保持**
     * - 讯飞 → 0.30（B 组高置信 + D 组实测 273ms 佐证）**保持**
     * - 火山 → 0.21（B 组低置信）**保持**
     * - **默认 0.24 → 0.273**（12-08 定案）。D 组 380 个 wav 直接量出的每标点
     *   273ms 是**唯一有物理依据**的值，此前取 0.24 是「留安全余量」的主观折扣，
     *   没有测量支撑。现在直接顶到实测值：既不再折扣，也不再逐插件追标定。
     *
     * ## 为什么不再逐插件、逐音色标定（12-08 用户定案：「默认一个停顿值」）
     *
     * 用真实日志（66 条 speed learn）验证：同一批样本换用 0.12~0.30 任一条数，
     * 算出的纯语速极差只有 **9~13%**，而**同一音色逐段语速的自然标准差就有 10%**
     * ——系数选错造成的影响不超过语音本身换气、重音带来的抖动。
     * 也就是说，继续为每个插件/音色标定，是在噪声里划刻度。
     *
     * 上表的特例（readin 0.24 / qianwen 0.12 / peiyin 0.30 / translate 0.21）
     * **全部保留**：它们是已完成的实验结论（A 组受控、B 组充分采样），
     * 删掉等于丢弃已验证的信息；但**不再为任何新插件做标定**，
     * 新插件一律吃本常量。判据见 [pauseSecondsPerMark]。
     *
     * ⚠️ 这是「插件级」属性不是发音人级。只用于**测量补偿**（从语音时长里扣停顿
     * 得纯语速），不改变实际播放——播放时的停顿仍是插件自己的。
     */
    private const val DEFAULT_PAUSE_PER_MARK = 0.273f

    /** 讯飞配音：12-07 深夜实测反推 0.30（24 段/5 音色，|r|=0.013，本轮置信度最高的一组）。 */
    private const val PAUSE_XUNFEI = 0.30f

    /** 火山 translate：实测反推 0.21（仅 8 段/2 音色，置信度低，但优于零样本的 0.18）。 */
    private const val PAUSE_VOLC = 0.21f

    /**
     * 停顿系数自学习的最少原始样本数（该插件全部音色合计）。
     *
     * 差分拟合的每个方程含一个 Δmarks 项，样本少时噪声主导。
     * 12 条 = 一个音色攒满 [MAX_SAMPLE_BUFFER] 的样本量，
     * 或 3~4 个音色各 3~4 条。达到后才允许覆盖先验常量。
     */
    private const val PAUSE_LEARN_MIN_SAMPLES = 12

    /**
     * 自学习结果的合理区间（秒/标点）。解落在此区间外视为噪声，回退先验。
     *
     * 下限 0.02：低于它等于「标点不停顿」，与实测（千问 0.12 已是已知最小）矛盾。
     * 上限 0.60：高于它等于「每个标点停半秒以上」，会把正常句子扣成负时长。
     * 区间留得足够宽，是为了让真实差异（0.12~0.30）能自由进化，只挡住明显异常。
     */
    private const val PAUSE_LEARN_MIN = 0.02f
    private const val PAUSE_LEARN_MAX = 0.60f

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
     * 短段累加器：发音人 key → 未凑够 [MIN_MEASURE_CHARS] 的累积量。
     *
     * 见 [recordMeasured] 的「短段累积」段。对话角色（主角中位 6 字）靠它才能学到语速：
     * 82 段里只有 8% 够 28 字，累加后几乎每 5 段就能产出一个样本。
     * 只在内存、不落盘（重启重攒，只少一个样本，不影响正确性）。
     */
    private val accumulators = mutableMapOf<String, ShortSegmentAccumulator>()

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
         * 这是把「文本属性」误当成「发音人属性」。
         * ===== 12-09 复核订正 =====
         * 上面的论证只到「v4 想把标点影响扣掉」为止；**最终代码没有走扣停顿这条路**——
         * 12-08 起改用「活跃帧总时长」当分母（见 SpeedSamplingAudioProcessor.activeSeconds），
         * 气口、静音垫、标点停顿天然都不计入，于是不必再按标点数估扣。
         * 现在 [pauseSecondsPerMark] 只喂诊断日志，**对入库语速零行为影响**。
         * 别再照旧注释以为「样本是扣过停顿的纯语速」。
         */
        val samples: List<Float>,
        /** 最后更新时间戳 */
        val updatedAt: Long,
        /** 展示名 */
        val displayName: String,
        /**
         * 原始测量三元组（12-07 深夜新增，供**停顿系数自学习**用）。
         *
         * 每个元素 = (有效字数, 原始语音时长秒, 标点数)。与 [samples] 并列保存：
         * - [samples] 是**扣完停顿后**的纯语速，用于拉平（快、直接可用）
         * - 本字段是**未扣停顿**的原始量，用于反解该插件的真实停顿系数
         *
         * 为什么必须存原始量：停顿系数一旦写死成常量，插件换引擎/更新后就过时。
         * 存下 (chars, voiced, marks) 后，可用最小二乘拟合
         * `voiced ≈ chars/真语速 + marks×停顿系数` 解出系数，随朗读自动进化。
         * 只存 [samples] 是反解不出来的——分母被扣过了，信息已丢失。
         *
         * 与 [samples] 等长、同步滚动（都受 [MAX_SAMPLE_BUFFER] 限制）。
         * v5 之前的旧数据没有这个字段 ⇒ 走 schema 升级重学路径。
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
     * 一条原始测量：字数、语音时长（含句中标点停顿）、标点数。
     *
     * 三个量都是**未做任何停顿补偿**的实测值，是自学习停顿系数的唯一依据。
     */
    data class RawSample(
        val chars: Int,
        val voicedSeconds: Float,
        val pauseMarks: Int,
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
     * 死区控制律：给一个「实测字/秒」，算应施加的拉平增益（12-06 三审）。
     * - 带内 [lo, hi]（中心 × [BAND_LO_RATIO] ~ × [BAND_HI_RATIO]）→ 1.0，原速不动；
     * - 高于 hi → 压到 hi（增益 = hi/rate，夹在 [GAIN_SLOW_LIMIT, 1.0]）；
     * - 低于 lo → 提到 lo（增益 = lo/rate，夹在 [1.0, GAIN_FAST_LIMIT]）。
     *
     * 算出目标增益后按 [FLATTEN_STRENGTH] 缩放（**现行 1.0 = 拉满，直接拉到带宽边界**）。
     * 用户 12-22 的要求是「拉完必须落在带内」，半分强度到不了带；「拉过头」改由
     * 样本门槛与学习速度治理，见常量注释。
     */
    private fun deadBandGain(rateCps: Float): Float {
        if (rateCps <= 0f) return 1f
        val center = targetCharsPerSec()
        val lo = center * BAND_LO_RATIO
        val hi = center * BAND_HI_RATIO
        val raw = when {
            rateCps > hi -> (hi / rateCps).coerceIn(GAIN_SLOW_LIMIT, 1f)
            rateCps < lo -> (lo / rateCps).coerceIn(1f, GAIN_FAST_LIMIT)
            else -> 1f
        }
        // 强度衰减：把「偏离 1.0 的幅度」按 FLATTEN_STRENGTH 缩回。
        // 1.0 永远映射回 1.0（带内不动的语义不变），只影响带外的拉动幅度。
        return 1f + (raw - 1f) * FLATTEN_STRENGTH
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
     * （12-08 曾按名单豁免微软 OHD/HD 家族，口径换成跨度语速后该名单已删除：
     *  气口长的音色在新口径下自己就落在带内，不需要任何按名字打补丁的逻辑。）
     *
     * 未学过且拿不到插件基准（冷启动）时，退回同插件均值先验 → 用户总调节。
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
        val pluginCps = coherentPluginCps(pluginId)
        val effectiveCps = pluginCps ?: stat?.charsPerSec?.takeIf { it > 0f }
        if (effectiveCps == null || effectiveCps <= 0f) {
            // 该发音人没学过、同插件也没有可用的兄弟读数：不猜，按原始语速播。
            return SpeedInfo(key, user, false)
        }
        var flatten = deadBandGain(effectiveCps)
        // 12-23：样本不足 3 个不再完全不施加（用户受不了「要好几句才调整」），
        // 改为分档：1 个样本拉一半、2 个样本拉 3/4、≥3 拉满。
        if (stat != null && stat.count < MIN_SAMPLES_TO_APPLY) {
            flatten = 1f + (flatten - 1f) * applyTier(stat.count)
            return SpeedInfo(key, flatten * user, true)
        }
        // 12-07 复核修正：pluginCps 来自**别人的**读数且插件内只有它一个样本时，
        // 「插件内一致」这个前提无法验证（单样本极差恒为 0）⇒ 半强度使用。
        // 该发音人自己学过（stat != null）时不衰减：此时 pluginCps 就是它自己的值。
        if (stat == null && pluginSampleCount(pluginId) < 2) {
            flatten = 1f + (flatten - 1f) * PRIOR_DAMP_SINGLE
        }
        return SpeedInfo(key, flatten * user, stat != null)
    }

    /**
     * 该发音人的有效基准纯语速：插件基准优先，逐人次之，都没有返回 null。
     * 插件基准的判定见 [coherentPluginCps]（≥[WARMUP_MIN_SIBLINGS] 个音色；
     * 只有 1 个时无法验证一致性，由 [speedFor] 半强度使用）。
     */
    private fun effectiveCpsFor(pluginId: String, stat: SpeedStat?): Float? {
        val pluginCps = coherentPluginCps(pluginId)
        if (pluginCps != null) return pluginCps
        return stat?.charsPerSec?.takeIf { it > 0f }
    }

    /**
     * 同插件已学音色数（含自己），用于判断插件基准是否经过「极差」校验。
     *
     * 12-22：插件 ID 不进主键了，改按记录的 [SpeedStat.pluginId] 字段分组。
     */
    private fun pluginSampleCount(pluginId: String): Int {
        if (pluginId.isBlank()) return 0
        var n = 0
        for (v in stats().values) {
            if (v.pluginId == pluginId && v.charsPerSec > 0f) n++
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
    private fun coherentPluginCps(pluginId: String): Float? {
        if (pluginId.isBlank()) return null
        val medians = ArrayList<Float>()
        for (v in stats().values) {
            if (v.pluginId != pluginId) continue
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
        if (voicedSeconds < MIN_MEASURE_SECONDS) return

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
        if (chars < MIN_MEASURE_CHARS) {
            val acc = synchronized(lock) {
                val a = accumulators.getOrPut(key) { ShortSegmentAccumulator() }
                a.chars += chars
                a.voicedSeconds += voicedSeconds
                a.pauseMarks += pauseMarks
                a.segments += 1
                if (a.chars >= MIN_MEASURE_CHARS) {
                    accumulators.remove(key)
                    Triple(a.chars, a.voicedSeconds, a.pauseMarks)
                } else null
            }
            if (acc == null) {
                // 还没攒够：本段不产生样本，等下一段继续累加。
                logger.debug {
                    "speed acc: speaker=${displayNameOf(config)} chars=$chars voiced=%.2fs (pending)"
                        .format(voicedSeconds)
                }
                return
            }
            // 攒够了：用累加后的总量算一个样本（口径与单段完全一致）
            logger.debug {
                "speed acc flush: speaker=${displayNameOf(config)} chars=${acc.first} voiced=%.2fs marks=${acc.third}"
                    .format(acc.second)
            }
            return recordSample(key, config, acc.first, acc.second, acc.third)
        }
        // 长段（≥门槛）：单段直接算一个样本。
        return recordSample(key, config, chars, voicedSeconds, pauseMarks)
    }

    /**
     * 用一个 (字数, 语音时长, 标点数) 三元组算「纯语速」并入库。
     *
     * 单段长句和「多个短段累加后的总量」都走这里，保证两条路径**口径完全一致**
     * （这是累加方案能成立的前提：累加出的样本与单段长句的样本必须可直接比较）。
     */
    private fun recordSample(
        key: String,
        config: TtsConfiguration,
        chars: Int,
        voicedSeconds: Float,
        pauseMarks: Int,
    ) {
        // 标点停顿补偿只用于**诊断日志**（标点数 × 插件系数），不再参与入库语速。
        // 下限保护：不能把时长扣成负数或过小。
        val pauseSec = (pauseMarks * pauseSecondsPerMark(SpeakerKeys.pluginIdOf(config)))
            .coerceAtMost(voicedSeconds - 0.5f)
        val pureVoiced = (voicedSeconds - pauseSec).coerceAtLeast(0.5f)
        // 12-08 口径：voicedSeconds 已是**活跃帧总时长**（不含气口与静音垫，见
        // SpeedSamplingAudioProcessor.activeSeconds），入库语速 = 字数 ÷ 该时长，
        // 不再扣任何按标点估算的停顿。见 [TARGET_CHARS_PER_SEC] 的实测论证。
        val cps = chars / voicedSeconds.coerceAtLeast(0.5f)
        val pureCps = chars / pureVoiced
        // 物理合理区间外的测量直接丢弃（多为音频异常/静音识别失败）
        if (cps < 1.0f || cps > 20f) {
            logger.debug { "speed measure out of range: cps=$cps chars=$chars dur=$voicedSeconds pause=$pauseSec" }
            return
        }
        // 诊断行：排障时能直接从日志核对「测到多少 / 施加多少倍率」。
        // `cps=` 是入库值（活跃帧语速：字数 ÷ 活跃帧总时长，见 SpeedSamplingAudioProcessor）；
        // `active=` 就是那个分母（12-22 前这条日志把它错标成 `span=`，会让人以为是首尾跨度）。
        // `pause=`/`pure=` 是旧纯语速口径的诊断值，不参与入库。
        logger.debug {
            "speed learn: speaker=${displayNameOf(config)} cps=%.2f chars=%d active=%.2fs pause=%.2fs pure=%.2fs"
                .format(cps, chars, voicedSeconds, pauseSec, pureVoiced)
        }
        // 旧口径值单独打一条，方便与 12-08 之前的历史数据对照。
        logger.debug {
            "speed learn pure: speaker=${displayNameOf(config)} pureCps=%.2f chars=%d pure=%.2fs"
                .format(pureCps, chars, pureVoiced)
        }
        // 同时存原始三元组：停顿系数自学习要靠它反解（见 SpeedStat.rawSamples 注释）。
        recordLocked(
            key = key,
            charsPerSec = cps,
            displayName = displayNameOf(config),
            raw = RawSample(chars = chars, voicedSeconds = voicedSeconds, pauseMarks = pauseMarks),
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
        var voicedSeconds: Float = 0f
        var pauseMarks: Int = 0
        var segments: Int = 0
    }

    /**
     * 该发音人所属插件的标点停顿系数（秒/标点）——**先验 + 自进化**。
     *
     * ## 取值的三层顺序（用户 12-07 深夜定的设计）
     *
     * 1. **有学习数据 ⇒ 用数据拟合出来的值**（自进化，优先级最高）
     * 2. **没数据但有先验 ⇒ 用先验常量**（受控实验 > 实测反推 > 零样本默认）
     * 3. **都没有 ⇒ 默认 0.18**
     *
     * 用户原话：「如果原来有数据就在上面自进化，如果原来没有，就让他自己重新推断设立，
     * 或者可以先给他设一个固定的停顿值，然后让他自己自进化」。
     *
     * ## 为什么必须自进化（常量方案的死穴）
     *
     * 常量无论标定得多好，都是「当前这批数据的最优值」：插件换引擎、更新版本、
     * 用户换音色组合后立刻过时，且**永远不会自己修正**——只能等我重新打包。
     * 而停顿系数是**每段都在用的测量参数**，错了会让「纯语速」系统性偏移，
     * 进而让拉平增益整片偏掉（本次「旁白女声被拉过快」就有这个成分）。
     *
     * ## 拟合方法（最小二乘，一元线性）
     *
     * 对同插件每个已学音色的 [SpeedStat.rawSamples] 建模：
     * `voiced = chars / cps + marks × coef`
     * 其中 `cps` 是该音色的纯语速（未知但同音色内恒定）。
     *
     * 关键技巧：**消掉 cps 这个未知量**——同一音色内任取两条样本相减，
     * cps 项被抵消，只剩 `Δvoiced = Δmarks × coef`。于是对每个音色内部做差分，
     * 再用最小二乘解出唯一的 coef：
     * `coef = Σ(Δmarks·Δvoiced) / Σ(Δmarks²)`
     *
     * 这样不需要知道任何音色的真实语速，也不需要多音色——**单音色内部就能拟合**，
     * 正好解决了「豆包只有 1 个音色无法反推」的老问题。
     *
     * ## 生效条件（防噪声）
     * - 该插件累计原始样本 ≥ [PAUSE_LEARN_MIN_SAMPLES] 条
     * - 标点数有明显差异（Δmarks 全为 0 时方程无解，直接回退先验）
     * - 解出的系数必须落在 [PAUSE_LEARN_MIN, PAUSE_LEARN_MAX] 内，否则视为噪声回退先验
     *
     * 拟合结果每次读取时现算（样本最多 12 条/音色，插件内音色数有限，开销可忽略），
     * 不落盘——避免多一份需要维护状态、也不会出现「拟合值与样本不一致」的脏数据。
     */
    private fun pauseSecondsPerMark(pluginId: String): Float {
        if (pluginId.isBlank()) return DEFAULT_PAUSE_PER_MARK
        // ⚠️ 自学习**暂时禁用**（12-07 深夜实测证伪，详见 [fittedPauseForPlugin] 注释）。
        // 曾写成 `fittedPauseForPlugin(pluginId)?.let { return it }`，
        // 但用本会话真实数据验证：讯飞拟合 1.572、千问 1.334、悦读 1.357，
        // 而受控实验真值是 0.24/0.12——错得离谱，会把正确的先验覆盖成垃圾值。
        // 在找到可靠的拟合方法之前，一律走下面的先验常量。原始数据仍在照常存储
        // （SpeedStat.rawSamples），等以后有对照实验数据或更好算法时可直接启用。
        // 第 2/3 层：无数据 ⇒ 先验常量（可靠度从高到低）
        return when {
            // A 组：受控对照实验标定（同文本只改标点、段间时长差反推）——最硬。
            pluginId.startsWith("readin.") -> 0.24f
            pluginId.startsWith("qianwen.") -> 0.12f
            // B 组：本轮实测反推（剔除音色均值后的残差相关）。样本量与置信度见常量注释。
            // 这两个值优于原来「零样本取中」的 0.18——0.18 只是 0.24 与 0.12 的平均，
            // 对讯飞/火山没有任何测量依据（用户 12-07 深夜指出该逻辑站不住）。
            pluginId.startsWith("peiyin.") -> PAUSE_XUNFEI
            pluginId.startsWith("translate.") -> PAUSE_VOLC
            // 豆包等未标定插件：用 [DEFAULT_PAUSE_PER_MARK]（12-08 由 0.24 提到 0.273，
            // 依据是 380 个 wav 直接量出的每标点 273ms，见该常量注释的 D 组）。
            //
            // ⚠️ 12-08 定案：**新插件不再标定**，一律吃本默认值。
            // 上面四个特例是已完成的实验结论，保留；但任何新插件都不要再走
            // 「B 组反推」那条路——该方法在共线数据（如 readin 的字数与标点 r=0.925、
            // 条件数 94）下 |r|=0 的解不唯一，同一批数据复现时
            // qianwen 得到 0.33、readin 得到 0.50，与受控实验真值 0.12/0.24 差 3~4 倍。
            // 只有 A 组受控实验（同文本只改标点）能分离出唯一解。
            else -> DEFAULT_PAUSE_PER_MARK
        }
    }

    /**
     * ⚠️ **已被实测证伪，当前未被调用，保留仅供以后研究**（12-07 深夜）。
     *
     * ## 当初的设计
     * 对同插件各音色的 [SpeedStat.rawSamples] 做音色内差分，消掉未知语速，
     * 再最小二乘解 `Δvoiced = Δmarks × coef`，期望从日常朗读自动学出停顿系数。
     *
     * ## 为什么失败（本会话真实数据验证，三种方法都不行）
     *
     * | 方法 | 讯飞 | 千问 | 悦读 | 受控实验真值 |
     * |------|------|------|------|-------------|
     * | 音色内差分 | 1.572 | 1.334 | 1.357 | 0.24 / 0.12 |
     * | 二元最小二乘 | 0.399 | 0.433 | 0.052 | 同上 |
     * | 跨音色一致性扫描 | 0.02 | 0.38 | 0.42 | 同上 |
     *
     * **根因：日常朗读的标点密度跨度太窄，统计上分不开「语速差异」与「停顿差异」。**
     * 实测同音色内标点密度只落在 0.04~0.16 的窄带：
     * 佩兰 0.118~0.161、阳光甜妹 0.077~0.122、千问若初 0.037~0.057、千问沐阳 0.065~0.104。
     * 而情绪起伏、句长、语义停顿对时长的影响**比标点效应还大**，噪声完全盖过信号。
     *
     * 结论：**停顿系数只能靠受控对照实验标定**（同一段文本只改标点密度，对比时长），
     * 即 12-07 那次做出 0.24/0.12 的方法。日常朗读数据再多也标不出来。
     *
     * 保留本函数与 [SpeedStat.rawSamples] 存储的原因：等以后能自动发起对照实验
     * （用同一文本调 TTS 合成两遍）时，原始数据与拟合框架都现成。
     * ⚠️ **在找到可靠方法前不要接回 [pauseSecondsPerMark]**——接回去会让它
     * 用错误值覆盖正确的先验常量。
     */
    @Suppress("unused")
    private fun fittedPauseForPlugin(pluginId: String): Float? {
        val all = synchronized(lock) { stats() }
        // 收集该插件下所有音色的原始样本
        val perVoice = ArrayList<List<RawSample>>()
        for (stat in all.values) {
            // 12-22：插件 ID 已不在主键里，按记录的 pluginId 字段分组
            if (stat.pluginId != pluginId) continue
            if (stat.rawSamples.size >= 2) perVoice.add(stat.rawSamples)
        }
        if (perVoice.isEmpty()) return null
        val total = perVoice.sumOf { it.size }
        if (total < PAUSE_LEARN_MIN_SAMPLES) return null

        // 音色内差分：同音色任取两条相减，cps 项抵消 ⇒ Δvoiced = Δmarks × coef
        var num = 0.0
        var den = 0.0
        for (samples in perVoice) {
            for (i in 1 until samples.size) {
                val dMarks = (samples[i].pauseMarks - samples[i - 1].pauseMarks).toDouble()
                val dVoiced = (samples[i].voicedSeconds - samples[i - 1].voicedSeconds).toDouble()
                if (dMarks == 0.0) continue
                num += dMarks * dVoiced
                den += dMarks * dMarks
            }
        }
        if (den <= 1e-6) return null
        val coef = (num / den).toFloat()
        // 解不合理（负值/过大/过小）说明差分里噪声主导，回退先验
        if (coef.isNaN() || coef < PAUSE_LEARN_MIN || coef > PAUSE_LEARN_MAX) {
            logger.debug {
                "pause fit rejected: plugin=$pluginId coef=%.3f samples=$total (fallback to prior)"
                    .format(coef)
            }
            return null
        }
        logger.debug {
            "pause fit: plugin=$pluginId coef=%.3f samples=$total voices=${perVoice.size}"
                .format(coef)
        }
        return coef
    }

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

    /** 某个发音人当前的拉平增益（死区控制律，倍率，不含用户总调节）；未学过返回 null */
    fun flattenGainFor(config: TtsConfiguration?): Float? {
        if (config == null) return null
        val key = speakerKey(config)
        val cps = effectiveCpsFor(SpeakerKeys.pluginIdOf(config), stats()[key]) ?: return null
        return deadBandGain(cps)
    }

    /** 某个发音人已学语速（字/秒，插件基准优先），供设置页/调试展示 */
    fun measuredCharsPerSec(config: TtsConfiguration?): Float? {
        if (config == null) return null
        val key = speakerKey(config)
        return effectiveCpsFor(SpeakerKeys.pluginIdOf(config), stats()[key])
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
            // 原始三元组与 samples 同步滚动（等长），供停顿系数自学习反解用。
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
            // 插件 ID 降级成 [SpeedStat.pluginId] 字段（供同插件基准分组，见 [coherentPluginCps]）。
            // 不升 SCHEMA_VERSION：升版会整表作废重学。
            val speakerKeyOfRecord = SpeakerKeys.voiceOfAny(rawKey)
            val pluginIdOfRecord = obj.optString("_插件", "")
                .ifBlank { SpeakerKeys.pluginIdOfAny(rawKey) }
            // 样本 = 活跃帧语速（字数 ÷ 活跃帧时长，**不扣**标点停顿；12-09 复核订正旧注释）。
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
            // v5：原始三元组 [字数, 语音时长秒, 标点数]，供停顿系数自学习。
            // 旧文件（v4 及更早）没有这个字段 ⇒ 解析为空列表，
            // 此时自学习无数据可用，自动回退到先验常量（不影响拉平本身）。
            val raw = ArrayList<RawSample>()
            obj.optJSONArray("原始样本")?.let { ra ->
                for (i in 0 until ra.length()) {
                    val trio = ra.optJSONArray(i) ?: continue
                    val ch = trio.optInt(0, 0)
                    val vo = trio.optDouble(1, 0.0).toFloat()
                    val mk = trio.optInt(2, 0)
                    if (ch > 0 && vo > 0f) raw.add(RawSample(ch, vo, mk))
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
                    // ⚠️ 12-09 复核修：这里原写「纯语速(已扣标点停顿)」，但 12-08 起
                    // 入库语速 = 字数 ÷ **活跃帧总时长**（见 [record] 里 cps 的注释），
                    // 早就不扣任何按标点估算的停顿了。照旧写会让人按 json 排查时读错口径。
                    put("口径", "活跃帧语速(不扣停顿：字数÷活跃帧时长)")
                    // 原始三元组（自学习停顿系数用）：[字数, 语音时长秒, 标点数]。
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
                            })
                        }
                    })
                    put("最后更新", timeFormat.format(Date(stat.updatedAt)))
                    // 内部 key＝音色标识（12-22 起不含插件 ID），用于重启后重建 speakerKey 映射
                    put("_内部key", key)
                    // 插件 ID 只作参考/分组（同插件基准见 coherentPluginCps），空值不写
                    if (stat.pluginId.isNotBlank()) put("_插件", stat.pluginId)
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
