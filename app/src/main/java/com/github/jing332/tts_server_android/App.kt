package com.github.jing332.tts_server_android

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Process 
import com.github.jing332.compose.widgets.AsyncCircleImageSettings
import com.github.jing332.database.entities.systts.SystemTtsV2
import com.github.jing332.database.entities.systts.source.PluginTtsSource
import com.github.jing332.tts_server_android.conf.SystemTtsConfig
import com.github.jing332.tts_server_android.conf.SystemTtsForwarderConfig
import com.github.jing332.tts_server_android.conf.SysTtsConfig
import com.github.jing332.tts_server_android.constant.AppConst
import com.github.jing332.tts_server_android.model.hanlp.HanlpManager
import com.github.jing332.tts_server_android.service.forwarder.ForwarderServiceManager.switchSysTtsForwarder
import com.github.jing332.tts_server_android.service.forwarder.system.SysTtsForwarderService
import com.github.jing332.tts.loudness.SpeakerLoudnessManager
import com.github.jing332.tts.PreviewAudioEvents
import com.github.jing332.tts.speed.SpeakerOutputVolumeManager
import com.github.jing332.tts.speed.SpeakerSpeedManager
import com.github.jing332.tts_server_android.service.systts.help.EmptyAudioConfigCleaner
import com.github.jing332.common.utils.toast
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.request.crossfade
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
// 👇 新增：NetConfig 配置所需的包
import com.drake.net.NetConfig
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

val app: App
    inline get() = App.instance

@Suppress("DEPRECATION")
class App : Application() {
    companion object {
        const val TAG = "App"
        lateinit var instance: App
            private set

        val context: Context by lazy { instance }
    }

    override fun attachBaseContext(base: Context) {
        instance = this
        super.attachBaseContext(base.apply { AppLocale.setLocale(base) })
        // 11-11 用户令「日志搬到 Download/chajian/log」（11-23 再归拢到 chajian/uyue-utts/logs/utts）：logback 的 logback.xml 里
        // LOG_DIR 取 ${DSH_LOG_DIR}，这里在**任何 logger 初始化之前**把它定下来。
        // 必须放在 attachBaseContext 而不是 onCreate：logback-android 在首个 logger
        // 被取用时就会解析 xml，onCreate 里更早的代码（看门狗、CrashCapture）已经会打日志。
        //
        // 取值走 AppConst.logDir（含"真实写一次"探测）：权限没给就回退私有目录，
        // 保证"日志写不进去"这种事永远不会静默发生。
        runCatching {
            System.setProperty("DSH_LOG_DIR", AppConst.logDir.absolutePath)
        }
    }

    @SuppressLint("SdCardPath")
    @OptIn(DelicateCoroutinesApi::class, DelicateCoilApi::class)
    override fun onCreate() {
        super.onCreate()

        // 试听（角色页 ▶、换声/日志/音频参数弹窗等走的 TaggedTtsPreviewPlayer）与朗读、弹窗试听
        // 共用同一套空音频音色清理：成功清零并作见证，确定空音频失败按严格判据计数/删除。
        PreviewAudioEvents.onSuccess = previewSuccess@{ entity, source ->
            val pluginSource = source as? PluginTtsSource ?: return@previewSuccess
            runCatching { EmptyAudioConfigCleaner.onAudioSuccess(entity.id, pluginSource) }
        }
        PreviewAudioEvents.onFailure = previewFailure@{ entity, source, cause, attemptId ->
            val pluginSource = source as? PluginTtsSource ?: return@previewFailure
            val deleted = runCatching {
                EmptyAudioConfigCleaner.onFailure(entity.id, pluginSource, cause, attemptId)
            }.getOrNull() ?: return@previewFailure
            if (deleted.reassignedRoles > 0) {
                applicationContext.toast(
                    R.string.empty_audio_config_deleted_reassigned,
                    deleted.displayName,
                    deleted.reassignedRoles,
                )
            } else {
                applicationContext.toast(R.string.empty_audio_config_deleted, deleted.displayName)
            }
        }

        // 11-11 用户令：日志目录换到 Download/chajian/log（11-23 搬去 chajian/uyue-utts/logs/utts），把旧私有目录里的日志复制过去
        // （目标已存在就跳过，不覆盖新日志；失败静默，迁移不该影响启动）
        AppConst.migrateOldLogs()
        // 11-11 用户令「日志的定期清理再看一下」：启动时清一次——
        // 删 7 天前的旧文件，总量超 40MB 再从最旧的删到上限以内。
        // 放 IO 线程：目录里文件可能有几十个，列目录 + 求和不该占主线程；
        // 失败静默（清理失败最多是占点空间，绝不能拖慢或搞挂启动）。
        GlobalScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { AppConst.pruneLogs() }
        }
        // 11-17 支线规则（用户令「新建规则，别改现役的」）：启动时把「当前启用规则 id」
        // 同步给 SpeechRuleIds —— 角色记录/发音人池/密钥目录都按它拼路径，
        // 否则换规则后重启 App 会先用默认 mingwuyan 目录读错文件。
        // 放 IO 线程（Room 不许主线程查库）；读不到就保持默认值，行为与改造前一致。
        GlobalScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                com.github.jing332.database.dbm.speechRuleDao.allEnabled.firstOrNull()
                    ?.let { com.github.jing332.database.entities.systts.SpeechRuleIds.refresh(it.ruleId) }
            }
        }

        // 启动超时看门狗：独立守护线程，监测"超时后卡死"并自动重启 APP
        TtsTimeoutWatchdog.start()

        // 崩溃捕获：堆栈写入本地文件 crash_last.txt，下次进系统TTS主页弹窗展示，
        // 便于没有 adb/logcat 的场景排查闪退原因。
        // 沿用原策略：过滤 Compose 的 LeftCompositionCancellationException，避免页面快速切换时崩溃
        CrashCapture.install()

        // 11-13 排障基础设施（第二轮，对照参考版 TTS Server 移植）：
        // ① 崩溃记录增量转发：把上次闪退的 crash_last.txt 追加到 logDir/crash_forward.log
        //    （Download/chajian/uyue-utts/logs/utts 下文件管理器直接可见；SHA-256 幂等，不重复追加）
        CrashForwarder.forward()
        // ② 主线程卡死看门狗：心跳停 8s 判定卡死，把全线程栈写进 logDir/stall.log（只记录不杀进程，
        //    重启兜底仍归 TtsTimeoutWatchdog，两套判定独立不叠加）
        MainThreadWatchdog.start()

        // 🛠️ 拔掉引线：暂时关闭 CrashHandler，它会触发崩溃的日志初始化
        // CrashHandler(this) 

        // 👇 新增：初始化 NetConfig 并设置全局超时时间为 300秒
        // 这将覆盖默认的 10秒 限制，适用于所有使用 Net 库的请求
        NetConfig.initialize("", this) {
            connectTimeout(300, TimeUnit.SECONDS)
            readTimeout(300, TimeUnit.SECONDS)
            writeTimeout(300, TimeUnit.SECONDS)
        }

        SystemTtsV2.Converters.json = AppConst.jsonBuilder
        // 全局音频参数（12-09 订正，原注释是 12-06 的说法，已不成立）：
        // 三层模型已恢复，但「全局层」不走 AudioParams 这个类型——
        //   语速 → SpeakerSpeedManager 的 userSpeedProvider（speedUserScale）
        //   音量 → SpeakerOutputVolumeManager（volumeUserScale）
        //   音高 → SpeakerGlobalPitchTrim（audioParamsPitch）
        // 下面三个 init 就是全局层的真正落点，见 SpeakerRateComposer 的装配公式。
        // 原 TtsPreviewConfig.globalAudioParamsProvider 已于 12-10 删除（全局层改由上面三个
        // provider 承担，试听链直接用它们的 override 参数传草稿，不再经过 AudioParams 通道）。
        // 旧的 audioParamsSpeed/Volume 字段已无消费方，仅由 LegacyAudioParamsCleaner 一次性归 1.0。
        AsyncCircleImageSettings.interceptor = AsyncImageInterceptor

        // 初始化响度均衡管理器（12-06 重建：固定目标 + 开环测量 + 稀疏持续学习）
        SpeakerLoudnessManager.init(
            context = this,
            enabledProvider = { SystemTtsConfig.isLoudnessEnabled.value },
            targetDbProvider = { SystemTtsConfig.loudnessTargetDb.value }
        )

        // 初始化语速均衡管理器（12-06 新增：与响度同架构，拉平 + 总调节两层）
        // 注意参数语义与响度不同：语速是「拉平增益 × 用户总调节」两层相乘，
        // 所以既要给目标（拉到多少字/秒），也要给总调节（拉平后整体快慢）。
        SpeakerSpeedManager.init(
            enabledProvider = { SystemTtsConfig.isSpeedBalanceEnabled.value },
            targetProvider = { SystemTtsConfig.speedTargetCharsPerSec.value },
            userSpeedProvider = { SystemTtsConfig.speedUserScale.value }
        )

        // 输出总音量（拉平之后）：与语速总调节对称的第三层
        SpeakerOutputVolumeManager.init(
            volumeProvider = { SystemTtsConfig.volumeUserScale.value }
        )
        // 12-09：三层参数的「全局音高」层（语速/音量已有各自的总调节 provider）
        com.github.jing332.tts.speed.SpeakerGlobalPitchTrim.init(
            provider = { SystemTtsConfig.audioParamsPitch.value }
        )

        SingletonImageLoader.setUnsafe(
            ImageLoader
                .Builder(context)
                .crossfade(true)
                .build()
        )

        GlobalScope.launch {
            // 直连改造后角色管理宿主配置项为遗留物：启动时清理（数据在 chajian 文件，删除零损失）
            runCatching {
                com.drake.net.utils.withIO {
                    com.github.jing332.tts_server_android.compose.cleanupRoleHostConfigItems()
                }
            }

            // 12-17 用户令：角色卡上的标签一旦在启用配置集里找不到，立刻同类别重分配。
            // 挂 Room 表失效监听（配置表/规则表），任意写入口自动触发，见 InvalidVoiceReassigner。
            runCatching {
                com.github.jing332.tts_server_android.service.systts.help.InvalidVoiceReassigner.start()
            }

            // 12-06 一次性清理：旧三层音频参数手调数据全部归零（用户令「清完吧」）。
            // 重构后代码已不读 audioParams，但库里仍残留当年调过的值，
            // 分布在配置项 JSON / 插件表 / 全局 SharedPreferences 三处。
            // 幂等（带标记只跑一次），失败只记日志不阻塞启动。
            runCatching {
                com.drake.net.utils.withIO {
                    com.github.jing332.tts_server_android.service.systts.LegacyAudioParamsCleaner.runOnce()
                }
            }

            // 12-22 一次性迁移：「语速统一」出厂目标 5.0 → 5.5。
            // 只升「仍是出厂 5.0」的设备，用户手调过的值一律不动（判据见迁移类注释）。
            // 幂等（带标记只跑一次），失败只记日志、保持 5.0 不阻塞启动。
            runCatching {
                com.drake.net.utils.withIO {
                    com.github.jing332.tts_server_android.service.systts.SpeedTargetDefaultMigration.runOnce()
                }
            }

            HanlpManager.initDir(
                context.getExternalFilesDir("hanlp")?.absolutePath
                    ?: "/data/data/$packageName/files/hanlp"
            )

            if (SystemTtsForwarderConfig.isAutoStart.value && !SysTtsForwarderService.isRunning) {
                switchSysTtsForwarder()
            }
        }
    }

    @SuppressLint("UnspecifiedImmutableFlag")
    fun restart() {
        val intent = packageManager.getLaunchIntentForPackage(packageName)!!
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)
        Runtime.getRuntime().exit(0)
    }
}

/**
 * 崩溃捕获：未捕获异常发生时，把线程名与完整堆栈写入 filesDir/crash_last.txt。
 * 下次进入系统TTS主界面时读取该文件并弹窗展示（可一键复制），
 * 用于没有 adb/logcat 的场景排查闪退原因；展示并关闭后删除文件避免重复弹窗。
 */
object CrashCapture {
    private const val FILE_NAME = "crash_last.txt"

    /** 安装全局未捕获异常处理器（App.onCreate 调用一次）。 */
    fun install() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            // Compose 页面快速切换的取消异常：忽略，保持进程存活（沿用原有策略）
            if (e::class.java.simpleName == "LeftCompositionCancellationException") {
                return@setDefaultUncaughtExceptionHandler
            }
            // 必须在交给系统处理器之前写文件：之后进程会终止
            runCatching { writeCrash(e) }
            previous?.uncaughtException(t, e)
        }
    }

    /** 追加一条非崩溃说明（如看门狗主动重启），下次同样会以弹窗形式展示。 */
    fun writeNote(text: String) {
        runCatching { file().appendText("———— $text\n") }
    }

    /** 读取上次崩溃记录（无则返回 null）。 */
    fun last(context: Context): String? {
        if (!file().exists()) return null
        return runCatching { file().readText() }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    /** 展示后清除记录，避免重复弹窗。 */
    fun clear(context: Context) {
        runCatching { file().delete() }
    }

    private fun file() = File(App.instance.filesDir, FILE_NAME)

    private fun writeCrash(e: Throwable) {
        val sw = StringWriter()
        e.printStackTrace(PrintWriter(sw))
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault()).format(Date())
        file().writeText("崩溃时间: $time\n线程: ${Thread.currentThread().name}\n${sw}")
    }
}
