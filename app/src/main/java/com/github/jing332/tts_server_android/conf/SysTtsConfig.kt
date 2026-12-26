package com.github.jing332.tts_server_android.conf

object SysTtsConfig {
    var isInAppPlayAudio: Boolean
        get() = SystemTtsConfig.isInternalPlayerEnabled.value
        set(value) {
            SystemTtsConfig.isInternalPlayerEnabled.value = value
        }

    var inAppPlaySpeed: Float
        get() = SystemTtsConfig.inAppPlaySpeed.value
        set(value) {
            SystemTtsConfig.inAppPlaySpeed.value = value
        }

    var inAppPlayVolume: Float
        get() = SystemTtsConfig.inAppPlayVolume.value
        set(value) {
            SystemTtsConfig.inAppPlayVolume.value = value
        }

    var inAppPlayPitch: Float
        get() = SystemTtsConfig.inAppPlayPitch.value
        set(value) {
            SystemTtsConfig.inAppPlayPitch.value = value
        }

    /** 全局语速总调节（拉平之后乘这一个）。12-09 三层恢复后，弹窗的「全局层」直接读写这对字段。 */
    var speedUserScale: Float
        get() = SystemTtsConfig.speedUserScale.value
        set(value) {
            SystemTtsConfig.speedUserScale.value = value
        }

    /** 全局音量总调节（响度之后乘这一个）。与 speedUserScale 对称。 */
    var volumeUserScale: Float
        get() = SystemTtsConfig.volumeUserScale.value
        set(value) {
            SystemTtsConfig.volumeUserScale.value = value
        }

    var audioParamsSpeed: Float
        get() = SystemTtsConfig.audioParamsSpeed.value
        set(value) {
            SystemTtsConfig.audioParamsSpeed.value = value
        }

    var audioParamsPitch: Float
        get() = SystemTtsConfig.audioParamsPitch.value
        set(value) {
            SystemTtsConfig.audioParamsPitch.value = value
        }

    var audioParamsVolume: Float
        get() = SystemTtsConfig.audioParamsVolume.value
        set(value) {
            SystemTtsConfig.audioParamsVolume.value = value
        }

    var isBgmShuffleEnabled: Boolean
        get() = SystemTtsConfig.isBgmShuffleEnabled.value
        set(value) {
            SystemTtsConfig.isBgmShuffleEnabled.value = value
        }

    var isMultiVoiceEnabled: Boolean
        get() = SystemTtsConfig.isMultiVoiceEnabled.value
        set(value) {
            SystemTtsConfig.isMultiVoiceEnabled.value = value
        }

    var isWakeLockEnabled: Boolean
        get() = SystemTtsConfig.isWakeLockEnabled.value
        set(value) {
            SystemTtsConfig.isWakeLockEnabled.value = value
        }

    var isForegroundServiceEnabled: Boolean
        get() = SystemTtsConfig.isForegroundServiceEnabled.value
        set(value) {
            SystemTtsConfig.isForegroundServiceEnabled.value = value
        }

    var isReplaceEnabled: Boolean
        get() = SystemTtsConfig.isReplaceEnabled.value
        set(value) {
            SystemTtsConfig.isReplaceEnabled.value = value
        }

    var isSplitEnabled: Boolean
        get() = SystemTtsConfig.isSplitEnabled.value
        set(value) {
            SystemTtsConfig.isSplitEnabled.value = value
        }

    var requestTimeout: Long
        get() = SystemTtsConfig.requestTimeout.value.toLong()
        set(value) {
            SystemTtsConfig.requestTimeout.value = value.toInt()
        }

    var maxRetryCount: Int
        get() = SystemTtsConfig.maxRetryCount.value
        set(value) {
            SystemTtsConfig.maxRetryCount.value = value
        }

    /** 重试时在文本末尾追加的字符（次数 = 当前重试次数），默认空格 */
    var retryAppendText: String
        get() = SystemTtsConfig.retryAppendText.value
        set(value) {
            SystemTtsConfig.retryAppendText.value = value
        }

    var standbyTriggeredRetryIndex: Int
        get() = SystemTtsConfig.standbyTriggeredRetryIndex.value
        set(value) {
            SystemTtsConfig.standbyTriggeredRetryIndex.value = value
        }

    var maxEmptyAudioRetryCount: Int
        get() = SystemTtsConfig.maxEmptyAudioRetryCount.value
        set(value) {
            SystemTtsConfig.maxEmptyAudioRetryCount.value = value
        }

    var isSkipSilentAudio: Boolean
        get() = SystemTtsConfig.isSilenceSkipAudio.value
        set(value) {
            SystemTtsConfig.isSilenceSkipAudio.value = value
        }

    var segmentPauseMs: Int
        get() = SystemTtsConfig.segmentPauseMs.value
        set(value) {
            SystemTtsConfig.segmentPauseMs.value = value
        }

    /** 句末（。！？…）固定句尾静音（毫秒，0=该档不固定） */
    var tailFixedSentenceMs: Int
        get() = SystemTtsConfig.tailFixedSentenceMs.value
        set(value) {
            SystemTtsConfig.tailFixedSentenceMs.value = value
        }

    /** 句中逗号类（，、；：—）固定句尾静音（毫秒，0=该档不固定） */
    var tailFixedClauseMs: Int
        get() = SystemTtsConfig.tailFixedClauseMs.value
        set(value) {
            SystemTtsConfig.tailFixedClauseMs.value = value
        }

    /** 无标点固定句尾静音（毫秒，0=该档不固定） */
    var tailFixedNoPunctMs: Int
        get() = SystemTtsConfig.tailFixedNoPunctMs.value
        set(value) {
            SystemTtsConfig.tailFixedNoPunctMs.value = value
        }

    /**
     * 播放并发数（原名「预取并发数」，11-30 改名）。
     *
     * 管两件事：①**播放请求**内拆出的多段同时向语音服务请求/解码的路数；
     * ②引擎实例池大小（`poolSizeProvider` 取 max(本值, 2)）。
     *
     * 原名「预取」容易让人误以为它是后台预热并发，故 11-30 改名。
     * 12-04 预热机制已整链删除，本设置现在只服务播放路径（名字与含义已对齐）。
     * 范围 1-8，过高可能触发服务端限流。
     */
    var prefetchConcurrency: Int
        get() = SystemTtsConfig.prefetchConcurrency.value
        set(value) {
            SystemTtsConfig.prefetchConcurrency.value = value
        }

    // ========== 尾音检测（12-21 新增） ==========

    /** 尾音检测总开关（默认开启；流式播放模式与本地音效自动跳过） */
    var isTailCheckEnabled: Boolean
        get() = SystemTtsConfig.isTailCheckEnabled.value
        set(value) {
            SystemTtsConfig.isTailCheckEnabled.value = value
        }

    /** 尾音不合格后打回重合成的最多次数（0 = 只检测记录、不打回） */
    var tailCheckMaxRetry: Int
        get() = SystemTtsConfig.tailCheckMaxRetry.value
        set(value) {
            SystemTtsConfig.tailCheckMaxRetry.value = value
        }

    // dB 门槛用 Float 存储（与 loudnessTargetDb 同一路 DataSaver 类型，已在本机型验证可用），
    // 对外仍用 Double：检测算法内部的电平比较全是 Double，避免调用侧到处 toFloat()。

    /** 可听门限（dB）：高出底噪多少算「还能听见」 */
    var tailCheckAudibleDb: Double
        get() = SystemTtsConfig.tailCheckAudibleDb.value.toDouble()
        set(value) {
            SystemTtsConfig.tailCheckAudibleDb.value = value.toFloat()
        }

    /** 硬切判定阈值（dB）：末尾电平高出底噪多少判为戛然而止（同时决定规则1 的绝对阈值） */
    var tailCheckHardCutDb: Double
        get() = SystemTtsConfig.tailCheckHardCutDb.value.toDouble()
        set(value) {
            SystemTtsConfig.tailCheckHardCutDb.value = value.toFloat()
        }

    /** 豁免时长（毫秒）：短于该时长不检测 */
    var tailCheckMinDurationMs: Int
        get() = SystemTtsConfig.tailCheckMinDurationMs.value
        set(value) {
            SystemTtsConfig.tailCheckMinDurationMs.value = value
        }

    // ========== 响度均衡配置 ==========

    /** 响度均衡目标响度（dBFS）。12-06 起取代旧的 loudnessMaxGain 倍数口径 */
    var loudnessTargetDb: Float
        get() = SystemTtsConfig.loudnessTargetDb.value
        set(value) {
            SystemTtsConfig.loudnessTargetDb.value = value
        }

    var isStreamPlayModeEnabled: Boolean
        get() = SystemTtsConfig.isStreamPlayModeEnabled.value
        set(value) {
            SystemTtsConfig.isStreamPlayModeEnabled.value = value
        }

    // ========== 后台保活配置 ==========

    var isKeepAliveEnabled: Boolean
        get() = SystemTtsConfig.isKeepAliveEnabled.value
        set(value) {
            SystemTtsConfig.isKeepAliveEnabled.value = value
        }

    var isAccessibilityKeepAliveEnabled: Boolean
        get() = SystemTtsConfig.isAccessibilityKeepAliveEnabled.value
        set(value) {
            SystemTtsConfig.isAccessibilityKeepAliveEnabled.value = value
        }

    var isNotificationKeepAliveEnabled: Boolean
        get() = SystemTtsConfig.isNotificationKeepAliveEnabled.value
        set(value) {
            SystemTtsConfig.isNotificationKeepAliveEnabled.value = value
        }

    var isAlarmKeepAliveEnabled: Boolean
        get() = SystemTtsConfig.isAlarmKeepAliveEnabled.value
        set(value) {
            SystemTtsConfig.isAlarmKeepAliveEnabled.value = value
        }

    var isAutoStartEnabled: Boolean
        get() = SystemTtsConfig.isAutoStartEnabled.value
        set(value) {
            SystemTtsConfig.isAutoStartEnabled.value = value
        }

    var restartOnMaxRetryMode: Int
        get() = SystemTtsConfig.restartOnMaxRetryMode.value
        set(value) {
            SystemTtsConfig.restartOnMaxRetryMode.value = value
        }

    /** 超时看门狗阈值（秒）：0=不重启，其他=相应秒数后重启 */
    var timeoutWatchdogSeconds: Int
        get() = SystemTtsConfig.timeoutWatchdogSeconds.value
        set(value) {
            SystemTtsConfig.timeoutWatchdogSeconds.value = value
        }

    /** 日志栏是否显示 DEBUG 级（默认开，插件调试用；关后 D 级不进列表） */
    var isDebugLogEnabled: Boolean
        get() = SystemTtsConfig.isDebugLogEnabled.value
        set(value) {
            SystemTtsConfig.isDebugLogEnabled.value = value
        }
}
