package com.github.jing332.database.entities.systts

import android.os.Parcelable
import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import kotlinx.parcelize.Parcelize
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Parcelize
@Serializable
@Entity(tableName = "system_tts_v2")
@TypeConverters(SystemTtsV2.Converters::class)
data class SystemTtsV2(
    @PrimaryKey(autoGenerate = false)
    var id: Long = System.currentTimeMillis(),
    var displayName: String = "",
    var groupId: Long = 0,
    var isEnabled: Boolean = false,
    var order: Int = 0,

    @ColumnInfo(defaultValue = "")
    var categoryPath: String = "",

    var config: IConfiguration = EmptyConfiguration,
) : Parcelable {
    val ttsConfig: TtsConfigurationDTO
        get() = config as TtsConfigurationDTO

    /**
     * 将 categoryPath 解析为各级路径列表
     * 例如 "中文/男声" → ["中文", "中文/男声"]
     */
    fun parsedCategoryPath(): List<String> {
        if (categoryPath.isBlank()) return emptyList()
        val parts = categoryPath.split("/")
        return parts.indices.map { index ->
            parts.take(index + 1).joinToString("/")
        }
    }

    /**
     * 获取当前 categoryPath 的层级深度
     * 空路径返回 0，"中文"返回 1，"中文/男声"返回 2
     */
    fun categoryLevel(): Int {
        if (categoryPath.isBlank()) return 0
        return categoryPath.split("/").size
    }

    @Suppress("unused")
    class Converters {
        companion object {
            lateinit var json: Json
            var defaultConfig: IConfiguration = EmptyConfiguration

            /**
             * 12-21：config JSON 反序列化缓存。
             *
             * 启动期有多条链会各自整表读一遍配置（列表 Room Flow、updateAllOrder、
             * InvalidVoiceReassigner 首扫、TTS 服务预加载插件 / onGetVoices），
             * 2000+ 项每条都要解一遍 config JSON；列表 Flow 在任意一次写表后也会重发、
             * 再全表解码。绝大多数行的 JSON 文案没变，没必要重复解析。
             *
             * 键用「长度 + String.hashCode + 64 位 FNV-1a」三元组（不持有原串，省内存；
             * 三者拼起来 ≈96 位，2000 项规模下碰撞概率可忽略），有界 LRU（4096 项）
             * 防无界增长。
             *
             * ⚠️ 缓存值是**共享实例**：配置对象一律视为不可变，改动必须 `copy()` 后写库，
             * 绝不能就地改字段（全仓现行写法已是 copy + update）。若将来新增就地修改，
             * 必须先撤掉本缓存。
             */
            private data class ConfigCacheKey(val length: Int, val hash: Int, val hash64: Long)

            private fun configCacheKey(s: String): ConfigCacheKey {
                var h = -3750763034362895579L // FNV-1a 64 offset basis
                for (c in s) {
                    h = (h xor c.code.toLong()) * 1099511628211L
                }
                return ConfigCacheKey(s.length, s.hashCode(), h)
            }

            /**
             * 有界 LRU（不用 android.util.LruCache：本模块可能跑 JVM 单元测试，
             * 那里 android.* 是抛异常的桩）。访问序 LinkedHashMap + 逐出最旧。
             */
            private val configCache: MutableMap<ConfigCacheKey, IConfiguration> =
                object : LinkedHashMap<ConfigCacheKey, IConfiguration>(1024, 0.75f, true) {
                    override fun removeEldestEntry(
                        eldest: MutableMap.MutableEntry<ConfigCacheKey, IConfiguration>,
                    ): Boolean = size > CONFIG_CACHE_MAX
                }

            private const val CONFIG_CACHE_MAX = 4096
        }

        @TypeConverter
        fun source2String(source: IConfiguration): String {

            return json.encodeToString(source)
        }

        @TypeConverter
        fun string2Source(s: String): IConfiguration {
            val key = configCacheKey(s)
            synchronized(configCache) { configCache[key] }?.let { return it }
            val parsed = try {
                json.decodeFromString<IConfiguration>(s)
            } catch (e: SerializationException) {
                return defaultConfig
            }
            synchronized(configCache) { configCache[key] = parsed }
            return parsed
        }

        @TypeConverter
        fun subGroupAudioParamsMap2String(map: Map<String, AudioParams>): String {
            return json.encodeToString(map)
        }

        @TypeConverter
        fun string2SubGroupAudioParamsMap(s: String): Map<String, AudioParams> {
            return if (s.isBlank() || s == "{}") emptyMap()
            else json.decodeFromString(s)
        }
    }
}
