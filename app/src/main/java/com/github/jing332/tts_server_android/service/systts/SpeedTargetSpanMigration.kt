package com.github.jing332.tts_server_android.service.systts

import android.content.Context
import com.github.jing332.tts_server_android.app
import com.github.jing332.tts_server_android.conf.SystemTtsConfig
import io.github.oshai.kotlinlogging.KotlinLogging

/**
 * 一次性迁移：语速统一目标从旧「活跃帧口径」刻度改为「首尾跨度口径」的 4.5（12-26 换尺子）。
 *
 * ## 为什么必须迁移
 * `SystemTtsConfig.speedTargetCharsPerSec` 的 `initialValue` 只管新装/清数据；老设备 `systts`
 * SharedPreferences 里存的是旧活跃口径的值（如 5.3）。分母换成含句中停顿的首尾跨度后，
 * 原数字直接套新尺子含义完全不同（旧 5.3 跨度 ≈ 比旧目标快 20%），必须整体换刻度。
 *
 * ## 迁移规则
 * - 首次运行把目标设为 **4.5f**（覆盖旧默认 5.3，也统一覆盖其它旧活跃尺度的读数）；
 * - 写进独立 `migration_flags` 标记后**永不回写**：以后用户自己拖滑杆的值完全尊重；
 * - 标记只在 `SystemTtsConfig.speedTargetCharsPerSec.value = NEW_DEFAULT` 执行成功后写入。
 */
object SpeedTargetSpanMigration {
    private val logger = KotlinLogging.logger("SpeedTargetSpanMigration")

    private const val MARKER_PREF = "migration_flags"
    private const val MARKER_KEY = "speedTargetSpanRuler45_v1"

    private const val NEW_DEFAULT = 4.5f

    /** 必须在 `SpeakerSpeedManager.init` 之前、主线程同步调用一次，保证 init 后立刻读到新刻度。 */
    fun runOnce() {
        val prefs = (app as Context).getSharedPreferences(MARKER_PREF, Context.MODE_PRIVATE)
        if (prefs.getBoolean(MARKER_KEY, false)) return
        runCatching {
            val current = SystemTtsConfig.speedTargetCharsPerSec.value
            if (kotlin.math.abs(current - NEW_DEFAULT) > 0.001f) {
                SystemTtsConfig.speedTargetCharsPerSec.value = NEW_DEFAULT
            }
            // commit() 同步落盘后再写标记；若底层写入抛异常则不写标记，下次启动重试。
            val marked = prefs.edit().putBoolean(MARKER_KEY, true).commit()
            logger.info {
                "speed target migrated to span-ruler scale: $current -> $NEW_DEFAULT (marked=$marked)"
            }
        }.onFailure {
            logger.warn(it) { "speed target span migration failed; will retry next launch" }
        }
    }
}
