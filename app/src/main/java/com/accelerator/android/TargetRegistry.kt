package com.accelerator.android

import android.os.Handler
import android.os.Looper
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 域名级统计 —— 对应 FastGithub 的 `PersistenceService`（dnsendpoints.json）+ UI 日志。
 *
 * 只保存在内存中：记录本轮运行每个目标域名被加速/放行的次数、最近 IP 与耗时。
 * App 退出即清空，不落盘、不上传。
 */
object TargetRegistry {

    data class Stat(
        val host: String,
        val port: Int,
        @Volatile var count: Long = 0,
        @Volatile var fail: Long = 0,
        @Volatile var lastIp: String = "",
        @Volatile var lastMs: Long = 0
    )

    private val map = ConcurrentHashMap<String, Stat>()

    val acceleratedTotal = AtomicLong(0)
    val bypassTotal = AtomicLong(0)
    val bytesTotal = AtomicLong(0)

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var pendingNotify = false
    @Volatile var onChanged: (() -> Unit)? = null

    fun recordOk(host: String, port: Int, ip: String, elapsedMs: Long) {
        val s = map.getOrPut("$host:$port") { Stat(host, port) }
        s.count++
        s.lastIp = ip
        s.lastMs = elapsedMs
        acceleratedTotal.incrementAndGet()
        scheduleNotify()
    }

    fun recordFail(host: String, port: Int) {
        val s = map.getOrPut("$host:$port") { Stat(host, port) }
        s.fail++
        scheduleNotify()
    }

    fun recordBypass() {
        bypassTotal.incrementAndGet()
    }

    private fun scheduleNotify() {
        if (pendingNotify) return
        pendingNotify = true
        main.postDelayed({
            pendingNotify = false
            onChanged?.invoke()
        }, 500)
    }

    /** 按加速次数降序 */
    fun top(limit: Int = 40): List<Stat> =
        map.values.sortedWith(compareByDescending<Stat> { it.count }.thenByDescending { it.lastMs }).take(limit)

    fun clear() {
        map.clear()
        acceleratedTotal.set(0)
        bypassTotal.set(0)
        bytesTotal.set(0)
    }
}

/** 毫秒格式化 */
internal fun fmtMs(ms: Long): String = when {
    ms < 0 -> "—"
    ms < 1000 -> "${ms}ms"
    else -> String.format("%.1fs", ms / 1000.0)
}

/** 字节格式化 */
internal fun fmtBytes(b: Long): String = when {
    b < 1024 -> "$b B"
    b < 1024L * 1024 -> String.format("%.1f KiB", b / 1024.0)
    b < 1024L * 1024 * 1024 -> String.format("%.1f MiB", b / 1024.0 / 1024.0)
    else -> String.format("%.2f GiB", b / 1024.0 / 1024.0 / 1024.0)
}

/** 异常转人话 */
internal fun describeError(e: Throwable): String = when (e) {
    is java.net.UnknownHostException -> "域名解析失败"
    is java.net.SocketTimeoutException -> "连接超时"
    is java.net.ConnectException -> "连接被拒绝"
    is javax.net.ssl.SSLException -> "TLS 握手失败"
    is java.io.IOException -> e.message ?: "网络错误"
    else -> e.message ?: e.javaClass.simpleName
}
