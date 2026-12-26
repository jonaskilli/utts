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
import android.os.FileObserver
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
import com.github.jing332.common.utils.limitByNameWidth
import com.github.jing332.common.utils.limitLength
import com.github.jing332.common.utils.longToast
import com.github.jing332.common.utils.toast
import com.github.jing332.common.utils.registerGlobalReceiver
import com.github.jing332.common.utils.runOnUI
import com.github.jing332.common.utils.toParamText
import com.github.jing332.common.utils.sizeToReadable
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
import com.github.jing332.database.entities.systts.SpeechRuleIds
import com.github.jing332.database.entities.systts.SystemTtsV2
import com.github.jing332.database.entities.systts.TtsConfigurationDTO
import com.github.jing332.database.entities.systts.source.PluginTtsSource
import com.github.jing332.tts_server_android.service.systts.help.VoiceMarksFile
import com.github.jing332.tts_server_android.service.systts.help.EmptyAudioConfigCleaner
import com.github.jing332.tts.ConfigType
import com.github.jing332.tts.MixSynthesizer
import com.github.jing332.tts.SynthesizerConfig
import com.github.jing332.tts.SynthesizerContext
import com.github.jing332.tts.error.StreamProcessorError
import com.github.jing332.tts.error.SynthesisError
import com.github.jing332.tts.error.TextProcessorError
import com.github.jing332.tts.synthesizer.RequestPayload
import com.github.jing332.tts.synthesizer.UtteranceAudioCache
import com.github.jing332.tts.synthesizer.SystemParams
import com.github.jing332.tts.synthesizer.event.ErrorEvent
import com.github.jing332.tts.synthesizer.event.Event
import com.github.jing332.tts.synthesizer.event.IEventDispatcher
import com.github.jing332.tts.synthesizer.event.NormalEvent
import com.github.jing332.tts_server_android.R
import com.github.jing332.tts_server_android.compose.MainActivity
import com.github.jing332.tts_server_android.conf.AppConfig
import com.github.jing332.tts_server_android.conf.SysTtsConfig
import com.github.jing332.tts_server_android.conf.finalAudioParams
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
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import com.github.jing332.tts.util.ActiveClock
import com.github.jing332.tts.util.withActiveTimeoutOrNull
import splitties.init.appCtx
import splitties.systemservices.notificationManager
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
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
         * 纯符号段/空文本应答的静音长度（毫秒）。见 [emitSilence]。
         *
         * 12-22 复核修：**必须 > U阅 `PLACEHOLDER_MAX_MS`(400)**。阅读端把 1~400ms 的
         * 外置引擎音频判成「空音频占位」，会删文件、记失败，连续几段还抛 SynthesisGiveUp；
         * 原来 200ms 正好落在窗口里，等于把闸的效果又抵消回去。500ms 出去仍是一段短静音，
         * 听感上就是「这一段没声」。
         */
        private const val SILENCE_MS_FOR_UNSPEAKABLE = 500
        /**
         * 12-06：请求作用域 MDC 的**全部 7 个键**（与 logback pattern 的字段位一一对应）。
         *
         * 收在一处是为了让「压 MDC」和「摘 MDC」不可能再走岔——请求行的 finally 原先只摘
         * 前 5 个，漏了 paraIndex/paraTotal，于是段号会**残留到下一条不相干的行**上
         * （真机实锤：19:09:33 的超时行 configId/reqId 全空、段号却还是 47/69）。
         * 漏摘比漏压更隐蔽：漏压只是该行少信息，漏摘是把上一笔的身份带给了下一行。
         */
        private val REQ_MDC_KEYS = listOf(
            "configId", "roleName", "bookName", "chapterTitle",
            "reqId", "paraIndex", "paraTotal",
            // 12-10：段内笔序（见 RequestPayload.paraSeq）。放进白名单是为了让 finally
            // 的摘除也覆盖它——漏摘会把上一笔的笔序带给下一行，正是 12-06 修过的同型缺陷。
            "paraSeq",
        )
        /** 12-06：在途请求登记表上限。见 inflightReqs 注释（防引擎挂死时无限增长）。 */
        private const val MAX_INFLIGHT_REQ = 32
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

        /**
         * 12-05：调用方随 Bundle 带来的书/章（U阅 `synthesizeToFile` 时写，
         * `doSynthesizeText` 里与 `para_index`/`para_total` **同一次采样**）。
         *
         * 为什么要它（真机 12-05 21:15 实锤）：日志行的书/章一直取自**朗读规则
         * 返回的 book/chapter**，而规则是「解析出来的」——章名段（每章第 0 段，
         * 正文就是「026 这蛮牛真的很欠」这种标题）解析时会走
         * `getChapterTitleIfHeading`（只认 `第N章`/序章/楔子…）→ 不命中
         * → meta/locate 都还停在**上一章** → 沿用上一章，于是日志里
         * 「026 的章名卡」被记成 025、026 章列表从 2/N 开始、章名卡整体错位一章。
         *
         * Bundle 这两个键是调用方自己的事实（它拿它们算缓存键），与段号同源，
         * 不受规则解析时序影响 ⇒ 有值时优先用，空串时退回规则值（兼容旧调用方）。
         */
        const val PARAM_BOOK_NAME = "book_name"
        const val PARAM_CHAPTER_TITLE = "chapter_title"

        /**
         * 12-09（U阅「点卡起读」）：调用方（U阅）这次合成**最终落盘的缓存文件名**。
         *
         * ## 为什么要调用方给
         *
         * 缓存文件名是 U阅 侧的算法（引擎|音色|语速|段号|正文 的 MD5，见其
         * `TtsCacheFileName.sysTts`）。UTTS 不知道这个算法，但需要它当**键**：
         * 把「本段拆成了哪几笔、每笔从第几毫秒开始」写成旁挂表，存到两端都能读的
         * 共享目录，U阅 播放时按它 seek。
         *
         * 空串 = 旧版 U阅/第三方调用方 → 不写旁挂表，行为与改动前完全一致。
         */
        const val PARAM_CACHE_FILE_NAME = "cache_file_name"

        /** 12-26：U阅「清空音频缓存」握手文件名（U阅 clearTtsCache 写时间戳，本服务消费） */
        const val CLEAR_SIGNAL_FILE = ".clear_synth_cache"

        /** 12-26：遗留共享 synth-cache 旧落点（12-23~12-26 的 .raw/.pcm；升级扫尾用，不再写入） */
        const val LEGACY_SYNTH_CACHE_DIR =
            "/storage/emulated/0/Download/chajian/uyue-utts/synth-cache"

        /**
         * 12-26：onSynthesizeText 收尾硬看门狗时限（ActiveClock 基准，进程冻结不计时）。
         *
         * 现场（12-26 真机）：05:19:55 一笔合成进 executeSynthesis 后熄屏，进程被系统冻结
         * 45 分钟；06:04:45 解冻瞬间引擎层取消链跑了一半（channel closed / getAudio 被取消 /
         * TTS失败原文 都打出来了），但 synthesize 的 finally（NonCancellable + withMain bgm stop）
         * 与 onSynthesizeText 的收尾（lastTtsCallback 注销 + done()）**永不执行** ⇒
         * runBlocking 永不返回 ⇒ 系统 TTS 的单线程请求队列头被永久占住，
         * 之后 5 个多小时所有提交（播放 + 预加载）只排队不执行，U阅 全部「首回调超时 65s」。
         *
         * 取值：UTTS 侧一段最长 60s（段 deadline），U阅 65s 保险丝；watchdog 取 70s ——
         * 比两侧的既有上限都宽，正常路径永远碰不到它；只有收尾真正僵死时才强制收场。
         */
        private const val SYNTH_WATCHDOG_MS = 70_000L

        /**
         * 12-09（点卡起读）：分笔旁挂表目录。
         * 与日志同根（`Download/chajian/uyue-utts/`），两端都可见、都可写。
         * 文件名 = `<缓存文件名>.json`（缓存文件名由 U阅 Bundle 带来）。
         */
        const val SEGMAP_DIR = "/storage/emulated/0/Download/chajian/uyue-utts/segmap"

        /** 12-09（复核建议 ⑪）：表文件数上限／清理后保留数。只为封顶，不参与正确性。 */
        private const val SEGMAP_MAX_FILES = 4000
        private const val SEGMAP_KEEP_FILES = 3000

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

    // ===== 12-26：U阅「清空音频缓存」握手监听 =====
    //
    // U阅 clearTtsCache() 在当前引擎数据目录写 `.clear_synth_cache`（毫秒时间戳）。
    // 本服务收到即：
    //   ① UtteranceAudioCache.clearAll()——分笔 .raw 已迁 App 私有 cacheDir（f2fs），
    //      UTTS 自己删自己，几千个毫秒级，不再由 U阅 跨 App 删 /sdcard FUSE 目录；
    //   ② 删 segmap 中 mtime 早于信号时间戳的旧旁挂表（音频已清，旧表无保留价值；
    //      未清到的新表与正在播的段保留）；
    //   ③ 一次性扫尾遗留共享 synth-cache 目录（12-23~12-26 的旧落点，现在两端都不再写）。
    // 同一时间戳内存去重防重放；服务重建清空内存去重，不主动补做旧清空。
    private var lastClearSignalHandled = 0L

    private val clearSignalObserver: FileObserver by lazy {
        val dir = File(SpeechRuleIds.DATA_DIR)
        object : FileObserver(dir, CLOSE_WRITE or MOVED_TO) {
            override fun onEvent(event: Int, path: String?) {
                if (path == CLEAR_SIGNAL_FILE) handleClearSignal()
            }
        }
    }

    private fun handleClearSignal() {
        val signal = runCatching {
            File(SpeechRuleIds.DATA_DIR, CLEAR_SIGNAL_FILE).readText().trim().toLongOrNull() ?: 0L
        }.getOrDefault(0L)
        if (signal <= 0L || signal <= lastClearSignalHandled) return
        lastClearSignalHandled = signal
        logger.info { "收到清空音频缓存信号: ts=$signal" }
        mScope.launch(Dispatchers.IO) {
            // ① 分笔 .raw 整池清（私有目录，毫秒级）
            runCatching { UtteranceAudioCache.clearAll() }
                .onFailure { logger.warn(it) { "utterance cache clearAll 失败" } }
            // ② segmap：删 mtime 早于信号时间的旧表
            runCatching {
                val dir = File(SEGMAP_DIR)
                val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".json") }
                    ?: return@runCatching
                var deleted = 0
                files.forEach { f ->
                    if (f.lastModified() < signal &&
                        runCatching { f.delete() }.getOrDefault(false)
                    ) deleted++
                }
                logger.info { "segmap 清理: 共 ${files.size} 个，删除 $deleted 个（早于信号时间）" }
            }.onFailure { logger.warn(it) { "segmap 清理失败" } }
            // ③ 遗留共享 synth-cache 整目录扫尾
            runCatching {
                val legacy = File(LEGACY_SYNTH_CACHE_DIR)
                if (legacy.isDirectory) {
                    val n = legacy.listFiles()?.size ?: 0
                    if (legacy.deleteRecursively()) {
                        logger.info { "遗留共享 synth-cache 已扫尾删除（原 $n 项）" }
                    }
                }
            }.onFailure { logger.warn(it) { "遗留 synth-cache 扫尾失败" } }
        }
    }

    override fun onCreate() {
        super.onCreate()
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

        // 12-26：清空信号监听（盯目录——写入方可 tmp+rename，盯文件会在 rename 后失效；
        // 与 ReadProgressReader 同因同解）。失败静默：清空仍有 U阅 侧握手+重试。
        runCatching {
            File(SpeechRuleIds.DATA_DIR).mkdirs()
            clearSignalObserver.startWatching()
        }.onFailure { logger.warn(it) { "清空信号监听启动失败" } }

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

    // 12-04（X1 修）：**只完成一次，不再每次 initManager 都重建**。
    // 旧形态 `mReady = CompletableDeferred()` 会让每一笔在途/新到的合成请求
    // 在 awaitReady() 处去等「这一次重载跑完」，而 init() 又要抢同一把 mutex，
    // 于是形成「新请求等 init → init 等旧合成放锁 → 旧合成完成 init 才跑」的串行链。
    // 实测（12-04 03:39:27）：用户改一次设置，段25 开播被推迟 5.6s。
    // 语义修正：mReady 表达的是「合成器已构造并完成过首次 init」，重载只是刷新配置，
    // 不该让调用方重新等一遍。**不需要 onDestroy 复位**——mTtsManager 与 mReady 都是
    // 实例字段，服务重建即新实例、字段重新初始化，天然一致。
    private var mReady = CompletableDeferred<Unit>()

    // 12-26：**每次都新建实例，不再用 MixSynthesizer.global**。
    // global 是进程级 lazy 单例：内部 AbstractMixSynthesizer 的 mutex 一旦在收尾
    // 僵死中被永久占住（12-26 真机队列头死锁根因），global 就被「毒死」——
    // 重建引用它等于把毒锁带进新实例。改走独立构造，毒锁自愈路径才能
    // 真正换掉一把新锁。单例的省 Construction 开销（1~4s init）只在首次，
    // 每次重建代价可接受（只发生在看门狗触发后）。
    private fun createSynthesizer(): MixSynthesizer {
        val logger = KotlinLogging.logger("TtsManager")
        return MixSynthesizer(
            SynthesizerContext(
                androidContext = appCtx,
                logger = logger,
                cfg = SynthesizerConfig(requestTimeout = { 300000 })
            )
        )
    }

    /**
     * 12-26：构造 + apply + init 一条龙（毒锁自愈与 initManager 共用）。
     *
     * 为什么必须同步（suspend 直调而非 launch）：自愈路径在 runBlocking 返回前执行，
     * 若走 mScope.launch 异步重建，下一笔请求可能在重建完成前进来——
     * awaitReady 只在 mTtsManager==null 时触发 initManager，而重建已把它置 null，
     * 时序上下一笔可能在「init 尚未跑完」就 await mReady（已 completed）⇒ 空引用。
     * 同步跑完再返回，runBlocking 结束时新合成器必然就绪。
     *
     * 失败兜底：init 抛异常仍放行（与 initManager 同策略）——mTtsManager 保持
     * 新实例引用，让合成走正常失败路径（error 回调+静音占位）。
     */
    private suspend fun rebuildSynthesizer() {
        try {
            mTtsManager = createSynthesizer().apply {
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
                    // 12-06 重构：三层手调作废后，audioParams provider 已无消费方
                    // （TtsRepository → resolveTtsPlayback 恒返回默认 AudioParams()）。
                    // 不再读旧全局三项，避免"设置看起来还在生效"的错觉。
                    audioParams = { AudioParams() },
                    loudnessTargetDb = { SysTtsConfig.loudnessTargetDb },
                    segmentPauseMs = { SysTtsConfig.segmentPauseMs },
                    tailFixedSentenceMs = { SysTtsConfig.tailFixedSentenceMs },
                    tailFixedClauseMs = { SysTtsConfig.tailFixedClauseMs },
                    tailFixedNoPunctMs = { SysTtsConfig.tailFixedNoPunctMs },
                    prefetchConcurrency = { SysTtsConfig.prefetchConcurrency },
                    // 12-21 尾音检测：默认开启；默认值必须与 SystemTtsConfig 一致
                    tailCheckEnabled = { SysTtsConfig.isTailCheckEnabled },
                    tailCheckMaxRetry = { SysTtsConfig.tailCheckMaxRetry },
                    tailCheckAudibleDb = { SysTtsConfig.tailCheckAudibleDb },
                    tailCheckHardCutDb = { SysTtsConfig.tailCheckHardCutDb },
                    tailCheckMinDurationMs = { SysTtsConfig.tailCheckMinDurationMs }
                )
                textProcessor = mTextProcessor
            }
            mTtsManager!!.init()
        } catch (e: Exception) {
            logger.error(e) { "rebuildSynthesizer: 初始化抛异常，仍放行（mTtsManager 已换新实例）" }
        }
    }

    fun initManager() {
        logger.debug { "initialize or load configruation" }
        mScope.launch {
            // 12-04 复核补（第二刀）：try 必须包住**整个 body**，不能只包 init() 一行。
            // 原来只包 init()，而构造块一旦抛（SynthesizerConfig 里的 lambda 捕获、
            // AudioParams 初始化、textProcessor 赋值都可能抛），异常会直接逃逸出 launch
            // ⇒ mReady 永不 complete ⇒ 老病复发：之后每笔合成在 awaitReady() 处等满
            // 350s（听感=每段卡 5 分钟）。
            try {
                // 🚀 核心初始化同步完成（建好合成器并 init），避免首次播放被 awaitReady 阻塞，
                // 恢复 hunyuan 分支级别的即点即播速度。
                //
                // 12-26 回归修复：ACTION_UPDATE_CONFIG（换旁白/改配置）每次都走这里，
                // 已存在实例必须重跑 init() 重读库里的启用配置；只判 null 重建会让
                // 配置广播变成空操作——列表里换了旁白仍一直用旧配置朗读。
                val current = mTtsManager
                if (current == null) rebuildSynthesizer() else current.init()
            } catch (e: Exception) {
                // init() 内部多数失败路径是 return@withLock（正常返回），但
                // streamProcessor.init() 等仍可能抛；构造块也可能抛。**必须兜住**。
                logger.error(e) { "initManager: 初始化抛异常，仍放行等待信号" }
            } finally {
                // 无论成功失败都要放行：init 失败时让合成走正常失败路径（有 error 回调、
                // 有静音占位），比让每笔请求干等 350 秒好得多。
                if (!mReady.isCompleted) mReady.complete(Unit)
            }

            // 🚀 预热插件引擎（异步、不阻塞首播）：避免首次播放才现场 eval 大体积插件 JS
            // 12-04 复核补：它自己也 launch 一层且内部 runCatching，但外层的 fork 仍可能抛
            // （协程调度层异常），补一层兜底，别让它把 initManager 的收尾带崩。
            runCatching { preloadPluginEngines() }
                .onFailure { logger.warn { "initManager: preloadPluginEngines 抛异常 ${it.message}" } }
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
        super.onDestroy()

        mScope.launch(Dispatchers.Main) {
            mTtsManager?.destroy()
            mTtsManager = null
            logger.debug { "destoryed" }
        }
        unregisterReceiver(mNotificationReceiver)
        AppConst.localBroadcast.unregisterReceiver(mLocalReceiver)
        runCatching { clearSignalObserver.stopWatching() }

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
        // ===== 12-06：去掉 `if (synthesizerJob?.isActive == true)` 前置 =====
        // 旧写法只在 job 还活着时才补「已取消」；job 已结束/已 cancel 时静默跳过，
        // 于是那一刻仍在途的请求一条「已取消」都拿不到，日志页永远挂「请求中」。
        // 判据改为「登记表里还有没有在途请求」——那才是真正决定该不该补的东西，
        // 而且 logCanceled() 自己做幂等（取快照即清表），重入无副作用。
        logCanceled()
        // cancel 一个已结束的 job 是 no-op，不必再判断；判了反而会漏取消。
        synthesizerJob?.cancel()
        synthesizerJob = null
        synthWatchdog?.cancel()
        synthWatchdog = null
        updateNotification(getString(R.string.systts_state_idle), "")
    }

    private lateinit var mCurrentText: String
    // 12-26：加 @Volatile——看门狗协程（runBlocking 的子协程，可能跑在别的工作线程）
    // 与合成协程（mScope=Dispatchers.IO）读写的是同一个字段，保可见性。
    @Volatile
    private var synthesizerJob: Job? = null
    // 12-26 二次修正：本笔收尾看门狗的句柄，onStop 要能取消它，
    // 避免上一笔的看门狗误伤下一笔。
    @Volatile
    private var synthWatchdog: Job? = null
    // 11-13：在途请求的实例 id（取消时用它把「已取消」标回对应请求行）。
    // 由 normalEvent 在请求行落盘时登记，合成结束时清空。
    //
    // ===== 12-06：单值 → 有界 Map（用户问「停止朗读后请求中会一直挂着吗」，实测会）=====
    // 单值时每来一笔请求就覆盖上一笔：produceSegments(concurrency=3) 的并发批次里
    // 只有**最后落盘那笔**被记住，其余在途请求拿不到「已取消」子行 ⇒ 日志页那几张卡
    // 永远等不到结局 ⇒ 永久挂「请求中」。
    // 键 = reqId，值 = (书, 章)：取消子行要用**那一笔自己的**书章——
    // 破窗点处 MDC 已被上一笔的 finally 清空，现场取不到。
    // 必须**有界**：成功/失败都会移除，但「引擎挂死、永远等不到结局」的那笔不会自己走
    //（19:06 那场就是），不设上限就是随朗读时长无限增长。
    //
    // ⚠️ 12-06 自查补修（初稿漏了）：**必须加锁**。本表会被多个线程同时碰——
    // 事件经 IEventDispatcher.dispatch 在**同步调用线程**上落盘（真机日志实锤：
    // DefaultDispatcher-worker-1/4/5/6/7/8/9/11/13 都在打日志，即多 worker 并发），
    // 而 logCanceled() 还会在 onStop（主线程）/破窗点（TTS 服务线程）调用。
    // LinkedHashMap 非线程安全，并发 put/remove 会抛 ConcurrentModificationException，
    // 甚至因扩容期并发导致结构损坏——初稿用裸 LinkedHashMap 是错的。
    private val inflightLock = Any()
    private val inflightReqs = LinkedHashMap<String, Pair<String, String>>()

    /** 登记在途请求；重登记（同一 reqId 的重试/切备用）排到队尾，超限丢最旧的。 */
    private fun trackInflight(reqId: String, book: String, chapter: String) {
        if (reqId.isBlank()) return
        synchronized(inflightLock) {
            // ===== 12-10 晚复核修（must-fix）：新尝试重登记 ⇒ 旧终局作废 =====
            // 重试/切备用**复用同一个 reqId**（见 AbstractMixSynthesizer 里 retry()/兜底递归的
            // `reqId = request.reqId` 透传）。若不清这里的「已成功」标记，就会出现：
            //   第 1 次尝试「获取成功」（音频到手）→ 解码失败 → 重试/兜底 → 那笔**真超时**，
            //   但因为 reqId 已在 succeededReqs 里 ⇒ 被 errorEvent 入口拦成 debug
            //   ⇒ 日志只剩「获取成功」，实际是哑的 —— 正是用户 12-08 实报的
            //   「日志显示成功、实际是哑的」系统性复发。
            // 口径：**新的一次尝试开始 = 上一笔终局不再代表本次**。
            // 成功之后几毫秒到达的迟到超时（中间没有任何新 Request）仍会被拦，本意不受影响。
            succeededReqs.remove(reqId)
            inflightReqs.remove(reqId)
            inflightReqs[reqId] = book to chapter
            while (inflightReqs.size > MAX_INFLIGHT_REQ) {
                inflightReqs.remove(inflightReqs.keys.first())
            }
        }
    }

    /** 摘掉一笔已到终点的请求（成功/失败/超时/解码失败各处复用同一口径）。 */
    private fun untrackInflight(reqId: String) {
        if (reqId.isBlank()) return
        synchronized(inflightLock) { inflightReqs.remove(reqId) }
    }

    // ===== 12-10 晚（用户实报「同一笔先显示成功、3 毫秒后又显示超时，日志在添乱」）=====
    // 一笔请求的**终局只能有一个**。真机 12-10 多笔都是这个形态（同一 reqId：
    // 11:03:35.242 SUCCESS 获取成功 65.0 KB → 11:03:35.245 ERROR 超时 18.3s；
    // 11:04:04.445 SUCCESS 108.9 KB → 11:04:21.971 ERROR 超时 19.9s）。
    //
    // 成因不是日志页拼错，而是**两个终局事件都真的被发出来了**：旧实现 `getAudioStream`
    // 读完字节后立刻发 NormalEvent.ReadAllFromStream（=「获取成功」），而把它解码成 PCM
    // 的那一步卡在解码锁上，外层预算到点又发了 ErrorEvent.RequestTimeout。音频已经在手，
    // 用户听到的是「没声音」，日志上却是「成功 + 超时」并列 —— 两边都不可信。
    // 12-20：成功事件已改为解码/后处理真正返回 Ok 后才发（DefaultResultProcessor），
    // 这条入口拦截继续兜住「成功之后几毫秒才到的迟到事件」。
    //
    // 口径：成功行落盘时把 reqId 记进本表；之后同一 reqId 的失败/超时事件**只落 debug**，
    // 不再刷红行。这样「成功」就是唯一终局，日志与音频事实一致。
    // 有界（同 MAX_INFLIGHT_REQ）：只用于去重短期事件，不做历史查询。
    private val succeededReqs = LinkedHashSet<String>()

    private fun markSucceeded(reqId: String) {
        if (reqId.isBlank()) return
        synchronized(inflightLock) {
            succeededReqs.add(reqId)
            while (succeededReqs.size > MAX_INFLIGHT_REQ) {
                val it = succeededReqs.iterator()
                if (it.hasNext()) { it.next(); it.remove() }
            }
        }
    }

    /** 该笔是否已经落过「获取成功」行（是则迟到的失败/超时不再刷红行）。 */
    private fun alreadySucceeded(reqId: String): Boolean {
        if (reqId.isBlank()) return false
        return synchronized(inflightLock) { reqId in succeededReqs }
    }
    // 11-14：本笔请求的段落位置（onSynthesizeText 从 Bundle 读出）。
    // 传递路径：Bundle → 成员变量 → SystemParams 没有位置 → 由 synthesize 协程
    // 在发 NormalEvent.Request 前临时读走（见 mTtsManager.synthesize 包装处）。
    // index=-1/total=0 表示调用方没带（旧版 U阅/第三方），落盘与渲染全部跳过。
    @Volatile
    internal var currentParaIndex: Int = -1
    @Volatile
    internal var currentParaTotal: Int = 0

    // 12-05：本笔请求由**调用方 Bundle**带来的书/章（与 para_index/para_total 同一次采样）。
    // 用途：随 SystemParams 一路带到 RequestPayload，覆盖朗读规则解析出的书/章
    //（规则对「章名段」会沿用上一章，见 PARAM_CHAPTER_TITLE 注释）。
    @Volatile
    internal var currentBookName: String = ""
    @Volatile
    internal var currentChapterTitle: String = ""

    // 12-09（U阅「点卡起读」）：本笔请求的**缓存文件名**（U阅 Bundle 带来）。
    // 合成成功后把「本段拆成哪几笔、每笔从第几毫秒起」写到
    // `Download/chajian/uyue-utts/segmap/<cache_file_name>.json`，U阅 播放时按它 seek。
    // 空串 = 旧版 U阅/第三方 → 不写旁挂表，行为与改动前一致。
    @Volatile
    internal var currentCacheFileName: String = ""

    /** 旁挂表写入计数（只在 pruneSegmap 的触发上用到，不参与业务） */
    private val segmapWriteCount = java.util.concurrent.atomic.AtomicInteger()

    /**
     * 12-09（复核建议 ⑪）：分笔旁挂表按 mtime 封顶清理。
     * 只在 [SEGMAP_MAX_FILES] 之上动手，删最老的到 [SEGMAP_KEEP_FILES]，失败静默。
     */
    private fun pruneSegmap(dir: java.io.File) {
        runCatching {
            val files = dir.listFiles() ?: return
            if (files.size <= SEGMAP_MAX_FILES) return
            files.sortedBy { it.lastModified() }
                .take(files.size - SEGMAP_KEEP_FILES)
                .forEach { f -> runCatching { f.delete() } }
            logger.debug { "segmap pruned: kept ${SEGMAP_KEEP_FILES} of ${files.size}" }
        }
    }

    /**
     * 11-15（任务书-U阅批量提交多段）：本笔请求携带的批量段列表。
     * null = 单段路径（旧调用方/未启用批量），行为与改动前完全一致。
     * 与 currentPara* 同样在 onSynthesizeText 里从 Bundle 读出、由合成协程消费一次。
     */
    @Volatile
    internal var currentBatchSegments: List<
        com.github.jing332.tts.synthesizer.BatchSegment>? = null

    private var mNotificationJob: Job? = null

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
        if (arr.length() <= 1) return null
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
        return list.takeIf { it.size > 1 }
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
            emitSilence(callback)
            return
        }
        // 12-26：**在破窗之前**捕获上一笔的任务引用——下面的 onStop() 会把
        // synthesizerJob 字段 cancel 并置 null，之后再查字段永远是 null。
        // 入口毒锁自愈用它判断：上一笔是否「弃笔后仍持锁」（见 runBlocking 开头）。
        val prevSynthJob = synthesizerJob
        // ===== 12-22：不可朗读文本闸（纯符号段 / 只剩标签 / 只剩宿主占位符）=====
        //
        // 现场（真机 12-22 08:04–09:30，18 笔）：阅读端把纯符号段送进来，正文是
        //   `<b>…… </b><br><font color="#00FFFF">…`
        // 剥掉标签一个可读字符都不剩。这种文本没有语义，线路要么回空音频
        //（「阶段=音频；没有返回音频」），要么回一段空响；阅读端把两者都当**失败**
        // ⇒ 重试 ⇒ 兜底音色 ⇒ 对着「……」念出兜底声音 ⇒ 同一段被反复重提（日志页的
        // 重试/兜底/乱序卡就是从这里长出来的）。
        //
        // 这里给**真静音 PCM**而不是空回调：0 字节音频会被阅读端再次判成「没有返回音频」，
        // 等于把失败换了个地方发生（10-12 静音占位被当成品缓存、12-08 又反向删除，都是这个坑）。
        // 不走线路 ⇒ 不计失败、不触发重试、不走兜底；日志只留一行裸行，不产生请求卡。
        // 判据与阅读端 AppPattern.isNotReadAloud 同口径（两边各一份，见 UnspeakableText 注释）。
        if (UnspeakableText.isUnspeakable(text)) {
            logI("纯符号段，静音跳过（不发线路）：${text.take(40)}")
            emitSilence(callback)
            return
        }

        // 🛠️ 强力破窗：新请求冒头时强制注销旧任务，解决阅读APP重新点击播放没反应
        // 11-13：破窗掉的上一笔是「被新请求打断」，标「已取消」而不是失败——
        // 用户连点跳段时同一段会出现多条请求行，只有最后一条有结果，
        // 前几条此前是无结果的裸行，看着像卡了。标灰丸后一眼分清。
        //
        // 12-06：这里不再单独调 logCanceled() ——紧跟着的 onStop() 会调，且 logCanceled()
        // 自带幂等。同一件事（取消）只留**一个**呼叫点，两处并存迟早再走岔
        //（本文件历史上「代次/时刻戳」「isSynthesizing/锁状态」两信号并存都出过恒真恒假）。
        onStop()
        lastTtsCallback?.runCatching { error(TextToSpeech.ERROR_SYNTHESIS); done() }
        lastTtsCallback = callback

        mNotificationJob?.cancel()
        reNewWakeLock()
        startForegroundService()
        mCurrentText = text
        updateNotification(getString(R.string.systts_state_synthesizing), text)

        val enabledBgm = request.params.getBoolean(PARAM_BGM_ENABLED, true)
        mTtsManager?.context?.cfg?.bgmEnabled = { enabledBgm }
        // 11-14：段落位置（用户令「每个请求音频日志都标 1/5 这种段落标记」）。
        // U阅 synthesizeToFile 的 Bundle 带 paraIndex(0-based)/paraTotal(本章总段数)；
        // 旧版 U阅/其他调用方不带 → 默认 -1/0，落盘与渲染全部跳过（老日志行为不变）。
        // 读出后存成员变量：synthesize() 入口只有 SystemParams，段号不在其中，
        // 只能在这里暂存、由 synthesize 内的 NormalEvent.Request 处理时取用（见 currentPara*）。
        currentParaIndex = request.params.getInt(PARAM_PARA_INDEX, -1)
        currentParaTotal = request.params.getInt(PARAM_PARA_TOTAL, 0)
        // 12-05：书/章同源快照（与上面两个段号字段同一次读、同一份 Bundle）。
        // 有值时日志归属一律用它——规则返回值对「章名段」会滞后一章（见 PARAM_CHAPTER_TITLE 注释）。
        currentBookName = request.params.getString(PARAM_BOOK_NAME)?.trim().orEmpty()
        currentChapterTitle = request.params.getString(PARAM_CHAPTER_TITLE)?.trim().orEmpty()
        // 12-09：缓存文件名（U阅「点卡起读」旁挂表的键）。空串=旧调用方，不写表。
        currentCacheFileName = request.params.getString(PARAM_CACHE_FILE_NAME)?.trim().orEmpty()
        // 12-09：本请求的旁挂表键**当场捕获**，收尾时只用这个局部值。
        // 为什么不能收尾再读成员：currentCacheFileName 是服务级 @Volatile，连续/并发请求
        // 会把它改写，收尾读到的可能是下一笔的名字 ⇒ 表写到别人的键上，U阅 按错表 seek。
        val segmapKey = currentCacheFileName
        // 11-15：批量段列表（可空）。解析失败按单段路径处理，绝不因此整笔失败。
        currentBatchSegments = parseBatchSegments(request.params.getString(PARAM_BATCH_JSON))
        // 12-09：批量标记同样当场捕获（与 segmapKey 同一个理由：收尾再读会被下一笔改写）。
        val segmapIsBatch = currentBatchSegments != null
        // 12-09（复核建议 ⑫）：日志归属四件套也**当场捕获**，协程里只用局部值。
        // 旧写法在合成协程里读 currentParaIndex/currentBookName/… 这些服务级成员，
        // 下一笔请求进来就把它们改写 ⇒ 这一笔的日志可能被记到下一笔的段号/书章上
        //（同型缺陷上一轮已在旁挂表键上实测过，这里一并收口）。
        val reqParaIndex = currentParaIndex
        val reqParaTotal = currentParaTotal
        val reqBookName = currentBookName
        val reqChapterTitle = currentChapterTitle
        val reqBatchSegments = currentBatchSegments

        runBlocking {
            // ===== 12-26：入口毒锁自愈（belt-and-suspenders）=====
            // 能进到这里 ⇒ 上一笔的 runBlocking 已经返回（系统 TTS 单线程队列头已放行）。
            // prevSynthJob（破窗前捕获）仍 isActive 只有两种解释：
            //   ① 上一笔被看门狗强制收场，job 卡在不可中断调用里 cancel 不动，
            //      还握着旧合成器的 mutex（毒锁）——不处理的话本笔会在
            //      mutex.withLock 干等到 350s 超时；
            //   ② 上一笔收尾竞态：job 已被 cancel 且很快会自己走完 ⇒ 先给 2s 宽限
            //      让它自然退出（正常跳段/切章绝不误重建）；宽限后仍活着 = ①。
            // 处理：遗弃旧 job 与旧实例，**同步**重建新合成器（rebuildSynthesizer
            // 内部完成构造+apply+init，本笔拿到手的就是干净实例）。
            if (prevSynthJob?.isActive == true) {
                withActiveTimeoutOrNull(2_000L) { prevSynthJob.join() }
            }
            if (prevSynthJob?.isActive == true) {
                logE("入口毒锁自愈：上一笔合成任务弃笔后仍持锁，遗弃并重建合成器")
                prevSynthJob.cancel()
                mTtsManager = null
                withContext(Dispatchers.IO) { rebuildSynthesizer() }
            }
            // ===== 12-26：收尾硬看门狗（治队列头死锁，12-26 真机 5 小时全哑的根治）=====
            //
            // 结构性风险：runBlocking 占住系统 TTS 的**单线程请求队列头**，只有
            // synthesizerJob 完全走完（finally 里 lastTtsCallback 注销 + done()）它才返回。
            // 这条收尾链上有多处「不再受外层 350s 保护圈管」的段：
            //   · synthesize 的 finally：NonCancellable + withMain（bgm stop）——主线程死了
            //     也照样挂起，350s 保护圈早在 executeSynthesis 返回时就出了圈；
            //   · finally 的 done()：跨进程回调。
            // 任何一处僵死 ⇒ 队列头永久占住 ⇒ 之后所有提交（播放+预加载）只排队不执行，
            // 且 UTTS 自己零日志（请求根本没被派发），12-26 真机一挂 5 个多小时。
            //
            // 看门狗语义（12-26 二次修正）：独立协程按**活跃时钟**等 70s（进程冻结不计时，
            // 不会在解冻瞬间误杀正常长段）；**只有 withActiveTimeoutOrNull 真的返回 null
            // 才算超时**。正常取消（跳段/切章/onStop）会让 join 提前返回 true，
            // 不能把「job 未完成」当作超时依据——那会把每次正常取消误判成僵死、
            // 补发 -3 并重建合成器（12-26 真机 20 条假看门狗即此）。
            // 到点且 job 仍未完成才说明 synthesizerJob 已不可救——不再等它，
            // 直接对**本笔回调**强制 error+done 放行队列头，并遗弃 job。
            // 主协程尾部的 join 同样套 SYNTH_WATCHDOG_MS 活跃时钟圈：最坏情况
            // 70s（触发）+70s（join 圈）后 runBlocking 必返回，队列头必然释放；
            // 之后毒锁自愈同步重建合成器，下一笔拿到干净实例。
            // synthStuck 与本笔的 finally 相互独立：
            //   · 本笔 job 若后来自己醒了，finally 照常跑（done 重复调用是幂等的，
            //     系统 TTS 客户端在 done 后已不会再收音频）；
            //   · 若永远不醒，join 等待本身在超时圈内，不会跟着挂死。
            val synthStuck = AtomicBoolean(false)
            // 12-26（日志页假失败）：本笔是否已把音频真正交给客户端。
            // 与 job 内的 isAudioOutputted 同源，但看门狗协程在 job 外，拿不到局部变量，
            // 故用原子标记旁挂。用途：看门狗放行队列头时**区分**两种情况——
            //   · 音频已交付（客户端早收到了）：只补 done()，绝不再补 -3，
            //     否则客户端会把一段已经念出来的话记成失败并整段重提；
            //   · 音频没交付（真的空手）：才需要 error+done 让客户端知道本笔作废。
            val audioDelivered = AtomicBoolean(false)
            // 12-26：本笔的活跃时钟起点。看门狗行里带上「活跃已用」，
            // 下次再出「明明 1 秒成功却报 70000ms」时能直接分清是真卡 70s、
            // 还是活跃时钟跳变（高水位/冻结扣减）算出来的假 70s。
            val reqActiveStart = ActiveClock.now()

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
                callback.error(TextToSpeech.ERROR_SYNTHESIS)
                callback.done()
            }

            synthesizerJob = mScope.launch(exceptionHandler) {
                var isAudioOutputted = false
                // ===== 12-09（点卡起读）：分笔边界采集 =====
                // segBytes：本段累计 PCM 字节数（16bit 单声道 ⇒ 2 字节/样本）。
                // segEnds[i]：第 i 笔的**结束毫秒**（即第 i+1 笔的起点）。
                // segSampleRate：onSynthesizeStart 报的采样率（回调对象里同步）。
                // 只在 segmapKey（本请求捕获的键）非空时才落盘旁挂表（旧调用方跳过）。
                var segBytes = 0
                var segSampleRate = -1
                val segEnds = ArrayList<Int>(4)
                val segTexts = ArrayList<String>(4)
                try {
                    // 🛠️ 增加 350 秒总保护（>请求超时上限300秒，给朗读规则处理与重试留足余量）
                    // 12-04（X1 修）：awaitReady() 原在保护圈**外**——一旦 init 抢不到
                    // mutex（例如上一笔合成卡死或长段没放锁），这里会无限等下去，
                    // 下面的 finally 永不执行 ⇒ callback.done() 不调用 ⇒ 客户端队列挂死。
                    // 把它挪进圈内，让「等初始化」也受同一个总超时约束。
                    withActiveTimeoutOrNull(350000L) {
                        // 确保引擎初始化完成后再合成，避免首次播放等待异步预热
                        awaitReady()
                        mTtsManager?.synthesize(
                            params = SystemParams(
                            text = request.charSequenceText.toString(),
                            requestTimeout = SysTtsConfig.requestTimeout.toLong(),
                            // 12-05：书/章随 SystemParams 一路带到 RequestPayload
                            //（与 paraIndex/paraTotal 同源，见 SystemParams 注释）。
                            // 有值时覆盖朗读规则的解析值——规则对「章名段」会沿用上一章。
                            bookName = reqBookName,
                            chapterTitle = reqChapterTitle,
                        ),
                            forceConfigId = cfgId,
                            // 11-14：段落位置接力（onSynthesizeText 从 Bundle 读的成员变量）。
                            // 本协程处理的就是这一笔请求，读一次快照即可；
                            // 下一笔请求进来时成员变量已被覆盖，互不干扰。
                            paraIndex = reqParaIndex,
                            paraTotal = reqParaTotal,
                            // 11-15：批量段列表（null=单段路径，行为不变）
                            batchSegments = reqBatchSegments,
                            callback = object :
                                com.github.jing332.tts.synthesizer.SynthesisCallback {
                                override fun onSynthesizeStart(sampleRate: Int) {
                                    segSampleRate = sampleRate
                                    callback.start(
                                        /* sampleRateInHz = */ sampleRate,
                                        /* audioFormat = */ AudioFormat.ENCODING_PCM_16BIT,
                                        /* channelCount = */ 1
                                    )
                                }

                                override fun onSynthesizeAvailable(audio: ByteArray) {
                                    isAudioOutputted = true
                                    segBytes += audio.size
                                    writeToCallBack(callback, audio)
                                    // 12-26 复核修：先写进回调再算「已交付」。
                                    // 原先把 set(true) 放在写之前，若第一包就 ClientDetachedException
                                    // （客户端已撤单）或写入抛异常，仍会被记成已交付，看门狗日志会说反。
                                    audioDelivered.set(true)
                                }

                                // 12-09（点卡起读）：一笔到此结束 → 记它的结束字节位，
                                // 换算毫秒起点，成功收尾时随旁挂表落盘。
                                override fun onSegmentBoundary(index: Int, text: String) {
                                    if (segSampleRate <= 0) return  // 还没 onStart，异常序，跳过
                                    segEnds.add(
                                        (segBytes * 1000L / (segSampleRate * 2L)).toInt()
                                    )
                                    segTexts.add(text)
                                }

                            }
                        )
                    }?.onSuccess {
                        // 如果插件“跳过”了重试且没给音频，向系统报错
                        if (!isAudioOutputted) {
                            callback.error(TextToSpeech.ERROR_NETWORK_TIMEOUT)
                        }
                        // ===== 12-09（点卡起读）：分笔旁挂表落盘 =====
                        // 落盘条件：调用方给了缓存文件名 && 真的出了音频 && 至少 1 笔 &&
                        // 笔数一致 && **不是批量请求**。
                        //
                        // ① 为什么 1 笔也要写（12-09 复核必修 2）：缓存键只取决于
                        //    引擎|音色|语速|段号|正文，**不含切分方案**。同一段这次若因规则/
                        //    兜底只切出 1 笔，不写就会把上一轮的 2~3 笔旧表留着，U阅 照旧表
                        //    seek ⇒ 跳进新音频中段（「从半句话中间念」，比退回段首更糟）。
                        //    无条件覆盖即可根治；单笔表的查询侧本来就有 size<2 守卫，不会 seek。
                        // ② 批量请求（PARAM_BATCH_JSON）一次带多段，而键只有一个，多段的笔会混进
                        //    同一张表、偏移是相对整批拼接音频的 ⇒ 一律不写。U阅 不发批量
                        //   （全仓无 batch_json），这条只防第三方调用方。
                        // 文件写共享目录 Download/chajian/uyue-utts/segmap/（与日志同根，
                        // 两端都可见）；写失败静默——辅助功能绝不影响正常合成。
                        if (segmapKey.isNotBlank() && isAudioOutputted &&
                            !segmapIsBatch &&
                            segEnds.isNotEmpty() && segEnds.size == segTexts.size
                        ) {
                            runCatching {
                                val dir = java.io.File(SEGMAP_DIR)
                                if (!dir.exists()) dir.mkdirs()
                                val arr = org.json.JSONArray()
                                for (i in segEnds.indices) {
                                    arr.put(
                                        org.json.JSONObject()
                                            .put("endMs", segEnds[i])
                                            .put("text", segTexts[i])
                                    )
                                }
                                val body = org.json.JSONObject()
                                    .put("cacheFile", segmapKey)
                                    .put("segCount", segEnds.size)
                                    .put("segments", arr)
                                val tmp = java.io.File(dir, "${segmapKey}.json.tmp")
                                tmp.writeText(body.toString())
                                val dest = java.io.File(dir, "${segmapKey}.json")
                                if (!tmp.renameTo(dest)) {
                                    dest.writeText(body.toString())
                                    tmp.delete()
                                }
                                logger.debug {
                                    "segmap written: ${segmapKey}.json segments=${segEnds.size}"
                                }
                                // 12-09（复核建议 ⑪）：表**只增不删**（U阅 清缓存只删音频），
                                // 所以这里顺手封顶：每 64 次写扫一次目录，超过上限就按 mtime
                                // 删到保留数。目录读取在 /sdcard 上是一次 FUSE 操作，
                                // 摊到 64 笔上可忽略；删掉的只是最老的段表，重合成会重新生成。
                                if (segmapWriteCount.incrementAndGet() % 64 == 0) {
                                    pruneSegmap(dir)
                                }
                            }.onFailure {
                                logger.warn(it) { "segmap write failed: ${it.message}" }
                            }
                        }
                    }?.onFailure {
                        handleSynthesisError(it, callback)
                    } ?: run {
                        // 12-04 复核补（第三刀）：withActiveTimeoutOrNull 返回 null 有两个来源——
                        //   ① 350s 超时；② mTtsManager 为 null（init 彻底失败后兜底没救回来）。
                        // 两种情况原代码都走「?.onSuccess / ?.onFailure 全跳过」这条死路：
                        // 既不调 callback.error()、也不打任何日志。后果有两条：
                        //   · 客户端收不到 error，只能等自己的看门狗（U阅 96s）判死；
                        //   · UTTS 侧这段**完全日志空白**，真机排障看不出「卡在哪」，
                        //     只会以为「没收到请求」——11-13 冻结那次就是这么误判的。
                        // 两种都是明确失败，必须让调用方知道。
                        if (mTtsManager == null) {
                            logE("Synthesize aborted: mTtsManager 为 null（初始化失败未恢复）")
                        } else {
                            logE("Synthesize timeout: 350s 保护圈超时（awaitReady 或 synthesize 未返回）")
                        }
                        callback.error(TextToSpeech.ERROR_SYNTHESIS)
                    }
                } catch (e: Exception) {
                    // 11-14 用户令（④「合成异常只进 logcat 不落盘」，挂起清单 11-13 记）：
                    // 这段异常处理以前**只 Log.e**，而 Log.e 只进 logcat——进程重启即丢、
                    // 也无法从文件管理器导出。真机出现「合成失败/卡住/-3」时拿不到
                    // 当时的错误详情，11-13 冻结那次就因此排查了很久（只能靠猜）。
                    //
                    // 现在分三档，**取消/客户端撤单都不对待成错误**（否则跳段时会刷满假错误）：
                    //   · CancellationException：跳段、切章、破窗导致的正常中断，只打 debug
                    //     （不进 error 级日志文件）。12-15 起超时是 ActiveTimeoutException，
                    //     它继承 CancellationException，这一条已覆盖，故原先并列的
                    //     `e is TimeoutCancellationException` 是死代码，已删。
                    //   · ClientDetachedException：audioAvailable 返回 ERROR（客户端已撤单），
                    //     打 WARN 一行说明，不打红字（见下方 12-23 注释）。
                    //   · 其余异常：走 logE → logger.error → logback 落盘，
                    //     同时带上异常栈（logE 的 throwable 参数会拼进日志）。
                    val isCancel = e is kotlinx.coroutines.CancellationException
                    if (isCancel) {
                        // 正常中断：保留 logcat 一行便于对时序，但不污染落盘日志
                        Log.d(TAG, "Synthesize Interrupted (cancel/timeout): ${e.message}")
                    } else if (e is ClientDetachedException) {
                        // 12-23：不是合成失败，是客户端已经把这一笔撤了（stop/翻页/跳段），
                        // 我们还在往一个已作废的回调里塞 PCM。真机实证 20:45:29.327 与
                        // 20:55:29.595 两次都紧跟在「尾音检测通过 + 响度补偿 + synthesize done」
                        // 之后（音频早就交付完），属于收尾竞态。
                        // 以前走 logE：日志页一条吓人的红字，还会弹「⚠️ Error」通知；
                        // 现在降成 WARN，并写明是人停了播放、不是合成坏了。
                        logW("本笔作废：客户端已停收（stop/翻页/撤回），最后一包 PCM 写不进去")
                    } else {
                        logE("Synthesize Interrupted: ${e.javaClass.simpleName}: ${e.message}", e)
                    }
                    callback.error(TextToSpeech.ERROR_SYNTHESIS)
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

            // 12-26 二次修正：看门狗在本笔 job 已创建后再启动，捕获同一个 job 引用；
            // onStop 取消它，避免上一笔的看门狗误伤下一笔。
            val synthJob = synthesizerJob
            synthWatchdog = launch {
                val timedOut = withActiveTimeoutOrNull(SYNTH_WATCHDOG_MS) {
                    synthJob?.join()
                    true
                } == null
                if (timedOut && synthJob?.isCompleted != true) {
                    // join 圈真的到点（不是被正常取消打断）且 job 仍未完成 ⇒ 这笔已经卡死
                    // （job 可能是 active，也可能正在 cancelling 却卡在收尾里）。
                    // 两种都要重建合成器，并放行队列头。
                    synthStuck.set(true)
                    // 12-26（用户 15:49 截图「成功 1.1s 后紧接一条失败」）：
                    // 这一行**不是本笔合成失败**，是队列头僵死时的自愈记账。
                    // 旧写法一律 logE + error(-3)，于是日志页在一条「获取成功」下面
                    // 又补一颗红「失败」丸、还会弹「⚠️ Error」通知——用户看到的是
                    // 「同一句明明念出来了却报失败」，比原始卡顿本身更误导。
                    // 现在按真实语义分三档记 WARN（不用 DEBUG/INFO：队列头真僵住是
                    // 需要留证的事故，藏进 debug 下次排障就看不见了）：
                    //   · 音频已交付 → 只放行，不记失败；
                    //   · 已被新请求接管（破窗/重试）→ 旧笔不再补 -3；
                    //   · 真的空手卡死 → error+done 让客户端知道本笔作废。
                    val delivered = audioDelivered.get()
                    val superseded = lastTtsCallback !== callback
                    val activeUsed = ActiveClock.now() - reqActiveStart
                    when {
                        delivered -> logW(
                            "队列头僵死自愈：本笔音频已交付（活跃已用 ${activeUsed}ms），" +
                                "只补 done() 放行，不记失败。正文=${text.take(40)}"
                        )
                        superseded -> logW(
                            "队列头僵死自愈：本笔未出音频且已被新请求接管" +
                                "（活跃已用 ${activeUsed}ms），只放行不再补 -3。正文=${text.take(40)}"
                        )
                        else -> logW(
                            "队列头僵死自愈：本笔 ${SYNTH_WATCHDOG_MS}ms（活跃时钟）未出音频，" +
                                "强制放行队列头并作废本笔。活跃已用=${activeUsed}ms，" +
                                "正文=${text.take(40)}"
                        )
                    }
                    runCatching {
                        if (delivered) {
                            // 音频早就流到客户端了，done() 幂等；error 会把它翻成失败。
                            // 12-26 复核修（阻塞）：这里也要先注销 lastTtsCallback。
                            // 旧 job 永远到不了 finally，若指针留着，下一笔请求入口的
                            // 破窗（onSynthesizeText 里 lastTtsCallback?.error/done）会对一笔
                            // 早已交付完的旧回调再发一次 -3，客户端据此判上一段失败并整段重提——
                            // 正是本次要消除的「念出来了却报失败」。
                            if (lastTtsCallback == callback) lastTtsCallback = null
                            callback.done()
                        } else if (!superseded) {
                            if (lastTtsCallback == callback) lastTtsCallback = null
                            callback.error(TextToSpeech.ERROR_SYNTHESIS)
                            callback.done()
                        }
                    }
                    // 遗弃僵死的合成任务：cancel 尽力而为（阻塞在不可中断调用上时
                    // 打不断，但队列放行不依赖它——见尾部 join 的看门狗圈）。
                    // 不 cancel 本 watchdog 协程：让 runBlocking 走正常路径到尾部，
                    // 毒锁自愈（synthStuck 分支）才有机会执行。
                    synthJob?.cancel()
                }
            }

            // 12-26：join 套看门狗圈——job 挂死时 runBlocking 必须仍能返回。
            // 正常路径：job 完成 → join 立即返回（远小于 70s）→ watchdog 的 join
            // 也返回 → watchdog 自然结束。
            // 僵死路径：watchdog 70s 到点 → 已按「已交付/被接管/真卡死」三态放行 → 这里 join 等
            // SYNTH_WATCHDOG_MS 圈超时返回（join 是挂起点，可被超时圈打断）⇒
            // runBlocking 返回，队列头释放。
            runCatching {
                val joinTimedOut = withActiveTimeoutOrNull(SYNTH_WATCHDOG_MS) {
                    synthJob?.join()
                    true
                } == null
                if (joinTimedOut && synthJob?.isCompleted != true) synthStuck.set(true)
            }
            // 毒锁自愈：收尾僵死的合成器带着一把永不释放的 mutex，留着只会让
            // 下一笔在 awaitReady/synthesize 里干等 350s。同步重建新实例
            //（rebuildSynthesizer 内部完成构造+apply+init，runBlocking 返回时
            // 新合成器必然就绪；旧实例整体丢弃，代价 1~4s，换整条链不再死）。
            if (synthStuck.get()) {
                logE("毒锁自愈：丢弃僵死合成器实例，同步重建（下一笔不再等旧锁）")
                mTtsManager = null
                withContext(Dispatchers.IO) { rebuildSynthesizer() }
            }
        }


        mNotificationJob = mScope.launch {
            delay(5000)
            stopForeground(true)
            mNotificationDisplayed = false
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
    private fun writeToCallBack(
        callback: android.speech.tts.SynthesisCallback,
        pcmData: ByteArray,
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
            while (offset < pcmData.size && synthesizerJob?.isActive == true) {
                val bytesToWrite = maxBufferSize.coerceAtMost(pcmData.size - offset)
                val ret = callback.audioAvailable(pcmData, offset, bytesToWrite)
                if (ret == TextToSpeech.ERROR) {
                    // 12-23：callback 已作废（客户端 stop/翻页撤单），单独一类，别当合成错误。
                    throw ClientDetachedException()
                }
                offset += bytesToWrite
            }
        } catch (e: Exception) {
            throw e 
        }
    }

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

    /**
     * 不可朗读/空文本的静音应答。
     *
     * 必须给**真 PCM**：`start()` 后直接 `done()`（0 字节音轨）会被阅读端当成
     * 「没有返回音频」，触发重试与兜底音色——那正是这道闸要消掉的行为
     *（真机实证：纯符号段 18 笔请求全部这样白跑）。
     * 阅读端对纯符号段的合法产物本来就是静音文件（`createSilentSound`），
     * 这里给 [SILENCE_MS_FOR_UNSPEAKABLE] 毫秒静音（500ms，须大于阅读端 400ms 占位判据）。
     */
    private fun emitSilence(callback: android.speech.tts.SynthesisCallback) {
        val sampleRate = 16000
        val silence = ByteArray(sampleRate * SILENCE_MS_FOR_UNSPEAKABLE / 1000 * 2)
        var rc = TextToSpeech.ERROR
        runCatching {
            rc = callback.start(sampleRate, AudioFormat.ENCODING_PCM_16BIT, 1)
        }.onFailure { logW("静音应答 start 失败: ${it.message}") }
        if (rc != TextToSpeech.SUCCESS) {
            // 12-22 复核修：start 返回 ERROR 时继续写 audioAvailable 会产出 0 字节/残缺音频。
            logW("静音应答 start 返回 $rc，放弃本段静音")
            runCatching { callback.done() }
            return
        }
        runCatching {
            // 分段写：回调声明的 maxBufferSize 可能只有 4KB，一次塞整段（500ms=16000 字节）会被截断。
            //（此处的闸在合成协程创建之前，不能复用 writeToCallBack——那个 helper 认
            //  synthesizerJob，闸口可能还没有 job。）
            val raw = callback.maxBufferSize.coerceAtLeast(2)
            val chunk = if (raw % 2 == 0) raw else raw - 1
            var offset = 0
            while (offset < silence.size) {
                val n = minOf(chunk.coerceAtLeast(2), silence.size - offset)
                callback.audioAvailable(silence, offset, n)
                offset += n
            }
        }.onFailure { logW("静音应答失败: ${it.message}") }
        runCatching { callback.done() }
    }
    private fun logI(msg: String) = logger.info(msg)
    private fun logW(msg: String) = logger.warn(msg)
    private fun logE(msg: String, throwable: Throwable? = null) {
        updateNotification("⚠️ Error", msg)
        Log.e(TAG, msg, throwable)

        logger.error(msg)
    }

    /**
     * 12-06：给「请求作用域」的日志行压全套 MDC（configId/角色/书章/reqId/段号）。
     *
     * ## 为什么需要它（真机 19:07–19:11 场实锤）
     * `logW/logE` 都是**裸 logger 调用**，MDC 只能由调用方自己压。请求行与
     * RequestCountEnded 都压了，但**重试行与失败行（超时/源错误）没压**，于是落盘成：
     * ```
     * time | WARN |（configId空）|（角色空）| § | |（reqId空）| 48 | 69 | 开始第 1 次重试
     * ```
     * —— configId/角色/reqId 全空，只有段号有值（段号是请求行 finally 漏摘的**残留**，
     * 见下方 REQ_MDC_KEYS 注释，那是另一个 bug，不是设计）。
     *
     * ## 它导致了什么
     * LogScreen 把「重试」挂回失败卡的两处验明正身都要求
     * `list[g.head].reqId.isNotEmpty() && list[g.head].reqId == e.reqId`。
     * 失败行与重试行的 reqId 双空 ⇒ 校验恒不成立 ⇒ 每次重试都退化成
     * `Item.Bare` 无主裸行。用户实拍：一屏七八行「重试」，既看不出属于哪一句，
     * 也看不出和哪张失败卡是一家。
     *
     * 更糟的是 11-23 那次「超时行当卡头」的修复**依赖这套 MDC 存在**
     * （注释原文「超时/源错误行走 logE，带了全套 MDC」）——MDC 实际没压，
     * 那条修复在真机上是死代码，超时行仍被 `configId != 0L` 分支当成新请求开卡。
     *
     * 补上 MDC 后，11-23 与 11-22 两套机制自动生效，渲染层一行不用改。
     */
    private inline fun <T> withRequestMdc(request: RequestPayload?, block: () -> T): T {
        val configId = (request?.config?.tag as? SystemTtsV2)?.id ?: 0L
        // 12-06 编译实锤：这里**必须**先赋给变量再 return。
        // 直接让 try/finally 当函数尾表达式时，inline + 泛型 T 下 Kotlin 报
        // 「Missing return statement」（CI Compile Check 1011:5）。
        val result: T = try {
            if (request != null) {
                org.slf4j.MDC.put("configId", configId.toString())
                if (request.roleName.isNotBlank())
                    org.slf4j.MDC.put("roleName", request.roleName)
                if (request.bookName.isNotBlank())
                    org.slf4j.MDC.put("bookName", request.bookName)
                if (request.chapterTitle.isNotBlank())
                    org.slf4j.MDC.put("chapterTitle", request.chapterTitle)
                // reqId 是「重试挂回失败卡」的唯一凭据，必须写
                if (request.reqId.isNotBlank())
                    org.slf4j.MDC.put("reqId", request.reqId)
                if (request.paraIndex >= 0)
                    org.slf4j.MDC.put("paraIndex", request.paraIndex.toString())
                // 12-10：段内笔序。**一律写，且带 `n` 前缀（哨兵）**，空值也写成 "n0"。
                // 为什么不是裸数字：段号列新加在正文前一列，回读侧只能靠「列数 + 各列校验」
                // 判断是不是新格式；裸数字与「正文第一个 ` | ` 前恰好是纯整数」无法区分
                // （12-10 复核实锤误吞例：老 11 列行 `… |  | 12 | 段` 会被当 paraSeq=12，
                // 正文丢掉「12 | 」）。带 n 前缀后正文不可能以 `n12` 开头，歧义归零。
                // 只在本请求作用域内写 ⇒ 带 § 书章的行必然带本列，不带 § 的行根本走不到这里。
                org.slf4j.MDC.put(
                    "paraSeq",
                    "n" + (if (request.paraSeqTotal > 1) request.paraSeq else 0)
                )
                if (request.paraTotal > 0)
                    org.slf4j.MDC.put("paraTotal", request.paraTotal.toString())
            }
            block()
        } finally {
            // 逐键摘，不用 clear（防误伤外层上下文），与请求行同一套口径
            REQ_MDC_KEYS.forEach { org.slf4j.MDC.remove(it) }
        }
        return result
    }

    /**
     * 11-13：给「在途请求」补一条「已取消」子行（灰丸档，用户选定）。
     *
     * 场景：用户连点跳段/停止时，上一笔合成被打断（破窗或 onStop），
     * 它在日志里已经发过「请求音频」却永远等不到成功/失败行——此前显示为
     * 无结果的裸行，用户看起来像"卡住了"。补这条子行后日志页把它画成灰丸
     * 「已取消」，与真失败（红丸）严格区分。
     *
     * ===== 12-06：一笔 → **全部在途**（用户实问「停止朗读后请求中会一直挂着吗」）=====
     * 原先只给 `currentReqId` 那**一笔**补。并发批次（concurrency=3）里其余在途请求
     * 一条「已取消」都拿不到 ⇒ 日志页那几张卡永远等不到结局 ⇒ 永久「请求中」。
     * 现在遍历整张登记表，每笔各补一条（各用**自己**的书章）。
     *
     * 幂等：取快照后立刻整表清空，所以破窗点与 onStop 连续调用两次也只发一轮。
     */
    private fun logCanceled() {
        // 锁内只做「取快照 + 清表」；logS 要开文件写盘（I/O），一律放锁外，
        // 避免持锁做 I/O 把其它线程的在途登记一起堵住。
        // 顺序不能反：先取快照再清空（历史踩过：清了再读，书章必为空）。
        val snapshot = synchronized(inflightLock) {
            val s = inflightReqs.entries.map { it.key to it.value }
            inflightReqs.clear()
            s
        }
        if (snapshot.isEmpty()) return
        snapshot.forEach { (reqId, bookChapter) ->
            runCatching {
                logS(
                    CANCEL_CHILD_MARKER,
                    indent = 1,
                    bookName = bookChapter.first,
                    chapterTitle = bookChapter.second,
                    reqId = reqId,
                )
            }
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
        // 12-20：该事件虽改为解码成功后才发，但仍是独立事件、不在 MDC 作用域内，
        // 所以仍需由调用方显式传书章。
        bookName: String = "",
        chapterTitle: String = "",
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
                    // ===== 12-08（用户实报「重启后进日志页要等几秒才显示」时顺带查到）=====
                    // ⚠️ 11-21 主行 pattern 又加了一列 isPreload，但**这里漏改**：子行仍只有 10 列，
                    // 比主行少一列 ⇒ 回读时 11 列正则匹配不上，掉进 7 列兜底 ⇒
                    // **reqId 丢失、且 reqId/两个空列被当成正文粘到 message 前面**
                    //（真机实测：尾 1500 行里 526 行 SUCCESS 子行全是这种，解析出
                    //  message="r192wd5x58ozn |  |  | 获取成功：…"、reqId 为空）。
                    // 修法：补齐第三个空占位列，与 logback pattern 的列数逐一对齐。
                    it.append("$time | SUCCESS |  |  | §$safeBook | $safeChapter | $reqId |  |  |  | $msg\n")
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

        // 语速/音量/音高均为三层叠加(插件×配置×全局)后的手调参数（不含拉平，见下方注释）。
        // 仅显示≠1的项，全部为1时不占位；如 语速2.0，音量0.8
        // 用户 09-14 三次定稿：身份段与参数段一律全角逗号（「身份段直连」口径作废——真机上
        // 【柴叔】男老年01「白老先生-原神」-原神 糊成一串读不出边界；中点亦已否）；
        // 值按实际精度显示（1.00→1.0、0.97→0.97），与音频参数弹窗/试听弹窗/卡片参数行完全一致
        // 12-09 恢复三层后订正：参数段必须是 配置项×插件×全局 的**乘积**（本段注释一直是这么写的）。
        // 12-06 之后 config.audioParams 只剩配置项层，直接拿它显示等于只反映一层，
        // 用户调了插件层/全局层时日志看不到变化（实报「发音人后面的语速音量音高没了」）。
        // 插件层取 resolveTtsPlayback 回填的 source.plugin.audioParams（无插件/本地 TTS 退化为 1.0）。
        // 12-26 定稿（用户令：拉平别写、只写后调，但要能看出是哪个调过的层）：
        // 语速段显示三层手调乘积（配置项×插件×全局），并在括号里标出来源层：
        // - 只列 ≠1 的层，顺序固定 全 → 插 → 配；
        // - 只有一层 ≠1 时括号只写层名（值已在总数里，不重复），如 语速1.1（全）；
        // - 两层及以上时每层带值，如 语速1.15（全1.1×插1.05）；
        // - 乘积被夹到 0.5~2.0 时在括号内注明「已夹到x」；
        // - 三层全是 1（总倍率=1）时整个语速段不显示。
        // 拉平增益不进本段（真实拉平倍率见 debug 日志 `speed apply` 行）。
        // 音量/音高仍沿用原三层参数口径，与语速一致。
        val p = finalAudioParams(
            config.audioParams,
            (config.source as? PluginTtsSource)?.plugin?.audioParams,
        )
        val speedLayers = buildList {
            // 单层 0f 表示"跟随"，乘算中等价于 1f（与 AudioParamsLayers.layerValue 同口径）
            val g = SysTtsConfig.speedUserScale.let { if (it == 0f) 1f else it }
            val pl = ((config.source as? PluginTtsSource)?.plugin?.audioParams?.speed ?: 1f)
                .let { if (it == 0f) 1f else it }
            val cf = config.audioParams.speed.let { if (it == 0f) 1f else it }
            if (kotlin.math.abs(g - 1f) > 0.005f) add("全" to g)
            if (kotlin.math.abs(pl - 1f) > 0.005f) add("插" to pl)
            if (kotlin.math.abs(cf - 1f) > 0.005f) add("配" to cf)
        }
        val speedInfo = if (kotlin.math.abs(p.speed - 1f) > 0.005f) {
            val note = when {
                speedLayers.isEmpty() -> ""
                speedLayers.size == 1 -> "（${speedLayers[0].first}）"
                else -> {
                    val raw = speedLayers.fold(1f) { acc, pair -> acc * pair.second }
                    val clamped = if (kotlin.math.abs(raw - p.speed) > 0.005f)
                        "，已夹到${p.speed.toParamText()}" else ""
                    "（" + speedLayers.joinToString("×") { "${it.first}${it.second.toParamText()}" } +
                        clamped + "）"
                }
            }
            "语速${p.speed.toParamText()}$note"
        } else null
        val paramsInfo = buildList {
            if (speedInfo != null) add(speedInfo)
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
                // 上限跟设置页「限制显示名称长度」滑杆（**实际默认 15 字**，AppConfig.kt:79；
                // 0=不限制）。别被旧注释带偏——10-06 最初定 20，当天二调改成 15，注释漏改过。
                // 12-06：截断改走 limitByNameWidth —— 按**显示宽度**限宽（N 字 = 2N 宽，
                // 英文/符号能多显示约一倍字母），且**只丢"显示不全"的段**：
                // 半截竖线（｜女）、半截括号（(P）一律整段不要，放得下的完整段原样保留。
                // 用户原话：「分隔号或者括号或分隔点后的内容显示不全就不要了，显示全的保留」
                //「（pro）只显示（p 这肯定不允许」。旧口径走按码点截的 limitDisplayLength（12-15 已删），
                // 会把「苏苏老师-Pro+｜女｜成熟知性｜…」切成只剩「苏苏老师-Pro+｜女」这种
                // 被切断的段，且中英一视同仁浪费宽度。
                val tagName = config.speechInfo.tagName.trim().replace('|', '｜')
                val dispFull = tag.displayName.replace('|', '｜')
                val maxChars = AppConfig.limitNameLength.value
                val disp = if (maxChars > 0) dispFull.limitByNameWidth(maxChars) else dispFull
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
                    // ⚠️ 12-04 e2128a93「拆预热子系统」把本文件整体回滚成旧形态时这段被连带删掉，
                    // 12-15 用户实报「日志声音信息怎么没有我添加的 emoji」后按原实现恢复。
                    // 每请求读一次该 JSON（几百字节，与逐请求查库同量级，可接受）；
                    // readAll 内部已 try/catch，读失败=无标记，不拦合成。
                    val markEmoji = VoiceMarksFile.emojiOf(
                        VoiceMarksFile.marksFor(
                            SpeechRuleIds.RULE_ID,
                            config.speechInfo.tag,
                            (config.source as? PluginTtsSource)?.voice.orEmpty(),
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
                        // 原 limitDisplayLength(4)（12-15 已删）对中英一视同仁，英文只显示 4 个字母、宽度浪费一半；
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
                    // 12-06：必须压 MDC。裸 logW 会让这一行落成 configId/reqId 全空的无主行，
                    // LogScreen「按 reqId 把重试挂回失败卡」的校验恒不成立 ⇒ 每条重试都是
                    // 一屏里的一根独立裸行（用户实拍：七八行「重试」看不出属于哪句）。
                    withRequestMdc(e.request) { logW("开始第 ${e.retries} 次重试") }
                } else {
                    // "请求音频:"前缀走级别色(绿)普通, 正文 <b> 加粗, 次级信息哨兵色→石板灰；
                    // MDC 携带配置项 id + 实时角色名 供日志快捷面板定位（写完立即清理防串扰）
                    val configId = (e.request.config.tag as? SystemTtsV2)?.id ?: 0L
                    try {
                        org.slf4j.MDC.put("configId", configId.toString())
                        if (e.request.roleName.isNotBlank())
                            org.slf4j.MDC.put("roleName", e.request.roleName)
                        // 书/章（v1.7，用户 11-10「日志分小说、分章节」）：同走 MDC 落盘，
                        // 重启后旧日志行仍按书/章归组。空串不写——老的三种解析格式原样兼容。
                        // 12-05：`e.request.bookName/chapterTitle` 这一对**已经**在
                        // AbstractMixSynthesizer 里被 Bundle 值覆盖过（见 SystemParams 注释），
                        // 所以这里直接用即可：同一条请求的主行/子行/取消行取的是同一份事实。
                        val logBook = e.request.bookName
                        val logChapter = e.request.chapterTitle
                        if (logBook.isNotBlank())
                            org.slf4j.MDC.put("bookName", logBook)
                        if (logChapter.isNotBlank())
                            org.slf4j.MDC.put("chapterTitle", logChapter)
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
                        // 12-10：段内笔序，口径与 withRequestMdc **必须逐字相同**（含 n 前缀）
                        org.slf4j.MDC.put(
                            "paraSeq",
                            "n" + (if (e.request.paraSeqTotal > 1) e.request.paraSeq else 0)
                        )
                        // 11-13：登记在途请求 id —— 被打断时（破窗/onStop）据此补「已取消」子行
                        // 12-06：改为登记到表里（并发批次的多笔都要留下，不再后一笔盖掉前一笔）
                        trackInflight(e.request.reqId, logBook, logChapter)
                        logI("请求音频：" + e.request.text())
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
                        // 12-06：改为摘「全部 7 键」（原只摘 5 个，漏 paraIndex/paraTotal ⇒
                        // 段号残留到下一条超时/重试行，制造「身份半真半假」的怪行）
                        REQ_MDC_KEYS.forEach { org.slf4j.MDC.remove(it) }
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
                    logS(
                        "<font color=\"" + META_INFO_COLOR + "\">获取成功：</font>" +
                            e.size.sizeToReadable() + " · " + costText,
                        indent = 1,
                        // 书章取自事件自带的 request（MDC 此时已被 finally 清掉，取不到）
                        bookName = e.request.bookName,
                        chapterTitle = e.request.chapterTitle,
                        // 11-13：同一请求实例 id → 并发交错时子行仍能挂回自己的卡
                        reqId = e.request.reqId,
                    )
                    // 11-13：成功收尾即清在途标记，否则下一笔请求破窗时会把这条
                    // 已经成功的请求误标成「已取消」（灰丸错挂）
                    // 12-06：表里按 reqId 精确删（原来比的是单值，并发时比不中就等于没清）
                    // 12-10 晚：登记「已成功」——之后同一 reqId 的失败/超时事件只落 debug，
                    // 不再刷红行（见 succeededReqs 注释：同笔「成功 + 超时」并列是日志在添乱）
                    markSucceeded(e.request.reqId)
                    notifyEmptyAudioSuccess(e.request)
                }
                // 12-06：摘表移到 if 外面——零字节成功（size==0，插件返回空音频）也是
                // “到达终点”，留在表里的话用户一停止就被标「已取消」、整张卡被丢弃。
                // 请求到终点就该摘，与有没有音频无关。
                untrackInflight(e.request.reqId)
            }

            is NormalEvent.HandleStream ->
                logChild(
                    LogLevel.INFO,
                    getString(
                        R.string.loading_audio_stream,
                        e.request.text.limitLength(10)
                    )
                )

            // 流式播放模式成功交付非空 PCM：与 ReadAllFromStream 同样做成功收尾
            //（标记已成功 + 清在途），再记录“插件可用音色”见证，不写日志行。
            is NormalEvent.AudioDelivered -> {
                markSucceeded(e.request.reqId)
                notifyEmptyAudioSuccess(e.request)
                untrackInflight(e.request.reqId)
            }

            is NormalEvent.StandbyTts -> {
                // ===== 12-10 夜（用户实报「兜底那行挂到了别人的卡上」）=====
                // 这行原本是**裸 logI**，没压 MDC ⇒ 落盘成 `| | | § | | | | | | |`
                // （书章/reqId/段号/笔序全空），日志页只能靠「同书同章 + 120 秒内 +
                // 最近一张失败卡」去猜落点；真机 21:43:15.493 那条兜底行就这样被挂到
                // 2/75 的卡上，而它其实属于 3/75（苏星若/女青年01，失败行 14 秒后才落盘）。
                // 事件本身带完整 request（AbstractMixSynthesizer 发的是 request.copy(config=standby)），
                // 身份一直都在，缺的只是压 MDC —— 与 :1577 重试行、:1725 重试耗尽同口径。
                withRequestMdc(e.request) {
                    if (e.fromTag.isNotEmpty() || e.toTag.isNotEmpty()) {
                        // 两条来路分开用词：备用=用户显式勾选的替补；
                        // 兜底=按性别/中性借一个能用的嗓子顶班。
                        // 兜底借来的往往是平时正常在用的配置（如括号4），
                        // 一并叫「备用发音人」会让人以为日常发音人成了替补（09-17 用户实报）。
                        // 12-14（用户：「备用是标签一样，但发音人不一样」）：
                        // 只报 tag 时备用会显示「女青年01 → 女青年01」，读不出换了什么——
                        // 因为备用是同 tag 换发音人，兜底才是换 tag。
                        // 故在标签后补上发音人名（displayName，如「晓晓」），两边都能看出真实变化。
                        val from = if (e.fromSpeaker.isNotEmpty()) "${e.fromTag}(${e.fromSpeaker})" else e.fromTag
                        val to = if (e.toSpeaker.isNotEmpty()) "${e.toTag}(${e.toSpeaker})" else e.toTag
                        logI(
                            getString(
                                if (e.isFallback) R.string.use_fallback_tts_with_tag
                                else R.string.use_standby_tts_with_tag,
                                from, to
                            )
                        )
                    } else {
                        // 12-14（用户令「兜底就是兜底，备用就是备用，这俩不一样」）：
                        // 原先这条 else 恒用 use_standby_tts ⇒ fromTag/toTag 都为空时
                        // **兜底也被叫成「备用」**，正是用户 12-10 实报「切备用显示的其实是兜底」。
                        // 根因是当时没有不带 tag 的兜底文案可用（use_fallback_tts 缺失），
                        // 现在补上并按 e.isFallback 二选一，与上面带 tag 的分支同口径。
                        // 无 tag 时同样要能看出换了什么：优先报发音人名，取不到再退回正文。
                        val who = e.toSpeaker.ifEmpty { e.request.text() }
                        logI(
                            getString(
                                if (e.isFallback) R.string.use_fallback_tts
                                else R.string.use_standby_tts,
                                who
                            )
                        )
                    }
                }
            }

            is NormalEvent.RequestCountEnded -> {
                // 11-30 00:5x：带上下文落盘（书章/reqId/段号）——此前这条事件不带 request，
                // 服务层走 logW 时 MDC 早已清空 ⇒ 落盘成 `| § |  |  |` 的无主裸行，
                // 只能沉在页面底部（真机 23:17:2x 有 10 条这样的行）。
                //
                // 12-06：这段原本是手写的「压 7 键 / 摘 7 键」，与请求行那份各写一遍、
                // 迟早再走岔（请求行那份已经漏摘了 paraIndex/paraTotal）。收进 withRequestMdc。
                withRequestMdc(e.request) { logW(getString(R.string.reach_retry_limit)) }
            }
            is NormalEvent.BgmCurrentPlaying -> {
                val name = e.source.path.split("/").lastOrNull() ?: e.source.path
                logI(getString(R.string.current_playing_bgm, "${e.source.volume}, ${name}"))
            }

            // 12-21：尾音检测打回（合成出来的音频末尾被截断，同音色重新合成）。
            // 必须压 MDC —— 否则这行落成无主裸行，挂不回自己那张卡（12-10 兜底行踩过）。
            is NormalEvent.TailRetry -> withRequestMdc(e.request) {
                val lvl = "%.1f".format(e.tailLevelDb)
                logW("尾音被打断（${e.reason}，末尾 ${lvl}dBFS），重新合成第 ${e.attempt}/${e.maxAttempt} 次")
            }

            is NormalEvent.TailGiveUp -> withRequestMdc(e.request) {
                val lvl = "%.1f".format(e.tailLevelDb)
                logW("尾音 ${e.maxAttempt} 次重合成仍被打断，改用其中尾音最完整的一次（末尾 ${lvl}dBFS）")
            }
        }
    }

    /**
     * 12-21：空音频音色配置自动清理。只处理插件明确「正常结束但零音频」的失败，
     * 判据与防误删闸见 [EmptyAudioConfigCleaner]（两次独立请求、同插件其他音色近期正常、
     * 多配置同时失败不删等）。真正删除时才弹提示，其他失败一律不动配置项。
     */
    private fun maybeAutoDeleteEmptyAudioConfig(request: RequestPayload, cause: Throwable?) {
        val configId = (request.config.tag as? SystemTtsV2)?.id ?: 0L
        val source = request.config.source as? PluginTtsSource ?: return
        val deleted = runCatching {
            EmptyAudioConfigCleaner.onFailure(
                configId = configId,
                source = source,
                cause = cause,
                attemptId = request.reqId,
            )
        }.onFailure { e ->
            logger.warn(e) { "空音频配置自动清理检查失败（不影响朗读）" }
        }.getOrNull() ?: return
        if (deleted.reassignedRoles > 0) {
            toast(
                R.string.empty_audio_config_deleted_reassigned,
                deleted.displayName,
                deleted.reassignedRoles
            )
        } else {
            toast(R.string.empty_audio_config_deleted, deleted.displayName)
        }
    }

    /** 成功出非空音频记为插件可用见证；该配置的空音频失败计数清零。 */
    private fun notifyEmptyAudioSuccess(request: RequestPayload) {
        val configId = (request.config.tag as? SystemTtsV2)?.id ?: 0L
        val source = request.config.source as? PluginTtsSource ?: return
        runCatching { EmptyAudioConfigCleaner.onAudioSuccess(configId, source) }
            .onFailure { e -> logger.warn(e) { "记录空音频清理成功见证失败" } }
    }

    private fun errorEvent(e: ErrorEvent) {
        // ===== 12-10 晚：一笔只留一个终局（统一入口守卫，别在分支里各写一遍）=====
        // 已落过「获取成功」行的笔，**任何**迟到的错误事件都只留 debug、不再刷红行。
        // 为什么必须在入口拦而不是逐个分支拦：真机上「成功之后才到的错误」有四条来路
        // —— RequestTimeout（超时行）、Request（源错误）、ResultProcessor（解码/流错误，
        // 正是解码锁卡死时那条 Err 走的）、DirectPlay —— 少拦一条，日志页就仍然会出现
        // 「成功」与「失败」并列，用户无法判断哪个是真的。
        val lateReqId = when (e) {
            is ErrorEvent.Request -> e.request.reqId
            is ErrorEvent.RequestTimeout -> e.request.reqId
            is ErrorEvent.ResultProcessor -> e.request.reqId
            is ErrorEvent.DirectPlay -> e.payload.reqId
            else -> ""
        }
        if (alreadySucceeded(lateReqId)) {
            logger.debug {
                "已成功的请求收到迟到错误事件（${e.javaClass.simpleName}），仅记录不下发：" +
                    "${e.cause?.message}"
            }
            // 仍然要摘在途表：这笔已经终结，不能留在表里等「已取消」子行
            untrackInflight(lateReqId)
            return
        }
        when (e) {
            is ErrorEvent.TextProcessor -> handleTextProcessorError(e.error)
            is ErrorEvent.Request -> withRequestMdc(e.request) {
                // 12-06：失败=本笔到达终点，从在途表摘掉。不摘的话，稍后用户一停，
                // 它会拿到一条「已取消」子行，日志页把**整张失败卡连同超时原因一起丢弃**
                //（11-13「不显示档」）——恰恰把最该留作证据的那条抹了。
                // 重试/切备用会再发 NormalEvent.Request 重新登记，所以在途的那笔不受影响。
                untrackInflight(e.request.reqId)
                val msg = e.cause?.message ?: ""
                if (msg.startsWith("功能标签(")) {
                    logE(getString(R.string.functional_fallback_failed))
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
                    maybeAutoDeleteEmptyAudioConfig(e.request, e.cause)
                }
            }
            // 超时行老版式对齐（10-11 用户令「超时行你也看看」）：超时=一种失败终点，
            // 与源错误同待遇拼请求全文（超时秒数+正文粗+发音人信息），渲染层归组后
            // 主体换成本条出「失败」胶囊——不再是 WARN 光秃秒数孤行，超时死哪段正文可见
            //
            // 12-06：必须压 MDC。这行是失败链的**卡头**——它不带 reqId，后面那条
            // 「开始第 N 次重试」就永远找不到自己家（两处都要求 reqId 相等且非空），
            // 于是超时行被 configId 分支当成新请求开卡、重试行退化成裸行，
            // 一条失败链在屏幕上碎成两三条互不相认的行。
            is ErrorEvent.RequestTimeout -> withRequestMdc(e.request) {
                // 12-06：同 ErrorEvent.Request ——超时是终点，摘出在途表，
                // 免得用户停止时把这张失败卡当「已取消」整组丢掉。
                untrackInflight(e.request.reqId)
                // ===== 12-09（用户实报「图二那个超时咋来的」）=====
                // 原来这里只印 `SysTtsConfig.requestTimeout`（**设置值**），于是永远写着
                // 「超时：20秒」——读起来像"等了 20 秒"，实际那次是 15.1 秒就判死
                //（取流 14.1 + 解码 1.0），重试那笔更只等了 3.85 秒（段 deadline 已尽）。
                // 排障要看的是实际值：改印「超时：15.1s（预算 20s）」。
                // elapsed/budget 均为 0 的老事件（旧调用方/无上下文）退回旧写法，行为不变。
                val timeoutHead =
                    if (e.elapsedMs > 0 && e.budgetMs > 0) {
                        // ===== 12-11（用户令：印真正砍它的那个值）=====
                        // 12-10 印的是「本笔上限」= 外层笔预算（含重试/兜底链，60s），
                        // 可真正判死的从来不是它：插件出来的流有个更早的单次闸
                        //（engineTimeoutMs）。12-11 实测那条「超时：20.1s（本笔上限 60s）」
                        // 就是 20s 的引擎闸砍的，60s 一次都没用上——用户直接问「20.1s 超时，
                        // 怎么写着 60s」。现在 budgetMs 填的就是那道闸，标签随之改成「单次上限」。
                        // 整段剩余仍印在后面（0 = 无段上下文，不印），两个数都是实际值。
                        // 12-15：超时判定是 250ms 轮询，实际判死会比上限晚 ≤0.25s。
                        // 若把「20.1s（单次上限 20s）」这种并排印出来，正是用户
                        // 12-10/12-11 两次点名过的「两个数对不上」。小幅超出按上限印，
                        // 大幅超出（>1s）说明判死的是另一道更早的闸，如实印。
                        val shownElapsedMs =
                            if (e.elapsedMs > e.budgetMs && e.elapsedMs - e.budgetMs <= 1_000L)
                                e.budgetMs
                            else e.elapsedMs
                        val head = "超时：" +
                            String.format(java.util.Locale.US, "%.1fs", shownElapsedMs / 1000.0) +
                            "（单次上限 " +
                            String.format(java.util.Locale.US, "%.0fs", e.budgetMs / 1000.0)
                        val frozenPart =
                            if (e.frozenMs >= 1000L) {
                                " / 冻结 " +
                                    String.format(java.util.Locale.US, "%.0fs", e.frozenMs / 1000.0)
                            } else ""
                        if (e.segmentLeftMs > 0) {
                            head + " / 整段剩 " +
                                String.format(java.util.Locale.US, "%.0fs", e.segmentLeftMs / 1000.0) +
                                frozenPart + "）"
                        } else {
                            head + frozenPart + "）"
                        }
                    } else {
                        "超时：${SysTtsConfig.requestTimeout / 1000}秒"
                    }
                logE(timeoutHead + "<br>" + e.request.text())
            }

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
            is ErrorEvent.ResultProcessor -> withRequestMdc(e.request) {
                // 12-06：解码/音频源失败也是终点，摘出在途表（理由同 ErrorEvent.Request）。
                // 12-11：**这里必须压 MDC**。AudioSource 这段就是日志页那张「源错误」卡的文字来源
                //（processor.error + "<br>" + 请求全文 + 发音人信息）。原来这段没包 withRequestMdc，
                // 落盘时 reqId/configId/段号全空：LogScreen 把失败原因挂回请求卡（absorbError）的唯一
                // 凭据是「reqId 相等且非空」，reqId 空 ⇒ 挂不回去 ⇒ 只能另开一张卡，于是和前面那张
                //「请求卡(失败+成功丸)」拆成两张（真机 02:50:54 那张就是这个）。补上后与 Request /
                // RequestTimeout 同口径，归组自动合成一张：时间取请求行、丸按时间「失败→成功」。
                untrackInflight(e.request.reqId)
                val processor = e.error
                when (processor) {
                    is StreamProcessorError.AudioDecoding -> logE(
                        getString(
                            R.string.audio_decoding_error,
                            processor.error.toString() + "<br>" + e.request.text()
                        )
                    )

                    is StreamProcessorError.AudioSource -> {
                        logE(
                            getString(
                                R.string.audio_source_error,
                                // 老版格式回返（10-11 用户定稿「拿不准就按老版本，毕竟是起源」）：
                                // 错误 + 换行 + 请求全文（正文粗体 + 发音人信息）——一次失败一条说完，
                                // 渲染层按行拆段染红（错误/正文红，发音人信息不红）
                                processor.error.toString() + "<br>" + e.request.text()
                            )
                        )
                        // 流式播放模式下源错误在读流/解码段才暴露，走的是这里而不是 ErrorEvent.Request；
                        // 同样按空音频判据尝试清理（不是“Done 空音频”的异常不会被命中）。
                        maybeAutoDeleteEmptyAudioConfig(e.request, processor.error)
                    }

                    is StreamProcessorError.HandleError -> {
                        logE(
                            getString(
                                R.string.stream_handle_error,
                                processor.error.toString() + "<br>" + e.request.text()
                            )
                        )
                        // 插件在流处理阶段抛出的 Done 空音频也按同一严格判据尝试清理。
                        maybeAutoDeleteEmptyAudioConfig(e.request, processor.error)
                    }

                    // 12-21：尾音不合格本来由合成器就地打回重合成（NormalEvent.TailRetry /
                    // TailGiveUp），不会走到这里。留一条兜底：真漏到这里说明打回链没接上，
                    // 也**不能**当成失败卡红——音频是有的，只是收尾不完美。
                    is StreamProcessorError.TailAbrupt -> {
                        val lvl = "%.1f".format(processor.tailLevelDb)
                        logW(
                            "尾音不合格（${processor.reason}，末尾 ${lvl}dBFS）且未被重合成拦截" +
                                "<br>" + e.request.text()
                        )
                    }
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

/**
 * 客户端已停收（`SynthesisCallback.audioAvailable` 返回 ERROR）。
 *
 * 含义不是「合成失败」，而是这一笔已经没人要了：U阅 收到 stop/翻页/跳段后撤回，
 * 系统 TTS 回调随即作废，再写 PCM 一律返回 ERROR。真机 12-23 20:45:29 / 20:55:29
 * 两次都发生在音频已完整交付（尾音检测通过、响度补偿完成、synthesize done）之后，
 * 属收尾竞态，故按 WARN 记录，不打红字、不弹错误通知。
 */
private class ClientDetachedException : RuntimeException("client detached")
