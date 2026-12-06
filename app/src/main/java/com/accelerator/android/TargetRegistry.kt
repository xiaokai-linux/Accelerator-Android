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

    /**
     * 单个目标的统计。
     *
     * 注意：不能用 data class 把 @Volatile 写在主构造参数上
     * （Kotlin 明确禁止），所以改成普通类 + 属性体内声明。
     */
    class Stat(val host: String, val port: Int) {
        val count = AtomicLong(0)
        val fail = AtomicLong(0)

        @Volatile var lastIp: String = ""
        @Volatile var lastMs: Long = 0L
    }

    private val map = ConcurrentHashMap<String, Stat>()

    val acceleratedTotal = AtomicLong(0)
    val bypassTotal = AtomicLong(0)
    val bytesTotal = AtomicLong(0)

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var pendingNotify = false
    @Volatile var onChanged: (() -> Unit)? = null

    /**
     * 取或建一个 Stat。
     * 不用 ConcurrentHashMap.getOrPut：Kotlin 对并发 Map 的 getOrPut 在
     * 返回 null 时行为不确定，改用 computeIfAbsent 更稳。
     */
    private fun stat(host: String, port: Int): Stat =
        map.computeIfAbsent("$host:$port") { Stat(host, port) } ?: Stat(host, port)

    fun recordOk(host: String, port: Int, ip: String, elapsedMs: Long) {
        val s = stat(host, port)
        s.count.incrementAndGet()
        s.lastIp = ip
        s.lastMs = elapsedMs
        acceleratedTotal.incrementAndGet()
        scheduleNotify()
    }

    fun recordFail(host: String, port: Int) {
        val s = stat(host, port)
        s.fail.incrementAndGet()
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
        map.values
            .sortedWith(compareByDescending<Stat> { it.count.get() }.thenByDescending { it.lastMs })
            .take(limit)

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
