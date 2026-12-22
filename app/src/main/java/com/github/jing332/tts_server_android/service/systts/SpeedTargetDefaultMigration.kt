package com.github.jing332.tts_server_android.service.systts

import android.content.Context
import com.github.jing332.tts_server_android.app
import com.github.jing332.tts_server_android.conf.SystemTtsConfig
import io.github.oshai.kotlinlogging.KotlinLogging

/**
 * 一次性迁移：「语速统一」出厂目标 5.0 → 5.5（12-22 用户令「5.5 速度就已经够快了」）。
 *
 * ## 为什么必须迁移
 *
 * 改 [SystemTtsConfig.speedTargetCharsPerSec] 的 `initialValue` 只对**新装**生效；
 * 已存设备的 DataSaver 里躺着 5.0，不改就是"改了代码用户却没变化"。
 *
 * ## 判据为什么是「值恰好等于 5.0」
 *
 * 5.0 是 12-06 起的出厂值，用户从没动过滑杆的设备上就是它。用户手动调过的其他值
 * （比如 5.6 / 6.2）**一律不动**——那是他的偏好，不是待迁移的旧默认。
 * 值本身当判据在这里成立：5.0 不是会自然衰减/漂移的量，写进去就一直是 5.0。
 *
 * ## 为什么不是 Room 迁移
 *
 * 这条配置在 SharedPreferences（`systts`），不在库里；且做成启动时一次性任务后
 * 幂等、可单独复查（标记在独立 `migration_flags`，同 [LegacyAudioParamsCleaner]）。
 *
 * 失败不清标记，下次启动重试；失败时保持 5.0，行为退回迁移前，不影响朗读。
 */
object SpeedTargetDefaultMigration {
    private val logger = KotlinLogging.logger("SpeedTargetDefaultMigration")

    /** 标记专用 SharedPreferences 名（与其它一次性迁移共用） */
    private const val MARKER_PREF = "migration_flags"

    /** 执行标记：存在即已迁移过，不再碰用户的滑杆值 */
    private const val MARKER_KEY = "speedTargetDefaultMigrated55"

    /** 12-06 ~ 12-22 的出厂值，只认这个数 */
    private const val OLD_DEFAULT = 5.0f

    /** 12-22 新出厂值，与 SpeakerSpeedManager.TARGET_CHARS_PER_SEC 同源 */
    private const val NEW_DEFAULT = 5.5f

    fun runOnce() {
        val prefs = (app as Context).getSharedPreferences(MARKER_PREF, Context.MODE_PRIVATE)
        if (prefs.getBoolean(MARKER_KEY, false)) return
        runCatching {
            val current = SystemTtsConfig.speedTargetCharsPerSec.value
            if (current == OLD_DEFAULT) {
                SystemTtsConfig.speedTargetCharsPerSec.value = NEW_DEFAULT
                logger.info { "speed target default migrated: $OLD_DEFAULT -> $NEW_DEFAULT" }
            } else {
                logger.info { "speed target kept as user value: $current" }
            }
            prefs.edit().putBoolean(MARKER_KEY, true).apply()
        }.onFailure {
            logger.warn(it) { "speed target default migration failed; keep $OLD_DEFAULT" }
        }
    }
}
