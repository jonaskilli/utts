package com.github.jing332.tts.synthesizer

import androidx.annotation.MainThread
import com.github.jing332.tts.util.ActiveClock
import com.github.jing332.tts.util.delayActive
import com.github.jing332.tts.util.withActiveTimeout
import com.github.jing332.tts.util.withActiveTimeoutOrNull
import com.github.jing332.tts.util.isActiveTimeout
import com.drake.net.utils.withMain
import com.github.jing332.common.utils.toByteArray
import com.github.jing332.database.DatabaseManager
import com.github.jing332.database.entities.systts.source.PluginTtsSource
import com.github.jing332.database.entities.systts.source.TextToSpeechSource
import com.github.jing332.tts.CachedEngineManager
import com.github.jing332.tts.SynthesizerContext
import com.github.jing332.tts.speech.EngineState
import com.github.jing332.tts.error.RequesterError
import com.github.jing332.tts.error.StreamProcessorError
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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.channels.produce
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.InputStream

abstract class AbstractMixSynthesizer() : Synthesizer {
    companion object {
        /**
         * 12-26：bgm play/stop 收尾的活跃时钟上限。
         * withMain 是主线程挂起点，主线程卡死时会无限等（进而拖死 mutex 放锁）。
         * 3s：正常 play/stop 毫秒级；到点即跳过 bgm 操作，保收尾链放行。
         */
        const val BGM_TAIL_TIMEOUT_MS = 3_000L

        // 32→128：缓冲按块计，128块×2048B≈256KB，24kHz下约5.5秒音频，
        // 高倍速听书（1-3x）时盖插件网络等待，消除段间接缝；停止时通道直接丢弃，不影响停止响应
        const val PROCUDE_CAPACITY: Int = 128

        /**
         * 单次尝试的上限（毫秒）。
         *
         * ===== 12-09 复核修（用户红线「绝不跳句」）=====
         * 12-08 曾把这个值压在 30 秒，理由是「单段硬上限=该值+5s=35s 落在 U阅 40s 保险丝内」。
         * 但 230857ad 的「按字数放大」在 150ms/字 的公式下 **180 字就触顶**（现已 250ms/字），
         * 240 字段（≈30s 合成 + 排队）照样被判死跳句——放大等于没放大。
         *
         * 现在抬到 40 秒：单段硬上限 60s，U阅 保险丝同步抬到 65s（4ebc7e8e 的 40s → 50s），
         * 顺序恒为「UTTS 先到点、U阅 后兜底」，两边不会互相判死。
         * 代价是极端卡死要多等 10 秒才出空音频——比跳句可接受。
         */
        const val ATTEMPT_BUDGET_CEIL_MS: Long = 50_000L

        /**
         * 12-09：**整段**预算的封顶（毫秒）。
         *
         * 必须 < U阅 的保险丝（EXTERNAL_TTS_INSURANCE_MS = 65s）至少 5 秒，
         * 否则「U阅 判死跳过」会先于「UTTS 自己回占位音频」发生，用户听到跳句。
         * 60 + 5 = 65，正好卡住。改这里必须同步改 U阅 那一条。
         */
        const val SEGMENT_BUDGET_CEIL_MS: Long = 60_000L

        /**
         * 12-10 夜：**插件引擎读流超时**要给外层让出的余量（毫秒）。
         *
         * 真机事故：引擎超时取设置项 requestTimeout（20000），外层 fetch 预算同一批也算出
         * 20000 ⇒ 两层同值，外层永远先到，引擎自己的「判死→retry→兜底」一次都轮不到，
         * 用户每笔先空等满 20 秒才换音色。留 5 秒让位后：引擎先干净超时（0 字节），
         * 外层还有时间跑重试链。5 秒的安全性有真机背书（148 笔成功读流最长 5780ms）。
         */
        const val ENGINE_TIMEOUT_RESERVE_MS: Long = 5_000L

        /** 引擎读流超时的下限：段尾 200ms 救援窗这类极小预算下，绝不把它压成 0/负数。 */
        const val MIN_ENGINE_TIMEOUT_MS: Long = 3_000L

        /**
         * 12-12（用户令「不能解决也得改善」）：判断一次失败是否属于「内容类拒收」——
         * 平台明确拒绝这段**文本本身**（不是网络、不是超时、不是本机问题）。
         *
         * 为什么值得单独判：平台拒的是「这段文本本身」，换个音色才可能念出来，
         * 同一引擎重发基本还是被拒，退避重试只是白等。
         * 真机证据（12-12 08:48 场，猫箱324，4 笔）：拒收 → 退避满 1000ms → 重发
         * → 再次被拒 → 才进兜底。4 笔各白烧 1 秒，且日志多一对「重试」误导。
         * ⚠️ 12-12 复核修（措辞）：此处原写「原样重发」，**与代码不符**——
         * 重试走的是 602 行那条路，会在原文末尾追加 `retryAppendText`（默认是**一个空格**，
         * 见 SynthesizerConfig.kt:12），所以严格说不是同一串字节。
         * 这不推翻判断（空格不改变这段文本被平台拒收的实质），但注释不能写假的；
         * 同时它也是本判据唯一的已知反例面：若某平台按「文本去重/边界」判，
         * 加了空格的那次可能过而原文不过——目前无此证据，故不改行为，只如实记下。
         *
         * 判据取「包含」而不是「等于」：插件把服务端错误原样抛出，前缀常带包装
         *（真机原文 `org.mozilla.javascript.EvaluatorException: API错误: TTSInvalidText`）。
         * ⚠️ 只认有真机证据的这一种字面量，**不猜**其它措辞：
         *   漏判 = 退回今天的行为（多等 1 秒再重试一次），无风险；
         *   错判 = 把本可成功的重试跳过、直接换音色，是可见的劣化。
         * 将来若在日志里见到别家平台的内容类拒收原文，再加进来（需带证据）。
         */
        fun isContentReject(e: Throwable?): Boolean =
            messageChainContains(e, "TTSInvalidText")

        /**
         * 12-12 复核修：两个源是否会**落到同一个引擎实例**上。
         *
         * 用途只有一个：`retry(forceStandby)` 决定要不要跳过退避时，必须先确认兜底
         * 真的换了引擎。同源时旧引擎正在异步销毁 / isRequesting 未复位，
         * 零延迟直发必然撞上脏实例，而兜底只有 1 次预算 ⇒ 整段静音。
         *
         * 判据与 `CachedEngineManager.baseKeyOf()` **同源同口径**（getKey + 类名），
         * 不自己发明一套：
         *   · `PluginTtsSource.getKey()` 返回 `pluginId` ⇒ **同一插件换 voice 也算同源**
         *     （这正是复核员指出的漏洞：`standbyConfig` 只是另一个 TtsConfiguration，
         *      没有任何地方禁止它跟原配置用同一个插件）；
         *   · 本机/系统引擎的 getKey 是类名，同类即同源。
         * ⚠️ 故意不用 `==` 比 data class：voice/locale/data 不同但共用同一引擎实例，
         *    `==` 会判成「不同源」而错误地跳过退避。
         */
        private fun sameSource(a: TextToSpeechSource, b: TextToSpeechSource): Boolean =
            a.getKey() == b.getKey() && a.javaClass == b.javaClass

        /** 沿 cause 链（≤5 层）判断是否有任一层的 message 含任一关键字（忽略大小写）。 */
        private fun messageChainContains(e: Throwable?, vararg keys: String): Boolean {
            e ?: return false
            var cur: Throwable? = e
            var depth = 0
            while (cur != null && depth < 5) {
                val msg = cur.message.orEmpty()
                if (keys.any { msg.contains(it, ignoreCase = true) }) return true
                cur = cur.cause
                depth++
            }
            return false
        }

        /**
         * 12-09：取流成功后，**解码阶段的最低可用时长**（毫秒）。
         *
         * 取流已经把音频下载下来（流量已花），这时只剩几百毫秒给解码是最亏的：
         * 要么白花流量，要么这段静音。给它一个 3 秒的最低值。
         *
         * ⚠️ 12-09 复核订正：本下限**不会把段预算顶出去**——每笔外面还有一层
         * `withTimeoutOrNull(penBudgetMs(...))`（并发/串行两条路径都有），
         * 内层拿到的实际是 min(本下限, 外层剩余)。所以真正的越界来源不是这 3 秒，
         * 而是外层 penBudgetMs 自己的 `coerceAtLeast(1_000L)`：段 deadline 用尽后
         * **每一笔**仍能各拿 1 秒 ⇒ 最坏 ≈ 段 60s + 笔数×1s。
         * 2~3 笔（朗读规则的实际拆法）＝ 61~62s，仍在保险丝 65s 内；
         * 笔数若到 7 左右才会顶到 65s——那时真正的修法是「deadline 已过的笔直接给
         * 空音频、不再给 1 秒下限」，属独立议题，别在本值上找补。
         */
        const val DECODE_FLOOR_MS: Long = 3_000L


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
     * 11-16（段序保序）：并发合成时段完成顺序 ≠ 段序，而以前每个 worker 在自己完成
     * 那一刻就直接派发 —— 日志文件的行序于是变成「谁先合成完谁先写」。真机实证
     * 01:26 五笔请求行序 15、15、13、14、12（正文顺序 12、13、14、15）。
     *
     * ===== 12-11（用户令「所有卡都要这样，只要是需要出结果的卡」）=====
     * **全部直发，不再过段序闸门。** 这一条推翻上面 11-16 的「按段序缓冲」。
     *
     * ## 为什么推翻（两条用户指令 + 真机取证）
     * 11-16 要的是「日志行序 = 正文段序」，但 11-22 用户又定稿「日志一律按时间顺序、
     * 按事件发生的先后排，不要二次重排」，12-11 再明确要求「刚开始请求就出卡，
     * 丸显示请求中，成功了换成成功丸」。三者里最新、最具体的是 12-11，且它与 11-22
     * **方向一致**——闸门恰恰是让 11-22 的「时间顺序」失真的那层：
     *   · 1 笔的段走串行路径（不建闸门）⇒ 请求行 0ms 落盘，卡立刻出现、能看见「请求中」；
     *   · 2 笔的段走并发+闸门 ⇒ 请求行 01:20:39.381 发出、01:21:01.788 才落盘，晚 **22.4 秒**。
     * 于是失败卡与兜底卡在 11 毫秒内一起蹦出、卡头时间也是 22 秒后的；
     * 「请求中」这颗丸从来没机会出现 —— 不是渲染层没做，是行根本没到渲染层。
     *
     * ## 代价（如实记录，别再当它不存在）
     * 并发多笔时，**卡的先后 = 真实完成先后**，可能与正文段序不一致（先合成的先出现）。
     * 这正是「按时间顺序」该有的样子，也是用户 12-11 明确要的「实时」；
     * 卡内成员不受影响：`LogScreen.regroupByReqId` 按 reqId 聚组、按 time 排序，
     * 同一笔的请求/失败/兜底/成功不会被拆到两张卡上。
     *
     * 闸门类（[SegmentEventGate]）保留但**不再使用**：删它要动 produceSegments 里
     * 一串形参透传（eventGate/segmentKey 贯穿 requestAndProcess、flush、flushAll），
     * 面大且纯属清理，留待专门的清理轮次；此处先停用，避免它继续扭曲时间戳。
     */
    private fun event(event: Event, request: RequestPayload? = null) {
        // 12-11：全部直发（见上方注释）。request 形参保留：调用点仍按「带请求/不带请求」
        // 表达语义，且下面若恢复闸门不需要改调用链。
        context.event?.dispatch(event)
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
                        bookName = params.bookName,
                    )
                    .onSuccess { list ->
                        // 11-17 用户令：不再过滤纯符号段——正文里是什么就发什么，
                        // 「“……”」这类段原样进请求、原样进日志（引擎念出来是静音/停顿，
                        // 但日志与正文对得上）。仅保留空白段过滤（纯空白没有文本可念）。
                        merged.addAll(list.filterNot { it.text.isBlank() })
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
                bookName = params.bookName,
            )
            // 11-17 用户令：同批量路径，只滤纯空白，纯符号段原样保留（正文=TTS 文本）。
            .onSuccess { list -> return Ok(list.filterNot { it.text.isBlank() }) }
            .onFailure { err: TextProcessorError ->
                event(ErrorEvent.TextProcessor(err))
                return Err(SynthesisError.TextHandle(err))
            }

        return Ok(emptyList())
    }

    /**
     * @return null means request failed, [EmptyInputStream] means direct play
     *
     */
    private suspend fun requestInternal(
        request: RequestPayload,
        playCallback: suspend (ITtsRequester.ISyncPlayCallback) -> Unit,
        // 12-09：段级 deadline 必须显式传进来——它是上一层的形参，本函数看不到。
        // （CI 实锤：第一版漏了这一行，229:58 Unresolved reference 'segmentDeadlineMs'。）
        segmentDeadlineMs: Long = 0,
        // 12-12（用户令「不能解决也得改善」）：把「本次为什么失败」回传给调用方，
        // 供 retry() 判断是否属于内容类拒收、要不要直接进兜底（见 retry 的 forceStandby）。
        // ⚠️ 用回调而不是成员字段 / 返回值：fetcher 是多协程并发调本函数的
        //（见 produceSegments 的 SynthPrefetch #N），成员字段会被别的笔覆写，
        // 必须是一笔一份的局部量。返回值是 InputStream? 也不能动——
        // 上游有 `stream is EmptyInputStream` 的直出播放分支依赖它。
        onFailure: ((Throwable) -> Unit)? = null,
    ): InputStream? {
        // 12-09：记下真实用时与本次预算，供服务层把「超时：20秒」印成实际值
        //（原来只能印设置值，读起来像"等了 20 秒"，与事实不符）。
        val fetchStartMs = ActiveClock.now()
        val fetchFrozenAtStart = ActiveClock.frozenTotalMs()
        // 12-09 复核修：预算只算一次并留用——日志要填**实际传给 withTimeout 的那个值**，
        // 不能填公式预算（段 deadline 将尽时两者差得远，日志会自相矛盾）。
        val fetchBudgetMs = penBudgetMs(request.text.length, segmentDeadlineMs)
        // ===== 12-10 夜（三轮复核后定案，真机三笔 0 字节）=====
        // 交给**插件引擎**的读流超时原本原样取 params.requestTimeout（设置项「请求超时」，
        // 缺省 20000ms），而外层 fetch 预算在同一批真机上算出来也正好是 20000ms
        //（`段预算 60000 − 已用 20000`，再扣掉「其余笔预留」20000）——
        // **两层同值 ⇒ 外层永远先到，内层那次"自己判死→retry→兜底"永远轮不到**，
        // 用户听到的就是「每笔先空等满 20 秒才换音色」。同一坑在解码锁那边已经写过一次
        //（见 DefaultResultProcessor 关于「两层同值，自愈分支从来没机会执行」的注释）。
        // ⚠️ 12-11 复核补：「5 秒让位」是**计时口径**上的让位，引擎自己还要先花时间重建
        //（ensureUsableEngine 实测 1~4s），那部分不计入引擎 withTimeout 的起点 ⇒
        // 极端情况余量只剩 1s 甚至被反超。属既有风险、本次未加剧，调参时别把它当保证。
        //
        // 现在给引擎留出 5 秒让位：引擎先自己超时（0 字节返回 = 一次干净的失败），
        // 外层还有时间跑 retry/兜底。15000ms 的安全性有实测背书：真机 148 笔成功读流
        // 最长 5780ms、中位 1339ms，无一条 ≥10s（余量 2.6 倍）。
        // 下限 3000ms 是给「段尾 200ms 救援窗」这类极小预算兜底：宁可外层先到，
        // 也不能把引擎超时压成 0 或负数。
        // ===== 12-11 夜（用户令「先把能避免的错误给避免掉」）=====
        // 原写法第一个参数取 `request.params.requestTimeout`（= 设置页「请求超时」，缺省 20s），
        // 于是「按字数放宽」那条公式（attemptBudgetMs = max(设置值, 3s + 250ms×字数)）
        // **在真正设超时的地方从未生效** —— 长段照样被 20s 硬砍。
        //
        // 真机数据（12-11，旁白女声-超拟人(Pro) 596 笔成功样本）：
        //   1–20 字中位 1.7s / 60–80 字 9.3s / 80–120 字 14.7s（p90 20.5s，最大 21.1s）
        // 当天 7 条错误里有 6 条超时，其中 4 条是 92–142 字的长段：按公式本该拿
        // 26–38.5s，实际只给 20s ⇒ 到点被砍；而它们的重试都在 14–20.5s 内成功了。
        //
        // 现在改用 attemptBudgetMs(本笔字数)：短笔仍取设置值（20s，不放松），
        // 长笔按字数放宽、封顶 50s，与设置页文案「3 秒 + 250 毫秒 × 字数」对齐。
        //
        // ⚠️ 12-11 复核纠错（原注释写「顺带修好读流预算」是**假的**）：放宽后的值只进了
        // 交给插件的**副本**（params.copy(requestTimeout = engineTimeoutMs)），而读流阶段
        // 用的还是原始 request ⇒ 读流预算仍锚设置值 20s，18:20:29 那条
        // 「源错误：read timeout 1500ms」照旧复现。
        // 真修法：读流预算改成调同一个公式（见 DefaultResultProcessor 里对 AttemptBudget 的用法，
        // 以及 12-11 复核 P1）。两处口径现在都走 AttemptBudget.of(设置值, 字数)。
        val engineTimeoutMs = minOf(
            attemptBudgetMs(request.text.length),
            (fetchBudgetMs - ENGINE_TIMEOUT_RESERVE_MS).coerceAtLeast(MIN_ENGINE_TIMEOUT_MS)
        )
        val result = try {
            // 12-08：取流用的是「单次尝试总预算」，与下面解码共享（见 attemptBudgetMs）
            // 12-09：改取 min(笔公式预算, 段剩余)，与解码段共用同一个 penBudgetMs
            withActiveTimeout(fetchBudgetMs) {
                ttsRequester.request(
                    request.params.copy(requestTimeout = engineTimeoutMs),
                    request.config
                )
            }
        } catch (e: CancellationException) {
            // 只有我们的活跃超时才算超时；用户点停止/翻页的取消必须继续上抛。
            if (!e.isActiveTimeout()) throw e
            event(
                ErrorEvent.RequestTimeout(
                    request,
                    elapsedMs = ActiveClock.now() - fetchStartMs,
                    // 12-11：填**真正判死的那道闸**（引擎单次上限），不是外层笔预算。
                    // 两者不再同值后，填外层会印出「超时 31.2s（上限 60s）」这种自相矛盾
                    //（用户 12-10 就为这类矛盾问过一次：「20.1s 超时了，预算却说 58 秒」）。
                    budgetMs = minOf(engineTimeoutMs, fetchBudgetMs),
                    // 12-10：整段总闸还剩多少（与上面「单次上限」是两个口径，见 ErrorEvent 注释）
                    segmentLeftMs =
                        if (segmentDeadlineMs > 0)
                            (segmentDeadlineMs - ActiveClock.now()).coerceAtLeast(0)
                        else 0,
                    frozenMs = ActiveClock.frozenTotalMs() - fetchFrozenAtStart,
                ),
                request,
            )
            return null
        }

        result.onSuccess { resp ->
            resp.onCallback {
                playCallback(it)
                return EmptyInputStream
            }.onStream { ins ->
                return ins
            }
        }.onFailure {
            // 12-12：把原始异常回传给调用方（retry 判「内容类拒收」用）。
            // 必须在 when 里各分支之外先回调——RequestError 带原始 Throwable，
            // StateError 只有文案（包成 IllegalStateException 与下面 event 同口径）。
            when (it) {
                is RequesterError.RequestError -> {
                    onFailure?.invoke(it.error)
                    event(ErrorEvent.Request(request, it.error), request)
                }

                is RequesterError.StateError -> {
                    val wrapped = IllegalStateException(it.message)
                    onFailure?.invoke(wrapped)
                    event(ErrorEvent.Request(request, wrapped), request)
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
        // 12-10：段内笔序（见 RequestPayload 注释）。同样是**递归原样透传**——
        // 重试/兜底仍属于同一笔，笔序不许变，否则日志会把一次失败拆成两笔。
        paraSeq: Int = 0,
        paraSeqTotal: Int = 0,
        // 11-16（段序保序）：并发批次的段序闸门与段下标。重试/备用递归必须原样透传，
        // 否则失败链上的事件会绕过闸门直发，行序又乱回去。
        eventGate: SegmentEventGate? = null,
        segmentKey: Int = -1,
        // 12-09：段级绝对 deadline（ActiveClock 基准，不含冻结时间）。
        // 笔与笔、以及本笔的重试/兜底**共享**它（递归原样透传）——
        // 这样「一段最长 60s」才恒成立，U阅 65s 的保险丝永远在它之外。
        // 0 = 调用方没给段上下文（单笔/旧调用方）→ 退回旧的按笔口径。
        segmentDeadlineMs: Long = 0,
        // 12-21 尾音打回：已打回次数 / 目前「尾音最好」的那次的成品 PCM 与末尾电平。
        // 与重试链解耦——尾音打回**不消耗** maxRetries（那是网络失败的预算），
        // 也**不切备用音色**（换嗓子解决不了服务端截断，用户还会听到音色漂移）。
        tailRetry: Int = 0,
        bestTailPcm: ByteArray? = null,
        bestTailLevel: Double = Double.POSITIVE_INFINITY,
        // 12-21：尾音打回的同音色重合成**不算一笔新请求**——日志里不能再落一条
        // 「请求音频」主行（否则同一 reqId 多个主行，日志页会劈出多张卡，
        // 前几张永远停在「请求中」）。只 suppression 这一层，不多消耗一次重试链。
        // 后续真正走网络重试（retry()）时该值不传递，仍照常落「开始第 N 次重试」。
        suppressRequestLog: Boolean = false,
    ) {
        // ===== 12-23（治「同段重复合成」）：分笔原始音频缓存查询 =====
        //
        // 真机实证（19:55:51 第144章段68）：整段 2 笔并发，对话那笔 52.716 已合成完 75.5 KB，
        // 53.073 用户点卡起读段52 → 播放端 stop() → 整段判失败 → 54.396 整段重提
        // → 同一句又向豆包要了一遍 75.5 KB（日志页两条一模一样的「请求音频」）。
        // 前两轮修（1c91a4b6 认预取形态的 utteranceId、4b631954 掐停不连坐清账）都只是
        // 「少掐一点」，没碰「重打成本」——只要有一次被掐，这一笔就得重新花钱。
        //
        // 现在：本笔**首次尝试**（retries==0）先查缓存，命中就改发缓存字节，
        // 一次网络请求都不发。缓存的是**原始字节**而不是成品 PCM：成品已过语速拉平/
        // 响度补偿，学到新读数后旧缓存会变成「陈旧增益」；原始字节每次都按当下读数
        // 重算，永不过期。
        //
        // ⚠️ 命中**不能直接发字节**：缓存存的是引擎原始字节（mp3/wav 等），
        // 必须照样过解码 → 语速拉平 → 响度补偿这条链才是可播 PCM。
        // 所以命中只替换「取流」这一段，后面的处理链一字不改。
        //
        // 重试（retries>0）不查缓存：那时文本尾部已追加了重试字符（retryAppendText），
        // 是另一段文本，用旧成品糊住会把真实失败伪装成成功。
        // 尾音打回（tailRetry>0）也不查：那次合成**结果就是坏的**（尾音被截断），
        // 从缓存取回同一份坏音频只会被再打回一次，白烧到打回上限，最后还拿它兜底。
        val cacheKey = if (retries == 0 && tailRetry == 0 && prefetchedStream == null) {
            runCatching { UtteranceAudioCache.keyOf(params.text, config) }.getOrNull()
        } else null
        val cachedBytes = cacheKey?.let { UtteranceAudioCache.get(it) }

        val request = RequestPayload(
            params, config, roleName, failoverFromTag,
            // 12-05：书/章优先用**调用方随请求带来的那一份**（SystemParams，来自 U阅 Bundle，
            // 与 paraIndex/paraTotal 同源）；调用方没带（空串）才用朗读规则的解析值。
            // 为什么必须在这里覆盖而不是在服务层日志：请求行、获取成功子行、取消子行、
            // 重试/备用递归全都从这一个 RequestPayload 取书章 —— 在服务层按「最新一笔」
            // 猜，子行与主行必然各写各的（12-05 真机就是 025 的分组里混着 026 的段号）。
            bookName = params.bookName.ifBlank { bookName },
            chapterTitle = params.chapterTitle.ifBlank { chapterTitle },
            reqId = reqId.ifEmpty { "r" + System.identityHashCode(params).toString(36) + System.nanoTime().toString(36).takeLast(6) },
            paraIndex = paraIndex,
            paraTotal = paraTotal,
            paraSeq = paraSeq,
            paraSeqTotal = paraSeqTotal,
            eventGate = eventGate,
            segmentKey = segmentKey,
            // 命中 ⇒ 本笔没请求过引擎，压掉「获取成功」行（见 RequestPayload.fromCache）
            fromCache = cachedBytes != null,
        )
        // 12-12（用户令「不能解决也得改善」）：[forceStandby] = 内容类拒收（见 isContentReject）。
        // 这类失败同一引擎重发基本还是被拒，所以不再消耗那一轮重试、直接切兜底。
        // 真机证据（12-12 08:48 场，猫箱324，4 笔 TTSInvalidText）：
        //   拒收 → 退避满 1000ms → 重发（末尾追加 retryAppendText，默认一个空格）→ 再次被拒 → 才进兜底
        // 那一整圈（1 秒退避 + 一次往返）纯属白烧；兜底换个发音人，这段照样念出来
        //（本场 4/4 都生成了完整音频，内容零丢失），所以跳过的只是徒劳重试、不是降级。
        suspend fun retry(forceStandby: Boolean = false) {
            CachedEngineManager.removeEngine(config.source)
            // ===== 12-09 复核修（兜底可能一次都轮不到）=====
            // 「备用条件」(toggleTry) 与「最大重试」(maxRetries) 互不约束：
            // 旧默认是 最大重试=1 + 备用条件=3，retry() 最多被调用到 retries=1，
            // 判据 `toggleTry <= retries+1` 恒为 3<=2 假 ⇒ **备用音色一次都不跑**，
            // 用户看到的就是「明明配了兜底却直接空音频跳过」。
            // 收敛上限：备用条件最多等到「最后一次允许的重试」为止（maxRetries+1），
            // 既不越过重试上限（那会白拗一次），也保证兜底一定能被轮到。
            val toggleTryRaw = context.cfg.toggleTry()
            val toggleTryValue = toggleTryRaw.coerceAtMost(maxRetries + 1)
            logger.debug {
                "retry: retries=$retries, toggleTry=$toggleTryRaw(生效 $toggleTryValue), " +
                    "maxRetries=$maxRetries, hasStandby=${config.standbyConfig != null}"
            }
            // 12-09：取出局部变量纯粹为好读——下面要在判空与 copy() 两处各用一次
            //（同模块 val 本来就能 smart-cast，不涉及编译要求）。
            val standby = config.standbyConfig
            // 12-12：forceStandby（内容类拒收）无条件进兜底，不再等 toggleTry 条件。
            val useStandby = standby != null && (forceStandby || toggleTryValue <= retries + 1)
            // 12-12：**只有确定要走兜底、且兜底换了引擎时才跳退避**。
            // 为什么跳得：兜底用的是另一个发音人（真机 括号4），原引擎在异步销毁 /
            //   isRequesting 未复位都影响不到它。
            // ⚠️ 12-12 复核修：上一版漏了「同源」这一前提。standbyConfig 只是另一个
            //   TtsConfiguration，`source` 完全可以是同一个插件换个 voice（TtsConfiguration
            //   没有任何同源禁止）⇒ 兜底照样撞原引擎的忙标志 / 正在销毁的实例，
            //   而兜底只有 1 次预算（12-08 定「兜底只给 1 次」）⇒ 整段落成空音频静音。
            //   所以同源时必须照旧等满退避，让旧引擎有时间复位。
            // 为什么其余一律照旧等满：撞单飞锁「请等待当前请求完成」看着也像白等，
            //   但退避那 1 秒正是旧引擎销毁、插件忙标志复位所需的时间；压到 0 会立刻
            //   拿到同一个脏实例二次撞锁，而 maxRetries=1 已被首撞耗尽 ⇒ 直接掉兜底，
            //   比现状更糟（依据见 朗读链-撞单飞锁失败与重试等待-20261212.md §七）。
            //   没配兜底时（useStandby=false）forceStandby 也不起作用，同样必须保留退避，
            //   否则就是朝注定失败的同一句零延迟连发。
            val standbyDiffersSource = standby != null && !sameSource(standby.source, config.source)
            if (!(forceStandby && useStandby && standbyDiffersSource)) delayActive(context.cfg.retryDelay())
            // ⚠️ 条件里必须再写一次 `standby != null`：Kotlin 不会因为布尔中间量
            // useStandby 为 true 就把 standby 智能转换成非空（下面要读 standby.speechInfo）。
            return if (standby != null && useStandby) {
                val fromTag = config.speechInfo.tag
                val toTag = standby.speechInfo.tag
                logger.info { "standby triggered: toggleTry=$toggleTryValue, retries=$retries, fromTag=$fromTag, toTag=$toTag" }
                // ===== 12-10 夜（用户实报「还没失败就先出兜底行」）=====
                // 历史：这条事件原来**没传 request** ⇒ `event()` 里 eventGate 取不到 ⇒ 直发落盘，
                // 而同一笔的失败行带 request 进闸门，要等该段按序回填才放行 ⇒ 真机 23:16 场次
                // 兜底行 14.681 先落、失败行 33.189 后落，「先兜底后失败」是**落盘次序**颠倒，
                // 不是逻辑上没失败就兜底（原音色在 13.672 读完 0 字节那一刻就已判失败）。
                // 12-11 起全部事件直发（闸门停用，见 event() 注释），该颠倒不复存在。
                event(NormalEvent.StandbyTts(
                    request.copy(config = standby),
                    // 12-14（用户：「duihuaB 这个不对，不是标签」）：
                    // fromTag/toTag 原先取 `.tag` —— 那是内部标识（duihuaA/duihuaB/括号4），
                    // 用户看日志认不出是什么。改用 `.tagName`（如「兜底女声」）。
                    // 内部标识仍留在上面那条 logger.info 里，排障需要时能查到。
                    fromTag = config.speechInfo.tagName.ifBlank { config.speechInfo.tag },
                    toTag = standby.speechInfo.tagName.ifBlank { standby.speechInfo.tag },
                    reason = "retry",
                    // 12-14：备用与兜底的区别在发音人而非标签——备用 tag 相同、只有
                    // 发音人变了；兜底 tag 也变了。带上两个发音人才能让日志说清。
                    // 用 displayName（「晓晓」）而非 source.voice（`zh-CN-XiaoxiaoNeural`），
                    // 后者是引擎内部标识，用户看日志认不出。
                    // displayName 可能为空（老配置 / 未经 TextProcessor 填充）——
                    // 空了就退回 source.voice，至少能看出换过；两者都空则留空，
                    // 服务层会跳过括号不显示，不会出现「女青年01()」这种残句。
                    fromSpeaker = config.speechInfo.displayName.ifBlank { config.source.voice },
                    toSpeaker = standby.speechInfo.displayName.ifBlank { standby.source.voice },
                    isFallback = config.standbyIsFallback,
                ), request)
                // 带上「从哪个标签转来」：切换后的请求已被上面一条日志说明了来路，
                // 服务层不能再把它当成「规则分析失败降级」重复报一次。
                //
                // 12-08（用户定案「兜底只给 1 次」）：第 4 个参数从 maxRetries 改成 0。
                // 原来兜底**继承**用户的「最大重试次数」，用户设 2 ⇒ 兜底也从 0 跑到 2
                // （3 次），叠加原音色的 3 次 = 单段最多 **6 笔请求**；再乘上每次「请求超时」
                // 与解码上限，就是用户实报的「等几分钟续不上」。兜底是最后一档，多试
                // 只是多等，救不回来的仍然救不回来（真机 21 次卡死里兜底一次都没救成）。
                // 现在口径：原音色 2 次（用户设最大重试 1）+ 兜底 1 次 = 最坏 3 笔。
                // 同时把兜底配置自身再挂的 standby 掐掉（copy(standbyConfig = null)），
                // 否则「兜底又切兜底」会绕过上面这条预算，形成新的无限链。
                //
                // ===== 12-09（用户实报「日志里明明第一次就合成成功，却标着兜底」）=====
                // **tag 必须一并换成兜底配置自己的**。
                // 兜底那笔的请求行在服务层 `SystemTtsService.normalEvent(NormalEvent.Request)`
                // 里，configId 是从 `config.tag as? SystemTtsV2` 取的（逐笔唯一，见
                // ResolvedTtsPlayback.kt 的 `tag = entity`）。而这里 copy() 只换了
                // standbyConfig、原样背走了原音色的 tag ⇒ 兜底那笔落盘的 configId **仍是原音色**。
                // 后果：① 真的兜底在日志页判不出来（两笔 id 相同）；
                // ② 反向误判——「同段另一笔 id 不同」被当成换过音色打上兜底丸。
                // tag 是 Any? 且只在日志/快捷面板定位处使用，不参与合成（见 TtsConfiguration），
                // 故换成兜底配置的 tag 不改变合成行为，只修正落盘身份。
                requestAndProcess(
                    sink, params,
                    standby.copy(
                        standbyConfig = null,
                        tag = standby.tag,
                    ), 0, 0,
                    roleName = roleName, failoverFromTag = fromTag,
                    bookName = bookName, chapterTitle = chapterTitle,
                    reqId = request.reqId,
                    paraIndex = paraIndex, paraTotal = paraTotal,
                    paraSeq = paraSeq, paraSeqTotal = paraSeqTotal,
                    // 11-16：重试/备用递归原样透传闸门，否则失败链事件绕过闸门直发
                    eventGate = eventGate, segmentKey = segmentKey,
                    // 12-09：兜底也吃段预算——它是这个段的一部分，不是另起一段
                    segmentDeadlineMs = segmentDeadlineMs,
                    // 12-21：尾音打回的进度与「尾音最好」的那次随之透传，切换音色后不清零
                    tailRetry = tailRetry,
                    bestTailPcm = bestTailPcm,
                    bestTailLevel = bestTailLevel,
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
                    paraSeq = paraSeq, paraSeqTotal = paraSeqTotal,
                    // 11-16：重试递归同样透传闸门与段号
                    eventGate = eventGate, segmentKey = segmentKey,
                    // 12-09：重试**共享**段预算——否则每次重试都重置计时，
                    // 「一段最长 60s」又变成「每笔每次重试各 50s」，U阅 照样先判死
                    segmentDeadlineMs = segmentDeadlineMs,
                    // 12-21：尾音打回进度透传（同音色重试链上不清零）
                    tailRetry = tailRetry,
                    bestTailPcm = bestTailPcm,
                    bestTailLevel = bestTailLevel,
                )
            }
        }

        if (retries > maxRetries) {
            // 兜底发音人(duihua/duihuaA/duihuaB)或音效(localSound)失败时记录错误日志
            // 括号1-4、narration 不在此列；记录日志后仍按用户配置的 restartOnMaxRetryMode 处理
            val curTag = config.speechInfo.tag
            val isFallbackOrSound = curTag in listOf("duihua", "duihuaA", "duihuaB")
                || curTag.startsWith("localSound")
            // 12-20（用户：「末尾一句灰字不合适，文案和颜色都不行，要用红字」）：
            // 兜底/音效标签耗尽时只发下面那条「兜底失败，本段已跳过」红字提示，
            // 不再同时发通用的「到达重试上限，跳过！」——否则一张兜底失败卡里
            // 既有「失败」丸又挂一条 WARN、卡外再一条红字，同一终局说三遍。
            // 其他标签（旁白/括号等）照旧只走通用提示，行为不变。
            if (!isFallbackOrSound) event(NormalEvent.RequestCountEnded(request), request)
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
                    // 12-08：这一档现在**是常态出口**（用户定案：原音色 2 次 → 兜底 1 次 →
                    // 空音频跳过），所以必须留一行可检索的日志。原来这档**零日志**：
                    // 用户只听到「这段没声」，日志页也看不出是「跳过」还是「成功」，
                    // 只能靠猜。带上标签名与原文缩略，日志页就能直接归到哪一段跳过。
                    logger.warn {
                        "max retries exceeded → 空音频占位（跳过本段）" +
                            ": tag=${config.speechInfo.tag}, text=${params.text.take(20)}"
                    }
                    val silentAudio = createSilentPcmAudio(maxSampleRate, durationMs = 100)
                    sink.trySendBlocking(ChannelPayload.Bytes(silentAudio))
                }
            }
            return
        }

        // 命中**不出卡**（沿用 11-22 用户定稿口径「备过的段不需要有动静」）：
        // 没有真实合成发生，就不该在日志页冒充一次「请求音频」。
        if (cachedBytes == null) {
            logger.debug { "start request: $retries, ${params}, ${config}" }
            if (!suppressRequestLog) event(NormalEvent.Request(request, retries), request)
        } else {
            logger.info { "utterance cache hit: ${params.text.take(20)}（${cachedBytes.size} B，不请求网络）" }
        }

        // 优先使用预取的流，避免重复请求；重试时 prefetchedStream=null 走正常请求路径
        // 请求段耗时单独计量：ByteArray型插件(豆包/千问)的下载发生在 requestInternal 内部，
        // 流式插件的下载发生在后续读流阶段，两段相加才是完整的真实耗时(获取成功日志)
        val reqStart = ActiveClock.now()
        // ⚠️ 具名传参：segmentDeadlineMs 在形参表里排在 playCallback 之后，
        // 按位置传会把它塞进 suspend lambda 的位置（类型不符）。
        // 12-12：记下本笔取流失败的原因（供下面 retry 判「内容类拒收」直接进兜底）。
        // 每笔一份局部量，fetcher 并发调 requestInternal 也不会串。
        var fetchFailure: Throwable? = null
        val stream = when {
            cachedBytes != null -> cachedBytes.inputStream()
            else -> prefetchedStream ?: requestInternal(
                request, segmentDeadlineMs = segmentDeadlineMs, playCallback = {
                    logger.debug { "send direct play callback..." }
                    sink.send(ChannelPayload.DirectPlayCallback(request, it))
                }, onFailure = { fetchFailure = it })
        }
        val requestCostMs = when {
            cachedBytes != null -> 0L
            prefetchedStream != null -> prefetchedCostMs
            else -> ActiveClock.now() - reqStart
        }

        // 12-12：内容类拒收（平台明确不念这段文本）直接切兜底——重发同一句必然再被拒。
        if (stream == null) return retry(forceStandby = isContentReject(fetchFailure))
        else if (stream is EmptyInputStream) return // direct play

        // 12-23：把真实网络流包一层，边消费边攒完整副本——读完（EOF）才允许落缓存。
        // 命中路径不用再攒（它本来就是从缓存来的）。
        val tee = if (cacheKey != null && cachedBytes == null) TeeInputStream(stream) else null
        val decodeStream: InputStream = tee ?: stream

        // 流处理（解码/读取）不在 requestInternal 的 withTimeout 范围内，
        // 网络流的 read() 可能无限阻塞导致既不成功也不失败、卡住无法重试。
        // 这里用超时保护，超时后关闭流打断阻塞 IO 并触发重试。
        //
        // 12-08（用户定案）：**这里只领剩余预算，不再另起一个完整时限**。
        // 旧写法是 `maxOf(请求超时 × 3, 30_000L)`——用户把请求超时设成 10s，这里仍被
        // 30s 下限顶住，设置形同虚设（真机 21 次卡死全走这条路径）；而且它与取流那段
        // **各自计时**，单次尝试实际能等到两倍时长。
        // 现在：一次尝试只有一个 deadline（见 attemptBudgetMs），取流先花掉的要从这里扣掉。
        // 用「真实流逝时间」而不是 requestCostMs 来扣：预取路径的 requestCostMs 是
        // 早先那一笔的耗时，不能代表本笔已经花掉多少。
        // ⚠️ 复核提问：这里留 1 秒下限，意味着极端情况下单次尝试会比 attemptBudgetMs
        // **多出最多 1 秒**，与「只认一个 deadline」略有出入。这是刻意的：
        // 预算已被前面的取流吃光时，给 1 秒让错误能正常抛出并被记成失败，
        // 而不是 0ms 超时把「预算耗尽」伪装成「立刻失败」（会丢真实原因）。
        // 若要严格相等，应改成 coerceAtLeast(1L)，但那会牺牲错误可读性。
        // ===== 12-09 修（用户实报「图二那个超时咋来的？也没失败吧」）=====
        // 上面那行旧写法 `penBudgetMs(...) - (now - reqStart)` **把取流耗时扣了两遍**：
        // penBudgetMs 在带段上下文时返回的就是 min(笔公式预算, 段 deadline − now)
        // ——已经是「从现在起还剩多少」，再减一次 (now − reqStart) 等于二次扣减。
        //
        // 真机实锤（04:48:23 → 04:48:37，段 34/100，53 字，预算 20000ms）：
        //   · 取流花掉 ~13s，处理 142.6 KB 用掉 ~1.1s，合计 14.1s → 已打出「获取成功」；
        //   · 但 attemptLeftMs 算成 (20000−13000) − 13000 = −6000 → 被 1s 下限夹成 1000ms，
        //     于是**音频已经拿到手的那笔**在 1 秒后被判超时（日志里成功与超时相隔 1.001s）；
        //   · 接着重试又撞上段 deadline 已尽 → 空音频占位，这一段被静音跳过。
        // 这就是「明明拿到了却报超时」的成因，与用户判断一致：根本没失败。
        //
        // 正解：两份预算各自算「从现在起还剩多少」再取小——
        //   笔公式预算 − 已花掉；段 deadline − now。谁先到算谁。
        // segmentDeadlineMs<=0（老调用方/单笔）时只看笔公式预算，与旧行为一致。
        val nowMs = ActiveClock.now()
        val usedMs = nowMs - reqStart
        val leftByFormula = attemptBudgetMs(request.text.length) - usedMs
        val leftBySegment =
            if (segmentDeadlineMs > 0) segmentDeadlineMs - nowMs else Long.MAX_VALUE
        // 12-09（用户令「得适当放宽」）：解码阶段的下限抬到 3 秒。
        // 原 1 秒下限会让「取流已经成功、音频已下载」的笔在 1 秒内被砍死
        //（真机 04:48:38：获取成功 142.6 KB 后 1.001 秒判超时，整段落成空音频）。
        // ⚠️ 实际生效值还要被外层 penBudgetMs 的剩余量夹住（见 DECODE_FLOOR_MS 注释），
        // 这里不额外抬高段预算，不变式（段 60 / 保险丝 65）不变。
        // ===== 12-10 自查修（Q2）=====
        // 这里原来无条件 coerceAtLeast(DECODE_FLOOR_MS=3s)。DECODE_FLOOR_MS 的本意是
        // 「取流已成功、音频已在手，别 1 秒内把它砍死」（见上方 04:48:38 案例），
        // 但它同时兜住了**链尾**：段剩余已耗尽时，第 2/3 次尝试仍各拿 3 秒，
        // 既几乎必然失败（3 秒合成不出一句 24 字），又把总时长顶出段预算。
        // 现在分两种情况：
        //   · 段预算还有富余（leftBySegment 明显为正）⇒ 照旧给 3 秒下限，保护已到手的音频；
        //   · 段预算已耗尽（leftBySegment <= 0）⇒ 只给 200ms 救援窗，
        //     与 penBudgetMs 段尾「200ms 救援窗」同一口径，不再白烧 3 秒。
        // leftByFormula 的下限保留（它是本笔自己的账，与段无关）。
        val tailWindowMs =
            if (segmentDeadlineMs > 0 && leftBySegment <= 0) 200L else DECODE_FLOOR_MS
        val attemptLeftMs = minOf(leftByFormula, leftBySegment).coerceAtLeast(tailWindowMs)
        val decodeStartMs = ActiveClock.now()
        val decodeFrozenAtStart = ActiveClock.frozenTotalMs()
        // ===== 12-10（用户实报第二起「假超时」：成功与超时相差 5ms，还白烧一次重试）=====
        // 真机指纹（01:38:57，段 81/94，12 字）：
        //   57.632 请求音频 → 57.650 获取成功 89.1 KB · 0.9s
        //   → 57.655 ERROR 超时：19.2s（预算 19s） ← 音频已经到手了
        //   → 57.657 开始第 1 次重试 → 57.658 又「获取成功」（1ms，纯属白烧）
        // 与 12-09 修过的第一起成因不同：那次是 leftByFormula 把取流耗时**扣了两遍**，
        // 走的是「取流」那条 withTimeout；这次音频已经完整解出、`processStream` 也已返回，
        // 却在返回之后才收到超时取消 —— 说明这个超时不是本段
        // 的计时器自然到期（12 字 / 19s 预算，实测 0.9s 就完事了），而是**迟到的取消信号**
        // 在成功之后才被投递给协程（协程已被取消时才走到 catch）。
        //
        // 修法：成功过就不再认这笔超时。加 succeeded 守卫：
        //   · 正常返回 ⇒ succeeded=true，后面任何迟到的超时取消一律丢弃，
        //     既不刷「超时」红行，也不进 retry()（否则同一句被重合成一次，且又刷新一条 SUCCESS）；
        //   · 真正超时（processStream 还没返回）⇒ succeeded 仍是 false，行为与原来完全一致。
        // 丢弃迟到取消时仍要关流：那块音频已经交给 sink，底层流不关会漏 fd。
        var succeeded = false
        val processResult = try {
            withActiveTimeout(attemptLeftMs) {
                streamProcessor.processStream(
                    // 12-23：用 tee 流（未命中缓存时非空），读完由下面落分笔缓存
                    ins = decodeStream,
                    request = request,
                    targetSampleRate = maxSampleRate,
                    callback = { pcm -> sink.trySendBlocking(ChannelPayload.Bytes(pcm.toByteArray())) },
                    requestCostMs = requestCostMs,
                ).also {
                    // ⚠️ 必须在 processStream **返回的瞬间**置位，不能放在 withTimeout 块外：
                    // 迟到的取消正是「块内活儿干完了、还没退出块」这一瞬投递的，
                    // withActiveTimeout 到点会取消本块，await 侧收到的是带 ActiveTimeoutSignal 的取消。
                    // 放到块外赋值，catch 里读到的永远是 false，守卫等于没写。
                    //
                    // 12-10 独立复核（Q2）：必须用 isOk，不能一律 true。

                    // processStream 返回的是 Result<Unit, StreamProcessorError>，`.also` 对
                    // **Err 结果也会执行**；若一律置 true，则「失败 Result 恰好撞上超时
                    // 到点」时会把真失败当成功吞掉（无错误行、不重试，整笔成哑段）。
                    // 只有 Ok 才算真成功，Err 仍走下面的 onFailure → retry()。
                    // ⚠️ 12-10 CI 红实锤：kotlin-result 2.0.1 里 `Result` 是 **value class**，
                    // `isOk` 是它的**成员属性**（字节码 `isOk-impl`），**不存在同名顶层扩展**——
                    // 写 `import ...result.isOk` 会 Unresolved reference 直接编译失败。
                    // 所以这里只用 `it.isOk`，不要补 import。
                    succeeded = it.isOk

                    // ===== 12-23：流读到 EOF 且解码成功 ⇒ 把这一笔的原始字节落缓存 =====
                    //
                    // 两道闸：① tee.ended（真读到 EOF，被掐断的半截不收）；② it.isOk（解码成功，
                    // 坏字节进了缓存下次命中就是「念一半断掉」）。任一不成立就不写。
                    // 写缓存失败只记日志，绝不影响本次播放（UtteranceAudioCache.put 内部已 runCatching）。
                    if (it.isOk && tee != null && cacheKey != null) {
                        val raw = tee.collectedOrNull()
                        if (raw != null) {
                            UtteranceAudioCache.put(cacheKey, raw)
                            logger.debug { "utterance cache write: ${request.text.take(20)}（${raw.size} B）" }
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            // 只有活跃超时才算超时；用户停止/翻页的取消原样上抛（见下方原注释）。
            if (!e.isActiveTimeout()) throw e
            if (succeeded) {
                // 音频已经交完，这条取消是迟到的：只清流，不记超时、不重试。
                runCatching { stream.close() }
                logger.warn {
                    "丢弃迟到的超时信号（本笔已成功，${ActiveClock.now() - decodeStartMs}ms）: " +
                        request.text.take(30)
                }
                return
            }
            runCatching { stream.close() }
            event(
                ErrorEvent.RequestTimeout(
                    request,
                    // 12-09 复核修：与取流那条同口径——用时与预算都只算**解码这一段**，
                    // 且预算填实际传给 withTimeout 的 attemptLeftMs。
                    // 旧版这里用时算整笔、预算算公式，两个数对不上：
                    // 段 deadline 将尽时会印出「用时 15.1s（预算 20s）」而实际只给了 1s。
                    elapsedMs = ActiveClock.now() - decodeStartMs,
                    budgetMs = attemptLeftMs,
                    // 12-10：整段总闸还剩多少（与上面「单次上限」是两个口径，见 ErrorEvent 注释）
                    segmentLeftMs =
                        if (segmentDeadlineMs > 0)
                            (segmentDeadlineMs - ActiveClock.now()).coerceAtLeast(0)
                        else 0,
                    frozenMs = ActiveClock.frozenTotalMs() - decodeFrozenAtStart,
                ),
                request,
            )
            return retry()
        }

        processResult.onFailure { e ->
            // ===== 12-21 尾音检测打回 =====
            // 与其它失败**分开处理**：这不是「没合成出来」，而是「合成出来的尾音被截断」。
            //  · 不消耗重试预算、不切备用音色：换嗓子不解决服务端截断，只会让音色漂移；
            //  · 同音色重合成，最多 cfg.tailCheckMaxRetry() 次；
            //  · 全程记录「尾音最好（末尾电平最低）」的那一次，打回用尽后发它，
            //    保证不会因为一直不合格而整段没声音。
            if (e is StreamProcessorError.TailAbrupt) {
                val tailPcm = e.pcm
                val tailLevel = e.tailLevelDb
                val keepPcm = if (tailLevel < bestTailLevel) tailPcm else bestTailPcm
                val keepLevel = if (tailLevel < bestTailLevel) tailLevel else bestTailLevel
                val maxTailRetry = context.cfg.tailCheckMaxRetry().coerceAtLeast(0)
                if (tailRetry < maxTailRetry) {
                    // ⚠️ 数字先格式化再插值：正文含 `%` 时对整串 format() 会抛异常
                    val lvl = "%.1f".format(tailLevel)
                    logger.warn {
                        "尾音打回：第 ${tailRetry + 1}/$maxTailRetry 次重合成（reason=${e.reason}, " +
                            "末尾电平=${lvl}dBFS）：${request.text.take(30)}"
                    }
                    event(
                        NormalEvent.TailRetry(
                            request,
                            attempt = tailRetry + 1,
                            maxAttempt = maxTailRetry,
                            reason = e.reason,
                            tailLevelDb = tailLevel,
                        ),
                        request,
                    )
                    // 本次的流已经读完/作废，递归前先关掉，避免漏 fd
                    runCatching { stream.close() }
                    return requestAndProcess(
                        sink, params, config, retries, maxRetries,
                        roleName = roleName, failoverFromTag = failoverFromTag,
                        bookName = bookName, chapterTitle = chapterTitle,
                        reqId = request.reqId,
                        paraIndex = paraIndex, paraTotal = paraTotal,
                        paraSeq = paraSeq, paraSeqTotal = paraSeqTotal,
                        eventGate = eventGate, segmentKey = segmentKey,
                        segmentDeadlineMs = segmentDeadlineMs,
                        tailRetry = tailRetry + 1,
                        bestTailPcm = keepPcm,
                        bestTailLevel = keepLevel,
                        // 尾音打回不重新落「请求音频」主行（同 reqId 一条卡只该有一个头）
                        suppressRequestLog = true,
                    )
                }
                // 打回用尽：优先发「尾音最好」的那次（没有可用 Pcm 时退回本次的）
                val fallbackPcm = keepPcm ?: tailPcm
                runCatching { stream.close() }
                if (fallbackPcm.isEmpty()) {
                    // 极端：一次都没拿到可发的音频，按普通失败走原逻辑
                    logger.error {
                        "尾音打回用尽且无可用音频（reason=${e.reason}）：${request.text.take(30)}"
                    }
                    return retry(forceStandby = false)
                }
                run {
                    val lvl = "%.1f".format(keepLevel)
                    logger.warn {
                        "尾音打回用尽（$maxTailRetry 次仍不合格，reason=${e.reason}, " +
                            "选用末尾电平=${lvl}dBFS 的那次）：${request.text.take(30)}"
                    }
                }
                event(
                    NormalEvent.TailGiveUp(
                        request,
                        maxAttempt = maxTailRetry,
                        tailLevelDb = keepLevel,
                    ),
                    request,
                )
                sink.trySendBlocking(ChannelPayload.Bytes(fallbackPcm))
                // 与正常成功路径同口径补一条「获取成功」：这一笔确实交付了可用音频，
                // 日志页不能因为「尾音不完美」就显示成失败。
                event(
                    NormalEvent.ReadAllFromStream(request, e.sourceSize, e.costMs),
                    request,
                )
                return
            }
            event(ErrorEvent.ResultProcessor(request, e), request)
            // 12-12（用户令「不能解决也得改善」）：读流阶段的失败也要分档——
            // 撞单飞锁「请等待当前请求完成」与内容类拒收都发生在**这里**，不在取流那条路。
            // 真机（12-12 08:43:51 / 08:44:06）实证：`getAudio 完成 69ms/249ms` 先返回成功，
            // 随后读流抛 `JsBridgeInputStream - error(请等待当前请求完成)` ⇒ 走到本行。
            // 只接取流那条路（stream == null）会漏掉这两笔，等于白改。
            val cause = when (e) {
                is StreamProcessorError.HandleError -> e.error
                is StreamProcessorError.AudioSource -> e.error
                is StreamProcessorError.AudioDecoding -> e.error
                // 尾音打回在上面已单独 return，理论上到不了这里；
                // 真到了（未来新增分支漏接）也按「解码类失败」走原重试，不静默丢段。
                is StreamProcessorError.TailAbrupt -> IllegalStateException("tail abrupt")
            }
            // 12-12 复核修（复核员点名，我自己核过）：读流失败这条分支原本**不关流**，
            // 而上面超时分支（790/797 行）都关了。正常情况下 retry() 会 removeEngine 顺带
            // 收拾，但本轮的 forceStandby 会**跳过退避**、零延迟直发兜底那笔——
            // 旧流的关闭窗口被整段省掉，兜底只有 1 次预算，撞上旧实例的忙标志就整段静音。
            // 这里补上关流（与超时分支同写法，runCatching 兜住已关闭/已异常的情况）。
            runCatching { stream.close() }
            return retry(forceStandby = isContentReject(cause))
        }
    }

    /**
     * 预取并发数（2026-11-13，任务书-UTTS预取并发数）：
     * 请求内分句后，N 个 fetcher 协程「领号」并发请求/解码，产物按序回填到播放通道。
     * 保序铁律：payload 只在下面的按序回填循环里进播放通道，fetcher 之间互不越位；
     * 前一句未回填完，后一句的成品也排队等着，绝不跳（a2866a5 教训）。
     *
     * 并发安全模型（12-11 订正：跨插件并发**并不**天然安全）：
     * - 同插件请求在 TtsPluginEngineV2.getAudio 的引擎级 mMutex 串行执行 JS——
     *   Rhino 单脚本引擎 + 每次调用独立桥接流/连接；
     * - 但 12-11 真机实锤：**不同插件**的请求并发建 WS 时，先建的那条 socket 会连上后
     *   onOpen 不触发、零字节，卡满 15s 读超时（旁白千问 + 对话猫箱，两批均中）。
     *   故对**非池化插件**统一在 produceSegments 按段序串行（见下 samePluginPrev 门）；
     *   只有 allowParallel 池化插件（每请求自建连接、无共享状态）才真并行。
     * - HTTP 流式插件（Fish 等 V1 getAudio 返回 BufferedInputStream）：下载消费在锁外，
     *   并发收益目标即此类（且须是池化/无共享态时才安全）。
     */
    private suspend fun produceSegments(
        channel: SendChannel<ChannelPayload>,
        params: SystemParams,
        list: List<TextSegment>,
        // 12-09 复核 r6：段预算从**请求入口**起算，而不是拆段完成后（见下方 deadline）
        requestStartMs: Long,
    ) {
        val concurrency = context.cfg.prefetchConcurrency().coerceIn(1, 8)
        // 11-13：并发数落日志——用户报障时从 system_tts.log 直接确认本次配置，
        // 不用再靠「请求时间戳重叠」反推（S4 实测：三路配 2 路时肉眼根本看不出来）
        logger.info { "produceSegments: concurrency=$concurrency, segments=${list.size}" }
        // ===== 12-09：整段一个 deadline（笔与笔共享，见 segmentBudgetMs 注释）=====
        // 字数取**整段总字数**：这样「笔数越多、上限越高」的旧结构问题被抹平，
        // 无论拆成几笔，UTTS 最长 60s 必回：段 deadline 用尽后的笔直接跳过、不再各给
        // 1 秒下限（12-09 复核修），所以不存在「笔数越多越越界」的问题。恒在 U阅 65s 之内。
        // ⚠️ 12-09 复核 r6：deadline 的起点是 **synthesize 请求入口**（requestStartMs），
        // 不是「拆段完成之后」。旧写法把 textProcess（朗读规则脚本 / AI 拆段 / BlockingIO）
        // 的全部耗时排除在预算之外 ⇒ 「规则或 AI 花了 30s + 首笔慢」时，UTTS 整段实际远超 60s，
        // U阅 65s 的「首回调」保险丝会先响（症状：整段跳句，日志是 TTS首回调超时）。
        // 现在拆段耗时也计入同一份预算，于是「一次 synthesize ≤ 60s」才真正成立。
        val preWorkMs = ActiveClock.now() - requestStartMs
        // 12-10：多笔段计算「给其余笔的预留」（单笔段不预留）。⚠️ 该预留只被 penBudgetMs
        // 从本笔预算里扣掉，但外层超时用的是「段剩余」，实际并未生效——详见
        // reserveForOtherPensMs 字段注释（如实标注，勿当生效机制读）。
        reserveForOtherPensMs = if (list.size > 1) {
            (list.size - 1) * attemptBudgetMs(list.maxOf { it.text.length })
        } else null
        val totalChars = list.sumOf { it.text.length }
        val segBudgetMs = segmentBudgetMs(list.size, totalChars, concurrency)
        val segmentDeadlineMs = requestStartMs + segBudgetMs
        logger.info {
            "segment deadline: pens=${list.size} totalChars=$totalChars " +
                "budget=${segBudgetMs}ms " +
                "preWork=${preWorkMs}ms left=${segmentDeadlineMs - ActiveClock.now()}ms"
        }
        // N=1：保持与旧「串行 for」完全一致的基线路径（验收第2条），直写播放通道
        if (concurrency <= 1 || list.size <= 1) {
            val sink = ChannelSink(channel)
            for ((index, segment) in list.withIndex()) {
                // 12-08：单段硬上限（见 segmentBudgetMs）。超时后 requestAndProcess
                // 连同它的重试/兜底一起被取消（Mutex.withLock 在取消时放锁），
                // 这里补一段空音频，调用方照常继续下一段。
                // 12-09：本笔可用 = min(笔公式预算, 段剩余)，不再各吃一份整段预算
                val budgetMs = penBudgetMs(segment.text.length, segmentDeadlineMs)
                // 12-09 复核：段 deadline 已经用完的笔**直接跳过**（不再发起请求，音频无从谈起），
                // 复用下面同一条空音频出口。penBudgetMs 只剩 200ms 救援窗，
                // 所以「段 ≤60s + 最多一笔 200ms」仍然远在 U阅 65s 之内。
                val exhausted =
                    segmentDeadlineMs > 0 && segmentDeadlineMs <= ActiveClock.now()
                // ===== 12-10（用户令「改 UTTS 让它真正会重试」）=====
                // 这里原来用 withTimeoutOrNull(budgetMs)，而 budgetMs = 本笔**单次尝试**预算。
                // 于是外层超时与内部单次尝试几乎同时到点 ⇒ **总是外层先赢**，
                // requestAndProcess 里的 retry()/兜底分支一次都执行不到就被整笔取消。
                // 真机实锤：全份日志 `standby triggered` 0 次、`retry: retries=` 0 次，
                // 设置页那套「最大重试 / 备用配置 / 超重试后处理」全是摆设。
                //
                // 外层该管的是**这一段的总时限**，不是单次尝试：
                //   · 有段上下文 ⇒ 用「段剩余」当外层上限（笔与笔、重试、兜底共享同一份）；
                //   · 无段上下文（单笔/旧调用方）⇒ 退回单笔预算，行为与改前一致。
                // 这样内部重试/兜底才有地方跑，而「一段最长 60s」仍由段 deadline 保证。
                val outerBudgetMs =
                    if (segmentDeadlineMs > 0)
                        (segmentDeadlineMs - ActiveClock.now()).coerceAtLeast(1L)
                    else budgetMs
                val finished = if (exhausted) null else withActiveTimeoutOrNull(outerBudgetMs) {
                    requestAndProcess(
                        sink, params.copy(text = segment.text), segment.tts,
                        roleName = segment.roleName,
                        bookName = segment.bookName,
                        chapterTitle = segment.chapterTitle,
                        paraIndex = segment.paraIndex,
                        paraTotal = segment.paraTotal,
                        paraSeq = segment.paraSeq,
                        paraSeqTotal = segment.paraSeqTotal,
                        segmentDeadlineMs = segmentDeadlineMs,
                    )
                    true
                }
                if (finished == null) {
                    logger.warn {
                        // 12-10：这里报**外层真实生效的上限**（段剩余/笔预算），
                        // 改前一直报 budgetMs，而改后外层用的是 outerBudgetMs，
                        // 报错数字与实际不符会把人带偏（用户报障时就看这一行）。
                        (if (exhausted) "segment budget 已用尽（0 预算，直接跳过）→ 空音频跳过"
                        else "笔总时限 ${outerBudgetMs}ms 用尽（含重试/兜底）→ 空音频跳过") +
                            "（para=${segment.paraIndex}, text=${segment.text.take(20)}）"
                    }
                    sink.trySendBlocking(
                        ChannelPayload.Bytes(createSilentPcmAudio(maxSampleRate, 100))
                    )
                }
                insertSegmentPause(channel, index, list.size)
                // 12-09：本笔到此结束（停顿已在上面插完，归入本笔，故起点不会偏）
                channel.trySendBlocking(ChannelPayload.SegmentEnd(index, segment.text))
            }
            return
        }

        // 领号通道：按序发 0,1,2…；fetcher 领到号才能处理对应段 → 并发上限=并发数
        val indexCh = Channel<Int>(capacity = concurrency)
        // 非池化插件并发门（11-13 立，12-11 放宽）：WS/攒发型插件的桥接流在 invoke 返回后
        // 仍由 JS 异步填充，插件内又用**全局** ws/callback/audioState（单连接、单状态）。
        // 11-13 只串「同一 pluginId」；12-11 真机发现**跨插件并发也同样炸**（见下），
        // 故放宽为「本批内所有非池化插件段彼此串行」，不再区分 pluginId。
        //
        // 池化插件（allowParallel=true，每请求自建连接、无共享状态）**不受本门约束**，
        // 仍真并行。判据与白名单见 DatabaseManager.MIGRATION_35_36。
        // ===== 12-11（真机实锤：跨插件并发建 WS 会卡死）=====
        // 把「同插件串行」放宽成「非池化插件一律串行（跨插件也串）」。
        // 现场（02:50:39 / 02:50:58 两批，并发=3）：旁白(千问)+对话(猫箱) 同一批发起的
        // 两笔**不同插件**请求并发建 WS 时，先建的那条 socket 连上后 onOpen 不触发、
        // 一个字节不发，卡满 15s 读超时才被宿主掐掉；重试（串行）1.2s 就成功。
        // 用户实测并发=1 整场零失败。千问/猫箱都不在 allowParallel 白名单
        //（见 DatabaseManager.MIGRATION_35_36）——各自单引擎实例 + 插件内全局
        // ws/callback/audioState，本就不耐并发；而主力 5 个池化插件（本悦读/纳米/
        // 百度/讯飞/火山）仍按 allowParallel 真并行，朗读主速不受影响。
        // 故：本批内所有非池化插件段按段序彼此串行（第 i 段等它之前最近一个非池化段
        //「消费完」再发），不再区分是否同一 pluginId —— 这正等价于「对非池化插件用并发=1」。
        val samePluginPrev = arrayOfNulls<Int>(list.size)
        run {
            var lastNonPoolable = -1
            list.forEachIndexed { i, seg ->
                val pluginSource = seg.tts.source as? PluginTtsSource ?: return@forEachIndexed
                // 池化插件并行是安全的（每请求自建连接、无共享状态），保持并行。
                // 12-11：判定走 DatabaseManager.isParallelSafePlugin（白名单常驻代码 ∪ DB 标记），
                // 不再只看 DB 的 allowParallel——那样重装/重导插件会把白名单抹掉、静默退化成串行。
                val parallelSafe = DatabaseManager.isParallelSafePlugin(
                    pluginSource.pluginId,
                    pluginSource.plugin?.allowParallel == true,
                )
                if (parallelSafe) return@forEachIndexed
                if (lastNonPoolable >= 0) samePluginPrev[i] = lastNonPoolable
                lastNonPoolable = i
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
                    // 非池化插件串行门：等前一个非池化段消费完再发请求
                    samePluginPrev[index]?.let { prev ->
                        runCatching { consumed[prev].await() }
                    }
                    val collector = PayloadCollector()
                    try {
                        // 12-08：单段硬上限（与串行路径同一条公式，见 segmentBudgetMs）
                        // 12-09：同上——笔预算与段 deadline 取 min
                        val budgetMs = penBudgetMs(segment.text.length, segmentDeadlineMs)
                        // 12-09：与串行路径同口径——段 deadline 已用尽的笔直接跳过
                        val exhausted =
                            segmentDeadlineMs > 0 &&
                                segmentDeadlineMs <= ActiveClock.now()
                        // 12-10：同串行路径——外层用「段剩余」，让内部重试/兜底跑得起来
                        val outerBudgetMs =
                            if (segmentDeadlineMs > 0)
                                (segmentDeadlineMs - ActiveClock.now())
                                    .coerceAtLeast(1L)
                            else budgetMs
                        val finished = if (exhausted) null else withActiveTimeoutOrNull(outerBudgetMs) {
                            requestAndProcess(
                                collector, params.copy(text = segment.text), segment.tts,
                                roleName = segment.roleName,
                                bookName = segment.bookName,
                                chapterTitle = segment.chapterTitle,
                                paraIndex = segment.paraIndex,
                                paraTotal = segment.paraTotal,
                                paraSeq = segment.paraSeq,
                                paraSeqTotal = segment.paraSeqTotal,
                                eventGate = eventGate,
                                segmentKey = index,
                                segmentDeadlineMs = segmentDeadlineMs,
                            )
                            true
                        }
                        if (finished == null) {
                            logger.warn {
                                (if (exhausted) "segment budget 已用尽（0 预算，直接跳过）→ 空音频跳过"
                                else "笔总时限 ${outerBudgetMs}ms 用尽（含重试/兜底）→ 空音频跳过") +
                                    "（para=${segment.paraIndex}, text=${segment.text.take(20)}）"
                            }
                            collector.trySendBlocking(
                                ChannelPayload.Bytes(createSilentPcmAudio(maxSampleRate, 100))
                            )
                        }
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
                // 11-16：本段事件按真实发生顺序放行（段内顺序不变，段间严格按段序）
                eventGate.flush(index)
                // 该段直接播放（EmptyInputStream 无 Bytes 产物）时信箱为空，停顿照插
                insertSegmentPause(channel, index, list.size)
                // 12-09：本笔到此结束（同串行路径，停顿归本笔）
                channel.send(ChannelPayload.SegmentEnd(index, list[index].text))
                // 通知非池化插件门：本段已消费完，可放行下一个非池化段
                consumed[index].complete(Unit)
            }
            // ===== 12-10 晚（用户实报「卡住后就停止播放，造成很大困扰」的写实成因）=====
            // join() 会**重抛** fetcher 里漏出来的异常（超时、插件报错），而它一抛，
            // 下面按序回填的 `for (box in boxes)` 收尾、以及给每一段发
            // ChannelPayload.SegmentEnd（U阅 点卡起读的笔位账本）全部跳空；
            // 异常一路到 executeSynthesis → 该笔 callback.error(-3)。
            // 真机 12-10 11:26:43 就是这样：一段卡的合成失败，把**整段**的落点记账一起丢了，
            // U阅 只能回 -3 判失败（"苏星若想了一下原主跟他相处…"段日志里 表=未命中 startMs=-1）。
            //
            // 改成 runCatching：异常仍按原样在**所有清理与断言都做完之后**抛出（语义不变，
            // 该失败还是失败），只是不再让一个失败的 fetcher 吞掉其它段已经正常完成的收尾。
            var pendingError: Throwable? = null
            fetchers.forEach { pendingError = runCatching { it.join() }.exceptionOrNull() ?: pendingError }
            pendingError = runCatching { feeder.join() }.exceptionOrNull() ?: pendingError
            pendingError?.let { throw it }
        } finally {
            // ⚠️ 顺序：先掐 worker（停止继续产生事件），再 flushAll 兜底。
            // 反过来的话 worker 可能在 flushAll 之后才把事件推进闸门，
            // 那段日志就永远滞留在缓冲里没人放行（丢行）。
            // 无论正常收尾、致命错误还是外部取消（onStop 破窗），都掐掉 fetcher 与发号。
            indexCh.close()
            fetcherScope.cancel()
            // 11-16：兜底——把还没放行的事件按段序全部吐出。
            // 正常路径下回填循环已把每段 flush 过一遍，这里只剩取消/异常时的残尾。
            // 12-04 减法复核揪出：删预热时这段兜底被连带删掉，取消时会静默丢日志尾部行。
            eventGate.flushAll()
        }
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
    ): Result<Unit, SynthesisError> = coroutineScope {
        if (mConfigs.isEmpty()) return@coroutineScope Err(SynthesisError.ConfigEmpty)
        // 12-09 复核 r6：段预算的计时起点——包含拆段（规则/AI）耗时，见 produceSegments
        val requestStartMs = ActiveClock.now()

        logger.debug { "onSynthesizeStart: sampleRate=${maxSampleRate}" }

        val channel =
            produce<ChannelPayload>(CoroutineName("Synthesis producer"), PROCUDE_CAPACITY) {
                textProcess(params, presetConfigId, paraIndex, paraTotal, batchSegments)
                    .onSuccess { list ->
                        // 11-17（修「发到死通道的假成功」，11-17 00:12:18–29 实锤）：
                        // textProcess 内含规则脚本/AI 调用的 BlockingIO，协程 cancel 打不断它；
                        // 真机路径：U阅 TTL 重建连接 → synthesize 协程被 cancel，但拆段 11s 里
                        // 的阻塞调用继续跑完 → 请求照发 → 发到已关闭的通道 → 引擎零回调零报错，
                        // 消费端早已不在 → 用户静默死等 3 分 41 秒（C1 看门狗盲区的那条路径）。
                        // 拆段恢复后第一步先验活性：已取消 = 通道消费端已不在，直接短路，
                        // 不发请求、不进假成功。纯守卫，正常路径零影响。
                        if (!isActive) {
                            logger.info {
                                "synthesis cancelled during textProcess — skip ${list.size} segment(s), no dead-channel request"
                            }
                            return@onSuccess
                        }
                        try {
                            produceSegments(channel, params, list, requestStartMs)
                        } catch (e: PayloadErrorException) {
                            // 分句阶段致命错误（如文本处理器报错）：作为合成错误交给消费端
                            channel.send(ChannelPayload.Error(e.err))
                        } finally {
                            // 12-10：段级预留只在本次 produceSegments 内有效，收尾必须清掉，
                            // 否则会漏到下一次 synthesize（单笔段被误留预算，白砍时间）
                            reserveForOtherPensMs = null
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

                    // 12-09：本笔结束 → 通知调用方（U阅 据此记每笔起点，供点卡起读 seek）
                    is ChannelPayload.SegmentEnd ->
                        callback.onSegmentBoundary(payload.index, payload.text)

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

    override val isSynthesizing: Boolean
        get() = mutex.isLocked


    /**
     * 12-08（用户定案）：**单次尝试的总时限**——「从发出请求到音频拿到手」是一个整体。
     *
     * 为什么不能拆成「取流时限 + 解码时限」两段：用户明确指出不存在「先回来一个音频头」
     * 这种可分割的中间态，音频就是一次性到手的；拆成两个 withTimeout 的实际后果是
     * **单次尝试最多能等到设置值的两倍**（设置写 10s，实际 20s），设置与行为对不上。
     * 现在一次尝试只认一个 deadline：取流与解码**共享**这份预算，谁先超谁触发重试。
     *
     * 取值 = max(设置值, 3s + 250ms/字)，上限 **50 秒**（12-09 复核抬升，理由见
     * ATTEMPT_BUDGET_CEIL_MS 的注释：30 秒封顶会让 180 字以上的长段照旧跳句）：
     *   · 设置值是普通段落的口径（默认 20s）；
     *   · 长句按字数自动放宽（1115 段实测 132 字 17 秒 ≈ 129ms/字），
     *     否则正常的长段会被判死、切兜底音色，用户听到的就是「念到一半音色变了」；
     *   · 50 秒上限保证真挂死也有出口，同时把「单段硬上限」压到 60 秒，
     *     落在 U阅 的 65 秒保险丝之内（见 TTSReadAloudService.externalInsuranceMs）。
     *     ⚠️ 12-09 复核订正：此处原写 30/35/40；现口径 单次 50 / 整段 60 / 保险丝 65。
     */
    private fun attemptBudgetMs(textLength: Int): Long =
        // 12-11：公式抽到 AttemptBudget（读流看门狗也要用它，否则两处口径分家——
        // 那条「源错误 read timeout 1500ms」就是因为它只锚设置值 20s 才落 1.5s 地板）。
        AttemptBudget.of(context.cfg.requestTimeout(), textLength)

    /**
     * 段预算 = **整段**的总时限（12-09 复核改：原先按「笔」各算一份）。
     *
     * ## 为什么必须按段而不是按笔
     * 一段会被朗读规则拆成 2~3 笔，笔是**串行**合成的（播放并发=1 时）。
     * 旧口径每笔各拿 attemptBudgetMs+5s=50s，于是最坏 2 笔 = 90s、3 笔 = 135s，
     * 而 U阅 的保险丝只有 50s ⇒ **U阅 必然先判死并整段跳过**（用户听到跳句）。
     * 这是结构性的：笔数越多，UTTS 的最坏耗时越高，U阅 的天花板却不动。
     *
     * ## 新口径
     * 公式不变（max(设置值, 3s + 250ms/字)），但字数取**整段总字数**、封顶抬到 60s，
     * 一个段只发一个 deadline，笔与笔共享它（见 penBudgetMs）。
     * 于是「整段最长 60s」恒定成立，U阅 65s 的保险丝永远在它之外。
     *
     * 代价：3 笔都很慢时，后面的笔会落成空音频占位（这段变静音），
     * 而不是像旧口径那样整段被 U阅 跳过。静音优于跳句——已经出过音频的笔照常播，
     * 被砍的只有「还没开始/没交完」的笔。
     *
     * ## 12-09 夜追加：按**轮数**折算（真机事故 18:40 段62）
     * 旧口径（只按整段字数算）有一个致命副作用：设置值 20s 会被整段预算直接吃掉，
     * 于是「第一笔挂满 20s」= 剩下的笔只剩 4s/0s。真机日志：
     *   budget=24250ms → 首笔超时 20000ms → 余笔「预算 4.1s」「0 预算直接跳过」
     *   → 整段空音频 → U阅 慢重试每 10s 再来一轮（红卡刷屏），一路到重启。
     * 段预算是**总闸**，不该被一笔独占。笔是并发跑的，最坏耗时的量级是
     * `ceil(笔数/并发) × 单次尝试上限`，所以段预算至少覆盖到这一层：
     *   segment = max(公式值, 设置值 × 轮数)，仍封顶 60s（U阅 65s 保险丝之外）。
     * 例（并发 3）：4 笔→2 轮→40s；5 笔→2 轮→40s；6 笔→2 轮（但公式值更大，取公式值）。
     * 单笔段轮数恒为 1 ⇒ 与旧口径完全一致（不放大）。
     * 最深一层还是「笔挂死」而不是「段预算小」，所以同批还修了两处：
     * 取消能打断锁内阻塞读（DefaultResultProcessor）、插件首帧看门狗（JsBridgeInputStream）。
     */
    private fun segmentBudgetMs(pens: Int, totalTextLength: Int, concurrency: Int): Long {
        val byFormula = maxOf(context.cfg.requestTimeout(), 3_000L + totalTextLength * 250L)
        // 并发 <=0 / 无笔的异常输入按 1 处理，绝不除零
        val workers = concurrency.coerceAtLeast(1)
        val count = pens.coerceAtLeast(1)
        val rounds = (count + workers - 1) / workers
        val byRounds = context.cfg.requestTimeout() * rounds
        // ===== 12-10（用户令「改 UTTS 让它真正会重试」）=====
        // 光按轮数还不够：一轮里最坏要跑**整条重试链**——
        //   原音色 1 次 + 重试 maxRetryTimes 次 + 兜底 1 次
        //（兜底只试 1 次，见 12-08 定案；重试次数见设置页「最大重试次数」）。
        // 若段预算只够「一笔一次」，链还没走完段就断了 —— 真机 12-09 段62
        // 全份日志里 `standby triggered` **0 次**，兜底一次都没轮到，设置页那些项是摆设。
        // 所以每轮的预算按「整条链的最坏次数」算：
        //   chainPerRound = 1 + maxRetryTimes + 1（兜底）
        // 再乘轮数；仍封顶 60s（U阅 65s 保险丝之外，两者必须同步，见常量注释）。
        // 代价：单笔段（pens=1）的预算会从 20s 抬到 min(60s, 20s×chain)，
        // 也就是「一段失败最多让用户等 60s」——这正是设置页请求超时文案
        // 「同段所有笔与重试、兜底合计封顶 60 秒」承诺的口径，现在才真正兑现。
        val chainPerRound = 1 + context.cfg.maxRetryTimes().coerceAtLeast(0) + 1
        val byChain = context.cfg.requestTimeout() * rounds * chainPerRound
        return maxOf(byFormula, byRounds, byChain).coerceAtMost(SEGMENT_BUDGET_CEIL_MS)
    }

    /**
     * 本笔可用预算 = min(笔的公式预算, 段剩余)。
     *
     * @param penTextLength 本笔字数（笔的公式预算，防止单笔吃掉整段）
     * @param segmentDeadlineMs 段级绝对 deadline（ActiveClock 基准，不含冻结时间）；
     *   <=0 表示调用方没给段上下文（旧调用方/单笔场景）→ 退回旧的按笔口径。
     *
     * 设计意图：段内第一笔若正常只花 1 秒，剩下的笔不该被迫挤在「整段 60s」里互相饿死——
     * 想用 min 让每笔仍享有自己的公式预算，段 deadline 只作总闸。
     * ⚠️ 12-10 核对（如实标注）：本函数返回值**只在 segmentDeadlineMs<=0 时**被两条调用路径
     * 当外层超时用；一旦有段上下文（>0），调用方 `outerBudgetMs` 用的是「段剩余」
     * （segmentDeadlineMs − now），既不用这里的 min，也不用 reserveForOtherPensMs 的预留。
     * 即：有段时真正约束一笔的是段 deadline，本函数的 min/预留并未生效。
     */
    private fun penBudgetMs(penTextLength: Int, segmentDeadlineMs: Long): Long {
        // ===== 12-10（用户令「改 UTTS 让它真正会重试」）=====
        // 本笔预算必须容得下**整条重试链**：原音色 1 次 + 重试 maxRetryTimes 次 + 兜底 1 次。
        // 否则「最大重试次数 / 备用配置使用条件」这些设置永远是摆设：
        // 单次尝试 20s 就把笔预算吃光，retry() 还没轮到就被外层判死。
        // 链内每次尝试仍各受 attemptBudgetMs（设置页「请求超时」）约束，不吃亏；
        // 这里只是把**笔的总时限**从「一次」放宽到「一条链」，总体仍被段上限 60s 兜住。
        val chainAttempts = 1 + context.cfg.maxRetryTimes().coerceAtLeast(0) + 1
        val byFormula = attemptBudgetMs(penTextLength) * chainAttempts
        if (segmentDeadlineMs <= 0) return byFormula
        val left = segmentDeadlineMs - ActiveClock.now()
        // ⚠️ 12-10 自查（乘链之后才出现的风险）：放宽到整条链后，段内**第一笔**理论上
        // 能一直重试到把整段 60s 吃光，后面几笔就没预算了（改前每笔封顶 20s，
        // 所以从没出现过这种饿死）。段内所有笔是并发的（concurrency 路）或串行的，
        // 无论哪种，单笔都不该独占整段：给它留出「后面的笔至少各有一份单次尝试预算」。
        // 只对**多笔段**生效；单笔段（pens=1）不预留，否则白白砍掉自己能用的时间。
        // ⚠️ 12-09 复核 r4：这里原来留 1 秒下限，等于「跨过段 deadline 的那一笔」仍能再跑 1s，
        // 把段上限顶到 60s+笔数×1s（4 笔就到 64s，逼近 U阅 65s）。
        // 但直接删掉下限又会把「缓存命中/极快引擎 <1s 能交」的段尾笔硬砍成静音。
        // 取折中：**200ms 救援窗**——足够缓存命中和极快引擎交音频，超时段尾最多 60.2s。
        val capped = minOf(byFormula, left.coerceAtLeast(200L))
        // 多笔段：从本笔预算里扣掉「其余笔预留」。⚠️ 仅影响本函数返回值（无段上下文时
        // 才用作外层超时）；有段上下文时外层用「段剩余」，此预留并未生效——见字段注释。
        val reserved = reserveForOtherPensMs ?: 0L
        return if (reserved > 0 && left > reserved)
            capped.coerceAtMost(left - reserved).coerceAtLeast(200L)
        else capped
    }

    /**
     * 12-10：为「段内其余笔」预留下的毫秒数（0/未设 = 不预留）。
     *
     * ⚠️ 12-10 核对（如实修正注释，勿再当生效机制读）：本字段的值确实在 [produceSegments]
     * 里算出、并被 [penBudgetMs] 从「本笔预算」里扣掉；但**真正设超时的地方没用那个
     * 扣过预留的值**——有段上下文（segmentDeadlineMs > 0）时，串行/并发两条路径的外层
     * `withTimeoutOrNull(outerBudgetMs)` 用的是**整段剩余**（segmentDeadlineMs − now），
     * 不是 penBudgetMs 的返回值。所以本「预留」在 deadline>0 的实际路径里**并未生效**，
     * 只影响 segmentDeadlineMs<=0（无段上下文的单笔/旧调用方）那条回落分支。
     * 实际后果可忽略：要「一笔吃光整段」得该笔把整条重试链跑满（上游全挂才会），
     * 那时整段本就是静音；正常一笔 1~2s 碰不到边界。（知情的代码卫生遗留，未接上。）
     *
     * 值＝`(笔数 - 1) × 单次尝试预算`；用字段而非形参：penBudgetMs 在两个调用点都要用，
     * 传参要穿 fetcher worker，改面更大；本类本来就是单段单实例串行使用。
     */
    private var reserveForOtherPensMs: Long? = null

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
    ): Result<Unit, SynthesisError> = mutex.withLock {
        logger.atTrace {
            message = "synthesize"
            payload = mapOf(
                "forceConfigId" to forceConfigId,
                "params" to params,
                "batchSize" to (batchSegments?.size ?: 0),
            )
        }

        initError?.let {
            return@withLock Err(it)
        }

        // ===== 12-26：bgm 收尾限时（队列头死锁根治的辅助闸三）=====
        // withMain = withContext(Dispatchers.Main)：主线程若被卡（ANR/死锁/冻结后的
        // 异常队列），这里会无限挂起——本协程在 mutex.withLock 圈内，锁不放，
        // 下一笔全部干等。12-26 真机的挂点其实在 executeSynthesis 的 produce 子协程
        //（由外层看门狗兜），但这条 withMain 同样是「无保护的收尾挂起面」，
        // 按活跃时钟给 3s 上限，超了就跳过 bgm 操作放行收尾（bgm 不响一小下，
        // 换整条链不死，值得）。
        withActiveTimeoutOrNull(BGM_TAIL_TIMEOUT_MS) { withMain { bgmPlayer.play() } }
        try {
            executeSynthesis(params, callback, forceConfigId, paraIndex, paraTotal, batchSegments)
        } finally {
            logger.debug { "synthesize done" }
            // NonCancellable 保证 cancel 后也执行 stop；再套活跃时钟 3s 上限，
            // 防主线程卡死把收尾拖死（那把 mutex 就永远放不出来了）。
            withContext(NonCancellable) {
                withActiveTimeoutOrNull(BGM_TAIL_TIMEOUT_MS) { withMain { bgmPlayer.stop() } }
            }
        }
    }

    override suspend fun init() = mutex.withLock {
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

        // 引擎实例池大小跟随预取并发数（2026-11-15，用户定稿：不新增设置项）。
        // 用 provider 而非取值：并发数原本就是 ValueProvider，用户改设置后无需重建合成器。
        CachedEngineManager.poolSizeProvider = { context.cfg.prefetchConcurrency() }

        // 12-23：分笔原始音频缓存初始化（幂等，只建一次目录）。
        // 放在引擎预热之前：它只是建目录/探可写性，几十微秒，不影响启动。
        UtteranceAudioCache.init(context.androidContext)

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
        isInitialized = false
        repo.destroy()
        ttsRequester.destroy()
        streamProcessor.destroy()
        bgmPlayer.destroy()
    }

    sealed interface ChannelPayload {
        data class Bytes(val data: ByteArray) : ChannelPayload

        /**
         * 12-09（U阅「点卡起读」）：本笔音频结束标记。
         *
         * 与 [Bytes] 走同一条通道、同一个保序循环——**顺序天然正确**，
         * 不需要额外排序。它不产生音频，只把「一笔到此为止」这个事实
         * 按序交给消费端（消费者据此算每笔起点的累计字节数）。
         *
         * 放在通道里而不是直接回调，是为了继承已有的「按序回填」保证：
         * 并发预取时产物乱序完成，只有回填循环里的顺序才是段序。
         */
        data class SegmentEnd(val index: Int, val text: String) : ChannelPayload

        data class DirectPlayCallback(
            val request: RequestPayload,
            val callback: ITtsRequester.ISyncPlayCallback,
        ) : ChannelPayload

        data class Error(val err: SynthesisError) : ChannelPayload
    }
}
