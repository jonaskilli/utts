package com.github.jing332.tts_server_android.compose.systts

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandIn
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkOut
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.filled.CheckBoxOutlineBlank
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChangedIgnoreConsumed
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.text.HtmlCompat
import com.github.jing332.tts_server_android.compose.theme.isAppInDarkTheme
import com.github.jing332.tts_server_android.compose.theme.AppShapes
import com.github.jing332.common.LogEntry
import com.github.jing332.common.LogLevel
import com.github.jing332.common.toLogLevelChar
import com.github.jing332.compose.ComposeExtensions.toAnnotatedString
import com.github.jing332.tts_server_android.R
import com.github.jing332.tts_server_android.SysttsLogger
import com.github.jing332.tts_server_android.compose.systts.role.softContainerColor
// 11-13 晚：章首日志底色与书籍框/角色标签同款绿（用户令「还是那个书籍框那个填充率」）
import com.github.jing332.tts_server_android.compose.systts.role.softFillBarColor
import com.github.jing332.tts_server_android.compose.theme.softFillColor
import com.github.jing332.tts_server_android.compose.theme.softStructureColor
import com.github.jing332.tts_server_android.compose.theme.logLevelColor
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.sin

// ===== 12-08：渲染热路径上的正则提成文件级常量 =====
//
// 背景（用户实报「重启后进日志页空白几秒」→ 修完后用户令「日志要全部显示」）：
// 日志页从「只读尾部 1500 行」改成**整份文件都读**（见 TtsLogViewModel.readLogLines），
// 条目数随之从 ~1500 涨到最多 ~4 万。而这些剥标签正则原本写在**函数体里**
// （`message.replace(Regex("<[^>]*>"), "")`），Kotlin 的 `Regex(pattern)` 每次都
// `Pattern.compile`、**没有编译缓存**，且它们跑在每条日志的渲染/归组路径上（本文件 19 处）。
// 本机实测单次重新编译 `Regex("<[^>]*>")` = 0.018 ms：
//   · 1500 条 × 4 次 ≈ 40 ms（够用，所以以前没暴露）
//   · 6000 条 × 4 次 ≈ 160 ms
//   · 4 万条 × 4 次 ≈ 2.9 s ← 扩窗口后必然爆
// 提成常量后只编译一次（实测 sub 一次 0.0006 ms，快 30 倍）。
// ⚠️ 语义零变化：只是把 `Regex(...)` 换成等价常量，不改任何匹配串。
private val RE_HTML_TAG = Regex("<[^>]*>")
private val RE_BR_CI = Regex("<br", RegexOption.IGNORE_CASE)
private val RE_BOLD = Regex("<b>([\\s\\S]*?)</b>")


// SystemTtsService 拼接次级信息所用哨兵色，此处按主题重映射
// ===================== 日志字号阶梯 =====================
// 沿革：11-11 早先为「省一屏高度」整体收过一档（正文 14→13、辅助 12→11），
// 用户随后实报「日志字号太小了，除了吸顶区都恢复为以前的字号吧」——现恢复原值。
//
// 恢复时**不能只把两个常量改大**：原来的分组比现在细。
// 收档时把三种字号都并进了两个常量，其中：
//   · 裸行原 13sp  ┐ 收档时同归 LOG_BODY_SIZE(13)
//   · 正文/主行原 14sp ┘
// 若直接把 LOG_BODY_SIZE 改成 14，裸行也会跟着变大——那不是恢复，是又改了一次
//（10-11 用户对裸行有过明确口径：「12 还是小，提到 13，与成员行/主行前缀同档」）。
// 故按原样拆回三档：
private val LOG_HEAD_SIZE = 14.sp   // 正文 / 请求主行（原 14sp，收档时被压到 13）
private val LOG_BODY_SIZE = 13.sp   // 裸行 / 成员行 / 前缀 / 声音信息（原本就是 13sp，未变）
private val LOG_AUX_SIZE = 12.sp    // 时间 / 状态（原 12sp，收档时被压到 11）

// ⚠️ 恢复时踩过的坑，写下来免得后人重犯：
// 收档前 "13sp" 这一个数值同时被**前缀**、**声音信息**、**裸行**、**成员行**四处使用，
// 而 "12sp" 只被**时间**、**状态**使用。收档把两者并成了一个 LOG_AUX_SIZE(11)，
// 于是恢复时若直接把 LOG_AUX_SIZE 改回 13，会把"时间/状态"这档也一起改大（它们原本是 12）；
// 若只改回 12，前缀/声音信息又会变小（它们原本是 13）。
// 正确做法就是现在这样拆成三档：HEAD 14 / BODY 13 / AUX 12，各回各的原值。
private val LOG_RAW_TEXT_SIZE = 12.sp

private val MetaColorSentinel = Color(0xFFFF00FF)       // 获取成功前缀 → 石板灰

/**
 * 「连时间上下文都推不出书章」的行（整份日志一条带书章的行都没有）的排序哨兵。
 *
 * ## 沿革（三段，别再翻回去）
 * ① 11-28 上午：书章皆空的行用 `ifBlank { fallbackBook/fallbackChapter }` 塞回**全局回落章**
 *   （= 全量日志里最后一条带书章的行）⇒ 那个章凭空拿到章 rank 0、整块被顶到页首
 *   （用户实报「书章日志整块跑到最前」）。
 * ② 11-28 下午：改成「书章皆空一律沉底」。修掉了顶到页首，但**判据放得太宽**——
 *   它把「正文性质、只是落盘时丢了上下文」的行也一起沉了。真机 11-28 晚上实锤三条：
 *   `17:48:39.758 Synthesize Interrupted`（紧跟第34章段17的成功行 8ms）、
 *   `18:11:08.553 Synthesize Interrupted`（紧跟第35章段19的成功行 8ms）、
 *   `18:21:01.624 使用兜底发音人`（夹在第35章段103 的预合成失败与请求行之间）。
 *   这三条本来就在正文中间，被压到页面最底部，用户实报「又是没放对位置的日志」。
 * ③ 现在：**先按时间就近继承书章**（见 build 里 `inheritBook/inheritChapter`），
 *   只有整份日志都推不出书章时才落到本哨兵。哨兵的含义因此收窄成「真的无处可归」。
 *
 * 取值必须**大于任何真实书 rank**（bookSeq 从 0 递增，多本书也只有个位数）
 * ⇒ 这类行沉到列表末尾，不占正文位置；组内仍按 `time` 升序。
 * 用 Int.MAX_VALUE/2 而不是 MAX_VALUE：后续若有人对 rank 做 +1 运算不会溢出。
 */
private const val SYSTEM_ROW_BOOK_RANK = Int.MAX_VALUE / 2

/**
 * 11-30（需求 2）：同段重复合成的**合并时间窗**（秒）。
 *
 * 同一段（同书+同章+同段号+同音色+同正文）在窗内被重复提交，日志页合并成一张卡；
 * 超出窗视为**另一次操作**（例：一小时后回头重听这一段），各留各的卡——
 * 合并它等于抹掉真实历史，用户之后要查「这段什么时候又被合成过」就查不到了。
 *
 * 取 300 秒的依据：重提/重试链的最长跨度都在窗内——看门狗 180 秒、
 * 批预算 120 秒、单笔合成超时 350 秒上限；而真机实测同一段的三次提交间隔
 * 为 3~9 秒（system_tts.log 11:37:39/42/48）。
 */
private const val SAME_SEG_MERGE_WINDOW_SEC = 300

/**
 * 11-13 取消标记（灰丸档，用户选定）：服务端在一次合成被跳段/停止打断时，
 * 往该请求行下发一条以此开头的子行。与失败明确区分——取消是用户主动操作，
 * 标灰不标红。用方头括号包裹避免与正文撞词。
 */
internal const val CANCEL_MARKER = "〖已取消〗"
private val VoiceMetaSentinel = Color(0xFF00FFFF)       // 发音人信息 → 雾紫
private val RoleChipSentinel = Color(0xFF0F0F0F)        // 角色名小牌 → 靛蓝牌字色（10-14 用户令）
private val PluginChipSentinel = Color(0xFF0E0E0E)      // 插件名小牌 → 灰青牌字色

// 排版实验 1008（用户 10-08 拍板「撤吧，灰」）：请求行"请求音频："前缀撤级别绿——
// 每卡必有、信息量为零的词占最显眼色正好反了（9-13 去彩色化同方向），改中性灰，
// 与时间行同档；黄警/红错的对比度由此上来。字号分层保留（前缀 13sp）
private val RequestPrefixColorLight = Color(0xFF79747E)
private val RequestPrefixColorDark = Color(0xFF938F99)

// 把命中哨兵色的段落整体换成目标色，让"请求音频"正文(纯绿)与
// 获取成功前缀(石板灰)/发音人信息(雾紫)/角色牌(靛蓝)/插件牌(灰青)层次分明但不抢眼
private fun AnnotatedString.remapMetaColor(
    metaColor: Color,
    voiceColor: Color,
    roleChipColor: Color,
    pluginChipColor: Color,
): AnnotatedString {
    if (spanStyles.none {
            it.item.color == MetaColorSentinel || it.item.color == VoiceMetaSentinel ||
                    it.item.color == RoleChipSentinel || it.item.color == PluginChipSentinel
        }) return this
    return buildAnnotatedString {
        append(this@remapMetaColor.text)
        spanStyles.forEach { r ->
            val newColor = when (r.item.color) {
                MetaColorSentinel -> metaColor
                VoiceMetaSentinel -> voiceColor
                RoleChipSentinel -> roleChipColor
                PluginChipSentinel -> pluginChipColor
                else -> r.item.color
            }
            addStyle(
                r.item.copy(color = newColor),
                r.start,
                r.end
            )
            // 角色名（10-12 三改，用户令「声音行的角色名，干脆换颜色处理吧，不然它总是跟
            // 其他文字对齐不了」）：**撤掉圆角丸与底色 span**，回到纯字色。
            // 10-14 用户令「不能加粗」：Medium 字重与 HTML <b> 一并撤（服务端已同步去 <b>），
            // 角色名=普通字重 + 靛蓝→纯绿（见 roleChipColor），区分度全靠颜色。
            // 演进：10-11 做成直角底 span → 又改成真圆角丸（RoleNamePill）→ 10-12 用户否掉。
            // 根因是「丸」作为独立 Box/Text 与后随文字只能靠 alignByBaseline 硬凑，
            // 内衬一进一出就对不齐；纯字色是同一条 Text 里的 span，天然同基线。
            // ⚠️ 别再改回丸：用户已连续两版不满意，本条为终稿口径。
        }
    }
}

/**
 * 日志归组模型（10-06 全链卡改版，10-10 行流改版）。渲染单位从"逐条日志"升级为归组项：
 * - Group：一次请求管线。head="请求音频"主行（configId≠0，MDC 只在请求行携带）；
 *   members=结果子行(indent>0)/插件过程行/卡打开期间的其他主行(重试/备用)。
 *   收组条件：SUCCESS 结果、主行 ERROR（失败终点）、下一请求开组。
 *   朗读规则日志不进组（10-10 用户令）：一律落裸行——原「卡外悬置→下一张卡做前置区」
 *   在搜索/筛选的收窄列表里等不到开卡，是「勾了朗读规则搜不到」的根因。
 *   10-10 行流改版：渲染不再画卡（容器全撤），归组仅用于①头行药丸推导（重试/切备用/
 *   失败状态从 members 推）②搜索跳转落整组 ③多选整组勾选。
 * - Bare：与请求挨不上的条目——插件/规则散条、系统消息、头部被级别筛掉的孤儿子行。
 * - Header：日期签，每天第一条上方出现一次。
 *
 * 纯函数、确定性；TtsLogScreen 与 LogScreen 共用同一实例（搜索跳转要用条目→列表项
 * 映射）。转发器日志无 configId/indent/插件标记，全部落裸行、零影响。
 */
internal class LogGroups(
    val items: List<Item>,
    val entryToList: IntArray,
    /**
     * ⚠️ **渲染必须用这一份，不能用外面传进来的原始 list**（11-15 二合一真正的根因）。
     *
     * build() 内部先跑 `regroupByReqId(input)` 做稳定重排（把同一 reqId 的行聚到一起），
     * 之后所有 `Item.head` / `members` / `Bare.index` 记的都是**重排后的下标**。
     * 但调用方（TtsLogScreen）传进来的是**原始顺序**的 list，渲染处 `list[item.head]`
     * 拿原始表按下标去取 ⇒ 只要重排真的发生了（并发/交错落盘时），下标整体错位，
     * 就会出现「两条请求挤进一张卡、第二条被画成绿字成员、成功丸张冠李戴」。
     * 早已聚好（重排是恒等变换）时下标一致，所以这个 bug 是**偶发**的。
     */
    val entries: List<LogEntry> = emptyList(),
    // 以失败收场的组头行下标（10-10 行级丸配套）：请求行本身是 INFO，失败丸「失败」的
    // 依据是「该组以失败收场」——ERROR 子行/主行收卡时由 build 记入
    val failedHeads: Set<Int> = emptySet(),
    // 11-11 吸顶区用：本批日志里「最早出现的书」及其章（书条/章条不再进列表流，
    // 改由 TtsLogScreen 吸顶渲染——用户令「书名和章节名一直置顶」）。
    // 空串=该批日志没有书章（老规则/单语音），吸顶整块不显示。
    val pinnedBook: String = "",
    val pinnedChapter: String = "",
    val pinnedChapterCount: Int = 0,
    val pinnedBookCount: Int = 0,
    /** 本份日志里出现过的不同书数（筛选书只在 ≥2 本时有意义）。 */
    val bookTotal: Int = 0,
    // 11-11「吸顶区跟随滚动」：每个**列表项下标** → 该项所属的 (书, 章)。
    // 用户令「全部日志我划到哪就显示哪本书的信息」——吸顶区不再是"最新一条"，
    // 而是"当前视口首项所属"。
    //   · 建表时机：build() 里逐项扫一遍，遇到带书章的条目就更新「当前书章」并记下；
    //   · 无书章的项沿用上一个值（同一本书里连续都是同书同章，无需重复算）；
    //   · 表首（还没遇到过任何书章）为空串对。
    // 用 IntArray 存两次查表的代价太高，这里直接用两个 String 数组，
    // 尺寸 = items.size，与 entryToList 同级开销。
    private val itemBook: Array<String> = emptyArray(),
    private val itemChapter: Array<String> = emptyArray(),
) {
    /** 取某个列表项所属的书/章（11-11 吸顶跟随用）；越界或未建表时返回空串对 */
    fun bookChapterAt(itemIndex: Int): Pair<String, String> =
        if (itemIndex in itemBook.indices && itemIndex < itemChapter.size)
            itemBook[itemIndex] to itemChapter[itemIndex]
        else "" to ""

    /**
     * 11-13 深夜（用户最终口径，替代之前两版）：
     * 「我的意思就是说它显示的是某一章章节名的日志的时候才加底色，其他任何情况下都不加底色」
     *
     * 判据＝**这条日志自己的正文**是不是章节名，与前后日志无关：
     *     正文 == 该行的 chapterTitle  →  加底色
     *
     * 为什么这个等式成立（不是猜，两头都核对过）：
     *   · 规则侧 `getChapterTitleIfHeading()`（朗读规则 v1.7.5 第 2787-2789 行）这样认章名：
     *       /^第[0-9〇零一二三四五六七八九十百千万]+[章节回卷]/
     *       /^(序章|楔子|序言|引子|尾声|终章|后记|番外)/
     *     命中就把**这一段原样**当章名返回，所以章名段的「正文」与「chapterTitle」逐字相同；
     *   · 普通正文段的 chapterTitle 是「它属于哪一章」，与正文完全不同。
     *   真机日志核对：「第1章 实施绑架」「第2章 这种东西…」「第3章 她的链子来了！」三条
     *   正文==章名；「月黑风高。」「付雪梨默默咽了口口水。」等正文≠章名，全部判对。
     *
     * 好处：不另写正则。以后规则改进（新增章名形态），日志页自动跟着对，两边不会打架。
     * 非常规章名（序章/楔子/尾声/番外）规则本来就会返回章名，自然也加底色。
     *
     * @param text 该行被朗读的正文（JSON 已去 HTML 标签）
     * @param chapterTitle 该行的章名（规则透传，空串=旧规则/未定位）
     */
    fun isChapterTitleLog(text: String, chapterTitle: String): Boolean {
        if (chapterTitle.isBlank()) return false
        if (text.isBlank()) return false
        return text.trim() == chapterTitle.trim()
    }

    sealed class Item {
        class Header(val date: String) : Item()
        class Bare(val index: Int) : Item()

        // 书籍条（11-10 用户令「日志分小说、然后还要分章节」 / 方案 A）：
        // 换书处插一条，列出书名与本书条目数；点击可切书（只切日志查看范围）
        class BookBar(val book: String, val count: Int) : Item()

        // 章节签：跨章处插一条，列出章名与本章条数；点击跳到本章首条。
        // anchorEntry = 本章第一条的**条目下标**（不是列表项下标）——跳转时经
        // LogGroups.listItemFor 换算成列表位置，不必在渲染层反查。
        class ChapterBar(
            val book: String,
            val chapter: String,
            val anchorEntry: Int,
            val count: Int,
        ) : Item()

        // 一次请求管线的归组（10-10 行流改版：渲染层不再画卡，只保留归组供
        // 搜索跳转/多选粒度/头行药丸推导用）。head=「请求音频」主行；
        // members=结果子行(indent>0)/插件过程行/其他主行(重试/备用/失败)。
        // 收组条件与旧卡一致：SUCCESS 结果、主行 ERROR（失败终点）、下一请求开组。
        // absorbError=被本组吸收的源错误条目下标（10-11 老版式定稿）：源错误条目含
        // 请求全文，失败时以它为主体渲染（胶囊源错误/英文红/正文红粗/发音人不红），
        // 请求主行正文不再重复显示——同一次失败一条说完
        class Group(
            val head: Int,
            val members: List<Int>,
            val absorbError: Int = -1,
            // 本组内发生过的重试次数（10-12 用户令「重试和失败是紧密联系的，别单独占一行」）：
            // 重试行不再落成独立行，改在组头行灯位后挂一枚「重试N」小丸；
            // 组已收卡时挂到刚收的那张组上（见 build 里 retry 分支）
            val retryCount: Int = 0,
            /**
             * 11-15 用户令（两轮合并后的定稿口径）：
             * 第一轮「如果真的有这种请求音频半途而废的，还显示在日志里面，右上角还什么都没有，
             * 感觉都不知道这是啥」→ 要有个丸；
             * 第二轮「**不想要被误标**，你可以显示请求中，然后他的结果是取消或者是成功，
             * 或者是怎么样？」→ 丸只报**当前状态**，不做任何"它大概是被掐了"的猜测。
             *
             * 所以本字段＝「本组至今没有任何结局行」，无论它是真的在途、还是被掐掉后
             * 永远等不到结局，一律如实显示「请求中」；成功/失败/取消行到达后随归组自动换丸。
             */
            val pending: Boolean = false,
            /**
             * 11-30（用户实报「显示三张成功我还以为都成功了还显示3次」）：
             * 本卡代表**同一段合成过几次**（合并后的笔数；1 = 没合并）。
             *
             * 背景：同一段被重复提交时，此前一笔一张卡 ⇒ 三张「成功」；
             * 现在合并成一张，状态取最后一次结果，笔数用**灰字「合成 N 次」**交代
             * （见 build 里的合并段、以及组头 FlowRow 里的渲染）。
             *
             * ⚠️ 与 [retryCount] 不是一回事：
             *   · retryCount = 同一次请求内部引擎重试了几轮（「重试N」丸）；
             *   · dupCount   = 这段被**重复提交**了几笔（多张卡合并而来）。
             * 两者可以同时出现（重提 + 每笔内部又重试过）。
             */
            val dupCount: Int = 1,
            /**
             * ===== 12-01 00:2x：本卡是**后台预热**（用户令「只要请求就要有卡」的另一半）=====
             *
             * 用户 21:36 场实拍：段 16/17/18 的卡「成功」、段 11 还在「请求中」，看着像乱序。
             * 真相是那三张是**预热卡**（`isPreload=true`）、段 11 是播放卡——
             * 两类请求混在同一列里，时间天生不单调。既然定了「只要请求就要有卡」，
             * 那么卡必须**自报身份**：预热卡挂一枚灰字「预热」，用户一眼就能把
             * 「后台备货的进度」和「我正在听的那一段」分开，不会再读成段序错乱。
             *
             * ⚠️ 与状态丸分层：丸只表达结果（成功/失败/请求中），身份与笔数都是
             * 「这张卡是什么/做了几次」的过程量，一律走灰字（与 [dupCount] 同一层）。
             */
            val isPreload: Boolean = false,
            /**
             * 12-08：本组内发生过「切兜底发音人」（「使用兜底发音人：A → B」那条过程行）。
             * 放在**参数表末尾**是刻意的：本类有若干处按位置传参
             * （如 `Item.Group(g.head, g.members, g.absorbError, g.retryCount, g.pending)`），
             * 插在中间会让 `g.pending` 静默绑到新字段上——同为 Boolean，编译不报错，最坑。
             */
            val standby: Boolean = false,
        ) : Item()
    }

    // 条目下标 → 列表项下标（搜索跳转/滚动定位用）；越界或未入组时兜底直用条目下标
    fun listItemFor(entryIndex: Int): Int =
        if (entryIndex in entryToList.indices && entryToList[entryIndex] >= 0) entryToList[entryIndex]
        else entryIndex

    /**
     * 11-28（用户实报「搜索正文后点回原位回不到原位」）：**按条目反查列表项下标**。
     *
     * ## 为什么必须用这个，不能再用 `listItemFor(原始下标)`
     * `entryToList` 与 [items] 都是在 `LogGroups.build` **内部**按最终列表建立的，
     * 而那个最终列表经过两道重排：
     *   ① `sortedInput`：按「书→章→段」正文序排序；
     *   ② `regroupByReqId`：把同一 reqId 的行聚拢（并整组丢弃取消的请求）。
     * 调用方手里的下标（`displayLogs.indexOfFirst{...}`）属于**重排前**的空间，
     * 拿它去查 `entryToList` 必然错位——日志里只要同时存在多个 reqId（几乎必然），
     * 就会滚到别的卡上。
     *
     * ## 反查策略（逐级降级，尽量不落空）
     *   1. 按 LogEntry 相等找同一条（最准）；
     *   2. 找不到（该行被取消组丢弃等）⇒ 退回**同 reqId 的首条**，
     *      落到那张卡上比完全不动更有用；
     *   3. 再找不到 ⇒ -1，调用方自行决定提示。
     */
    fun itemForEntry(entry: LogEntry): Int {
        entries.indexOfFirst { it == entry }
            .takeIf { it >= 0 }
            ?.let { return listItemFor(it) }
        val rid = entry.reqId
        if (rid.isNotEmpty()) {
            entries.indexOfFirst { it.reqId == rid }
                .takeIf { it >= 0 }
                ?.let { return listItemFor(it) }
        }
        return -1
    }

    fun entriesOf(item: Item): List<Int> = when (item) {
        is Item.Header -> emptyList()
        // 书条/章节签是纯装饰性分隔头，不带可复制条目（多选/复制不把它们算进去）
        is Item.BookBar -> emptyList()
        is Item.ChapterBar -> emptyList()
        is Item.Bare -> listOf(item.index)
        // ⚠️ 吸收条必须算进本组（10-12 用户实报「有些信息无法复制了」）：absorbError 是
        // 失败全文条（真因 + 正文 + 发音人信息），10-11 起由组头代画、**不进 members**——
        // 于是组的勾选集合（原 head+members）拿不到它，勾上整组复制/搜索定位都少了真因那一行。
        is Item.Group -> listOf(item.head) + item.members +
            listOfNotNull(item.absorbError.takeIf { it >= 0 })
    }

    companion object {
        /**
         * 11-13 归属修复（用户实报「爷爷，卡上挂着别人 0.9s/50.7KB」）：
         * 并发时两笔请求的日志按时间交错落盘——REQ_A、REQ_B、SUCCESS_A、SUCCESS_B，
         * 分组按顺序跑，SUCCESS_A 就挂到 B 的卡上、SUCCESS_B 因卡已关掉成孤立裸行。
         *
         * 修法取最小侵入：按请求实例 id 做一次**稳定重排**——把同一 reqId 的所有行
         * 聚到该请求首次出现的位置，组内保持原始先后（请求行必是首条）。重排后
         * 分组逻辑照旧按顺序跑就能正确配对，不必重写整台状态机。
         * 无 reqId 的行（旧日志、插件行、规则行、系统消息）各自归位到原下标，
         * 相对顺序保持不变；已有顺序即为最优时该函数是恒等变换。
         */
        private fun regroupByReqId(list: List<LogEntry>): List<LogEntry> {
            if (list.isEmpty()) return list
            if (list.none { it.reqId.isNotEmpty() }) return list
            // 每个 reqId 的首条下标 + 其成员（保持原顺序）
            val firstAt = LinkedHashMap<String, Int>()
            val buckets = HashMap<String, MutableList<LogEntry>>()
            list.forEachIndexed { i, e ->
                if (e.reqId.isEmpty()) return@forEachIndexed
                firstAt.getOrPut(e.reqId) { i }
                buckets.getOrPut(e.reqId) { ArrayList() }.add(e)
            }
            // 已经是「同一请求的各行聚在一起」的常见情形：跳过重排，避免无谓开销。
            //
            // ⚠️ 11-13 晚修（用户图证实报「两条一模一样的日志，第一个没获取成功，第二个成功了」）：
            // 旧判据是「窗口 idx..idx+n+8 内能数到 n 条就算排好」，它**放过了交叉排布**——
            // 并发两笔同毫秒开卡时落盘顺序是 REQ_A、REQ_B、SUCCESS_A、SUCCESS_B，
            // A 的成员确实都在自己 idx 后 8 条窗口里（数得到 2 条），于是判成"无需重排"，
            // 函数恒等返回，分组仍按交叉顺序跑：B 开卡把 A 的卡挤关，SUCCESS_A 挂到 B 上，
            // SUCCESS_B 到时 head=-1 只能落成孤立裸行（真机 system_tts.log 18:43:41.643
            // 两笔同毫秒 + 18:43:43.110/.557 两条成功行就是这一幕）。
            //
            // 新判据＝**只看请求 id 的游程**：按顺序扫过带 reqId 的行，同一个 id 必须只出现
            // 在一段连续游程里（A A A B B B 合法；A B A B 就要重排）。
            // ⚠️ 不能要求「下标严格连续」：规则日志/插件日志/系统消息这些**无 reqId 的行**
            // 天然夹在请求与结果之间（真机里大量存在），严格连续会把它们全判成需重排，
            // 继而每次 build 都跑一遍重排、并把那些行挪到结果之后——既费工又打乱阅读顺序。
            // 无 reqId 的行对重排透明，这里直接忽略。
            var needReorder = false
            run {
                val seenIds = HashSet<String>()
                var lastId = ""
                for (e in list) {
                    if (e.reqId.isEmpty()) continue
                    if (e.reqId != lastId) {
                        if (!seenIds.add(e.reqId)) { needReorder = true; break }
                        lastId = e.reqId
                    }
                }
            }
            if (!needReorder) return list

            val out = ArrayList<LogEntry>(list.size)
            val emitted = HashSet<String>()
            list.forEachIndexed { i, e ->
                if (e.reqId.isEmpty()) {
                    out.add(e)
                } else if (emitted.add(e.reqId)) {
                    buckets[e.reqId]?.forEach { out.add(it) }
                }
                // 已发过的 reqId 成员跳过（它们已随首条一起输出）
            }
            return out
        }

        /**
         * @param fallbackBook / [fallbackChapter] 列表里没有带书章的条目时的回落值
         *   （11-11：由调用方传"全量日志里最近一条带书章的条目"）。
         *   用户实报「切换章节时有时无」——因为吸顶区只看**过滤后**的列表，
         *   选单本书/切书时主行被滤掉，吸顶区就空掉。加回落可保证只要读过这本书就仍显示。
         * @param chapterOrder **已不参与日志列表排序**（11-22 11:0x 用户定稿「日志一律按
         *   时间顺序」后保留形参以免改调用方签名；章节下拉框等处仍用同一份章序数据）。
         *   历史：11-21 14:2x 曾据此把日志重排成「书→章→段」像翻书，但真机暴露三个
         *   前提全不成立（章序只有当前书 / rank 相同时段号交错 / 书名字符串分块把新书
         *   顶到顶部），详见 build 内部 11-22 11:0x 的注释块。
         */
        fun build(
            input: List<LogEntry>,
            fallbackBook: String = "",
            fallbackChapter: String = "",
            /**
             * 11-15：「请求中」标记只在**列表未被收窄**时启用。
             * 收了窄（搜索 / 级别筛选 / 只看本书本章）时，结果行可能被滤掉，
             * 正常卡片会退化成"看起来没结局"——此时标「请求中」属于误标
             *（被筛掉的失败卡会显示成没结果），比不标更糟。
             */
            markPending: Boolean = true,
            chapterOrder: Map<String, List<String>>? = null,
        ): LogGroups {
            // ===== 11-22 11:0x（用户定稿：**日志一律按时间顺序**）=====
            //
            // ## 用户的四条要求，其实是一个决定
            //   「日志先读的第几章就是第几章」「看的哪本书就是哪本书」
            //   「日志最新也就是底部永远是最新的」「上方显示当前日志的书名和真实章节名」
            // ⇒ 全部指向同一件事：**按事件发生的先后排，不要二次重排。**
            //
            // ## 为什么改为纯时间序（推翻 11-21「按正文顺序排」）
            // 11-21 那版把日志重排成「书→章→段」，本意是让阅读顺序像翻书。
            // 但它建立在三个脆弱前提上，真机上全炸了（用户 10:3x / 10:4x 连续两报）：
            //   ① **章序数据只有当前一本书**（ChapterOrderFile 读 data.json，换书即失效）
            //      ⇒ 旧书的章查不到 rank，全部塌缩成 Int.MAX_VALUE；
            //   ② rank 相同时排序键只剩段号，而每章段号都从 0 开始
            //      ⇒ 两章的段**按段号逐个交错**：22/81 → 23/71 → 23/81 → 24/71…
            //      用户截图里顶部「第2章-第3章-第2章」来回跳就是这个；
            //   ③ 书名字符串当第一排序键 ⇒ 按 Unicode 码点大小分块：
            //      「乖」U+4E56 < 「穿」U+7A7F ⇒ 刚换的新书整块跳到**顶部**，
            //      用户原话「日志不显示在页面最后，反而在顶部」。
            //
            // 这三点都不是「调一下参数」能修好的——共同病根是
            // **用「重建的阅读顺序」覆盖「真实的到达顺序」**。日志的本质是事件流水，
            // 追加顺序就是唯一真相；任何重排都在拿推断替换事实。
            //
            // ## 时间序为什么天然满足全部四条
            //   · 「先读的章在前」：日志按时间追加，先读的先写 ✅
            //   · 「看的哪本书就是哪本书」：每条日志自带书章（SysttsLogger 落盘时写入），
            //     不跨书改动，天然各归各 ✅
            //   · 「最新在底部」：时间递增 ⇒ 最新的一定在最后 ✅
            //   · 「显示真实章节名」：章名取自日志行自身的 chapterTitle（请求级事实，
            //     与 U阅 传的 book_name/chapter_title 同源），不经过章序表猜 ✅
            //
            // ## 保留的东西
            // · `chapterOrder` 参数保留（调用方签名不动）：章节下拉框排序等别处仍在用，
            //   只是日志列表**不再**拿它重排。
            // · `regroupByReqId` 保留：它把同一次请求的多行聚成一张卡，是本页核心版式，
            //   与排序无关；时间序下同 reqId 的行本就相邻，聚组命中率不降。
            // · 输入 `input` 由 TtsLogViewModel.filteredLogs 给出，已是 sortedBy { time }。
            // ===== 11-23 19:5x（用户令，推翻 11-22 11:0x「一律时间序」）：**按正文顺序** =====
            //
            // 用户原话：「希望书籍各段按顺序合成的日志都显示，关键是按正文顺序。
            // 自己跳来跳去导致日志的变化那正常。」⇒ 排序键 = 书 → 章 → 段；
            // 用户自己跳段/跳章造成的先后变化是事实，不做纠正。
            //
            // 11-21 那版正文序为什么炸、这次为什么不会（三条前提逐条换掉）：
            //   ① 旧版章序来自 ChapterOrderFile（只有当前一本书）⇒ 旧书章全部塌成 MAX；
            //      本次章序**从日志自身首见顺序推**（同书内该章第一次出现的位置），
            //      不依赖外部文件，旧书/新书各自有序。
            //   ② 旧版 rank 相同时只按段号排 ⇒ 两章段号都从 0 起、逐段交错；
            //      本次段序按「书+章」分桶取 paraIndex，不同章的段号永不互相比较。
            //   ③ 旧版拿书名字符串当首键 ⇒ 新书按码点大小跳到顶部；
            //      本次书序取**首见顺序**（先读的书在前），新书自然落在后面。
            // 缺段号的行（子行/无段号的规则日志）沿用同章最近一次出现的段号，
            // 于是它们贴着自己的上下文，不会被甩到章首或章尾。
            val sortedAndSess = run {
                val n = input.size
                // n<=1 时无需排序，直接原样返回；此时 reqId→遍号 给空 map 即可。
                // 12-08：本 run 的返回值改成 Pair（列表, reqId→遍号），见下方带出处。
                // ⚠️ 空 map 不会导致合并误判：合并块被 `if (raw.size > 1)` 挡着（12-08 复核指出），
                //    单行永远进不去，也就不可能读到这个空 map。
                if (n <= 1) return@run input to HashMap<String, Int>()
                val bookSeq = HashMap<String, Int>()
                val chapSeq = HashMap<String, Int>()
                val segCarry = HashMap<String, Int>()
                // ===== 11-28（用户实报「朗读规则日志都堆在最末尾，这一点都不符合逻辑」）=====
                //
                // ## 现场
                // 规则日志（speech_rule.log）里段号列**时有时无**：
                //   19:44:59 第9章 段87   ✅ 带段号
                //   19:27:59 第7章 （空）  ❌ 不带段号
                // 不带段号的那些走进 `segCarry[sc] ?: Int.MAX_VALUE` ⇒ 取 MAX ⇒
                // **被排到该章最末尾**。用户读到的就是「不知道哪来的失败日志全堆在后面」。
                //
                // ## 根因
                // `segCarry` 是**正向扫描**的：只记住「已经出现过」的段号。
                // 若某章开头的规则日志出现在该章第一个带段号的行**之前**（非常常见：
                // 姓名分析、书章就绪都在段 0 之前产出），此时 carry 还是空 ⇒ 取 MAX。
                //
                // ## 修法：先预扫一遍，把每章**最早出现的段号**记下来当章首默认值
                // 于是「章首的规则日志」落在 `firstSeg - 1`——紧跟章首、
                // 在第一个真正带段号的行之前，而不是被甩到章尾。
                // 完全不改正向扫描的语义：有 carry 时照旧用 carry（那是更精确的就近位置）。
                // ===== 11-28 晚（用户实报「又是没放对位置的日志」）：无书章行按时间**就近继承** =====
                //
                // ⚠️ **主修点不在这里**：继承已在 `TtsLogViewModel.filteredLogs` 里做完
                // （`inheritMissingBookChapter`）。那两个 build 入口（displayLogs / fullList）
                // 都取自 filteredLogs，所以进到这里的行**基本都已带书章**。
                //
                // 这里保留一份同样的继承只为**防御**：build 是纯函数、有单测与「就地重建」
                // 调用点（locateOriginal 用 fullList），若哪天有人绕过 filteredLogs 直接喂
                // 原始列表（例如测试、或新入口），没有这一步就会退回「无章行乱排/沉底」。
                // 两处口径必须一致：都是「前一条优先，头部行用后一条」。
                //
                // ## 为什么当初无章行会错位（历史，别照旧版改回去）
                // 反例三条（真机 system_tts.log，均无书章、本该在正文中间）：
                //   17:48:39.758 `Synthesize Interrupted` 紧跟第34章段17 的成功行 8ms；
                //   18:11:08.553 `Synthesize Interrupted` 紧跟第35章段19 的成功行 8ms；
                //   18:21:01.624 `使用兜底发音人` 夹在第35章段103 的预合成失败与请求行之间。
                // 上一版把「书+章同时为空」一律当系统行**沉底** ⇒ 这三条被压到页面最底，
                // 用户看到的就是「日志没放对位置」。再上一版则塞进**全局回落章** ⇒
                // 页首的启动行让那一章顶到页首（用户报「书章日志整块跑到最前」）。
                // 沉底与全局回落都是拿**全局**答案填**局部**空缺，必然有一头错。
                //
                // ⚠️ 必须排在下面预扫**之前**：预扫也用继承后的书章建桶，
                // 否则无书章但带段号的行会落进空桶，把该章「最早段号」算歪。
                val inheritBook = arrayOfNulls<String>(n)
                val inheritChapter = arrayOfNulls<String>(n)
                run {
                    // 前向扫描：记住最近一条带书章的行
                    var lBook = ""
                    var lChapter = ""
                    for (i in 0 until n) {
                        val e = input[i]
                        if (e.bookName.isNotBlank()) {
                            lBook = e.bookName
                            lChapter = e.chapterTitle
                        }
                        inheritBook[i] = lBook
                        inheritChapter[i] = lChapter
                    }
                    // 反向补空：前面一条带书章的都没有时，用后面最近的
                    var rBook = ""
                    var rChapter = ""
                    for (i in n - 1 downTo 0) {
                        val e = input[i]
                        if (e.bookName.isNotBlank()) {
                            rBook = e.bookName
                            rChapter = e.chapterTitle
                        }
                        if (inheritBook[i].isNullOrBlank()) {
                            inheritBook[i] = rBook
                            inheritChapter[i] = rChapter
                        }
                    }
                }
                // 「这一行算哪本书哪一章」的唯一口径：自带优先，缺失则用继承值。
                // 计段桶/排序键两处都用它，避免两处各写一套（上一版就是这么写歪的）。
                fun bookOf(i: Int): String =
                    input[i].bookName.ifBlank { inheritBook[i].orEmpty() }

                fun chapterOf(i: Int): String =
                    input[i].chapterTitle.ifBlank { inheritChapter[i].orEmpty() }

                val firstSegOfChapter = HashMap<String, Int>()
                for (i in 0 until n) {
                    val e = input[i]
                    if (e.paraIndex < 0) continue
                    val b = bookOf(i)
                    val c = chapterOf(i)
                    // 书章都推不出（整份日志没有带书章的行）⇒ 不参与章首段号统计
                    if (b.isBlank() && c.isBlank()) continue
                    val key = "$b\u0000$c"
                    val cur = firstSegOfChapter[key]
                    if (cur == null || e.paraIndex < cur) firstSegOfChapter[key] = e.paraIndex
                }
                // ===== 11-30 00:1x（用户截图实锤「段9夹在段5和段6之间」）：同 reqId 的行必须同段号 =====
                //
                // ## 现象
                // 日志页卡片顺序出现 0,1,2,3,4,**8**,5,6,**8**,7,9…（真机 23:15 场 012 章）：
                // 段 8 的卡插到段 4 与段 5 之间；段 20 插到段 18 前、段 29 插进段 20 堆里。
                //
                // ## 根因链（已用真实日志复现）
                // ① 排序在前、regroupByReqId 在后（build 内 sortedInput → regroup）；
                // ② 一次请求的多行里只有请求行带段号，成功行/重试行 paraIndex=-1，
                //    走下面 segCarry 兜底——而 segCarry 按**落盘顺序**累积（落盘本身乱：
                //    0,4,1,1,2,3…），于是这些行被继承成错误段号；
                // ③ 排序把它们排到错误位置 ⇒ 同 reqId 的行被拆散；
                // ④ regroupByReqId 再把整组挪到「首条出现位置」⇒ **整张卡被拽离段位**。
                //
                // ## 修法
                // 排序键优先用「同一 reqId 的段号」：先扫一遍建 reqId→paraIndex，
                // 无段号行先查本表，查不到才退回 segCarry。同 reqId 的全部行排序键一致
                // ⇒ 排序后必然相邻 ⇒ regroup 恒等，卡片再也不会被拽走。
                // 取「首见」而非 min：请求行先落盘且段号最权威；同 reqId 不应出现两个段号。
                val reqSegOf = HashMap<String, Int>()
                for (i in 0 until n) {
                    val e = input[i]
                    if (e.reqId.isEmpty() || e.paraIndex < 0) continue
                    if (!reqSegOf.containsKey(e.reqId)) reqSegOf[e.reqId] = e.paraIndex
                }
                // ===== 12-11（用户实报「段落里每笔合成卡顺序错乱」→「应该再加个段内每笔的顺序」）=====
                //
                // ## 现场（真机 system_tts.log 03:53:55.538，段 5 的两笔）
                //   r4cydnfpfaohh  para=4  paraSeq=n2  「张队长，你家的房子…」   ← 治安员（第 2 笔）
                //   rw1e0opfz26p   para=4  paraSeq=n1  「治安员一听头皮就麻了…」 ← 旁白（第 1 笔）
                // 两笔由并发 worker 同时派出，落盘时间戳**同一毫秒**，且第 2 笔的行下标在前
                //（worker 调度先后，不代表笔序）⇒ 旧键排到「段号」就没了依据，退化成
                // 「同毫秒按落盘下标」 ⇒ 第 2 笔的卡压在第 1 笔上面，用户截图就是这么错的。
                //
                // ## 修法：排序键在「段号」与「时间」之间插一层**段内笔序**
                //   遍 → 书 → 章 → 段 → 笔序 → 时间 → 下标
                // 笔序 paraSeq 是 TextProcessor 分句那一刻打的（只有那里知道一段切成几笔），
                // 随 RequestPayload 一路透传到日志列；并发下时间戳分不开的同段两笔，
                // 只有它是权威的先后依据。
                //
                // ## 取法与 reqSegOf 同源：先建 reqId→笔序
                // 只有请求行带 paraSeq，成功/重试/兜底行该列为空（=0）；若逐行直接读
                // e.paraSeq，同段内同一笔的行会各算各的键，排序把一张卡的行拆开、
                // 再被 regroupByReqId 拽回首条位置（11-30 段号那轮同款坑）。
                // 取「首见非零」：重试/兜底递归原样透传同一笔的 paraSeq，同 reqId 只该有一个。
                val reqPenOf = HashMap<String, Int>()
                for (i in 0 until n) {
                    val e = input[i]
                    if (e.reqId.isEmpty() || e.paraSeq <= 0) continue
                    if (!reqPenOf.containsKey(e.reqId)) reqPenOf[e.reqId] = e.paraSeq
                }
                // ===== 12-07（用户实拍「重读的卡插进上一遍中间」＋「底部看不到最新合成」）=====
                //
                // ## 现场一：重读的卡插进上一遍中间
                // 同一章读两遍（中间清空音频缓存、换发音人重读），第二遍的卡按段号
                // 插进第一遍段4与段5之间。数据层没合并——两张卡 reqId 各自独立——
                // 纯属排序键撞车：键里「第几遍朗读」这个维度不存在。
                //
                // ## 现场二（用户当场追问）：底部看不到刚合成的日志
                // 读 A 书 2~5 章 → 换 B 书 → 清缓存重读 A 书第 2 章：新合成的行被
                // 书名的**首见顺序**塞回 A 书那一块（列表顶部），拉到最底看到的还是
                // B 书的旧日志。只要「书」比「遍」高一层，这个问题必然存在。
                //
                // ## 修法：遍 → 书 → 章 → 段号 → 时间
                // ① 遍按时间先后推进：新一遍整体排在旧一遍之后 ⇒ 底部永远是最新那
                //    一遍（对上用户口径「拉到最底下就是实时日志」）。
                // ② 遍内仍按 书 → 章 → 段 排（11-23 定稿的正文顺序不受影响）。
                // ③ 重读的卡属于新的一遍 ⇒ 不会再插进旧遍的段与段之间。
                //
                // 开新一遍的判据（任一，按时间序扫一遍）：
                //   · 与上一行隔了 3 分钟以上（用户拍板）；
                //   · 回到本遍**已读过**的书章（换书后回来重读 / 重读同一章）；
                //   · 播放请求的段号**比本遍该章已读到的最大段号还小**（段号倒退）：
                //     清缓存后重读、跳回前面已读段，都属于这一条；用「倒退」而不是
                //     「出现过 + 间隔 5 秒」，是因为同段双角色并发时后一笔请求可能
                //     晚于前一笔 5 秒以上，按间隔判会把同一段的第二笔误切成新一遍。
                //   · 12-22 补（用户实报「旧包反复重试纯符号段后，日志卡片乱七八糟」）：
                //     段号倒退还要**确认是回读**才切——同书章下一个不同段号仍低于
                //     本遍已读最大段号（重读 8→9→10，max=84 时 9/10 都 <84）才算；
                //     失败段的重提（下一不同段回到 ≥max，如 65 重提后接 70/72/74）
                //     与本章到头的重提不算，交给同段合并收成一张卡。详见
                //     nextDiffIdxOf 预扫处注释。
                // ⚠️ 预合成行（isPreload）不参与后两条判定、也不记「已读过」：预取会让
                //    下一章的行提前插进时间序，若让它把该章记上，正常连读到那一章时会被
                //    误判成重读、每章都切成新一遍。① 的间隔基线仍用任意行（含预合成）。
                // ⚠️ 同 reqId 的行强制同遍（取首见）：否则排序把一张卡的行拆到两遍、
                //    regroupByReqId 再把整卡拽回首条位置，等于白改（与 11-30 reqSegOf 同理）。
                // 阈值 12-07 用户拍板：3 分钟，仅此一处使用。
                val PASS_LONG_GAP_MS = 3 * 60_000L
                // 行时间→毫秒（现场与落盘同格式，见 SystemTtsService 的 time 生成处）。
                // 12-15：改手写定长解析（parseLogTimeMs）——原先每行一次 LocalDateTime.parse，
                // 上万行时是主线程重建的热点；只做差值比较，UTC 折算不影响结果。
                // 解析失败的行置 MIN_VALUE，不参与间隔判定（也不污染间隔基线）。
                val tsMs = LongArray(n) { i -> parseLogTimeMs(input[i].time) }
                // ===== 12-22：段号倒退的「回读 vs 重提」前瞻表 =====
                //
                // 遍号预扫：input 已按时间排序（TtsLogViewModel.filteredLogs 保证），顺扫即可。
                //
                // ## 现场（system_tts.log 08:04–08:10 第34章）
                // 旧 U阅 对纯符号段「……」(seg65) 反复重新提交（每笔新 reqId，共 11 笔），
                // 时间序夹在 seg 66..92 的正常推进之间：
                //   …64 65 66..69 → 65 → 70..72 → 65 → 72..74 → 65 → 74..92 → 65 ×N
                // 旧判据 `seg < 本遍该章 maxSeg` 每遇一笔重提就切一遍 ⇒ 第34章被切成
                // 6 遍，排序键「遍→书→章→段」把 seg65 整块沉到各遍末尾、穿插在
                // 70/72/74 之间；同段合并键又带遍号（12-08 清缓存重读防合并）⇒
                // 11 张同段卡散落各遍、段号来回跳——用户看到的就是「乱七八糟」。
                //
                // ## 区分「回读」与「重提」
                // · **回读**（清缓存重读 / 跳回前面已读段）：倒退之后播放**从倒退点
                //   重新顺序往下走**——同书章下一个不同段号仍低于本遍已读最大段号
                //   （重读 8 → 9 → 10，max=84 时 9/10 都 <84）⇒ 切新遍。
                // · **重提**（失败段的重试链 / U阅 重新提交同一段）：这一笔是孤立插曲，
                //   播放随即**回到原进度继续往前**——下一个不同段号 ≥ 本遍已读最大
                //   段号（65 重提后接 70/72/74/92）⇒ 不切，交给同段合并收成一张卡，
                //   失败行照旧搬进保留卡成员区，段序不再被打断。
                // · 同书章下一个不同段号取不到（本章到头，只剩这一段在反复重提）或
                //   隔了 3 分钟以上（longGap 自会切）时同样不切——宁可把重提并进本遍，
                //   不凭空多切一遍。
                // ⚠️ 只看非预合成播放行（与切遍其余判据同口径）；预合成/无段号行不参与。
                // 取法与 reqSegOf 同理：同一段的重试链多行同段号，倒查时取**段值**比较。
                val nextDiffIdxOf = IntArray(n) { -1 }
                run {
                    // 书章 → 最近一笔播放行（下标/段号）与再往前一个**不同段号**的行下标
                    val nearIdxOf = HashMap<String, Int>()
                    val nearSegOf = HashMap<String, Int>()
                    val farIdxOf = HashMap<String, Int>()
                    for (i in n - 1 downTo 0) {
                        val e = input[i]
                        if (e.isPreload || e.paraIndex < 0) continue
                        val b = bookOf(i)
                        val c = chapterOf(i)
                        if (b.isBlank() && c.isBlank()) continue
                        val sc = "$b\u0000$c"
                        val near = nearIdxOf[sc]
                        nextDiffIdxOf[i] = if (near == null) -1
                        else if (nearSegOf[sc] != e.paraIndex) near
                        else farIdxOf[sc] ?: -1
                        if (near == null) {
                            nearIdxOf[sc] = i
                            nearSegOf[sc] = e.paraIndex
                        } else if (nearSegOf[sc] != e.paraIndex) {
                            farIdxOf[sc] = near
                            nearIdxOf[sc] = i
                            nearSegOf[sc] = e.paraIndex
                        } else {
                            nearIdxOf[sc] = i
                        }
                    }
                }
                val sessOf = IntArray(n)
                run {
                    var sess = 0
                    var prevMs = Long.MIN_VALUE
                    // 12-07 复核补：上一个**带书章的行**的书章键，用于判「是不是回到了另一章」。
                    // 空串 = 还没有过；系统行不更新它（它们没有「在读哪一章」的语义）。
                    var prevSc = ""
                    // 12-08：上一个带书章的行所属的书，用于判「换书」这个外部边界。
                    var prevBook = ""
                    val seenChapters = HashSet<String>()          // 本遍已读过的书章（只记播放行）
                    val maxSegOf = HashMap<String, Int>()          // 书章 → 本遍已读到的最大段号
                    for (i in 0 until n) {
                        val e = input[i]
                        val b = bookOf(i)
                        val c = chapterOf(i)
                        val ms = tsMs[i]
                        // 无书章的系统行不推进遍号（它们没有「在读哪一章」的语义）
                        if (b.isNotBlank() || c.isNotBlank()) {
                            val sc = "$b\u0000$c"
                            val gap = if (prevMs != Long.MIN_VALUE && ms != Long.MIN_VALUE) {
                                ms - prevMs
                            } else Long.MIN_VALUE
                            // 12-07 独立复核修的 bug：原判据只问「本遍见过这个书章吗」，
                            // 而下面每行都 add ⇒ **同一章第二行起就恒真** ⇒ 每张卡各占一个遍号，
                            // 排序键退化成「按落盘次序」，书/章/段分组键失效（11-30 的段序口径被丢掉），
                            // segWentBack 也几乎恒假（每行都被 clear）。
                            // 正确语义是「**回到**之前读过、且不是紧接着上一行的书章」——
                            // 补 prevSc 比较即可：同章连续行不再切遍。
                            val backToReadChapter = !e.isPreload && sc != prevSc &&
                                seenChapters.contains(sc)
                            // 12-22：段号倒退只在「回读」时切遍（见上方 nextDiffIdxOf 注释）——
                            // 同一段的重提/重试（下一不同段回到 ≥max，或本章到头/超 3 分钟）
                            // 不切，由同段合并收拢，段序不再被打断。
                            val maxSeen = maxSegOf[sc]
                            val segWentBack = !e.isPreload && e.paraIndex >= 0 && maxSeen != null &&
                                e.paraIndex < maxSeen &&
                                nextDiffIdxOf[i].let { nx ->
                                    nx >= 0 && input[nx].paraIndex < maxSeen &&
                                        tsMs[nx] != Long.MIN_VALUE && ms != Long.MIN_VALUE &&
                                        tsMs[nx] - ms <= PASS_LONG_GAP_MS
                                }
                            val longGap = gap != Long.MIN_VALUE && gap > PASS_LONG_GAP_MS
                            // ===== 12-08（用户定「内部/外部」两分，清空音频重读要独立成遍）=====
                            //
                            // ## 用户口径
                            // 「读 a书1-10段这期间要严格顺序（**内部**）；但我都开启下一站了，
                            //   不应该跟以前混淆（**外部**）。」
                            // ⇒ 一遍之内按 书→章→段 严格排（既有行为，不动）；
                            //    「开启下一站」必须切成新的一遍，哪怕此刻段号/时间都不像边界。
                            //
                            // ## 原判据的三个漏网场景（12-08 真机日志逐条还原）
                            // 用户操作：A书1-10章 → B书1-5章 → 续读A书11章 → 清空音频 → 读B书1-2章
                            // 旧逻辑只切出 **2 遍**（48 行全挤在遍0），时间顺序被打乱成 A→A→B：
                            //   ① **换书不切**：切到 B书 时 B章1 本遍没读过 ⇒ backToReadChapter=false。
                            //      而「你换书必然先停止再读」是用户 12-08 明确确认的事实 ⇒ 换书=真实边界。
                            //   ② **换回旧书的新章也不切**：A书c11 是新章没读过 ⇒ 同样 false。
                            //      但它前面的 B书 说明这是"开启下一站"。
                            //   ③ 清空音频后重读：只有段号恰好倒退才算边界，否则并进上一遍。
                            //
                            // ## 判据
                            // · bookChanged：书变了 ⇒ 必是新一轮朗读（换书必然先停止，用户确认）。
                            // ⚠️ 预合成行（isPreload）不参与：预取会提前插入下一章的行，
                            //    若让它触发切遍，正常连读到那一章时会被误判成新一轮（既有教训）。
                            // ⚠️ 用 `e.bookName` 而**不是**继承兜底后的 `b`（12-08 复核对，建议①）：
                            //    b = bookOf(i) 会走 inheritBook 兜底。无书章的非预合成行
                            //    （如「Synthesize Interrupted」）若紧跟跨书预合成行，会继承到
                            //    另一本书的名字而误触发换书。要求“本行自带书章”即堵死这条路。
                            //    真机后果本来只是切书边界多切一刀、几乎不可见，但既然零代价就堵上。
                            val bookChanged = !e.isPreload && prevBook.isNotBlank() &&
                                e.bookName.isNotBlank() && e.bookName != prevBook
                            // ## 试过但撤掉的判据：chapterWentBack（章序倒退）
                            // 曾想用「该章在本遍的首见位置 < 上一章的首见位置」判清空后回头重读。
                            // 逐场景核对后**删除**，两个理由：
                            //   ① **与 backToReadChapter 完全重叠**——能触发它的场景（回到本遍
                            //      读过的章）正是 backToReadChapter 已经在管的那一种；一稿还把条件
                            //      写成「首见位置 > 当前计数」，恒为假，是彻底的死代码。
                            //   ② **救不了真正的死角**——「清空后重读本遍从没读过的更早的章」
                            //      （如读过 c5~c7，清空后去读 c1）时该章没有首见位置可比。
                            // ⇒ 与其留一条冗余且测不出效果的判据，不如不要。留着只会让人
                            //   误以为它在起作用，下次排障时白查一遍。
                            if (longGap || backToReadChapter || segWentBack || bookChanged) {
                                sess++
                                seenChapters.clear()
                                maxSegOf.clear()
                            }
                            // ⚠️ prevBook 只由**非预合成行**推进（12-08 实测踩到）：
                            // 预合成会提前把「下一章」的行插进时间序，若让它更新 prevBook，
                            // 紧接着回来的本章行就会被 bookChanged 误判成换书、凭空多切一遍。
                            // 判据与切遍本身同源——既然预合成不参与切遍，它就不能污染切遍的依据。
                            if (!e.isPreload) {
                                // ⚠️ prevBook 用 `e.bookName`（自带值），必须与上面 bookChanged
                                // 的判据口径一致——那边比较的也是 e.bookName。若这里用继承兜底
                                // 的 b，两侧口径不同，等于用「继承值」去比「自带值」，判据失效。
                                if (e.bookName.isNotBlank()) prevBook = e.bookName
                                // prevSc 同理只由非预合成行推进：backToReadChapter 的
                                // `sc != prevSc` 若被预合成行改写，会把「本章连续行」
                                // 误看成「回到了另一章」。
                                prevSc = sc
                            }
                            if (!e.isPreload) {
                                seenChapters.add(sc)
                                if (e.paraIndex >= 0) {
                                    val cur = maxSegOf[sc]
                                    if (cur == null || e.paraIndex > cur) maxSegOf[sc] = e.paraIndex
                                }
                            }
                        }
                        sessOf[i] = sess
                        if (ms != Long.MIN_VALUE) prevMs = ms
                    }
                }
                // 同一 reqId 的行沿用首见遍号（见上方 ⚠️）
                val reqSessOf = HashMap<String, Int>()
                // 12-11：段内笔序游标（遍·书章·段 → 本段最近一笔的笔序），只服务无 reqId 的行，
                // 见下面 pen 的 else 分支。
                val penCarry = HashMap<String, Int>()
                val keys = ArrayList<IntArray>(n)
                for (i in 0 until n) {
                    val e = input[i]
                    // 书章皆空 ⇒ 用时间邻近继承值（见上方 11-28 晚注释）。
                    // 整份日志都推不出书章（继承值仍空）才落到系统行哨兵沉底。
                    val b = bookOf(i)
                    val c = chapterOf(i)
                    if (b.isBlank() && c.isBlank()) {
                        // 系统行沉底：遍号取 MAX，保证排在所有真实朗读之后
                        // 12-11：键长补齐到 6（遍/书/章/段/笔/下标）；系统行遍号取 MAX，
                        // 永远排在所有真实朗读之后，笔序槽填 0。
                        keys.add(intArrayOf(Int.MAX_VALUE, SYSTEM_ROW_BOOK_RANK, 0, 0, 0, i))
                        continue
                    }
                    val sess = if (e.reqId.isEmpty()) sessOf[i]
                    else reqSessOf.getOrPut(e.reqId) { sessOf[i] }
                    // 书序/章序**按遍重新取首见**：别的遍里读过的同名书章不能共享名次，
                    // 否则新一遍的书会被旧遍的名次拉回前面（正是现场二那个问题）。
                    val bk = bookSeq.getOrPut("$sess\u0000$b") { bookSeq.size }
                    val ck = chapSeq.getOrPut("$sess\u0000$b\u0000$c") { chapSeq.size }
                    val sc = "$b\u0000$c"
                    // 段号继承也按遍分开：否则新一遍的章首规则行会继承上一遍的段号
                    val ssc = "$sess\u0000$sc"
                    val seg = when {
                        e.paraIndex >= 0 -> {
                            segCarry[ssc] = e.paraIndex
                            e.paraIndex
                        }
                        // ===== 11-23 23:4x（用户实拍「【书章就绪】跑到章尾」）=====
                        // 章首宣告行由 stampBookChapter 置 paraIndex=-1，且自带权威书章；
                        // 它**必须**排在段 0 之前，不能落进下面「沿用最近段号 / MAX」的兜底。
                        // 真机 22:28:32.874 就绪行只比首卡（22:28:32.891）早 17ms，却被排到章末。
                        // 判据用 SysttsLogger.isChapterReadyLine：与补书章那一处同源，别各判一套。
                        SysttsLogger.isChapterReadyLine(e.message) -> -1
                        // 11-28：没有段号时**不要甩到章尾**（用户实报「都堆在最末尾」）。
                        // 优先沿用同章最近一次出现的段号（就近贴合上下文）；
                        // 若此前尚未出现过带段号的行（章首的规则日志就是这种），
                        // 落到「本章第一个段号 - 1」——紧跟章首之前，符合产出顺序。
                        // 只有整章都没有任何段号行时才退到 0（而不是 MAX）。
                        // 11-30 00:1x：先查「同 reqId 的段号」（上方 reqSegOf）——同组行
                        // 必须同键，否则 regroupByReqId 会把整张卡拽到错误位置（见上方注释）。
                        // 查不到（旧行无段号 / 无 reqId 的规则行）才退回同章就近继承。
                        else -> reqSegOf[e.reqId]
                            ?: segCarry[ssc]
                            ?: ((firstSegOfChapter[sc] ?: 0) - 1)
                    }
                    // ===== 12-11：段内笔序进键（见上方 reqPenOf 注释块）=====
                    // 同 reqId 的行键必须一致 ⇒ 先查 reqId→笔序；只有无 reqId 的行
                    // （规则行/过程行）才退回「本段最近一笔」（贴着上下文，不会被甩到
                    // 该段第 1 笔卡之前）。单笔段 paraSeq=0 ⇒ 该层恒 0，行为与改前一致。
                    val psk = "$ssc\u0000$seg"
                    val pen = when {
                        e.reqId.isNotEmpty() -> reqPenOf[e.reqId] ?: 0
                        e.paraSeq > 0 -> e.paraSeq
                        else -> penCarry[psk] ?: 0
                    }
                    if (e.paraSeq > 0) penCarry[psk] = e.paraSeq
                    keys.add(intArrayOf(sess, bk, ck, seg, pen, i))
                }
                // 12-11：键序 遍 → 书 → 章 → 段 → 笔序 → 时间 → 下标（下标槽从 4 移到 5）
                keys.sortWith(
                    compareBy<IntArray> { it[0] }.thenBy { it[1] }.thenBy { it[2] }
                        .thenBy { it[3] }.thenBy { it[4] }
                        .thenBy { input[it[5]].time }.thenBy { it[5] }
                )
                // ===== 11-28 晚：继承值**写回条目**，让全页口径统一 =====
                //
                // 只把继承值用在排序键上是不够的。下面这些地方全都直接读 `entry.bookName/
                // chapterTitle`，各读各的就会出现「排序对了、吸顶/筛选/计数不对」：
                //   · 按书/章筛选（TtsLogScreen 的 displayLogs）：判据是 `bookName == b`，
                //     不写回则这些行在筛选态直接消失；
                //   · 吸顶跟随（itemBookArr，靠 `e.bookName.isNotBlank()` 推进）；
                //   · 书章条数（bookCount/chapterCount）与 `【书章就绪】` 之外的章首判定。
                // 写回是幂等的（原本就带书章的行 copy 出同样的值），且 `LogEntry` 是 data class，
                // 相等性/复制语义不受影响。排序键仍用上面算好的 keys——这里只管展示口径。
                keys.map { k ->
                    val e = input[k[5]]
                    if (e.bookName.isNotBlank()) e
                    else {
                        val b = inheritBook[k[5]].orEmpty()
                        val c = inheritChapter[k[5]].orEmpty()
                        // 整份日志都推不出书章时不写回（保持空白头像系统行，由哨兵沉底）
                        if (b.isBlank() && c.isBlank()) e
                        else e.copy(bookName = b, chapterTitle = c)
                    }
                } to reqSessOf
            }
            // 12-08：排序块里算好的「reqId → 遍号」要带出来给下面的合并用
            // （合并键必须带遍号，否则清空音频重读会被当成重复提交吃掉）。
            // ⚠️ 带出的是 **reqId→遍号** 而不是「下标→遍号」：regroupByReqId 会重排列表，
            // 排序期的下标到合并期已经失效；reqId 是稳定键，不受重排影响。
            // 一稿直接在外层引用 run{} 内的 sessOf，CI 报 Unresolved reference（局部变量作用域）。
            val sortedInput = sortedAndSess.first
            val reqSessOfMerged = sortedAndSess.second

            val list = regroupByReqId(sortedInput)
            val raw = ArrayList<Item>(list.size)
            var head = -1
            var members = ArrayList<Int>()
            // 12-22（用户实报 19:24 第63章段30：同段同一发音人的重试被劈成两张卡，
            // 第二张「红字当正文、14sp、没有请求前缀」，第一张还永久挂着「请求中」）：
            // reqId → 这张卡的卡头下标。开卡时登记；续卡把**另一笔请求**
            //（reqId 不同，但同段、同书章、同发音人、同正文）并进已有卡时，
            // 把它的 reqId 也指向同一个卡头。
            // 为什么必须有这张表：续卡只搬走了「请求行」，后续的失败行/重试行/成功行
            // 仍按**自己的 reqId** 找卡 —— 找不到就掉进 `configId != 0 -> openCard`，
            // 以 ERROR 身份当上新卡头（正文按 ERROR 染红、走 14sp 主体、没有「请求音频：」前缀），
            // 而原卡既收不到结局、又被移出 failedHeads ⇒ 永久「请求中」。
            val chainHeadOf = HashMap<String, Int>()
            // 失败组头行标记（10-10 行级丸配套）：请求行本身是 INFO，失败丸（失败）的依据
            // 是「该组以失败收场」——ERROR 子行/主行收卡时把 head 记进来，渲染侧查此表
            val failedHeads = HashSet<Int>()
            /**
             * 12-10 夜：**先到、卡还没出现的兜底/占位过程行**（reqId → 行下标）。
             *
             * 兜底事件是同一笔链内发出的，但它落盘时该笔的请求行/失败行可能还没到
             *（真机 23:16:14.681 那条比失败行早 19 秒）。旧实现这时只能自己开一张卡，
             * 卡头永远挂「请求中」。这里先暂存，等 openCard / 续卡时补挂进成员区；
             * 整轮 build 结束仍无人认领的，最后落成裸行（不凭空吞掉）。
             */
            val pendingStandby = HashMap<String, Pair<Int, Long>>()

            /**
             * 12-11：取「本笔所属的兜底介绍行」——**必须核对配置 id**。
             *
             * 为什么不能只看 reqId 有没有暂存：兜底介绍行与原音色那一笔**共用同一个
             * reqId**（兜底是 retry() 在原链内递归发出的）。只看 reqId 的话，原音色那张卡
             * 开卡时也会命中暂存、把介绍行抢走并挂上兜底丸——真机实拍就是这么错的：
             * 卡①（猫箱/原音色）挂了 [兜底][失败] 且介绍行落在它下面，卡②（豆包/兜底）
             * 反倒没有介绍行。
             *
             * configId 是可靠判据：`NormalEvent.StandbyTts` 带的是
             * `request.copy(config = standby)`，压 MDC 后 configId 就是**兜底配置**的 id。
             * 所以「介绍行的 configId == 本笔的 configId」⇒ 本笔就是兜底那一笔。
             * 任一侧 id 缺失（旧日志无 MDC）才退回宽松放行，避免老日志彻底挂不上。
             */
            fun pendingStandbyFor(e: LogEntry): Pair<Int, Long>? {
                if (e.reqId.isEmpty()) return null
                val p = pendingStandby[e.reqId] ?: return null
                if (p.second == 0L || e.configId == 0L) return p
                return if (p.second == e.configId) p else null
            }
            var groupFailed = false
            // 连续同文源错误去重（10-11 老版式定稿配套，12-12 复核收紧）：
            // 记住上一条**落成裸行**的失败是哪一笔（reqId + 去 HTML 后的全文），
            // 同一笔重试链里连续同文才丢；跨请求/文案变化重置。
            // ⚠️ 只记裸行、不记「已吸进卡的那笔」——旧版记的是「上一条 ERROR」（含吸进卡的），
            // 于是 head<0 认领路径一旦没找回卡，这条失败会被误吞，卡上「失败×2」丸
            // 而卡内外零原因（12-12 复核点名「失败行静默消失」）。
            var lastBareErrorStripped: String? = null
            var lastBareErrorReqId: String = ""
            // 老版式失败条（10-11 定稿）：本次开卡以来最近一条 ERROR 子行下标——
            // 源错误条目含请求全文，收卡时它是组的渲染主体（absorbError）
            var errMemberIdx = -1
            // 本组内重试次数（10-12）：重试行不单独占行，挂到组头做小丸
            var retryCount = 0
            // 12-08：本组是否切过兜底发音人（「使用兜底发音人：A → B」那条过程行）
            var groupHasStandby = false
            // 11-16 用户实报（截图「日志末尾出现两个单独的获取成功卡片」）：
            // 被取消的请求按「不显示」档整组丢弃后，**它尾巴上补上来的结果子行还会漏出来**。
            //
            // 真机 system_tts.log 实锤（同段 8，三次提交）：
            //   15:48:03.489 INFO  请求音频（r4ey264xrsu96）
            //   15:48:04.568 SUCCESS 〖已取消〗        ← 卡在这一行被 closeCard 收掉并整组丢弃
            //   15:48:05.946 SUCCESS 获取成功：124.9 KB · 2.5s  ← head 已 -1，落成孤立裸行
            // 第三次（rvw7idq0igqi）一模一样：14.720 已取消 → 16.496 获取成功。
            //
            // 为什么取消后还会有「获取成功」：取消子行未必是终点——UTTS 侧破窗时先把
            // 在途那笔标取消，但它已经下载好的音频仍会写进缓存并回调 done，于是同一
            // reqId 又补一条真正的成功行。取消组既然不显示，尾巴也不该单独残留。
            //
            // 判据用 reqId（不是文本）：regroupByReqId 已保证同 reqId 的行聚在一起，
            // 且裸行的 reqId 为空不会误伤；只吞「刚被丢弃的那个请求」的后续子行。
            val droppedReqIds = HashSet<String>()

            /**
             * 12-08（用户定案「一卡一段」）：**重试/兜底不要另开一张卡，续回原来那张**。
             *
             * 现状（真机 12:04–12:08 第 88 段）：一次失败就 closeCard 收成一张失败卡，
             * 紧接着重试又发一笔「请求音频」→ openCard 开出**第二张卡**。于是同一段
             * 在日志页并排出现「失败卡 + 重试卡 +（再失败）+ 再一张」，
             * 右上角各自一个丸，用户看不出这是一段的三次尝试。
             *
             * 判据（三条同时成立才续，宁可多一张卡也不错并）：
             *   ① 必须是**已收卡的失败组**（failedHeads 记过；12-09 夜起从 raw 末尾
             *      往前找最近一张，不要求是 raw 末项——并发夹卡时末项常是别的卡）
             *      ——成功的卡不续，
             *      否则「隔一阵重读同一段」会被并成一次（用户明确要求那种情况分成两张）；
             *   ② 同一个 reqId（UTTS 的多次尝试沿用同一 reqId），
             *      或旧格式行没有 reqId 时退化为「同书+同章+同段号」；
             *   ③ 相隔不超过 120 秒（单段硬上限 ≤60 秒，留足余量；跨分钟视为重读）。
             *
             * 续卡的收尾：把已收的那张组从 raw 摘掉、状态回填到「正在开卡」的变量上，
             * 后续成员行照旧追加，最后仍由 closeCard 统一收口 —— 于是三次尝试落成一张卡。
             */
            fun reopenSameSegmentCard(requestIdx: Int): Boolean {
                val e = list[requestIdx]
                // ===== 12-09 夜（用户实报：一段散成好几张卡）=====
                // 旧判据是 `raw.lastOrNull() as? Item.Group`——**只认「raw 末项就是那张失败组」**。
                // 这在串行（并发1）时成立，可并发 3 时，上一笔失败收卡之后、这一笔重试请求落盘
                // 之前，中间会插进**别的笔**的行（请求行 / 空音频占位 / 别段的超时行），
                // 于是 raw 末项永远不是我们那张失败组 ⇒ 续卡恒失败 ⇒ 每次重试都新开一张卡。
                // 真机 12-09 段62 就是这样散成 4 张（同一句话、同一发音人、同一现象）。
                //
                // 现在改为**从后往前找最近一张同键失败组**，键仍是原来那三条
                // （reqId 或 同段号+书章、同 configId/roleName、同正文），时间窗 120 秒兜底。
                // 仍然「宁可多一张卡也不错并」：任一判据不成立就返回 false，照旧开新卡。
                var candIdx = -1
                var last: Item.Group? = null
                var h: LogEntry? = null
                for (k in raw.indices.reversed()) {
                    val g = raw[k] as? Item.Group ?: continue
                    if (!failedHeads.contains(g.head)) continue
                    val gh = list.getOrNull(g.head) ?: continue
                    // 时间窗先挡一刀：更早的项只会更早，超过 120 秒就没必要再往回翻了
                    if (!withinSeconds(gh.time, e.time, 120)) break
                    val sReq = e.reqId.isNotEmpty() && gh.reqId == e.reqId
                    // ===== 12-22 终版（用户令「同一音色失败后重试在一张卡上」，不要拆卡）=====
                    // 续卡判据**不看 reqId**：U阅 的 play() 掐断在途合成后重提，UTTS 收到的
                    // 是一笔新请求、给的是新 reqId，可它仍是「同一段、同一发音人」的又一次
                    // 尝试 —— 用户要看的就是一张卡上「失败 → 重试 → 成功」。
                    // ⚠️ 跨 reqId 并卡后，结果行为什么还能挂回这张卡：
                    // 靠 chainHeadOf（续卡时把新 reqId 也登记到本卡卡头），不再要求同 reqId。
                    // 下面还会再验 configId/roleName/正文，任一不同都不续（宁可多一张卡）。
                    val sPara = e.paraIndex >= 0 && gh.paraIndex == e.paraIndex &&
                        gh.bookName == e.bookName && gh.chapterTitle == e.chapterTitle
                    if (!sReq && !sPara) continue
                    candIdx = k
                    last = g
                    h = gh
                    break
                }
                if (last == null || h == null || candIdx < 0) return false
                // 12-08（用户令）：**一张卡 = 一段 × 一个发音人**。
                // 同段换了音色（兜底用另一个配置项 / 换了角色标签）不许并卡——
                // 兜底请求沿用同一 reqId，只看 reqId+段号会把「兜底A 的请求」塞进
                // 「括号」那张卡，卡头发音人信息与下面正文对不上（真机截图实锤）。
                // 判据用 configId（配置项 id，服务端 MDC 落盘）+ roleName：
                //   · configId=0 的行（旧日志/规则行）无法判身份 ⇒ 放行，沿用旧合并规则，
                //     否则老日志会被整批拆成一张张孤卡；
                //   · 两边都有 id 且不同 ⇒ 换音色，不续卡（另起一张，由 standbyPill 标「兜底」）；
                //     角色（旁白/对话）不参与判据：见下方说明。
                // ===== 12-10 夜（用户实报「兜底那一笔又单独成了一张卡」）=====
                // 兜底请求**本来就是同一 reqId 链内的第二笔**（见 AbstractMixSynthesizer.retry()：
                // 它沿用 request.reqId 递归调用），只是音色换了 ⇒ configId 必然不同。
                // 这里**不**给兜底开续卡的绿灯：用户定稿的形态是「兜底那一笔当卡头」
                //（卡头显示的发音人必须是真正念出来的那个），所以让它照旧被这道闸拦下、
                // 走到 openCard，由那里把上一张失败卡**吸收**成成员（见 openCard 吸收段）。
                // 若在这里续卡，卡头会保留原音色，卡上写着「失败×1 / 兜底 / 成功」
                // 却在头行显示猫箱、实际却是豆包念的——表里不一。
                if (h.configId != 0L && e.configId != 0L) {
                    if (h.configId != e.configId) return false
                    // 角色同配置不同时**不另判**：一段里的旁白/对话本来就是分开的请求、
                    // 各自一张卡（用户 12-08 明确「旁白和对话是分开的，不同的对话也是分开的」），
                    // 同段号下不会再冒出两个角色 ⇒ 这条判据实际不会命中，留着只是防御。
                    if (h.roleName != e.roleName) return false
                }
                // ===== 12-09（用户令「只同一文本的卡片过程，先不牵扯其他」）=====
                // 续卡只服务**同一句话的重试链**。同一个段号下可以有 2~3 笔不同正文
                // （规则把一段拆成「旁白 + 对话A + 对话B」），它们段号相同但内容不同，
                // 各自是独立的一次合成，绝不能互相续卡——否则旁白失败会把对话的请求
                // 拽进自己卡里，读成「同一句话试了两次」。
                // 正文取请求行的 <b>…</b>；取不到（旧格式行）则跳过此判据，退回旧行为。
                val hText = boldBodyOf(h)
                val eText = boldBodyOf(e)
                if (hText.isNotEmpty() && eText.isNotEmpty() && hText != eText) return false
                // （时间窗在翻找时已挡过一遍，这里无需再判）
                raw.removeAt(candIdx)
                failedHeads.remove(last.head)
                head = last.head
                // 12-22：本笔（新 reqId）从此归这张卡——它的失败行/重试行/成功行都靠这里
                // 找回卡头，否则会另开一张「红字正文」的假卡（见 chainHeadOf 注释）。
                e.reqId.takeIf { it.isNotEmpty() }?.let { chainHeadOf[it] = head }
                // absorbError 那条（失败全文）原本不進 members，续卡后要把它挪进成员区，
                // 否则失败原因会整条消失（用户要靠它看「为什么失败」）
                members = ArrayList(last.members).apply {
                    if (last.absorbError >= 0) add(last.absorbError)
                }
                retryCount = last.retryCount
                groupHasStandby = last.standby
                groupFailed = false
                errMemberIdx = -1
                lastBareErrorStripped = null
                lastBareErrorReqId = ""
                // 12-10 夜：续卡时同样补挂早到的兜底/占位过程行（见 pendingStandby）。
                pendingStandbyFor(e)?.let {
                    pendingStandby.remove(e.reqId)
                    members.add(it.first)
                    groupHasStandby = true
                }
                return true
            }

            fun closeCard() {
                // 11-13 用户令（不显示档）：被用户掐断的请求**整组丢弃**——
                // 请求行本身都不进列表。取消是主动操作，日志里留着只会占屏；
                // 真正要排查的失败/成功都在。判据=成员里有取消子行。
                val canceledGroup = head >= 0 && members.any {
                    list[it].message.replace(RE_HTML_TAG, "").startsWith(CANCEL_MARKER)
                }
                if (head >= 0 && !canceledGroup) {
                    // 12-01：身份随组带走（head 行自带 isPreload，落盘时由 MDC 写入）
                    val headIsPreload = list.getOrNull(head)?.isPreload == true
                    // 12-08 的「兜底标记第二道保险」已作废：12-09 复核把那道
                    // 「前后两卡 configId 不同 ⇒ 本卡是兜底」的推断整段删除——它正是
                    // 「明明第一次就成功却标兜底」的来源。兜底身份一律由过程行给出。
                    // 历史说明：并发下「使用兜底发音人」那条过程行
                    // 可能晚于兜底请求行落盘，于是 openCard/过程行两条路都判不出来，
                    // 这张兜底卡就丢了琥珀「兜底」丸。收卡时再补一次判定：
                    // 本组之前已有一张**同 reqId（旧日志退化为同书章段号）**的卡，
                    // 且本组**确实带着兜底过程行**（groupHasStandby 已在上面置位）。
                    //
                    // ===== 12-09（用户实报「第一次就成功却标兜底」）=====
                    // 原来这里补判的是「前后两卡 configId 不同 ⇒ 本卡是兜底」——**已删除**。
                    // 理由同 openCard 处的长注释：兜底是「专门指定的兜底发音人」，
                    // 唯一可信凭据是服务层 StandbyTts 落的那条过程行；
                    // 「id 不同」充其量说明换了配置项（同段旁白/对话各一张卡本就如此）。
                    // 兜底过程行来晚时的归属由 attachProcessRow 负责（它会把行挂回同 reqId
                    // 的那张卡并置位 groupHasStandby），这里不再从 id 反推身份。
                    if (groupFailed) {
                        failedHeads.add(head)
                        raw.add(
                            Item.Group(
                                head, members.toList(), absorbError = errMemberIdx,
                                retryCount = retryCount, standby = groupHasStandby,
                                isPreload = headIsPreload,
                            )
                        )
                    } else {
                        raw.add(
                            Item.Group(
                                head, members.toList(), retryCount = retryCount,
                                standby = groupHasStandby, isPreload = headIsPreload,
                            )
                        )
                    }
                } else if (head >= 0 && canceledGroup) {
                    // 记下被丢弃的请求 id：它之后补上来的结果子行一并吞掉（见上方注释）
                    list[head].reqId.takeIf { it.isNotEmpty() }?.let { droppedReqIds.add(it) }
                    // 12-22（复核 rev-logcard 补）：续卡并进来的那一笔也要吞。
                    // 只记卡头 reqId 时，链上 reqId 的尾巴「获取成功」判不掉，
                    // 会在 1825 那条闸之外落成无主裸行（11-16 修过的那类残行）。
                    chainHeadOf.filterValues { it == head }.keys.forEach { droppedReqIds.add(it) }
                }
                head = -1
                members = ArrayList()
                groupFailed = false
                errMemberIdx = -1
                retryCount = 0
                groupHasStandby = false
            }
            fun openCard(requestIdx: Int) {
                // 11-14 深夜（用户实报「同一段落拆成旁白+对话两笔请求，被并成一张卡」）：
                //
                // 开新卡前先收旧卡——这一步本来就是对的。真正要防的是**反向**：
                // 旧卡还没收到成功行就来了一个新请求，旧卡被 closeCard 收走时
                // 会把「还没结果的请求行」当成一张卡留在流里，紧接着新卡的请求行
                // 就显示在它下面，两行请求正文相邻 ⇒ 用户看到"二合一"。
                //
                // 同段落拆旁白/对话就是这个形态：两笔请求相隔 1ms，
                // 只有其中一笔的成功行先到。此时**两张卡都是对的**，
                // 只是第一张暂时没有成功丸（等待中）。
                //
                // 这里不改归组（改了会破坏 reqId 配对），只保证：
                // 新请求一定开出**自己的**卡，绝不被塞进任何已有的 members。
                // （members 的唯一入口是 indent>0 分支与 else 兜底，
                //   两者都已加了"含请求音频前缀就改为 openCard"的硬闸。）
                //
                // 12-08（用户令「一卡一段 × 一个发音人」）：这一笔是不是**换了音色的兜底
                // 请求**？判据＝上一张已收的失败组与本笔同 reqId（旧日志退化为同书章段号）、
                // 但配置项 id 不同。是 ⇒ 新卡开局就带「兜底」标记（琥珀丸）。
                // 不再依赖「使用兜底发音人」那条过程行：它现在挂在**上一张**卡上
                //（见 attachProcessRow），不会跟到这张新卡里来。
                // ===== 12-09（用户实报「明明是第一次就合成成功，却标着兜底」）=====
                // **删掉「同段另一笔 configId 不同 ⇒ 兜底」这条推断**。
                //
                // 用户的判据是对的：兜底不是「换了声音」，而是**专门指定的**兜底发音人
                //（TtsRepository 里按性别映射：男→duihuaA / 女→duihuaB / 未知→括号4）。
                // 「id 不同」只能说明换了配置项，可能只是同段的旁白与对话各用各的嗓子——
                // 那本来就是两张卡，不是兜底。
                //
                // 这条推断以前之所以"看着能用"，是因为引擎侧有 bug：切兜底时
                // `copy(standbyConfig = null)` 没换 tag，兜底那笔落盘的 configId 仍是原音色
                // ⇒ 「真的兜底」判不出，「同段另一笔」反倒被判成兜底。该 bug 已在
                // AbstractMixSynthesizer.retry() 里修掉（tag 一并换成兜底配置的），
                // 这两道 id 推断就该一起撤掉，只留**唯一可信的来路**：
                // 服务层 `NormalEvent.StandbyTts` 落的那条「使用兜底发音人：A → B」过程行
                //（见 attachProcessRow）。
                //
                // 兜底与备用的最终判定**只收敛到过程行这一处**，不再从 id 反推身份。
                //
                // 但「过程行挂在上一张卡、真正的兜底请求另开一张新卡」这个形态仍然存在
                //（引擎判明换音色后 configId 已不同 ⇒ reopenSameSegmentCard 拒绝续卡，
                //  见该函数里 configId 那道闸），所以这枚丸要**跟着迁到新卡**，
                // 否则用户看到「失败卡上标兜底、真正念出来的那张没有标」。
                // 迁卡凭据不是 id，而是**上一张卡上确实挂过「使用兜底发音人」过程行**
                //（last.standby 由 attachProcessRow 置位）——这才是「专门指定的兜底发音人」。
                // ===== 12-10 夜（并发安全）：从后往前找**同 reqId 且带兜底标记**的组 =====
                // 原来是 `raw.lastOrNull()`。并发下兜底请求行到达时，raw 末项完全可能是
                // 别的段的卡（真机 23:16 场次段1/段2 交错落盘），于是兜底丸与吸收双双落空，
                // 兜底那一笔又变成一张没有兜底标记的新卡。现在按 reqId 精确回溯，
                // 并返回该组在 raw 里的**下标**——下面的吸收要用它精确摘卡，不能靠 lastOrNull。
                val standbyPrevIdx = run {
                    val e = list[requestIdx]
                    for (k in raw.indices.reversed()) {
                        val g = raw[k] as? Item.Group ?: continue
                        // 12-09 复核修：兜底**不一定伴随失败**——`toggleTry` 设得低时第 1 次
                        // 失败就切，上一张卡不是失败组。原来先卡 failedHeads 再判 standby，
                        // 那种场景新开的兜底卡永远拿不到琥珀丸。所以这里只看 standby 标记。
                        if (!g.standby) continue
                        val h = list.getOrNull(g.head) ?: continue
                        if (!withinSeconds(h.time, e.time, 120)) continue
                        // ===== 12-10（用户实报「重新朗读后，原音色的卡也标了兜底」）=====
                        // 兜底请求由 retry() 在**原 reqId 链内**发出 ⇒ reqId 必然相同；
                        // 而「空音频跳过 / 重启后重读」是全新一次 synthesize，reqId 是新的，
                        // 它用原音色，绝不是兜底。所以本笔带 reqId 时只认同 reqId；
                        // 只有旧日志（reqId 为空）才退回「同书章段号」判据。
                        val sameReq = e.reqId.isNotEmpty() && h.reqId == e.reqId
                        val sameSeg = e.reqId.isEmpty() && e.paraIndex >= 0 &&
                            h.paraIndex == e.paraIndex &&
                            h.bookName == e.bookName && h.chapterTitle == e.chapterTitle
                        if (!sameReq && !sameSeg) continue
                        // 同一句话的兜底链才迁卡；同段另一笔（旁白/对话）不许蹭这枚丸
                        val hText = boldBodyOf(h)
                        val eText = boldBodyOf(e)
                        if (hText.isNotEmpty() && eText.isNotEmpty() && hText != eText) continue
                        return@run k
                    }
                    -1
                }
                // ===== 12-11（用户定稿）：兜底那一笔的判定凭据 =====
                // 判据一：本笔的 configId 与暂存的兜底介绍行一致 ⇒ 本笔就是兜底那一笔
                //  （只看 reqId 会误判——原音色与兜底共用同一 reqId，见 pendingStandbyFor）。
                // 判据二（旧日志/介绍行缺失时）：倒序找到带兜底标记的组。
                val pend = pendingStandbyFor(list[requestIdx])
                val startsAsStandby = pend != null || standbyPrevIdx >= 0
                closeCard()
                // 12-11（用户定稿）：这里**不做吸收**——兜底是另起一张卡（见下方说明）。
                groupHasStandby = startsAsStandby
                head = requestIdx
                list[requestIdx].reqId.takeIf { it.isNotEmpty() }
                    ?.let { chainHeadOf[it] = requestIdx }
                // ===== 12-11（用户定稿）：兜底是**另一张卡**，不吸收原音色那张 =====
                // 用户原话：「第一次失败，第二次触发兜底，兜底那就是换了发音人，所以需要
                // 另起卡，所以第一张卡是失败，第二张卡是兜底+成功，然后这个第二张卡下面
                // 还有一个兜底的介绍，比如说他用什么音色，duihuaB 这种。」
                // ⇒ 卡①=原音色失败卡（只有失败丸）；卡②=兜底那一笔（兜底+成功两丸），
                //    卡内成员区放「使用兜底发音人：A → B」这条介绍。
                // 介绍行只在「本卡确实是兜底那一笔」时才搬进来——判据见 pendingStandbyFor。
                if (pend != null) {
                    pendingStandby.remove(list[requestIdx].reqId)
                    members.add(pend.first)
                    groupHasStandby = true
                }
            }

            /**
             * ===== 12-09（用户令「失败和成功应该都是一个卡上的丸，应该合并」）=====
             * 把**失败卡之后补上来的成功行**挂回那张已收口的失败组。
             *
             * 旧口径是 11-15 的「失败+重试一条卡，成功单独一条」，成功行因此落成卡外的
             * 一条裸行——用户实报的原样：「获取成功：41.7 KB · 2.0s」孤零零挂在失败卡下面，
             * 既没有丸、也没有时间头归属，读不出它和上面那张失败卡是同一段。
             * 卡头本来就支持「兜底 → 失败×N → 成功」并排（见渲染侧丸序注释），
             * 所以这里只补**归组**这一步，不动任何渲染口径。
             *
             * 判据（三条同时成立才挂，宁可落裸行也不错挂）：
             *   ① 本行是成功子行（[groupHasSuccessSub]，取消子行已被它排除）；
             *   ② 从后往前找**同 reqId** 的已收口组（失败组，或吸收过失败全文的组），
             *      且该组还没有成功子行——已有就不再挂，避免一张卡出现两枚成功；
             *   ③ 与组头相隔 600 秒内：重试链的单笔超时（看门狗 350s）能拉这么长，
             *      窗口取窄了就会漏挂。
             */
            fun attachResultToClosedCard(idx: Int): Boolean {
                val e = list[idx]
                if (!groupHasSuccessSub(e)) return false
                if (e.reqId.isEmpty()) return false
                for (k in raw.indices.reversed()) {
                    val g = raw[k] as? Item.Group ?: continue
                    if (g.members.any { groupHasSuccessSub(list[it]) }) continue
                    if (!failedHeads.contains(g.head) && g.absorbError < 0) continue
                    val h = list.getOrNull(g.head) ?: continue
                    // 12-22：续卡并入的那一笔用过的 reqId（chainHeadOf）也算同一张卡，
                    // 否则跨 reqId 重提成功后，成功行挂不回失败卡、只能在卡外落成裸行。
                    if (h.reqId != e.reqId && chainHeadOf[e.reqId] != g.head) continue
                    // 12-09 复核修：一次请求可被规则拆 2~3 笔（旁白/对话共享同一 reqId），
                    // 只比 reqId 会把「对话笔的成功行」挂进「旁白笔的失败卡」。
                    // 成功子行本身不含正文，没法像 reopenSameSegmentCard 那样比 boldBodyOf，
                    // 所以再要求**段号全等**；任一侧缺段号就宁可不挂（落回裸行，也不错挂）。
                    if (e.paraIndex >= 0 && h.paraIndex >= 0 && h.paraIndex != e.paraIndex) continue
                    if (h.bookName.isNotBlank() && e.bookName.isNotBlank() &&
                        (h.bookName != e.bookName || h.chapterTitle != e.chapterTitle)
                    ) continue
                    if (!withinSeconds(h.time, e.time, 600)) continue
                    raw[k] = Item.Group(
                        g.head, g.members + idx, g.absorbError, g.retryCount,
                        pending = g.pending, dupCount = g.dupCount,
                        isPreload = g.isPreload, standby = g.standby,
                    )
                    return true
                }
                return false
            }

            /**
             * 12-08（用户实报「切备用又单独一张卡」）：把「使用兜底发音人」/「空音频占位」
             * 这类**属于本段的过程行**挂到已有的卡上，绝不让它自己开一张卡。
             *
             * 两种落点：
             *   ① 当前有卡开着（head>=0）⇒ 进成员区（原逻辑）；
             *   ② 卡已在上一条失败行处收掉（head=-1）⇒ 按同 reqId（旧日志退化为
             *      同书章段号 + 120 秒内）挂回那张**失败组**。
             * 以前这类行走到 `(configId != 0) -> openCard` ⇒ 单独开出一张只有一行的卡，
             * 而且它永远等不到结局，会一直挂「请求中」——用户看到的「切备用独立一行」
             * 和「卡片显示不行」就是它。
             * 都找不到 ⇒ 返回 false，交回下面的分支（宁可多一条裸行，也不错挂）。
             */
            fun attachProcessRow(idx: Int): Boolean {
                val e = list[idx]
                val txt = e.message.replace(RE_HTML_TAG, "")
                // 12-09（用户令「兜底跟备用不一样」）：只有**兜底**打琥珀「兜底」丸。
                // 「使用备用发音人」是用户显式勾选的替补，语义不同，不能共用一枚丸。
                val isStandby = txt.startsWith("使用兜底发音人")
                val isSkip = txt.contains("空音频占位")
                // ===== 12-11（用户定稿「兜底要另起卡，介绍行落在兜底那张卡下面」）=====
                // 这条介绍行描述的是**下一张卡**（换了音色那张），不是它前面那张原音色失败卡。
                // 落盘顺序（闸门修好后）是：原音色请求 → 失败 → 兜底介绍 → 兜底请求 → 成功。
                // 所以它到达时原音色卡刚好已收口——若按同 reqId 直接挂进去就会挂错卡。
                // 处理：
                //   · 兜底那一笔的卡已经开了（head>=0 且本卡带兜底标记）⇒ 直接挂进去；
                //   · 否则先暂存，等兜底请求行 openCard 时补挂（那时才确定它属于哪张卡）。
                if (isStandby) {
                    if (head >= 0 && groupHasStandby) {
                        members.add(idx)
                        return true
                    }
                    if (e.reqId.isNotEmpty()) {
                        pendingStandby[e.reqId] = idx to e.configId
                        return true
                    }
                }
                if (head >= 0) {
                    members.add(idx)
                    if (isStandby) groupHasStandby = true
                    if (isSkip) groupFailed = true
                    return true
                }
                // ===== 12-10 夜（用户实报「兜底行挂到了上一段/上一笔的卡上」）=====
                // 这些过程行的归属**只认 reqId**。
                // 旧实现有三条判据：同 reqId / 同段号 / 同书章+120 秒。后两条是当年
                // 「兜底行落盘时 MDC 全空」的补救（12-08 12:04:19 那条 `| | | | | | |`）。
                // 但 a40ce8f6 已给兜底行压了完整 MDC，reqId 一直在，那两条补救于是只剩
                // 副作用：**同段**会把兜底行挂到同段另一笔（旁白/对话）的卡上；
                // **同书章**更是把整段几十条行按「最近的卡」乱认领——真机 21:43:15 的
                // `女青年01 → duihuaB` 就是这么挂到 2/75（它其实属于 3/75）。
                // 现在：有 reqId 就只认同 reqId；只有旧日志（reqId 为空）才退回同段判据。
                // 也不再区分「失败组优先」——同 reqId 就是同一条链，挂哪组都对。
                for (k in raw.indices.reversed()) {
                    val g = raw[k] as? Item.Group ?: continue
                    val h = list.getOrNull(g.head) ?: continue
                    if (!withinSeconds(h.time, e.time, 120)) continue
                    // 12-22（复核 rev-logcard 补）：续卡并进来的那一笔也算「同一条链」。
                    // 兜底/备用/空音频占位行只认 reqId，链上第二笔的 reqId ≠ 卡头 reqId
                    // ⇒ head>=0 时挂不回卡，落进 pendingStandby 后无人认领，最终成裸行。
                    val sameReq = e.reqId.isNotEmpty() &&
                        (h.reqId == e.reqId || chainHeadOf[e.reqId] == g.head)
                    // 旧日志退化（兜底行无 MDC）：只认同段号，不再用「同书章」猜。
                    val sameSegLegacy = e.reqId.isEmpty() && e.paraIndex >= 0 &&
                        h.paraIndex == e.paraIndex &&
                        h.bookName == e.bookName && h.chapterTitle == e.chapterTitle
                    if (!sameReq && !sameSegLegacy) continue
                    raw[k] = Item.Group(
                        g.head, g.members + idx, g.absorbError, g.retryCount, g.pending,
                        // 12-09 复核修：位置参数只到 pending，dupCount 会被丢回默认 1
                        dupCount = g.dupCount,
                        isPreload = g.isPreload, standby = g.standby || isStandby,
                    )
                    return true
                }
                // ===== 12-10 夜：卡还没出现（过程行先于请求行落盘）=====
                // 兜底事件原来绕过段序闸门直发，会比同笔的失败行/请求行早落盘几秒到十几秒
                //（真机 23:16:14.681 那条比失败行早 19 秒）。那一刻这张卡还不存在，
                // 旧实现只能 `return false` 交给下面 openCard **自己开一张卡**
                // ⇒ 卡头挂「请求中」、永等不到结局，正是用户实报的那一行。
                // 现在：暂存起来，等同 reqId 的卡出现时补挂（openCard / 续卡各补一次），
                // build 结束仍未认领的才落成裸行（不让它凭空消失）。
                if (e.reqId.isNotEmpty()) {
                    pendingStandby[e.reqId] = idx to e.configId
                    return true
                }
                return false
            }

            list.forEachIndexed { i, e ->
                when {
                    // ===== 11-14 晚（用户实报「又变二合一了」）=====
                    // 请求行判据必须**提到最前面**，先于插件/indent/规则各分支。
                    //
                    // 真机日志实锤（20:56:05.515，两笔同毫秒、同段落 2/306）：
                    //   rybobuz96ie5 旁白「他们的回答惊人的一致：」
                    //   r11gt7fz96i8c 群众「“当对手已经恐惧…”」
                    // 这是 produceSegments(concurrency=2) 把一段拆成旁白+对话两笔请求，
                    // 属正常行为。但旧的判据顺序把「请求音频」放在 indent/else 之后，
                    // 一旦某笔的 configId 因 MDC 并发时序被清成 0（前缀判据虽有，
                    // 但只要有一环走岔），该行就会掉进成员分支 ⇒ 被画成上一张卡的
                    // **成员行**（INFO→主题绿 + 13sp），视觉上就是「二合一」；
                    // 连带它的成功行也挂错卡（卡头 32.7KB、下方裸行 22.9KB 的对不上）。
                    //
                    // 现在：只要正文以「请求音频」开头就开新卡，无论 indent/configId 如何。
                    // 该前缀只由 logI("请求音频：…") 唯一调用点产生，不会误伤其他行
                    //（插件/规则行正文不以它开头，故仍走各自分支）。
                    // 请求行正文一定以「请求音频」开头；用去 HTML 后的原文判断更稳。
                    e.message.replace(RE_HTML_TAG, "").trim().startsWith("请求音频") -> {
                        // 12-08：同段的重试请求续回原卡（见 reopenSameSegmentCard），
                        // 续不上才开新卡。这样「失败 → 重试 → 失败 → 兜底」落成一张卡，
                        // 卡片自然落在该段的段序位置上（提交顺序即段序）。
                        if (!reopenSameSegmentCard(i)) openCard(i)
                    }
                    // ⚠️ 插件日志判断必须在 indent 分支之前：插件行天然 indent=1（子行形态），
                    // 走 indent 分支会进组——与「一律独立裸行」的终令相悖
                    // 插件日志一律独立裸行（10-10 用户终令「插件日志要拆开，一条归一条，
                    // 不并入请求组」）：无论何时产生（请求中/失败链期间）都不进组、不进
                    // 悬置链——与其他日志同格式独立成行（时间头/12sp/分隔线/定位键全同款）。
                    e.isPluginLog -> raw.add(Item.Bare(i))
                    // 12-20（用户实报）：功能标签兜底失败提示只是一条日志说明，不是一次独立请求
                    // ——不建卡、不出丸（旧实现带 configId 的 ERROR 落到 openCard，凭空多出一张
                    // 「兜底 失败」卡）。放在 ERROR 分支之前，否则会先被失败全文条分支拦走。
                    e.message.replace(RE_HTML_TAG, "").trim().let {
                        it == "兜底失败，本段已跳过" ||
                            (it.startsWith("功能标签(") && it.contains("兜底发音人重试失败"))
                    } -> raw.add(Item.Bare(i))
                    // ===== 12-21 尾音检测打回：本笔的过程行，挂进同一张卡，不另开卡/不算失败 =====
                    // 背景：尾音不合格由引擎同音色重合成，期间落 WARN「尾音被打断（…）」；
                    // 打回用尽还有「尾音 N 次重合成仍被打断…」。它是过程不是结局，最终结果仍由
                    // 后面的「获取成功」行决定（成功丸不受影响、不计入失败×N）。
                    // 判据看文案而非 indent：实时路径（SysttsFilter）给的 indent 恒 0，
                    // 回读路径由 TtsLogViewModel 按前缀还原为 1；两条路都要挂得上。
                    e.level == LogLevel.WARN && isTailCheckProcessRow(e.message) -> {
                        if (head >= 0 && (e.reqId.isEmpty() || list[head].reqId == e.reqId ||
                                chainHeadOf[e.reqId] == head)
                        ) {
                            members.add(i)
                        } else {
                            var attached = false
                            if (e.reqId.isNotEmpty()) {
                                for (k in raw.indices.reversed()) {
                                    val g = raw[k] as? Item.Group ?: continue
                                    val h = list.getOrNull(g.head) ?: continue
                                    // 12-22：续卡并入的那一笔用过的 reqId 也算同一张卡
                                    if (h.reqId != e.reqId && chainHeadOf[e.reqId] != g.head) continue
                                    if (!withinSeconds(h.time, e.time, 120)) continue
                                    raw[k] = Item.Group(
                                        g.head, g.members + i, g.absorbError, g.retryCount, g.pending,
                                        dupCount = g.dupCount, isPreload = g.isPreload,
                                        standby = g.standby,
                                    )
                                    attached = true
                                    break
                                }
                            }
                            if (!attached) raw.add(Item.Bare(i))
                        }
                    }
                    // ⚠️ ERROR 结果子行（源错误）=失败终点（10-11 用户定稿「拿不准就按老版本」）：
                    // 源错误条目本就含请求全文（服务端老版格式：错误+<br>+正文+发音人信息），
                    // 归组成员区隐藏主行只渲染本条——即老版观感「胶囊源错误/英文红/正文红粗/
                    // 发音人不红」一条说完。收卡=失败终点（groupFailed，渲染失败丸）。
                    // 连续同文源错误去重（真机实锤：重试风暴同一句错误+正文原样刷两轮）：
                    // 与上一条 ERROR 同文（去 HTML 后）则整条丢弃——重试必然同死法零新信息，
                    // 文案变了（超时→401）照常显示。
                    // ===== 11-23 00:2x（用户实拍：超时卡「先成功后重试再超时」、超时还是黑字）=====
                    // 超时/源错误行走 logE，带了全套 MDC（configId/reqId/段号）⇒ 正文不以
                    // 「请求音频」开头、indent 又是 0（前缀判据不含「超时：」）⇒ 原先被
                    // `(e.configId != 0L) -> openCard` 当成一笔新请求，把一张卡劈成两张：
                    //   卡① 请求行（永远等不到结局 → 挂「请求中」）
                    //   卡② 超时行当卡头（时间在重试/成功之后 → 读成"先成功后超时"，
                    //        且头行按普通正文渲染 = 黑字，没有失败红样式）。
                    // 修法：ERROR 且含 <br>（老版式失败全文条，判据与 configId==0 那条完全同源）
                    // 且 reqId 就是当前开着的这笔 ⇒ 走失败终点吸收（失败丸 + 红字主体）。
                    // 开卡顺序不动：只吸收「同 reqId」的，别的请求的失败仍照旧走 configId 分支。
                    // ===== 12-12（用户实拍「同一段同一发音人的两次失败没合并」）=====
                    // 真机（08:48 第86段）：请求 → 失败① → 重试 → 失败②，两条失败都是
                    // indent=0 的「源错误：…<br><b>正文</b><br>发音人」全文条。
                    // 失败①时 head>=0 ⇒ 命中本分支 ⇒ closeCard 收成失败卡，head 复位 -1；
                    // 失败②时 head=-1，而旧判据第二条硬要求 `head >= 0` ⇒ 两条都不命中 ⇒
                    // 掉到后面的 `configId != 0 -> openCard`，把同一段劈成**第二张卡**。
                    // 用户令（12-08 起反复强调）：**同一文本 + 同一发音人的卡必须合并**。
                    // 现在：head<0 时不再直接排除，改按 reqId 认领——reqId 相同就是同一笔
                    // 重试链（UTTS 重试沿用同一 reqId），交给下面已有的「按 reqId 找回
                    // 那张失败组」分支吸收（它自己还会验 failedHeads + 60 秒，防错挂）。
                    // ⚠️ 判据仍要求带 <br> 的源错误全文条：普通 ERROR 裸行（插件报错等）
                    // 不能被吸进别人的失败卡。
                    e.level == LogLevel.ERROR && (
                        e.indent > 0 ||
                            (head >= 0 && e.message.contains("<br>") &&
                                e.reqId.isNotEmpty() &&
                                (e.reqId == list[head].reqId || chainHeadOf[e.reqId] == head)) ||
                            (head < 0 && e.message.contains("<br>") && e.reqId.isNotEmpty())
                        ) -> {
                        val hadHead = head >= 0
                        if (hadHead) {
                            groupFailed = true
                            errMemberIdx = i
                        }
                        val stripped = e.message.replace(RE_HTML_TAG, "")
                        // 12-12 复核修：去重判据从「上一条 ERROR」收窄为「上一条**裸行**失败」，
                        // 且必须同 reqId。原判据把「已吸进卡里的那笔」也算进比较基准，
                        // 于是本轮新增的 head<0 认领路径一旦没找回卡，这条失败会被吞掉
                        //（卡上「失败 ×2」丸、卡内外零原因）。见下方 else 分支注释。
                        val isDup = !stripped.isNullOrBlank() &&
                            stripped == lastBareErrorStripped &&
                            lastBareErrorReqId == e.reqId && e.reqId.isNotEmpty()
                        closeCard()
                        // 有卡=已被组吸收（absorbError 渲染），不再落裸行避免双显；
                        // 无卡=请求头被筛掉的孤儿，照旧裸行兜底
                        // ===== 12-09：同文去重只对「落成裸行」生效 =====
                        // 用户样板里「第 1 次」和「第 2 次」的原因原文**完全一样**
                        //（都是「超时：20秒」）——真要按同文去重，第二次就被吞掉，
                        // 卡头写着「失败 ×2」、卡里却只有一行，又回到自相矛盾。
                        // 去重原本防的是「重试风暴把同一句错误刷两遍成两条裸行」，
                        // 所以现在只拦裸行那条路；能挂回失败卡的，一律保留并编号。
                        if (!hadHead) {
                            // ===== 22:5x（重试 ×2/×3）：第二次及以后的失败要**挂回那张失败卡** =====
                            //
                            // 重试链的形状（闸门修好后）：
                            //   请求音频 → 失败 → 第1次重试 → 失败 → 第2次重试 → … → 获取成功
                            // 第一次失败时上面 closeCard() 已把「请求+失败」收成一张**失败卡**；
                            // 第二次失败到达时 head=-1（卡已关），旧代码直接落成一条裸行 ——
                            // 于是「重试 2」的失败跑出卡外，用户看到卡上一颗「重试2」丸、
                            // 卡外却还漂着一条红色失败行，卡不成一体（用户：「卡也不标准」）。
                            //
                            // 现在：按 **reqId 找回那张失败组**，把新失败吸收进去（absorbError 换成
                            // 最新这条，正文随最新失败原因更新），不再落裸行。只认
                            // failedHeads 记过的失败组 + 同 reqId + 60 秒内，防跨句错挂。
                            // ===== 12-12 复核修（三处，均有行号依据）=====
                            // ① 上一版注释写「从后往前搜」，但实现是 `indices.lastOrNull`，
                            //    与它替换掉的 `indexOfLast` **完全等价**——行为没变、注释是假的。
                            //    现在真的逐张从后往前找：兜底卡（configId 换了）会被发音人闸挡下，
                            //    而原音色的失败卡可能就排在它前面，只看最后一张必然找不到、
                            //    把该并的失败甩到卡外（复核员点名的「兜底卡之后的迟到失败」）。
                            // ② 上一版只验发音人、**不验正文**，违反用户 12-08 起的令
                            //    「同一文本 + 同一发音人的卡才合并」。同 reqId 可被规则拆成
                            //    旁白/对话 2~3 笔（见上方 1384 行注释），只认同 reqId+configId
                            //    会把两段不同正文的失败并进一张卡，卡头挂着别人的原因。
                            // ③ 60 秒窗锚点与重试行分支不一致（这里取卡头、那边取最新一行），
                            //    同一条链两把尺 ⇒ 长重试链的第二次失败必然掉出卡。统一取**最新一行**。
                            val gIdx = run {
                                var found = -1
                                for (k in raw.indices.reversed()) {
                                    val g = raw[k] as? Item.Group ?: continue
                                    if (!failedHeads.contains(g.head)) continue
                                    val h = list[g.head]
                                    // 同一笔重试链：UTTS 重试沿用同一 reqId
                                    if (h.reqId.isEmpty() ||
                                        (h.reqId != e.reqId && chainHeadOf[e.reqId] != g.head)
                                    ) continue
                                    // 同一发音人（configId=0 的旧日志无法判身份 ⇒ 放行）
                                    if (h.configId != 0L && e.configId != 0L &&
                                        h.configId != e.configId
                                    ) continue
                                    // 同一角色 + 同一正文（取请求行的 <b>…</b>；取不到则跳过该判据）
                                    if (h.roleName != e.roleName) continue
                                    val hText = boldBodyOf(h)
                                    val eText = boldBodyOf(e)
                                    if (hText.isNotEmpty() && eText.isNotEmpty() &&
                                        hText != eText
                                    ) continue
                                    val tailIdx = if (g.absorbError >= 0) g.absorbError
                                    else g.members.lastOrNull() ?: g.head
                                    if (!withinSeconds(list[tailIdx].time, e.time, 60)) continue
                                    found = k
                                    break
                                }
                                found
                            }
                            if (gIdx >= 0) {
                                val g = raw[gIdx] as Item.Group
                                // ===== 12-09（用户：下方的失败原因要留全）=====
                                // 旧实现把 absorbError 换成**最新**那条 ⇒ 卡头写着「失败 ×2」，
                                // 卡里却只剩第二次的原因，第一次的原因被顶掉了。
                                // 现在：第一次仍当渲染主体（第 1 次），后续失败追加进成员区，
                                // 渲染成「第 2 次 …」「第 3 次 …」，一条不丢。
                                // 追加而不覆盖还有个副作用是好的：进度条/耗时仍取主体，
                                // 不会因为后一条失败把整卡时间线打乱。
                                // ⚠️ 12-09 复核补：重建 Group 必须把**身份类字段**一起带回来
                                // （dupCount=合成几笔、isPreload=预加载卡）。漏掉会静默回默认值：
                                // 预热卡补上第二笔失败后「预」丸/预热标记丢失（历史上 standby 就栽过同款）。
                                raw[gIdx] = if (g.absorbError < 0)
                                    Item.Group(
                                        g.head, g.members, absorbError = i,
                                        g.retryCount, g.pending,
                                        dupCount = g.dupCount, isPreload = g.isPreload,
                                        standby = g.standby,
                                    )
                                else Item.Group(
                                    g.head, g.members + i, g.absorbError,
                                    g.retryCount, g.pending,
                                    dupCount = g.dupCount, isPreload = g.isPreload,
                                    standby = g.standby,
                                )
                            } else {
                                // 12-12 复核修：这里原来写作 `else if (!isDup)`，而本条路径
                                // （head<0 认领）一旦没找回卡——并发夹卡 / 超窗 / 发音人或正文
                                // 对不上——这条失败就**既不进卡、又被同文去重吞掉**：
                                // 卡上挂着「失败 ×2」丸，卡内外却一条原因都看不到，
                                // 比重复显示严重得多（复核员点名「失败行静默消失」）。
                                //
                                // 但去重本身不能整删——它防的是「重试风暴把同一句错误刷两遍」。
                                // 现在把判据收紧到它原本要防的那一种：
                                //   · 上一条**已经落成裸行**（不是被吸进卡），且
                                //   · 同一 reqId（同一笔重试链），且
                                //   · 去 HTML 后全文相同
                                // 三者同时成立才丢。任何一条不成立都照常显示——
                                // 「并进卡里的那笔」永远不会进入本分支（hadHead 分支已处理），
                                // 所以不会再出现「卡里本该有行、却被吞掉」。
                                if (!isDup) {
                                    raw.add(Item.Bare(i))
                                    lastBareErrorStripped = stripped
                                    lastBareErrorReqId = e.reqId
                                }
                            }
                        }
                    }
                    // 结果/子行：有卡归卡（SUCCESS 顺带收卡）；无卡=头部被筛掉的孤儿 → 裸行
                    e.indent > 0 && !(e.level == LogLevel.WARN && e.message.contains("次重试")) -> {
                        // 11-23 00:2x：「开始第 N 次重试」回读后 indent=1，会抢在下面 WARN 分支
                        // 之前落到这条 → 无卡时成裸行（11-22 03:1x 用户报过的「重试变黑字独立行」
                        // 在 indent 分支里又出现一次）。这里把它让给 WARN 分支：那边负责
                        //「有卡→加重试丸 / 无卡→按 reqId 找回失败卡」。
                        // 11-13「不显示」档：取消子行永不渲染。有卡时先挂进去让
                        // closeCard 把整组丢弃；无卡（组已关/头被筛掉）也直接跳过，
                        // 否则会退化成一条显示「〖已取消〗」的裸行
                        val isCancelRow = e.message.replace(RE_HTML_TAG, "")
                            .startsWith(CANCEL_MARKER)
                        if (head >= 0) {
                            members.add(i)
                            if (e.level == LogLevel.SUCCESS) closeCard()
                        } else if (e.reqId.isNotEmpty() && droppedReqIds.contains(e.reqId)) {
                            // 11-16：所属请求已被「取消不显示」整组丢弃，尾巴上的结果子行
                            // 不再落成孤立裸行（见 droppedReqIds 上方真机实锤）
                        } else if (!isCancelRow && attachResultToClosedCard(i)) {
                            // 12-09（用户令「失败和成功应该都是一个卡上的丸，应该合并」）：
                            // 成功行已挂回那张已收口的失败卡，卡头会同时出现「失败」与「成功」，
                            // 不再落成卡外裸行（旧 11-15「成功单独一条」口径作废）。
                        } else if (!isCancelRow) {
                            // ===== 11-23 23:5x（用户实报「清空日志后重新朗读，出现很多
                            // 只有『获取成功』的残留行，正文档好像被吞了」）=====
                            // 孤儿结果行 = 结果行在、它的「请求音频」行不在列表里（清空时把
                            // 在途请求的请求行清掉了、结果行随后才到；或回读时文件里只剩结果行）。
                            // 旧实现一律落成 Bare 裸行 ⇒ 屏幕上一串无主的「获取成功：N KB」。
                            // 现在：**成功类孤儿整行不显示**（脱离卡的 KB/耗时对用户没有信息量，
                            // 而它的正文在别处也找不回来）；其余孤儿（重试行等）照旧落裸行，
                            // 因为重试文案本身有信息、且下面 WARN 分支还要靠它挂失败卡。
                            val plainOrphan = e.message.replace(RE_HTML_TAG, "")
                            // 只吞「请求行整个不在列表里」的（清空日志/回读剩孤儿）；
                            // 失败卡之后补上来的成功行（同 reqId 的请求行还在）是**老版式
                            // 正常观感**（失败+重试一条卡，成功单独一条），不许当孤儿吞掉。
                            val noRequestRow = e.reqId.isEmpty() || list.none {
                                it.reqId == e.reqId && it.indent == 0
                            }
                            val isPlainSuccess = noRequestRow && e.level == LogLevel.SUCCESS &&
                                (plainOrphan.contains("获取成功") || plainOrphan.contains("获取失败"))
                            if (!isPlainSuccess) raw.add(Item.Bare(i))
                        }
                    }
                    // 规则日志一律落裸行（10-10 用户令：不进卡）。原「卡外悬置→下一张卡
                    // 做前置区」的机制整拆：搜索/筛选时收窄列表里经常没有跟得上的请求行，
                    // 悬置行等不到开卡就渲染不出来（表现为「勾了朗读规则也搜不到」）；
                    // 卡内也不再吸收规则行，避免分析行挂在无关请求卡顶造成误导
                    e.isSpeechRuleLog -> raw.add(Item.Bare(i))
                    // ===== 11-22 03:1x（用户实报「重试变成黑字独立行，跟以前不一样」）：重试行判据提到最前 =====
                    //
                    // 用户原话：「以前是第一张卡胶囊有失败+重试两个胶囊，下方再单独跟个成功记录。
                    // 现在你把第一次重试文字表示出来了，还是黑色字，跟以前不一样。」
                    //
                    // ## 真因：576c9867 与 10-12 定案打架
                    // 10-12 定案：重试行**不落行**，只在组头挂「重试N」小丸（它和失败是紧密联系的）。
                    // 该判据原本写在下面的 `else` 分支里（configId==0 才轮得到）。
                    // 但 11-21 22:5x 的 576c9867 给重试行补了**全套 MDC**（configId/书章/reqId/段号）——
                    // 动机是好的：修「重启后重试落成无主裸行、看不出在重试哪句」。
                    // 可副作用是重试行从此 `configId != 0`，被上面的
                    // `(e.configId != 0L) -> openCard(i)` **抢先命中** ⇒ 它被当成一笔新请求开卡，
                    // 于是变成「失败卡 + 重试卡（黑字正文）+ 成功裸行」——正是用户看到的走样。
                    //
                    // ## 修法：判据与分支位置解耦
                    // 重试行的身份由**正文**判定（「第 N 次重试」），与它带不带 MDC 无关；
                    // 那就必须排在 configId 分支**之前**，否则补 MDC 越多越坏。
                    // 补 MDC 的收益（书章/段号归属）不受影响：仍挂进组头，组本身带着书章。
                    // 判据用 `level == WARN && 含「次重试」`，与下面原实现完全一致，
                    // 只是位置提前；下面 else 分支里的同名判断保留（== 不可能同时命中，
                    // 但留着保证「其他主行」分支语义完整、读代码不迷惑）。
                    e.level == LogLevel.WARN && e.message.contains("次重试") -> {
                        // ===== 12-22（用户实报「卡片出现重试无结果丸」）：挂卡前必须验 reqId =====
                        //
                        // 旧判据只看「当前有没有开着的卡」（head >= 0）就 retryCount++。
                        // 并发下这是错的：A 段请求还开着，B 段的重试行先落盘，这条重试
                        // 就记到 A 卡头上 —— A 明明没失败过，却被标成「重试」；等 A 笔
                        // 迟迟没有结局，markPending 把它判成在途，丸就渲染成「重试」而不是
                        // 「请求中」，且永远等不到结果 ⇒ 用户看到的「重试无结果丸」。
                        // 真机对照（12-22 08:05–08:10 第34章 seg65 与 66..92 并发窗口）：
                        // 重试行与开着的卡分属不同 reqId 的频率很高。
                        // 现在：同 reqId（或旧日志无 reqId 无法判定）才记本卡；否则走下面
                        // 的倒查分支，按 reqId 找回它自己的失败卡。
                        if (head >= 0 && (e.reqId.isEmpty() || list[head].reqId.isEmpty() ||
                                list[head].reqId == e.reqId || chainHeadOf[e.reqId] == head)
                        ) {
                            // ①本组还开着（失败行之后、收卡之前）：记在本次开卡上且**不关组**，
                            //   后面那次失败与本次重试同属一条失败链。
                            retryCount++
                        } else {
                            // ②上一次失败已收卡 → 挂到刚收的那张**失败组**上。
                            // ⚠️ 验明身份（10-12 自审）：重试必然跟在一次失败之后，所以只认
                            // failedHeads 记过的失败组，且与它最后一条相隔不超过 60 秒——
                            // 否则请求行被筛选掉时，重试会挂到上一张不相干的组上（跨句错挂）。
                            // 两条都不满足就退回裸行，宁可多一行也别错挂。
                            // ===== 22:5x（重试 ×2）：按 **reqId 找回那张失败卡**，不只认 lastOrNull =====
                            //
                            // 旧代码只查 raw 的最后一项是不是失败组。×2 时中间会夹着
                            // 「第二次失败行」甚至其他请求，lastOrNull 就不再是目标卡 ⇒ 重试
                            // 认不出自己家、退回裸行（用户看到的「重试变成黑字独立行」）。
                            // 现在从后往前按 reqId 精确找：同 reqId + failedHeads + 60 秒内。
                            // ⚠️ 12-22 复核修：这句说的「从后往前」此前实现是 `indexOfLast`
                            // 只认 raw 最后一项——并发夹卡时末项常是别的段/别的笔的卡，
                            // 重试照样认不出自己家、退回裸行。现在真的逐张倒查
                            //（与下面 ERROR 认领分支同款），倒查无时间 break：更早的组
                            // 时间只会更早，超过 60 秒的直接 continue。
                            val gIdx = run {
                                var found = -1
                                for (k in raw.indices.reversed()) {
                                    val g = raw[k] as? Item.Group ?: continue
                                    if (!failedHeads.contains(g.head)) continue
                                    val h = list[g.head]
                                    if (h.reqId.isEmpty() ||
                                        (h.reqId != e.reqId && chainHeadOf[e.reqId] != g.head)
                                    ) continue
                                    val tailIdx = if (g.absorbError >= 0) g.absorbError
                                    else g.members.lastOrNull() ?: g.head
                                    if (!withinSeconds(list[tailIdx].time, e.time, 60)) continue
                                    found = k
                                    break
                                }
                                found
                            }
                            if (gIdx >= 0) {
                                val g = raw[gIdx] as Item.Group
                                raw[gIdx] = Item.Group(
                                    g.head, g.members, g.absorbError, g.retryCount + 1, g.pending,
                                    // ⚠️ 12-22 复核补：重建必须带身份类字段（dupCount/isPreload），
                                    // 否则「合成 N 次」回落成 1、预加载卡丢「预」标记
                                    //（12-09 复核在 ERROR 认领分支修过同款，这里漏网）。
                                    dupCount = g.dupCount, isPreload = g.isPreload,
                                    standby = g.standby,
                                )
                            } else {
                                raw.add(Item.Bare(i))
                            }
                        }
                    }
                    // ===== 11-30 19:0x（用户 16:42 场实拍：失败行被拆成新卡、全挂「请求中」）=====
                    // 「预合成失败（第 N 段）：…」「到达重试上限，由实时合成兜底」是 **WARN**，
                    // 但 11-23 给失败行补了全套 MDC（configId/reqId/段号），于是被下面
                    // `(e.configId != 0L) -> openCard(i)` 当成「一笔新请求」开了新卡：
                    //   · 原请求卡永远等不到结局 ⇒ 一直挂「请求中」；
                    //   · 失败行自己成卡头（WARN ⇒ 无丸、pending）⇒ 用户看到三行全 pending。
                    // 真机 16:42:18/48/49（reqId r1jodxwb4sjw5）三条本是一张卡。
                    // 修法：同 reqId 的失败子行归卡并收卡为失败；已收卡的（重试上限来得晚）
                    // 按 reqId 挂回刚收的失败组；都找不到才落裸行（宁可多一行，不错挂）。
                    e.level == LogLevel.WARN && (
                        e.message.replace(RE_HTML_TAG, "").let {
                            it.startsWith("预热失败") || it.startsWith("预合成失败")
                        } ||
                            e.message.replace(RE_HTML_TAG, "").contains("到达重试上限")
                        ) -> {
                        if (head >= 0 && (e.reqId.isEmpty() || list[head].reqId == e.reqId ||
                                chainHeadOf[e.reqId] == head)
                        ) {
                            members.add(i)
                            if (!e.message.contains("到达重试上限")) groupFailed = true
                            closeCard()
                        } else {
                            // 12-22 复核修：同款——原 `indexOfLast` 只认 raw 最后一项，
                            // 并发夹卡时预热失败挂不上卡；改为逐张倒查同 reqId 失败组。
                            val gIdx = run {
                                var found = -1
                                for (k in raw.indices.reversed()) {
                                    val g = raw[k] as? Item.Group ?: continue
                                    if (!failedHeads.contains(g.head)) continue
                                    val h = list[g.head]
                                    if (e.reqId.isEmpty()) continue
                                    if (h.reqId != e.reqId && chainHeadOf[e.reqId] != g.head) continue
                                    found = k
                                    break
                                }
                                found
                            }
                            if (gIdx >= 0) {
                                val g = raw[gIdx] as Item.Group
                                raw[gIdx] = Item.Group(
                                    g.head, g.members + i, g.absorbError, g.retryCount, g.pending,
                                    // ⚠️ 12-22 复核补：同款漏字段（dupCount 丢回默认 1）
                                    dupCount = g.dupCount, isPreload = g.isPreload,
                                    standby = g.standby,
                                )
                            } else raw.add(Item.Bare(i))
                        }
                    }
                    // configId 非 0 的其他主行：同样开新卡（历史遗留判据，保留兼容）。
                    // 请求行的主判据已提到 when 最前面（见该分支注释），这里只兜底
                    // 那些正文被包了 HTML、前缀判据没命中的少见情形。
                    // 12-08：兜底/跳过这类**属于本段的过程行**不单独成卡。
                    // 「使用兜底发音人：少年03 → duihuaA」原来带 configId，被下面
                    // `(e.configId != 0L) -> openCard` 当成一笔新请求开了新卡 ——
                    // 用户看到的「切备用」独立一行正是这个。现在并入当前卡。
                    e.message.replace(RE_HTML_TAG, "").let {
                        // 12-09：**备用与兜底是两回事**，两路过程行都要并进当前卡。
                        // 以前只认「使用兜底发音人」，用户显式勾了「作为备用引擎」的那一路
                        //（服务层落的是「使用备用发音人：…」）就漏了，单独成行。
                        // 12-09 复核修：还有第三种文案——fromTag/toTag 全空时服务层落
                        // 「使用备用TTS：…」（strings.xml use_standby_tts），原来没列进来
                        // ⇒ 被下面 openCard 单独成一张卡，正是本轮要修的那个 bug。
                        // 12-14（用户令「备用是同一个标签的另一条配置，兜底是换标签」）：
                        // 服务层文案随之改了措辞——备用从「使用备用发音人」改为
                        // 「使用备用配置」，且原来那句「使用备用TTS」也统一成它。
                        // ⚠️ 三个旧前缀**保留**：历史日志文件里还有它们，回看旧日志时不能漏。
                        it.startsWith("使用兜底发音人") || it.startsWith("使用备用发音人") ||
                            it.startsWith("使用备用TTS") || it.startsWith("使用备用配置") ||
                            it.contains("空音频占位")
                    } && attachProcessRow(i) -> Unit
                    (e.configId != 0L) -> {
                        openCard(i)
                        // ===== 12-10（用户实报「超时那张卡显示请求中，难道是我取消了吗」）=====
                        // 全失败 ERROR 行（超时/源错误）到达时，若上一张卡已因成功收口，
                        // 它进不了上面那条「同 reqId 吸收」分支（那里要求 head>=0），
                        // 于是落到这里单独成卡。旧代码没给它标失败终点 ⇒ markPending
                        // 把一条**终态失败**画成「请求中」，读起来像用户自己取消的。
                        // 这里补标 groupFailed：openCard 内部已 closeCard() 复位旧标记，
                        // 所以此赋值只作用于这张新卡，收卡时按失败丸渲染（不再 请求中）。
                        if (e.level == LogLevel.ERROR) groupFailed = true
                    }
                    // 其他主行（重试/备用TTS/兜底发音人/系统消息）：有卡归卡，ERROR=失败
                    // 终点收卡（标记 groupFailed）；无卡落裸行——失败链不再悬置并组（10-10 终案）
                    else -> {
                        // 重试行已在上面单独分支处理（11-22 03:1x 提到 configId 分支之前，
                        // 否则补了 MDC 的重试行会被 openCard 抢走）。这里只剩
                        // 「备用TTS/兜底发音人/系统消息」等其他主行。
                        if (head >= 0) {
                            // ===== 11-15 用户令（恢复从前）：失败+重试一条卡，成功单独一条 =====
                            //
                            // 用户原话：「以前重试就是在失败日志加一个重试胶囊，跟成功胶囊类似那种」
                            // 「就恢复从前就行了」。
                            //
                            // 必须**先判老版式失败全文条**，再走下面那道请求前缀硬闸：
                            // 失败全文条 = 错误串 + <br> + e.request.text()，而 text() 里
                            // **内嵌着「请求音频：…」**。所以「含请求音频就开新卡」那道 11-14 硬闸
                            // 会把它误判成一笔新请求 → 失败行自己开了一张新卡当卡头，
                            // 紧跟着的成功行就作为成员挂进这张卡，重试行再挂个重试丸
                            // ⇒ 用户截图里「失败 + 重试 + 成功挤成一坨」，且原请求行成了
                            // 一张永远等不到结局的孤儿卡。
                            //
                            // 正确先后：失败全文条 → 记 groupFailed/absorbError 并**收掉本卡**
                            //（渲染成「请求行 + 失败全文 +（后续重试丸）」一张卡）；
                            // 之后的重试行无卡可归 → 按上面的「挂到刚收的失败组」逻辑加重试丸；
                            // 之后若重试成功，成功行因 head<0 落成**独立裸行**（＝从前的观感）。
                            val plain = e.message.replace(RE_HTML_TAG, "").trim()
                            val isFullFail = e.level == LogLevel.ERROR && e.message.contains("<br>")
                            if (isFullFail) {
                                groupFailed = true
                                errMemberIdx = i
                                closeCard()
                            } else if (plain.contains("请求音频：") || plain.contains("请求音频:")) {
                                openCard(i)
                            } else {
                                // 老版式失败全文条（10-11）：本条含请求全文（错误 + <br> +
                                // 正文 + 发音人信息）时，让它当本组渲染主体（absorbError）——
                                // 渲染侧改画它、不再画请求主行正文，避免同一段正文出现两遍。
                                // ⚠️ 此时**不进 members**：absorbError 与成员区都会画一遍
                                //（成员区只跳过 SUCCESS），进了就双重渲染。
                                // 用「含 <br>」判别：配置为空/系统消息这类无正文的 ERROR
                                // 不进吸收（保持原样：主行正文照旧显示）。
                                members.add(i)
                                if (e.level == LogLevel.ERROR) groupFailed = true
                                closeCard()
                            }
                        } else raw.add(Item.Bare(i))
                    }
                }
            }
            closeCard()
            // 12-10 夜：整轮 build 结束仍没等到卡的过程行（旧日志/被筛掉请求行），
            // 落成裸行——宁可多一行，也不静默吞掉用户看得见的那条日志。
            if (pendingStandby.isNotEmpty()) {
                pendingStandby.values.map { it.first }.sorted().forEach { raw.add(Item.Bare(it)) }
            }

            // ===== 11-13 晚：无结局的孤儿卡、且同文随后重发成功 → 按取消丢弃 =====
            //
            // 用户图证实报：「有两个一模一样的日志，只不过是第一个没有获取成功，第二个成功了」。
            // 根因在服务端时序，不在渲染：取消（U阅 stop / 翻页 / 破窗）插在
            // 「请求行落盘之前」时（真机 system_tts.log 18:48:15~21「你怎么知道……」），
            // 那一刻 currentReqId 还是空串，logCanceled() 静默返回，取消标记无处可挂；
            // 等这笔被掐掉的合成 2 秒后终于写出请求行，它已经永远等不到结局行。
            // 于是日志里并排出现两张同文卡：前一张无结局、后一张成功。
            //
            // 为什么在渲染侧修而不是服务端补标：服务端补标只能挂到「下一笔落盘的请求行」，
            // 并发或时间窗没拿准时会把**后面那笔成功的**误标成取消，而取消组是整组丢弃的
            // ——那句话会彻底从日志消失，比现在更糟。渲染侧只做"删掉冗余的那张"，
            // 最坏情况是没删掉（退化成现状），不会吞掉真实信息，也能顺带修好已有旧日志。
            //
            // 判据三条同时成立才丢：①孤儿卡（无成功子行、无失败证据）
            // ②后面存在同文且有成功子行的卡 ③两者相隔不超过 30 秒（超窗视为不同事件）
            if (raw.size > 1) {
                // ===== 12-15：去重判据 O(n²) → O(n)（朗读中滑动的另一处主线程大头）=====
                //
                // 原实现对每张孤儿卡都从 i+1 全扫到末尾，而且每次比较都重新
                // `requestTextOf`（剥 HTML 的正则）⇒ 卡片上千张时是**百万级正则调用**，
                // 整页重建一次几十毫秒，全落在主线程上。改法不换判据、只换查法：
                //   · 每张卡的正文/时间只算一次（带缓存）；
                //   · 反向扫一遍，用「后面最近的同文卡 / 同文成功卡」两张表代替内层全扫。
                //     第二判据（后面第一张同文卡是孤儿）逐字等价；第一判据从「后面任意
                //     同文成功卡」收窄成「后面最近那张同文成功卡」——时间不单调时更远
                //     的成功卡可能才在 30 秒窗内，这时会少丢（偏保守，不会误吞），
                //     在时间单调的常见场景下等价。
                val textCache = HashMap<Int, String>()
                val timeCache = HashMap<Int, Long>()
                val successCache = HashMap<Int, Boolean>()
                fun gText(i: Int): String = textCache.getOrPut(i) {
                    val g = raw[i] as? Item.Group ?: return@getOrPut ""
                    requestTextOf(list[g.head])
                }
                fun gTime(i: Int): Long = timeCache.getOrPut(i) {
                    val g = raw[i] as? Item.Group ?: return@getOrPut Long.MIN_VALUE
                    parseLogTimeMs(list[g.head].time)
                }
                fun gHasSuccess(i: Int): Boolean = successCache.getOrPut(i) {
                    val g = raw[i] as? Item.Group ?: return@getOrPut false
                    g.members.any { groupHasSuccessSub(list[it]) }
                }
                fun isOrphan(i: Int): Boolean {
                    val g = raw[i] as? Item.Group ?: return false
                    if (g.absorbError >= 0) return false
                    if (failedHeads.contains(g.head)) return false
                    if (groupHasSuccessSub(list[g.head])) return false
                    return !gHasSuccess(i)
                }
                fun within30(i: Int, j: Int): Boolean {
                    val ta = gTime(i)
                    val tb = gTime(j)
                    if (ta == Long.MIN_VALUE || tb == Long.MIN_VALUE) return false
                    return kotlin.math.abs(tb - ta) <= 30_000L
                }

                val drop = BooleanArray(raw.size)
                val nearestSuccessByText = HashMap<String, Int>()
                val nearestSameText = HashMap<String, Int>()
                for (i in raw.lastIndex downTo 0) {
                    val g = raw[i] as? Item.Group ?: continue
                    val t = gText(i)
                    if (t.isEmpty()) continue
                    if (isOrphan(i)) {
                        // ① 孤儿卡 + 后面存在同文且有成功子行的卡（30 秒内）→ 按取消丢弃
                        nearestSuccessByText[t]?.let { j ->
                            if (within30(i, j)) drop[i] = true
                        }
                        // ② 连续同文孤儿只留最后一张：后面**最近**一张同文卡若也是孤儿
                        //    且在 30 秒内 → 本张是重复（单张孤儿不丢，仍可能是真的卡住）
                        nearestSameText[t]?.let { j ->
                            if (isOrphan(j) && within30(i, j)) drop[i] = true
                        }
                    }
                    // 两张表都在判完本张之后再更新（内层扫描只看「本张之后」的卡）。
                    nearestSameText[t] = i
                    if (gHasSuccess(i)) nearestSuccessByText[t] = i
                }
                if (drop.any { it }) {
                    val kept = ArrayList<Item>(raw.size)
                    raw.forEachIndexed { idx, it -> if (!drop[idx]) kept.add(it) }
                    raw.clear()
                    raw.addAll(kept)
                }
            }

            // ===== 11-30（用户实报「显示三张成功我还以为都成功了还显示3次」）：同段重复合成合并 =====
            //
            // ## 现象与用户诉求
            // U阅 对同一段会重复提交（重提 / 重试链 / 播放与预热双跑）。日志页此前一笔一张卡：
            // 真机 system_tts.log 11:37:39、11:37:42、11:37:48 三段「第11章 段101」各出一张
            // 「获取成功」卡，用户读成「三个不同的成功结果」，实际是**同一段做了三次**。
            // 诉求：同一段只留一张卡，状态取最后一次结果，另用灰字交代「其实做了 N 次」。
            //
            // ## 合并键（每项都必要，别删）
            //   书 + 章 + 段号 +（configId, roleName）+ 正文
            //   · 段号：唯一的段落定位依据。段号 <0（旧日志 / 第三方没带）一律不合并；
            //   · configId/roleName：**换过音色的不算重复**（用户口径），各留各的卡；
            //   · 正文：同一段会被拆成「旁白 + 对话」两笔（produceSegments 并发 2），
            //     段号相同但正文与音色都不同；若只按段号合并会把两半正文吞掉一半
            //     ——那正是 11-14/11-16 用户反复实报的「二合一」事故，反向重犯不得。
            //
            // ## 只合并**两边都已收口**的卡
            // 前一张若还挂着「请求中」，此时把它丢掉，它随后到达的成功行就失去归组、
            // 落成一条无主「获取成功」裸行（11-16 用户实报「日志末尾出现两个单独的
            // 获取成功卡片」）。所以在途那一笔先单独显示，等它出结果后下次 build 自然合并。
            //
            // ## 时间窗 [SAME_SEG_MERGE_WINDOW_SEC]
            // 只合并 5 分钟内的重复。跨小时再听同一段是**另一次操作**，合并会抹掉真实历史；
            // 而重提/重试链的跨度（看门狗 180s、批预算 120s）都落在这条窗内。
            //
            // ## 与既有语义的边界（改动前逐条核过）
            //   · 缓存命中不出卡：命中路径根本不发事件，这里没有可合并的卡，不受影响；
            //   · 让路不出卡：同上；
            //   · 失败红行可见：**被合并卡里的真失败行（ERROR）搬进保留卡的成员区**，
            //     卡头因此同时挂「失败 ×N」与最终结果丸（成功/失败），失败原因按
            //     「第 N 次 …」逐条红字列在请求行上方——先失败后成功的全过程都看得见。
            //     （12-12 用户定案。此前是「中间失败整卡丢弃、只留灰字『合成 N 次』交代」，
            //      而那句灰字已于 12-01 按用户令删除 ⇒ 那段历史在正文日志里彻底无痕，
            //      用户实报「正常日志里错误没显示」。取消行/取消卡仍不搬：取消不是失败。）
            //   · 段号排序（书→章→段）：合并只吃掉同键的重复卡，保留卡位置不变，
            //     排序键不受影响。
            val mergeDropped = ArrayList<Pair<List<Int>, Int>>()  // (被丢卡的全部条目下标, 保留卡在 raw 的下标)
            val mergeDropTarget = HashMap<Int, Int>()             // 被丢卡 raw 下标 → 合并到的卡 raw 下标
            val mergeHeadOf = HashMap<Int, Int>()                 // raw 下标 → 该卡 head 的 list 下标
            if (raw.size > 1) {
                val lastOfKey = HashMap<String, Int>()            // 合并键 → 上一次同类卡在 raw 的下标
                val dupCountOf = IntArray(raw.size) { 1 }         // raw 下标 → 该卡累计的合成笔数
                // ===== 12-12（用户令「肯定要显示全过程啊，不然日志有啥用」）=====
                // 被丢弃的重复卡里若有**真失败行**（ERROR：源错误/超时/获取失败），
                // 索引搬进保留卡：卡头「失败 ×N + 成功」双丸，卡内按「第 N 次 …
                // 原因」逐条红字（渲染在 failIdxList，正文被 failReasonOnly 剥掉，
                // 不会重复正文）。取消行/取消卡（SUCCESS+〖已取消〗）不搬——取消不是失败。
                // 链路合并（A→B→C）时 A 的失败行必须随 B 一起带到 C，所以按 raw 下标累积。
                val carryFailsOf = HashMap<Int, MutableList<Int>>()
                val dropRaw = BooleanArray(raw.size)
                for (ri in raw.indices) {
                    val g = raw[ri] as? Item.Group ?: continue
                    mergeHeadOf[ri] = g.head
                    val e = list[g.head]
                    if (e.paraIndex < 0) continue
                    if (e.bookName.isBlank() && e.chapterTitle.isBlank()) continue
                    val text = requestTextOf(e)
                    if (text.isEmpty()) continue
                    // ===== 12-08（用户实报「清空音频重读，日志只显示一遍」）=====
                    // 合并键**必须带上遍号**，否则「用户手动清空缓存后重新朗读」会被
                    // 当成「同一次合成过程里的重复提交」吃掉，只留最后一张卡 +
                    // 灰字「合成 N 次」——用户看不到自己那几次操作。
                    //
                    // 判据依据（12-08 真机日志逐条还原，用户读了同一章 3 遍）：
                    //   · 第1遍 22:32:57 play → 22:33:24 stop
                    //   · 第2遍 22:33:36 play → 22:33:59 stop
                    //   · 第3遍 22:35:13 play → 22:35:47 stop
                    // 三次 configId 前两次相同（沐阳/通义千问），正文/段号全同，
                    // 旧键完全相同 ⇒ 前两遍被合成一张卡，用户侧表现＝「第一份没了」。
                    // 第3遍因换了音色（女声/VV 猫箱）configId 不同才侥幸留下。
                    //
                    // 为什么用遍号而不是「缩短时间窗」：重试链（看门狗 180s、批预算
                    // 120s、单笔超时 350s）确实需要 300s 窗才能合并，缩短会把重试刷屏。
                    // 而遍号已经能把「同一次播放在重试」与「用户又点了一次播放」分开
                    // ——这正是两者语义上的真实差别。
                    //
                    // ⚠️ 遍号口径必须与排序段一致：同 reqId 的行沿用首见遍号
                    // （reqSessOfMerged 就是排序期那份 reqSessOf，由 run 块带出），
                    // 否则一张卡的行会被拆到两个遍、合并结果不稳定。
                    // 无 reqId 的行（规则/系统行）段号本就 <0、走不到合并，取 0 即可。
                    val mergeSess = reqSessOfMerged[e.reqId] ?: 0
                    // ===== 12-22（用户实报「怎么可能失败×22？每一次只有两次机会」）=====
                    // 合并键必须带**请求号**。键此前只到「遍→书→章→段→音色→正文」，同段被
                    // U阅 重提 12 笔时全部撞成一件：
                    //   · 12 张「原音色失败卡」合成一张，被丢卡的 22 条 ERROR 全搬进保留卡
                    //     ⇒ 卡头「失败 ×22」；可真实过程每一笔只有 2 次机会（首次 + 1 次重试），
                    //     卡上最多只能是「失败 ×2」——卡头数字与时间线读出来的次数直接打架。
                    //   · 12 张「兜底成功卡」同样合成一张，位置沉到最后一笔之后。
                    // 一笔请求（一个 reqId）＝一次「首次→重试→兜底」的完整过程，合并只允许发生在
                    // 同一笔请求内部；跨请求一律各留一张，失败次数才不会被跨请求累加。
                    // 重提噪音本身是 U阅 源头的毛病（12-22 23ea3893 已停同段重提），
                    // 展示层不靠「合并成一个假次数」去圆。
                    val key = mergeSess.toString() + "\u0000" +
                        e.bookName + "\u0000" + e.chapterTitle + "\u0000" + e.paraIndex +
                        "\u0000" + e.configId + "\u0000" + e.roleName + "\u0000" + text +
                        "\u0000" + e.reqId
                    val prev = lastOfKey.put(key, ri)
                    if (prev == null) continue
                    val prevG = raw[prev] as? Item.Group ?: continue
                    // 被丢的那张必须已经收口（见上方注释），否则先各留各的
                    val prevHasOutcome = prevG.absorbError >= 0 || failedHeads.contains(prevG.head) ||
                        prevG.members.any { groupHasSuccessSub(list[it]) }
                    if (!prevHasOutcome) continue
                    if (!withinSeconds(list[prevG.head].time, e.time, SAME_SEG_MERGE_WINDOW_SEC)) continue
                    dropRaw[prev] = true
                    dupCountOf[ri] = dupCountOf[prev] + 1
                    mergeDropTarget[prev] = ri
                    // 12-12：搬失败行（含链路已搬来的）。prevG.absorbError 那条是
                    // 「源错误：…<br>正文…」的整条 ERROR 行——搬进成员区后由
                    // failIdxList 统一渲染，`failReasonOnly` 只取原因、正文不重复。
                    val ownFails = buildList {
                        if (prevG.absorbError >= 0 && list[prevG.absorbError].level == LogLevel.ERROR)
                            add(prevG.absorbError)
                        prevG.members.forEach { if (list[it].level == LogLevel.ERROR) add(it) }
                    }
                    val carried = carryFailsOf[prev]
                    if (ownFails.isNotEmpty() || !carried.isNullOrEmpty()) {
                        carryFailsOf.getOrPut(ri) { ArrayList() }.apply {
                            carried?.let { addAll(it) }
                            addAll(ownFails)
                        }
                    }
                    mergeDropped.add(
                        (listOf(prevG.head) + prevG.members +
                            listOfNotNull(prevG.absorbError.takeIf { it >= 0 })) to ri
                    )
                }
                if (dropRaw.any { it }) {
                    val kept = ArrayList<Item>(raw.size)
                    raw.forEachIndexed { idx, item ->
                        if (dropRaw[idx]) return@forEachIndexed
                        val g = item as? Item.Group
                        if (g != null && dupCountOf[idx] > 1) {
                            // 12-12：把被合并卡的真失败行并进成员区。顺序按条目下标
                            //（= 日志先后），「第 N 次」编号本来就按清单下标排，不必手动插位。
                            val carried = carryFailsOf[idx]
                            val members = if (carried.isNullOrEmpty()) g.members
                            else (g.members + carried).distinct().sorted()
                            kept.add(
                                Item.Group(
                                    g.head, members, g.absorbError, g.retryCount,
                                    g.pending, dupCountOf[idx], isPreload = g.isPreload,
                                    standby = g.standby,
                                )
                            )
                        } else kept.add(item)
                    }
                    raw.clear()
                    raw.addAll(kept)
                }
            }

            // ===== 11-15：「没有结局」的卡片如实挂一枚「请求中」 =====
            //
            // 用户定稿口径（第二轮原话）：「不想要被误标，你可以显示请求中，
            // 然后他的结果是取消或者是成功，或者是怎么样？」
            // ⇒ 这里**不做任何"它大概是被掐掉了"的推断**，只回答一个问题：
            //    这张卡到现在有没有拿到结局行？没有 → 请求中。
            //    （先前那版按「后面已出现新请求」猜成「已取消」，属于误标，已撤。）
            //
            // 判据＝无成功子行、无失败证据（未吸收失败全文、不在 failedHeads）。
            // 覆盖两种真实情形，且都不需要区分：
            //   ①真的在途（并发预取中，结果还没回来）；
            //   ②取消标记落盘早于请求行、`logCanceled()` 静默返回留下的半途请求
            //     （永远等不到结局，就一直是"请求中"——这是如实描述，不是猜测）。
            // 一旦成功/失败/取消行进入本组，pending 随重组自动消失、改为成功/失败丸。
            if (markPending) {
                for (ri in raw.indices) {
                    val g = raw[ri] as? Item.Group ?: continue
                    if (g.pending) continue
                    if (g.absorbError >= 0) continue
                    if (failedHeads.contains(g.head)) continue
                    if (g.members.any { groupHasSuccessSub(list[it]) }) continue
                    // ===== 12-22（用户实报「失败卡上还挂着请求中」）=====
                    // 卡内已有的**真失败行**（源错误/超时/获取失败）就是结局证据，只是没走
                    // absorbError。「失败丸 + 请求中」同框自相矛盾，这里一并挡掉。
                    // 正常路径下续卡并入的那一笔会带上成功行、根本走不到这里；
                    // 这一条只兜底「失败行在、结局行还没落盘」的半截卡与历史日志。
                    if (g.members.any { list[it].level == LogLevel.ERROR }) continue
                    if (list.getOrNull(g.head)?.level == LogLevel.ERROR) continue
                    // 11-30 复核修：重建 Group 必须带上 dupCount，否则「合成 N 次」
                    // 灰字会回落成 1；该卡若一直收不了口就永久丢计数。命名参数写法
                    // 的好处正在此——新增字段时不会静默丢，但这里是**位置参数**混命名，
                    // dupCount 是第 6 个，必须显式给。
                    raw[ri] = Item.Group(
                        g.head, g.members, g.absorbError, g.retryCount,
                        pending = true, dupCount = g.dupCount, isPreload = g.isPreload,
                        standby = g.standby,
                    )
                }
            }

            // 插书条/章节签/日期签 + 建条目→列表项映射
            //
            // 层级（方案 A，11-10 用户拍板）：书 > 章 > 日期 > 行。
            // 三者都只在「变化处」出现：同书连续不重复画书条，同章连续不重复画章节签，
            // 同一天不重复画日期签——所以正常阅读时一屏最多各一条，不会顶掉正文。
            // ⚠️ 书/章取的是**锚点条目**（组头或裸行）自身的字段：请求行才带书章，
            // 结果子行/插件行没有，用它们判断会漏。
            val finalItems = ArrayList<Item>(raw.size + 8)
            val map = IntArray(list.size) { -1 }
            var lastDate: String? = null
            // 11-11：书条/章条改吸顶后不再需要这两个游标（原用于判断「换书/跨章处插签」）

            // 先统计每本书/每章各有多少条（书条/章节签要显示「N 条」键 + 首条下标）
            fun anchorOf(item: Item): Int = when (item) {
                is Item.Bare -> item.index
                is Item.Group -> item.head
                else -> -1
            }
            val bookCount = HashMap<String, Int>()
            val bookStart = HashMap<String, Int>()            // 书 -> 首条目下标
            val chapterCount = HashMap<Pair<String, String>, Int>()
            val chapterStart = HashMap<Pair<String, String>, Int>()  // (书,章) -> 首条目下标
            raw.forEach { item ->
                val ai = anchorOf(item)
                if (ai < 0) return@forEach
                val e = list[ai]
                if (e.bookName.isBlank()) return@forEach
                bookCount[e.bookName] = (bookCount[e.bookName] ?: 0) + 1
                if (!bookStart.containsKey(e.bookName)) bookStart[e.bookName] = ai
                if (e.chapterTitle.isNotBlank()) {
                    val k = e.bookName to e.chapterTitle
                    chapterCount[k] = (chapterCount[k] ?: 0) + 1
                    if (!chapterStart.containsKey(k)) chapterStart[k] = ai
                }
            }

            raw.forEachIndexed { ri, item ->
                val anchorIdx = anchorOf(item)
                if (anchorIdx >= 0) {
                    val e = list[anchorIdx]
                    // 11-11：书条不再插入列表流——改由上层吸顶渲染（用户令置顶）。
                    // 这里只负责日期签。
                    // ⚠️ 11-13 深夜：原来这里还记「换章处第一条」给章首底色用，
                    // 用户最终口径改为「日志内容是章节名才加底色」——判据只依赖该行
                    // 自己的正文与 chapterTitle，不再需要这张「章首条目」表，已整套删除。
                    val t = e.time
                    if (t.length >= 10) {
                        val d = t.substring(0, 10)
                        if (d != lastDate) {
                            finalItems.add(Item.Header(d))
                            lastDate = d
                        }
                    }
                }
                // finalItems.size 即本 item 即将占据的下标
                when (item) {
                    is Item.Bare -> map[item.index] = finalItems.size
                    is Item.Group -> (listOf(item.head) + item.members)
                        .forEach { map[it] = finalItems.size }
                    else -> {}
                }
                finalItems.add(item)
            }
            // ===== 11-30：被合并掉的重复卡，其条目也指到保留卡所在的列表项 =====
            //
            // 不补这一步会有真 bug：`map` 初值是 -1，而 `listItemFor` 在 -1 时**退回
            // 条目下标直用**（`else entryIndex`）——于是搜索/「回原位」/多选定位命中
            // 被合并掉的那一笔时，会滚到一个风马牛不相及的位置。
            // 合并链要**顺着 dropTarget 走到链尾**：A→B→C 的连锁合并里，A 的条目
            // 最终应落到 C 那张卡上（B 自己也被丢了）。
            if (mergeDropped.isNotEmpty()) {
                fun resolveKeptRaw(start: Int): Int {
                    var k = start
                    var guard = 0
                    while (true) {
                        val nxt = mergeDropTarget[k] ?: return k
                        k = nxt
                        if (++guard > 64) return k
                    }
                }
                mergeDropped.forEach { (droppedIdxs, keptRaw) ->
                    val finalRaw = resolveKeptRaw(keptRaw)
                    val keptHead = mergeHeadOf[finalRaw] ?: return@forEach
                    val target = map[keptHead]
                    if (target < 0) return@forEach
                    droppedIdxs.forEach { map[it] = target }
                }
            }
            // 吸顶信息：取本批日志里**最后一条**带书章的条目。
            //
            // ⚠️⚠️ 11-11 关键修正（用户实报两件事：「都换新书读了，顶部没自动更新书」
            //      「如果选择全部书籍，顶部竟然还用某一本书，这也不合适」）：
            // 原实现取 `firstOrNull` —— 列表是**按时间正序**的（最早的在前、新日志追加在尾，
            // 自动滚动也是 scrollToItem(lastIndex) 滚到底），所以 firstOrNull 拿到的是
            // **列表里最旧**的那条书章。于是：
            //   · 换新书之后，顶部仍然显示最早读过的那本书 ⇒ 用户看到「没自动更新」；
            //   · 选"全部书籍"时，顶部也固定显示最旧那本 ⇒ 用户看到「竟然还是某一本书」。
            // 这两条其实是同一个 bug，不是两个。取**最后一条**才是"当前正在读的那本"。
            //
            // 另外保留回落（列表里完全没有带书章的条目时用最近一次朗读上下文），
            // 防止日志被清空/过滤光后顶部整个空掉。
            val latestWithBook = list.lastOrNull { it.bookName.isNotBlank() }
            // 语义要分清：列表里有书章条目 ⇒ 用它（哪怕章为空，那是"这本书确实没有章"，
            // 不能拿别的书的章来补）；列表里一条都没有 ⇒ 才回落到 fallback。
            val pBook = if (latestWithBook != null) latestWithBook.bookName else fallbackBook
            val pChapter = if (latestWithBook != null) latestWithBook.chapterTitle else fallbackChapter
            val pKey = pBook to pChapter

            // ===== 11-11 吸顶跟随：逐项扫出「每个列表项属于哪本书哪一章」=====
            // 用户令「全部日志我划到哪就显示哪本书的信息」。
            // 做法：顺扫 finalItems，遇到带书章的条目就把"当前书章"更新掉并记给这一项；
            // 没有书章的项沿用上一个（同一本书里连续日志同书同章，不必重复取）。
            // 成本 O(n)、只建两个数组，与 entryToList 同量级；只在 build 时算一次，
            // 不进滚动热路径——滚动时只做一次下标查表。
            // 11-21 17:5x（用户实报「正文全是245章，吸顶却写第244章」）：**撤销 12:5x 的
            // isPreload 跳过**。当初跳过的理由是预加载卡按发生时间插在播放卡中间、
            // 会带着吸顶章名来回跳（244↔245）；14:2x「书→章→段」排序上线后预加载卡
            // 已插到正文正确位置，不再来回跳。跳过反而成了新 bug：单链线性补货后
            // 几乎所有卡都 isPreload=true，全部跳过的结果是 itemBookArr 恒停在
            // 「排序位置在 245 之前」的 244——用户视口里明明全是 245 的卡。
            // 现在吸顶跟随重新覆盖全部带书章的卡（含预加载卡）。
            // 11-30 03:0x 复核订正：dispatch 自 11-23 19:5x 起**不再整卡丢弃跨章预加载卡**
            //（SystemTtsService 的 preloadFilterDisabled=false 分支只算出 crossChapter、
            // 留作失败行归类，并不 return）——旧说法「跨章卡不落日志页」已作废。
            // 不串位的真正保证是 build 的「书→章→段」排序：跨章备货卡会排到它自己那一章
            // 的段下面，吸顶跟随可见卡片。⚠️ 但 latestWithBook 取的是排序后最后一章的卡，
            // 跨章卡在场时仍要点装截图核吸顶章名（检验清单 R9）。
            val itemBookArr = Array(finalItems.size) { "" }
            val itemChapterArr = Array(finalItems.size) { "" }
            run {
                var cBook = ""
                var cChapter = ""
                finalItems.forEachIndexed { li, it ->
                    val ai = anchorOf(it)
                    if (ai >= 0 && ai < list.size) {
                        val e = list[ai]
                        if (e.bookName.isNotBlank()) {
                            cBook = e.bookName
                            cChapter = e.chapterTitle
                        }
                    }
                    itemBookArr[li] = cBook
                    itemChapterArr[li] = cChapter
                }
            }

            return LogGroups(
                items = finalItems,
                // ⚠️ 传**重排后**的 list（不是入参 input）：items 里的下标全是按它算的
                entries = list,
                entryToList = map,
                failedHeads = failedHeads,
                pinnedBook = pBook,
                pinnedChapter = pChapter,
                pinnedChapterCount = if (pChapter.isBlank()) 0 else (chapterCount[pKey] ?: 0),
                pinnedBookCount = if (pBook.isBlank()) 0 else (bookCount[pBook] ?: 0),
                bookTotal = bookStart.size,
                itemBook = itemBookArr,
                itemChapter = itemChapterArr,
            )
        }
    }
}

@OptIn(
    ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class,
    ExperimentalLayoutApi::class // FlowRow（头部药丸链换行）
)
@Composable
internal fun LogScreen(
    modifier: Modifier,
    list: List<LogEntry>,
    listState: LazyListState = rememberLazyListState(),
    // ===== 11-16 晚：滚动三态（用户定稿状态机）=====
    // FOLLOW_PLAYING（默认）=温和跟随：朗读行始终拉回视口 5% 锚点（固定头正下方，
    //   日志区第一行，11-18 用户令「放顶部」）；
    //   此态下用户手动拖拽 → onScrollModeChange(NATURAL)（被动自然，复位浮钮接管）；
    // NATURAL=自由浏览：温和跟随与自动滚底都门控关闭，什么都不自动滚；
    //   朗读行不在列表顶部（吸顶区正下方）且在朗读中 → 出现复位浮钮（点它=切回 FOLLOW_PLAYING）；
    // FOLLOW_LATEST=新日志到达自动滚底：拖拽期间不强拉、**松手不弹回**
    //   （11-17 放宽，参照最早「实时最新」勾选版——旧版「松手立马回底」被用户
    //   实报「一松手就到最新的位置了…应该再留一个宽松的效果」）；
    //   取消（吸顶「最新」胶囊再点）→ 回 FOLLOW_PLAYING。
    // 入口：吸顶行最右「最新」胶囊（PinnedLogHeader）；复位浮钮见下方 AnimatedVisibility。
    autoScrollToBottom: Boolean = false,
    scrollMode: com.github.jing332.tts_server_android.compose.systts.ScrollMode =
        com.github.jing332.tts_server_android.compose.systts.ScrollMode.FOLLOW_PLAYING,
    onScrollModeChange: (com.github.jing332.tts_server_android.compose.systts.ScrollMode) -> Unit = {},
    // 非空时命中项加背景高亮(定位用，不过滤列表)
    searchQuery: String = "",
    // 多选模式：长按条目进入（1003；顶栏 ☑ 已删，退多选=返回键/复制后自动退）。跨条复制
    // 走本模式而非 compose selection——条目滚出视口被回收后选区仍悬挂其 selectableId，
    // 拖柄重算查表即崩（上游至今未修，详见 1002 记录）
    selectionMode: Boolean = false,
    // 勾选的日志（以条目对象为键：对列表增删/筛选重排免疫；time 毫秒级，同值碰撞可忽略）
    checkedEntries: Set<LogEntry> = emptySet(),
    onToggleCheck: (LogEntry) -> Unit = {},
    // 长按拖动多选（1003）：长按任意条目＝立刻进多选并勾上它，按住拖动＝划过的条目连续
    // 勾选、拖回缩小范围。仅 dragSelectEnabled=true 的页面启用——转发器日志没有多选 UI
    dragSelectEnabled: Boolean = false,
    onEnterSelection: () -> Unit = {},
    onCheckedChange: (Set<LogEntry>) -> Unit = {},
    // 归组结果（10-06 全链卡）：由 TtsLogScreen 传入同一实例（搜索跳转要用映射）；
    // 缺省内部构建。转发器按位置传参、不传此参，走内部构建、全裸行零影响
    groups: LogGroups? = null,
    // 11-14「一键复位」：正在朗读段的播放快照（书名/章名/正文前缀/本章总段数）。
    // 非空且 playing=true 时：①头部进度行显示 ②复位浮钮启用 ③匹配卡加描边。
    // null = 没在朗读（U阅 停止/文件过期），全部相关 UI 隐藏，浮钮退回 ⇊ 跳底部。
    // 12-26：改收 **State**，不收支表快照。原因是快照是 200ms 级心跳/段切换驱动的，
    // 收成普通参数时每次变化都会让本组件（含整条日志流）重组一次；而真正需要它的只有
    // 「正在朗读」匹配与复位浮钮，两者都只在 effect / 结果 State 上消费。
    // null = 本页不关心朗读态（转发器日志页），行为与改前一致。
    playingSnapshotState: androidx.compose.runtime.State<
        com.github.jing332.tts_server_android.service.systts.help.ReadProgressReader.Snapshot?>? = null,
    // 11-22 02:2x 用户令「还是别要这个底部的悬浮窗了」：底部固定缓存提示整撤。
    //
    // 撤除理由（用户装机实测后的判断）：它压在日志正文上，且与吸顶进度行信息重复
    //（吸顶第二行已经有「当前：… ｜ 缓存：…」）。用户 00:3x 要它时的动机是
    //「翻到列表末端也能看到读数」，实测下来这条常驻浮层比多滑一下更碍眼。
    // 数据源仍在吸顶进度行，读数不会因此丢失。
    // 「原文」定位键（用户 10-08 午后 甲方案）：非空=true=当前处于筛选/搜索态，
    // 卡右上角显示小键；点击回调把该条目交回上层（清筛选+跳完整流原位）
    showLocateKey: Boolean = false,
    onLocateOriginal: (LogEntry) -> Unit = {},
    // 定位高亮：命中条目黄底闪现（完整流里看到前后文），上层 2s 后清除
    locateHighlight: LogEntry? = null,
    // 书籍条右侧「切换书」（11-10 方案 A）：null=不显示切换入口（如转发器日志页）
    onSwitchBook: ((String) -> Unit)? = null,
    // 点章节签跳章：上层可借此同步「当前章」用于筛选联动
    onJumpToChapter: ((book: String, chapter: String) -> Unit)? = null,
    // 11-20「日志栏喇叭」（用户令：像阅读里的喇叭功能）：
    // 请求卡右侧的键，**单击/长按各一个动作**。
    //
    // ===== 12-06 改版（用户定稿）=====
    // 旧版：单击=试听、长按=菜单（重新合成/从这段开始读）。
    // 现改为：
    //   ① 单击 = **从这段开始朗读**（通知 U阅 朗读服务从该段起连续朗读，可跨章）；
    //   ② 长按 = **播放本段音频**（旧"试听"动作原样保留，只是从单击挪到长按）；
    //   ③ 「重新合成」**删除**（用户判断「感觉 UTTS 里这个没用」）。
    //      （它原本是"删掉该段 wav 缓存后走整链重合成一遍"，是换角色音色后让
    //       长期缓存跟着变的唯一入口；删掉后换音色要让旧段变声只能清全部音频缓存。
    //       用户已知悉并选择删除。）
    // 图标从 🔊 改成 ▶：单击语义已从"试听（不打断朗读）"变成"从这段开始朗读
    //（会跳段、打断朗读）"，误触代价不同，图形要让行为一眼可辨。
    //
    // 判据：必须有 onSpeakerAction（宿主提供）；书/章/段任一缺失则不画键。
    // 段号 paraIndex 是本页唯一可靠的定位依据（日志行由 U阅 的 Bundle 带入）。
    //
    // ===== 12-11（用户晚定稿）：键常驻，「能不能读」改由点击回执回答 =====
    // 沿革：12-11 白天定过「做不到就不画这个键」，判据是 U阅 的存活心跳；同一晚用户
    // 在真机上否掉了它——跨进程采样最快只有秒级，而键是常驻 UI，任何滞后都表现为
    // 「键在、点不动」（06:17:40「朗读命令书不匹配，丢弃」就是一次完全静默的失败）。
    // 现在只要数据齐全（书/章/段都在）就画键；点了没执行由宿主用回执提示，
    // 失败文案见 TtsLogScreen 的 onSpeakerAction。
    // ⚠️ 也别退回拿 playingSnap（15 秒**朗读**心跳）当判据：U阅 开着书没念时它是空的，
    // 会把「没在读、正想从日志页起读」这个主用途整个打死。
    onSpeakerAction: ((entry: LogEntry) -> Unit)? = null,
    // 12-06：长按＝播放本段音频（原「11-20 试听这一段」）。
    // 有缓存播成品、没缓存现场合成；两条路都用独立播放器，**不打断** U阅 正在进行的朗读。
    // null=长按什么都不做（只保留单击的"从这段开始朗读"）。
    onPlaySegment: ((entry: LogEntry) -> Unit)? = null,
    // 章条右侧「切换章」键（11-11 用户指出「切换书有键、切换章没有」）：
    // 与「切换书」对称——书条右端弹书单，章条右端弹章节列表。
    // 始终传非 null（用户令「始终显示」）：只有一章的书也显示，点了能看见确实只有一章。
    onSwitchChapter: ((book: String, chapter: String) -> Unit)? = null,
    // 视野书章回传（11-11）：吸顶区要显示"你划到了哪本书哪一章"，
    // 而列表滚动状态只在本组件内，故用回调把结果抛给上层。
    // 只在**值变化**时回调一次（内部做了比较），不会逐帧触发。
    onViewChanged: ((book: String, chapter: String) -> Unit)? = null,
    // 12-15：非 0 变化时强制重发一次当前视野书章（退出错误视图后让吸顶立即跟上，
    // 否则 visibleBookChapter 没变、LaunchedEffect 不会重跑，吸顶停在旧值）。
    viewSyncTick: Int = 0,
    // 是否停在列表最底部（11-15 新增）：给吸顶书章的「跟随最新 vs 跟随视线」判据用。
    // 背景：「最新日志」胶囊删掉后，原来的开关（autoFollow）没了，但这条映射本身
    // 仍成立——用户 11-13 要「顶部章节名，两个都要：又要最新又要滚动」。语义从
    // "勾选了实时"退化成"你此刻是不是就在底部"：在底部=在看最新，顶部显示最新
    // 那条的书章；往回翻=顶部跟视线。判据免费，不需要新控件。
    onAtBottomChanged: ((atBottom: Boolean) -> Unit)? = null,
    // 「切过去」触发计数（11-11）：每次点提示条 +1，用来强制重启自动滚底的 LaunchedEffect。
    // 见下方 autoScrollToBottom 的 LaunchedEffect 注释：只靠 list.size/autoScrollToBottom
    // 两个 key 时，"本来就开着实时最新"的情况不会滚动。
    jumpToLiveTick: Int = 0,
    // 12-10 白：空列表占位文案。null=用通用「列表为空」。
    // 用途：**「错误」筛选态下本来就该空**（没有失败行），若还写「列表为空」，
    // 用户会以为是日志丢了/筛选又坏了。上层按 vm.isErrorsOnly() 传专用文案。
    emptyText: String? = null,
    // 12-21 二次（用户实报「重启 TTS 后日志页从零到有几秒」）：
    // **装载中**与「确实没有日志」是两件事，过去共用同一个空态分支——磁盘回读还没
    // 回来时列表自然是空的，于是先画了几秒「列表为空」，用户看到的是"明明有日志
    // 却说没有"。装载中给圆圈 + 加载文案（与配置列表同一观感，那个页面
    // ListManagerScreen 用的就是 CircularProgressIndicator），装载完且真的没有才写空态。
    loading: Boolean = false,
) {
    // 12-12 晚：底栏改固定，本页不再需要「到底是否回显」的豁免
    //（11-17 那个 showAtBottom=false 是为了避开「到底→弹回→遮挡最后一条」的震荡，
    //  底栏不再隐藏后该震荡不存在，ControlBottomBarVisibility 一起退役）。
    val scope = rememberCoroutineScope()
    val view = LocalView.current
    val context = LocalContext.current
    // 非空时显示日志快捷面板（点请求卡触发，锚定"请求音频"主行）
    var quickPanelEntry by remember { mutableStateOf<LogEntry?>(null) }
    quickPanelEntry?.let { entry ->
        com.github.jing332.tts_server_android.compose.systts.log.LogQuickPanel(
            onDismissRequest = { quickPanelEntry = null },
            entry = entry,
        )
    }
    // 长按拖动手势要用到的最新值（pointerInput(Unit) 不随重组重启，一律走 State 读）
    val haptics by rememberUpdatedState(LocalHapticFeedback.current)
    val currentChecked by rememberUpdatedState(checkedEntries)
    val currentOnEnterSelection by rememberUpdatedState(onEnterSelection)
    val currentOnCheckedChange by rememberUpdatedState(onCheckedChange)

    // 归组结果：外部传入优先，否则内部构建（缓存随列表重建）
    val builtGroups = remember(list, groups) { groups ?: LogGroups.build(list) }
    val currentGroups by rememberUpdatedState(builtGroups)

    // ⚠️ 11-15 二合一真正的根因（用户两张图实锤）：
    // LogGroups.build() 内部会 `regroupByReqId(input)` 做稳定重排，返回的
    // Item.head / members / Bare.index **全是重排后的下标**；而调用方传进来的 `list`
    // 是**原始顺序**。此前渲染一律写成 `list[item.head]`，只要重排真的发生
    //（并发交错落盘时才会发生），下标就整体错位 ⇒ 出现「两条请求并进一张卡、
    // 第二条被画成绿字成员、成功丸张冠李戴」。早已聚好时重排是恒等变换、下标一致，
    // 所以这个 bug 表现为**偶发**，一直没被抓到。
    // 现在统一走 renderList：它就是 build 内部那份重排后的列表。
    val renderList: List<LogEntry> =
        if (builtGroups.entries.isNotEmpty()) builtGroups.entries else list

    // ===== 11-14「正在朗读」卡片匹配 + 复位高亮 =====
    //
    // 匹配键：**段号**（次选：章名 + 正文前缀，仅作旧日志兜底）。
    //
    // ## 为什么 11-16 从「正文前 12 字」改成段号
    //
    // 旧键只认正文前缀，而 U阅 上报的 segText 是**整段原文**、日志里每一笔却是
    // 段内切片。一段「1 旁白 + 2 对话」被拆成 3 笔时，只有旁白那一笔以段首开头
    // ⇒ 只有它被标「正在朗读」，另外两笔永远匹配不到，用户看到的就是
    // 「旁白念完直接跳到下一段」（11-16 用户实报，段 15/22/24/26/27 全部如此）。
    //
    // 段号本来就是现成的公共键：U阅 传 UTTS 的 `para_index` 是 contentList 下标，
    // 与 readProgress.json 的 `segIndex` 同源，且经 MDC 落盘在每一笔请求行上
    //（`%X{paraIndex}` 列）。按段号匹配 ⇒ 同一段的全部笔命中，整段一起标。
    //
    // ⚠️ 段号缺失时仍退回正文前缀：旧日志行没有 paraIndex 列（恒 -1），
    // 不兜底会让「正在朗读」在所有历史日志里失效。
    //
    // 匹配不到 = 没找到（未开播/卡被筛掉/正文改写），相关 UI 全隐藏。
    //
    // 12-15 诊断（用户实报「朗读声音正常，但高亮固定缺某一段」）：记住上次打日志的段号，
    // 同一段只打一条，避免每帧刷屏。只写日志，不改任何行为；定位到原因后连同本条一起删。
    // ⚠️ 12-26（用户实报「高亮比声音慢半秒」）：
    // 旧实现 `remember(builtGroups, renderList, playingSnapshot)` 把匹配放在**组合期**，
    // 而 playingSnapshot 又是 LogScreen 的顶层参数——快照一变就整页重组；朗读中日志每
    // 250ms 一次发布、归组也换，于是这段 O(全表) 的扫描（含 boldBodyOf/章名归一化）
    // 跟着主线程每 250ms 重跑一遍，快照驱动的重组只能排在它后面。
    // 现在：① 快照以 State 传进来，只在 effect 里读（不再让整页跟着重组）；
    //       ② 匹配在 Dispatchers.Default 算，只把结果写回下面的 match State。
    val playingDiagLastSeg = remember { intArrayOf(-1) }
    var playingMatch by remember { mutableStateOf<BuiltPlayingMatch?>(null) }
    val playingSnapshotHolder = playingSnapshotState
    val groupsHolder = rememberUpdatedState(builtGroups)
    val renderListHolder = rememberUpdatedState(renderList)
    LaunchedEffect(playingSnapshotHolder) {
        if (playingSnapshotHolder == null) {
            playingMatch = null
            return@LaunchedEffect
        }
        snapshotFlow { playingSnapshotHolder.value }
            .distinctUntilChanged()
            .collect { snap ->
                playingMatch = if (snap == null || !snap.playing) null
                else withContext(Dispatchers.Default) {
                    computePlayingMatch(
                        snap, groupsHolder.value, renderListHolder.value, playingDiagLastSeg,
                    )
                }
            }
    }
    // 列表/归组换了一批（朗读中每 250ms 一次）：锚点下标要跟着换算，否则高亮会停在旧位置。
    LaunchedEffect(builtGroups, renderList) {
        val snap = playingSnapshotHolder?.value ?: return@LaunchedEffect
        if (!snap.playing) return@LaunchedEffect
        playingMatch = withContext(Dispatchers.Default) {
            computePlayingMatch(snap, builtGroups, renderList, playingDiagLastSeg)
        }
    }


    // 一键复位后的短暂高亮目标（浮钮点击时置入，2 秒后由协程清除）
    var resumeHighlightEntry by remember { mutableStateOf<LogEntry?>(null) }

    // ===== 11-11 吸顶跟随滚动：当前视口首项所属的书/章 =====
    // 用户令「全部日志我划到哪就显示哪本书的信息」。
    // 实现要点（这是滚动热路径，不能每帧重算）：
    //   · 用 derivedStateOf 包装：Compose 只在其**结果变化**时才触发重组；
    //   · 读取的是 listState.firstVisibleItemIndex（不是 visibleItemsInfo 列表），
    //     滚动时该值变化次数远少于逐帧，且 firstVisibleItemIndex 的变更会被精确追踪；
    //   · 真正的查表（currentGroups.bookChapterAt）只在下标变了时才执行一次。
    // 由于 derivedStateOf 的 lambda 会被重用，这里用 remember(currentGroups) 保证
    // 换书/筛选后查的是新表。
    // 「跳到这本」的一次性滚底请求（11-11）：true=待执行，滚完即清。
    // ===== 11-16 晚三态辅助 =====
    // 拖拽检测：collectIsDraggedAsState 只对**用户拖拽**触发（程序 animateScrollBy
    // 不产生 drag interaction），不会把自动滚底误判成用户滑动。
    val userDragging by listState.interactionSource.collectIsDraggedAsState()
    // 跟随朗读态下用户拖拽 → 切自然态（用户定稿：上滑=被动进入自然，复位浮钮接管归位）。
    // 跟随最新态拖拽**不切**——强制语义（用户原话「上下滑动，它不切换到自然状态」）。
    LaunchedEffect(userDragging, scrollMode) {
        if (userDragging && scrollMode == ScrollMode.FOLLOW_PLAYING) {
            onScrollModeChange(ScrollMode.NATURAL)
        }
    }
    // 朗读行是否在列表顶部（复位浮钮的显示判据：不在顶部才出现）。
    // 12-26 用户定稿：「复位键只要当前播放日志不在顶部固定区域就要显示」——
    // 顶部固定区域 = 吸顶区正下方的列表视口顶，即跟随朗读时朗读行贴住的位置。
    // 不再用「是否在可见范围」：朗读行还在屏内但被滚到中部/下部时也要出现。
    val playingRowAtTop by remember(playingMatch) {
        derivedStateOf {
            val m = playingMatch ?: return@derivedStateOf true
            val info = listState.layoutInfo
            val item = info.visibleItemsInfo.firstOrNull { it.index == m.listItem }
                ?: return@derivedStateOf false
            // 1px 容差：贴顶时 offset 可能因舍入差 1px，不能判成「已离开顶部」；
            // 用绝对值——朗读行被滚到视口上方（只剩半截露头）时 offset 为负，
            // 不能因为「差值是负数 ≤ 1」就误判成还贴在顶部。
            abs(item.offset - info.viewportStartOffset) <= 1
        }
    }
    // 11-18 用户实报「上下滑动时复位键一闪一闪」：判据逐帧反复横跳时，
    // 浮钮跟着进出动画闪烁。修法=迟滞（判据改成「在不在顶部」后同样需要）：
    //   回到顶部 → 立即灭（要灭得快，不能残留无用键）；
    //   离开顶部 → 先等 600ms 确认真离开了再亮（穿越顶部的抖动全被吃掉）。
    var showResetFab by remember { mutableStateOf(false) }
    LaunchedEffect(playingRowAtTop, playingMatch) {
        if (playingRowAtTop || playingMatch == null) {
            showResetFab = false
        } else {
            delay(600)
            if (!playingRowAtTop) showResetFab = true
        }
    }
    // 与 autoScrollToBottom（用户勾选的持续跟随）是两回事，别合并。
    var pendingJumpToBottom by remember { mutableStateOf(false) }
    // 11-17 放宽：FOLLOW_LATEST 只在新日志到达时滚底——用「上次 effect 跑时的大小」
    // 区分「新日志」与「拖拽结束/模式重入/分组重建」引发的 key 重跑。初值 -1 无副作用：
    // 进跟随态的滚底由「最新」胶囊的 pendingJumpToBottom 一次性完成，不靠这条分支。
    var lastSeenSize by remember { mutableStateOf(-1) }
    val visibleBookChapter by remember(currentGroups) {
        derivedStateOf {
            val vis = listState.layoutInfo.visibleItemsInfo
            val firstIdx = listState.firstVisibleItemIndex
            if (vis.isEmpty()) return@derivedStateOf currentGroups.bookChapterAt(firstIdx)
            // ===== 11-13 晚（用户实报「必须等第2章正文跑到最顶上才变」）=====
            // 旧口径只看 firstVisibleItemIndex：章标题已滚进屏幕顶部、但顶格那条还是上一章
            // 的最后一句时，吸顶仍报上一章，看起来像"章名要等到正文顶格才动"。
            // 现口径＝**章边界一进视口就切**（用户选定）：从视口首项往后扫，
            // 遇到第一个章不同于基准的项就采用它的章——眼睛看到章标题，吸顶立刻跟上。
            // 代价：标题刚露在屏幕最下沿时就会提前切，属用户明确接受的取舍。
            val base = currentGroups.bookChapterAt(firstIdx)
            val baseChapter = base.second
            for (v in vis) {
                val bc = currentGroups.bookChapterAt(v.index)
                // 没有书章的行（日期签/插件行/旧日志）不参与判定
                if (bc.first.isBlank()) continue
                if (bc.second.isBlank()) continue
                if (bc.second != baseChapter) return@derivedStateOf bc
            }
            base
        }
    }
    // 把视野书章抛给上层（吸顶区渲染在 LogScreen 外面）。
    // ⚠️ 必须用 LaunchedEffect 而不是在组合中直接调用回调——组合期间写状态会触发
    // "Writing to state during composition" 的重组风暴。
    // key 用 visibleBookChapter 本身：只有它变了才重跑，不会逐帧触发。
    val currentOnViewChanged by rememberUpdatedState(onViewChanged)
    LaunchedEffect(visibleBookChapter, viewSyncTick) {
        currentOnViewChanged?.invoke(visibleBookChapter.first, visibleBookChapter.second)
    }

    // 拖选笔画共享态：手势跑在 AwaitPointerEventScope（受限挂起作用域）里，编译器禁止
    // 在其中 launch 协程，边缘自动滚只能挂外部协程，靠这组状态桥接手势与滚动手
    val dragActive = remember { mutableStateOf(false) }
    val dragPointerY = remember { mutableStateOf(0f) }
    // 锚点/末位均为【列表项下标】（卡/裸行/日期签），不是条目下标
    val dragAnchor = remember { mutableStateOf(0) }
    val dragBase = remember { mutableStateOf<Set<LogEntry>>(emptySet()) }
    val dragLastIdx = remember { mutableStateOf(0) }
    // 拖动相位里出现过位移没有（见下方边缘自动滚注释）：长按不动 ≠ 拖动
    val dragMoved = remember { mutableStateOf(false) }

    // ===== 11-20 修（用户实报「长按喇叭会触发长按日志多选」）=====
    // 长按拖选手势挂在 LazyColumn 的 Initial 通道上（比子节点先拿到事件），
    // 只判「按住 400ms 不动」，不看这一指按在哪个控件上——喇叭键的长按菜单
    // 与它同时到点，家长永远先到（先进多选、再把后续事件消费掉）。Initial 是
    // 自上而下派发的，子节点想「先吃掉」也来不及；所以反过来让家长在下指时
    // 查表让位：喇叭键把自己的窗口矩形登记进来（离开组合即注销），命中即
    // 整笔放行（不等待、不消费），长按菜单归喇叭自己的 combinedClickable。
    // 用普通 HashMap 而非 SnapshotStateMap：只有手势协程读、布局回调写，
    // 不参与组合，滚动逐帧重登记也不会引发重组。
    val speakerHitRects = remember { HashMap<LogEntry, Rect>() }
    val listCoordsRef = remember { mutableStateOf<LayoutCoordinates?>(null) }

    // ===== 11-14 晚（用户定案：「放在列表最上面，跟着列表一起滑」）=====
    //
    // 用户的三条要求同时成立：
    //   ① 全部日志的**时间顺序不变**（能上下滑找历史、也能看到最新在合成的）；
    //   ② 正在朗读那一条**在列表最上面**，跟着列表一起滑（不做永远钉在屏顶的浮层）；
    //   ③ 它跟别的日志行**长得一模一样**——唯一区别是最左侧多一个动态波形。
    //
    // 做法：把它在列表里的位置**提到第 0 项**，其余项顺次后移、相对顺序不变。
    // 它自己仍走 Group 分支那套原渲染，所以成功丸 / 耗时体积 / 右侧段号 /
    // 左绿轨 / 淡绿底全部自动一致，不会出现"另画一份导致漂移"。
    //
    // 为什么不用 stickyHeader / 悬浮副本：前者会让它脱离日志流压住内容，
    // 后者是两套渲染（旧版副本只画了波形+时间+段号，缺成功丸和耗时体积、
    // 段号还挤在时间后面靠左，用户图一实报「1/30 位置没有在最右，跟其他不统一」）。
    // 指尖纵坐标 → 可视列表项下标；只认日志项（收尾 Spacer 不算），落在空档上就近取边界项
    fun logIndexAtY(y: Float): Int? {
        val items = listState.layoutInfo.visibleItemsInfo
            .filter { it.index < currentGroups.items.size }
        if (items.isEmpty()) return null
        val hit = items.firstOrNull { y >= it.offset && y < it.offset + it.size }
        return hit?.index
            ?: if (y < items.first().offset) items.first().index
            else items.last().index
    }

    // 以长按起点为锚的连续区间=追加勾选；拖回缩小只收回本次加的，之前勾的行不受影响。
    // 区间按列表项（卡/裸行）展开成条目集合：拖过一张卡=整组勾选
    fun emitDragSelection() {
        val g = currentGroups
        if (g.items.isEmpty()) return
        val lo = minOf(dragAnchor.value, dragLastIdx.value).coerceIn(0, g.items.lastIndex)
        val hi = maxOf(dragAnchor.value, dragLastIdx.value).coerceIn(0, g.items.lastIndex)
        var sel = dragBase.value
        for (k in lo..hi) {
            g.entriesOf(g.items[k]).forEach { idx ->
                // entriesOf 给的是**重排后**的下标，必须从 renderList 取（同渲染口径）
                if (idx in renderList.indices) sel = sel + renderList[idx]
            }
        }
        currentOnCheckedChange(sel)
    }

    fun updateDragSelection(y: Float) {
        logIndexAtY(y)?.let { idx ->
            if (idx != dragLastIdx.value) {
                dragLastIdx.value = idx
                emitDragSelection()
            }
        }
    }

    // 边缘自动滚：拖选中指尖压上下边缘时逐帧匀速滚，扫选屏外项；滚动后指尖下的项
    // 变了，选中范围跟着延伸/缩小。收笔（dragActive=false）即卸载。
    //
    // 11-20 六改（用户实报「复制当前条会把后面正在预合成、还没成功的日志也加进来」）：
    // 这道滚原先只要 dragActive 就无条件跑——用户只是长按一条（手指停在视口底部 48dp 内，
    // 而预合成日志正好都在底部），列表就自己一路往下滚、勾选跟着扫，复制出来多出一截。
    // 现在要求**先真的拖动过**（拖动相位里出现过一次位移）才允许边缘连滚：
    // 划选到屏外照样能用（手指一动就开滚），长按不动不再自己往下扫。
    val density = LocalDensity.current
    if (dragActive.value && dragMoved.value) {
        LaunchedEffect(density) {
            val edgeZone = with(density) { 48.dp.toPx() }
            val frameScroll = with(density) { 14.dp.toPx() }
            while (dragActive.value && dragMoved.value) {
                withFrameNanos { }
                val end = listState.layoutInfo.viewportEndOffset
                if (dragPointerY.value < edgeZone) listState.scrollBy(-frameScroll)
                else if (dragPointerY.value > end - edgeZone) listState.scrollBy(frameScroll)
                else continue
                updateDragSelection(dragPointerY.value)
            }
        }
    }
    Box(modifier) {
        // 回底键出现时机 A+B（10-10 装机反馈用户拍板）：
        // A=离底超过 15 条目（约一屏半）才显示——翻一两行找东西不再闪键，翻远了才给一键直达；
        // B=不在底部时有新日志到达（size 超过「上次在底部时」的基线）也显示——翻旧日志时
        //   新请求进来，箭头提示「下面有新的」，一按即回。
        // 旧逻辑=只要不在最底就常驻（出现太勤，用户反馈「时机该改改」）。
        // 基线 lastSeenSizeAtBottom 在 isAtBottom=true 时同步；按键回底后 isFarFromBottom
        // 转否且基线已同步，键自然消失。
        var lastSeenSizeAtBottom by remember { mutableStateOf(list.size) }
        val isFarFromBottom by remember {
            derivedStateOf {
                val layoutInfo = listState.layoutInfo
                val visibleItemsInfo = layoutInfo.visibleItemsInfo
                if (layoutInfo.totalItemsCount <= 0 || visibleItemsInfo.isEmpty()) {
                    false
                } else {
                    val lastVisibleItem = visibleItemsInfo.last()
                    // 离底 15 条目以上=一屏开外（行流单条约 40~60dp，15 条≈一屏半）
                    layoutInfo.totalItemsCount - 1 - lastVisibleItem.index > 15
                }
            }
        }
        val isAtBottom by remember {
            derivedStateOf {
                val layoutInfo = listState.layoutInfo
                val visibleItemsInfo = layoutInfo.visibleItemsInfo
                if (layoutInfo.totalItemsCount <= 0 || visibleItemsInfo.isEmpty()) true
                else visibleItemsInfo.last().index >= layoutInfo.totalItemsCount - 1
            }
        }
        // 滚回底部（或本来就在底）时同步基线：此后 size 增长才被视为「新到达」
        LaunchedEffect(isAtBottom) {
            if (isAtBottom) lastSeenSizeAtBottom = list.size
        }
        // 11-15：把「是否在底部」抛给吸顶区（见 onAtBottomChanged 参数的注释）。
        // ⚠️ 必须定义在 isAtBottom 之后（局部变量，前向引用编译不过）。
        // ⚠️ rememberUpdatedState 包一层：防止以后回调改成非稳定实例时退化成逐帧重启。
        val currentOnAtBottomChanged by rememberUpdatedState(onAtBottomChanged)
        LaunchedEffect(isAtBottom) {
            currentOnAtBottomChanged?.invoke(isAtBottom)
        }
        val hasNewBelow = list.size > lastSeenSizeAtBottom && !isAtBottom
        val showJumpToBottom = isFarFromBottom || hasNewBelow
        // ===== 11-21 23:4x 用户实报「选『最新』且在最下方时 ↓ 一会儿出现一会儿消失」=====
        //
        // 根因：显隐条件当时写成 `!isAtBottom || showJumpToBottom`——**只要这一帧不在最底
        // 就显示**。这正是 10-10 装机时用户否掉的旧逻辑（「只要不在最底就常驻，出现太勤，
        // 时机该改改」），拍板口径是 A+B（A=离底 >15 条、B=不在底且有新日志）。
        // 箭头闪的机制：跟随最新态下每条新日志追加，LazyColumn 的那一帧还没按瞬时钉底
        // 补齐（且尾部 Spacer 被顶出视口），isAtBottom 瞬时为 false ⇒ 箭头闪现，
        // 下一帧滚底后 isAtBottom=true ⇒ 又消失。朗读时每段两条日志，就是「一会儿出现
        // 一会儿消失」。
        //
        // 两步修（缺一不可）：
        //  ① 判据回到 A+B：`isFarFromBottom || hasNewBelow`，删掉 `!isAtBottom` 短路；
        //  ② 显示加 250ms 稳压：追加帧这类瞬时抖动（几十毫秒即自愈）不再点亮箭头；
        //     真·离底/真·有新日志是持续状态，250ms 后照常出现，不误伤 B 语义。
        // 隐藏不延迟：回到最底就立刻消失，不给「已到底还挂个箭头」的错位感。
        var showArrow by remember { mutableStateOf(false) }
        LaunchedEffect(showJumpToBottom) {
            if (showJumpToBottom) {
                delay(250)
                showArrow = true
            } else {
                showArrow = false
            }
        }
        // ===== 自动滚底 =====
        // 两条来源必须分开，因为语义完全不同（11-11 用户纠正）：
        //
        // ① **实时最新勾选**（autoScrollToBottom）：用户主动开启的**持续跟随**，
        //    新日志一来就滚到底。未勾选时绝不自动滚——用户原话
        //    「本来那个实时最新也不是勾选状态呀，只有我确定勾选了才启用，一般都是正常状态」。
        //
        // ② **一次性的跳到底**（pendingJumpToBottom）：「跳到这本」按钮触发，
        //    只滚这一次，**不改勾选状态**。此前我错写成 `autoScrollToBottom = true`，
        //    等于点一次按钮就把持续跟随打开了，与用户预期相反。
        //
        // ⚠️ pendingJumpToBottom 这个中间标志不能省：
        // 「跳到这本」会先清筛选，列表内容**下一帧**才变。若直接在按钮处滚动，
        // 滚的还是旧（筛选过的）列表，滚了等于没滚。
        // 所以这里先置标志，等 list/currentGroups 变化后在有新内容的这一帧再滚，滚完清标志。
        LaunchedEffect(jumpToLiveTick) {
            if (jumpToLiveTick > 0) pendingJumpToBottom = true
        }
        // ===== 11-15「正在朗读」滚动跟随（替代已删除的置顶方案）=====
        //
        // 用户定案：日志顺序一点不动，只把**视口**滚到正在朗读那一行，让它出现在顶部。
        // 这样上下两侧就是它真正的前文/后文（提到第 0 项的做法做不到这点）。
        //
        // ===== 11-15 用户终令：「温和跟随」=====
        //
        // 用户原话：「他就不能固定，我就想让他一直流动出现在当前日志界面上，
        // 不管你是上面也好，下面也好，中间也好，就是想让他一直在页面上」；
        // 方案确认（三选一）：「能固定位置最好，但是如果固定不住，它只要在页面上
        // 一直显示就行」。
        //
        // 实现：**朗读行滑出视野 = 用最小滚动量拉回边缘**——
        //   · 在视野内 → 一根手指都不动（不打断阅读）；
        //   · 滑出上沿 → 向上滚一点，让它贴视口**顶边**露出；
        //   · 滑出下沿（新日志把它往下顶）→ 向下滚一点，贴**底边**露出；
        //   · 每次滚动量=刚好让它进视野，**不再跳到视口顶部**（旧做法被打断阅读）。
        // 这样「永远在页面上」成立，且没有暂停机制——它与「永远可见」矛盾，整套删除
        //（此前还有「滑走即暂停 followPaused + ⟲ 复位钮」一版，因与本需求矛盾整撤）。
        //
        // 触发时机仍是「朗读段变化」+「用户手不在列表上」两条纪律不变。
        //
        // ===== 11-15 用户令：先保证「下边不被挡」 =====
        // 用户原话：「你只要保证下边不被挡就行」。
        // （历史：旧判据是「目标出现在 visibleItemsInfo 里就算可见」，会放过被视口下沿
        //  裁掉大半的行，于是永远看不全；那一版已改成「整行完整可见」。本条被下面的
        //  中部锚点方案取代——「完整可见」只是及格线，用户要的是落在中部。）
        // ===== 11-15 用户令：朗读行要落在**中部** =====
        // 用户原话：「这个正在朗读它的位置区域，我希望在中部那块，这样的话，他既能看到上面，
        // 又能看到下面，但是你也可以稍微有一点偏差，重点是这一块要能显示出来」。
        //
        // 两条配套（缺一条就做不到）：
        //   ① 跟随锚点从「最小滚动量拉回边缘」改为「拉回到视口锚点处」（11-17 起 30%）；
        //   ② 列表末尾必须留出足够空白——朗读行通常靠近列表末端，下方没内容的话
        //      再怎么滚它也上不去（这正是它此前总停在下 1/4~1/3 的真因，
        //      不是判定逻辑的问题）。故尾部 Spacer 在朗读中改成视口高度的 ~45%。
        var viewportHeightPx by remember { mutableStateOf(0) }
        LaunchedEffect(listState) {
            snapshotFlow { listState.layoutInfo.viewportSize.height }
                .distinctUntilChanged()
                // 12-12 晚（底栏改固定）：这里原本取**历史最大视口**当基准，起因是
                // 「底栏一藏/一显就改视口 ⇒ 尾白变 ⇒ 内容总长变 ⇒ 列表重排挪首项偏移」
                // 那条只在朗读时闭合的反馈环。底栏固定后 heightOffset 恒 0、视口不再随
                // 底栏变，环的输入端没了；于是恢复「直接用当前视口」——旋转/分屏改变视口
                // 时也能拿到新值，比记住一个过期的最大值更准。
                .collect { viewportHeightPx = it }
        }
        // 12-12：朗读行的实测行高——**测到过就记住**，不因它暂时滚出视口而退回兜底估算。
        // 换朗读行（listItem 变）时归零，避免拿上一行的高度去量下一行。
        var playingItemSizePx by remember { mutableStateOf(0) }
        LaunchedEffect(listState, playingMatch?.listItem) {
            playingItemSizePx = 0
            snapshotFlow {
                listState.layoutInfo.visibleItemsInfo
                    .firstOrNull { it.index == playingMatch?.listItem }?.size
            }.collect { if (it != null && it > 0) playingItemSizePx = it }
        }
        LaunchedEffect(playingMatch?.listItem, playingMatch?.entryIndex, scrollMode, selectionMode) {
            // 11-20 修（用户实报「进了多选，拖动不那么顺畅」）：多选态（含拖选手势中）
            // **暂停自动跟随**。拖选是自绘手势、在 Initial 段把事件消费掉了，列表自身的
            // 滚动交互收不到拖拽（userDragging 恒 false、isScrollInProgress 恒 false），
            // 于是段一切换这条温和跟随就把列表从手指底下拽回锚点——划选变成跳选。
            if (selectionMode) return@LaunchedEffect
            // 11-16 晚三态门控：温和跟随只在「跟随朗读」态触发
            if (scrollMode != ScrollMode.FOLLOW_PLAYING) return@LaunchedEffect
            val m = playingMatch ?: return@LaunchedEffect
            val target = m.listItem
            if (target < 0 || target >= currentGroups.items.size) return@LaunchedEffect
            // 用户手正压在列表上：这次不跟，别抢。
            if (listState.isScrollInProgress) return@LaunchedEffect
            val info = listState.layoutInfo
            val vStart = info.viewportStartOffset
            val vEnd = info.viewportEndOffset
            val vpH = vEnd - vStart
            if (vpH <= 0) return@LaunchedEffect
            // 目标锚点：行顶落在视口 FOLLOW_ANCHOR_RATIO 处（现值 0 ＝贴视口顶边；
            // 11-18 用户令「放顶部」，11-19 再归零，见常量注释）
            // ⚠️ 锚点是**日志视口**比例：视口不含上方固定头，5% ≈ 整屏 19%。
            // 别再按「整屏观感」直觉调这个数——0.42/0.30 两轮都是被视口口径骗的。
            val anchorPx = (vpH * FOLLOW_ANCHOR_RATIO).toInt()

            val item = info.visibleItemsInfo.firstOrNull { it.index == target }
            if (item == null) {
                // 完全在视口外：直接定位到锚点（负 scrollOffset＝把该行从顶边往下推）
                runCatching { listState.scrollToItem(target, -anchorPx) }
                return@LaunchedEffect
            }
            val itemTop = item.offset - vStart
            // 行比视口还高：怎么滚都放不下，只对齐顶边
            if (item.size > vpH) {
                runCatching { listState.scrollToItem(target) }
                return@LaunchedEffect
            }
            // 差多少滚多少：正向滚动＝内容上移（fresh 行往上走），负向＝往下走
            val delta = (itemTop - anchorPx).toFloat()
            runCatching { listState.animateScrollBy(delta) }
        }

        LaunchedEffect(
            list.size, scrollMode, userDragging, pendingJumpToBottom,
            currentGroups, searchQuery, selectionMode,
        ) {
            // 11-16 晚三态：「跟随最新」接管原 autoScrollToBottom 恒 false 的死链——
            // 新日志到达自动滚底。【11-17 放宽】跟随最新态下拖拽期间不强拉，且**松手
            // 停在原地不弹回**——只有新日志到达才滚底。参照最早「实时最新」勾选版：
            // 开跟随只决定「新日志要不要自动滚」，不强制拽回用户视线（旧版「松手立马
            // 回底」被用户实报「一松手就到最新的位置了…应该再留一个宽松的效果」）。
            // 实现：FOLLOW_LATEST 分支用 lastSeenSize 判「这次 key 触发是不是新日志」，
            // 拖拽结束/模式重入（userDragging、scrollMode 变化）不等于新日志，不滚。
            // pendingJumpToBottom（⇊ 浮钮 / 跳到这本）与 autoScrollToBottom 参数正交不变。
            val isNewLogArrival = list.size != lastSeenSize
            lastSeenSize = list.size
            // 拖拽中到达的新日志：本次先不滚（别硬拽手指下的列表）。松手后也不补滚
            // ——lastSeenSize 已推进，松手不构成新日志，人停在原地（11-17 宽松语义）。
            // 搜索态豁免（11-17 用户实报）：开着「最新」搜历史时，新到的匹配日志不该把
            // 人从搜索结果里拽走——搜索=查历史，跟随最新暂停；跳匹配由上层 searchQuery
            // 的 LaunchedEffect 负责，清空搜索回到跟随语义。
            val wantScroll = !selectionMode &&
                ((scrollMode == ScrollMode.FOLLOW_LATEST && isNewLogArrival &&
                !userDragging && searchQuery.isBlank()) ||
                autoScrollToBottom || pendingJumpToBottom)
            if (wantScroll && currentGroups.items.isNotEmpty()) {
                // 11-21 13:4x（用户报「选最新后日志一跳一跳，才多一条就跳」）：
                // 分两种滚法——
                //  · **已在底部附近**（新日志只是追加到末尾）：用 scrollToItem **瞬时**
                //    钉底，无动画。此前恒走 animateScrollToItem，每条新日志都启停一次
                //    动画周期，哪怕只差 80px 也「拖」一下 = 跳卡感。钉底语义下瞬时补齐
                //    人眼无感（内容向上推一行，视口原地不动）。
                //  · 距底部远（一次性跳底 pendingJumpToBottom / autoScrollToBottom
                //    从历史区拉回）：保留 animateScrollToItem，长距离动画是需要的。
                // 判据 = 最后一个可见项下标距 lastIndex ≤2（底部常有半行裁切，放宽一档）。
                val lastIdx = currentGroups.items.lastIndex
                val nearBottom = listState.layoutInfo.visibleItemsInfo
                    .any { it.index >= lastIdx - 2 }
                if (nearBottom) {
                    runCatching { listState.scrollToItem(lastIdx) }
                } else {
                    runCatching { listState.animateScrollToItem(lastIdx) }
                }
                if (pendingJumpToBottom) pendingJumpToBottom = false
            }
        }

        if (list.isEmpty())
            Box(Modifier.align(Alignment.Center)) {
                if (loading) {
                    // 装载中：圆圈 + 文案（配置列表同款观感）。没有这一支时这里会先写
                    // 「列表为空」，等回读完成再消失——正是"从零到有"的观感来源。
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(22.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.size(10.dp))
                        Text(
                            text = emptyText ?: stringResource(R.string.empty_list),
                            style = MaterialTheme.typography.titleMedium
                        )
                    }
                } else {
                    Text(
                        text = emptyText ?: stringResource(R.string.empty_list),
                        style = MaterialTheme.typography.titleMedium
                    )
                }
            }

        // 排版实验 1008（用户 10-08 拍板①）：成员行 forceColor 压制撤除，kidBody 色系
        // 退役——行流恢复级别色/来源色（插件灰青/规则灰紫可见）
        val darkTheme = isAppInDarkTheme()
        // 10-10 行流改版：卡片容器全撤，cardBg 三档随卡同亡；报错信号改由
        // 失败红胶囊+红原因字承担（StatusPill，11-10 四改恢复胶囊）
        // 获取成功前缀：石板灰 Blue Grey 800/200
        // 发音人信息：棕褐 #7D6B5D / 深色主题 #A08B7A
        // 11-10 二改（用户实锤「声音信息当时有原本的颜色」）：这四色**是信息类别色**，
        // 不是装饰色——发音人信息、角色名、插件名各有一个专属色，一眼分得清"谁在说话/
        // 哪个是角色/哪个是插件"。11-10 一改曾把它们全换成主题槽，结果四类内容糊成同一色系
        // （声音信息从棕褐变成主题绿，跟正文撞），已回退。
        // ⚠️ 判据：**信息类别**（这一行是什么）用固定色；**结构/状态**（成功/失败/规则行）
        // 才跟主题。别再把这两类混为一谈。
        val metaColor = if (darkTheme) Color(0xFFB0BEC5) else Color(0xFF37474F)
        val voiceColor = if (darkTheme) Color(0xFFA08B7A) else Color(0xFF7D6B5D)
        // 角色名（11-10 三改，用户令「角色名改主题主色，成功保持绿」）：改取主题主色。
        //
        // ## 为什么角色名要跟主题、而发音人/插件名不跟
        //
        // 关键差别在**会不会和「成功」撞色**：
        // - 角色名原来是纯绿 #009908，与成功字色 #4CAF50 实测**色相只差 1.4 度**
        //   （142.8° vs 144.2°），人眼读作同一个绿；两者又同处一行（行头「成功」、
        //   下一行「角色名」），"状态绿"和"角色绿"抢同一个语义。
        // - 发音人（棕褐 #7D6B5D）与插件名（灰青 #5B6472）跟主色系天然分开，
        //   换主题也不会与任何状态色撞，所以保持固定（信息类别色）。
        //
        // 改主色后：绿色主题下是绿（明度 0.612，比成功绿 0.673 接近，需靠位置区分），
        // 紫色/蓝色/深灰下色相彻底不同，一眼可分。
        //
        // ## 沿革
        // 老日志绿（与成功丸撞）→ 靛蓝 #3949AB（10-11 装机嫌突兀）→ 纯绿 #009908
        // （10-14 调色台自选）→ **主题主色**（11-10，撤胶囊后与「成功」同屏更需区分）。
        //
        // 插件名小牌：灰青，保持固定（理由同上）。
        val roleChipColor = MaterialTheme.colorScheme.primary
        val pluginChipColor = if (darkTheme) Color(0xFF9AA0A8) else Color(0xFF5B6472)

        LazyColumn(
            Modifier
                .fillMaxSize()
                // 11-20 修：记下列表自身的坐标——喇叭登记的是窗口矩形，手势里的
                // down.position 是列表本地坐标，换算到窗口靠它。
                .onGloballyPositioned { listCoordsRef.value = it }
                .then(
                    if (dragSelectEnabled) Modifier.pointerInput(Unit) {
                        // 手写 awaitEachGesture。等待长按阶段：本页躺在底栏横向翻页容器里，
                        // 长按期间手指轻微横漂会被外层 pager 抢走变成切页。
                        // 10-07 换栏修复：横移处理加时间闸——落指 150ms 内就越过 slop 的横移
                        // = 快速换栏意图，不消费直接放手让 pager 接管（10-06 版无条件消费，
                        // 把左右滑换栏整个废掉了）；150ms 后才慢慢漂过 slop = 按住时的轻微
                        // 横漂，就地消费保住长按。时间闸取长按超时（400ms）的前段：正常换栏
                        // 横滑几乎都在 150ms 内越过 slop，按住不动的手几乎不会。
                        // 纵向明确滚动立即放行（与 10-06 一致）。
                        // 超时未被取消 = 长按成立（withTimeoutOrNull null 返回值语义）
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            // 11-20 修（用户实报「长按喇叭会触发长按日志多选」）：
                            // 长按落点踩在喇叭键上 → 整笔让给喇叭（见上方 speakerHitRects
                            // 注释），不等待、不消费，菜单由喇叭自己的 combinedClickable 弹出。
                            val downInWindow = listCoordsRef.value?.localToWindow(down.position)
                            if (downInWindow != null &&
                                speakerHitRects.values.any { it.contains(downInWindow) }
                            ) {
                                return@awaitEachGesture
                            }
                            val slop = viewConfiguration.touchSlop
                            val downAt = System.nanoTime()
                            val swipeGraceMs = 150L
                            val waited = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                    val change = event.changes.firstOrNull { it.id == down.id }
                                        ?: break
                                    if (change.changedToUpIgnoreConsumed()) break
                                    if (change.isConsumed) break
                                    if (change.positionChangedIgnoreConsumed()) {
                                        val dx = change.position.x - down.position.x
                                        val dy = change.position.y - down.position.y
                                        if (abs(dy) > slop && abs(dy) >= abs(dx)) break // 纵向滚动意图 → 放行
                                        if (abs(dx) > slop || abs(dy) > slop) {
                                            val elapsedMs = (System.nanoTime() - downAt) / 1_000_000
                                            if (abs(dx) > abs(dy) && elapsedMs < swipeGraceMs)
                                                break // 快速横滑 → 不消费，pager 接管换栏
                                            change.consume() // 长按等待期横漂：pager 抢不走
                                        }
                                    }
                                }
                                "done"
                            }
                            val anchor = if (waited == null) logIndexAtY(down.position.y) else null
                            if (anchor == null) return@awaitEachGesture
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            currentOnEnterSelection()
                            dragAnchor.value = anchor
                            dragBase.value = currentChecked
                            dragLastIdx.value = anchor
                            dragPointerY.value = down.position.y
                            emitDragSelection()
                            dragMoved.value = false
                            dragActive.value = true
                            try {
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                    val change = event.changes.firstOrNull { it.id == down.id }
                                        ?: event.changes.first()
                                    // 抬手即收笔；UP 也消费掉，行点击（勾选/快捷面板）
                                    // 不会在松手瞬间再触发一次
                                    if (change.changedToUpIgnoreConsumed()) {
                                        change.consume()
                                        break
                                    }
                                    if (change.positionChangedIgnoreConsumed()) {
                                        change.consume()
                                        dragMoved.value = true
                                        dragPointerY.value = change.position.y
                                        updateDragSelection(change.position.y)
                                    }
                                }
                            } finally {
                                dragActive.value = false
                            }
                        }
                    } else Modifier
                ),
            state = listState,
            // 左右基准线（10-10 用户拍板 B 案：统一 16）：容器仍 0，但**裸行/日期签文字/
            // 卡内正文三项同落 16dp 全站 ListGutter 内容线**。
            // 历史：10-05 恢复过「容器 0 + 行内 4」的旧版口径，当时卡片带 16dp 外边距、
            // 卡内文字在 24dp，裸行 4dp 属「贴边族」合理；10-10 卡片改底色通边（撤外边距、
            // 内衬 16）后卡内文字落到 16dp，裸行却没跟着动 ⇒ 裸行成了全页最靠左的一列
            //（比日期签还左），页面出现三条左线。此为那次改卡片漏掉的对齐。
            // 11-14 吸顶：朗读中时顶部叠了一条「正在朗读」副本，列表要让出它的高度，
            // 否则首行会被压在这条吸顶卡下面看不见。没在朗读时 = 0，行为与旧版一致。
            // ⚠️ 必须用 start/top/end/bottom 重载：PaddingValues 没有
            // (horizontal=, top=) 这种组合（CI 实锤 1205:30 "None of the following
            // candidates is applicable"），只有 all / horizontal+vertical / start+top+end+bottom。
            // 11-14 晚：朗读行已改为「列表内提为第 0 项」，不再有悬浮副本，
            // 因此顶部**不再需要让出 84dp**——它本身就是首项，自然在最上面。
            //
            // ===== 11-20 底部动态垫高 → 12-12 晚删除 =====
            // 原用途：底栏藏满（heightOffset 走到 -满高）后布局裁剪把 80dp+手势条让给列表，
            // 末行直接压在物理底边/手势条上；故按「已藏起的部分里属于手势条的那段」动态垫。
            // 底栏改成固定后 heightOffset 恒 0 ⇒ 垫高恒 0dp，这层换算失去意义且要读一个
            // 已退役的 CompositionLocal，整段删除；底栏本体本来就在替列表避手势条，
            // Scaffold 的 bottomPadding 已经把这个避让传下来了（见 MainPager）。
            contentPadding = PaddingValues(
                start = 0.dp, top = 0.dp, end = 0.dp, bottom = 0.dp,
            )
        ) {
                itemsIndexed(
                    currentGroups.items,
                    // 11-21 13:4x（用户报「跳卡感」）：key 从纯下标改为**下标+末项身份**
                    // 混合键。纯下标键下，头部组一变（成功行挂回前面的卡）后面所有 item
                    // 的 key 不变但内容移位，Compose 仍要整屏重组；列表**追加**（最常见，
                    // 新日志到末尾）时下标全稳定，天然增量复用。末项 key 带上时间+消息
                    // 前缀：尾部替换型变化（请求中→成功）能精确失效那一个 item，
                    // 其余不受牵连。
                    key = { index, item ->
                        if (index == currentGroups.items.lastIndex)
                            "tail-$index-${item.hashCode()}" else "idx-$index"
                    },
                ) { index, item ->
                    // 11-19 用户令：末条后面不再画条目分隔线。分隔线的职责是分开「相邻两条」，
                    // 末条下面没有下一条——留着它只会和底栏顶缘线（MainPager overlay）夹出
                    // 一条 8dp 白缝，装机截图里的「日志下方与底栏之间小空隙」即此。
                    val isLastItem = index == currentGroups.items.lastIndex
                    when (item) {
                        // 11-11 用户令：书条/章条不再出现在日志流里，改为**吸顶**
                        //（在 TtsLogScreen 的 topBar 下方固定渲染）。此处保留分支只因
                        // Item 是 sealed class 需要穷举，实际不会再产出这两个 Item。
                        is LogGroups.Item.BookBar -> Unit
                        // 11-13 深夜：章签不再单独成行（用户两次否掉独立章签行），
                        // 改为「日志内容本身是章节名时整行加底色」——判据见 Group 分支的
                        // currentGroups.isChapterTitleLog(boldBodyOf(head), head.chapterTitle)。
                        // 本分支保留仅为 sealed class 穷举。
                        is LogGroups.Item.ChapterBar -> Unit

                        is LogGroups.Item.Header -> {
                            // ===== 11-14 用户令：日期不再用胶囊 =====
                            //
                            // 用户原话：「还有日期的胶囊我不喜欢，有其他方式吗？」
                            // 胶囊的问题：①它和筛选胶囊、成功丸、绿框控件撞形态——同一页
                            // 四种胶囊，日期那个最没有"可点/可选"的语义，却长得像个按钮；
                            // ②一个纯日期标签加上底色块+9dp内衬，视觉重量远超它的信息量。
                            //
                            // 换成「短竖线 + 日期」：左侧一道 3dp 高的主题色竖线当作"分段刻度"，
                            // 日期文字用主色、不加底。语义上它就该是**分隔标记**（新的一天从这里
                            // 开始），不是可点控件——竖线正好表达"划一条线"。
                            // 也顺手解决了胶囊带来的边距问题：不再有底色块，文字直接落内容线。
                            // 11-15（内容线整体 16→8，同批）：日期签跟着重算，规则只有一条——
                            // **日期文字必须正好落 8dp 内容线**。
                            //   旧：竖线 8 + 线宽 3 + 间距 5 = 文字 16（对得上旧内容线 16）
                            //   新：竖线 3 + 线宽 3 + 间距 2 = 文字 8 （对得上新内容线 8）
                            // 竖线为什么从 8 挪到 3、而不是跟着压到 0：它的语义是"装饰刻度允许
                            // 比内容线更外凸"（11-14 定的），但 0 会让 3dp 竖线在圆角屏被吃掉半笔，
                            // 故左缘留 3；于是竖线比内容线外凸 5dp，性质不变、只是基准整体左移。
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(start = 3.dp, top = 10.dp, bottom = 4.dp),
                            ) {
                                Box(
                                    Modifier
                                        .width(3.dp)
                                        .height(12.dp)
                                        .clip(RoundedCornerShape(2.dp))
                                        .background(MaterialTheme.colorScheme.primary)
                                )
                                Spacer(Modifier.width(2.dp))
                                Text(
                                    text = item.date,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }


                        is LogGroups.Item.Bare -> {
                            val log = renderList[item.index]
                            val checked = log in checkedEntries
                            // 裸行内容一份定义，滑删/非滑删两分支共用（避免复制整段 Column）
                            val bareContent: @Composable () -> Unit = {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    // 左滑删除底层透底修复（10-10 装机截图实锤）：裸行无底色时
                                    // SwipeToDismissBox 的 errorContainer 粉底+垃圾桶整行常驻透出。
                                    // 前景补页底色（background=页底，浅色纯白/深色锚同色）盖住
                                    // 底层，左滑时才从右侧露出删除提示
                                    .background(MaterialTheme.colorScheme.background)
                                    .then(
                                        if (selectionMode) Modifier.clickable { onToggleCheck(log) }
                                        else Modifier
                                    )
                                    .then(
                                        if (checked) Modifier
                                            .clip(AppShapes.sm)
                                            .background(
                                                MaterialTheme.colorScheme.primary.copy(alpha = 0.10f)
                                            )
                                        // 搜索命中底色整撤（10-10 装机用户令）：图二搜索态命中项
                                        // 整行淡绿块太重，命中信息由「N 处匹配」计数与跳转承担，
                                        // 行本身保持素底
                                        else Modifier
                                    )
                                    // 11-15 用户令（第二轮定稿）：「合成进度以及下方的日志
                                    // 都要左右边距改为 8dp，就是跟顶部一样」→ 内容线 16→8，
                                    // 与吸顶筛选行/书章框的 8dp 工具带**彻底同线**（此前是
                                    // 控件带 8、内容线 16 两条左线，用户点名不要一页三条线）。
                                    // ⚠️ 这推翻了 10-10 的「全站 ListGutter 16」B 案：
                                    // 该口径的前提是「控制带 16/控制带 8 分家」，而吸顶两排
                                    // 在 11-14 已整体收到 8，日志页内部再守 16 就成了孤例。
                                    // 纵向 3.5：日志量大，密度是功能——用户 11-20 复盘拍板
                                    // 「不密一点咋看完」，维持 3.5 不动。曾一度改 6
                                    //（当轮「离屏底太近看不清」），复盘后撤回。
                                    // 裸行 3.5 / 组头 6 两拍是有意的：组头带丸与段号，信息
                                    // 更重，多给 2.5dp 让组与组分得开——不是漏改。
                                    .padding(horizontal = 8.dp, vertical = 3.5.dp)
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    // 行内元素套 Row(CenterVertically)：与组头行同因——FlowRow
                                    // 行内元素顶对齐，丸比时间文字高，中心错位（10-11 用户令）
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        if (selectionMode) {
                                            Icon(
                                                imageVector = if (checked) Icons.Default.CheckBox
                                                else Icons.Default.CheckBoxOutlineBlank,
                                                contentDescription = null,
                                                modifier = Modifier.padding(end = 4.dp).size(16.dp),
                                                tint = if (checked) MaterialTheme.colorScheme.primary
                                                else MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        // 时间去日期去毫秒（10-10 用户令，与请求组头行同口径）：
                                        // 日期签在列顶、毫秒无人看；裸行时间染次级灰与头行一致。
                                        // 合并组走 headTimeText 出「首末完整时间」（10-11 用户令）。
                                        Text(
                                            text = headTimeText(log),
                                            style = MaterialTheme.typography.bodySmall,
                                            fontSize = LOG_AUX_SIZE,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        // 行级丸（10-10 终案）：重试 W 主行=重试N、兜底/备用主行=
                                        // 切备用、失败主行=失败——失败链单条化后丸跟着各行走；
                                        // 插件/规则/系统消息/源错误子行裸行 pillOf 返回 null 不渲染
                                        pillOf(log, item.index)?.let {
                                            Box(Modifier.padding(start = 6.dp)) { StatusPill(it) }
                                        }
                                    }
                                    // ⚠️ 级别字母（I/W/E）整删（10-10 用户令「W,I 这种字母都删除」）：
                                    // 胶囊已承担状态表达,字母冗余
                                    // 「回原位」定位键（10-10 装机反馈用户令，10-11 用户令换显示）：
                                    // 筛选/搜索态裸行同样可跳回完整流原位（此前只有请求组头行有，
                                    // 插件/规则日志搜到后没键回不去）；弹簧顶最右，样式同组头行。
                                    // 10-11 换法：①撤 ⟲ 符号（"撤销/重来"语义，与"跳回原位"不搭）；
                                    // ②颜色沿用 primary 字 + 淡紫底（softContainerColor，与全站分类胶囊同款）——
                                    // 底色把"可点的钮"和正文隔开，比裸灰字醒目、又不与日志正文混读（10-11 用户定稿）
                                    if (showLocateKey) {
                                        Spacer(Modifier.weight(1f))
                                        Text(
                                            text = "回原位",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.primary,
                                            // 12-10（用户实拍「回原位竖排成三行」）：永单行、不换行。
                                            // 空间不够时让「耗时/大小」那枚先切字省略（它吃 weight），
                                            // 定位键与时间/丸不动。
                                            maxLines = 1,
                                            softWrap = false,
                                            modifier = Modifier
                                                .padding(start = 8.dp)
                                                .clip(AppShapes.md)
                                                .background(softContainerColor())
                                                .clickable { onLocateOriginal(log) }
                                                .padding(horizontal = 8.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                                // 源错误失败条裸行（10-13 晚用户实锤「引用的正文字号不统一」）：
                                // 同一份「源错误：…+引用正文+发音人」内容，组头吸收路径走
                                // oldStyleFail 三段分层（错误串13/正文14粗/发音人13），裸行路径
                                // 却整体 13sp——同屏一大会一小。判定=失败终点（ERROR 裸行）
                                // 且消息带 <b> 与两段以上 <br> 结构（服务端源错误全文的标志；
                                // ⚠️ 原判据数 '\n' 字符是错的——entry.message 是原始 HTML，
                                // <br> 是标签不是换行符，永远数出 0，分层从未生效），
                                // 命中即走同一分层；行高同步提到 18.2（=14×1.3，与组头同规格）。
                                // 其余裸行（规则/插件消息）维持 13sp 不动。
                                val bareFailStyle = log.level == LogLevel.ERROR && log.indent == 0 &&
                                    log.message.contains("<b>", ignoreCase = true) &&
                                    RE_BR_CI.findAll(log.message).count() >= 2
                                LogEntryBody(
                                    entry = log,
                                    darkTheme = darkTheme,
                                    metaColor = metaColor,
                                    voiceColor = voiceColor,
                                    roleChipColor = roleChipColor,
                                    pluginChipColor = pluginChipColor,
                                    // 裸行=正文档（11-11 统一走 LOG_BODY_SIZE，与请求主行同大）
                                    fontSize = LOG_BODY_SIZE,
                                    lineHeight = if (bareFailStyle) 18.2.sp else 17.sp, // 13×1.3
                                    oldStyleFail = bareFailStyle,
                                    // 命中高亮已在整行背景，正文不再叠一层
                                    highlight = log == locateHighlight,
                                    // 重试行不画正文（10-11 用户令修正）：服务端保留「开始第 N 次
                                    // 重试」原文只为让「重试N」丸解析得到，行头丸已表达同一信息，
                                    // 正文再画一遍是重复。此前把正文撤成空串导致丸也推不出来
                                    //（真机表现为「只有时间、下面空白」的一行），此处改为
                                    // 服务端留原文 + 渲染层不画正文，既不重复也不空行
                                    suppressBody = pillOf(log, item.index)?.kind == LogPillKind.RETRY,
                                )
                            }
                            }
                            // 左滑删除整撤（10-10 装机用户令「只是看日志而已，为啥要有删除」
                            // +「上次都让你改结果还是这样」——10-10 白天 M3 三件套批加的该功能
                            // 本身不该存在：日志是只读流，删除走顶栏垃圾桶清空+多选勾删两通道）。
                            // SwipeToDismissBox 包装层、透底修复（前景补 background）、
                            // onRemoveEntry 参数与 VM.removeEntry 已于 10-11 一并清干净。
                            bareContent()
                            // 条目间分隔线（10-10 用户令「分隔线需要加」）：行流撤卡后行间只剩
                            // 空白，加发丝线恢复条目边界。
                            // 11-24（方案 A，用户拍板）：换书/换章处线升级，判据与取值统一收进
                            // entryDivider（两处调用共用一份，别在渲染层各判一套）。
                            // 11-19：末项不画（见 itemsIndexed 处 isLastItem 注释）。
                            if (!isLastItem) entryDivider(currentGroups, index)
                        }

                        is LogGroups.Item.Group -> {
                            val head = renderList[item.head]
                            val memberEntries = item.members.map { renderList[it] }
                            val groupLogs = currentGroups.entriesOf(item).map { renderList[it] }
                            val groupChecked = groupLogs.all { it in checkedEntries }
                            // 老版式失败条（10-11 用户定稿「拿不准就按老版本，毕竟是起源」）：
                            // absorbError≥0 = 本组以源错误收场，渲染主体换成源错误条目
                            //（服务端已拼回请求全文：错误+正文粗+发音人信息）——
                            // 胶囊「源错误」+英文错误红+正文红粗+发音人信息不红，
                            // 请求主行正文不再重复（同一次失败一条说完，老版观感）
                            val absorbed = if (item.absorbError >= 0) renderList[item.absorbError] else null
                            // ===== 12-09（用户实拍样式）：每次失败原因各占一行，带「第 N 次」=====
                            // 用户给的样板（12-09 02:0x 截图）：
                            //   请求音频：“可是她看起来怎么比我们没大几岁？”同学
                            //   同学 · A少年03 · 男声（豆包官方）
                            //   第 1 次 超时：20秒
                            //   第 2 次 超时：20秒
                            // 所以：失败 ≥2 次时才编号（单次失败加「第 1 次」是噪音）；
                            // 第 1 次永远是吸收条（渲染主体），其余在成员区按顺序续号。
                            // ⚠️ 判据只看 ERROR 成员：WARN 重试行/成功行不参与编号。
                            // ⚠️ 12-09 复核修（编号轮次反了）：不能假设「主体=第 1 次」。
                            // 续卡路径（reopenSameSegmentCard，见 build 里 :1078 一带）会把
                            // **旧的** absorbError 挪进 members、再拿**新的**失败当主体——
                            // 于是主体是最后一次失败，硬写「第 1 次」就把轮次倒过来：
                            // 两次同文（超时：20秒）看不出来，一旦「超时→401」立刻露馅。
                            // 正解：失败清单只认**条目下标**（下标即日志先后），排序后再编号，
                            // 谁是主体只影响画在正文位还是成员位，不影响它叫第几次。
                            val failIdxList = buildList {
                                if (item.absorbError >= 0) add(item.absorbError)
                                item.members.forEach {
                                    if (renderList[it].level == LogLevel.ERROR) add(it)
                                }
                            }.distinct().sorted()
                            val failTotal = failIdxList.size
                            val numberFails = failTotal >= 2
                            // 本条目在第几次（1-based）；不在清单里（非失败行）返回 0
                            val failNoOf: (Int) -> Int = { idx ->
                                val k = failIdxList.indexOf(idx)
                                if (k >= 0 && numberFails) k + 1 else 0
                            }
                            // 行级丸：成功=「成功」（从组内 SUCCESS 成员推导——成功子行隐藏
                            // 信息上头行，主行是 INFO 推不出，aad9867 修）；失败=「源错误」
                            //（有吸收条）/「失败」（其他死法：超时/获取失败等，文案跟错误类型走）。
                            // ⚠️ 未决不兜底（10-11 用户实报「请求音频刚发出就标失败，成功后翻绿」）：
                            // 请求行发出到结果子行到达有几秒空窗——组开着、SUCCESS 没到、
                            // failedHeads 也没记，旧兜底 `?: LogPill(FAIL,"失败")` 把空窗误画成红丸。
                            // 改为没有失败证据就不出丸（结果到了由 SUCCESS/failedHeads/源错误
                            // 接管），等待期行头只有时间，与「过程未知」的语义一致
                            // 取消子行也是 SUCCESS 级别（logS 唯一出口），排除掉更稳
                            val successMember = memberEntries.firstOrNull {
                                it.level == LogLevel.SUCCESS &&
                                    !it.message.replace(RE_HTML_TAG, "").startsWith(CANCEL_MARKER)
                            }
                            // 11-16（用户实报「命中了却只显示成功丸，没有预合成」）：
                            // ===== 11-28 定稿：组头丸只判「成功 / 失败」，不再区分预合成 =====
                            //
                            // ## 为什么把「预合成」这条线整体撤掉
                            // 曾经这里有一整套「子行是预合成就画预合成丸」的推导
                            //（先靠消息前缀、11-23 改用 isPreload 字段）。撤掉的理由：
                            //它要解决的是「同一张卡分不清是播放还是备货」，而这个信息
                            //**已经不需要在卡上表达**了——
                            //   · 让路（唯一高频来源）已改为不建卡（见 SystemTtsService）；
                            //   · 预合成成功在用户看来就是「这段提前备好了」，
                            //     与播放时命中缓存的观感一致，没有区分的必要；
                            //   · 预合成有没有用，看吸顶「缓冲 N 段」是否在涨更直接。
                            // 留着的代价则很实在：三处口径（组头丸/裸行丸/复制文本）要同步，
                            // 历史上已经分叉过（「卡上写预合成、复制出去写成功」）。
                            //
                            // ⚠️ isPreloadMessage / isPreload 字段仍保留：历史日志
                            //（旧包落盘的行没有 isPreload 字段）还要靠前缀识别，
                            // 但**不再决定丸的颜色与文案**，只用于旧格式兼容判定。
                            val pill = remember(
                                item.head, successMember, absorbed, currentGroups,
                            ) {
                                when {
                                    // ===== 11-28 定稿（用户「都照你推荐」）：不再区分预合成 =====
                                    //
                                    // 丸文案统一回「成功」/「失败」两态，与预合成标签撤除配套。
                                    // 理由链（三笔提交的沿革，别再反复改）：
                                    //   · 11-22 曾把备货卡放回日志页、加「预合成」丸；
                                    //   · 11-28 早先纠偏「预合成失败应该黄字不是红字」→ 改 WARN；
                                    //   · 11-28 定稿：让路率实测 **92%**，若让路也出卡，
                                    //     4.5 分钟就是 11 张卡，全是正确行为 ⇒ 用户会以为坏了。
                                    //   所以：让路**不建卡**（SystemTtsService 分支已撤 logS），
                                    //   预合成成功并入「成功」、真失败并入「失败」。
                                    //   预合成到底有没有用，看吸顶「缓冲 N 段」在不在涨。
                                    // ===== 12-01 02:1x（用户令）：预热卡的成功丸显示成「预」 =====
                                    // 用户原话：「把成功和预热合为预，一个字表示」。
                                    // 与上方成功丸同源（都来自 successMember），只是文案分叉：
                                    // 预热卡 ⇒ 「预」，播放卡 ⇒ 「成功」。
                                    // ⚠️ 失败/请求中**不套用**：红色必须是红色，
                                    // 「预」只替代「成功」，绝不掩盖失败。
                                    successMember != null ->
                                        if (item.isPreload) LogPill(LogPillKind.OK, "预")
                                        else LogPill(LogPillKind.OK, "成功")
                                    // 丸只报状态（10-12 用户令）：原来写「源错误」——那是**原因**，
                                    // 不该占丸位。现在一律「失败」，原因交给正文首行（服务端
                                    // 已改成「源错误：…」开头，见 SystemTtsService.errorEvent）
                                    absorbed != null -> LogPill(LogPillKind.FAIL, "失败")
                                    else -> pillOf(head, item.head, currentGroups.failedHeads)
                                }
                            }
                            // ===== 12-09：pillShown 退回「只表示成功」=====
                            // 失败丸改由 failPill 统一承担（一枚、带次数），
                            // 若这里再画一次「失败」就成了两枚红丸——正是用户点名要消掉的样子。
                            // 所以 pill 现在只可能作为**成功结果丸**出场（含预热卡的「预」）。
                            val pillShown = pill?.takeIf { it.kind == LogPillKind.OK }
                            // 老版式失败条无丸后灰字（错误全文在正文区），成功尾段照旧
                            // 12-09（用户：重试后成功的卡「想加也可以加，不是非要省略」）：
                            // 最终成功就给耗时/大小——哪怕同一张卡上还挂着失败原因。
                            // 纯失败卡（无成功行）仍不放数字（10-12 用户令）。
                            // 屏宽有限：卡头是 FlowRow，放不下时整枚尾串换行，不挤时间与段号。
                            val tailText = remember(item.head, successMember, absorbed) {
                                when {
                                    successMember != null -> tailTextOfRow(successMember)
                                    absorbed != null -> null
                                    else -> tailTextOfRow(head)
                                }
                            }
                            // ===== 12-10（用户令）：搜索/筛选态（显示「回原位」时）**不画耗时、大小** =====
                            // 用户实拍图 2：搜索结果的卡头只有「时间 + 回原位 + 段号」，没有尾巴数字。
                            // 之前只做「排不下就省略」，用户明确不要截断/省略号，要**整段去掉**——
                            // 既给「回原位」腾满宽度、又和搜索结果的既有观感一致。
                            val showTail = tailText != null && !showLocateKey
                            val railColor = playingRailColor()
                            // 章名分隔标色（11-14）：drawBehind 的 lambda 不是 @Composable，
                            // 不能在里面读 MaterialTheme（CI 会报 @Composable invocations
                            // can only happen from the context of a @Composable function）——
                            // 与 railColor 同法，在这里先取值。
                            val chapterMarkColor = MaterialTheme.colorScheme
                                .onSurfaceVariant.copy(alpha = 0.35f)
                            // 组头时间（12-09 复核修 KDoc：下方这段是**旧**口径，已作废——
                            // 现在失败/合并卡也不再画区间，全站一律单点，见 :3208 调用处）。
                            // 历史（11-14 用户改口「有耗时了，结束时间就不用要了」）：
                            // 成功组=只显开始时刻（耗时尾串已表达时长，结束时刻冗余，
                            //   省出 ~100dp 给「正在朗读」丸与段号丸，链多数不再折行）；
                            // 失败/合并组=保留 起始→结束（失败链可能拖几十秒，
                            //   "拖了多久才失败"本身是排障信息，不能砍）。
                            // 起点=请求行时间，与旧口径一致。
                            // ===== 12-09（用户令「这个卡只需要请求音频的开始时间」）=====
                            // 失败/合并卡不再画「起始→结束」区间，与成功卡同为单点。
                            // 区间本来是给「拖了多久才失败」留的排障信息（11-14 定案），
                            // 用户明确不要了：失败了几次、每次什么原因，正文里逐条写着。
                            val groupHeadTime = groupTimeText(head, null, keepRange = false)
                            // 行流定稿（10-10 用户令）：成功=行头绿丸+灰数字，成员区整撤
                            // （结果信息已上头）；失败/重试/切备用的过程行仍要露出——
                            // 有非成功成员行时显示成员区（成功行本身不上，数字已在丸后）
                            // 12-09：ERROR 行已由上方「第 N 次」红错误行渲染，成员区不再重复
                            val showMembers = memberEntries.any {
                                it.level != LogLevel.SUCCESS && it.level != LogLevel.ERROR
                            }
                            Column(
                                modifier = Modifier
                                    // 行流：容器全撤，左缘直接落全站 16dp ListGutter 线；
                                    // 行间用纵向间距分隔（首行顶 6dp，行与行 8dp 由外层间隔表达——
                                    // 这里用统一 vertical 6dp，视觉等同旧行距但无线）
                                    .fillMaxWidth()
                                    // 11-13 深夜（用户最终口径）：
                                    // 「它显示的是某一章章节名的日志的时候才加底色，
                                    //   其他任何情况下都不加底色」
                                    // 判据＝这条日志自己的正文 == 它的 chapterTitle
                                    //（规则认章名时把该段原样返回，所以章名段两者逐字相同）。
                                    // 与前后日志无关、与书名无关，只看这一条。
                                    // 底色取书籍框同款 softFillBarColor()（#E7F7EC），
                                    // 文字（时间/成功丸/正文/发音人信息）一律不动。
                                    //
                                    // ===== 11-14 用户实报「这两个样式太一致了……要不就把
                                    // 章节的那个日志底色给去掉？或者给他换个其他的版式」=====
                                    //
                                    // 冲突确认：章名底色 softFillBarColor()（#E7F7EC 实色）
                                    // 与朗读行 playingRowBg()（background→primary 6% 淡绿）
                                    // 在浅色主题下几乎同色，两行相邻时分不清谁是章名谁是朗读中。
                                    // 而朗读行的「绿轨+淡底+丸」是用户定稿的三件套，不能动它。
                                    // 故**撤掉章名整行底色**，改成左侧 3dp 中性灰竖标（drawBehind），
                                    // 语义回到 11-13 的本意：章名是**分隔符**（标记"从这里进入新章"），
                                    // 不是强调；朗读中才是强调。色相上灰色 vs 绿色也彻底分开。
                                    // 竖标比底色克制：不铺满整行、不抢正文，扫一眼就能认出边界。
                                    .then(
                                        if (currentGroups.isChapterTitleLog(
                                                boldBodyOf(head), head.chapterTitle
                                            )
                                        )
                                            Modifier.drawBehind {
                                                drawLine(
                                                    color = chapterMarkColor,
                                                    strokeWidth = 3.dp.toPx(),
                                                    start = Offset(0f, 2.dp.toPx()),
                                                    end = Offset(0f, size.height - 2.dp.toPx()),
                                                )
                                            }
                                        else Modifier
                                    )
                                    // 11-14「正在朗读」行强调（用户定稿三件套之二三）：
                                    // 行左缘 3px 绿轨 + 行底极淡绿。章名段底色逻辑保留
                                    //（两者同时命中时章名底色优先——章名行不会同时是朗读行
                                    // 以外的情况，叠加无意义，故章名分支在前）。
                                    .then(
                                        if (playingMatch?.contains(item.head) == true)
                                            Modifier
                                                .background(playingRowBg())
                                                .drawBehind {
                                                    drawLine(
                                                        color = railColor,
                                                        strokeWidth = 3.dp.toPx(),
                                                        start = Offset(0f, 0f),
                                                        end = Offset(0f, size.height),
                                                    )
                                                }
                                        else Modifier
                                    )
                                    // 11-15 同批：组卡内容线 16→8，与裸行/进度行同线
                                    //（推导见上面裸行那段注释）。
                                    .padding(horizontal = 8.dp, vertical = 6.dp)
                                    .then(
                                        if (selectionMode) Modifier.clickable {
                                            // 组=多选粒度：整组勾/整组取消
                                            if (groupChecked)
                                                onCheckedChange(checkedEntries - groupLogs.toSet())
                                            else
                                                onCheckedChange(checkedEntries + groupLogs.toSet())
                                        }
                                        // 非多选：点行弹快捷面板（换发音人），锚定请求主行
                                        else Modifier.clickable { quickPanelEntry = head }
                                    )
                            ) {
                                // 头部行（10-10 装机反馈两令）：①撤丸间「→」——成功一行
                                // 只有「时间 成功 大小·耗时」，箭头是多余符号（用户不认），
                                // 保留 FlowRow 换行（药丸链过长仍折行不截断）；②对齐——
                                // ⚠️ FlowRow 没有 verticalAlignment 参数（CI 37959867285 实锤，
                                // 静守卫盲区），主轴对齐走 verticalArrangement=Arrangement.Center；
                                // 丸与文字垂直同轴另由丸内衬对齐（labelSmall 自身高度小）
                                // 11-14 用户令（①「34/306 放那里无法区分也不好看」）：
                                // 段号**靠右单独站**，不再贴在耗时体积后面。
                                // ===== 12-09 晚（用户实拍「喇叭＋段号独占一行，每张卡白长一行」）=====
                                // 09:10 那版把它俩整块下移，初衷是防「一行放不下」。定稿改回**一行**——
                                // 实测放得下（390dp 屏，卡内扣掉边距后内容宽约 337dp）：
                                //   「16:44:42 + 成功丸 + 2.5s, 211.9 KB」≈ 210dp
                                //   ＋「▶ 68/87」≈ 59dp（含 8dp 间隙）⇒ 合计 ≈ 269dp，余 68dp；
                                //   再加上行首可能出现的波形 23dp、多选勾选框 20dp、
                                //   「兜底＋失败×N＋成功」三枚丸时多出约 100dp，
                                //   最挤的一张也 ≈ 325/337 —— 仍不折行，只是尾串会被切短。
                                // 当初真正的病是**尾串自己折断**（第一行挤成「707.9 / KB」），
                                // 那一处已由尾串 maxLines=1 + 末尾省略号修掉，与段号摆哪儿无关。
                                //
                                // 现在的版式（Row 把这一行切成「左侧内容槽 + 右侧段号」，
                                // 结构同 11-14）：
                                //   左槽「波形 时间 丸 尾串」= Row(weight 1f)：
                                //     · 放得下 ⇒ 全在一行（常态）；
                                //     · 放不下 ⇒ 尾串**末尾切字**（画满这一行 + 「…」），
                                //       段号原地不动；不折行：折行会把「707.9 KB」这种
                                //       数字串在中间劈开，正是 12-09 那条实报的坏样子；
                                //   右侧固定槽「▶ 段号」＝ Row 的最右兄弟，不参与折行 ⇒
                                //     永远不会被拆成「21/10」+「4」两截；窄到连它也放不下时，
                                //     整块下移到第二行靠右（与 09:10 同款兜底，但只在极窄才发生）。
                                Row(verticalAlignment = Alignment.Top) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    // 行内元素套 Row(CenterVertically)（10-11 用户令「药丸内的文字
                                    // 和时间不在一个水平线上」）：外层的行内元素若顶对齐，丸
                                    //（labelSmall +2dp 内衬）比时间文字高，中心会错位。
                                    // 「回原位」键与尾串都用 weight 顶右（Row 内 weight 只管行内）。
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        if (selectionMode) {
                                            Icon(
                                                imageVector = if (groupChecked) Icons.Default.CheckBox
                                                else Icons.Default.CheckBoxOutlineBlank,
                                                contentDescription = null,
                                                modifier = Modifier.padding(end = 4.dp).size(16.dp),
                                                tint = if (groupChecked) MaterialTheme.colorScheme.primary
                                                else MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        // 11-14「正在朗读」丸：只插在本组被匹配为朗读段时。
                                        // 链首位置（时间之前）＝用户定稿次序①；绿描边样式与
                                        // StatusPill 同款字号，区别于「成功」实底丸（身份 vs 结果）。
                                        //playingMatch 捕获的是 remember 快照，这里用当前值判断
                                        //
                                        // 11-16 整段高亮：**波形图标只画在段首那一笔**，其余笔只给
                                        // 行底色+左缘绿轨（见上面的 contains 判据）。理由：同一段
                                        // 拆成 3 笔时三张卡都跳动效，看着像同时在念三样东西；
                                        // 段首一个波形 + 整段底色才是「这是同一段」的正确表达。
                                        val isPlayingHead = playingMatch?.entryIndex == item.head
                                        if (isPlayingHead) {
                                            // 11-14 用户令：文字胶囊 → **彩色播放图标**（见
                                            // PlayingIndicator 注释：省 58dp，是从根上解决
                                            // "这一行放不下"，不是靠压边距凑）。
                                            // 贴齐行内容左缘（容器 8dp 处），与下方正文同线。
                                            // 11-15 用户令「动态播放的图标跟时间距离太近了」：
                                            // 波形 Canvas 18dp 画满、右缘与时间零间距。
                                            // end=5dp 留呼吸——参照同排多选勾选框的 end=4dp
                                            //（同为"行首图标与时间"的间距档），波形更宽再让 1dp。
                                            Box(Modifier.padding(end = 5.dp)) {
                                                PlayingIndicator()
                                            }
                                        }
                                        Text(
                                            // 时间字号 13→12sp（10-12 用户令「时间栏字号缩小一号」）：
                                            // 与正文 14sp 拉开两档，进一步让行内重心落在丸上
                                            text = groupHeadTime,
                                            style = MaterialTheme.typography.bodySmall,
                                            fontSize = LOG_AUX_SIZE,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        // 状态链（10-12 三改，用户令「这个乘几是不是错误的改法…干脆去掉吧；
                                        // 重试要不要另外起一行，你来定吧」；11-10 三改撤过胶囊、同日四改已恢复）：
                                        // ①所有丸一律不带 ×N（两套语义打架，理由见 pillOf 上方注释）；
                                        // ②重试字**不另起一行**，仍并排在状态胶囊后——用户 10-12 上午刚定过
                                        //   「重试和失败是紧密联系的，别单独占一行」，另起行会把一次失败
                                        //   撑成三行，听书时刷屏；并排时「失败 重试」已把过程说清。
                                        // ③「失败×N」第三枚累计丸整撤（它就是用户点名那个乘几）。
                                        // 元素次序维持「时间 → 胶囊 → 尾串」（10-12 用户令「其他不变」）：
                                        // 曾把成功字提到时间前，用户明确否掉，别再动。
                                        // ===== 12-09（用户三次定稿）：丸是「顶替」，不是「并排堆叠」 =====
                                        //
                                        // 用户原话（按先后）：
                                        //   ①「请求中他出来一个结果，他就把这个请求中给顶替了，不管这个结果是成功还是失败」
                                        //   ②「那你重试第一次的时候，他的结果不管是成功和失败，也应该把这个重试这个丸给顶替了」
                                        //   ③「应该是失败×2 ×3，用一个失败丸就可以表示几次重试失败，后面数字改改就行」
                                        //
                                        // 于是丸分成两档，且**只在各自时态出现**：
                                        //   · 在途过程丸：请求中 / 重试（灰）——出结果即被顶替，结束的卡上不出现；
                                        //   · 结果丸：失败（红，次数进文案）/ 成功（主色）。
                                        // 例外只有兜底：它是「音色换掉了、换不回来」的最终来路，
                                        // 不参与顶替，常驻卡头（琥珀，12-08 用户实报要求别跟重试的灰混）。
                                        //
                                        // 失败计数：每次重试行都意味着前一次失败（见 SystemTtsService 的
                                        // 「开始第 N 次重试」），所以
                                        //   失败次数 = 重试行数 + (本卡是否以失败定格 ? 1 : 0)
                                        // 成功定格的卡：retryCount 次失败 + 最后成功 ⇒「失败 ×N」「成功」两枚；
                                        // 失败定格的卡：只一枚「失败 ×N」，N 把最后一次也算进去。
                                        val endedOk = successMember != null
                                        val endedFail = !endedOk &&
                                            (absorbed != null || item.head in currentGroups.failedHeads)
                                        // 12-09 复核修（两套口径）：卡头次数原先按「重试行数 + 是否失败定格」算，
                                        // 与卡内实际画出来的失败行数**不同源**，可分叉：
                                        //   · 占位/兜底失败只置 groupFailed、不产 ERROR 行 ⇒ 卡头「失败 ×2」而卡内 0 行；
                                        //   · 重试号被夹在中间的裸行挡住、加到旧卡上 ⇒ 卡头次数比卡内行多。
                                        // 现在优先用**卡内失败清单的长度**（用户看到的行数），
                                        // 清单为空（失败但没有原因行可画）才退回计数公式，保证不吞失败。
                                        val failCount = if (failTotal > 0) failTotal
                                        else item.retryCount + if (endedFail) 1 else 0
                                        // 「失败 ×1」不写乘号（一次失败就是「失败」，写 ×1 反而像强调次数）
                                        val failPill = if (failCount >= 1)
                                            LogPill(
                                                LogPillKind.FAIL,
                                                if (failCount >= 2) "失败 ×$failCount" else "失败",
                                            ) else null
                                        // 12-08：兜底丸与重试丸并排（两枚都表示「这一卡的来路」）。
                                        // 12-08 二改（用户实报「兜底丸跟重试一样是灰的、重试过还不显示」）：
                                        //   ① 用 logPillKind.STANDBY（琥珀），不再借 RETRY 的灰——它是
                                        //      「换过音色」这件独立的事，跟「重试了几轮」不是一个语义层；
                                        //   ② 去掉 `retryCount == 0` 的隐藏条件：兜底这一笔自己也可能
                                        //      内部重试过，一旦重试过就吞掉「兜底」标记，用户就分不清
                                        //      这张卡到底是原音色还是换了备用。
                                        val standbyPill = if (item.standby)
                                            LogPill(LogPillKind.STANDBY, "兜底") else null
                                        // 11-15 用户定稿：没有结局的卡如实显示「请求中」
                                        // （中性灰，不借用成功绿、也不借用失败红）。
                                        // 12-09 定稿：它是**在途过程丸**——一旦有结果就被结果丸顶替，
                                        // 所以只在 pending 时出现；已经在重试的卡显示「重试」而不是
                                        // 同时挂两枚（用户：「重试跟请求中是一个状态」）。
                                        val pendingPill = if (item.pending)
                                            LogPill(
                                                if (item.retryCount > 0) LogPillKind.RETRY
                                                else LogPillKind.PENDING,
                                                if (item.retryCount > 0) "重试" else "请求中",
                                            ) else null
                                        // ===== 12-09 改：丸按「谁顶替谁」排，不再按事件先后堆 =====
                                        // 兜底（常驻最前：它是这张卡的来路）→ 失败×N（已过去的失败）
                                        // → 成功（最终结果）→ 在途过程丸（只可能在 pending 时出现，
                                        // 且与「成功」互斥，所以实际永远排在最后一个可见丸位）。
                                        standbyPill?.let {
                                            Box(Modifier.padding(start = 6.dp)) { StatusPill(it) }
                                        }
                                        // 失败丸：整卡只此一枚，次数在文案里（用户：「后面数字改改就行」）
                                        failPill?.let {
                                            Box(Modifier.padding(start = 6.dp)) { StatusPill(it) }
                                        }
                                        // 结果丸（成功/预）放最后
                                        pillShown?.let {
                                            Box(Modifier.padding(start = 6.dp)) { StatusPill(it) }
                                        }
                                        pendingPill?.let {
                                            Box(Modifier.padding(start = 6.dp)) { StatusPill(it) }
                                        }
                                        // 胶囊后的灰字（成功=「耗时，大小」/失败主行=截短原因），留 6dp 隙。
                                        // 11-10 四改恢复胶囊后，胶囊与尾串之间靠 6dp 间隙分隔（不再靠空格）；
                                        // 三改期间"只用空格"的口径随胶囊一起作废。
                                        // 10-12 用户令「后两项交换下位置，并用逗号隔开，其他不变」：
                                        // 重排已在 tailTextOfRow 里做完（1.2s，103.0 KB），此处只管画。
                                        // 10-13 深夜用户令「胶囊后边的文字大小跟时间大小不一致」：13sp→12sp，
                                        // 与同一行的时间栏（12sp）和胶囊内文字（12sp）统一。
                                        // 失败原因红=旧正宗红 #F44336（10-10 用户令「错误的红色要用
                                        // 以前正宗的红色」——colorScheme.error 在动态取色下偏暗紫红）
                                        if (showTail) {
                                            Text(
                                                text = tailText,
                                                style = MaterialTheme.typography.bodySmall,
                                                fontSize = LOG_AUX_SIZE,
                                                // 11-28：预合成失败走 WARN ⇒ 尾串也用琥珀黄，
                                                // 与丸同色（否则丸黄、原因灰，两截对不上）。
                                                // 真失败仍是旧正宗红 #F44336（10-10 用户令）。
                                                // 12-09：失败丸改由 failPill 承担，pillShown 只剩成功，
                                                // 所以配色要取「失败丸优先」——否则失败卡的尾串会掉成灰色。
                                                // ⚠️ 复核确认：下面的 WARN 分支**已不可达**
                                                // （failPill 只可能是 FAIL、pillShown 只可能是 OK）。
                                                // 11-28 那套「预合成失败走琥珀黄」随预合成丸一起撤掉了，
                                                // 分支留着只为将来真要分黄色时不必再查历史；别当成活代码读。
                                                // 12-09：合并卡（失败→重试→成功）的尾串是**成功**的
                                                // 耗时大小，取色要让成功丸优先，否则整行红字像还没成功。
                                                // 纯失败卡没有尾串（absorbed!=null 且无成功行 ⇒ null），不受影响。
                                                color = when ((pillShown ?: failPill)?.kind) {
                                                    LogPillKind.FAIL ->
                                                        Color(if (darkTheme) 0xFFE57373 else 0xFFF44336)
                                                    LogPillKind.WARN ->
                                                        Color(if (darkTheme) 0xFFD9A93F else 0xFF8A5B00)
                                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                                },
                                                modifier = Modifier
                                                    // ===== 12-09 晚定稿：真·末尾省略 =====
                                                    // weight(1f, fill=false) = 拿到「丸之后剩下的宽度」：
                                                    // 放得下按自然宽度画（常态，实测余 60dp 以上）；
                                                    // 放不下就在**末尾切字**加「…」（只切掉放不下的那几个字），
                                                    // 不是整枚丢掉，也不会把「707.9 KB」劈成两行。
                                                    // ⚠️ 必须给 weight：FlowRow 里 item 的测量宽度是整行宽，
                                                    // 放不下只会整枚折到下一行、根本不触发省略号。
                                                    .weight(1f, fill = false)
                                                    .padding(start = 8.dp),
                                                // ===== 12-09（用户截图：第一行挤成两行「707.9 / KB」）=====
                                                // 尾串永远单行、不换行；放不下走末尾省略号。
                                                maxLines = 1,
                                                softWrap = false,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        // ===== 11-30（需求 2）：同段重复合成的次数交代 =====
                                        //
                                        // 合并后只剩一张卡，但「这段其实做了几次」是排障真实信息
                                        // （用户原话「显示三张成功我还以为都成功了还显示3次」——
                                        // 他要知道的正是「做了 3 次，但只有 1 个结果」）。
                                        // 用**灰色小字**而不是丸：丸位只表达结果状态（成功/失败/请求中），
                                        // 笔数是过程量，两者不能挤进同一个视觉层。
                                        //
                                        // ⚠️ 措辞用「合成 N 次」而不是「重试 N 次」：
                                        // 「重试N」丸已有既定含义（同一次请求内部引擎重试了几轮），
                                        // 两者会同时出现在一张卡上（重提 + 每笔内部又重试过），
                                        // 同词不同义会读成同一个东西。
                                        // ===== 12-02 03:5x（用户令）：删掉身份灰字「预热」 =====
                                        // 用户原话：「我要删的就是这个灰字，没啥用吧，跟前面的
                                        // 预合成丸意思重复了」。
                                        //
                                        // 沿革（三笔，别再反复加）：
                                        //   · f570f733 加灰字「预热」——当时成功态没有身份标识；
                                        //   · dc532be0 把身份并进成功丸（丸文案＝「预」）——灰字对
                                        //     成功态已冗余，但**非成功态**仍留着（本块）；
                                        //   · 本节删除：非成功态的卡上，身份已由**正文首行**承载
                                        //     （预合成请求行本来就写着「请求音频」，日志分组与
                                        //     播放卡同构），再加一枚灰字只是把同一件事说两遍、
                                        //     白占一个视觉位。状态丸（「请求中」/「失败」）
                                        //     只报状态、不报身份，两者职责不重叠的顾虑已不成立。
                                        //
                                        // ⚠️ 成功态的「预」丸保持不变——那是 dc532be0 用户亲自
                                        // 定的一字标识，且有区分播放卡（「成功」）的作用。
                                        // ===== 12-01 02:1x（用户令）：删掉「合成 N 次」 =====
                                        // 用户问「合成几次它表示什么意思，什么情况需要」——答：
                                        // 同一段被提交给引擎的笔数。但它交待的是**过程有多折腾**，
                                        // 不是「这段有没有播好」，而且会误导：12-01 场段 10 显示
                                        // 「合成 2 次 + 成功」，实际那一段根本没出声（静音占位被
                                        // 当成品缓存了，见 5cd3b3e0）。既然双跑已修、静音已拦，
                                        // 这个计数就是旧病残留的诊断杂质，删掉。


                                        // 11-14 段号丸（链尾⑤，浅灰小字）：
                                        // 每张请求卡都标自己的段落位置「N/M」（用户令，2026-11-14：
                                        // 「每一个请求音频日志都得标1/5这种段落标记，现在只有
                                        // 当前朗读卡片有」）。数据来自本卡请求行自带的
                                        // paraIndex/paraTotal（U阅 每段一次请求时随 Bundle 带入，
                                        // MDC 落盘；组头=请求行，取 head 的字段即可）。
                                        // paraIndex<0 = 旧版 U阅/第三方没带 → 不标，老日志不变。
                                        // 正在朗读卡的动态段号丸（第 N 段）保留在下方——两者互补：
                                        // 静态段号=这笔请求属于哪段；动态丸=现在正读到哪段。
                                        // 11-14 用户实报（第二次）「图1，那个34/306放那里无法区分，
                                        // 也不好看」：
                                        // 旧版是裸数字紧贴耗时后面（`1.6s, 29.1 KB 34/306`），
                                        // 与耗时连成一片、读不出来是"段号"；链长时还会被折行
                                        // （图 2 的「11/10 4」折成两行，更难看）。
                                        // 现在统一三件事：
                                        //  ① 加浅底胶囊（softFillBarColor，与筛选选中态同档）——
                                        //     独立视觉块，一眼看出这是"段落位置"而不是耗时的一部分；
                                        //  ② 括号式（34/306），与朗读行/书章行写法完全一致；
                                        //  ③ 锁单行 + 不换行，链过长时整块折到下一行而不是拆开数字。
                                        // 11-14 用户实报（第三次）「正在朗读的日志第一行放不下，
                                        // 你看看咋处理」：这一行已并列「正在朗读丸 + 时间 +
                                        // 成功丸 + 耗时体积」四件，再加段号必然挤爆
                                        //（旧版就是挤成「21/10 4」两行）。
                                        //
                                        // 修法：**朗读行不显示静态段号**——它下面的动态段号丸
                                        // （playingSnapshot.segIndex）本来就表示"现在读到第几段"，
                                        // 两个段号在这张卡上是重复信息（静态=这笔请求属于哪段，
                                        // 动态=现在读到哪段；朗读中两者恒等）。
                                        // 非朗读行无动态丸，静态段号照常显示（用户令「每张请求卡
                                        // 都得标段落标记」）。
                                        // 11-14 用户令（①「34/306 放那里无法区分也不好看」）：
                                        // 段号已从 FlowRow 内部**移出**，改为外层 Row 的最右端
                                        // （见下方 FlowRow 结束后的 Text）。原因：放在链尾时
                                        // 它与「耗时体积」首尾相接，读成一个数字串；且参与折行
                                        // 会被拆成「21/10」+「4」。移出后它固定靠右、永不被拆。
                                        // 朗读行照旧不显示静态段号（动态段号已经在胶囊里）。
                                    }
                                    // 「回原位」定位键（筛选/搜索态）：弹簧顶到最右，动作留右手位。
                                    // 10-11 换显示：淡紫底胶囊（与裸行同口径）
                                    if (showLocateKey) {
                                        // 12-10：搜索/筛选态已把耗时大小整段撤掉（showTail=false），
                                        // 这里弹簧直接顶，把「回原位」推到最右（与图 2 搜索结果一致）。
                                        if (!showTail) Spacer(Modifier.weight(1f))
                                        Text(
                                            text = "回原位",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.primary,
                                            // 12-10（用户实拍「回原位竖排成三行」）：永单行、不换行。
                                            maxLines = 1,
                                            softWrap = false,
                                            modifier = Modifier
                                                .padding(start = 8.dp)
                                                .clip(AppShapes.md)
                                                .background(softContainerColor())
                                                .clickable { onLocateOriginal(head) }
                                                .padding(horizontal = 8.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                                // 11-14 段号（用户令 ①+③）：**靠右单独站**，且**所有日志行统一**
                                // ——朗读行也一样走这里（用户第三次纠正：「右侧 1/32 跟其他日志
                                // 都要统一」）。不再有"朗读行特殊处理"这条分叉。
                                //   · 位置：Row 最右端，与左侧链之间靠 padding 留白隔开，
                                //     不再与「耗时体积」首尾相接读成一个数字串；
                                //   · 不参与 FlowRow 折行 ⇒ 永远不会被拆成「21/10」+「4」；
                                //   · 颜色与耗时体积同档灰（onSurfaceVariant）——同属辅助数据，
                                //     单独给色会让人以为它另有含义。
                                // 朗读行的空间由此腾出：第一行只放「正在朗读丸 + 时间 +
                                // 成功丸 + 耗时体积」四件，段号移到右端，一行放得下。
                                // 11-21 定稿：顺序 [喇叭][段号]，喇叭跟着段号走（固定 10dp 间距，
                                // 段号自然宽度右对齐）。用户拍板口径见下方「右侧操作角」块。
                                val segText = segLabelOf(head)
                                if (segText.isNotEmpty()) {
                                    // 12-09 晚定稿：喇叭＋段号回到**行内最右**（不再自占一行）。
                                    // 这一列是 Row 的最右兄弟、宽度只等于内容，所以：
                                    //   · 常态：与时间/丸/尾串同一水平线，卡高省掉整整一行；
                                    //   · 让位顺序：空间不够时**先切尾串**（它吃 weight），
                                    //     时间/丸/本槽不动 ⇒ 数字永远整块、永不被拆开。
                                    // 段号自然宽度右对齐贴内容右缘，喇叭紧贴其左 10dp（11-21 拍板口径）。
                                    Row(
                                        modifier = Modifier.padding(start = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                    // 12-15 用户装机实看后定稿：**系统字体**（FontFamily.Default）。
                                    // 沿革：11-19 起用 IBM Plex Mono 子集 → 12-15 试过等宽
                                    // （FontFamily.Monospace / DroidSansMono，复现预览的回退字形），
                                    // 装机后用户判「这个数字效果不行」，改回系统无衬线，与时间、
                                    // 状态丸同一套字形。层次只靠颜色：分子 onSurface 深色，分母
                                    // onSurfaceVariant.copy(alpha=0.55) 淡灰；不请求额外字重（默认常规）。
                                    // 字号(LOG_AUX_SIZE)、位置、喇叭都不动。
                                    // 无分母（旧日志没带 paraTotal）时只有分子用深色。
                                    // 分子/分母以最后一个 '/' 分段；有笔序「17（1）/97」时分子整体含括号。
                                    val segFontFamily = FontFamily.Default
                                    val segSlash = segText.lastIndexOf('/')
                                    val segStyled = buildAnnotatedString {
                                        if (segSlash > 0) {
                                            withStyle(
                                                SpanStyle(
                                                    fontFamily = segFontFamily,
                                                    color = MaterialTheme.colorScheme.onSurface,
                                                )
                                            ) { append(segText.substring(0, segSlash)) }
                                            withStyle(
                                                SpanStyle(
                                                    fontFamily = segFontFamily,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                                                )
                                            ) { append(segText.substring(segSlash)) }
                                        } else {
                                            withStyle(
                                                SpanStyle(
                                                    fontFamily = segFontFamily,
                                                    color = MaterialTheme.colorScheme.onSurface,
                                                )
                                            ) { append(segText) }
                                        }
                                    }
                                    // ===== 11-21 定稿（用户拍板）：喇叭跟着段号走 =====
                                    // 沿革：11-20 五改把它挪到段号右侧钉死右缘（方案A）→ 用户看装机图
                                    // 要求回到段号左侧 → 中间试过「段号固定槽」（方案B）→ 用户最终选
                                    // 「跟着段号长度自己变、与段号保持一个合理的固定间距」。
                                    // 即：顺序 [喇叭][段号]，段号自然宽度、右对齐贴内容右缘，
                                    // 喇叭紧贴其左 10dp——喇叭的 x 随段号字数左右微移（同屏最多
                                    // 一个字宽 ≈7dp），换来「零空隙 + 不依赖最长段号宽度」。
                                    // 这是用户明确接受的取舍：粘着段号、不用空槽、不做固定位。
                                    if (onSpeakerAction != null) {
                                        Box(modifier = Modifier.size(22.dp)) {
                                            // 12-11 晚（用户令「播放键干脆一直显示，只靠通知」）：
                                            // 判据已删——数据齐全就画键；点了 U阅 没执行由宿主提示。
                                            if (isSpeakerEligible(head)) {
                                                // 11-20 修「长按键会触发长按日志多选」：
                                                // 拖选手势挂列表 Initial 通道、先于子节点拿到事件，
                                                // 只判「按住 400ms 不动」不看落点——本键长按抢不过它。
                                                // 这里把自己的窗口矩形登记给家长（见 speakerHitRects 注释），
                                                // 长按下指命中即整笔放行，长按动作归本键自己处理。
                                                DisposableEffect(head) {
                                                    onDispose { speakerHitRects.remove(head) }
                                                }
                                                Box(
                                                    modifier = Modifier
                                                        .fillMaxSize()
                                                        .onGloballyPositioned { c ->
                                                            speakerHitRects[head] = Rect(
                                                                offset = c.positionInWindow(),
                                                                size = Size(
                                                                    c.size.width.toFloat(),
                                                                    c.size.height.toFloat(),
                                                                ),
                                                            )
                                                        }
                                                        // ===== 12-06（用户定稿）：单击/长按对调 =====
                                                        // 单击 = 从这段开始读（会跳段、打断朗读）
                                                        // 长按 = 播放本段（原"试听"，不打断朗读）
                                                        // 「重新合成」已按用户令删除，菜单随之撤掉。
                                                        // 文案与阅读页对齐：那边单击是「播放该段音频」、
                                                        // 长按是「从该段开始连续朗读」（ContentTextView.kt）。
                                                        .combinedClickable(
                                                            onClickLabel = "从这段开始朗读",
                                                            onLongClickLabel = "播放本段音频",
                                                            onClick = { onSpeakerAction?.invoke(head) },
                                                            onLongClick = { onPlaySegment?.invoke(head) },
                                                        ),
                                                    contentAlignment = Alignment.Center,
                                                ) {
                                                    Icon(
                                                        // ▶ 而非 🔊：单击语义已从「试听」变成「从这段开始读」，
                                                        // 后者会跳段、打断朗读，误触代价不同，图形要让行为一眼可辨。
                                                        imageVector = Icons.Default.PlayArrow,
                                                        contentDescription = "从这段开始朗读（长按播放本段音频）",
                                                        modifier = Modifier.size(15.dp),
                                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                                                    .copy(alpha = 0.78f)
                                                    )
                                                }
                                            }
                                        }
                                    }
                                    Text(
                                        text = segStyled,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontSize = LOG_AUX_SIZE,
                                        // 12-15 定稿：段号用系统字体（见上方注释）；Text 级 fontFamily
                                        // 只作兜底，逐段样式已由 SpanStyle 指定。
                                        fontFamily = FontFamily.Default,
                                        // 12-15 方案 C3：颜色逐段由 SpanStyle 指定（分子深、分母淡），
                                        // Text 级 color 退为兜底，不再整段同色。
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        softWrap = false,
                                        // 与喇叭固定 10dp 间距（间距恒定，位置跟着段号宽度走）
                                        modifier = Modifier.padding(start = 10.dp),
                                    )
                                    }
                                }
                                }   // ← 关闭「左侧链 + 右侧段号」的 Row（12-09 晚回到一行）
                                // ⚠️ 12-09 改：10-11 那套「把源错误条目当渲染主体、正文由它捎带」
                                // 已停止使用（多次失败时正文会夹在两条错误之间）。现在错误条
                                // 只贡献**错误串那一行**，正文与发音人一律走下面的请求主行。
                                // ===== 12-09（用户令「只有错误提示才用红字，有好几次就依次红字」）=====
                                // 红错误集中在**正文上方**，逐条「第 N 次 …」一条一行；
                                // 正文与发音人回到普通卡的位置与样式（下方、不红）。
                                // 旧版式把错误串与正文塞在同一条里（服务端拼的
                                // 「错误串<br>正文<br>发音人」），多次失败时正文会夹在
                                // 第 1 次和第 2 次中间，读起来像正文的附注——这里拆开。
                                // 正文段必须从错误条里剥掉，否则同一段正文会显示两遍。
                                failIdxList.forEach { fIdx ->
                                    val fe = renderList[fIdx]
                                    val no = failNoOf(fIdx)
                                    Column(if (no > 0) Modifier.padding(top = 2.dp) else Modifier) {
                                        LogEntryBody(
                                            entry = fe.copy(
                                                message = (if (no > 0) "第 $no 次 " else "") +
                                                    failReasonOnly(fe.message),
                                            ),
                                            darkTheme = darkTheme,
                                            metaColor = metaColor,
                                            voiceColor = voiceColor,
                                            roleChipColor = roleChipColor,
                                            pluginChipColor = pluginChipColor,
                                            // 错误行与成员行同档 13sp（11-11 三段规格）
                                            fontSize = LOG_BODY_SIZE,
                                            lineHeight = 17.sp,
                                            emphasizeError = true,
                                            highlight = fe == locateHighlight,
                                        )
                                    }
                                }
                                LogEntryBody(
                                    entry = head,
                                    darkTheme = darkTheme,
                                    metaColor = metaColor,
                                    voiceColor = voiceColor,
                                    roleChipColor = roleChipColor,
                                    pluginChipColor = pluginChipColor,
                                    // 请求主行 14sp（10-10 字号令纠偏：「缩到与声音信息一样」
                                    // 只指插件/规则裸行；主行恢复排版实验 1008 定版 14sp，
                                    // 内三段分层回前缀13/正文14/声音12——见 LogEntryBody isRequestHead）
                                    // 11-11 恢复：收档时这里被压到 13，现用 LOG_HEAD_SIZE 回到 14。
                                    fontSize = LOG_HEAD_SIZE,
                                    lineHeight = 18.2.sp, // 14×1.3（还原收档前的原值；收档时曾压到 17）
                                    // 排版实验 1008（C）：只染"请求音频："前缀，正文回默认色
                                    isRequestHead = true,
                                    highlight = head == locateHighlight ||
                                        // 11-14 一键复位：滚达后短暂高亮 2 秒（与搜索定位同视觉）
                                        head == resumeHighlightEntry,
                                )
                                // 过程成员行（10-10 用户令终版）：失败丸行（时间+丸，无文字）
                                // 之后，**失败的详细信息单独列一行**——成员区 ERROR 行（完整
                                // 「源错误： xxx」）必须显示；成功行不上（数字已进丸后）。
                                // WARN 重试/兜底等过程行不在成员区（失败链单条化后它们已
                                // 独立成裸行，见裸行分支）
                                if (showMembers) {
                                    item.members.forEach { mIdx ->
                                        val m = renderList[mIdx]
                                        if (m.level == LogLevel.SUCCESS) return@forEach
                                        // 12-09：错误行已在上方集中渲染，跳过避免双显
                                        if (m.level == LogLevel.ERROR) return@forEach
                                        // 12-09 复核修：编号取该行在失败清单里的位置，
                                        // 不再「从主体往下数」——主体未必是第 1 次（见 failIdxList 注释）
                                        val myFailNo = failNoOf(mIdx)
                                        Column(Modifier.padding(top = 2.dp)) {
                                            LogEntryBody(
                                                // 12-09：多次失败时逐条编号，与主体同一套口径
                                                entry = if (myFailNo > 0)
                                                    m.copy(message = "第 $myFailNo 次 " + m.message)
                                                else m,
                                                darkTheme = darkTheme,
                                                metaColor = metaColor,
                                                voiceColor = voiceColor,
                                                roleChipColor = roleChipColor,
                                                pluginChipColor = pluginChipColor,
                                                fontSize = LOG_BODY_SIZE,
                                                lineHeight = 17.sp, // 13×1.3
                                                emphasizeError = true,
                                                highlight = m == locateHighlight,
                                            )
                                        }
                                    }
                                }
                            }
                            // 条目间分隔线（10-10 用户令）：与裸行分支同款，组与组之间画线
                            // 11-24：升级为 entryDivider（换书/换章分级，判据见函数处注释）。
                            // 11-19：末项不画（见 itemsIndexed 处 isLastItem 注释）。
                            if (!isLastItem) entryDivider(currentGroups, index)
                        }
                    }
                }
                // ===== 11-17 用户令「整行删掉」=====
                // 「已经到底了 · 共 N 条 · 点此回顶部」边界行整行撤（用户本轮拍板：
                // 「我感觉都不合适，现在也不美观」）。终点提示与点此回顶部入口一并消失，
                // 回顶部仍剩双击标题栏入口（10-10 用户令的入口不缺）。
                // 尾白（下方 item）：跟随朗读态按缺口式补，其余态 8dp 呼吸，见下注。
                item {
                    // 尾部 Spacer 曾用 navigationBarsPadding（手势条避让）——与本页上游
                    // MainPager bottomPad（含手势条）+ TtsLogScreen calculateBottomPadding
                    // 两层避让叠加，列表末尾与底栏之间多出一条空白（10-10 装机截图实锤）。
                    // 改固定为 TAIL_BREATH_DP（现 0dp）只做行尾呼吸，手势条高度由上游两层负责。
                    // ⚠️ 原文写「8dp」是 11-17 之前的数值，TAIL_BREATH_DP 早已是 0；此处按实际常量改口径。
                    //
                    // 11-15 用户令「朗读行要落在中部」：朗读行通常挨着列表末端，
                    // 下方没内容它就滚不上去——尾部留白给足「把朗读行顶到锚线」的余量。
                    // ===== 11-17 缺口式（用户实报「点击最新下方全是空白…看着也不好看」）=====
                    // 旧版常驻 0.65 视口尾白有两个毛病：①跟随最新/↓ 跳底把末项顶到视口顶，
                    // 下方全是空白；②朗读行后面明明还有日志（预合成在刷，常态），白填那么多。
                    // 新口径：
                    //   · 只在**跟随朗读态**补缺口——自然/跟随最新态尾白=TAIL_BREATH_DP（现 0dp），贴底无空白；
                    //   · 缺口 = 视口×(1−锚点)（锚线下方所需，11-18 修正，旧公式少算）
                    //    − 朗读行之后剩余项的估算高度（×朗读行自身行高，主题字号自动校准）；
                    //    ≤0 时 TAIL_BREATH_DP（现 0dp）。
                    //   · 上限 FOLLOW_TAIL_RATIO 兜底（=1−锚点，保锚线必可落位）。
                    // 装机若觉得空太多/太少，只调 FOLLOW_TAIL_RATIO / FOLLOW_ANCHOR_RATIO。
                    // 12-26：先落成局部值——playingMatch 现在是 delegated property
                    //（State 委托），`if (x != null)` 之后不再有智能转换（CI 实锤）。
                    val playingMatchNow = playingMatch
                    val tailHeight = if (playingMatchNow != null && viewportHeightPx > 0 &&
                        scrollMode == ScrollMode.FOLLOW_PLAYING
                    ) {
                        val vp = with(LocalDensity.current) { viewportHeightPx.toDp() }
                        // 朗读行之后还有多少列表项（末项本身也要算：末项下面才是空白区）
                        val itemsAfterPlaying = currentGroups.items.size - playingMatchNow.listItem
                        // 平均行高：用朗读行**测得过的**布局 size（不可见时退视口 10% 估算）
                        // ⚠️ 12-12（枚举核对指出，已自验）：这里不能用「当前可见的 size」。
                        // 12-12 晚底栏改固定后，视口不再被底栏改写这条诱因已消失；但朗读行仍会
                        // 因为自身滚出可见窗口而让「实测值」消失 ⇒ size 在「实测值」与
                        // 「兜底估算」之间来回跳 ⇒ 尾白跟着跳 ⇒ 又喂回「尾白变→内容变→
                        // 首项偏移变」那条链（漏一帧就够）。所以记忆化这条**照旧必须保留**。
                        // ⚠️ 已知近似（不是本改动引入，但必须写明误差方向）：拿**朗读行一张**
                        // 的高度去乘它后面所有项。朗读行是请求卡（比裸行高好几倍），后面的
                        // 若多是裸行 ⇒ contentBelow 被**高估** ⇒ gap 变小 ⇒ 尾白偏小 ⇒
                        // 朗读行可能差一点顶不到锚线。要精确得取「它后面各项的实际平均高度」，
                        // 而那些项大多还没布局、拿不到尺寸；宁可偏小（顶不到锚线但绝不虚空），
                        // 也不要偏大（跟随最新/跳底时下方一大片空白，11-17 用户否过）。
                        val avgItemPx = if (playingItemSizePx > 0) playingItemSizePx
                        else (viewportHeightPx * 0.10f).toInt()
                        val avgItemDp = with(LocalDensity.current) { avgItemPx.toDp() }
                        // 剩余内容 ≈ itemsAfterPlaying × 平均行高；打 8 折保守（首末项高矮不一）
                        val contentBelow = avgItemDp * itemsAfterPlaying * 0.8f
                        // 缺口 = 锚线**下方**所需（视口×(1−锚点)，含行自身已计入 contentBelow）
                        //   − 已有内容；≤0 说明后面日志足够多，不用补。
                        // ⚠️ 11-18 定位的历史 bug：旧公式写成 vp×锚点−contentBelow，
                        //   少算 (1−2×锚点) 视口——0.30 锚点时尾白差 40% 视口，朗读行
                        //   物理上滚不到锚线，这就是「42%→30% 两轮都看不出变化」的
                        //   真因（改锚点不添尾白=白改）。公式必须与锚点联动。
                        val gap = vp * (1f - FOLLOW_ANCHOR_RATIO) - contentBelow
                        val capped = gap.coerceIn(0.dp, vp * FOLLOW_TAIL_RATIO)
                        capped + TAIL_BREATH_DP.dp
                    } else TAIL_BREATH_DP.dp
                    // 11-17 用户令「正在朗读加的好丑」：缺口里的「朗读中」波形落款胶囊整撤
                    // （朗读行自身已有波形丸+绿底高亮，落款属重复装饰），空白回归纯空白。
                    // 用户口径：选了「正在播放键」，底部有空白能接受——纯空白即可。
                    Spacer(Modifier.height(tailHeight))
                }
            }

        // 11-22 02:2x 用户令「还是别要这个底部的悬浮窗了」：底部固定缓存提示整撤。
        //
        // 撤除理由：它压在日志正文上，读数又与吸顶进度行（第二行「当前：… ｜ 缓存：…」）
        // 完全重复。用户 00:3x 提它时的动机是「翻到列表末端也能就地确认备货到哪」，
        // 装机实测后认为这块常驻浮层比多滑一下更碍眼。
        // 信息未丢：读数仍在吸顶进度行，`bottomCacheParts` 同步删除。

        // ===== 11-14「正在朗读」吸顶条（用户第二次纠正，最终定稿）=====
        //
        // 用户原话：「图2，这个正在朗读依然无法吸顶，我希望直接能看到正在朗读的日志，
        // 同时能上滑下滑去查看其他部分日志」。
        //
        // 之前两版都没做到真正的吸顶：
        //   第一版=手动复位浮钮（⟲ 滚出视野才出现，点它滚回去）；
        //   第二版=滚动跟随（段切换时 animateScrollToItem 把行拉进视野）。
        // 两者都是"行跟着列表走"，滚开就看不到，且会抢用户滚动。用户要的是
        // **固定钉在顶部不动**，下面的列表照常上下滑。
        //
        // 做法：在 Box 里叠一张内容副本（本组件）。它不参与列表滚动，
        // 永远贴在日志区顶部；列表已通过 contentPadding.top 让出等高空间。
        // 三件视觉与列表里那行保持一致：正在朗读丸 + 时间 + 成功丸 + 段号（N/M），
        // 下方是正文与发音人信息；左缘绿轨 + 淡绿底（与行内三件套同源）。
        // ===== 11-15：「正在朗读」的呈现方式定案 =====
        //
        // 用户要求同时成立四条：①全部日志时间顺序不变 ②朗读那条在顶部看得见
        // ③能往上翻到它真正的前文、往下翻到后文 ④日志只有一个流
        //
        // 试过并否掉的两种：
        //   · 顶部叠内容副本 —— 两套渲染必然漂移（副本缺成功丸/耗时体积、段号靠左），
        //     且它是"另一个东西"，违反④；
        //   · 把该项提到列表第 0 项 —— 被抽走后它原位置空一格，
        //     下面接的是乱序内容，③做不到。
        //
        // 现做法：**滚动定位**。数据顺序一点不动，只在段切换时把视口滚到朗读行。
        // 于是它出现在顶部，上下两侧就是它真正的前文/后文，整个列表仍是唯一一条流。
        // 用户手动滑走就停在原处（不抢视口）——想回去点右下 ⟲ 复位钮。
        // 波形由 Group 分支的 isPlayingHead 插在最左（见 PlayingIndicator 调用）。

        // 侧边浮动键（用户 1002）：右下浮动 ↓=回底部；回顶部走双击标题栏空白区
        // 排版实验 1008（①已拍板）：56dp 标准键 → 40dp 小键，原地缩小少盖正文
        //
        // 11-10 用户实报「点这个向下箭头总是误触日志换发声人弹窗」：
        // 键本体只有 40dp（低于 Material 标准的 48dp 最小可点），又正压在「最新日志」
        // 那一行上——拇指向下戳时稍偏几个像素就落到下面的请求行，而请求行是**整行可点**
        // 弹车声面板的。修法不是缩小它，而是把**可点区域**放大到 56dp（视觉仍是 40dp），
        // 外加一圈同色描边+投影让它从正文里「浮起来」，误触判定立刻分化。
        // 为什么不再改成长按：长按已被本页的「拖选多选」独占（见 dragSelectEnabled
        // 那套 awaitEachGesture），再挂一个长按会和进多选直接打架（用户 11-10 指出）。
        // ===== 底部浮钮（11-17 定稿：右下角单态 ↓）=====
        //
        // 「温和跟随」落地后 ⟲ 复位钮职责被接管（朗读行永远被拉回视野，不需要手动
        // 回去了），双态回归单态。浮钮只剩 ↓「跳到最新」。
        //
        // 位置沿革：11-15 两连令定居中 → 11-16 晚 ⟲ 单独改右下 →
        // **11-17 用户定稿「都放右侧，复位键放箭头键的上方」**：↓ 回右下角、
        // ⟲ 在其正上方（见上方 ⟲ 块）。右下角可达性问题（11-15 实机抱怨）
        // 由用户本人拍板推翻，遮挡问题让位于成列布局。
        // ===== 复位浮钮（12-26 用户定稿：只看朗读行在不在列表顶部固定区域）=====
        // 出现条件不按模式名限定，只看事实：在朗读中 + **朗读行不在列表顶部**
        // （吸顶区正下方的列表视口顶，即跟随朗读时它贴住的位置）。
        // 自然态、跟随最新态、乃至跟随朗读态里朗读行因故偏离顶部，都会出现。
        // 用户原话（12-26）：「复位键只要当前播放日志不在顶部固定区域就要显示」。
        // 点击 = 切回 FOLLOW_PLAYING 并滚回朗读行顶部（见下方 onClick）。
        //
        // 【11-17 用户定稿】两颗都放**右下角**、⟲ 在 ↓ 正上方一格：
        // 「这个位置我决定都放右侧，然后复位键放箭头键的上方」。
        // 纵向一列（间距 = 104-20-72 = 12dp，触摸区不重叠）；
        // 同时出现时（自然态+离底远）上 ⟲ 下 ↓ 各司其职不遮挡。
        // ↓ 点击=跳最底看最新日志（用户 11-17 重申「点击箭头能看到最下方最新日志」，
        // 行为不变，只是换位）；⟲ 点击=切回跟随朗读。
        // 触摸区 72dp 与此前同款（11-15 防误触口径：视觉 56dp + 外层透明 72dp）。
        AnimatedVisibility(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                // 11-17 对齐修正（用户实拍「右边距不一致」）：外层 72dp 触摸 Box 居中套
                // 56dp 可见键，视觉右缘 = padding + (72-56)/2，故 padding 用 8dp 才能与
                // ↓ 键（同为 8dp + 56dp 直出）对齐在 16dp。旧值 16dp 使 ⟲ 视觉右缘 24dp、
                // 比 ↓ 左凸 8dp。底距 104dp 不变（12dp 纵间距：104-20-56-12-8 检算见 ↓）。
                .padding(end = 8.dp, bottom = 104.dp),
            // 12-26 用户定稿：不按滚动模式/拖拽态限定——只要朗读行不在顶部就显示。
            // 匹配非空即代表「在朗读且有可锚的行」，不再另读快照（见参数注释）。
            visible = playingMatch != null && showResetFab,
            enter = fadeIn() + expandIn(expandFrom = Alignment.BottomCenter),
            exit = shrinkOut(shrinkTowards = Alignment.BottomCenter) + fadeOut(),
        ) {
            // 11-16 晚 MD3 收编 + 容器色统一（用户令「圈内填充色跟书籍填充框统一」）：
            // 原生 FloatingActionButton 组件（56dp 默认、按压状态层、可点面积内置）；
            // containerColor = softFillColor()——与章名底色/选中胶囊/密钥组头同一档绿
            //（theme 包全站唯一实现，亮暗主题自动派生），页面色彩语言归一。
            // 图标 = MD3 标准 Refresh（替代 ⟲ 字符：各机型渲染不一）。
            Box(
                modifier = Modifier.size(72.dp),
                contentAlignment = Alignment.Center,
            ) {
                FloatingActionButton(
                    modifier = Modifier.size(56.dp),
                    containerColor = softFillColor(),
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    elevation = FloatingActionButtonDefaults.elevation(defaultElevation = 3.dp),
                    onClick = {
                        // 切回跟随朗读；同时主动滚回朗读行顶部——不能只靠上方跟随 effect：
                        // 已在 FOLLOW_PLAYING 时模式没变 effect 不重跑，多选态下 effect 也会早退。
                        if (scrollMode != ScrollMode.FOLLOW_PLAYING) {
                            onScrollModeChange(ScrollMode.FOLLOW_PLAYING)
                        }
                        playingMatch?.let { m ->
                            scope.launch {
                                runCatching { listState.animateScrollToItem(m.listItem) }
                            }
                        }
                    },
                ) {
                    // 11-17 用户令「复原键中间那个也不是跟箭头一个颜色」：Refresh 图标
                    // tint 跟 ↓ 箭头同为主题绿（primary）——两键同列同职能（都是滚动
                    // 工具键），图标同色才是同一套视觉语言；contentColor 留默认近黑会
                    // 被 读成两代键。
                    Icon(
                        Icons.Default.Refresh,
                        contentDescription = "回朗读",
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }

        AnimatedVisibility(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                // 11-17 对齐修正：↓ 的 padding 也收 8dp——它也套 72dp 触摸 Box（见下），
                // 视觉右缘 = 8 + (72-56)/2 = 16dp，与 ⟲ 一致。旧值 16dp 使视觉右缘 24dp。
                // 11-17 用户定稿：↓ 挪到右下角（BottomEnd，与 ⟲ 纵列对齐）。
                //
                // 11-22 01:0x 用户澄清（「我本来指的是那个向下箭头距离底栏比较低，
                // 这个可以缩字号」）：**浮钮回原位 20dp 不动**——之前我把它上移到 48dp
                // 给底部提示条让位，理解反了。用户的意思是底部那条自己缩字号适应，
                // 别去动浮钮。故此处恢复 20dp；底部提示条改为缩字号 + 让出右侧宽度
                //（见底部提示条注释里的「浮钮共存」段）。
                .padding(end = 8.dp, bottom = 20.dp),
            visible = showArrow,
            enter = fadeIn() + expandIn(expandFrom = Alignment.BottomCenter),
            exit = shrinkOut(shrinkTowards = Alignment.BottomCenter) + fadeOut(),
        ) {
            // 外层承担 72dp 触摸区（透明），内层 56dp 才是可见键——
            // Compose 里触摸区由最外层有尺寸的节点决定，所以不能只给 FAB 加 padding。
            // 11-17 补回：⟲ 一直有这层 72dp Box，↓ 漏了（直出 56dp）——两键触摸区不一
            // 致的暗差随本轮对齐修正一并消除。
            // 11-15 用户令「这个箭头这个键得大一点不然很容易点击到日志，然后点开幻兽
            // （换声）面板」：原 56dp 触摸区/40dp 视觉键低于 Material 48dp 最小可点，
            // 指尖偏 1~2 像素就落到下面的请求行（整行可点弹换声面板）。放大后误触判定分化：
            // 触摸 72dp ≈ 拇指肚面积，视觉 56dp 与标准 FAB 同档不显笨重。
            // 11-17 用户实报「点击箭头都没反应」根因：MD3 收编时把跳底动作留在外层
            // 72dp Box.clickable、FAB onClick 摘空——但 FloatingActionButton 与旧版
            // Surface 不同，它**自己消费点击**：点在 56dp 可见圆内事件被 FAB 吃掉走
            // 空 onClick，只有圆外透明环才落到 Box。「一点就到底」的旧结构=Surface
            // 无 onClick、点击穿透到 Box。修法：动作搬回 FAB.onClick，删外层
            // Box.clickable（防双触发的顾虑随 Box 失去可点击性自动消失）。
            Box(modifier = Modifier.size(72.dp), contentAlignment = Alignment.Center) {
                FloatingActionButton(
                    modifier = Modifier.size(56.dp),
                    containerColor = softFillColor(),
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                elevation = FloatingActionButtonDefaults.elevation(defaultElevation = 3.dp),
                onClick = {
                    scope.launch {
                        kotlin.runCatching {
                            // 唯一动作 = 跳到最新（回朗读位置由温和跟随自动承担）
                            listState.scrollToItem(currentGroups.items.lastIndex)
                        }
                    }
                },
            ) {
                //
                // 11-15 晚三改定稿（用户令：「我还是想要那种透明的，只是它的边缘给改一下，
                // 之前的边缘有问题」）。
                //
                // 沿革与真正的病根：
                //   一版 = secondaryContainer@55% + shadowElevation 1dp → 用户实拍「圆圈边界太丑」。
                //          病根是**阴影不是透明度**：Compose 对带 shape 的 Surface 即使 1dp
                //          也会画 ambient+spot 两层，浅底上呈现 2~6px 灰晕圈，
                //          把 56dp 圆视觉放大一圈、边缘发虚。
                //   二版 = 不透明底 + 零阴影 + 1dp 描边 → 边缘干净了，但丢了用户要的透明感。
                //   本版 = **保留 55% 透明 + 零阴影 + 1dp 描边**：透明感回来，
                //          边界改由描边定死，晕圈不存在。
                // 五版（11-15 晚，用户甩来别的 App 的实拍图：「你看看人家咋处理的」）：
                // 人家 = **白底圆 + 一圈很淡的软投影 + 描边细箭头**，没有描边。
                // 这校正了四版的过度归纳：
                //   · 描边确实不该有（四版判断对）；
                //   · 但「连阴影也不能要」是错的——一版发虚的真因是「半透明底 + 阴影」：
                //     底是透的，阴影又从底下漏出来，边界自然糊。换成不透明底 + 软阴影，
                //     阴影只落在圆外沿，把键从正文里托起一层，正是人家那种「浮而不脏」。
                //   · 箭头也从实心 ArrowDownward 改成**描边箭头**（Canvas 画、2.2dp 圆头）：
                //     实心箭头在 56dp 白圆上是一坨黑，人家是细线。
                //
                // 六版（用户：「我是让你参考，看看他是咋处理的，没有说让你全部照抄」）：
                // 五版把「白底」也一起抄了，那是人家的语境，不是我们的：
                // 人家内容区是浅蓝/带图，纯白圆立得住；我们的页底是 background #FBFDF8、
                // surface #F8FAF5——**两者只差 3 个色阶**，纯白圆全靠那圈投影做边界，
                // 投影一旦被系统压淡，圆就「消失」在正文里（等于回到一版的糊边）。
                // 取的是做法、不是配色：**不透明实心面 + 一层很淡的投影 + 细线图标**，
                // 面的颜色按我们的底子来——浅绿 secondaryContainer，与页底差一档；
                // 投影只负责「浮起」，不兼职当边界。分工清楚了，就不会再糊。
                //
                // 七版（用户：「真的不能做成透明度高一点的吗？不要求全透明」）：
                // **能，而且不用回到「描边」。** 半透明圆的边界 = 圆内色与圆外色的差，
                // alpha 越低这道差越弱、正文线条又会从圆里穿过去，所以前三版一加透明度
                // 就靠描边补边界（然后被读成两个同心圆）。正解是**把 alpha 停在边界还站得住
                // 的位置**：0.88 —— 正文隐约透得过一档（12%），边界仍是清晰的实面色块，
                // 投影只负责托起。再往下（0.75 以下）才需要描边兜底。
                // 九版（11-16 凌晨，用户拿参考图实拍对比「箭头和颜色都不对」后定稿）：
                // **固定灰白底 + 近黑箭头**，不跟主题色走。
                // 为什么浮钮可以用固定中性色（和底栏"必须跟随主题"不矛盾）：
                //   · 底栏/勾选框是**状态**（选中、启用），必须跟主题表达层级；
                //   · 浮钮是**工具浮层**，它不表达任何状态。用主题绿铺底会与页面里
                //     「成功」丸、选中态撞成同一色系，读者会以为它跟朗读状态有关；
                //   · 灰白底压在暖白正文上，与页底 #FBFDF8 差一档、边界由色差+投影
                //     共同定（不再靠描边，也不会像纯白那样"只剩投影一条边界"）。
                // 底色比页底深一档：#F1F3ED → 在正文里能看出"这是个浮起来的圆"。
                // 11-16 晚 MD3 收编：与 ⟲ 复位钮同构（原生组件 + softFillColor 容器）。
                // 九版手工迭代（半透明/描边/投影补丁）全部退役——MD3 组件自带
                // 状态层与可点面积，亮暗主题自动派生，容器色与书籍填充框统一。
                Box(contentAlignment = Alignment.Center) {
                        val cd = stringResource(id = R.string.move_to_bottom)
                        // 八版（11-15 晚）：
                        // ① **箭头放大**：用户「参考图那个箭头比较大、比较明显」——参考图里
                        //    箭头约占圆径 45%，我们原来 22/56 = 39%。改 26dp（46%），
                        //    笔画仍 2.2dp（占圆径 3.9%，与参考图那档细线一致），
                        //    只是长度变长，不靠加粗去「显眼」。
                        // ② **颜色从主题绿换成灰**：用户「内部除了主题色能不能换别的，
                        //    比如灰色，咱们卡片也是灰白色系」——底本来就是浅绿，
                        //    箭头再深绿就整颗全绿、跟日志正文的灰阶脱节；
                        //    改 onSurfaceVariant（#414941，与筛选行/书章同档灰），
                        //    绿只留在底上，键的整体和卡片那种灰白色系对得上。
                        // 箭头 = 近黑（#1B1D1B）：灰白底上要"一眼看清是箭头"，
                        // 灰（onSurfaceVariant）在半透/浅底上偏软，用户上一版就是嫌它不对。
                        // 不跟随主题主色：绿箭头=把工具键染成状态色（理由见 Surface 注释）。
                        // 十一版（11-16 01:57 用户定稿）：
                        // 「箭头用单箭头，竖直向下那个」——回到 11-15 那支 Canvas 描边单箭头
                        //（竖直杆 + 圆头 + 34% 头宽），不用 ⇊ 了。
                        // 尺寸按 56dp 圆配 **20dp**（占圆径 36%，维持原比例；11-16 晚定稿 56dp）。
                        val arrowColor = MaterialTheme.colorScheme.primary
                        Canvas(
                            modifier = Modifier
                                .size(20.dp)
                                .semantics { contentDescription = cd }
                        ) {
                            val w = size.width
                            val cx = w / 2f
                            val stroke = 2.2.dp.toPx()
                            val top = w * 0.10f
                            val bottom = w * 0.90f
                            val head = w * 0.34f
                            drawLine(arrowColor, Offset(cx, top), Offset(cx, bottom), stroke, StrokeCap.Round)
                            drawLine(arrowColor, Offset(cx - head, bottom - head), Offset(cx, bottom), stroke, StrokeCap.Round)
                            drawLine(arrowColor, Offset(cx + head, bottom - head), Offset(cx, bottom), stroke, StrokeCap.Round)
                        }
                    }
                }
                } // FloatingActionButton 内容 lambda
            } // 72dp 触摸 Box（11-17 补回，与 ⟲ 同构）
        }
    }

// 11-19 清理：原 isMatchEntry() 已删除。
//
// 它算出来的命中标志只喂给 LogEntryBody 的 `isMatch` 参数，而那个参数在函数体内
// **从未被读取**——传了 4 处、算了 4 次，一个像素都没影响（死链路）。本文件另有
// 自己的搜索过滤（与 TtsLogScreen 同页切换），两条链路的判据都在
// TtsLogScreen.searchableText / matchesQuery，这里不再重复实现，避免口径漂移。
// 将来真要给日志行加命中底色，统一在 TtsLogScreen 侧做，别在这个文件另起一套。

// 行级药丸推导（10-10 终案「失败链按以前单条处理+丸保留」）：每条日志按自己的
/**
 * 12-21：尾音检测打回相关的 WARN 过程行（同音色重合成 / 用尽仍不合格的兜底选择）。
 *
 * 这些行是**同一笔请求的过程**：尾音被打断后引擎重合成，最终仍可能落到「获取成功」。
 * 所以它们必须挂进本笔的请求卡成员区，绝不能落到 `configId != 0 -> openCard`
 * 单独成卡（那会把原卡留在「请求中」、再凭空多出一张 WARN 卡）。
 *
 * 判据用文案前缀（服务层 NormalEvent.TailRetry / TailGiveUp 的唯一产出）：
 *   · 「尾音被打断（…），重新合成第 N/M 次」
 *   · 「尾音 N 次重合成仍被打断，改用其中尾音最完整的一次（…）」
 *   · 「尾音不合格（…）且未被重合成拦截」（打回链没接上时的兜底，正常不会出现）
 */
private fun isTailCheckProcessRow(message: String): Boolean {
    val t = message.replace(RE_HTML_TAG, "").trim()
    return t.startsWith("尾音被打断（") ||
        (t.startsWith("尾音 ") && t.contains("次重合成仍被打断")) ||
        t.startsWith("尾音不合格（")
}

// 级别/文案出一颗丸——重试 W 主行=重试N、兜底/备用 I 主行=切备用、成功请求行=成功、
// 失败请求行=失败（依据 failedHeads：请求行本身是 INFO，失败标记由归组记入）、
// ERROR 主行（无卡区失败终点）=失败。成员行（源错误等结果子行）已独立裸行=无丸。
// 丸字=汉字「成功/失败」（10-11 用户令：✔/✕ 符号加了不好看，换回文字）
//
// 丸上的「×N」后缀已于 10-12 整体撤除（用户令「我怀疑这个乘几是不是错误的改法，因为它总是
// 显示的有问题，要不干脆去掉吧」）。撤除根因：同一个 ×N 在两类位置上语义不同——
// 插件/规则裸行是「同因折叠了几条」（ViewModel 的 repeatCount），请求组头读起来却是
// 「本组重试了几次」，同页两种读法必然误读。次数对「听书时哪儿断了」也无用。
// 需要次数时看正文里的重试行（「开始第 N 次重试」原文照旧保留）。
private fun pillOf(e: LogEntry, entryIndex: Int, failedHeads: Set<Int> = emptySet()): LogPill? {
    // ===== 12-11（用户令：丸只属于主日志）=====
    // 原话两轮：①「朗读规则日志没有成功失败丸」「不应该标失败」；
    //            ②「插件日志也不能有成功和失败丸。只有主日志合成文本有丸」。
    // 为什么：朗读规则日志 / 插件日志都是**消息行**（脚本侧 console 输出），
    // 不是请求结果——它们既不表示「这一次朗读成没成」，也没有请求卡可归属。
    // 原实现让它们落到函数末尾那条 `level==ERROR && indent==0 → 失败` 分支，
    // 于是一条【串书防护】提示被画成红丸「失败」（12-11 20:20 用户实拍
    // `10:20:45 [失败] [SpeechRule] 【串书防护】拒绝写入角色主表…`）——
    // 读起来像这次朗读失败了，其实只是规则主动跳过落盘。
    // ⇒ 整类直接返回 null：成功/失败/重试/切备用，任何丸都不出。
    // ⚠️ 级别**颜色**不受影响：规则/插件行仍按 level 染黄/红（12-11 用户令
    //    「插件和朗读规则信息行有颜色，比如黄色和红色」）；这里只撤丸。
    // ⚠️ 别扩大：主日志（SystemTtsService 的请求行/重试行/兜底行/失败终点）
    //    照旧出丸，那才是「一次合成」的成没成。
    if (e.isSpeechRuleLog || e.isPluginLog) return null

    val msg = e.message.replace(RE_HTML_TAG, "")
    // 12-20：功能标签兜底失败提示是纯日志说明，不属于任何一次请求的成败，不出丸
    if (msg.trim() == "兜底失败，本段已跳过" || msg.contains("兜底发音人重试失败")) return null
    return when {
        e.configId != 0L -> when {
            // ===== 11-28 定稿（用户「都照你推荐」）：撤除「预合成」丸，只留成功/失败 =====
            //
            // ## 沿革（三笔提交，别再反复改）
            //   11-22 备货卡放回日志页、加「预合成」丸（蓝灰→与成功同色）；
            //   11-28 早先纠偏「预合成失败应黄字不应红字」→ WARN 琥珀黄；
            //   11-28 定稿：让路率实测 **92%**（12 次提交 11 次让路），
            //     若让路也出卡，4.5 分钟 11 张卡全是正确行为 ⇒ 用户以为坏了。
            //
            // ## 定稿口径
            //   · 让路：**不建卡**（SystemTtsService 已撤 logS，只留 logcat 的 Log.d）；
            //   · 预合成成功：并入「成功」（绿）；
            //   · 真失败：并入「失败」（红）——不再有「预合成失败」这个中间态，
            //     因为让路（唯一的高频黄卡来源）已经不出卡了，
            //     剩下的失败都是真影响备货的（网络/插件错）。
            //   · 预合成到底有没有用？看吸顶「缓冲 N 段」是否在涨，不靠日志页区分。
            e.level == LogLevel.ERROR -> LogPill(LogPillKind.FAIL, "失败")
            // 历史前缀兼容：旧包落盘的日志只有前缀、没有 isPreload 字段。
            // 这些行**已经合成成功**（前缀就是「获取成功」），一律算成功。
            msg.contains("获取成功（预热）") || msg.contains("获取成功（预合成）") ||
                msg.contains("获取成功（缓存）") || msg.contains("获取成功（本地缓存）") ||
                msg.contains("获取成功（UTTS缓存）") -> LogPill(LogPillKind.OK, "成功")
            e.level == LogLevel.SUCCESS -> LogPill(LogPillKind.OK, "成功")
            entryIndex in failedHeads -> LogPill(LogPillKind.FAIL, "失败")
            else -> null
        }
        msg.contains("次重试") || msg.contains(" retry", true) ->
            // 重试丸只报「重试过」这一事实，不带次数（10-12 与撤 ×N 同口径）
            LogPill(LogPillKind.RETRY, "重试")
        msg.startsWith("使用备用") || msg.startsWith("使用兜底") ->
            LogPill(LogPillKind.STANDBY, "切备用")
        e.level == LogLevel.ERROR && e.indent == 0 -> LogPill(LogPillKind.FAIL, "失败")
        else -> null
    }
}

/**
 * 行头时间文案（10-11 用户令「首末完整」，10-12 用户令「所有日志时间统一 + 起始→结束」）：
 * 全站只有一种写法：`HH:mm:ss`（单点）或 `HH:mm:ss→HH:mm:ss`（区间，一律箭头）。
 * 历史遗留的 en dash（合并失败曾用 `–`）已撤——同一页不该出现两种连接符。
 * 时间源格式 `yyyy-MM-dd HH:mm:ss.SSS`，去日期去毫秒后长度恰为 8。
 */
private fun headTimeText(e: LogEntry): String {
    val start = e.time.drop(11).dropLast(4)
    val end = e.endTime.takeIf { it.length >= 19 }?.drop(11)?.dropLast(4)
    return if (e.repeatCount > 1 && !end.isNullOrBlank() && end != start) "$start→$end" else start
}

/**
 * 成对行的时间区间（11-14 改口）：成功组只显开始时刻（耗时尾串已表达时长，
 * 结束时刻冗余——省出的宽度给「正在朗读」丸与段号丸，见 groupHeadTime 调用处注释）；
 * 失败/合并组保留 起始→结束（失败链拖了多久本身是排障信息）。
 * 起点恒=请求行时间；keepRange=false 时只返回 start。
 */
private fun groupTimeText(startEntry: LogEntry, endEntry: LogEntry?, keepRange: Boolean): String {
    val start = startEntry.time.drop(11).dropLast(4)
    if (start.length != 8) return headTimeText(startEntry)
    if (!keepRange) return start
    val endRaw = endEntry?.let { e ->
        e.endTime.takeIf { it.length >= 19 } ?: e.time.takeIf { it.length >= 19 }
    } ?: return start
    val end = endRaw.drop(11).dropLast(4)
    return if (end != start) "$start→$end" else start
}

/** 请求行正文（去掉「请求音频：」前缀与 HTML 标签）：判「同文重复卡」用 */
private fun requestTextOf(e: LogEntry): String =
    e.message.replace(RE_HTML_TAG, "")
        .substringAfter("请求音频：", "").trim()

/**
 * 11-13 深夜：只取请求行里**被朗读的那段正文**（`<b>…</b>` 内的部分）。
 *
 * 服务端请求行格式固定为：
 *   请求音频：<b>正文</b><br><font …>发音人信息</font>…
 * 正文在第一个 `<b>` 与 `</b>` 之间。判「这行是不是章节名日志」必须用它，
 * 不能用 requestTextOf——那个把发音人信息也带进来了，永远不可能等于章名。
 *
 * 找不到 `<b>`（老格式/无正文行）时返回空串，调用方据此不加底色。
 */
/**
 * 11-21：段号文案 **N/M**（老日志只有段号时退化为 N，无段号为空串）。
 * 渲染与「段号固定槽」的槽宽实测共用这一份口径，别再各写一套。
 */
internal fun segLabelOf(e: LogEntry): String {
    if (e.paraIndex < 0) return ""
    // 12-10（用户令「一段被切成三笔，段号都是 47/100 不合适，47 后要加序号」，并选定括号形）：
    // 本段有多笔时标成「47（1）/100」。用全角括号是因为中文里「补充序号」就是这个形状
    //（条款 47（1）、法规 12（3）），一眼读成「第 47 段的第 1 笔」，也不会像小数点那样
    // 被读成「47.1」这个小数。
    // ⚠️ 字体事实（12-10 复核 + 本地核 cmap 实测）：段号用的 `res/font/ibm_plex_mono_medium.ttf`
    // 是**子集字体，cmap 只有 U+002F('/') 与 U+0030..0039(0-9) 共 11 个码位**。
    // 所以无论用 `（）`、`-` 还是 `#`，标记符都必然回落到系统字体——「换 ASCII 保持等宽」
    // 这条理由不成立，选型只需看可读性，故取用户 12-10 选定的全角括号形。
    // ⚠️ 卡头宽度：段号是 Row 最右兄弟、按内容宽度排版（无固定槽、无 widthIn），
    // 不会截断；代价只是左链（weight(1f) 的 FlowRow）让出约 2 汉字宽，极长段号时可能多折一行。
    // 单笔段 / 旧日志（paraSeq=0）仍标「47/100」，与改前逐字一致。
    val head = if (e.paraSeq > 0) "${e.paraIndex + 1}（${e.paraSeq}）" else "${e.paraIndex + 1}"
    return if (e.paraTotal > 0) "$head/${e.paraTotal}" else head
}

/** 失败条只留「错误提示」那一段：服务端原文形如「错误串<br><b>正文</b><br>发音人」，
 *  正文与发音人现由卡头按普通卡样式显示（12-09 用户令），错误行里再画一遍就是重复。 */
private fun failReasonOnly(message: String): String =
    message.substringBefore("<br>", message).trim()

internal fun boldBodyOf(e: LogEntry): String {
    val m = RE_BOLD.find(e.message) ?: return ""
    return m.groupValues[1].replace(RE_HTML_TAG, "").trim()
}

/**
 * 11-20「日志栏喇叭」：本卡能不能做「重新合成 / 从这段开始读」。
 *
 * 三个条件缺一不可，任一缺失就不画喇叭（点了也没法定位，宁缺勿错）：
 *  1. `bookName`：U阅 侧要按书名校验「用户还在读这本书吗」，空串无法校验；
 *  2. `chapterTitle`：日志行不带章序，章标题是唯一能反查章序的键；
 *  3. `paraIndex >= 0`：段号是段落定位的唯一依据（0-based，与 readProgress.json
 *     的 segIndex 同口径）。旧日志/第三方调用没带 → -1，不画。
 *
 * ⚠️ 不要求 `paraTotal > 0`：老版 U阅 可能只带段号不带总数，段号本身已足够定位。
 */
internal fun isSpeakerEligible(e: LogEntry): Boolean =
    e.bookName.isNotBlank() && e.chapterTitle.isNotBlank() && e.paraIndex >= 0

/** 朗读行跟随锚点：行顶落在视口高度的 0% 处＝**贴视口顶边**（11-19 用户令「还差一点，
 *  留了个空隙」——0.05 锚点自带一条 ≈5% 视口的缝，装机截图实锤；归零即真贴顶，
 *  行顶紧贴固定头正下方）。
 *  历史教训：这个比例是**日志视口**口径，视口上还压着顶栏/筛选/书章/进度固定头
 *  （约占整屏 1/4），所以 0.42 实测整屏 49%、0.30 实测整屏 43%，用户两次看着都
 *  还是「中下部」。0.30→0.05 那轮已贴到「固定头下方一条缝」，本轮归零封顶。 */
private const val FOLLOW_ANCHOR_RATIO = 0f

// ===== 11-16 晚：滚动三态（用户定稿状态机，详见 LogScreen 参数 scrollMode 注释）=====
enum class ScrollMode { FOLLOW_PLAYING, NATURAL, FOLLOW_LATEST }

// ⚠️ 舒适带已整体撤除（11-16 用户终令「正在朗读的那块日志就按你方案做」＝**无带固定 42%**）：
//   带的本意是「位置没变多少就不滚、省得打扰」；但相邻请求卡高 ≈20% 视口，比任何
//   合理带宽都宽，段段必出带——「省滚动」收益恒为零，只剩「带缘卡住」这类边界 bug
//   的土壤（实测：行停视口 63%，图2；先收紧到 [34,50] 也没解决「每段其实都滚」）。
//   无带后每段切换都精确滚到锚线：行为完全可预期，红字永远在屏幕同一高度。
//   若日后想要「位置没动就不滚」，判据应是 delta==0 短路（本来 animateScrollBy(0)
//   就是无感空滚），而不是位置区间。

/**
 * 朗读中列表尾部的**最大**留白比例（× 视口高度）——11-17 改「缺口式」后的上限。
 *
 * 没有尾白，「把朗读行顶到锚线」根本做不到——它贴着列表末端，下方无内容可滚。
 * 但**常驻大尾白有代价**：跟随最新/跳底会把末项顶贴到视口顶，下方全是空白
 * （用户 11-17 实报「点击最新，下方就变成空白了…看着也不好看」）。
 *
 * 缺口式两原则：
 *   ① 只在**跟随朗读态**生效——跟随最新/自然态尾白回落 TAIL_BREATH_DP（现 0dp，贴底无空白）；
 *   ② 即使跟随朗读，也只补**锚线减去朗读行下方实际内容**的缺口，上限 FOLLOW_TAIL_RATIO。
 *      朗读行后面还有日志时（预合成在刷，常态），缺口≈0，尾白=TAIL_BREATH_DP（现 0dp），无空白；
 *      只有朗读行就是列表末条（刚开播第一条）时才补出真实需要的空白。
 * 跟随朗读态的锚线滚动对齐的是**组合结果**（内容+缺口尾白），视觉不变。
 *
 * 11-18：上限必须 ≥ 1−FOLLOW_ANCHOR_RATIO（锚线下方整段都要能填出来）。
 * （历史：锚点 0.30→0.05 那轮把这里 0.65→0.95 同步放行；现锚点已归零，0.95 仍覆盖整段。）
 */
private const val FOLLOW_TAIL_RATIO = 0.95f

/**
 * 非跟随朗读态（自然/跟随最新）与缺口≈0 时的兜底尾白。
 * 11-20 用户令 8→0：行内边距已统一 6dp（裸行/组头同档），末条文字到底栏线=6dp，
 * 与中间条「文字→分隔线=6dp」完全同拍（贴边派：容器线本身就是边界）。
 * 缺口式尾白的最小值仍用它（capped + TAIL_BREATH_DP），0 即「缺口外不再加呼吸」。
 */
private const val TAIL_BREATH_DP = 0

/**
 * 某条日志是不是「成功的获取结果子行」。
 * 取消子行也是 SUCCESS 级别（logS 唯一出口），必须按前缀排除，
 * 否则一张「已取消」的卡会被当成成功卡，孤儿判据全失效。
 */
private fun groupHasSuccessSub(e: LogEntry): Boolean =
    e.indent > 0 &&
        e.level == LogLevel.SUCCESS &&
        !e.message.replace(RE_HTML_TAG, "").startsWith(CANCEL_MARKER)

/**
 * 12-15（用户实报「正在朗读标记仍会突然消失」）：章名归一化兜底比较。
 *
 * U阅 上报的章名是「显示章名」（替换规则/引号修复后），日志行那一侧是朗读规则
 * 透传的章名；两者理论上同源，但规则版本、全/半角空格、首尾空白都可能让字符串
 * 差一两个字符。旧判据是逐字 `==`，差一个空格就整段匹配不上
 * ⇒「正在朗读」高亮/跟随/复位键一起消失，且只在特定书上复现。
 * 这里只做**保守归一**（去所有空白），不改变「必须同章」的语义；精确相等仍走快路。
 */
private fun sameChapterTitle(a: String, b: String): Boolean {
    if (a == b) return true
    if (a.isEmpty() || b.isEmpty()) return false
    // ⚠️ 不能用 Regex("\\s+")：JVM 默认只认 ASCII 空白，不匹配全角空格 U+3000/NBSP，
    // 而章名差异最常见的就是全角空格。用 Kotlin 的 isWhitespace（认 U+3000）。
    return a.filterNot { it.isWhitespace() } == b.filterNot { it.isWhitespace() }
}

/** 两个日志时间是否相隔不超过 seconds 秒（格式 yyyy-MM-dd HH:mm:ss.SSS） */
private fun withinSeconds(a: String, b: String, seconds: Int): Boolean {
    val ta = parseLogTimeMs(a)
    val tb = parseLogTimeMs(b)
    if (ta == Long.MIN_VALUE || tb == Long.MIN_VALUE) return false
    return kotlin.math.abs(tb - ta) <= seconds * 1000L
}

// 行级丸后灰字：只服务成功行=「耗时，大小」（10-12 用户令「1.2s，103KB 后两项交换下位置，
// 并用逗号隔开，其他不变」——原为「103.0 KB · 1.2s」：①两项交换，耗时在前；②「·」改中文逗号）。
// 失败丸后不跟 IOException 文案、失败丸单独一行——失败行的异常细节走成员区完整源错误行。
// 截短 40 全角字逻辑保留（成功行数字不长，此处主要防御）。
private fun tailTextOfRow(e: LogEntry): String? {
    // 11-15 晚：缓存命中行前缀是「获取成功（缓存）：」，先归一化再取尾段，
    // 否则首行的「耗时，大小」会丢。
    val msg = e.message.replace(RE_HTML_TAG, "")
        .replace("获取成功（预热）：", "获取成功：")
        .replace("获取成功（预合成）：", "获取成功：")
        .replace("获取成功（UTTS缓存）：", "获取成功：")
        .replace("获取成功（本地缓存）：", "获取成功：").replace("获取成功（缓存）：", "获取成功：")
    val t = when {
        e.level == LogLevel.SUCCESS ->
            msg.substringAfter("获取成功：", "").trim().ifEmpty { null }
        else -> null // 失败行不放原因（用户令）
    } ?: return null
    // 服务端原文形如「103.0 KB · 1.2s」：按用户给的示例「1.2s，103KB」重排 ——
    // **耗时在前、大小在后**，中间用中文逗号（＝把后两项交换位置）。
    // 拆不开（格式变了）就原样返回，不让排序逻辑吃掉内容。
    //
    // ⚠️ 11-28 十改：服务端**已恢复写大小**（用户「现在怎么全是 pcm，都没有 KB 大小？
    // 有时候想看看是否耗流量」）。九改曾把它撤掉，理由是「e.size 是解码后 PCM」——
    // 该结论已证伪：`e.size` 采集在 `decode()` **之前**，是插件交回来的原始网络流字节，
    // 正是流量口径。证据＝按正文长度估音频时长再比「PCM 应有大小」，比值稳定在 3%~7%
    //（压缩流 vs PCM 典型压缩比 ≈15:1）；若真是 PCM，比值应接近 1。
    // ⚠️ 别再用「大小÷耗时」的 KB/s 分布当证据——耗时是网络请求时间不是音频时长，
    // 比值本就分散，那个论证不成立（本人 11-28 一度误用，已自行撤回）。
    // 所以现在的行又是两段，下面 `parts.size == 2` 这条交换逻辑**重新生效**，不是死代码。
    // 预合成命中行仍无大小无耗时（没走网络），只有 1 段 ⇒ 走 else 原样返回。
    val parts = t.split("·").map { it.trim() }.filter { it.isNotEmpty() }
    val reordered = if (parts.size == 2) "${parts[1]}，${parts[0]}" else t
    var w = 0f
    val out = StringBuilder()
    var clipped = false
    for (ch in reordered) {
        val cw = if (ch.code < 0x2E80) 0.55f else 1.0f
        if (w + cw > 40f) { clipped = true; break }
        w += cw
        out.append(ch)
    }
    return if (clipped) out.toString().trimEnd() + "…" else reordered
}

/**
 * 「预合成」成功行判据（缓存命中类的四种前缀）。
 *
 * ===== 11-28：**本函数已无调用点，保留仅作历史前缀的语义说明** =====
 * 定稿撤除「预合成」丸后，卡上丸与复制文本都只剩「成功/失败」两态，
 * 不再需要判「这行是不是预合成」（详见组头丸处的大段沿革注释）。
 * 之所以不直接删：旧包落盘的日志里仍有「获取成功（预合成）」这类前缀，
 * 将来若要按历史日志做统计会用到这套判据；但**当前没有任何代码路径调用它**，
 * 硬编码注释说「共用这一份」已成假信息，故如实改成现状。
 *
 * ⚠️ 谁要重新启用，请连带把 LogScreen 的三处口径（组头丸/pillOf/复制文本）一起改，
 * 否则又会回到「卡上写成功、复制出去写预合成」的分叉。
 */
internal fun isPreloadMessage(message: String): Boolean {
    val msg = message.replace(RE_HTML_TAG, "")
    return msg.contains("获取成功（预热）") || msg.contains("获取成功（预合成）") ||
        msg.contains("获取成功（UTTS缓存）") ||
        msg.contains("获取成功（本地缓存）") ||
        msg.contains("获取成功（缓存）")
}

/**
 * 11-20 七改（用户实报「成功卡只复制前半段，成功的结果、耗时大小也不体现了」）：
 * 复制一张卡要像卡上第一行那样把**状态与耗时大小**带上，再跟卡片主体正文。
 * 输出结构与裸行同一套「时间 | 元信息 | 正文」（正文自身的换行保留）：
 *
 *   18:46:11 | 成功 3.0s，62.2 KB | 请求音频：正文
 *   旁白，夏舒，语速1.21，音量0.88（本悦读）
 *
 * 元信息口径（与卡上的丸/尾串同源，不另立一套）：
 *   · 成功卡＝「成功」或「预合成」＋耗时大小（tailTextOfRow：耗时在前、大小在后）；
 *   · 失败卡＝「失败」，正文换成被吸收的源错误全文（真因+正文一条说完；
 *     10-12 用户实报「有些信息无法复制了」就是这条）——失败丸后本来就不放数字；
 *   · 无结局卡＝「请求中」；本组重试过再缀「重试」；
 *   · 全都没有（理论上不会出现）→ 退回级别字，与裸行同档。
 */
internal fun cardCopyText(g: LogGroups, item: LogGroups.Item.Group): String {
    val head = g.entries.getOrNull(item.head) ?: return ""
    val members = item.members.mapNotNull { g.entries.getOrNull(it) }
    val success = members.firstOrNull {
        it.level == LogLevel.SUCCESS &&
            !it.message.replace(RE_HTML_TAG, "").startsWith(CANCEL_MARKER)
    }
    val absorbed = g.entries.getOrNull(item.absorbError)
    // ===== 11-28 定稿：复制文本与卡上丸同口径，撤销「预合成」三态 =====
    // 三处（组头丸 / 裸行丸 / 复制文本）必须同源，否则会出现
    // 「卡上写成功、复制出去写预合成」的口径分叉（铁律见 isPreloadMessage KDoc）。
    // 现在只有 成功 / 失败 / 请求中 三态：预合成不再是独立的可见状态
    //（让路已不建卡，见 SystemTtsService 让路分支；预合成效果看吸顶缓冲段数）。
    val status = when {
        success != null -> "成功"
        absorbed != null || item.head in g.failedHeads -> "失败"
        item.pending -> "请求中"
        else -> ""
    }
    // 成功系列才带「耗时，大小」；失败卡/吸收条不放数字（10-12 用户令）
    // 12-09：与卡头同源——有成功结局就给耗时/大小（合并卡也算），纯失败才不给
    val tail = if (success != null) tailTextOfRow(success)
    else if (absorbed == null) tailTextOfRow(head) else null
    // 12-09 复核修：卡上已改成「只留请求音频起始时间」，复制这里忘了跟——
    // 同一张卡出现「卡上单点、复制出去是区间」两种口径。统一为单点。
    val timeText = groupTimeText(head, null, keepRange = false)
    // 失败清单：absorbError + 成员区 ERROR，按条目下标（=日志先后）排序
    val failIdxList = buildList {
        if (item.absorbError >= 0) add(item.absorbError)
        item.members.forEach { if (g.entries.getOrNull(it)?.level == LogLevel.ERROR) add(it) }
    }.distinct().sorted()
    val meta = buildList {
        // ===== 12-09（三处同源铁律）：复制文本与卡头丸同口径 =====
        // 卡头现在是「兜底（常驻）+ 失败×N（一枚带次数）+ 成功/在途」，
        // 这里若仍按旧写法加「失败」和「重试」两项，就会复现
        // 「卡上写失败 ×2、复制出去写失败 重试」的分叉（历史已犯过一次）。
        //
        // 顺序与卡头一致：兜底 → 失败×N → 成功 → 在途（请求中/重试）。
        // 失败次数口径同卡头：重试行数 + (以失败定格 ? 1 : 0)。
        if (item.standby) add("兜底")
        val endedFail = success == null &&
            (absorbed != null || item.head in g.failedHeads)
        // 12-09 复核修：与卡头同一条源——优先用卡内失败清单的长度，
        // 清单空才退回计数公式（卡头那边同一个回退口径）。
        val failCount = if (failIdxList.isNotEmpty()) failIdxList.size
        else item.retryCount + if (endedFail) 1 else 0
        if (failCount >= 1) add(if (failCount >= 2) "失败 ×$failCount" else "失败")
        // 结果丸：成功才写（失败已由上面那枚承担，不再重复）
        if (success != null && status.isNotBlank()) add(status)
        if (!tail.isNullOrBlank()) add(tail)
        // 在途过程丸：请求中 / 重试，与卡头互斥规则相同
        if (item.pending) add(if (item.retryCount > 0) "重试" else "请求中")
        // 段号（卡面右侧「N/M」小字）：卡片每张都标，复制以前漏了（12-10 用户令「卡上什么样、复制就什么样」）
        segLabelOf(head).takeIf { it.isNotBlank() }?.let { add(it) }
    }.joinToString(" ").ifBlank { head.getLevelChar() }
    // ===== 12-09 晚修（用户实报「以前的卡片能复制全部信息，现在只显示一点」）=====
    // 症状实拍：一张成功卡复制出去只剩
    //   16:40:45 | 成功 1.0s，119.6 KB |
    // 末尾一个孤零零的「|」——即**正文段整个是空的**。
    //
    // 根因：12-09 那轮为「多次失败要逐条列」把正文改成了只拼 `failIdxList`，
    // 但成功卡的 failIdxList **恒为空**（它只收 absorbError + 成员区 ERROR），
    // 于是成功卡 body="" ⇒ 正文与发音人行一起消失。失败卡因为清单非空才碰巧正常。
    //
    // ===== 12-10（用户令「卡片上看什么样子，复制出来什么样子就行」）=====
    // 复制正文改为**完全复用卡面同一套数据**，不再各写一份：
    //   ① 失败原因行：与卡面同源——只留原因（failReasonOnly，剥掉服务端塞在后面的
    //      正文/发音人），按失败清单下标编号（== 卡面 failNoOf），卡上几条复制就几条；
    //      **不再 filter 掉 head**：卡头若本身是失败行（超时当卡头），卡上会把它
    //      当一条「第 N 次」红行画出来，复制也必须带上，否则就是「复制少一条」。
    //   ② 卡头正文：= 卡上那条「请求音频：…⏎发音人…」。
    //   ③ 其它过程成员（非 成功/ERROR，卡上会画）：照抄。
    // 顺序与卡面一致：错误在上、正文在下（12-09 曾为「好读」把正文提前，现按用户令改回）。
    val body = buildString {
        val numbered = failIdxList.size >= 2
        // ① 失败原因逐条（0 条⇒不追加；1 条不编号；2 条起「第 N 次」）
        failIdxList.forEachIndexed { k, fIdx ->
            val fe = g.entries.getOrNull(fIdx) ?: return@forEachIndexed
            append("\n")
            if (numbered) append("第 ${k + 1} 次 ")
            append(failReasonOnly(fe.message).toPlainText())
        }
        // ② 卡头正文（成功卡只有这一条，就是用户说的"全部信息"）
        append("\n")
        append(head.message.toPlainText())
        // ③ 其它过程成员（非 成功/ERROR；卡面同样会画）
        item.members.forEach { mIdx ->
            val m = g.entries.getOrNull(mIdx) ?: return@forEach
            if (m.level == LogLevel.SUCCESS || m.level == LogLevel.ERROR) return@forEach
            append("\n")
            append(m.message.toPlainText())
        }
    }.trimStart('\n')
    return "$timeText | $meta | $body"
}

// 11-13：CANCELED 暂不产出——用户选定「不显示」档，取消请求整组丢弃。
// 枚举与配色保留（when 需穷尽），将来若要改回灰丸档可直接启用。
//
// 11-15 新增 PENDING（「请求中」）：用户令「不想要被误标，你可以显示请求中，
// 然后他的结果是取消或者是成功，或者是怎么样？」——即卡片**没有结果行**时
// 就如实报「请求中」，绝不去猜它是不是被掐掉的；等成功/失败行到达自然换丸。
internal enum class LogPillKind { OK, FAIL, RETRY, STANDBY, CANCELED, PENDING, PLAYING, CACHE, WARN }
internal data class LogPill(val kind: LogPillKind, val text: String)

/**
 * 「正在朗读」匹配结果（11-14 一键复位配套）：
 * entryIndex = 该段「请求音频」主行在（重排后）日志条目列表里的下标；
 * listItem   = 换算后的列表项下标（滚动定位用）。
 * null = 没找到（未开播/卡被筛掉/正文对不上），复位浮钮与描边全部隐藏。
 *
 * [entryIndexes]（11-16 整段高亮）：**同一段被拆成多笔时的全部主行下标**。
 * 一段「1 旁白 + 2 对话」会被拆成 3 笔、3 张卡，它们同属正文里那一个段落，
 * 都在念，所以整组一起标「正在朗读」——只标第一笔会让用户以为
 * 「旁白念完就跳段了」（11-16 用户实报）。[entryIndex] 仍保留为该组第一笔，
 * 滚动跟随与复位锚点用它，行为与改前逐字节一致。
 */

/**
 * 12-26：从组合期抽出来的「正在朗读」匹配（纯函数，可在任意线程跑）。
 *
 * 返回 null = 本段没有可锚的行（未开播/卡被筛掉/正文改写），相关 UI 全隐藏。
 */
private fun computePlayingMatch(
    snap: com.github.jing332.tts_server_android.service.systts.help.ReadProgressReader.Snapshot,
    builtGroups: LogGroups,
    renderList: List<LogEntry>,
    playingDiagLastSeg: IntArray,
): BuiltPlayingMatch? {
    val segKey = snap.segText.trim().take(12)
    // ===== 12-16：只认**真正上屏**的行当候选 =====
    //
    // 现场（可作废的旧日志里核到）：124 章 53、56、57（卡面显示号）对应
    // paraIndex 52、55、56，都是「一笔被取消 + 随后重合成成功」：
    //   05:58:36.312 INFO（取消）→ 05:58:39.763 SUCCESS 〖已取消〗
    //   05:58:41.171 INFO（重发）→ 05:58:47.605 SUCCESS 获取成功
    // 取消卡被 LogGroups 按「取消不显示」整组丢弃，但 renderList（entries）
    // 里仍留着它的请求行；entryToList 对它是 -1（不上屏）。
    // 旧匹配扫描不看这个映射，把取消行也算进候选 ⇒ 候选列表里混进
    // 用户看不到的卡，锚点（含吸顶「正在朗读」与行内标记）会落到那张隐藏行，
    // 于是整段都不亮。这里先过滤掉不上屏的行；笔级选择见下方 paraSeq 匹配。
    fun isDroppedRow(i: Int): Boolean =
        builtGroups.entries.isNotEmpty() &&
            i in builtGroups.entryToList.indices &&
            builtGroups.entryToList[i] < 0
    fun matchesSeg(i: Int): Boolean {
        if (isDroppedRow(i)) return false
        val e = renderList[i]
        // ===== 23:4x（用户令「预合成卡又回来了，你可以改了」）：允许同章预加载卡当锚 =====
        //
        // ## 为什么现在能放开（11-21 那条 `!e.isPreload` 排除已过时）
        // 当初排除预加载卡的理由是「跨章备货卡同段号/同章名会在备货时提前点亮、
        // 抢滚动锚点」。
        // 11-30 03:0x 复核订正：dispatch 自 11-23 19:5x 起已**不再整卡丢弃跨章卡**
        //（见 SystemTtsService 的 preloadFilterDisabled 分支：只算 crossChapter，
        // 不 return），所以「日志里剩下的 isPreload 全是同章货」这个前提**不再成立**。
        // 放开的安全性改由**判据本身**保证：下面 matchesSeg 除 paraIndex 相等外还要求
        // `chapterTitle == snap.chapterTitle`，跨章备货卡的章名不同 ⇒ 不会被当成锚。
        //
        // ## 为什么必须放开：命中缓存时压根没有播放卡
        // 18:5x 定案「命中缓存不出卡」+ 22:5x 起同章货卡保留，于是：
        //   · 播放笔现场合成 → 有播放卡 → 锚它；
        //   · 播放笔命中缓存（很常见）→ **没有播放卡**，只有备货时那张同段卡
        //     ⇒ 旧判据把唯一可锚的卡也排除掉，「正在朗读」高亮/跟随/复位键全部消失
        //     （用户实报「日志栏有时候不显示，复位键也不出现」）。
        // 放开后：命中缓存时锚到「备的就是这一段」的那张卡——段号、章名都精确相同，
        // 不是猜的。
        //
        // ## 安全性（为什么不会点错）
        // · 段号必须**相等**（不是范围）：预加载备的是后面的段，段号不等 ⇒ 不会提前点亮；
        // · 章名必须相等 ⇒ 跨章卡（已不落页，这里再兜一层）也不可能命中；
        // · 下面 ① 的「只认本轮」判据（遇到 paraIndex > segIndex 就停）继续生效，
        //   重听同一章时不会同时点亮两轮。
        return e.paraIndex == snap.segIndex &&
            // 12-15：章名归一化兜底（空白差异，见 sameChapterTitle 注释）
            sameChapterTitle(e.chapterTitle, snap.chapterTitle) &&
            boldBodyOf(e).isNotEmpty()
    }
    val entryIdxList = if (snap.segIndex >= 0) {
        // ① 主判据：段号 + 章名（章名兜住「同一本书重听/跨章同号」的串位）。
        //
        // ⚠️ 只认**本轮**出现的那些笔：同一章重听一次，同一 paraIndex 就会在
        // 日志里出现两轮（旧轮在前）。若把所有命中都标上，正在朗读会同时点亮
        // 两处、还跟错滚动锚点。
        //
        // 判据＝从最后一个命中行往前扫，遇到 `paraIndex > segIndex` 就停：
        // 同轮内已读到第 N 段时，它前面不可能有比 N 更大的段号，
        // 一旦出现就是跨回了上一轮（上一轮当时读得更远）。
        //
        // 为什么不用「末位向前连续」：同段两笔之间**夹着「获取成功」子行**
        //（paraIndex 为空 ⇒ -1），连续判据会在第一笔处断掉，正是要修的 bug。
        // 中间那些 -1 的行（成功子行/规则裸行）不算边界，照常穿过去。
        val last = (renderList.lastIndex downTo 0).firstOrNull { matchesSeg(it) }
        if (last == null) emptyList()
        else {
            val collected = ArrayList<Int>(4)
            var i = last
            while (i >= 0) {
                if (matchesSeg(i)) collected.add(i)
                else if (renderList[i].paraIndex > snap.segIndex) break
                i--
            }
            collected.asReversed() // 回到日志的先后顺序
        }
    } else emptyList()
    // ② 兜底：段号对不上时退回正文前缀（旧日志行无段号）。行为与改前一致：
    // 只取最后一条命中的主行，单笔高亮。
    val entryIdxList2 = entryIdxList.ifEmpty {
        if (segKey.isBlank()) emptyList()
        else {
            val last = (renderList.lastIndex downTo 0).firstOrNull { i ->
                if (isDroppedRow(i)) return@firstOrNull false
                val e = renderList[i]
                // 23:4x：兜底路径同样放开 isPreload（理由见主判据处注释）——
                // 跨章货卡已不落页，留下的同章卡章名与播放章相同，不会串位。
                sameChapterTitle(e.chapterTitle, snap.chapterTitle) &&
                    boldBodyOf(e).startsWith(segKey)
            }
            if (last == null) emptyList() else listOf(last)
        }
    }
    // ===== 12-09（点卡起读）：笔级点亮 =====
    // U阅 在 readProgress.json 里随段号写了 subIndex（段内第几笔，0-based）。
    // -1 = 文件里没有该字段（旧版 U阅）→ 保留整段点亮的老口径；
    // 单笔段 / 无笔序 → 同样退回整段（等价于单卡，不比改前差）。
    // 12-09 起按下标取 subIndex 那张卡；12-16 改为按日志行自带笔序 paraSeq 精确
    // 匹配（原因见下）。同段多轮卡时取最新一轮（列表里最后出现的那张）。
    // ===== 12-16（修「同段多笔亮点偏到第一笔 / 定位不准」）=====
    // 旧做法是 `takeLast(penCount)[subIndex]` 按下标从候选里取卡。两处会偏：
    //  ① 重读同一段时同段有两轮卡（旧轮 + 新轮），排序键是 遍→书→章→段→笔序→时间，
    //     两轮会按笔交错成 p1旧,p1新,p2旧,p2新…，`takeLast(penCount)` 取到的
    //     根本不是一轮的卡，subIndex=0 就落到别的笔上（表现＝亮在第一笔/邻笔）；
    //  ② penCount 缺失（旧缓存无旁挂表）时 subIndex 默认 0，只按它点亮第一张。
    // 现在直接认**日志行自己带的笔序** paraSeq（TextProcessor 分句时打的 n1/n2/…，
    // 与 U阅 subIndex 同一支笔的编号，0-based subIndex +1 = paraSeq）。同一笔若
    // 有多轮卡，取列表里最后出现的那张（最新一轮）点亮；没有 paraSeq（单笔段/旧日志）
    // 就整段点亮。不再依赖下标与 penCount 的算术关系。
    val litIdxList = run {
        if (snap.subIndex < 0) return@run entryIdxList2
        val targetPen = snap.subIndex + 1
        val hasPenSeq = entryIdxList2.any { renderList[it].paraSeq > 0 }
        if (!hasPenSeq) return@run entryIdxList2
        val pick = entryIdxList2.lastOrNull { renderList[it].paraSeq == targetPen }
        if (pick != null) listOf(pick) else entryIdxList2
    }
    // 跟随/定位锚点取点亮集合第一张，滚动行为与改前一致
    val anchorIdx = litIdxList.firstOrNull()
    // ===== 12-16 诊断（用户第三次报障的取证件，定位后整段删）=====
    // **命中与否都记一条**，同段只打一次。
    // ⚠️ 必须走 slf4j→logback（落 debug.log）。12-15 那版用的 android.util.Log.w
    // 只进 logcat、不进五件日志文件，用户在日志里永远看不到，白等一轮。
    if (playingDiagLastSeg[0] != snap.segIndex) {
        playingDiagLastSeg[0] = snap.segIndex
        runCatching {
            val anchorPara = anchorIdx?.let { renderList.getOrNull(it)?.paraIndex }
            org.slf4j.LoggerFactory.getLogger("PlayingMatch").warn(
                "seg={} ch='{}' hit={} anchorPara={} lit={} cand={} pen={} sub={} list={}",
                snap.segIndex, snap.chapterTitle.take(12), anchorIdx != null, anchorPara,
                litIdxList.size, entryIdxList2.size, snap.penCount, snap.subIndex,
                renderList.size,
            )
        }
    }
    return if (anchorIdx != null) {
        BuiltPlayingMatch(
            entryIndex = anchorIdx,
            listItem = builtGroups.listItemFor(anchorIdx),
            entryIndexes = litIdxList.toSet(),
        )
    } else null
}

internal data class BuiltPlayingMatch(
    val entryIndex: Int,
    val listItem: Int,
    val entryIndexes: Set<Int> = setOf(entryIndex),
) {
    /** 本行是否属于正在朗读的那一段（整段高亮判据）。 */
    fun contains(head: Int): Boolean = head in entryIndexes
}

/**
 * 「正在播放」图标（11-14 用户令：「改名你改为一个正在播放的图标吧，
 * 或者 emoji，彩色的，不要文字了」）。
 *
 * 为什么换图标而不只是改名：这一行放不下的**根因**就是「正在朗读」文字胶囊
 * 占了约 76dp。缩成「朗读中」省 26dp 仍然紧张（346→320，可用 328 只差 8dp）；
 * 11-14 用户第二次改口：「不需要跟列表试听那里的正在播放图标一致，那里的图标小，
 * 不够突出，你出个大众经常用的播放中的图标，动态的咋样，就波形一动一动的那种」。
 * 故最终形态 = **动态波形**（三根柱子高度按正弦轮动），这是播放器/音乐 App 里
 * 「正在播放」最通用的语言，比静态三角更"活"，也足够醒目。
 *
 * 为什么是波形而不是别的：它表达的是「声音正在流动」，与这一行"正在朗读"的语义
 * 天然对应；三角只表示"可以播"，波形表示"正在播"。
 *
 * 实现：rememberInfiniteTransition 驱动一个 0..1 循环相位，Canvas 画三根圆角柱，
 * 每根相位错开 1/3 周期 ⇒ 看起来像波浪推过去。动画只在可见时消耗（Composable
 * 卸载即停），列表里同时最多一条，开销可忽略。
 *
 * 尺寸 18dp（与三角版本同宽，宽度收益不变）；颜色跟主题主色，不写死绿/红。
 * 语义由 contentDescription 兜住（读屏念「正在播放」）。
 *
 * ⚠️ 与状态丸 StatusPill 的分工：这是**身份标识**（这条是当前朗读的），
 * 状态丸是**结果标识**（成功/失败/重试）。两者视觉不能长一样，否则又混回去。
 */
@Composable
private fun PlayingIndicator() {
    val transition = rememberInfiniteTransition(label = "playingWave")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "phase",
    )
    val color = MaterialTheme.colorScheme.primary
    Canvas(
        modifier = Modifier
            .size(18.dp)
            .semantics {
                contentDescription = "正在播放"
            }
    ) {
        // 三根柱：等宽、等距，高度按 sin(phase*2π + i*2π/3) 在 40%~100% 之间摆动。
        // 用 0.4 作为下限而非 0：柱不会"消失"，始终读得出是一组波形。
        val barCount = 3
        val gapRatio = 0.45f                      // 柱间空隙占单柱宽的比例
        val barW = size.width / (barCount + (barCount - 1) * gapRatio)
        val gap = barW * gapRatio
        val totalH = size.height
        val minRatio = 0.4f
        for (i in 0 until barCount) {
            val t = phase + i / barCount.toFloat()
            // sin 值域 -1..1 → 归一到 0..1，再映射到 minRatio..1
            val wave = (sin(2f * Math.PI.toFloat() * t) + 1f) / 2f
            val hRatio = minRatio + (1f - minRatio) * wave
            val h = totalH * hRatio
            val x = i * (barW + gap)
            drawRoundRect(
                color = color,
                topLeft = Offset(x, totalH - h),
                size = Size(barW, h),
                cornerRadius = CornerRadius(barW / 2f, barW / 2f),
            )
        }
    }
}

// 状态药丸（10-10 行流定稿；11-10 四改：成功改主题主色，其余三态不变）：丸只装状态字；
// 丸后灰字（耗时·大小/失败原因）由调用方另排。
// ⚠️ 不用 Pair 解构（when 分支混用 to 与 if 表达式时编译器推成 Any）——分两个 when
/**
 * 行头状态胶囊（11-10 深夜四改：用户令「只把胶囊加回去，成功的颜色改成主题色」）。
 *
 * ## 沿革（别再反复）
 *
 * 10-11 淡底重字定稿 → 11-10 三改撤胶囊改纯文字 → **11-10 四改恢复胶囊**。
 * 三改的撤除理由是「多数派不需要色块」，但用户实机看完一圈（含纯文字对比图）后
 * 明确要回胶囊形态——胶囊是这套日志的识别特征，撤掉后行头散、不好扫。已按用户令恢复。
 * ⚠️ 不要再自作主张撤掉。
 *
 * ## 成功 = 主题主色（本次唯一改色项）
 *
 * 原成功字 #4CAF50 是固定绿、不跟主题，在紫/蓝/黑主题下与界面割裂。改取
 * `colorScheme.primary`，换主题时整排「成功」跟着变。
 *
 * 代价如实记录：绿色主题下主色 #109D58 对淡底只有约 3.2:1（低于正文 4.5），
 * 这是**用户明确选择**的结果，不是疏漏，别再顺手"修正"回 #4CAF50。
 *
 * 胶囊底同理跟着主色走（页底混 8% 主色），否则蓝主题会出现"蓝字压淡绿底"的撞色。
 * 失败/重试/切备用三态**完全不动**：语义色（红=错）不随主题漂。
 */
@Composable
private fun StatusPill(pill: LogPill) {
    val dark = isAppInDarkTheme()
    val primary = MaterialTheme.colorScheme.primary
    val fg = when (pill.kind) {
        // 成功 = 主题主色（11-10 四改，用户令）。深浅由主题自己给（深色主题的 primary
        // 本身就是提亮档），不再另配深色值。
        LogPillKind.OK -> primary
        LogPillKind.FAIL -> Color(0xFFC62828)
        LogPillKind.RETRY -> if (dark) Color(0xFF9AA0A8) else Color(0xFF4A5568)
        LogPillKind.STANDBY -> if (dark) Color(0xFFC9A94E) else Color(0xFF9A7B14)
        // 11-13 取消：中性灰（比重试更淡一档），明确「不是错，是你自己掐的」
        LogPillKind.CANCELED -> if (dark) Color(0xFF8A9099) else Color(0xFF7D8790)
        // 11-15 请求中：与取消同档中性灰——它只表示"还没有结局"，不是错误也不是成功，
        // 不能借主题绿（会被误读成已完成）
        LogPillKind.PENDING -> if (dark) Color(0xFF8A9099) else Color(0xFF7D8790)
        // 11-14 正在朗读：跟「成功」同走主题主色（身份 vs 结果，同色系两档由描边区分）
        LogPillKind.PLAYING -> primary
        // 缓存：中性青灰，比「成功」的主色淡一档——它不是「合成成功」，
        // 是「这轮没合成」，用绿色会被读成同样一件事
        LogPillKind.CACHE -> if (dark) Color(0xFF7FA6C8) else Color(0xFF47708A)
        // ===== 11-28（用户纠偏「预合成失败不应该红字吗？应该黄字吧」）=====
        //
        // 后台备货失败 ≠ 你正听的那段失败。日志原文自己就写着
        // 「该段播放时会现场合成，不影响朗读」——用红色 FAIL 会让人以为朗读挂了。
        // 用琥珀黄：**有异常但已兜住**，与 STANDBY（切备用）同一语义层。
        // 取值与 STANDBY 同色系但更深一档，避免两枚丸在同一页上分不出。
        LogPillKind.WARN -> if (dark) Color(0xFFD9A93F) else Color(0xFF8A5B00)
    }
    val bg = when (pill.kind) {
        // 成功底随主色：页底混 8% 主色，自动带当前主题色相（原固定淡绿 #F2F8F4 在
        // 蓝/紫主题下会与主色字撞色）
        LogPillKind.OK -> lerp(MaterialTheme.colorScheme.background, primary, 0.08f)
        LogPillKind.PLAYING -> lerp(MaterialTheme.colorScheme.background, primary, 0.14f)
        LogPillKind.FAIL -> Color(0xFFFDEEED)
        LogPillKind.RETRY -> if (dark) Color(0xFF2A2D33) else Color(0xFFF3F5F8)
        LogPillKind.STANDBY -> if (dark) Color(0xFF3A3226) else Color(0xFFFDF7E7)
        LogPillKind.CANCELED -> if (dark) Color(0xFF2B2E33) else Color(0xFFF0F2F4)
        LogPillKind.PENDING -> if (dark) Color(0xFF2B2E33) else Color(0xFFF0F2F4)
        LogPillKind.CACHE -> if (dark) Color(0xFF232B33) else Color(0xFFEAF1F5)
        // 与 STANDBY 同底（淡琥珀），配上一档更深的字
        LogPillKind.WARN -> if (dark) Color(0xFF3A3226) else Color(0xFFFDF7E7)
    }
    // Box 居中（10-12 用户令「字一定要居中对齐」）：Text 直接挂 padding 时字形上下留白
    // 随字重/基线浮动，视觉偏上；Box(contentAlignment=Center) + 内衬给 Box 才几何居中。
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(bg)
            .padding(horizontal = 10.dp, vertical = 3.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = pill.text,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 12.sp,
                lineHeight = 12.sp,
                fontWeight = FontWeight.Medium,
            ),
            color = fg,
        )
    }
}

// 单条日志正文渲染：HTML → AnnotatedString + 哨兵色重映射，级别色或指定色
@Composable
private fun LogEntryBody(
    entry: LogEntry,
    darkTheme: Boolean,
    metaColor: Color,
    voiceColor: Color,
    // 角色名/插件名小牌字色（10-10 行流定稿；背景色 span 由 HTML font 标签来不了，
    // 牌感靠字色+前后空隙表达，字号 12sp 由声音信息段统一压）
    roleChipColor: Color,
    pluginChipColor: Color,
    fontSize: TextUnit,
    lineHeight: TextUnit,
    // 非空=成员行统一用次级色（石板灰/暗红），级别色让位
    forceColor: Color? = null,
    // 排版实验 1008（C）：请求主行——"请求音频："前缀染深绿、其余回默认色。
    // 请求行 HTML 结构固定：`请求音频：` + <b>正文</b>（+ 哨兵色次级段），
    // 据此把首段（正文之前的裸文本）与前缀分开着色
    isRequestHead: Boolean = false,
    // 排版实验 1008（E）：错误行加粗 + ⚠ 行首标，让错误在行流里突出于成功行
    emphasizeError: Boolean = false,
    // 老版式失败条分段染红（10-11 用户定稿「拿不准就按老版本」）：源错误/超时条目含
    // 全文（错误 + <br> + <b>正文</b> + <br> + 发音人信息），老版观感=错误行与正文
    // 正文红、发音人信息不红——条目级级别色做不到分段，这里按首个 <br> 分段实现：
    // 发音人信息段（第二个 <br> 起）保持原哨兵色，前两段染老红
    oldStyleFail: Boolean = false,
    // 「原文」定位命中（用户 10-08 甲方案）：黄底高亮闪现，由上层定时清除
    highlight: Boolean = false,
    // 不画正文（10-11 用户令）：重试行用——服务端保留「开始第 N 次重试」原文供
    // pillOf 解析出「重试N」丸，丸已表达同一信息，正文再画一遍是重复。
    // 行头（时间+丸）照常渲染，故不会出现「只有时间、下面空白」的空行
    suppressBody: Boolean = false,
) {
    if (suppressBody) return
    // 12-10：失败条正文段已改回红色（见 oldStyleFail 分支），不再需要「普通正文色」，
    // 原先的 failBodyNormal 变量随之删除（它曾是 remember 的 key，现已无消费方）。
    val spanned = remember(entry.message, darkTheme, metaColor, voiceColor, roleChipColor, pluginChipColor, isRequestHead, emphasizeError, oldStyleFail) {
        val base = HtmlCompat.fromHtml(entry.message, HtmlCompat.FROM_HTML_MODE_COMPACT)
            .toAnnotatedString()
            .remapMetaColor(metaColor, voiceColor, roleChipColor, pluginChipColor)
        var s = base
        if (isRequestHead) {
            // 字号分层回 1008 定版（10-10 用户令纠偏：「缩到与声音信息一样」只指插件/
            // 规则裸行；主行三段=前缀 13 / 正文 14（<b> 加粗承担字重）/ 声音信息 12）。
            // 段界：前缀=首个"："及之前；声音信息=哨兵色 span（remapMetaColor 后已是
            // 雾紫/石板灰目标色）；两者之间=正文。
            val prefixEnd = base.text.indexOf("：").let { if (it >= 0) it + 1 else 0 }
            // 声音信息段起点 = 首个哨兵色重映射 span 的 start（remapMetaColor 只对
            // MetaColorSentinel/VoiceMetaSentinel 换色，其余 span 不动，可靠定位）
            val metaStart = base.spanStyles
                .firstOrNull { it.item.color == voiceColor }?.start ?: base.text.length
            s = buildAnnotatedString {
                append(base.text)
                base.spanStyles.forEach { r ->
                    var item = r.item
                    if (r.start < prefixEnd) {
                        // 前缀「请求音频：」：**中性灰**（不是绿！）——10-08 用户拍板
                        // 「撤吧，灰」：每卡必有的词信息量为零，不该占最显眼的级别绿；
                        // 取 RequestPrefixColorLight/Dark（#79747E/#938F99），与时间行同档。
                        // 字号 13sp（LOG_BODY_SIZE，原值 13 不是 12——见常量区注释）。
                        // ⚠️ 本行注释曾写「染深绿」与代码不符（11-14 发现），已改正。
                        // 前缀后面的**正文**走 bodyColor 的 isRequestHead 分支 = onSurface 黑。
                        item = item.copy(
                            color = if (darkTheme) RequestPrefixColorDark else RequestPrefixColorLight,
                            fontSize = LOG_BODY_SIZE,
                        )
                    } else if (r.start >= metaStart && metaStart < base.text.length) {
                        // 声音信息：哨兵色已换好目标色。字号 13sp（10-11 用户令
                        // 「时间和下方声音条的字号太小」）——与裸行/成员行同档，
                        // 与正文 14sp 仍保一档差
                        item = item.copy(fontSize = LOG_BODY_SIZE)
                    } else if (r.item.color == roleChipColor) {
                        // 角色名（10-13 拆段后的新分支）：它现在**不再**被声音信息那段 font 罩住
                        //（服务端已把外层 font 拆成三段，见 SystemTtsService.configInfo），
                        // 所以拿不到上面那支的 13sp。此处显式补回 13sp，保住与改前同一字号；
                        // 颜色由 remapMetaColor 的 RoleChipSentinel 分支给
                        item = item.copy(fontSize = LOG_BODY_SIZE)
                    }
                    addStyle(item, r.start, r.end)
                }
                // 前缀段可能无 span 覆盖（级别色是 Text 整体 color，不是 span）：
                // 显式补一个 13sp span
                if (prefixEnd > 0) addStyle(SpanStyle(fontSize = LOG_BODY_SIZE), 0, prefixEnd)
                // 声音信息段若无 span 覆盖（整段哨兵色必有 span，此处兜底）：补 13sp
                if (metaStart < base.text.length) {
                    addStyle(SpanStyle(fontSize = LOG_BODY_SIZE), metaStart, base.text.length)
                }
            }
        }
        // 报错三件套②收口（10-10 用户令「最后的源错误信息加粗了，不应该」）：行首 ✖/⚠ 撤 +
        // **W/E 行加粗也撤**——用户明确不加粗；级别色（红/黄）本身就是信号，不再叠加任何强调
        // 老版式失败条（10-11 定稿）：条目结构固定「错误串 + <br> + <b>正文</b> + <br> +
        // 发音人信息」——第二段（正文）染老红，第一段（错误串）由条目级级别色染红，
        // 第三段（发音人信息）保持哨兵重映射色不红。段界=换行符在文本中的下标
        //（fromHtml 后 <br> 变 '\n'）
        if (oldStyleFail) {
            // ⚠️ 11-15 修（用户图二实报「错误日志的颜色不对」）：
            // 服务端的失败条格式是 `源错误：<原因><br><请求全文>`——**只有一个 <br>**。
            // 旧实现要求 nl1、nl2 两个换行都存在才染色，于是单 <br> 的失败条整条不染，
            // 掉回 bodyColor 变成普通黑字（且发音人段还会被当成正文的一部分）。
            // 现在：只要有一个换行就染色，段界按「第一个换行」和「最后一个换行」取。
            val nl1 = s.text.indexOf('\n')
            // 发音人段起点 = **最后一个**换行（其后是发音人信息）。
            // 单 <br> 时它等于 nl1，此时正文段为空、发音人段从 nl1 起——
            // 也就是说整条「源错误：…」染红、请求全文按正文处理。
            val lastNl = s.text.lastIndexOf('\n')
            val nl2 = if (lastNl > nl1) lastNl else -1
            if (nl1 >= 0) {
                val failRed = if (darkTheme) Color(0xFFE57373) else Color(0xFFF44336)
                s = buildAnnotatedString {
                    append(s.text)
                    s.spanStyles.forEach { r -> addStyle(r.item, r.start, r.end) }
                    // 正文段（两个换行之间）整体染老红，压过 <b> 的字重色。
                    // 字号显式写死（10-13 晚用户实锤「引用的正文字号不统一」）：
                    // 该段原先吃调用方基础字号——组头吸收路径基础 14sp、裸行基础 13sp，
                    // 同一份源错误同屏两种正文字号。三段规格自此全局唯一、与调用方基础字号无关。
                    // 沿革：11-11→12-11 正文段是 14（LOG_HEAD_SIZE）；12-12 用户拍板压回
                    // 13（LOG_BODY_SIZE），与卡内成员行一致 ⇒ 现行三段规格＝13/13粗/13。
                    // 正文段终点：有两个换行时取 nl2，只有一个换行时取整条末尾
                    //（单 <br> = 源错误+请求全文，全文都该按正文红粗处理）。
                    val bodyEnd = if (nl2 > nl1) nl2 else s.text.length
                    // ===== 12-10（用户令「文字的颜色，一个是黑色，一个是红色，我现在感觉还是红色的好」）=====
                    // 12-09 曾定过「只有错误提示才用红字」⇒ 正文段回 onSurface 黑色粗体。
                    // 12-10 用户实看后改为**恢复老版红色**：失败卡上「超时：19.2s」是红的、
                    // 紧跟的正文却是黑的，同一条失败链两种颜色不统一，读起来分裂。
                    // 现在正文段与错误串同一抹红（老正宗红），发音人信息段仍不红。
                    //
                    // ===== 12-12（用户令：只把卡外裸行失败条的正文压回 13sp）=====
                    // 正文段原是 LOG_HEAD_SIZE(14sp)。但**卡内**的失败行是 13sp
                    //（见 Group 分支 failIdxList.forEach → LOG_BODY_SIZE），于是同屏出现
                    // 「卡内 13 / 卡外 14」两种正文大小。用户拍板：把卡外这条压到 13，
                    // 与卡内对齐；卡内成员区规格**不动**（13sp 是 11-11 定的成员行档）。
                    // 三段规格自此统一为：错误串 13 / 正文 13 粗 / 发音人 13。
                    addStyle(SpanStyle(color = failRed, fontWeight = FontWeight.Bold, fontSize = LOG_BODY_SIZE), nl1 + 1, bodyEnd)
                    // 错误串段（0..nl1）显式钉成「旧正宗红」：级别色在动态取色下会偏紫红，
                    // 10-10 用户令「错误的红色要用以前正宗的红色」。正文段不染红，靠这条区分。
                    addStyle(SpanStyle(color = failRed), 0, nl1)
                    // 字号分层（10-13 用户令「源错误这一句字号忽大忽小」根修）：
                    // 错误串段 0..nl1 与发音人段 nl2.. 全 13sp（与成员行/成功行同档）
                    addStyle(SpanStyle(fontSize = LOG_BODY_SIZE), 0, nl1)
                    if (nl2 > nl1) addStyle(SpanStyle(fontSize = LOG_BODY_SIZE), nl2, s.text.length)
                }
            }
        }
        s
    }
    val bodyColor = forceColor ?: when {
        // ⚠️「成功回旧绿」纠偏（10-10 用户令）：只指头行**药丸里「成功」两字**（药丸
        // 自身绿未动过），SUCCESS 正文行维持原口径=石板灰 metaColor——上版把正文也
        // 染成 INFO 正绿是理解偏了，回退
        entry.level == LogLevel.SUCCESS -> metaColor
        // ===== 11-28 晚（用户实拍「预合成失败这个提示现在是黑色的，都不合适吧？」）=====
        // **WARN/ERROR 的级别色必须优先于 isRequestHead**。
        //
        // ## 现象
        // `预合成失败（第 N 段）：…` 落盘是 **WARN**，本该琥珀色 #FFC107，
        // 实机却是黑字，级别信号完全丢失，跟普通正文混在一起。
        //
        // ## 根因
        // 这类过程行带 configId，被 build 里的 `(e.configId != 0L) -> openCard(i)`
        // 当成了「请求卡片头」⇒ 渲染走组头分支传 `isRequestHead = true` ⇒
        // 命中下面那条 1008 排版口径 `isRequestHead -> onSurface`（黑），把级别色吃掉。
        //
        // ## 为什么在这里让级别色优先（而不是改归组判据）
        // 试过的另一条路 `(configId != 0L && level == INFO) -> openCard` 有副作用：
        // WARN 会落进 else 分支，而那里 `if (head >= 0) members.add(i)`——
        // 卡片开着时它会被塞成**成员行**，版式从独立行变成卡内行，改动更大。
        // 而「过程行带 configId」本身没法靠归组区分（超时/源错误/预合成失败都带）。
        // ⇒ 病根只是上色顺序：**级别是含义固定的信号色（黄=警告、红=错误），
        //    任何版式口径都不该覆盖它**。这正好符合 theme/LogColors.kt 顶部立的原则
        //    「WARN/ERROR 是信号色，跟主题无关，一律不动」。
        //
        // 影响面：只改 WARN/ERROR 两种级别，**INFO 请求行完全不受影响**
        // （它的正文仍走 isRequestHead → onSurface 黑，1008 排版口径照旧成立）。
        (entry.level == LogLevel.WARN || entry.level == LogLevel.ERROR) ->
            logLevelColor(entry.level)
        // 排版实验 1008（C）：请求主行正文回默认色（前缀已单独染色），其余行照旧级别色
        isRequestHead -> MaterialTheme.colorScheme.onSurface
        // 11-10 主题化（范围已收紧到只有 INFO）：旧版走 lib-common 的 toArgb()，
        // INFO 恒为 #4CAF50（白底 2.78:1）且换什么主题都是绿的——只把这一级改成主题主色。
        // DEBUG/TRACE/INFO/SUCCESS 保持各自原色，见 theme/LogColors.kt 顶部判据。
        else -> logLevelColor(entry.level)
    }
    val bodyStyle = MaterialTheme.typography.bodyMedium.copy(
        fontSize = fontSize,
        lineHeight = lineHeight,
        // 字号真分层后撤主行整体半粗：正文 <b> 自带字重，先前 SemiBold 叠加
        // 是"主行三段看着没分层"的根源（前缀/声音信息被衬得过轻）
    )
    val hlModifier = if (highlight) Modifier
        .clip(AppShapes.xs)
        .background(Color(0xFFFFE082))
    // 搜索命中底色整撤（10-10 装机用户令）：与裸行整行底同批，命中不再染行
    else Modifier

    // 正文整体一条 Text（10-12 三改）：角色名不再是独立丸——它只是同一条
    // AnnotatedString 里的一个 span（字色 = roleChipColor，见 remapMetaColor），
    // 天然与后随文字同基线、同排版，不存在「对齐不了」。
    // 撤掉的旧路径：把角色名 subSequence 切出来单画 RoleNamePill 圆角丸 + Row(alignByBaseline)——
    // 丸自带内衬/行盒，与旁文只能靠基线硬凑，用户连续两版不满意（10-11 起、10-12 终否）。
    Text(
        text = spanned,
        color = bodyColor,
        style = bodyStyle,
        modifier = hlModifier,
    )
}

// RoleNamePill（角色名圆角丸）已于 10-12 随「角色名改纯字色」整体删除——
// 它只被正文渲染那一处调用，用户否掉丸形态后即成死代码。
// 若要复活「丸」形态，先读 remapMetaColor 与 LogEntryBody 里的终稿注释（为什么撤）。

// ===================== 书籍条 / 章节签（11-10 用户令「日志分小说、分章节」，方案 A）=====================
// 层级：书 > 章 > 日期 > 行。两者都是「分隔头」，不是数据行：
//   · 书条：底色 secondaryContainer 往卡底混 10%（与日期签同算式，但更深一档），
//     整行可点右侧「切换书」，只切日志查看范围、不动角色管理的当前书；
//   · 章节签：底色再淡一档（bookfill 0.06），左侧章节序号小牌 + 章名 + 条数，
//     整行点击跳到本章首条。
// 两者的左缘都落 16dp 内容线（与裸行/日期签文字/卡内正文同线），不各自另起一列。
@Composable
private fun BookBarRow(
    book: String,
    count: Int,
    onSwitch: (() -> Unit)?,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                lerp(
                    MaterialTheme.colorScheme.secondaryContainer,
                    MaterialTheme.colorScheme.surfaceContainerLow,
                    0.10f
                )
            )
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "《$book》",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = if (count > 0) "$count 条" else "",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(end = 8.dp),
        )
        if (onSwitch != null) {
            Text(
                text = "切换书",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .clip(AppShapes.sm)
                    .clickable(onClick = onSwitch)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
    }
}

@Composable
private fun ChapterBarRow(
    book: String,
    chapter: String,
    count: Int,
    onSwitch: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    // ===== 11-13 晚（用户令「没办法只给章节名加大加粗吧，只要这个突出一下也行，
    // 跟其他不一致」）=====
    // 上一版是整条带绿底的行（lerp secondaryContainer），和「日期签」的灰绿底撞脸，
    // 一眼分不清哪个是日期、哪个是章。用户选的是**只让章名加大加粗**：
    //   ① 去掉整行底色，保持页底（不再和日期签混淆）；
    //   ② 上方一条比日期签更实的全宽线，作为「换章了」的硬边界；
    //   ③ 章名 15sp/ExtraBold，明显大于正文 12.5sp 与日期签 11sp。
    // 「第N章」序号牌、右侧「切换章」入口、点击跳本章首条 —— 行为全部不变。
    Column(Modifier.fillMaxWidth()) {
        HorizontalDivider(
            modifier = Modifier.padding(top = 12.dp),
            thickness = 2.dp,
            color = MaterialTheme.colorScheme.outlineVariant
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(start = 16.dp, end = 12.dp, top = 8.dp, bottom = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 章节序号小牌：只从章名里取「第N章」这一段，取不到就整串当章名
            val idx = Regex("^第\\s*[0-9一二三四五六七八九十百零]+\\s*章").find(chapter)?.value
            if (idx != null) {
                Text(
                    text = idx,
                    style = MaterialTheme.typography.labelMedium,
                    fontSize = 12.5.sp,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .clip(AppShapes.xs)
                        .background(MaterialTheme.colorScheme.secondaryContainer)
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
                Spacer(Modifier.width(8.dp))
            }
            Text(
                // 已带序号就不再重复一遍序号前缀
                text = idx?.let { chapter.removePrefix(it).trim() }?.ifEmpty { chapter } ?: chapter,
                style = MaterialTheme.typography.titleSmall,
                fontSize = 15.sp,
                color = MaterialTheme.colorScheme.onSurface,
                fontWeight = FontWeight.ExtraBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = if (count > 0) "$count 条" else "",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // 右侧「切换章」：与书条「切换书」同款胶囊、同位置、同字号——
            // 两者左右对齐才读得出「这是同级入口」。始终显示（只有一章也显示）。
            if (onSwitch != null) {
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "切换章",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .clip(AppShapes.sm)
                        // 点击独立于整行：点键=换章，点行=跳本章首条，两个动作不互相吃掉
                        .clickable(onClick = onSwitch)
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                )
            }
        }
    }
}

/**
 * 条目间分隔线（11-24 方案 A，用户拍板）：「每更换一次书或者章节分隔线就有所区分」。
 *
 * 判据：画在第 i 条后面时，看**第 i+1 条**所属的书章——分隔线的语义是「分开相邻两条」，
 * 边界属于下一条的开头，不是上一条的结尾。书章取值复用吸顶跟随现成的
 * bookChapterAt（build 逐项扫出的「每个列表项属于哪本书哪章」，含无书章项的继承），
 * 不另建表。正文序排序下同章必连续，相邻对比天然可靠。
 *
 * 三档取值（粗细只有两档，靠颜色分层；普通行间维持 10-10 定稿的发丝线不动）：
 *   · 换书 = 2dp 主题绿（primary）——全书唯一一条彩线，最高边界，一眼锁定换书处；
 *   · 换章 = 2dp outlineVariant 实色——即 11-13 章节签定稿用过的那条「硬边界」灰，
 *     比发丝线深一档（不去 50% 透明），用户当时认过这个视觉；
 *   · 都没变 = 1dp outlineVariant@50%，原样。
 *
 * 边界情况：
 *   · **两侧都须有书章才升级**：列表首项之前没有「上一本」，无从比较，走发丝线
 *     （否则筛选/清空后列表顶的第一本书也会背上彩线）；同章内的无书章行（插件/规则
 *     行经继承游标本就带书章，不受影响）。
 *   · 换章要求上一项章名非空：章名为空（书确实无章）时不猜边界，宁缺勿滥。
 *   · 末条后面不画（调用处 isLastItem 已挡），此函数不重复判。
 */
@Composable
private fun entryDivider(groups: LogGroups, index: Int) {
    val (pb, pc) = groups.bookChapterAt(index)
    val next = index + 1
    val (nb, nc) = if (next < groups.items.size) groups.bookChapterAt(next) else ("" to "")
    when {
        // 换书：上一项与下一项的书都非空且不同
        pb.isNotBlank() && nb.isNotBlank() && pb != nb ->
            HorizontalDivider(thickness = 2.dp, color = MaterialTheme.colorScheme.primary)
        // 换章：同书、两侧章名都非空且不同
        pb.isNotBlank() && pc.isNotBlank() && nb.isNotBlank() && nc.isNotBlank() && pc != nc ->
            HorizontalDivider(thickness = 2.dp, color = MaterialTheme.colorScheme.outlineVariant)
        // 普通行间：原发丝线（10-10 口径 outlineVariant@50%）
        else -> HorizontalDivider(
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
        )
    }
}

/**
 * 「正在朗读」行的底色与左轨色（11-14）：全部从主题派生，深浅主题自动适配，
 * 不引入硬编码孤例。底=背景混 6% 主色（比成功丸的 8% 更淡一档——行底是大面积，
 * 丸是小面积，同浓度会颠倒主次）；轨=主色 55% 不透明（细线需要更实才看得见）。
 */
@Composable
private fun playingRowBg(): Color =
    lerp(MaterialTheme.colorScheme.background, MaterialTheme.colorScheme.primary, 0.06f)

@Composable
private fun playingRailColor(): Color =
    MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
