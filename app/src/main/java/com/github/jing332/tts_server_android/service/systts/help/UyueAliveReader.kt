package com.github.jing332.tts_server_android.service.systts.help

import android.util.Log
import org.json.JSONObject
import java.io.File

/**
 * U阅 **存活心跳**读取（12-11 新增）：U阅 的 `ReadCommandWatcher` 写、本对象读。
 *
 * ## 它解决什么
 * 日志页请求卡上的键该画哪一种，取决于「点击之后 U阅 到底能不能从本段起读」：
 *   · 能  → ▶（单击 = 从本段起读，长按 = 试听本段）
 *   · 不能 → 不画 ▶（做不到就不给这个键，用户 12-11 定）
 *
 * 在此之前 UTTS 只有 `readProgress.json` 的**朗读心跳**可用，而它只证明「刚才在读」：
 * U阅 开着书但没在念、或念到一半暂停，都同样没有它 ⇒ 拿它当判据会把「没在读、
 * 正想从日志页起读」这个主用途打成试听（用户 12-11 实报「杀了 U阅 重启 UTTS，
 * 键还是播放键」的对照面）。用户定：加联动，要准。
 *
 * ## 判「能读」的完整条件（两截，缺一不可）
 *  1. **U阅 进程活着**：心跳文件在 [ALIVE_STALE_MS] 内刷新过。
 *     进程被杀 / 被系统冻结时心跳自然停 ⇒ 命令写进去也没人接、更没人出声。
 *  2. **书对得上**：U阅 的红线是「命令书 ≠ 当前书就整条丢弃」（`handleCommandFile`）。
 *     心跳里带 `book` = `ReadBook.book?.name`。它是**当前打开的书**，与是否在播放无关：
 *     阅读页开着就一直有值，暂停/没念也都是它；只有停在书架（从没打开过书）时为空串，
 *     那种情况下 U阅 会按书名从书架装载再起读 ⇒ 空串也算能读。
 *
 * ## 为什么写「打开的书」而不是「正在读的书」
 * 用户 12-11：「有时候我在看书，不一定一直在读书；有时在播放，也可能暂停」——
 * 这些状态下 `ReadBook.book` 都不变。拿播放状态当判据会误伤暂停态。
 *
 * ## 参数
 * U阅 每 10 秒写一次，本侧判 [ALIVE_STALE_MS] = 25 秒（**只容 1 次丢失**，见该常量注释）。
 * 写盘量约 8.6k 次/天、100 字节级，是朗读时 `readProgress`（200ms 一写）的 1/50。
 *
 * ## 旧版 U阅 兼容
 * 没有该文件（旧包）⇒ 判据恒 false ⇒ 不画 ▶。**这是刻意的**：宁可少一个键，
 * 也不给一个点了没反应的键。旧包要用点卡起读就先升级 U阅。
 */
object UyueAliveReader {
    private const val TAG = "UyueAliveReader"

    /**
     * 12-11 复核修（rev-scope）：目录**跟着当前启用规则走**，不再写死 mingwuyan。
     * 原写法与 `ReadProgressReader` 一样硬编码 `.../chajian/mingwuyan`，而 U阅 写侧走
     * `EngineDataDir.baseDir()`（内置插件引擎时是 `mingwuyanZ`）⇒ 两处异源、永远读不到。
     * 现两侧各按自己的「当前目录」取：UTTS = 启用规则目录，U阅 = 引擎目录（并两边都写）。
     * ⚠️ 残留：启用「Fish 按书配音」支线规则（fish_book_cast）时两边仍不同源 ⇒ 读不到
     * ⇒ 不画 ▶（安全方向）。与 readProgress 是同一类历史口径问题，不属本次引入。
     */
    private val baseDir: String get() = com.github.jing332.database.entities.systts.SpeechRuleIds.DATA_DIR
    const val FILE_NAME = "uyueAlive.json"

    /**
     * 心跳判活阈值：U阅 10s 一写。
     * 25s 实际**只容 1 次丢失**（漏一次 = 20s 空档仍判活；漏两次 = 30s > 25s 已判死）。
     * 12-11 复核修（rev-scope）：原注释写「容两次丢失」，与数值不自洽，已改。
     */
    const val ALIVE_STALE_MS = 25_000L

    data class Alive(
        /** U阅 当前**打开**的书（空串 = 停在书架，从没打开过任何书） */
        val book: String,
        val atMs: Long,
        /**
         * U阅 当前引擎目录名（`mingwuyan` / `mingwuyanZ`）。
         *
         * 为什么必须有：命令文件只有**该引擎目录**那一份会被 U阅 的观察者消费，
         * 而心跳两个目录都有。若不做这一列比较，UTTS 可能读到「另一引擎目录」的心跳、
         * 判成能读，实际命令却落进没人盯的目录 ⇒ 又变成"点了没反应"。
         * 空串 = 旧版 U阅 没这个字段 ⇒ 退回只看「活着 + 书名」。
         */
        val engine: String = "",
    )

    private data class Cache(val mtime: Long, val size: Long, val alive: Alive?)

    @Volatile
    private var cached: Cache? = null

    /**
     * 读取存活心跳；文件不存在 / 过期 / 解析失败一律 null。
     *
     * ⚠️ 走外部存储（`/storage/emulated/0`，FUSE 转发）：**绝不能在主线程调用**，
     * 见 ReadProgressReader 的 stall.log 教训（一次 stat 能卡几秒）。
     * mtime/size 缓存让重复调用基本不落盘。
     */
    fun read(): Alive? {
        val f = File(baseDir, FILE_NAME)
        if (!f.exists()) {
            cached = Cache(0L, 0L, null)
            return null
        }
        val mtime = f.lastModified()
        val size = f.length()
        cached?.let { c -> if (c.mtime == mtime && c.size == size) return c.alive }
        return try {
            val obj = JSONObject(f.readText())
            val alive = Alive(
                book = obj.optString("book"),
                atMs = obj.optLong("ts", 0L),
                engine = obj.optString("engine"),
            )
            cached = Cache(mtime, size, alive)
            alive
        } catch (e: Exception) {
            Log.w(TAG, "uyueAlive failed: ${e.message}")
            null
        }
    }

    /** 心跳是否新鲜（U阅 进程活着）。 */
    fun isAlive(): Boolean {
        val a = read() ?: return false
        return isFresh(a)
    }

    /** 这份快照是否还在判活窗口内（不读盘，纯内存判）。 */
    fun isFresh(snap: Alive): Boolean =
        System.currentTimeMillis() - snap.atMs <= ALIVE_STALE_MS

    /**
     * 「从本段起读」能不能真的生效——日志页画不画 ▶ 就看这一条。
     *
     * @param book 卡片所属书名（日志行的 bookName，与 U阅 命令校验用同一个字符串）
     */
    fun canReadFrom(book: String): Boolean = canReadFromSnapshot(read(), book)

    /**
     * 同上，但用**调用方持有的快照**做判据，不读盘。
     *
     * 日志页对**每一行**都要问一次「这行的书能不能起读」，若每次都 `read()`，
     * 每次都要 stat 外部存储文件（FUSE，4~7ms/次）——上千行 × N 帧必卡主线程。
     * 所以宿主用 IO 线程每 3s 取一次快照（见 TtsLogScreen 里那个 `produceState`
     * 循环 + `uyueAliveSnap`），渲染侧只比对这一份内存结果。
     *
     * @param snap 最近一轮 [read] 的结果；null = 文件不存在/解析失败/从未取到
     */
    fun canReadFromSnapshot(snap: Alive?, book: String): Boolean {
        if (book.isBlank()) return false
        if (snap == null) return false
        if (!isFresh(snap)) return false
        // 引擎目录必须对得上：命令文件只有 U阅 当前引擎目录那份会被消费（见 Alive.engine）。
        // 空串 = 旧版 U阅（心跳里没这一列）⇒ 不做这层校验，退回只看书。
        if (snap.engine.isNotBlank() && snap.engine != currentEngineDirName()) return false
        // 空串 = U阅 停在书架（没打开过书）⇒ 它会按书名装载，算能读
        return snap.book.isBlank() || snap.book == book
    }

    /** UTTS 侧「本机当前规则目录」的名字，用来和 U阅 心跳里的 engine 比。 */
    private fun currentEngineDirName(): String = File(baseDir).name
}