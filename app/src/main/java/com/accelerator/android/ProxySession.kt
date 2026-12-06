package com.accelerator.android

import android.util.Log
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * 一次代理会话 —— 对应 FastGithub 的 `TunnelMiddleware.cs` + `HttpProxyMiddleware.cs`。
 *
 * 处理流程（与 Kestrel 上的中间件顺序一致）：
 *
 *   TCP 连接进入
 *     └─ 读请求头
 *         ├─ CONNECT host:port
 *         │    ├─ 命中清单：纯净解析 → 并发测速 → 最优 IP 建连
 *         │    └─ 未命中  ：protect() 后绕过 VPN 直连
 *         │    └─ 回 "200 Connection Established"，之后字节透明转发
 *         └─ 普通 HTTP（绝对 URI / Host 头）
 *              └─ 同上去掉代理头后转发
 *
 * 全程**不解密 TLS**，流量内容对本 App 不可见。
 */
internal class ProxySession(
    private val client: Socket,
    private val dns: DohLiteClient,
    private val selector: IpSelector,
    private val connectors: ConnectorSupport,
    private val ipv6Enabled: Boolean
) {

    /** 返回已建立的连接；失败返回 null（此时客户端已被关闭或已写过错误响应）。 */
    fun run(): ProxyConnection? {
        val t0 = System.currentTimeMillis()
        try {
            client.tcpNoDelay = true

            val head = HttpHeadParser.readHead(client)
            if (head == null) {
                ProxyConnection.safeClose(client)
                return null
            }

            val target = HttpHeadParser.parseTarget(head)
            if (target == null) {
                writeError(client, "400 Bad Request", "无法解析目标主机")
                return null
            }
            if (target.host.isBlank()) {
                writeError(client, "400 Bad Request", "目标主机为空")
                return null
            }

            val isConnect = head.startsWith("CONNECT ", ignoreCase = true)
            val elapsedStart = System.currentTimeMillis()
            val upstream = openUpstream(target.host, target.port, elapsedStart)

            if (upstream == null) {
                writeError(client, "502 Bad Gateway", "上游 ${target.host}:${target.port} 不可达")
                return null
            }

            if (isConnect) {
                val ok = "HTTP/1.1 200 Connection Established\r\n" +
                    "Proxy-Agent: Accelerator-Android/1.0\r\n\r\n"
                val out = client.getOutputStream()
                out.write(ok.toByteArray(Charsets.ISO_8859_1))
                out.flush()
            } else {
                // 普通 HTTP：把绝对 URI 改写成相对路径、去掉代理专用头
                val rewritten = rewriteHttpHead(head, target)
                val out = upstream.getOutputStream()
                out.write(rewritten.toByteArray(Charsets.ISO_8859_1))
                out.flush()
            }

            client.soTimeout = 0
            upstream.soTimeout = 0
            val conn = ProxyConnection.pipe(client, upstream)
            Diag.d(
                TAG,
                "会话建立 ${target.host}:${target.port} ${if (isConnect) "CONNECT" else "HTTP"}" +
                    " 用时 ${System.currentTimeMillis() - t0}ms"
            )
            return conn
        } catch (e: SocketTimeoutException) {
            Diag.d(TAG, "读请求头超时")
            ProxyConnection.safeClose(client)
            return null
        } catch (e: Exception) {
            Log.d(TAG, "代理失败: ${e.message}")
            runCatching { writeError(client, "502 Bad Gateway", describeError(e)) }
            ProxyConnection.safeClose(client)
            return null
        }
    }

    /** 打开到目标的连接：命中清单走加速，否则 bypass。 */
    private fun openUpstream(host: String, port: Int, startMs: Long): Socket? {
        val literal = isIpLiteral(host)
        if (!literal && DomainCatalog.shouldAccelerate(host)) {
            try {
                var addrs = dns.resolve(host)
                if (!ipv6Enabled) {
                    addrs = addrs.filter { it.address.size == 4 }.toTypedArray().ifEmpty { addrs }
                }
                if (addrs.isEmpty()) throw IOException("纯净解析无结果")

                val socket = selector.connectFastest(host, port, addrs, connectors.connector())
                val ip = (socket.remoteSocketAddress as? InetSocketAddress)?.address?.hostAddress ?: "?"
                TargetRegistry.recordOk(host, port, ip, System.currentTimeMillis() - startMs)
                return socket
            } catch (e: Exception) {
                TargetRegistry.recordFail(host, port)
                Diag.d(TAG, "加速失败，回退直连 $host:$port -> ${describeError(e)}")
                // 不 return，继续走 bypass（与 FastGithub"所有 IP 都连不上就放过"一致）
            }
        }

        // 未命中清单 / 加速失败：protect 后直连（绕过 VPN）
        return try {
            val addresses = if (literal) {
                arrayOf(InetAddress.getByName(host))
            } else {
                // 直连也用系统解析（尊重当前网络策略）
                runCatching { InetAddress.getAllByName(host) }.getOrElse { arrayOf() }
            }
            val connector = connectors.connector()
            var last: Exception? = null
            for (a in addresses) {
                if (!ipv6Enabled && a.address.size != 4) continue
                try {
                    val s = connector.connect(a, port)
                    TargetRegistry.recordBypass()
                    return s
                } catch (e: Exception) {
                    last = e
                }
            }
            if (addresses.isEmpty()) {
                val s = connector.connect(InetAddress.getByName(host), port)
                TargetRegistry.recordBypass()
                return s
            }
            throw last ?: IOException("无可用地址")
        } catch (e: Exception) {
            Diag.d(TAG, "直连失败 $host:$port -> ${describeError(e)}")
            return null
        }
    }

    /** 把"GET http://h/p HTTP/1.1" 改写成"GET /p HTTP/1.1"，并过滤代理专用头。 */
    private fun rewriteHttpHead(head: String, target: HttpHeadParser.Target): String {
        val lines = head.split("\r\n").flatMap { it.split("\n") }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return head
        val parts = lines[0].split(' ')
        if (parts.size < 2) return head
        val uri = parts[1]
        val newTarget = if (uri.startsWith("http://") || uri.startsWith("https://")) {
            val after = uri.substringAfter("://")
            val idx = after.indexOf('/')
            if (idx < 0) "/" else after.substring(idx)
        } else uri

        val sb = StringBuilder()
        sb.append(parts[0]).append(' ').append(newTarget).append(' ')
            .append(parts.getOrNull(2) ?: "HTTP/1.1").append("\r\n")

        var hasHost = false
        for (h in lines.drop(1)) {
            val lower = h.lowercase()
            if (lower.startsWith("proxy-connection:") ||
                lower.startsWith("proxy-authorization:") ||
                lower.startsWith("proxy-authenticate:")
            ) continue
            if (lower.startsWith("host:")) hasHost = true
            sb.append(h).append("\r\n")
        }
        if (!hasHost) {
            sb.append("Host: ").append(if (target.port == 80) target.host else "${target.host}:${target.port}")
                .append("\r\n")
        }
        sb.append("\r\n")
        return sb.toString()
    }

    private fun writeError(socket: Socket, status: String, message: String) {
        runCatching {
            val body = "加速器: $message".toByteArray(Charsets.UTF_8)
            val head = "HTTP/1.1 $status\r\n" +
                "Content-Type: text/plain; charset=utf-8\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Connection: close\r\n\r\n"
            val out = socket.getOutputStream()
            out.write(head.toByteArray(Charsets.ISO_8859_1))
            out.write(body)
            out.flush()
        }
    }

    private fun isIpLiteral(host: String): Boolean =
        host.count { it == '.' } == 3 && host.all { it.isDigit() || it == '.' } || host.contains(':')

    companion object {
        private const val TAG = "ProxySession"
    }
}
