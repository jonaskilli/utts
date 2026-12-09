package com.github.jing332.database.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.github.jing332.database.entities.plugin.Plugin
import kotlinx.coroutines.flow.Flow

@Dao
@androidx.room.TypeConverters(com.github.jing332.database.entities.MapConverters::class)
interface PluginDao {
    @get:Query("SELECT * FROM plugin ORDER BY `order` ASC")
    val all: List<Plugin>

    @get:Query("SELECT * FROM plugin WHERE isEnabled = '1' ORDER BY `order` ASC")
    val allEnabled: List<Plugin>

    @Query("SELECT * FROM plugin ORDER BY `order` ASC")
    fun flowAll(): Flow<List<Plugin>>

    /**
     * 轻量Flow查询：code返回空字符串，避免大code导致Cursor窗口溢出闪退
     * 用于插件管理列表等不需要code的场景
     */
    @Query("SELECT id, isEnabled, version, name, pluginId, author, iconUrl, '' AS code, defVars, userVars, `order`, audioParams, pluginHandlesSpeed, pluginHandlesVolume, pluginHandlesPitch, allowParallel FROM plugin ORDER BY `order` ASC")
    fun flowAllWithoutCode(): Flow<List<Plugin>>

    /**
     * 轻量查询：code返回空字符串，避免加载2MB+大code导致Cursor窗口溢出
     * 用于列表展示等不需要code的场景
     */
    @Query("SELECT id, isEnabled, version, name, pluginId, author, iconUrl, '' AS code, defVars, userVars, `order`, audioParams, pluginHandlesSpeed, pluginHandlesVolume, pluginHandlesPitch, allowParallel FROM plugin ORDER BY `order` ASC")
    fun getAllWithoutCode(): List<Plugin>

    /**
     * 轻量查询：code返回空字符串，仅返回已启用的插件，避免大code导致Cursor窗口溢出
     */
    @Query("SELECT id, isEnabled, version, name, pluginId, author, iconUrl, '' AS code, defVars, userVars, `order`, audioParams, pluginHandlesSpeed, pluginHandlesVolume, pluginHandlesPitch, allowParallel FROM plugin WHERE isEnabled = '1' ORDER BY `order` ASC")
    fun getAllEnabledWithoutCode(): List<Plugin>

    /**
     * 轻量单查：按 pluginId 取插件元数据（code 为空串）。
     * 09-07 崩溃实锤：resolveTtsPlayback 曾用 SELECT * 的 getByPluginId，
     * 5MB+ 插件 JS 撑爆 CursorWindow 致点击朗读即 OOM。参数解析只需元数据。
     */
    @Query("SELECT id, isEnabled, version, name, pluginId, author, iconUrl, '' AS code, defVars, userVars, `order`, audioParams, pluginHandlesSpeed, pluginHandlesVolume, pluginHandlesPitch, allowParallel FROM plugin WHERE pluginId = :pluginId LIMIT 1")
    fun getMetaByPluginId(pluginId: String): Plugin?

    /** 双条件孪生查询（10-10 用户令：导入覆盖须 pluginId+name 全同才 REPLACE，防止同 id 不同名插件被静默顶掉） */
    @Query("SELECT * FROM plugin WHERE pluginId = :pluginId AND name = :name LIMIT 1")
    fun getByPluginIdAndName(pluginId: String, name: String): Plugin?

    /**
     * 轻量全表：全部插件元数据（code 为空串）。
     * getAllTts 批量解析时一次查完建缓存，消灭逐条配置全量查插件的 N+1。
     */
    @Query("SELECT id, isEnabled, version, name, pluginId, author, iconUrl, '' AS code, defVars, userVars, `order`, audioParams, pluginHandlesSpeed, pluginHandlesVolume, pluginHandlesPitch, allowParallel FROM plugin")
    fun getAllMeta(): List<Plugin>

    @get:Query("SELECT count(*) FROM plugin")
    val count: Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(vararg data: Plugin)

    @Delete
    fun delete(vararg data: Plugin)

    @Query("DELETE FROM plugin")
    fun deleteAll()

    @Update
    fun update(vararg data: Plugin)

    /**
     * 只把插件表的 audioParams 列整体归零（12-06 新增，供 LegacyAudioParamsCleaner 使用）。
     *
     * ## 为什么不能用 update() 遍历写回
     *
     * `getAllMeta()` / `getAllWithoutCode()` 的 SQL 里 code 是 `'' AS code`（刻意不取大字段，
     * 避免 CursorWindow OOM）。而 [update] 是 Room 的 `@Update`，**整行 UPDATE**，
     * 生成 SQL 含 `code = ?` 并绑定 `entity.getCode()`。
     * ⇒ 把 code='' 的对象丢给 update()，**会把插件 JS 源码覆盖成空串**。
     *
     * 这个坑仓库里有三处警告（11-15 实锤过：点朗读完全没声音、满屏 `Object PluginJS not found`），
     * 见 PluginManagerScreen / SpeechServiceFactory 的注释。本次清理器一度踩中，改为单列 UPDATE 规避。
     *
     * ## 为什么用固定字符串 '{}'
     *
     * `AudioParams` 是 @Embedded 前的序列化列（TypeConverter 存 JSON），
     * 空对象默认序列化即 `{}`，与 `AudioParams()` 等价。
     * 不传参是为了让这条 SQL 只改一列、不碰其余任何字段，语义最窄最安全。
     */
    @Query("UPDATE plugin SET audioParams = '{}'")
    fun clearAllAudioParams()

    /**
     * 只改一只插件的 audioParams 一列（12-09 三层参数恢复时新增）。
     *
     * ⚠️ 绝不能用 `update(plugin.copy(...))`：`@Update` 是整行 UPDATE，
     * 而界面手里那份 Plugin 常常是**元数据副本**（`getAllMeta()` 里 `code` 是 `'' AS code`），
     * 整行写回会把插件 JS 源码覆盖成空串——11-15 已实锤（点朗读无声、满屏 Object PluginJS not found）。
     * 这条单列 UPDATE 从 SQL 层杜绝碰 code。参数 `AudioParams` 由既有 TypeConverter 序列化。
     */
    @Query("UPDATE plugin SET audioParams = :params WHERE pluginId = :pluginId")
    fun updateAudioParams(pluginId: String, params: com.github.jing332.database.entities.systts.AudioParams)

    @Query("SELECT * FROM plugin WHERE pluginId = :pluginId ")
    fun getByPluginId(pluginId: String): Plugin?

    @Query("SELECT * FROM plugin WHERE pluginId = :pluginId AND isEnabled")
    fun getEnabled(pluginId: String): Plugin?

    /**
     * 轻量查询：仅返回插件名(不含code)，避免大code导致Cursor窗口溢出闪退
     */
    @Query("SELECT name FROM plugin WHERE pluginId = :pluginId AND isEnabled LIMIT 1")
    fun getEnabledName(pluginId: String): String?

    /**
     * 轻量查询：仅返回插件名(不含code)，避免大code导致Cursor窗口溢出闪退
     */
    @Query("SELECT name FROM plugin WHERE pluginId = :pluginId LIMIT 1")
    fun getNameByPluginId(pluginId: String): String?

    fun insertOrUpdate(vararg args: Plugin) {
        for (v in args) {
            val old = getByPluginId(v.pluginId)
            if (old == null) {
                insert(v)
                continue
            }

            if (v.pluginId == old.pluginId && v.version > old.version)
                update(v.copy(id = old.id))
        }
    }
}