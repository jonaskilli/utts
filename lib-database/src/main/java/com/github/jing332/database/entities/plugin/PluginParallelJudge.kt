package com.github.jing332.database.entities.plugin

/**
 * 插件「能不能同时跑多笔」的**自动判定**（2026-12-11）。
 *
 * 为什么要有它：12-11 之前，可并行判定只认两种来源 ——
 * ①代码里的白名单（17 条 pluginId）；②DB 列 `Plugin.allowParallel`（只由 MIGRATION_35_36 灌一次）。
 * 两条都绑死在**具体 id**上，于是**别人写的插件永远是「未判定」**，只能一律串行；
 * 而 id 的写法毫无规律（作者随心：带日期、只有域名、加后缀都有），既不能靠前缀也不能靠关键字去猜。
 *
 * 现在的做法：不看 id，看**代码本身**。判据是插件 JS 的**顶层（模块级）共享态**——
 * 一次请求的整套状态（连接、回调、音频缓冲、忙标志）如果存在模块级变量里，
 * 第二笔请求就会覆盖第一笔 ⇒ 任何并发（跨插件、同插件）都不安全。
 *
 * 误判代价不对称（沿用 11-15 口径，所以这里是「保守优先」）：
 * - 误判「可并行」→ 两笔同时建 WS，先建的那条 onOpen 不触发、零字节、卡满 15s（12-11 真机实锤）；
 * - 误判「串行」→ 只是慢。
 * 因此只有**明确干净**的代码才判「可并行」；代码为空、判不了，一律按串行。
 *
 * 生效点：插件**写入库时**（导入 / 编辑 JS / 备份恢复）现算并落进 `allowParallel` 列，
 * 所以重导、升级、换 id 都会重新判；见 [withParallelJudged]。
 * 读侧仍走 `DatabaseManager.isParallelSafePlugin`（DB 列 ∪ 白名单），白名单保留作人工覆盖。
 */
object PluginParallelJudge {

    /**
     * 顶层变量名黑名单：这些名字代表**单份请求态**。
     * 只收「单数、单一对象」的名字；`READIN_ACTIVE_SOCKETS`／`WENXIN_ACTIVE_SOCKETS` 这类
     * 数组/复数**不收**——它们正是「每请求 push 一个、彼此独立」的可并行写法。
     */
    private val REQUEST_STATE_NAMES = setOf(
        "ws", "websocket", "socket", "sock", "conn", "connection",
        "cb", "callback",
        "req", "request",
        "audiostate", "audiochunks", "audiodata", "chunks",
        "isrequesting", "isbusy", "busy", "pending", "state",
        "wsretry", "currentrequestid",
    )

    /** 12-11 真机日志原文，出现在代码里即表明「一次只许一笔」的忙标志实现方式。 */
    private const val WAIT_LITERAL = "请等待当前请求完成"

    /** 顶层声明：行首（含缩进）的 var/let/const 赋值。 */
    private val TOP_DECL = Regex("^(?:var|let|const)\\s+([A-Za-z_$][\\w$]*)\\s*=")

    /**
     * @param code 插件 JS 全文
     * @return true = 可并行（每请求自建连接/局部状态）；false = 必须串行
     */
    fun isParallelSafe(code: String): Boolean {
        if (code.isBlank()) return false
        if (code.contains(WAIT_LITERAL)) return false
        var depth = 0
        for (raw in code.lineSequence()) {
            if (depth == 0) {
                // 只看模块级；函数体内的局部变量不算共享态
                val name = TOP_DECL.find(raw.trim())?.groupValues?.get(1)
                if (name != null && name.lowercase() in REQUEST_STATE_NAMES) return false
            }
            depth += raw.count { it == '{' } - raw.count { it == '}' }
        }
        return true
    }
}

/**
 * 写入库前重算 [Plugin.allowParallel]（12-11）。
 *
 * 只判**带代码**的那次写入：元数据查询（`PluginDao` 的 `code = ''` 那几条）传进来的
 * 插件 code 为空，此时原样返回、不动既有值 —— 否则任何「只改开关/排序」的更新
 * 都会把已判定的结果抹成默认值（这正是 12-11 修的那个坑的翻版）。
 */
fun Plugin.withParallelJudged(): Plugin =
    if (code.isBlank()) this
    else copy(allowParallel = PluginParallelJudge.isParallelSafe(code))
