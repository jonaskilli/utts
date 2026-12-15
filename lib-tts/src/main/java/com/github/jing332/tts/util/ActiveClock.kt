package com.github.jing332.tts.util

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 活跃时钟：只统计「进程真正在跑」的时间。
 *
 * 背景（12-15 真机）：熄屏后系统把进程冻结（cgroup freezer），
 * `SystemClock.elapsedRealtime()` / `uptimeMillis()` 在冻结期间照走，
 * 于是 20 秒的合成预算在解冻瞬间被同时判死，日志印出「超时：5699.1s（单次上限 20s）」，
 * 这段朗读被静音跳过。
 *
 * 做法：后台心跳线程每 [BEAT_INTERVAL_MS] 醒一次；若某次醒来的间隔
 * 比预期多出 [FREEZE_THRESHOLD_MS] 以上，说明整进程被挂起过，把多出的
 * 时间累计进 [frozenTotal] 并从时钟里扣掉。`now()` 在心跳还没补记时
 * 也会把「从上次心跳到现在」的挂起部分即时扣除（pending），
 * 避免解冻瞬间查询时钟的协程先看到未扣减的时间。
 *
 * 基准用 `uptimeMillis()`：它本身不含深度休眠，所以这里只额外扣进程冻结。
 */
object ActiveClock {
    private const val TAG = "ActiveClock"
    private const val BEAT_INTERVAL_MS = 500L
    private const val FREEZE_THRESHOLD_MS = 2_000L

    private val lock = Any()
    private var lastBeatUptime = SystemClock.uptimeMillis()
    private var frozenTotal = 0L

    /**
     * 高水位：保证 [now] 单调非减。
     *
     * 冻结判定的即时扣除（[pendingFreezeLocked]）会让解冻后第一次取值比冻结前
     * 小最多 [FREEZE_THRESHOLD_MS]（判据用「还没心跳的那段」反推）。时钟倒退会
     * 让「用 now() 比较两个事件先后」的地方误判（例如 TtsTimeoutWatchdog 判
     * 「超时后是否已打印新日志」），故此处用高水位把回拨吃成停顿。
     */
    private var highWater = 0L

    private val heartbeat: Thread = Thread({
        while (true) {
            try {
                Thread.sleep(BEAT_INTERVAL_MS)
                val uptime = SystemClock.uptimeMillis()
                synchronized(lock) {
                    val excess = uptime - lastBeatUptime - BEAT_INTERVAL_MS
                    if (excess > FREEZE_THRESHOLD_MS) {
                        frozenTotal += excess
                        Log.d(TAG, "进程被挂起 ${excess}ms，已从活跃计时中扣除")
                    }
                    lastBeatUptime = uptime
                }
            } catch (_: InterruptedException) {
                break
            } catch (t: Throwable) {
                // 心跳线程**绝不能死**：它一旦停摆，lastBeatUptime 不再前移，
                // now() 会永远停在某一刻，之后所有活跃超时/等待都不再触发
                //（比原来的「误判超时」更糟：请求会永久挂住）。
                Log.e(TAG, "心跳异常，继续运行", t)
            }
        }
    }, "ActiveClock").apply {
        isDaemon = true
        start()
    }

    private fun pendingFreezeLocked(uptime: Long): Long {
        val excess = uptime - lastBeatUptime - BEAT_INTERVAL_MS
        return if (excess > FREEZE_THRESHOLD_MS) excess else 0L
    }

    /** 进程活跃时间（毫秒），已扣除深度休眠与进程冻结；单调非减。 */
    fun now(): Long = synchronized(lock) {
        val uptime = SystemClock.uptimeMillis()
        val computed = uptime - frozenTotal - pendingFreezeLocked(uptime)
        if (computed > highWater) highWater = computed
        highWater
    }

    /** 累计被扣除的冻结时长（毫秒），含尚未被心跳线程落账的挂起段。 */
    fun frozenTotalMs(): Long = synchronized(lock) {
        val uptime = SystemClock.uptimeMillis()
        frozenTotal + pendingFreezeLocked(uptime)
    }
}

/** 活跃超时（区别于 kotlinx 的 [kotlinx.coroutines.TimeoutCancellationException]）。 */
class ActiveTimeoutException(message: String) : CancellationException(message)

/**
 * 内部取消信号：只用来取消被超时的 block，不当作「内层引擎自己超时」暴露给 provider。
 *
 * ⚠️ 它**故意不在 [isActiveTimeout] 的白名单里**，这是承重支点，别顺手加进去：
 *   · 外层笔/段预算到点 → 子是 ActiveTimeoutSignal → PluginTtsProvider 判成「普通取消」，
 *     只重置 state、**不销毁引擎**（12-11 P5 的实测口径）；
 *   · 内层引擎自己超时 → 抛 [ActiveTimeoutException] → 判成超时，**销毁重建引擎**。
 * 若把这里换成直接抛 ActiveTimeoutException，上面两条会静默合并成一条：
 * 每次外层收尾都销毁引擎，日志还会多出假的「getAudio 超时」。
 */
private class ActiveTimeoutSignal : CancellationException("active timeout")

fun Throwable.isActiveTimeout(): Boolean =
    this is ActiveTimeoutException ||
        this is kotlinx.coroutines.TimeoutCancellationException ||
        cause is ActiveTimeoutException

/**
 * 与 [kotlinx.coroutines.withTimeout] 同语义，但计时走 [ActiveClock]：
 * 进程被冻结/深度休眠的时间不计入超时预算。
 *
 * 内部用轮询协程按活跃时间算剩余，而不是一次性 `withTimeout`——一次性计时器
 * 在进程冻结时到点会在解冻瞬间立即取消在飞请求。
 */
suspend fun <T> withActiveTimeout(
    timeoutMs: Long,
    block: suspend CoroutineScope.() -> T,
): T {
    val result = withActiveTimeoutInternal(timeoutMs, block)
    if (result === TIMEOUT) throw ActiveTimeoutException("Timed out waiting for ${timeoutMs}ms")
    @Suppress("UNCHECKED_CAST")
    return result as T
}

suspend fun <T> withActiveTimeoutOrNull(
    timeoutMs: Long,
    block: suspend CoroutineScope.() -> T,
): T? {
    val result = withActiveTimeoutInternal(timeoutMs, block)
    if (result === TIMEOUT) return null
    @Suppress("UNCHECKED_CAST")
    return result as T
}

/** 只按活跃时间等待：进程被冻结期间不消耗等待预算。 */
suspend fun delayActive(ms: Long) {
    val start = ActiveClock.now()
    while (true) {
        val remaining = ms - (ActiveClock.now() - start)
        if (remaining <= 0) return
        delay(minOf(remaining, 250L))
    }
}

private val TIMEOUT = Any()

private suspend fun <T> withActiveTimeoutInternal(
    timeoutMs: Long,
    block: suspend CoroutineScope.() -> T,
): Any? = coroutineScope {
    val start = ActiveClock.now()
    // ===== 必须先 arm 计时器再跑 block =====
    // 原来的顺序是「先 async(UNDISPATCHED) 跑 block，再起 watcher」。UNDISPATCHED
    // 会在当前线程内联执行到第一个挂起点，于是「从不挂起」的 block（例如阻塞的
    // InputStream.read）会让 watcher 永远没机会启动 ⇒ 截止时间等于不存在。
    // 现在：先把 block 建成 LAZY、watcher 挂上 delay，最后才 start()。
    //
    // 注意（如实标注）：block 若在**当前线程**阻塞，watcher 的 delay 恢复仍要
    // 靠调度器给另一条线程；单线程调度器上它依旧打不断阻塞调用。默认的
    // Dispatchers.IO / Default 是线程池，故实际可用；读流处另有独立 close watchdog 兜底
    //（见 DefaultResultProcessor 的 delayActive + ins.close）。
    // LAZY：先有 job 引用、再把计时器挂上、最后才真正启动 block。
    // 这样 watcher 里拿到的 job 一定非空，不会出现「到点时还不知道要取消谁」的空窗。
    val job = async(start = CoroutineStart.LAZY) { block() }
    val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            while (isActive) {
                val remaining = timeoutMs - (ActiveClock.now() - start)
                if (remaining <= 0) {
                    // 只在 block 还活着时打标记：block 已完成却「事后」置标记，
                    // 会把它的真实返回值/真实异常伪装成超时。
                    if (job.isActive) job.cancel(ActiveTimeoutSignal())
                    break
                }
                delay(minOf(remaining, 250L))
            }
        } catch (_: CancellationException) {
            // 正常收尾：block 完成或父协程取消时会撤掉本 watcher
        }
    }
    job.start()
    try {
        val value = job.await()
        value
    } catch (e: CancellationException) {
        // ===== 判据必须看 cause，不能看「到过点没有」=====
        // 我们主动超时取消时，await 抛的是 JobCancellationException，cause 才是
        // ActiveTimeoutSignal ⇒ 折成 TIMEOUT，由外层抛干净的 ActiveTimeoutException。
        // 父协程取消（用户点停止/翻页）、或 block 自己抛的取消，cause 都不是那个信号
        // ⇒ 一律原样上抛，绝不能被报成「超时」（否则看门狗会把停止当卡死、
        // 日志会多出一条假的失败行）。
        if (e.cause is ActiveTimeoutSignal) TIMEOUT else throw e
    } finally {
        watcher.cancel()
    }
}
