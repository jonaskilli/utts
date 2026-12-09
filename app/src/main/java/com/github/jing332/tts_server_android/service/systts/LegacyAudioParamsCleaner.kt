package com.github.jing332.tts_server_android.service.systts

import android.content.Context
import com.github.jing332.database.dbm
import com.github.jing332.database.entities.systts.AudioParams
import com.github.jing332.database.entities.systts.TtsConfigurationDTO
import com.github.jing332.database.entities.systts.source.PluginTtsSource
import com.github.jing332.tts_server_android.app
import com.github.jing332.tts_server_android.conf.SysTtsConfig
import io.github.oshai.kotlinlogging.KotlinLogging

/**
 * 一次性清理：把 12-06 之前遗留的三层音频参数手调数据归零（12-06 用户令「清完吧」）。
 *
 * ## 为什么需要它
 *
 * 12-06 音频参数一度重构为「均衡自动拉平 + 总调节」，当时 `AudioParams` 无人读取，
 * 用户库里 12-06 之前手调出来的老值（配置项 JSON / 插件表 / 全局 prefs）属纯脏数据，
 * 若以后恢复三层就会被"看不见的老值"直接生效。故做一次性归零。
 *
 * ⚠️ **12-09 订正**：三层已于 12-09 恢复，`AudioParams` 重新有消费方
 * （配置项层 `config.audioParams`、插件层 `Plugin.audioParams`，见 SpeakerRateComposer）。
 * 但本清理器靠 [MARKER_KEY] 只跑一次——**已执行过的设备不会再动用户新调的值**；
 * 它现在的角色只是"把 12-06 前的历史残留归零"，不是"每次都清零"。
 * 别再按"代码不读 AudioParams"的旧说法理解它。
 * 但用户库里仍然保留着当年手调出来的值，分布在三处：
 *
 * 1. `system_tts_v2.config`（JSON 里的 audioParams）—— 配置列表每条一份
 * 2. `plugin.audioParams` —— 插件级
 * 3. `SharedPreferences("systts")` 的 audioParamsSpeed/Volume/Pitch —— 全局
 *
 * 这些值已不参与计算，属于纯脏数据。留着不仅占地方，更会让人在导出/备份/
 * 看旧界面时误以为设置还在生效。
 *
 * ## 为什么不做成 Room 迁移
 *
 * 迁移（Migration）里改数据风险高：一旦写错会影响所有用户的开库流程，且无法单独重放。
 * 这里做成**启动时一次性任务**，用 [MARKER_PREF]/[MARKER_KEY] 标记已执行，
 * 幂等、可单独排查、失败不影响开库。
 *
 * ## 为什么标记单独存在另一个 SharedPreferences
 *
 * 标记值不该混进 `systts` 那套业务配置里（那套由 DataSaver 管理，只适合存类型化状态）。
 * 用独立的 [MARKER_PREF] 存一个布尔值，语义清楚、不会污染业务配置、也不怕以后重置配置被带走。
 */
object LegacyAudioParamsCleaner {
    private val logger = KotlinLogging.logger("LegacyAudioParamsCleaner")

    /** 标记专用 SharedPreferences 名 */
    private const val MARKER_PREF = "migration_flags"

    /**
     * 执行标记：存在即表示已清理过，避免每次启动都全表扫描。
     *
     * 12-09 升到 V2：V1（`legacyAudioParamsCleaned`）只清了 audioParams 三处，
     * **漏了每份配置 `source` 对象里自带的 speed/volume/pitch**（用户 12-09 贴出的
     * `"source": { …, "speed": 1.1, "volume": 1.1, "pitch": 1.1 }` 即残留）。
     * 换新键才能对已升级过的设备重跑一次。
     */
    private const val MARKER_KEY = "legacyAudioParamsCleanedV2"

    /**
     * 执行清理（已执行过则直接返回）。
     *
     * 调用时机：App 启动、DB 就绪之后。任何一步失败都只记日志、不抛异常——
     * 清理是锦上添花，绝不能挡住启动。
     */
    fun runOnce() {
        val pref = (app as Context).getSharedPreferences(MARKER_PREF, 0)
        if (pref.getBoolean(MARKER_KEY, false)) return

        var touchedConfigs = 0
        var touchedPlugins = 0
        var touchedGlobal = false
        // 任一步失败 = 本次不算清理完成，别打「已完成」标记（复核 r2 ④）
        var anyFailure = false
        runCatching {
            // ── 1. 配置列表：audioParams + **source 自带的三项** 一起归默认 ──
            //
            // ⚠️ V1 只清了 audioParams，漏了 source（PluginTtsSource/LocalTtsSource 的
            // speed/volume/pitch 字段），用户 12-09 在配置 JSON 里仍能看到 "speed": 1.1。
            // 这两处都要清：audioParams 属「配置项层」，source 里的三项属「插件/引擎层」。
            runCatching {
                val all = dbm.systemTtsV2.getAllGroupWithTts().flatMap { it.list }
                val dirty = all.mapNotNull { item ->
                    val dto = item.config as? TtsConfigurationDTO ?: return@mapNotNull null
                    // 只有 PluginTtsSource 带这三个字段；LocalTtsSource/其它 source 没有（别乱加分支）
                    val cleanSource = (dto.source as? PluginTtsSource)?.let { src ->
                        if (src.speed != 1f || src.volume != 1f || src.pitch != 1f)
                            src.copy(speed = 1f, volume = 1f, pitch = 1f) else null
                    }
                    if (dto.audioParams == AudioParams() && cleanSource == null) return@mapNotNull null
                    item.apply {
                        config = dto.copy(
                            audioParams = AudioParams(),
                            source = cleanSource ?: dto.source
                        )
                    }
                }
                if (dirty.isNotEmpty()) {
                    dbm.systemTtsV2.update(*dirty.toTypedArray())
                    touchedConfigs = dirty.size
                }
            }.onFailure {
                anyFailure = true
                logger.warn(it) { "clean config audioParams/source failed" }
            }

            // ── 2. 插件表：只改 audioParams 这一列 ──
            //
            // ⚠️ 绝不能用「getAllMeta() 逐条改 + update() 写回」的写法（12-06 复核拦下）：
            // getAllMeta 的 SQL 里 code 是 `'' AS code`，而 update() 是 @Update 整行 UPDATE，
            // 生成 SQL 含 code = ? 并绑定实体里的空串 ⇒ **插件 JS 源码会被全部覆盖成空串**。
            // 这是仓库里有三处警告的旧坑（11-15 实锤：点朗读完全没声音、满屏 Object PluginJS not found），
            // 只能重装插件恢复。既然本清理只改一列，就用单列 UPDATE，从 SQL 层杜绝碰 code。
            runCatching {
                dbm.pluginDao.clearAllAudioParams()
                touchedPlugins = -1   // -1 = 走的是整表单列更新，无逐条计数
            }.onFailure {
                anyFailure = true
                logger.warn(it) { "clean plugin audioParams failed" }
            }

            // ── 3. 全局：SharedPreferences 三项归 1.0 ──
            runCatching {
                val needReset = SysTtsConfig.audioParamsSpeed != 1f ||
                        SysTtsConfig.audioParamsVolume != 1f ||
                        SysTtsConfig.audioParamsPitch != 1f
                if (needReset) {
                    SysTtsConfig.audioParamsSpeed = 1f
                    SysTtsConfig.audioParamsVolume = 1f
                    SysTtsConfig.audioParamsPitch = 1f
                    touchedGlobal = true
                }
            }.onFailure {
                anyFailure = true
                logger.warn(it) { "clean global audioParams failed" }
            }

            // 无脏数据也打标记：避免每次启动都全表扫一遍。
            // 但**任一步失败就不打**——旧写法失败也置 true ⇒ 脏值永远留在库里（复核 r2 ④）。
            if (!anyFailure) pref.edit().putBoolean(MARKER_KEY, true).apply()
            else logger.warn { "audioParams clean 有步骤失败，本次不写完成标记，下次启动重试" }
            logger.info {
                "legacy audio params cleaned: configs=$touchedConfigs " +
                        "plugins=${if (touchedPlugins == -1) "all-columns" else touchedPlugins} " +
                        "global=$touchedGlobal"
            }
        }.onFailure {
            logger.warn(it) { "legacy audio params clean aborted" }
        }
    }
}
