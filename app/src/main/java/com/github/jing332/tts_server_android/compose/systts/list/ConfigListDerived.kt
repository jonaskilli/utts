package com.github.jing332.tts_server_android.compose.systts.list

import com.github.jing332.database.entities.systts.GroupWithSystemTts
import com.github.jing332.database.entities.systts.SystemTtsV2
import com.github.jing332.database.entities.systts.TtsConfigurationDTO
import com.github.jing332.database.entities.systts.JReadConfigMigration

/**
 * 配置列表的「派生数据」计算：逐组签名 → 分组树 + 分池结论。
 *
 * ## 为什么要单独一份（12-21 二轮）
 *
 * 这段活以前在 [ListManagerScreen] 的 `remember(models)` 里**主线程同步**跑：2276 项时
 * 实测首帧被它顶到 `411ms`（快照 131ms 已上屏，剩下 280ms 全在这里）。而主界面
 * `MainPager` 的 `beyondViewportPageCount = 1` 会在启动时**同时组合相邻页**，
 * 于是它还要和日志页的建组抢主线程，两页的墙钟时间互相拖长。
 *
 * 现在整段搬到 `Dispatchers.Default`，算完**连同列表一次发布**（不是先出半成品再补），
 * 所以界面上看到的仍然是「圈一下 → 完整列表」，不存在中途变样。
 *
 * ⚠️ 别改回「两段式」（先发组壳、再发树）：本文件的历史里 `produceState` 那版正是
 * 先发半成品，导致 jread 树形分组整组不显示，被回退过一次。
 *
 * ## 缓存口径（沿用原实现，勿改）
 * 签名包含组内每项的 id/order/categoryPath/enabled/displayName 与**整个 config 的
 * hashCode**（audioParams/标签/来源/音频格式），任何增删改/排序/移动/标签/参数改动都会变；
 * 签名命中即整组复用上一轮的树实例与分池结论，Room 全量重发时不陪跑。
 */
internal class GroupDerivedEntry(
    val signature: Long,
    val flattened: List<FlattenedCategoryItem>?,
    val isAdvanced: Boolean,
)

/** 一次发布用的派生结果：两个池的模型 + groupId → 扁平树（null = 该组无子分组） */
internal class ConfigListDerived(
    val advanced: List<GroupWithSystemTts>,
    val normal: List<GroupWithSystemTts>,
    val trees: Map<Long, List<FlattenedCategoryItem>?>,
)

internal object ConfigListDerivedCache {
    /** 逐组内容签名缓存；键 = 分组 id */
    private val cache = java.util.concurrent.ConcurrentHashMap<Long, GroupDerivedEntry>()

    /** 计算本身串行化：两次并发发布时后一次覆盖前一次，避免缓存半新半旧 */
    private val lock = Any()

    /**
     * 逐组内容签名：组内 size/每项 id+order+categoryPath+enabled+displayName+config + paramsJson。
     * 顺序敏感（order 参与），拖动排序后签名必然变化，与树内排序语义一致。
     */
    private fun contentSignature(gwt: GroupWithSystemTts): Long {
        var sig: Long = 1125899906842597L
        sig = sig * 31 + gwt.list.size
        for (item in gwt.list) {
            sig = sig * 31 + item.id
            sig = sig * 31 + item.order.toLong()
            sig = sig * 31 + item.categoryPath.hashCode()
            sig = sig * 31 + item.isEnabled.hashCode()
            sig = sig * 31 + item.displayName.hashCode()
            // config 整体参与摘要(data class hashCode 覆盖 audioParams/speechRule/source/audioFormat):
            // 此前缺 config 摘要,编辑页调音频参数保存后签名不变→树缓存命中→列表参数显示不刷新
            sig = sig * 31 + item.config.hashCode()
        }
        sig = sig * 31 + gwt.group.subGroupAudioParamsJson.hashCode()
        return sig
    }

    /**
     * 在后台线程调用：返回给界面的派生结果。纯函数式使用（除内部缓存外无副作用）。
     */
    fun compute(models: List<GroupWithSystemTts>): ConfigListDerived = synchronized(lock) {
        val advanced = ArrayList<GroupWithSystemTts>()
        val normal = ArrayList<GroupWithSystemTts>()
        val trees = HashMap<Long, List<FlattenedCategoryItem>?>(models.size)
        val next = HashMap<Long, GroupDerivedEntry>(maxOf(models.size, cache.size))
        for (gwt in models) {
            val sig = contentSignature(gwt)
            val cached = cache[gwt.group.id]
            val entry: GroupDerivedEntry = if (cached != null && cached.signature == sig) {
                cached
            } else {
                val subPaths: Set<String> = gwt.group.subGroupAudioParamsJson.let { jsonStr ->
                    if (jsonStr.isBlank() || jsonStr == "{}") emptySet()
                    else SystemTtsV2.Converters.json.decodeFromString<Map<String, com.github.jing332.database.entities.systts.AudioParams>>(jsonStr).keys
                }
                val hasSubInList = gwt.list.any { it.categoryPath.isNotBlank() }
                val flat = if (hasSubInList || subPaths.isNotEmpty()) {
                    flattenSubCategoryTree(buildSubCategoryTree(gwt.list, subPaths))
                } else null
                // 空列表组视为通用池（无标签可判）
                val isAdvanced = gwt.list.any {
                    val tag = (it.config as? TtsConfigurationDTO)?.speechRule?.tag ?: ""
                    !JReadConfigMigration.isNormalTag(tag)
                }
                GroupDerivedEntry(sig, flat, isAdvanced)
            }
            next[gwt.group.id] = entry
            trees[gwt.group.id] = entry.flattened
            if (entry.isAdvanced) advanced.add(gwt) else normal.add(gwt)
        }
        // 清理已删除分组的缓存，防大库下无界增长
        cache.clear()
        cache.putAll(next)
        ConfigListDerived(advanced, normal, trees)
    }
}
