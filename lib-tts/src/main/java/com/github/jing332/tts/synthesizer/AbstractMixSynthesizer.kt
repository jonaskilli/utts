package com.github.jing332.tts.synthesizer

import androidx.annotation.MainThread
import android.os.SystemClock
import com.drake.net.utils.withMain
import com.github.jing332.common.utils.toByteArray
import com.github.jing332.database.entities.systts.source.PluginTtsSource
import com.github.jing332.tts.CachedEngineManager
import com.github.jing332.tts.SynthesizerContext
import com.github.jing332.tts.speech.EngineState
import com.github.jing332.tts.error.RequesterError
import com.github.jing332.tts.error.SynthesisError
import com.github.jing332.tts.error.TextProcessorError
import com.github.jing332.tts.speech.EmptyInputStream
import com.github.jing332.tts.synthesizer.event.ErrorEvent
import com.github.jing332.tts.synthesizer.event.Event
import com.github.jing332.tts.synthesizer.event.NormalEvent
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.onFailure
import com.github.michaelbull.result.onSuccess
import io.github.oshai.kotlinlogging.KLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.isActive
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.channels.produce
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.InputStream

abstract class AbstractMixSynthesizer() : Synthesizer {
    companion object {
        // 32→128：缓冲按块计，128块×2048B≈256KB，24kHz下约5.5秒音频，
        // 高倍速听书（1-3x）时盖插件网络等待，消除段间接缝；停止时通道直接丢弃，不影响停止响应
        const val PROCUDE_CAPACITY: Int = 128

        /**
         * 11-29：引擎实例池的**下限**（用户令「只能靠并发解决」）。
         *
         * 为什么需要这个常量：`prefetchConcurrency` 默认 1，池大小直接取它的话
         * 只有 1 个引擎实例 ⇒ 同插件只有一把 `TtsPluginEngineV2.mMutex` ⇒
         * 预热两路并发会在插件锁上排成一条线，本次改造全部空转。
         *
         * ===== 11-30 03:0x：2 → 3（三处终于对齐了）=====
         * 上一批把 U阅 `PRELOAD_LANE_COUNT`/`preloadSlots` 提到 3、批内
         * `preloadSegments` concurrency 提到 3，**唯独漏了这里和 [preloadLane]**，
         * 于是「三处必须是同一个数」的铁律被自己破了：实测（11-30 01:39–01:43 场）
         * UTTS 批级并发**最大值恒为 2**，188.7 秒全压在两路，第三路在门口干等 55s。
         *
         * 三处对齐后：U阅 投 3 路 = 批内并发 3 = 引擎池 3 实例。
         */
        private const val DEFAULT_POOL_FLOOR: Int = 3

        /**
         * 11-30 13:0x（用户实报「同一段生成三张成功卡」/「103 请求中而 105 已成功」）：
         * 播放笔撞上「同 key 预热正在写」时，最多等这么久再复查缓存。
         *
         * 依据：本场预热批完整合成 12~35s，但**单段写盘**完成时刻就是缓存可用的时刻；
         * 播放笔哪怕等到写盘完成，也只需 0~3s，换来省掉一次 2~4s 的重复合成 + 一份带宽。
         * 等不到（预热还早）就直接自己合，不拖慢播放。
         */
        private const val PRELOAD_REUSE_WAIT_MS = 3_000L

        /**
         * 11-30 13:5x（用户实报「1278 先出、3456 后来补」）：批内**提交错开**（毫秒）。
         *
         * ## 现象与诉求
         * 一批 5 段由 3 路并发各自提交，谁先跑到请求点谁先出卡 ⇒ 日志页先看到 1、2、7、8，
         * 3~6 的卡要等它们自己跑到才出现（虽然排序仍按段号，但**卡是后来才冒出来的**）。
         * 用户原话：「你请求123456时就是按顺序请求的，先占位出卡，等结果就行吧」。
         *
         * ## 做法
         * 第 i 段（i 从 0 起）在开跑前等 `i × 本值`；一批 5 段时最大是第 4 段等
         * 4×60 = **240ms**（并行错开，不是逐段累加），使**请求卡按段号先后出现**；
         * 错开后各路仍全并发跑（并发度、总产能都不变，批总耗时只多这几百毫秒）。
         *
         * ⚠️ 只影响「卡片出现顺序」这一观察面，不改任何合成/缓存/带宽行为。
         *   若要更严格的「先全部占位、再填结果」，得给 RequestPayload 加显式占位标记，
         *   属于协议级改动，本批不做（见交接 #043 §九）。
         */
        private const val PRELOAD_SUBMIT_STAGGER_MS = 60L

        /**
         * 预热笔在插件门**排队期间**复查「播放优先」的轮询间隔（12-02 03:0x，修⑦）。
         *
         * 取值依据：单段真实合成中位 0.2s、P90 约 6s；200ms 的发现延迟相当于
         * 最多多占队列 1/5 个短段，对播放感知可忽略，又不会把 `tryLock` 打成忙等
         * （5 次/秒）。⚠️ 这个轮询只在**排队中**跑，拿到门就停，不增加稳态开销。
         */
        private const val PRELOAD_GATE_YIELD_POLL_MS = 200L

        /**
         * 生成静音 PCM 音频数据（不含 WAV 头）
         *
         * 注意：TTS 回调已通过 onSynthesizeStart(sampleRate) 声明了音频格式，
         * 因此 onSynthesizeAvailable 应发送裸 PCM 数据，不能带 WAV 头，
         * 否则 44 字节的 RIFF 头会被当成音频数据播放产生噪音。
         *
         * @param sampleRate 采样率，必须与 onSynthesizeStart 声明的一致
         * @param durationMs 持续时间，默认 100ms
         * @return PCM 格式的字节数组（16bit 单声道）
         */
        fun createSilentPcmAudio(sampleRate: Int = 16000, durationMs: Int = 100): ByteArray {
            val numChannels = 1
            val bitsPerSample = 16
            val numSamples = (sampleRate * durationMs) / 1000
            val dataSize = numSamples * numChannels * (bitsPerSample / 8)
            return ByteArray(dataSize) // 全 0 即静音
        }
    }

    private val logger: KLogger
        get() = context.logger

    /**
     * 产物收集器：并发管线里 fetcher 的成品先进这里，由按序回填协程统一交给播放通道。
     */
    private class PayloadCollector : PayloadSink {
        val payloads = mutableListOf<ChannelPayload>()
        override suspend fun send(payload: ChannelPayload) {
            payloads.add(payload)
        }

        override fun trySendBlocking(payload: ChannelPayload) {
            payloads.add(payload)
        }
    }


    abstract val context: SynthesizerContext

    abstract val textProcessor: ITextProcessor
    abstract val ttsRequester: ITtsRequester
    abstract val streamProcessor: IResultProcessor
    abstract val repo: ITtsRepository
    abstract val bgmPlayer: IBgmPlayer

    var isInitialized: Boolean = false

    /**
     * 11-30：**已销毁**标志（预热静默终结的专用判据，见 requestAndProcess 入口）。
     *
     * 为什么不用 [isInitialized]：它要等 init() 全部成功（含 bgm 初始化）才置 true，
     * 拿它判「是否终结」会把**正常启动期**的预热一起误杀。本标志只表达
     * 「destroy() 调用过」，语义精确；init() 时复位（服务实例可能被复用）。
     */
    @Volatile
    var destroyedFlag: Boolean = false
        private set

    private var maxSampleRate: Int = 16000

    // All enabled configs
    private var mConfigs: Map<Long, TtsConfiguration> = mapOf()
        set(value) {
            field = value
            maxSampleRate =
                mConfigs.values.maxByOrNull { it.audioFormat.sampleRate }?.audioFormat?.sampleRate
                    ?: 16000
        }

    /**
     * 派发一条事件。
     *
     * 11-16（段序保序）：并发合成时段完成顺序 ≠ 段序，而以前每个 worker 在自己完成
     * 那一刻就直接派发 —— 日志文件的行序于是变成「谁先合成完谁先写」。真机实证
     * 01:26 五笔请求行序 15、15、13、14、12（正文顺序 12、13、14、15）。
     *
     * 带 [request] 的事件走该请求自带的闸门（段序缓冲，等按序回填时再放行）；
     * 无请求的全局事件（仓库错、BGM 等）直发。闸门与段号**随载荷传递**，
     * 绝不用共享成员变量——那正是 11-16 上午刚修掉的串值形态。
     */
    private fun event(event: Event, request: RequestPayload? = null) {
        val g = request?.eventGate
        if (g != null) g.push(request.segmentKey, event)
        else context.event?.dispatch(event)
    }

    /**
     * @return null means presetConfigId is not found from database
     */
    private suspend fun textProcess(
        params: SystemParams,
        presetConfigId: Long?,
        // 11-14：段落位置透传（U阅 Bundle 带入，见 ITextProcessor.process 注释）
        paraIndex: Int = -1,
        paraTotal: Int = 0,
        // 11-15（任务书-U阅批量提交多段）：一次请求内带多段。
        // 每段仍**独立**调用一次 textProcessor.process——这是刻意的：
        // 朗读规则引擎的分析缓存、跨章预标注、段落口径都以「段」为单位，
        // 拼成一大段会让缓存键变化、角色识别上下文错乱。
        // 这里只负责「把 N 段的分析结果汇成一个列表」，并行发生在下游 produceSegments。
        batchSegments: List<BatchSegment>? = null,
        // 11-20：后台预加载（单段）。规则侧按「预热」对待——不加赛，省一次请求。
        isPreload: Boolean = false,
    ): Result<List<TextSegment>, SynthesisError> = ruleGate.withLock {
        // ===== 11-29：规则引擎独占门（并发安全的**唯一**前提）=====
        //
        // 为什么必须单独一把锁：TextProcessor 是**单实例共享**的
        //（SystemTtsService 把同一个 mTextProcessor 交给 MixSynthesizer.global），
        // 内部只有一个 Rhino 引擎（`private lateinit var engine: SpeechRuleEngine`）。
        // 而规则 JS 带大量模块级内存态——书章去重、角色表、慢钥统计、分析缓存。
        // 两个线程同时进 process() ⇒ 这些状态互相覆盖（角色表串、书章乱报、
        // 最坏 Rhino 直接崩）。
        //
        // 以前这把"串行"是靠 synthesize() 的全局 mutex 顺带保证的。本版要把
        // 预热和播放分成两条车道并发，全局锁不再覆盖预热 ⇒ 必须把规则段
        // 单独锁住，否则并发立刻踩上面那排雷。
        //
        // 粒度选择：只锁「跑规则」这一小段，锁外才做网络合成。
        // 规则分析是固定支出（AI 分析跟着平台模型速度，改不了），
        // 而插件合成是真正的耗时大头——把两者拆开，才能让网络段真并行。
        textProcessLocked(params, presetConfigId, paraIndex, paraTotal, batchSegments, isPreload)
    }

    /**
     * [textProcess] 的实现体：**必须在 [ruleGate] 锁内调用**。
     *
     * 拆出来只为一件事：让"加锁"这个约束在签名上看得见（调用方想绕也绕不过去），
     * 同时不打乱原函数的断点/日志行号。
     */
    private suspend fun textProcessLocked(
        params: SystemParams,
        presetConfigId: Long?,
        paraIndex: Int,
        paraTotal: Int,
        batchSegments: List<BatchSegment>?,
        isPreload: Boolean,
    ): Result<List<TextSegment>, SynthesisError> {
        val presetConfig: TtsConfiguration? = presetConfigId?.run { repo.getTts(this) }
        if (presetConfigId != null && presetConfig == null) {
            return Err(SynthesisError.PresetMissing(presetConfigId))
        }

        // 批量路径：逐段跑文本处理，按段序拼接结果（顺序即播放顺序，不可乱）
        if (batchSegments != null) {
            if (batchSegments.isEmpty()) return Ok(emptyList())
            val merged = ArrayList<TextSegment>(batchSegments.size)
            for (segment in batchSegments) {
                if (segment.text.isBlank()) continue
                val segmentIndex = if (segment.paraIndex >= 0) segment.paraIndex else paraIndex
                var failure: SynthesisError? = null
                textProcessor
                    .process(
                        segment.text, presetConfig, segmentIndex, paraTotal,
                        // 11-17：能走到批量路径 ⇒ 本笔就是预热批次（batchSegments 非空 =
                        // preload，与 RequestSnapshot.isPreload 同口径）。预热不加赛：
                        // 后台备货不该把请求翻倍。见 ITextProcessor.process 的 isPreload 注释。
                        isPreload = true
                    )
                    .onSuccess { list ->
                        // 11-17 用户令：不再过滤纯符号段——正文里是什么就发什么，
                        // 「“……”」这类段原样进请求、原样进日志（引擎念出来是静音/停顿，
                        // 但日志与正文对得上）。仅保留空白段过滤（纯空白没有文本可念）。
                        val kept = list.filterNot { it.text.isBlank() }
                        // 11-18 晚用户令（推翻同日「补一行带段号的过滤记录」）：整段纯符号的
                        // 过滤记录**一律不落日志页**——播放路径的那些段被 U阅 前置静音、
                        // 根本进不了引擎，日志页只能看到预热路径的一半，半套可见在对账时
                        // 反而误导读日志的人（用户原话「干脆过滤符号都不显示吧」）。
                        // 取证改走调试日志：本行上方的 "batch textProcess" 会打出 unitCount=0；
                        // 播放路径的静音段在 U阅 appLog 有「纯符号段静音跳过: index=N」。
                        // ⚠️ 过滤行为本身不变——kept 为空就继续跳过，只是不再发事件。
                        // 11-30 19:2x：挂上原始段落文本哈希（见 TextSegment.paraTextHash）
                        val paraHash = PreparedParaIndex.textHash(segment.text)
                        merged.addAll(kept.map { it.copy(paraTextHash = paraHash) })
                    }
                    .onFailure { err: TextProcessorError ->
                        event(ErrorEvent.TextProcessor(err))
                        failure = SynthesisError.TextHandle(err)
                    }
                // 单段文本处理失败即整批失败：与单段请求的失败语义一致，
                // 绝不「跳过这一段继续」，否则会静默漏读一句
                failure?.let { return Err(it) }
            }
            logger.info {
                "batch textProcess: segments=${batchSegments.size}, unitCount=${merged.size}"
            }
            return Ok(merged)
        }

        textProcessor
            .process(
                params.text, presetConfig, paraIndex, paraTotal,
                // 11-17：单段路径 = 播放请求，允许加赛。
                // 11-20：例外是「单段预加载」（preload_only）——它走单段合成但要真实音频，
                // 语义仍是后台备货，不该加赛（加赛 = 同一段多发一次请求）。
                isPreload = isPreload
            )
            // 11-17 用户令：同批量路径，只滤纯空白，纯符号段原样保留（正文=TTS 文本）。
            .onSuccess { list ->
                // 11-30 19:2x：单段请求的「原始段落文本」就是 params.text
                val paraHash = PreparedParaIndex.textHash(params.text)
                return Ok(list.filterNot { it.text.isBlank() }
                    .map { it.copy(paraTextHash = paraHash) })
            }
            .onFailure { err: TextProcessorError ->
                event(ErrorEvent.TextProcessor(err))
                return Err(SynthesisError.TextHandle(err))
            }

        return Ok(emptyList())
    }

    /**
     * 缓存键（2026-11-15）：段文本 + 发音源 + 音色 + **最终生效参数** + 输出采样率。
     *
     * 最终参数取 `config.audioParams` 而非 [SystemParams]——三层乘积
     * （全局 × 配置 × 插件）在 resolveTtsPlayback 里已算进 audioParams，
     * 而 U阅 传进来的 SystemParams 里 speed/volume/pitch 恒为 1.0
     * （日志实测：`SystemParams(... speed=1.0, volume=1.0, pitch=1.0)`）。
     * 用错这一层会让「语速改了却命中旧音频」。
     */
    private fun cacheKeyOf(text: String, cfg: TtsConfiguration): String =
        SynthesizedAudioCache.keyOf(
            text = text,
            sourceKey = cfg.source.getKey() + "|" + cfg.source.javaClass.simpleName,
            voice = cfg.source.voice,
            locale = cfg.source.locale,
            speed = cfg.audioParams.speed,
            volume = cfg.audioParams.volume,
            pitch = cfg.audioParams.pitch,
            sampleRate = maxSampleRate,
        )

    private fun cacheKeyOf(segment: TextSegment, params: SystemParams): String =
        cacheKeyOf(segment.text, segment.tts)

    /**
     * 11-20 日志页「试听这一段」取成品音频：命中返回 PCM + 它的采样率，未命中返回 null。
     *
     * 键与 [cacheKeyOf] **逐字段同源**（含采样率取全库最高值 `maxSampleRate`），
     * 别在调用方另算一份——差一位就恒不命中。
     *
     * ⚠️ 采样率**必须**一起返回，不能拿 `configuration.audioFormat.sampleRate` 去播：
     * 缓存里的 PCM 是按 `maxSampleRate` 写的（写缓存处 `targetSampleRate = maxSampleRate`），
     * 与本条配置的 audioFormat 是两个数。用错就是变调。
     */
    fun cachedAudio(text: String, configId: Long): CachedAudio? {
        if (text.isBlank() || configId <= 0L) return null
        val cfg = mConfigs[configId] ?: return null
        return runCatching {
            val pcm = SynthesizedAudioCache.get(cacheKeyOf(text, cfg))
            if (pcm == null || pcm.isEmpty()) null else CachedAudio(pcm, maxSampleRate)
        }.getOrNull()
    }

    /** 合成缓存里取出的成品音频（PCM + 真实采样率，见 [cachedAudio] 的告警）。 */
    data class CachedAudio(val pcm: ByteArray, val sampleRate: Int) {
        // ByteArray 在 data class 里要手写 equals/hashCode，否则退化成引用比较
        override fun equals(other: Any?): Boolean =
            this === other || (other is CachedAudio && sampleRate == other.sampleRate &&
                pcm.contentEquals(other.pcm))

        override fun hashCode(): Int = 31 * pcm.contentHashCode() + sampleRate
    }

    // 11-17（预热复用率 33~45% 排障插桩，装机一轮后可删）：预热写 key 与播放读 key
    // 分别打出来——同一文本两行 key 不同时，从维度明细里直接看差在哪个字段。
    // 只打 DEBUG 且截断 key，不影响行为与性能。
    private fun logCacheKey(stage: String, key: String, text: String, cfg: TtsConfiguration) {
        logger.debug {
            "cacheKey[$stage] key=${key.take(8)} src=${cfg.source.getKey()}|${cfg.source.javaClass.simpleName}" +
                " voice=${cfg.source.voice} locale=${cfg.source.locale}" +
                " sp=${cfg.audioParams.speed} vol=${cfg.audioParams.volume} pitch=${cfg.audioParams.pitch}" +
                " sr=$maxSampleRate text=${text.take(16)}"
        }
    }

    /** 单段预热：已有缓存直接算成功；否则合成并写缓存。 */
    private suspend fun preloadOne(
        segment: TextSegment,
        params: SystemParams,
        // 11-30 19:2x：本段在本请求内的子段序（见 PreparedParaIndex）
        subIndex: Int = 0,
        onCached: ((PreparedParaIndex.Entry) -> Unit)? = null,
    ): Boolean {
        // ===== 12-01 04:2x（修②）：查缓存**必须在前**，让路判定挪到其后 =====
        //
        // ## 为什么要换序（12-01 03:05–03:14 场实锤）
        // 旧顺序「先判让路 → 再查缓存」有个死角：**已备好的段被重提时也会让路**——
        // U阅 按 -8 重提整批时，批里已备好的段走到这里先撞让路门 return false，
        // 外层记「本段没备上」，下轮再提、再让路……日志实证（L771「鹿桃：……」）：
        // 该段 03:06:32/03:06:41 已写缓存，03:07:30.867 重提仍打让路行、ok 不增。
        //
        // ## 两重收益
        // ①重提整批时已备段**秒回 true**（查缓存命中即成功，只发索引组不再合成），
        //   只有真缺的段才走进让路门/合成——与修①（-8 重提）配套，重提成本≈0；
        // ②已备段永远不会被「播放优先门」错误地计入让路名单。
        //
        // ## 让路语义不变
        // 让路判定本身（isPlaybackWaitingFor → return false）一个字没动，只是
        // 排在缓存命中之后——**未备好的段**行为与旧版完全一致：有播放在等就让，
        // 让路不计失败、不推进游标、外层退避重试。
        val key = cacheKeyOf(segment, params)
        if (SynthesizedAudioCache.get(key) != null) {
            onCached?.invoke(
                PreparedParaIndex.Entry(key, maxSampleRate, subIndex, segment.paraTextHash)
            )
            return true
        }
        // ===== 12-01 00:1x：播放优先门——有播放笔在等这个插件门，本轮就让路 =====
        // 只看「段与段之间」这一个安全点：在飞请求绝不打断（WS 插件中途抢占会撞出
        // 「请等待当前请求完成」，见 withPluginGate 的 300ms 锁内收尾注释）。
        // 返回 false = 让路语义（不计失败、不推进游标、外层退避重试），与既有 -8 一致。
        if (isPlaybackWaitingFor(segment.tts)) {
            logger.info { "preload yields for playback (播放优先门): ${segment.text.take(20)}" }
            return false
        }
        logCacheKey("preWrite", key, segment.text, segment.tts)

        // 11-30 13:0x：同 key 已在写 ⇒ 不再合成第二份，等它写完直接算成功。
        val mine = CompletableDeferred<Unit>()
        val running = inflightCacheWrites.putIfAbsent(key, mine)
        if (running != null) {
            runCatching { withTimeoutOrNull(PRELOAD_REUSE_WAIT_MS) { running.await() } }
            if (SynthesizedAudioCache.get(key) != null) {
                onCached?.invoke(
                    PreparedParaIndex.Entry(key, maxSampleRate, subIndex, segment.paraTextHash)
                )
                return true
            }
            // ===== 12-01 22:4x（修④）：静默 return 补日志——12-01 场 2 笔「3.2s 全零批」
            // 无从归因就是走了这条路径（同 key 在途、等 3s 没等到成品）。没这行就只能猜。
            logger.debug {
                "preload skip: 同 key 在途写未在 ${PRELOAD_REUSE_WAIT_MS}ms 内完成，本段不算备上：${segment.text.take(16)}"
            }
            return false
        }

        val sink = CollectSink()
        return try {
            try {
                requestAndProcess(
                    sink, params.copy(text = segment.text), segment.tts,
                    roleName = segment.roleName,
                    bookName = segment.bookName,
                    chapterTitle = segment.chapterTitle,
                    paraIndex = segment.paraIndex,
                    paraTotal = segment.paraTotal,
                    // ⚠️ 11-16 用户令（「预热是辅助提速，不能拖后腿」）：**预热不重试、不切备用**。
                    // 预热撞上同插件串行门后若照常走 retry，会等引擎超时 2 分钟 → 切备用 → 再等，
                    // 用户看到的是「没声音等很久」。预热失败最坏只是该段播放时现场合成（约 1.3s）。
                    maxRetries = 0,
                    // 预热不出日志卡片（见 requestAndProcess 的 emitHitLog）
                    emitHitLog = false,
                    // 11-16：只关 emitHitLog 拦不住「未命中」那条路，必须显式标预加载，
                    // 否则预热段会在日志页冒充播放卡。
                    isPreload = true,
                    // 11-30 19:2x：预合成索引要的子段序/段落哈希
                    paraSubIndex = subIndex,
                    paraTextHash = segment.paraTextHash,
                    onSegmentCached = onCached,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn(e) { "preload failed: ${segment.text.take(20)}" }
                return false
            }

            // 11-30 21:0x（复核揪出双重登记）：成功登记只由 requestAndProcess 里的
            // onSegmentCached 回调负责一次；这里**不能再 invoke**，否则同一子句收两遍，
            // 组大小超过应有句数 ⇒ 整组永远发布不出去（首次预热成功即失效）。
            // 12-01 22:4x（修④）：全零之外的「静默 return false」补一行——
            // requestAndProcess 成功返回但 CollectSink 没攒到任何字节（异常面之外的
            // 空路径），不给日志就永远无法与「3.2s 全零批」这类现场对账。
            val pcm = sink.toByteArrayOrNull() ?: run {
                logger.debug {
                    "preload skip: 合成返回但无音频字节（CollectSink 为空），本段不算备上：${segment.text.take(16)}"
                }
                return false
            }
            // ===== 12-01 02:1x：全零音频（静音占位）绝不写缓存、也不算备好 =====
            //
            // ## 事故（12-01 00:42:09–00:43:01，「而且能在自己妻子身上一掷千金九千万」被整段吞掉）
            // 通义千问回 `未收到音频 (Close:1000)` → 预热笔 maxRetries=0 → 撞重试上限 →
            // requestAndProcess 的收尾分支塞 **100ms 全零静音** 到 sink（本意「别让调用方干等」）。
            // 这里 `sink.toByteArrayOrNull()` 把这 100ms 静音当成成品收下并 put 进 synth_cache
            // ⇒ 00:43:01 播放请求命中这条「缓存」⇒ 播 0.1 秒空白 ⇒ 整段被跳过，
            // 而日志上只有一条「请求音频」、UI 还显示成功。
            //
            // 判据用「全零」而不是长度：静音占位定义就是全 0 字节；真正的成品哪怕只有一个
            // 语气词也必有非零采样点。按内容判不会误杀，按长度判会。
            // 全零 ⇒ 返回 false（= 本段没备上），外层按「未备」处理、下轮重备，
            // 播放侧仍走现场合成——绝不把静音冒充成「已备」。
            if (pcm.isEmpty() || pcm.all { it == 0.toByte() }) {
                logger.debug { "preload 拿到全零音频（静音占位），不写缓存、不算备好：${segment.text.take(16)}" }
                return false
            }
            SynthesizedAudioCache.put(key, pcm)
            true
        } finally {
            // 11-30 13:0x：摘登记必须无条件执行（成功/失败/取消/提前 return 都要走），
            // 否则播放笔会白等满 PRELOAD_REUSE_WAIT_MS。
            inflightCacheWrites.remove(key, mine)
            if (!mine.isCompleted) mine.complete(Unit)
        }
    }

    private suspend fun preloadSegments(
        segments: List<TextSegment>,
        params: SystemParams,
    ): Int {
        if (segments.isEmpty()) return 0
        // 11-29 晚（无尽备货模型，见《技术文档/无尽备货模型-20261129.md》）：并行度 2→**3**。
        //
        // 沿革：起初恒串行 1 路（怕撞门）→（[pluginGates] 跨批全局锁上线）2 路——
        // 同插件自动串行、不同插件真并行。3 的依据：allowParallel 白名单主力
        // （讯飞/火山 V1 无状态）可真并行；不可并行插件（豆包类 WS）由 pluginGates
        // 自动排队，多开无害。空闲期 3 路吃满「备货本事」；播放期由下方
        // [playbackPeriodGate] 限 1 路跟随供给，两者各管一层别合并。
        //
        // ===== 12-01 02:3x：**「多开无害」是错的，改为按「有没有锁」分档 =====
        //
        // ## 用户口径（他只听声音，日志只是证据）
        // 「我希望流畅地播放，日志也是正常的」。真机 12-01 00:41 场：
        // 点开第 1 段 00:41:46.693 提交 → 三批预热同时起跑 → 段 1 第二次请求
        // 00:41:49.886 → 一直等到 00:41:57.397 才有第一个预热批结束 →
        // **00:42:01.4 才出声（16 秒空白）**。中间夹在它前面的正是
        // 预热段 7/10/13/16（正文里还远在后面）。
        //
        // ## 为什么「多开无害」站不住
        // 3 路对**有锁插件**不是"排队的多"，而是**一次性把门占住 3 个合成的时间**：
        // 播放笔要的那一笔只能等整个 3 段批做完。而且 3 路抢同一把锁 ⇒
        // 谁先抢到谁跑、段序完全不保证（用户实拍「缺 456 后补」）。
        //
        // ## 新判据：**看这个插件有没有跨批锁**（不认白名单，随你换声音自适应）
        //   · `gateFor(...) == null`（真并行插件）：3 路照旧，吞吐一分不减；
        //   · 有锁：**并发压到 1**，严格按段序一段段来 ⇒
        //     ① 排队顺序＝正文顺序（播放要的永远是下一个，不会排到段 7 后面）；
        //     ② 播放最多等 **1 段**合成，而不是最多等 3 段。
        // 为什么不用 allowParallel 白名单判：那份名单是 `DatabaseManager`
        // 里一次性 DB 迁移（MIGRATION_35_36）写死的，**用户之后导入/更换的插件
        // 全是默认值 0**。用它判等于「没测过的插件一律当串行」，用户换声音就失效。
        // 判「有没有锁」是运行时事实，不依赖任何名单。
        //
        // ## 代价（如实记）
        // 有锁插件的空闲期备货吞吐从「3 段一批并排等锁」变成「1 段接 1 段」——
        // 但那种并排本来就只是排队，**总时长不变**（1 把锁一次只放 1 个进去）；
        // 唯一真实损失是「准备下一段的 300ms 锁内收尾窗口」不再重叠，可忽略。
        //
        // ⚠️ 判据必须收窄到「整批都是同一个有锁插件」，不能写成「有一个就降」：
        // 一批 3 段常混着不同角色/插件（旁白千问 + 对话讯飞）。若只要有一个上锁插件
        // 就把整批压到 1，那些**真并行**的插件也被连累串行 ⇒ 白亏吞吐。
        // 只有「整批同一个有锁插件」这一种情形，3 路才是纯排队、压到 1 才净赚。
        //
        // ===== 12-02 03:4x（修⑨）：判定改为「按插件分组」而不是「整批是否纯」=====
        //
        // ## 现场（12-01 23:11–23:16 场）
        // 43 批里有 **4 批本应降到 1 路却判成了 3 路**，且这 4 批实际**只涉及一个插件**
        // （全是讯飞配音）：23:13:16(6段) / 23:13:26(4段) / 23:14:36(4段) / 23:16:09(5段)。
        // 它们正是「同一插件 3 段并排抢同一把门」的来源，直接制造出 18680ms 的排队。
        //
        // ## 核心论证：allowParallel=false 时，3 路并发的**真实产出是 0**
        //
        // 《无尽备货模型》§三·改2 写「空闲期并发 2→3」，依据是
        // 「allowParallel 白名单（讯飞/火山无状态可并行）⇒ 多开无害」。
        // 这条设计**只对 allowParallel=true 的插件成立**。本项目实测该字段为 false，
        // 于是同一段代码在两层同时被串行化（两处判据同源，都是 allowParallel）：
        //
        //   · AbstractMixSynthesizer.gateForOf  ⇒ 加 pluginGates（**每 pluginId 一把 Mutex**）
        //   · CachedEngineManager.isParallelSafe ⇒ poolSize = 1（**只有一个引擎实例**）
        //
        // ⇒ 3 路预热抢 1 把锁 + 1 个引擎实例：**吞吐增益为 0，只是 3 笔并排排队**。
        // 这不是「多开无害」，是**多开纯等待**——它唯一的实际后果就是
        // 把播放笔要排的前方队首从 1 段拉长到 3 段。
        //
        // ## 为什么 allowParallel 会是 false（真因，与设计无关）
        // 白名单本身写得没问题（DatabaseManager.kt:297 确有讯飞配音），
        // 但它只由 MIGRATION_35_36 **在升级那一刻灌一次 1**；而
        // `PluginDao.insert` 是 `@Insert(onConflict = REPLACE)` ⇒
        // 用户之后每重导/覆盖一次插件，该行被整体 REPLACE，`allowParallel` 回到默认 0。
        // 交叉证据：同场讯飞出现 **42 次「等插件门」**——若 allowParallel=true，
        // gateForOf 返回 null，根本不会进 pluginGates，这行日志不可能存在。
        //
        // ## 本改动与 §三·改2 的关系（不是推翻，是收窄适用面）
        // §三·改2 的 3 路在 allowParallel=true 时**原样保留**（本函数不降档）；
        // 只有 allowParallel=false（真实运行态）才压到 1 路。
        // ⚠️ 若将来修好 REPLACE 冲字段的问题、让白名单真正生效，讯飞会自动回到
        // 3 路并行（因为 lockedPluginIdOf 对它返回 null）——**本改动自带这个开关**，
        // 不需要再动这里。
        //
        // ## 旧判据为什么漏（两个含义被混用）
        // 旧代码 `if (gateForOf(seg.tts) == null) { allLocked = false; break }` 把
        // `gateForOf` 返回 null 的**两种完全不同的含义**混为一谈：
        //   · A 真并行插件（allowParallel=true）⇒ 该放 3 路，返回 null 是对的；
        //   · B 该段元数据没回填（src.plugin == null）⇒ 也返回 null，但它**仍会上锁**
        //     （gateFor 读的是 pluginId，与元数据无关）。
        // 旧判据还要求「整批只有一个插件」才降档，混批时哪怕 5 段里 4 段同属一个
        // 锁插件也不降——本场 4 个批全中这个漏洞。
        //
        // ## 修法
        // 用 [lockedPluginIdOf] 取每段的真实插件 id（元数据缺失时按有锁对待，保守）；
        // 判「本批是否存在任一有锁插件占 ≥2 段」——是则降到 1 路。
        // 附带第二层收益：降档后 `batchGate` 生效（同插件**全局同时只跑 1 批**），
        // 把「多批并发 × 3 路」的排队面也一并消掉——这层是文档没算到的。
        val lockGroup = run {
            // pluginId -> 该插件在本批的段数（只统计「有跨批锁」的段）
            val lockedCount = HashMap<String, Int>()
            // 是否存在无法判定归属的段（非插件源）——这类段不参与降档计算
            var sawNonPlugin = false
            for (seg in segments) {
                val id = lockedPluginIdOf(seg.tts)
                if (id == null) { sawNonPlugin = true; continue }
                lockedCount[id] = (lockedCount[id] ?: 0) + 1
            }
            // 最大同锁插件段数 ≥2 ⇒ 并发 3 就是纯排队，必须降到 1
            val worst = lockedCount.values.maxOrNull() ?: 0
            logger.debug {
                "preloadSegments 锁分组：lockedCount=$lockedCount nonPlugin=$sawNonPlugin"
            }
            // 返回降档依据：worst≥2 时给出那个 pluginId（用于批级串行灯）
            if (worst >= 2) lockedCount.entries.maxByOrNull { it.value }!!.key else null
        }
        val soleLockedPlugin = lockGroup != null
        val concurrency = if (soleLockedPlugin) 1 else 3
        logger.info {
            "preloadSegments: concurrency=$concurrency（同锁插件聚簇=${lockGroup ?: "无"}）, segments=${segments.size}"
        }
        val gate = Semaphore(concurrency)
        // ===== 12-01 02:4x（独立复核指出）：批级串行——跨批也只有 1 段预热在飞 =====
        //
        // 见 [preloadBatchGates] 注释。只在「整批同一有锁插件」时生效：
        // 这样 U阅 的 3 个 preloadSlots 同时投来的 3 批，实际只有 1 批在跑，
        // 播放笔最多等 1 段合成（而不是 3 段）。
        // 锁在**本批所有段跑完之后**才释放（try/finally），不是提前放。
        val batchGate = if (soleLockedPlugin) {
            // 12-02 修⑨：用锁分组得出的那个 pluginId（不再取 segments.first()，
            // 混批时 first 可能不是那个聚簇最大的插件）
            lockGroup?.let { preloadBatchGateOf(it) }
        } else null
        // ===== 12-02 04:0x（修⑩·批级门加超时）：治「一笔卡死堵住整个插件」 =====
        //
        // ## 为什么必须加（修⑨放大了暴露面）
        // `batchGate.acquire()` 原来是**无超时阻塞**：若某一批卡在内部（插件死连接、
        // 流读打满 `streamTimeout`），许可迟迟不还，同插件**后续所有预热批**
        // 会在门口无限期排队 —— 表现为「备货彻底停住」，而播放侧只能靠现场合成兜底。
        // 修⑨把 9 个批从「不走 batchGate」改成「走 batchGate」，
        // 暴露面从少数批扩大到全部同锁插件批，这个隐患必须一并堵上。
        //
        // ## 语义：与插件门硬超时（20s）同口径
        // 20s 内拿不到批许可 ⇒ 本批**让路**（返回 0 段产出，不计失败）：
        //   · 上层 `preloadSegments` 返回 ok=0 ⇒ SystemTtsService 回 -8 ⇒ U阅 重提；
        //   · 不推进任何调用方状态、不占门、不写缓存，与既有让路语义完全一致；
        //   · `withTimeoutOrNull` 返回 null 时**没有拿到许可**，因此绝不能 release
        //     （下方 finally 用 `acquired` 标志控制，见 try 块）。
        //
        // ⚠️ 20s 的依据与插件门超时同一份实测：单段正常合成 P90 ≈ 6s，
        // 一整批（≤6 段）串行最坏也就十几秒；20s 拿不到必然是前一批真卡了。
        val BATCH_GATE_WAIT_TIMEOUT_MS = 20_000L
        var batchGateAcquired = false
        if (batchGate != null) {
            // 排队等前一批跑完。可取消：服务销毁/切书时本批在门口就能被掐掉。
            logger.info { "预热批排队等前一批（同插件全局单批）：${segments.size} 段" }
            val waitStart = SystemClock.elapsedRealtime()
            val got = withTimeoutOrNull(BATCH_GATE_WAIT_TIMEOUT_MS) {
                batchGate.acquire()
                true
            } ?: false
            if (!got) {
                val waitedMs = SystemClock.elapsedRealtime() - waitStart
                logger.warn {
                    "预热批等前一批超时(${waitedMs}ms，pluginId=${lockGroup})⇒ 本批让路，" +
                        "${segments.size} 段本轮不备（不计失败，U阅 重提）"
                }
                // 让路语义：0 段产出 ⇒ 服务层回 -8 ⇒ U阅 重提（已备段重提时查缓存秒回）
                return 0
            }
            batchGateAcquired = true
            val waitedMs = SystemClock.elapsedRealtime() - waitStart
            if (waitedMs >= 1000) {
                logger.info {
                    "预热批等到前一批跑完：${waitedMs}ms（pluginId=${lockGroup}，${segments.size} 段）"
                }
            }
        }
        // ⚠️ 从这里到函数出口**必须**保证 batchGate 被释放（成功/异常/取消都要走）。
        // 用 try/finally 兜住：`acquire()` 之后任何一层抛出 CancellationException
        // （服务销毁、切书）都会跳过下面所有代码——不放的话同插件后续预热批
        // 会永久卡在门口等一把不会回来的许可，表现为「备货彻底停住」。
        try {
        // ===== 11-29 16:5x（真机 15:31–15:41 实测）：协程作用域改 SupervisorJob 独立根 =====
        //
        // ## 为什么改挂 **SupervisorJob 独立根**（保留的基建，方案 A 继续用）
        // 旧写法 `coroutineScope { segments.map { async {...} } }`：每个 async 子协程
        // 都挂在本批的 coroutineScope Job 上，服务层任何一处 cancel 批 Job 都会
        // 连坐所有段。独立根后段与段互不传染，也允许段内 delay 等待而不拖死整批。
        //
        // ## 现行等待语义（方案 A，见下方段内注释）
        // 播放笔在跑 ⇒ 段原地 delay 等播放锁空；不再失败、不再被掐、不再重提。
        // 历史沿革（按段掐及其废弃原因）见段内注释与服务层播放到达分支。
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        // 11-30：登记本批作用域——服务销毁时要能掐掉（见 [preloadScopes] / [destroy]）。
        preloadScopes.add(scope)
        // ===== 11-30 20:3x（复核修正）：索引按「整段一整组」发布 =====
        // 子段序与每段应有子句数在并发启动前定死；收集成功子句，全部到齐才发新组。
        // 缺一句就整组不发布 ⇒ 播放侧查不到组 ⇒ 回退慢路径，宁慢不串。
        val indexByPara = HashMap<Int, Int>()
        val expectedByPara = segments.groupingBy { it.paraIndex }.eachCount()
        val hashesByPara = segments.groupBy { it.paraIndex }
            .mapValues { (_, group) -> group.first().paraTextHash }
        val successfulByPara = java.util.concurrent.ConcurrentHashMap<Int, MutableList<PreparedParaIndex.Entry>>()
        val segJobs = segments.mapIndexed { order, seg ->
            val subIndex = indexByPara.getOrDefault(seg.paraIndex, 0)
            indexByPara[seg.paraIndex] = subIndex + 1
            val onCached: (PreparedParaIndex.Entry) -> Unit = { entry ->
                successfulByPara.getOrPut(seg.paraIndex) {
                    java.util.Collections.synchronizedList(
                        ArrayList<PreparedParaIndex.Entry>()
                    )
                }.add(entry)
            }
            // async 而不是 launch：要拿每段的布尔结果（成功=已写缓存）。
            scope.async {
                // 11-30 13:5x：按段号错开提交，让请求卡按 1,2,3,4,5 的顺序先出现
                //（用户诉求「先占位出卡，等结果就行」）。错开只影响提交先后，
                // 各路随后仍并发跑，产能不变。
                if (order > 0) delay(order * PRELOAD_SUBMIT_STAGGER_MS)
                gate.withPermit {
                    // ===== 无尽备货（11-29 晚，替代方案 A 的「播放即全停」）=====
                    //
                    // ## 为什么再改（方案 A 与无尽备货目标冲突）
                    // 方案 A 播放期预热全停 ⇒ 连续朗读时缓冲只出不进，长会话必见底
                    // ⇒「暂停缓存→朗读磕绊」循环的结构根因。但 18:50 场的带宽账
                    // （2 路并发 ⇒ 播放 P50 2.8→4.5s）同样真实，全抢也不行。
                    //
                    // ## 新语义：分层限流，不是开关
                    //   · 空闲期（无播放）：上面 [concurrency] 路全量并发（快速备货）；
                    //   · 播放期（mutex 被播放笔持有）：只放行 [playbackPeriodGate]
                    //     的 1 路跟随供给（≈1.26× 消耗，缓冲缓慢正向积累，
                    //     带宽占用压到最小），其余段在本门口排队等播放窗口结束。
                    // 段开跑时检查一次播放锁；已在跑的段不掐（瞬态重叠 ≤ 并发度，
                    // 暴露窗口=单段时长）。方案 A 的 20s deadline 等待退役——
                    // 本语义下没有无限等：播放期门口的段随锁空逐段放行。
                    // 回退：还原本块为 11-29 19:1x 版本（git 历史），见
                    // [playbackPeriodGate] 注释。
                    if (mutex.isLocked) {
                        // 12-01：PLAYBACK_PERIOD_LANES=0 ⇒ 方案 A（播放期不备货）。
                        // 直接判本轮不备（false=没备上，与「让路」同待遇：不计失败、不推进游标），
                        // 绝不给 Semaphore 传 0——那会永久阻塞而不是「全停」。
                        if (PLAYBACK_PERIOD_LANES <= 0) {
                            false
                        } else {
                            playbackPeriodGate.withPermit { preloadOne(seg, params, subIndex, onCached) }
                        }
                    } else {
                        preloadOne(seg, params, subIndex, onCached)
                    }
                }
            }
        }
        var ok = 0
        for (j in segJobs) {
            runCatching { if (j.await()) ok++ }
                .onFailure { if (it !is CancellationException) logger.warn { "preload seg error: ${it.message}" } }
        }
        // 11-30：正常收尾即摘登记（防表只涨不落）。destroy 时若已 cancel，这里照旧摘。
        preloadScopes.remove(scope)
        // 11-30 20:3x：整段子句全部成功才发布索引组（任一句缺失则整组不发布）
        successfulByPara.forEach { (para, collected) ->
            val expected = expectedByPara[para] ?: return@forEach
            val hash = hashesByPara[para] ?: return@forEach
            val snapshot = synchronized(collected) { collected.toList() }
            if (snapshot.size != expected) return@forEach
            val first = segments.firstOrNull { it.paraIndex == para } ?: return@forEach
            runCatching {
                PreparedParaIndex.replaceGroup(
                    first.bookName, first.chapterTitle, para, hash,
                    snapshot.sortedBy { it.subIndex },
                )
            }
        }
        return ok
        } finally {
            // ===== 12-01 02:4x：批级串行灯无条件释放（与上方 try 配对）=====
            // 成功、某段抛异常、整批被取消——三种情况都走这里。
            //
            // ===== 12-02 04:0x（修⑩配套，必须判标志）=====
            // 修⑩给 acquire 加了 20s 超时：**超时 = 没拿到许可**，此时绝不能 release
            // （会把别人的许可放掉 ⇒ 同插件并发数被抬到 2，反而更堵）。
            // 超时路径已在上方 `return 0` 提前退出、本不会走到这里；
            // 但保留 `batchGateAcquired` 判断是**防将来改动**（比如有人把 return 0
            // 改成 continue）——宁可多一个判断，不要留一个可释放别人锁的入口。
            if (batchGateAcquired) batchGate?.release()
        }
    }

    /**
     * @return null means request failed, [EmptyInputStream] means direct play
     *
     */
    /**
     * 11-16：跨批插件门（见 [pluginGates] 注释）。
     *
     * 拿不到锁（别的批次正在用同一插件）就是**排队等待**：这正是设计目标——
     * 让预热批和播放批**共用**同一个插件锁，而不是各自为政撞出
     * 「请等待当前请求完成」。
     */
    private suspend fun <T> withPluginGate(
        request: RequestPayload,
        block: suspend () -> T,
    ): T {
        val gate = gateFor(request) ?: return block()
        // ===== 12-01 04:2x（修③）：插件门等待打点——治「25 秒空档无法归因」的取证盲区 =====
        //
        // ## 为什么加（12-01 03:09 场留下的缺口）
        // 段 42 播放笔 03:09:06.614 受理、03:09:31.773 才出音频，中间 25.2s 在
        // debug.log 里零痕迹：分不清是「排在插件门后面等前一笔」还是
        // 「插件服务器本身慢」。两个嫌疑各有对策（等门 ⇒ 调度问题；插件慢 ⇒
        // 网络/服务问题），没打点就只能猜。两侧打点后：
        //   · 有「等插件门 XmS」行 ⇒ 时间耗在排队，看上一笔持锁者是谁；
        //   · 没有该行但段仍慢 ⇒ 时间耗在插件内部（jsPost/网络），门不背锅。
        // 与既有「播放等待合成锁」打点（synthesizeLane，≥500ms 才打）同一口径。
        val gateWaitStartedAt = SystemClock.elapsedRealtime()
        // ===== 12-01 22:4x（修②·插件门硬超时）：堵门最长 20 秒，宁可放弃不陪葬 =====
        //
        // ## 为什么加（12-01 11:22–13:57 场实证）
        // 豆包插件门被死连接持有 80.5s / 85.7s / 87.6s（三笔 >80s），堵门期间同插件
        // 全部预合成笔排队干等；U阅 端单段停顿累计 ~4 分钟（13:47:56–13:52:09）。
        // 持有方是插件内部的流读超时（streamTimeout = requestTimeout×3，弱网/死连接
        // 时必然打满），排队者只能陪着挂。
        //
        // ## 语义
        // 20s 内拿不到门 ⇒ 放弃本笔：预热笔走让路语义（-8，U阅 重提，已备段查缓存
        // 秒回）；播放笔抛 PluginGateTimeout ⇒ 上层按请求失败走既有重试/备用链。
        // 20s 的依据：单段正常合成 P90 ≈ 12s（11 时场实测），正常排队不会被误杀；
        // 80s+ 级堵门被硬切后，队列 20s 一放，损失从分钟级降为一个重试周期。
        //
        // ⚠️ 用 withTimeoutOrNull 包 lock()：lock() 是可取消挂起（会真等），超时返回
        // null = 没拿到锁；kotlinx 保证「已授予但被取消」的锁会自动释放，不泄漏。
        // 不能用 tryLock——那是立即返回、根本不等待。
        // 播放笔等待中的登记（notePlaybackWaiting）在 finally 兜底摘除，提前返回也
        // 不会漏摘（见下方 finally）。
        val PLUGIN_GATE_WAIT_TIMEOUT_MS = 20_000L
        val isPreloadReq = request.isPreload
        val pluginId = (request.config.source as? PluginTtsSource)?.pluginId ?: ""
        if (!isPreloadReq) notePlaybackWaiting(pluginId, +1)
        try {
            // ===== 12-02 03:0x（修⑦·排队期让路复查）：预热笔**在门队列里**也要给播放让路 =====
            //
            // ## 现场（12-01 23:11–23:16 场，用户第 4 次报「请求乱序、播放卡顿」）
            // 57 笔播放笔从「提交」到「开合成」：中位 0.31s，但尾部 index=57 等 18.39s、
            // index=55 等 16.57s、index=39 等 12.77s。逐笔拆开看，这些时间**几乎全在
            // 「等插件门」**：讯飞配音单笔真实请求中位只有 0.2s，而 `等插件门` 中位
            // 5273ms、最长 18680ms（43 次等待里 19 次 >5s、6 次 >10s）。
            //
            // ## 为什么现有「播放优先门」拦不住
            // 播放优先门（见 `preloadOne` 里 `isPlaybackWaitingFor`）只在**每段开跑前**
            // 查一次。一旦预热笔已经排进 `gate.lock()` 队列，它就**卡在队列位置上不动**：
            // 后面到达的播放笔只能排在这些预热笔之后。于是出现用户截图那一幕——
            // 段 56 迟迟「请求中」，而段 57/59/60 早已「预」好。
            //
            // 让路语义本身没问题（不计失败、不推进游标、外层退避重试），缺的只是
            // **在排队期间也行使这个语义**。这里把 `lock()` 换成「可被打断的排队」：
            // 排队期间每 200ms 醒一次，若发现同插件有播放笔在等门 ⇒ 立刻放弃本笔
            // （抛 PluginGateTimeout 走让路语义），把队列位置让给播放笔。
            //
            // ⚠️ 只对**预热笔**生效：播放笔自己绝不让路（否则互相谦让、谁也跑不了）。
            // ⚠️ 放弃时**没有**拿到锁，所以不能 unlock——`gateAcquired=false` 分支里
            // 直接抛异常，不进入下面的 unlock 路径（与 20s 超时同一出口，语义一致）。
            // ⚠️ 复查用 `isPlaybackWaitingFor(request.config)`：它读的是
            // `playbackGateWaiters`，由播放笔在**进门之前**+1、出门之后-1，所以
            // 「播放正在排队」这件事在预热笔排队期间是可见的。
            val gateAcquired = withTimeoutOrNull(PLUGIN_GATE_WAIT_TIMEOUT_MS) {
                if (isPreloadReq) {
                    // 预热笔：排队期间周期性复查让路判据（可被播放笔挤出队列）
                    awaitPreloadGateOrYield(gate, request, pluginId, gateWaitStartedAt)
                } else {
                    // 播放笔：照旧阻塞等门（绝不主动让路），由 20s 硬超时兜底
                    gate.lock()
                    true
                }
            } ?: false
            if (!gateAcquired) {
                // 没拿到门：预热笔走让路语义（-8），播放笔按失败重试。不再无限陪等。
                val waitedMs = SystemClock.elapsedRealtime() - gateWaitStartedAt
                logger.warn {
                    "等插件门超时(${waitedMs}ms)：pluginId=$pluginId，本笔=" +
                        "${if (isPreloadReq) "预热" else "播放"} text=${request.params.text.take(12)} ⇒ 放弃本笔" +
                        if (isPreloadReq) "（让路，U阅 重提）" else "（走重试/备用链）"
                }
                throw PluginGateTimeout(waitedMs, pluginId)
            }
            return try {
                // ===== 修③（12-01 04:2x）：拿到锁的一刻结算等待时长 =====
                val gateWaitMs = SystemClock.elapsedRealtime() - gateWaitStartedAt
                if (gateWaitMs >= 500) {
                    logger.warn {
                        "等插件门: ${gateWaitMs}ms（pluginId=$pluginId，本笔=" +
                            "${if (isPreloadReq) "预热" else "播放"} text=${request.params.text.take(12)}）"
                    }
                }
                try {
                    block()
                } finally {
                    // 11-16 晚：锁内收尾窗口（真机 18:57 跳段实锤——豆包的「当前请求」
                    // 标志复位是异步的）。⚠️ delay 与 unlock 必须分属两层 finally：
                    // 取消时 delay(300) 立即抛 CancellationException，若两步同帧，
                    // unlock 会被跳过 ⇒ 锁滞留 ⇒ 同插件后续全部 20s 超时（死锁面）。
                    // withLock 原实现正是两帧结构（delay 在用户 finally、unlock 在
                    // withLock 自己的 finally），此处手工还原同一保证。
                    delay(300)
                }
            } finally {
                // 无论成功、业务异常还是取消，锁都必然释放（第二帧兜底）。
                gate.unlock()
            }
        } finally {
            if (!isPreloadReq) notePlaybackWaiting(pluginId, -1)
        }
    }

    /**
     * 12-02 03:0x（修⑦）：**预热笔专用的「可被打断排队」**。
     *
     * ## 要解决什么
     * `gate.lock()` 是纯阻塞等待：一旦排进队列就卡在队列位置上，后来到达的播放笔
     * 只能排它后面。现场（12-01 23:11–23:16）播放笔等门中位 4938ms、最长 15768ms，
     * 而这些时间几乎全耗在「前面有几笔预热笔在排队」。
     *
     * ## 做法
     * 每 [PRELOAD_GATE_YIELD_POLL_MS] 醒一次，按**这个顺序**判断：
     *   1. 先看有没有播放笔在等同一把门 → 有就**立刻让路**（抛 [PluginGateTimeout]，
     *      走既有让路语义：不计失败、不推进游标、外层退避重试）；
     *   2. 没有播放笔才尝试 `tryLock` 抢门。
     *
     * ## 为什么顺序必须是「先让路、后抢门」
     * 若先 `tryLock`：预热笔可能抢在**正在排队的播放笔**之前拿到锁（`tryLock` 是
     * 插队语义，不排队），那就把「播放优先」彻底做反了——这正是要修的病。
     * 所以只有确认「此刻没有播放笔在等」时才允许抢。
     *
     * ## 为什么不会饿死预热
     * 播放笔只在「自己排队等门」的那段时间里计数 +1，拿到门就 -1（见
     * [withPluginGate] 的 finally）。播放是单线程逐段消费的，两次播放之间必有间隙，
     * 预热笔在间隙里就能拿到门；且让路不计失败、下一轮会重提。
     *
     * ⚠️ 本函数**只在成功抢到门时返回 true**，返回 true 表示锁已在本协程手里，
     * 调用方的 `finally { gate.unlock() }` 会正确释放。让路/超时路径抛异常，
     * **不持有锁**，因此绝不能走 unlock。
     */
    private suspend fun awaitPreloadGateOrYield(
        gate: Mutex,
        request: RequestPayload,
        pluginId: String,
        gateWaitStartedAt: Long,
    ): Boolean {
        while (true) {
            // ① 播放优先：有播放笔在等同一把门 ⇒ 本预热笔让路（不占队列位置）
            if (isPlaybackWaitingFor(request.config)) {
                logger.debug {
                    "预热让路（门队列中，让给播放）：pluginId=$pluginId，" +
                        "已排队 ${SystemClock.elapsedRealtime() - gateWaitStartedAt}ms text=${request.params.text.take(12)}"
                }
                throw PluginGateTimeout(
                    SystemClock.elapsedRealtime() - gateWaitStartedAt, pluginId
                )
            }
            // ② 没有播放在等，才尝试拿门（tryLock = 不排队插队，但此刻队列里没有
            //    需要优先的播放笔，抢到是安全的）
            if (gate.tryLock()) return true
            delay(PRELOAD_GATE_YIELD_POLL_MS)
        }
    }

    /**
     * 12-01 22:4x（修②）：插件门排队超时信号。
     * 预热笔：被 [preloadOne] 外层 catch 记为本段未备上（返回 false ⇒ -8 让路语义）；
     * 播放笔：进入既有重试/备用引擎链（与网络超时同一处理面）。
     * 持有锁的笔不受影响——本异常只发生在「排队 20s 仍未拿到锁」的笔上。
     */
    class PluginGateTimeout(val waitedMs: Long, val pluginId: String) :
        Exception("插件门等待超时 ${waitedMs}ms（pluginId=$pluginId）")

    private suspend fun requestInternal(
        request: RequestPayload,
        playCallback: suspend (ITtsRequester.ISyncPlayCallback) -> Unit,
    ): InputStream? {
        // 11-22 00:2x（用户实报：同一段先「获取成功 243.0 KB · 12.5s」、2 秒后又「超时：30秒」）：
        // 超时事件必须**先确认这笔请求还没成功**，否则会出现两个互相矛盾的结局。
        //
        // 现象（system_tts.log 23:50，reqId r1uooilvz5j50，第 90/108 段）：
        //   23:50:24.331  SUCCESS 获取成功：243.0 KB · 12.5s   ← 音频已经交付、也要播了
        //   23:50:26.660  INFO    请求音频（同 reqId 第二次派发）
        //   23:50:26.671  ERROR   超时：30秒（同一句）        ← 同一请求被判失败
        //
        // 根因：下面 withTimeout 只包住「发出请求」，而**成功的判定在它外面**——
        // 本机/同步回调型插件（onCallback）会把 request() 挂到 30s 超时抛
        // TimeoutCancellationException，可这期间音频早已通过 playCallback 交出并被记成功。
        // 于是同一个 request 先成功、再报超时，日志页同时出现绿卡与红卡，
        // 用户看到「读出来了却说失败」，且这条 ERROR 走 logE 不带 MDC，成了无主裸行。
        //
        // 修法（用户 11-22 拍板方案 B：超时派发前先查是否已成功）：
        // 用一个按 request 实例的原子标记 delivered，**音频交付路径**一触发就置 true；
        // 超时分支只在「确实还没交付」时才派发 RequestTimeout。
        //
        // ⚠️ 标记必须包在 playCallback 外层，不能只看 onCallback 是否存在：
        // `Response.onCallback { }` 只是「callback 字段非空就执行 block」的语法糖，
        // 真正的播放是 playCallback 内部把 callback 交给消费端后由对方调 play()。
        // 若把 set 写在 onCallback 的分支里，它只能证明「有回调可用」，证明不了
        // 「音频已经交付」——而这正是要判断的事。
        val delivered = java.util.concurrent.atomic.AtomicBoolean(false)
        val result = try {
            withTimeout(context.cfg.requestTimeout()) {
                ttsRequester.request(request.params, request.config)
            }
        } catch (e: TimeoutCancellationException) {
            // 已经交付过音频 ⇒ 这不是真超时，只是同步回调型请求的挂起被窗口砍断，
            // 报超时反而制造矛盾结局。静默返回（该段音频已在播放通道里）。
            if (!delivered.get()) event(ErrorEvent.RequestTimeout(request), request)
            return null
        } catch (e: CancellationException) {
            throw e
        }

        result.onSuccess { resp ->
            resp.onCallback { cb ->
                // 交付动作的置位时机（11-22 复核修正）：
                //
                // 初版写在 playCallback **之前**（理由是「即使 playCallback 挂起/抛错，
                // 音频交给下游这件事已发生」）。复核认为这不严谨——sink.send 是 suspend，
                // 可能因 Channel 关闭抛异常，此时音频并没有真正交付给播放链路。
                // 但置位在**之后**也不行：playCallback 内部若在交付完成后挂起，
                // 置位就永远等不到，超时照样误报（那正是要修的 bug）。
                //
                // 折中：先置位再交付，但**区分异常类型**——
                //   · CancellationException（含 Channel 关闭）：整段合成已作废，
                //     不报超时（报也是噪音），置位与否都不影响结果，保持置位不回滚；
                //   · 其它异常：说明交付失败，回滚置位让上层照常判失败/重试。
                delivered.set(true)
                try {
                    playCallback(cb)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // 交付真失败：撤销「已交付」，让超时/失败判定还原为真实状态
                    delivered.set(false)
                    throw e
                }
                return EmptyInputStream
            }.onStream { ins ->
                return ins
            }
        }.onFailure {
            when (it) {
                is RequesterError.RequestError -> {
                    event(ErrorEvent.Request(request, it.error), request)
                }

                is RequesterError.StateError -> {
                    event(ErrorEvent.Request(request, IllegalStateException(it.message)), request)
                }
            }

            return null
        }

        return null
    }


    /** 分句阶段致命错误的内部载体：穿过 produceSegments 抛给 executeSynthesis 转为合成错误。 */
    private class PayloadErrorException(val err: SynthesisError) : Exception(err.toString())

    /**
     * 产物出口的最小接口：把 [requestAndProcess] 从 SendChannel 解耦——
     * 基线路径直接对接播放通道；并发管线对接 PayloadCollector（先收集后按序回填）。
     */
    private interface PayloadSink {
        suspend fun send(payload: ChannelPayload)
        fun trySendBlocking(payload: ChannelPayload)
    }

    /**
     * 预热用收集器（2026-11-15）：把合成产物聚成一个 ByteArray，不写播放通道。
     * 只收 Bytes；DirectPlayCallback（本机引擎同步播放型插件）与预热语义冲突——
     * 这种插件本来就没有「提前合成好放一边」的产物，预热直接算作失败跳过。
     */
    private class CollectSink : PayloadSink {
        private val out = java.io.ByteArrayOutputStream()
        private var unsupported = false

        override suspend fun send(payload: ChannelPayload) {
            when (payload) {
                is ChannelPayload.Bytes -> out.write(payload.data)
                // 同步播放型：预热无法预先生成音频，标记后由调用方丢弃
                is ChannelPayload.DirectPlayCallback -> unsupported = true
                is ChannelPayload.Error -> throw PayloadErrorException(payload.err)
                // 12-01：批量产出数信号只走播放通道消费端（executeSynthesis 的循环），
                // 预热收集器遇到它同样静默忽略（与 DirectPlayCallback 同待遇）。
                is ChannelPayload.PreloadBatchOutcome -> {}
            }
        }

        override fun trySendBlocking(payload: ChannelPayload) {
            when (payload) {
                is ChannelPayload.Bytes -> out.write(payload.data)
                is ChannelPayload.DirectPlayCallback -> unsupported = true
                is ChannelPayload.Error -> throw PayloadErrorException(payload.err)
                is ChannelPayload.PreloadBatchOutcome -> {}
            }
        }

        fun toByteArrayOrNull(): ByteArray? =
            if (unsupported) null else out.toByteArray().takeIf { it.isNotEmpty() }
    }

    /** 播放通道适配器：行为与旧「requestAndProcess 直写 channel」完全一致。 */
    private class ChannelSink(private val channel: SendChannel<ChannelPayload>) : PayloadSink {
        override suspend fun send(payload: ChannelPayload) = channel.send(payload)
        override fun trySendBlocking(payload: ChannelPayload) {
            channel.trySendBlocking(payload)
        }
    }

    private suspend fun requestAndProcess(
        sink: PayloadSink,
        params: SystemParams,
        config: TtsConfiguration,
        retries: Int = 0,
        maxRetries: Int = context.cfg.maxRetryTimes(),
        prefetchedStream: InputStream? = null,
        prefetchedCostMs: Long = 0,
        roleName: String = "",
        failoverFromTag: String? = null,
        // v1.7 书/章：随片段一路带到 RequestPayload，最终进日志行。
        // 重试/切备用的递归调用必须原样透传，否则失败链上的那条日志会丢掉书章
        bookName: String = "",
        chapterTitle: String = "",
        // 11-13：请求实例 id（空串=自己生成）。重试/备用递归必须原样透传同一 id，
        // 否则同一条失败链在日志里会拆成两张卡。
        reqId: String = "",
        // 11-14：段落位置（用户令「每个请求音频日志都标 1/5」）。随片段透传，
        // 重试/备用递归原样带——失败链上的日志段号不能丢。
        paraIndex: Int = -1,
        paraTotal: Int = 0,
        // 11-15 晚：预热路径传 false——预热只是备货，不该在日志页生成卡片。
        emitHitLog: Boolean = true,
        // 11-16：本笔属于后台预热批次。见 RequestPayload.isPreload 的注释——
        // 单靠 emitHitLog 拦不住**未命中**那条路（它照样发 Request/ReadAllFromStream），
        // 于是预热段在日志页冒充播放卡。这里显式标到载荷上，由服务层统一丢弃。
        isPreload: Boolean = false,
        // 11-16（段序保序）：并发批次的段序闸门 + 本笔段下标，随载荷透传。
        // 重试/备用递归原样带（同一笔仍属同一段，事件必须仍排在同一位置）。
        eventGate: SegmentEventGate? = null,
        segmentKey: Int = -1,
        // 11-30 19:2x：本笔是同一 U阅 段的第几个子段（见 RequestPayload.paraSubIndex）
        paraSubIndex: Int = 0,
        // 11-30 19:2x：原始段落文本哈希（预合成索引的一致性校验，见 TextSegment.paraTextHash）
        paraTextHash: String = "",
        // 11-30 20:3x：本笔成品写出缓存后回调（供调用方凑齐整段后发布索引组）
        onSegmentCached: ((PreparedParaIndex.Entry) -> Unit)? = null,
    ) {
        val request = RequestPayload(
            params, config, roleName, failoverFromTag, bookName, chapterTitle,
            reqId = reqId.ifEmpty { "r" + System.identityHashCode(params).toString(36) + System.nanoTime().toString(36).takeLast(6) },
            paraIndex = paraIndex,
            paraTotal = paraTotal,
            isPreload = isPreload,
            eventGate = eventGate,
            segmentKey = segmentKey,
            paraSubIndex = paraSubIndex,
            paraTextHash = paraTextHash,
        )

        // ===== 11-30 00:5x（用户：「我都停止朗读了，为啥还达到重试上限？直接干净利落地终结」）=====
        //
        // ## 现象
        // 停止朗读后日志仍在刷「预合成失败（第 N 段）：decoder not init」
        // 与「到达重试上限，由实时合成兜底」——服务已经 destroy，预热还在跑重试链。
        //
        // ## 根因
        // 预热笔不占 synthesizerJob，服务 onStop（U阅 翻页/停止都会调）只掐播放笔；
        // 而 destroy 是异步的（`mScope.launch(Dispatchers.Main) { destroy() }`），
        // 在飞的预热笔先撞上已释放的解码器 ⇒ 失败 ⇒（maxRetries=0 仍会再试一次）
        // ⇒ 第二次再失败 ⇒ 打「到达重试上限」。三行噪声全是终局后的余波。
        //
        // ## 修法：销毁后预热**静默终结**
        // 用**专用标志** [destroyedFlag]（11-30 01:0x 复核修正），不用 isInitialized：
        // isInitialized 要等 init() 全部成功（含 bgm 初始化）才置 true，
        // 若拿它做判据，**init 期间到达的预热也会被误杀**——那是正常启动期，不该丢货。
        // destroyedFlag 只表达「本合成器已 destroy()」，语义精确，且 init() 时复位。
        // 预热是纯优化——终结后既不该重试，也不该再落任何日志
        //（入口处直接 return，连 RequestCountEnded 都不会发）。
        // ⚠️ 只对预热生效：播放笔的失败必须照旧可见（用户在听的那段）。
        if (isPreload && destroyedFlag) {
            logger.debug { "preload dropped: synthesizer destroyed（静默终结，不重试不落页）" }
            return
        }

        // 11-15（路 C）：合成结果缓存命中即直接产出，不再走插件请求。
        // 只在本笔的**首次**尝试查（retries==0）：重试时不查，否则缓存里的旧音频
        // 会盖住真实的失败，让重试链永远「成功」。
        // 播放与预热共用同一条管线，所以这里一处接入，两条路径都生效。
        // 11-17：playKey 提到函数级——下方流处理成功后写缓存也要用它（重试 retries>0 为 null）。
        val playKey = if (retries == 0) cacheKeyOf(params.text, config) else null
        if (retries == 0) {
            logCacheKey("playRead", playKey!!, params.text, config)
            // 11-20（日志栏喇叭「重新合成」）：日志页点重合成时按文本放行一次——
            // 不读缓存、直接重新合成。必须放在 get() 之前且消费掉，否则重合成
            // 命中的还是旧 PCM，功能等于没做。只影响被点名的那一段，其余不受影响。
            val bypassCache = SynthCacheBypass.consumeIfMatch(params.text)
            if (bypassCache) {
                logger.info { "cache bypass (用户点了重新合成): ${params.text.take(20)}" }
            }
            val cachedPcm = if (bypassCache) null else SynthesizedAudioCache.get(playKey)
            if (cachedPcm != null) {
                logger.info { "cache hit: ${params.text.take(20)}" }
                // ===== 11-22 19:0x（用户定案：缓存命中**完全不出卡**）=====
                //
                // ## 用户口径（原话）
                // 「我翻到哪一段，哪一段没有加载过，让他实时合成就行了，这样算正常的，
                //   按时间显示这个记录。那如果我翻到某一段，他已经加载过了，这一段就不需要
                //   显示了，因为播放的时候他直接就是缓存的日志，日志区域不需要有什么动静。」
                // 「他在加载或者是预合成的时候，就让他按照这个顺序一个一个的合成，
                //   这样的顺序不就是正常的顺序吗？」
                //
                // ## 为什么这才是「顺序自然正确」的正解
                // 日志里之所以出现「20、15、21」这种段号跳来跳去，不是排序算法的问题，
                // 是**两种事件被混在了一起**：
                //   · 播放：实时、一路向前（19→20→21…）
                //   · 预加载：提前、另起一路（6→7→8…）
                // 两条时间线按到达顺序插花，任何排序都救不回来——因为它们本来就是
                // 两次不同的操作。把「缓存命中」这类**没有真正发生合成**的事件去掉之后，
                // 列表里剩下的就只有「真的一次合成」：谁先合成、谁先落卡。
                // 播放遇到没备过的段 → 现场合成 → 出卡（时间序＝正文序，因为播放本身就是正文序）；
                // 播放遇到备过的段 → 静默取缓存 → 不出卡（用户要的「不需要有动静」）。
                //
                // ## 推翻的是哪一条旧口径
                // 11-15 晚「命中也要出两张行」的补丁，动机是防「起点跳到页尾」的误判
                //（实测 21:23 段 24–27 全命中、首卡是段 28）。用户现在明确不要这个补偿：
                // 命中就该静默。若以后又嫌"卡太少看不出进度"，正确做法是**在吸顶进度行
                // 体现已听位置**（那里本来就有 N/M 读数），不要再往日志流里塞静默事件。
                //
                // ⚠️ emitHitLog 参数保留：预热路径（isPreload）另有注释依赖它，
                // 且重试/备用递归仍原样透传。此处不再分流，命中一律静默。
                sink.trySendBlocking(ChannelPayload.Bytes(cachedPcm))
                return
            }
            // ===== 11-30 13:0x：未命中但同 key 正在写（预热在飞）⇒ 有界等写完再复查 =====
            //
            // 真机 11-30 10:44–11:16 场：58/411 段既有预热笔又有播放笔，两份 73KB 并行，
            // 单段下载被摊到 4.2 KB/s（单流 P50 59.6）。根因同上：播放笔只看缓存，
            // 看不到「预热马上就好」。这里最多等 [PRELOAD_REUSE_WAIT_MS]，
            // 命中就直接播（省一次 2~4s 合成 + 一份带宽）；等不到照旧自己合成，不拖慢。
            if (!bypassCache) {
                val pendingKey = playKey
                val pending = if (pendingKey != null) inflightCacheWrites[pendingKey] else null
                if (pending != null) {
                    runCatching { withTimeoutOrNull(PRELOAD_REUSE_WAIT_MS) { pending.await() } }
                    val again = if (pendingKey != null)
                        runCatching { SynthesizedAudioCache.get(pendingKey) }.getOrNull() else null
                    if (again != null) {
                        logger.info { "复用预热在飞：${params.text.take(20)}" }
                        sink.trySendBlocking(ChannelPayload.Bytes(again))
                        return
                    }
                }
            }
        }
        suspend fun retry() {
            // ===== 12-01 01:5x：**不会再重试的路径绝不销毁引擎**（22 次池级连坐的根因）=====
            //
            // ## 事故（12-01 00:39 场，U阅 侧「批量预加载未完成…等了 58827ms」×3）
            // 本悦读（readin）是池化插件（3 个实例 #0/#1/#2）。预热笔恒 `maxRetries=0`，
            // 段 79 失败进 retry() → 第一行无条件 `removeEngine(source)` → CachedEngineManager
            // 把**整个池按 key 移除**（池化时 key 是 `pluginId#槽号`，removeEngine 走的是
            // by-source 匹配 ⇒ 三个槽一起作废），此刻 #0/#2 正被段 82/85 使用
            // ⇒ 日志 00:45:57.107 `TTS失败原文 [cancelled]`，两段跟着崩；
            // 而段 79 自己下一句就命中 `if (retries > maxRetries)` 直接放弃、
            // **根本不会再碰这个引擎**——销毁纯属连坐，零收益。
            // 同一场 22 次 `Engine timeout destroy` 里绝大多数是这条链的产物。
            //
            // ## 判据：只有「本笔还会用**同一个 source** 再合成一次」才值得销毁
            //  · 已用尽重试额度（`retries >= maxRetries`）⇒ 下一跳只会撞上限直接收尾，
            //    不会再碰这个引擎 ⇒ 不销毁（这就是本场 22 次连坐的主路径）；
            //  · 本轮会切到备用发音人 ⇒ 备用是**另一个 source**，销毁当前这个也帮不上它
            //    ⇒ 也不销毁（原实现会白白连坐一次）。
            // 其余情况（真还有额度、且不切备用）保持原行为：销毁后重试拿新实例。
            // 这样「引擎真坏了但还有额度」的自愈能力一点没丢，只砍掉零收益的连坐。
            val standbyWillTrigger = config.standbyConfig != null &&
                context.cfg.toggleTry() <= retries + 1
            val willRetrySameSource = retries < maxRetries && !standbyWillTrigger
            if (willRetrySameSource) {
                CachedEngineManager.removeEngine(config.source)
            } else {
                logger.debug {
                    "retry() 不再用同一引擎续试（retries=$retries, maxRetries=$maxRetries, " +
                        "standbyWillTrigger=$standbyWillTrigger）⇒ 不销毁引擎，避免池级连坐"
                }
            }
            delay(context.cfg.retryDelay())
            val toggleTryValue = context.cfg.toggleTry()
            logger.debug {
                "retry: retries=$retries, toggleTry=$toggleTryValue, maxRetries=$maxRetries, hasStandby=${config.standbyConfig != null}"
            }
            return if (config.standbyConfig != null && toggleTryValue <= retries + 1) {
                val fromTag = config.speechInfo.tag
                val toTag = config.standbyConfig?.speechInfo?.tag ?: ""
                logger.info { "standby triggered: toggleTry=$toggleTryValue, retries=$retries, fromTag=$fromTag, toTag=$toTag" }
                val standbyRequest = request.copy(config = config.standbyConfig)
                event(NormalEvent.StandbyTts(
                    standbyRequest,
                    fromTag = fromTag,
                    toTag = toTag,
                    reason = "retry",
                    isFallback = config.standbyIsFallback,
                ), standbyRequest)
                // 带上「从哪个标签转来」：切换后的请求已被上面一条日志说明了来路，
                // 服务层不能再把它当成「规则分析失败降级」重复报一次。
                requestAndProcess(
                    sink, params, config.standbyConfig, 0, maxRetries,
                    roleName = roleName, failoverFromTag = fromTag,
                    bookName = bookName, chapterTitle = chapterTitle,
                    reqId = request.reqId,
                    paraIndex = paraIndex, paraTotal = paraTotal,
                    // 11-30 19:2x：重试链必须带子段序（索引按它拼回音频）
                    paraSubIndex = paraSubIndex,
                    paraTextHash = paraTextHash,
                    // 11-30 21:0x：重试/备用链必须透传成品回调，否则该子句漏收 ⇒ 整组不发布
                    onSegmentCached = onSegmentCached,
                    // 11-16：预热的失败链也不能在日志里冒成播放卡
                    isPreload = isPreload,
                    emitHitLog = emitHitLog,
                    // ===== 22:5x：段序闸门必须**原样透传**（漏传 = 重试链事件绕过闸门直发）=====
                    //
                    // 现场（真机 20:48 段43 旁白+对话两笔并发）：同一 reqId 的三行
                    // 落盘顺序变成「开始第 1 次重试(39.311) → 获取成功(42.258) →
                    // 请求音频(42.626)」——请求行比自己的成功行晚 368ms。
                    // 日志页按 reqId 归组后就成了「卡1 挂重试+成功、卡2 才是请求音频
                    // 且永远显示请求中」。
                    //
                    // 根因：本函数的段序闸门靠**载荷透传**（RequestPayload.eventGate），
                    // 而递归时只透了 reqId/paraIndex/paraTotal，eventGate/segmentKey
                    // 吃默认值 null/-1 ⇒ 重试那笔事件 direct dispatch 直发；
                    // 首次尝试的请求行还压在闸门里等该段回填（同段另一笔在重试，
                    // 憋了 3.5 秒）⇒ 直发的成功行抢在请求行前面落盘。
                    //
                    // 本文件顶部 event() 的注释写着「重试/备用递归原样带（同一笔仍属
                    // 同一段，事件必须仍排在同一位置）」——实现一直漏了这两个参数，
                    // 本次补上。改完一条链的 Request/Error/成功全部同闸门同段位，
                    // flush 时按真实发生顺序出：请求音频 → 失败 → 第N次重试 → 成功。
                    eventGate = eventGate,
                    segmentKey = segmentKey,
                )
            } else {
                val next = retries + 1
                // 重试时在原文末尾追加可配置的字符（次数 = 重试次数），
                // 用于绕过部分插件对相同文本的缓存/去重逻辑，提高重试成功率。
                // 仅对插件合成生效，避免影响其它引擎的输出内容。
                val append = context.cfg.retryAppendText()
                val retryParams = if (config.source is PluginTtsSource && append.isNotEmpty()) {
                    params.copy(text = params.text + append.repeat(next))
                } else {
                    params
                }
                requestAndProcess(
                    sink, retryParams, config, next, maxRetries,
                    roleName = roleName, failoverFromTag = failoverFromTag,
                    bookName = bookName, chapterTitle = chapterTitle,
                    reqId = request.reqId,
                    paraIndex = paraIndex, paraTotal = paraTotal,
                    paraSubIndex = paraSubIndex,
                    paraTextHash = paraTextHash,
                    onSegmentCached = onSegmentCached,
                    isPreload = isPreload,
                    emitHitLog = emitHitLog,
                    // 22:5x：同上——重试递归必须带闸门与段位，否则重试链事件
                    // 绕过段序闸门直发，落盘顺序与首次尝试错位（详见备用递归处注释）。
                    eventGate = eventGate,
                    segmentKey = segmentKey,
                )
            }
        }

        if (retries > maxRetries) {
            // 11-18：带上 isPreload——服务层据此分叉文案（预热=实时合成兜底，播放=跳过照旧）
            // 11-30：连带 request（书章/reqId/段号）——否则服务层落盘成无主裸行。
            // 11-30 23:2x：先判「音频是不是其实已经在缓存里」——假失败（报错但已写缓存）
            // 必须与真失败分开，否则日志写「由实时合成兜底」而实际是缓存命中（21:34 场 98 段）。
            // 边界：仅当本层 params.text 与该段写缓存时用的文本一致才准。预热恒 maxRetries=0、
            // 不追加重试字符 ⇒ 此处 key 精确；播放侧若开了「重试追加字符」，末轮文本已带尾缀，
            // 可能判成 false（落到原来的「由实时合成兜底」文案）——**保守方向，不会说假话**。
            val _endKey = runCatching { cacheKeyOf(params.text, config) }.getOrNull()
            val _cachedOk = _endKey != null &&
                runCatching { SynthesizedAudioCache.get(_endKey) != null }.getOrDefault(false)
            event(
                NormalEvent.RequestCountEnded(
                    isPreload = isPreload,
                    request = request,
                    cachedOk = _cachedOk,
                )
            )
            // 兜底发音人(duihua/duihuaA/duihuaB)或音效(localSound)失败时记录错误日志
            // 括号1-4、narration 不在此列；记录日志后仍按用户配置的 restartOnMaxRetryMode 处理
            val curTag = config.speechInfo.tag
            val isFallbackOrSound = curTag in listOf("duihua", "duihuaA", "duihuaB")
                || curTag.startsWith("localSound")
            if (isFallbackOrSound) {
                logger.error { "兜底/音效标签失败: tag=$curTag, text=${params.text.take(20)}" }
                event(ErrorEvent.Request(request, IllegalStateException("功能标签($curTag)兜底发音人重试失败")), request)
            }
            when (context.cfg.restartOnMaxRetryMode()) {
                1 -> { // 不生成空音频直接重启
                    logger.warn { "max retries exceeded, restarting app directly..." }
                    Runtime.getRuntime().exit(0)
                }
                2 -> { // 生成空音频后重启
                    val silentAudio = createSilentPcmAudio(maxSampleRate, durationMs = 100)
                    sink.trySendBlocking(ChannelPayload.Bytes(silentAudio))
                    logger.warn { "max retries exceeded, restarting app after empty audio..." }
                    Runtime.getRuntime().exit(0)
                }
                else -> { // 0 = 关闭，生成空音频但不重启
                    val silentAudio = createSilentPcmAudio(maxSampleRate, durationMs = 100)
                    sink.trySendBlocking(ChannelPayload.Bytes(silentAudio))
                }
            }
            return
        }

        logger.debug { "start request: $retries, ${params}, ${config}" }
        event(NormalEvent.Request(request, retries), request)

        // ===== 11-16 跨批插件门 =====
        // 锁覆盖「发请求 + 读流」整段：两步都占用插件通道，只锁前一步不够
        // （流式插件在 invoke 返回后仍持有连接，那时第二批照样会撞）。
        //
        // ⚠️ 重试动作必须挪到锁**外**执行：`retry()` 会递归回到本函数，
        // 若还在锁内递归，就会去抢一把自己已持有的锁 ⇒ 死锁。
        // 所以这里先只记录「需要重试」，退出锁区后再真正重试。
        var needRetry = false
        try {
        withPluginGate(request) {
            // 优先使用预取的流，避免重复请求；重试时 prefetchedStream=null 走正常请求路径
            // 请求段耗时单独计量：ByteArray型插件(豆包/千问)的下载发生在 requestInternal 内部，
            // 流式插件的下载发生在后续读流阶段，两段相加才是完整的真实耗时(获取成功日志)
            val reqStart = SystemClock.elapsedRealtime()
            val stream = prefetchedStream ?: requestInternal(request, playCallback = {
                    logger.debug { "send direct play callback..." }
                    sink.send(ChannelPayload.DirectPlayCallback(request, it))
                })
            val requestCostMs = if (prefetchedStream != null)
                prefetchedCostMs
            else
                SystemClock.elapsedRealtime() - reqStart

            if (stream == null) {          // request failed
                needRetry = true
                return@withPluginGate
            }
            if (stream is EmptyInputStream) return@withPluginGate // direct play

            // 流处理（解码/读取）不在 requestInternal 的 withTimeout 范围内，
            // 网络流的 read() 可能无限阻塞导致既不成功也不失败、卡住无法重试。
            // 这里用超时保护，超时后关闭流打断阻塞 IO 并触发重试。
            val streamTimeout = maxOf(context.cfg.requestTimeout() * 3, 30_000L)
            // 11-17（播放路径写缓存，收「普通播放路径不写缓存」遗留项）：边推播放通道边攒全量，
            // 成功后写 synth_cache。真机实锤的代价（00:27:22–40）：跳段/换章破窗把在途段
            // 标「已取消」时 PCM 已完整到手却被丢弃（播放路径从不落缓存），U阅 重提交同一句
            // 只能再花 1.5~2.0s 现场合成——跳段卡顿的主因之一。写缓存后重提交直接命中秒回。
            // 攒一份的内存代价：每段几十~几百 KB，并发 2 路峰值约 1MB，可接受。
            // 失败/超时/取消不 put（collectBuf 里没有完整数据或半截），与预热口径一致。
            val collectBuf = if (playKey != null) java.io.ByteArrayOutputStream() else null
            val processResult = try {
                withTimeout(streamTimeout) {
                    streamProcessor.processStream(
                        ins = stream,
                        request = request,
                        targetSampleRate = maxSampleRate,
                        callback = { pcm ->
                            val bytes = pcm.toByteArray()
                            collectBuf?.let { it.write(bytes) }
                            sink.trySendBlocking(ChannelPayload.Bytes(bytes))
                        },
                        requestCostMs = requestCostMs,
                    )
                }
            } catch (e: TimeoutCancellationException) {
                runCatching { stream.close() }
                event(ErrorEvent.RequestTimeout(request), request)
                needRetry = true
                return@withPluginGate
            } catch (e: CancellationException) {
                throw e
            }

            processResult.onFailure { e ->
                event(ErrorEvent.ResultProcessor(request, e), request)
                needRetry = true
            }
            // 流处理成功才落缓存（失败/超时已 needRetry，不 put 半截数据）
            //
            // ===== 12-01 02:1x：**全零音频（静音占位）绝不落缓存** =====
            //
            // ## 事故（12-01 00:42:09 场，「而且能在自己妻子身上一掷千金九千万」整段被吞）
            // 通义千问回 `未收到音频 (Close:1000)`，预热笔 maxRetries=0 ⇒ 直接撞重试上限
            // ⇒ 走下面「重试上限」分支，那里塞了一段 **100ms 全零静音** 给 sink
            // （目的是「别卡住，让流程走完」）。可 sink 收到字节后本函数就认为「成功」：
            // `collectBuf.size > 0` 成立 ⇒ 把它 **put 进 synth_cache**。
            // 00:43:01 播放请求命中这条「缓存」⇒ 播出来 0.1 秒空白
            // ⇒ 用户听到的就是「这一整段被跳过了」，而 UI 上还显示「成功」。
            //
            // ## 判据为什么是「全零」而不是「长度」
            // 静音占位长度随采样率变（100ms@48k = 9600B），但**不同段长**的合法音频
            // 也可能恰好同长，按长度判会误杀。静音占位的定义就是全 0 字节，
            // 真正的 TTS 成品（哪怕只有语气词）一定有非零采样点——按内容判不会误杀。
            // 代价：每段多一遍 O(n) 扫描（几十 KB，微秒级），换来「跳段」绝迹。
            //
            // ⚠️ 12-01 02:4x 自检订正：本处 `pcmAllZero` 实际是**死代码**，别当保险看。
            // 静音占位走的是「重试上限」分支，那里 `sink.trySendBlocking(静音)` 之后
            // 紧跟 `return`（见该分支末尾），所以永远流不到这里的 collectBuf。
            // 真正拦住吞段的是 [preloadOne] 里那道判据（预热笔拿 CollectSink 收下静音
            // 后 toByteArrayOrNull 才拿到全零）——**那一道才是有效防线**。
            // 这里保留判据只作纵深防御：万一以后有人给播放路径也塞静音（比如改了
            // createSilentPcmAudio 的调用点却没加 return），至少不会把静音写进缓存。
            val pcmAllZero = collectBuf != null && run {
                val b = collectBuf.toByteArray()
                b.isEmpty() || b.all { it == 0.toByte() }
            }
            if (!needRetry && playKey != null && collectBuf != null && collectBuf.size() > 0 && !pcmAllZero) {
                SynthesizedAudioCache.put(playKey, collectBuf.toByteArray())
                // 11-30 20:3x：本笔成品交给**调用方**，由它凑齐整段子句后一次性发布索引组。
                // 不在这里直接写索引：单笔只知道自己是第几个子句，不知道整段共几个，
                // 逐笔写会让「旧组残尾 + 新组前半」拼成错播（复核揪出的高风险）。
                onSegmentCached?.invoke(
                    PreparedParaIndex.Entry(
                        playKey, maxSampleRate, request.paraSubIndex, request.paraTextHash,
                    )
                )
            }
        }
        } catch (e: PluginGateTimeout) {
            // ===== 12-01 22:5x（修②配套）：插件门排队超时 = 可重试失败，不是致命异常 =====
            //
            // 不接住的话，异常会一路冒到 SystemTtsService 的 catch(Exception)，
            // 被当成「非取消异常」记 ERROR + 回 -3 —— 语义错（这不是合成崩溃，
            // 只是没排上队），且预热笔会被判真失败（U阅 3 轮跳段）。
            // 接住后与「网络超时」同面处理：置 needRetry，退出锁区后走既有重试链；
            // 预热笔 maxRetries=0 ⇒ retry() 撞上限直接收尾，由 preloadOne 的 catch
            // 记 warn 并返回 false ⇒ 外层按「未备」处理（-8 让路语义）。
            logger.warn {
                "插件门排队超时（${e.waitedMs}ms，pluginId=${e.pluginId}）⇒ 按可重试失败处理"
            }
            needRetry = true
        }
        // 锁已释放，此处重试不会自锁
        if (needRetry) return retry()
    }

    /**
     * 预取并发数（2026-11-13，任务书-UTTS预取并发数）：
     * 请求内分句后，N 个 fetcher 协程「领号」并发请求/解码，产物按序回填到播放通道。
     * 保序铁律：payload 只在下面的按序回填循环里进播放通道，fetcher 之间互不越位；
     * 前一句未回填完，后一句的成品也排队等着，绝不跳（a2866a5 教训）。
     *
     * 并发安全模型（无需按插件设门，源码核实 2026-11-13）：
     * - 同插件请求在 TtsPluginEngineV2.getAudio 的引擎级 mMutex 串行执行 JS——
     *   Rhino 单脚本引擎 + 每次调用独立桥接流/连接，不存在跨请求共享传输状态，不会串音；
     *   整包型插件（豆包/千问 ByteArray）因此无并行收益（但安全）；
     * - HTTP 流式插件（Fish 等 V1 getAudio 返回 BufferedInputStream）：JS 调用与
     *   连接建立在锁内完成，下载消费在锁外 —— 并发窗口真实存在，收益目标即此类。
     * - 不同插件（不同引擎实例/不同 CachedEngineManager key）天然互不相干。
     */
    private suspend fun produceSegments(
        channel: SendChannel<ChannelPayload>,
        params: SystemParams,
        list: List<TextSegment>,
        // 11-20：后台预加载（单段预加载）——透传给 requestAndProcess，决定落不落日志页
        emitHitLog: Boolean = true,
        isPreload: Boolean = false,
    ) {
        val concurrency = context.cfg.prefetchConcurrency().coerceIn(1, 8)
        // 11-13：并发数落日志——用户报障时从 system_tts.log 直接确认本次配置，
        // 不用再靠「请求时间戳重叠」反推（S4 实测：三路配 2 路时肉眼根本看不出来）
        logger.info { "produceSegments: concurrency=$concurrency, segments=${list.size}" }
        // 11-30 19:2x：原始段落文本哈希（params.text 是本请求的整段原文）
        val paraHash = PreparedParaIndex.textHash(params.text)
        // 11-30 20:3x：播放路径同一段落的子句成品，全部到齐才发布索引组
        val producedEntries = java.util.Collections.synchronizedMap(HashMap<Int, PreparedParaIndex.Entry>())
        val onCached: (PreparedParaIndex.Entry) -> Unit = { e -> producedEntries[e.subIndex] = e }
        // 子句全齐才发布整段索引组；缺一句就整组不发布（播放侧自然回退慢路径）
        fun publishPreparedGroup() {
            val first = list.firstOrNull() ?: return
            // ===== 12-01 00:1x：撤掉 `|| isPreload`（复核 reviewer-index 疑点，实锤）=====
            // 原来这里对**任何** isPreload 一律 return ⇒ 单段 `preload_only` 预热
            // 永远写不进索引（批量预热走 preloadSegments 另一条路、不受影响），
            // 于是「预热备好的段」在播放侧查不到组、快速路径空转，命中率虚低。
            // 发布本身是安全的：条目由 onCached 逐句收集，`snapshot.size != list.size`
            // 保证只发布**子句齐全**的整段组，且 replaceGroup 还会再校验 textHash。
            if (paraHash.isBlank()) return
            val snapshot = synchronized(producedEntries) { producedEntries.toMap() }
            if (snapshot.size != list.size) return
            runCatching {
                PreparedParaIndex.replaceGroup(
                    first.bookName, first.chapterTitle, first.paraIndex, paraHash,
                    snapshot.values.sortedBy { it.subIndex },
                )
            }
        }
        // N=1：保持与旧「串行 for」完全一致的基线路径（验收第2条），直写播放通道
        if (concurrency <= 1 || list.size <= 1) {
            val sink = ChannelSink(channel)
            for ((index, segment) in list.withIndex()) {
                requestAndProcess(
                    sink, params.copy(text = segment.text), segment.tts,
                    roleName = segment.roleName,
                    bookName = segment.bookName,
                    chapterTitle = segment.chapterTitle,
                    paraIndex = segment.paraIndex,
                    paraTotal = segment.paraTotal,
                    emitHitLog = emitHitLog,
                    isPreload = isPreload,
                    paraSubIndex = index,
                    paraTextHash = paraHash,
                    onSegmentCached = onCached,
                )
                insertSegmentPause(channel, index, list.size)
            }
            publishPreparedGroup()
            return
        }

        // 领号通道：按序发 0,1,2…；fetcher 领到号才能处理对应段 → 并发上限=并发数
        val indexCh = Channel<Int>(capacity = concurrency)
        // 同插件并发门（11-13）：WS/攒发型插件（豆包、猫箱等）的桥接流在 invoke 返回后
        // 仍由 JS 异步填充，同插件的下一笔请求会重置其 WS/忙标志 → 「请等待当前请求完成」
        // 「Broken pipe」。规则：同一插件在本批内按段序串行——第 i 段须等它之前最近一个
        // 同插件段「消费完」才能发请求；不同插件仍并行（Fish 等 V1 流式收益不受影响）。
        //
        // 11-15 修正（引擎实例池）：本门按 pluginId 一律生效，会让池化完全失效——
        // 同插件第二段仍要等第一段「消费完」才发请求，多开的引擎实例根本拿不到并行请求。
        // 现在只对**不可池化**插件保留本门（它们才是 1da91f21 要防的对象）；
        // 插件标记 allowParallel=true 的（每请求自建连接、无共享状态）直接跳过，
        // 让 N 个引擎实例真正并行。判据与白名单见 DatabaseManager.MIGRATION_35_36。
        val samePluginPrev = arrayOfNulls<Int>(list.size)
        run {
            val lastByPlugin = HashMap<String, Int>()
            list.forEachIndexed { i, seg ->
                val pluginSource = seg.tts.source as? PluginTtsSource ?: return@forEachIndexed
                val pid = pluginSource.pluginId
                // 池化插件不分实例号串行：它们的并行是安全的（判定依据见上）
                val parallelSafe = pluginSource.plugin?.allowParallel == true
                if (parallelSafe) return@forEachIndexed
                lastByPlugin[pid]?.let { samePluginPrev[i] = it }
                lastByPlugin[pid] = i
            }
        }
        val consumed = List(list.size) { CompletableDeferred<Unit>() }
        // 每段独立产物信箱：fetcher 的成品只进 box[i]，谁先完成都不影响顺序
        val boxes = List(list.size) { Channel<ChannelPayload?>(capacity = Channel.UNLIMITED) }
        // 11-16（段序保序）：日志事件也走「按段下标缓冲、按序回填放行」——
        // 与产物信箱同一套保序思路。以前产物有序、日志无序，用户看到的就是
        // 「声音顺序对，日志顺序全乱」。这里让两者共用同一个顺序事实：段下标。
        val eventGate = SegmentEventGate()
        eventGate.setDispatcher { ev -> context.event?.dispatch(ev) }
        // 独立 scope：fetcher 失败不传染回填循环（SupervisorJob），随 finally 一并取消
        val fetcherScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val fetchers = List(concurrency) { worker ->
            fetcherScope.launch(CoroutineName("SynthPrefetch #$worker")) {
                for (index in indexCh) { // 领号
                    val segment = list[index]
                    val box = boxes[index]
                    // 同插件串行门：等前一个同插件段消费完再发请求
                    samePluginPrev[index]?.let { prev ->
                        runCatching { consumed[prev].await() }
                    }
                    val collector = PayloadCollector()
                    try {
                        requestAndProcess(
                            collector, params.copy(text = segment.text), segment.tts,
                            roleName = segment.roleName,
                            bookName = segment.bookName,
                            chapterTitle = segment.chapterTitle,
                            paraIndex = segment.paraIndex,
                            paraTotal = segment.paraTotal,
                            emitHitLog = emitHitLog,
                            isPreload = isPreload,
                            // 11-16：事件进闸门，按段下标缓冲，等回填到本段再放行
                            eventGate = eventGate,
                            segmentKey = index,
                            paraSubIndex = index,
                            paraTextHash = paraHash,
                            onSegmentCached = onCached,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // requestAndProcess 内部已含重试/兜底/静音占位收尾，这里只挡异常逃逸
                        logger.error(e) { "prefetch worker #$worker segment #$index failed" }
                    }
                    if (collector.payloads.isEmpty()) {
                        // 无产物（该段直接播放/被破窗清掉）：信箱保持明确终态，按序回填不空等
                        box.close()
                    } else {
                        collector.payloads.forEach { box.trySend(it) }
                        box.close()
                    }
                }
            }
        }
        // 发号
        val feeder = fetcherScope.launch(CoroutineName("SynthPrefetch #feeder")) {
            try {
                for (index in list.indices) indexCh.send(index)
                indexCh.close()
            } catch (e: Exception) {
                indexCh.close(e)
            }
        }

        // 按序回填：逐段消费信箱，段间停顿在此插入（保持批尾气口语义）
        try {
            for ((index, box) in boxes.withIndex()) {
                for (payload in box) {
                    when (payload) {
                        is ChannelPayload.Error -> {
                            // 文本处理等致命错误：终止一切并交由 executeSynthesis 返回 Err
                            throw PayloadErrorException(payload.err)
                        }
                        else -> channel.send(requireNotNull(payload))
                    }
                }
                // 11-16（段序保序）：本段产物已按序发出，现在把它的日志事件也放行。
                //
                // 时机刻意选在「box 消费完」之后：此刻该段的请求行、成功行、
                // 重试链全部已进闸门（worker 收尾才 close box），一次按真实发生顺序
                // 放出去，段内顺序完整、段间严格递增。于是日志行序 ≡ 段序 ≡ 播放顺序。
                eventGate.flush(index)
                // 该段直接播放（EmptyInputStream 无 Bytes 产物）时信箱为空，停顿照插
                insertSegmentPause(channel, index, list.size)
                // 通知同插件门：本段已消费完，可放行下一个同插件段
                consumed[index].complete(Unit)
            }
            fetchers.forEach { it.join() }
            feeder.join()
        } finally {
            // ⚠️ 顺序：先掐 worker（停止继续产生事件），再 flushAll 兜底。
            // 反过来的话 worker 可能在 flushAll 之后才把事件推进闸门，
            // 那段日志就永远滞留在缓冲里没人放行（丢行）。
            // 无论正常收尾、致命错误还是外部取消（onStop 破窗），都掐掉 fetcher 与发号。
            indexCh.close()
            fetcherScope.cancel()
            // 11-16：兜底——把还没放行的事件按段序全部吐出。
            // 正常路径下回填循环已把每段 flush 过一遍，这里只剩取消/异常时的残尾。
            eventGate.flushAll()
        }
        publishPreparedGroup()
    }

    private suspend fun insertSegmentPause(
        channel: SendChannel<ChannelPayload>, index: Int, total: Int,
    ) {
        // 段间停顿：每段音频之后插入固定时长静音PCM(含批次最后一段)
        // 直写通道，不经过Sonic变速/静音跳过管线，停顿=设置的固定墙钟时长
        // 末段也插：阅读App常按句投喂、纯旁白段整段一个角色，批内往往只有
        // 1段，仅在批内多段间插入会永远不触发；段尾停顿充当批间气口，
        // 下一批到达时本批被强制收尾(onStop破窗)，停顿自然截断不叠加
        val pauseMs = context.cfg.segmentPauseMs()
        if (pauseMs > 0) {
            logger.info { "segment pause: insert ${pauseMs}ms after segment ${index + 1}/$total" }
            channel.trySendBlocking(
                ChannelPayload.Bytes(
                    createSilentPcmAudio(maxSampleRate, durationMs = pauseMs)
                )
            )
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun executeSynthesis(
        params: SystemParams, callback: SynthesisCallback, presetConfigId: Long?,
        // 11-14：段落位置透传（见 synthesize 注释）
        paraIndex: Int = -1,
        paraTotal: Int = 0,
        // 11-15：批量段列表（见 textProcess 注释），null=单段路径
        batchSegments: List<BatchSegment>? = null,
        // 11-20：后台预加载标记（单段预加载要真实音频，但要按预热待遇：不加赛/不落日志页）
        emitHitLog: Boolean = true,
        isPreload: Boolean = false,
        // 11-21（书章随请求走）：调用方带来的书名/章名。非空时**覆盖** textProcess
        // 产出的每个 TextSegment 的书章（规则 JS 定位失败「沿用上次章名」会串章，
        // 真机 17:00:50 实锤 245 章段被标 244）。空串=调用方没带，行为与以前一致。
        reqBookName: String = "",
        reqChapterTitle: String = "",
    ): Result<Unit, SynthesisError> = coroutineScope {
        if (mConfigs.isEmpty()) return@coroutineScope Err(SynthesisError.ConfigEmpty)

        logger.debug { "onSynthesizeStart: sampleRate=${maxSampleRate}" }

        val channel =
            produce<ChannelPayload>(CoroutineName("Synthesis producer"), PROCUDE_CAPACITY) {
                textProcess(
                    params, presetConfigId, paraIndex, paraTotal, batchSegments, isPreload
                )
                    .onSuccess { list ->
                        // 11-21（书章随请求走）：请求级书章非空时覆盖全部片段——
                        // 放在 onSuccess 末端、进 produceSegments 前，一次覆盖全列表，
                        // 不碰 textProcess 内部（规则 JS/角色分析不受影响，只改归属标签）。
                        val covered = if (reqBookName.isNotBlank() || reqChapterTitle.isNotBlank()) {
                            list.map { seg ->
                                seg.copy(
                                    bookName = reqBookName.ifBlank { seg.bookName },
                                    chapterTitle = reqChapterTitle.ifBlank { seg.chapterTitle },
                                )
                            }
                        } else list
                        // 11-17（修「发到死通道的假成功」，11-17 00:12:18–29 实锤）：
                        // textProcess 内含规则脚本/AI 调用的 BlockingIO，协程 cancel 打不断它；
                        // 真机路径：U阅 TTL 重建连接 → synthesize 协程被 cancel，但拆段 11s 里
                        // 的阻塞调用继续跑完 → 请求照发 → 发到已关闭的通道 → 引擎零回调零报错，
                        // 消费端早已不在 → 用户静默死等 3 分 41 秒（C1 看门狗盲区的那条路径）。
                        // 拆段恢复后第一步先验活性：已取消 = 通道消费端已不在，直接短路，
                        // 不发请求、不进假成功。纯守卫，正常路径零影响。
                        if (!isActive) {
                            logger.info {
                                "synthesis cancelled during textProcess — skip ${covered.size} segment(s), no dead-channel request"
                            }
                            return@onSuccess
                        }
                        try {
                            // 11-15：批量请求 = 预热请求。合成结果写进文本缓存，
                            // **不回传真实音频**（调用方拿到的是一段极短静音，
                            // 它只要知道「这批备好了」即可；真实音频留给后续单段请求命中）。
                            // 为什么不能回传真实音频：系统 TTS 一次只产出一个文件，
                            // N 段音频拼成连续流后调用方无法按段切分落盘。
                            if (batchSegments != null) {
                                val ok = preloadSegments(covered, params)
                                logger.info {
                                    "preload done: ok=$ok/${covered.size}, cache=${SynthesizedAudioCache.stats()}"
                                }
                                // ===== 12-01 04:2x：把产出数显式交给服务层（治「ok=0 也回 -100」）=====
                                // 见 [ChannelPayload.PreloadBatchOutcome] 注释。静音占位照旧发——
                                // U阅 的等待侧只认「有回包」，真正分流在服务层收尾。
                                // ⚠️ trySendBlocking：produce 协程内不允许挂起等待（消费端可能
                                // 已被掐），与上方静音占位同一口径；失败只丢信号，不影响音频。
                                channel.trySendBlocking(
                                    ChannelPayload.PreloadBatchOutcome(
                                        collected = ok, total = covered.size
                                    )
                                )
                                channel.trySendBlocking(
                                    ChannelPayload.Bytes(
                                        createSilentPcmAudio(maxSampleRate, durationMs = 50)
                                    )
                                )
                            } else {
                                produceSegments(channel, params, covered, emitHitLog, isPreload)
                            }
                        } catch (e: PayloadErrorException) {
                            // 分句阶段致命错误（如文本处理器报错）：作为合成错误交给消费端
                            channel.send(ChannelPayload.Error(e.err))
                        }
                        // 其它异常照常向外抛：produce 协程失败会被消费循环重抛
                    }
                    .onFailure {
                        channel.send(ChannelPayload.Error(it))
                    }
            }

        try {
            var isFirst = true
            for (payload in channel) {
                if (isFirst && (payload is ChannelPayload.Bytes || payload is ChannelPayload.DirectPlayCallback)) {
                    callback.onSynthesizeStart(maxSampleRate)
                    isFirst = false
                }

                when (payload) {
                    is ChannelPayload.Bytes -> callback.onSynthesizeAvailable(payload.data)

                    is ChannelPayload.DirectPlayCallback -> try {
                        event(NormalEvent.DirectPlay(payload.request))
                        payload.callback.play()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        event(ErrorEvent.DirectPlay(payload.request, e))
                    } finally {
                        logger.debug { "direct play done" }
                    }

                    is ChannelPayload.PreloadBatchOutcome -> {
                        // ===== 12-01 04:2x：批量预热产出数交给回调载体（治「ok=0 也回 -100」）=====
                        // 见 [SynthesisCallback.onPreloadBatchOutcome] 注释：服务层每笔请求
                        // 的回调实现体把它记进本笔协程局部变量，收尾处分流 -100 / -8。
                        callback.onPreloadBatchOutcome(payload.collected, payload.total)
                        logger.debug {
                            "preload batch outcome: collected=${payload.collected}/${payload.total}"
                        }
                    }

                    is ChannelPayload.Error -> {
                        return@coroutineScope Err(payload.err)
                    }

                    else -> logger.error { "unknown data: $payload" }
                }
            }
        } finally {
            logger.debug { "channel closed" }
        }

        Ok(Unit)
    }

    private val mutex = Mutex()

    // ===== 11-29：预热/播放分车道 =====
    //
    // 用户口径（11-29）：「AI 分析都看平台模型的速度，改不了，算固定支出；
    // 插件合成速度也改不了。只能靠并发解决。」
    //
    // 起因而非猜测：单段合成 2.8 秒、产能 21.4 段/分、消耗 20.1 段/分，
    // 余量只有 6.5%。插件一慢（4 秒/段）产能掉到 15 段/分 ⇒ 播放必然要等。
    // 唯一的解法就是让**几笔预热同时在飞**。
    //
    // 三层锁，各管一件事，别再合并：
    //   · [mutex]     —— 播放车道。播放笔独占，破窗/让路/BP 语义全靠它，
    //                     语义一个字都不许改（11-21「播放即掐」的定案）。
    //   · [ruleGate]  —— 规则引擎。单 Rhino 引擎，**全域串行**，谁都别想并发。
    //   · [preloadLane] —— 预热车道。只限预热笔之间的并发度；播放来了照旧让路。
    //
    // 为什么预热不能直接复用 mutex：`synthesize()` 一开头就 `mutex.withLock` 整段
    // 持锁到合成结束，而预热笔自己也在锁里 ⇒ **下一笔预热必然看到 isSynthesizing=true**
    // ⇒ 走「预热让路：合成器忙」直接回 ERROR_INVALID_REQUEST。真机让路率 92%
    // （12 次提交 11 次让路）就是这条自锁链的产物，也是"产能只剩 6.5%"的直接原因。
    // 换个角度说：以前那个"串行"，本质是预热在**自己堵自己**。
    private val ruleGate = Mutex()

    /**
     * 预热车道并发度。3 = 三笔预热可同时在飞（播放仍为 1，且优先级最高）。
     *
     * ===== 11-30 03:0x：2 → 3 =====
     * 与 U阅 `PRELOAD_LANE_COUNT=3` / `preloadSlots=3` / 本文件 `preloadSegments`
     * 的 `concurrency=3` / [DEFAULT_POOL_FLOOR]=3 **五处同数**。
     * 上一批只改了其中三处，本条与池下限留在 2 ⇒ 实测批级并发恒 2，
     * 第三路排队 55s（U阅 那边的 45s 批预算因此在「还没起跑」时就烧完了）。
     */
    private val preloadLane = Semaphore(3)

    /**
     * 11-30 13:0x：**同一个缓存 key 正在写**的登记表（key → 完成信号）。
     *
     * 为什么需要（真机 11-30 10:44–11:16 场实锤）：预热笔和播放笔算出的 key 相同，
     * 但播放笔走 `SynthesizedAudioCache.get(playKey)` 未命中就直接合成，而预热笔此刻
     * 正在写同一个 key ⇒ 同段被合成两遍（该场 58/411 段双跑，两份 73KB 并行抢带宽
     * 各分到 4.2 KB/s）。U阅 侧的 `inFlightPreloads` 只覆盖单段预热路径，
     * 批量路径（preloadSegments → preloadOne）根本没有登记，所以必须在这里治。
     *
     * 登记点：preloadOne（批量与单段共用）；等待点：requestAndProcess 播放笔未命中分支。
     * 清理：preloadOne 的 finally 必摘，异常/取消都不会留死等。
     */
    private val inflightCacheWrites =
        java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    /**
     * ===== 11-29 19:1x：已退役（方案 A 改「原地等待」）=====
     * 曾是「按段掐」的信号灯：播放笔到达写时刻戳，预热段开跑前对比。
     * 实测两版都有致命伤：自增代次永不归零（预热全灭）；时刻戳版虽不误杀，
     * 但按段掐本身被带宽账推翻——预热与播放抢同一条下载带宽，抢的代价是
     * 播放合成 P50 2.8→4.5s。方案 A 改为预热段对播放锁原地等待（见
     * preloadSegments），信号灯不再需要。
     */
    // ===== 11-24 00:5x（用户实报「跳段时有时候不能立马出声」）=====
    // 记「上一笔真正拿到合成锁的是谁」：synthesize() 整段持锁，播放请求若排在后面会干等
    //（真机 23:40:39 那笔等了 42s——前一笔卡在插件 30s 超时里）。以前日志里只有时间戳，
    // 看不出"等了多久、被谁挡的"。只在等待 ≥500ms 时打一行，串行播放不刷屏。
    @Volatile
    private var lastLockHolderDesc: String = ""

    /**
     * 11-16 用户报障（13:01:37 真机实证）：**跨批次**同插件撞车。
     *
     * ## 症状
     *  预热批提交「施南：」→ 豆包；1.2 秒后播放批提交「三米外那位女人…」→ 豆包
     *  → 豆包插件回「请等待当前请求完成」→ 播放请求失败、引擎被判超时销毁、整段无声音。
     *
     * ## 根因：串行门只管「批内」
     * `produceSegments` 里的 `samePluginPrev` 用**批局部**的 `lastByPlugin` 建门，
     * 只保证「本批内同插件按段序排队」。预热是**另一个批次**，两边各建各的门、
     * 谁也看不见谁，于是同一插件被两批同时占用。
     *
     * 这是预热上线后才出现的新场景：此前只有「用户播放」一个批次，
     * 批内门足以覆盖。阶段一（不同插件并行）、阶段二（引擎实例池 + allowParallel）
     * 都没错，漏的是**批次之间的协调**——本次补上。
     *
     * ## 做法：按 pluginId 的全局互斥
     * 键 = pluginId。同一插件全局只有一把锁：批内第一笔拿锁、读完流才放；
     * 第二批的同插件请求就**排队等待**而不是「撞门失败」。
     *
     * ⚠️ 必须跳过 `allowParallel=true` 的插件：它们（每请求自建连接、无共享状态）
     * 本来就允许同插件实例并行，给它们加锁会把引擎实例池的收益作废。
     */
    private val pluginGates = java.util.concurrent.ConcurrentHashMap<String, Mutex>()

    /**
     * ===== 12-01 02:4x（独立复核指出的漏洞）：**跨批**预热串行灯 =====
     *
     * ## 复核原话
     * 「`concurrency=1` 只限**单批内**。真机是 U阅 `preloadSlots=3` ⇒ 3 个预热批
     * 各 1 路，仍会同时占同一把 `pluginGates` 锁 ⇒ 播放笔最坏仍排在 3 段预热之后。」
     *
     * ## 核实（代码事实，复核成立）
     * · `pluginGates` 是**合成器级**、跨批共享的（本行上方注释就是为此而写）；
     * · U阅 `preloadSlots = Semaphore(3)`（`TTSReadAloudService.kt:1138`）
     *   ⇒ 最多 3 个预热批并发投递到 UTTS；
     * · 本会话实测日志 00:41:45.118 与 00:41:46.422 各起一批
     *   ⇒ **确实两批同时在跑**。
     * 所以我压单批到 1 路，只是把「1 批 3 段抢锁」变成「3 批各 1 段抢锁」，
     * 播放要等的仍是**最多 3 段**。16 秒能变短，但**不会变 0**。
     *
     * ## 做法：预热批级串行灯（只对「有跨批锁」的批生效）
     * 有锁插件的预热批，同一插件**全局同时只跑 1 批**；其余批在批入口等待。
     * 这样「队列里预热段数」的上限从「批数 × 单批并发」压到 **1 段**
     * ⇒ 播放最多等 1 段合成（这就是用户要的「流畅」）。
     * 真并行插件（无锁）**完全不受影响**，仍可多批并发。
     *
     * ⚠️ 用 `Semaphore` 而不是 `Mutex`：将来若要放宽到 N 批只需改许可数，
     * 与 [PLAYBACK_PERIOD_LANES] 的思路一致（可回退、可调）。
     * ⚠️ 等待必须可取消：服务销毁/切书时在门口等着的批要能被掐掉，
     * 否则会挂住 `preloadScopes` 的清理。
     */
    private val preloadBatchGates = java.util.concurrent.ConcurrentHashMap<String, Semaphore>()

    /** 取某个插件的批级串行灯（懒建，1 个许可 = 同时只跑 1 批）。 */
    private fun preloadBatchGateOf(pluginId: String): Semaphore =
        preloadBatchGates.getOrPut(pluginId) { Semaphore(1) }

    /**
     * ===== 12-01 00:1x：播放优先门（治 21:34 场「播放段排在预热后面等 35 秒」）=====
     *
     * ## 现场（为什么必须做）
     * 21:34 场：播放段 11 提交后等了 **35 秒** 才开合成。`playbackPeriodGate` 只限制
     * 「**开跑**的预热路数」，**管不到已经排进 [pluginGates] 的预热笔**——qianwen 这类
     * WS 单实例插件，3 路预热在门里串行，每笔最坏 30s（requestTimeout），播放后到
     * 只能排到队尾。所以《无尽备货模型》§六·3 写的「最坏 ≈2×单段时长」被现场证伪，
     * 真实上限是「队列里每笔预热各自超时之和」。
     *
     * ## 做法（只有让预热**在段与段之间**让出，绝不打断在飞请求）
     * 播放笔在**排队等门之前**把本插件计数 +1（离队后 -1）。预热笔在**每段开跑之前**
     * 看一次：若该插件有播放在等门 ⇒ 本轮不备这一段，直接按「让路」返回 false。
     * 让路是既有语义（不计失败、不推进游标、外层会带退避重试），所以安全。
     *
     * ⚠️ 刻意**不**做的事：不让播放笔去 `await` 预热的完成（那会与「预热在门外等
     * 播放持有的合成锁」形成环 ⇒ 死锁）；也不在预热请求**执行中途**抢门
     * （WS 插件在 invoke 返回后仍由 JS 异步填充，中途抢占会撞出
     * 「请等待当前请求完成」—— 11-16 的 300ms 锁内收尾就是为这个加的）。
     */
    private val playbackGateWaiters =
        java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()

    private fun notePlaybackWaiting(pluginId: String, delta: Int) {
        if (pluginId.isBlank()) return
        val c = playbackGateWaiters.getOrPut(pluginId) { java.util.concurrent.atomic.AtomicInteger() }
        if (delta > 0) c.incrementAndGet() else c.decrementAndGet()
    }

    /** 该插件当前有没有播放笔在等门（预热据此让路）。 */
    private fun isPlaybackWaitingFor(config: TtsConfiguration): Boolean {
        val src = config.source as? PluginTtsSource ?: return false
        if (src.pluginId.isBlank()) return false
        return (playbackGateWaiters[src.pluginId]?.get() ?: 0) > 0
    }

    /** 取本插件对应的全局锁；非插件源（本机 TTS 等）返回 null = 不加锁。 */
    private fun gateFor(request: RequestPayload): Mutex? = gateForOf(request.config)

    /**
     * 同上，但按 [TtsConfiguration] 取——给 [preloadSegments] 判「这批要不要降到单路」用。
     *
     * ===== 12-01 02:3x：为什么必须与 [gateFor] 同源 ===
     * 「这个插件有没有跨批锁」是新判据（见 [preloadSegments] 顶部注释），它必须与
     * 真正加锁处**逐字同源**：如果这里判"没锁"而 gateFor 里其实加了锁，就会把
     * 并发数抬到 3、继续抢同一把锁（退回今天要治的病）；
     * 反过来判"有锁"但实际没加锁，只是白降吞吐。
     * 所以两处共用本函数，**只有它是唯一判据**。
     */
    private fun gateForOf(cfg: TtsConfiguration): Mutex? {
        val src = cfg.source as? PluginTtsSource ?: return null
        if (src.pluginId.isBlank()) return null
        // allowParallel（已判定可并行的插件）不加跨批锁，否则白废实例池
        if (src.plugin?.allowParallel == true) return null
        return pluginGates.getOrPut(src.pluginId) { Mutex() }
    }

    /**
     * ===== 12-02 03:4x（修⑨）：返回「该段是否会被跨批锁保护」的 pluginId；null = 不会上锁 =====
     *
     * 与 [gateForOf] 的关键区别：**元数据缺失时按「会上锁」对待**。
     *
     * ## 为什么必须单独一个函数（现场依据）
     * [gateForOf] 返回 null 有两种含义，而被 [preloadSegments] 的降档判据混用：
     *   · `allowParallel == true` ⇒ 真并行，不该降档（返回 null 是**对的**）；
     *   · `src.plugin == null`（元数据没回填）⇒ 返回 null，但它**实际仍会上锁**——
     *     因为 [gateFor] 读的是同一个 `pluginId`，跟元数据无关。
     *
     * 12-01 23:11–23:16 场：43 批里 **4 批只含讯飞配音一个插件却被判成 3 路并发**
     * （23:13:16 / 23:13:26 / 23:14:36 / 23:16:09），它们是「同一插件 3 段并排抢同一把门」
     * 的直接来源，制造出 18680ms 排队。同场讯飞共 **42 次「等插件门」**，证明它运行期
     * 确实上锁 ⇒ `allowParallel` 实际为 false（白名单靠 MIGRATION_35_36 一次性写入，
     * 用户后来重导的插件默认 0），旧判据却因元数据缺失误判成并行插件。
     *
     * @return 非 null = 本段会走 [pluginGates] 那把锁，返回该 pluginId；
     *         null   = 本段确定不上锁（真并行插件 / 非插件源 / 空 pluginId）。
     */
    private fun lockedPluginIdOf(cfg: TtsConfiguration): String? {
        val src = cfg.source as? PluginTtsSource ?: return null
        if (src.pluginId.isBlank()) return null
        // 只有「元数据**明确**说可并行」才免锁；元数据缺失（null）⇒ 按有锁对待（保守）
        if (src.plugin?.allowParallel == true) return null
        return src.pluginId
    }


    /**
     * 播放期预热保底路数（无尽备货模型，11-29 晚）。
     *
     * 方案 A 的「播放即全停」与无尽备货目标冲突：连续朗读时缓冲只出不进，
     * 长会话必见底——这正是「暂停缓存、朗读磕绊」循环的结构根因。但 18:50 场
     * 的带宽账（2 路并发 ⇒ 播放 P50 2.8→4.5s）同样真实，全抢也不行。
     * 新语义分层限流：空闲期全量并发（[preloadSegments] 的 concurrency）；
     * 播放期只放行本信号灯许可数的预热跟随供给（1 路 ≈ 1.26× 消耗，
     * 缓冲缓慢正向积累，带宽占用压到最小）。
     *
     * ===== 12-01 00:1x：《无尽备货模型》§三·改1 承诺的**回退开关此前根本不存在** =====
     *
     * 文档写「装机若播放 P50 再劣化，`PLAYBACK_PERIOD_LANES` 调回 0 = 回到方案 A，
     * 不删机制」，但代码里只有硬编码 `Semaphore(1)`、没有这个常量（复核 12-01 实锤）。
     * 现在补上真开关，语义与文档一致：
     *   · `1`（默认）= 播放期放行 1 路预热跟随供给；
     *   · `0`         = 方案 A，播放期**完全不备货**（段直接判定本轮不备，不占门、不排队）；
     *   · `≥2`        = 放宽到 N 路（带宽账变差时才会用到，留作现场微调）。
     * 注意 `Semaphore(0)` 会永久阻塞、不是「全停」——所以 0 必须在上层短路掉，
     * 不能直接把 0 交给信号灯（这正是原注释里说「改 0 不可行」的原因）。
     */
    /**
     * 播放期预热保底路数（《无尽备货模型》改1 的可回退开关）。
     * 0 = 方案 A（播放期不备货）；1 = 默认（1 路跟随供给）；≥2 = 放宽。
     */
    private val PLAYBACK_PERIOD_LANES = 1

    private val playbackPeriodGate = Semaphore(PLAYBACK_PERIOD_LANES.coerceAtLeast(1))

    /**
     * 「当前有没有合成在跑」。
     *
     * ===== 11-29：**语义已收窄为"播放车道"**，预热车道不算 =====
     *
     * 分车道后预热不占 [mutex]，所以这里**不能**再把预热算进来。原因是这个值
     * 唯一的消费者是 SystemTtsService:686 的预热让路判据：
     *
     *     if (reqSnapshot.isPreload && mTtsManager?.isSynthesizing == true) → 让路
     *
     * 若把预热车道计入，则「第 1 笔预热在飞」⇒ isSynthesizing=true ⇒
     * 「第 2 笔预热被自己的同伴拦掉」⇒ 并发度永远是 1，本次改造等于没做。
     * 这正是改造前那个 92% 让路率、自锁成串行的同一个坑，只是换了个入口。
     *
     * 现在的口径很清楚：
     *   · true  = 有**播放**笔在跑 ⇒ 预热该让路（播放永远优先，11-21 定案不变）；
     *   · false = 没有播放 ⇒ 预热尽管并行（不超过 [preloadLane] 的并发度）。
     *
     * 播放笔自己从不看这个值（它走破窗 + [mutex]），所以收窄语义对播放零影响。
     */
    override val isSynthesizing: Boolean
        get() = mutex.isLocked


    private var initError: SynthesisError? = null

    override suspend fun synthesize(
        params: SystemParams, forceConfigId: Long?, callback: SynthesisCallback,
        // 11-14：段落位置（用户令「每个请求音频日志都标 1/5」）。U阅 每段一次
        // synthesize 调用，段号随入口传入，一路透传到 TextSegment → RequestPayload
        // → 日志行。-1/0 = 调用方没带（第三方/旧版），全链不标。
        // ⚠️ override 不能带默认值（Kotlin 规则，CI 实锤 588:26），默认值由接口声明。
        paraIndex: Int,
        paraTotal: Int,
        // 11-15（任务书-U阅批量提交多段）：一次请求内多段并行。
        // null = 原单段路径，行为不变。
        batchSegments: List<BatchSegment>?,
        // 11-20：后台预加载（单段、要真实音频）。见 RequestSnapshot.preloadOnly。
        emitHitLog: Boolean,
        isPreload: Boolean,
        // 11-21（书章随请求走）：调用方带来的书名/章名，见 Synthesizer 接口注释。
        bookName: String,
        chapterTitle: String,
    ): Result<Unit, SynthesisError> = run {
        // ===== 11-29：分车道（详见 ruleGate / preloadLane 声明处）=====
        //
        // 播放笔（isPreload=false && batchSegments==null）：路径**逐字不变**，
        //   照旧独占 mutex——破窗、让路、BGM、lastLockHolderDesc 全靠它，
        //   11-21「播放即掐」的定案一个字符都不许动。
        // 预热笔（isPreload 或批量）：走 [preloadLane]，最多 3 笔同时在飞（11-30 03:0x 车道 2→3），
        //   不再占播放锁 ⇒ 播放永远不用等预热（这正是用户要的「插件慢也别等」）。
        //
        // 判据用 batchSegments != null || isPreload：与 SystemTtsService 里
        // `isPreloadRequest = preloadBatch != null || preloadOnly` 完全同口径，
        // 两处必须一致，否则会出现「UTTS 认为是播放、U阅 认为是预热」的错位。
        val isPreloadLane = batchSegments != null || isPreload
        if (isPreloadLane) {
            preloadLane.withPermit {
                synthesizeLane(
                    isPreloadLane, params, forceConfigId, callback, paraIndex, paraTotal,
                    batchSegments, emitHitLog, isPreload, bookName, chapterTitle
                )
            }
        } else synthesizeLane(isPreloadLane, params, forceConfigId, callback, paraIndex, paraTotal, batchSegments, emitHitLog, isPreload, bookName, chapterTitle)
    }

    /**
     * [synthesize] 的单车道实现体。
     *
     * @param isPreloadLane true=预热车道（不拿播放锁），false=播放车道（独占 [mutex]）
     */
    private suspend fun synthesizeLane(
        isPreloadLane: Boolean,
        params: SystemParams, forceConfigId: Long?, callback: SynthesisCallback,
        paraIndex: Int, paraTotal: Int,
        batchSegments: List<BatchSegment>?,
        emitHitLog: Boolean, isPreload: Boolean,
        bookName: String, chapterTitle: String,
    ): Result<Unit, SynthesisError> {
        val lockWaitStartedAt = SystemClock.elapsedRealtime()
        // 预热车道**不碰播放锁**（见上方判据）：直接进执行体，与播放零排队。
        // BGM 也完全跳过——预热不出声，`bgmPlayer.play()/stop()` 是给"正在念的
        // 那一段"配的。预热若也去调，它一收尾就 `stop()` 把播放的 BGM 关掉
        // （BgmPlayer 是单实例 ExoPlayer），并发下必然互相掐。
        if (isPreloadLane) {
            return synthesizeInner(
                params, forceConfigId, callback, paraIndex, paraTotal, batchSegments,
                emitHitLog, isPreload, bookName, chapterTitle,
                withBgm = false,
            )
        }
        return mutex.withLock {
            // ===== 11-24 00:5x（用户实报「跳段时有时候不能立马出声」）=====
            // 本函数整段持锁：播放请求若排在后面会干等（真机 23:40:39 那笔等了 42s——
            // 前一笔卡在插件 30s 超时里）。以前只有时间戳，看不出"等了多久、被谁挡的"。
            val lockWaitMs = SystemClock.elapsedRealtime() - lockWaitStartedAt
            if (lockWaitMs >= 500) {
                logger.warn {
                    "播放等待合成锁: ${lockWaitMs}ms（本笔=${if (isPreload) "预热" else "播放"}" +
                        " text=${params.text.take(12)}；上一笔持锁=${lastLockHolderDesc.ifBlank { "无" }}）"
                }
            }
            lastLockHolderDesc = "${if (isPreload) "预热" else "播放"} text=${params.text.take(12)}"
            synthesizeInner(
                params, forceConfigId, callback, paraIndex, paraTotal, batchSegments,
                emitHitLog, isPreload, bookName, chapterTitle,
                withBgm = true,
            )
        }
    }

    /**
     * 合成执行体（两条车道共用）。
     *
     * @param withBgm 只有**播放车道**才碰 BGM：预热不出声，且 BgmPlayer 是单实例，
     *   预热并发时去 play/stop 会把正在播放那段的 BGM 掐掉。
     */
    private suspend fun synthesizeInner(
        params: SystemParams, forceConfigId: Long?, callback: SynthesisCallback,
        paraIndex: Int, paraTotal: Int,
        batchSegments: List<BatchSegment>?,
        emitHitLog: Boolean, isPreload: Boolean,
        bookName: String, chapterTitle: String,
        withBgm: Boolean,
    ): Result<Unit, SynthesisError> {
            logger.atTrace {
                message = "synthesize"
                payload = mapOf(
                    "forceConfigId" to forceConfigId,
                    "params" to params,
                    "batchSize" to (batchSegments?.size ?: 0),
                )
            }

        initError?.let {
            return Err(it)
        }

        if (withBgm) withMain { bgmPlayer.play() }
        // ⚠️ evaluate 的返回**必须原样透出**：它就是合成结果（Err 时调用方要拿
        // 错误码区分让路/真失败/超时）。改造前这里是 `run { ... }` 的最后表达式，
        // 抽函数时若写成无条件 `return Ok(Unit)` 会把所有合成失败吞成成功——
        // U阅 侧会据此把「没合成」记进「已备」账本（11-28 空壳故障同款）。
        // 所以用 val 接住再 finally 收尾，最后原样 return。
        val outcome = try {
            executeSynthesis(
                params, callback, forceConfigId, paraIndex, paraTotal, batchSegments,
                emitHitLog, isPreload, bookName, chapterTitle
            )
        } finally {
            logger.debug { "synthesize done" }
            if (withBgm) {
                withContext(NonCancellable) {
                    withMain { bgmPlayer.stop() }
                }
            }
        }
        return outcome
    }

    override suspend fun init() = mutex.withLock {
        // 11-30：复位「已销毁」标志（服务/合成器实例可能被复用；init 即重新可用）。
        // 必须在入口置，而不是等 init 末尾——否则 init 期间的预热会被误判成终局余波。
        destroyedFlag = false
        try {
            repo.init()
        } catch (e: Exception) {
            event(ErrorEvent.Repository(e))
            return@withLock
        }

        mConfigs = repo.getAllTts()
        if (mConfigs.isEmpty()) {
            event(ErrorEvent.ConfigEmpty)
            return@withLock
        }

        // 合成结果缓存（11-15 路 C）：预热写、播放读。用 cacheDir，
        // 系统清缓存时一起清掉正合适——它是可再生成的加速数据。
        SynthesizedAudioCache.init(context.androidContext)

        // 引擎实例池大小跟随预取并发数（2026-11-15，用户定稿：不新增设置项）。
        // 用 provider 而非取值：并发数原本就是 ValueProvider，用户改设置后无需重建合成器。
        //
        // ===== 11-29：下限抬到预热车道数，否则前面所有并发改动都是空转 =====
        //
        // 用户令（原话）：「播放都是单线条的，只要攒的段落够就行」「只能靠并发解决」。
        // 但这里有个致命的默认值：prefetchConcurrency **默认 1** ⇒ 池大小 1 ⇒
        // 同插件只有**一个**引擎实例 ⇒ TtsPluginEngineV2.mMutex 那一把锁
        // 把两路预热重新串成了一条线。前面的分车道、并发门全部白改——
        // 表面上看"两笔同时在飞"，实际两笔抢同一把插件锁，产能一点没变。
        //
        // 所以池大小取 max(用户设置, 预热车道数)：
        //   · 用户调大（如 4）→ 照用户的，池更大更快；
        //   · 用户没调（默认 1）→ 抬到 [DEFAULT_POOL_FLOOR]=3，与 preloadLane / U阅 preloadSlots 对齐。
        // 只在 allowParallel=true 的插件上分池（CachedEngineManager 内部判），
        // 未判定插件仍走单实例老路径，不会因为这条改动而串音。
        CachedEngineManager.poolSizeProvider = {
            maxOf(context.cfg.prefetchConcurrency(), DEFAULT_POOL_FLOOR)
        }

        // 引擎预热：提前初始化所有引擎，避免首请求时同步初始化延迟
        mConfigs.values.map { it.source }.distinctBy { it.getKey() }.forEach { source ->
            try {
                CachedEngineManager.getEngine(context.androidContext, source)?.let { engine ->
                    if (engine.state != EngineState.Initialized) {
                        engine.onInit()
                    }
                }
            } catch (e: Exception) {
                logger.warn { "引擎预热失败: ${source.getKey()}, ${e.message}" }
            }
        }

        textProcessor.init(context.androidContext, mConfigs).onFailure {
            event(ErrorEvent.TextProcessor(it))
            return@withLock
        }

        streamProcessor.init(context.androidContext)

        val bgmList = mutableListOf<BgmSource>()
        try {
            repo.getAllBgm().forEach { bgm ->
                bgm.musicList.forEach {
                    bgmList.add(BgmSource(path = it, volume = bgm.volume))
                }
            }

            withMain {
                bgmPlayer.init()
                bgmPlayer.setPlayList(list = bgmList)
            }
        } catch (e: Exception) {
            event(ErrorEvent.BgmLoading(e))
            return@withLock
        }

        isInitialized = true
    }


    @MainThread
    override suspend fun destroy() = mutex.withLock {
        // ===== 11-30 00:5x（真机实锤：destroy 后仍刷 `decoder not init`）=====
        // 先掐预热段协程。它们挂在**独立 SupervisorJob 根**上（见 preloadSegments 里
        // 那处 11-29 16:5x 的改动），不是任何服务层 Job 的子协程 ⇒
        // 服务 onDestroy 的 `preloadActiveJobs.forEach { cancel() }` 取消不到它们。
        // 于是销毁后它们继续跑到 decode()，而 streamProcessor 已被 destroy()
        // 释放解码器 ⇒ 每段一个 IllegalStateException，一张卡上「获取成功」与
        // 「预合成失败」并存（用户实报的乱象）。
        // 顺序与 SystemTtsService.onDestroy 同款：先掐在飞工作，再释放资源。
        // 11-30 01:0x：**最先**置 destroyedFlag——此后到达的预热在 requestAndProcess
        // 入口即静默返回（不重试、不落任何行），这是「干净利落终结」的判据。
        destroyedFlag = true
        preloadScopes.toList().forEach { runCatching { it.cancel() } }
        preloadScopes.clear()
        isInitialized = false
        repo.destroy()
        ttsRequester.destroy()
        streamProcessor.destroy()
        bgmPlayer.destroy()
    }

    /**
     * 预热段协程作用域登记表（11-30）。
     *
     * 为什么必须登记：`preloadSegments` 用 `CoroutineScope(SupervisorJob() + Dispatchers.IO)`
     * 起每段任务（11-29 16:5x 为「段与段互不传染」而改的独立根），这个作用域
     * **不受服务层 Job 取消影响**，服务销毁时若不显式取消，它们会继续跑到
     * 已释放的解码器上（见 [destroy] 注释）。
     *
     * 生命周期：preloadSegments 进入时 add、退出时 finally remove，
     * 正常路径不留残留；destroy 时全清。
     */
    private val preloadScopes =
        java.util.Collections.synchronizedList(mutableListOf<CoroutineScope>())

    sealed interface ChannelPayload {
        data class Bytes(val data: ByteArray) : ChannelPayload
        data class DirectPlayCallback(
            val request: RequestPayload,
            val callback: ITtsRequester.ISyncPlayCallback,
        ) : ChannelPayload

        data class Error(val err: SynthesisError) : ChannelPayload

        // ===== 12-01 04:2x（05/06 批装机复盘，「很多都是现合成的」第二根因）=====
        //
        // ## 现场铁证（12-01 03:05–03:14 场，交接 #044 的 W 组验后）
        // 03:06:50.264 五连 `preload yields for playback` → 03:06:50.272
        // `preload done: ok=0/4`（0 段产出）→ 03:06:50.273 服务层仍回
        // TTS_ERROR_PRELOAD_COMPLETED(-100) → U阅 `批量预加载已完成…按已备记账（不重提）`。
        // 全场 5 批 ok=0 全被记成「已备」，覆盖的播放段 27/28/29、39/40/41、42/43/44
        // 播放时全部现场合成——其中段 42 正是那次 28.5s 空档的主角。
        //
        // ## 根因：服务层判「整批完成」的判据不含产出数
        // `SystemTtsService` 的 `preloadBatchCompleted = reqSnapshot.batchSegments != null`
        // 只判「是批量请求」，从不判 ok；`ok=0/4` 与 `ok=4/4` 走同一分支回 -100。
        // 而 -100 在 U阅 侧是「已备、不重提」——**缺口被盖章成已备，永不补**。
        //
        // ## 为什么不能让服务层去算 ok：产出数在合成器内部
        // `preloadSegments` 的返回值（ok）到不了服务层——服务层只看
        // CallbackClosedException 的发生时机。要让「整批成功」与「整批被让路/部分
        // 缺失」可区分，必须由合成器显式发信号。这里加一个专用 payload：
        // 批量路径跑完 `preloadSegments` 后发出，`collected==total` 才算真完成；
        // 服务层收到它 ⇒ 回 -100（已备记账）；**没收到**（含被掐、异常、部分缺失）
        // ⇒ 回 -8 让路（U阅 不计失败、外层自动重提——已备段重提时查缓存秒回）。
        //
        // ⚠️ 服务层的收尾分支还兼着「音频已写出后回调被关」的旧语义（单段预热
        // 路径没有本信号，照旧走那条），互不影响。
        data class PreloadBatchOutcome(
            val collected: Int,
            val total: Int,
        ) : ChannelPayload
    }
}