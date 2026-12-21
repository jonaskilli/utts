package com.github.jing332.database.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import com.github.jing332.database.constants.SpeechTarget
import com.github.jing332.database.entities.AbstractListGroup.Companion.DEFAULT_GROUP_ID
import com.github.jing332.database.entities.systts.GroupWithSystemTts
import com.github.jing332.database.entities.systts.SystemTtsGroup
import com.github.jing332.database.entities.systts.SystemTtsV2
import com.github.jing332.database.entities.systts.TtsConfigurationDTO
import com.github.jing332.database.entities.systts.source.PluginTtsSource
import com.github.jing332.database.entities.systts.withClearedAudioParams
import kotlinx.coroutines.flow.Flow

@Dao
interface SystemTtsV2Dao {
    @get:Query("SELECT COUNT(*) FROM system_tts_v2")
    val count: Int

    @get:Query("SELECT COUNT(*) FROM SystemTtsGroup")
    val groupCount: Int

    @get:Query("SELECT * FROM system_tts_v2")
    val all: List<SystemTtsV2>

    @get:Query("SELECT * FROM SystemTtsGroup")
    val allGroup: List<SystemTtsGroup>

    @Query("SELECT * FROM system_tts_v2 WHERE id = :id")
    fun get(id: Long): SystemTtsV2

    @Query("SELECT * FROM system_tts_v2 WHERE isEnabled = '1' AND  groupId = :groupId")
    fun getEnabledListByGroupId(groupId: Long): List<SystemTtsV2>

    fun getEnabledListByGroupId(
        groupId: Long, target: Int = SpeechTarget.ALL,
        isStandbyType: Boolean = false,
    ): List<SystemTtsV2> = getEnabledListByGroupId(groupId).filter {
        it.config is TtsConfigurationDTO && (it.config as TtsConfigurationDTO).run {
            this.speechRule.target == target && this.speechRule.isStandby == isStandbyType
        }
    }


    @Transaction
    @Query("SELECT * FROM SystemTtsGroup ORDER BY `order`")
    fun getAllGroupWithTts(): List<GroupWithSystemTts>

    @Transaction
    @Query("SELECT * FROM SystemTtsGroup ORDER BY `order`")
    fun flowAllGroupWithTts(): Flow<List<GroupWithSystemTts>>

    @get:Query("SELECT * FROM system_tts_v2 WHERE isEnabled = 1")
    val allEnabled: List<SystemTtsV2>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(vararg tts: SystemTtsV2)

    @Update(onConflict = OnConflictStrategy.REPLACE)
    fun update(vararg tts: SystemTtsV2)

    @Delete
    fun delete(vararg tts: SystemTtsV2)


    @Query("SELECT * FROM system_tts_v2 WHERE groupId = :groupId")
    fun getByGroup(groupId: Long): List<SystemTtsV2>

    /** 查询使用指定插件的配置项（用于删除插件前统计引用） */
    fun getByPluginId(pluginId: String): List<SystemTtsV2> =
        all.filter {
            ((it.config as? TtsConfigurationDTO)?.source as? PluginTtsSource)?.pluginId == pluginId
        }

    @Query("DELETE from system_tts_v2 WHERE groupId = :groupId")
    fun deleteTtsByGroup(groupId: Long)

    @Query("DELETE FROM system_tts_v2")
    fun deleteAllTts()

    @Query("DELETE FROM SystemTtsGroup")
    fun deleteAllGroups()

    @Query("SELECT DISTINCT categoryPath FROM system_tts_v2 WHERE groupId = :groupId AND categoryPath != '' ORDER BY categoryPath ASC")
    fun getCategoryPathsByGroup(groupId: Long): List<String>

    /**
     * 批量插入（10-13 插件入库提速）：一次事务写多条，省掉逐条 insert 各自开事务的开销。
     * 与原 `insert(vararg)` 同为 REPLACE 策略，语义一致。
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertAll(tts: List<SystemTtsV2>)

    @Query("UPDATE system_tts_v2 SET categoryPath = :categoryPath WHERE id = :id")
    fun updateCategoryPath(id: Long, categoryPath: String)

    @Transaction
    @Query("SELECT * FROM SystemTtsGroup ORDER BY `order`")
    fun allGroup(): List<GroupWithSystemTts>


    @Query("SELECT * FROM SystemTtsGroup WHERE groupId = :id")
    fun getGroup(id: Long = DEFAULT_GROUP_ID): SystemTtsGroup?

    @Query("SELECT * FROM system_tts_v2 WHERE groupId = :groupId ORDER BY `order` ASC")
    fun getTtsListByGroupId(groupId: Long): List<SystemTtsV2>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertGroupRaw(vararg group: SystemTtsGroup)

    /**
     * Group audio parameters were retired: groups only organize items now.
     * Preserve subgroup JSON keys because they register empty subgroup paths, but reset every
     * legacy value so imports/backups cannot silently restore a removed playback layer.
     */
    fun insertGroup(vararg group: SystemTtsGroup) {
        insertGroupRaw(*group.map { it.withClearedAudioParams() }.toTypedArray())
    }

    @Update(onConflict = OnConflictStrategy.REPLACE)
    fun updateGroupRaw(group: SystemTtsGroup)

    fun updateGroup(group: SystemTtsGroup) {
        updateGroupRaw(group.withClearedAudioParams())
    }

    @Delete
    fun deleteGroup(group: SystemTtsGroup)

    fun insertGroupWithTts(vararg g: GroupWithSystemTts) {
        for (v in g) {
            insertGroup(v.group)
            insert(*v.list.toTypedArray())
        }
    }

    /**
     * 按照分组和分组内进行排序获取
     */
    fun getEnabledListForSort(target: Int, isStandbyType: Boolean = false): List<SystemTtsV2> {
        val list = mutableListOf<SystemTtsV2>()
        allGroup.forEach { group ->
            list.addAll(
                getEnabledListByGroupId(
                    group.id,
                    target,
                    isStandbyType
                ).sortedBy { it.order })
        }

        return list
    }

    /**
     * 只取分组 / 配置项的 id 与 order 两列（12-21 性能修）。
     *
     * 旧实现用 `getAllGroupWithTts()` 整表读：每条 system_tts_v2 的 config 列都是
     * JSON，走 TypeConverter 逐条反序列化（2000+ 项时是启动期最大的一笔开销之一），
     * 而本函数只做一件事——把 order 归位，根本不需要 config 内容。
     * 现在走纯列查询：不碰 config 列、不反序列化。
     */
    @Query("SELECT groupId, `order` FROM SystemTtsGroup ORDER BY `order`")
    fun getGroupOrders(): List<SystemTtsGroupOrderRow>

    /** 不带 ORDER BY：SQLite 按 rowid 顺序返回，与旧 `getAllGroupWithTts()` 的 @Relation 行序一致 */
    @Query("SELECT id, groupId, `order` FROM system_tts_v2")
    fun getItemOrders(): List<SystemTtsItemOrderRow>

    fun updateAllOrder() {
        val groups = getGroupOrders()
        groups.forEachIndexed { index, g ->
            if (g.order != index) updateGroupOrder(g.groupId, index)
        }
        val itemsByGroup = HashMap<Long, MutableList<SystemTtsItemOrderRow>>()
        for (row in getItemOrders()) {
            itemsByGroup.getOrPut(row.groupId) { ArrayList() }.add(row)
        }
        for (g in groups) {
            val rows = itemsByGroup[g.groupId] ?: continue
            // sortedBy 是稳定排序，与旧实现 groupWithSystemTts.list.sortedBy { it.order } 一致
            rows.sortedBy { it.order }.forEachIndexed { subIndex, row ->
                if (row.order != subIndex) updateItemOrder(row.id, subIndex)
            }
        }
    }

    // order 重排必须只写 order 列:此前 update(整实体)在长事务里与用户保存并发时,
    // 会用「事务开始时读出的旧实体」整行写回,把刚保存的 audioParams 等覆盖回旧值
    @Query("UPDATE system_tts_v2 SET `order` = :order WHERE id = :id")
    fun updateItemOrder(id: Long, order: Int)

    @Query("UPDATE `SystemTtsGroup` SET `order` = :order WHERE `groupId` = :id")
    fun updateGroupOrder(id: Long, order: Int)

}

/** `updateAllOrder()` 轻量投影：分组表只需 id 与 order */
data class SystemTtsGroupOrderRow(
    val groupId: Long,
    val order: Int,
)

/** `updateAllOrder()` 轻量投影：配置项表只需 id / groupId / order（不读 config JSON） */
data class SystemTtsItemOrderRow(
    val id: Long,
    val groupId: Long,
    val order: Int,
)
