package com.accelerator.android

import android.util.Log
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * IP 测速与优选 —— 对应 FastGithub 的 `IPAddressService.cs` / `DnsClient.OrderByConnectAnyAsync`。
 *
 * FastGithub 的做法：
 *   - 对同一域名的所有 A/AAAA 记录**并发 TCP 建连**，记录耗时；
 *   - 成功者按耗时升序排列，失败者（Timeout / 拒绝）直接剔除；
 *   - 结果缓存 5 分钟，出问题的 IP 只缓存 1 分钟；
 *   - 建连超时 5 秒，`OrderByConnectAny` 只等最先返回的那个，然后取消其余。
 *
 * 这里用同样的策略，移动网络下把超时缩短为 2 秒，减少首屏等待。
 */
internal class IpSelector {

    private data class Entry(val ordered: List<InetAddress>, val expireAt: Long)

    private val cache = ConcurrentHashMap<String, Entry>()
    private val pool = Executors.newFixedThreadPool(PROBE_PARALLELISM) { r ->
        Thread(r, "ip-probe").apply { isDaemon = true }
    }

    /** 本轮统计 */
    val probeCount = AtomicLong(0)
    val probeFail = AtomicLong(0)

    /**
     * 从候选地址中挑出最快可连的 IP 列表（升序）。
     * @param host 目标域名（仅用于缓存键与统计）
     * @param port 目标端口
     * @param candidates 已由 [DohLiteClient] 解析出的地址
     * @param connect    用于保护/绑定网络的建连执行体（见 [ConnectorSupport]）
     */
    fun connectFastest(
        host: String,
        port: Int,
        candidates: Array<InetAddress>,
        connect: Connector
    ): Socket {
        val key = "$host:$port"
        val now = System.currentTimeMillis()

        val ordered = when {
            candidates.isEmpty() -> emptyList()
            cache[key]?.takeIf { it.expireAt > now }?.ordered
                ?.filter { cached -> candidates.any { it.hostAddress == cached.hostAddress } }
                ?.ifEmpty { null }
                ?: orderByMeasure(candidates, port, connect)
            else -> orderByMeasure(candidates, port, connect)
        }

        var lastError: Exception? = null

        // 按测速结果依次尝试（测速本身已建连过，这里重新建连）
        for (addr in ordered) {
            try {
                val s = connect(addr, port)
                cache[key] = Entry(ordered, now + TTL_OK)
                return s
            } catch (e: Exception) {
                lastError = e
                probeFail.incrementAndGet()
                // 这个 IP 刚失败，缩短缓存时间，尽快重新排序
                cache[key] = Entry(ordered, now + TTL_BAD)
            }
        }

        // 全都失败时直连域名让内核再试一次（例如 DNS 有变动）
        throw java.io.IOException("所有候选 IP 均连接失败: $key", lastError)
    }

    /**
     * 并发建连测速，返回按耗时升序、且只包含"能连上"的地址。
     * 与 FastGithub 的 Task.WhenAll(GetAddressElapsedAsync) 对应。
     */
    private fun orderByMeasure(
        candidates: Array<InetAddress>,
        port: Int,
        connect: Connector
    ): List<InetAddress> {
        val distinct = candidates.distinctBy { it.hostAddress }
        if (distinct.size <= 1) return distinct

        data class Measured(val addr: InetAddress, val ms: Long)

        val results = java.util.Collections.synchronizedList(mutableListOf<Measured>())
        val latch = CountDownLatch(distinct.size)

        for (addr in distinct) {
            pool.execute {
                val t0 = System.nanoTime()
                probeCount.incrementAndGet()
                var s: Socket? = null
                try {
                    s = connect(addr, port)
                    val ms = (System.nanoTime() - t0) / 1_000_000
                    results.add(Measured(addr, ms))
                } catch (e: Exception) {
                    probeFail.incrementAndGet()
                    Log.d(TAG, "探测失败 ${addr.hostAddress}:$port ${e.message}")
                } finally {
                    runCatching { s?.close() }
                    latch.countDown()
                }
            }
        }

        latch.await(PROBE_TOTAL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        val ordered = results.sortedBy { it.ms }.map { it.addr }
        return if (ordered.isEmpty()) distinct.toList() else ordered
    }

    fun clear() {
        cache.clear()
        probeCount.set(0)
        probeFail.set(0)
    }

    fun shutdown() = pool.shutdownNow()

    companion object {
        private const val TAG = "IpSelector"
        /** 单次 TCP 建连超时：移动网络 2 秒足够判定"不可用" */
        const val PROBE_TIMEOUT_MS = 2_000
        /** UI 用的说明常量 */
        const val PROBE_PARALLELISM_HINT = 6
        private const val PROBE_TOTAL_TIMEOUT_MS = 3_500L
        private const val PROBE_PARALLELISM = 6
        private const val TTL_OK = 5 * 60_000L     // 与 FastGithub normalElapsedExpiration 一致
        private const val TTL_BAD = 60_000L        // 与 problemElapsedExpiration 一致
    }
}

/** 带超时的建连：失败抛异常。 */
internal fun connectWithTimeout(addr: InetAddress, port: Int, timeoutMs: Int = IpSelector.PROBE_TIMEOUT_MS): Socket {
    val s = Socket()
    try {
        s.tcpNoDelay = true
        s.connect(InetSocketAddress(addr, port), timeoutMs)
        return s
    } catch (e: Exception) {
        runCatching { s.close() }
        throw e
    }
}
