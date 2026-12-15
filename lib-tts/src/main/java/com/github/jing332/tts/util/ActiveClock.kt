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
import java.util.concurrent.atomic.AtomicBoolean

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

    private val heartbeat: Thread = Thread({
        while (true) {
            try {
                Thread.sleep(BEAT_INTERVAL_MS)
            } catch (_: InterruptedException) {
                break
            }
            val uptime = SystemClock.uptimeMillis()
            synchronized(lock) {
                val excess = uptime - lastBeatUptime - BEAT_INTERVAL_MS
                if (excess > FREEZE_THRESHOLD_MS) {
                    frozenTotal += excess
                    Log.d(TAG, "进程被挂起 ${excess}ms，已从活跃计时中扣除")
                }
                lastBeatUptime = uptime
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

    /** 进程活跃时间（毫秒），已扣除深度休眠与进程冻结。 */
    fun now(): Long = synchronized(lock) {
        val uptime = SystemClock.uptimeMillis()
        uptime - frozenTotal - pendingFreezeLocked(uptime)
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
 * （保持既有口径：外层预算到点时，provider 看到的是普通取消，不销毁引擎。）
 */
private class ActiveTimeoutSignal : CancellationException("active timeout")

internal fun Throwable.isActiveTimeout(): Boolean =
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
    val timedOut = AtomicBoolean(false)
    val blockJob = async(start = CoroutineStart.UNDISPATCHED) { block() }
    val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            while (isActive) {
                val remaining = timeoutMs - (ActiveClock.now() - start)
                if (remaining <= 0) {
                    timedOut.set(true)
                    blockJob.cancel(ActiveTimeoutSignal())
                    break
                }
                delay(minOf(remaining, 250L))
            }
        } catch (_: CancellationException) {
            // 正常收尾：block 完成或父协程取消时会撤掉本 watcher
        }
    }
    try {
        val value = blockJob.await()
        value
    } catch (e: CancellationException) {
        // 我们主动超时取消时，await 抛的是 JobCancellationException（cause 才是 ActiveTimeoutSignal）
        // ⇒ 统一折成 TIMEOUT，由外层 withActiveTimeout 抛干净的 ActiveTimeoutException。
        if (timedOut.get()) TIMEOUT else throw e
    } finally {
        watcher.cancel()
    }
}
