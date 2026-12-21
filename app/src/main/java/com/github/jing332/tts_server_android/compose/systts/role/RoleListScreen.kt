package com.github.jing332.tts_server_android.compose.systts.role

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.drake.net.utils.withIO
import com.github.jing332.common.utils.limitByDisplayWidth
import com.github.jing332.tts_server_android.compose.theme.pluginChipColor
// 11-13 晚：浅填充色单一来源下沉到 theme 包（组头/章首底/书籍框共用一份实现）
import com.github.jing332.tts_server_android.compose.theme.softFillColor
import com.github.jing332.common.ACCENT_GREEN
import com.github.jing332.tts_server_android.compose.theme.AppShapes
import com.github.jing332.tts_server_android.compose.systts.common.PreviewIconButton
import com.github.jing332.tts_server_android.compose.MultiLineToast
import com.github.jing332.database.dbm
import com.github.jing332.database.entities.systts.SystemTtsV2
import com.github.jing332.database.entities.systts.TtsConfigurationDTO
import com.github.jing332.database.entities.systts.source.PluginTtsSource
import com.github.jing332.tts.CachedEngineManager
import com.github.jing332.tts.PreviewState
import com.github.jing332.tts.TaggedTtsPreviewPlayer
import com.github.jing332.tts_server_android.R
import com.github.jing332.tts_server_android.compose.ListGutter
import com.github.jing332.tts_server_android.compose.TruncatedAnnotatedText
import com.github.jing332.tts_server_android.compose.systts.common.VoiceOverflowMenu
import com.github.jing332.tts_server_android.compose.systts.common.VoicePickerDialog
import com.github.jing332.tts_server_android.service.systts.SystemTtsService
import com.github.jing332.tts_server_android.service.systts.help.CharacterRecordsFile
import com.github.jing332.tts_server_android.service.systts.help.InvalidVoiceReassigner
import com.github.jing332.tts_server_android.service.systts.help.KeyListFile
import com.github.jing332.tts_server_android.service.systts.help.VoiceMarksFile
import kotlinx.coroutines.launch
import com.github.jing332.database.entities.systts.SpeechRuleIds

/**
 * 角色管理·1:1 复刻（拍板「照 v10 插件原样搬，之后他再改」）：
 * 对照 角色管理v10_主题密钥增强.js 逐函数复刻——
 * **平铺列表**（非分组）：每行=左名字列（主名+别名每行一个、性别色圆点、主角👑 仅在主名行）
 * + 右侧两行（11-08 重构）：
 *   第一行=标签框（只放分类 tag，点=换声弹窗 / 长按=随机换声）+ ▶试听（三态）+ ⋮菜单
 *   （❤️🚶😈 标记 toggle + 删除配置项，11-10 起直接复用 VoiceOverflowMenu 共用组件）；
 *   第二行=注释行：发音人 displayName·插件名(前4字) 在左，已点亮标记 chip 钉行尾（点击取消）。
 *   宽度不够时削减顺序=displayName 先缩（chip/插件名保住）——11-08 用户令。
 * 除右侧标签框/▶/⋮ 各自吃掉点击外，整行其余区域点击=选中角色（11-08 用户令「点击范围」）。
 * 点击名字=勾选（选中背景高亮）；长按=操作菜单（合并+跟随/合并+选发音人（标记≥2）、
 * 释放删除已合并角色（有别名）、修改角色名（单选）、删除角色、设为主角）。
 * 发音人标签框点击=换声弹窗（与日志弹窗同款，桥接已通过）。
 * 顶部：书籍栏（书名/切换/修改书名）；密钥管理与备份恢复入口在宿主顶栏（给角色区留空）。
 * 列表下方「+ 添加角色」。主题🎨按钮不搬（原生即 MD3 主题）。
 */

/**
 * 性别圆点色：男/少年 = 青蓝，女/少女 = 粉红，判不出 = 灰。
 *
 * **只看发音人分类标签**（「分性别只看分类标签就够了」）——标签本身就是
 * 「中文分类词 + 数字序号」（如 `女青年01`、`少年01`、`少女01`），性别信息已经带在里头，
 * 不必再读记录的 `gender` 字段（那字段常为空，反而会把圆点判成灰）。
 *
 * ⚠️「少年 / 少女」必须点名处理，不能只匹配「男 / 女」：
 * `少年` 里**没有「男」字**（少年 = 少 + 年），只按 男/女 匹配会落进 else 变灰。
 * 故顺序固定：少女 → 少年 → 女 → 男（先点名这一对，再走通用词）。
 */
internal fun genderDotColor(tag: String): Color = when {
    tag.contains("少女") -> Color(0xFFE91E63)
    tag.contains("少年") -> Color(0xFF1976D2)
    tag.contains("女") -> Color(0xFFE91E63)
    tag.contains("男") -> Color(0xFF1976D2)
    else -> Color(0xFF9E9E9E)
}

/** 释放并固定的彩色圆点阵（照插件 releaseDotColors 顺序） */
private val releaseDotColors = listOf(
    0xFF7E57C2, 0xFF5C6BC0, 0xFF26A69A, 0xFF8D6E63,
    0xFF66BB6A, 0xFFEC407A, 0xFFFF7043, 0xFF42A5F5,
)

/**
 * 书籍栏书名的颜色：照 v10 `bookNameEditor.setTextColor("#333333")` 取同一枚深灰。
 *
 * 为什么硬编码不走 colorScheme：v10 里这枚色是固定的（与主题无关），
 * 「书名的字体和颜色参考 v10」；之前用过 primary（绿主题下书名染成绿色）已被否。
 * 集中成常量便于日后调，不要在调用点写散色值。
 */
private val BOOK_NAME_COLOR = Color(0xFF333333)

/**
 * 角色行右侧**第一行**的高度（11-11）。
 *
 * ## 为什么是 26dp 而不是 24dp
 * 两行都是「盒子 + 居中内容」，但内衬不一样：
 *   第一行：盒 24dp 装标签框 22dp ⇒ 上下各只有 1dp 余量
 *   第二行：盒 24dp 装 ⋮ 字形 20dp ⇒ 上下各 2dp 余量
 * 于是**盒子等高时，第一行的墨迹天然比第二行往上 1dp**。用户 11-11 实拍反馈
 * 「右侧离上边分隔线比离下边近」，就是这个差：上 15dp vs 下 16dp。
 *
 * 把第一行加到 **26dp**（标签框 22 + 上下各 2dp）后，两边余量都是 2dp：
 *   上分隔线 → 标签框上缘 = 行距 14 + 2 = **16dp**
 *   下分隔线 → ⋮ 字形下缘 = 行距 14 + 2 = **16dp**
 * 数值对上了，视觉才不「上紧下松」。
 *
 * ## 为什么不用「由内容决定高度」
 * 有 ▶ 时图标盒（24dp）会决定行高，失效标签（无 ▶）那行只有标签框 22dp ——
 * 两种行中线差 1dp，单名对齐会漂。钉死 + 左列名字行取同一高度，中线恒定。
 */
private val FIRST_ROW_HEIGHT = 26.dp

/**
 * 左列**名字行**的高度（11-11 定稿：24sp → 26dp 的行距口径）。
 *
 * 为什么不再用 24sp：右列相邻两行的中线距是 **26dp**
 * （第一行盒 26 = 标签框 22 + 上下各 2dp，加 1dp 间隔、第二行 24，中心 13 → 39）。
 * 左列原先名字行 24sp ⇒ 行距 24dp，永远比右边少 2dp——用户 11-11 实拍
 * 「角色名之间的间距比右侧窄一点，你是不是没考虑右侧标签框」，就是这 2dp。
 *
 * 现在左列每行也取 26dp：行距 26 = 右列行距 26，两列节奏一致。
 * 双名总高 52 vs 右列 51 → 整块居中只差 0.5dp（肉眼不可见）。
 *
 * ⚠️ 改它必须同时改 [FIRST_ROW_HEIGHT]：两者是同一个口径——「右列第一行盒的高度」。
 * ⚠️ 不要改回 lineHeight 去凑（单行没有行距概念），这里用 Row 的高度 + 文字居中。
 */
private val NAME_ROW_HEIGHT = 26.dp

/**
 * 标签/书栏/胶囊统一底色（2026-10-11 Radix 版，用户拍板「标签用 step4」）：
 * 取 secondaryContainer——Color2 浅色里已改为 Radix accent step4（GREEN=#D6F1DF），
 * 比卡底（surfaceContainerLow=accent step2 #F4FBF6）深两档，标签块在页底/卡上都看得见；
 * 十主题自动对齐各自 Radix 族的 step4，深色走各族 dark 表。
 *
 * 演进史：secondaryContainer→background 插值 0.4→0.65→14f217c 与卡底同源（=surfaceContainerLow，
 * 装机实锤「标签太淡」：与页底只差 9/5/4 个 RGB，块看不见）→ 改回 secondaryContainer 但
 * 色阶已整体换 Radix，标签(step4)与卡底(step2)天生分开，不再撞色。
 * 文字仍用 onSecondaryContainer：对比度只会更大。
 *
 * 10-12 晚本页「发音人标签」曾另立一档硬编码浅色（底 #F0FAF3 / 字 #006D3A），
 * 10-13 用户实拍发现「它不跟随主题而变化」⇒ 该档退役，退回下面这个单源。
 * ⚠️ 别再给本页标签引浅色专用色值：十套主题 × 深浅色共 20 组，硬编码只能覆盖一组。
 *
 * 11-11：与 softFillBarColor() **同公式同步改**（lerp(secondaryContainer, White, 0.42)）。
 * 这两个函数在 C 档时期色值完全相同，用户认知里就是"同一个颜色"；只改一支会让
 * 分类胶囊/日志标签还是旧暗绿，而同屏的书籍框/显示名标签已经提亮——正是历史上
 * 被用户批评过的"一大一小两档绿"。以后调档位请两处一起动。
 */
@Composable
internal fun softContainerColor(): Color = softFillBarColor()

/**
 * 全站「小填充」统一色（书籍框 / 显示名标签框 / 更换发音人选中态 / 分类胶囊共用，共 33 处）。
 *
 * ## 11-11 A 档定稿（用户拍板，改动前先读这段）
 *
 * 用户第三轮反馈：「绿色主题这个书籍框的填充色，我这次还是不满意…我感觉暗暗的」。
 *
 * 真因不是"不够绿"，而是**往灰里混**：
 * 旧公式 `lerp(secondaryContainer, surfaceContainerLow, 0.10)` 把颜色往**中性灰卡底**
 * 稀释，混出来必然发闷（绿主题 #DAF2E2，L=90%）。同一枚 secondaryContainer
 * **往白里混**出来是清亮的——同样的色相和饱和度，只是不再被灰压暗。
 *
 * 现公式：`lerp(secondaryContainer, White, 0.42)`，绿主题 ≈ **#E7F7EC**（L=94%）。
 * 四套主题：绿 #E7F7EC / 紫 #F5F0FF / 雾 #ECF3FF / 墨 #F2F3F5（浅色）。
 * 卡上文字（onSurface 深色）对比 13~15，标签字完全不受影响。
 *
 * ## 用户明确不借鉴的东西（别再往这个方向改）
 *
 * 用户发过两张"很清爽"的系统截图（运营商流量页），那种绿是**底极淡 + 字用饱和青绿**
 * 的结构、色相偏 170° 薄荷。用户 11-11 明确：**"暂时不参考它这个结构和颜色"**，
 * 只取"底提亮"这一点。所以：
 *   · 不要改文字的染色（标签字仍是 onSurface 深色，不染主题绿）
 *   · 不要动色相（跟随各主题 secondaryContainer）
 *
 * ## 公式起点为什么必须是 secondaryContainer
 *
 * **不能**用中性卡底混 primary——primary 是深色，混进浅底只会被稀释成灰绿，越调越灰。
 * 这是这条色改过十几轮的根因。
 *
 * ## 为什么抽成单源
 *
 * 用户在角色页上有多个相邻的可点条（书籍框、显示名标签框），浓度必须**永远一致**。
 * 写成多处 `lerp(...)` 也能跑，但调浓度时极易只改一处，又变成"一大一小两档绿"。
 */
@Composable
internal fun softFillBarColor(): Color {
    // ===== 11-13 晚：实现下沉到 theme.softFillColor()，这里只做委托 =====
    // 原因：密钥管理组头、日志页章首底色也要用同一档绿，若各写一份 lerp，
    // 就又回到「多处复制、调色只改一处」的老坑（本函数上方注释描述的正是这个问题）。
    // 现全站唯一实现在 theme/Theme.kt 的 softFillColor()；
    // 本函数保留原名与 internal 可见性，避免改动调用点（SegmentedTextToggle、
    // BackupDialog 等都按这个名字 import）。
    return softFillColor()
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun RoleListScreen(
    tagRuleId: String,
    reloadKey: Int,
    // 11-19：自愈+备份与「看列表」解绑——resumeKey 只在进 App（ON_RESUME）/备份恢复时自增，
    // 切 Tab 重读数据文件（reloadKey）不再连带跑这两件重活。朗读中规则每段都在写
    // characterRecords.json，切 Tab 时若同时跑整包备份，两边 IO 撞车，列表加载从毫秒级
    // 拖成可感知的等待（用户实报「点进去之后列表要等一会才出来」）。自愈与备份本就与
    // 「看列表」无关：cunfang 补默认、书档同步、liebiao 补录是进 App 的一次性维护；
    // 整包备份是低频动作。两者只在真正需要的时机跑一次。
    resumeKey: Int,
    bottomPadding: androidx.compose.ui.unit.Dp,
    // 12-21 进页加载慢修：宿主页（RoleManagementScreen）手里已经有一份配置表快照
    // （Room Flow 送来的 groups），本页原来又自己 `getAllGroupWithTts()` 查了一遍——
    // 1800+ 条配置、每条都要反序列化 config JSON，等于进一次页面把整张表读两次。
    // 现在由宿主传入，只在为空时（理论上不会）自行兜底。
    configGroups: List<com.github.jing332.database.entities.systts.GroupWithSystemTts> = emptyList(),
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // 12-21：配置表快照来自宿主页，但下面的加载协程只键 `version/reloadKey` 重启——
    // 不跟着重组的参数会被旧协程捕获成陈旧值。用 rememberUpdatedState 取"最新一份"，
    // 既不改变重启时机（不因每次 DB 发射多读一遍文件），又不会用到过期的配置表。
    val latestConfigGroups by rememberUpdatedState(configGroups)

    // ===== 数据 =====
    var version by remember { mutableIntStateOf(0) }
    var records by remember { mutableStateOf<List<CharacterRecordsFile.RoleRecord>>(emptyList()) }
    var marks by remember { mutableStateOf<Map<String, List<String>>>(emptyMap()) }
    var voiceNames by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    // 标签 → 插件 id（只收「启用 + 插件源」的配置，用于给角色换「插件音色」）
    var tagPlugins by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    // 12-21 滚动卡顿修：标签 → 该标签的启用配置项（▶ 试听 / ⋮ 删除配置项的锚点），
    // 以及 pluginId → 插件短名。**两张表都在下面的加载链里一次建好**，行内只做 map 查表。
    //
    // 为什么原来会卡：旧写法在 `item {}` 的组合体里执行
    //   dbm.systemTtsV2.allEnabled.firstOrNull { ... }   （全表 1800+ 条配置，逐条反序列化 JSON）
    //   dbm.pluginDao.getMetaByPluginId(...)            （每行一次 DB 往返）
    // LazyColumn 的行滑出视口即 dispose、滑回重新组合，于是每一次滚动都在**主线程**
    // 重新触发一次全表查询——上下滑动就成了连续掉帧。这两张表的内容只随配置表变化，
    // 与滚动无关，没有理由按行重算。
    var anchorByTag by remember { mutableStateOf<Map<String, SystemTtsV2>>(emptyMap()) }
    var pluginNameById by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var currentBook by remember { mutableStateOf("") }
    // 11-19 冻结显示顺序（用户实报「朗读时长按标签换声，列表顺序会跑，想改 A 的声音结果改了 B」）：
    // 规则朗读时每个开口角色都 moveRecordToTop + saveRecords（v1.7.43:3738 等），
    // characterRecords.json 的顺序 = 「最近谁说话谁在前」；本页切页签回来（reloadKey++）/
    // 换完声（reload()）都会重读文件，行就换了位置——长按是直接触发随机换声的，
    // 位置一跳手指还停在原地就按到别人。操作下标(idx)绑的是重排后记录本身，
    // 数据不会错，错的是显示顺序。
    //
    // 冻结口径（用户拍板「可以，就这么做」）：
    //   · 已有角色按**首次加载时的顺序**钉死，重读文件时按角色名（trim 后，大小写敏感，
    //     与 findCharacterRecord 的匹配无关、纯显示层排序键）把它们捞出来放回原位置，
    //     其间文件里的移动（moveRecordToTop）不再影响显示；
    //   · **新角色追加到列表底部**（不再享受规则的 unshift 置顶）；
    //   · 别名合并=别名行消失、主卡原地不动（主卡按名字对位，天然满足）；
    //   · 重进角色管理页（reloadKey 重读后 frozenOrder 重建）恢复文件顺序。
    // 为什么按名字而不按引用对位：重读是 readRecords 新建一批 RoleRecord，
    // 引用全变了；名字是记录的稳定身份（合并/改名场景见下）。
    //   · 改名（✏️ 编辑后）：旧名字对不上 → 视为「旧名消失 + 新名出现」，
    //     新名追加到底部——可接受，改名是显式操作，用户正看着那一行；
    //
    // ⚠️ 11-19 勘误（重要）：b0eef8aa 当时写的「排序对显示层生效，idx 仍是文件下标，
    //   全部操作链正确性不受影响」是**错的**——重排后 records 的下标就是**显示下标**，
    //   已不等于文件下标。于是「按显示下标取文件记录」会取到别的角色：用户实报
    //   「长按楠楠的标签，提示说楠楠换了，实际改的是熊熊」。
    //   为什麼偶发：只有「朗读重排过文件 + 页面没重进」这个窗口内才错（重进会按新的
    //   文件顺序重建 frozenOrder、重新对齐）；窗口外显示序=文件序，一切正常。
    //   修法：操作链一律改用 [CharacterRecordsFile.RoleIdentity]（名字+标签+同名序号）定位，
    //   下标只用于渲染和行 key，不再承担身份。
    var frozenOrder by remember { mutableStateOf<List<String>>(emptyList()) }
    // 记录对象 → 身份。按**文件顺序**算（与数据层 locateRecord 口径一致），
    // 这样重排显示后每条记录的 ordinal 仍指向它在文件里的那一条。
    // RoleRecord 未重写 equals ⇒ 默认引用相等，重排只是 List 换序、对象引用不变，可安全做 key。
    var identityByObj by remember {
        mutableStateOf<Map<CharacterRecordsFile.RoleRecord, CharacterRecordsFile.RoleIdentity>>(emptyMap())
    }
    LaunchedEffect(version, reloadKey) {
        val loaded = withIO {
            KeyListFile.writeFolderGuide(tagRuleId) // 文件说明.txt（幂等；RoleManagementScreen 与本页共用此加载链）
            val groupsPre = latestConfigGroups.ifEmpty { dbm.systemTtsV2.getAllGroupWithTts() }
            // 12-19 用户令「以后标签失效立马就重新分配」：读角色表之前先做一次确定性重分，
            // 保证这一帧渲染出来的就是带有效发音人的表——列表里不该出现「明晃晃的 ⚠」。
            // 与 Room 监听共用签名：监听已修好则这里零开销；监听没送到（节流/未注册）这里兜住。
            // notify=false：用户正看着这一页，重读结果就在眼前，不再多弹一条 toast。
            runCatching {
                val enabledTagsPre = groupsPre.flatMap { it.list }
                    .filter { it.isEnabled }
                    .mapNotNull { (it.config as? TtsConfigurationDTO)?.speechRule?.tag?.trim()?.takeIf { t -> t.isNotEmpty() } }
                InvalidVoiceReassigner.reassignNow(enabledTagsPre, notify = false, ruleId = tagRuleId, force = true)
            }
            val recs = CharacterRecordsFile.readRecords(tagRuleId)
            val groups = groupsPre
            val nameMap = LinkedHashMap<String, String>()
            val pluginMap = LinkedHashMap<String, String>()
            val anchorMap = LinkedHashMap<String, SystemTtsV2>()
            groups.forEach { g ->
                g.list.forEach { item ->
                    // 只认**启用**配置（与角色管理 v10 getVoiceByTag 查 allEnabled 同口径）：
                    // 某标签一条启用项都查不到 → 角色行显示「标签 + ⚠」失效态
                    // （删掉启用项后标签就该变成失效态，这是以前的逻辑）
                    if (!item.isEnabled) return@forEach
                    val cfg = item.config as? TtsConfigurationDTO ?: return@forEach
                    val tag = cfg.speechRule?.tag?.trim().orEmpty()
                    if (tag.isEmpty()) return@forEach
                    if (tag !in nameMap) nameMap[tag] = item.displayName
                    val src = cfg.source as? com.github.jing332.database.entities.systts.source.PluginTtsSource
                    if (src != null && tag !in pluginMap) pluginMap[tag] = src.pluginId
                }
            }
            // 12-21：锚点表（标签 → 启用配置项）＝ ▶ 试听 / ⋮ 删除配置项落到的实体。
            //
            // ⚠️ 口径要对齐旧行内那句 `allEnabled.firstOrNull { tag == rec.voice }`：
            // `allEnabled` 是 `SELECT * FROM system_tts_v2 WHERE isEnabled = 1`，**不带 ORDER BY**，
            // 走全表扫描、返回 rowid 升序。而 `id` 是 `@PrimaryKey(autoGenerate = false)` 的
            // Long ⇒ 它是 INTEGER PRIMARY KEY、即 rowid 别名，所以「rowid 升序」= **id 升序**。
            // 于是「同一批行里按 id 升序取每个 tag 的第一条」与 allEnabled.firstOrNull 选的是同一条。
            //
            // 为什么不在上面 groups 遍历里顺手建：那拿到的是**分组 order → 组内 order** 顺序的第一条，
            // 同一标签并存多条启用配置时会锚到另一个配置项（▶ 试听出声对象、⋮ 删除对象都跟着变）。
            // 为什么不再单发一次 allEnabled：本机 1800+ 条配置，每行 config 都要反序列化一次，
            // 那是纯重复的全表开销——groupsPre 已经是同一批对象，直接复用实例。
            //
            // 已知且有意接受的差异（12-21 复核提出，已核实）：allEnabled 全表扫会包含
            // 「groupId 指向已删分组的孤儿配置」，而 groupsPre 是按分组关联来的、不含孤儿。
            // 但删分的 6 条界面路径（ListManagerScreen 1226/1370/1543/2504/3438、
            // ListManagerViewModel 350）都是先删/搬空子项再删组，正常使用产不出孤儿；
            // 且孤儿项连朗读链（TtsRepository.getAllTts 同样走分组）都用不到，
            // 锚到它反而更错。故这里按「不含孤儿」处理，不为此多发一次全表查询。
            groupsPre.flatMap { it.list }
                .filter { it.isEnabled }
                .sortedBy { it.id }
                .forEach { item ->
                    val tag = (item.config as? TtsConfigurationDTO)?.speechRule?.tag ?: return@forEach
                    if (tag !in anchorMap) anchorMap[tag] = item
                }
            // 插件短名一次查齐（消灭逐行的 getMetaByPluginId N+1）。
            // 走 getAllMeta()：其 SQL 里 code 是 `'' AS code`，不拉插件 JS 大字段，
            // 不会重演 09-07 的 CursorWindow OOM。只取本页用得到的插件，避免无谓的宽度计算。
            //
            // ⚠️ 取插件 id 要把**锚点表**也并进来，不能只看 pluginMap：行内插件名原先取的是
            // anchorEntity 的 source.pluginId；而同一个 tag 若并存两条不同插件的启用配置，
            // 锚点（allEnabled 行序第一条）与 pluginMap（分组序第一条）可能指向不同配置项。
            // 只按 pluginMap 收集会漏掉锚点那个插件 → 标签行插件名变空。
            val usedPluginIds = pluginMap.values.toSet() +
                anchorMap.values.mapNotNull {
                    ((it.config as? TtsConfigurationDTO)?.source as? PluginTtsSource)?.pluginId
                }
            val pluginNameById: Map<String, String> = if (usedPluginIds.isEmpty()) emptyMap() else
                dbm.pluginDao.getAllMeta()
                    .asSequence()
                    .filter { it.pluginId in usedPluginIds }
                    .mapNotNull { p ->
                        p.name.limitByDisplayWidth().takeUnless { it.isBlank() }?.let { p.pluginId to it }
                    }
                    .toMap()
            listOf(recs, nameMap, pluginMap, anchorMap, pluginNameById)
        }
        @Suppress("UNCHECKED_CAST")
        voiceNames = loaded[1] as Map<String, String>
        @Suppress("UNCHECKED_CAST")
        tagPlugins = loaded[2] as Map<String, String>
        @Suppress("UNCHECKED_CAST")
        anchorByTag = loaded[3] as Map<String, SystemTtsV2>
        @Suppress("UNCHECKED_CAST")
        pluginNameById = loaded[4] as Map<String, String>
        // 冻结顺序落位（见 frozenOrder 声明处注释）：
        //   · frozenOrder 为空 = 本页首次加载（或重进页签后重建）→ 直接采用文件顺序；
        //   · 否则按 frozenOrder 里的名字把已有角色捞回原位置，
        //     文件里多出来的（本轮新出场）按文件顺序追加到底部；
        //     frozenOrder 里已消失的（合并掉/删除）自然跳过，再把顺序表同步裁剪。
        val fresh = loaded[0] as List<CharacterRecordsFile.RoleRecord>
        // ⚠️ 身份必须按**文件顺序**（fresh）算，不能按重排后的 records 算：
        // 数据层 locateRecord 是在文件顺序里数「同名同标签的第几条」的，两边口径必须一致。
        // 对象引用做键，重排只是 List 换序、对象不变，所以 identityByObj 在 records 上照样查得到。
        run {
            val counter = HashMap<String, Int>()
            val map = HashMap<CharacterRecordsFile.RoleRecord, CharacterRecordsFile.RoleIdentity>()
            fresh.forEach { rec ->
                val key = rec.name.trim() + "\u0000" + rec.voice.trim()
                val n = counter[key] ?: 0
                counter[key] = n + 1
                map[rec] = CharacterRecordsFile.RoleIdentity(rec.name, rec.voice, n)
            }
            identityByObj = map
        }
        records = if (frozenOrder.isEmpty()) {
            frozenOrder = fresh.map { it.name }
            fresh
        } else {
            val byName = fresh.associateBy { it.name }
            val kept = frozenOrder.mapNotNull { byName[it] }
            val known = kept.map { it.name }.toSet()
            val appended = fresh.filter { it.name !in known }
            if (appended.isNotEmpty()) frozenOrder = kept.map { it.name } + appended.map { it.name }
            else if (kept.size != frozenOrder.size) frozenOrder = kept.map { it.name }
            kept + appended
        }
        marks = VoiceMarksFile.readAll(tagRuleId)
        currentBook = CharacterRecordsFile.readCurrentBook(tagRuleId)
    }

    fun reload() { version++ }

    // 12-17：失效标签被后台即时重分配后，立刻重读文件刷新本页（否则要等下次进页才看到新标签）。
    // 记住进页时的基线，只对进页之后的新改动 reload——进页首帧本身就会读一次文件。
    val reassignVersion by com.github.jing332.tts_server_android.service.systts.help.InvalidVoiceReassigner.version
        .collectAsStateWithLifecycle()
    val reassignBaseline = remember { reassignVersion }
    LaunchedEffect(reassignVersion) {
        if (reassignVersion > reassignBaseline) reload()
    }

    // 照插件 onLoadUI：①先跑 initializeFileSystem 自愈（cunfang 空→「默认」、角色数据同步进
    // shuming.<当前书>、当前书补进 liebiao.json 末尾、保证「默认」在列表、去重后落盘）
    // ②再按自动备份开关执行一次备份
    // 11-19 解绑：只挂 resumeKey（进 App / 备份恢复），不再跟 reloadKey（切 Tab 重读）走。
    // 旧版挂 reloadKey 时，朗读中每次切 Tab 都跑自愈+整包备份，与规则的写盘撞车（见上注）。
    LaunchedEffect(resumeKey) {
        withIO {
            CharacterRecordsFile.initializeFileSystem(tagRuleId)
            if (CharacterRecordsFile.readAutoBackupEnabled(tagRuleId)) {
                CharacterRecordsFile.backupAllFiles(tagRuleId)
            }
        }
    }

    // 11-21 二次回退：Toast→Snackbar 整链撤销（装机逐项否掉），恢复 Toast；
    // 升级点=MultiLineToast 多行（文字长自动换行显示全部，系统 Toast 单行截断）。
    // 无参不过 format（原注释约束保留）：串里留 %1$s 而调用点漏参数会崩。
    fun toast(resId: Int, vararg args: Any) {
        val msg = if (args.isEmpty()) context.getString(resId) else context.getString(resId, *args)
        MultiLineToast.show(context, msg)
    }

    // ===== 底栏回显钩子（10-14 用户实报「滑动时有时候底栏出不来」，已整条退役）=====
    // 病根曾是：本页是全站唯一没挂回显钩子的滚动列表页，而滚动隐藏靠位移累积、
    // 累积本身不会把底栏拉回来。12-12 晚底栏改**固定**后，隐藏机制与其回显钩子一起退役
    //（DirectionalBottomBarBehavior / ControlBottomBarVisibility 均已删除），本页无需再挂。
    val listState = rememberLazyListState()

    // ===== 搜索 + 多选标记 =====
    var keyword by rememberSaveable { mutableStateOf("") }
    // 11-19：标记从「文件下标」改为**角色身份**（名字+标签+同名序号）。
    // 下标不能当身份——冻结显示顺序后显示下标 ≠ 文件下标（见 frozenOrder 处勘误），
    // 按下标去文件里操作会落到别的角色上（用户实报「长按楠楠的标签，实际改的是熊熊」）。
    // 身份里带 ordinal，保住「同名两条记录能分别标记/删除」这个设计意图。
    var markedIdx by remember { mutableStateOf<Set<CharacterRecordsFile.RoleIdentity>>(emptySet()) }
    fun toggleMark(id: CharacterRecordsFile.RoleIdentity) {
        markedIdx = if (id in markedIdx) markedIdx - id else markedIdx + id
    }
    // 当前显示记录的身份；查不到时退化成「名字+空标签」（仍比下标安全）
    fun identityOf(rec: CharacterRecordsFile.RoleRecord): CharacterRecordsFile.RoleIdentity =
        identityByObj[rec] ?: CharacterRecordsFile.RoleIdentity(rec.name, rec.voice)
    // 筛选结果：每项带「显示下标 + 记录 + 身份」。下标只用于渲染与行 key，身份用于写回数据。
    // 搜索字段照插件 filterCharacterList(8019-8031)：**name / aliases / gender / age / voice 五字段**，
    // 任一命中即显示（旧版只看 name + aliases —— 按「男主」「男青年01」这类性别/年龄/发音人查会以为没这个角色）。
    val filtered = records.mapIndexedNotNull { idx, rec ->
        val hit = keyword.isBlank() ||
            rec.name.contains(keyword, true) ||
            CharacterRecordsFile.splitAliases(rec.aliases).any { it.contains(keyword, true) } ||
            rec.gender.contains(keyword, true) ||
            rec.age.contains(keyword, true) ||
            rec.voice.contains(keyword, true)
        if (hit) Triple(idx, rec, identityOf(rec)) else null
    }
    val selectableIdentities = filtered.map { it.third }.toSet()

    // ===== 弹窗状态 =====
    var menuFor by remember { mutableStateOf<Pair<CharacterRecordsFile.RoleIdentity, CharacterRecordsFile.RoleRecord>?>(null) }
    var deleteIdx by remember { mutableStateOf<Set<CharacterRecordsFile.RoleIdentity>?>(null) }
    var editFor by remember { mutableStateOf<Pair<CharacterRecordsFile.RoleIdentity, CharacterRecordsFile.RoleRecord>?>(null) }
    var releaseForIdentity by remember { mutableStateOf<CharacterRecordsFile.RoleIdentity?>(null) }
    var releaseTargetFor by remember { mutableStateOf<Pair<String, String>?>(null) } // (ownerName, releaseName) 释放并固定 → 换声弹窗
    // 添加角色（终版）：直接开绑定类换声弹窗，顶部内嵌角色名填写框，
    // 选好发音人确认即建记录（voice=tag id）——独立名字弹窗/选关键词旧流程均废
    var addingChar by remember { mutableStateOf(false) }
    var mergeFollowFor by remember { mutableStateOf<List<String>?>(null) } // 标记的角色名列表，选目标
    var mergeVoiceTarget by remember { mutableStateOf<String?>(null) } // 合并+选择发音人：目标角色
    var pickerFor by remember { mutableStateOf<CharacterRecordsFile.RoleRecord?>(null) } // 换声（标签框点击）
    // 插件音色选择（11-17 支线）：角色绑定的标签来自插件配置时，可直接在插件音色表里选
    var pluginVoiceFor by remember { mutableStateOf<CharacterRecordsFile.RoleRecord?>(null) }
    // ⋮ → 删除配置项（11-08 角色行加 ⋮ 菜单）：复用换声弹窗同款删除链，
    // 弹窗渲染照 VoicePickerDialog.deleteConfirmTarget 抄（确认文案+联动重分配在 onDeleteConfigConfirmed）
    var deleteConfigTarget by remember { mutableStateOf<SystemTtsV2?>(null) }
    // ▶ 行内试听状态（与换声弹窗同链）：previewingIdx=正在试听的行下标（全局单实例播放器）
    val previewState by TaggedTtsPreviewPlayer.state.collectAsStateWithLifecycle()
    var previewingIdx by remember { mutableStateOf<Int?>(null) }
    var showBookDialog by remember { mutableStateOf(false) }
    // 密钥管理/备份恢复入口已上移到宿主顶栏（给角色区留空），
    // 弹窗状态与渲染都在 RoleManagementScreen，本页不再持有

    Column(modifier) {
        // ===== 书籍栏（照插件：圆角卡片 = 📖 + 书名 + ✎ 行内改名 + ▾ 管理；
        //      整条卡片点击即展开书籍列表弹窗（插件 showBookSwitchDialog 同入口：书名框与箭头共用））=====
        var editingBook by remember { mutableStateOf(false) }
        var bookEditName by remember { mutableStateOf(TextFieldValue("")) }
        // 书名编辑收尾（照插件 v10 endBookEdit 口径，所有退出路径共用）：
        // 空名回滚原书名、与原书名相同直接退出、真改了才写文件
        fun endBookEdit(save: Boolean) {
            if (!editingBook) return
            val target = bookEditName.text.trim()
            editingBook = false
            bookEditName = TextFieldValue(currentBook, TextRange(currentBook.length))
            if (!save || target.isEmpty() || target == currentBook) return
            scope.launch {
                val ok = withIO { CharacterRecordsFile.renameCurrentBook(tagRuleId, target) }
                toast(if (ok) R.string.role_book_renamed else R.string.role_list_failed, target)
                if (ok) reload()
            }
        }
        // 返回键先退编辑态（编辑态原本只有 ✓ 一个出口，✓ 一旦不可用就困在里面）
        BackHandler(enabled = editingBook) { endBookEdit(save = false) }
        // 进编辑态即聚焦（照插件 v10：requestFocus + 弹软键盘，省得再点一下输入框）
        val bookFocus = remember { FocusRequester() }
        LaunchedEffect(editingBook) {
            if (editingBook) runCatching { bookFocus.requestFocus() }
        }
        Surface(
            shape = AppShapes.lg,
            // 书栏底色（11-10 十四改，用户令「调成和标签框一样的中淡绿」）：
            // 与角色行显示名标签框**同一个公式、同一个浓度**——
            // lerp(surfaceContainerLow, primary, 0.10f)，GREEN 浅色 ≈ #E2F0E9
            //（L=0.943 / C=0.018）。
            //
            // ## 为什么改成和标签框一致
            //
            // 十二改曾用 10-13 旧公式 lerp(secondaryContainer, Low, 0.25f) → #DFF3E6。
            // 那个值**彩度其实不低（0.027）、但明度 0.946 是几档里最亮的**，
            // 所以用户实拍「书籍框这个填充色太浅了」——问题在明度不在彩度。
            // 统一成标签框那档后：明度降到 0.943、与标签完全同色，
            // 页面上"书籍条 / 标签"两个可点块连成一套语汇，不再一大一小两档绿。
            //
            // ⚠️ 抽成 bookBarFillColor() 是为了让标签框和书籍框**永远同步**：
            // 以后调浓度只改这一处，不会出现"改了标签忘了书籍框"。
            //
            // 卡底（surfaceContainerLow）保持中性灰不动——那是用户 04:39 定下的；
            // 本处只是"从灰卡底上浮起一块带主题色的条"，不改卡底本身。
            color = softFillBarColor(),
            modifier = Modifier
                .fillMaxWidth()
                // 卡缘 = ListGutter 16（v3 边距统一）：与搜索框描边/列表行同线，
                // 框的从属靠框内 padding（内层 start 4）表达
                .padding(horizontal = ListGutter, vertical = 4.dp)
                // 编辑态不触发展开，避免打断改名输入
                .clickable(enabled = !editingBook) { showBookDialog = true },
        ) {
            Row(
                // start=4：外层 16（gutter）+ 内层 4 = 20dp 文字左缘（框内自理，不再对齐外部元素；
                // 旧口径「外 8+内 8=16 与搜索框对齐」随 v3 边距统一作废——框缘已与搜索框同线）
                Modifier.fillMaxWidth().padding(start = 4.dp, end = 2.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // 彩色 📖 emoji（拍板：书籍图标要彩色；推翻 09-14「入口类 emoji
                // 清零」口径——那条是通用纪律，此处是用户对书籍图标的明确偏好，偏好优先）
                Text(
                    "📖",
                    // 14sp 照 v10（bookLabel.setTextSize(14)）：18sp 的 emoji 白吃约 4dp 宽，
                    // 书名一行放不下就折第二行
                    fontSize = 14.sp,
                )
                Spacer(Modifier.width(8.dp))
                if (editingBook) {
                    // 紧凑行内编辑（二次修：去内层描边/填色——书栏卡本身已是
                    // 灰底块，里面再套一个描边输入框成「框套框」；改无框裸 BasicTextField
                    // 直躺卡上，光标即编辑态，✓✕ 收尾不变。
                    // 出口三个：✓ / ✕ / 键盘回车，空名回滚由 endBookEdit 兜底）
                    Box(Modifier.weight(1f).height(40.dp)) {
                        BasicTextField(
                            value = bookEditName,
                            onValueChange = { bookEditName = it },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodyMedium.copy(
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.onSecondaryContainer),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { endBookEdit(save = true) }),
                            modifier = Modifier.fillMaxSize().padding(horizontal = 10.dp)
                                .focusRequester(bookFocus),
                            decorationBox = { inner ->
                                Box(contentAlignment = Alignment.CenterStart) {
                                    if (bookEditName.text.isBlank()) Text(
                                        stringResource(R.string.role_book_name),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer
                                    )
                                    inner()
                                }
                            }
                        )
                    }
                    Box(
                        Modifier.size(40.dp).clip(CircleShape).clickable { endBookEdit(save = true) },
                        contentAlignment = Alignment.Center
                    ) {
                        Text("✓", color = MaterialTheme.colorScheme.onSecondaryContainer, fontWeight = FontWeight.Bold)
                    }
                    Box(
                        Modifier.size(40.dp).clip(CircleShape).clickable { endBookEdit(save = false) },
                        contentAlignment = Alignment.Center
                    ) {
                        Text("✕", color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.7f))
                    }
                } else {
                    Text(
                        currentBook,
                        // 字体与颜色照 v10 —— bookNameEditor.setTextSize(16) +
                        // Typeface.DEFAULT_BOLD + setTextColor("#333333") ⇒ 16sp 加粗深灰；
                        // 这是硬编码色（与 v10 一致），不走 colorScheme
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        color = BOOK_NAME_COLOR,
                        modifier = Modifier.weight(1f),
                    )
                    // ✎ / 管理 两个裸文本键（内边距 12/4/12/4 与 8/4/8/4、14sp）：
                    // 原先的 TextButton 自带 58dp 最小宽 + 12dp 内边距，两个键多占约 23dp
                    Text(
                        // 「编辑」→ 回 ✎（复验：汉字键「很一般」，且加粗书名字宽涨 5%、
                        // 12 字需求 192→约 202dp，汉字键比 ✎ 宽约 10dp 正好把书名挤到第二行）
                        "✎",
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier
                            .clip(AppShapes.sm)
                            .clickable {
                                bookEditName = TextFieldValue(currentBook, TextRange(currentBook.length))
                                editingBook = true
                            }
                            // 11-11 用户令「编辑键跟后面的管理键间距有点儿宽」：
                            // 12dp → 8dp，与右侧「管理」的 8dp 对称（两键视觉同重）
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                    // 11-11 用户令：两键之间原为「✎内衬12 + Spacer10 + 管理内衬8 = 30dp」，
                    // 中间那个纯 Spacer 占 10dp 是主要空隙来源。收到 6dp 后合计 22dp：
                    // 不再明显发空，同时守住点区（✎ 点区仍有字形 + 左右各 8dp）。
                    // ⚠️ 「管理」的 8dp 内衬不动——它字形比 ✎ 宽，视觉本就需要多留一点。
                    Spacer(Modifier.width(6.dp))
                    Text(
                        // 去「▾」前缀：箭头语义是「就地展开」，而本键打开的是书籍列表
                        // 弹窗；且整条卡片本身可点、入口相同，箭头无信息增量，还白占约 12dp 宽
                        stringResource(R.string.role_book_manage),
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier
                            .clip(AppShapes.sm)
                            .clickable { showBookDialog = true }
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }
        }
        // ===== 角色区头（精简：删「👤 角色列表:」前缀——搜索框 hint 自说明，
        //      搜索框（12dp圆角、hint自带🔍、无放大镜图标）占满整行，
        //      全选=文字键嵌搜索框右端，选中态红色显「取消全选」）=====
        Row(
            Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val allSelected = markedIdx.containsAll(selectableIdentities) && selectableIdentities.isNotEmpty()
            // 紧凑搜索框（OutlinedTextField 最小高 56dp 偏高）——
            // Surface+BasicTextField 手搓 44dp，外观保持 12dp 圆角描边；hint 手绘、光标主色
            Surface(
                shape = AppShapes.lg,
                color = Color.Transparent,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                // 左右各 8 + 外层行 padding 8 ⇒ 框缘 16，与书籍卡 / 列表行 / 提示行同线。
                // 原只有 start=8：框右缘落在 8、比书籍卡（16）右凸 8dp，整页两套右缘（10-04 用户实机指出）
                modifier = Modifier.weight(1f).padding(start = 8.dp, end = 8.dp).height(44.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    BasicTextField(
                        value = keyword,
                        onValueChange = { keyword = it },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(
                            color = MaterialTheme.colorScheme.onSurface
                        ),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        modifier = Modifier.weight(1f).padding(start = 12.dp),
                        decorationBox = { inner ->
                            Box {
                                if (keyword.isBlank()) Text(
                                    stringResource(R.string.role_search_hint),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                inner()
                            }
                        }
                    )
                    // 方案A 文字键（用户 09-14 定）：无框无底、主色文字——原「填色+描边」
                    // 双重强调是全页唯一彩色填充控件，与「填色=区块/状态」全局语汇冲突；
                    // 选中态=红色「取消全选」，警示语义保留（与模型拉取弹窗 TextButton 同款）；
                    // 关涟漪防高亮叠在搜索框描边内显得脏（同名字列口径）
                    Text(
                        stringResource(
                            if (allSelected) R.string.role_select_all_cancel
                            else R.string.role_list_select_all
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = if (allSelected) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                            ) {
                                markedIdx = if (allSelected) emptySet() else selectableIdentities
                            }
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
            }
        }
        // 操作提示行（10-08 用户令：框下文字要缩进一档——它是搜索框的附属说明，
        // 跟框内文字（框缘 16 + start 12 = 28）同线，不再与列表行齐 16）
        Text(
            stringResource(R.string.role_hint_line),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            modifier = Modifier.padding(
                start = ListGutter + 12.dp, end = ListGutter, top = 2.dp, bottom = 2.dp
            )
        )

        // ===== 平铺角色列表（完全展开）=====
        LazyColumn(
            Modifier.weight(1f),
            state = listState,
            // 左右基准线 16（v3 边距统一，M3 gutter）：行内水平 padding 归零后，
            // 圆点/文字/选中块直接落这条线，与搜索框描边（16）、书籍卡缘（16）同线
            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                start = ListGutter, end = ListGutter, top = 2.dp, bottom = bottomPadding + 96.dp
            )
        ) {
            if (filtered.isEmpty()) {
                item {
                    Text(
                        stringResource(R.string.role_list_empty),
                        // 空状态字号缩小一档（bodyLarge 16sp → bodyMedium 14sp），
                        // 文案已精简为「暂无角色，朗读后自动生成」
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(24.dp).fillMaxWidth(),
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    )
                }
            }
            filtered.forEach { (idx, rec, identity) ->
                // 行 key 用下标：同名两条记录（合并产物 / 框架回写）不会再撞 key（旧版 name+voice 撞了会崩）
                val key = "row_$idx"
                item(key = key) {
                    // 发音人配置项（试听/⋮删除配置项的锚点）：按 rec.voice 查启用配置，
                    // 查不到（失效标签）时 ▶/⋮ 相应禁用——▶ 照旧显示但点了无效，
                    // ⋮ 删除项置灰（deleteEnabled=false，与换声弹窗顶部菜单同口径）
                    //
                    // 12-21 滚动卡顿修：这里原来是 `remember(rec.voice, version) { dbm.systemTtsV2
                    // .allEnabled.firstOrNull { ... } }`——查表动作被写在组合体里，而 LazyColumn
                    // 的行**滑出视口就 dispose、滑回重新组合**，于是上下滑动期间主线程被反复
                    // 拉去做全表查询（1800+ 条配置，每条都要反序列化 config JSON）。remember 的
                    // key（rec.voice/version）跨行滑入滑出并不保值，挡不住这个开销。
                    // 现改为查加载链预先建好的 anchorByTag（见其声明处注），行内只剩一次 map 取值。
                    val anchorEntity = anchorByTag[rec.voice]
                    // 插件名（注释行缀尾；11-10 改按显示宽度 8 = 中文4字/英文8字母，与日志插件牌同口径）
                    // 注意：config 静态类型是 IConfiguration（无 source 字段），
                    // 必须先 as? TtsConfigurationDTO 才能取 source（CI 实锤 :538 Unresolved 'source'）
                    // 同样改为查预建表（原写法每行一次 getMetaByPluginId DB 往返 = N+1）。
                    val pluginNameShort = (anchorEntity?.config as? TtsConfigurationDTO)
                        ?.source?.let { it as? PluginTtsSource }
                        ?.let { pluginNameById[it.pluginId] }
                    RoleRow(
                        rec = rec,
                        voiceName = rec.voiceName.ifBlank { voiceTagText(rec.voice, voiceNames) },
                        displayName = voiceNames[rec.voice],
                        pluginName = pluginNameShort,
                        hasAnchor = anchorEntity != null,
                        marks = marks[rec.voice].orEmpty(),
                        marked = identity in markedIdx,
                        onNameClick = { toggleMark(identity) },
                        onNameLongClick = { menuFor = identity to rec },
                        onTagClick = { pickerFor = rec },
                        onReassign = {
                            scope.launch {
                                val newVoice = withIO {
                                    // 当前启用标签集合（与换声弹窗候选池同口径：只认启用配置）
                                    val enabledTags = dbm.systemTtsV2.allEnabled.mapNotNull { item ->
                                        (item.config as? TtsConfigurationDTO)?.speechRule?.tag
                                            ?.takeIf { it.isNotEmpty() }
                                    }.toSet()
                                    // ⚠️ 11-19 按**身份**定位，不按 idx：冻结显示顺序后
                                    // 显示下标 ≠ 文件下标，按下标会改到别的角色
                                    //（用户实报「长按楠楠的标签，提示说楠楠换了，实际改的是熊熊」）
                                    CharacterRecordsFile.rerollVoice(
                                        tagRuleId, identity.name, identity.voice, enabledTags
                                    )
                                }
                                if (newVoice != null) {
                                    toast(R.string.role_reassign_ok, rec.name, newVoice)
                                    reload()
                                } else {
                                    toast(R.string.role_reassign_none)
                                }
                            }
                        },
                        // ▶ 试听（与换声弹窗顶部试听同链）：TaggedTtsPreviewPlayer 全局单实例，
                        // 同一时刻只有一个试听；再点=停。实体=该角色绑定的启用配置项。
                        onPreview = {
                            val entity = anchorEntity
                            if (entity != null) {
                                if (previewingIdx == idx && previewState != PreviewState.IDLE) {
                                    TaggedTtsPreviewPlayer.stop()
                                    previewingIdx = null
                                } else {
                                    previewingIdx = idx
                                    // 点击即置「合成中」（v10 口径）：不等 play() 异步置位
                                    TaggedTtsPreviewPlayer.markSynthesizing()
                                    scope.launch {
                                        TaggedTtsPreviewPlayer.play(
                                            context, entity, "你好，这是试听语音。"
                                        )
                                    }
                                }
                            }
                        },
                        previewActive = previewingIdx == idx && previewState != PreviewState.IDLE,
                        previewSynthesizing = previewingIdx == idx &&
                            previewState == PreviewState.SYNTHESIZING,
                        // 标记 toggle（QQ 式取消）：文件通道无观察者，靠 marksVersion 刷新
                        onToggleMark = { mark ->
                            scope.launch {
                                if (VoiceMarksFile.toggle(tagRuleId, rec.voice, mark)) {
                                    marks = VoiceMarksFile.readAll(tagRuleId)
                                }
                            }
                        },
                        // ⋮ → 删除配置项：复用换声弹窗同款删除链（确认弹窗 + 联动重分配）
                        onDeleteConfig = {
                            anchorEntity?.let { deleteConfigTarget = it }
                        },
                    )
                    // 11-11 用户令（方案 A）：「这个分隔线是不是有点太明显了」——40% → 25%。
                    // 40% 在浅绿页底上是肉眼可辨的一条实线，列表被切得很碎、显紧；
                    // 25% 落到近 #EDF1EC，只当"块与块的边界"，不再抢行内容。
                    // ⚠️ 别再往 0 调成隐形：这里没有卡片底色，纯靠留白分块时密排会串行。
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f)
                    )
                }
            }
            // 「+ 添加角色」行（照插件：列表下方）
            item(key = "add_row") {
                // 照插件 addCharacterRow：低调灰色小字（12sp #9E9E9E 居中），刻意不抢眼
                Text(
                    stringResource(R.string.role_add_character),
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                    color = Color(0xFF9E9E9E),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { addingChar = true }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
            }
        }
    }

    // ===== 换声（发音人标签框点击，与日志弹窗同款）=====
    pickerFor?.let { rec ->
        VoicePickerDialog(
            anchorConfigId = null,
            anchorTag = rec.voice,
            bindingKey = rec.name,
            titleBadge = rec.name,
            onChanged = { _, _ -> reload() },
            onDismissRequest = { pickerFor = null },
        )
    }
    // ===== 插件音色选择（11-17 支线）=====
    pluginVoiceFor?.let { rec ->
        val pid = tagPlugins[rec.voice]
        if (pid != null) {
            PluginVoicePickerDialog(
                context = context,
                pluginId = pid,
                locale = "zh",
                roleName = rec.name,
                currentVoiceId = rec.voice,
                onPick = { id, name ->
                    pluginVoiceFor = null
                    scope.launch {
                        val ok = withIO { CharacterRecordsFile.rebindPluginVoice(tagRuleId, rec.name, id, name) }
                        toast(if (ok) R.string.role_list_voice_picked else R.string.role_list_failed)
                        if (ok) reload()
                    }
                },
                onDismissRequest = { pluginVoiceFor = null },
            )
        }
    }
    // ===== ⋮ → 删除配置项（11-08 角色行菜单）：确认弹窗+删除链照换声弹窗
    // deleteConfirmTarget / deletePreviewedConfig 一字抄（VoicePickerDialog.kt:1679/425）——
    // ①删配置项+清失效引擎缓存 ②标签删空才从池子移除 ③删空立即给受影响角色重分配；
    // 本页无 anchorVersion/dataVersion 机制，落库后 reload() 重读全部文件即同步
    deleteConfigTarget?.let { delTarget ->
        val delDto = delTarget.config as? TtsConfigurationDTO
        val delTag = delDto?.speechRule?.tag.orEmpty()
        val tagRuleIdDel = SpeechRuleIds.RULE_ID
        val tagLabel = voiceNames[delTag]
        val tagShown = tagLabel?.ifBlank { null } ?: delTag
        val assigned = remember(delTarget.id) {
            CharacterRecordsFile.readVoiceOwnerMap(tagRuleIdDel)[delTag]
                .orEmpty().isNotEmpty()
        }
        AlertDialog(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            onDismissRequest = { deleteConfigTarget = null },
            title = { Text(stringResource(R.string.role_voice_del_title)) },
            text = {
                Text(
                    stringResource(R.string.role_voice_del_msg_title, tagShown, delTarget.displayName) +
                        "\n\n" +
                        stringResource(
                            if (assigned) R.string.role_voice_del_msg_used
                            else R.string.role_voice_del_msg_unused
                        ),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    deleteConfigTarget = null
                    scope.launch {
                        var reassignedCount = 0
                        val removed = withIO {
                            dbm.systemTtsV2.delete(delTarget)
                            // delDto 非空才清引擎缓存（removeEngine 不收可空）；
                            // config 非 TtsConfigurationDTO 的极端条目无需清（无引擎实例）
                            (delDto?.source)?.let { src ->
                                runCatching { CachedEngineManager.removeEngine(src) }
                            }
                            val stillEnabled = dbm.systemTtsV2.allEnabled.any { item ->
                                val d = item.config as? TtsConfigurationDTO ?: return@any false
                                d.speechRule.tag == delTag
                            }
                            if (!stillEnabled && delTag.isNotBlank()) {
                                CharacterRecordsFile.removeFromPool(tagRuleIdDel, delTag)
                                val enabledTags = dbm.systemTtsV2.allEnabled.mapNotNull { item ->
                                    (item.config as? TtsConfigurationDTO)?.speechRule?.tag
                                        ?.takeIf { it.isNotEmpty() }
                                }.toSet()
                                reassignedCount = CharacterRecordsFile.reassignVoicesForTag(
                                    tagRuleIdDel, delTag, enabledTags
                                )
                            }
                            true
                        }
                        SystemTtsService.notifyUpdateConfig()
                        // toast 按文案实际占位符个数传参（getString 多余 vararg 不报错但不严谨）：
                        // reassigned 文案要 2 参（名+数）、deleted 文案只收 1 参（名）
                        if (removed) {
                            if (reassignedCount > 0) {
                                toast(R.string.role_voice_del_reassigned, delTarget.displayName, reassignedCount)
                            } else {
                                toast(R.string.role_voice_del_toast, delTarget.displayName)
                            }
                        }
                        // 被删的恰是本行绑定：失效态立刻反映（voiceNames 重读后查不到配置 → ⚠）
                        reload()
                    }
                }) { Text(stringResource(R.string.role_voice_del_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { deleteConfigTarget = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
    // ===== 合并+选择发音人：目标=长按角色，选完发音人后把其余标记角色并入 =====
    mergeVoiceTarget?.let { target ->
        val others = markedIdx.map { it.name }.filter { it != target }.toSet()
        VoicePickerDialog(
            anchorConfigId = null,
            anchorTag = records.firstOrNull { it.name == target }?.voice.orEmpty(),
            bindingKey = target,
            titleBadge = target,
            onChanged = { _, _ ->
                scope.launch {
                    val n = withIO { CharacterRecordsFile.mergeCharacters(tagRuleId, target, others) }
                    toast(if (n > 0) R.string.role_list_merge_toast else R.string.role_list_failed, n)
                    markedIdx = emptySet()
                    reload()
                }
            },
            onDismissRequest = { mergeVoiceTarget = null },
        )
    }

    // ===== 长按操作菜单（照插件 showFirstDialog 动态项）=====
    menuFor?.let { (identity, rec) ->
        val markCount = markedIdx.size + if (identity in markedIdx) 0 else 1
        val hasMerged = CharacterRecordsFile.splitAliases(rec.aliases)
            .any { it.trim() != rec.name.trim() }
        AlertDialog(
            containerColor = androidx.compose.material3.MaterialTheme.colorScheme.surfaceContainerLow,
            onDismissRequest = { menuFor = null },
            title = { Text(stringResource(R.string.role_menu_title)) },
            text = {
                Column {
                    if (markCount >= 2) {
                        MenuActionRow(stringResource(R.string.role_menu_merge_follow), "👥") {
                            menuFor = null
                            mergeFollowFor = (markedIdx + identity).map { it.name }
                        }
                        MenuActionRow(stringResource(R.string.role_menu_merge_voice), "🤝") {
                            menuFor = null
                            markedIdx = markedIdx + identity
                            mergeVoiceTarget = rec.name
                        }
                    }
                    if (hasMerged) {
                        MenuActionRow(stringResource(R.string.role_menu_release), "🔓") {
                            menuFor = null
                            releaseForIdentity = identity
                        }
                    }
                    if (markCount < 2) {
                        MenuActionRow(stringResource(R.string.role_list_menu_rename), "✏️") {
                            menuFor = null
                            editFor = identity to rec
                        }
                    }
                    // 仅 Fish 支线规则下出现（11-17 用户令「以前的尽量不要改」）：
                    // 其他规则（mingwuyan 等）的角色菜单保持原样，一个字节都不变。
                    if (tagPlugins[rec.voice] != null && SpeechRuleIds.RULE_ID == SpeechRuleIds.FISH_BRANCH_RULE_ID) {
                        MenuActionRow("选插件音色", "🎛️") {
                            menuFor = null
                            pluginVoiceFor = rec
                        }
                    }
                    MenuActionRow(stringResource(R.string.role_list_menu_delete), "🗑️") {
                        menuFor = null
                        deleteIdx = markedIdx + identity
                    }
                    MenuActionRow(stringResource(R.string.role_list_menu_set_main), "⭐") {
                        menuFor = null
                        scope.launch {
                            // ⚠️ 11-19 按**身份**定位，不按 idx：冻结显示顺序后显示下标 ≠
                            // 文件下标，按下标会把别人设成主角（同长按换声那个坑）
                            val ok = withIO {
                                CharacterRecordsFile.setMainCharacterAt(
                                    tagRuleId, identity.name, identity.voice
                                )
                            }
                            toast(
                                if (ok) R.string.role_list_set_main_toast else R.string.role_list_failed,
                                rec.name
                            )
                            if (ok) reload()
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { menuFor = null }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }
    // ===== 合并+跟随角色：在标记里选目标 =====
    mergeFollowFor?.let { candidates ->
        AlertDialog(
            containerColor = androidx.compose.material3.MaterialTheme.colorScheme.surfaceContainerLow,
            onDismissRequest = { mergeFollowFor = null },
            title = { Text(stringResource(R.string.role_merge_follow_title)) },
            text = {
                Column {
                    candidates.forEach { name ->
                        MenuActionRow(name) {
                            mergeFollowFor = null
                            val others = candidates.filter { it != name }.toSet()
                            scope.launch {
                                val n = withIO { CharacterRecordsFile.mergeCharacters(tagRuleId, name, others) }
                                toast(if (n > 0) R.string.role_list_merge_toast else R.string.role_list_failed, n)
                                markedIdx = emptySet()
                                reload()
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { mergeFollowFor = null }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }

    // ===== 释放/删除已合并角色（照插件：名字列表逐行 释放并固定/删除）=====
    // 存**身份**（名字+标签+同名序号）而不是下标或记录快照：
    //   · 记录快照不行——一个别名被释放后（尤其释放的正是主名，aliases 首个顶上），
    //     同一个弹窗里接着释放第二个时，旧快照的 ownerName 会匹配不上原角色；
    //   · 下标也不行——11-19 冻结显示顺序后显示下标 ≠ 文件下标（见 frozenOrder 勘误），
    //     会释放到别的角色身上。
    // 身份每帧按名字重新定位，连续释放才对得上。
    releaseForIdentity?.let { ident ->
        // 按身份在**当前显示列表**里取最新记录（reload 后记录对象会换新，不能缓存快照）
        records.firstOrNull { rec ->
            identityOf(rec).name == ident.name && identityOf(rec).voice == ident.voice
        }?.let { rec ->
            ReleaseDialog(
                rec = rec,
                onDismiss = { releaseForIdentity = null },
                onFix = { owner, name ->
                    releaseTargetFor = owner to name
                },
                onDelete = { owner, name ->
                    scope.launch {
                        val ok = withIO { CharacterRecordsFile.removeNameFromRecord(tagRuleId, owner, name) }
                        toast(if (ok) R.string.role_list_delete_toast else R.string.role_list_failed, 1)
                        if (ok) reload()
                    }
                },
            )
        }
    }
    // 释放并固定 → 直接开换声弹窗（这一步本质＝「解绑别名 + 另立门户换发音人」，
    // 先选一个关键词、再拿关键词当发音人是多余一跳）。落库仍走 releaseAndFix，其余链路
    // （候选 / 试听 / 确认键 / Toast）与「+ 添加角色」完全同源——只有一处实现。
    // 顺带修正口径：原先写进 voice 的是裸关键词（「女青年」），现在是 tag id（「女青年01」），
    // 与本 App「voice=tag id」的数据链一致——旧写法朗读时根本匹配不上发音人。
    // 锚点（11-08 用户令「分类跟随之前」）：换声弹窗的分类下拉默认选中锚点 tag 的分类，
    // 旧写法抓「第一条有声音的记录」当锚点 → 释放后分类落在别人头上，每次手动切。
    // 改为取**被释放名字所属记录**的 voice 当锚点：从哪个分类释放的，就停在哪个分类。
    // 记录按名字匹配（主名或别名）；voice 空白才回落池子首个（与添加角色同兜底）。
    releaseTargetFor?.let { (owner, name) ->
        val ownerTag = records.firstOrNull { rec ->
            rec.name == name || CharacterRecordsFile.splitAliases(rec.aliases).contains(name)
        }?.voice.takeUnless { it.isNullOrBlank() }
        val anchorTag = ownerTag
            ?: records.firstOrNull { it.voice.isNotBlank() }?.voice
            // 28 改（同 27 改口径）：锚点兜底优先取**启用配置**的首个标签，
            // 池文件只在启用配置为空时兜底。
            // 原因：fayinren.json 由规则脚本运行时生成，可能过时/为空（规则版本未同步、
            // saveVoicesToFile 关闭、duihua 解析失败）；拿它当锚点会得到一个已停用的标签，
            // 弹窗初始显示名查不到、参数基准也不对。启用配置是用户真实配过的，必定有效。
            ?: dbm.systemTtsV2.allEnabled.firstOrNull()
                ?.let { (it.config as? TtsConfigurationDTO)?.speechRule?.tag }
                ?.takeIf { it.isNotEmpty() }
            ?: CharacterRecordsFile.readVoicePool(tagRuleId).firstOrNull().orEmpty()
        VoicePickerDialog(
            anchorConfigId = null,
            anchorTag = anchorTag,
            bindingKey = "",
            titleBadge = "",
            createIfMissing = true,
            releaseOwnerName = owner,
            releaseName = name,
            onChanged = { _, _ -> reload() },
            onDismissRequest = { releaseTargetFor = null },
        )
    }

    // ===== 修改角色名（多行名称编辑器：主名+别名）=====
    editFor?.let { (identity, rec) ->
        EditNamesDialog(
            initialNames = listOf(rec.name) + CharacterRecordsFile.splitAliases(rec.aliases).filter { it != rec.name },
            onDismiss = { editFor = null },
            onConfirm = { names ->
                scope.launch {
                    // ⚠️ 11-19 按**身份**定位，不按 idx（冻结显示顺序后下标 ≠ 文件下标，
                    // 按下标会改到别的角色的名字）
                    val ok = withIO {
                        CharacterRecordsFile.editCharacterNames(tagRuleId, identity, names)
                    }
                    toast(if (ok) R.string.role_list_rename_toast else R.string.role_list_failed)
                    editFor = null
                    if (ok) reload()
                }
            }
        )
    }

    // ===== 删除角色（单/多共用，对全部标记生效）=====
    deleteIdx?.let { targets ->
        // 名字只用于弹窗文案（预览将删谁）；真正删除按身份定位
        val names = targets.map { it.name }
        AlertDialog(
            containerColor = androidx.compose.material3.MaterialTheme.colorScheme.surfaceContainerLow,
            onDismissRequest = { deleteIdx = null },
            title = { Text(stringResource(R.string.role_list_delete_title)) },
            text = { Text(stringResource(R.string.role_list_delete_text, names.size, names.take(5).joinToString("、"))) },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        // ⚠️ 11-19 按**身份**删：同名不同标签能各删各的，同名同标签靠 ordinal 区分。
                        // 旧版按文件下标删——冻结显示顺序后显示下标 ≠ 文件下标，会删错人。
                        val n = withIO { CharacterRecordsFile.deleteRecordsBy(tagRuleId, targets.toList()) }
                        toast(if (n > 0) R.string.role_list_delete_toast else R.string.role_list_failed, n)
                        deleteIdx = null
                        markedIdx = emptySet()
                        if (n > 0) reload()
                    }
                }) { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { deleteIdx = null }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }

    // ===== 添加角色（终版）：直接开绑定类换声弹窗，角色名在弹窗顶部填写，
    // 选好发音人确认即建记录（voice=tag id）——锚点只需有效（参数/显示基准）：
    // 优先取现有角色的绑定标签，无记录回落池子首个；候选列表=池子∩启用标签，与锚点无关 =====
    if (addingChar) {
        val anchorTag = records.firstOrNull { it.voice.isNotBlank() }?.voice
            // 28 改（同 27 改口径）：锚点兜底优先取**启用配置**的首个标签，
            // 池文件只在启用配置为空时兜底。
            // 原因：fayinren.json 由规则脚本运行时生成，可能过时/为空（规则版本未同步、
            // saveVoicesToFile 关闭、duihua 解析失败）；拿它当锚点会得到一个已停用的标签，
            // 弹窗初始显示名查不到、参数基准也不对。启用配置是用户真实配过的，必定有效。
            ?: dbm.systemTtsV2.allEnabled.firstOrNull()
                ?.let { (it.config as? TtsConfigurationDTO)?.speechRule?.tag }
                ?.takeIf { it.isNotEmpty() }
            ?: CharacterRecordsFile.readVoicePool(tagRuleId).firstOrNull().orEmpty()
        VoicePickerDialog(
            anchorConfigId = null,
            anchorTag = anchorTag,
            bindingKey = "",
            titleBadge = "",
            createIfMissing = true,
            onChanged = { _, _ -> reload() },
            onDismissRequest = { addingChar = false },
        )
    }

    // ===== 书籍管理弹窗（切换/✕删除/新增/多选删除）=====
    if (showBookDialog) {
        BookManagerDialog(
            tagRuleId = tagRuleId,
            onDismiss = { showBookDialog = false },
            onSwitched = { reload() },
        )
    }
    // 修改书名：已改为书籍栏 ✎ 行内编辑（照插件），弹窗通道退役
}

/**
 * 菜单动作行（emoji + 文字；0919 用户拍板：彩色圆点→矢量图标→emoji 终稿——emoji 自带彩色、
 * 表意直白，比单色矢量图标更有辨识度）：合并跟随 👥 / 合并音色 🎭 / 释放 ✂️ /
 * 修改角色名 ✏️ / 删除角色 🗑️ / 设为主角 ⭐。
 * 字号 bodyLarge 16sp（0919 用户反馈偏小，推翻 0911 对齐 14sp 旧口径——以用户最新体感为准）。
 * emoji 传 null = 纯文字（合并跟随的候选名单行用）。
 */
@Composable
private fun MenuActionRow(
    text: String,
    emoji: String? = null,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (emoji != null) {
            Text(emoji, fontSize = 18.sp)
            Spacer(Modifier.width(12.dp))
        }
        Text(text, style = MaterialTheme.typography.bodyLarge)
    }
}

/**
 * 发音人标签有效性（11-08 重构）：tag 在启用配置里能查到显示名=有效；查不到=null
 * （RoleRow 标签框回落 tag + 红 ⚠）。旧「tag+显示名连写 + 15 字预算预切」整链退役——
 * 11-08 重构后标签框只放分类 tag（用户令），显示名沉到注释行、按实际框宽 Ellipsis。
 */
private fun voiceTagText(tag: String, nameMap: Map<String, String>): String? =
    nameMap[tag]

/**
 * 角色行（11-08 重构定稿）：
 * 左名字列竖排（主名第一行，别名从第二行起各占一行，每行=性别圆点+名称；
 * 👑 只在**主名行**且该角色是主角时追加，见下方 `idx == 0 && isProtagonist`）；
 * 右侧两行：
 *   第一行=发音人标签框（只放**分类 tag**如「女青年01」，点=换声、长按=随机换声）
 *     + ▶ 试听（▶/…/■ 三态，TaggedTtsPreviewPlayer 全局单实例）
 *     + ⋮ 菜单（❤️🚶😈 标记 toggle + 删除配置项，11-10 起复用 VoiceOverflowMenu）；
 *   第二行=注释行：displayName（查不到=tag+⚠）·插件名（前4字）在左，
 *     已点亮标记 chip 钉**行尾**（点击即取消——QQ 式；11-08 用户令：
 *     chip 不够宽时削的是 displayName 字数，chip 永不被挤掉、更不竖排）。
 * 点击范围（11-08 用户令）：除标签框/▶/⋮ 各自吃掉点击外，**整行其余任何区域**
 * 点击=选中角色、长按=操作菜单。
 */

/**
 * 角色标签框的文字色 = **与左侧角色名同一个颜色**（onSurface）。
 *
 * ## 11-10 二十二改（用户令「发音人列表显示名的颜色改成跟角色名一样的颜色就行」）
 *
 * 改为与角色名同色后，一屏里「角色名 + 它的发音人标签」是一组同色文字，
 * 读起来是"这个人叫什么 / 用什么声音"，不再靠色相暗示层级。
 *
 * ## 沿革（别再往回改）
 *
 * 10-13：绿底绿字（secondaryContainer 底 + primary 字）。
 * 11-10 五改：浅胶囊形态，给绿色主题单配深绿 #0A6E3B。
 * 11-10 六改：撤销 #0A6E3B，四套主题一律 primary（用户「发音人标签的绿改成和
 *   主题这个绿一样」）。
 * 11-10 二十一改：改 onSecondaryContainer（用户「显示名标签的颜色不能是主题色」）
 *   —— 绿色 #0D1F13 / 紫色 #3B2B55 / 蓝色 #24335C / 黑色 #33353A，
 *   带各自色相，但仍是"彩色字"。
 * 11-10 二十二改：**改为 onSurface，与角色名完全同色**（用户令）。
 *   绿色 #191C19 / 紫色 #26242C / 蓝色 #21252F / 黑色 #23252A —— 都是近黑的中性深色。
 *
 * ⚠️ 别再改回 primary 或 onSecondaryContainer。
 */
@Composable
private fun tagTextColor(): Color = MaterialTheme.colorScheme.onSurface

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun RoleRow(
    rec: CharacterRecordsFile.RoleRecord,
    voiceName: String?,
    displayName: String?,
    pluginName: String?,
    hasAnchor: Boolean,
    marks: List<String>,
    marked: Boolean,
    onNameClick: () -> Unit,
    onNameLongClick: () -> Unit,
    onTagClick: () -> Unit,
    onReassign: () -> Unit,
    onPreview: () -> Unit,
    previewActive: Boolean,
    previewSynthesizing: Boolean,
    onToggleMark: (String) -> Unit,
    onDeleteConfig: () -> Unit,
) {
    val isProtagonist = rec.isMain
    // 名字列竖排的全部名称（照 v9：第一行主名，别名从第二行起各占一行）
    val nameList = (listOf(rec.name) + CharacterRecordsFile.splitAliases(rec.aliases))
        .distinctBy { it.trim() }
    // 名字列封顶半屏（沿 10-14 定稿）；右侧两行吃剩余
    val halfRow = ((LocalConfiguration.current.screenWidthDp - 2 * ListGutter.value) / 2).dp
    // 单名对齐（用户 11-11）：「角色名中线要对齐右侧**第一行**的中线」，不是整块行居中。
    // 两侧高度都由常量给出，同一个口径：
    //   右列第一行 = FIRST_ROW_HEIGHT（26dp，见下方 Row 的 heightIn）
    //   左列名字行 = NAME_ROW_HEIGHT（26dp，见名字 Row 的 heightIn）
    // 因此：单名中线重合（都是 13dp）、多别名行距也一致（都是 26dp）——
    // 不靠 height + offset 凑数字（字号放大时那种做法会把字压出框外）。
    // ▶ 三态色（与换声弹窗 previewLabelColor 同源）：空闲=主色 / 合成中=琥珀 / 播放中=红
    val previewColor = when {
        !previewActive -> MaterialTheme.colorScheme.primary
        previewSynthesizing -> Color(0xFFFF6F00)
        else -> Color(0xFFF44336)
    }
    // 已点亮标记 chip（固定顺序，每枚一个 chip；未点亮不渲染）
    val litMarks = VoiceMarksFile.MARK_ITEMS.filter { it.first in marks }
    Surface(
        // 选中态（用户 09-14 二次修）：整行染色保留，但加 12dp 圆角、
        // 色阶从 surfaceContainerHighest 降到 surfaceContainerHigh 浅一档——
        // 原先是「一整块直角淡紫」很丑；行内容 padding 不变，选中不跳位
        shape = AppShapes.lg,
        color = if (marked) MaterialTheme.colorScheme.surfaceContainerHigh
        else Color.Transparent,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            // 纵向 10dp 保留（行高 ≥44dp 保证点击区域）。
            // 整行点击=选中/长按菜单（11-08 用户令「除标签外都能选中」）：
            // 关涟漪防与选中底色叠成第二块灰（名字列旧口径同款）；标签框/▶/⋮
            // 各自的 handler 挂在内层组件上，点击时内层优先消费、不会冒泡到这
            Modifier.fillMaxWidth()
                .combinedClickable(
                    onClick = onNameClick,
                    onLongClick = onNameLongClick,
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() },
                )
                // 11-11 用户令（方案 A）：「整体没那么宽松」——行上下留白 10 → 14dp。
                // ⚠️ 这只让行更好喘气；单名行「名字下方比上方空」是结构性的
                //    （名字只占第一行 26dp、下面还压着第二行 24dp），与 padding 无关。
                .padding(vertical = 14.dp),
            // 11-11 用户令终稿「居中对齐」：外层 Row 用 CenterVertically，
            // 左列名字块在右侧两行的高度内垂直居中（多别名）。
            //
            // ## 右列两行高度（11-11 用 26dp 第一行 / 24dp ⋮ 盒后）
            //   第一行 = 26dp（标签框 22 + 上下各 2dp 余量，与第二行的 ⋮ 同余量），中线 13dp
            //   间隔   = 1dp
            //   第二行 = max(文字 16dp, ⋮ 盒 24dp) = 24dp
            //   ⇒ 右列总高 51dp、行距 26dp；左列名字行同取 26dp（NAME_ROW_HEIGHT），
            //     行距也是 26dp，多别名整块居中。
            //
            // 单名（用户 11-11「角色名中线要对齐右侧第一行的中线」）：外层 Top，
            // 名字行 heightIn(min = 第一行高) 并在其中垂直居中 ⇒ 中线重合
            //（26dp → 13dp，见 NAME_ROW_HEIGHT / FIRST_ROW_HEIGHT）。
            // 多别名：CenterVertically，整块在 51dp 里居中。
            // ⚠️ 为什么不能一直用 Top：多别名时左列会从顶上开始排，
            //    与右侧两行整体错开（历史踩过，注释见上）。
            // ⚠️ 沿革：曾按「右列中心差 21dp」把行高压到 21sp，那是错的前提
            //    （右列中心差随 ⋮ 盒/内衬漂移，左列被动跟变）——已在 11-11 废弃。
            verticalAlignment = if (nameList.size == 1) Alignment.Top else Alignment.CenterVertically
        ) {
            // 名字列：照 v9 排布（主名第一行，别名逐个竖排，每行带性别色圆点）
            Column(
                // 11-11：撤掉 heightIn(min = 44.dp)。它把左列撑到 44dp，导致单名时名字
                // 贴在 44dp 的顶部、居不中（外层 CenterVertically 也救不回来，因为列本身已 44dp）。
                // 现在高度由内容决定（1 名 22dp / 2 名 44dp / 3 名 66dp），行高由下面的
                // lineHeight = 22.dp 控制，外层 Row 负责整体居中。
                Modifier
                    .widthIn(max = halfRow)
                    // 单名：先 wrapContentHeight 让 Column 不被外层 Row 拉伸到右列总高，
                    // 高度再交给里面名字行的 heightIn(min = NAME_ROW_HEIGHT) —— 两边等高，
                    // 名字行内 CenterVertically 后中线重合（26dp 盒 → 13dp = 第一行中线）。
                    .then(
                        if (nameList.size == 1) Modifier
                            .wrapContentHeight(Alignment.Top) else Modifier
                    ),
                // 单名/多别名都 Top：单名的对位由名字行的 heightIn 下限 + 行内居中完成；
                // 多别名各行依次排下，整块由外层 CenterVertically 居中。
                verticalArrangement = Arrangement.Top,
            ) {
                nameList.forEachIndexed { idx, name ->
                    // 圆点用 CenterVertically 跟行中线（原来写死 top=9dp，行高变了会偏）。
                    // 单名对位：本行 heightIn(min = 右列第一行高)，字形在其中垂直居中，
                    // 中线与右侧第一行（标签框/▶）重合；多别名不设下限。
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        // 行高一律 NAME_ROW_HEIGHT（26dp）：单名靠它与右列第一行等高
                        //（中线重合），多别名靠它与右列行距 26dp 对齐——
                        // 用户 11-11「角色名之间的间距比右侧窄」就是这里少 2dp。
                        // 文字在行内 CenterVertically，字形自己仍只占 24sp 的行框。
                        modifier = Modifier.heightIn(min = NAME_ROW_HEIGHT),
                    ) {
                        Spacer(
                            Modifier
                                .padding(start = 4.dp)
                                .size(6.dp)
                                .background(genderDotColor(rec.voice), CircleShape)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = buildString {
                                append(name)
                                if (idx == 0 && isProtagonist) append(" 👑")
                            },
                            // 11-11 用户令：行高 **24sp**（原话「上个问题改为24sp」）。
                            //
                            // ## 不再把行高绑到「右列中心差」上（推翻此前 21sp 的前提）
                            // 沿革：左列行高最初 22sp（bodyLarge 默认 24sp 压下来的）→
                            // 0303d377 被当纯文字行压到 **16sp** → 之后我一路按
                            // 「= 右列两行中心差」在 20/21sp 之间微调。
                            // 这是**错的前提**：右列中心差会随 ⋮ 盒、标签框内衬变化而变，
                            // 左列就被动跟着变，最后比最初的 22sp 还小；
                            // 而左列是 16sp 的字，配 21sp 本就偏紧（用户全程觉得「左侧行间距小」）。
                            // 正解：左列按自己的字号定舒服的行高（16sp 字配 24sp 是正文常规比例），
                            // 右列去匹配它，而不是反过来。
                            //
                            // ## 对齐关系
                            // 单名：外层 Top + 本行 heightIn(min = 右列第一行高)，中线重合。
                            // 多别名：不逐行对齐，整块在右侧两行里垂直居中。
                            // ⚠️ 日后若要恢复逐行严格对齐，去调右列（把注行补到与标签框等高 22dp，
                            //    中心差变 22dp），**不要回来压左列行高**。
                            // 行高由外层 Row 的 NAME_ROW_HEIGHT(26dp) 决定，本行只留 24sp 的
                            // 字形行框（单行没有"行距"概念，lineHeight 在这里只定行框高度）。
                            // ⚠️ 别再靠调 lineHeight 去凑行距——那会把行距参数用偏
                            // （11-11 已踩：22sp/21sp 来回试都压不出想要的效果）。
                            style = MaterialTheme.typography.bodyLarge.copy(
                                fontSize = 16.sp,
                                lineHeight = 24.sp,
                            ),
                            color = MaterialTheme.colorScheme.onSurface,
                            // 名字超半屏折行续排，不省略（10-12「显示完全」口径保持）
                        )
                    }
                    // 原 Spacer(height = 2dp) 已撤：行距完全由上面的 lineHeight 表达，
                    // 再叠 Spacer 会让实际行距大于设定值。
                }
            }
            // 右侧两行（voice 空不渲染，照插件）
            if (rec.voice.isNotBlank()) {
                // 11-11 用户令「角色名和右侧显示名中间也得保留一部分间距」：10 → **16dp**。
                // ⚠️ 这是全站「名字 ↔ 右侧首个元素」的口径：换声面板纯显示名行同用 16dp
                //（VoicePickerDialog 顶部与候选行各一处），两处要一起改，别各拍一个数。
                Spacer(Modifier.width(16.dp))
                // 11-09 用户令（图一实锤三问题）版式修正：
                // ①Column 改 Top 对齐——标签框与第一行角色名顶对齐（原 Center 让两行
                //   整体垂直居中，多行名字时标签框下坠不对齐）；
                // ②第一行 Row 加 fillMaxWidth——标签框/▶/⋮ 贴右缘（原 Row 只在
                //   Column 内容宽内 End，名字短时整组吊在名字旁边不贴右）
                // ③标签区域宽度规则不变=「行宽−名字列宽」，名字列仍按内容占宽封顶半屏
                //   （widthIn(max=halfRow)，上方名字列注释）——标签区域大小由名字长度间接决定
                // 11-09 装机二轮复盘（用户实锤两问题）：
                // ①「有 emoji 的行，角色名和第一行做不到对齐」——emoji 13sp 字形渲染
                //   高度把第二行撑高，外层行 CenterVertically 分配高度差 → 名字/标签框
                //   相对错位。修：emoji/chip Text 加固定行高（与 labelSmall 一致），
                //   第二行高度回归文字级，两行高度稳定后对齐稳定
                // ②「第二行还是超半屏——显示名+插件名+emoji 加一块不能超过半屏」——
                //   上一版 halfRow 挂 Column，但 Column 有 weight(1f)，weight 分配宽
                //   ≥halfRow 时上限失效（打架换了位置）。修：halfRow 移挂**第二行 Row**
                //   （Row 无 fillMaxWidth，宽=min(内容,半屏) 不打架），Column 撤 widthIn
                //   恢复 weight(1f) 占剩余；第一行 Row 保留 fillMaxWidth 贴右缘
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.End) {
                    // ===== 第一行：显示名标签框 + ▶ + ⋮（贴右缘）=====
                    // 11-09 用户令终稿（层级重排讨论定案「显示名做成标签，分类做纯文字
                    // 标注」）：标签框内容从分类 tag 换成**显示名**——显示名是重要信息
                    // （这个角色用哪个发音人），标签框底色给它视觉重量；长按随机换声
                    // 手势随信息主体回归。分类降级第二行纯文字标注。
                    // 字号 14sp（预览验收：16sp 放底色块里太重）；失效标签灰底+红 ⚠。
                    // 宽度封顶半屏（与预览 max-width:100% 一致），放不下 Clip 截断
                    Row(
                        // 第一行**统一 26dp**（见 FIRST_ROW_HEIGHT：24dp 时标签框只剩
                        // 1dp 余量、比第二行的 ⋮ 高 1dp，上分隔线就显挤）。
                        // 有 ▶ 时图标盒 24dp 撑不到 26，由这个下限补齐；无 ▶ 时同理。
                        // 左列名字行取同一高度下限，两边中线恒为 13dp。
                        Modifier.fillMaxWidth().heightIn(min = FIRST_ROW_HEIGHT),
                        horizontalArrangement = Arrangement.End,
                        // 11-11 用户令「播放键太靠上」：Top → CenterVertically。
                        // 第一行高度由标签框（13sp + 上下 3dp = 22dp）或 ▶ 盒（24dp）决定，
                        // Top 对齐会让 ▶ 贴上沿、悬在标签框上半部。居中后与标签框垂直对齐。
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // 显示名标签框：点=换声弹窗、长按=随机换声
                        // （仅 14 类可换类别响应，单例类别长按无动作）；失效标签灰底+红 ⚠
                        // 11-09 用户令「显示名卡片的不好看…首选框是一定要的」：框形态保留，
                        // 底色浅绿→灰底（surfaceContainerHighest，与换声弹窗分类字段同款
                        // 灰底），文字换主色绿加粗——灰底中性+绿字与主题 accent 同族，
                        // 十主题深浅色自动成立
                        // 11-10 六改（用户令「标签全部回 8dp 方框，以前的挺好的」）：
                        // 五改曾改成 50% 药丸，实机否掉，回 8dp 方框（AppShapes.md）。
                        // 同时与 TTS 列表的分类标签（Item.kt TagScreen，原 6dp）统一到同一档。
                        Surface(
                            shape = AppShapes.md,
                            // 标签底（11-10 十三改：**恢复用户自己选的档位**）：
                            // 这是 06:10 用户从五个候选里明确选定「③ 中淡绿」的产物——
                            // **卡底混 primary 10%**，绿主题 ≈ #E2F0E9（L=0.943 / C=0.018）。
                            //
                            // ⚠️ 十二改曾误把它改回 secondaryContainer 本色 #D6F1DF，
                            // 理由写的是"恢复以前的绿"，但用户澄清：「显示名的填充色我没有
                            // 问题，这个我还专门调过」——它不属"要恢复"的范围，是已定稿项。
                            // 已按用户令回退。**别再动这个值。**
                            //
                            // 失效标签（voiceName==null）仍走 surfaceContainer：失效态本就该
                            // 无彩，与可换声的彩色标签形成区分，这个反差不该抹掉。
                            color = if (voiceName == null) MaterialTheme.colorScheme.surfaceContainer
                                    else softFillBarColor(),
                            modifier = Modifier
                                .combinedClickable(
                                    onClick = onTagClick,
                                    onLongClick = onReassign.takeIf {
                                        CharacterRecordsFile.categoryBaseOf(rec.voice) != null
                                    },
                                    onLongClickLabel = stringResource(R.string.role_menu_reassign),
                                )
                                // 11-10 二十三改（用户令「显示名太短的话标签框太短，
                                // 点击/更换发音人操作不太方便，给它设个最短宽度」）：
                                // **加 96dp 下限**。两字名（「清一」「王姨」）原先框只有约 83dp
                                // （实测截图 1260 宽下 250px ≈ 83dp），既是点击目标也是长按
                                // 随机换声的热区，偏窄时容易点偏。96dp ≈ 4.2 个汉字宽，
                                // 常见短名留白舒服、触点在框内宽松，且不会像 120dp 那样显空。
                                // 上限（11-10 二十四改，用户实拍「第二个字右侧不完整、
                                // 空间很充裕却被截断」）：
                                // 原上限是 halfRow（半屏 ≈164dp）——那是"左名右签各占一半"
                                // 的假设，但左侧名字常常只有两三个字（「男人」「皂隶」），
                                // 右列早就通过 weight(1f) 拿到了更多空间，标签框却仍被
                                // 半个屏幕锁死，「度星河｜广告男声｜配」正好卡在 164dp 被切。
                                // 改为**跟随父级剩余宽**：用 weight(1f, fill = false)——
                                // 「最多吃满剩余，但不强行撑开」：
                                //   · 内容短 → 按内容宽收缩（fill=false 不拉出空白）
                                //   · 内容长 → 用满 Row 里剩下的宽，直到贴住 ▶
                                //   · ▶ / ⋮ 是固定宽兄弟，weight 只会分给"剩余"，
                                //     所以标签框再怎么长也挤不掉它们（这是去掉 max 后
                                //     必须补的保护，否则 Arrangement.End 下长名字会把 ▶ 顶出屏）
                                // ⚠️ 11-11 用户令：最小宽 **96 → 72dp**（用户先问"这个宽度是否合适"，
                                // 看过预览后定 72）。
                                //
                                // ## 为什么 96dp 是错的
                                // 实测截图（屏宽 1260px = 360dp，3.5px/dp）：四个角色的框**全是 108dp**，
                                // 而文字只有 26~54dp —— 框里空白占 50~76%：
                                //   然月    框108dp 文字42dp 空66dp
                                //   云希HD  框108dp 文字26dp 空82dp
                                //   悦小妮  框108dp 文字54dp 空54dp
                                // 视觉上就是"一大块绿底中间浮着几个字"。96dp 这个下限当初是为
                                // 短名的点击区设的，但它把**所有**名字的框都撑到同一宽度，
                                // 名字长短的差异被抹平了。
                                //
                                // ## 72dp 的依据
                                // 框内可用宽 = 72 − 左右内衬各 10 = **52dp ≈ 4 个汉字**，
                                // 正好覆盖常见名字长度，且不再有假空白：
                                //   悦小妮 39dp → 两侧各 6.5dp ｜ 云希HD 45dp → 各 3.5dp
                                //   然月   26dp → 两侧各 13dp（最短名仍略空，但可接受）
                                // 长名字照旧走 weight(1f, fill=false) 吃到剩余宽、按整字截断，
                                // 不受这个下限影响（下限只作用于短名）。
                                //
                                // ## 对齐方式：保持**框内居中**，不改分散/左对齐
                                // 用户问过"文字在框里要不要分散对齐"，结论是不改：
                                //   分散对齐要把剩余空间摊到字与字之间，2 字名会拉开一整格
                                //   （「然月」→ 中间空 26dp），而角色名 2/3/4 字混杂，
                                //   短名会被拆得很怪；左对齐则右缘空、像没写完。
                                //   方块底色 + 居中文字 = 徽章语义，是这个设计的本体。
                                .widthIn(min = 72.dp)
                                .weight(1f, fill = false),
                            // ⚠️ 11-11 删掉这里的 `.minimumInteractiveComponentSize()`（用户
                            // 11-11 首条反馈「右侧的行间距还是远大于左侧，跟没缩前是不是差不多」
                            // 的真根因）。它把标签框强行钉到 **48dp 高**，于是第一行永远 48dp，
                            // 右列两行中心差变成 33dp、而左列名字只有 20dp——用户看到的就是
                            // 「右边松、左边紧」。之前几轮一直在缩 ⋮ 的视觉盒（32→20→16dp）
                            // 都压不动，因为行高根本不是 ⋮ 决定的，是这里钉的。
                            // 截图实测印证：右列两行文字中心差 = 119.5px / 3.575 = 33.4dp ≈ 48+1+16 的中心差。
                            // 删掉后第一行回到内容高 22dp（13sp lineHeight 16 + 上下 3dp），
                            // 与代码注释里的设计意图一致（「第一行 22dp（标签框 13sp + 上下 3dp ≈ 22dp）」）。
                            //
                            // ⚠️ 代价：标签框的触控高度从 48dp 降到 22dp（宽度仍是 96dp 起）。
                            //    整行另有 10dp 上下内衬 + 整行可点（点行=选中角色），
                            //    且换声的主入口是第一行的 ⋮ 与角色列表点击，可接受。
                            //    若日后要恢复 48dp 触控，别再用这个修饰符——它会连带把行距撑开；
                            //    改用外层叠加触控区的写法。
                        ) {
                            // 11-10 二十五改（用户反复强调「不要省略号，超过就截断」，
                            // 且实拍「字显示不全、不是完整的汉字」）：
                            // TextOverflow.Clip 是**按像素**裁剪，汉字宽 13sp 且非整像素对齐，
                            // 裁在字中间就留下半个字。改为先按**完整字符**算好能放几个字再渲染。
                            val tagStyle = MaterialTheme.typography.bodyMedium.copy(
                                    // 字号（11-10 十五改，用户实拍「这个里面的文字字号不对吧？
                                    // 我记得以前它比角色名字号要小一点」）：
                                    // 14sp → 13sp，回到 bdaf2058 建立标签形态时的原值。
                                    // 沿革：13sp（11-09 00:11 立）→ 14sp（11-09 03:50 c0ffacbf，
                                    // 当时为配合"标签化+面板一行式"顺手提的，与"标签应比角色名小"
                                    // 的视觉层级冲突）→ **13sp（本次回退）**。
                                    // 角色名 16sp，13sp 正好低 3 档，主次分明。
                                    fontSize = 13.sp,
                                    // 行高必须跟着字号一起回：bodyMedium 自带 lineHeight 20sp
                                    //（M3 按 14sp 配的），只改 fontSize 不改行高的话，字小了但
                                    // 行高仍 20sp —— 框比原版厚 4sp，视觉上"字变小了框却没小"。
                                    // 原版 bodySmall 的行高就是 16sp，这里显式写回。
                                    lineHeight = 16.sp,
                                    // 11-09 用户令「标签内的字重太重了」：撤 SemiBold
                                    // 回 normal——灰底已提供块感，加粗叠加太重
                                )
                            val tagColor =
                                if (voiceName == null) MaterialTheme.colorScheme.onSurfaceVariant
                                else tagTextColor()
                            val tagText = buildAnnotatedString {
                                append(displayName?.replace('|', '｜') ?: rec.voice)
                                if (voiceName == null) {
                                    withStyle(SpanStyle(color = MaterialTheme.colorScheme.error)) {
                                        append(" ⚠")
                                    }
                                }
                            }
                            // padding 放在 BoxWithConstraints **外面**：这样 maxWidth
                            // 就是文字真正可用的宽度，测量与渲染口径一致（放里面的话
                            // 量到的是含内衬的宽，截断点会偏后）。内衬沿 5dp 原值。
                            //
                            // 11-11 用户令「标签框有最低宽度，但里面的文字应该居中，不该居左」：
                            // 框有 96dp 下限，两三个字的短名（「墨老大」「安小航」）被撑到
                            // 96dp 后，文字原先贴左、右侧空一大块，看着像"没对齐"。
                            // BoxWithConstraints 给**子节点**传的约束仍是 minWidth=0，所以
                            // 内部的 Text 不会自动撑满→直接 contentAlignment 居中即可。
                            // 11-11 用户令「第一行和第二行间距有点宽」：垂直内衬 5dp → 3dp。
                            // 实测两行之间本来只有 padding(top = 1dp)，看到的那点空隙主要来自
                            // 这个方框的内衬（框底边 → 文字 → 第二行文字）。
                            // 标签框高 26dp → 22dp 后，第一行高度改由 ▶（约 24dp）决定，
                            // 整体更紧凑；13sp 文字在 22dp 框里仍宽松（上下各 3dp）。
                            BoxWithConstraints(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                TruncatedAnnotatedText(
                                    text = tagText,
                                    style = tagStyle,
                                    color = tagColor,
                                    maxWidth = maxWidth,
                                )
                            }
                        }
                        // ▶ 试听（与换声弹窗顶部试听同链）：无锚点配置项（失效标签）不渲染。
                        // 11-11 用户令：▶ 与 ⋮ **同级**——同为 20dp 图标 + 24dp 盒。
                        // 原来 ▶ 是 16sp 字符（字形只有约 9~13dp 高），⋮ 是 14dp 图标，
                        // 用户看到的「一大一小」就来自这里；字符放大到 20dp 要 26sp+ 且撑行高、
                        // 还随字体回落漂移，故改图标（见 PreviewIconButton 注释）。
                        // 盒前补 6dp：图标在 24dp 盒内居中自带 2dp，视觉间距 = 8dp（与原一致）。
                        // 右缘：盒贴内容区右缘，与第二行的 ⋮ 盒同一条竖线（两行图标都居中，右距 2dp）。
                        // 触控：24dp 见方（与 ⋮ 同款取舍）；整行另有点击，点 ▶ 优先消费为试听。
                        if (hasAnchor) {
                            Spacer(Modifier.width(6.dp))
                            PreviewIconButton(
                                playing = previewActive,
                                synthesizing = previewSynthesizing,
                                tint = previewColor,
                                onClick = onPreview,
                            )
                        }
                    }
                    // ===== 第二行：标注行（分类纯文字 · 插件名 + emoji）=====
                    // 11-09 用户令终稿（「显示名做成标签，把女青年什么什么做成普通的
                    // 文字当成标注」）：显示名已升第一行标签框，本行=分类+插件名合并
                    // 纯文字灰标注（两个底色块挤一行太闹，全撤底色）+ emoji 钉行尾。
                    // 整行不可单独点（纯信息，点击冒泡到行=选中）。
                    // 宽度：整行钉住不截（显示名截断压力已在第一行标签框上）
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        // 11-11 用户令「角色管理也要同级，建议把三个点菜单调大」：
                        // 本行高度现在由 ⋮ 的 24dp 盒决定（文字只有 16dp），比改前高 8dp；
                        // 用户明确表示行距略松没关系。
                        modifier = Modifier.padding(top = 1.dp),
                    ) {
                        // 分类 · 插件名（纯文字标注；分类=tag id「女青年29」）
                        //
                        // 11-10 十七改（用户选 D1）：**分类加深、插件名保持原灰**，
                        // 用明度分主次，不给分类上色。两个候选（B 上主题色 / D1 排版分层）
                        // 出过预览，用户选 D1。
                        //
                        // ## 为什么不上色
                        //
                        // ① 同屏已两处绿：第一行标签框底（secondaryContainer 淡绿）+ 框内
                        //    主色绿字。分类再上主色，一行里三处同色相绿，"重要"失去区分力
                        //    ——颜色只有在能区分时才有信息量。
                        // ② 对比度不够：本行 labelSmall 11sp（小字门槛 4.5），
                        //    主色 #109D58 压页底只有 3.45:1，上色反而更糊。
                        // ③ 分类与插件名是**同一类信息**（这角色用谁的声音、哪套服务合成），
                        //    分开染色等于谎称两者不同类。
                        //
                        // ## 18 改（用户令「它跟插件区分不开」后定稿）
                        //
                        // 分类 onSurface（#191C19，16.89:1）最深、**不加粗**；
                        // 插件名改用 **secondary**（主题自分容器，带主题色相）。
                        //
                        // ⚠️ 为什么不是"分类浅一点、插件名也灰"：
                        // 17 改曾让分类 onSurfaceVariant + 插件名也 onSurfaceVariant，
                        // 两者 ΔE=0.000（**完全同色**，压根分不开）——这正是用户最初
                        // 提"得有点区别"的由来。后来 D1 只拉明度（ΔL=0.174、ΔE=0.174），
                        // 视觉上仍是"一个深灰一个浅灰"，用户实拍「它跟插件区分不开呀」。
                        //
                        // 18 改加**色相**维度：secondary 各主题自带色相
                        // （绿 #4F6353 绿灰 / 紫 #706A7A 紫灰 / 蓝 #6C758D 蓝灰 /
                        // 深灰 #616367），ΔE 提到 0.235~0.299，明度+色相双重区分。
                        // 语义也正：secondary 是 M3 的「次要信息色」，插件名正属次要。
                        //
                        // 对比度（11sp 小字需 ≥4.5）：绿 6.36 / 紫 4.97 / 蓝 4.51 / 深灰 5.92，
                        // 四套全部达标。紫色 secondary 原值 #787382 只有 4.38，
                        // 已在 Color2.kt 压深到 #706A7A（同色相、略深，ΔE 仍 0.270）。
                        //
                        // 25 改（用户令「显示名+插件名+emoji 这个长度是固定的，超出应该缩减
                        // 插件名，不要省略号直接截断」）：
                        // 从"一条 Text 叠两个 SpanStyle"改成 **Row + 两个 Text**。
                        //
                        // 为什么非改不可：原来整条 Text 挂 widthIn(max=halfRow) + Clip，
                        // 截断点由 Text 自己定——超长时被砍的是整条文本尾部，虽然"先砍插件名"，
                        // 但砍在哪一个像素不可控（可能半个字），而且分类一旦变长就整体挤。
                        // 现在：分类按内容宽固定、插件名吃剩余（weight）+ Ellipsis——
                        // **只有插件名会被缩**，分类与 emoji 都保住。
                        // 截断方式：用户要"不要省略号直接截断"，故插件名用 Clip；
                        // 但外层给的是有界宽度（weight），Clip 会干净地砍在字符边界。
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.widthIn(max = halfRow),
                        ) {
                            Text(
                                rec.voice,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                softWrap = false,
                                // ⚠️ 分类**不能**用 weight：与下面插件名的 weight 会平分
                                // 剩余宽度，分类被无故拉开、插件名被挤窄。
                                // 按内容宽占位即可（分类最多 4 字，正常不会超）。
                                modifier = Modifier,
                            )
                            if (pluginName != null) {
                                // 插件名吃剩余宽度，超长时**只缩它**；同样按整字截断
                                // （11-10 用户令「不要省略号，超过就截断」且不能切出半个汉字）
                                // ⚠️ 必须是 weight(1f, fill = false)，不能只写 weight(1f)：
                                // fill=true 会让插件名**占满**半屏剩余宽度，短插件名后面的
                                // 空地也被它吃掉，⋮ 被推到很远——这就是用户实拍
                                // 「插件和三个点菜单之间有非常大的一个空格」的根因。
                                // fill=false 时：短名按内容宽收缩、⋮ 紧跟；
                                // 长名仍能吃到剩余宽并按整字截断（fill=false 只是不强行撑开）。
                                BoxWithConstraints(Modifier.weight(1f, fill = false)) {
                                    TruncatedAnnotatedText(
                                        text = AnnotatedString(" · $pluginName"),
                                        style = MaterialTheme.typography.labelSmall,
                                        // 11-10 用户令「参考日志里插件名的颜色」：日志插件牌是
                                        // 固定灰青 #5B6472 / 深色 #9AA0A8（信息类别色，不随主题变）
                                        color = pluginChipColor(),
                                        maxWidth = maxWidth,
                                    )
                                }
                            }
                        }
                        // 已点亮标记 emoji（11-11 用户令：从第一行**挪回第二行**，
                        // 位置定在插件名之后、⋮ 之前；并且**不加任何底色**）：
                        // · 为什么回第二行：第一行里有标签框和 ▶ 两个热区，emoji 夹在中间
                        //   视觉上把「标签—试听」这一对拆开了；第二行是纯标注行，附加信息
                        //   放这里不抢第一行。
                        // · 为什么在 ⋮ 前而不是行首：行首会让 emoji 看起来像分类的一部分
                        //   （读成「❤️ 男青年45 · 本悦读」），主次倒置；放 ⋮ 前则是
                        //   「分类 · 插件 → 标记 → 菜单」，标记作为状态收在行尾，与菜单同侧。
                        // · 为什么去掉底色：11-11 用户令「现在 emoji 它是有底色的，你不应该加」。
                        //   只保留 emoji 本身，不再画淡主题色圆角底。
                        // · 仍**只显示、不可点**（11-10 用户令：emoji 容易误触，取消标记走 ⋮ 菜单）。
                        // 行高固定 16sp，避免 emoji 全高字形撑高纯文字行。
                        if (litMarks.isNotEmpty()) {
                            litMarks.forEach { (_, emojiText) ->
                                Text(
                                    emojiText,
                                    fontSize = 13.sp,
                                    lineHeight = 16.sp,
                                    maxLines = 1,
                                    modifier = Modifier.padding(horizontal = 2.dp),
                                )
                            }
                            Spacer(Modifier.width(2.dp))
                        }
                        // ⋮ 菜单（11-10 用户令：从第一行挪到**第二行末尾**，
                        // 「分类名/插件名这一块和三个点紧密挨着、整体靠右对齐」）。
                        // 用紧凑模式：第二行是纯文字行，标准 48dp IconButton 会把行撑高、
                        // 连带两行与左侧角色名的顶对齐一起偏。触控靠 VoiceOverflowMenu 自身。
                        // 无锚点配置项时删除项置灰（deleteEnabled=hasAnchor）。
                        if (hasAnchor) {
                            VoiceOverflowMenu(
                                marks = marks,
                                onToggleMark = onToggleMark,
                                deleteEnabled = hasAnchor,
                                onDelete = onDeleteConfig,
                                // 11-11 用户令「角色管理也要同级，建议把三个点菜单调大，
                                // 行间距稍微大一点也没关系」：18/14 → 24/20，与换声面板同档。
                                // 代价：第二行高 16 → 24dp，整行 41 → 49dp，行距略松（用户已接受）。
                                boxSize = 24.dp,
                                iconSize = 20.dp,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 释放/删除已合并角色弹窗（照插件 doReleaseOperation：逐名字行 释放并固定/删除） */
@Composable
private fun ReleaseDialog(
    rec: CharacterRecordsFile.RoleRecord,
    onDismiss: () -> Unit,
    onFix: (ownerName: String, name: String) -> Unit,
    onDelete: (ownerName: String, name: String) -> Unit,
) {
    val processed = remember { mutableStateOf<Set<String>>(emptySet()) }
    val allNames = (listOf(rec.name) + CharacterRecordsFile.splitAliases(rec.aliases))
        .distinctBy { it.trim() }
    AlertDialog(
        containerColor = androidx.compose.material3.MaterialTheme.colorScheme.surfaceContainerLow,
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.role_release_title)) },
        text = {
            Column {
                allNames.forEachIndexed { i, name ->
                    val done = name in processed.value
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Spacer(Modifier.size(6.dp).background(
                            Color(releaseDotColors[i % releaseDotColors.size]), CircleShape
                        ))
                        Spacer(Modifier.width(10.dp))
                        Text(
                            if (done) "$name ✓" else name,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = if (done) MaterialTheme.colorScheme.onSurfaceVariant
                            else MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        if (!done) {
                            TextButton(onClick = {
                                // 点了就标 ✓（与删除按钮同款）：换声弹窗关掉后回到本弹窗，
                                // 该名字不再显示按钮，避免同一个名字在本次弹窗里被释放两遍
                                processed.value = processed.value + name
                                onFix(rec.name, name)
                            }) {
                                // 11-10 二改回退：一改曾把这里从全站绿改成主题主色，属超范围。
                                // 用户只点了日志规则行"该跟主题"，其余写死色一律不动。
                                Text(stringResource(R.string.role_release_fix), color = Color(ACCENT_GREEN))
                            }
                            TextButton(onClick = {
                                processed.value = processed.value + name
                                onDelete(rec.name, name)
                            }) {
                                Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.confirm)) }
        },
    )
}

/** 修改角色名称：多行名称编辑器（第1个=主名，其余=别名） */
@Composable
private fun EditNamesDialog(
    initialNames: List<String>,
    onDismiss: () -> Unit,
    onConfirm: (List<String>) -> Unit,
) {
    // 光标默认落在末尾（照插件 v10 showEditCharacterDialog：setText 后 setSelection(len) 8249）
    val names = remember {
        mutableStateOf(
            initialNames.map { TextFieldValue(it, TextRange(it.length)) }.toMutableList()
        )
    }
    AlertDialog(
        containerColor = androidx.compose.material3.MaterialTheme.colorScheme.surfaceContainerLow,
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.role_list_menu_rename)) },
        text = {
            Column {
                Text(
                    stringResource(R.string.role_edit_names_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                names.value.forEachIndexed { idx, value ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = value,
                            onValueChange = { run ->
                                names.value = names.value.toMutableList().also { it[idx] = run }
                            },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f)
                        )
                        if (names.value.size > 1) {
                            TextButton(onClick = {
                                names.value = names.value.toMutableList().also { it.removeAt(idx) }
                            }) {
                                Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
                TextButton(onClick = {
                    names.value = (names.value + TextFieldValue("")).toMutableList()
                }) { Text(stringResource(R.string.role_edit_names_add)) }
            }
        },
        confirmButton = {
            val cleaned = names.value.map { it.text.trim() }.filter { it.isNotEmpty() }
            TextButton(
                enabled = cleaned.isNotEmpty(),
                onClick = { onConfirm(cleaned) }
            ) { Text(stringResource(R.string.confirm)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        }
    )
}
