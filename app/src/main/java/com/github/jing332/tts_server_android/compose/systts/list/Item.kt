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
                // 12-07：行高不再用 defaultMinSize(72) 下限——卡片高度现在完全由两行内容决定
                // （第一行 24dp + 第二行 20dp + 上下 8dp ≈ 60dp）。M3 两行列表项的 72dp 是
                // 给「文字两行」的默认高度，不含这两个 48dp 触控按钮；这里按实际内容算。
                // 12-07 边距口径（三处都按「与改版前/分组行一致」核过，勿再各拍一个数）：
                // · 左 start=0：M3 Checkbox 是「48dp 触控盒 + 18dp 框居中」，框左右天然各留
                //   15dp 内衬，这层内衬本身即视觉留白。再叠 start=16 会让框距卡边变 31dp
                //   （用户实报「复选框左边距太靠右」）；取 0 后 15dp，与改版前一致。
                // · 右 end=0：分组行 ⋮ 是「48dp Box + 行尾 end=8」，即盒右缘距屏 8dp；
                //   卡片外层另有 padding(horizontal=8)，故卡内 end 必须为 0 才能让两处 ⋮
                //   右缘都落在距屏 8dp 同一条竖线上。（上一稿写 end=8 会让卡内 ⋮ 偏左 8dp。）
                // · 标签右边距由第一行单独补 4dp：改版前标签是 parent.end + padding(end=4)，
                //   即距屏 8+4=12dp；现由 8(外层)+0(卡内)+4(第一行) 复现同一个 12dp。
                .padding(top = 8.dp, bottom = 8.dp),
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

            // M3 列表项正文：标题(bodyLarge) + 支持文字(bodyMedium)。
            // 左 4dp 是叠在 Checkbox 的 48dp 触控盒之后：框右缘在卡边 33dp（15dp 内衬 + 18dp 框），
            // 正文起点 48+4=52dp，与框之间留 19dp，和 M3 列表项 leading→text 的观感一致。
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 4.dp),
            ) {
                // 第一行（12-07 定稿）：名字 + 🎧 试听 + 旁白标签，三者同一行、垂直居中。
                // 用户实机反馈：上一稿把 🎧/标签/⋮ 堆成右侧独立一列，卡片被撑到 118dp、
                // 名字与 🎧 不对齐、⋮ 掉到最底。正确做法是让右侧件分别并入文字的两行，
                // 对齐由行内布局自然成立，不再靠外部摆位。
                Row(
                    modifier = Modifier.padding(end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        nameWithMarks,
                        // M3 bodyLarge = 16sp / lineHeight 24 / weight 400。
                        // 12-06 七稿：由 18sp/500 回官方档——用户选 A 即「完全 MD3」，
                        // 代价是比自己页面的分组标题(18sp)小一档，这是官方规范，不是漏改。
                        // 12-07 回改版前口径：改版前是 titleMedium（16sp/Medium/letterSpacing 0.15）。
                        // 之前按「完全 MD3」换 bodyLarge —— 数值同 16sp，但项目 Type.kt 里的 bodyLarge
                        // 带 letterSpacing 0.5sp，视觉上每个字都撑开一点、整行更宽（用户实机反馈
                        // 「卡片内字号过大」）。这里回 titleMedium，字宽与改版前一致。
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        // 12-07 晚定论（用户选 A：「🎧+标签齐右」）：名字回 weight(1f) 填充，
                        // 剩余空间归名字行，🎧 与标签自然被顶到右缘，与第二行「插件名 ⋮」齐右。
                        // ⚠️ 中间是 fill=false 的弯路：fill=false 时剩余空间留在**行尾**，
                        // 名字、🎧、标签全挤在左半边、右缘空一大截（用户实机截图指出）。
                        // fill=false 只在「名字天然占满、不需要靠右」时才成立，这里不适用。
                        modifier = Modifier.weight(1f),
                    )

                    // 🎧 试听：视觉只占 24dp（与名字同高），48dp 触控区叠在行上、不撑行高。
                    // 直接用 IconButton 会强制 48dp 最小触控 → 行高被撑到 48dp、两行合计 ~88dp，
                    // 卡片比改版前高一倍（用户 12-07 实机反馈）。
                    // 外层再补 start=4dp：名字长到吃满整行时（如「聆小琪-超拟人（Pro…」），
                    // 省略号会直接顶到图标上，留 4dp 才不粘字（用户实机截图指出）。
                    // ⚠️ 曾按「🎧 与标签距离太远」放宽到 28dp/CenterStart——该判断来自预览稿
                    // 误判（用户核对装机图：两者本来就挨着），已回退 24dp/Center。
                    Box(
                        modifier = Modifier
                            .padding(start = 4.dp)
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
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }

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

                // 支持文字行：采样率 · 音色ID … 插件名（插件名不参与收缩，永远完整）
                val infoLine = remember(params, desc) {
                    listOf(params, desc).filter { it.isNotBlank() }.joinToString(" · ")
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    HtmlText(
                        text = infoLine,
                        modifier = Modifier.weight(1f),
                        // <small> 层标靠 RelativeSizeSpan 缩放，基准是 fontSize 参数，必须显式传
                        // 12-07 用户实机反馈「voice 那一串字号过大」：回改版前口径 13sp。
                        // MD3 支持文字 14sp 是通用列表项规范，但本 App 是密集面板，
                        // 全站正文 13sp（AppTypeScale.denseSmall 同档）——不该为「完全 MD3」改它。
                        fontSize = 13.sp,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onBackground,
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
                        // 11-10 用户令：插件名遇符号即切，与角色/换声/日志统一走 limitByDisplayWidth。
                        // 12-06 七稿：颜色由 pluginChipColor() 改 M3 的 onSurfaceVariant——
                        // A 案要求支持文字统一色阶，插件名不再单独上色（原色是为日志牌对齐而定的）。
                        // 11-10 用户令「参考日志里插件名的颜色」：用日志插件牌的固定灰青，
                        // 原 tertiary 会随主题变（青蓝/绿/紫），与"来源标识"语义不符。
                        // 12-07 回改版前口径：之前按「完全 MD3」统一成 onSurfaceVariant，
                        // 丢了来源标识的配色——用户实机反馈字号/配色都偏大偏重。
                        text = type.limitByDisplayWidth(),
                        style = MaterialTheme.typography.labelMedium,
                        color = pluginChipColor(),
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(start = 6.dp),
                    )

                    // 第二行的 ⋮：与信息行同一行，右侧补 12dp 让图标中心对上分组行。
                    // 12-07 用户实拍：「三个点菜单跟分组的没对齐」。核数：
                    //  · 分组行 ⋮ = Box(48dp) + 行尾 end=8dp → 图标中心距屏 8+24 = **32dp**
                    //  · 卡片 ⋮ 原 = Box(24dp)、贴卡右缘（卡外层 padding 8dp）→ 中心距屏 8+12 = **20dp**
                    // 差 12dp。这里给盒子补 end=12dp：盒右缘退到距屏 20dp，图标中心落到 32dp，两处一条线。
                    // （不把盒子改 48dp——那会把第二行撑到 48dp、卡片又变高，正是 12-07 避开的坑。）
                    // ⋮ 同 🎧：外层 24dp 参与布局，内层 48dp 负责点击/长按。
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
                            // 12-06 用户令「配置项和插件还有全局音频参数设置都不要了，直接去根」：
                            // 卡片⋮里的「音频参数」入口已移除。语速/音量改由设置页的
                            // 「语速均衡 + 语速调节」「响度均衡 + 音量调节」接管，音高不再暴露。
                            // 保留 showAudioParamsEntry 形参与 onAudioParams 回调（调用方仍传），
                            // 但本处不再渲染任何 UI —— 彻底不响应。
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
                }                  // 第二行 Row（信息 + 插件名 + ⋮）
            }                      // 文字 Column（两行）


        }

    }
}

@Composable
private fun TagScreen(modifier: Modifier = Modifier, tag: String) {
    // 12-07 回改版前口径（用户实机反馈「标签框太大」）：
    // 紧凑小方框 = bodyMedium 14sp + Medium 字重 + secondary 色 + 6/2dp 内边距 + 8dp 圆角。
    // 之前按「完全 MD3」改成 Chip 度量（12/6dp 内边距、labelLarge、outlineVariant 描边），
    // 框高 32dp、宽出一大截——本页面是密集面板，标签按角色列表那档紧凑框才协调。
    // 11-10 六改（用户令「标签全部回 8dp 方框」）：原用 MaterialTheme.shapes.small，
    // 聚合后是 AppShapes.sm = 6dp，与角色列表标签（AppShapes.md = 8dp）差 2dp——
    // 两个页面同属"分类标签"却不同形状。现统一到 AppShapes.md。
    // Medium 字重与旁边 Bold 的显示名拉开层级（口径不变）。
    OutlinedCard(shape = AppShapes.md, modifier = modifier) {
        Text(
            text = tag,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.secondary,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            overflow = TextOverflow.Clip,
            textAlign = TextAlign.Center,
            maxLines = 1,
        )
    }
}
