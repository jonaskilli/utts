package com.github.jing332.tts_server_android.service.systts.help

import android.os.FileObserver
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import org.json.JSONObject
import java.io.File

/**
 * 朗读进度读取（11-14 新增）：U阅 侧 `ReadProgressFile` 写、本对象读。
 *
 * 【用途】UTTS 日志页需要两件 U阅 才知道的事：
 *  1. **正在朗读哪段**——日志按请求顺序排，而请求是预取提前发的，
 *     「最新一条」≠「正在念的那句」。U阅 在段落切换时把 (chapterIndex, segIndex)
 *     写进来，日志页据此把对应卡片定位出来。
 *  2. **本章总段数**——合成进度分母口径「从当前播放段到章末」需要它做起点。
 *
 * 【与合成位置的关系】预取可能跑到后一两章：播放停在第五章时合成可能在第七章。
 * 文件里只有播放组字段；合成位置 UTTS 自己知道（在合什么请求它自己发的），不在此文件。
 *
 * 【两条读通道（11-15 拆）】
 *  - [read]     播放活跃态：`playing=false` 或超时一律 null。给「正在朗读」高亮/跟随用，
 *               它们只在真的在念时才该有值。
 *  - [readRaw]  原样快照：不看 `playing`，只按文件新鲜度兜底。给吸顶区进度行用——
 *               用户 11-15 明确「停止朗读时，合成进度行照样显示」，
 *               若沿用 [read] 会把整行连同合成进度一起滤掉。
 *
 * 【性能】mtime/size 缓存，与 [ChapterOrderFile] 同思路；文件只有几十字节，
 * 但日志页 1000ms 轮询一次，缓存仍能省掉绝大多数实际读盘。两条通道共用同一份缓存。
 */
object ReadProgressReader {
    private const val TAG = "ReadProgressReader"
    // 与 U阅 EngineDataDir.baseDir() 同源：全局只有一条朗读规则 mingwuyan
    private const val BASE_DIR = "/storage/emulated/0/Download/chajian/mingwuyan"
    const val FILE_NAME = "readProgress.json"

    /** U阅 写入时的静默阈值：超时视为已停止朗读（防 U阅 被杀来不及写 playing=false） */
    const val STALE_MS = 15_000L

    /**
     * [readRaw] 的宽限期（11-15）：停止朗读后文件不再刷新，但仍要显示合成进度，
     * 所以不能套用 15 秒的播放阈值。给 30 分钟——足够覆盖「停下来看一眼再继续」，
     * 又不至于让 U阅 被杀一整晚后还有一行过期进度挂在吸顶区。
     */
    const val RAW_STALE_MS = 30 * 60 * 1000L

    data class Snapshot(
        val playing: Boolean,
        val book: String,
        val chapterTitle: String = "",
        val chapterIndex: Int,
        val segIndex: Int,
        val totalSegs: Int,
        val segText: String = "",
        val atMs: Long,
        // 12-09（点卡起读）：段内笔号（0-based，段首笔=0）。
        // U阅 播放中按旁挂表推算当前笔，随 readProgress.json 落盘。
        // 同段多笔时「正在朗读」只点亮这一张卡，不再整段全亮。
        // -1 = **文件里没有这个字段**（旧版 U阅）→ 调用方退回整段点亮的老口径；
        //  0 是**真实的首笔**，必须和"没有字段"分开，否则新版 U阅 念第 0 笔时
        //  会整段全亮、到第 2 笔才突然收窄，与「只点亮正在念的那张卡」自相矛盾。
        val subIndex: Int = -1,
        // 12-09（复核建议 ⑨）：本段**一共几笔**（U阅 从旁挂表取；-1 = 没给/表缺失）。
        // 同一张卡被再点一次"从这段开始读"，日志里同一段会出现**两轮**卡（旧轮在前），
        // 只按 `entryIdxList2[subIndex]` 取会点亮**旧轮**那张（正文一样，但不是正在念的）。
        // 有它就能 `takeLast(penCount)` 只认最后一轮，不必猜轮次。
        val penCount: Int = -1,
        // 合成前沿（U阅 合成循环每笔提交时刷新；预取跨章时与播放章不同）
        val synthChapterIndex: Int = -1,
        val synthSegIndex: Int = -1,
        val synthChapterTitle: String = "",
        val synthTotalSegs: Int = 0,
        /**
         * 11-22（用户令「跨章备的量得显示」）：从当前播放段往后，U阅 侧已备好的
         * **总段数**（跨章累加）。吸顶进度条「浅绿段 + 缓冲 N 段」的数据源。
         *
         * -1 = U阅 未上报该字段（旧版本 App）⇒ 渲染侧退回旧画法（只画本章已备比例，
         * 不显示缓冲段数），不显示假数据。
         *
         * 为什么不自己算：UTTS 只知道「合成前沿在第几章第几段」，算不出往后备了多少；
         * 而「还能连着听多少」正是这一行要回答的核心问题。U阅 合成循环天然有全部信息。
         */
        val bufferedAheadSegs: Int = -1,
        /**
         * 12-06（修「缓冲数偏大」那半边）：`bufferedAheadSegs` 是**按哪个播放段号**算出来的。
         *
         * 这个数本质是「账本段 − 当前段」的差值，而写入方在 IO 线程上跑：等它算完写盘时，
         * 播放往往又推进了 1~2 段，`segIndex` 已经是新值。旧实现只写差值不写段号，
         * 渲染侧拿「新段号 + 按旧段号算的差值」画 ⇒ 把差值套到更靠后的位置上 ⇒ **偏大**。
         *
         * ⚠️ **方向别搞反**：用户报的是**偏小**（1~3 段），那是另一个来源——「有段已成功
         * 但 U阅 账本还没记上」。旧代码两种效应同时存在、互相抵消。本字段治的是「偏大」
         * 那半边；「偏小」由 U阅 侧「刷新排在记账之后 + 补齐漏记账点」治。
         *
         * -1 = 旧版 U阅 没写这个字段 ⇒ 退回旧行为（照用，不做换算），不比改前更差。
         */
        val bufferedAheadAtSeg: Int = -1,
        /**
         * 12-07：`bufferedAheadSegs` 是**哪一章**算出来的。
         *
         * 段号是章内下标，换章后从 0 重数。只比段号会把「上一章第 99 段算出的 n」
         * 当成「本章第 0 段的 n」（切章瞬间会闪一个离谱大数）。故两章必须相等才采信。
         *
         * -1 = 旧版 U阅 没写 ⇒ 不做章校验，退回旧行为。
         */
        val bufferedAheadAtChapter: Int = -1,
        /**
         * 12-17（用户实报「清空日志、也没在朗读，顶部还显示书名章节和缓冲段数」）：
         * U阅 侧**暂停**标记。
         *
         * ## 为什么需要这一列
         * 12-15 之前「暂停」与「停止」在文件里写法相同（都只 `playing=false`、
         * 其余字段全保留），读方分不出来，只能拿 [RAW_STALE_MS]（30 分钟）硬兜：
         *   · 暂停 → 应该继续显示（用户 12-17「暂停保持」，备货还在跑、缓冲数在涨）；
         *   · 停止 → 应该立刻收掉。
         * 结果两种都挂在吸顶十几二十分钟，正是用户报的「不朗读还显示」。
         *
         * ## 三态判据（[readRaw] 的消费方按这个画）
         *   playing=true                → 朗读中，显示（绿点呼吸）
         *   playing=false && paused=true → 暂停，显示（静止灰点）
         *   playing=false && paused=false → 停止，**不显示**
         *
         * -1 = 旧版 U阅 没写这一列 ⇒ **退回旧行为**（只看 playing/宽限，不比改前更差）。
         * 用 Int 而不是 Boolean 正是为了保住这个「没有该列」的独立取值。
         */
        val paused: Int = -1,
    )

    /**
     * 12-15（用户实报「吸顶区的正在朗读状态会突然消失，下一段又出现」）：
     * **[readAtMs] 是这条缓存的年龄上限来源，不能省。**
     *
     * 旧判据只有「mtime + size 都没变 ⇒ 命中缓存」。真机反证：
     *   · U阅 写盘走 tmp+rename 原子写，JSON 大小几乎恒定——本机实测
     *     `segIndex 16→17` 两版都是 451 字节（segText 截 60 字、at 是定长 13 位、
     *     bufferedAhead 同位数），**size 完全一样**；
     *   · `/storage/emulated/0` 是 FUSE，lastModified 只有秒级粒度（且 rename 后的
     *     stat 可能取到同一秒）。段切换的 report 与紧接着的 touch/subIndex 写入
     *     落在同一秒里 ⇒ mtime 与 size 双双相同 ⇒ 读方**一直拿着上一段的快照**。
     * 后果有两个，正是用户报的两件事：
     *   ① 「正在朗读」高亮/吸顶绿点落后一段：快照里的 segIndex 还是上一段；
     *   ② 那个旧快照的 at 不再刷新，15 秒后 [read] 判过期返回 null ⇒ 吸顶状态
     *      整块消失；等到下一次写入跨过秒边界才重读、又恢复（"下一段又出现"）。
     *
     * 所以缓存只能用来吃掉「同一帧里的重复读」，不能当唯一真相：
     * 超过 [CACHE_MAX_AGE_MS] 一律真读盘。文件只有 ~450 字节，
     * 日志页 200ms 一次的读盘代价可忽略（11-15 之前还是 1s 轮询整文件）。
     */
    private data class Cache(
        val mtime: Long,
        val size: Long,
        val snap: Snapshot,
        val readAtMs: Long = 0L,
    )

    /** mtime/size 相同的缓存最多信这么久（毫秒）；超过即强制真读盘。见 [Cache] 注释。 */
    private const val CACHE_MAX_AGE_MS = 400L

    /**
     * 12-15：最近一次解析成功的快照（读侧容错兜底）。
     *
     * 读方（日志页）是 FileObserver 事件驱动，U阅 写盘与读盘可能贴在同一毫秒；
     * U阅 旧版用非原子 `writeText` 时，读方会撞上「已截断、还没写完」的窗口，
     * JSONObject 解析抛异常 ⇒ 本对象返回 null ⇒「正在朗读」高亮/跟随/复位键
     * 整块闪没——用户实报「仍会突然消失」的读侧根因之一。
     * U阅 侧已改 tmp+rename 原子写，这里再兜一层：**解析失败时沿用最近一次成功快照**。
     * 是否过期仍由 [read]/[readRaw] 的 atMs 判据决定，不会把停读后的旧值挂太久。
     */
    @Volatile
    private var lastGood: Snapshot? = null
    /** 12-15：解析失败日志的节流时间（损坏窗口里每次读都打一条会刷屏） */
    @Volatile
    private var lastFailLogAt: Long = 0L

    // 11-16 晚：跨线程可见（FileObserver 回调线程会写 null，读方在 IO 线程）
    @Volatile
    private var cached: Cache? = null

    // ===== 11-16 晚：文件变更事件（修「正在朗读高亮迟 1~2s」）=====
    // 时延构成：U阅 段切换 → 200ms 字幕循环写 readProgress.json → 本页（UTTS 日志页）
    // 1s 轮询读。轮询是第二级、也是最大头（0~1s，实测感知「迟个一两秒」）。
    // 现在盯文件变更：U阅 一写立即 tryEmit，消费方（TtsLogScreen 两个 produceState）
    // 收到事件马上重读，时延压到 ~0.2-0.4s；1s 轮询降级为兜底——个别机型
    // FUSE 可能不派 inotify 事件，兜底保证功能不失效。
    // ⚠️ 盯**目录**而不是文件：U阅 平时是读改写（writeText 同一路径截断重写），
    // 但 stopSubtitleSync 的 clear() 会**删文件**，下次朗读再新建——盯文件在
    // inode 更换后会静默失效；盯目录按文件名过滤，删/建/写三种都收得到。
    val changes: SharedFlow<Unit> get() = _changes
    private val _changes = MutableSharedFlow<Unit>(
        extraBufferCapacity = 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    private val observer: FileObserver by lazy {
        object : FileObserver(File(BASE_DIR), CLOSE_WRITE or DELETE or MOVED_TO or CREATE) {
            override fun onEvent(event: Int, path: String?) {
                if (path == FILE_NAME) {
                    cached = null // 事件线程清缓存：下次读必落盘，不吃旧 mtime
                    _changes.tryEmit(Unit)
                }
            }
        }
    }

    @Volatile
    private var watching = false
    private val watcherLock = Any()

    /** 首次读之前把观察器拉起来（read/readRaw 都会经过 rawSnapshot）。 */
    private fun ensureWatching() {
        if (watching) return
        synchronized(watcherLock) {
            if (watching) return
            observer.startWatching()
            watching = true
        }
    }

    /** 播放活跃态：读不到 / playing=false / 超时都返回 null。给「正在朗读」高亮与跟随用。 */
    fun read(): Snapshot? = rawSnapshot(allowFallback = true)?.takeIf {
        it.playing && System.currentTimeMillis() - it.atMs <= STALE_MS
    }

    /**
     * 原样快照（11-15 新增）：**不看 playing**，只按 [RAW_STALE_MS] 判断新鲜度。
     * 给吸顶区进度行用。
     *
     * ===== 12-17 改：明确「停止」时不再放行（用户实报「没在朗读还显示书章和缓冲段数」）=====
     *
     * ## 旧口径为什么漏
     * 11-15 的用户要求是「停止朗读时，合成进度行照样显示」，于是这里只看文件新鲜度。
     * 但 12-15 之后「暂停」与「停止」在文件里写法相同（都 `playing=false`、读数全留），
     * 读方只能靠 30 分钟宽限兜 ⇒ **点了停止也照样挂十几二十分钟**。
     *
     * ## 现口径（配合 U阅 `paused` 列）
     *   · `paused=1`（暂停）→ 放行，读数照显示（用户 12-17「暂停保持」）；
     *   · `paused=0`（停止）→ **返回 null**，吸顶进度行立刻收。
     *     此时书章不丢：U阅 停止时特意保留了 book/chapterTitle，而吸顶书章行
     *     走的是另一条数据链（日志 + 视野），与这里无关。
     *   · `paused=-1`（旧版 U阅 没这列）→ 退回旧行为（只看新鲜度），不比改前更差。
     *
     * 宽限仍留 [RAW_STALE_MS]：暂停态下 U阅 万一被杀、来不及写任何标记，
     * 最多挂 30 分钟后自然收，不会永久残留。
     */
    // 12-15 复核：readRaw 不吃 lastGood——它的宽限是 30 分钟，若文件长期解析不了
    //（0 字节/写入卡住）会把吸顶合成进度挂半小时旧值。read() 有 15 秒活跃门兜底，
    // 所以只有它用回退。
    fun readRaw(): Snapshot? = rawSnapshot(allowFallback = false)?.takeIf { s ->
        if (System.currentTimeMillis() - s.atMs > RAW_STALE_MS) return@takeIf false
        // 12-17：明确停止（paused=0 且有 at）⇒ 不再放行。旧版（-1）不受影响。
        if (s.paused == 0 && !s.playing) return@takeIf false
        true
    }

    /** 纯解析 + mtime/size 缓存，不做任何语义过滤。 */
    private fun rawSnapshot(allowFallback: Boolean = true): Snapshot? {
        ensureWatching()
        val f = dataFile()
        if (!f.exists()) {
            // 文件确实没了（清空/卸载）：不要把 lastGood 当现状挂出去
            lastGood = null
            return null
        }
        val mtime = f.lastModified()
        val size = f.length()
        cached?.let { c ->
            val fresh = SystemClock.elapsedRealtime() - c.readAtMs < CACHE_MAX_AGE_MS
            if (fresh && c.mtime == mtime && c.size == size) return c.snap
        }
        return try {
            val obj = JSONObject(f.readText())
            val snap = Snapshot(
                playing = obj.optBoolean("playing", false),
                book = obj.optString("book"),
                chapterTitle = obj.optString("chapterTitle"),
                chapterIndex = obj.optInt("chapterIndex", -1),
                segIndex = obj.optInt("segIndex", -1),
                totalSegs = obj.optInt("totalSegs", 0),
                segText = obj.optString("segText"),
                subIndex = obj.optInt("subIndex", -1),  // 缺字段=-1（旧版 U阅），与真实首笔 0 区分
                penCount = obj.optInt("penCount", -1),
                atMs = obj.optLong("at", 0L),
                synthChapterIndex = obj.optInt("synthChapterIndex", -1),
                synthSegIndex = obj.optInt("synthSegIndex", -1),
                synthChapterTitle = obj.optString("synthChapterTitle"),
                synthTotalSegs = obj.optInt("synthTotalSegs", 0),
                bufferedAheadSegs = obj.optInt("bufferedAheadSegs", -1),
                bufferedAheadAtSeg = obj.optInt("bufferedAheadAtSeg", -1),
                bufferedAheadAtChapter = obj.optInt("bufferedAheadAtChapter", -1),
                // 12-17：U阅 是否处于暂停。缺列（旧版）= -1，与明确的 false(0) 分开，
                // 否则新版一停读就会被当成「老版本」而继续挂 30 分钟宽限。
                paused = if (obj.has("paused")) {
                    if (obj.optBoolean("paused", false)) 1 else 0
                } else -1,
            )
            cached = Cache(mtime, size, snap, SystemClock.elapsedRealtime())
            lastGood = snap
            snap
        } catch (e: Exception) {
            // 12-15：解析失败多半是撞上写盘窗口（旧版 U阅 非原子写）。
            // 返回上一次成功快照而不是 null，避免「正在朗读」整块闪没；
            // 是否过期仍由 read() 的 atMs 判据决定（上限 15 秒），不会长期挂着旧值。
            // readRaw 不走回退（见其注释）。
            val now = System.currentTimeMillis()
            if (now - lastFailLogAt > 5_000L) {
                lastFailLogAt = now
                Log.w(TAG, "readProgress failed: ${e.message}")
            }
            if (allowFallback) lastGood else null
        }
    }

    private fun dataFile(): File = File(BASE_DIR, FILE_NAME)
}
