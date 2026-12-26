package com.github.jing332.tts.synthesizer

import android.content.Context
import android.util.Log
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

/**
 * 分笔原始音频缓存（2026-12-23，治「同段重复合成」）。
 *
 * ## 为什么需要它（真机实证）
 * 12-23 19:55:51 第144章段68：U阅 一整段提交、UTTS 拆成 2 笔（旁白 / 对话）并发合成。
 * 19:55:52.716 对话那笔**已经合成完 75.5 KB**，但 19:55:53.073 用户点卡起读段52 →
 * U阅 `play()` 掐掉在途、整段判失败 → 19:55:54.396 整段重提 →
 * 对话那笔**同一句又向豆包要了一遍 75.5 KB**（日志页上就是两条一模一样的「请求音频」）。
 *
 * 12-04 减法重构（e2128a93）拆掉的 `SynthesizedAudioCache` 是「成品 PCM」缓存，
 * 而它当时与预热子系统绑在一起，一拆全没了。这里只恢复「按笔」这一层，
 * 且刻意**缓存原始音频字节而不是成品 PCM**：
 *   · 成品 PCM 已经过语速拉平 / 响度补偿，学到新读数后旧缓存就会变成「陈旧增益」；
 *   · 原始字节是引擎的真实产物，解码/变速/响度每次都按**当下**的读数重算，永不过期。
 *
 * ## 命中口径
 * 键 = 文本 + 发音源(pluginId|类名) + 音色 + 语言 + 插件级 speed/volume/pitch + 插件参数(data)。
 * 缓存的是「这一笔」的产物，与段号/章节无关——同一句话在别的章里出现也该复用。
 * 重试链会往文本末尾追加字符（retryAppendText），那是另一段文本、另一个键，不会被旧成品糊住。
 *
 * ## 写入口径
 * 只在流被**读到 EOF**（= 完整拿到）后才落盘；中途被取消/掐断的一律丢弃。
 * 半截音频比没有更糟（12-08 老教训），这里不赌。
 *
 * ## 目录
 * **12-26 起落 App 私有 cacheDir**（`cacheDir/utterance_cache`，/data f2fs 直挂）。
 * 原共享根 `Download/chajian/uyue-utts/synth-cache` 在 /sdcard 上走 FUSE，
 * 删一个 4~9ms，几千个 .raw 就是几十秒——U阅「清空音频缓存」被它拖住
 * （用户实报 12-26 10:50 清空等了很久）。私有目录删几千个约 0.1s；
 * 代价是文件管理器看不到 .raw，但 `utterance cache write/hit` 日志行仍可取证。
 * 跨 App 清空改走握手：U阅 写 `.clear_synth_cache`，SystemTtsService 收到后调 [clearAll]。
 */
object UtteranceAudioCache {
    private const val TAG = "UtteranceAudioCache"

    /** 单笔上限：超过就不缓存（避免一次把几十 MB 读进内存/写满盘）。 */
    private const val MAX_ENTRY_BYTES = 4 * 1024 * 1024

    /** 池容量上限与低水位（按最近访问时间淘汰）。 */
    private const val MAX_TOTAL_BYTES = 256L * 1024 * 1024
    private const val LOW_WATERMARK_BYTES = 192L * 1024 * 1024

    @Volatile
    private var dir: File? = null

    @Volatile
    private var enabled = false

    /** 整池清空中（见 [clearAll]）：命中一律判 miss，不把正在被删的旧字节取回去 */
    @Volatile
    private var clearing = false

    private val hits = AtomicLong()
    private val misses = AtomicLong()
    private val writes = AtomicLong()

    fun init(context: Context) {
        if (dir != null) return
        runCatching {
            val d = File(context.cacheDir, "utterance_cache").also { if (!it.exists()) it.mkdirs() }
            dir = d
            enabled = d.isDirectory && d.canWrite()
            Log.d(TAG, "init: ${d.absolutePath}, enabled=$enabled")
        }.onFailure { Log.w(TAG, "init failed: $it") }
    }

    /**
     * 生成一笔的缓存键。
     *
     * ⚠️ 只收**影响引擎产物**的字段。语速/音量/音高不进键：它们是在拿到原始字节之后
     * 由 Sonic/响度链施加的，进键反而会让「学到一个新读数」把整池缓存判成失效。
     * 插件 `data` 里可能有 emotion/contextTexts 这类真正影响产物的参数，故整表排序后进键。
     */
    fun keyOf(text: String, config: TtsConfiguration): String {
        val source = config.source
        val raw = buildString {
            append(text)
            append('\u0001').append(source.getKey())
            append('\u0001').append(source.javaClass.simpleName)
            append('\u0001').append(source.voice)
            append('\u0001').append(source.locale)
            if (source is com.github.jing332.database.entities.systts.source.PluginTtsSource) {
                append('\u0001').append(source.pluginId)
                // 插件级语速/音量/音高是**发给插件**的参数（0f = 跟随全局），
                // 与解码后由 Sonic 施加的那三个不是一回事：它们会改变插件产物本身，
                // 不进键就会在用户改过这三项后仍发旧音频。
                append('\u0001').append(source.speed)
                append('\u0001').append(source.volume)
                append('\u0001').append(source.pitch)
                source.data.toSortedMap().forEach { (k, v) -> append('\u0001').append(k).append('=').append(v) }
            }
        }
        val digest = MessageDigest.getInstance("MD5").digest(raw.toByteArray(Charsets.UTF_8))
        return buildString(digest.size * 2) { digest.forEach { append("%02x".format(it.toInt() and 0xFF)) } }
    }

    /** 取一笔的原始字节；未命中/未启用/整池清空中返回 null。 */
    fun get(key: String): ByteArray? {
        if (!enabled) return null
        if (clearing) {
            misses.incrementAndGet()
            return null
        }
        val f = fileOf(key) ?: return null
        if (!f.isFile || f.length() <= 0L) {
            misses.incrementAndGet()
            return null
        }
        return runCatching {
            val bytes = f.readBytes()
            // 刷新访问时间：淘汰按它排序
            f.setLastModified(System.currentTimeMillis())
            hits.incrementAndGet()
            bytes
        }.getOrNull()
    }

    /** 写入一笔的原始字节。失败只记日志，绝不影响合成主流程。 */
    fun put(key: String, bytes: ByteArray) {
        if (!enabled || bytes.isEmpty() || bytes.size > MAX_ENTRY_BYTES) return
        // 目录可能正被 clearAll 删重建——写前补建（私有目录，U阅 删不到）
        dir?.let { if (!it.exists()) it.mkdirs() }
        val f = fileOf(key) ?: return
        runCatching {
            // 先写临时文件再改名：中途被杀/并发写不会留下半截被当成有效缓存
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(f)) {
                f.delete()
                tmp.renameTo(f)
            }
            writes.incrementAndGet()
            trimIfNeeded()
        }.onFailure { Log.w(TAG, "put failed: $it") }
    }

    fun stats(): String =
        "hits=${hits.get()}, misses=${misses.get()}, writes=${writes.get()}, dir=${dir?.absolutePath}"

    /**
     * 整池清空（U阅「清空音频缓存」握手触发，见 SystemTtsService 的信号监听）。
     * 私有目录 f2fs 直挂，几千个文件 0.1s 级；清空期间 [get] 一律 miss。
     */
    fun clearAll() {
        val d = dir ?: return
        clearing = true
        try {
            runCatching {
                if (d.exists()) d.deleteRecursively()
                d.mkdirs()
            }.onFailure { Log.w(TAG, "clearAll failed: $it") }
            Log.d(TAG, "utterance cache clearAll done")
        } finally {
            clearing = false
        }
    }

    private fun fileOf(key: String): File? = dir?.let { File(it, "$key.raw") }

    private fun trimIfNeeded() {
        val d = dir ?: return
        val files = d.listFiles()?.filter { it.isFile && it.name.endsWith(".raw") } ?: return
        var total = files.sumOf { it.length() }
        if (total <= MAX_TOTAL_BYTES) return
        files.sortedBy { it.lastModified() }.forEach { f ->
            if (total <= LOW_WATERMARK_BYTES) return@forEach
            val len = f.length()
            if (f.delete()) total -= len
        }
        Log.d(TAG, "trim done, now=${total / 1024 / 1024}MB")
    }
}
