package com.github.jing332.tts_server_android.compose.systts.common

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Category
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Surface
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.drake.net.utils.withIO
import com.drake.net.utils.withMain
import com.github.jing332.tts_server_android.compose.theme.AppShapes
import com.github.jing332.common.utils.limitByDisplayWidth
import com.github.jing332.tts_server_android.compose.TruncatedAnnotatedText
import com.github.jing332.tts_server_android.compose.systts.role.softFillBarColor
import com.github.jing332.tts_server_android.compose.theme.pluginChipColor
import com.github.jing332.common.utils.limitByNameWidth
import com.github.jing332.common.utils.toParamText
import com.github.jing332.compose.widgets.AppSelectionDialog
import com.github.jing332.database.dbm
import com.github.jing332.database.entities.systts.AudioParams
import com.github.jing332.database.entities.systts.SystemTtsV2
import com.github.jing332.database.entities.systts.TtsConfigurationDTO
import com.github.jing332.database.entities.systts.source.PluginTtsSource
import com.github.jing332.tts.PreviewState
import com.github.jing332.tts_server_android.compose.systts.role.genderDotColor
import com.github.jing332.tts.TaggedTtsPreviewPlayer
import com.github.jing332.tts.CachedEngineManager
import com.github.jing332.tts_server_android.R
import com.github.jing332.tts_server_android.conf.coerceToRateRange
import com.github.jing332.tts_server_android.compose.SharedViewModel
import com.github.jing332.tts_server_android.compose.SoftSegmentedTextToggle
import com.github.jing332.tts_server_android.compose.systts.list.ui.PluginDescriptor
import com.github.jing332.tts_server_android.compose.systts.list.ui.widgets.AudioParamsDimensionSection
import com.github.jing332.tts_server_android.conf.AppConfig
import com.github.jing332.tts_server_android.conf.SysTtsConfig
import com.github.jing332.tts_server_android.service.systts.SystemTtsService
import com.github.jing332.tts_server_android.service.systts.help.CharacterRecordsFile
import com.github.jing332.tts_server_android.service.systts.help.VoiceMarksFile
import kotlinx.coroutines.launch
import com.github.jing332.database.entities.systts.SpeechRuleIds

/**
 * 通用换声弹窗（用户 09-13 定稿「完全同源」）：日志快捷面板与角色管理插件共用的
 * 「更换发音人 + 音频参数」两分段弹窗，从 LogQuickPanel 原样抽出，宿主只传锚点。
 *
 * 宿主：
 * - 日志快捷面板（LogQuickPanel）：传 entry 的 configId/roleName + sharedVM（主列表定位联动）；
 * - 角色管理插件（桥）：VoicePickerBus 请求 → PluginTtsUI.EditContentScreen 宿主渲染，
 *   传 anchorTag=角色当前 tag + bindingKey=角色名，变化经 [onChanged] 回喊插件 JS。
 *
 * 容器（定版，四易其稿：居中弹窗 → 全屏对话框 → 底部面板+自适应 → 底部面板+定高
 * → **底部面板+定高+定头单滚动**）：
 * 全屏方案的病根是高度写死成屏高（音频参数段只占半屏多，下方四成空着）；随后试「高度跟着内容
 * 走」，又暴露三个毛病——切 tab 面板长高/缩矮、搜索每敲一个字面板跟着缩、候选只剩一两条时面板
 * 塌成小条。故取固定档位：**面板恒为可用高的 88%**，两段、任意候选数都不变。
 * ⚠️ 两条必须在的口径（都是 09-14 晚实测踩出来的）：
 * ① 高度基准取**弹窗窗口的真实可用高**（BoxWithConstraints 的 maxHeight），不用
 *    Configuration.screenHeightDp——后者来自设备显示配置，偏大时面板底缘被顶出屏幕；而底栏
 *    「取消/确认」正好在面板最下缘，表现就是「面板里看不到确认键」（实锤）；
 * ② **定头 + 单滚动**：标题行 / 分段 / 当前发音人+终值 / 分类+搜索 四层固定，只有候选列表
 *   （或音频参数段）用 weight(1f) 吃满剩余高度并自带内滚。原先"整块内容可滚 + 列表再滚"
 *    是双层嵌套，手势互抢——列表只分到约 5 行（「上滑空间太小」），列表滚到底后手势链到外层，
 *    又把头部整块卷出视野（「上方的很多都隐藏了」）。
 * 宽度不受影响，左右各让 16dp，360dp 屏上内容区仍是 328dp，比旧居中弹窗的 275dp 宽。
 * **仍是 Dialog 语义、不改成 Activity**——插件桥靠 VoicePickerBus 请求 + notifyMutated 回喊
 * JS，跨页面会让这条回喊链变脆。
 *
 * 结构（用户 09-09 定稿，抽组件时未动）：
 * - 标题行（09-14 改紧凑行，取代 TopAppBar）：左「角色卡（名字）」/「信息卡」+ 右 ✕，下缘
 *   0.6dp 浅分隔线——**本面板唯一一条**（动作栏上那条 09-14 撤，理由见下）。原 TopAppBar 是
 *   M3 一级页面语汇（64dp 通栏 + 22sp 大标题），弹窗借来用会读成「App 的一个页面」，
 *   且它与底栏相距一屏、把内容夹在中间；
 * - 顶部（两区共用）：当前发音人 + ▶试听 + 终值行（播放链同源三层乘积，值为 1.0 的维度不显示）；
 * - [更换发音人] 绑定模式=分类下拉(含全部，带N项)+搜索+候选列表；旁白模式=只读分类框+同标签全量候选；
 *   行内试听 ▶/…/■ 状态机参照角色管理v10；换声两段式：点行=暂存(●)，底部「确认」落库；
 *   候选行 ⋮ 菜单=发音人标记(❤️🚶😈，voice_marks.json 与角色管理同源) + 删除配置项。
 * - [音频参数]（09-10 按维度改版）：语速/音量/音高第二级分段，每维三层滑杆同屏，
 *   重置/应用按维度一组（应用=该维三层一起落库，不关面板）；
 *   参数跟随所选发音人（用户 09-10），目标切换时三层草稿整体重载。
 *
 * @param anchorConfigId 锚点配置项 id（日志面板传 entry.configId）；null/0 时按 [anchorTag] 解析
 * @param anchorTag      无具体配置项时按 tag 解析锚点（插件桥传角色当前绑定 tag）；也为非绑定候选归组键
 * @param bindingKey     绑定键：多角色日志=角色名、「本地音效N」槽位=槽位名；空=非绑定模式
 * @param isLocalSoundSlot 本地音效槽位：候选枚举同族 localSoundN（不读池子）、隐藏分类下拉/搜索
 * @param createIfMissing 添加角色模式（终版）：不弹独立名字窗，直接开本弹窗——
 *                       顶部多一行角色名填写框（描边=可输入），无「当前发音人/终值」顶部块
 *                       （新角色无当前绑定，候选行自带试听），标题随输入实时显「角色卡（名字）」；
 *                       确认键=建记录并写入所选 tag id，成功后自动关弹窗。锚点仍需有效
 *                       （调用方保证），bindingKey/titleBadge 传空即可
 * @param releaseOwnerName 释放模式：非空=「释放并固定」链路——把 [releaseName]
 *                       从该角色名下解绑、另立一条记录并写入所选 tag id（落库走 releaseAndFix）。
 *                       不显示顶部名字输入框（名字已定，标题即「角色卡（名字）」），其余
 *                       候选链路 / 试听 / 确认键与添加角色完全同源
 * @param releaseName     释放模式预填名字（= 被释放的别名）
 * @param titleBadge     角色名（非空=标题显示「角色卡（名字）」）；空=标题显示「信息卡」
 *                       ——调用方自传标题已废除（曾出现「发音人调整/更换发音人」两套乱名）
 * @param sharedVM       主界面共享状态（日志面板专用：换声后主列表定位高亮、标记版本联动）；null=跳过
 * @param onChanged      变化回调 (event, tag)：applied=换声落库 / deleted=配置项删除 / marked=标记变化；
 *                       插件桥宿主接它回喊 JS；日志面板传 null
 * @param onDismissRequest 关闭（点外部/返回键/取消；锚点配置项被删时也会触发）
 */
@OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    // decorFitsSystemWindows（全屏弹窗铺满到系统栏后面）在部分 Compose 版本仍标着实验注解。
    // 本项目未开 warnings-as-errors，冗余 opt-in 至多是条警告，换来的是跨版本都能编过。
    androidx.compose.ui.ExperimentalComposeUiApi::class,
)
@Composable
fun VoicePickerDialog(
    anchorConfigId: Long?,
    anchorTag: String,
    bindingKey: String,
    titleBadge: String = "",
    isLocalSoundSlot: Boolean = false,
    groupBindingKeys: List<String> = emptyList(),
    createIfMissing: Boolean = false,
    releaseOwnerName: String = "",
    releaseName: String = "",
    sharedVM: SharedViewModel? = null,
    onChanged: ((event: String, tag: String) -> Unit)? = null,
    onDismissRequest: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    fun resolveAnchor(): SystemTtsV2? =
        anchorConfigId?.takeIf { it != 0L }?.let { dbm.systemTtsV2.get(it) }
            ?: if (anchorTag.isNotBlank()) {
                // 插件桥路径：按 tag 解析锚点（优先启用配置，禁用配置兜底——绑定候选虽然只要启用，
                // 但锚点仅作参数/显示基准，禁用配置也能看参数）
                dbm.systemTtsV2.getAllGroupWithTts().flatMap { it.list }
                    .firstOrNull {
                        (it.config as? TtsConfigurationDTO)?.speechRule?.tag == anchorTag
                    }
            } else null

    val anchorFallback = remember(anchorConfigId, anchorTag) { resolveAnchor() }
    // ===== 锚点失效不再直接关面板（用户 12-21：失效标签点不开、换不了声）=====
    //
    // ## 病因
    // 原写法：resolveAnchor() 为 null 就 Toast + onDismissRequest() + return，
    // 面板**一打开就自己关掉**。而「标签的发音人被删、同类又没别的配置」时锚点必然为 null
    //（锚点 = tag 匹配的配置项，删光了就没有）⇒ 用户点标签看到弹一下就没了，永远换不了声。
    //
    // ## 为什么可以继续开
    // ① 候选池与锚点**本来就无关**：poolEnabled 取的是「全部启用配置的 tag 全集」
    //    （见下方 enabledTags 注释），锚点只做「参数/显示基准」。
    // ② 角色列表进来的是**绑定模式**（bindingKey=角色名），确认键改写 characterRecords
    //    里的角色记录、不依赖锚点——下方确认键处已有注释与守卫：
    //    「绑定/添加分支改写 characterRecords 里的角色记录，不依赖锚点，照常放行」；
    //    非绑定分支才需要写回锚点配置项，那种情况由既有 `anchorMissing` 守卫拦住并说明。
    // ⇒ 失效标签下**能切分类、能选新发音人、能落库**，正是用户要的。
    //
    // 降级基准：取任一已有配置项当显示/参数占位（优先启用项）。一个配置都没有时
    //（极端：全删空）仍关面板——那时确实没有任何可换的发音人。
    // 只对「绑定类」入口（角色列表点标签 / 添加角色 / 释放并固定）启用降级打开：
    // 它们确认换声时写的是 characterRecords 里的角色记录，本来就不依赖锚点配置项。
    // 非绑定入口（日志面板按配置项换声）需要写回锚点那条配置项，锚点没了无处可写——
    // 保留原行为（提示后关闭），不把面板开在一条不相干的配置项上。
    val degradeAllowed = bindingKey.isNotBlank() || createIfMissing || releaseOwnerName.isNotBlank()
    val degradedEntity = remember(anchorTag, anchorConfigId) {
        if (!degradeAllowed) return@remember null
        val all = dbm.systemTtsV2.getAllGroupWithTts().flatMap { it.list }
        all.firstOrNull { it.isEnabled } ?: all.firstOrNull()
    }
    if (anchorFallback == null && (degradedEntity == null || !degradeAllowed)) {
        // 无非绑定入口的锚点可写、或库里一条配置都没有：提示后由外层关闭（保留原行为）
        Toast.makeText(context, context.getString(R.string.log_panel_config_missing), Toast.LENGTH_SHORT).show()
        onDismissRequest()
        return
    }
    // 锚点可被删后重解析（照角色管理 v10：删掉某个发音人后面板不关、列表继续用最新数据）。
    // ——同标签还有别的配置项就接替（草稿/暂存随新配置项重来）；
    // ——一个都不剩时沿用旧快照，面板保持打开（写回该配置项的动作会被拦，见确认键守卫）。
    // 不用 LaunchedEffect 观察：DB 无观察者，删除点自增 anchorVersion 触发这里重解析。
    var anchorVersion by remember { mutableStateOf(0) }
    val resolvedAnchor = remember(anchorConfigId, anchorTag, anchorVersion) { resolveAnchor() }
    val anchorMissing = resolvedAnchor == null
    // 基准实体：锚点（原配置）→ 开面板时的快照 → 降级占位（任一现有配置）。
    // 降级只影响「显示名/参数初值」这类展示与默认值，**不影响换声落库**：
    // 候选池取全部启用配置、绑定模式写 characterRecords（见上方说明）。
    // ⚠️ anchorMissing 仍按 resolvedAnchor 判定——它决定「非绑定分支能否写回锚点配置项」，
    //    不能被降级实体掩盖，否则会往一条不存在的配置项上写（静默无操作却弹已应用）。
    val entity = resolvedAnchor ?: anchorFallback ?: degradedEntity!!
    val config = entity.config as? TtsConfigurationDTO ?: run {
        Toast.makeText(context, context.getString(R.string.log_panel_config_missing), Toast.LENGTH_SHORT).show()
        onDismissRequest()
        return
    }
    val source = config.source as? PluginTtsSource
    // tagRuleId 空值兜底（用户令 11-11：配置列表与 z阅读 通用，库里可能不再带这一项）。
    // 本面板下面十几处都要拿它定位角色卡/发音人池/标记表（/chajian/<tagRuleId>/…），
    // 传空串会读写到 /chajian 根目录、与角色管理互相看不见——所以统一在这里取一次有效值。
    // 规则全局只启用一条，空值即「当前启用规则」，无歧义。
    val effectiveRuleId = SpeechRuleIds.RULE_ID
    // 规则 tags 表（tag id→显示名）：大分类显示的权威来源（与编辑页标签两层弹窗同源）。
    // config.speechRule.tagName 只是绑定时的快照，规则改版后会过期——实测
    // 非绑定分类显示不对，改从 rule.tags 现查
    var ruleTags by remember(entity.id) { mutableStateOf<Map<String, String>?>(null) }
    LaunchedEffectOnce(entity.id) {
        // getByRuleIdAll 不带 isEnabled 过滤（getByRuleId 对禁用规则返回 null → 只能拿旧快照）
        // tagRuleId 空值兜底（用户令 11-11）：导出与 z阅读 通用后配置不再带该字段，
        // 规则全局只启用一条，空值取启用中的那条，避免分类名/候选池整片回落成快照。
        ruleTags = withIO {
            dbm.speechRuleDao.getByRuleIdAll(effectiveRuleId)?.tags
        }
    }
    // 大分类口径：分类以 tag id 查 rule.tags 得显示名——显示名带尾序号的
    // 合并成一类（女青年01→女青年、本地音效1→本地音效），不带序号的每种各自独立
    // （旁白、男、女、【】括号发音人、「」括号发音人、『』括号发音人、在线音效——括号系不合并）。
    // 规则未加载时回落 tagName 快照
    // 失效标签（锚点缺失）时显示/分类以角色当前绑定的 anchorTag 为准——降级实体只是占位，
    // 拿它的 tag 会让面板顶部分类显示成别的发音人类别（与角色行上的失效标签对不上）。
    val displayTag = if (anchorMissing && anchorTag.isNotBlank()) anchorTag else config.speechRule.tag
    val displayCategory = extractTagCategory(
        ruleTags?.get(displayTag)
            ?: if (anchorMissing && anchorTag.isNotBlank()) anchorTag else config.speechRule.tagName
    )
    // 添加角色 / 释放并固定两种模式都走绑定候选链路（分类下拉+池子∩启用候选），只是落库分支不同
    val addMode = createIfMissing || releaseOwnerName.isNotBlank()
    val isBindingMode = bindingKey.isNotBlank() || addMode

    // ===== 行内试听状态（照角色管理 v10 口径）=====
    // 播放器全局单实例（同一时刻只有一个试听），previewingKey 记当前行（顶部=current，绑定=tag，旁白=voice）
    val previewState by TaggedTtsPreviewPlayer.state.collectAsState()
    var previewingKey by remember(entity.id) { mutableStateOf<Any?>(null) }
    // v10 三态色（10-05 用户令「参考 v10 试听处理」）：
    //   合成中 … = #FF6F00（琥珀）｜播放中 ■ = #F44336（红）｜空闲 ▶ = 主题主色
    // v10 状态机：点下**立即**置「…」（明写 setText），出声→「■」，播完/失败→复位「▶」；
    //   同一按钮再点=停。当前实现原靠 play() 内部异步置 SYNTHESIZING，点下到置位之间有
    //   空窗（绑定分支还要先查库）→ 那一段 state 仍是旧 IDLE，刚点的行先闪 ▶ 再变 …，
    //   就是「试听状态不准」的根因。改为点击处先本地置 key+乐观态，UI 立刻变。
    val previewPlayingColor = Color(0xFFF44336)   // v10 ■ 红
    val previewSynthColor = Color(0xFFFF6F00)     // v10 … 琥珀

    /** 该行试听是否在播/合成（构造图标三态；原 previewLabel 的字符三态已退役） */
    fun previewActive(key: Any?): Boolean =
        previewingKey == key && previewState != PreviewState.IDLE

    fun previewSynthesizing(key: Any?): Boolean =
        previewingKey == key && previewState == PreviewState.SYNTHESIZING

    /** 三态色照 v10：…=琥珀 / ■=红 / ▶=主题主色（原本只给点亮态染 tertiary，且 ▶ 恒默认灰） */
    @Composable
    fun previewLabelColor(key: Any?): Color = when {
        previewingKey != key -> MaterialTheme.colorScheme.primary
        previewState == PreviewState.PLAYING -> previewPlayingColor
        previewState == PreviewState.SYNTHESIZING -> previewSynthColor
        else -> MaterialTheme.colorScheme.primary
    }

    // 面板分段：0=更换发音人 1=音频参数。提升到容器之前声明——底部动作行也要读它
    //（09-09 CI 教训：content 槽内声明的局部状态对 buttons 槽不可见；09-14 改全屏后虽不再有
    //  buttons 槽，但顶栏/底栏/正文三处仍共用它，保持这个「先声明后用」的位置）
    var panelTab by remember(entity.id) { mutableStateOf(0) }

    // ===== 本地编辑草稿：各维度「应用」才落库 =====
    var displayName by remember(entity.id) { mutableStateOf(entity.displayName) }
    var voice by remember(entity.id) { mutableStateOf(source?.voice ?: "") }
    var speed by remember(entity.id) { mutableStateOf(config.audioParams.speed.coerceToRateRange()) }
    var volume by remember(entity.id) { mutableStateOf(config.audioParams.volume.coerceToRateRange()) }
    var pitch by remember(entity.id) { mutableStateOf(config.audioParams.pitch.coerceToRateRange()) }

    // 换声两段式（用户 09-08）：点候选行=暂存选中（不落库），底部「确认」键才生效——
    // 即点即改的 Toast 反馈太弱且易误触；未确认选择在关闭面板时自然丢弃
    var pendingVoice by remember(entity.id) { mutableStateOf<String?>(null) }
    // 添加角色模式：角色名在弹窗内填写（终版：不弹独立名字窗），
    // 标题实时跟随；确认时非空才可点。
    // 释放模式：名字已定（= 被释放的别名），这里只作预填、不显示输入框
    var inputName by remember(entity.id) { mutableStateOf(releaseName) }

    // 绑定模式当前绑定（提升到分支外：底部确认行生效后要更新它）
    // 绑定值=标签 id（fayinren.json/characterRecords 里存的都是 tag id，JS 侧 tags[voiceTag]=显示名仅用于回显）；
    // 无绑定记录时回落本配置项自己的 tag
    var boundVoice by remember(entity.id) {
        mutableStateOf(
            // createIfMissing（添加角色链路）：新角色无记录也无「当前绑定」，回落空串——
            // 这样任何候选都 ≠ boundVoice，确认键才能走到建记录分支（否则选锚点自身的
            // 标签会被「与当前绑定相同」守卫吞掉，新角色永远建不出来）
            CharacterRecordsFile.readCharacterVoice(
                effectiveRuleId, bindingKey
            ) ?: if (addMode) "" else config.speechRule.tag
        )
    }

    // ===== 角色管理互通（用户 09-12）：候选行 ⋮ 菜单=发音人标记 + 删除配置项 =====
    // 标记写 voice_marks.json（与角色管理 v10 同文件同字段，按标签 id 多选 toggle，❤️🚶😈）；
    // ===== 刷新分档：三把版本号钥匙（照角色管理 v10 的刷新粒度，判据=行集合是否变）=====
    // v10 对照：refreshFayinrenList()=纯数据重读；refreshCharacterData()=重读数据+只更新行内标签、
    // 不重建行；refreshCharacterList()=重建行。这里用三个独立 remember key 表达同一分档：
    // Compose 只重算挂了该 key 的表达式，拆开就等于"精确到该刷的那几项"；
    // 合成一把会连累无关重读（勾个标记不该去重查一遍 DB）。
    // ① 标记：只动 voice_marks.json（文件通道无观察者，靠版本号刷新）→ 顶部/行内标记
    var marksVersion by remember(entity.id) { mutableStateOf(0) }
    // 标记表一次读盘（10-05 性能：原候选行逐行 VoiceMarksFile.get 各读一遍整文件，
    // N 行=N 次读盘+JSON 解析，是「点开面板卡」主源之一）；marksVersion 自增时重读
    val marksMap = remember(effectiveRuleId, marksVersion) {
        VoiceMarksFile.readAll(effectiveRuleId)
    }
    // ② 行集合/池子：删除配置项 ⇒ 启用标签集合与候选池都变。DB 通道同样没有观察者，
    //    只能靠版本号驱动重组。参照 v10：filterAndShowVoiceList 每次调用前先 refreshFayinrenList()，
    //    所以那边删除后面板里的列表仍是实时的；这里原来只 remember(entity.id)，删完行还留着（假数据）。
    var dataVersion by remember(entity.id) { mutableStateOf(0) }
    // ③ 行内容/归属：行集合不变、行内文本变（换声落库改的就是某行的显示名/发音人 id）。
    //    挂它的派生值见下方 allConfigs / narrationCandidates / voiceOwners / boundConfigName；
    //    池子与启用标签集合只挂 ②，不为一行改名整份重算。
    var rowVersion by remember(entity.id) { mutableStateOf(0) }
    // 待删除确认的配置项（非空时弹确认弹窗）
    var deleteConfirmTarget by remember(entity.id) { mutableStateOf<SystemTtsV2?>(null) }

    // 全部配置项（换声候选 / 参数跟随目标查找共用）——数据重读层（v10 的 refreshFayinrenList 位）：
    // 任何一次刷新都重读，故两个版本号都挂
    val allConfigs = remember(entity.id, dataVersion, rowVersion) {
        dbm.systemTtsV2.getAllGroupWithTts().flatMap { it.list }
    }

    /** 按标签（tag id）查启用配置项（试听/当前发音人名/候选行displayName/参数跟随共用）——
     *  用户 09-12 定稿：匹配键=**tag（id）**，fayinren.json/characterRecords 存的都是 tag id。
     *  正常配置=**一个标签只启用一条**：换声即改写这条启用配置，该标签后续
     *  片段确定全换；「同 tag 多配置随机轮播」属误操作，引擎侧 random 只是兜底，勿当设计意图；
     *  tagName 是显示名不参与匹配（09-12 晚：tagName 兜底也移除，全链只认 tag）。
     *  10-05 性能：预建 tag→首条启用配置 查找表（原每次调用线性扫全部配置项，
     *  候选行逐行调用是「里面操作卡」主源之一）；语义与原 firstOrNull 完全一致 */
    val enabledConfigByTag = remember(entity.id, dataVersion, rowVersion) {
        val m = LinkedHashMap<String, SystemTtsV2>()
        allConfigs.forEach { item ->
            if (!item.isEnabled) return@forEach
            val t = (item.config as? TtsConfigurationDTO)?.speechRule?.tag ?: return@forEach
            if (t.isNotEmpty() && !m.containsKey(t)) m[t] = item
        }
        m
    }

    fun enabledConfigEntityByTag(tag: String): SystemTtsV2? {
        if (tag.isEmpty()) return null
        return enabledConfigByTag[tag]
    }

    /** 按发音人ID查配置项（旁白暂存候选的参数跟随目标） */
    fun narrationEntityByVoice(v: String): SystemTtsV2? =
        allConfigs.firstOrNull {
            ((it.config as? TtsConfigurationDTO)?.source as? PluginTtsSource)?.voice == v
        }

    // ===== 参数跟随目标（用户 09-10）：选择发音人后，音频参数区/终值/顶部试听全部
    // 跟随所选发音人对应的配置项——绑定模式=绑定(含暂存)标签的启用配置项；
    // 旁白=暂存候选的配置项；无暂存=本配置项。目标切换时三层草稿整体重载。=====
    var paramsTarget by remember(entity.id) { mutableStateOf(entity) }

    // 非绑定换声落库后的新显示名——entity 是 remember 的库内旧快照，头部「当前发音人」靠它
    // 立即跟上。09-17 起确认成功即关面板，正常路径上它已看不到效果（值随后随组合一起丢弃）；
    // 留着是因为口径改回「面板不关」时只需删掉那行 dismiss，头部取值链不用动。
    var appliedDisplayName by remember(entity.id) { mutableStateOf<String?>(null) }

    // 旁白/非多角色换声（对话绑定模式走 CharacterRecordsFile.rebind，两分支各自处理）：
    // 09-10 起连同当前参数草稿（=跟随所选发音人得来的值）一并写入本配置项，
    // 保证「确认」前后看到/听到的参数与实际生效一致
    fun applyVoice(selected: String) {
        voice = selected
        val sourceNow = (entity.config as? TtsConfigurationDTO)?.source as? PluginTtsSource
        // 09-12 修复（装机反馈"声音变了名字还是旧的"）：displayName 一并同步成目标发音人的
        // 配置项名——日志"显示名"段/主界面列表/弹窗头部全读 displayName，只写 voice 会出现
        // 「声音换了、日志和主界面还挂原发音人」。取名口径与弹窗头部一致（同 voice 的候选配置项名）
        val targetDisplayName = allConfigs.firstOrNull { c ->
            c.id != entity.id &&
                ((c.config as? TtsConfigurationDTO)?.source as? PluginTtsSource)?.voice == selected
        }?.displayName?.takeIf { it.isNotBlank() }
        val newConfig = sourceNow?.let { sn ->
            config.copy(
                source = sn.copy(voice = selected),
                audioParams = config.audioParams.copy(
                    speed = snapParam(speed), volume = snapParam(volume), pitch = snapParam(pitch),
                ),
            )
        }
        scope.launch {
            if (newConfig != null) withIO {
                dbm.systemTtsV2.update(
                    entity.copy(config = newConfig, displayName = targetDisplayName ?: entity.displayName)
                )
                SystemTtsService.notifyUpdateConfig()
            }
            // 弹窗头部即时跟上新名字（库已落，重开弹窗走库值）
            appliedDisplayName = targetDisplayName
            // 行内容变了、行集合没变：只让挂了 rowVersion 的派生值重读（v10 口径：换声后
            // 候选列表原地更新行文本，不重建列表）——旁白页那行的配置项名/发音人 id 立刻跟上
            rowVersion++
            // 参数跟随目标回到本配置项（已带新参数），后续调整继续作用于本条
            if (newConfig != null) paramsTarget =
                entity.copy(config = newConfig, displayName = targetDisplayName ?: entity.displayName)
            // 主界面定位（用户 09-09）：换完旁白发音人，主列表滚动到被改的配置项并短暂高亮
            if (sharedVM != null) sharedVM.pendingLocateConfigId.value = entity.id
            onChanged?.invoke("applied", selected)
            Toast.makeText(
                context,
                context.getString(R.string.log_panel_voice_applied),
                Toast.LENGTH_SHORT,
            ).show()
            // 用户 09-17：确认落库后关面板（同一处口径：确认=完成即退出）。旁白这条原来也继承
            // 日志快捷面板的「不关」，但面板盖着主列表时，上面那行 pendingLocateConfigId 的
            // 滚动/高亮全发生在面板背后——关掉才看得见「刚改的是哪条」。
            // 放在协程里、withIO 落库之后关：若先关再写，rememberCoroutineScope 会随面板
            // 一起取消，落库可能被腰斩。没落库（newConfig == null，如本地音效无插件源）则保持
            // 打开，别用「已关闭」谎报成功。
            if (newConfig != null) onDismissRequest()
        }
    }

    // 删除这条配置项（深夜再纠偏：粒度=「我点的这一条」——
    // 删「女青年01 - 晓晓」只删这条启用配置，同标签下没启用的残留一律不动）：
    // ① 删该配置项并清失效引擎缓存；
    // ② 仅当该标签已无其他**启用**配置时，才从 fayinren.json 移除该标签
    //    （标签还有启用配置就必须留在池子里）；
    // ③ 10-04 改（用户拍板）：标签删空时**立即**给当前书受影响角色改绑同类别新发音人
    //    （reassignVoicesForTag，选声照 1003 assignVoice）；不再等朗读时规则自愈。
    //    同类无候选（整类删空）时保持原状继续「tag + ⚠」（不再跨类别降级）；
    //    仅特殊男/特殊女例外，改用「男青年」「女青年」分类里的启用发音人。
    fun deletePreviewedConfig(target: SystemTtsV2) {
        val targetDto = target.config as? TtsConfigurationDTO ?: return
        val targetTag = targetDto.speechRule.tag
        val tagRuleId = effectiveRuleId
        scope.launch {
            var tagNowEmpty = false
            var reassignedCount = 0
            val deletedSelf = withIO {
                dbm.systemTtsV2.delete(target)
                runCatching { CachedEngineManager.removeEngine(targetDto.source) }
                val stillEnabled = dbm.systemTtsV2.allEnabled.any { item ->
                    val d = item.config as? TtsConfigurationDTO ?: return@any false
                    d.speechRule.tag == targetTag
                }
                if (!stillEnabled) {
                    tagNowEmpty = true
                    CharacterRecordsFile.removeFromPool(tagRuleId, targetTag)
                    // ③ 删除后启用集合（此时已不含被删标签）→ 立即重分配当前书受影响角色
                    val enabledTags = dbm.systemTtsV2.allEnabled.mapNotNull { item ->
                        (item.config as? TtsConfigurationDTO)?.speechRule?.tag?.takeIf { it.isNotEmpty() }
                    }.toSet()
                    reassignedCount = CharacterRecordsFile.reassignVoicesForTag(tagRuleId, targetTag, enabledTags)
                }
                target.id == entity.id
            }
            SystemTtsService.notifyUpdateConfig()
            onChanged?.invoke("deleted", targetTag)
            // 列表按最新数据重建（v10 口径：删完列表还在，而且是实时的）
            dataVersion++
            Toast.makeText(
                context,
                if (reassignedCount > 0) {
                    context.getString(R.string.role_voice_del_reassigned, target.displayName, reassignedCount)
                } else {
                    context.getString(R.string.role_voice_del_toast, target.displayName)
                },
                Toast.LENGTH_SHORT,
            ).show()
            // 被删的恰是暂存选中那条、且该标签再无启用配置：清掉暂存——
            // 否则「确认」会把这个已经查不到配置的标签写进角色记录（改绑到无启用配置的标签
            // 会掉进随机兜底，读声不可控，候选池本来就排除这种标签）
            if (tagNowEmpty && pendingVoice == targetTag) pendingVoice = null
            // 参数跟随目标落在这条上：改跟回本面板的锚点，避免「应用」写进一条已不存在的配置项
            if (paramsTarget.id == target.id) paramsTarget = entity
            // 本配置项自身被删：面板**不关**（照 v10：删除发音人后面板留着继续挑）——
            // 改为重解析锚点，同标签还有配置项就接替；一个都不剩则标记失效。
            // 写回该配置项的动作由确认键守卫拦下（非绑定分支才写它，绑定分支改写角色记录，不受影响）
            if (deletedSelf) {
                anchorVersion++
            } else if (tagNowEmpty && boundVoice == targetTag) {
                // 当前绑定恰是被删空标签：回落到本面板配置项自己的 tag（同初始化兜底；仅绑定分支有意义）
                boundVoice = config.speechRule.tag
            }
        }
    }

    // 插件元数据（轻量）：插件层草稿初值 + 终值路由判断用（随参数跟随目标走）
    var plugin by remember(entity.id) {
        mutableStateOf(source?.let { dbm.pluginDao.getMetaByPluginId(it.pluginId) })
    }
    var pluginSpeed by remember(entity.id) { mutableStateOf(1f) }
    var pluginVolume by remember(entity.id) { mutableStateOf(1f) }
    var pluginPitch by remember(entity.id) { mutableStateOf(1f) }
    LaunchedEffectOnce(entity.id) {
        source?.let { s ->
            runCatching {
                val loaded = dbm.pluginDao.getByPluginId(s.pluginId) ?: return@runCatching
                withMain {
                    plugin = loaded
                    pluginSpeed = snapParam(loaded.audioParams.speed)
                    pluginVolume = snapParam(loaded.audioParams.volume)
                    pluginPitch = snapParam(loaded.audioParams.pitch)
                }
            }
        }
    }

    // 12-10 订正（第 5 处漏恢复）：全局层语速/音量原来读 audioParamsSpeed/Volume —— 那两个字段
    // 已无消费方（播放读 speedUserScale/volumeUserScale），面板于是永远从 1.00 起播、调完也不回显。
    var globalSpeed by remember { mutableStateOf(SysTtsConfig.speedUserScale.coerceToRateRange()) }
    var globalVolume by remember { mutableStateOf(SysTtsConfig.volumeUserScale.coerceToRateRange()) }
    var globalPitch by remember { mutableStateOf(SysTtsConfig.audioParamsPitch.coerceToRateRange()) }

    // 按层脏标记（0919 按作用域版）：该层任一滑杆改动置 true，应用成功清除
    var cfgDirty by remember(entity.id) { mutableStateOf(false) }
    var pluginDirty by remember(entity.id) { mutableStateOf(false) }
    var globalDirty by remember(entity.id) { mutableStateOf(false) }

    // 暂存选择 → 参数跟随目标切换（含确认后/取消暂存的回退；初始运行顺带校正绑定模式目标）
    androidx.compose.runtime.LaunchedEffect(pendingVoice) {
        val pv = pendingVoice
        val target = when {
            isBindingMode -> enabledConfigEntityByTag(pv ?: boundVoice)
            pv != null -> narrationEntityByVoice(pv)
            else -> null
        } ?: return@LaunchedEffect
        if (target.id != paramsTarget.id) paramsTarget = target
    }

    // 目标切换：整体重载三层草稿（插件层随目标的插件走），脏标记复位
    androidx.compose.runtime.LaunchedEffect(paramsTarget.id) {
        if (paramsTarget.id == entity.id) return@LaunchedEffect
        val dto = paramsTarget.config as? TtsConfigurationDTO ?: return@LaunchedEffect
        val src = dto.source as? PluginTtsSource
        val loaded = src?.let { runCatching { dbm.pluginDao.getByPluginId(it.pluginId) }.getOrNull() }
        withMain {
            speed = snapParam(dto.audioParams.speed)
            volume = snapParam(dto.audioParams.volume)
            pitch = snapParam(dto.audioParams.pitch)
            plugin = loaded
            pluginSpeed = snapParam(loaded?.audioParams?.speed ?: 1f)
            pluginVolume = snapParam(loaded?.audioParams?.volume ?: 1f)
            pluginPitch = snapParam(loaded?.audioParams?.pitch ?: 1f)
            cfgDirty = false
            pluginDirty = false
            globalDirty = false
        }
    }

    /** 用当前草稿构造临时实体试听：未保存候选也先听，走统一试听链 */
    fun draftEntity(candidateVoice: String? = null): SystemTtsV2 {
        val v = candidateVoice ?: voice
        val renamed = if (v.isNotBlank() && v != (source?.voice ?: "")) v else displayName
        return entity.copy(
            displayName = renamed,
            config = config.copy(
                audioParams = config.audioParams.copy(speed = speed, volume = volume, pitch = pitch),
                source = source?.copy(voice = v) ?: config.source,
            ),
        )
    }

    /** 参数跟随目标+当前草稿构造试听实体（绑定模式顶部试听用） */
    fun draftParamsTarget(): SystemTtsV2 {
        val dto = paramsTarget.config as? TtsConfigurationDTO ?: return paramsTarget
        return paramsTarget.copy(
            config = dto.copy(
                audioParams = dto.audioParams.copy(
                    speed = speed, volume = volume, pitch = pitch,
                )
            )
        )
    }

    /** 作用域应用（0919 按作用域版）：该层三维一起落库——本项层写参数跟随目标，
     *  插件层写其插件，全局层写系统配置；接管判定已废除，所有层恒可调恒落库 */
    fun applyScope(layer: Int) {
        val targetDto = paramsTarget.config as? TtsConfigurationDTO ?: return
        val targetSource = targetDto.source as? PluginTtsSource
        scope.launch {
            withIO {
                if (layer == 0) {
                    val newConfig = targetDto.copy(
                        audioParams = targetDto.audioParams.copy(
                            speed = snapParam(speed), volume = snapParam(volume), pitch = snapParam(pitch),
                        )
                    )
                    dbm.systemTtsV2.update(paramsTarget.copy(config = newConfig))
                }
                if (layer == 1 && targetSource != null) {
                    // 12-09：改单列 UPDATE。整行 @Update 会把插件 JS（code 列）一起写回，
                    // 一旦手里那份 plugin 来自元数据副本（code 为空）就是 11-15 那种静默清空。
                    val pid = targetSource.pluginId
                    val current = dbm.pluginDao.getByPluginId(pid)?.audioParams ?: AudioParams()
                    dbm.pluginDao.updateAudioParams(
                        pluginId = pid,
                        params = current.copy(
                            speed = snapParam(pluginSpeed),
                            volume = snapParam(pluginVolume),
                            pitch = snapParam(pluginPitch),
                        ),
                    )
                    // 卡片"插件语速/音量"显示缓存失效
                    PluginDescriptor.invalidatePluginParamsCache(pid)
                }
                if (layer == 2) {
                    // 12-09：全局层直接接现行「总调节」字段（⋮ 全局音频参数同一对滑杆），
                    // 不另立 audioParamsSpeed/Volume，避免两处入口只有一处生效。音高仍用 audioParamsPitch。
                    SysTtsConfig.speedUserScale = snapParam(globalSpeed)
                    SysTtsConfig.volumeUserScale = snapParam(globalVolume)
                    SysTtsConfig.audioParamsPitch = snapParam(globalPitch)
                }
                SystemTtsService.notifyUpdateConfig()
            }
            when (layer) {
                0 -> cfgDirty = false
                1 -> pluginDirty = false
                else -> globalDirty = false
            }
            Toast.makeText(
                context,
                context.getString(R.string.audio_params_apply_dim_toast),
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    // 底部面板 + 统一定高（终版，三易其稿：居中弹窗 → 全屏对话框 → 高度自适应 → 定高）。
    // 高度自适应看着"不浪费"，实测有三个毛病：①两段内容量差一倍，切 tab 时面板长高/缩矮；
    // ②搜索框每敲一个字候选就少几条，面板跟着一缩一缩；③候选只剩一两条时面板塌成小条，
    // 像个 snackbar 不像面板。底部面板本该是个稳定的容器，故改成固定档位 72% 屏高。
    // 宽度不受影响：面板左右各让 16dp，360dp 屏上内容区仍是 328dp——与全屏方案相同，不会退回
    // 旧居中弹窗被 MD3 24dp 内边距挤成 275dp 的老毛病。
    // 仍是 Dialog 语义，**不改成 Activity**（密钥管理那条路）：角色管理插件靠 VoicePickerBus
    // 提交请求、弹窗内变化再经 notifyMutated 回喊 JS，跨页面会让这条回喊链变脆。
    // 关闭出口：✕ 或点遮罩（底部面板有 scrim，无需强制只在 ✕ 上）；确认动作仍留底部栏——
    // 换声段它是落库出口，面板定高后它就贴在面板底缘（不再"跟着内容浮上来"）。
    Dialog(
        onDismissRequest = onDismissRequest,
        // decorFitsSystemWindows = false：弹窗窗口走 edge-to-edge（应用本体是 enableEdgeToEdge），
        // 让遮罩真的盖住状态栏 / 导航栏区域；若保留默认 true，窗口会被系统栏内缩，状态栏一带
        // 会露出没被压暗的上一个界面。
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                // 键盘让位：decorFitsSystemWindows=false 后窗口不再被 IME 顶起，换声区一弹键盘，
                // 候选列表下半截会被盖住。面板底对齐，imePadding 让它整体浮到键盘之上。
                .imePadding(),
            contentAlignment = Alignment.BottomCenter,
        ) {
            // ⚠️ 高度基准必须取「弹窗窗口的真实可用高」，**不能**用 Configuration.screenHeightDp
            //（实锤「面板里看不到确认键」的根因）：screenHeightDp 来自设备显示配置，
            // 与弹窗窗口实际拿到的高度不一定相等，偏大时面板底缘被顶出屏幕——而底栏正在面板最下缘，
            // 于是整条「取消/确认」看不见也点不到。BoxWithConstraints 拿的是本窗口的真实约束，
            // 面板高恒由它派生，结构上不可能超出可视区。
            BoxWithConstraints(
                Modifier.fillMaxSize(),
                contentAlignment = Alignment.BottomCenter,
            ) {
            // 统一定高档位 88% 可用高（拍板 72%→88%）：头部四层（标题 / 分段 /
            // 当前发音人+终值 / 分类+搜索）重构后全部固定不滚，候选列表仍能露约 8 行，
            // 接近真·底部弹窗的体量；键盘弹出时外层 imePadding 已先把可用高收掉，
            // 面板随之变矮，不会顶出屏幕。
            val sheetHeight = maxHeight * 0.88f
            // 关闭热区：面板以外的区域点一下即关（全屏方案铺满时无 scrim 可点，只能靠 ✕）。
            // 不填色——压暗交给 Dialog 窗口自带的 dim（Compose Dialog 固定带，DialogProperties
            // 没有 dimAmount 可调），自绘一层会与它叠加成过暗
            Box(
                Modifier
                    .fillMaxSize()
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() },
                    ) { onDismissRequest() }
            )
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(sheetHeight),
                // M3 底部面板：仅顶部两角 28dp 圆角，底边贴屏——系统栏间距交给内层 Column 的
                // navigationBarsPadding，面板本体不缩，视觉上仍是「从底部升起」
                shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
                // 面板底改近白（10-12 用户令，D 案）：原 surfaceContainerHigh 是中绿档，整屏铺绿
                // 被用户判「丑到出奇」。改用 surfaceContainerLow（=卡片底色档）——
                // 全站 13 个底部面板里 10 个走的就是官方默认（=Low），本弹窗并进多数派；
                // 广场 / 分类入库两个大面板同步改到同档，三个「大面板」观感一致（4 处一起改）。
                // 绿色只留在分类胶囊、选中项、「最终：语速…」这些点缀上，层级反而更清楚
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                Column(Modifier.navigationBarsPadding()) {
                    // 拖拽把（「做成底部弹窗的样式」）：M3 底部弹窗的识别特征就是
                    // 顶部这条 4dp×32dp 抓手。本面板是 Dialog 自绘的（插件桥靠 VoicePickerBus +
                    // Dialog 语义回喊 JS，不能换 Activity），所以它只是形态标记、不可拖动——
                    // 真拖拽版要换 ModalBottomSheet，留作下一轮（换了要重验那条回喊链）。
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier
                                .size(width = 32.dp, height = 4.dp)
                                .background(
                                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                                    AppShapes.xs,
                                )
                        )
                    }
                    // 紧凑标题行：一行「标题 + ✕」，宽度与内容对齐。
                    // 原 TopAppBar 是 M3 一级页面语汇（64dp 通栏 + 22sp 大标题 + 通栏分割线），
                    // 弹窗借来用会读成「App 的一个页面」，且它与底栏相距一屏、把内容夹在中间。
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            // 角色卡形态（终版，三易其稿：标题右侧→小字行→标题本身）：
                            // 带角色名时标题显示「角色卡（角色名）」——「角色卡」明说身份，名字绿色加粗
                            // 与「最终」行呼应；无角色名（旁白/本地音效槽位等）统一叫「信息卡」，与角色卡成对。
                            // 调用方自传标题已废除；超长省略号截断，标题槽单行不被挤。
                            // 添加角色模式：名字来自弹窗内填写框实时跟随，未输入时显示「添加角色」
                            val titleBadgeLive = when {
                                titleBadge.isNotBlank() -> titleBadge
                                addMode && inputName.isNotBlank() -> inputName.trim()
                                else -> ""
                            }
                            if (titleBadgeLive.isNotBlank()) {
                                // 模板走 R.string（三处同写），名字段做主色加粗 span
                                val tpl = stringResource(R.string.voice_picker_role_card)
                                val open = tpl.substringBefore("%1\$s")
                                val close = tpl.substringAfter("%1\$s")
                                Text(
                                    buildAnnotatedString {
                                        append(open)
                                        withStyle(
                                            SpanStyle(
                                                fontWeight = FontWeight.SemiBold,
                                                color = MaterialTheme.colorScheme.primary,
                                            )
                                        ) {
                                            append(titleBadgeLive)
                                        }
                                        append(close)
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Clip,
                                )
                            } else if (addMode) {
                                Text(stringResource(R.string.role_add_char_title))
                            } else {
                                Text(stringResource(R.string.voice_picker_info_card))
                            }
                        }
                        // 确认键挪进标题行（拍板方案 A）：底栏贴面板底缘，Dialog 窗口
                        // 拿不到导航栏 insets，两轮修复（窗口真实可用高定高 / 20dp 保底间隙）都压不住
                        // 「确认键被裁」，顶部锚定结构性免疫。仅换声区显示（音频参数各块自带
                        // 重置/应用，不需要统一确认）；✕ / 点遮罩=取消，原底部「取消」不再重复出现
                        if (panelTab == 0) {
                            TextButton(
                                onClick = {
                                    val selected = pendingVoice
                                    if (selected == null) {
                                        // 11-23：静默出口留痕。只切分类不点候选行，确认键
                                        // 只弹一句提示就 return，不写盘——事后无从判定是它。
                                        CharacterRecordsFile.traceVoiceNoop(
                                            "未选中音色（只切了分类、没点候选行）",
                                            bindingKey,
                                            boundVoice,
                                            "mode=${if (isBindingMode) "binding" else "apply"} tab=$panelTab",
                                        )
                                        Toast.makeText(
                                            context,
                                            context.getString(R.string.voice_picker_need_pick),
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                        return@TextButton
                                    }
                                    if (addMode && inputName.isBlank()) {
                                        CharacterRecordsFile.traceVoiceNoop(
                                            "新增/释放角色但名字为空",
                                            inputName,
                                            boundVoice,
                                            "selected=$selected",
                                        )
                                        Toast.makeText(
                                            context,
                                            context.getString(R.string.voice_picker_need_name),
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                        return@TextButton
                                    }
                                    // 锚点配置项已被删且同标签再无配置项：非绑定分支要写回该配置项，
                                    // 落库会打空（更新不存在的行=静默无操作，却弹「已应用」）——拦住并说清。
                                    // 绑定/添加分支改写 characterRecords 里的角色记录，不依赖锚点，照常放行。
                                    if (anchorMissing && !isBindingMode && !addMode) {
                                        CharacterRecordsFile.traceVoiceNoop(
                                            "锚点配置项已删、无同标签配置（非绑定分支拒写）",
                                            bindingKey,
                                            boundVoice,
                                            "selected=$selected",
                                        )
                                        Toast.makeText(
                                            context,
                                            context.getString(R.string.voice_picker_anchor_deleted),
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                        return@TextButton
                                    }
                                    when {
                                        // 添加角色 / 释放并固定：都要在 characterRecords.json 里落一条
                                        // voice=所选 tag id 的记录，成功后自动关弹窗。
                                        // - 添加：addCharacter 建新记录，同名已存在返回 false（确认键已拦空名）
                                        // - 释放并固定：releaseAndFix 先把该名字从原角色解绑、
                                        //   再另立门户写记录；名字已定（不显示输入框），用户只需选发音人
                                        addMode -> {
                                            val n = inputName.trim()
                                            val isRelease = releaseOwnerName.isNotBlank()
                                            // 发音人显示名口径与弹窗头部/候选行一致（同 tag 的启用配置项名）：
                                            // 不在 Toast 里抛 tag id（文案一律走 R.string 三处同写，
                                            // 这里原来硬编码中文、且原样打印 tag id）
                                            val shown = enabledConfigEntityByTag(selected)?.displayName ?: selected
                                            scope.launch {
                                                val ok = withIO {
                                                    if (isRelease) CharacterRecordsFile.releaseAndFix(
                                                        effectiveRuleId, releaseOwnerName, n, selected,
                                                    ) else CharacterRecordsFile.addCharacter(
                                                        effectiveRuleId, n, selected,
                                                    )
                                                }
                                                if (!ok) {
                                                    CharacterRecordsFile.traceVoiceNoop(
                                                        if (isRelease) "释放并固定失败（releaseAndFix=false）"
                                                        else "新增角色失败（addCharacter=false，同名已存在？）",
                                                        n,
                                                        boundVoice,
                                                        "selected=$selected",
                                                    )
                                                }
                                                if (ok) {
                                                    onChanged?.invoke("applied", selected)
                                                    onDismissRequest()
                                                }
                                                pendingVoice = null
                                                Toast.makeText(
                                                    context,
                                                    when {
                                                        // 释放成功=「已释放并固定：名，发音人：X」
                                                        ok && isRelease -> context.getString(
                                                            R.string.role_release_fixed_toast, n, shown,
                                                        )
                                                        // 新增成功=「角色卡（名）已换为 X」
                                                        ok -> context.getString(R.string.role_add_char_ok, n, shown)
                                                        // 释放失败（原角色/名字对不上）=通用失败；新增失败=角色名已存在
                                                        isRelease -> context.getString(R.string.role_list_failed)
                                                        else -> context.getString(R.string.role_add_char_exists, n, shown)
                                                    },
                                                    Toast.LENGTH_SHORT,
                                                ).show()
                                            }
                                        }
                                        isBindingMode -> {
                                        // 绑定模式：改写 characterRecords.json（与角色管理同文件同字段）；
                                        // groupBindingKeys 非空=整组换声（内置角色列表组头入口，逐个 rebind 组内角色）
                                        // 选的还是当前绑定的那条：原来静默 return（看着像点了没反应），
                                        // 改给一句 Toast 说明——角色卡第一行自带 ✓，很容易点到它
                                        if (selected == boundVoice) {
                                            CharacterRecordsFile.traceVoiceNoop(
                                                "所选即当前绑定（点到带 ✓ 的那条）",
                                                bindingKey,
                                                boundVoice,
                                                "selected=$selected",
                                            )
                                            pendingVoice = null
                                            Toast.makeText(
                                                context,
                                                context.getString(R.string.voice_picker_same_voice),
                                                Toast.LENGTH_SHORT,
                                            ).show()
                                            return@TextButton
                                        }
                                        val targets = if (groupBindingKeys.isNotEmpty()) groupBindingKeys else listOf(bindingKey)
                                        scope.launch {
                                            var okCount = 0
                                            withIO {
                                                targets.forEach { name ->
                                                    if (CharacterRecordsFile.rebind(
                                                            effectiveRuleId, name, selected,
                                                        )
                                                    ) okCount++
                                                }
                                            }
                                            val ok = okCount > 0
                                            if (!ok) {
                                                // 11-23：rebind 全灭的静默出口——角色名在文件里
                                                // 定位不到（改名/合并后过期）或规则目录/文件缺失。
                                                // 以前只有一句 Toast，debug.log 里零痕迹。
                                                CharacterRecordsFile.traceVoiceNoop(
                                                    "rebind 返回 false（角色定位不到/规则文件缺失）",
                                                    bindingKey,
                                                    boundVoice,
                                                    "selected=$selected targets=${targets.size} okCount=$okCount",
                                                )
                                            }
                                            if (ok) {
                                                boundVoice = selected
                                                onChanged?.invoke("applied", selected)
                                                // 用户 09-17：确认成功即关面板。原来的「确认后不关」
                                                // 是日志快捷面板时代（ed5a2c2 抽类时行为零变化带来的）
                                                // ——那会儿是「边看日志边连着改声」，现在换声是主入口，
                                                // 改完该退出去看角色列表/主列表
                                                onDismissRequest()
                                            }
                                            pendingVoice = null
                                            Toast.makeText(
                                                context,
                                                when {
                                                    !ok -> context.getString(R.string.log_panel_rebind_failed)
                                                    targets.size > 1 -> "已将 ${okCount}/${targets.size} 个角色换为 " +
                                                        (if (isLocalSoundSlot) localSoundSlotLabel(selected) else selected)
                                                    else -> "已将「$bindingKey」的发音人换为 " +
                                                        (if (isLocalSoundSlot) localSoundSlotLabel(selected) else selected)
                                                },
                                                Toast.LENGTH_SHORT,
                                            ).show()
                                        }
                                        }
                                        else -> {
                                            // 旁白/其他：写配置项 voice
                                            applyVoice(selected)
                                            pendingVoice = null
                                        }
                                    }
                                },
                            ) {
                                // ⚠️ 不用 enabled 灰键（「选了角色无法确认」）：灰键说不出为
                                // 什么是灰的，键在又按不动更像坏了。恒可点 + 前置条件各给一句 Toast；
                                Text(stringResource(R.string.confirm))
                            }
                        }
                        // 关闭键：全屏对话框规范里导航位只用 ✕（不用 ←，← 会暗示「保存后返回」）；
                        // 底部面板同理——关闭走 ✕ / 点遮罩，不设「返回」语义。
                        IconButton(onClick = onDismissRequest) {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = stringResource(R.string.cancel)
                            )
                        }
                    }
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
                    )
            Column(
                Modifier
                    .fillMaxWidth()
                    // 面板定高后内容区吃掉整块剩余高度（weight）——短内容的那片留白落在"内容区
                    // 之内"，底栏仍贴面板底；若沿用 heightIn(max) + 内容自然高，底栏会跟着短内容
                    // 浮到面板中间、下面空一块，比留白更难看
                    .weight(1f)
                    // 左右统一 16dp：顶部 / 换声区 / 音频参数区共用一条左边线
                    .padding(horizontal = 16.dp)
                    // ⚠️ 本区**不再**整体 verticalScroll（重构）：原来它挂着一层
                    // verticalScroll、候选列表自己又挂一层 → 两层嵌套滚动，手势互相抢。表现是
                    // ①上滑先滚列表，列表只有外层分给它的那点高度（约 5 行）＝「上滑空间太小」；
                    // ②列表滚到底后手势链到外层，把标题以下的头部整块卷出视野＝「上方都隐藏了」。
                    // 现在改成"定头 + 单滚动"：本 Column 不滚，只有候选列表（或音频参数段）
                    // 用 weight(1f) 吃满剩余高度并自带内滚，头部四层永远在视野里。
            ) {
            // 添加角色模式：顶部第一行=角色名填写框（描边=可输入，与搜索框同语汇）
            // 释放模式不显示（名字已定，标题「角色卡（名字）」已表明释放对象）
            if (addMode && releaseOwnerName.isBlank()) {
                OutlinedTextField(
                    value = inputName,
                    onValueChange = { inputName = it },
                    label = { Text(stringResource(R.string.role_add_char_input)) },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            // ===== 绑定模式数据准备（10-06 上移：顶部「一键换」与「换分类即随机」共用）=====
            // 分类口径（10-05 用户：与编辑页标签选择弹窗 TagSwitchDialog 一字同口径）——
            // 来源=规则 tags 表（tag id→显示名 tagName，权威；未加载/无记录回落 tag id，
            // tag id 本身即「汉字+序号」形态）；分组=显示名剥尾数字（「女青年01」→「女青年」，
            // extractTagCategory 同款正则）；书面名一律按 tagName。
            // 原硬编码 14 类白名单废弃——对话/括号/音效等非白名单前缀按标签口径照常成组
            fun tagDisplayName(tag: String): String = ruleTags?.get(tag) ?: tag
            fun tagCategoryOf(tag: String): String = extractTagCategory(tagDisplayName(tag))
            // 改绑到无启用配置的标签会掉进随机兜底，读声不可控，必须排除
            // （用户 09-12 定稿：池子/记录存的都是 tag id，启用标签集合只收 tag，
            //   tagName 兜底已移除——全链只认 tag）
            val enabledTags = remember(entity.id, dataVersion, rowVersion) {
                allConfigs.filter { it.isEnabled }
                    .mapNotNull {
                        (it.config as? TtsConfigurationDTO)?.speechRule?.tag
                            ?.takeIf { t -> t.isNotEmpty() }
                    }.toMutableSet()
            }
            // 候选池（27 改，用户令 11-10「就是在启用配置里面选呀。没启用你选啥选？
            // 你也识别不出来呀」「这两个难道不是一致的吗？只有启用了才会在发音人 JSON 里」）。
            //
            // ## 从「交集」改为「只认启用配置」
            //
            // 原：poolEnabled = fayinren.json ∩ enabledTags
            // 现：poolEnabled = enabledTags（角色槽位）/ 音效槽位子集
            //
            // ## 为什么交集是错的
            //
            // fayinren.json 由**规则脚本运行时生成**（朗读规则 handleText 里
            // `ttsrv.writeTxtFile("fayinren.json", …)`），内容 = characterManager.availableVoices
            // = 硬编 GENSHIN_CHARACTERS + duihua 动态解析。它与"启用配置"口径不同，会分叉：
            //   ① 规则版本不同步：脚本更新后硬编标签变了，文件要等规则跑过才覆写（期间是旧内容）
            //   ② CONFIG.saveVoicesToFile ≠ 1：文件干脆不写，永远停在老快照
            //   ③ duihua 动态标签解析失败：那批标签进不了池子
            // 三者任一成立，「已启用、规则也认得」的发音人就被挡在候选池外 ——
            // 用户实测「启用了却永远随不到、只在特定几个里跳」正是这个原因。
            //
            // ## 为什么只认启用配置是安全的
            //
            // 能建出「启用配置」本身就证明该发音人可用（配置里带着 tag、插件、参数，
            // 朗读链走的是配置而不是这个池子文件）；池子文件只是一个"规则认得哪些标签"的快照。
            // 故候选池取启用配置全集，既不会选中不可用的发音人，又能覆盖用户真正配过的那批。
            //
            // 音效槽位（localSoundN）本来就绕开池子、直接在启用配置里枚举同族槽位，逻辑不变。
            val poolEnabled = if (isLocalSoundSlot) {
                enabledTags.filter { LOCAL_SOUND_TAG.matches(it) }
            } else {
                enabledTags.toList()
            }
            var selectedCategory by remember(entity.id, ruleTags) {
                // 默认选中配置项当前标签所属分类（显示名现查剥尾号；ruleTags 异步到达后重算）
                // 锚点缺失（标签的发音人已删光）时以角色当前绑定 tag 定分类——该分类若已无
                // 候选，下方 effectiveCategory 会回落「全部」，不会出现空列表卡住。
                val defaultTag = if (anchorMissing && anchorTag.isNotBlank()) anchorTag else config.speechRule.tag
                mutableStateOf(
                    defaultTag.takeIf { it.isNotEmpty() }?.let { tagCategoryOf(it) }
                )
            }
            var tagSearch by remember(entity.id) { mutableStateOf("") }
            // 下拉项带括号项数（不含搜索过滤，选分类前就知道各范围有多少可选）；
            // 0 项分类直接隐藏（用户 09-11 晚改，替代 09-09「不标数量」——不标会被误读成
            // 信息缺失，没货的分类干脆不列）；「全部」恒在首位。
            // 分类顺序=tags 原始迭代顺序（JS 定义序，首现收集不重排）——与标签选择弹窗
            // 同一顺序来源；ruleTags 未加载时按候选 tag id 序兜底。
            val categoryCounts = poolEnabled.groupingBy { tagCategoryOf(it) }.eachCount()
            val categoryOrder = (ruleTags?.keys ?: poolEnabled.asIterable())
                .map { tagCategoryOf(it) }.distinct()
            val categoryOptions: List<Pair<String, String>> =
                listOf("" to "全部") +
                    categoryOrder.filter { (categoryCounts[it] ?: 0) > 0 }.map { it to it }
            val categoryEntries = categoryOptions.map { (key, label) ->
                val n = if (key.isEmpty()) poolEnabled.size else categoryCounts[key] ?: 0
                "$label（${n}项）"
            }
            // 当前选中分类若恰好 0 项（该分类已被隐藏），视同「全部」——
            // 原 AppSpinner 会自动回落到第一项（见下），换状态条后由这里兜底，语义不变
            val effectiveCategory = selectedCategory?.takeIf { key ->
                categoryOptions.any { it.first == key }
            }
            // 搜索词同时匹配「标签名」与「配置项名」（用户 09-11 晚：记忆里是"女青年01晓晓"，
            // 原先只匹配标签名，搜"晓晓"搜不到）。候选行现在只显示配置项名（09-13 去序号），
            // 但按标签名搜仍应命中，故匹配范围保持两者并集。
            fun tagHitSearch(tag: String, search: String): Boolean =
                search.isBlank() || tag.contains(search) ||
                    tagDisplayName(tag).contains(search) ||
                    enabledConfigEntityByTag(tag)?.displayName?.contains(search) == true
            fun candidateMatches(tag: String): Boolean =
                (effectiveCategory == null || tagCategoryOf(tag) == effectiveCategory) &&
                    tagHitSearch(tag, tagSearch)
            // 随机取一个（10-06「换分类即随机」/ 顶部「一键换」共用）。
            //
            // ## 26 改（用户令 11-10）：排除「已被其他角色占用」的发音人
            //
            // 用户原话：「比如说它是女青年01，如果女青年列表里面有女青年05和06都是已用，
            // 那随机绝对不能选05和06，而是除了01、05、06之外的进行随机挑选」。
            //
            // 原实现只排除了 exclude（当前这一个），**没排除被别的角色占用的**——
            // 于是随机经常落到已用的发音人上，等于白随机一次（用户还得手动再点）。
            //
            // 占用判定与候选行「已用」徽章**同源**（voiceOwners：characterRecords.json 的
            // voice→角色名表）：某 tag 的 owner 里存在「不是本角色（bindingKey）」的名字
            // 即视为被占用。仅绑定模式有意义——非绑定模式（旁白/音效槽）没有"角色占用"概念。
            //
            // ## 关于"随机不随机"
            //
            // 用户还反馈「之前那个随机选不是很随机，很多都没选过，只在特定几个里来回跳」。
            // 根因不是 randomOrNull（那是标准 Random，足够均匀），而是**可用池太小**：
            // 原逻辑把已用的也留在池里，真随机时它们占掉命中率，用户看到"选来选去还是那几个"。
            // 排除已用后池子变干净，命中分布自然铺开。
            // 另：poolEnabled 本身已过滤「只保留有启用配置的标签」，这是正确的候选边界。

            // 占用表（方案A）：characterRecords.json 里 voice→角色名列表，
            // 与角色管理插件「已分配」徽章同源同口径。
            // 26 改：从 LazyColumn 内提到此处——随机选声要读它（排除已用），
            // 原位置在候选列表的 item 作用域里，pickRandomIn 够不到。
            // remember 键不变（entity/dataVersion/rowVersion），缓存语义与之前一致。
            val voiceOwners = remember(entity.id, dataVersion, rowVersion) {
                CharacterRecordsFile.readVoiceOwnerMap(effectiveRuleId)
            }

            // 占用计数（不含本角色自己）：tag → 被多少个**其他**角色绑定。
            //   owner 列表里「不是 bindingKey 的名字」才计数，所以本角色自己不算占用。
            // 非绑定模式（旁白/音效槽）没有"角色占用"概念，返回空表（全部按 0 计）。
            // ⚠️ 这里**不能**引 exclude——那是 pickRandomIn 的入参，在此作用域不存在；
            //    "排除当前这一个"在 filter 里用 it != exclude 单独判即可。
            val voiceUsage: Map<String, Int> = if (isBindingMode) {
                voiceOwners.mapValues { (_, names) -> names.count { it != bindingKey } }
            } else emptyMap()

            // ## 30 改（用户令 11-10）：面板随机改成**三级**，与改绑链 `pickCategoryVoice` 完全同口径
            //
            // 29 改是两级（未占用 → 全量随便挑）。用户发现最后一档是"盲选"：
            // 该分类全被占满时，被 1 个角色用的和被 6 个角色用的候选机会均等，
            // 于是随机出来还是老撞"大家都在用的那几个"。改绑链那边一直按 usage 计数挑最少的，
            // 面板现在也照这个口径来：
            //   ① 有**没人用**的候选 → 在其中均匀随机（优先空闲）
            //   ② 全被用过 → 取**用得最少**的那一档，只在档内均匀随机
            //      （不再像 29 改那样在整个候选池里盲抽，避免堆在热门发音人上）
            // 计数排除本角色自己（voiceUsage 已按 bindingKey 扣掉），所以"自己当前这个"
            // 不会把自己算成占用；exclude 仍单独排除当前项，避免随机到原地不动。
            fun pickRandomIn(category: String?, search: String, exclude: String?): String? {
                val base = poolEnabled.filter {
                    it != exclude &&
                        (category == null || tagCategoryOf(it) == category) &&
                        tagHitSearch(it, search)
                }
                if (base.isEmpty()) return null
                val free = base.filter { (voiceUsage[it] ?: 0) == 0 }
                if (free.isNotEmpty()) return free.randomOrNull()
                val minUse = base.minOf { voiceUsage[it] ?: 0 }
                return base.filter { (voiceUsage[it] ?: 0) == minUse }.randomOrNull()
            }
            // 显示名限长（12-06 改口径）：吃设置页「限制显示名称长度」滑杆，0=不限；
            // 候选行/顶部当前发音人/Toast 三处同一份，与主列表卡片、日志显示名全站一口径。
            // 走 limitByNameWidth：按显示宽度限宽 + 只丢"显示不全"的段
            //（半截竖线「｜女」、半截括号「(P」一律整段不要，用户令「这肯定不允许」）。
            // 只截显示、不动数据（真音已验 | MINI_MAX 这类后缀原样保留在库里）
            val displayNameLimit = AppConfig.limitNameLength.value
            fun limitName(name: String): String =
                if (displayNameLimit == 0) name else name.limitByNameWidth(displayNameLimit)
            // 随机结果落暂存 + 简洁提示（用户 10-06：点后再弹提示，不设常驻提示词）；
            // 换分类触发时范围空属正常（该分类只有当前这一个），静默不打扰
            fun applyRandomPick(pick: String?, silentIfEmpty: Boolean) {
                if (pick == null) {
                    // 11-23：留痕（这里原先只有一句 Toast，且换分类触发时连 Toast 都没有）
                    CharacterRecordsFile.traceVoiceNoop(
                        "随机无候选", bindingKey, boundVoice,
                        "搜索=「$tagSearch」 分类=${selectedCategory ?: "全部"}",
                    )
                    if (!silentIfEmpty) Toast.makeText(
                        context, "当前范围没有可随机候选", Toast.LENGTH_SHORT
                    ).show()
                    return
                }
                pendingVoice = pick
                val name = limitName(enabledConfigEntityByTag(pick)?.displayName ?: pick)
                Toast.makeText(context, "已随机：$name", Toast.LENGTH_SHORT).show()
            }

            // ===== 顶部块（用户 09-09 重排）：当前发音人 + 试听 + 终值 =====
            // 发音人名跟随暂存选择（09-10 参数跟随）：暂存了候选就先显示候选对应的配置项名
            val boundConfigName = remember(entity.id, boundVoice, pendingVoice, dataVersion, rowVersion) {
                if (isBindingMode) {
                    val tag = pendingVoice ?: boundVoice
                    limitName(enabledConfigEntityByTag(tag)?.displayName ?: tag)
                } else ""
            }
            val pendingName = pendingVoice
                ?.takeIf { !isBindingMode }
                ?.let { narrationEntityByVoice(it)?.displayName }
            // 顶部名字也吃限长（10-06 用户令：设完全生效）；remember 内读 Compose 快照态安全
            //（快照读，滑杆改动触发重组重算）
            val currentVoiceName = limitName(
                if (isBindingMode) boundConfigName
                else pendingName ?: appliedDisplayName ?: entity.displayName
            )
            // 顶部当前发音人：点亮标记 emoji 跟在名字后（用户 09-12 晚拍板"放后面"）——
            // 键与候选行同口径：绑定=绑定/暂存的 tag，非绑定=当前 voice；未点亮不占位。
            // 09-17 加 ⋮ 后非绑定并入暂存：顶部显示的名字本就跟随暂存候选（currentVoiceName 的
            // pendingName 一支），标记若还盯着已落库的 voice，暂存着 B 却把标记打到 A 上——
            // ⋮ 一出现，这个不一致就从"看不见"变成"点得到"，故与显示名统一取暂存优先。
            val topMarkKey = if (isBindingMode) (pendingVoice ?: boundVoice)
            else pendingVoice ?: voice
            // 当前发音人分类标签（11-09 用户令「当前发音人也要显示分类+标签形式」）：
            // 键与标记同源（绑定=绑定/暂存 tag，非绑定=当前 voice）；照角色列表口径
            // 只放分类 tag id（女青年01），点击=确认把暂存落到该标签（同无操作提示）、
            // 长按=随机换同分类（🎲 直键退役，长按即入口）；单例类别/非绑定无候选不响应
            // （11-09 装机版终稿：分类标签框/长按随机换声均退役——topCategoryTag/
            // topCategoryClickable 已删；随机换声走恢复的 🎲 直键）
            // 插件名缀尾（11-08 用户令「换声面板也需要插件名…显示插件的四个字」；
            // 11-10 口径改为遇符号即切，见 String.limitByDisplayWidth）：
            // 与角色列表注释行同口径——前 4 码点、全角｜替换；随暂存目标走（跟随目标配置项
            // 的插件，暂存换了发音人但同插件则不变；查不到插件/本地音效=不显示）
            val topPluginName = remember(topMarkKey, paramsTarget.id, dataVersion) {
                // config 静态类型是 IConfiguration（无 source），先 as? TtsConfigurationDTO
                //（CI 实锤 RoleListScreen :538 同款错误，同类同修）
                val src = (paramsTarget.config as? TtsConfigurationDTO)?.source as? PluginTtsSource
                src?.let { dbm.pluginDao.getMetaByPluginId(it.pluginId)?.name }
                    ?.limitByDisplayWidth()
                    ?.takeUnless { it.isBlank() }
            }
            val topMarks = remember(topMarkKey, marksMap) {
                if (topMarkKey.isBlank()) emptyList()
                else marksMap[topMarkKey] ?: emptyList()
            }
            // 顶部 ⋮ 的删除目标（用户 09-17 方案A）：与上面「当前发音人」的显示名**同源**——
            // 显示谁就删谁。绑定=当前绑定/暂存标签的启用配置项（与候选行 ⋮、与显示名同一口径）；
            // 非绑定=暂存候选那条配置项，无暂存则本面板这条。
            // 锚点已被删且无接替时（anchorMissing）本配置项已不在库，不给删——菜单项 disabled。
            val topDeleteTarget = if (isBindingMode) enabledConfigEntityByTag(pendingVoice ?: boundVoice)
            else pendingVoice?.let { narrationEntityByVoice(it) } ?: entity.takeIf { !anchorMissing }
            // 09-11 重排（用户拍板）：「当前发音人」小标签独占一行，▶ 键与发音人名同一行
            //（此前 ▶ 垂直居中在两行文字块上，与名字行错位）；名字加省略号防长名硬裁
            // 方案A 强调块退役（10-12 用户令「当前发音人下的底色去掉」）：Surface 垫底撤，
            // 结构照旧（标签行+名字行），无底不加内衬
            if (!addMode) {
            // 11-11 用户令「该紧的不紧、该松的不松」：这一块原来四种高度互不相干——
            // 标题贴死名字(0dp)、名字到第二行被 48dp 按钮盒撑出一大块、到终值又只剩 2dp。
            // 定稿按「标题贴值、组与组之间才松」重排：标题底 2、第二行上下各 6、终值 top 8/bottom 4。
            // 11-11 垂直间距统一：本块只留上边距 7dp（与外层分隔），底部归零——
            // 原本上下各 7dp，底部那 7dp 会与第二行的 6dp、分段的 8dp 叠成 21dp。
            Column(Modifier.fillMaxWidth().padding(top = 7.dp)) {
                // 第一行（11-09 用户令装机版终稿）：显示名 + 已点亮标记 emoji + 🎲 + ▶ + ⋮。
                // 分类/标签框彻底撤掉（用户令「分类也不能要，直接显示显示名」）；🎲 恢复
                // （长按标签随机换声作废）；无对勾（当前发音人不标 ✓）；标记 emoji 紧跟
                // 显示名后（点击取消，QQ 式）
                // ===== 23 改：顶部改成固定两行（用户令 11-10）=====
                //   第一行 = 显示名 + 标记 emoji，**必须放得下一行**（放不下就缩名字 + 省略号）
                //   第二行 = 插件名（左） + 🎲 ▶ ⋮（右）
                // 为什么这么改：16sp 半粗大字名字 + 插件名 + emoji + 三个按钮挤一行时，
                // 名字会被压到只剩几个字；拆两行后名字独占整行宽度（328dp≈20 个汉字），
                // 按钮移到第二行右端，两者互不抢空间。
                Column(Modifier.fillMaxWidth()) {
                // 11-11 用户令（三行结构定稿）：第一行只放「当前发音人」标签，
                // 显示名 + emoji + 🎲▶⋮ 一起下移到第二行。
                // 沿革：标签曾与名字同行并加冒号（"当前发音人：然月"），但标签独占一行时
                // 后面没有值跟着，冒号就没有意义，故一并撤掉。
                Text(
                    "当前发音人",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    // 11-11 用户令「当前发音人跟下方的显示名行间距算窄吗」→ 补 2dp。
                    // 这里原本 0dp，靠两行行高留白（标签16 + 名字24）撑出约 4~5dp；
                    // 补 2dp 后视觉约 6~7dp，与下方「名字行 → 插件名行」的 4dp 节奏一致。
                    modifier = Modifier.padding(bottom = 2.dp),
                )
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    // 显示名（大字半粗；吃剩余宽度先缩，emoji 钉右不参与省略）
                    // 11-09 用户令一行式：插件名缀在显示名后（「显示名 · 插件名」一行放完，
                    // 用户怕字号大放不下——超宽时只缩显示名，插件名 outline 小字钉住永不截）
                    // 11-10 二十六改（用户点名「换声面板显示名的省略你处理了吗」）：
                    // 顶部「当前发音人」原名也吃 Ellipsis（带 "…"）。用户已多次明确
                    // 「超过就直接截断，不要省略号」，且截断必须是**完整字符**
                    // （TextOverflow.Clip 按像素裁会切出半个汉字）。
                    // 改为 TruncatedAnnotatedText：weight(1f) 吃剩余宽，emoji 仍钉在右侧。
                    // 11-11 修回归（删掉后面那个 Spacer(weight) 之后暴露的问题）：
                    // 名字+emoji 一起包进 weight(1f) 的 Row；名字自己用 **weight(1f, fill = false)**。
                    //  · 外层的 weight 负责"吃掉剩余宽"，把 🎲▶⋮ 顶到右端；
                    //  · 内层的 fill = false 保证名字**只占内容宽**、不强行撑开，
                    //    否则 emoji 会被推到最右边（紧贴 🎲），离名字老远，读成"标记不属于这个名字"。
                    //  · 长名字时名字仍能吃到内层全部可用宽并按整字截断，不会重现"空间充裕却省略"。
                    Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    BoxWithConstraints(Modifier.weight(1f, fill = false)) {
                        TruncatedAnnotatedText(
                            text = AnnotatedString(currentVoiceName),
                            style = MaterialTheme.typography.titleMedium.copy(
                                fontWeight = FontWeight.SemiBold
                            ),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxWidth = maxWidth,
                        )
                    }
                    // 插件名已于 23 改移到第二行（见下方），第一行只留名字 + 标记 emoji。
                    // 已点亮标记 emoji（紧跟显示名后；点击取消，QQ 式）
                    val topLitMarks1 = VoiceMarksFile.MARK_ITEMS.filter { it.first in topMarks }
                    topLitMarks1.forEach { (_, emojiText) ->
                        Text(
                            emojiText,
                            fontSize = 13.sp,
                            maxLines = 1,
                            // 11-11 用户令「显示名和 emoji 别留空格」：删掉 start = 4.dp，
                            // 把所有内衬并到下面一处且水平归 0（原为 start4 + horizontal4 = 左 8dp）。
                            modifier = Modifier
                                .clip(AppShapes.md)
                                .clickable {
                                    val markId = VoiceMarksFile.MARK_ITEMS
                                        .firstOrNull { it.second == emojiText }?.first
                                    if (markId != null && topMarkKey.isNotBlank() &&
                                        VoiceMarksFile.toggle(effectiveRuleId, topMarkKey, markId)
                                    ) {
                                        marksVersion++
                                        onChanged?.invoke("marked", topMarkKey)
                                        if (sharedVM != null) sharedVM.voiceMarksVersion.value += 1
                                    }
                                }
                                // 水平归 0（emoji 紧跟名字，字形自带少量留白），只保留下内衬
                                .padding(vertical = 1.dp),
                        )
                    }
                    // 11-11 用户令「纯显示名也得跟后面的播放键有距离」：没有标记 emoji 时
                    // 名字与右侧按钮组之间补间距；有 emoji 时 emoji 紧贴名字、不再补。
                    // ⚠️ 数值与角色列表「名字 ↔ 显示名标签框」**同一口径 16dp**
                    // （用户 11-11 追问「为什么一个 16 一个 10，为什么要有区别」）。
                    // 别在两处各拍一个数：角色列表在 RoleListScreen 的 Spacer(width = 16.dp)。
                    if (topLitMarks1.isEmpty()) Spacer(Modifier.width(16.dp))
                    } // ===== 名字 + 标记 emoji 的 weight(1f) 容器结束 =====
                    // 11-11 用户令「按钮就放显示名+emoji 那一行的右侧，靠右放」：
                    // 🎲 ▶ ⋮ 从第二行上移到本行右端。这样第二行才能只放「插件名 … 终值」，
                    // 真正做成两端分开（否则终值会夹在插件名和按钮之间，分不开）。
                    // 右缘与候选行的 ⋮ 对齐（候选行外层同样 fillMaxWidth、行尾无额外 padding）。
                    //
                    // ⚠️ 11-11 用户实拍（「当前发音人明明有位置怎么没把名字显示全」）：
                    // 这里原来还有一句 `Spacer(Modifier.weight(1f))` 推按钮——它与上面名字的
                    // `BoxWithConstraints(Modifier.weight(1f))` **平分**剩余宽，名字只拿到一半
                    // 就被 TruncatedAnnotatedText 按整字截断（「回访女声-超拟人(Pro)」→
                    // 「回访女声-超拟」），右边却空着一大片被 Spacer 吃掉。
                    // 这与 11-10 候选行「空间充裕却省略」是同一个坑。名字 weight 吃掉剩余后，
                    // 🎲▶⋮ 自然顶到右缘，不需要这个 Spacer；它已删除，别再加回来。
                    if (isBindingMode) {
                        Text(
                            "🎲",
                            modifier = Modifier
                                .clickable(
                                    indication = null,
                                    interactionSource = remember { MutableInteractionSource() },
                                ) {
                                    applyRandomPick(
                                        pickRandomIn(effectiveCategory, tagSearch, topMarkKey),
                                        silentIfEmpty = false,
                                    )
                                }
                                .padding(horizontal = 8.dp, vertical = 2.dp),
                            // 11-11 用户令「筛子太大」：titleLarge(22sp) → titleMedium(16sp)，
                            // 与旁边的 ▶ 同大。原来 22sp 的骰子比插件名(11sp)高一倍，
                            // 整行视觉重心被它拉走，也是「行间距不均」的主因之一。
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }
                    // ▶ 试听（11-11 用户令：播放键与 ⋮ 同级、要大点——改为 20dp 图标 + 24dp 盒）
                    PreviewIconButton(
                        playing = previewActive(PREVIEW_KEY_CURRENT),
                        synthesizing = previewSynthesizing(PREVIEW_KEY_CURRENT),
                        tint = previewLabelColor(PREVIEW_KEY_CURRENT),
                        onClick = {
                            // 试听当前声音（09-10 参数跟随）：绑定模式=跟随目标+草稿；
                            // 旁白=本配置项+暂存voice+草稿；播放中/合成中再点=停止复位（角色管理同款交互）
                            if (previewingKey == PREVIEW_KEY_CURRENT && previewState != PreviewState.IDLE) {
                                TaggedTtsPreviewPlayer.stop()
                                previewingKey = null
                                return@PreviewIconButton
                            }
                            previewingKey = PREVIEW_KEY_CURRENT
                            // 点击即置「合成中」（v10 口径）：不等 play() 异步置位，
                            // 消除「点下先闪 ▶ 再变 …」的状态不准
                            TaggedTtsPreviewPlayer.markSynthesizing()
                            scope.launch {
                                val target = if (isBindingMode) draftParamsTarget() else null
                                // 音效槽位用专用试听文本（与全局/编辑页音效文本同源，用户 09-13）；其余照旧固定句
                                val text = if (isLocalSoundSlot)
                                    AppConfig.localSoundSampleText.value.ifBlank { "你好，这是试听语音。" }
                                else "你好，这是试听语音。"
                                TaggedTtsPreviewPlayer.play(
                                    context, target ?: draftEntity(pendingVoice), text,
                                    // 插件/全局层草稿全覆盖（用户 09-17）：调滑杆即听，
                                    // 不必先点应用；插件无实体时传 null 保住库值不被 1.0 抹掉
                                    pluginParamsOverride = plugin?.audioParams?.copy(
                                        speed = snapParam(pluginSpeed),
                                        volume = snapParam(pluginVolume),
                                        pitch = snapParam(pluginPitch),
                                    ),
                                    globalParamsOverride = AudioParams(
                                        speed = snapParam(globalSpeed),
                                        volume = snapParam(globalVolume),
                                        pitch = snapParam(globalPitch),
                                    ),
                                )
                            }
                        },
                    )
                    // ▶ 盒与 ⋮ 盒各 24dp、图标居中自带 2dp 内衬：补 4dp 后图标视觉间距仍是 8dp，
                    // 与原字符键 + 左右 8dp 内衬同一档，不会挤在一起。
                    Spacer(Modifier.width(4.dp))
                    // ⋮ 菜单（用户 09-17 方案A）：打开面板想删当前这条配置项，得关掉面板回列表翻半天，
                    // 就地给一个入口。菜单项与候选行同源（标记 + 删除配置项），零学习成本。
                    // ⋮ 图标内边距收紧右移（用户令「▶/⋮ 往右移给左边空位置」同款），
                    // VoiceOverflowMenu 是共用组件不能动尺寸，这里用外层 padding 补偿不可行——
                    // 顶部 ⋮ 用 padding(start=0) 收紧即可（字形自带少量留白）
                    // 11-11 用户令：顶部这行不要被 48dp 盒撑高（组件现固定 32dp 视觉盒、
                    // 20dp 字形）。⚠️ 触控不会变小：M3 IconButton 自带
                    // minimumInteractiveComponentSize，触摸目标仍是 48dp。
                    VoiceOverflowMenu(
                        marks = topMarks,
                        onToggleMark = { mark ->
                            if (topMarkKey.isNotBlank() &&
                                VoiceMarksFile.toggle(effectiveRuleId, topMarkKey, mark)
                            ) {
                                // 标记走文件通道、无观察者：版本号自增驱动本行 emoji 与候选行重读
                                marksVersion++
                                onChanged?.invoke("marked", topMarkKey)
                                if (sharedVM != null) sharedVM.voiceMarksVersion.value += 1
                            }
                        },
                        deleteEnabled = topDeleteTarget != null,
                        onDelete = { topDeleteTarget?.let { deleteConfirmTarget = it } },
                        // 换声面板档位：24dp 盒 + 20dp 图标（用户 11-11 参照图定稿）。
                        // 本行高度由 titleMedium lineHeight 24dp 决定，盒取 24dp 正好等高，
                        // 不会把「当前发音人」这行撑高。
                        boxSize = 24.dp,
                        iconSize = 20.dp,
                    )
                    } // ===== 第一行结束（显示名 + 标记 emoji，恒一行）=====
                    // ===== 第二行：插件名（左） … 终值（右）=====
                    // 11-11 定稿：按钮组已上移到第一行右端，本行只剩「插件名 左 / 终值 右」，
                    // 中间由 Spacer(weight) 撑开，构成真正的两端分开。
                    // 沿革：23 改时本行是「插件名（左）+ 🎲▶⋮（右）」；后来先试「插件名+终值+按钮」
                    // 三段，发现终值会夹在插件名和按钮之间、两端分不开，故把按钮移到第一行。
                    Row(
                        // 11-11 用户令「插件名和下方更换发音人那一行行间距有点大」：
                        // 原本这里 6dp + 顶部块 Column 底 7dp + 分段 top 8dp = 21dp（三层叠加）。
                        // 现在本行只留上 4dp（与名字行分开），底部归零，间距交给下面统一控制。
                        Modifier.fillMaxWidth().padding(top = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                    if (topPluginName != null) {
                        // 11-10：插件名同样去省略号、按整字截断（与候选行/角色列表同口径）
                        BoxWithConstraints {
                            TruncatedAnnotatedText(
                                text = AnnotatedString(topPluginName),
                                style = MaterialTheme.typography.labelSmall,
                                // 11-10 用户令：插件名用日志插件牌的灰青固定色（不随主题变），
                                // 原 secondary 会随主题变绿/紫/蓝，与"来源标识"语义不符。
                                color = pluginChipColor(),
                                maxWidth = maxWidth,
                            )
                        }
                    }
                    // 终值计算（原在下方独占行时声明，现随终值上移到第二行）
                    val finalSpeed = speed * pluginSpeed * globalSpeed
                    val finalVolume = volume * pluginVolume * globalVolume
                    val finalPitch = pitch * pluginPitch * globalPitch
                    // 用户令「按钮就放显示名+emoji 那一行的右侧，靠右放」：按钮组已上移到
                    // 第一行右端；本行只剩「插件名（左） … 终值（右）」，这才真正两端分开。
                    Spacer(Modifier.weight(1f))
                    // 终值：12sp 主题绿，贴本行右缘（与第一行的 ⋮ 同一条右线）。
                    // 原字号 bodyMedium(14sp)，两端分开后中间空出约 116dp，右端若仍 14sp 会过重；
                    // 12sp 与插件名 11sp 差一档，主次仍在。
                    if (!addMode) {
                        Text(
                            text = stringResource(
                                R.string.audio_params_final,
                                finalSpeed.toParamText(),
                                finalVolume.toParamText(),
                                finalPitch.toParamText(),
                            ),
                            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 12.sp),
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            // 11-11 用户令「最终的音频参数应该不超过三个点菜单，要跟它对齐」：
                            // ⋮ 的盒贴内容区右缘，图标在盒里居中，字形右缘距内容区右缘
                            // = (盒 − 图标)/2。**只要盒与图标保持 4dp 差，这个量就恒为 2dp**：
                            //   面板 24/20 → 2dp；旧版 16/12 → 2dp；角色列表 18/14 → 2dp。
                            // 所以 11-11 把 ⋮ 放大后这里**无需改动**，仍是 2dp（勿因改了 ⋮ 尺寸
                            // 就顺手改这里——差值没变，改了反而不齐）。
                            // 实测印证：旧版终值右缘 1193px、⋮ 字形右缘 1192px，差 1px。
                            modifier = Modifier.padding(end = 2.dp),
                        )
                    }
                    } // ===== 第二行结束（插件名 + 终值）=====
                } // ===== Column 结束（顶部固定两行）=====
            }

            // 终值行已并入第二行右端（11-11 用户令：插件名与终值合并一行、两端分开），
            // 原先独占一行的终值 Text 与其变量声明一并删除，计算随之上移到第二行之前。
            } // if (!addMode) 顶部块收尾

            // 分段两区（用户 09-11 下午「完全 MD3 版」终裁：官方 SegmentedButton 全 app 统一）：
            // 0=更换发音人 1=音频参数；当前发音人+终值两区共用，固定在分段之上。
            // 09-11 晚：官方 SegmentedButton 不支持"宽度随文字收缩"（文字被压成省略号），
            // 撤 equalWidth=false，随组件默认均分撑满
            SoftSegmentedTextToggle(
                options = listOf("更换发音人", "音频参数"),
                selectedIndex = panelTab,
                onSelect = { panelTab = it },
                modifier = Modifier
                    // 11-11 用户令（实拍圈出两处）「我标出来的行间距要再缩点」：
                    // 这两处原来一头松一头紧——上文到分段 12dp、分段到分类行 10dp，
                    // 再加上分段框/分类框各自的描边留白，肉眼间隙是 21dp 与 14dp，上宽下窄。
                    // 统一收到 8dp：两处肉眼间隙都约 12~13dp，节奏拉平，也整体更紧。
                    // ⚠️ 数值依据（同屏实测，3.5px/dp，用搜索框 196px÷56dp 标定）：
                    //    改前 终值文字底 581 → 分段框顶 654 = 73px = 21dp
                    //        分段框底 793 → 分类行顶 843 = 50px = 14dp
                    //    改后预期两处各 −14px ≈ 16dp / 10dp，视觉接近等距。
                    .padding(top = 8.dp)
                    .align(Alignment.CenterHorizontally),
                // 11-10 用户令「更换发音人里面那个填充色统一为 C 方案」：
                // 选中态底由官方默认 secondaryContainer（B 档 #D6F1DF）换成全站统一填充色
                // （C 档 #DAF2E2，见 softFillBarColor）。描边/文字/勾选图标仍是官方默认。
                selectedContainerColor = softFillBarColor(),
            )

            if (panelTab == 0 && source != null) {
                // 分类口径/候选池/分类下拉数据/谓词均由上方「绑定模式数据准备」统一提供
                // （10-06 上移：顶部「一键换」与「换分类即随机」共用；此处不再重复声明）
                if (isBindingMode) {
                    // ===== 绑定模式：下拉定范围 + 常驻搜索（范围内）+ 列表（行内试听）=====
                    // 音效槽位：候选只有同族 localSound 槽位（通常 1~N 条），
                    // 音色分类与搜索都无意义（分类表里音效恒落 null → 只有「全部（N项）」一项）
                    // → 下拉与搜索框整块隐藏，列表直接铺满
                    if (!isLocalSoundSlot) {
                        // 分类字段 + 搜索框并作一行：原来分类条与搜索框纵向各占
                        // 一行（48 + 56dp），白吃一行高度；并排后一行 56dp 收住，分类名也仍在视野里。
                        // 两者**同高（56dp）、同语境（都是字段）**：左=筛选条件、右=输入；分类灰底无框、
                        // 搜索描边无底，靠"填色 / 描边"这一对区分"选"与"输"，不靠形状家族硬区分
                        var categoryPickerOpen by remember(entity.id) { mutableStateOf(false) }
                        if (categoryPickerOpen) {
                            AppSelectionDialog(
                                onDismissRequest = { categoryPickerOpen = false },
                                title = { Text(stringResource(R.string.voice_picker_category_current)) },
                                value = effectiveCategory ?: "",
                                values = categoryOptions.map { it.first },
                                entries = categoryEntries,
                                // 分类最多十几个，不需要搜索框（默认 >5 项就带）
                                searchEnabled = false,
                                onClick = { key, _ ->
                                    val newCat = (key as? String)?.takeIf { it.isNotEmpty() }
                                    val changed = newCat != selectedCategory
                                    selectedCategory = newCat
                                    categoryPickerOpen = false
                                    // 换分类即随机（10-06 用户令）：分类是范围、随机是范围内取一个，
                                    // 换了范围直接给一个结果，省掉「选分类→再点骰子」两步。
                                    // 仅在分类真的变了时掷；范围空（该分类只有当前绑定这一个）
                                    // 静默不打扰；结果落暂存，顶部名字跟显，点「确认」才落库
                                    if (changed) {
                                        tagSearch = ""
                                        // 11-23：换分类=范围内随机取一个落暂存。范围空（该分类只有
                                        // 当前绑定这一个）原先静默跳过——用户分不清「本来就没得选」
                                        // 和「点了没生效」，所以这里不再静默：留痕 + 一句提示。
                                        val pick = pickRandomIn(newCat, "", boundVoice)
                                        if (pick == null) {
                                            CharacterRecordsFile.traceVoiceNoop(
                                                "换分类后无可随机候选（暂存仍空，确认键不会落库）",
                                                bindingKey,
                                                boundVoice,
                                                "cat=${newCat ?: "全部"} 该分类项数=${categoryCounts[newCat] ?: 0}",
                                            )
                                            Toast.makeText(
                                                context,
                                                "该分类没有其他可选发音人，请手动选一个",
                                                Toast.LENGTH_SHORT,
                                            ).show()
                                        } else {
                                            applyRandomPick(pick, silentIfEmpty = false)
                                        }
                                    }
                                },
                            )
                        }
                        Row(
                            // 沿革：最初 0（分类行直接顶在分段下沿）→ 补 10dp →
                            // 11-11 用户圈出「要再缩点」，与分段上方的 8dp 拉平成 8dp。
                            // 两处等距后，分段这一组才真正"夹在中间"而不是偏下。
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            // chip 48dp、搜索框 56dp，spacedBy 让两者间距恒 8dp 不随名长漂移
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CategoryChip(
                                value = effectiveCategory ?: "全部",
                                switchable = true,
                                onClick = { categoryPickerOpen = true },
                            )
                            OutlinedTextField(
                                modifier = Modifier.weight(1f),
                                // 提示用 placeholder 不用 label（用户 09-11）：label 中态官方写死
                                // bodyLarge 16sp，观感比旁边内容大一圈；代价是输入后提示消失（可接受）
                                // 字号显式钉 bodyMedium 14sp（用户 09-13）：依赖 LocalTextStyle 继承时
                                // 此框落到 16sp、比分类名(14sp)大一号（老问题复发：面板弹窗
                                // 正文槽并非恒 14sp），显式指定与 chip 对齐。
                                // 09-13 二次修：textStyle 只作用于输入文字，placeholder 的 Text 不吃它、
                                // 仍走 LocalTextStyle(16sp)，必须给 placeholder 单独钉 style
                                textStyle = MaterialTheme.typography.bodyMedium,
                                placeholder = {
                                    Text(
                                        stringResource(R.string.search_tag_or_display_name),
                                        style = MaterialTheme.typography.bodyMedium
                                    )
                                },
                                value = tagSearch,
                                onValueChange = { tagSearch = it },
                                singleLine = true,
                                // 描边淡化：默认未聚焦描边是 outline（与主色同族、
                                // 比旁边那块分类灰底重一档，并排看着刺眼）。降一档到 outlineVariant，
                                // 只留「描边=可输入」的语义、不再抢旁边的分类字段；聚焦态仍回 outline，
                                // 保留"正在输入"的反馈（光标本身另有一层反馈）
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = MaterialTheme.colorScheme.outline,
                                    unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                                ),
                            )
                            // 随机键已挪到顶部「当前发音人」区（10-06 用户令：一键换放那儿）——
                            // 本行只留分类 + 搜索，行宽宽裕
                        }
                    } else {
                        // 只读态：音效槽位大分类取 rule.tags 现查（剥尾号→「本地音效」），
                        // 不可切、无搜索 → 无底无框无箭头，纯文字信息，不会被当成可点项
                        CategoryChip(value = displayCategory)
                    }
                    // 搜索词同时匹配「标签名」与「配置项名」（用户 09-11 晚：记忆里是"女青年01晓晓"，
                    // 原先只匹配标签名，搜"晓晓"搜不到）。候选行现在只显示配置项名（09-13 去序号），
                    // 但按标签名搜仍应命中，故匹配范围保持两者并集（谓词见上 candidateMatches）。
                    // 音效槽位没有搜索控件（上方已隐藏），直接全量出列
                    val filtered = if (isLocalSoundSlot) {
                        poolEnabled
                    } else {
                        poolEnabled.filter { candidateMatches(it) }
                    }
                    // 候选列表 = 候选池本身（用户 09-17）：不再把「当前绑定」补到列表顶部。
                    // 顶栏已经展示当前发音人（含 ▶ 试听与 ⋮ 菜单），列表首位该留给候选项，
                    // 再用一条重复信息占头部只会让人一眼看到的还是"已经在用的那个"。
                    // 当前绑定若不在池内（标签被停用等），就只从顶栏看它、从顶栏的 ⋮ 处理

                    // 候选列表：点行=暂存改绑；▶=只试听该标签对应的启用配置（不应用）。
                    // weight(1f) 吃满头部以下的剩余高度并自带内滚（09-14 晚重构：原来上限写死
                    // 55% 屏高、且整个内容区还挂着外层 verticalScroll → 列表只分到约 5 行高度）
                    // 10-05 性能改 LazyColumn（原 Column+verticalScroll 一次性组合全部行，
                    // 几百候选=几百个行组件同帧构建，是「点开面板卡」的第二主源；滚动只建可见行
                    // 预计算的 dupNames / voiceOwners 保持在列表外，逐行计算不重复
                    val dupNames = remember(filtered, isLocalSoundSlot) {
                        filtered.groupingBy { t ->
                            enabledConfigEntityByTag(t)?.displayName?.ifEmpty { null }
                                ?: if (isLocalSoundSlot) localSoundSlotLabel(t) else t
                        }.eachCount()
                    }
                    // 占用表（方案A）：characterRecords.json 里 voice→角色名列表，
                    LazyColumn(
                        Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            // 11-10 用户令：候选列表左缘比上方的分类框/搜索框**再右移 8dp**——
                            // 列表与控件左缘严格对齐看着"贴死"，稍错开一层更像列表。
                            // 用户口径：「选择插件的插件列表、声音列表都是这样，跟上方搜索框比
                            // 稍微右移一点」。两处 LazyColumn（绑定/非绑定）同步，别只改一处。
                            .padding(start = 8.dp)
                            .padding(top = 6.dp),
                    ) {
                        if (filtered.isEmpty()) {
                            item {
                                Text(
                                    "该范围内没有可用的标签",
                                    modifier = Modifier.padding(10.dp),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        items(filtered, key = { it }) { tag ->
                            val isCurrent = tag == boundVoice
                            val isPending = tag == pendingVoice
                            // 候选行=纯配置项显示名（定稿：序号/标签不进行内，
                            // 大类由上方分类框表达）；无显示名回落：音效槽位→「本地音效N」，其余→tag
                            // 候选池已筛 fayinren.json∩启用配置（tag id 口径），用 enabledConfigEntityByTag 即可取到 displayName
                            // 限长（10-06 用户令）：cfgName/rowText 同吃 displayNameLimit，去重表以未截断名计数
                            val cfgName = limitName(enabledConfigEntityByTag(tag)?.displayName.orEmpty())
                            val rowName = if (isLocalSoundSlot) localSoundSlotLabel(tag) else tag
                            val rowText = if (dupNames.getOrDefault(cfgName.ifEmpty { rowName }, 0) > 1)
                                "${cfgName.ifEmpty { rowName }}（$rowName）" else cfgName.ifEmpty { rowName }
                            // 标记/删除收进 ⋮ 菜单（用户 09-12 晚定稿紧凑化：行内塞 5 键把名字挤没）；
                            // 点亮标记由 CandidateRow 渲染在名字后（标记取内存表，10-05 性能）
                            val rowMarks = marksMap[tag] ?: emptyList()
                            // 已被其他角色占用 → 行内「已用」徽章（占用≠禁用，仍可点选改绑）
                            val usedByOthers = voiceOwners[tag].orEmpty().any { it != bindingKey }
                            // 插件名（11-09 用户令）：该标签启用配置项的插件名前 4 码点
                            //（config 静态类型 IConfiguration 无 source，先 as? TtsConfigurationDTO——
                            //  CI 实锤过同款错误）；查不到（含音效槽位）=null 不显示
                            val rowPluginName = remember(tag, dataVersion, rowVersion) {
                                val src = (enabledConfigEntityByTag(tag)?.config as? TtsConfigurationDTO)?.source as? PluginTtsSource
                                src?.let { dbm.pluginDao.getMetaByPluginId(it.pluginId)?.name }
                                    ?.limitByDisplayWidth()
                                    ?.takeUnless { it.isBlank() }
                            }
                            CandidateRow(
                                text = rowText,
                                pluginName = rowPluginName,
                                isCurrent = isCurrent,
                                isPending = isPending,
                                usedBadge = usedByOthers,
                                // 当前项染主色与候选行同口径（用户 09-13：图二绑定行当前项是黑的、
                                // 图一非绑定行是绿的，两处不一致 → 统一 current/pending 都主色）
                                nameColor = if (isPending || isCurrent) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurface,
                                onClick = {
                                    // 两段式（用户 09-08）：点行=暂存选中，底部「确认」才落库。
                                    // 点到当前绑定的那一行时行内 ✓ 不会变（● 只在 !isCurrent 时补），
                                    // 看不出任何反应 → 补一句 Toast 说明，别让人以为点坏了
                                    // （「选了角色无法确认」的来源之一）
                                    if (tag == boundVoice) {
                                        Toast.makeText(
                                            context,
                                            context.getString(R.string.voice_picker_same_voice),
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    }
                                    pendingVoice = tag
                                },
                                // 音效槽位也渲染试听键（加回：也有自定义配置项的本地音效，
                                // 试听文本走 localSoundSampleText 专用轨，与顶部 ▶ 同源）
                                playing = previewActive(tag),
                                synthesizing = previewSynthesizing(tag),
                                previewColor = previewLabelColor(tag),
                                onPreview = {
                                    // 行内试听：播放该标签对应启用配置的声音，不应用
                                    if (previewingKey == tag && previewState != PreviewState.IDLE) {
                                        TaggedTtsPreviewPlayer.stop()
                                        previewingKey = null
                                    } else {
                                        previewingKey = tag
                                        // 点击即置「合成中」（v10 口径；见顶部试听键同款注释）
                                        TaggedTtsPreviewPlayer.markSynthesizing()
                                        scope.launch {
                                            val target = withIO { enabledConfigEntityByTag(tag) }
                                            if (target != null) {
                                                // 音效槽位用专用试听文本（双轨，用户 09-13）；其余固定句
                                                val text = if (isLocalSoundSlot)
                                                    AppConfig.localSoundSampleText.value.ifBlank { "你好，这是试听语音。" }
                                                else "你好，这是试听语音。"
                                                TaggedTtsPreviewPlayer.play(context, target, text)
                                            } else {
                                                // 无匹配配置项：没走到 play，须复位合成中态（否则灯卡在 …）
                                                previewingKey = null
                                                TaggedTtsPreviewPlayer.stop()
                                                Toast.makeText(
                                                    context,
                                                    context.getString(R.string.log_panel_rebind_no_config),
                                                    Toast.LENGTH_SHORT,
                                                ).show()
                                            }
                                        }
                                    }
                                },
                                marks = rowMarks,
                                onToggleMark = { mark ->
                                    if (VoiceMarksFile.toggle(effectiveRuleId, tag, mark)) {
                                        marksVersion++
                                        onChanged?.invoke("marked", tag)
                                        // 主列表标记显示同步刷新（文件通道无观察者，靠版本号驱动重组）
                                        if (sharedVM != null) sharedVM.voiceMarksVersion.value += 1
                                    }
                                },
                                // 删除：只删这条**启用**配置项（同标签的禁用残留不动）；
                                // 该标签再无启用配置时才从标签池移除
                                deleteEnabled = cfgName.isNotEmpty(),
                                onDelete = {
                                    deleteConfirmTarget = enabledConfigEntityByTag(tag)
                                },
                            )
                        }
                    }
                } else {
                    // ===== 非绑定换声（用户 09-12 定稿）：按本配置项的 **tag（id）** 列同标签候选 =====
                    // 候选**故意列全量配置（含禁用）**——正常配置一个标签只启用一条，
                    // 禁用条只是"可借用的发音人来源"；点行=暂存选中，底部「确认」改写**那一条启用配置**
                    // 的 voice → 该标签后续片段确定全换（引擎侧同 tag 随机只是兜底，非设计意图）；
                    // 旁白/对话(duihua)/括号/本地音效全部天然按此归组，无需特殊分支；
                    // 最早那版报"旁白分类没有可用的配置项"，根因是拿显示名"旁白"去比 id（narration）。
                    // 落库后主列表自动定位高亮被改项（sharedVM.pendingLocateConfigId）
                    val currentTagId = config.speechRule.tag
                    val currentTagName = config.speechRule.tagName
                    // 常驻搜索（补）：非绑定类（旁白/对话/括号…）原先只有一枚只读分类
                    // chip、下面直接就是候选行——无搜索可筛，几十条候选只能靠手翻。同标签候选
                    // 往往比绑定类更多（一个 tag 下每条配置项都是一个发音人），搜索必须补齐。
                    // 语汇与绑定类完全一致：左=分类（只读，填色语义）、右=搜索（描边语义），同高 56dp
                    var narrationSearch by remember(entity.id) { mutableStateOf("") }
                    // 只读态：非绑定类（旁白/对话/括号…）**没有大类可切**，分类取 rule.tags
                    // 现查（面板顶部 displayCategory，剥尾号）——无底无框无箭头、纯文字信息；
                    // 候选行因此不再重复带标签前缀
                    if (!isLocalSoundSlot) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            // chip 48dp、搜索框 56dp，spacedBy 让两者间距恒 8dp（与绑定模式同行口径）
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CategoryChip(value = displayCategory)
                            OutlinedTextField(
                                modifier = Modifier.weight(1f),
                                textStyle = MaterialTheme.typography.bodyMedium,
                                placeholder = {
                                    // 这里用泛化「搜索」而非绑定模式那句「搜索标签/显示名」：
                                    // 非绑定类的标签是固定的（旁白/对话/括号…），可搜的只有**配置项名**
                                    // 与发音人 id，写「标签」会让人以为能跨标签搜
                                    Text(
                                        stringResource(R.string.search),
                                        style = MaterialTheme.typography.bodyMedium
                                    )
                                },
                                value = narrationSearch,
                                onValueChange = { narrationSearch = it },
                                singleLine = true,
                                // 描边淡化（同绑定模式）：未聚焦 outlineVariant、聚焦回 outline
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = MaterialTheme.colorScheme.outline,
                                    unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                                ),
                            )
                        }
                    } else {
                        // 音效槽位（同族 localSound，通常 1~N 条）：搜索无意义，与绑定模式同一口径
                        CategoryChip(value = displayCategory)
                    }
                    val narrationCandidates = remember(entity.id, currentTagId, dataVersion, rowVersion) {
                        allConfigs.mapNotNull { c ->
                            val dto = c.config as? TtsConfigurationDTO ?: return@mapNotNull null
                            if (dto.speechRule.tag != currentTagId) return@mapNotNull null
                            val v = (dto.source as? PluginTtsSource)?.voice
                                ?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                            // 带实体出列：候选行要用它的 displayName / 试听 / 删除（09-12 全分类补齐）
                            Pair(v, c)
                        }.distinctBy { it.first }
                    }
                    // 搜索过滤（补）：命中「配置项名」或「发音人 id」——同绑定模式
                    // 「标签名 / 配置项名并集」的思路，只是这里一行对应一条配置项，按发音人 id 搜也应命中
                    val narrationShown = if (narrationSearch.isBlank()) {
                        narrationCandidates
                    } else {
                        narrationCandidates.filter { (v, cfg) ->
                            v.contains(narrationSearch) ||
                                cfg.displayName.contains(narrationSearch)
                        }
                    }
                    // 候选列表（非绑定）：weight(1f) 吃满头部以下的剩余高度并自带内滚
                    //（09-14 晚重构：原来上限写死 55% 屏高、外层又挂着一层 scroll，列表只见约 5 行）
                    // 10-05 性能改 LazyColumn（同绑定列表：原一次性组合全部行）
                    LazyColumn(
                        Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            // 11-10 用户令：候选列表左缘比上方的分类框/搜索框**再右移 8dp**——
                            // 列表与控件左缘严格对齐看着"贴死"，稍错开一层更像列表。
                            // 用户口径：「选择插件的插件列表、声音列表都是这样，跟上方搜索框比
                            // 稍微右移一点」。两处 LazyColumn（绑定/非绑定）同步，别只改一处。
                            .padding(start = 8.dp)
                            .padding(top = 6.dp),
                    ) {
                        if (narrationCandidates.isEmpty()) {
                            item {
                                Text(
                                    if (currentTagName.isBlank()) "该标签下没有可用的配置项"
                                    else "「$currentTagName」标签下没有可用的配置项",
                                    modifier = Modifier.padding(10.dp),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        } else if (narrationShown.isEmpty()) {
                            // 搜出来的空态与"本标签下没有候选"要分开说：否则清空搜索前会被读成
                            // "这个标签坏了"（本标签明明有 N 条，只是没匹配上）
                            item {
                                Text(
                                    "没有匹配「${narrationSearch.trim()}」的配置项",
                                    modifier = Modifier.padding(10.dp),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        items(narrationShown, key = { it.first }) { (v, cfgEntity) ->
                            val isCurrent = v == voice && voice.isNotEmpty()
                            val isPending = v == pendingVoice
                            // 标记键=voice（同一 tag 下多条配置靠 voice 区分；与角色行 tag 键同口径）
                            // 标记取内存表（10-05 性能：原逐行读整文件）
                            val rowMarks = marksMap[v] ?: emptyList()
                            // 插件名（11-09 用户令）：旁白候选行同样缀插件名前 4 码点
                            val rowPluginName = remember(v, cfgEntity.id, dataVersion) {
                                val src = (cfgEntity.config as? TtsConfigurationDTO)?.source as? PluginTtsSource
                                src?.let { dbm.pluginDao.getMetaByPluginId(it.pluginId)?.name }
                                    ?.limitByDisplayWidth()
                                    ?.takeUnless { it.isBlank() }
                            }
                            CandidateRow(
                                text = limitName(cfgEntity.displayName),
                                pluginName = rowPluginName,
                                isCurrent = isCurrent,
                                isPending = isPending,
                                nameColor = if (isPending && !isCurrent) MaterialTheme.colorScheme.primary
                                else if (isCurrent) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurface,
                                onClick = {
                                    // 两段式（用户 09-08）：点行=暂存选中，底部「确认」才写配置项 voice
                                    pendingVoice = v
                                },
                                playing = previewActive(v),
                                synthesizing = previewSynthesizing(v),
                                previewColor = previewLabelColor(v),
                                onPreview = {
                                    if (previewingKey == v && previewState != PreviewState.IDLE) {
                                        TaggedTtsPreviewPlayer.stop()
                                        previewingKey = null
                                    } else {
                                        previewingKey = v
                                        // 点击即置「合成中」（v10 口径；见顶部试听键同款注释）
                                        TaggedTtsPreviewPlayer.markSynthesizing()
                                        TaggedTtsPreviewPlayer.play(
                                            context, cfgEntity, "你好，这是试听语音。"
                                        )
                                    }
                                },
                                marks = rowMarks,
                                onToggleMark = { mark ->
                                    if (VoiceMarksFile.toggle(effectiveRuleId, v, mark)) {
                                        marksVersion++
                                        onChanged?.invoke("marked", v)
                                        // 主列表标记显示同步刷新（文件通道无观察者，靠版本号驱动重组）
                                        if (sharedVM != null) sharedVM.voiceMarksVersion.value += 1
                                    }
                                },
                                // 删除：同上，只删你点的这一条配置项
                                deleteEnabled = true,
                                onDelete = { deleteConfirmTarget = cfgEntity },
                            )
                        }
                    }
                }
            }

            // ===== 音频参数大区（分段第二区；用户 09-10 改按维度：一次调一个维度的三层）=====
            if (panelTab == 1) {
                // 左右 4dp 已上移到整个内容 Column（用户 09-11：全面板统一 16dp）；
                // 底部无按钮行，补 4dp 底边距与左右一致收尾。
                // 09-14 晚重构：外层内容 Column 不再整体滚动，本段必须自己吃满剩余高度并自带内滚，
                // 否则内容一长就被裁掉（原来靠外层那层 scroll 兜着）
                Column(
                    Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(bottom = 4.dp)
                ) {
                    // 顶部那条 HorizontalDivider 已撤（用户 09-10 晚）：第二级换成软槽分段后，
                    // 分割线与"两区切换 + 软槽"的层次重复，撤掉更干净
                    // 三层现值总览行已撤（用户 09-10 ④）：顶部终值行足够，每维三层滑杆同屏可见；
                    // 按作用域分段（本项→插件→全局，共用组件；0919 由「按维度」调换而来），
                    // 滑杆行=该层 语速/音量/音高，接管判定已废除（0910）：三层恒显示可调。
                    // 第一段标签传「配置项」：面板语境下「本项」指角色绑定的那条配置项（用户 0919）
                    val targetDto = paramsTarget.config as? TtsConfigurationDTO
                    val hasPluginLayer = (targetDto?.source as? PluginTtsSource) != null
                    AudioParamsDimensionSection(
                        hasPluginLayer = hasPluginLayer,
                        firstScopeLabel = stringResource(R.string.audio_params_tag_config_item),
                        cfgSpeed = speed, onCfgSpeed = { speed = it; cfgDirty = true },
                        cfgVolume = volume, onCfgVolume = { volume = it; cfgDirty = true },
                        cfgPitch = pitch, onCfgPitch = { pitch = it; cfgDirty = true },
                        pluginSpeed = pluginSpeed, onPluginSpeed = { pluginSpeed = it; pluginDirty = true },
                        pluginVolume = pluginVolume, onPluginVolume = { pluginVolume = it; pluginDirty = true },
                        pluginPitch = pluginPitch, onPluginPitch = { pluginPitch = it; pluginDirty = true },
                        globalSpeed = globalSpeed, onGlobalSpeed = { globalSpeed = it; globalDirty = true },
                        globalVolume = globalVolume, onGlobalVolume = { globalVolume = it; globalDirty = true },
                        globalPitch = globalPitch, onGlobalPitch = { globalPitch = it; globalDirty = true },
                        isDirty = { when (it) { 0 -> cfgDirty; 1 -> pluginDirty; else -> globalDirty } },
                        onResetScope = { layer ->
                            when (layer) {
                                0 -> { speed = 1f; volume = 1f; pitch = 1f }
                                1 -> { pluginSpeed = 1f; pluginVolume = 1f; pluginPitch = 1f }
                                else -> { globalSpeed = 1f; globalVolume = 1f; globalPitch = 1f }
                            }
                        },
                        onApplyScope = { applyScope(it) },
                    )
                }
            }
            } // 内容 Column 收尾（本区不滚：只有候选列表/音频参数段自带内滚）
            // 底部「取消/确定」动作行已删（拍板方案 A）：确认键挪进标题行——
            // 底栏贴面板底缘，Dialog 窗口拿不到导航栏 insets（navigationBarsPadding=0），
            // 定高/20dp 保底两轮修复都压不住「确认键被裁」；顶部锚定结构性免疫，
            // 内容区 weight(1f) 直接吃满面板底。取消语义由 ✕ / 点遮罩承担。
                } // navigationBarsPadding Column 收尾
            } // Surface 面板收尾
            } // BoxWithConstraints（弹窗窗口真实可用高）收尾
        } // Box（遮罩 + 底部对齐）收尾
    } // Dialog 收尾

    // 删除确认弹窗（⋮ 菜单 🗑 入口；深夜定稿：删除的粒度就是「你点的那一条配置项」，
    // 文案照插件 doDeleteVoiceAndReassign 口径、把「发音人」统一成「配置项」）：标题行=【tag - 显示名】，
    // 正文按该标签**是否已被角色占用**二选一。
    // 「已被分配」判定与候选行「已用」徽章同源（characterRecords.json 的 voice→角色名表）。
    deleteConfirmTarget?.let { delTarget ->
        val delDto = delTarget.config as? TtsConfigurationDTO
        val delTag = delDto?.speechRule?.tag.orEmpty()
        val tagLabel = ruleTags?.get(delTag) ?: delDto?.speechRule?.tagName.orEmpty()
        val tagShown = tagLabel.ifBlank { delTag }
        val assigned = remember(delTarget.id) {
            CharacterRecordsFile.readVoiceOwnerMap(effectiveRuleId)[delTag]
                .orEmpty().isNotEmpty()
        }
        AlertDialog(
            containerColor = androidx.compose.material3.MaterialTheme.colorScheme.surfaceContainerLow,
            onDismissRequest = { deleteConfirmTarget = null },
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
                TextButton(
                    onClick = {
                        deleteConfirmTarget = null
                        deletePreviewedConfig(delTarget)
                    },
                ) { Text(stringResource(R.string.role_voice_del_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { deleteConfirmTarget = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

/** 顶部「当前发音人」试听键的 previewingKey 哨兵（行键为 tag/voice 字符串，避撞） */
private const val PREVIEW_KEY_CURRENT = "‹current›"

/** 单次 LaunchedEffect 简写：key 变化时只执行一次 */
@Composable
private fun LaunchedEffectOnce(key: Any?, block: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) {
    androidx.compose.runtime.LaunchedEffect(key) { block() }
}

private fun snapParam(v: Float): Float =
    (kotlin.math.round(v * 100f) / 100f).coerceToRateRange()   // 12-10：顺带夹到实际生效区间（库里有 0.1/3.0 旧值）

/**
 * 行末 ⋮ 菜单（换声弹窗的候选行与顶部「当前发音人」行、**角色列表角色行**共用，
 * 用户 09-17 方案A；11-10 用户令「角色列表 ⋮ 换成换声面板那版」后角色列表也改走这里，
 * 不再各复制一份）。
 *
 * 菜单项与候选行**完全同源**：❤️喜欢 / 🚶路人 / 😈坏人（多选 toggle，点亮行尾打勾）
 * + 分隔线 + 🗑 删除配置项（10-04 回退原名，曾试「并随机分配」显歧义；行为不变——删除会立即
 * 随机分配替代发音人，说明文案在删除确认弹窗提示词，见 deletePreviewedConfig ③）。
 * 当前发音人行照搬这套语汇是为了零学习成本——用户已在候选行见过它；
 * 两处差异只在调用方给的标记键（顶部=topMarkKey，候选行=tag/voice）与删除目标。
 *
 * 标记项**点一次切一次、菜单不关**（可连点几个），点亮态即时反映到行内 emoji；
 * emoji 是彩色字形染不上色（与角色管理 v10 同款），故点亮态交给行尾勾。
 */
@Composable
internal fun VoiceOverflowMenu(
    marks: List<String>,
    onToggleMark: (String) -> Unit,
    deleteEnabled: Boolean,
    onDelete: () -> Unit,
    // 视觉盒尺寸（11-11 用户令「三个点菜单放大」，两处档位不同，故收成参数）：
    //   换声面板（顶部名字行 / 候选行）= 24dp 盒 + 20dp 图标
    //   角色管理列表（第二行标注行）  = 18dp 盒 + 14dp 图标
    // 为什么两处不一样：约束不同，不是"不统一"。
    //   · 面板顶部行高由 titleMedium lineHeight 24dp 决定、候选行 44dp（▶ 24 + 上下各 10）
    //     —— 24dp 盒放得下，放大到 20dp 图标也不会把任何一行撑高；
    //   · 角色列表第二行只有 16dp 文字高，盒必须 ≤18dp（再大就把右侧两行中心差从 21dp
    //     推回更大，正是用户 11-11 反复反馈的「右边比左边松」）。
    // 尺寸依据（同屏实测，1:1）：用户给的参照图 ⋮ 字形 13.1dp ≈ 20dp 图标 → 面板照此；
    //   列表旁边是 11sp 灰标注，按比例取 14dp。
    boxSize: Dp = 18.dp,
    iconSize: Dp = 14.dp,
) {
    // 尺寸由调用方给（默认 18dp 盒 / 14dp 图标，见参数注释）。
    // 沿革：11-10 为角色列表第二行引入紧凑盒（那行是纯文字标注、行高约 20dp，塞 48dp 盒会
    // 撑高整行、连带与左侧角色名的顶对齐一起偏）；11-11 用户令「他都是一个界面，肯定要统一」，
    // 换声面板顶部行与候选行也一并改过来，三处调用方口径一致，原来的 compact 开关
    // 已无 false 分支，遂删除参数（避免留一个永远为 true 的开关）。
    //
    // ⚠️ 视觉盒变小 ≠ 触控变小：M3 IconButton 自带 minimumInteractiveComponentSize，
    // 触摸目标仍是 48dp。用户对这点有过明确表述：「它触控区不是也不小吗」。
    var menuOpen by remember { mutableStateOf(false) }
    Box {
        // 右缘不留额外内衬（11-11 用户令「把换声面板那个三个点菜单右移一点，参照角色管理
        // 列表里那个」）：48dp 时代这里补过 padding(end = 8.dp)，导致换声面板的 ⋮ 比角色列表
        // 靠左 14dp，同一套界面两种疏密。现在统一 32dp 盒直接贴内容区右缘，
        // 字形到边的距离由 IconButton 自身居中留白决定，三处调用同一条右缘。
        //
        // 11-11 用户令（换声面板「三个点菜单跟播放键不在同一条水平线上」）：
        // IconButton 会按 LocalMinimumInteractiveComponentSize 给自身叠 48dp 最小触控尺寸，
        // 所以 Modifier.size(16.dp) 当时只缩小了"视觉盒"，**布局高度仍然是 48dp**。
        // 和 16dp 的 ▶ 放在同一个 Row(CenterVertically) 里时，⋮ 先把行高顶到 48dp、
        // 再垂直居中自己的字形，于是 ⋮ 明显比 ▶ 偏下。
        //
        // 解法：把 LocalMinimumInteractiveComponentSize 覆盖成 Dp.Unspecified，
        // 布局高度才真正等于 16dp，字形与 ▶ 同一条基线。
        // ⚠️ 代价：⋮ 的触控目标从 48dp 降为 16dp 见方。此处可接受——它右边紧邻整行
        //    可点区域（点行=选中），且视觉盒本来就只有 16dp，用户点的是看得见的那一小块。
        //    若日后要恢复无障碍 48dp 触控，撤掉这个 CompositionLocalProvider 即可
        //    （代价是行高回到 48dp、与 ▶ 再次错位）。
        androidx.compose.runtime.CompositionLocalProvider(
            androidx.compose.material3.LocalMinimumInteractiveComponentSize provides
                androidx.compose.ui.unit.Dp.Unspecified
        ) {
        IconButton(
            onClick = { menuOpen = true },
            // 11-11 沿革：32 → 20 → 16dp（当时以为是 ⋮ 撑高了行距）→ 现在 18/24dp。
            // ⚠️ 复盘：16dp 那轮压不动行距，真因不在 ⋮，而在角色列表标签框上的
            //    `.minimumInteractiveComponentSize()`（已删，见 RoleListScreen:1328 注释）。
            //    现在行高归位，⋮ 可以按旁边的字号正常放大。
            modifier = Modifier.size(boxSize),
        ) {
            Icon(
                Icons.Filled.MoreVert,
                contentDescription = "更多操作",
                // 图标与盒保持 2dp 内衬的比例（20/24、14/18）
                modifier = Modifier.size(iconSize),
            )
        }
        }
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            VoiceMarksFile.MARK_ITEMS.forEach { (mark, emojiText, label) ->
                DropdownMenuItem(
                    text = { Text(label) },
                    leadingIcon = { Text(emojiText) },
                    trailingIcon = {
                        if (mark in marks) Icon(Icons.Filled.Check, contentDescription = "已点亮")
                    },
                    // 多选：点一次切一次，菜单不关（可连点几个）；点亮态即时反映到行内 emoji
                    onClick = { onToggleMark(mark) },
                )
            }
            HorizontalDivider()
            DropdownMenuItem(
                // 文案 10-04 回退原名（试过「并随机分配」显歧义）；行为不变，提示词在删除确认弹窗
                text = { Text("删除配置项", color = MaterialTheme.colorScheme.error) },
                leadingIcon = {
                    Icon(
                        Icons.Filled.Delete,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                    )
                },
                enabled = deleteEnabled,
                onClick = {
                    menuOpen = false
                    onDelete()
                },
            )
        }
    }
}

/**
 * 候选行（绑定/非绑定共用；用户 09-12 晚定稿紧凑化——原行内塞 ▶+3 标记+🗑 五键，窄屏把名字挤没）：
 * - 行内常驻：名字 + 点亮标记 emoji（跟在名字后）+ ▶ 试听 + ⋮；
 * - ⋮ 菜单：❤️喜欢 / 🚶路人 / 😈坏人（多选 toggle，点亮行尾打勾）+ 分隔线 + 🗑 删除配置项；
 *   emoji 是彩色字形染不上色（角色管理 v10 也是靠描边/勾表达点亮，非染色），故点亮态交给行尾勾，
 *   行内则只显示已点亮的 emoji；
 * - 抽共用组件的原因：两侧只差"标记键/删除目标"，行形态必须一致，免得以后同步维护两处。
 *   [nameColor] 由调用方给：绑定行与旁白行的选中色语义略有差异。
 */
@Composable
private fun CandidateRow(
    text: String,
    // 插件名（11-09 用户令「插件名+可点标记 chip（重）」）：名字后缀「· 插件名(前4字)」
    // 小字灰，独立 Text 钉住不参与省略（与顶部当前发音人/角色列表注释行同口径）；
    // null=不显示（音效槽位等无插件场景）
    pluginName: String?,
    isCurrent: Boolean,
    isPending: Boolean,
    nameColor: Color,
    onClick: () -> Unit,
    playing: Boolean,
    synthesizing: Boolean,
    previewColor: Color,
    onPreview: () -> Unit,
    marks: List<String>,
    onToggleMark: (String) -> Unit,
    deleteEnabled: Boolean,
    onDelete: () -> Unit,
    // 该标签已被其他角色占用（方案A）：名字后标「已用」小徽章；
    // 仅绑定分支传 true，非绑定分支走默认 false 不显示
    usedBadge: Boolean = false,
) {
    Row(
        // 11-11 用户令「候选列表行间距太近了」：2dp → 10dp。
        // 上一版去掉 ▶ 的 vertical 内衬后，行高只剩文字（约 20dp），相邻候选几乎叠在一起。
        // 10dp 让每行到 **44dp**（内容 24dp 由 ▶ 的 titleMedium lineHeight 决定 + 上下各 10dp），
        // 恰好落在 44dp 的可点高度上（整行可点）。
        // ⚠️ 这个 44 是「▶ 24 + 20」得来的，不是「名字 20 + 20」——名字不是行高控制项。
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // ===== 左列（11-09 用户令终稿）：一行式=✓前缀+显示名+已用徽章+标记 emoji
        // +（插件名括号灰字）；插件名并入第一行（用户令「显示名和插件应该放一行」），
        // Column 保留作 weight 容器（Top 对齐语义不再关键，单行内 Center 即可）
        Column(Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // 名字：11-10 四修（用户第二次追问「空间充裕却省略显示名，你处理了吗」）
                //
                // ## 为什么之前两次都没修好
                //
                // 本行是 Row{ Column(weight 1f){ Row{ 名字, 插件名, 已用, emoji, Spacer(weight 1f) } }, ▶, ⋮ }。
                // 名字只要挂 weight 1f，就会与外层 **Spacer 的 weight 1f 平分**剩余宽，
                // 于是拿到约一半、右边空着却断字；改成 fill=true 只是让它"想撑满"，
                // 平分关系没变，仍然只拿到一半。这是同一个坑踩两次。
                //
                // ## 现在
                //
                // 名字与 Spacer **都不再用 weight**：
                //   · 名字 `widthIn(max = 可用宽)` + TruncatedAnnotatedText 自己按整字截；
                //   · 外面那个 Spacer 去掉，改由名字后侧的 `Spacer(weight 1f)` 单独推右。
                // 结果：名字是**唯一**的 weight 分配者（fill=false：按内容宽收缩，
                // 不强行撑开），有界约束使 TruncatedAnnotatedText 拿到真实可用宽；
                // 末尾 Spacer 改成普通 Spacer(0dp) 不再抢宽。
                BoxWithConstraints(Modifier.weight(1f, fill = false)) {
                    TruncatedAnnotatedText(
                        text = AnnotatedString((if (isCurrent) "✓ " else "") + text),
                        // 选择列表行名 14sp（11-09 用户令「字号改小点」）
                        style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp),
                        color = nameColor,
                        maxWidth = maxWidth,
                    )
                }
                // 插件名（11-09 用户令「已用和 emoji 标签应该在插件名之后」）：
                // 顺序=显示名 · 插件名 · 已用 · emoji——插件名分隔点灰字（11sp）
                // 紧跟显示名；已用/emoji 挪到其后
                if (pluginName != null) {
                    Text(
                        "· $pluginName",
                        style = MaterialTheme.typography.labelSmall,
                        // 同顶部：日志插件牌灰青固定色（11-10 用户令）
                        color = pluginChipColor(),
                        maxLines = 1,
                        overflow = TextOverflow.Clip,
                        modifier = Modifier.padding(start = 4.dp),
                    )
                }
                if (usedBadge) {
                    // 「已用」徽章（方案A）：主色淡底圆角 chip；占用≠禁用，行仍可点选改绑
                    Text(
                        "已用",
                        modifier = Modifier
                            .padding(start = 4.dp)
                            .background(
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                                AppShapes.md,
                            )
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                    )
                }
                // 已点亮标记 emoji（钉最后）。
                // 11-10 五修（用户令「换声面板的 emoji 也是点击不取消，统一走右侧三点菜单」）：
                // **只显示、不可点**，与角色列表同一口径——取消标记改从行尾 ⋮ 菜单操作
                // （菜单里本就是同一组三项 toggle，点一次切一次，语义完整）。
                // 理由同角色列表：emoji 是 13sp 小字，紧邻 ▶ 热区，误触代价是「想取消却开唱」。
                val litMarks = VoiceMarksFile.MARK_ITEMS.filter { it.first in marks }
                litMarks.forEach { (_, emojiText) ->
                    Text(
                        emojiText,
                        fontSize = 13.sp,
                        maxLines = 1,
                        modifier = Modifier
                            .padding(start = 4.dp)
                            .padding(horizontal = 4.dp, vertical = 1.dp),
                    )
                }
                // 11-10 四修：**删掉原来的 Spacer(weight 1f)**。
                // 它与名字的 weight 平分剩余宽，正是「空间很充裕、显示名却被省略」的根因：
                // 名字只拿到约一半宽，右边明明空着却断字。
                // 现在名字是行内**唯一**的 weight（fill=false，按内容宽收缩），
                // 插件名/已用/emoji 按内容紧随；▶ 与 ⋮ 在外层 Row，
                // 由 Column(weight 1f) 吃满剩余自然顶到右缘，不需要这个 Spacer。
            }
        }
        // 11-11 用户令「纯显示名也得跟后面的播放键有距离，后面跟的是已用或 emoji
        // 那可以没有距离」：三者都没有时才补间距。
        // ⚠️ 同 16dp 口径（与角色列表一致），别单独改成别的数。
        if (pluginName == null && !usedBadge && marks.isEmpty()) Spacer(Modifier.width(16.dp))
        // ▶ 试听（11-11 用户令：与 ⋮ 同级，图标 20dp + 24dp 盒）。
        // 本行高度的真实构成：24dp 盒 + 外层 padding(vertical = 10dp) × 2 = 44dp（与改前一致）。
        PreviewIconButton(
            playing = playing,
            synthesizing = synthesizing,
            tint = previewColor,
            onClick = onPreview,
        )
        Spacer(Modifier.width(4.dp))
        // 与面板顶部行同档位（24dp 盒 / 20dp 图标）：同一个面板里两处 ⋮ 必须一样大。
        // 本行高度的真实构成（11-11 核对，别再凭印象写）：
        //   ▶ 图标盒 = **24dp**（名字 14sp 只有 20dp，不是控制项）
        //   + 外层 padding(vertical = 10dp) × 2  ⇒ 每行 **44dp**（与改前一致）
        // 24dp 盒与 ⋮ 的 24dp 盒等高，改成图标后行高一点没变，不会把候选列表撑松。
        VoiceOverflowMenu(
            marks = marks,
            onToggleMark = onToggleMark,
            deleteEnabled = deleteEnabled,
            onDelete = onDelete,
            boxSize = 24.dp,
            iconSize = 20.dp,
        )
    }
}

/**
 * 本地音效槽位的两种形态：
 * - tagName：`本地音效N`（规则 tags 表把 localSoundN 映射成它）
 * - tag(id) ：`localSound1`~`localSound100`（规则循环注册；JReadConfigMigration 的
 *   RULE_SOUND_TAG_REGEX 同款）
 *
 * 为什么音效槽位不能读发音人池：池子 fayinren.json 由规则 detectAvailableVoices 生成，
 * 它只遍历 GENSHIN_CHARACTERS（音色标签），localSound 前缀不在其中，音效标签永远进不去池子
 * ——按池子取候选只会得到一堆 TTS 音色（09-13 截图实锤）。故音效槽位改从配置表枚举同族槽位。
 */
internal val LOCAL_SOUND_TAG_NAME = Regex("本地音效\\d*")

private val LOCAL_SOUND_TAG = Regex("^localSound\\d+$")

/** localSound7 → 本地音效7（候选行显示用，tagName 口径与规则 tags 表一致） */
private fun localSoundSlotLabel(tag: String): String =
    "本地音效" + tag.removePrefix("localSound")

/**
 * 大分类=标签显示名剥尾部数字（女青年01→女青年、本地音效1→本地音效）；
 * 显示名不带尾序号的整名独立成类（旁白、男、女、【】括号发音人等，括号系不合并）。
 * 与列表页标签两层弹窗的大分类同口径同来源（rule.tags 查显示名后剥尾号）。
 */
/**
 * 分类字段（终版，形态四易：输入框轮廓 → 全宽状态条 → 填色胶囊 → **灰底字段**）。
 *
 * 分类是**当前状态**、不是待输入项，故不用 OutlinedTextField 轮廓（跟旁边搜索框同形，分不出哪块
 * 是分类）；也不能用 `secondaryContainer` 填充——那个色在 MD3 里是 **SegmentedButton 选中态**的
 * 官方指定色，上面的「更换发音人/音频参数」正在用，分类再填就变成"第三个已选中的分段项"，
 * 与分段平级、层级被压平（察觉"都是胶囊形状、分类还填色，会不会混"）。
 * 故取**填色以外**的一种：`surfaceContainerHighest` 灰底 + 8dp 方角 + **56dp 与同行的搜索框等高**
 * ——读成"一对字段"（左=筛选条件，右=输入），填色在面板里只保留"分段选中"一个含义。
 *
 * switchable=true：尾部带下拉箭头（可切，点击弹 AppSelectionDialog），灰底字段形态；
 * false：**无底、无框、48dp 行高**（只读），纯文字信息，彻底不像 chip、不会被当成可点项。
 * 三处调用同源：绑定模式角色槽位（可切，与搜索框同行）、绑定模式音效槽位（只读）、
 * 旁白/对话/括号等非绑定类（只读）。
 */
@Composable
private fun CategoryChip(
    value: String,
    modifier: Modifier = Modifier,
    switchable: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    Surface(
        modifier = modifier
            // 最小 104dp（仅可切版）：容得下 3 字分类名 + 图标 + 箭头，比它长的名字自然撑开；
            // 只读版无底无框、就是个文字标签，不需要最小宽（否则内容会被居中在一片看不见的
            // 104dp 里、凭空多出一段缩进）
            .then(if (switchable) Modifier.widthIn(min = 104.dp) else Modifier)
            // 可切版 56dp：与同一行的搜索框（M3 OutlinedTextField 默认 56dp）齐平，两件读成
            // "一对字段"；只读版 48dp 行高（与其他信息行同节奏）
            .height(if (switchable) 56.dp else 48.dp)
            .then(
                if (switchable && onClick != null) {
                    Modifier.clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() },
                    ) { onClick() }
                } else Modifier
            ),
        // 8dp 方角 = 字段语汇，与上面的胶囊分段、下面的搜索框（4dp 描边）都不同族
        shape = AppShapes.md,
        // 可切=灰底字段；只读=透明（Surface 画不出东西 → 视觉上就是一行纯文字）
        color = if (switchable) MaterialTheme.colorScheme.surfaceContainerHighest
        else Color.Transparent,
    ) {
        Row(
            // 可切版文字在灰底字段内左右各留 12dp；只读版是纯文字标签，与下方候选行同一条左缘
            modifier = Modifier.padding(horizontal = if (switchable) 12.dp else 0.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Icon(
                Icons.Default.Category,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.width(6.dp))
            // 12-15 用户令「分类字段本来文字也短，没啥好截的，也不应该截」：
            // 这里**不做截断**——分类名是固定枚举（女青年/男中年/旁白…最多 4 字），
            // 灰底字段还有 104dp 最小宽，永远放得下；走截断只会在宽度紧张时把
            // 「女青年」退成「女青」这种无意义结果。
            // 兜底仍留 maxLines=1 + Clip：分类若是极长的自定义值，宁可裁在框外，
            // 也不换行把 56dp 的行高顶破。
            Text(
                text = value.ifBlank { "—" },
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Clip,
            )
            if (switchable) {
                Spacer(Modifier.width(4.dp))
                Icon(
                    Icons.Default.KeyboardArrowDown,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

private fun extractTagCategory(name: String): String {
    val m = Regex("^(.+?)(\\d+)$").find(name)
    return m?.groupValues?.get(1) ?: name
}
