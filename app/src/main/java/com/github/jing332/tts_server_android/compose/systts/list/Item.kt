package com.github.jing332.tts_server_android.compose.systts.list

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountTree
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CopyAll
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Output
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView

import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.github.jing332.common.utils.StringUtils.limitLength
import com.github.jing332.common.utils.limitByNameWidth
import com.github.jing332.common.utils.limitByDisplayWidth
import com.github.jing332.compose.widgets.AppDropdownMenu
import com.github.jing332.compose.widgets.LongClickIconButton
import com.github.jing332.compose.widgets.htmlcompose.HtmlText
import com.github.jing332.tts_server_android.R
import com.github.jing332.tts_server_android.compose.theme.AppShapes
import com.github.jing332.tts_server_android.compose.theme.neutralCardColor
import com.github.jing332.tts_server_android.compose.theme.pluginChipColor
import com.github.jing332.tts_server_android.conf.AppConfig
import com.github.jing332.tts_server_android.service.systts.help.VoiceMarksFile
import org.burnoutcrew.reorderable.ReorderableLazyListState
import org.burnoutcrew.reorderable.detectReorder


@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun Item(
    modifier: Modifier,
    name: String,
    // 点亮的发音人标记 emoji（用户 09-12 晚：与日志面板同源 voice_marks.json，跟在名字后显示）
    marks: List<String> = emptyList(),
    // 标记 toggle（10-06 用户令：卡片⋮菜单也可打标记）；默认空实现=旧调用方零改动
    onToggleMark: (String) -> Unit = {},
    tagName: String,
    type: String,
    desc: String,
    params: String,
    // 卡片参数行「最终：语速x，音量y，音高z」（配置项×插件×全局乘积，12-09 恢复三层时补回）；
    // 空串 = 该卡片不显示（BGM 等不参与三层的配置）。与弹窗终值行/日志参数段同一口径。
    audioParamsLine: String = "",
    reorderState: ReorderableLazyListState,

    standby: Boolean,
    enabled: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    onClick: () -> Unit,
    onLongClick: () -> Unit,

    onCopy: () -> Unit,
    onDelete: () -> Unit,
    onEdit: () -> Unit,
    onAudition: () -> Unit,
    onExport: () -> Unit,
    onMoveToSubGroup: () -> Unit = {},
    onSwitchTag: () -> Unit = {},
    // 音频参数：卡片⋮菜单直达三层弹窗（配置项/插件/全局），不进编辑页（用户要求就地触发）
    onAudioParams: () -> Unit = {},
    // BGM 走独立字段(BgmConfiguration.volume)，不参与 audioParams 三层体系，
    // 弹窗对它无意义(AudioParamsDialog 对非 TtsConfigurationDTO 直接 return)，故菜单隐藏该项
    showAudioParamsEntry: Boolean = true,
    isInSubGroup: Boolean = false,
) {
    val view = LocalView.current
    val context = LocalContext.current

    val limitNameLen by remember { AppConfig.limitNameLength }
    // 统一截断（12-06 改口径）：走 limitByNameWidth —— 按显示宽度限宽 + 只丢"显示不全"的段
    //（半截竖线「｜女」、半截括号「(P」一律整段不要），与日志/弹窗全站一口径。
    // 旧实现走按码点截的 limitDisplayLength：中英一视同仁浪费宽度，且会留半截段。
    // 标记 emoji 拼在截断后名字后（同槽一起限长的口径见下 nameWithMarks）
    val limitedName = remember(name, limitNameLen) {
        if (limitNameLen == 0) name else name.limitByNameWidth(limitNameLen)
    }
    // 点亮的标记 emoji 拼在名字后（未点亮不占位；顺序固定 喜欢→路人→坏人，见 VoiceMarksFile.MARK_ITEMS）。
    // 名字超长被省略号吃掉时标记可能一并裁掉——与日志面板同取舍：名字优先，不额外占一行
    val markEmoji = VoiceMarksFile.emojiOf(marks)
    val nameWithMarks = if (markEmoji.isEmpty()) limitedName else "$limitedName $markEmoji"

    // 11-11 三次修订定稿：卡面 = 主题 surfaceContainerLow（即用户要的「之前那个中性灰」）。
    // 沿革：①hunyuan 时代吃 M3 默认色（surfaceContainerLow = #F7F2FA，微紫，C*=4.49）
    // → ②10-10「底色中性化」批把中性槽压成纯灰 #F9F9F9（C*=0.01），卡片与页底对比只剩 1.028
    // → ③11-08 试过纯白+6dp 阴影，装机实测「不如以前」回滚
    // → ④11-11 早先按用户令回 #F7F2FA，但用户随即反馈「某些主题下太突兀」（微紫在绿/雾底上串色），
    //    退回旧灰 #F9F9F9 又「不够突出」（对紫页底只有 1.004），我试做了四档中性灰，
    //    用户「没啥感觉」→ ⑤最终按用户令回退到 surfaceContainerLow，不再自造色值。
    // 细节与取舍见 theme/Theme.kt 的 neutralCardColor()。
    // ⚠️ 只改颜色、不加阴影——11-08 翻车的是 6dp 重阴影，不是颜色。
    ElevatedCard(
        modifier = modifier,
        colors = CardDefaults.elevatedCardColors(
            containerColor = neutralCardColor()
        )
    ) {
        // 卡片中间区域单击：与右侧显式按钮互补
        // 默认(swapButton=false,右侧是编辑)：单击=试听；交换后(swapButton=true,右侧是试听)：单击=编辑
        val swapButton = AppConfig.isSwapListenAndEditButton.value
        // 12-06 七稿（用户定 A 案：完全 MD3 卡片 + M3 列表项度量）：
        // 容器/圆角/阴影本来就是 M3 默认（surfaceContainerLow / CornerMedium 12dp / Level1 1dp），
        // 真正偏离的是度量，这里全部对齐官方值：
        //   标题 bodyLarge 16sp/400、支持文字 bodyMedium 14sp/onSurfaceVariant、
        //   内边距 16dp、行高下限 72dp（M3 两行列表项）、触控 48dp、标签改 32dp Chip。
        // 结构也从 ConstraintLayout 换成一列 Row：M3 列表项就是 leading/title/support/trailing，
        // 不再需要按坐标摆位——原来那套 ref 摆法正是「标签比名字高半行」的来源。
        // ⚠️ 顺序按用户先前的明确要求：试听 🎧 在「旁白」标签左边，⋮ 最右。
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(
                    onClickLabel = stringResource(if (swapButton) R.string.edit else R.string.audition),
                    onClick = { if (swapButton) onEdit() else onAudition() },
                )
                .semantics {
                    customActions = listOf(
                        CustomAccessibilityAction(context.getString(R.string.edit)) { onEdit(); true },
                        CustomAccessibilityAction(context.getString(R.string.delete)) { onDelete(); true },
                        CustomAccessibilityAction(context.getString(R.string.copy)) { onCopy(); true },
                        CustomAccessibilityAction(context.getString(R.string.audition)) { onAudition(); true },
                        CustomAccessibilityAction(context.getString(R.string.export_config)) { onExport(); true }
                    )
                }
                // 12-07：行高不用 defaultMinSize(72) 下限——卡片高度完全由内容决定，不设 72dp 下限。
                // （12-10 定版是四行：名字 / 音色ID / 参数行 / 采样率；BGM 卡无参数行会矮一行。）
                // 12-07 05:0x 用户实机反馈「耳机和三个点离上下都有点近」：
                // 卡片上下 4dp → 6dp，配合下面第二行自带 vertical=3dp，让 🎧⋮ 上下各留到约 13dp / 9dp。
                // 12-07 晚用户令「留白按以前」：上下 8dp → 4dp（改版前是 padding(vertical=4dp)）。
                // 12-07 边距口径（三处都按「与改版前/分组行一致」核过，勿再各拍一个数）：
                // · 左 start=0：M3 Checkbox 是「48dp 触控盒 + 18dp 框居中」，框左右天然各留
                //   15dp 内衬，这层内衬本身即视觉留白。再叠 start=16 会让框距卡边变 31dp
                //   （用户实报「复选框左边距太靠右」）；取 0 后 15dp，与改版前一致。
                // · 右 end=0：分组行 ⋮ 是「48dp Box + 行尾 end=8」，即盒右缘距屏 8dp；
                //   卡片外层另有 padding(horizontal=8)，故卡内 end 必须为 0 才能让两处 ⋮
                //   右缘都落在距屏 8dp 同一条竖线上。（上一稿写 end=8 会让卡内 ⋮ 偏左 8dp。）
                // · 标签右边距由第一行单独补 4dp：改版前标签是 parent.end + padding(end=4)，
                //   即距屏 8+4=12dp；现由 8(外层)+0(卡内)+4(第一行) 复现同一个 12dp。
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // M3 Checkbox：自带 48dp 触控盒 + 18dp 框 / 2dp 描边 / 2dp 圆角，不要人为拉高
            Row(Modifier.detectReorder(reorderState)) {
                Checkbox(
                    modifier = Modifier.semantics {
                        role = Role.Switch
                        context
                            .getString(
                                if (enabled) R.string.config_enabled_desc else R.string.config_disabled_desc,
                                limitedName
                            )
                            .let {
                                contentDescription = it
                                stateDescription = it
                            }
                    },
                    checked = enabled,
                    onCheckedChange = onEnabledChange,
                )
            }

            // 正文四行（12-10 定版）：名字 / 音色ID / 参数行 / 采样率；
            // 右侧：标签（名字行右）→ 🎧⋮（音色ID+参数行块右、跨两行垂直居中）→ 插件名（采样率行右）。
            // 左 4dp 叠在 Checkbox 的 48dp 触控盒之后：框右缘在卡边 33dp（15dp 内衬 + 18dp 框），
            // 正文起点 48+4=52dp，与框之间留 19dp，和 M3 列表项 leading→text 的观感一致。
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 4.dp),
            ) {
                // 第一行：名字 + 旁白标签（标签仍在最右，点它改分类方便）。
                // 12-07 05:2x 用户实机反馈「三个点菜单跟插件名右边距不一致，要看那道线」：
                // 实测全列表（顶栏、各分组行、卡片）的 ⋮ 圆点右缘都落在同一条竖线 x≈1154（约卡内右 20dp）。
                // 标签框原来 end=4dp 贴在卡片右边（比 ⋮ 圆点靠右 ~15dp），插件名也偏右 → 右侧三条线。
                // 现统一 end=20dp，把标签框收到 ⋮ 圆点那条竖线上，与插件名、⋮ 圆点同一条右缘。
                Row(
                    modifier = Modifier.padding(end = 20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        nameWithMarks,
                        // M3 bodyLarge = 16sp / lineHeight 24 / weight 400。
                        // 12-06 七稿：由 18sp/500 回官方档——用户选 A 即「完全 MD3」，
                        // 代价是比自己页面的分组标题(18sp)小一档，这是官方规范，不是漏改。
                        // 12-07 晚用户令「配置项声音名字字号有点大」→ 由 16sp 缩到 15sp：
                        // 一级分组 18sp、二级子分组头 16sp，卡片名字 15sp 保持在分组下一档，
                        // 又与 13sp 正文拉开两档。16sp 是改版前口径，15sp 是用户明确要求的新口径。
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontSize = 15.sp,
                            // 12-10 用户令「第一行和第二行间距小一点」：titleMedium 默认 24sp 行高
                            // 对 15sp 的字留出约 5dp 空档，压到 20sp 后名字与音色ID 之间从约 12dp 收到约 6dp。
                            lineHeight = 20.sp,
                        ),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        // weight(1f)：名字占满剩余宽度，标签自然顶到右缘；名字过长则省略号截断。
                        // ⚠️ 别改 fill=false——剩余空间会留在**行尾**，名字与标签挤在左半边、右缘空一截。
                        modifier = Modifier.weight(1f),
                    )

                    val limitLen by remember { AppConfig.limitTagLength }
                    val limitedTagName = remember(tagName, limitLen) {
                        if (limitLen == 0) tagName else tagName.limitLength(limitLen)
                    }
                    if (limitedTagName.isNotEmpty())
                        TagScreen(
                            Modifier.clickable { onSwitchTag() },
                            tag = limitedTagName,
                        )
                }

                // 第二块（12-10 定版）：左「音色ID + 参数行」两行，右侧 🎧 试听 + ⋮ **浮**在两行右端、
                // 垂直居中。第 4 行仍是采样率 + 待机 + 插件名。
                //
                // 为什么是浮层而不是并排：12-06 改版前是 ConstraintLayout——文字 Column 占满整宽，
                // 两个按钮浮在上面（不进布局流，见 a68556ee^ 的 contentRef=fillMaxWidth + buttonsRef）。
                // 12-09 我改成「图标占位 + 文字 weight(1f)」后，360dp 屏（真机 1260px ÷ 3.5 = 360dp、
                // fontScale 1.12）下文字区只剩 204dp，而「最终：语速1.05，音量1.0，音高1.0」
                // 按 13sp×1.12 需要约 261dp ⇒ 必被省略号吃掉（用户 12-10 实拍截图）。
                // 现在按以前那样改回浮层：参数行拿整宽（292dp），不截断。
                //
                // ⚠️ 已知取舍（12-10 定稿 12sp）：常规三项全写约 204dp，正好收在图标左缘
                // （图标块从 204dp 起）；任一维出现两位小数时约 211~218dp，尾部会从 🎧 图标
                // 下方穿过约 4~14dp（三项都两位小数时约 218dp / 14dp）。这是「文字整宽 +
                // 图标浮层」这一几何的必然结果（12-06 前同样如此，只是那时参数行没有
                // 「最终：」前缀、少 3 字）。要彻底避开只能缩字号或去前缀，两者都已被用户否掉
                // （12-10 先否去前缀、后否省略 1.0）；12sp 已是按名字 15sp 同比例（0.8125）推导的档位，
                // 不要擅自再改。
                // 音色ID 那行仍按图标宽度留位（20 字符的长 ID 才不会压到图标上）。
                Box(modifier = Modifier.padding(top = 1.dp, bottom = 3.dp)) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        HtmlText(
                            text = desc,
                            // 88dp = 图标块总宽（🎧 4+24+24 + ⋮ 24+12），只有音色ID 需要让位
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = 88.dp),
                            // <small> 层标靠 RelativeSizeSpan 缩放，基准是 fontSize 参数，必须显式传
                            // 12-07 用户实机反馈「voice 那一串字号过大」：当时回改版前口径 13sp；
                            // 12-10 按名字 15sp 同比例（0.8125）再降到 12sp，与参数行/插件名同档。
                            // MD3 支持文字 14sp 是通用列表项规范，但本 App 是密集面板，不该为「完全 MD3」改它。
                            // 行高 17sp（12-10 用户令「行间距小一点」）：12sp 的字配 17sp 行高，
                            // 比 bodyMedium 默认 20sp 紧，名字与音色行之间从约 12dp 收到约 6dp。
                            fontSize = 12.sp,
                            style = MaterialTheme.typography.bodyMedium.copy(
                                fontSize = 12.sp,
                                lineHeight = 17.sp,
                                color = MaterialTheme.colorScheme.onBackground,
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )

                        // 参数行（12-09 补回内容；12-10 定字号）：在音色ID 下面同一块内，占满整宽
                        // （**不让位**给图标，见上）。BGM 等不参与三层的卡为空串 → 不占行。
                        //
                        // 字号 12sp：名字 12-07 从 16 缩到 15 后，正文档按同比例 13→12（16×0.8125=13、
                        // 15×0.8125=12.2）；与音色ID、插件名同档，采样率再小一档 11sp。
                        // 实测（Noto CJK、fontScale 1.12、360dp）：三项全写 12sp = 204dp，
                        // 正好收在图标左缘（图标块从 204dp 起）——13sp 是 233dp 会压过去 29dp。
                        // 极端值（三个两位小数）约 218dp，仍会轻微压到耳机 14dp，属可接受残留。
                        if (audioParamsLine.isNotEmpty()) {
                            Text(
                                text = audioParamsLine,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 1.dp),
                                style = MaterialTheme.typography.bodyMedium.copy(
                                    fontSize = 12.sp,
                                    lineHeight = 17.sp,
                                    color = MaterialTheme.colorScheme.onBackground,
                                ),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    // 图标浮层：垂直居中于上面那个「音色ID + 参数行」整体
                    Row(
                        modifier = Modifier.align(Alignment.CenterEnd),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {

                    // 🎧 试听：视觉 24dp。原意是 48dp 点击盒叠在行上、不撑行高，但外层
                    // size(24dp) 会把内层 48dp 约束回 24dp（实际热区 24dp，已知限制，见交接 #061 §九）。
                    // 12-07 晚用户令「图标间距按以前」：改版前两个按钮各占 48dp 位、图标中心距 ≈48dp。
                    // 12-10 改成浮层后宽度不再冲突（参数行走整宽），所以 12-10 早间那版「收紧到 16dp」
                    // 回退为原来的 24dp —— 两个图标的中心距、⋮ 与分组行的对齐竖线全部回到原样。
                    Box(
                        modifier = Modifier
                            .padding(start = 4.dp, end = 24.dp)
                            .size(24.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clickable { if (swapButton) onAudition() else onEdit() },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = if (swapButton) Icons.Default.Headphones else Icons.Default.Edit,
                                contentDescription = stringResource(
                                    id = if (swapButton) R.string.audition else R.string.edit_desc,
                                    name
                                ),
                                modifier = Modifier.size(24.dp),
                            )
                        }
                    }

                    // 第二块右侧的 ⋮：右侧补 12dp 让图标中心对上分组行。
                    // 12-07 用户实拍：「三个点菜单跟分组的没对齐」。核数：
                    //  · 分组行 ⋮ = Box(48dp) + 行尾 end=8dp → 图标中心距屏 8+24 = **32dp**
                    //  · 卡片 ⋮ 原 = Box(24dp)、贴卡右缘（卡外层 padding 8dp）→ 中心距屏 8+12 = **20dp**
                    // 差 12dp。这里给盒子补 end=12dp：盒右缘退到距屏 20dp，图标中心落到 32dp，两处一条线。
                    // （不把盒子改 48dp——那会把第二行撑到 48dp、卡片又变高，正是 12-07 避开的坑。）
                    // ⋮ 同 🎧：外层 24dp 参与布局；内层名义 48dp 会被外层约束回 24dp（实际热区 24dp，同属已知限制）。
                    var showOptions by remember { mutableStateOf(false) }
                    Box(
                        modifier = Modifier
                            .padding(end = 12.dp)
                            .size(24.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier.size(48.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            LongClickIconButton(
                                onClick = { showOptions = true },
                                onLongClick = { if (swapButton) onEdit() else onAudition() },
                                onLongClickLabel = stringResource(id = if (swapButton) R.string.edit else R.string.audition)
                            ) {
                                Icon(
                                    Icons.Default.MoreVert,
                                    stringResource(id = R.string.more_options_desc, name),
                                    // 12-07 用户问「是不是太小了」：是——卡片这里是 20dp，
                                    // 分组行的 ⋮ 是 Material Icon 默认 24dp，小一圈。统一到 24dp，
                                    // 两处 ⋮ 字号+位置都与分组行一致（24dp 图标正好填满 24dp 视觉位，
                                    // 行高不变，仍是两行紧凑卡）。
                                    modifier = Modifier.size(24.dp),
                                )

                        AppDropdownMenu(
                            expanded = showOptions,
                            onDismissRequest = { showOptions = false }) {

                            DropdownMenuItem(
                                text = { Text(stringResource(id = if (swapButton) R.string.edit else R.string.audition)) },
                                onClick = {
                                    showOptions = false
                                    if (swapButton)
                                        onEdit()
                                    else
                                        onAudition()
                                },
                                leadingIcon = {
                                    Icon(
                                        if (swapButton) Icons.Default.Edit else Icons.Default.Headphones,
                                        null
                                    )
                                }
                            )

                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.copy)) },
                                onClick = {
                                    showOptions = false
                                    onCopy()
                                },
                                leadingIcon = {
                                    Icon(Icons.Default.CopyAll, stringResource(R.string.copy))
                                }
                            )
                            // 12-09 用户令「形式和位置都不用变，改到拉平之后」：入口恢复。
                            // 音频参数：直达三层弹窗（配置项/插件/全局），不进编辑页（用户要求就地触发）。
                            // 三层一律乘在拉平之后，装配见 SpeakerRateComposer。
                            if (showAudioParamsEntry)
                                DropdownMenuItem(
                                    text = { Text(stringResource(id = R.string.audio_params)) },
                                    onClick = {
                                        showOptions = false
                                        onAudioParams()
                                    },
                                    leadingIcon = {
                                        Icon(Icons.Default.Speed, stringResource(id = R.string.audio_params))
                                    }
                                )
                            DropdownMenuItem(
                                // 「其他分组」统称：选择器支持 同组换子分组/跨大分组/新建/回根目录，
                                // 原名「移动到子分组」漏了跨大分组与根目录（用户 09-12 拍板改名）
                                text = { Text("移动到其他分组") },
                                onClick = {
                                    showOptions = false
                                    onMoveToSubGroup()
                                },
                                leadingIcon = {
                                    Icon(Icons.Default.AccountTree, null)
                                }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.export_config)) },
                                onClick = {
                                    showOptions = false
                                    onExport()
                                },
                                leadingIcon = {
                                    Icon(Icons.Default.Output, stringResource(R.string.export_config))
                                }
                            )
                            // 发音人标记（10-06 用户令：卡片⋮也可打标记，与换声弹窗行内 ⋮ 同源同款）：
                            // 多选 toggle、点一次切一次菜单不关（可连点几个），点亮态即时反映到名字后 emoji
                            VoiceMarksFile.MARK_ITEMS.forEach { (mark, emojiText, label) ->
                                DropdownMenuItem(
                                    text = { Text(label) },
                                    leadingIcon = { Text(emojiText) },
                                    trailingIcon = {
                                        if (mark in marks)
                                            Icon(Icons.Default.Check, stringResource(R.string.tagged_mark_on))
                                    },
                                    onClick = { onToggleMark(mark) },
                                )
                            }
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.delete)) },
                                onClick = {
                                    showOptions = false
                                    onDelete()
                                },
                                leadingIcon = {
                                    Icon(
                                        Icons.Default.DeleteForever,
                                        null,
                                        tint = MaterialTheme.colorScheme.error
                                    )
                                }
                            )
                        }          // AppDropdownMenu
                    }              // LongClickIconButton
                }                  // 内层 Box（48dp 触控）
            }                      // 外层 Box（24dp 布局位）
                    }              // 图标浮层 Row（🎧 + ⋮）
                }                  // 第二块 Box（左两行文字 + 右侧图标浮层）

                // 第四行（12-07 用户令「采样率改回来」）：采样率 / PCM N Hz + 待机 + 插件名。
                Row(verticalAlignment = Alignment.CenterVertically) {
                    HtmlText(
                        text = params,
                        modifier = Modifier.weight(1f),
                        // 12-10 用户令：采样率比上面三行（12sp）再小一档 → 11sp。
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onBackground
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )

                    if (standby) {
                        Text(
                            modifier = Modifier.padding(start = 6.dp),
                            text = stringResource(id = R.string.systts_standby),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.tertiary,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                        )
                    }

                    Text(
                        text = type.limitByDisplayWidth(),
                        // 12-10 用户令：音色ID / 参数行 / 插件名 三行同字号（12sp）；
                        // 采样率那行再小一档（11sp）。名字 15sp 不变。
                        style = MaterialTheme.typography.labelMedium,
                        color = pluginChipColor(),
                        maxLines = 1,
                        softWrap = false,
                        // 与第一行标签、⋮ 圆点收同一条右线（实测 ⋮ 圆点右缘 x≈1154≈卡内右 20dp）：end 12→20dp。
                        modifier = Modifier.padding(start = 6.dp, end = 20.dp),
                    )
                }
            }                      // 文字 Column（名字 / [音色ID+参数行]块 / 采样率：参数行可缺）


        }

    }
}

@Composable
private fun TagScreen(modifier: Modifier = Modifier, tag: String) {
    // 12-07 晚用户令：名字缩到 15sp 后，标签跟着 14sp → 13sp，保持「名字恒比标签大 2sp」的层级
    //（改版前是 16/14；现在是 15/13）。
    // 紧凑小方框 = 13sp + Medium 字重 + secondary 色 + 6/2dp 内边距 + 8dp 圆角。
    // 之前按「完全 MD3」改成 Chip 度量（12/6dp 内边距、labelLarge、outlineVariant 描边），
    // 框高 32dp、宽出一大截——本页面是密集面板，标签按角色列表那档紧凑框才协调。
    // 11-10 六改（用户令「标签全部回 8dp 方框」）：原用 MaterialTheme.shapes.small，
    // 聚合后是 AppShapes.sm = 6dp，与角色列表标签（AppShapes.md = 8dp）差 2dp——
    // 两个页面同属"分类标签"却不同形状。现统一到 AppShapes.md。
    // Medium 字重与旁边 Bold 的显示名拉开层级（口径不变）。
    OutlinedCard(shape = AppShapes.md, modifier = modifier) {
        Text(
            text = tag,
            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp),
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.secondary,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            overflow = TextOverflow.Clip,
            textAlign = TextAlign.Center,
            maxLines = 1,
        )
    }
}
