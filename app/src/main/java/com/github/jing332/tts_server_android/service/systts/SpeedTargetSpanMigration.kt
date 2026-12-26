package com.github.jing332.tts_server_android.service.systts

import android.content.Context
import com.github.jing332.tts_server_android.app
import com.github.jing332.tts_server_android.conf.SystemTtsConfig
import io.github.oshai.kotlinlogging.KotlinLogging

/**
 * 一次性迁移：语速统一目标从旧「活跃帧口径」刻度改为「首尾跨度口径」的 4.8（12-26 换尺子）。
 *
 * ## 为什么必须迁移
 * `SystemTtsConfig.speedTargetCharsPerSec` 的 `initialValue` 只管新装/清数据；老设备 `systts`
 * SharedPreferences 里存的是旧活跃口径的值（如 5.3）。分母换成含句中停顿的首尾跨度后，
 * 原数字直接套新尺子含义完全不同（旧 5.3 跨度 ≈ 比旧目标快 20%），必须整体换刻度。
 *
 * ## 迁移规则
 * - 首次运行把目标设为 **4.8f**（覆盖旧默认 5.3，也统一覆盖用户在旧刻度下手调过的其它读数）；
 * - 写进独立 `migration_flags` 标记后**永不回写**：以后用户自己拖滑杆的值完全尊重；
 * - 新值必须先**同步 commit** 落盘，再写标记。DataSaver 的 setter 走异步 apply，
 *   若先写标记再异步落盘，进程在这个窗口被杀会留下「标记已写、prefs 仍是旧 5.3」，
 *   之后永不迁移（旧 5.3 套跨度尺子会快约 18%）。
 */
object SpeedTargetSpanMigration {
    private val logger = KotlinLogging.logger("SpeedTargetSpanMigration")

    private const val MARKER_PREF = "migration_flags"
    // 标记键名保留 47_v1：已迁移过的设备不再重跑，避免覆盖用户手调的目标值（默认值本身由 4.7 改为 4.8 不影响已迁移设备）。
    private const val MARKER_KEY = "speedTargetSpanRuler47_v1"
    private const val TARGET_KEY = "speedTargetCharsPerSec"

    private const val NEW_DEFAULT = 4.8f

    /** 必须在 `SpeakerSpeedManager.init` 之前、主线程同步调用一次，保证 init 后立刻读到新刻度。 */
    fun runOnce() {
        val context = app as Context
        val prefs = context.getSharedPreferences(MARKER_PREF, Context.MODE_PRIVATE)
        if (prefs.getBoolean(MARKER_KEY, false)) return
        runCatching {
            val current = SystemTtsConfig.speedTargetCharsPerSec.value
            if (kotlin.math.abs(current - NEW_DEFAULT) > 0.001f) {
                // 先同步 commit 新刻度到 systts，确认落盘成功后才写标记。
                val systts = context.getSharedPreferences("systts", Context.MODE_PRIVATE)
                val committed = systts.edit().putFloat(TARGET_KEY, NEW_DEFAULT).commit()
                if (!committed) {
                    logger.warn { "speed target commit failed; will retry next launch" }
                    return@runCatching
                }
                // 同步更新内存态，保证本次启动 SpeakerSpeedManager.init 立刻读到新刻度。
                SystemTtsConfig.speedTargetCharsPerSec.value = NEW_DEFAULT
            }
            val marked = prefs.edit().putBoolean(MARKER_KEY, true).commit()
            if (!marked) {
                logger.warn { "speed target marker commit failed; will retry next launch" }
                return@runCatching
            }
            logger.info {
                "speed target migrated to span-ruler scale: $current -> $NEW_DEFAULT"
            }
        }.onFailure {
            logger.warn(it) { "speed target span migration failed; will retry next launch" }
        }
    }
}
