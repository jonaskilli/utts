package com.github.jing332.tts_server_android.compose.backup

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import com.drake.net.utils.withIO
import com.thegrizzlylabs.sardineandroid.Sardine
import com.thegrizzlylabs.sardineandroid.impl.OkHttpSardine
import com.thegrizzlylabs.sardineandroid.DavResource
import com.github.jing332.tts_server_android.conf.AppConfig
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

class BackupRestoreViewModel(application: Application) : AndroidViewModel(application) {
    private val engine by lazy { BackupRestoreEngine(application) }

    /** 按 profile 与勾选的内容项生成档案：个人完整包含全部数据，分享包内置脱敏。 */
    suspend fun backup(profile: BackupProfile, types: Collection<Type>): ByteArray =
        engine.create(profile, types)

    /** 恢复：先全量校验，再统一合并语义一次性应用（不清空，冲突按指纹自动覆盖/共存）。 */
    suspend fun restore(bytes: ByteArray): RestoreResult = engine.restore(bytes)

    override fun onCleared() {
        super.onCleared()
    }

    // ================== WebDAV ==================

    private fun getSardine(): Sardine {
        val sardine = OkHttpSardine(webDavClient)
        sardine.setCredentials(AppConfig.webDavUser.value, AppConfig.webDavPass.value)
        return sardine
    }

    /**
     * WebDAV 专用客户端（12-21）：Sardine 默认 new OkHttpClient() 的连接/读/写都只有 10 秒。
     * 坚果云收完 PUT 请求体后要算校验才回响应，2MB 的备份包经常等过 10 秒 ⇒ 客户端抛 SocketTimeout，
     * 而文件其实已经落盘 ⇒ 用户看到「备份失败」但云端有文件（假失败）。
     * 超时口径对齐 U阅 WebDAV：连接 15s、读/写 60s；总时长不设 callTimeout（0＝不限），
     * 由调用方协程负责取消。
     */
    private val webDavClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    /** 统一目录 URL 拼接：服务器地址与文件夹是否带 / 均可正确组合。 */
    private fun webDavDirUrl(): String {
        val base = AppConfig.webDavUrl.value.trim().trimEnd('/')
        val dir = AppConfig.webDavPath.value.trim().trim('/')
        return if (dir.isEmpty()) base else "$base/$dir"
    }

    suspend fun testWebDav() = withIO {
        val sardine = getSardine()
        // 尝试访问根路径以测试连接
        if (!sardine.exists(AppConfig.webDavUrl.value.trim())) {
            throw Exception("连接失败：服务器地址不可访问")
        }
    }

    // 显式指定返回类型 List<DavResource> 以修复类型推断报错
    suspend fun getWebDavBackupFiles(): List<DavResource> = withIO {
        val sardine = getSardine()
        val url = webDavDirUrl()
        if (!sardine.exists(url)) {
            sardine.createDirectory(url)
            return@withIO emptyList<DavResource>()
        }
        // 列表展示逻辑：排除目录并只显示 zip 备份
        sardine.list(url).filter { !it.isDirectory && it.name.endsWith(".zip") }
    }

    suspend fun downloadFromWebDav(fileName: String): ByteArray = withIO {
        val sardine = getSardine()
        val url = webDavDirUrl() + "/" + fileName
        val stream = sardine.get(url)
        stream.use { it.readBytes() }
    }

    suspend fun downloadFromUrl(url: String): ByteArray = withIO {
        val client = OkHttpClient()
        val req = Request.Builder().url(url).build()
        val resp = client.newCall(req).execute()
        if (!resp.isSuccessful) throw Exception("下载失败: HTTP ${resp.code}")
        resp.body?.bytes() ?: throw Exception("返回体为空")
    }

    // 恢复来源：10-05 用户令「别用人家的 cnb 了」——数字编号恢复整体退役。
    // 删除远程 huifu.json 映射（cnb.cool/mingwuyan/yinpin）与 resolveBackupUrl：
    // 「一个数字→一串直链」依赖外部仓库，既无本地数据源也无必要，且旧编号指向的都是旧备份包。
    // 现只保留「直接输入完整 URL 恢复」。

    /**
     * 处理恢复备份的输入（10-05：只剩直链——输入即 URL，失败由下载层报错）
     */
    suspend fun downloadFromInput(input: String): ByteArray = withIO {
        downloadFromUrl(input.trim())
    }

    // 上传方法
    suspend fun uploadToWebDav(bytes: ByteArray, fileName: String) = withIO {
        val sardine = getSardine()
        val dirUrl = webDavDirUrl()
        // 目录探测/创建属于前置步骤：它超时不该让整次备份直接判死（目录通常已存在），
        // 真不存在时后面的 PUT 会失败，报错信息仍会落到用户眼前。
        runCatching { if (!sardine.exists(dirUrl)) sardine.createDirectory(dirUrl) }
        val fileUrl = "$dirUrl/$fileName"
        try {
            sardine.put(fileUrl, bytes)
        } catch (e: IOException) {
            // 服务端可能已经收全并落盘，只是响应头回得慢：重新 PROPFIND 核对同名文件大小，
            // 一致即视为上传成功（12-21：避免「云端有文件却弹备份失败」）。
            if (remoteFileUploaded(sardine, dirUrl, fileName, bytes.size.toLong())) return@withIO
            throw e
        }
    }

    /**
     * 上传结果核对：目录里存在同名文件，且服务器返回的大小与本地字节数一致。
     * 服务器不给 content-length 时（部分实现只回必要属性），存在即认可——此时已无更强的判据。
     */
    private fun remoteFileUploaded(
        sardine: Sardine,
        dirUrl: String,
        fileName: String,
        size: Long,
    ): Boolean = runCatching {
        sardine.list(dirUrl).any {
            !it.isDirectory && it.name == fileName && (it.contentLength == null || it.contentLength == size)
        }
    }.getOrDefault(false)

    /**
     * 清理云端旧备份（10-16，参照 U阅 AppWebDav.clearOldBackups）：
     * 备份文件名自带时间戳，按名称倒序=新到旧，超出 keepCount 的旧备份删除。
     * keepCount <= 0 = 不限制数量，不删除任何备份。
     * 只清 .zip 且删除失败不抛（清理是锦上添花，不该让备份流程报错）。
     */
    suspend fun clearOldWebDavBackups(keepCount: Int = AppConfig.webDavKeepCount.value): Int = withIO {
        if (keepCount <= 0) return@withIO 0
        runCatching {
            val sardine = getSardine()
            val dirUrl = webDavDirUrl()
            if (!sardine.exists(dirUrl)) return@withIO 0
            val files = sardine.list(dirUrl)
                .filter { !it.isDirectory && it.name.endsWith(".zip") }
                .sortedByDescending { it.name }   // 名称含 yyyy-MM-dd_HH-mm-ss，倒序即新→旧
            var deleted = 0
            files.drop(keepCount).forEach { res ->
                runCatching { sardine.delete("$dirUrl/${res.name}") }.onSuccess { deleted++ }
            }
            deleted
        }.getOrDefault(0)
    }
}
