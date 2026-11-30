package com.github.jing332.tts.synthesizer

import android.content.Context
import android.util.Log
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

/**
 * 合成结果文本级缓存（2026-11-15，任务书-U阅批量提交多段 · 路 C）。
 *
 * ## 为什么需要它
 *
 * U阅 要的是「后台缓存攒够量」，但它的播放是**一段一个音频文件**，
 * 而系统 TTS 一次 `synthesizeToFile` 只能产出一个文件。所以「一次请求合 N 段、
 * 返回一个连续音频」没法直接接进 U阅 的播放链（段号/跳段/进度会全乱）。
 *
 * 解法：把并行合成变成**预热**——
 * - 批量请求：UTTS 内部并发合成 N 段，各段音频写进本缓存，不回传音频；
 * - 之后 U阅 正常发单段请求时，这里命中 → 秒返回，不必再调插件。
 *
 * 这样 U阅 的播放粒度、缓存文件命名、跳段逻辑**一行都不用改**。
 *
 * ## 缓存键
 *
 * 文本 + 发音源 + 音色 + 语速/音量/音高 + 采样率，全部进键。
 * 任一项变了音频就不同，不能用「只按文本」的粗键——否则改语速后会播到旧音频。
 *
 * ## 容量
 *
 * 超过 [maxBytes] 时按最后访问时间删最旧的，直到降到 [lowWatermarkBytes]。
 * 清理在写缓存时顺带做（不另起定时器，避免多一个常驻协程）。
 */
object SynthesizedAudioCache {
    private const val TAG = "SynthesizedAudioCache"

    /** 缓存总容量上限：200MB。一段 24kHz 单声道 PCM 约每秒 48KB，5 分钟音频约 14MB。 */
    private const val maxBytes: Long = 200L * 1024 * 1024
    private const val lowWatermarkBytes: Long = 150L * 1024 * 1024

    @Volatile
    private var dir: File? = null

    @Volatile
    private var enabled: Boolean = false

    /** 命中次数/未命中次数，仅用于日志诊断。 */
    private val hits = AtomicLong()
    private val misses = AtomicLong()

    /**
     * @param cacheRoot 通常传 context.cacheDir，会建子目录 `synth_cache`。
     *   用 cacheDir 而非 filesDir：这是可再生成的加速数据，系统清缓存时一起清掉正合适。
     */
    /**
     * 缓存根目录（11-15 晚二改，用户提的思路）：从 App 私有 `cacheDir/synth_cache`
     * 挪到**公共存储** `/storage/emulated/0/Download/chajian/uyue-utts/synth-cache`
     * （11-23 与 U阅 日志一起归拢到 chajian/uyue-utts 共享根）。
     *
     * 为什么挪：U阅 的「清音频缓存」（长按朗读引擎键 / 换引擎界面右上角清理键）
     * 删不到本 App 的私有目录，只能靠 `.clear_synth_cache` 握手文件——绕。
     * 放进公共目录后，U阅 直接删目录就行，语义直白、用户可控。
     *
     * 代价（写在这里，免得以后当成 bug）：
     *  1. 外部存储走 FUSE/MediaProvider，命中时读文件比私有目录慢几毫秒到几十毫秒
     *     （对比现场合成的 3–8 秒，仍是一个数量级的收益）；
     *  2. 不在 cacheDir 里，系统「清除缓存」不会帮你清，容量靠本对象自带的 200MB 水位 trim；
     *  3. 文件管理器可见、可能被别的 App 动——写入已是 tmp+rename，坏文件顶多 miss。
     * 私有目录仍作兜底：公共目录不可写（无权限/存储缺失）时回落 cacheDir。
     */
    private const val SHARED_ROOT = "/storage/emulated/0/Download/chajian/uyue-utts/synth-cache"

    /** 11-23 搬迁前的旧缓存根：首次 init 时若新根为空则整体挪过来，免得重合成 268 个段。 */
    private const val LEGACY_SHARED_ROOT = "/storage/emulated/0/Download/chajian/utts_synth_cache"

    fun init(context: Context) {
        if (dir != null) return
        runCatching {
            val shared = File(SHARED_ROOT)
            if (!shared.exists()) shared.mkdirs()
            migrateLegacyRoot(shared)
            val d = if (shared.isDirectory && shared.canWrite()) shared
            else File(context.cacheDir, "synth_cache").also { if (!it.exists()) it.mkdirs() }
            dir = d
            enabled = d.isDirectory && d.canWrite()
            // 11-30 19:2x：预合成结果索引与缓存同目录（见 PreparedParaIndex）
            PreparedParaIndex.init(if (enabled) d else null)
            Log.d(TAG, "init: ${d.absolutePath}, enabled=$enabled")
        }.onFailure { Log.w(TAG, "init failed: $it") }
    }

    /**
     * 旧缓存目录搬家（11-23）：`chajian/utts_synth_cache` → `chajian/uyue-utts/synth-cache`。
     *
     * 只在新根还没有任何 .pcm 时执行一次：文件名是内容哈希，整体挪过去缓存照常命中，
     * 不触发重新合成（268 个段约 69MB）。挪不动就静默放弃——缓存是可以再生成的，
     * 绝不能因为搬家失败影响启动或合成。
     */
    private fun migrateLegacyRoot(target: File) {
        runCatching {
            val legacy = File(LEGACY_SHARED_ROOT)
            if (!legacy.isDirectory) return
            if (target.listFiles()?.any { it.isFile && it.name.endsWith(".pcm") } == true) return
            legacy.listFiles()?.forEach { f ->
                if (!f.isFile) return@forEach
                val dst = File(target, f.name)
                if (dst.exists()) return@forEach
                // 同分区优先 rename（瞬时、省 69MB 拷贝）：Volume 外置存储上 rename 可能失败，回落 copy
                runCatching { if (!f.renameTo(dst)) f.copyTo(dst, overwrite = false) }
            }
            Log.d(TAG, "migrateLegacyRoot: ${legacy.absolutePath} -> ${target.absolutePath}")
        }
    }

    /**
     * 生成缓存键。
     *
     * @param text 该段的最终送合成文本（规则替换之后）
     * @param sourceKey 发音源标识（插件 id / 本机引擎名），同类文本换插件音频不同
     * @param voice 音色
     * @param locale 语言
     * @param speed 最终语速（已含三层参数乘积）
     * @param volume 最终音量
     * @param pitch 最终音高
     * @param sampleRate 输出采样率
     */
    fun keyOf(
        text: String,
        sourceKey: String,
        voice: String,
        locale: String,
        speed: Float,
        volume: Float,
        pitch: Float,
        sampleRate: Int,
    ): String {
        // 参数保留 3 位小数：避免浮点尾差导致同一设置算出两个键
        val raw = buildString {
            append(text)
            append('\u0001').append(sourceKey)
            append('\u0001').append(voice)
            append('\u0001').append(locale)
            append('\u0001').append(String.format("%.3f", speed))
            append('\u0001').append(String.format("%.3f", volume))
            append('\u0001').append(String.format("%.3f", pitch))
            append('\u0001').append(sampleRate)
        }
        val digest = MessageDigest.getInstance("MD5").digest(raw.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) sb.append(String.format("%02x", b))
        return sb.toString()
    }

    /**
     * U阅「清空音频」的握手文件（11-15 晚）。
     *
     * 背景：U阅 的「清空音频」只删它自己沙箱里的 wav（`AppConfig.clearTtsCache`），
     * 删不到本 App 私有的 `cacheDir/synth_cache`——两个 App 的私有目录互不可见。
     * 后果实测（21:23 那轮）：清空音频后重听，段 24–27 全部命中上一轮留下的缓存，
     * 秒回、且旧版命中压根不落日志，日志页首卡直接是段 28，被误读成「起点跳到页尾」。
     *
     * 通道：U阅 清空时往它自己的规则目录戳一个文件（本 App 只读不写，同一目录
     * 已经用于 `readProgress.json`），本对象每 3 秒最多 stat 一次它的 mtime，变了就整池清空。
     * 为什么不做成"每次合成前 stat"：一次 /sdcard stat 平时微秒级、卡起来能阻塞几秒，
     * 3 秒节流把它压到可忽略。
     */
    private const val EXTERNAL_CLEAR_FLAG =
        "/storage/emulated/0/Download/chajian/mingwuyan/.clear_synth_cache"

    private var lastFlagSeen = 0L
    private var lastFlagCheckMs = 0L

    private fun honorExternalClear() {
        val now = System.currentTimeMillis()
        if (now - lastFlagCheckMs < 3000L) return
        lastFlagCheckMs = now
        runCatching {
            val f = File(EXTERNAL_CLEAR_FLAG)
            if (!f.exists()) return
            val t = f.lastModified()
            if (t > lastFlagSeen) {
                lastFlagSeen = t
                clear()
                // ===== 12-01 01:4x：消费后立即删除握手文件（每场启动清空整池的根治）=====
                //
                // ## 事故（12-01 00:39–00:46 场，用户「每次听都回到原地」的主因）
                // 12-01 00:38:55 U阅 手动清了一次缓存 → 写 flag。本进程 00:39:25 启动
                // 首次 get() 就 honor 一次（清池，正确）；此后预热辛苦合成 96 个 pcm。
                // 00:46:07 **进程被杀后系统重建**（不是崩，crash.log 空；用户确认是他
                // 自己杀的）→ 新进程 `lastFlagSeen` 又是 0 → 首次 get() 把 00:38:55
                // 那个**早就消费过的** mtime 再判成「新信号」→ 再清一次池
                // ⇒ 96 个 pcm 与 prepared-index.jsonl 全没了，只剩重启后重合成的 2 个。
                // 表象就是「每场启动都像被清空过」，且索引从 173 行掉到 1 行。
                //
                // ## 为什么文件必须由**读方**删（不能改成 U阅 写完即删）
                // U阅 写 flag 的目的恰是「UTTS 没在跑的时候也要把清空指令留住」。
                // 若 U阅 写完即删，UTTS 进程不在时清空就失效了——那是把 bug 换成另一个 bug。
                // 读方消费语义 = 投递到就删，与消息队列一致。
                //
                // 删失败不影响本次清空（clear() 已经跑完），下个进程最多多清一次。
                //
                // ===== 12-01 02:4x（独立复核指出的可诊断性缺口）=====
                // `File.delete()` 失败是**返回 false、不抛异常**——`runCatching` 抓不到，
                // 状态被静默丢弃。一旦公共存储权限/挂载异常，本次要修的
                // 「每次重启清空整池」会完整复现，而日志里**没有任何证据**指向这里。
                // 所以补一条显式日志：删成功不必刷屏（DEBUG 由 Log.d 打），
                // 删失败必须 WARN——那是「下次重启还会再清一次」的预警。
                if (!f.delete()) {
                    Log.w(TAG, "external clear honored 但 flag 删除失败，下次进程启动会再清一次池：$EXTERNAL_CLEAR_FLAG")
                }
                Log.d(TAG, "external clear honored: U阅 清空音频 → synth_cache 清空")
            }
        }
    }

    /** 缓存目录（未启用/未初始化返回 null）。给 [PreparedParaIndex] 与快速路径用。 */
    fun cacheDirOrNull(): File? = dir?.takeIf { enabled }

    /** 读取已缓存的 PCM；未命中/未启用返回 null。 */
    fun get(key: String): ByteArray? {
        if (!enabled) return null
        honorExternalClear()
        val file = fileOf(key) ?: return null
        if (!file.exists() || file.length() <= 0L) {
            misses.incrementAndGet()
            return null
        }
        return runCatching {
            // 命中即刷新访问时间，LRU 清理按它排序
            file.setLastModified(System.currentTimeMillis())
            hits.incrementAndGet()
            file.readBytes()
        }.getOrNull()
    }

    /** 写入 PCM。失败只记日志，绝不影响合成主流程。 */
    fun put(key: String, pcm: ByteArray) {
        if (!enabled || pcm.isEmpty()) return
        // 公共目录可能被 U阅 的「清音频缓存」整目录删掉——写之前补建，否则整池写不进去
        dir?.let { if (!it.exists()) it.mkdirs() }
        val file = fileOf(key) ?: return
        runCatching {
            // 先写临时文件再改名：避免并发写入/中途被杀留下半截文件被当成有效缓存
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeBytes(pcm)
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
            trimIfNeeded()
        }.onFailure { Log.w(TAG, "put failed: $it") }
    }

    /** 清空（插件/音色配置变更时可用；调度策略未接，先留公开入口）。 */
    fun clear() {
        val d = dir ?: return
        runCatching { d.listFiles()?.forEach { it.delete() } }
        hits.set(0)
        misses.set(0)
        // 11-30 19:2x：缓存整池清了，预合成索引也必须一起清（否则快速路径拿到失效键）
        PreparedParaIndex.clear()
    }

    /**
     * 诊断计数快照。
     *
     * ===== 12-01 01:5x：必须带上**磁盘真实文件数** =====
     * 起因（12-01 00:39 场，用户「每次都回到原地」的核心误判）：
     * 旧 stats 只有 `hits/misses` 两个进程内累计计数器。该场 `preload done:
     * ok=96/113` 看着很好，但**磁盘上只剩 2 个 .pcm**——因为 hits/misses 是
     * 计数器、不是事实，光看它永远发现不了「文件被清了」。
     * 加 `files=N` 后，一行日志就能对账「合成成功 N 段」与「磁盘真有几个文件」，
     * 排查时不必再去 `ls` 目录（真机上还得靠文件管理器）。
     *
     * 为什么不做成每次 get 都数：数目录是 IO，只在打日志时调一次。
     */
    fun stats(): String {
        val d = dir
        val files = runCatching {
            d?.listFiles()?.count { it.isFile && it.name.endsWith(".pcm") } ?: 0
        }.getOrDefault(0)
        // 索引行数同样要「看盘」不看内存：这次事故里内存命中 43 段、文件只剩 1 行。
        val indexLines = runCatching {
            val f = d?.let { File(it, "prepared-index.jsonl") }
            if (f != null && f.exists()) f.readLines().count { it.isNotBlank() } else 0
        }.getOrDefault(0)
        return "hits=${hits.get()}, misses=${misses.get()}, files=$files, index=$indexLines, dir=${d?.absolutePath}"
    }

    private fun fileOf(key: String): File? {
        val d = dir ?: return null
        return File(d, "$key.pcm")
    }

    /** 超限时按最后访问时间删最旧的，降到低水位。 */
    private fun trimIfNeeded() {
        val d = dir ?: return
        val files = d.listFiles()?.filter { it.isFile && it.name.endsWith(".pcm") } ?: return
        var total = files.sumOf { it.length() }
        if (total <= maxBytes) return
        // 旧文件先删；同一毫秒内多个文件时顺序无所谓
        files.sortedBy { it.lastModified() }.forEach { f ->
            if (total <= lowWatermarkBytes) return@forEach
            val len = f.length()
            if (f.delete()) total -= len
        }
        Log.d(TAG, "trim done, now=${total / 1024 / 1024}MB")
    }
}
