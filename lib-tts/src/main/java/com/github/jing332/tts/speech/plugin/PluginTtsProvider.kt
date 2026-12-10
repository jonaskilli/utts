package com.github.jing332.tts.speech.plugin

import android.content.Context
import com.github.jing332.database.DatabaseManager
import com.github.jing332.database.entities.plugin.Plugin
import com.github.jing332.database.entities.systts.source.PluginTtsSource
import com.github.jing332.tts.CachedEngineManager
import com.github.jing332.tts.speech.EngineState
import com.github.jing332.tts.speech.TextToSpeechProvider
import com.github.jing332.tts.speech.plugin.engine.TtsPluginEngineV2
import com.github.jing332.tts.synthesizer.SystemParams
import kotlinx.coroutines.CancellationException
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.TimeoutCancellationException
import java.io.InputStream

open class PluginTtsProvider(
    val context: Context,
    val plugin: Plugin,
    /**
     * 引擎实例池槽位（2026-11-15，任务书-UTTS引擎实例池）。
     * 0 = 不分池（默认，与旧行为一致）；>0 = 该 provider 独占一个 Rhino 引擎实例。
     * 由 CachedEngineManager 在可池化插件上按轮转分配。
     */
    val engineSlot: Int = 0,
) : TextToSpeechProvider<PluginTtsSource>() {

    private val logger = KotlinLogging.logger("PluginTtsProvider")

    private var mEngine: TtsPluginEngineV2? = null

    var engine: TtsPluginEngineV2?
        get() = mEngine
        set(value) {
            mEngine = value
        }

    override var state: EngineState = EngineState.Uninitialized()

    /**
     * 取一个**能用**的引擎实例；手里这个已经死了就当场作废重建。
     *
     * 11-23（真机 02:37:22 / 18:26:17 两场实锤，两个不同插件/插件版本都中）：
     * 有一类失败是「请求发出 5~8ms 就抛 Object `PluginJS` not found，没有任何网络往返」。
     * 这不是网络也不是插件逻辑，而是 provider 手里握着一个**已被销毁**的 Rhino 实例
     *（destroy() 只把 scope 置空，对象还在），而 `state` 早在 onInit 时被置成
     * Initialized ⇒ 后面的请求不会再走 onInit，于是每笔都在同一个死实例上秒炸，
     * 只能靠整笔失败 + 重试链重建引擎来脱身（用户侧就是一句「朗读引擎失效」）。
     *
     * 修法：**用之前先验活**（scope 在、PluginJS 在），不活就地从管理器重建。
     * 代价只在真正坏掉时付一次重建（1~4s），换来的是不再冒出假的失败行。
     */
    private fun ensureUsableEngine(): TtsPluginEngineV2? {
        val current = mEngine
        if (current != null && current.isUsable()) return current
        if (current != null) {
            // ===== 12-02 03:3x（用户令）：WARN → DEBUG =====
            //
            // 这是**自愈保护**，不是故障：发现引擎不可用就地重建，实测 12ms 内
            // 重建完并正常发请求（12-01 23:11:47 场，整场 5 小时仅 1 次）。
            // 挂在 WARN 会让每次正常惰性初始化都在日志里留一条黄线，误导成
            // 「引擎出问题了」——用户明确要求降级。
            // 真故障仍能看见：重建后若请求失败，会走既有的失败/重试链打 ERROR。
            logger.debug {
                "engine unusable at use time, rebuilding: ${plugin.pluginId} slot=$engineSlot"
            }
        }
        state = EngineState.Uninitialized()
        mEngine = TtsPluginEngineManager.get(context, plugin, engineSlot)
        state = EngineState.Initialized
        return mEngine
    }

    override suspend fun getStream(params: SystemParams, source: PluginTtsSource): InputStream {
        val route = parameterRoute(
            pluginId = plugin.pluginId,
            legacySpeed = plugin.pluginHandlesSpeed,
            legacyVolume = plugin.pluginHandlesVolume,
            legacyPitch = plugin.pluginHandlesPitch,
        )
        // audioParams 是唯一用户调节层；仅把插件声明负责的维度发给插件，
        // 本机负责的维度发送中性值，避免插件与本机重复处理。
        val speed = if (route.pluginSpeed) params.speed else 1f
        val volume = if (route.pluginVolume) params.volume else 1f
        val pitch = if (route.pluginPitch) params.pitch else 1f

        // source.data mapping to ttsrv.tts.data for javascript：
        // 2026-11-15（引擎实例池）改为随 getAudio 传入、在引擎锁内赋值。
        // 原来在这里（锁外）赋值，池化后同一实例被不同音色复用时会被后一路覆盖 → 串音。
        return try {
            val engine = ensureUsableEngine()
            // ===== 12-11（真机「翻页后撞锁」+「连续试听两次撞锁」）：清掉上一笔没人读的流 =====
            //
            // 现象：第 2 笔进来时报 `请等待当前请求完成 (…#1467)` —— 插件自己的单飞锁
            // （顶层 `isRequesting`）还挂着，而它只在「这笔的流被读完/关闭」时才复位。
            //
            // 成因：上一笔被取消（翻页、跳段、试听连点都会取消），它的流再没人消费 ⇒
            // 插件一直认为自己忙 ⇒ 下一笔必然撞锁。
            // 取消是**协作式异步**的：`job.cancel()` 只置标志，旧协程要跑到挂起点才抛；
            // 试听连点时新请求常常比旧协程的清理还早到（见 TaggedTtsPreviewPlayer.play）。
            // 所以复位点不能只放在取消分支。
            //
            // 这里做的是宿主侧、与插件无关的动作：把本 provider 上一笔**还挂着没人读**的流
            // 关掉。流一关，插件下一次往它写就会失败并自行复位忙标志，不用我们碰插件内部。
            //
            // 为什么不直接调插件 onStop：串行插件的 onStop 语义并不统一（实测 12-11）——
            //   猫箱/豆包：复位 isRequesting，安全；千问完全版：只关 ws；千问国际：空函数；
            //   剪映774：`beginMaoxiangTerminal()` 会置 maoxiangTerminal/isFinished **一次性**
            //   终局守卫——每笔前调一次，后续请求的终局就再也写不出来。
            // ⇒ 宿主不替插件做终局，只负责释放已经没人要的流。
            val serial = isSerialPlugin(source)
            if (serial) abandonOpenStreams()
            val ins = engine?.getAudio(
                text = params.text,
                locale = source.locale,
                voice = source.voice,
                rate = speed,
                volume = volume,
                pitch = pitch,
                source = source,
                timeoutMs = params.requestTimeout
            ) ?: throw IllegalStateException("Engine not initialized: ${plugin.pluginId}")
            trackStream(ins, serial)
        } catch (e: CancellationException) {
            // ===== 11-13 晚：取消后「作废引擎 or 保留引擎」折中（用户选定）=====
            //
            // 背景：11-13 白天实装「取消即作废引擎」，治好了「请等待当前请求完成 /
            // Object PluginJS not found / WS Broken pipe」那套重试风暴，代价是
            // **每次用户跳段/翻页都要重建引擎**。真机日志实测重建开销可观：
            // 用户 7 分钟里 15 次 Engine timeout destroy，其中 8 次紧跟 -3（取消）之后，
            // 每次重建 1~4 秒，期间新请求只能排队 —— 用户体感就是"跳段后要等一下才出声"。
            //
            // 折中：按取消的**来路**分档，只对"脏风险高"的那类作废引擎。
            //   · 超时（TimeoutCancellationException，withTimeout 抛出，它是
            //     CancellationException 的子类）→ 插件本身处理慢/卡住，引擎内部
            //     状态高度可疑：**照旧作废重建**，与旧行为完全一致。
            //   · 其它取消 = 用户主动停止/翻页/跳段、U阅 stop()、破窗重发 →
            //     这是我们自己的调度掐断的，插件通常停在干净位置：**只重置 state，
            //     保留引擎**，下一笔直接用，省掉 1~4 秒重建。
            //
            // 保留档的兜底自愈：万一下一笔真撞上脏状态，合成会失败 → 正常重试链
            // 递增 retries → 重试前也会 removeEngine 重建（见 AbstractMixSynthesizer
            // 的 retry()），等价于旧行为、只多花一次重试；不会比"每次都重建"更差地卡死。
            //
            // 想恢复旧行为（一律作废）：删掉下面的 isTimeout 判断，回到无条件 removeEngine。
            val isTimeout = e is TimeoutCancellationException
            state = EngineState.Uninitialized()
            if (isTimeout) {
                runCatching { CachedEngineManager.removeEngine(source) }
            }
            throw e
        } catch (e: Exception) {
            // 发生网络或其他异常时，重置引擎状态并强制销毁
            // 确保下次请求重新执行 onInit()，实现网络恢复后的自愈
            state = EngineState.Uninitialized()
            onDestroy()
            throw e
        }
    }

    /**
     * 是否「串行型插件」——判据与掐流门**同源**（`DatabaseManager.isParallelSafePlugin`，
     * 见 10.3 唯一入口）：串行插件才有顶层共享的 ws/忙标志，也才有「上一笔的流没人读 ⇒
     * 下一笔撞锁」这回事。池化插件每请求自建连接，替我关流会误伤别路。
     * 判不出来（DB/对象异常）时按「不是串行」处理 = 不动它。
     */
    private fun isSerialPlugin(source: PluginTtsSource): Boolean = runCatching {
        !DatabaseManager.isParallelSafePlugin(source.pluginId, plugin.allowParallel)
    }.getOrDefault(false)

    /**
     * 本 provider 已交出、还没被读完/关闭的流（12-11）。
     * 正常流程里同时只有一个；被取消/被新试听顶替的那笔会漏下来。
     */
    private val openStreams = java.util.concurrent.ConcurrentHashMap.newKeySet<InputStream>()

    /** 新请求来了：把上一笔没人要的流关掉，逼插件释放单飞锁。 */
    private fun abandonOpenStreams() {
        if (openStreams.isEmpty()) return
        val stale = openStreams.toList()
        openStreams.clear()
        for (s in stale) runCatching { s.close() }
        logger.debug {
            "abandoned ${stale.size} unread stream(s) before new request: ${plugin.pluginId}"
        }
    }

    /**
     * 登记交给调用方的流：读完（EOF）或关闭时自动注销。
     * 非串行插件原样返回，不登记（它们并发合法，关流会误伤别路）。
     */
    private fun trackStream(ins: InputStream, serial: Boolean): InputStream {
        if (!serial) return ins
        val tracked = object : java.io.FilterInputStream(ins) {
            private val done = java.util.concurrent.atomic.AtomicBoolean(false)
            private fun finish() {
                if (done.compareAndSet(false, true)) openStreams.remove(this)
            }

            override fun close() {
                try {
                    super.close()
                } finally {
                    finish()
                }
            }

            override fun read(): Int = super.read().also { if (it < 0) finish() }

            override fun read(b: ByteArray, off: Int, len: Int): Int =
                super.read(b, off, len).also { if (it < 0) finish() }
        }
        openStreams.add(tracked)
        return tracked
    }

    override suspend fun onInit() {
        state = EngineState.Initializing
        if (mEngine == null)
            mEngine = TtsPluginEngineManager.get(context, plugin, engineSlot)

        state = EngineState.Initialized
    }

    override fun onStop() {
        super.onStop()
        mEngine?.onStop()
    }

    override fun onDestroy() {
        state = EngineState.Uninitialized()
        mEngine?.onStop()
        // 只清自己那一份实例：池化时若按 pluginId 全清，销毁一路会带走其它路的引擎，
        // 正在并行的另外几段会突然失去引擎（「Object PluginJS not found」）。
        // 整池清理走 CachedEngineManager.removeEngine/removeByPluginId。
        TtsPluginEngineManager.removeOne(plugin.pluginId, engineSlot)
        mEngine = null
    }
}
