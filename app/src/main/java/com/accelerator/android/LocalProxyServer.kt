package com.accelerator.android

import android.content.Context
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 本地 HTTP 正向代理 —— 对应 FastGithub 的 `ListenHttpProxy`（Kestrel 上 `http://localhost:38457`）。
 *
 * 只监听 127.0.0.1（不对外暴露），每个进来的连接交给一个 [ProxySession] 处理，
 * 成功后变成一条 [ProxyConnection] 双向转发。
 */
internal class LocalProxyServer(
    private val context: Context,
    private val dns: DohLiteClient,
    private val selector: IpSelector,
    private val connectors: ConnectorSupport,
    ipv6: Boolean
) {

    private val acceptPool = Executors.newCachedThreadPool { r -> Thread(r, "proxy-accept").apply { isDaemon = true } }
    private val workerPool = Executors.newCachedThreadPool { r -> Thread(r, "proxy-worker").apply { isDaemon = true } }
    private val sweeper: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "proxy-sweeper").apply { isDaemon = true }
    }
    private val live = ConcurrentHashMap<ProxyConnection, Boolean>()
    private val ipv6Enabled = ipv6

    @Volatile private var serverSocket: java.net.ServerSocket? = null
    @Volatile private var running = false

    var port: Int = 0
        private set

    @Volatile var sessionCount = 0L
        private set
    val errorCount = AtomicLong(0)

    /** 启动代理，返回实际监听端口（系统随机分配，避免与其他 App 抢占）。 */
    fun start(): Int {
        stop()
        val ss = java.net.ServerSocket()
        ss.reuseAddress = true
        ss.bind(java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 128)
        // 必须 protect：否则本进程连 127.0.0.1 也会被 VPN 接管，形成死循环
        vpnProtectAny(ss)
        serverSocket = ss
        port = ss.localPort
        running = true
        Diag.i(TAG, "本地代理启动 127.0.0.1:$port")

        acceptPool.execute {
            while (running) {
                try {
                    val client = ss.accept()
                    sessionCount++
                    workerPool.execute { handle(client) }
                } catch (e: Exception) {
                    if (running) Diag.d(TAG, "accept 退出: ${e.message}")
                }
            }
        }
        sweeper.scheduleWithFixedDelay({ sweep() }, 30, 30, TimeUnit.SECONDS)
        return port
    }

    private fun handle(client: java.net.Socket) {
        val session = ProxySession(
            client = client,
            dns = dns,
            selector = selector,
            connectors = connectors,
            ipv6Enabled = ipv6Enabled
        )
        val conn = session.run()
        if (conn != null) {
            live[conn] = true
            val worker = workerPool
            worker.execute {
                try {
                    conn.run()
                } finally {
                    live.remove(conn)
                }
            }
        } else {
            errorCount.incrementAndGet()
        }
    }

    /** 每 30 秒清理已关闭或存活过久的连接 */
    private fun sweep() {
        val now = System.currentTimeMillis()
        for (c in live.keys.toList()) {
            if (c.isClosed() || now - c.startedAt > MAX_CONNECTION_LIFE) {
                c.close()
                live.remove(c)
            }
        }
    }

    fun activeCount(): Int = live.keys.count { !it.isClosed() }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        live.keys.toList().forEach { it.close() }
        live.clear()
    }

    fun shutdown() {
        stop()
        acceptPool.shutdownNow()
        workerPool.shutdownNow()
        sweeper.shutdownNow()
        ProxyConnection.closeAll()
    }

    companion object {
        private const val TAG = "LocalProxy"
        private const val MAX_CONNECTION_LIFE = 30 * 60_000L
    }
}
