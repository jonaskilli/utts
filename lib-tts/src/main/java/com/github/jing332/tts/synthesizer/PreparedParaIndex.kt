package com.github.jing332.tts.synthesizer

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * 11-30（本版）：书/章/段 → **整段一次性发布**的子句缓存组。
 *
 * 只做加速，不承担正确性：任何一环不满足（组不完整、原段落哈希不符、缓存文件缺失）
 * 播放侧一律回退原来的「规则 → 合成 → 缓存」慢路径，绝不猜。
 *
 * ## 为什么「新一代替换」而不是「新一代开始就作废旧组」（刻意选择，别改回去）
 * 曾考虑在每批预热开跑时先作废该段的旧组，以防「新组不完整 ⇒ 旧组仍命中」。
 * 但预热批次被取消/让路是常态（16:34 场 163 次），一旦作废就等于把本来可用的
 * 旧组永久打没，播放立刻退回慢路径——正好弄坏本功能要治的病。
 * 现在：旧组保留到新组**完整**发布为止；命中只用「子句齐全 + 原段落哈希一致」的组。
 * 未开「实时更新音频」时用户要的就是旧声音继续播，命中旧组与之一致；
 * 开着该开关时 U阅 不传 prefer_prepared_audio，根本走不到这条快路径。
 *
 * ⚠️ 措辞如实：这里**不是**事务性存储。追加写在进程被杀时可能留下半行，读取端
 * 解析失败即跳过该行；压缩重写走临时文件 + rename，避免写一半把整份索引截断。
 * 索引丢了只损失加速，不影响出声。
 */
object PreparedParaIndex {
    private const val TAG = "PreparedParaIndex"
    private const val FILE_NAME = "prepared-index.jsonl"
    private const val MAX_LINES = 20000

    data class Entry(val cacheKey: String, val sampleRate: Int, val subIndex: Int, val textHash: String)
    private data class Group(val textHash: String, val entries: List<Entry>)

    /**
     * ===== 11-30 23:5x（用户令「换旁白后旧缓存继续播」）=====
     * 原来 `b/c/p` 只存**一组**，换声后新音色预热成功就整组覆盖 ⇒ 旧声组的索引没了，
     * 即使旧 `.pcm` 还在缓存里也再没人找得到它（U阅 侧`旧音色缓存命中` 实测 0 次）。
     * 现在同一个 `b/c/p` 存一个**列表**：不同音色（不同首条 cacheKey）各占一组，
     * 每次发布只替换「音色相同」的那一组。查询方按「新→旧」试，能用哪组用哪组。
     */
    private val groups = ConcurrentHashMap<String, MutableList<Group>>()
    private val lock = Any()
    private var dir: File? = null
    private var loaded = false
    private var lines = 0

    private fun keyOf(book: String, chapter: String, para: Int) = "$book\u0000$chapter\u0000$para"

    fun textHash(text: String): String {
        if (text.isBlank()) return ""
        val digest = MessageDigest.getInstance("MD5").digest(text.trim().toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun init(cacheDir: File?) {
        if (cacheDir == null) return
        synchronized(lock) {
            dir = cacheDir
            loaded = false
            groups.clear()
            lines = 0
        }
    }

    private fun ensureLoadedLocked() {
        if (loaded || dir == null) return
        loaded = true
        val file = File(dir, FILE_NAME)
        if (!file.exists()) return
        runCatching {
            file.forEachLine { line ->
                if (line.isBlank()) return@forEachLine
                runCatching {
                    val o = JSONObject(line)
                    val b = o.getString("b")
                    val c = o.getString("c")
                    val p = o.getInt("p")
                    val hash = o.getString("h")
                    val arr = o.getJSONArray("entries")
                    val entries = buildList {
                        for (i in 0 until arr.length()) {
                            val e = arr.getJSONObject(i)
                            add(Entry(e.getString("k"), e.getInt("sr"), e.getInt("i"), hash))
                        }
                    }.sortedBy(Entry::subIndex)
                    if (entries.isNotEmpty() && entries.indices.all { entries[it].subIndex == it }) {
                        // 11-30 23:5x：同一 b/c/p 可有多组（不同音色各一行）。按文件顺序读入，
                        // 后读到的放到队首 ⇒ 与「新→旧」一致；同音色只留最新一条。
                        val _list = groups.getOrPut(keyOf(b, c, p)) {
                            java.util.Collections.synchronizedList(ArrayList())
                        }
                        synchronized(_list) {
                            val _newKey = entries.firstOrNull()?.cacheKey
                            val _same = _list.indexOfFirst { g ->
                                g.textHash == hash && g.entries.firstOrNull()?.cacheKey == _newKey
                            }
                            if (_same >= 0) _list[_same] = Group(hash, entries.toList())
                            else _list.add(0, Group(hash, entries.toList()))
                        }
                    }
                    lines++
                }
            }
        }.onFailure { Log.w(TAG, "load failed: $it") }
    }

    /** Publish a whole paragraph generation at once. Incomplete groups are rejected, never merged. */
    fun replaceGroup(book: String, chapter: String, paraIndex: Int, textHash: String, entries: List<Entry>) {
        if ((book.isBlank() && chapter.isBlank()) || paraIndex < 0 || textHash.isBlank()) return
        val sorted = entries.sortedBy(Entry::subIndex)
        if (sorted.isEmpty() || sorted.indices.any { sorted[it].subIndex != it } || sorted.any { it.textHash != textHash }) return
        synchronized(lock) {
            val cacheDir = dir ?: SynthesizedAudioCache.cacheDirOrNull()?.also { dir = it } ?: return
            ensureLoadedLocked()
            val row = runCatching {
                val arr = JSONArray()
                sorted.forEach { e ->
                    arr.put(JSONObject().put("k", e.cacheKey).put("sr", e.sampleRate).put("i", e.subIndex))
                }
                JSONObject().put("b", book).put("c", chapter).put("p", paraIndex)
                    .put("h", textHash).put("entries", arr).toString()
            }.getOrNull() ?: return
            runCatching { File(cacheDir, FILE_NAME).appendText(row + "\n") }
                .onFailure { Log.w(TAG, "append failed: $it") }
                .onSuccess {
                    val list = groups.getOrPut(keyOf(book, chapter, paraIndex)) {
                        java.util.Collections.synchronizedList(ArrayList())
                    }
                    // 音色身份 = 首条 cacheKey（cacheKey 里含 voice/locale/speed/sr）。
                    // 同音色 ⇒ 替换（正文没变就只是重备一次）；不同音色 ⇒ 新增到队首。
                    val sameVoice = list.indexOfFirst { g ->
                        g.textHash == textHash && g.entries.firstOrNull()?.cacheKey == sorted.first().cacheKey
                    }
                    if (sameVoice >= 0) {
                        list[sameVoice] = Group(textHash, sorted.toList())
                    } else {
                        list.add(0, Group(textHash, sorted.toList()))
                    }
                    lines++
                    if (lines > MAX_LINES) compactLocked()
                }
        }
    }

    fun lookup(book: String, chapter: String, paraIndex: Int, textHash: String): List<Entry> {
        if ((book.isBlank() && chapter.isBlank()) || textHash.isBlank()) return emptyList()
        synchronized(lock) {
            if (dir == null) dir = SynthesizedAudioCache.cacheDirOrNull()
            if (dir == null) return emptyList()
            ensureLoadedLocked()
            val list = groups[keyOf(book, chapter, paraIndex)] ?: return emptyList()
            val candidates = synchronized(list) { list.toList() }
                .filter { it.textHash == textHash }
            return candidates.firstOrNull()?.entries?.toList() ?: emptyList()
        }
    }

    /**
     * 同一段落的**全部**可用组（按新→旧）。旧音色回退用：
     * 播放侧逐组试「整组缓存文件是否都在」，第一组能用就用它。
     * 只用 `textHash` 相同的组，正文改过一律不认。
     */
    fun lookupAllGroups(
        book: String, chapter: String, paraIndex: Int, textHash: String,
    ): List<List<Entry>> {
        if ((book.isBlank() && chapter.isBlank()) || textHash.isBlank()) return emptyList()
        synchronized(lock) {
            if (dir == null) dir = SynthesizedAudioCache.cacheDirOrNull()
            if (dir == null) return emptyList()
            ensureLoadedLocked()
            val list = groups[keyOf(book, chapter, paraIndex)] ?: return emptyList()
            val candidates = synchronized(list) { list.toList() }
            return candidates.filter { it.textHash == textHash }.map { it.entries.toList() }
        }
    }

    fun clear() {
        synchronized(lock) {
            groups.clear()
            lines = 0
            loaded = true
            runCatching { dir?.let { File(it, FILE_NAME).delete() } }
        }
    }

    private fun compactLocked() {
        runCatching {
            val out = StringBuilder()
            groups.forEach { (key, list) ->
                val parts = key.split('\u0000')
                if (parts.size != 3) return@forEach
                // 11-30 23:5x：一个 b/c/p 下可能有多个音色组 ⇒ 每组各写一行
                val snapshot = synchronized(list) { list.toList() }
                snapshot.forEach { group ->
                    val arr = JSONArray()
                    group.entries.forEach { e ->
                        arr.put(JSONObject().put("k", e.cacheKey).put("sr", e.sampleRate).put("i", e.subIndex))
                    }
                    out.append(
                        JSONObject().put("b", parts[0]).put("c", parts[1]).put("p", parts[2].toInt())
                            .put("h", group.textHash).put("entries", arr).toString()
                    ).append('\n')
                }
            }
            val target = File(dir, FILE_NAME)
            val tmp = File(dir, "$FILE_NAME.tmp")
            tmp.writeText(out.toString())
            // 先写临时文件再 rename：中途被杀最多丢这次的压缩结果，不会截断成空/半份索引。
            // rename 失败时**不**回退成直接覆写（那会在写一半时被截断）——
            // 宁可这次不压缩、保留旧文件，下次再试；索引落后只会多写几行，不影响正确性。
            if (tmp.renameTo(target)) {
                lines = groups.values.sumOf { it.size }
            } else {
                Log.w(TAG, "compact skipped: rename failed, keep old index file")
                tmp.delete()
            }
        }.onFailure { Log.w(TAG, "compact failed: $it") }
    }
}
