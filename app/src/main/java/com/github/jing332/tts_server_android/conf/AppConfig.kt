package com.github.jing332.tts_server_android.conf

import android.content.Context
import com.funny.data_saver.core.DataSaverConverter.registerTypeConverters
import com.funny.data_saver.core.DataSaverPreferences
import com.funny.data_saver.core.mutableDataSaverStateOf
import com.github.jing332.tts_server_android.R
import com.github.jing332.tts_server_android.app
import com.github.jing332.tts_server_android.compose.theme.AppTheme
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

object AppConfig {
    @OptIn(ExperimentalSerializationApi::class)
    private val json by lazy {
        Json {
            ignoreUnknownKeys = true
            explicitNulls = false
            allowStructuredMapKeys = true
        }
    }

    init {
        registerTypeConverters<List<Pair<String, String>>>(
            save = { json.encodeToString(it) },
            restore = {
                val list: List<Pair<String, String>> = try {
                    json.decodeFromString(it)
                } catch (_: Exception) {
                    emptyList()
                }
                list
            }
        )

        registerTypeConverters<Set<String>>(
            save = { json.encodeToString(it.toList()) },
            restore = {
                try {
                    json.decodeFromString<List<String>>(it).toSet()
                } catch (_: Exception) {
                    emptySet()
                }
            }
        )

        registerTypeConverters(
            save = { it.id },
            restore = { value ->
                // 11-08 用户令「主题只留动态颜色和绿色」：红/粉/蓝/青/橙/紫/棕/灰八套退役，
                // 存量值兜底改选绿色（「默认」档 10-12 已先行退役，一并兜底）
                AppTheme.values().find { it.id == value }?.takeIf { it != AppTheme.DEFAULT }
                    ?: AppTheme.GREEN
            }
        )
    }

    private val dataSaverPref by lazy { DataSaverPreferences((app as Context).getSharedPreferences("app", 0)) }

    // 「默认」档退役后新装机初始主题=绿色（10-12 用户令）
    val theme by lazy { mutableDataSaverStateOf(dataSaverPref, "theme", AppTheme.GREEN) }

    /**
     * 深浅模式（11-10 立，用户令「深色开关也一并做」）。
     *
     * 0=跟随系统（默认，与改造前行为完全一致）、1=始终浅色、2=始终深色。
     * 用 Int 而非枚举：DataSaverPreferences 的枚举存取要另注册类型转换器，
     * 而这是个只有三档的开关，Int 取证更省事；越界值读取处 coerceIn 兜底。
     *
     * 消费点=Theme.kt 的 AppTheme()（决定传给 MaterialTheme 的 darkTheme），
     * 其余文件一律不要直接读 isSystemInDarkTheme()——那样开关就只对半个 App 生效。
     */
    val darkModePref by lazy { mutableDataSaverStateOf(dataSaverPref, "darkModePref", 0) }
    /**
     * 限制**标签**长度——截的是列表卡片右上那个小标签（发音人的标签名，如「男主1」「旁白」）。
     *
     * 计数口径：纯字符数（[String.limitLength] = `substring(0, max)`），
     * **中英一视同仁，1 个字符算 1**——与下面的 [limitNameLength] 按显示宽度计**不是同一个单位**，
     * 别把两边的 15 当成同一件事。
     *
     * 默认 **15**（12-07 用户定；此前默认 0=不限制）。
     * 0 仍可拉回=不限制；消费点只有列表卡片一处（`Item.kt` 的 `TagScreen`）。
     */
    val limitTagLength by lazy { mutableDataSaverStateOf(dataSaverPref, "limitTagLength", 15) }

    /**
     * 限制**显示名称**长度——截的是发音人的显示名（如「沐阳」「千嶂-对话男声」「佩兰(pro)」），
     * 列表卡片、换声弹窗、日志、TTS 拼语音串四处统一生效（10-06 用户令）。
     *
     * 计数口径：**显示宽度，单位=半个汉字**（[String.limitByNameWidth] 里 `budget = 值 × 2`）：
     * 汉字/全角符号算 2、英文数字算 1 ⇒ **15 ≈ 7.5 个汉字或 15 个英文字母**，
     * 不是「15 个字」。超长时把被切断的竖线段整段丢掉（不留「主名｜属」半截），且**不加省略号**
     * （10-06 用户令：… 占一字宽，去掉可多显示一个字）。
     * 0=不限制（可拉回），滑杆上限 30。
     */
    val limitNameLength by lazy { mutableDataSaverStateOf(dataSaverPref, "limitNameLength", 15) }
    val isSwapListenAndEditButton by lazy { mutableDataSaverStateOf(dataSaverPref, "isSwapListenAndEditButton", false) }
    // isAutoCheckUpdateEnabled 已删（10-05 用户令：应用内更新功能整体退役）
    val isExcludeFromRecent by lazy { mutableDataSaverStateOf(dataSaverPref, "isExcludeFromRecent", false) }
    val isEdgeDnsEnabled by lazy { mutableDataSaverStateOf(dataSaverPref, "isEdgeDnsEnabled", true) }
    val testSampleText by lazy { mutableDataSaverStateOf(dataSaverPref, "testSampleText", "单击右侧按钮即可测试并播放这段音频。") }

    // 本地音效专用试听文本（用户 09-13：与全局 testSampleText 分离，互不影响）——
    // 音效插件按文本正则取音效，全局句匹配不上；单独一份可填音效名直接试听
    val localSoundSampleText by lazy { mutableDataSaverStateOf(dataSaverPref, "localSoundSampleText", "你好，这是试听语音。") }
    val fragmentIndex by lazy { mutableDataSaverStateOf(dataSaverPref, "fragmentIndex", 0) }
    // spinnerMaxDropDownCount 已删（10-05 用户令「下拉框内容最大数」为假开关：全仓无消费点，
    // AppSpinner 用 lib-compose 的 ComposeWidgetSettings.maxDropDownCount=3，两处从未接线）
    val lastReadHelpDocumentVersion by lazy { mutableDataSaverStateOf(dataSaverPref, "lastReadHelpDocumentVersion", 0) }
    val webDavUrl by lazy { mutableDataSaverStateOf(dataSaverPref, "webDavUrl", DEFAULT_WEBDAV_URL) }
    val webDavUser by lazy { mutableDataSaverStateOf(dataSaverPref, "webDavUser", "") }
    val webDavPass by lazy { mutableDataSaverStateOf(dataSaverPref, "webDavPass", "") }
    val webDavPath by lazy { mutableDataSaverStateOf(dataSaverPref, "webDavPath", "TTS备份") }

    // WebDAV 云端备份保留数量（10-16，参照 U阅 clearOldBackups）：上传成功后按文件名
    // 时间戳倒序只留最新 N 个，超出删除；0 = 不限不删
    val webDavKeepCount by lazy { mutableDataSaverStateOf(dataSaverPref, "webDavKeepCount", 10) }

    // 本地备份文件夹（10-03 用户令）：SAF 目录树 URI，选定后本地备份直写该目录、
    // 不再每次弹「另存为」。空 = 未设置（备份时仍走系统另存为流程）。
    // FilePickerActivity 选目录时已 takePersistableUriPermission，重启后权限仍有效
    val backupDirUri by lazy { mutableDataSaverStateOf(dataSaverPref, "backupDirUri", "") }
    // 上者的显示名快照（选定时算好存下来，避免每次渲染做 SAF 查询）
    val backupDirLabel by lazy { mutableDataSaverStateOf(dataSaverPref, "backupDirLabel", "") }

    const val DEFAULT_WEBDAV_URL = "https://dav.jianguoyun.com/dav/"

    /** 未配置 = 地址为默认(或空)且未填账号：仅预填默认地址不代表可用 */
    val isWebDavConfigured: Boolean
        get() = webDavUrl.value.trim().let { url ->
            url.isNotBlank() && (url != DEFAULT_WEBDAV_URL || webDavUser.value.isNotBlank())
        }
    val expandedSubGroups by lazy { mutableDataSaverStateOf(dataSaverPref, "expandedSubGroups", emptySet<String>()) }

    // 大分组展开状态：轻量集合（存 String id 复用 Set<String> 转换器）。
    // 不再写分组表 isExpanded 列——写库会触发 Room 全量重发，导致展开/折叠时
    // 分池判定与全部分组树重建（大分组数千项时明显卡顿）。旧值启动时迁移进来
    val expandedGroupIds by lazy { mutableDataSaverStateOf(dataSaverPref, "expandedGroupIds", emptySet<String>()) }
    // 规则外标签显示名修复标记：旧版曾把规则外标签显示名经 JS 兜底误写成「旁白」，升级后首启强制重算一次
    val tagNameUnknownRepairDone by lazy { mutableDataSaverStateOf(dataSaverPref, "tagNameUnknownRepairDone", false) }

    // tagName 一次性迁移标记：首次进入列表时用 getTagName 重算所有 tagName 并清理废弃 personality 字段
    val tagNameMigrated by lazy { mutableDataSaverStateOf(dataSaverPref, "tagNameMigrated", false) }

    // 单条音频参数折叠迁移标记：旧版编辑页滑块写 source.* 而 audioParams 才是生效层，
    // 两者并存造成卡片/日志显示分裂（如滑块0.9、日志1.15）。折叠后滑块唯一写 audioParams
    val audioParamsCollapsed by lazy { mutableDataSaverStateOf(dataSaverPref, "audioParamsCollapsed", false) }
}
