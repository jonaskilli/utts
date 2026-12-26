package com.github.jing332.tts_server_android.conf

import android.content.Context
import com.funny.data_saver.core.DataSaverPreferences
import com.funny.data_saver.core.mutableDataSaverStateOf
import com.github.jing332.tts_server_android.app

object SystemTtsConfig {

    private val dataSaverPref by lazy { DataSaverPreferences((app as Context).getSharedPreferences("systts", 0)) }

    val isInternalPlayerEnabled = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "isInAppPlayAudio",
        initialValue = false
    )

    val inAppPlaySpeed = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "inAppPlaySpeed",
        initialValue = 1f
    )

    val inAppPlayVolume = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "inAppPlayVolume",
        initialValue = 1f
    )

    val inAppPlayPitch = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "inAppPlayPitch",
        initialValue = 1f
    )

    val audioParamsSpeed = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "audioParamsSpeed",
        initialValue = 1f
    )

    val audioParamsPitch = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "audioParamsPitch",
        initialValue = 1f
    )

    val audioParamsVolume = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "audioParamsVolume",
        initialValue = 1f
    )

    val isBgmShuffleEnabled = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "isBgmShuffleEnabled",
        initialValue = false
    )

    val isMultiVoiceEnabled = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "isMultiVoiceEnabled",
        initialValue = false
    )

    val isVoiceMultipleEnabled = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "isVoiceMultipleEnabled",
        initialValue = false
    )

    val isGroupMultipleEnabled = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "isGroupMultipleEnabled",
        initialValue = false
    )

    val isWakeLockEnabled = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "isWakeLockEnabled",
        initialValue = false
    )

    val isForegroundServiceEnabled = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "isForegroundServiceEnabled",
        initialValue = false
    )

    val isReplaceEnabled = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "isReplaceEnabled",
        initialValue = false
    )

    val isSplitEnabled = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "isSplitEnabled",
        initialValue = false
    )

    /**
     * **单次合成的总时限**（毫秒）：从发出请求到音频拿到手，是一个整体。
     *
     * 12-08 用户定案，语义与之前**不同**，别按旧含义理解：
     *   旧：只包「插件取流」一段，解码另有一套 `maxOf(本值 × 3, 30_000)`。
     *      于是本值设 10s 时解码仍等 30s（设置形同虚设，真机 21 次卡死全走这条）；
     *      而且两段各自计时，单次尝试实际能等到本值的两倍。
     *   新：一次尝试只有一个 deadline，取流与解码共享（见 AbstractMixSynthesizer
     *      的 attemptBudgetMs）。超时即中止本次，转入重试 / 备用音色。
     *
     * 实际生效值 = max(本值, 3s + 250ms/字)，单次上限 50 秒（整段合计另封顶 60 秒）：
     *   本值是普通段落的口径；长句按字数自动放宽（实测 132 字 17 秒 ≈ 129ms/字），
     *   否则正常的长段会被判死并换兜底音色。
     * 整段预算独立成一条（SEGMENT_BUDGET_CEIL_MS = 60s），不再由本值推出（三档共享），到点整段放弃、空音频跳过。
     *
     * 默认 60s → **20s**：1115 段实测中位 1.4s、P99 5.7s，20s 留足长句与排队余量。
     * 注意：老用户库里已存的值不会被这条默认值覆盖，需在「稳定性」页自己调。
     */
    val requestTimeout = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "requestTimeout",
        initialValue = 20000
    )

    /**
     * 原音色的最大重试次数。
     *
     * 12-08 用户定案：3 → **1**（即原音色总共试 2 次，第 2 次失败就换兜底）。
     * 原来 3 次叠加「兜底也继承同一份预算」，单段最多 6 笔请求，是「等几分钟」的主因。
     * 兜底现在固定只给 1 次（见 AbstractMixSynthesizer 的 standby 分支），不再受此值影响。
     */
    val maxRetryCount = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "maxRetryCount",
        initialValue = 1
    )

    /** 重试时在文本末尾追加的字符（次数 = 当前重试次数），默认空格 */
    val retryAppendText = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "retryAppendText",
        initialValue = " "
    )

    /**
     * 第几次尝试失败后切兜底。
     *
     * 12-08 用户定案：3 → **2**（第 2 次尝试也失败就切兜底）。
     * 代码判据是 `toggleTry <= retries + 1`，retries 从 0 起算 ⇒ 值 2 = 「第 2 次失败后切」。
     */
    val standbyTriggeredRetryIndex = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "standbyTriggeredRetryIndex",
        initialValue = 2
    )

    val maxEmptyAudioRetryCount = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "maxEmptyAudioRetryCount",
        initialValue = 1
    )

    val isSkipSilentText = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "isSkipSilentText",
        initialValue = true
    )

    val isStreamPlayModeEnabled = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "isStreamPlayModeEnabled",
        initialValue = false
    )

    // isExoDecoderEnabled 已删（2026-11-06）：全仓无消费点的死配置；
    // 备份键白名单（BackupRestoreEngine/BackupPayloadFactory）保留该字符串，
    // 旧备份恢复兼容（写入无人读的键无副作用）。

    val isSilenceSkipAudio = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "isSilenceSkipAudio",
        initialValue = false
    )

    /** 段间停顿毫秒数，0=关闭；插入的是直写播放通道的静音PCM，固定墙钟时长，不受语速影响 */
    val segmentPauseMs = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "segmentPauseMs",
        initialValue = 0
    )

    // ========== 句尾静音（12-26 新增，配合语速拉平） ==========
    // 按段尾标点分三档固定墙钟时长（毫秒，0=该档关闭固定）：句末 / 句中逗号类 / 无标点。
    // 由 SilenceRateRestoreAudioProcessor 在 Sonic 之后把段尾连续静音截/补成该时长——
    // 气口不随语速、音色、引擎尾垫长短变化；本地音效/本地 TTS 自动跳过。
    // 默认值必须与 SynthesizerConfig 的兜底值一致。

    /** 句末（。！？…）固定句尾静音，默认 600ms */
    val tailFixedSentenceMs = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "tailFixedSentenceMs",
        initialValue = 600
    )

    /** 句中逗号类（，、；：—）固定句尾静音，默认 320ms */
    val tailFixedClauseMs = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "tailFixedClauseMs",
        initialValue = 320
    )

    /** 无标点（续接/极端情况）固定句尾静音，默认 260ms */
    val tailFixedNoPunctMs = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "tailFixedNoPunctMs",
        initialValue = 260
    )

    /**
     * 播放并发数（原名「预取并发数」，11-30 改名，见 SysTtsConfig 同名字段注释）。
     *
     * ①播放请求内同时请求/解码的句子数；②引擎实例池大小（取 max(本值, 2)）。
     * ⚠️ 不管后台预热——预热并发另有独立实现，与本设置无关。
     *
     * 默认 **3**（12-07 用户定；此前默认 1）。
     * 依据是 11-30 并发 3 的实机实测：40.2 段/分、成功率 97.3%、P90 批耗时 36 s；
     * 默认 1 是为了「最保守、绝不触发服务端限流」而留的，但那是**串行**口径——
     * 用户实际听感是段落之间明显见缝，3 路才是这台机的舒适点。
     * 范围仍 1-8，过高可能触发服务端限流（上限 8 与 `SynthesizerConfig` 同口径）。
     * ⚠️ 本设置**不能删**：删掉后池大小退回兜底 1，长段吞吐立刻掉回串行。
     */
    val prefetchConcurrency = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "prefetchConcurrency",
        initialValue = 3
    )

    // ========== 尾音检测（12-21 新增） ==========
    // 合成音频末尾「戛然而止」（服务端截断）时打回重合成。
    // 判定在 DefaultResultProcessor 里做，算法见 lib-tts 的 AudioTailChecker
    // （移植自 U阅 detectAbruptTail；规则2 已分叉：本仓另要求到下一窗骤降 ≥30dB），
    // 默认参数与 SynthesizerConfig 的兜底值必须一致。

    /**
     * 尾音检测总开关。
     *
     * 默认 **开启**（12-21 用户令）：开启后每笔非流式合成会把整段 PCM 缓冲下来再判尾音，
     * 内存与首次出声都会多一点点开销，换的是「半截音频不落缓存」；用户仍可在「稳定性」页关掉。
     * 开启后对**流式播放模式**与**本地音效**自动跳过（见 DefaultResultProcessor.tailCheckConfigFor）。
     */
    val isTailCheckEnabled = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "isTailCheckEnabled",
        initialValue = true
    )

    /**
     * 尾音不合格后打回重合成的最多次数（0 = 只检测记录、不打回）。
     *
     * 默认 **2**：这个次数**不占**「最大重试次数」的预算（那是网络失败的账），
     * 打回也只是同音色再合成一次、不换备用音色。给 2 次足够避开偶发截断，
     * 又不会让该段一直等下去（每多一次就多等一次合成时长）。
     */
    val tailCheckMaxRetry = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "tailCheckMaxRetry",
        initialValue = 2
    )

    /**
     * 可听门限（dB）：窗电平高出底噪多少算「还能听见」。
     * 调小 → 更容易认定还在出声（打回变多）；调大 → 更容易认定已结束。
     */
    val tailCheckAudibleDb = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "tailCheckAudibleDb",
        initialValue = 5f
    )

    /**
     * 硬切判定阈值（dB）：同时决定两条判据——
     *  · 规则1 的绝对阈值 = -60dBFS - (本值 - 8)；
     *  · 规则2/3 的绝对电平门槛固定不随本值变（-42 / -35 dBFS）；
     *    规则2 另要求到下一窗骤降 ≥30 dB（只判硬切后补静音，不误伤自然衰减收尾）。
     * 调小 → 更严格、打回更多（可能误判正常尾音）；调大 → 更宽松、漏判变多。
     */
    val tailCheckHardCutDb = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "tailCheckHardCutDb",
        initialValue = 8f
    )

    /**
     * 豁免时长（毫秒）：短于该时长的音频不检测。
     * 短句的尾音衰减占总时长比例大，去判「戛然而止」误判率高。
     */
    val tailCheckMinDurationMs = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "tailCheckMinDurationMs",
        initialValue = 200
    )

    // ========== 响度均衡配置 ==========

    /** 响度均衡总开关，默认开启 */
    val isLoudnessEnabled = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "isLoudnessEnabled",
        initialValue = true
    )

    /**
     * 响度均衡目标响度（dBFS，voice-gated active RMS 口径）。
     *
     * 12-06 重建：旧字段 loudnessMaxGain（默认 1.35，即最多 ±2.61dB）已废弃——
     * 那点量程根本盖不住用户真实发音人差异（实测全距 17.7dB），是「开了没效果」的直接原因。
     * 改为直接给「所有发音人要拉到多响」，量程由代码里的 ±10dB 硬限制保证足够。
     *
     * 默认 **-17**（12-07 用户定；12-06 曾临时定 -15）。
     * 两个值都实测过，不是推算：
     *   · **-15 生效后**量手机上的 272 个真实成品：峰值中位 -3.0 dBFS、P90 -0.2 dBFS，
     *     顶到满幅的仅 11 个（4%），软限幅最多只压 2.4 dB（0.92→1.0 量程有限），
     *     听感是轻微软化而非爆音；响度中位 -15.1、标准差 0.98，拉平良好。
     *   · 回到 **-17** 相当于整体再让出 2 dB 峰值余量——用户 12-07 定这个值，
     *     取向是「宁可整体略轻、也不要任何一段逼近满幅」。
     * ⚠️ 与 `SynthesizerConfig.loudnessTargetDb` 的兜底值（-17f）**必须一致**，
     * 两层各拍一个数就会出现「设置页显示 -17、算法层按 -15 算」的错位。
     * 注意：早先「-15 会导致 16 个硬削波」的说法是把已拉平的成品又叠了一次 +2 dB
     * 推算出来的重复计算错误，已作废，勿再引用。
     */
    val loudnessTargetDb = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "loudnessTargetDb",
        initialValue = -17f
    )

    /** 已废弃：旧的最大增益倍数（1.35f），仅为旧备份兼容保留读取，不再参与计算 */
    val loudnessMaxGain = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "loudnessMaxGain",
        initialValue = 1.35f
    )

    // ========== 语速均衡配置（12-06 新增，与响度均衡同架构） ==========

    /**
     * 语速均衡总开关，默认开启。
     *
     * 用户原话：「语速肯定要先像响度一样拉平，再起调整体」。
     * 开启后每个发音人自动测出各自基准语速并拉到 [speedTargetCharsPerSec]，
     * 差异被消除；再用 [speedUserScale] 做整体快慢调节。
     */
    val isSpeedBalanceEnabled = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "isSpeedBalanceEnabled",
        initialValue = true
    )

    /**
     * 语速均衡目标：字/秒（跨度口径：字数 ÷ 首尾跨度时长，含句中真实停顿、扣首尾静音垫）。
     *
     * 12-26 定稿 **4.8**：分母从活跃帧换回跨度（用户拍板换尺子，使停顿习惯不同的音色按实际节奏拉齐），
     * 目标按跨度刻度定为 4.8（≈288 字/分钟；剪映原生跨度约 4.58、本悦读约 4.76、
     * 火山约 4.77，豆包原生约 5.30 偏快）。用户要求「拉平后直接合适、不用再后调全局」：
     * 旧活跃 5.3 实测对应成品跨度中位 4.83，新目标 4.8 与旧成品基本一致（只慢 0.6%），
     * 全局保持默认 1.0 即成品 4.8。可调区间 3~8（代码里夹紧），超出后 Sonic 变速不变调的失真会明显。
     *
     * ⚠️ [initialValue] 只决定新装/清数据后的默认值；已存设备 prefs 里旧活跃刻度下的
     * 任意读数（默认 5.3 或用户手调过的其它值）由 `SpeedTargetSpanMigration` 在首次
     * 升级时一次性改为 4.8（带独立标记只跑一次，之后手调不被覆盖）。
     */
    val speedTargetCharsPerSec = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "speedTargetCharsPerSec",
        initialValue = 4.8f
    )

    /**
     * 语速整体调节（倍率，拉平之后乘这一个），1.0 = 不调。
     *
     * 这是用户要的「再起调整体」：不管拉平给每个发音人多大的增益，
     * 最后都乘同一个数，所以**拉平后的相等关系保持不变**——
     * 全体一起变快/变慢，而不会像旧全局语速那样把差异一起放大。
     */
    val speedUserScale = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "speedUserScale",
        initialValue = 1f
    )

    /**
     * 音量总调节（倍率，拉平之后乘这一个），1.0 = 不调。
     *
     * 与语速的 speedUserScale 完全对称：响度均衡负责「发音人之间一致」，
     * 这根滑杆负责「整体想多大声」。因为所有人乘同一个数，一致性不被破坏。
     *
     * 位置在响度增益**之后**（OutputVolumeAudioProcessor），
     * 放前面会被响度均衡吸收掉（旧「全局音频参数」就是这么失效的）。
     */
    val volumeUserScale = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "volumeUserScale",
        initialValue = 1f
    )

    // ========== 后台保活配置 ==========

    /** 启用进程保活服务 */
    val isKeepAliveEnabled = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "isKeepAliveEnabled",
        initialValue = false
    )

    /** 启用无障碍保活 */
    val isAccessibilityKeepAliveEnabled = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "isAccessibilityKeepAliveEnabled",
        initialValue = false
    )

    /** 启用通知监听保活 */
    val isNotificationKeepAliveEnabled = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "isNotificationKeepAliveEnabled",
        initialValue = false
    )

    /** 启用定时唤醒保活 */
    val isAlarmKeepAliveEnabled = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "isAlarmKeepAliveEnabled",
        initialValue = false
    )

    /** 启用自启动 */
    val isAutoStartEnabled = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "isAutoStartEnabled",
        initialValue = false
    )

    /** 启用网络连接保活（对转发器有用） */
    val isNetworkKeepAliveEnabled = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "isNetworkKeepAliveEnabled",
        initialValue = false
    )

    /** 启用像素保活（1像素悬浮窗） */
    val isPixelKeepAliveEnabled = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "isPixelKeepAliveEnabled",
        initialValue = false
    )

    /** 超重试后自动重启应用 (0=关闭, 1=直接重启, 2=生成空音频后重启) */
    val restartOnMaxRetryMode = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "restartOnMaxRetryMode",
        initialValue = 0
    )

    /** 超时看门狗阈值（秒）：超时日志出现后N秒无新日志则重启APP，0=不重启 */
    val timeoutWatchdogSeconds = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "timeoutWatchdogSeconds",
        initialValue = 20
    )

    /**
     * 日志栏是否显示 DEBUG(D) 级日志（用户 09-13 定稿：默认**关闭**——普通用户不看 D 级，
     * 嫌吵；插件调试时在日志筛选里打开，开一次即持久化。关后 D 级完全不进列表）
     */
    val isDebugLogEnabled = mutableDataSaverStateOf(
        dataSaverInterface = dataSaverPref,
        key = "isDebugLogEnabled",
        initialValue = false
    )
}
