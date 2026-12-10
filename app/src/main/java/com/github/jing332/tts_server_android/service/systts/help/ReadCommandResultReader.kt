package com.github.jing332.tts_server_android.service.systts.help

import android.util.Log
import com.github.jing332.database.entities.systts.SpeechRuleIds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * U阅 → UTTS 的**命令回执**读取（12-11 新增）。
 *
 * ## 它解决什么
 * 日志页的 ▶ 原来是「U阅 活着且打开的就是这本书」才画（存活心跳判据）。12-11 晚用户在
 * 真机上否掉了那条：跨进程采样最快只有秒级，键却是常驻 UI，任何滞后都表现为
 * 「键在、点不动」，而且 U阅 丢弃命令是**全程静默**的（只写 AppLog）。用户令：
 * 「播放键干脆一直显示，只靠通知」。于是判据删除，改成点完看回执。
 *
 * ## 协议（与 U阅 `ReadCommandWatcher.writeResult` 同源）
 * `<ruleDir>/readCommandResult.json`：
 * ```json
 * {"seq": 1796942148834, "ok": true,  "book": "当前打开的书", "at": 1796942149000}
 * {"seq": 1796942148834, "ok": false, "book": "别的书",       "at": 1796942149000}
 * ```
 * - `seq`：与 UTTS 写命令时的 seq 相同，用来确认「这条回执是我这次点击的」——
 *   回执文件是**覆盖写**的，不比对 seq 就会把上一次的成功/失败当成这一次。
 * - `ok`：true = U阅 真的调了 `ReadAloud.play`；false = 任何早退（书不匹配、书架里
 *   找不到、章节解析不到、段落定位失败、等排版后仍失败…）。
 * - `book`：U阅 写回执那一刻**打开的书**（空串=没开书）。当前界面**不显示它**——
 *   用户 12-11 定「文案不带书名」，失败文案一律「U阅 无法从本段起读」。保留这一列
 *   只为排障（日后要区分「在别的书」时不必再改协议），别据此再加分档文案。
 *
 * 用户 12-11 定：**不要错误码表**、也**不要分级文案**——界面上只有两个结果：
 * 能读（ok=true）和不能读（其余全部，含超时）。
 *
 * ## 读盘代价
 * 走外部存储（`/storage/emulated`，FUSE 转发），所以只在**用户点击之后**才读：
 * 每 150ms 一次、最多 2.5 秒（[ReadCommandResultReader.await]），带 mtime/size 缓存。
 * ⚠️ 绝不能在主线程读（见 ReadProgressReader 的 stall.log 教训）。
 */
object ReadCommandResultReader {
    private const val TAG = "ReadCommandResult"
    private const val FILE_NAME = "readCommandResult.json"

    /** 与 ReadCommandFile 同一个目录（UTTS 写命令、U阅 写回执，必须同源）。 */
    private fun file(): File = File(SpeechRuleIds.DATA_DIR, FILE_NAME)

    data class Receipt(
        /** 对应的命令序号（见协议说明：不比对会把上一次的回执当成这一次） */
        val seq: Long,
        /** true = U阅 真的开始播了；false = 它没执行 */
        val ok: Boolean,
        /** U阅 写回执时打开的书（空串 = 没开书） */
        val book: String = "",
    )

    private data class Cache(val mtime: Long, val size: Long, val receipt: Receipt?)

    @Volatile
    private var cached: Cache? = null

    /** 读一次回执；文件不存在/解析失败返回 null。**必须在 IO 线程调用**。 */
    fun read(): Receipt? {
        val f = file()
        if (!f.exists()) {
            cached = Cache(0L, 0L, null)
            return null
        }
        val mtime = f.lastModified()
        val size = f.length()
        cached?.let { c -> if (c.mtime == mtime && c.size == size) return c.receipt }
        return try {
            val obj = JSONObject(f.readText())
            val receipt = Receipt(
                seq = obj.optLong("seq", 0L),
                ok = obj.optBoolean("ok", false),
                book = obj.optString("book"),
            )
            cached = Cache(mtime, size, receipt)
            receipt
        } catch (e: Exception) {
            Log.w(TAG, "readCommandResult failed: ${e.message}")
            null
        }
    }

    /**
     * 等**本次命令**的回执。
     *
     * @return 对应 [seq] 的回执；超时 / 文件里还是旧 seq 的回执 → null（= U阅 没响应）
     */
    suspend fun await(seq: Long, timeoutMs: Long): Receipt? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val r = withContext(Dispatchers.IO) { read() }
            if (r != null && r.seq == seq) return r
            if (System.currentTimeMillis() >= deadline) return null
            delay(150)
        }
    }
}
