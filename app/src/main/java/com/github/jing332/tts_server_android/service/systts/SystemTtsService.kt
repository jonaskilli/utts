@file:Suppress("DEPRECATION")

package com.github.jing332.tts_server_android.service.systts

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Resources
import android.graphics.Color
import android.media.AudioFormat
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService
import android.speech.tts.Voice
import android.util.Log
import androidx.annotation.StringRes
import androidx.core.app.ServiceCompat.stopForeground
import androidx.core.content.ContextCompat
import com.github.jing332.common.utils.StringUtils
import com.github.jing332.common.utils.limitByDisplayWidth
import com.github.jing332.common.utils.limitDisplayLength
import com.github.jing332.common.utils.limitLength
import com.github.jing332.common.utils.longToast
import com.github.jing332.common.utils.registerGlobalReceiver
import com.github.jing332.common.utils.runOnUI
import com.github.jing332.tts.synthesizer.PreparedParaIndex
import com.github.jing332.tts.synthesizer.SynthesizedAudioCache
import com.github.jing332.common.utils.toParamText
// 11-28：撤「获取成功」行的大小显示后本文件不再用 sizeToReadable，import 一并删掉
// （留着是 unused warning，CI 的 Kotlin 编译会当警告刷屏）
import com.github.jing332.common.utils.startForegroundCompat
import com.github.jing332.common.utils.toHtmlBold
import com.github.jing332.common.LogEntry
import com.github.jing332.common.LogLevel
import cn.hutool.core.date.LocalDateTimeUtil
import java.io.File
import java.io.FileWriter
import java.time.format.DateTimeFormatter
import com.github.jing332.database.dbm
import com.github.jing332.database.entities.systts.AudioParams
import com.github.jing332.database.entities.systts.SystemTtsV2
import com.github.jing332.database.entities.systts.SpeechRuleIds
import com.github.jing332.tts_server_android.service.systts.help.VoiceMarksFile
import com.github.jing332.database.entities.systts.TtsConfigurationDTO
import com.github.jing332.database.entities.systts.source.PluginTtsSource
import com.github.jing332.tts.ConfigType
import com.github.jing332.tts.MixSynthesizer
import com.github.jing332.tts.SynthesizerConfig
import com.github.jing332.tts.error.StreamProcessorError
import com.github.jing332.tts.error.SynthesisError
import com.github.jing332.tts.error.TextProcessorError
import com.github.jing332.tts.synthesizer.RequestPayload
import com.github.jing332.tts.synthesizer.RequestSnapshot
import com.github.jing332.tts.synthesizer.SystemParams
import com.github.jing332.tts.synthesizer.event.ErrorEvent
import com.github.jing332.tts.synthesizer.event.Event
import com.github.jing332.tts.synthesizer.event.IEventDispatcher
import com.github.jing332.tts.synthesizer.event.NormalEvent
import com.github.jing332.tts_server_android.R
import com.github.jing332.tts_server_android.compose.MainActivity
import com.github.jing332.tts_server_android.conf.AppConfig
import com.github.jing332.tts_server_android.conf.SysTtsConfig
import com.github.jing332.tts_server_android.constant.AppConst
import com.github.jing332.tts_server_android.constant.SystemNotificationConst
import com.github.jing332.tts_server_android.service.systts.help.TextProcessor
import com.github.jing332.tts_server_android.SysttsLogger
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.onFailure
import com.github.michaelbull.result.onSuccess
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withContext
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import splitties.init.appCtx
import splitties.systemservices.notificationManager
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlin.jvm.Throws
import kotlin.system.exitProcess

/**
 * 显示名上限——**日志行专用**：20 字，超出截断并补「…」。
 *
 * ⚠️ 与角色行标签框（RoleListScreen 的 TAG_DISPLAY_NAME_MAX_CHARS = 8）**故意不同值、
 * 不共用常量**：原话「日志栏显示名字数不是限 12 吗？这俩不要一样，
 * 那边也可以加省略号」——列表标签是 220dp 窄框里的紧凑标识，硬切 8 字、
 * 不留符号；日志行是整行文本、宽度富余，放到 20 字并允许用「…」提示“还有更多”。
 * 沿革：6 字（09-09 前）→ 12 字（92a99eb）→ 20 字（8eea3e6）→ 12 字（2d92f12）→ 20 字（本次回调）。
 * 别再合并成一个常量，两边容器宽度根本不同。
 */
@Suppress("DEPRECATION")
class SystemTtsService : TextToSpeechService(), IEventDispatcher {
    companion object {
        const val TAG = "SystemTtsService"
        /**
         * 11-13 取消子行标记：与 LogScreen 的 CANCEL_MARKER 必须逐字相同。
         * 服务端在合成被打断时下发这条子行，日志页据此画灰丸「已取消」。
         */
        internal const val CANCEL_CHILD_MARKER = "〖已取消〗"
        /**
         * ===== 11-30 17:5x（16:34 场实核：109 批真合成、U阅 只记账 15 批）=====
         * 「批量预热**已经全部合成完成**、音频已写进 synth-cache，只是收尾时回调
         * 已被调用方关闭」的专用错误码。
         *
         * ## 为什么必须与 -8(ERROR_INVALID_REQUEST) 分开
         * 此前两种语义混用 -8：
         *   · 起跑前/合成途中被播放掐掉 ⇒ 确实什么都没生成（真让路）；
         *   · 全部合成完成、只是回调被关 ⇒ **货其实备好了**。
         * U阅 收到 -8 一律「不计失败、不记账」⇒ 后一种的结果被整批丢弃。
         * 真机 16:34 场：`preload done: ok=3/3` 紧接 `预合成让路` → -8，
         * 100 批让路、101 次失败重提，只 15 批记账；吸顶缓冲 16:42 起假 0，
         * 而播放 87% 命中缓存。修法：完成的那一种回本码，U阅 据此按「已备」记账。
         *
         * ## 为什么用 -100
         * Android 的 `SynthesisCallback.error(int)` 不校验取值、只透传；-100 避开
         * 全部标准常量（-3/-4/-5/-6/-7/-8/-9），不会被别的错误路径误认。
         * ⚠️ 跨仓常量：U阅 `TTSReadAloudService.kt` 的 `TTS_ERROR_PRELOAD_COMPLETED`
         * 必须与本值逐字相同（改一处必须同时改另一处）。
         */
        internal const val TTS_ERROR_PRELOAD_COMPLETED = -100
        // 日志消息中次级信息(声音配置/语速音量/备用)的哨兵色；渲染时在 LogScreen 按主题重映射为次级色
        private const val META_INFO_COLOR = "#FF00FF"
        // 发音人信息专用哨兵色；渲染时在 LogScreen 按主题重映射为雾紫
        private const val VOICE_META_COLOR = "#00FFFF"
        // 角色名小牌哨兵色（10-10 行流定稿）；LogScreen 按主题重映射为靛蓝牌色
        // （10-14 用户令：原灰绿与「成功」丸同族绿撞色，换靛蓝——五候选蓝系里挑定）
        private const val ROLE_CHIP_COLOR = "#0F0F0F"
        // 插件名小牌哨兵色；LogScreen 按主题重映射为灰青牌色
        private const val PLUGIN_CHIP_COLOR = "#0E0E0E"
        // 日志行尾插件名小牌：11-10 二十五改起改走 String.limitByDisplayWidth()（按显示宽度 8 =
        // 中文 4 字 / 英文 8 字母），不再用"码点 4"常量——中英一视同仁会浪费一半宽度，
        // 且会把「剪映（需填变量）」切成怪形状。
        // pluginId→插件名缓存（声音行尾牌用）：运行期不变，负结果也缓存（空串）
        private val pluginNameCache = java.util.concurrent.ConcurrentHashMap<String, String>()
        private val logger = KotlinLogging.logger(TAG)
        private val logFileLock = Any()

        const val ACTION_UPDATE_CONFIG = "tts.update_config"
        const val ACTION_UPDATE_REPLACER = "tts.update_replacer"

        const val ACTION_NOTIFY_CANCEL = "tts.notification.cancel"
        const val ACTION_NOTIFY_KILL_PROCESS = "tts.notification.exit"
        const val NOTIFICATION_CHAN_ID = "system_tts_service"

        const val DEFAULT_VOICE_NAME = "DEFAULT_默认"
        const val PARAM_BGM_ENABLED = "bgm_enabled"
        // 11-14：段落位置（用户令「每个请求音频日志都标 1/5」）。U阅 Bundle 写入，
        // paraIndex 0-based；paraTotal=本章总段数。旧调用方不带 → -1/0，全链跳过。
        const val PARAM_PARA_INDEX = "para_index"
        const val PARAM_PARA_TOTAL = "para_total"

        // 11-21（书章随请求走）：U阅 每笔请求随 Bundle 带书名/章名。空串=没带，
        // 行为与旧版一致（章名继续由朗读规则 JS 定位）；非空时覆盖 JS 结果。
        // 根因：JS 定位失败「沿用上次章名」，多引擎并发下预加载笔串章
        //（真机 17:00:50 实锤 245 章段 66/81 被标 244 章）。
        const val PARAM_BOOK_NAME = "book_name"
        const val PARAM_CHAPTER_TITLE = "chapter_title"
        // ===== 11-30 19:2x（用户 16:34 场「已备好却卡 13 秒」）=====
        // U阅 在**未开「实时更新音频」**时给播放请求带上本参数：允许走「预合成索引快速路径」
        // ——若该段已被预热过（索引里有分析好的音色与缓存键），直接吐缓存音频，
        // 跳过规则/AI。见 [PreparedParaIndex] 与 [tryPlayPreparedDirect]。
        // 开着「实时更新音频」时不带本参数（用户明确要新声，不能拿旧缓存糊弄）。
        const val PARAM_PREFER_PREPARED = "prefer_prepared_audio"

        /**
         * 11-15（任务书-U阅批量提交多段）：一次请求带多段并并行合成。
         *
         * 格式：JSON `{"segments":[{"text":"...","paraIndex":12}, ...]}`，
         * 由调用方放进 request.params（Bundle）。**旧调用方不带此参数时行为完全不变**。
         *
         * 为什么不走「调用方并发提交多笔」：`onSynthesizeText` 开头的破窗会让
         * 新请求取消旧请求，多笔并发必互相掐断——这也是当前合成严格串行的原因之一。
         */
        const val PARAM_BATCH_JSON = "batch_json"

        /**
         * 11-20：单段「后台预加载」标记（value=true）。
         *
         * 语义**只有一条**：这笔请求不参与破窗、不占「正在播放那一笔」的槽位。
         * 产出与日志与普通播放**完全一致**——正常合成、返回真实音频、
         * 请求卡与命中行照常落日志页（用户原话「就当我是正在播放嘛」）。
         *
         * 为什么非要有它：`onSynthesizeText` 开头是强力破窗（新请求 error 掉旧请求），
         * 预加载若完全冒充播放请求，会不停掐断用户正在听的那一段。
         * 只有「别破窗」需要特殊标记，其余一律照常。
         *
         * 与 [PARAM_BATCH_JSON] 的区别：
         *   · batch_json → 批量预热，只回 50ms 静音、只写 UTTS 缓存、**不落日志**；
         *   · 本标记   → 单段预加载，真实音频、**照常落日志**。
         */
        const val PARAM_PRELOAD_ONLY = "preload_only"

        /**
         * 更新配置
         */
        fun notifyUpdateConfig(isOnlyReplacer: Boolean = false) {
            if (isOnlyReplacer)
                AppConst.localBroadcast.sendBroadcast(Intent(ACTION_UPDATE_REPLACER))
            else
                AppConst.localBroadcast.sendBroadcast(Intent(ACTION_UPDATE_CONFIG))
        }
    }

    private val mCurrentLanguage: MutableList<String> = mutableListOf("zho", "CHN", "")


    private val mTextProcessor = TextProcessor()
    private var mTtsManager: MixSynthesizer? = null


    private val mNotificationReceiver: NotificationReceiver by lazy { NotificationReceiver() }
    private val mLocalReceiver: LocalReceiver by lazy { LocalReceiver() }

    private lateinit var mScope: CoroutineScope


    // WIFI 锁
    private val mWifiLock by lazy {
        val wm = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
        wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "tts-server:wifi_lock")
    }

    // 唤醒锁
    private var mWakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        // 11-30 01:0x：复位「已销毁」旗。虽然 onDestroy 之后一般是新实例（默认 false），
        // 但服务实例复用是允许的（stopService 后再 startService 可能走同一个对象），
        // 不复位会让复用的实例永久拒合成——那是比多几行日志严重得多的故障。
        destroyed = false
        updateNotification(getString(R.string.systts_service), "")
        mScope = CoroutineScope(Dispatchers.IO)

        // 降级兜底「继承日志」：朗读规则/插件 console 的 W/E 汇入原因缓冲（幂等）。
        // 必须在 onCreate 挂：规则分析在每轮朗读开头，晚挂会漏掉最早的原因日志
        SysttsLogger.hookConsole()

        registerGlobalReceiver(
            listOf(ACTION_NOTIFY_KILL_PROCESS, ACTION_NOTIFY_CANCEL), mNotificationReceiver
        )

        AppConst.localBroadcast.registerReceiver(
            mLocalReceiver,
            IntentFilter(ACTION_UPDATE_CONFIG).apply {
                addAction(ACTION_UPDATE_REPLACER)
            }
        )

        if (SysTtsConfig.isWakeLockEnabled)
            mWakeLock = (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE,
                "tts-server:wake_lock"
            )

        // 时长与 reNewWakeLock 保持一致：20分钟（原来少乘10倍只有2分钟，播放到2分钟即过期）
        mWakeLock?.acquire(60 * 20 * 1000)
        mWifiLock.acquire()


        initManager()
    }

    private var mReady = CompletableDeferred<Unit>()

    fun initManager() {
        // 11-17 排障插桩（02:07）：00:26:19 朗读中途出现 initManager 重跑（规则实例内存态
        // 被清、书章就绪重复打）。触发路径存疑：onCreate / awaitReady 兜底 / UPDATE_CONFIG
        // 广播三处都可能到达。打一行调用来源（栈第 3 帧），下轮装机日志一锤定音。
        val caller = Thread.currentThread().stackTrace.getOrNull(3)?.let { "${it.className.substringAfterLast('.')}.${it.methodName}" } ?: "?"
        logger.debug { "initialize or load configruation (from=$caller)" }
        mReady = CompletableDeferred()
        mScope.launch {
            // 🚀 核心初始化同步完成（建好合成器并 init），避免首次播放被 awaitReady 阻塞，
            // 恢复 hunyuan 分支级别的即点即播速度。
            mTtsManager = mTtsManager ?: MixSynthesizer.global.apply {
                context.androidContext = appCtx
                context.event = this@SystemTtsService
                context.cfg = SynthesizerConfig(
                    // 修正点：去掉 .value，直接转换为 Long
                    requestTimeout = { SysTtsConfig.requestTimeout.toLong() },
                    maxRetryTimes = { SysTtsConfig.maxRetryCount },
                    retryAppendText = { SysTtsConfig.retryAppendText },
                    toggleTry = { SysTtsConfig.standbyTriggeredRetryIndex },
                    streamPlayEnabled = { SysTtsConfig.isStreamPlayModeEnabled },
                    silenceSkipEnabled = { SysTtsConfig.isSkipSilentAudio },
                    bgmShuffleEnabled = { SysTtsConfig.isBgmShuffleEnabled },
                    restartOnMaxRetryMode = { SysTtsConfig.restartOnMaxRetryMode },
                    audioParams = {
                        AudioParams(
                            speed = SysTtsConfig.audioParamsSpeed,
                            volume = SysTtsConfig.audioParamsVolume,
                            pitch = SysTtsConfig.audioParamsPitch
                        )
                    },
                    loudnessMaxGain = { SysTtsConfig.loudnessMaxGain },
                    segmentPauseMs = { SysTtsConfig.segmentPauseMs },
                    prefetchConcurrency = { SysTtsConfig.prefetchConcurrency }
                )
                textProcessor = mTextProcessor
            }

            mTtsManager!!.init()
            mReady.complete(Unit)

            // 🚀 预热插件引擎（异步、不阻塞首播）：避免首次播放才现场 eval 大体积插件 JS
            preloadPluginEngines()
        }
    }

    /**
     * 等待引擎初始化完成；仅在 mTtsManager 仍为 null（异常兜底）时触发，正常路径不再阻塞首播。
     */
    private suspend fun awaitReady() {
        if (mTtsManager == null) {
            withContext(Dispatchers.IO) { initManager() }
        }
        mReady.await()
    }

    /**
     * 预热所有已启用配置中用到的插件引擎，使其在 TtsPluginEngineManager 缓存中就绪，
     * 从而点击播放时无需再现场解析插件 JS。
     */
    private fun preloadPluginEngines() {
        mScope.launch(Dispatchers.IO) {
            runCatching {
                dbm.systemTtsV2.getAllGroupWithTts()
                    .flatMap { it.list }
                    .filter { it.isEnabled }
                    .mapNotNull { (it.config as? TtsConfigurationDTO)?.source }
                    .filterIsInstance<com.github.jing332.database.entities.systts.source.PluginTtsSource>()
                    .map { it.pluginId }
                    .distinct()
                    .forEach { pluginId ->
                        runCatching {
                            dbm.pluginDao.getByPluginId(pluginId)?.let { plugin ->
                                com.github.jing332.tts.speech.plugin.TtsPluginEngineManager.get(appCtx, plugin)
                            }
                        }.onFailure {
                            logger.warn { "preload plugin engine failed: $pluginId, ${it.message}" }
                        }
                    }
            }.onFailure {
                logger.warn { "preload plugin engines failed: ${it.message}" }
            }
        }
    }

    fun loadReplacer() {
        mTextProcessor.loadReplacer()
    }

    override fun onDestroy() {
        logger.debug { "service destroy" }
        // ===== 11-30 00:3x：先立旗，再取消在飞工作（顺序不能反）=====
        // 置旗最早：之后到达的请求（框架残队列）在 onSynthesizeText 开头就返回，
        // 不会再碰已释放的解码器。真机 23:17:20 起那批 `decoder not init` 就是
        // 「destroy 后仍有请求进来」造成的（详见 [destroyed] 注释）。
        destroyed = true
        // 在飞的**播放笔**补「已取消」收口：否则那张卡永远挂「请求中」
        //（用户 11-15 起反复投诉过这个形态）。此时 currentReqId 就是它的 id。
        runCatching { logCanceled() }
        super.onDestroy()

        // ===== 11-29 04:5x（真机 14 条 `预合成失败：IllegalStateException: decoder not init`）=====
        //
        // ## 现象
        // 03:48:24 服务 destroy → 03:48:33/37/40 仍有三笔旧管线在收尾
        // → 03:48:42 起连续 `decoder not init`（一次 5 条），03:54:43 又一次 9 条，
        // 这些段最终走「使用兜底发音人」（音色被换掉）。
        //
        // ## 根因
        // 下面那行 `mTtsManager?.destroy()` 会 `streamProcessor.destroy()`，
        // 把 `DefaultResultProcessor._decoder` 置 null（并底层 release ExoPlayer）。
        // 但**在飞的合成 Job 没有被取消**：预热笔刻意不占 synthesizerJob 槽位
        // （见 preloadJob 注释），`super.onDestroy()` 也不会取消它们 ⇒
        // 旧 Job 继续跑到 `decode()`，读到 `_decoder == null` ⇒ 抛 decoder not init。
        // 更糟：`decode()` 是 `mDecoder` 的 getter 直接抛，此时 stream 已到手、
        // 音频白下载一遍，还占着插件通道。
        //
        // ## 修法
        // 先把所有在飞 Job 掐掉（播放笔 + 全部预热笔），再 destroy。
        // 取消是协作式的：`cancel()` 后 Job 在下一个挂起点退出，
        // 随后的 destroy 与它互不重叠（协程里对已释放解码器的访问已不可能发生）。
        //
        // ⚠️ 顺序不能反：先 destroy 再 cancel，中间那段窗口里旧 Job 仍会去碰已释放的解码器。
        runCatching { synthesizerJob?.cancel() }
        synthesizerJob = null
        preloadJob?.cancel()
        preloadJob = null
        preloadActiveJobs.forEach { job -> runCatching { job.cancel() } }
        preloadActiveJobs.clear()

        mScope.launch(Dispatchers.Main) {
            mTtsManager?.destroy()
            mTtsManager = null
            logger.debug { "destoryed" }
        }
        unregisterReceiver(mNotificationReceiver)
        AppConst.localBroadcast.unregisterReceiver(mLocalReceiver)

        mWakeLock?.release()
        mWifiLock.release()

        stopForeground(/* removeNotification = */ true)
    }

    override fun onIsLanguageAvailable(lang: String?, country: String?, variant: String?): Int {
        return if (Locale.SIMPLIFIED_CHINESE.isO3Language == lang || Locale.US.isO3Language == lang) {
            if (Locale.SIMPLIFIED_CHINESE.isO3Country == country || Locale.US.isO3Country == country) TextToSpeech.LANG_COUNTRY_AVAILABLE else TextToSpeech.LANG_AVAILABLE
        } else TextToSpeech.LANG_NOT_SUPPORTED
    }

    override fun onGetLanguage(): Array<String> {
        return mCurrentLanguage.toTypedArray()
    }

    override fun onLoadLanguage(lang: String?, country: String?, variant: String?): Int {
        val result = onIsLanguageAvailable(lang, country, variant)
        mCurrentLanguage.clear()
        mCurrentLanguage.addAll(
            mutableListOf(
                lang.toString(),
                country.toString(),
                variant.toString()
            )
        )

        return result
    }

    override fun onGetDefaultVoiceNameFor(
        lang: String?,
        country: String?,
        variant: String?,
    ): String {
        return DEFAULT_VOICE_NAME
    }


    override fun onGetVoices(): MutableList<Voice> {
        val list =
            mutableListOf(Voice(DEFAULT_VOICE_NAME, Locale.getDefault(), 0, 0, true, emptySet()))

        dbm.systemTtsV2.getAllGroupWithTts().forEach { groups ->
            groups.list.forEach { it ->
                if (it.config is TtsConfigurationDTO) {
                    val tts = (it.config as TtsConfigurationDTO).source

                    list.add(
                        Voice(
                            /* name = */ "${it.displayName}_${it.id}",
                            /* locale = */ Locale.forLanguageTag(tts.locale),
                            /* quality = */ 0,
                            /* latency = */ 0,
                            /* requiresNetworkConnection = */true,
                            /* features = */mutableSetOf<String>().apply {
                                add(it.order.toString())
                                add(it.id.toString())
                            }
                        )
                    )
                }

            }
        }

        return list
    }

    override fun onIsValidVoiceName(voiceName: String?): Int {
        val isDefault = voiceName == DEFAULT_VOICE_NAME
        if (isDefault) return TextToSpeech.SUCCESS

        val index =
            dbm.systemTtsV2.all.indexOfFirst { "${it.displayName}_${it.id}" == voiceName }

        return if (index == -1) TextToSpeech.ERROR else TextToSpeech.SUCCESS
    }

    override fun onStop() {
        if (synthesizerJob?.isActive == true) {
            logCanceled()
            synthesizerJob?.cancel()
        }
        synthesizerJob = null
        updateNotification(getString(R.string.systts_state_idle), "")
    }

    private lateinit var mCurrentText: String
    private var synthesizerJob: Job? = null
    // 11-13：在途请求的实例 id（取消时用它把「已取消」标回对应请求行）。
    // 由 normalEvent 在请求行落盘时登记，合成结束时清空。
    internal var currentReqId: String = ""

    /**
     * 22:5x：**最近一次播放请求的章名**（预加载请求不改它）。
     *
     * 用途：判断一笔预加载卡是不是「跨章备货卡」——跨章的那些会在播放本章时
     * 插进日志流、把吸顶章节带跑（用户实报「正在播放第4章，顶上却显示第5章」）。
     * 与 currentReqChapter 分开：那个在成功行落地后会被清空（服务在途登记用），
     * 而这里要的是「播放章是谁」这个**长期事实**。
     */
    private var lastPlayChapter: String = ""
    // 同上：取消子行要用**被打断那一笔**自己的书章。破窗点处 MDC 已被上一笔的
    // finally 清空（见 normalEvent 的 finally），所以必须在这里另存一份。
    private var currentReqBook: String = ""
    private var currentReqChapter: String = ""

    // ===== 11-30 18:4x（用户实拍「卡片一直挂请求中」，16:41:45 场实锤）=====
    // **正在播放的那一笔**自己的实例 id（预加载请求永不写这三个字段）。
    //
    // ## 为什么 currentReqId 不够（真机 16:41:56 两层错挂）
    // currentReqId 是「最后一条请求行」的 id，会被**后一笔预热请求覆盖**：
    //   16:41:45.200 播放笔 r2e2y3a4kw9yl 被掐（U阅 侧 -3 重试）
    //   16:41:50.009 预热卡 r1c6o0gc86247 记了一次请求行 ⇒ currentReqId 变成它
    //   16:41:56.077 logCanceled() 把「已取消」挂到了 **预热卡** 上
    //   而那张预热卡 16:41:59 还真的成功了 ⇒ 同卡既「已取消」又「成功」
    // 真正的播放笔因此**永远没有收口行**，卡片停在「请求中」。
    // 修法：播放笔自己的 id 单独存、单独清，logCanceled 优先用它。
    private var playbackReqId: String = ""
    private var playbackReqBook: String = ""
    private var playbackReqChapter: String = ""
    private var mNotificationJob: Job? = null


    /**
     * 11-16：当前在跑的**后台预热批次** Job（路 C 的备货请求）。
     *
     * 为什么需要单独一个句柄：预热刻意不写进 [synthesizerJob]（那是「用户正在听的
     * 那一笔」的登记位，被预热占掉后播放请求就破不到它，会两笔同跑）。
     * 代价是 [onStop] 的破窗取消不到预热 —— 而预热又整段持有合成器 mutex，
     * 于是它一跑十几秒、用户点播放就得排队干等（真机实测堵了 9.6 秒）。
     * 所以播放请求冒头时，除了常规破窗，还要在这里把预热掐掉：**播放优先，预热让路**。
     * 被掐掉的批次只是没备上货，那些段后续仍由播放请求现场合成，功能上无损失。
     */
    // 11-29 15:2x：加 @Volatile —— 预热笔不再 join，句柄的「写」在 onSynthesizeText 线程、
    // 「清」在 Job 完成回调线程、「读/取消」在播放笔线程，三处跨线程。
    // 不加的话播放笔可能读到旧引用（掐不到刚登记的那一笔），或清空时读到 null 又覆盖回来。
    @Volatile
    private var preloadJob: Job? = null

    /**
     * ===== 11-29：**所有**在飞的预热 Job（用于播放优先全掐）=====
     *
     * [preloadJob] 是单变量句柄，只够记「最后一笔」预热。11-29 起预热可并发 2 笔，
     * 单句柄必然漏掐——写 A 时覆盖 B、播放来时只 cancel 到最近那一个，
     * 另一笔继续占着插件，播放仍要排队，「播放优先」这条 11-16 定案就被削弱了。
     *
     * 用并发集合：登记/摘除都在合成协程里，可能多线程同时操作。
     * 摘除放 finally（见下方 `if (isPreloadRequest)` 分支），保证异常/取消也摘干净，
     * 否则集合只涨不落，播放每次冒头都要 cancel 一堆已结束的 Job（无害但脏）。
     */
    private val preloadActiveJobs: MutableSet<Job> =
        java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * ===== 11-30 00:3x（用户实报停止朗读后满屏失败卡）=====
     *
     * 服务已销毁。销毁后**框架残队列里的请求一律不再合成**，直接回 -8 收口。
     *
     * ## 为什么必须有这道闸（真机 23:17:20 场实锤）
     * 用户停止朗读 → `onDestroy` 释放解码器 → 之后仍有十几笔预热/播放请求
     * 被框架派发到**同一个已销毁的实例**：解码器已 null ⇒
     * 全线 `IllegalStateException：decoder not init`，一张卡上先出
     * 「获取成功」再出「预合成失败」，用户看到的就是「都显示失败了，上面还能挂成功」。
     *
     * ## 为什么是 -8（ERROR_INVALID_REQUEST）
     * U阅 的 onError 已把 -8 识别为「让路，不计失败」（preloadYieldIds），
     * 不会触发重试；用 -3 会被记成失败并重提，正好又造一批噪声。
     *
     * ⚠️ 只置位不清零：服务重建会走新实例（destroyed 默认 false）。
     */
    @Volatile
    private var destroyed = false

    // 🛠️ 记住上一个 callback，解决系统队列死锁
    private var lastTtsCallback: android.speech.tts.SynthesisCallback? = null


    /**
     * 解析批量段列表（2026-11-15，任务书-U阅批量提交多段）。
     *
     * 入参形如 `{"segments":[{"text":"...","paraIndex":12}, ...]}`。
     *
     * ## 失败策略：一律返回 null（回落到单段路径）
     *
     * 批量是**优化**而不是功能前提。JSON 坏了、字段缺了、只有一个段——
     * 都当「没传批量」处理，用 request.charSequenceText 的单段路径正常合成。
     * 绝不因为批量格式问题让用户听不到声音（宁可没提速，也不能不出声）。
     *
     * ## 为什么单段也返回 null
     *
     * 只有 1 段时批量路径与单段路径等价，但单段路径经过真机长期验证（破窗/重试/
     * 静音占位/段落标记全部覆盖）。能走老路就走老路，减少回归面。
     */
    private fun parseBatchSegments(
        json: String?,
    ): List<com.github.jing332.tts.synthesizer.BatchSegment>? {
        if (json.isNullOrBlank()) return null
        val root = runCatching { org.json.JSONObject(json) }.getOrNull() ?: return null
        val arr = root.optJSONArray("segments") ?: return null
        // 11-16 用户令：预热改为「一次只备 1 段、成功再下一段」（串行链）。
        // 原来这里 `<= 1` 直接返回 null ⇒ 单段批次被当成普通播放请求，
        // 走 produceSegments 现场出音频、**不写合成缓存**——预热等于白做。
        // 现在允许 1 段进预热路径（只有 0 段才算无效）。
        if (arr.length() < 1) return null
        val list = ArrayList<com.github.jing332.tts.synthesizer.BatchSegment>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: return null
            val text = item.optString("text", "")
            if (text.isBlank()) return null
            val paraIndex = item.optInt("paraIndex", -1)
            list.add(
                com.github.jing332.tts.synthesizer.BatchSegment(text = text, paraIndex = paraIndex)
            )
        }
        return list.takeIf { it.isNotEmpty() }
    }

    private fun getConfigIdFromVoiceName(voiceName: String): Result<Long?, Unit> {
        if (voiceName.isNotBlank()) {
            val voiceSplitList = voiceName.split("_")
            if (voiceSplitList.isEmpty()) {
                return Err(Unit)
            } else {
                voiceSplitList.getOrNull(voiceSplitList.size - 1)?.let { idStr ->
                    return Ok(idStr.toLongOrNull())
                }
            }
        }
        return Ok(null)
    }

    override fun onSynthesizeText(
        request: SynthesisRequest,
        callback: android.speech.tts.SynthesisCallback,
    ) {
        val text = request.charSequenceText.toString().trim()
        if (text.isBlank()) {
            logger.debug { "Skip empty text request" }
            callback.start(16000, AudioFormat.ENCODING_PCM_16BIT, 1)
            callback.done()
            return
        }

        // ===== 11-30 00:3x：服务已销毁 ⇒ 一律不再合成 =====
        //
        // 框架残队列会在 onDestroy 之后继续把请求派发到同一个实例，此时
        // ResultProcessor 的解码器已被释放 ⇒ 每笔都抛 `decoder not init`，
        // 一张卡上「获取成功 / 预合成失败」并存（用户实报的乱象根源）。
        // 这里最早返回（早于任何日志与 MDC），不留卡、不留行、不碰解码器。
        // 用 -8：U阅 识别为「让路、不计失败」，不会重试再刷一轮。
        // 详见 [destroyed] 注释。
        if (destroyed) {
            logger.debug { "service destroyed, drop request (preload=${request.params.getBoolean(PARAM_PRELOAD_ONLY, false)})" }
            callback.error(TextToSpeech.ERROR_INVALID_REQUEST)
            callback.done()
            return
        }

        // 11-15（路 C）：预热请求**不参与破窗**。
        // 破窗的语义是「用户点了新的要听内容，把旧的废话掐掉」；而预热是后台备货，
        // 它冒头时掐掉正在播放的请求，用户听到的就是「莫名其妙断了」。
        // 所以预热请求既不取消别人，也不占用 lastTtsCallback / synthesizerJob
        // （那两个是「当前正在播的那一笔」的登记位，被预热占了之后，
        //  下一次真正的播放请求就破不到它、会两笔同时在跑）。
        // 判据用**解析后**的结果，不用「JSON 非空」：只有 1 段时 parseBatchSegments
        // 会回落 null（走单段路径），若这里仍按「非空=预热」判断，就会出现
        // 「跳过了破窗却走了单段路径」的不一致状态。
        val preloadBatch = parseBatchSegments(request.params.getString(PARAM_BATCH_JSON))
        // 11-20：单段预加载（带 preload_only）也算「预加载」——不进破窗、不占播放槽位、
        // 不落日志页；但因为它 batchSegments 为 null，合成会走正常单段路径、出真实音频。
        val preloadOnly = request.params.getBoolean(PARAM_PRELOAD_ONLY, false)
        val isPreloadRequest = preloadBatch != null || preloadOnly

        if (!isPreloadRequest) {
            // 🛠️ 强力破窗：新请求冒头时强制注销旧任务，解决阅读APP重新点击播放没反应
            // 11-13：破窗掉的上一笔是「被新请求打断」，标「已取消」而不是失败——
            // 用户连点跳段时同一段会出现多条请求行，只有最后一条有结果，
            // 前几条此前是无结果的裸行，看着像卡了。标灰丸后一眼分清。
            if (lastTtsCallback != null && synthesizerJob?.isActive == true) {
                logCanceled()
            }
            onStop()
            lastTtsCallback?.runCatching { error(TextToSpeech.ERROR_SYNTHESIS); done() }
            lastTtsCallback = callback
            // 11-16（播放优先预热让路）：**掐掉正在跑的后台预热批次**。
            //
            // 为什么必须掐：SystemTtsService 的合成走 MixSynthesizer.synthesize()，
            // 它整段都持有 mutex；预热批次在锁内一跑就是十几秒（4 段 × 2 并发）。
            // 用户此时点播放，新请求只能排在 mutex 上干等——真机实测
            // 「preloadSegments 01:26:47.492 → preload done 01:26:57.036」，
            // 而用户那一段的 onSynthesizeStart 直到 01:26:57.041 才开始，
            // 中间 9.6 秒完全没声音。这不是「日志顺序乱」，是**播放被预热堵住了**。
            //
            // 而且预热 Job 刻意不占 synthesizerJob 槽位（见下方注释），
            // 所以上面的 onStop() 破窗取消不到它 —— 必须在这里单独掐。
            //
            // ===== 11-29：预热可并发 N 笔，必须**全部**掐掉 =====
            //
            // 11-29 起预热走独立车道、最多 2 笔同时在飞（见 MixSynthesizer.preloadLane）。
            // 旧写法只记一个 preloadJob 句柄、只 cancel 一次，于是：
            //   预热笔A 在跑 → 记 preloadJob=A
            //   预热笔B 在跑 → preloadJob 被覆盖成 B（A 的句柄丢了！）
            //   用户点播放 → 只 cancel 到 B，**A 继续跑**
            // ⇒ 播放仍要排在 A 后面，「播放优先」被削弱。
            // 这正是 11-16 那条定案（真机 9.6 秒没声音）要防的事，不能因并发回退。
            //
            // 改为「登记所有在飞的预热 Job，播放来了全掐」。
            //
            // ===== 11-29 16:5x：全掐改「按段掐」（真机 15:31–15:41 实测后改版）=====
            //
            // ===== 11-29 19:1x（方案 A）：掐批信号灯整组退役 =====
            // 曾写 lastPlaybackArrivalMs 供预热段避让；方案 A 改为预热段对播放锁
            // 原地等待（AbstractMixSynthesizer.preloadSegments），本处不再写信号灯。
            // ⚠️ 同时**删掉 preloadJob?.cancel()**：它是漏改的最后一只手——按段掐
            // 时代只取消「最近登记的那一笔」预热批（单段预热必中），播放笔一到达
            // 就把正在排队的单段预热整笔取消（18:50 场 17 条 -8 让路收口的来源）。
            // 等待语义下不需要取消；真正的全停仍走 onStop/destroy 的
            // preloadActiveJobs 清理。
        } else {
            // 预热不打断播放，但仍要保证服务处于前台可运行状态
            reNewWakeLock()
            startForegroundService()
        }

        // 预热不碰通知/当前文本：那两个是「用户正在听的那一段」的展示位，
        // 被后台备货改写后，通知栏会显示成一段用户根本没在听的内容。
        if (!isPreloadRequest) {
            mNotificationJob?.cancel()
            mCurrentText = text
            updateNotification(getString(R.string.systts_state_synthesizing), text)
        }

        // ===== 11-30 19:2x：预合成索引快速路径（见 PARAM_PREFER_PREPARED）=====
        // 位置放在「破窗/前台」之后、真正开合成之前：
        //   · 破窗语义照旧（新播放请求仍会掐上一笔）；
        //   · 命中索引+缓存 ⇒ 直接把 PCM 吐给框架，不跑规则、不占合成器、不排队。
        if (!isPreloadRequest && request.params.getBoolean(PARAM_PREFER_PREPARED, false)) {
            val book = request.params.getString(PARAM_BOOK_NAME) ?: ""
            val chapter = request.params.getString(PARAM_CHAPTER_TITLE) ?: ""
            val para = request.params.getInt(PARAM_PARA_INDEX, -1)
            if (para >= 0 && tryPlayPreparedDirect(book, chapter, para, text, callback)) {
                // ===== 12-01 02:1x（用户令）：删除「命中预合成索引」这条日志 =====
                //
                // 用户截图实拍：这张卡正文只有一句「命中预合成索引：直接输出已备音频
                // （跳过规则分析与合成）」，夹在一堆预热卡中间，读起来纯噪音。
                // 用户原话：「删除此条日志」。
                //
                // ## 这与 11-30 那次决定的冲突，必须如实记录（别以后又当成 bug 改回去）
                // 11-30 23:5x 为了治「85 段命中 ⇒ 一张卡都没有 ⇒ 段号连不上」，
                // 在这里补了一张卡。现在删掉 ⇒ **那 43 类段不再出卡**，段号会重新出现
                // 「跳号」（中间有些段没有卡）。这是用户 11-22 就定过的口径：
                // 「已经加载过的段不需要显示，因为播放时直接走缓存，日志区域不需要有动静」。
                // 结论：**命中就该静默**，段号的连续性交给预热卡（`isPreload` 那批）
                // 和吸顶进度行体现，不再靠给命中段塞卡来凑数。
                //
                // 保留一条 DEBUG（`播放快速路径：命中…`，见 tryPlayPreparedDirect 末尾）：
                // 排障时仍能在 debug.log 里核对命中率，只是不再进日志页、不再出卡。
                return
            }
        }

        val enabledBgm = request.params.getBoolean(PARAM_BGM_ENABLED, true)
        mTtsManager?.context?.cfg?.bgmEnabled = { enabledBgm }

        // 11-16（串值修复）：段落位置 + 批量段列表打包成**本笔请求的不可变快照**。
        //
        // 为什么必须打包：这三项此前是 SystemTtsService 的 @Volatile 成员变量，
        // 在 onSynthesizeText 里赋值、在 `mScope.launch` 起的合成协程里**异步读**。
        // 预热请求与播放请求几乎同时进入时，后一笔直接覆盖前一筆，协程读到的是别人的值。
        // 真机实证（11-16 01:26:47.494 同一毫秒两笔请求）：两笔的 paraTotal 一个 105、
        // 一个为空，随后又都变成 647。最坏后果已经能推演出来——播放请求读到预热的
        // batch 值就会只回 50ms 静音、不输出真实音频（漏读），预热读到 null 则退化成
        // 单段合成（白烧一次 API）。打包后每个协程只认自己那份，与谁并发都互不影响。
        val reqSnapshot = RequestSnapshot(
            paraIndex = request.params.getInt(PARAM_PARA_INDEX, -1),
            paraTotal = request.params.getInt(PARAM_PARA_TOTAL, 0),
            batchSegments = preloadBatch,
            preloadOnly = preloadOnly,
            // 11-21（书章随请求走）：随本笔快照定格，与 paraIndex 同一并发安全口径
            reqBookName = request.params.getString(PARAM_BOOK_NAME) ?: "",
            reqChapterTitle = request.params.getString(PARAM_CHAPTER_TITLE) ?: "",
        )

        runBlocking {
            var cfgId: Long? = getConfigIdFromVoiceName(request.voiceName ?: "").onFailure {
                longToast(R.string.voice_name_bad_format)
                callback.error(TextToSpeech.ERROR_INVALID_REQUEST)
                callback.done()
                return@runBlocking
            }.value

            val exceptionHandler = CoroutineExceptionHandler { _, e ->
                // 11-14（④ 落盘配套）：这里是协程未捕获异常的兜底（真实崩溃级）。
                // 以前只 Log.e → 只进 logcat，进程一死证据全丢。
                // 走 logE → logger.error → logback 落盘，带完整栈。
                // ⚠️ 取消异常也会投递到 handler（父 Job 被 cancel 时），
                // 同样要排除，否则跳段会刷满"崩溃"日志。
                val isCancel = e is kotlinx.coroutines.CancellationException
                if (isCancel) {
                    Log.d(TAG, "Synthesize job cancelled: ${e.message}")
                } else {
                    logE("Synthesize Crash Caught: ${e.javaClass.simpleName}: ${e.message}", e)
                }
                // 11-16：预热批次被播放请求掐掉是设计内行为（播放优先），不报错。
                // 与下面 catch 分支同一口径——两处都补，否则取消仍可能从这里漏一次 -3。
                if (!(isCancel && isPreloadRequest)) {
                    callback.error(TextToSpeech.ERROR_SYNTHESIS)
                } else {
                    // ===== 11-29 18:3x：被掐预热批收口改回 ERROR_INVALID_REQUEST(-8) =====
                    //
                    // 旧写法「不 error 只 done」在 Android 框架层的表现：客户端
                    // synthesizeToFile 收到 done 却没拿到完整音频 ⇒ onError(-3)。
                    // 真机 18:02:25.875 实锤：U阅收到 -3 走「失败重试」记账，
                    // 而被掐根本不是失败——与 11-21 撤 -3 的初衷相反。
                    // 改回 -8：U阅 onError 分支已识别 ERROR_INVALID_REQUEST 为「让路，
                    // 不计失败」（preloadYieldIds），语义精确对上。
                    callback.error(TextToSpeech.ERROR_INVALID_REQUEST)
                    // ===== 11-22 14:4x：预热卡放出后必须补收口行 =====
                    //
                    // 背景：11-22 把预热卡放回日志页（dispatch 开头口径变更），
                    // 每张卡由「请求音频」主行开卡、靠成功子行收口。
                    // 但预热被播放掐掉这条路径**既不 error 也不打成功行**
                    // （上面 if 明确跳过 error，只为不让 U阅 判失败重试），
                    // 于是日志页那张卡永远挂在「请求中」——
                    // 正是用户 11-15 反复投诉过的那个毛病，放出卡片后会重新出现。
                    //
                    // ⚠️ 必须用 logS 而不是 logW：此时 MDC 已在 finally 里清掉，
                    // logW/logI 走 logger 取 MDC 会得到空书章+空 reqId ⇒ 这行变成
                    // 挂不回任何卡片的孤立裸行，收口等于没做。
                    // logS 的书章/reqId 由调用方显式传入（事件自带 request），才是可靠来源。
                    runCatching {
                        // ===== 11-30 00:4x（用户：「让路写的太长，这卡没必要显示在主日志」）=====
                        // 让路 = 该段根本没备上，是「什么都没发生」，不该在主日志留痕。
                        // 而且这里用的是**共享的 currentReqId**，它已被后一笔请求覆盖
                        // ⇒ 收口行挂到别人的卡上（真机 23:17:20 场：5 条让路假成功
                        // 挂在一张**播放卡**上，用户看到「上面还能挂成功」）。
                        // 改为只进工程 DEBUG 日志：可排查，不干扰主日志。
                        // 卡片侧不会因此挂「请求中」——预热事件整体不落主日志（见 normalEvent）。
                        logger.debug { "预合成让路（播放优先，该段留给播放现场合成）" }
                    }
                }
                callback.done()
            }

            // 11-15（路 C）：预热请求**不许挤占播放**。
            // synthesize() 内部有 mutex，预热一旦拿到锁，用户点播放就得等它跑完
            // （5 段并行约 10s，体感就是「点了没反应」）。所以忙时直接跳过本轮预热。
            // 判据用「当前是否已有合成在进行」，不是严格同步的锁，但对预热这种
            // 纯优化请求来说，「偶尔白跳一次」远好于「阻塞用户点播」。
            //
            // 11-21 15:5x（用户终裁「播放即掐」）：判据扩到**单段 preload_only**——
            // 单链线性补货后备货密度高了（每 1.5~2.5s 一笔），播放请求到达时
            // 撞上在途备货笔的概率大增，播放开头等 2~3s 的抖动会频繁。跳过分支
            // 覆盖两类预加载请求：合成器正忙（在途播放或备货笔在跑）就立刻让位。
            //
            // ===== 11-29 18:3x（真机 18:00–18:06 实测后）：本判据【退役】=====
            //
            // ## 数据
            // 连续播放下播放笔持 mutex 8.7s/笔（含规则AI+插件），而 U阅 播放提交间隔
            // P50=4.64s ⇒ 播放期 mutex 几乎全程被持有 ⇒ 本判据恒真 ⇒
            // 单段预热 100% 让路（本场 9 条「让路——播放优先」收口行、
            // U阅 4 笔 preloadOneSegment 全 false）。预热供给归零、缓冲恒 0，
            // 42 段全部现场合成（衔接 P50=3.8s）——用户报「没有并发了」。
            //
            // ## 为什么现在可以撤（前提三条全部成立）
            //   1. 预热笔（单段与批）走 AbstractMixSynthesizer 的 preloadLane，
            //      **不碰播放 mutex**——它根本不会挡播放（这是 11-29 分车道定案）；
            //   2. 播放优先已由「方案 A 等待」保证：预热段对播放锁原地等待
            //      （见本文件播放到达分支 + AbstractMixSynthesizer.preloadSegments）；
            //   3. 破窗只取消 synthesizerJob（播放槽），预热不占。
            // 本判据是「预热占 mutex」时代的产物，如今只剩杀供给的副作用。
            //
            // ## 历史价值（保留备查）
            //   · 「绝不回静音/44B 空壳谎报」的教训 → 已内化为 U阅侧空壳判据；
            //   · 「让路≠失败，回 ERROR_INVALID_REQUEST」→ U阅 preloadYieldIds 识别；
            //   · 11-28「不建卡不落盘」口径 → 撤判据后让路事件归零，自然不出现。
            // 回退办法：从 git 历史还原本分支（判据 + Log.d + error(-8) + done）。

            // 11-15：预热请求的 Job **不写进 synthesizerJob**——那个槽位是「当前正在
            // 播放的那一笔」的登记位。被预热占掉后，下一次真正的播放请求破窗时就
            // 取消不到它，会出现两笔同时在跑（还会把播放的 callback 登记挤掉）。
            //
            // 11-16 修正：以前是「先赋值再在协程内还原」，中间有一段预热占位的窗口。
            // 现在干脆不赋值——预热只记 [preloadJob]，synthesizerJob 一律留给播放。
            val newJob = mScope.launch(exceptionHandler) {
                var isAudioOutputted = false
                // 11-30 11:4x（真机 11:15 场实锤）：预热笔**合成已成功、音频已写进缓存**，
                // 但收尾时回调被调用方关掉（CallbackClosedException）或服务已 destroy，
                // 这类异常此前仍走 error(-3) ⇒ U阅 判「失败」→ 外层重提 → 同一段被真合成
                // 2~3 次（用户截图 11:15:01/08/16 三张 330KB 同段卡）。这里单独立旗，
                // 让收口改走 -8（让路语义，U阅 不计失败）。
                var benignPreloadEnd = false
                // ===== 11-30 17:5x（16:34 场：109 批真合成只记账 15 批）=====
                // 「本笔是批量预热，且**整批合成已完成**，只是收尾回调被关」。
                // 批量路径里 onSynthesizeAvailable 只会在 preloadSegments **全部跑完之后**
                // 写那 50ms 静音占位 ⇒ 此处抛 CallbackClosedException 时缓存里一定有货，
                // 必须回 TTS_ERROR_PRELOAD_COMPLETED 让 U阅 记账，不能混进 -8 让路。
                var preloadBatchCompleted = false
                // ===== 12-01 04:2x：批量预热产出数接收槽（从回调对象提升到协程作用域）=====
                // 声明在 newJob 协程体里而不是匿名回调内：收尾分流块（下方 if/else 链）
                // 与 synthesize 调用不在同一表达式作用域，只有提到这里才两头可见。
                // 写入仍由每笔请求**现场创建的回调对象**完成（见下方 object 表达式），
                // 同一协程内写读，归属正确、3 路预热并发互不串值。
                // 初始 -1/-1 = 本笔不是批量预热、或信号未到 ⇒ 收尾一律按「未整批产出」
                // 走 -8 让路（宁重提不假账；播放笔/单段预热笔本就不走 -100 分支）。
                var batchCollected = -1
                var batchTotal = -1
                // 11-28：本笔协程自己的 Job。写音频的存活判据必须看它，不能看
                // synthesizerJob——预热笔刻意不占那个槽位（见 writeToCallBack 头注释）。
                // 用 currentCoroutineContext() 而不是 newJob：lambda 内引用不到正在定义的变量。
                // 写法与 TtsPluginEngineV2 第 80 行同源。
                val selfJob = kotlinx.coroutines.currentCoroutineContext()[Job]
                try {
                    // 确保引擎初始化完成后再合成，避免首次播放等待异步预热
                    awaitReady()
                    // 🛠️ 增加 350 秒总保护（>请求超时上限300秒，给朗读规则处理与重试留足余量）
                    withTimeoutOrNull(350000L) {
                        mTtsManager?.synthesize(
                            params = SystemParams(
                            text = request.charSequenceText.toString(),
                            requestTimeout = SysTtsConfig.requestTimeout.toLong()
                        ),
                            forceConfigId = cfgId,
                            // 11-16：段落位置与批量段列表取自**本笔请求自己的快照**
                            //（reqSnapshot 在上面的 onSynthesizeText 栈帧里构造，同一时刻
                            //  不可能被别的请求改写）——这是并发串值的根治点。
                            paraIndex = reqSnapshot.paraIndex,
                            paraTotal = reqSnapshot.paraTotal,
                            batchSegments = reqSnapshot.batchSegments,
                            // 11-21 14:5x（用户终裁「理想效果=备货卡也显示，全按正文
                            // 顺序 100% 不串」）：撤回 14:4x「备货不落页」口径——预加载
                            // 的请求卡/命中行照常落页，**顺序由渲染层排序保证**
                            //（0eb26471「书→章→段」排序 + SysttsLogger 段号上下文补齐
                            // console 行），不再靠藏卡。isPreload 标记保留：吸顶跟随/
                            // 朗读匹配仍跳过备货卡（那两个是「当前听到哪」的指示器，
                            // 被备货卡带跑是另一类串位）。失败照旧红行。
                            isPreload = reqSnapshot.isPreload,
                            // 11-21（书章随请求走）：请求级书章透传给合成器，
                            // 非空时覆盖规则 JS 的章名（防预加载笔串章）
                            bookName = reqSnapshot.reqBookName,
                            chapterTitle = reqSnapshot.reqChapterTitle,
                            emitHitLog = true,
                            callback = object :
                                com.github.jing332.tts.synthesizer.SynthesisCallback {
                                override fun onPreloadBatchOutcome(collected: Int, total: Int) {
                                    // ===== 12-01 04:2x：写入上方协程作用域的接收槽 =====
                                    // 合成器在 preloadSegments 跑完后回调一次（见
                                    // SynthesisCallback.onPreloadBatchOutcome 注释）。
                                    batchCollected = collected
                                    batchTotal = total
                                }

                                override fun onSynthesizeStart(sampleRate: Int) {
                                    callback.start(
                                        /* sampleRateInHz = */ sampleRate,
                                        /* audioFormat = */ AudioFormat.ENCODING_PCM_16BIT,
                                        /* channelCount = */ 1
                                    )
                                }

                                override fun onSynthesizeAvailable(audio: ByteArray) {
                                    isAudioOutputted = true
                                    // 11-28：传本笔自己的 Job。预热笔不占 synthesizerJob，
                                    // 旧判据会在预热时恒假 ⇒ 一个字节都不写 ⇒ 44B 空壳。
                                    writeToCallBack(callback, audio, selfJob)
                                }

                            }
                        )
                    }?.onSuccess {
                        // 如果插件“跳过”了重试且没给音频，向系统报错
                        if (!isAudioOutputted) {
                            callback.error(TextToSpeech.ERROR_NETWORK_TIMEOUT)
                        }
                    }?.onFailure {
                        handleSynthesisError(it, callback)
                    } ?: run {
                        // ===== 12-01 22:5x（修③·补回执）：350s 总超时返回 null 时的兜底 =====
                        //
                        // ## 为什么必须补（12-01 11:22–13:57 场实证）
                        // `withTimeoutOrNull(350000L)?.onSuccess{}?.onFailure{}` 是**链式安全调用**：
                        // 超时返回 null 时两个分支**一起短路**，于是既不 error 也不 done 以外的
                        // 任何收口——客户端（U阅）收不到任何回执，只能等自己的 120s 上限超时。
                        // 本场实证：7 笔批（13:44:59.391 1/3、13:44:59.530 0/4、13:45:00.182 0/3、
                        // 13:46:39.932 0/4、13:46:39.935 1/3、13:46:41.503 0/3、13:46:41.513 1/3）
                        // 走完全静默；U阅 侧对应 9 条「批量预加载超时：…等了 120000ms」，
                        // 取证与重提都被拖到 2 分钟——而这 7 笔里 5 笔本来就是 0 产出。
                        //
                        // ## 口径与既有分流一致
                        // · 预热批（isPreloadRequest）：回 -8 让路，U阅 重提（已备段查缓存秒回）；
                        // · 播放笔：回 ERROR_NETWORK_TIMEOUT（与上面 onSuccess 里「没给音频」同码，
                        //   客户端按失败重试，语义正确）。
                        // ⚠️ 350s 是「总保护」，正常单笔 30s 内结束，走到这里必是异常滞留。
                        runCatching {
                            logger.warn {
                                "合成总超时（350s 无结果）⇒ 补回执：" +
                                    "${if (isPreloadRequest) "-8 让路" else "-6 网络超时"}"
                            }
                        }
                        if (isPreloadRequest) {
                            callback.error(TextToSpeech.ERROR_INVALID_REQUEST)
                        } else {
                            callback.error(TextToSpeech.ERROR_NETWORK_TIMEOUT)
                        }
                    }
                } catch (e: Exception) {
                    // 11-14 用户令（④「合成异常只进 logcat 不落盘」，挂起清单 11-13 记）：
                    // 这段异常处理以前**只 Log.e**，而 Log.e 只进 logcat——进程重启即丢、
                    // 也无法从文件管理器导出。真机出现「合成失败/卡住/-3」时拿不到
                    // 当时的错误详情，11-13 冻结那次就因此排查了很久（只能靠猜）。
                    //
                    // 现在分两档，**取消不对待成错误**（否则跳段时会刷满假错误）：
                    //   · CancellationException / TimeoutCancellationException：跳段、切章、
                    //     破窗导致的正常中断，只打 debug（不进 error 级日志文件）；
                    //   · 其余异常：走 logE → logger.error → logback 落盘，
                    //     同时带上异常栈（logE 的 throwable 参数会拼进日志）。
                    val isCancel = e is kotlinx.coroutines.CancellationException ||
                            e is kotlinx.coroutines.TimeoutCancellationException
                    if (isCancel) {
                        // 正常中断：保留 logcat 一行便于对时序，但不污染落盘日志
                        Log.d(TAG, "Synthesize Interrupted (cancel/timeout): ${e.message}")
                    } else {
                        // ===== 11-28 晚（用户实报「又是没放对位置的日志」）=====
                        // 这行此前**不带任何书章/段号**，落盘成 `| § |  |  | …`（真机 17:48:39.758
                        // 与 18:11:08.553 两条）。两个后果：
                        //   ① 日志页「按书/章筛选」把它丢掉（判据是 `bookName == b`）；
                        //   ② 排序拿不到章，只能沉到页面最底部 —— 它明明紧跟上一条
                        //      「获取成功」只差 8ms、就在那一章那一段中间。
                        // 根因：这里在 `catch` 里打日志，而 normalEvent 的 finally 早已
                        // `MDC.clear()`，MDC 是空的。与 11-23 修「预合成失败」裸行同一个坑。
                        // 修法同源：用本笔请求自己的快照补 MDC（reqSnapshot 在本栈帧内，
                        // 并发安全），打完立即 clear 防串值。
                        runCatching {
                            org.slf4j.MDC.put("configId", (cfgId ?: 0L).toString())
                            if (reqSnapshot.reqBookName.isNotBlank())
                                org.slf4j.MDC.put("bookName", reqSnapshot.reqBookName)
                            if (reqSnapshot.reqChapterTitle.isNotBlank())
                                org.slf4j.MDC.put("chapterTitle", reqSnapshot.reqChapterTitle)
                            if (reqSnapshot.paraIndex >= 0)
                                org.slf4j.MDC.put("paraIndex", reqSnapshot.paraIndex.toString())
                            if (reqSnapshot.paraTotal > 0)
                                org.slf4j.MDC.put("paraTotal", reqSnapshot.paraTotal.toString())
                            // reqId 是合成器层（RequestPayload）产生的，服务层拿不到；
                            // 用「当前在途那一笔」的登记值——同一时刻只有一笔在飞，
                            // 正是本笔（预热笔不登记，所以预热失败时它为空，行为不变）。
                            if (currentReqId.isNotBlank())
                                org.slf4j.MDC.put("reqId", currentReqId)
                            if (reqSnapshot.isPreload)
                                org.slf4j.MDC.put("isPreload", "true")
                            // ===== 11-28 晚（用户问「这个是什么？」——`SynthesisCallback.audioAvailable ERROR`）=====
                            //
                            // ## 这条异常的真实含义：下游已经不要这段音频了
                            // `writeToCallBack` 里 `callback.audioAvailable(...)` 返回 ERROR
                            // ＝ Android TTS 框架拒收 —— 唯一成因是**调用方已放弃这笔请求**
                            // （U阅 取消预热并 stop 掉回调）。不是我们的合成坏了。
                            //
                            // ## 真机实锤（2026-11-28 17:48:39.758 / 18:11:08.553）
                            // 两笔都是**预热笔**，且都是「成功行在前、报错在后 8ms」：
                            //   18:11:08.545 请求音频 r39ab9qyd3c6x（isPreload=true）
                            //   18:11:08.545 获取成功（音频已写进缓存）
                            //   18:11:08.553 ERROR audioAvailable        ← 只是收尾时又被打了一下
                            // U阅 侧同刻有 `onError PRELOAD_xxx code=-3` —— 它主动取消了。
                            // 所以这**连失败都不是**：音频早已备成（U阅 侧还能看到缓存命中）。
                            //
                            // ## 为什么单独降级这一种，而不是整段静音
                            // 与之相邻的另一条 `StreamResetException: stream was reset: CANCEL`
                            // （真机 18:29:01）**是真失败**：没合成出来、走了重试链，
                            // 0.1 秒后就打「开始第 1 次重试」、3 秒后重试成功。
                            // 那种必须留 WARN —— 用户要能看见「这段重试过」。
                            // 两者靠**异常类型**区分最准（不看文案）：
                            //   · CallbackClosedException ⇒ 收尾噪声（成功在前）⇒ 降 DEBUG
                            //   · 其它异常（网络/插件/引擎）⇒ 真失败、会重试 ⇒ 保持 ERROR
                            // 另外**播放笔一律不降级**：用户在听的那段真写不进去必须看见。
                            val isCallbackClosedNoise =
                                reqSnapshot.isPreload && e is CallbackClosedException
                            if (isCallbackClosedNoise) {
                                benignPreloadEnd = true
                                // 11-30 17:5x：批量路径走到这里 = **整批已合成完**（静音占位
                                // 是 preloadSegments 之后才写的）⇒ 记下来，收口改回
                                // TTS_ERROR_PRELOAD_COMPLETED，U阅 据此按「已备」记账。
                                preloadBatchCompleted = reqSnapshot.batchSegments != null
                                // 只进 logcat：落盘会变成一条无信息的红字，用户无从处理
                                Log.d(
                                    TAG,
                                    "预合成回调已关闭，停止写入（音频已成功，属收尾噪声）：" +
                                        "seg=${reqSnapshot.paraIndex} batch=${reqSnapshot.batchSegments != null}"
                                )
                            } else if (destroyed && reqSnapshot.isPreload) {
                                benignPreloadEnd = true
                                // 11-30 00:5x：销毁后的预热收尾异常（decoder not init 一族）
                                // 是终局余波，不是失败——只进工程 DEBUG，主日志干净终结。
                                logger.debug {
                                    "销毁后预合成收尾异常（只进 DEBUG）：" +
                                        "${e.javaClass.simpleName}: ${e.message}"
                                }
                            } else {
                                logE(
                                    "Synthesize Interrupted: ${e.javaClass.simpleName}: ${e.message}",
                                    e
                                )
                            }
                        }
                        // 清理面必须与 put 面完全对齐（MDC 是线程级，漏一个就跨请求串值）
                        org.slf4j.MDC.clear()
                    }
                    // 11-16：**预热批次被播放请求掐掉**属于设计内行为，不报错。
                    // 预热本来就是「有空就备货」，用户点播放时它让路是正确结果；
                    // 若照常 error(-3)，调用方（U阅）会收到一次「批量预热失败」，
                    // 白白多一条失败记录，还可能触发它对这段话的重试逻辑。
                    // 真正的失败（网络/插件错）仍走下面那一行照常上报。
                    if (!(isCancel && isPreloadRequest) && !benignPreloadEnd) {
                        callback.error(TextToSpeech.ERROR_SYNTHESIS)
                    } else if (preloadBatchCompleted) {
                        // ===== 12-01 04:2x：判据收紧——**collected == total 才算「已完成」**=====
                        //
                        // ## 05/06 批装机复盘（12-01 03:05–03:14 场）揪出的第二根因
                        // 旧判据 `preloadBatchCompleted = batchSegments != null` 只判「是批量
                        // 请求」，**从不看产出数**。播放优先门把整批让路时（ok=0/N，本场 5 批），
                        // 这里照样回 -100 ⇒ U阅 记「已备、不重提」⇒ 9 个播放段永失预热、
                        // 播放时现合成（其中段 42 那次现场合成撞上插件慢，空档 28.5s）。
                        //
                        // ## 新信号链
                        // 合成器在 `preloadSegments` 跑完后发 `PreloadBatchOutcome(collected,total)`
                        //（见 AbstractMixSynthesizer），消费循环转调 `onPreloadBatchOutcome`，
                        // 写进本协程顶部的接收槽（batchCollected/batchTotal）。这里据此分流：
                        //   · `collected == total`（整批真产出）→ 照旧回 -100「已备记账」；
                        //   · **否则（含 0 产出、部分缺失、信号丢失 collected<0）→ 回 -8 让路**：
                        //     U阅 已有识别（`preloadYieldIds` →「批量预加载让路…不计失败」→
                        //     外层按失败重提）。重提时已备段在 `preloadOne` 开头查缓存秒回
                        //     （修②把查缓存挪到了让路判定之前），只有真缺的段会再合成——
                        //     代价≈0，收益是缺口必被补上。
                        //
                        // ⚠️ 为什么缺一段就整批回 -8 而不是「部分 -100」：U阅 的记账粒度是
                        // 整批（completer 只有一个），拆不开；宁可整批重提（已备段查缓存秒回），
                        // 也不能把缺口留成「已备」假账。
                        val fullyDone = batchTotal > 0 && batchCollected == batchTotal
                        if (!fullyDone) {
                            runCatching {
                                logger.debug {
                                    "预合成批未整批产出（collected=$batchCollected/" +
                                        "$batchTotal，含让路/被掐/部分缺失）⇒ 回 -8 让 U阅 重提，" +
                                        "已备段重提时查缓存秒回"
                                }
                            }
                            callback.error(TextToSpeech.ERROR_INVALID_REQUEST)
                        } else {
                            // ===== 11-30 17:5x：**完成的那一半**不再冒充让路 =====
                            // 已合成完、音频在 synth-cache 里，只是回调被关 ⇒ 回 -100。
                            // U阅 收到后按「已备」记账（不再重提、吸顶缓冲不再假 0）。
                            // 与下面的 -8（起跑前/途中被掐，确实什么都没生成）严格分开。
                            callback.error(TTS_ERROR_PRELOAD_COMPLETED)
                            runCatching {
                                logger.debug {
                                    "预合成批已完成（回调已关闭）：回报「已合成」码 " +
                                        "$TTS_ERROR_PRELOAD_COMPLETED，不算让路"
                                }
                            }
                        }
                    } else {
                        // ===== 11-29 18:3x：同上——被掐预热改回 -8（U阅识别为让路不计失败）=====
                        // （与上面第一个取消分支同款修正：旧「只 done 不 error」会让框架
                        //   回给客户端 -3，U阅误记失败重试。两处必须成对。）
                        callback.error(TextToSpeech.ERROR_INVALID_REQUEST)
                        // 11-22 14:4x：预热卡放出后的收口行（同上面那个取消分支，
                        // 两处必须成对补齐，否则从任一处漏过来都会留下「请求中」的卡）。
                        // ===== 11-30 00:4x：改只进 DEBUG（与上一个取消分支同款）=====
                        // 让路是「什么都没发生」，不该在主日志留痕；且这里的
                        // currentReqId 是共享值、可能已被后一笔请求覆盖 ⇒ 会挂错卡。
                        // 预热事件整体不落主日志（见 normalEvent），故不存在挂「请求中」。
                        runCatching {
                            logger.debug { "预合成让路（播放优先，该段留给播放现场合成）" }
                        }
                    }
                } finally {
                    // 🛠️ 结案铁律：确保必须调用 done()，防止队列挂起
                    // ⚠️ 顺序铁律：先注销 lastTtsCallback，再 done()。
                    // done() 是跨进程回调，客户端收到后立刻把下一段送进来（onSynthesizeText
                    // 开头的「破窗」会来取 lastTtsCallback），若此时引用还在，破窗就会对
                    // 一段**已经正常念完**的合成补一个 error(ERROR_SYNTHESIS)=-3，
                    // 客户端据此判本段失败并整段重新合成——表现为「同一段话被请求两次」
                    // （章头标题段最短、送得最快，最容易中招）。
                    // 提前注销只影响「记上一个回调」的指针，不影响任何在途合成；
                    // 真正卡死未完成的回调仍会被破窗正常清掉。
                    if (lastTtsCallback == callback) lastTtsCallback = null
                    callback.done()
                }
            }

            // 11-16：两类请求各归各位——
            //   · 播放请求：照旧登记进 synthesizerJob，下一笔请求的破窗才取消得到它；
            //   · 预热请求：记 preloadJob + preloadActiveJobs（11-29 16:5x 起播放到达
            //     19:1x 起播放到达不再取消预热（方案 A 等待语义），本集合仅在
            //     onStop/destroy 全停时取消）。
            if (isPreloadRequest) {
                preloadJob = newJob
                preloadActiveJobs.add(newJob)

                // ===== 11-29 15:2x：预热笔**不阻塞 onSynthesizeText**（入口解堵）=====
                //
                // ## 为什么必须摘掉 join（真机 14:41–14:44 实测）
                // 系统 TextToSpeechService 的 SynthHandler 是**单线程串行派发**：
                // 上一笔 `onSynthesizeText` 不返回，下一笔连函数都进不来。
                // 而跨章预热批一笔就是 25~34 秒（5 段 × 2 路），旧写法 join 到底
                // ⇒ 这 25~34 秒里播放笔**根本进不了本函数**，只能排在框架队列里干等。
                // 实测五个播放段的「提交→出声」= 25.9/34.8/26.5/23.1/33.3 秒，
                // 逐一等于同期五笔批的耗时；批一跑完，播放段 13ms 就命中缓存出声。
                //
                // 更要命的是**掐批代码被自己堵在门外**：上面（本函数开头）
                // `preloadActiveJobs.forEach { it.cancel() }` 的「播放优先全掐」
                // 只有播放笔进入本函数才执行 —— 可它进不来。所以 efa6d8f1 那套
                // 全掐逻辑在实际时序里从未生效过。
                //
                // ## 摘掉 join 之后
                // 预热笔登记完立刻返回 ⇒ 框架马上把队列里的播放笔送进来 ⇒ 播放笔在
                // 函数开头就把在飞预热批全掐掉（释放插件门）⇒ 播放等待降到
                // 「取消延迟 + 本段合成」。预热批本身继续在 mScope 里跑，不受影响。
                //
                // ## 摘牌必须改到完成回调
                // 旧代码靠 join 返回后的顺序代码摘牌；现在函数已经返回了，
                // 摘牌只能放 invokeOnCompletion —— 而且异常/取消也一并摘干净，
                // 否则集合只涨不落，播放每次冒头都去 cancel 一堆已结束的 Job。
                newJob.invokeOnCompletion {
                    preloadActiveJobs.remove(newJob)
                    if (preloadJob === newJob) preloadJob = null
                    // ===== 前台保活改到 Job 完成后倒计时 =====
                    // 原来那行 `mNotificationJob` 是 join 之后才执行的（= 批跑完才
                    // 开始 5 秒倒计时），现在函数提前返回，若照旧按 5 秒 stopForeground，
                    // 一批要跑 25 秒的后台备货会在第 5 秒被撤前台、随时被系统回收。
                    mNotificationJob = mScope.launch {
                        delay(5000)
                        stopForeground(true)
                        mNotificationDisplayed = false
                    }
                }
                return@runBlocking
            }

            synthesizerJob = newJob
            newJob.join()
        }

        // 播放笔走到这里说明它已经收尾（join 返回）；预热笔在上面提前 return@runBlocking，
        // 它的前台倒计时挂在 Job 的完成回调里，不能再在这里重复挂一次。
        if (!isPreloadRequest) {
            mNotificationJob = mScope.launch {
                delay(5000)
                stopForeground(true)
                mNotificationDisplayed = false
            }
        }
    }

    private suspend fun handleSynthesisError(err: SynthesisError, callback: android.speech.tts.SynthesisCallback) {
        when (err) {
            SynthesisError.ConfigEmpty -> {
                callback.error(TextToSpeech.ERROR_SYNTHESIS)
            }

            is SynthesisError.TextHandle -> {
                callback.error(TextToSpeech.ERROR_SYNTHESIS)
                awaitCancellation()
            }

            is SynthesisError.PresetMissing -> {
                logE(R.string.tts_config_not_exist)
                longToast(R.string.tts_config_not_exist)
                callback.error(TextToSpeech.ERROR_INVALID_REQUEST)
            }
        }
    }

    // 【核心修改】对暗号 + 强制抛出异常
    //
    // ===== 11-28 二修（真机 05:09–13:16 场次实锤：预加载 1373 次拿到 44B 空壳）=====
    //
    // ## 现场
    // 预热笔（preload_only）在 UTTS 侧**合成完全正常**（system_tts.log 同一 reqId
    // 有「获取成功：287.9 KB · 1.5s」），可 U阅 收到的临时文件是 **44 字节裸 WAV 头**
    // （只有文件头、零采样），于是判「空壳」失败。整场 1373 次，只备成 10 段。
    // 表面看像「让路没合成」，实际全程只让路 1 次（-8）——**根本不是让路**。
    //
    // ## 根因：写音频的存活判据挂在播放专属的槽位上
    // 旧代码 `while (offset < pcmData.size && synthesizerJob?.isActive == true)`。
    // 而 11-16 起预热笔**刻意不写 synthesizerJob**（那个槽位只留给播放，否则预热会
    // 让播放请求破不到窗）。于是预热笔进来时 `synthesizerJob` 为 null 或已结束
    // ⇒ 循环一次都不进 ⇒ **一个采样字节都不写** ⇒ 只剩 WAV 头。
    //
    // 更巧的是预加载设计里「等播放落定再抢跑」（让路转为等待），恰好保证提交时
    // 没有播放笔占着 synthesizerJob ⇒ 几乎 100% 中招。反向验证也成立：
    // 整场备成的 10 段里 8 段都有播放笔在飞（槽位活着 ⇒ 判据放行）。
    //
    // ## 修法
    // 判据不再看「哪个槽位有 Job」，而是看**本笔自己的 Job 还活着吗**。
    // 调用点在 launch 的协程体开头取 `currentCoroutineContext()[Job]` 得到 selfJob
    // （不能直接写 newJob——val 定义到一半，lambda 内引用不到），随回调传给本方法。
    // 语义完全不变（被破窗/掐掉时立刻停写），但不再把预热笔误判成「已死」。
    // 传 null 时保留旧行为（回落到 synthesizerJob），兼容其它可能的调用方。
    private fun writeToCallBack(
        callback: android.speech.tts.SynthesisCallback,
        pcmData: ByteArray,
        ownerJob: Job? = null,
    ) {
        try {
            if (pcmData.size < 512) { 
                val str = String(pcmData, StandardCharsets.UTF_8)
                if (str.startsWith("TTS_NET_ERR:")) {
                    logE("捕获网络超时暗号: $str")
                    callback.error(TextToSpeech.ERROR_NETWORK_TIMEOUT)
                    // 跳转到 finally 强制结案
                    throw RuntimeException("Network Error Stop")
                }
            }

            val maxBufferSize: Int = callback.maxBufferSize
            var offset = 0
            // 11-28：本笔自己的 Job（预热=preloadJob、播放=synthesizerJob）。
            // 不能用 synthesizerJob 判预热的死活——预热刻意不占那个槽位（见方法头注释）。
            val aliveJob = ownerJob ?: synthesizerJob
            while (offset < pcmData.size && aliveJob?.isActive == true) {
                val bytesToWrite = maxBufferSize.coerceAtMost(pcmData.size - offset)
                val ret = callback.audioAvailable(pcmData, offset, bytesToWrite)
                if (ret == TextToSpeech.ERROR) {
                    // 11-28：专用的异常类型，供上层按**类型**（而不是比对文案字符串）
                    // 识别「回调已被调用方关闭」这一种情况——见 catch 里的分级判据。
                    throw CallbackClosedException("SynthesisCallback.audioAvailable ERROR")
                }
                offset += bytesToWrite
            }
        } catch (e: Exception) {
            throw e 
        }
    }

    /**
     * 11-28：调用方已关闭 TTS 回调后仍尝试写入时抛出。
     *
     * 成因只有一种：`callback.audioAvailable()` 返回 `TextToSpeech.ERROR`，
     * 即 Android 框架拒收 —— 说明下游（U阅）已经放弃/取消这笔请求并 stop 掉回调。
     *
     * 真机实锤（2026-11-28 17:48:39.758 / 18:11:08.553）：两笔都是**预热笔**，
     * 且都是「获取成功行在前、本异常在后 8ms」——音频早已写进缓存，
     * 这只是收尾阶段回调被关掉后又被打了一下，**根本不算失败**。
     *
     * ⚠️ 与 `StreamResetException` 严格区分：那是**真失败**（没合成出来、
     * 会走「开始第 N 次重试」链路），必须保留 ERROR 让用户看见。
     * 故上层按本类型精确匹配降级，不能顺带把其它异常一起静音。
     */
    private class CallbackClosedException(message: String) : RuntimeException(message)

    private fun reNewWakeLock() {
        if (mWakeLock != null && mWakeLock?.isHeld == false) {
            mWakeLock?.acquire(60 * 20 * 1000)
        }
    }

    private var mNotificationBuilder: Notification.Builder? = null

    // 通知是否显示中
    private var mNotificationDisplayed = false

    /* 启动前台服务通知 */
    private fun startForegroundService() {
        if (SysTtsConfig.isForegroundServiceEnabled && !mNotificationDisplayed) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val chan = NotificationChannel(
                    NOTIFICATION_CHAN_ID,
                    getString(R.string.systts_service),
                    NotificationManager.IMPORTANCE_NONE
                )
                chan.lightColor = Color.CYAN
                chan.lockscreenVisibility = Notification.VISIBILITY_PRIVATE

                notificationManager.createNotificationChannel(chan)
            }
            val notifi = getNotification()

            startForegroundCompat(SystemNotificationConst.ID_SYSTEM_TTS, notifi)
            mNotificationDisplayed = true
        }
    }

    /* 更新通知 */
    private fun updateNotification(title: String, content: String? = null) {
        if (SysTtsConfig.isForegroundServiceEnabled)
            runOnUI {
                mNotificationBuilder?.let { builder ->
                    content?.let {
                        val bigTextStyle =
                            Notification.BigTextStyle().bigText(it).setSummaryText("TTS")
                        builder.style = bigTextStyle
                        builder.setContentText(it)
                    }

                    builder.setContentTitle(title)
                    startForegroundCompat(
                        SystemNotificationConst.ID_SYSTEM_TTS,
                        builder.build()
                    )
                }
            }
    }

    /* 获取通知 */
    @Suppress("DEPRECATION")
    private fun getNotification(): Notification {
        val notification: Notification
        /*Android 12(S)+ 必须指定PendingIntent.FLAG_*/
        val pendingIntentFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_IMMUTABLE
        } else {
            0
        }
        /*点击通知跳转*/
        val pendingIntent =
            PendingIntent.getActivity(
                this, 1, Intent(
                    this,
                    MainActivity::class.java
                ).apply { /*putExtra(KEY_FRAGMENT_INDEX, INDEX_SYS_TTS)*/ }, pendingIntentFlags
            )

        val killProcessPendingIntent = PendingIntent.getBroadcast(
            this, 0, Intent(
                ACTION_NOTIFY_KILL_PROCESS
            ), pendingIntentFlags
        )
        val cancelPendingIntent =
            PendingIntent.getBroadcast(
                this,
                0,
                Intent(ACTION_NOTIFY_CANCEL),
                pendingIntentFlags
            )

        mNotificationBuilder = Notification.Builder(applicationContext)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            mNotificationBuilder?.setChannelId(NOTIFICATION_CHAN_ID)
        }
        notification = mNotificationBuilder!!
            .setSmallIcon(R.mipmap.ic_app_notification)
            .setContentIntent(pendingIntent)
            .setColor(ContextCompat.getColor(this, R.color.md_theme_light_primary))
            .addAction(0, getString(R.string.kill_process), killProcessPendingIntent)
            .addAction(0, getString(R.string.cancel), cancelPendingIntent)
            .build()

        return notification
    }

    @Suppress("DEPRECATION")
    inner class NotificationReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_NOTIFY_KILL_PROCESS -> { // 通知按钮{结束进程}
                    stopForeground(true)
                    exitProcess(0)
                }

                ACTION_NOTIFY_CANCEL -> { // 通知按钮{取消}
                    if (mTtsManager?.isSynthesizing == true)
                        onStop() /* 取消当前播放 */
                    else /* 无播放，关闭通知 */ {
                        stopForeground(true)
                        mNotificationDisplayed = false
                    }
                }
            }
        }
    }

    inner class LocalReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_UPDATE_CONFIG -> initManager()
                ACTION_UPDATE_REPLACER -> loadReplacer()
            }
        }
    }

    private fun logD(msg: String) = logger.debug(msg)
    private fun logI(msg: String) = logger.info(msg)
    private fun logW(msg: String) = logger.warn(msg)
    private fun logE(msg: String, throwable: Throwable? = null) {
        updateNotification("⚠️ Error", msg)
        Log.e(TAG, msg, throwable)

        logger.error(msg)
    }

    /**
     * 11-13：给「在途请求」补一条「已取消」子行（灰丸档，用户选定）。
     *
     * 场景：用户连点跳段/停止时，上一笔合成被打断（破窗或 onStop），
     * 它在日志里已经发过「请求音频」却永远等不到成功/失败行——此前显示为
     * 无结果的裸行，用户看起来像"卡住了"。补这条子行后日志页把它画成灰丸
     * 「已取消」，与真失败（红丸）严格区分。
     *
     * 只发一次：清空 currentReqId 防重复；无在途请求时静默跳过。
     */
    /**
     * ===== 11-30 19:2x：预合成索引快速路径 =====
     *
     * 命中条件（全部满足才走）：索引有该段、子段从 0 起连续、采样率一致、缓存文件都在。
     * 任何一条不满足就返回 false，落回原来的「规则→合成→缓存」慢路径——**绝不猜**。
     *
     * 为什么值得：真机 16:43 场播放段 88 的音频 16:43:21 就预热好了，但播放请求要等
     * 规则宿主跑完一条 9.6 秒的预热分析才轮到它，实测出声晚了 11 秒。
     * 这里用的是**预热时已经分析好的音色**，不做任何新的分析 ⇒ 不改变任何分析结果。
     */
    private fun tryPlayPreparedDirect(
        book: String, chapter: String, paraIndex: Int, text: String,
        callback: android.speech.tts.SynthesisCallback,
    ): Boolean {
        // 段落文本哈希兜底：正文改过 / 同名书章时不能拿旧音频糊弄（索引条目带哈希）
        // ===== 11-30 23:5x（用户令「换旁白后旧缓存继续播」）=====
        // 同一段落现在可能有**多组**（每个音色一组）。按「新→旧」逐组试：
        // 当前音色的组（最新发布的那个）先试，不行再试旧音色组——
        // 这就是「换了旁白依然先播完旧缓存，新声音只对没备的段生效」。
        // 正确性不变：所有候选组都必须与本段正文哈希一致，正文改过一律不认。
        val candidates = PreparedParaIndex.lookupAllGroups(
            book, chapter, paraIndex, PreparedParaIndex.textHash(text),
        )
        if (candidates.isEmpty()) return false
        var picked: List<PreparedParaIndex.Entry>? = null
        var chunks: ArrayList<ByteArray>? = null
        for (group in candidates) {
            if (group.isEmpty()) continue
            if (group.first().subIndex != 0) continue
            if (group.last().subIndex != group.size - 1) continue
            val gsr = group.first().sampleRate
            if (gsr <= 0 || group.any { it.sampleRate != gsr }) continue
            val got = ArrayList<ByteArray>(group.size)
            var allOk = true
            for (e in group) {
                val pcm = SynthesizedAudioCache.get(e.cacheKey)
                if (pcm == null || pcm.isEmpty()) { allOk = false; break }
                got.add(pcm)
            }
            if (!allOk) continue
            picked = group
            chunks = got
            break
        }
        val entries = picked ?: return false
        val bufList = chunks ?: return false
        // 选中的是不是「非最新那一组」（即旧音色组）——只用于日志说明，不影响行为
        val isOldVoiceGroup = candidates.firstOrNull() !== picked
        val sr = entries.first().sampleRate
        // 11-30 23:5x：记录「是否真的写出过音频」——catch 分支据此决定「回退慢路径」还是「上报错误」
        var wroteAny = false
        // ===== 11-30 23:5x（复核 must-fix #1）：快速路径也要认领 lastTtsCallback =====
        // 走慢路径时 lastTtsCallback 在 708 行被置位，收尾处（1111 行「顺序铁律」）会先注销
        // 再 done()。快速路径原来既不置位也不注销 ⇒ 上一笔（慢路径）的引用留在原处：
        //   · 下一笔请求进来做「破窗」时，会对**已经念完的段**补 error(-3)，
        //     客户端据此判失败并整段重合成（用户可见的「同一段话请求两次」）；
        //   · 快速路径自己结束时也不通知，通知栏可能一直挂「正在合成」。
        // 这里改成与慢路径同一套：认领 → 结束前注销 → 再 done()。
        if (lastTtsCallback == null || lastTtsCallback === callback || synthesizerJob?.isActive != true) {
            lastTtsCallback = callback
        }
        return try {
            callback.start(sr, android.media.AudioFormat.ENCODING_PCM_16BIT, 1)
            // 框架的 SynthesisCallback.audioAvailable 只有 (buffer, offset, length) 三参重载
            // （单参版本不存在 ⇒ CI 报 No value passed for parameter 'p1'/'p2'）。
            // 且必须按 callback.maxBufferSize 切片：框架对单次写入有上限，
            // 整块塞进去会被截断/拒收（writeToCallBack 也是这么切片的，见该函数）。
            // 以框架给的上限为准（复核指出：coerceAtLeast(4096) 在 maxBufferSize 更小的
            // 实现上反而会超限写入）。只有拿到非正值时才退回一个保守默认值。
            val declared = callback.maxBufferSize
            val maxBuf = if (declared > 0) declared else 4096
            for (buf in bufList) {
                var off = 0
                while (off < buf.size) {
                    val n = maxBuf.coerceAtMost(buf.size - off)
                    if (callback.audioAvailable(buf, off, n) == TextToSpeech.ERROR) {
                        throw CallbackClosedException("SynthesisCallback.audioAvailable ERROR")
                    }
                    off += n
                    wroteAny = true
                }
            }
            logger.debug {
                "播放快速路径：命中预合成索引（段${paraIndex}，子段=${bufList.size}，sr=$sr，" +
                    "省一次规则分析${if (isOldVoiceGroup) "；用的是旧音色组（换声后继续播旧缓存）" else ""}）"
            }
            true
        } catch (e: Exception) {
            // ===== 11-30 23:5x（复核 must-fix #2）：catch 必须分级，别把「写了一半」当成功 =====
            // 原实现一律 return true：audioAvailable 中途失败时客户端只收到半段音频、
            // 又拿不到 error ⇒ 不会重试，用户听到的是**被截断的话**。
            // 现在分成两类：
            //   · 还没 start / 一个字都没写出去 ⇒ 返回 false，落回慢路径重来（此时未 start，不冲突）；
            //   · 已经写出过音频 ⇒ 无法回滚，只能如实上报（error → 客户端重试整段），
            //     并记 WARN，方便事后定位。
            if (!wroteAny) {
                logger.debug { "播放快速路径中止（未写出任何音频，回退慢路径）：${e.javaClass.simpleName}: ${e.message}" }
                return false
            }
            logger.warn { "播放快速路径中途失败（已写出音频，上报错误让客户端重试）：${e.message}" }
            runCatching { callback.error(TextToSpeech.ERROR_SYNTHESIS) }
            true
        } finally {
            if (lastTtsCallback == callback) lastTtsCallback = null
            runCatching { callback.done() }
        }
    }

    private fun logCanceled() {
        // ===== 11-30 18:4x：优先收口「播放笔」，别挂到备货卡上（见 playbackReqId 注释）=====
        // 只有 onStop/破窗/onDestroy 这三个取消点会调本函数，它们取消的永远是
        // synthesizerJob（播放槽）；预热笔不占那个槽位，所以被取消的就是播放笔。
        val hasPlayback = playbackReqId.isNotEmpty()
        val reqId = if (hasPlayback) playbackReqId else currentReqId
        if (reqId.isEmpty()) return
        // 先取值再清空（顺序写反过一次：清了再读，书章必为空）
        val book = if (hasPlayback) playbackReqBook else currentReqBook
        val chapter = if (hasPlayback) playbackReqChapter else currentReqChapter
        if (hasPlayback) {
            playbackReqId = ""
            playbackReqBook = ""
            playbackReqChapter = ""
        } else {
            currentReqId = ""
            currentReqBook = ""
            currentReqChapter = ""
        }
        runCatching {
            logS(
                CANCEL_CHILD_MARKER,
                indent = 1,
                bookName = book,
                chapterTitle = chapter,
                reqId = reqId,
            )
        }
    }

    private fun logS(
        msg: String,
        indent: Int = 0,
        // 11-13：子行所属请求实例 id（与请求行同一值）→ 落盘后日志页按 id 挂回卡
        reqId: String = "",
        // ⚠️ 11-11 修正：书章**必须由调用方显式传入**，不能在这里读 MDC。
        // 原因（自查发现的缺陷）：logS 的调用点是 NormalEvent.ReadAllFromStream，
        // 那是**独立事件**、在请求处理完之后才到；而 normalEvent 的 finally 早已把
        // MDC.remove("bookName") 执行掉了 ⇒ 这里 MDC.get() 取到的必然是空串，
        // 等于修复无效。事件自身带 request（含 bookName/chapterTitle），那才是可靠来源。
        bookName: String = "",
        chapterTitle: String = "",
        // ===== 11-22 14:1x：子行也带 isPreload =====
        // 预热卡放出后（见 dispatch 开头的口径变更），子行必须与主行同标记，
        // 否则落盘后预加载卡的成功行 isPreload=false ⇒
        //   · 日志页折叠判据（「整章都是备货卡」）判不出它是备货卡；
        //   · 吸顶跟随/朗读匹配会把它的子行当播放行处理。
        // 与上面 bookName/chapterTitle 同理：**必须由调用方从 event.request 传**，
        // 不能在这里读 MDC（logS 的调用点在请求处理完之后，MDC 已被 finally 清掉）。
        isPreload: Boolean = false,
    ) {
        val time = LocalDateTimeUtil.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS"))
        // 本行原来**不带书章字段**，于是
        //   ① 日志页按书过滤 `filter { it.bookName == b }` 时，空书名 ≠ 任何书 ⇒ 该子行被丢弃；
        //   ② 吸顶区的书条/章条取自列表里带书章的条目，子行不参与 ⇒ 时有时无。
        // 现由调用方把 request 上的书章传进来，保证与主行同属一本书。
        val mdcBook = bookName
        val mdcChapter = chapterTitle
        SysttsLogger.log(
            LogEntry(
                level = LogLevel.SUCCESS,
                time = time,
                message = msg,
                indent = indent,
                bookName = mdcBook,
                chapterTitle = mdcChapter,
                reqId = reqId,
                isPreload = isPreload,
            )
        )
        // 持久化到**主日志** system_tts.log（11-11 用户定案：合并回去，删掉 child 文件）。
        //
        // ## 为什么又合并回去
        // 用户实问：「以前就好好的呀，以前都没有这个日志都能成功显示，而且还能长久显示」。
        // 核对历史代码确认他说得对：1bfc2a5b 之前就是直接 append 主日志，读回来
        // "S" → LogLevel.SUCCESS，绿色样式与永久保存都正常。
        // 当初拆成独立文件的**真正理由是"丢书章"**——老写法只写 `time | SUCCESS | msg`，
        // 11-10 加按书分章后这些行因无书名被过滤掉。现在那段理由已经不存在：
        // 下面写的就是带 § 书章段的新格式，与主日志解析器完全同源。
        //
        // ## 为什么绕过 logback 直接 append
        // SUCCESS 是项目自定义级别，logback 只有 TRACE/DEBUG/INFO/WARN/ERROR 五档，
        // 走 logger 会被降成 INFO、丢掉"成功"语义与配色。直接追加是唯一能保住该级别的写法，
        // 也是 1bfc2a5b 之前长期在用的写法（用户原话"以前就好好的"）。
        // 每次写入只开一次文件、写完即关，不会长期占着句柄；文件滚动仍交给 logback 管。
        runCatching {
            val logFile = File(AppConst.logDir, "system_tts.log")
            synchronized(logFileLock) {
                // 带 § 书章段的格式（与主日志一致）：time | SUCCESS | configId | roleName | §book | chapter | message
                // configId/roleName 留空——子行不参与快捷面板定位，但字段位必须占住，
                // 否则解析器会按"无书章的新格式"去啃，把 § 当成正文字符。
                // 分隔符防护（同 SysttsLogger.persistConsole）：书名/章名若含 " | " 或 "§"
                // 会让回读解析串位。正文是最后一段、可含 " | "，保持原样。
                val safeBook = mdcBook.replace("§", "Ｓ").replace("|", "｜")
                val safeChapter = mdcChapter.replace("§", "Ｓ").replace("|", "｜")
                FileWriter(logFile, true).use {
                    // 11-13：第五段加 reqId（空串=旧版/无关联），子行据此挂回自己的请求卡
                    // 11-14：对齐主行新格式，尾部补 paraIndex/paraTotal 两段（子行恒空占位）——
                    // 主行 logback pattern 已加这两段，子行若不加会少两个字段位，
                    // 回读解析把 message 前两段吞掉（reqId 之后全是正文）。
                    // 11-21 22:5x 修（用户实报「重启后请求卡挂『请求中』」）：主行 pattern
                    // 12:5x 起追加了第 10 列 isPreload（logback.xml + 解析正则都改了），
                    // 这里漏改——子行只有 9 列，十列正则匹配失败掉老格式兜底，
                    // reqId 被吞进正文 → 回读后成功行挂不回卡 → 卡永远「请求中」。
                    //
                    // 11-22 14:1x：这一列从「恒空占位」改为**写真值**。
                    // 预热卡放出后（dispatch 开头口径变更），若子行仍写空，
                    // 落盘回读的预加载卡 isPreload=false ⇒ 日志页折叠判据
                    //（「整章都是备货卡」）会把它们当播放卡，永远折不了。
                    // 用与 MDC 同款字符串（"true"/""）——解析正则认的是 (true|)，
                    // 空串对非预热行是合法值（旧行为不变）。
                    val safePreload = if (isPreload) "true" else ""
                    it.append("$time | SUCCESS |  |  | §$safeBook | $safeChapter | $reqId |  |  | $safePreload | $msg\n")
                }
            }
        }.onFailure { Log.e(TAG, "logS write file: ", it) }
    }

    // 子行日志：缩进归属到上一主行之下(如“加载音频流”挂在“请求音频”下)，不写持久化文件
    private fun logChild(level: Int, msg: String) {
        val time = LocalDateTimeUtil.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS"))
        SysttsLogger.log(
            LogEntry(
                level = level,
                time = time,
                message = msg,
                indent = 1
            )
        )
    }

    @Throws(Resources.NotFoundException::class)
    private fun logE(@StringRes strId: Int, throwable: Throwable? = null) {
        logE(getString(strId, throwable), throwable)
    }

    override fun dispatch(event: Event) {
        when (event) {
            is ErrorEvent -> errorEvent(event)
            is NormalEvent -> normalEvent(event)
            else -> {
                logE("Unknown event: $event")
            }
        }
    }

    private fun RequestPayload.textOnly(): String = text.toHtmlBold()

    private fun RequestPayload.configInfo(): String {
        val tag = config.tag

        // 三层叠加(插件×配置×全局)后的最终音频参数，
        // 仅显示≠1的项，全部为1时不占位；如 语速2.0，音量0.8
        // 用户 09-14 三次定稿：身份段与参数段一律全角逗号（「身份段直连」口径作废——真机上
        // 【柴叔】男老年01「白老先生-原神」-原神 糊成一串读不出边界；中点亦已否）；
        // 值按实际精度显示（1.00→1.0、0.97→0.97），与音频参数弹窗/试听弹窗/卡片参数行完全一致
        val p = config.audioParams
        val paramsInfo = buildList {
            if (kotlin.math.abs(p.speed - 1f) > 0.005f) add("语速${p.speed.toParamText()}")
            if (kotlin.math.abs(p.volume - 1f) > 0.005f) add("音量${p.volume.toParamText()}")
            if (kotlin.math.abs(p.pitch - 1f) > 0.005f) add("音高${p.pitch.toParamText()}")
        }.joinToString("，")

        // 声音配置信息/语速音量等为次级信息，用哨兵色标记，
        // 渲染时(LogScreen)按主题重映射为次级色，避免与正文一起全是绿色而看不清；
        // 备用配置不在此显示：真正切备用时由"使用备用TTS：xxx"日志提示，避免每次请求重复刷屏
        // voice id 技术串对用户无意义，不再进日志(用户要求)
        return if (tag is SystemTtsV2) {
            val meta = buildString {
                // 身份段（用户 09-14 三次定稿：全回从前）——【角色名】，标签名，显示名，参数
                // 字段间一律全角逗号（前一版「身份段直连」真机验证不过：标签与显示名中间无天然
                // 分界，糊成一串读不出边界）。
                // 显示名里的半角竖线 | 一律换全角｜（10-06 用户拍板「一劳永逸」）：真机实锤
                // 半角竖线会被排版引擎当成字母、与后面的省略号/逗号粘成不可断块，日志行
                // 右侧还剩整字宽度就被提前折行（「台湾口/音|⋯，」实测差 5px 整块下移）；
                // 全角｜自带断行机会，且只动显示文案，配置项名/标签匹配不受影响
                // 11-19 用户令：日志声音名截断仿照插件名 limitByDisplayWidth——撞括号类符号
                // 连符号带后面内容一起砍（「讯飞（Pro）」→讯飞），不留「讯飞（Pr」半截。
                // 预算用户拍板 **12**（不是插件名的 8）——声音名比插件牌长一档；
                // 且**不吃滑杆**：滑杆(默认15)管的是配置卡等处的名字上限，日志行空间更紧，
                // 固定 12 宽独立成档。截断仍码点安全 + 撞符号即切 + 清尾，不补省略号（同插件牌）。
                val tagName = config.speechInfo.tagName.trim().replace('|', '｜').limitByDisplayWidth(12)
                val dispFull = tag.displayName.replace('|', '｜')
                val disp = dispFull.limitByDisplayWidth(12)
                // 声音部分 = 标签名 [+ 逗号 + 显示名]；显示名以标签开头时不重复拼（防“男主1男主1”），
                // 此时二者本为一体、也就无需分隔；与角色行 voiceTagText 同规则。
                // ⚠️ 去重判断必须用**全量** dispFull：disp 已被切到 8 字，标签名本身超过 8 字时
                // 拿它去 startsWith 会失配，导致前缀被重复拼一遍
                val voiceText = when {
                    disp.isEmpty() -> tagName
                    dispFull.startsWith(tagName) -> disp
                    else -> "$tagName，$disp"
                }
                // 角色名只认朗读规则实时分析出的角色名（handleText 透传），旁白等无角色名不显；
                //
                // 10-13 修正（用户实报「角色名也没有改颜色呀，你上次不是说要改吗」）：
                // 旧写法把**整段身份信息**包在一个 `<font color=VOICE_META_COLOR>` 里，
                // 角色名/插件名各自再套一层 font 嵌在里面。截图实锤这两层嵌套**都没生效**：
                // 角色名段该是 G>R 的灰绿（roleChipColor #4E6E57）、插件名段该是 B>R 的灰青
                //（pluginChipColor #5B6472），实测两段的色相特征占比都是 0，与旁白发音人段
                // 的 RGB 完全一致——即外层灰紫把两个内层 font 一起盖掉了。
                //
                // 根因在渲染链的 span 叠加：HtmlCompat.fromHtml 产出的 Spanned 里，
                // 嵌套 font 会落成**区间互相包含**的多个 ForegroundColorSpan，再由
                // ComposeExtensions.toAnnotatedString 逐个 addStyle 到同一条 AnnotatedString。
                // Compose 对区间重叠的 span 取「列表中靠后者」，于是外层灰紫胜出。
                //（外层与内层的先后由 Spanned 的 span 顺序决定，属平台实现细节；本机无 JDK
                // 无法编译验证，故不依赖这个顺序——直接消除嵌套，让结论与顺序无关。）
                //
                // 修法：**不再套外层 font**，角色名 / 声音信息 / 插件名各自只包一层自己的 font。
                // 区间不再包含，就没有谁盖谁的问题。
                if (roleName.isNotBlank()) {
                    // 10-14 用户令「不能加粗」：角色名撤 <b>，纯色不加粗（此前 HTML 套 <b>
                    // 渲染出粗体，预览页对照后拍板撤）。区分度由颜色自己扛（深纯绿 vs 棕褐）。
                    append("<font color=\"" + ROLE_CHIP_COLOR + "\">")
                    append(roleName)
                    append("</font>")
                    // 分隔逗号留在**声音信息自己的 font 里**：不给它套 font 的话，它会落回
                    // 正文默认色，在灰绿角色名与灰紫声音信息之间冒出一个第三色的标点。
                    // （旧写法整段共用一个外层 font，逗号自然是灰紫；拆段后必须显式补上。）
                    if (voiceText.isNotEmpty())
                        append("<font color=\"" + VOICE_META_COLOR + "\">，</font>")
                }
                if (voiceText.isNotEmpty()) {
                    append("<font color=\"" + VOICE_META_COLOR + "\">")
                    append(voiceText)
                    // 11-19 用户令「配置项卡片发言人后面的 ❤️🚶😈 标记，日志声音名后面也这样跟」：
                    // 与配置卡同源同键——voice_marks.json，marksFor(voice 优先、tag 兜底)
                    //（与 ListManagerScreen.marksOf 完全同一查找口径）；emoji 跟在 voiceText
                    // 尾（= 显示名后），仍在声音信息自己的 font 里，与后续参数逗号不混段。
                    // 每请求读一次该 JSON（几百字节，与逐请求查库同量级，可接受）；
                    // readAll 内部已 try/catch，读失败=无标记，不拦合成。
                    val markEmoji = VoiceMarksFile.emojiOf(
                        VoiceMarksFile.marksFor(
                            SpeechRuleIds.RULE_ID,
                            config.speechInfo.tag,
                            config.speechInfo.voice,
                        )
                    )
                    if (markEmoji.isNotEmpty()) append(" ").append(markEmoji)
                    append("</font>")
                }
                if (paramsInfo.isNotEmpty()) {
                    append("<font color=\"" + VOICE_META_COLOR + "\">，")
                    append(paramsInfo)
                    append("</font>")
                }
                // 插件名小牌缀行尾（10-10 用户令）：插件驱动的配置才显示；本地音效无插件名不加。
                // 限字数复用「限制显示名称长度」滑杆（与显示名同一上限），超出「…」。
                // pluginId→插件名缓存：configInfo 每请求拼装一次，查库不能逐请求走；
                // 插件名运行期不变，ConcurrentHashMap 常驻即可（插件总量两位数，无泄漏之忧）；
                // 查不到(含已删插件)也缓存空串，防止每请求重复打库
                (config.source as? PluginTtsSource)?.let { src ->
                    val pname = pluginNameCache.computeIfAbsent(src.pluginId) { pid ->
                        runCatching { dbm.pluginDao.getByPluginId(pid)?.name ?: "" }
                            .getOrDefault("")
                    }
                    if (pname.isNotBlank()) {
                        val pnameFull = pname.replace('|', '｜')
                        // 插件名=全角括号备注语缀尾（10-10 用户令「（豆包-猫箱）」，重落：
                        // 首落改动被他窗连带收走后丢失——当时核对的只是 LogScreen 部分）。
                        // 附属信息不与角色名平级抢视觉；渲染侧插件牌底色已撤、灰青字保留。
                        // 10-11 用户令：撤插件名前的全角空格（原为 "　<font…>（"）——
                        // 括号本身就是分隔符，插件名又自带灰青色，三重分隔里那个空格多余；
                        // 且它占一个全角宽，窄屏上白白挤掉正文的换行空间
                        // 11-10 二十五改（用户令「英文应该能显示 8 个字母，后面是特殊符号的也不要显示；
                        // 其他地方的插件名也这样处理，比如日志等」）：
                        // 截取口径从「码点 4」改为**按显示宽度 8**（中文 4 字 / 英文 8 字母 / 混排按实宽）。
                        // 原 limitDisplayLength(4) 对中英一视同仁，英文只显示 4 个字母、宽度浪费一半；
                        // 且「剪映（需填变量）」会被切成「剪映（需」以外的怪形状。
                        // 11-10 再改（用户令「遇到括号或者其他符号后面跟的内容就直接留前面的」）：
                        // limitByDisplayWidth 改为**遇符号即切**——剪映_v12→剪映、讯飞（Pro）→讯飞；
                        // 连字符 '-' 例外不切（豆包-猫箱、萧文-超拟人是真实名）。
                        // 不补省略号，与 10-06 口径一致；括号仍留在 font 内部（避免两截色）。
                        val pnameLimited = pnameFull.limitByDisplayWidth()
                        append("<font color=\"" + PLUGIN_CHIP_COLOR + "\">（")
                        append(pnameLimited)
                        append("）</font>")
                    }
                }
            }
            meta
        } else ""
    }

    private fun RequestPayload.text(): String = textOnly() + "<br>" + configInfo()

    // 是否「源错误」（插件/JS 引擎抛出的错，即朗读源本身的问题）：10-12 用于给失败条选首行文案
    //（源错误：… / 获取失败：…）。判据=cause 链里出现 Rhino 的异常类型——插件调用经
    // JavaException/EvaluatorException 桥上来，应用层归因（解析/超时/网络）不会带这两类
    //
    // 11-22 02:4x（用户实报「源错误：NetUnknownHostException：…」，问「这俩失败啥意思」）：
    // **网络类异常即使跨了 JS 边界也不算源错误**。
    //
    // 现场：纳米AI36 插件在 JS 里调 JsNet.httpPost → drake 抛 NetUnknownHostException →
    // 异常往上传时被 Rhino 包成 JavaException ⇒ 按旧判据 `org.mozilla.javascript` 命中
    // ⇒ 首行写成「源错误」。可这是**手机 DNS 解析失败**（api.so.n.cn 解析不了），
    // 跟「朗读源（插件）坏了」是两回事——用户看到「源错误」会去查插件配置，方向全错。
    //
    // 判据：先认网络故障，直接返回 false（走「获取失败」）。网络故障清单与 friendlyCause
    // 的归因一一对应（java.net.* + drake 的 Net* 类名），两处必须同口径。
    //
    // ===== 11-22 03:3x（用户拍板「是否算源错误你定吧」）：引擎失效 → 源错误 =====
    //
    // 用户原话「我都不知道啥是源错误」——说明这个二分本身没解释清楚。先把口径写明白：
    //   · 源错误   = **朗读源（插件/引擎）自己坏了**。删掉重试不会好，要去看插件配置/换音色。
    //   · 获取失败 = **应用层归纳的故障**（网络/超时/返回格式）。多数重试一下就好。
    // 二分的目的只有一个：告诉用户该去查什么。所以判据不该是技术性的「有没有跨 Rhino」，
    // 而该是「这个错重试会不会自愈」。
    //
    // 据此把两类**引擎失效**并入源错误（此前都走「获取失败」，方向带偏）：
    //   ① `Object PluginJS not found`（TtsPluginEngineV2.pluginJsObj）——插件 JS 对象没了，
    //      引擎实例失效，重试拿到同一个脏实例仍会失败；
    //   ② `Engine not initialized: <pluginId>`（PluginTtsProvider.getStream）——
    //      provider 的 mEngine 为 null，同样实例级失效。
    // 11-15 整章无声那次就是这样：13 个插件全报 PluginJS not found，却标成「获取失败」，
    // 排查时先去查了网络与密钥，绕了很久（归档 011 有记录）。
    //
    // 实现上用**消息文本**判（这两条都是 `IllegalStateException`，类名区分不出来），
    // 判据收得很紧：必须同时命中 `IllegalStateException` + 上面两条固定文案之一，
    // 避免把插件自己抛的同名文本误判（插件异常经 Rhino 包装，simpleName 是 JavaException，
    // 但消息里可能抄了同样的字——所以额外要求 cause 链里**没有** Rhino 包装层之外的业务异常）。
    private fun isSourceError(t: Throwable?): Boolean {
        var cur = t
        var depth = 0
        var sawRhino = false
        while (cur != null && depth++ < 16) {
            val n = cur.javaClass.name
            val simple = cur.javaClass.simpleName
            // 网络层故障优先判定：跨没跨 JS 边界都归「获取失败」
            when {
                cur is java.net.UnknownHostException -> return false
                cur is java.net.ConnectException -> return false
                cur is java.net.SocketTimeoutException -> return false
                cur is java.net.SocketException -> return false
                cur is javax.net.ssl.SSLException -> return false
                simple == "NetUnknownHostException" -> return false
                simple == "NetConnectException" -> return false
                simple == "NetSocketTimeoutException" -> return false
                simple == "NetworkingException" -> return false
            }
            // 引擎失效：朗读源自己坏了（见上方 11-22 03:3x 注释）
            if (cur is IllegalStateException) {
                val m = cur.message.orEmpty()
                if (m.contains("PluginJS` not found") || m.contains("Engine not initialized")) return true
            }
            if (n.startsWith("org.mozilla.javascript")) sawRhino = true
            cur = cur.cause
        }
        return sawRhino
    }

    // 失败原因归因：把异常类型/HTTP状态码翻译成用户可读文本。
    // ⚠️ 判定优先级（10-12 修正）：**消息里的 HTTP 状态码先于异常类型**——原实现沿链边收
    // 消息边做类型判定，链里一旦撞上 JSONException 就直接返回「返回内容解析失败」，
    // 把外层消息里明写的 404/401 盖掉。10-12 用户实拍实锤：插件原文
    // 「通义千问免登录认证下载失败… Body is not a String, HTTP-404=」被应用层总结成
    // 「获取失败：返回内容解析失败」，排障直接跑偏（真因是插件远端 404）。
    // 现顺序：超时类型 → 消息里的状态码 → 异常类型 → 消息关键词 → 原文兜底
    private fun friendlyCause(t: Throwable?): String {
        if (t == null) return getString(R.string.systts_log_cause_unknown)

        val chain = ArrayList<Throwable>(4)
        var cur: Throwable? = t
        while (cur != null && chain.size < 16) {
            chain.add(cur)
            cur = cur.cause
        }
        // ① 超时类型无歧义，优先定性
        if (chain.any { it is java.net.SocketTimeoutException }) {
            return getString(R.string.systts_log_cause_timeout)
        }
        // ①-b 11-22 03:3x：**引擎失效**排在状态码之前。
        //
        // 为什么必须最前：这类异常的 message 里常带插件 id / 段号（如
        // `Engine not initialized: nami.ai.…#132`），里面可能出现 5xx 数字，
        // 会被下面的 ② 状态码正则抢走报成「服务端错误」——而真因是引擎没了，
        // 与服务端毫无关系。判据同样用固定文案（与 isSourceError 同一处口径）。
        if (chain.any { c ->
                c is IllegalStateException && c.message.orEmpty().let {
                    it.contains("PluginJS` not found") || it.contains("Engine not initialized")
                }
            }
        ) return getString(R.string.systts_log_cause_engine_invalid)

        val msg = chain.joinToString(" ") { it.message.orEmpty() }
        // ② 消息里的 HTTP 状态码（插件原文常把真实码写在外层消息里）
        if (Regex("(?<![0-9])(401|403)(?![0-9])").containsMatchIn(msg))
            return getString(R.string.systts_log_cause_auth)
        if (Regex("(?<![0-9])429(?![0-9])").containsMatchIn(msg))
            return getString(R.string.systts_log_cause_rate_limit)
        if (Regex("(?<![0-9])404(?![0-9])").containsMatchIn(msg))
            return getString(R.string.systts_log_cause_not_found)
        if (Regex("(?<![0-9])5[0-9]{2}(?![0-9])").containsMatchIn(msg))
            return getString(R.string.systts_log_cause_server)

        // ③ 异常类型
        if (chain.any { it is org.json.JSONException })
            return getString(R.string.systts_log_cause_parse)
        if (chain.any { it is java.io.FileNotFoundException })
            return getString(R.string.systts_log_cause_not_found)
        if (chain.any { it is java.net.UnknownHostException })
            return getString(R.string.systts_log_cause_no_network)
        if (chain.any { it is java.net.ConnectException || it is javax.net.ssl.SSLException })
            return getString(R.string.systts_log_cause_connect)
        // ===== 11-22 02:4x（用户实报「源错误：NetUnknownHostException：com.drake.net…」）：drake 网络异常归因 =====
        //
        // 现场（01:45:28 真机）：
        //   源错误：NetUnknownHostException：com.drake.net.exception.NetUnknownHostException:
        //           Unable to resolve host "api.so.n.cn": No address associated with hostname
        // 这是**手机解析不了域名**（DNS 失败），却报了「源错误」（=朗读源自己的问题），
        // 且原因文本是兜底拼的 Java 类名 + 全限定名，用户看不出是网络问题。
        //
        // ## 为什么上面的 UnknownHostException 一条没拦住
        // JsNet 的网络走 drake（`com.drake.net`），它把 OkHttp 的原始异常**包成自己的子类**
        // 再抛：NetUnknownHostException / NetConnectException / NetSocketTimeoutException
        // 全部 `extends HttpFailureException extends NetException extends IOException`，
        // 与 `java.net.*` **没有继承关系**。更关键的是 drake 抛 NetUnknownHostException 时
        // 构造参数 cause 传的是 **null**（见 NetOkHttpInterceptor 的
        // `throw new NetUnknownHostException(build, e.getMessage(), null)`），
        // 原始 java.net.UnknownHostException 根本不在 cause 链里 ⇒
        // `chain.any { it is java.net.UnknownHostException }` 永远 false。
        // 即：**「网络不通」这条中文归因从 drake 接入起就是死代码**，一次都没生效过。
        //
        // ## 为什么按类名字符串匹配，而不是 import 后判类型
        // 本文件在 app 模块，drake 是 lib-script 的实现细节；这里只认异常**类名**，
        // 不引入对 com.drake 的编译期依赖（换网络库/版本升级都不会编译失败）。
        // 判据取 simpleName 全等，不做 contains——避免把用户插件里恰好叫这名子的
        // 自定义异常误判（插件异常经 Rhino 包装，simpleName 是 JavaException）。
        val simpleNames = chain.map { it.javaClass.simpleName }
        fun hasName(name: String) = simpleNames.any { it == name }
        if (hasName("NetUnknownHostException")) return getString(R.string.systts_log_cause_no_network)
        if (hasName("NetSocketTimeoutException")) return getString(R.string.systts_log_cause_timeout)
        if (hasName("NetConnectException")) return getString(R.string.systts_log_cause_connect)
        // 11-22 00:1x（用户实报两条预合成失败格式不一致）：补 SocketException 归因。
        //
        // 现场：同一段（第 60 段）连出两行，格式却完全不同——
        //   00:05:11 预合成失败（第 60 段）：WrappedException：Wrapped java.net.SocketException:
        //            Software caused connection abort (nami.ai…#132)
        //   00:05:42 预合成失败（第 60 段）：超时
        // 前者走 ErrorEvent.Request 的 friendlyCause，而链里没有 SocketException 一项
        // ⇒ 掉到 ⑤ 兜底直接吐 Java 类名+原始消息；后者走 ErrorEvent.RequestTimeout 的
        // 硬编码「超时」。两条并排看像两个系统输出的，用户无从判断严重程度。
        //
        // SocketException = 连接被对端/本地网络中断（连接 abort、broken pipe、
        // connection reset），与 ConnectException（连不上）同属网络层可归因故障，
        // 归到「连接失败」即可——底层原文仍是排查线索，DEBUG 日志里有完整的。
        if (chain.any { it is java.net.SocketException })
            return getString(R.string.systts_log_cause_connect)

        // ④ 消息关键词
        if (Regex("(?i)timed?\\s?out").containsMatchIn(msg))
            return getString(R.string.systts_log_cause_timeout)
        if (Regex("(?i)json|unexpected token").containsMatchIn(msg))
            return getString(R.string.systts_log_cause_parse)

        // ⑤ 归不到已知类型时带出异常原文：只报类名（如 IllegalStateException）无法定位，
        // 09-17 实报「获取失败：IllegalStateException」看不出是引擎没找到还是别的
        // 限 120 字：足够露出 PluginTtsSource 的 pluginId（前缀引擎查找失败时靠它定位）
        //
        // 11-22 00:1x（用户实报格式不一致）：兜底输出也做清洗——
        // ① 去掉脚本引擎的包装层类名（WrappedException / ScriptException 等），它们
        //    对用户零信息，还挤占 120 字额度：现场「WrappedException：Wrapped java.net.
        //    SocketException: …」里两个 Wrapped 都是包装产物，真实类型藏在第三层；
        // ② 消息里的全限定类名去掉包名（java.net.SocketException → SocketException），
        //    保持与其它归因同一「短语」气质，不至于一眼就是 Java 堆栈。
        val cleanType = t.javaClass.simpleName
            .takeIf { it.isNotBlank() && !it.contains("Wrapped", ignoreCase = true) }
            ?: chain.firstOrNull { c ->
                val n = c.javaClass.simpleName
                n.isNotBlank() && !n.contains("Wrapped", ignoreCase = true)
            }?.javaClass?.simpleName
            ?: "未知错误"
        val cleanMsg = msg
            .replace(Regex("Wrapped\\s+"), "")
            // 11-22 02:4x（用户实报「源错误：NetUnknownHostException：com.drake.net…」）：
            // 包名剥离从「白名单 java/javax/kotlin/android」改为**任意全限定类名**。
            //
            // 旧白名单漏了所有第三方库：现场消息里的 FQCN 是
            //   com.drake.net.exception.NetUnknownHostException
            // 剥不掉包名 ⇒ 一行里类名出现两遍（首段 cleanType 一遍、消息里 FQCN 一遍），
            // 且挤占 120 字额度。
            //
            // ⚠️ 判据必须锚定「以类名结尾」：包名段的**首字母一律小写**，最后一段
            // （类名）**首字母大写**——`(?:[a-z][a-z0-9_]*\.)+[A-Z]`。
            // 曾写成 `(?:[a-z][a-z0-9_]*\.)+` 不加末段约束：**域名被当成包名剥掉**，
            // `api.so.n.cn` → `cn`（域名是 DNS 故障唯一的现场线索，剥了等于毁证据）。
            // 域名各段全小写、没有大写类名结尾，加末段约束后天然不受影响。
            .replace(Regex("\\b(?:[a-z][a-z0-9_]*\\.)+[A-Z][A-Za-z0-9_$]*"), "")
            .trim()
        // 剥完包名后常出现「类名：类名: 原文」的重复首段（cleanType 已经给了类名），
        // 去掉消息里那个重复前缀，只留真正的原因文字。
        val dedupMsg = cleanMsg
            .removePrefix("$cleanType：")
            .removePrefix("$cleanType:")
            .trim()
            .trimStart('：', ':')
            .trim()
        return if (dedupMsg.isBlank()) cleanType
        else cleanType + "：" + dedupMsg.take(120)
    }

    private fun normalEvent(e: NormalEvent) {
        // 11-16（日志顺序修复）：后台预热批次的合成事件**不落日志页**。
        //
        // 为什么：预热与播放共用同一条 requestAndProcess 管线，未命中时它照样派发
        // Request / ReadAllFromStream。真机实证 02:12:10.092–21.901 那 12 秒：
        // 日志页先后冒出 5 张「请求音频」卡（parTotal 为空、无段号），全部来自预热；
        // 用户正在听的段 13 的卡直到 22.348 才出现，排在它们后面 —— 看起来就是
        // 「日志顺序不对」，实际是**别的请求的卡插进了播放卡该在的位置**。
        //
        // 预热的进度信息没有丢：合成器仍在 DEBUG 日志里打
        // 「preloadSegments: concurrency=N, segments=M」与「preload done: ok=x/M」，
        // 那是给排查用的工程日志，不属于「用户这一耳朵听到了什么」。
        //
        // ⚠️ 11-16 用户令（「预热的文字也得有日志，比如连续几段、有请求、有状态显示」）：
        // 上面「一律不落页」的口径只保留给**成功的**预热请求——它们确实不该冒充播放卡。
        // 但预热**失败**必须可见：真机 06:40:18–06:46:07 预热撞串行门后进 6 分钟重试链，
        // 全程日志页一片空白，用户完全不知道后台正在干什么，体感就是「假死」。
        // 失败走 errorEvent 出红色失败行。
        // ⚠️ 11-16 晚用户令（撤回成功汇总行）：preloadBatchSummary 的「预合成完成」行
        // 在多音色段（一段拆对话+旁白两笔）会按「段号+tag」各报一次，用户看到
        // 「同一片段预合成两遍」的观感；且预热进度已有 DEBUG 工程日志兜底。
        // 成功的预热一律不落页，只有失败可见。
        // ⚠️⚠️ 11-21 22:5x 终裁（用户「我只是想要个正常的日志，重复的我不要，一段一张卡」，
        // 推翻同日 14:5x「备货卡也显示」）：预热事件一律不落日志页——
        // 备货进度看通知栏「预加载 第N章 x/y 段」，预热失败仍走 errorEvent 红行。
        // 播放笔到点打唯一一张卡；命中 synth_cache 时成功子行标「预合成」秒回。
        // preloadFilterDisabled 哨兵撤除，下方过滤恢复生效。
        // ===== 22:5x 终裁（用户令）：预加载卡**整卡不进日志页** =====
        //
        // 用户原话：「因为这个卡出现，上方显示章节都错乱了。我感觉不需要显示，
        //   他又不发声音。到合成章节的时候再出现。」「另一个保留」（失败卡保留）。
        //
        // ## 沿革（三段，别再翻回去）
        //   · 11-21 22:5x：预热事件一律不落页（用户：一段一张卡，重复的不要）；
        //   · 11-22 14:1x：改成「放出来，只放有真实产出的」（用户：z阅读时代就这样，
        //     我喜欢看合成到哪）；
        //   · 11-22 22:5x：**又改回不落页**（本次）。原因不是"重复"，是**插流导致吸顶串位**：
        //     跨章备货卡（isPreload）按时间插在播放卡中间，吸顶「跟随滚动」跟着它
        //     跳到别的章——用户看到的就是「正在播放第4章，顶上却显示第5章」。
        //     而这张卡本身**不发声音、不产生可听结果**，占流只有一个害处。
        //
        // ## 现在的口径（23:2x 收窄——用户「我说的只有第五章那一条」）
        // 上版把**所有**预加载卡都拦了，改过了头。用户实指的只有**跨章**那一类：
        // 播第4章时冒出「第5章 戒指」，卡片本身没错（真合成），**位置**错了。
        // 所以只拦「预加载 + 章名 ≠ 正在播放的章」，同章备货卡照旧显示：
        //   · 跨章预加载（本章在播、备的是别的章）→ Request/ReadAllFromStream/中间行**全 return**；
        //   · 同章预加载（滚动补货，备的就是正在听的这章）→ **照旧出卡**，不影响吸顶；
        //   · **失败照旧保留**：走 errorEvent 的 `预合成失败（第 N 段）` WARN（用户「另一个保留」）。
        //
        // 「到合成章节的时候再出现」也就自动成立：播放进入第5章后 lastPlayChapter 变成
        // 第5章，第5章的备货卡不再算跨章、重新可见。
        //
        // ⚠️ 别再把口径放宽成「所有预加载卡全拦」：会把同章滚动补货的可见性一起干掉，
        // 而用户明确只嫌那一张跨章卡。
        // ⚠️ 也别整体改回 11-22 14:1x 的「全放」：跨章卡插流会带跑吸顶章节。
        val preloadFilterDisabled = false
        if (!preloadFilterDisabled) {
            val req = when (e) {
                is NormalEvent.Request -> e.request
                is NormalEvent.ReadAllFromStream -> e.request
                is NormalEvent.StandbyTts -> e.request
                is NormalEvent.HandleStream -> e.request
                else -> null
            }
            if (req != null && req.isPreload) {
                // 跨章 = 这张备货卡属于「不是当前正在播放的那一章」。
                // lastPlayChapter 为空（还没播过）时无法判断，按不跨章处理（保守放行）。
                val crossChapter = lastPlayChapter.isNotBlank() &&
                    req.chapterTitle.isNotBlank() &&
                    req.chapterTitle != lastPlayChapter
                // ===== 11-23 19:5x（用户令，推翻 11-22 22:5x「跨章备货卡整卡不落页」）：=====
                // 用户原话「希望书籍各段按顺序合成的日志都显示，关键是按正文顺序」。
                // 当时拦它的唯一理由是「时间序插流把吸顶带跑」；日志页已改成按
                // 书→章→段 排（LogScreen.build 11-23 19:5x），备下一章的卡会规矩地
                // 落在下一章那一段下面，吸顶跟着可见卡片走，不会串位。
                // 因此这里**不再整卡丢弃**；crossChapter 仍算出来，留给失败行归类用。
                @Suppress("UNUSED_VARIABLE")
                val crossChapterKept = crossChapter
            }
        }

        when (e) {
            is NormalEvent.Request ->
                if (e.retries > 0) {
                    // 重试行（10-11 用户令修正）：正文**必须保留**「第 N 次重试」字样——
                    // 行头「重试N」丸的判据是 pillOf 从 message 里正则取「第 (\d+) 次」，
                    // 前一轮把正文撤成空串（logW("")）导致丸也推不出来，真机上表现为
                    // 「只有时间戳、下面空白」的一行（10-11 用户实报）。
                    // 现口径：服务端保留原文供丸解析，**渲染层对重试行不画正文**
                    //（丸已表达同一信息，见 LogScreen 裸行分支），两处不重复、也不空行。
                    //
                    // 11-21 22:5x 修（用户「这个不知道是重试啥」）：重试行此前不打 MDC——
                    // 落盘后 reqId/书章/段号全空成无主裸行（system_tts.log 实锤
                    // `| § |  |  | … | 开始第 1 次重试`），既挂不到卡下也看不出在重试哪句。
                    // 与请求行同一套 MDC（try/finally 对齐，防残留串值），重试行就能
                    // 挂回自己那张卡、带上段号与书章。
                    val configId = (e.request.config.tag as? SystemTtsV2)?.id ?: 0L
                    try {
                        org.slf4j.MDC.put("configId", configId.toString())
                        if (e.request.roleName.isNotBlank())
                            org.slf4j.MDC.put("roleName", e.request.roleName)
                        if (e.request.bookName.isNotBlank())
                            org.slf4j.MDC.put("bookName", e.request.bookName)
                        if (e.request.chapterTitle.isNotBlank())
                            org.slf4j.MDC.put("chapterTitle", e.request.chapterTitle)
                        if (e.request.reqId.isNotBlank())
                            org.slf4j.MDC.put("reqId", e.request.reqId)
                        if (e.request.paraIndex >= 0)
                            org.slf4j.MDC.put("paraIndex", e.request.paraIndex.toString())
                        if (e.request.paraTotal > 0)
                            org.slf4j.MDC.put("paraTotal", e.request.paraTotal.toString())
                        if (e.request.isPreload)
                            org.slf4j.MDC.put("isPreload", "true")
                        logW("开始第 ${e.retries} 次重试")
                    } finally {
                        org.slf4j.MDC.clear()
                    }
                } else {
                    // "请求音频:"前缀走级别色(绿)普通, 正文 <b> 加粗, 次级信息哨兵色→石板灰；
                    // MDC 携带配置项 id + 实时角色名 供日志快捷面板定位（写完立即清理防串扰）
                    val configId = (e.request.config.tag as? SystemTtsV2)?.id ?: 0L
                    try {
                        org.slf4j.MDC.put("configId", configId.toString())
                        if (e.request.roleName.isNotBlank())
                            org.slf4j.MDC.put("roleName", e.request.roleName)
                        // 书/章（v1.7，用户 11-10「日志分小说、分章节」）：同走 MDC 落盘，
                        // 重启后旧日志行仍按书/章归组。空串不写——老的三种解析格式原样兼容
                        if (e.request.bookName.isNotBlank())
                            org.slf4j.MDC.put("bookName", e.request.bookName)
                        if (e.request.chapterTitle.isNotBlank())
                            org.slf4j.MDC.put("chapterTitle", e.request.chapterTitle)
                        // 11-13：请求实例 id 随行落盘。并发两笔时成功/失败子行靠它挂回自己
                        // 那张卡——此前只按顺序就近挂，实测错配（「爷爷，」卡上挂着
                        // 「他说，」的 0.9s/50.7KB），自己的成功行掉成孤立裸行。
                        if (e.request.reqId.isNotBlank())
                            org.slf4j.MDC.put("reqId", e.request.reqId)
                        // 11-14：段落位置随行落盘（用户令「每个请求音频日志都标 1/5」）。
                        // paraIndex 0-based；没带（旧版 U阅/第三方）时不写 MDC，
                        // 落盘该段为空、解析为 -1，渲染层不标段号——老日志行为不变。
                        if (e.request.paraIndex >= 0)
                            org.slf4j.MDC.put("paraIndex", e.request.paraIndex.toString())
                        if (e.request.paraTotal > 0)
                            org.slf4j.MDC.put("paraTotal", e.request.paraTotal.toString())
                        // 11-21 12:5x（用户令「卡片按正文顺序出现，别让吸顶章名来回跳」）：
                        // 预加载标记随行落盘。跨章备货的卡与播放卡同流按时间排，吸顶
                        // 「跟随滚动」和「正在朗读」匹配此前不区分二者，245 章预合成卡
                        // 每 2s 一张插进 244 播放卡中间 → 吸顶章名 244↔245 来回跳。
                        // 渲染层据此字段跳过预加载卡（吸顶跟随/朗读匹配），卡本身照常显示。
                        if (e.request.isPreload)
                            org.slf4j.MDC.put("isPreload", "true")
                        // 22:5x：记下「正在播放的是哪一章」——跨章预加载卡的过滤判据（见 dispatch 开头）。
                        // 只由**播放笔**（isPreload=false）更新；上面的跨章过滤已把跨章备货卡
                        // 提前 return 了，能走到这里的预加载卡都是同章货，不会污染这个值。
                        if (!e.request.isPreload && e.request.chapterTitle.isNotBlank()) {
                            lastPlayChapter = e.request.chapterTitle
                        }
                        // 11-13：登记在途请求 id —— 被打断时（破窗/onStop）据此补「已取消」子行
                        if (e.request.reqId.isNotBlank()) {
                            currentReqId = e.request.reqId
                            currentReqBook = e.request.bookName
                            currentReqChapter = e.request.chapterTitle
                            // 11-30 18:4x：播放笔单独存一份，供 logCanceled 精确收口
                            //（预加载笔不覆盖它——否则取消标记会挂到备货卡上）
                            if (!e.request.isPreload) {
                                playbackReqId = e.request.reqId
                                playbackReqBook = e.request.bookName
                                playbackReqChapter = e.request.chapterTitle
                            }
                        }
                        // ===== 11-30 02:5x（用户纠偏：备货卡回主日志，只藏让路）=====
                        //
                        // ## 上一版（11-30 00:5x）错在哪
                        // 当时用户的指令只有一句：「**让路**写太长，这卡没必要显示在主日志」。
                        // 执行时把「预热请求行 + 预热成功行」也一并塞进了 DEBUG，
                        // **超出了指令范围**。00:5x 的借口是「让路行不显示卡会挂在请求中」——
                        // 但卡片挂在请求中是因为收口行被藏了，正确做法是让让路仍然收口
                        //（它现在只进 DEBUG，主日志里的那种卡本来也不存在）。
                        //
                        // ## 实测后果（11-30 01:39–01:43 场，用户实报「日志中间缺段数」）
                        // 主日志只剩「播放现场合成」一类卡：
                        //   · 预热（真合成）→ 不出卡
                        //   · 播放命中缓存（没合成）→ 不出卡（11-22 定案，这条是对的）
                        //   · 播放现场合成 → 出卡
                        // 于是备货过程全隐身，段号连不上，看着正好像「丢段」：
                        // 该场播放 33 段里 17 段命中缓存，日志就缺了 17 张卡。
                        //
                        // ## 现行口径（三类事件分开）
                        //   · 预热请求行/成功行 = 真发生了合成 ⇒ **进主日志**（本条）
                        //   · 让路线（`预合成让路（播放优先…）`）= 什么都没发生 ⇒ 只进 DEBUG
                        //   · 命中缓存 = 没合成 ⇒ 静默（它连这一行都不会走到，见
                        //     AbstractMixSynthesizer 的 cachedPcm 提前 return）
                        //
                        // ⚠️ **预热失败照旧可见**（走 errorEvent 的红/黄行）——
                        // 那是用户 11-16 明确要求保留的（「失败了得看得见」）。
                        logI("请求音频：" + e.request.text())
                        // 11-15 晚二改：缓存命中**不额外加行**（用户令「卡片第一行已经很挤了」）。
                        // 来路改由「获取成功（预合成）：…」这一行承担 —— 它本来就渲染在卡片首行，
                        // 只把「成功」丸换成「缓存」丸，零额外高度。
                        // 降级兜底提示：规则 JS 分析失败会把文本直接投给兜底标签，
                        // 请求行与正常请求无异、看不出是兜底。判定：括号4 本职是『』括号发音人，
                        // 正常请求文本必含『』；非『』文本投给括号4 = 降级兜底。
                        // ⚠ 两个必须排除的误报源（09-17 用户实报，旧版三条都中招）：
                        // ① 重试失败切换过来的请求（failoverFromTag 非空）——旁白/正文文本本来就
                        //    不含『』，上面已有「使用兜底发音人」说明来路，再报一次是重复且错误归因；
                        // ② 规则自身会合法地把「特殊发音人=旁白」与章节标题投给括号4
                        //    （规则源码：specialSpeakerType === "旁白" ? "括号4" : "括号1"），
                        //    这类正常路由靠文本猜不出真伪 ⇒ 泛化猜测与「继承上一条原因」两档删除，
                        //    只在能证实「分析无法进行」时提示：未选当前密钥 / 密钥疑似失效。
                        //    W 级子行挂在请求行下，不写持久化文件。
                        if (e.request.config.speechInfo.tag == "括号4"
                            && !e.request.text.contains('『')
                            && e.request.failoverFromTag == null
                        ) {
                            val reason = SysttsLogger.lastWarnReason()
                            // 10-06 收紧：去掉裸「失效/无效」——规则的数据质量消息（「字段无效」「包含
                            // 无效数据」）密钥明明是好的也被判成密钥问题；真密钥故障的消息必带
                            // 「密钥」字样或 401/403/英文鉴权词，照旧能报
                            val authLike = reason != null &&
                                Regex("(?i)密钥|api[ _-]?key|401|403|unauthor|forbidden|denied|invalid")
                                    .containsMatchIn(reason)
                            // 「未选当前密钥」分支已撤（10-13 晚）：规则侧空池本就打灰字
                            // 「未启用密钥：跳过分析，直接用兜底发音人」，这条 W 级子行跟在
                            // 每条兜底请求下重复报同一件事（实测日志一行兜底两处提没钥）。
                            // 只留「密钥疑似失效」（reason 带 401/403 等鉴权词时）——那是灰字没有的信息
                            if (reason != null && authLike) logChild(
                                LogLevel.WARN,
                                getString(R.string.systts_log_fallback_key_bad, reason)
                            )
                        }
                    } finally {
                        org.slf4j.MDC.remove("configId")
                        org.slf4j.MDC.remove("roleName")
                        org.slf4j.MDC.remove("bookName")
                        org.slf4j.MDC.remove("chapterTitle")
                        org.slf4j.MDC.remove("reqId")
                        // 11-21 14:1x（真机实锤「244 章段卡标 4/81」）：paraIndex/paraTotal/
                        // isPreload 也必须清——MDC 是线程级 ThreadLocal，本笔没写就是**上
                        // 一笔的残留值**（同一 worker 线程先后跑 245 章预加载与 244 章滚动
                        // 预热，前者 paraTotal=81 残留到后者落盘）。清理面必须与 put 面
                        // 完全对齐，漏一个就是跨请求串值。
                        org.slf4j.MDC.remove("paraIndex")
                        org.slf4j.MDC.remove("paraTotal")
                        org.slf4j.MDC.remove("isPreload")
                    }
                }


            is NormalEvent.DirectPlay -> logI(
                "直接播放：" + e.request.text()
            )

            is NormalEvent.ReadAllFromStream -> {
                if (e.size > 0) {
                    // 冒号前后同字重(用户:获取成功行不要加粗)，整行走 SUCCESS 石板灰。
                    // 尾段无汉字标签（10-10 用户令「别加大小和耗时了」）+耗时秒留一位
                    //（用户拍板甲案：1079ms→1.1s；<1s 显 0.6s，≥10s 照常 12.3s）
                    val costSec = e.costTime / 1000.0
                    val costText = String.format("%.1fs", costSec)
                    // 11-15 晚二改：命中缓存出「获取成功（…）：」行（11-16 终稿「预合成」）——渲染层据此把「成功」丸
                    // 换成「缓存」丸（同一行，不新增高度）。用户令「日志卡片第一行已经很挤了」，
                    // 所以不再为命中加子行，改动只落在这一行的前缀 + 丸上。
                    //
                    // 11-16 三改（用户终令「去掉 pcm 的大小耗时」）：**缓存命中行不再带大小+耗时**。
                    //（沿革：「（缓存）」→「（本地缓存）」→「（UTTS缓存）」→ 11-16 终稿「（预合成）」，见下方 cacheMark。）
                    // 沿革：11-16 曾给缓存行加「（PCM）」标注以区分口径，但用户反馈术语看不懂、
                    // 还把首行挤到折行。深究后两个数字对缓存行**都没有信息量**：
                    //   耗时恒 0.0s（本地读盘毫秒级，没意义）；
                    //   大小曾被当成「解码后 PCM」（⚠️ **该结论 11-28 十改已证伪**，见下方）。
                    //   实际 `e.size` 是插件交回来的**原始网络流字节**（解码前采集），
                    //   缓存命中之所以没有下载量，是因为根本没走网络。
                    // 缓存行保留的就是有信息量的部分：「缓存」丸（来路）+ 段号（位置）。
                    // 现场合成行照旧「大小 · 耗时」，两者口径从此天然分开，无需标注。
                    // 11-16 六改（用户终令「pcm 那种都要显示：获取时间、大小、pcm 标识；
                    // 获取时间是 0 才不显示获取时间」）：恢复缓存行的大小显示。
                    //
                    // 最终口径：
                    //   现场合成 → `44.5 KB · 2.1s`
                    //   预合成   → `278.7 KB（预）`        （耗时 0.0s ⇒ 不显示耗时）
                    // 标的是「（预）」不是「（PCM）」：用户 11-16 明确 PCM 术语看不懂，
                    // 而「预」与前缀「（预合成）」同义——一眼看出这段是提前做好的，
                    // ⚠️ 此处原写「大小同为解码后音频、不可比」——**该结论已证伪**（11-28 十改），
                    // 两者都是网络原始字节，口径本来就一致，不需要标识。
                    //
                    // 为什么耗时 0 就不显示：`0.0s` 恒等于「没花时间」，写出来只占宽度、
                    // 还会把首行挤到折行（用户 11-16 实报「一行放不下放两行」）。
                    // 判据用 e.costTime == 0 而不是 fromCache——真实秒回也可能真有耗时。
                    //
                    // 11-16 七改（用户选 A）：**去掉大小后的「（预）」**。
                    // 病根不是宽度不够，是同一个信息说了三遍——行首「（预合成）」、
                    // 丸「预合成」、大小后「（预）」；实拍折行是 FlowRow 元素多导致的，
                    // 不是这一行字太多。去掉后缀即可：
                    //   预合成行 → `278.7 KB`（耗时 0 已隐藏）
                    //   现场合成 → `44.5 KB · 2.1s`（不变）
                    // 来历仍由行首「（预合成）：」+「预合成」丸两处表达，不丢信息。
                    // 为什么不缩字号：LOG_AUX_SIZE=12sp 是时间/状态丸/段号/耗时四处共用，
                    // 单独缩它违背 10-13「胶囊后边的文字大小跟时间要一致」的定案。
                    // 11-17 八改（用户令「预合成卡片的音频大小不要写」）：
                    // 预合成行只剩 prefix「获取成功（预合成）：」+ 丸，**大小与耗时都不显示**。
                    // 理由（当时）：预合成的大小是解码后 PCM…（⚠️ 该结论 11-28 十改已证伪）；
                    // 且「这段是提前做好的」已由行首「（预合成）」+「预合成」丸两处表达，
                    // 大小对判断「这段能不能直接播」没有信息量。现场合成行照旧「大小 · 耗时」。
                    // ===== 11-28 十改（用户令「现在怎么全是 pcm，都没有 KB 大小？想知道获取音频
                    // 的大小怎么处理？有时候想看看是否耗流量」）：**恢复显示大小 + 耗时** =====
                    //
                    // ## 先改正上一版（九改）的错误结论
                    // 九改撤掉大小，注释里写的理由是「`e.size` 是解码后的 PCM，不是流量」。
                    // **这个判断是错的**，已用真机历史数据证伪：
                    //
                    // `e.size` 来自 `DefaultResultProcessor.getAudioStream()`：
                    //     val bytes = it.readBytes()            // ← 在 decode() **之前**
                    //     dispatchOrdered(NormalEvent.ReadAllFromStream(request, bytes.size, …))
                    // 即「插件交回来的原始网络流长度」——**正是流量口径**，不含解码/重采样。
                    //
                    // 数据验证（`/root/logsnap-1123-2235/system_tts.log` 98 条带大小的真实记录）：
                    // 按**正文长度估音频时长**，再比「若为 PCM 应有的大小」（48k/16bit/单声道≈96KB/s）
                    //   正文 27 字≈6.0s ⇒ PCM 应≈564KB，实测记录 27.8KB（比值 0.05）
                    //   正文 127 字≈28.2s ⇒ PCM 应≈2653KB，实测记录 168.1KB（比值 0.06）
                    // 比值稳定在 **3%~7%**——正是「压缩流 vs PCM」的典型压缩比（≈15:1）。
                    // 若真是 PCM，比值应接近 1 ⇒ 实测不是。
                    //
                    // ## 九改为什么会被误导
                    // 唯一那条看着像 PCM 的样本是 `287.9 KB · 1.5s`（≈192 KB/s，恰好像
                    // 48k/16bit/双声道 PCM）。但那是巧合，拿它当通例就错了。
                    // ⚠️ 也别用「大小÷耗时」的 KB/s 分布当证据：耗时是**网络请求时间**、
                    // 不是音频时长，比值本就分散，那个论证不成立（本人 11-28 一度误用，已撤回）。
                    // 教训：**用单条样本、或用错分母反推口径都会错**。
                    //
                    // ## 现在的口径（恢复，与九改前一致）
                    //   现场合成 → `27.8 KB · 1.8s`
                    //   预合成命中 → 空（没下载、也没耗时，显示 0 反而误导）
                    // 大小＝本次实际下载字节，可直接用来判断耗流量；耗时＝墙钟时间，
                    // 两者是不同维度，并排显示不冲突（用户 11-28 确认要这个格式）。
                    //
                    // ## 沿革（别再反复）
                    // 11-16 缓存行去掉大小耗时 → 六改恢复「大小+（预）」→ 七改去掉「（预）」
                    // → 11-17 八改预合成行大小耗时全不显示 → 11-28 九改误判「是PCM」全撤
                    // → **11-28 十改：恢复（已证伪九改的前提）**。
                    // ## 与「缓存文件大小」不是一回事（别混）
                    // 用户 11-28 追问「TTS 的缓存文件不都是 pcm 吗？你咋区分的？」——问得好，
                    // 两个数字**采集位置不同**，差一个数量级是正常的：
                    //   ① e.size = `DefaultResultProcessor.kt:320` 的 `it.readBytes()` 长度，
                    //      在 `decode()` **之前** ⇒ 插件交回来的**原始网络流**（讯飞/百度/微软
                    //      返回的多是 mp3 类压缩格式）⇒ 这才是「流量」。
                    //   ② `audio-cache/*.wav` = 解码后的 **PCM**，48kHz/16bit/单声道
                    //      ≈96 KB/s 恒定码率（实测 8.12s → 779256B，正好 96KB/s）。
                    // 实测对照（老日志 98 条，按正文长度估音频时长再比 PCM 应有大小）：
                    //   正文 27 字≈6.0s ⇒ PCM 应≈564KB，日志记 27.8KB（比值 0.05）
                    //   正文 127 字≈28.2s ⇒ PCM 应≈2653KB，日志记 168.1KB（比值 0.06）
                    // 比值稳定在 **3%~7%**，正是「压缩流 vs PCM」的典型压缩比（≈15:1）。
                    // ⚠️ 若比值接近 1 才说明 e.size 是 PCM——实测不是。
                    // （曾用「大小÷耗时」的 KB/s 分布来论证，**那个论证无效**：
                    //  耗时是网络请求时间不是音频时长，比值本就分散，不能作证据。）
                    //
                    // ## 单位：**KB（大写，÷1024）**——用户 11-28 定稿
                    // 沿革：用户先说「kb 的大小写你要标准」→ 我改成 ÷1000 标 kB（SI 严格标准）；
                    // 用户随后定：「还是大写的 KB 吧，我看手机上都这样提示」。
                    //
                    // 为什么 ÷1024 配大写 KB 是**自洽**的：
                    //   · 严格标准里 `kB`=1000 B（SI）、`KiB`=1024 B（IEC），`KB` 未被定义；
                    //   · 但 Android 官方 `Formatter.formatFileSize()` 走 1000 进制小写 kB，
                    //     而手机上主流 App（微信/QQ/文件管理器）走 **1024 进制 + 大写 KB**
                    //     （Windows 惯例）。用户要的是后者——与他手机上其他地方一致。
                    //   · 因此数值与符号同源（都按 1024/二进制约定），语义一致、不会被读错。
                    // ⚠️ 前提是**除数与符号必须配套**：÷1024 只能配 KB/KiB，÷1000 只能配 kB。
                    //    将来若要严格合规，就整组换成 ÷1024 标 KiB（或 ÷1000 标 kB），别只改一半。
                    val sizeText = if (e.size > 0) {
                        val k = e.size / 1024.0
                        String.format("%.1f KB", k)
                    } else ""
                    val detail = when {
                        // 命中预合成缓存：没有下载、没有耗时，两个数都不显示
                        e.request.fromCache -> ""
                        // 有大小有耗时：`大小 · 耗时`
                        sizeText.isNotEmpty() && e.costTime > 0L -> "$sizeText · $costText"
                        sizeText.isNotEmpty() -> sizeText
                        e.costTime > 0L -> costText
                        else -> ""
                    }
                    // 11-16 终稿（用户定「预合成」）：前缀定为「（预合成）」。
                    // 沿革：「（缓存）」歧义（U阅 也有缓存）→「（本地缓存）」仍歧义
                    //（「阅读端也有本地缓存呀」）→「（UTTS缓存）」没说来历 →
                    // 定稿「预合成」：讲**来历与意义**，不讲归属——
                    // 这段音频在播到它之前就由批量预热/上次朗读提前合成好了
                    //（预"是相对播放进度，不是相对当天），命中即取成品，秒回零流量。
                    // 与「现场合成」成对：预合成=之前做好的，成功=现在现做的。
                    val cacheMark = if (e.request.fromCache) "（预合成）" else ""
                    // ===== 11-30 02:5x：预热成功行恢复进主日志（用户纠偏）=====
                    // 与请求行成对（见 Request 分支的长注释）。两处必须同时恢复：
                    // 只恢复请求行会留下「请求中」的永久卡，只恢复成功行会变成孤儿行。
                    logS(
                        "<font color=\"" + META_INFO_COLOR + "\">获取成功" +
                            cacheMark + "：</font>" +
                            detail,
                        indent = 1,
                        // 书章取自事件自带的 request（MDC 此时已被 finally 清掉，取不到）
                        bookName = e.request.bookName,
                        chapterTitle = e.request.chapterTitle,
                        // 11-13：同一请求实例 id → 并发交错时子行仍能挂回自己的卡
                        reqId = e.request.reqId,
                        // 11-22 14:1x：与主行同标记（取事件自带 request，MDC 已清）
                        isPreload = e.request.isPreload,
                    )
                    // 11-13：成功收尾即清在途标记，否则下一笔请求破窗时会把这条
                    // 已经成功的请求误标成「已取消」（灰丸错挂）
                    if (e.request.reqId.isNotEmpty() && e.request.reqId == currentReqId) {
                        currentReqId = ""
                        currentReqBook = ""
                        currentReqChapter = ""
                    }
                    if (e.request.reqId.isNotEmpty() && e.request.reqId == playbackReqId) {
                        playbackReqId = ""
                        playbackReqBook = ""
                        playbackReqChapter = ""
                    }
                }
            }

            is NormalEvent.HandleStream ->
                logChild(
                    LogLevel.INFO,
                    getString(
                        R.string.loading_audio_stream,
                        e.request.text.limitLength(10)
                    )
                )

            is NormalEvent.StandbyTts -> {
                // ===== 11-28 晚（用户实报「又是没放对位置的日志」）=====
                // 这条此前也不带书章：`StandbyTts` 是合成器派的**独立事件**，
                // 不在任何 MDC 作用域里（进入 dispatch 时上一笔的 finally 已 clear），
                // 于是落盘成 `| § |  |`。真机 18:21:01.624 那条「使用兜底发音人」
                // 本该夹在第35章段103 的「预合成失败」和它的请求行之间，
                // 却因为无章被判成系统行、压到页面最底部（用户截图底部那条）。
                // 事件自带 request（含书章/段号），用它与请求行同一套 MDC 落盘。
                runCatching {
                    putRequestMdc(e.request)
                    if (e.fromTag.isNotEmpty() || e.toTag.isNotEmpty()) {
                        // 两条来路分开用词：备用=用户显式勾选的替补；
                        // 兜底=按性别/中性借一个能用的嗓子顶班。
                        // 兜底借来的往往是平时正常在用的配置（如括号4），
                        // 一并叫「备用发音人」会让人以为日常发音人成了替补（09-17 用户实报）。
                        logI(
                            getString(
                                if (e.isFallback) R.string.use_fallback_tts_with_tag
                                else R.string.use_standby_tts_with_tag,
                                e.fromTag, e.toTag
                            )
                        )
                    } else {
                        logI(getString(R.string.use_standby_tts, e.request.text()))
                    }
                }
                // 清理面与 put 面完全对齐（MDC 线程级，漏清就跨事件串值）
                org.slf4j.MDC.clear()
            }

            // 11-18 用户令：重试上限文案按来路分叉——
            // 预热=「由实时合成兜底」（前一行「预合成失败…该段播放时会现场合成，不影响朗读」
            // 只说了失败与保底，这句把「结局」说全，不再是突兀的「跳过！」）；
            // 播放=照旧「跳过」（本行是实时合成的终点标记，用户明确要求不动）。
            is NormalEvent.RequestCountEnded -> {
                // 11-30 00:5x：带上下文落盘（书章/reqId/段号）——此前是 `| § |  |` 的
                // 无主裸行，只能沉在页面底部（真机 23:17:2x 有 10 条）。
                // 与「预合成失败」行同一套 MDC 口径（putRequestMdc），用完即清防串值。
                try {
                    putRequestMdc(e.request)
                    // 11-30 23:2x（21:34 场 98 段实锤）：预热这条文案原先一律写
                    // 「由实时合成兜底」，可实机是「报错 → 音频其实已写缓存 → 播放 cache hit」，
                    // 既没重试、没切备用、也没现场合成 ⇒ 假信息。
                    // 现在按 e.cachedOk 分叉：已缓存就说已缓存，真没缓存才说兜底。
                    if (e.isPreload) {
                        logW(
                            getString(
                                if (e.cachedOk) R.string.reach_retry_limit_preload_cached
                                else R.string.reach_retry_limit_preload
                            )
                        )
                    } else {
                        logW(getString(R.string.reach_retry_limit))
                    }
                } finally {
                    org.slf4j.MDC.clear()
                }
            }
            is NormalEvent.BgmCurrentPlaying -> {
                val name = e.source.path.split("/").lastOrNull() ?: e.source.path
                logI(getString(R.string.current_playing_bgm, "${e.source.volume}, ${name}"))
            }
        }
    }

    // 11-16 晚用户令：preloadBatchSummary 及其去重集合整体移除——成功的预热不再落页
    // （进度由 DEBUG 工程日志兜底，失败仍走 errorEvent 落红色行）。

    /**
     * 把请求上下文（书/章/角色/段号/reqId/预热标记）写进 MDC，供落盘行复用。
     *
     * 11-23 真机实锤（18:26:17）：请求行与重试行都写了 MDC，唯独**失败行**没写——
     * `预合成失败（第 2 段）：朗读引擎失效…` 落盘成 `| | | § | | | …` 的无主裸行（V10），
     * 日志页挂不回卡片、也看不出是哪本书哪一段。失败行与请求行必须是同一套口径，
     * 所以统一走这里；调用方负责 `finally { MDC.clear() }` 防串值（MDC 是线程级的）。
     */
    private fun putRequestMdc(req: RequestPayload?) {
        if (req == null) return
        val configId = (req.config.tag as? SystemTtsV2)?.id ?: 0L
        org.slf4j.MDC.put("configId", configId.toString())
        if (req.roleName.isNotBlank()) org.slf4j.MDC.put("roleName", req.roleName)
        if (req.bookName.isNotBlank()) org.slf4j.MDC.put("bookName", req.bookName)
        if (req.chapterTitle.isNotBlank()) org.slf4j.MDC.put("chapterTitle", req.chapterTitle)
        if (req.reqId.isNotBlank()) org.slf4j.MDC.put("reqId", req.reqId)
        if (req.paraIndex >= 0) org.slf4j.MDC.put("paraIndex", req.paraIndex.toString())
        if (req.paraTotal > 0) org.slf4j.MDC.put("paraTotal", req.paraTotal.toString())
        if (req.isPreload) org.slf4j.MDC.put("isPreload", "true")
    }

    private fun errorEvent(e: ErrorEvent) {
        // ===== 11-30 00:5x：销毁后的错误事件一律不落主日志 =====
        // 用户口径：「我都停止朗读了，为啥还达到重试上限？直接干净利落地终结不行吗」。
        // 服务销毁是异步的（`mScope.launch(Main) { destroy() }`），在飞的预热笔会先撞上
        // 已释放的解码器，于是终局之后还刷「预合成失败 / 到达重试上限」。
        // 这些是**终局余波**不是失败：置旗时点最早（onDestroy 第一行），此后一律只进
        // 工程 DEBUG 日志。真正的失败发生在运行期，不受影响。
        if (destroyed) {
            logger.debug { "销毁后的错误事件（只进 DEBUG）：${e.javaClass.simpleName}" }
            return
        }
        // 11-16 用户令（「预热是辅助提速、不能拖后腿，失败了得看得见」）：
        // 预热失败**必须落一行**，但要与「正在听的这段失败」明确区分——
        // 用「预合成失败」前缀 + 段号，用户一眼知道是后台备货没成功、
        // 而不是自己正听的那段挂了（那段之后会由播放请求现场合成）。
        // 历史口径（一律不落页）已撤：真机 06:40 预热卡死 6 分钟、日志全空，
        // 用户完全无从判断「是不是死了」。
        val preloadReq = when (e) {
            is ErrorEvent.Request -> e.request
            is ErrorEvent.RequestTimeout -> e.request
            is ErrorEvent.DirectPlay -> e.payload
            is ErrorEvent.ResultProcessor -> e.request
            else -> null
        }
        // 11-23（真机 18:26:17 裸行实锤）：失败行也带请求上下文——与请求行/重试行同一套 MDC。
        try {
            putRequestMdc(preloadReq)
            emitErrorEvent(e, preloadReq)
        } finally {
            org.slf4j.MDC.clear()
        }
    }

    /** [errorEvent] 的实际落日志体（拆出来只为统一包一层 MDC，见 [putRequestMdc]）。 */
    private fun emitErrorEvent(e: ErrorEvent, preloadReq: RequestPayload?) {
        if (preloadReq?.isPreload == true) {
            val seg = if (preloadReq.paraIndex >= 0) "第 ${preloadReq.paraIndex + 1} 段" else "某段"
            // 11-18 用户令：失败原因要写真——「无响应」吞掉了底层异常
            //（00:34 实锤：8ms 前刚报 TTSInvalidText，预热行却写「无响应」，排障时被迫翻 DEBUG）。
            // Request 事件优先走 friendlyCause；拿不到友好归因时退异常类名+消息（120 字截断），
            // 只有连异常都没有（RequestTimeout 不带 cause / 真无事件）才叫「无响应」。
            val why = when (e) {
                is ErrorEvent.Request -> e.cause?.let { friendlyCause(it) } ?: "无响应"
                is ErrorEvent.RequestTimeout -> "超时"
                is ErrorEvent.DirectPlay -> friendlyCause(e.cause)
                is ErrorEvent.ResultProcessor -> when (val sp = e.error) {
                    // StreamProcessorError 是 sealed interface，error 属性在各子类上——分派后取
                    is StreamProcessorError.HandleError -> friendlyCause(sp.error)
                    is StreamProcessorError.AudioSource -> friendlyCause(sp.error)
                    is StreamProcessorError.AudioDecoding -> friendlyCause(sp.error)
                }
                else -> "无响应"
            }
            // 11-18 用户令（二改）：尾缀保持原文案——「重试中」是未证实的预设
            //（谁重试、重试几次都说不了），且丢了「该段播放时会现场合成」这条关键信息。
            logW("预合成失败（$seg）：$why<br>该段播放时会现场合成，不影响朗读")
            return
        }

        when (e) {
            is ErrorEvent.TextProcessor -> handleTextProcessorError(e.error)
            is ErrorEvent.Request -> {
                val msg = e.cause?.message ?: ""
                if (msg.startsWith("功能标签(")) {
                    val tag = msg.substringAfter("功能标签(").substringBefore(")")
                    logE(getString(R.string.functional_fallback_failed, tag))
                } else {
                    // 老版式失败全文（10-11 用户令「第一次失败的格式要用以前的格式，
                    // 从时间文本到失败原因都是红的」）：错误串 + <br> + 请求全文
                    //（正文粗 + 发音人信息）——渲染层按 <br> 拆段：错误串红、正文红粗、
                    // 发音人信息不红（见 LogScreen oldStyleFail 分支）。
                    // 此前只打错误串，正文与发音人信息散在请求主行里，失败条不成一体
                    // 10-12 用户令：丸位置只报「失败」，**原因**放正文首行——插件/引擎抛出的
                    // 走「源错误：…」，其余（解析/网络等应用层归因）保持「获取失败：…」
                    val prefixRes =
                        if (isSourceError(e.cause)) R.string.systts_log_source_failed
                        else R.string.systts_log_failed
                    logE(
                        getString(prefixRes, friendlyCause(e.cause)) +
                            "<br>" + e.request.text(),
                        e.cause
                    )
                }
            }
            // 超时行老版式对齐（10-11 用户令「超时行你也看看」）：超时=一种失败终点，
            // 与源错误同待遇拼请求全文（超时秒数+正文粗+发音人信息），渲染层归组后
            // 主体换成本条出「失败」胶囊——不再是 WARN 光秃秒数孤行，超时死哪段正文可见
            is ErrorEvent.RequestTimeout -> logE(
                "超时：${SysTtsConfig.requestTimeout / 1000}秒<br>" + e.request.text()
            )

            ErrorEvent.ConfigEmpty -> {
                logE(R.string.config_empty_error)
            }

            is ErrorEvent.BgmLoading -> {
                logE(R.string.config_load_error, e.cause)
            }

            is ErrorEvent.Repository -> {
                logE(R.string.config_load_error, e.cause)
            }

            is ErrorEvent.DirectPlay -> logE(getString(R.string.systts_log_direct_play, e.cause))
            is ErrorEvent.ResultProcessor -> e.error.let { processor ->
                when (processor) {
                    is StreamProcessorError.AudioDecoding -> logE(
                        getString(
                            R.string.audio_decoding_error,
                            processor.error.toString() + "<br>" + e.request.text()
                        )
                    )

                    is StreamProcessorError.AudioSource -> logE(
                        getString(
                            R.string.audio_source_error,
                            // 老版格式回返（10-11 用户定稿「拿不准就按老版本，毕竟是起源」）：
                            // 错误 + 换行 + 请求全文（正文粗体 + 发音人信息）——一次失败一条说完，
                            // 渲染层按行拆段染红（错误/正文红，发音人信息不红）
                            processor.error.toString() + "<br>" + e.request.text()
                        )
                    )

                    is StreamProcessorError.HandleError -> logE(
                        getString(
                            R.string.stream_handle_error,
                            processor.error.toString() + "<br>" + e.request.text()
                        )
                    )
                }
            }
        }
    }

    fun ConfigType.toLocaleString() = when (this) {
        ConfigType.SINGLE_VOICE -> getString(R.string.single_voice)
        ConfigType.TAG -> getString(R.string.tag)
    }

    private fun handleTextProcessorError(err: TextProcessorError) {
        when (err) {
            is TextProcessorError.HandleText -> logE(
                R.string.systts_log_text_handle_failed,
                err.error
            )

            is TextProcessorError.MissingConfig -> {
                val str = getString(R.string.missing_config, err.type.toLocaleString())
                longToast(str)
                logE(str)
            }

            is TextProcessorError.MissingRule -> {
                getString(
                    R.string.missing_speech_rule,
                    err.id.ifBlank { getString(R.string.none) }
                ).let {
                    logE(it)
                    longToast(StringUtils.WARNING_EMOJI + " " + it)
                }

            }

            TextProcessorError.Initialization -> logE(getString(R.string.text_processor_init_failed))
        }
    }

}
