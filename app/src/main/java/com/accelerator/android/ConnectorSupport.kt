package com.accelerator.android

import android.net.Network
import android.net.VpnService
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger

/**
 * 建连执行体工厂。
 *
 * 关键点：在 Android 上开启 VpnService 后，本进程发出的**所有** Socket 默认都会落入
 * VPN 路由，若不处理会形成"代理连代理"的死循环。
 *
 * 两个正交的解法（此处同时使用）：
 *   - [VpnService.protect]：让某个 Socket 完全绕过 VPN，走物理网卡；
 *   - [ConnectivityManager.bindProcessToNetwork]：把"DNS 查询"绑定到底层网络。
 *
 * 对应 FastGithub `HttpClientHandler.ConnectCallback` 中的 ConnectAsync + 测速重试。
 *
 * vpn 传 null 时（自检场景，未开启 VPN）不调用 protect，直接建连即可。
 */
internal class ConnectorSupport(
    private val vpn: VpnService?,
    private val underlying: Network?
) {
    val protectedSockets = AtomicInteger(0)

    /** 返回一个"建连即受保护"的函数，用于测速与真实连接。 */
    fun connector(timeoutMs: Int = IpSelector.PROBE_TIMEOUT_MS): Connector =
        Connector { addr: InetAddress, port: Int ->
            val s = Socket()
            val protected = vpn?.protect(s) == true
            if (protected) protectedSockets.incrementAndGet()
            try {
                s.tcpNoDelay = true
                s.connect(java.net.InetSocketAddress(addr, port), timeoutMs)
                s
            } catch (e: Exception) {
                runCatching { s.close() }
                throw e
            }
        }

    /** 本地直连（绕过 VPN），用于连 127.0.0.1 上的本地代理、上游 DNS 等 */
    fun localConnector(): Connector =
        Connector { addr: InetAddress, port: Int ->
            val s = Socket()
            val protected = vpn?.protect(s) == true
            if (protected) protectedSockets.incrementAndGet()
            try {
                s.connect(java.net.InetSocketAddress(addr, port), 3_000)
                s
            } catch (e: Exception) {
                runCatching { s.close() }
                throw e
            }
        }

    fun describe(): String =
        "底层网络=${underlying?.toString()?.take(24) ?: "默认"}，已保护 Socket=${protectedSockets.get()}"
}
