package com.github.jing332.tts.synthesizer

import android.util.Log
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * ===== 11-30 19:2x（用户 16:34 场报「播放卡 13 秒」「换声后旧缓存不回退」）=====
 * 预合成结果索引：**同书同章同段** 的每个子段用哪把声音、缓存键是什么。
 *
 * ## 为什么必须要有它
 * 播放请求到达 UTTS 后，必须先跑朗读规则（AI）拿到音色，才能算出缓存键、再去查缓存。
 * 而规则处理在 JS 宿主里是**串行**的：一条预热触发的姓名分析（真机 16:43:52.463 开始、
 * 9.6 秒）会把播放段的规则处理堵在队列里 —— 实测播放段 88：16:43:52.9 进服务、
 * 16:44:03.9 才轮到规则/合成，**11 秒**；而它的音频其实早在 16:43:21 就预热好了。
 *
 * 有了本索引，播放时**先查索引**：命中且缓存文件都在 ⇒ 直接按索引里的缓存键把 PCM
 * 吐给回调，**完全跳过规则与 AI**。这既不改任何分析结果（索引里存的就是当时分析出的
 * 音色），又消掉了「已备好却还要排队等分析」的停顿。
 *
 * ## 顺带解决的换声问题
 * 索引里记的是「当时那把声音」。未开「实时更新音频」时，换旁白后播放旧段会按索引
 * 命中旧声缓存、直接播旧声（U阅 侧 4a4edb13「回退旧音色缓存」在批量预热段上一直
 * 找不到文件，就是因为批量预热只写本 App 的 synth-cache、U阅 没有 .wav）。
 *
 * ## 存储
 * 与 synth-cache 同目录的 `prepared-index.jsonl`，一行一条：
 * `{"b":书名,"c":章名,"p":段号,"i":子段序,"sr":采样率,"k":缓存键}`
 * 只追加；超过 [MAX_LINES] 行时整体重写为「按 key 去重后的最新状态」。
 * 索引只是加速数据：文件坏了/键失效一律退回正常慢路径，绝不因此出错。
 */
object PreparedParaIndex {
    private const val TAG = "PreparedParaIndex"
    private const val FILE_NAME = "prepared-index.jsonl"
    private const val MAX_LINES = 20000

    /** 一条子段的缓存信息。 */
    data class Entry(
        val cacheKey: String,
        val sampleRate: Int,
        val subIndex: Int,
        val textHash: String,
    )

    /** 原始段落文本哈希（trim 后 MD5）：正文改过 / 同名书章时不能拿旧音频糊弄。 */
    fun textHash(text: String): String {
        if (text.isBlank()) return ""
        val digest = java.security.MessageDigest.getInstance("MD5")
            .digest(text.trim().toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) sb.append(String.format("%02x", b))
        return sb.toString()
    }

    private val map = ConcurrentHashMap<String, MutableList<Entry>>()
    private var dir: File? = null
    private var loaded = false
    private var lines = 0
    private val lock = Any()

    private fun keyOf(book: String, chapter: String, para: Int) = "$book\u0000$chapter\u0000$para"

    /** 由 [SynthesizedAudioCache.init] 调（同一目录）。 */
    fun init(cacheDir: File?) {
        if (cacheDir == null) return
        synchronized(lock) {
            dir = cacheDir
            loaded = false
            map.clear()
            lines = 0
        }
    }

    private fun ensureLoaded() {
        if (loaded || dir == null) return
        synchronized(lock) {
            if (loaded || dir == null) return
            loaded = true
            val f = File(dir, FILE_NAME)
            if (!f.exists()) return
            runCatching {
                f.forEachLine { line ->
                    if (line.isBlank()) return@forEachLine
                    runCatching {
                        val o = JSONObject(line)
                        val k = keyOf(o.getString("b"), o.getString("c"), o.getInt("p"))
                        val e = Entry(
                            o.getString("k"), o.optInt("sr", 24000), o.getInt("i"),
                            o.optString("h", ""),
                        )
                        map.getOrPut(k) { ArrayList() }.also { list ->
                            list.removeAll { it.subIndex == e.subIndex }
                            list.add(e)
                        }
                        lines++
                    }
                }
            }.onFailure { Log.w(TAG, "load failed: $it") }
            map.values.forEach { it.sortBy(Entry::subIndex) }
        }
    }

    /** 记录一个子段的成品。失败静默——索引只是加速数据。 */
    fun record(
        book: String, chapter: String, paraIndex: Int,
        subIndex: Int, cacheKey: String, sampleRate: Int, textHash: String = "",
    ) {
        if (book.isBlank() && chapter.isBlank()) return
        if (paraIndex < 0 || cacheKey.isBlank()) return
        initIfNeeded()
        if (dir == null) return
        ensureLoaded()
        val k = keyOf(book, chapter, paraIndex)
        synchronized(lock) {
            val list = map.getOrPut(k) { ArrayList() }
            list.removeAll { it.subIndex == subIndex }
            list.add(Entry(cacheKey, sampleRate, subIndex, textHash))
            list.sortBy(Entry::subIndex)
            lines++
            runCatching {
                File(dir, FILE_NAME).appendText(
                    JSONObject()
                        .put("b", book).put("c", chapter).put("p", paraIndex)
                        .put("i", subIndex).put("sr", sampleRate).put("k", cacheKey)
                        .put("h", textHash).toString() + "\n"
                )
            }
            if (lines > MAX_LINES) compactLocked()
        }
    }

    /** 查某段全部子段（按 subIndex 升序）。textHash 非空时只认哈希一致的条目。 */
    fun lookup(book: String, chapter: String, paraIndex: Int, textHash: String = ""): List<Entry> {
        if (book.isBlank() && chapter.isBlank()) return emptyList()
        initIfNeeded()
        if (dir == null) return emptyList()
        ensureLoaded()
        val all = map[keyOf(book, chapter, paraIndex)]?.toList() ?: return emptyList()
        if (textHash.isEmpty()) return all
        return all.filter { it.textHash.isEmpty() || it.textHash == textHash }
    }

    /** U阅 清空音频时同步清索引（缓存没了，索引留着只会白查）。 */
    fun clear() {
        synchronized(lock) {
            map.clear()
            lines = 0
            loaded = true
            runCatching { dir?.let { File(it, FILE_NAME).delete() } }
        }
    }

    private fun initIfNeeded() {
        if (dir == null) {
            SynthesizedAudioCache.cacheDirOrNull()?.let { init(it) }
        }
    }

    private fun compactLocked() {
        runCatching {
            val f = File(dir, FILE_NAME)
            val sb = StringBuilder()
            map.forEach { (key, list) ->
                val parts = key.split('\u0000')
                val b = parts.getOrElse(0) { "" }
                val c = parts.getOrElse(1) { "" }
                val p = parts.getOrNull(2)?.toIntOrNull() ?: return@forEach
                list.forEach { e ->
                    sb.append(
                        JSONObject().put("b", b).put("c", c).put("p", p)
                            .put("i", e.subIndex).put("sr", e.sampleRate).put("k", e.cacheKey)
                            .put("h", e.textHash).toString()
                    ).append('\n')
                }
            }
            f.writeText(sb.toString())
            lines = sb.lines().count { it.isNotBlank() }
        }.onFailure { Log.w(TAG, "compact failed: $it") }
    }
}
