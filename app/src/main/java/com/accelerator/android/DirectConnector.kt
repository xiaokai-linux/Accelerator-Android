package com.accelerator.android

import android.content.Context
import java.net.Socket

/**
 * 兜底直连 —— 对应 FastGithub `TunnelMiddleware.GetUpstreamEndPointsAsync` 的
 * `yield new DnsEndPoint(targetHost, targetPort)` 分支：不做任何 IP 干预，原样交给系统网络栈。
 *
 * 安卓上要点：VPN 已开启时，本进程的 Socket 也会落入 VPN 路由，因此必须先 `protect()`，
 * 让内核从物理网卡直接发出，否则回环死锁。
 */
internal object DirectConnector {

    private const val CONNECT_TIMEOUT_MS = 8_000

    /**
     * 尝试用给定地址连出去。
     * @return 成功返回受保护的 Socket，全失败返回 null
     */
    fun connect(connector: Connector, addresses: Array<java.net.InetAddress>, port: Int): Socket? {
        var last: Exception? = null
        for (a in addresses) {
            try {
                return connector.connect(a, port)
            } catch (e: Exception) {
                last = e
                Diag.d("DirectConnector", "连接 ${a.hostAddress}:$port 失败 ${describeError(e)}")
            }
        }
        if (last != null) return null
        return null
    }

    /** 先按域名解析，再逐个尝试 */
    fun connectByName(connector: Connector, host: String, port: Int, ipv6: Boolean): Socket? {
        val addrs = try {
            java.net.InetAddress.getAllByName(host)
        } catch (e: Exception) {
            Diag.d("DirectConnector", "解析 $host 失败: ${describeError(e)}")
            return null
        }.filter { ipv6 || it.address.size == 4 }
            .ifEmpty { java.net.InetAddress.getAllByName(host).toList() }
            .toTypedArray()
        return connect(connector, addrs, port)
    }

    fun describe(context: Context): String = "直连超时 ${CONNECT_TIMEOUT_MS}ms，绕过 VPN（protect）"
}
