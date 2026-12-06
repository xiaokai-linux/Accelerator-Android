package com.accelerator.android

import android.content.Context
import java.net.InetSocketAddress
import java.net.Socket

/**
 * HTTP 请求头解析器 —— 对应 FastGithub 的 `HttpProxyMiddleware`（用 Kestrel 的 HttpParser）。
 *
 * 只解析"首行 + 若干头"，不解析实体，也不做 chunked 解码：
 * 我们只关心目标 host:port，之后的字节原样透传。
 */
internal object HttpHeadParser {

    data class Target(val host: String, val port: Int)

    /** 最多读 16 KiB，防止恶意请求坨住内存 */
    private const val MAX_HEAD = 16 * 1024
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 15_000

    /** 读取一个完整的 HTTP 头块；返回 null 表示连接已断开或超时 */
    fun readHead(socket: Socket): String? {
        socket.soTimeout = READ_TIMEOUT_MS
        val input = socket.getInputStream()
        val buf = ByteArray(MAX_HEAD)
        var len = 0
        while (len < MAX_HEAD) {
            val n = input.read(buf, len, MAX_HEAD - len)
            if (n < 0) return if (len > 0) String(buf, 0, len, Charsets.ISO_8859_1) else null
            len += n
            val end = indexOfHeadEnd(buf, len)
            if (end > 0) return String(buf, 0, end, Charsets.ISO_8859_1)
        }
        return null
    }

    /**
     * 从请求头首行推断目标主机。
     * 支持：
     *   - CONNECT host:port  (HTTPS 代理)
     *   - GET http://host/path  (绝对 URI)
     *   - GET /path + Host: host  (经 Host 头)
     */
    fun parseTarget(head: String): Target? {
        val firstLine = head.substringBefore("\r\n").substringBefore('\n').trim()
        if (firstLine.isEmpty()) return null
        val parts = firstLine.split(' ')
        val method = parts.getOrNull(0)?.uppercase() ?: return null
        val target = parts.getOrNull(1) ?: return null

        return when {
            method == "CONNECT" -> parseHostPort(target, defaultPort = 443)

            target.startsWith("http://") || target.startsWith("https://") -> {
                val port = if (target.startsWith("https://")) 443 else 80
                val hostPart = target.substringAfter("://").substringBefore('/').substringBefore('?')
                parseHostPort(hostPart, port)
            }

            else -> {
                // 从 Host 头拿
                val hostHeader = head.lineSequence()
                    .firstOrNull { it.startsWith("Host:", ignoreCase = true) }
                    ?.substringAfter(':')?.trim()
                if (hostHeader.isNullOrEmpty()) null
                else parseHostPort(hostHeader, defaultPort = 80)
            }
        }
    }

    private fun parseHostPort(raw: String, defaultPort: Int): Target? {
        var s = raw.trim().removePrefix("[").let { it }
        return when {
            raw.startsWith("[") -> {
                // IPv6 字面量：[::1]:443
                val end = raw.indexOf(']')
                val host = raw.substring(1, end)
                val rest = raw.substring(end + 1).removePrefix(":")
                val port = rest.toIntOrNull() ?: defaultPort
                Target(host, port)
            }
            raw.count { it == ':' } > 1 -> {
                // 不带方括号的 IPv6
                Target(raw, defaultPort)
            }
            raw.contains(':') -> {
                val host = raw.substringBeforeLast(':')
                val port = raw.substringAfterLast(':').toIntOrNull() ?: defaultPort
                Target(host, port)
            }
            else -> Target(s, defaultPort)
        }
    }

    private fun indexOfHeadEnd(buf: ByteArray, len: Int): Int {
        // 优先 \r\n\r\n
        var i = 3
        while (i < len) {
            if (buf[i - 3] == 13.toByte() && buf[i - 2] == 10.toByte() &&
                buf[i - 1] == 13.toByte() && buf[i] == 10.toByte()
            ) return i + 1
            i++
        }
        // 退回 \n\n
        i = 1
        while (i < len) {
            if (buf[i - 1] == 10.toByte() && buf[i] == 10.toByte()) return i + 1
            i++
        }
        return -1
    }

    /**
     * 连接上游（带超时）。失败返回 null，由调用方回 502。
     */
    fun connect(host: String, port: Int): Socket? = try {
        Socket().apply {
            tcpNoDelay = true
            connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
        }
    } catch (e: Exception) {
        null
    }

    fun describe(context: Context): String =
        "解析目标：CONNECT / 绝对 URI / Host 头，上限 ${MAX_HEAD / 1024} KiB"
}
