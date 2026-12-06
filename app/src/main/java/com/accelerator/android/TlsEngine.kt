package com.accelerator.android

import java.io.IOException
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

/**
 * TLS 工具 —— 对应 FastGithub `HttpClientHandler.cs` 中的"按域名握手 + 严格校验证书"。
 *
 * 原则：
 *  1. 上游证书**严格校验**（系统 CA + 主机名），绝不 blanket-trust，否则加速器会变成 MitM 靶点；
 *  2. 只保留 TLSv1.2 / TLSv1.3；
 *  3. 主机名校验自行比对 SAN（通配符按 RFC 6125：`*.github.com` 只匹配一级子域），
 *     并回退比对 CN，不依赖 HostnameVerifier + 自造 SSLSession（那个接口的方法签名
 *     在不同 Android/JDK 版本间不一致，自己模拟容易出错）。
 */
internal object TlsEngine {

    private val systemFactory: SSLSocketFactory by lazy {
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, null, SecureRandom())
        ctx.socketFactory
    }

    /**
     * 在已建连的 TCP Socket 上完成 TLS 客户端握手。
     *
     * @param raw     已 connect() 的原始 Socket
     * @param sniHost 用作 SNI 且用于证书校验的域名
     */
    @Throws(IOException::class)
    fun wrapClient(raw: Socket, sniHost: String, timeoutMs: Int = 10_000): SSLSocket {
        val ssl = systemFactory.createSocket(raw, sniHost, raw.port, true) as SSLSocket
        val ok = ssl.enabledProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }
        if (ok.isNotEmpty()) ssl.enabledProtocols = ok.toTypedArray()
        ssl.soTimeout = timeoutMs
        ssl.startHandshake()

        // 证书链校验由系统 TrustManager 在握手时完成；
        // 这里补上它不做的**主机名校验**。
        val cert = ssl.session.peerCertificates.firstOrNull() as? X509Certificate
            ?: throw IOException("TLS 对端未提供证书")
        if (!matchesHost(cert, sniHost)) {
            runCatching { ssl.close() }
            throw IOException("证书域名不匹配: 期望 $sniHost")
        }
        return ssl
    }

    /**
     * 严格主机名校验：先查 SAN，再回退 CN。
     */
    fun matchesHost(cert: X509Certificate, host: String): Boolean {
        val h = host.trimEnd('.').lowercase()

        // 1) SAN
        val sans = runCatching { cert.subjectAlternativeNames }.getOrNull()
        if (sans != null) {
            for (entry in sans) {
                if (entry.size < 2) continue
                val type = entry[0] as? Int ?: continue
                val value = entry[1]?.toString() ?: continue
                when (type) {
                    2 -> if (dnsMatch(value, h)) return true   // dNSName
                    7 -> if (value.equals(h, ignoreCase = true)) return true // iPAddress
                }
            }
        }

        // 2) 回退确 CN（部分老证书只有 CN）
        return runCatching {
            val cn = cert.subjectX500Principal.name
                .split(',')
                .firstOrNull { it.trim().startsWith("CN=", ignoreCase = true) }
                ?.substringAfter('=')
                ?.trim()
            cn != null && dnsMatch(cn, h)
        }.getOrDefault(false)
    }

    /** 通配符按 RFC 6125：*.x.com 只匹配一级子域 */
    private fun dnsMatch(pattern: String, host: String): Boolean {
        val p = pattern.trimEnd('.').lowercase()
        if (p == host) return true
        if (!p.startsWith("*.")) return false
        val suffix = p.substring(1)          // ".github.com"
        if (!host.endsWith(suffix)) return false
        val prefix = host.substring(0, host.length - suffix.length)
        return prefix.isNotEmpty() && !prefix.contains('.')
    }
}
