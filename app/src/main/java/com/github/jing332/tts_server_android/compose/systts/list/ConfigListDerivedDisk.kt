package com.github.jing332.tts_server_android.compose.systts.list

import com.github.jing332.database.entities.systts.GroupWithSystemTts
import com.github.jing332.database.entities.systts.SystemTtsV2
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

/**
 * 派生数据（分组树 + 分池）的**落盘副本**，专供冷启动首帧。
 *
 * ## 为什么需要它（12-21 三轮，实测驱动）
 *
 * 二轮把这些计算搬到 `Dispatchers.Default` 后，真机首帧反而从 411ms 变 532ms：
 * ```
 * config list: snapshot first paint, 483ms afterOpen (derived+publish=358ms)
 * config list data: 518ms afterOpen, compute=13ms, derived+publish=12ms
 * ```
 * 同一份计算第二次只要 12ms，第一次却要 358ms —— 差额不是数据量，是**冷启动的
 * 解释执行/JIT 预热**。而且冷启动时日志页也在 `Dispatchers.Default` 建组（466ms），
 * 两边抢同一批工作线程，谁都不快。
 *
 * 所以首帧不该现算：上一轮渲染用的树本来就存在内存里，把它和列表快照一起落盘，
 * 冷启动直接读回来（二进制、无 JSON 反序列化），首帧只剩读文件 + 建对象。
 * 数据库链路的现算保留，因为它跑在首帧之后，晚到无感。
 *
 * ## 一致性
 * 文件只用于「首帧显示」，不参与任何写库判据。加载时校验：版本、分组数、每个分组 id、
 * 每个条目 id 都能在列表快照里找到；任何一项对不上就整份丢弃（`null`）退回现算。
 * 文件格式与列表快照同一节流批次写出，格式变更时靠 [VERSION] 直接作废。
 */
object ConfigListDerivedDisk {
    private const val VERSION = 1
    private const val KIND_HEADER = 0
    private const val KIND_ITEM = 1
    private const val MAX_BYTES = 8L * 1024 * 1024

    /** 校验失败用：内部异常，最终都被 [load] 吞成 null */
    private class BadSnapshot : Exception()

    /**
     * 写：`models` 顺序逐组写 id / 是否通用池 / 扁平树。
     * 扁平树里子分组头只存 path+name+level（重建时按它能还原整棵节点树），
     * 条目只存 id + 缩进层级 + 所属路径（对象本身从列表快照里取，不重复存）。
     */
    fun save(file: File?, models: List<GroupWithSystemTts>, derived: ConfigListDerived) {
        if (file == null) return
        runCatching {
            val advancedIds = derived.advanced.mapTo(HashSet()) { it.group.id }
            val bos = ByteArrayOutputStream(32 * 1024)
            DataOutputStream(BufferedOutputStream(bos)).use { out ->
                out.writeInt(VERSION)
                out.writeInt(models.size)
                for (gwt in models) {
                    val gid = gwt.group.id
                    out.writeLong(gid)
                    out.writeBoolean(gid in advancedIds)
                    val flat = derived.trees[gid]
                    out.writeInt(flat?.size ?: -1)
                    flat?.forEach { f ->
                        when (f) {
                            is FlattenedCategoryItem.SubGroupHeader -> {
                                out.writeByte(KIND_HEADER)
                                out.writeUTF(f.node.fullPath)
                                out.writeUTF(f.node.name)
                                out.writeInt(f.node.level)
                            }
                            is FlattenedCategoryItem.TtsItem -> {
                                out.writeByte(KIND_ITEM)
                                out.writeLong(f.item.id)
                                out.writeInt(f.displayLevel)
                                out.writeUTF(f.categoryPath)
                            }
                        }
                    }
                }
            }
            val bytes = bos.toByteArray()
            if (bytes.size > MAX_BYTES) return@runCatching
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(file)) {
                file.writeBytes(bytes)
                tmp.delete()
            }
        }.onFailure {
            // 写坏了不留半份：宁可下次退出现算，也不能让首帧显示错树
            runCatching { file.delete() }
        }
    }

    /** 读：校验通过返回可直接发布的派生结果；任何不一致返回 null（调用方退回现算） */
    fun load(file: File?, models: List<GroupWithSystemTts>): ConfigListDerived? {
        if (file == null || !file.exists() || file.length() <= 0 || file.length() > MAX_BYTES) return null
        return runCatching {
            DataInputStream(BufferedInputStream(file.inputStream())).use { input ->
                if (input.readInt() != VERSION) throw BadSnapshot()
                val groupCount = input.readInt()
                if (groupCount != models.size) throw BadSnapshot()

                val itemById = HashMap<Long, SystemTtsV2>(models.sumOf { it.list.size })
                models.forEach { g -> g.list.forEach { item -> itemById[item.id] = item } }

                val advanced = ArrayList<GroupWithSystemTts>()
                val normal = ArrayList<GroupWithSystemTts>()
                val trees = HashMap<Long, List<FlattenedCategoryItem>?>(models.size)

                for (index in 0 until groupCount) {
                    val gid = input.readLong()
                    val isAdvanced = input.readBoolean()
                    val count = input.readInt()
                    val model = models[index]
                    if (model.group.id != gid) throw BadSnapshot()
                    if (isAdvanced) advanced.add(model) else normal.add(model)
                    if (count < 0) {
                        trees[gid] = null
                        continue
                    }
                    // 先按顺序读出条目骨架，再一次性还原节点树
                    val root = MutableNode("", "", -1)
                    val nodes = HashMap<String, MutableNode>()
                    val entries = ArrayList<Any>(count)
                    repeat(count) {
                        when (input.readByte().toInt()) {
                            KIND_HEADER -> {
                                val path = input.readUTF()
                                val name = input.readUTF()
                                val level = input.readInt()
                                val node = MutableNode(name, path, level)
                                nodes[path] = node
                                val parent = if (path.indexOf('/') == -1) root
                                else nodes[path.substringBeforeLast('/')] ?: root
                                parent.children[name] = node
                                entries.add(node)
                            }
                            KIND_ITEM -> {
                                val itemId = input.readLong()
                                val displayLevel = input.readInt()
                                val categoryPath = input.readUTF()
                                val item = itemById[itemId] ?: throw BadSnapshot()
                                entries.add(Triple(item, displayLevel, categoryPath))
                            }
                            else -> throw BadSnapshot()
                        }
                    }
                    // 条目归属：路径为空的归根，其余挂到同名子分组头
                    entries.forEach { entry ->
                        if (entry is Triple<*, *, *>) {
                            @Suppress("UNCHECKED_CAST")
                            val typed = entry as Triple<SystemTtsV2, Int, String>
                            val owner = if (typed.third.isBlank()) root else nodes[typed.third] ?: root
                            owner.items.add(typed.first)
                        }
                    }
                    val memo = HashMap<String, SubCategoryNode>()
                    val flattened = ArrayList<FlattenedCategoryItem>(count)
                    entries.forEach { entry ->
                        when (entry) {
                            is MutableNode -> flattened.add(
                                FlattenedCategoryItem.SubGroupHeader(entry.toImmutable(memo))
                            )
                            is Triple<*, *, *> -> {
                                @Suppress("UNCHECKED_CAST")
                                val typed = entry as Triple<SystemTtsV2, Int, String>
                                flattened.add(
                                    FlattenedCategoryItem.TtsItem(typed.first, typed.second, typed.third)
                                )
                            }
                        }
                    }
                    trees[gid] = flattened
                }
                ConfigListDerived(advanced, normal, trees)
            }
        }.getOrNull()
    }

    /** 重建期间的可变节点；[toImmutable] 带 memo，保证同一 path 只产出一个实例 */
    private class MutableNode(val name: String, val path: String, val level: Int) {
        val items = ArrayList<SystemTtsV2>()
        val children = LinkedHashMap<String, MutableNode>()

        fun toImmutable(memo: HashMap<String, SubCategoryNode>): SubCategoryNode = memo.getOrPut(path) {
            SubCategoryNode(
                name = name,
                fullPath = path,
                level = level,
                items = items.toList(),
                children = children.values.map { it.toImmutable(memo) },
            )
        }
    }
}
