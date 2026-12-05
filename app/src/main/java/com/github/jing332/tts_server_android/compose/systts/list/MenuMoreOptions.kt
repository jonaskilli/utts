package com.github.jing332.tts_server_android.compose.systts.list

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Input
import androidx.compose.material.icons.automirrored.filled.ManageSearch
import androidx.compose.material.icons.filled.Audiotrack
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Output
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.github.jing332.common.utils.startActivity
import com.github.jing332.database.dbm
import com.github.jing332.compose.widgets.AppDropdownMenu
import com.github.jing332.compose.widgets.CheckedMenuItem
import com.github.jing332.tts_server_android.R
import com.github.jing332.tts_server_android.compose.AutoEnabledCountBadge
import com.github.jing332.tts_server_android.compose.KeyPoolBadge
import com.github.jing332.tts_server_android.compose.asAppCompatActivity
import com.github.jing332.tts_server_android.compose.systts.plugin.PluginManagerActivity
import com.github.jing332.tts_server_android.compose.systts.replace.ReplaceManagerActivity
import com.github.jing332.tts_server_android.compose.systts.role.KeyManagerActivity
import com.github.jing332.tts_server_android.compose.systts.speechrule.SpeechRuleManagerActivity
import com.github.jing332.tts_server_android.conf.SystemTtsConfig
import com.github.jing332.tts_server_android.service.systts.SystemTtsService

// 密钥/角色数据都挂在 mingwuyan 规则目录下；设置页以字面量对齐同一值（RoleManagementScreen
// 的 ROLE_RULE_ID 是 private 取不到）。本文件引用它做「读启用池条数 + 直达密钥页」两件事。
private const val KEY_TAG_RULE_ID = "mingwuyan"

@Composable
internal fun MenuMoreOptions(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    onExportAll: () -> Unit,
    onBatchConfig: () -> Unit = {},
) {
    var showBgmSettingsDialog  by remember { mutableStateOf(false) }
    if (showBgmSettingsDialog)
        BgmSettingsDialog { showBgmSettingsDialog = false }

    var showImportSheet by remember { mutableStateOf(false) }
    if (showImportSheet)
        // B 方案（10-15）：主界面=配置列表页，ownType=LIST——导出配置列表不跳（人本来
        // 就在主页），导出插件/规则/替换/密钥才跳对应管理页
        ListImportBottomSheet(
            onDismissRequest = { showImportSheet = false },
            ownType = com.github.jing332.tts_server_android.ui.systts.ImportType.LIST,
        )

    val context = LocalContext.current
    val activity = remember { context.asAppCompatActivity() }

    // 全局音频参数（12-06 重做：只剩「整体音量 / 整体语速」两个滑杆，见弹窗类注释）
    var showAudioParamsDialog by remember { mutableStateOf(false) }
    if (showAudioParamsDialog)
        GlobalAudioParamsDialog {
            showAudioParamsDialog = false
        }

    AppDropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest
    ) {

        var isSplit by remember { SystemTtsConfig.isSplitEnabled }
        CheckedMenuItem(
            text = { Text(stringResource(id = R.string.systts_split_long_sentences)) },
            checked = isSplit,
            onClick = {
                isSplit = it
            },
            leadingIcon = {
                Icon(Icons.Default.ContentCut, null)
            }
        )

        var isMultiVoice by remember { SystemTtsConfig.isMultiVoiceEnabled }
        CheckedMenuItem(
            text = { Text(stringResource(id = R.string.systts_multi_voice_option)) },
            checked = isMultiVoice,
            onClick = {
                isMultiVoice = it
                SystemTtsService.notifyUpdateConfig()
            },
            leadingIcon = {
                Icon(Icons.Default.Group, null)
            },
        )

        // 替换规则/朗读规则/插件（10-07 晚回退：恢复 10-06 前的老样子——用户确认这三条
        // 「以前一直都没改过，就这两天开始改的」，甲案上移+收敛删除整个撤销）。
        // 替换规则仍是混合体：点行进替换规则页、点勾选框控总开关（唯一落点）
        HorizontalDivider()
        // 12-06 用户令：「主界面三个点全局音频参数菜单（仿照以前），但是这个键你在设置页也加一个」
        // ——菜单入口恢复，但**内容与语义全新**：不再是旧三层手调里的"全局层"，
        // 而是「拉平之后的整体调节」两个滑杆（整体音量 / 整体语速）。
        // 音高不再暴露；配置项与插件级的音频参数入口仍然保持下线（去根）。
        DropdownMenuItem(
            text = { Text(stringResource(id = R.string.global_audio_params)) },
            onClick = { showAudioParamsDialog = true },
            leadingIcon = {
                Icon(Icons.Default.Speed, null)
            }
        )

        // 批量配置操作（用户 09-12 晚定稿：原「批量修改配置」「批量删除插件配置项」「批量调整音频参数」
        // 三个弹窗合并为本项，弹窗内胶囊分三段——音频参数 / 换插件 / 删除项；菜单入口随之只留这一个）
        DropdownMenuItem(
            text = { Text("批量配置操作") },
            onClick = {
                onDismissRequest()
                onBatchConfig()
            },
            leadingIcon = {
                Icon(Icons.Default.Build, null)
            }
        )

        DropdownMenuItem(
            text = { Text(stringResource(id = R.string.bgm_settings)) },
            onClick = { showBgmSettingsDialog = true },
            leadingIcon = {
                Icon(Icons.Default.Audiotrack, null)
            }
        )

        HorizontalDivider()
        // 朗读规则/插件行尾跟启用徽章（10-13 用户令「主界面右上角菜单和设置页的朗读规则和
        // 插件也要后面显示已启用x，未启用两种显示方式」）：与密钥行同款=紧贴标题（图一形式）；
        // 朗读规则全局最多启用一条、插件看启用条数，count=0 → 红字「未启用」。
        // 11-11 修「外面显示未启用，进去勾选了规则、退出来还是未启用，重启才正常」：
        // 原来是 remember { 查库 }——没有 key，只在本菜单首次组合时查一次，之后一直用旧值。
        // 改走 AutoEnabledCountBadge：ON_RESUME 时重查（菜单本身是弹层，每次打开都重新组合，
        // 而设置页那种常驻页面就需要生命周期刷新，统一用同一组件免得两处行为不一致）。
        val ruleCountProvider = { dbm.speechRuleDao.allEnabled.size }
        DropdownMenuItem(
            text = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(id = R.string.speech_rule_manager))
                    Spacer(Modifier.width(4.dp))
                    AutoEnabledCountBadge(ruleCountProvider)
                }
            },
            onClick = {
                onDismissRequest()
                context.startActivity(SpeechRuleManagerActivity::class.java)
            },
            leadingIcon = {
                Icon(Icons.AutoMirrored.Default.MenuBook, null)
            }
        )

        val pluginCountProvider = { dbm.pluginDao.allEnabled.size }
        DropdownMenuItem(
            text = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(id = R.string.plugin_manager))
                    Spacer(Modifier.width(4.dp))
                    AutoEnabledCountBadge(pluginCountProvider)
                }
            },
            onClick = {
                onDismissRequest()
                context.startActivity(PluginManagerActivity::class.java)
            },
            leadingIcon = {
                Icon(painterResource(id = R.drawable.ic_shortcut_plugin), null)
            }
        )

        // 「按插件音色分类入库」主界面直达入口已撤（10-10 用户令：不该放这，入库走插件管理页 ⋮）

        CheckedMenuItem(
            text = { Text(stringResource(id = R.string.replace_rule_manager)) },
            checked = SystemTtsConfig.isReplaceEnabled.value,
            onClick = {
                onDismissRequest()
                context.startActivity(ReplaceManagerActivity::class.java)
            },
            onClickCheckBox = {
                SystemTtsConfig.isReplaceEnabled.value = it
            },
            leadingIcon = {
                Icon(Icons.AutoMirrored.Default.ManageSearch, null)
            }
        )

        // 密钥管理直达（10-13 用户令「主界面三个点菜单替换规则下方加个密钥，点击后直通
        // 角色管理页的密钥界面」）：与设置页/角色管理页顶栏入口同参（固定 mingwuyan——
        // 密钥/角色数据都挂在 mingwuyan 规则目录下，三处入口共用同一 RULE_ID）。
        // 10-13 再令「三个地方的密钥都要统一为图一形式…直接用标题改，而不是在末尾加」：
        // 徽章搬进标题旁（KeyPoolBadge 三处共用），行尾的小钥匙图标+徽章撤；
        // 池空=红字「未启用」。菜单是即点即现的短生命周期组合，直接同步读文件
        //（毫秒级 json/文本读，可接受）。
        val menuPoolCount = remember {
            runCatching {
                com.github.jing332.tts_server_android.service.systts.help.KeyListFile
                    .readPool(KEY_TAG_RULE_ID).size
            }.getOrDefault(0)
        }
        DropdownMenuItem(
            text = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("密钥")
                    Spacer(Modifier.width(4.dp))
                    KeyPoolBadge(menuPoolCount)
                }
            },
            onClick = {
                onDismissRequest()
                KeyManagerActivity.start(context, KEY_TAG_RULE_ID)
            },
            leadingIcon = {
                Icon(Icons.Default.Key, null)
            },
        )
        HorizontalDivider()
        DropdownMenuItem(text = {
            Text(stringResource(id = R.string.import_config))
        }, onClick = {
            onDismissRequest()
            showImportSheet = true },
            leadingIcon = {
                Icon(Icons.AutoMirrored.Default.Input, null)
            }
        )

        DropdownMenuItem(text = {
            Text(stringResource(id = R.string.export_config))
        }, onClick = {
            onDismissRequest()
            onExportAll()
        }, leadingIcon = {
            Icon(Icons.Default.Output, null)
        })
    }
}