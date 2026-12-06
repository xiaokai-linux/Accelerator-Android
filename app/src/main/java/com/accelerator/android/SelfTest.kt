package com.accelerator.android

import android.content.Context
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 自检引擎 —— 对应 FastGithub 启动时对代理配置的检查（`AppHostedService.CheckFastGithubProxyAsync`）。
 *
 * 对每个代表域名，跑两条路径并计时：
 *   A. 系统解析（运营商 DNS）→ 直连
 *   B. 本 App 的纯净解析（DoT）→ 并发测速 → 最优 IP → 直连
 * 右侧明显更快或左侧失败，就能直观说明"加速生效"。
 */
internal class SelfTest(context: Context) {

    data class Result(
        val host: String,
        val port: Int,
        val systemMs: Long = -1,
        val systemIp: String = "—",
        val accelMs: Long = -1,
        val accelIp: String = "—",
        val candidates: Int = 0,
        val note: String = ""
    )

    private val dns = DohLiteClient(context)
    private val selector = IpSelector()
    private val pool = Executors.newFixedThreadPool(4) { r -> Thread(r, "selftest").apply { isDaemon = true } }

    fun run(): List<Result> {
        val targets = TARGETS
        val results = arrayOfNulls<Result>(targets.size)
        val latch = CountDownLatch(targets.size)
        targets.forEachIndexed { idx, (host, port) ->
            pool.execute {
                try {
                    results[idx] = checkOne(host, port)
                } catch (e: Exception) {
                    results[idx] = Result(host, port, note = describeError(e))
                } finally {
                    latch.countDown()
                }
            }
        }
        latch.await(20, TimeUnit.SECONDS)
        val list = results.filterNotNull()
        for (r in list) {
            Diag.status(r.host, if (r.accelMs > 0) fmtMs(r.accelMs) else "失败")
        }
        return list
    }

    private fun checkOne(host: String, port: Int): Result {
        // A：系统路径
        var sysMs = -1L
        var sysIp = "—"
        try {
            val addrs = InetAddress.getAllByName(host)
            val a = addrs.firstOrNull { it.address.size == 4 } ?: addrs.firstOrNull()
            if (a != null) {
                sysIp = a.hostAddress ?: "—"
                val t0 = System.nanoTime()
                Socket().use { it.connect(InetSocketAddress(a, port), TIMEOUT) }
                sysMs = (System.nanoTime() - t0) / 1_000_000
            }
        } catch (_: Exception) {
        }

        // B：加速路径
        var accMs = -1L
        var accIp = "—"
        var count = 0
        var note = ""
        try {
            val addrs = dns.resolve(host)
            count = addrs.size
            if (addrs.isEmpty()) {
                note = "纯净解析无结果"
            } else {
                val connectors = ConnectorSupport(null, null as android.net.Network?)
                val t0 = System.nanoTime()
                val s = selector.connectFastest(host, port, addrs, connectors.connector(TIMEOUT))
                accMs = (System.nanoTime() - t0) / 1_000_000
                accIp = (s.remoteSocketAddress as? InetSocketAddress)?.address?.hostAddress ?: "—"
                runCatching { s.close() }
            }
        } catch (e: Exception) {
            note = describeError(e)
        }
        return Result(host, port, sysMs, sysIp, accMs, accIp, count, note)
    }

    fun shutdown() {
        pool.shutdownNow()
        selector.shutdown()
    }

    companion object {
        private const val TIMEOUT = 3_000

        /** 与 GitHub 访问最相关的代表域名 */
        val TARGETS = listOf(
            "github.com" to 443,
            "api.github.com" to 443,
            "codeload.github.com" to 443,
            "objects.githubusercontent.com" to 443,
        )
    }
}
