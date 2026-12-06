package com.accelerator.android

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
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
 *  3. 主机名校验同时比对 SAN（通配符按 RFC 6125：`*.github.com` 只匹配一级子域）。
 */
internal object TlsEngine {

    private val systemFactory: SSLSocketFactory by lazy {
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, null, SecureRandom())
        ctx.socketFactory
    }

    /** Android 的默认 TrustManager，只认系统根证书。 */
    val systemTrustManager: X509TrustManager by lazy {
        val tmf = javax.net.ssl.TrustManagerFactory.getInstance("X509")
        tmf.init(null as java.security.KeyStore?)
        tmf.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
            ?: throw IllegalStateException("没有可用的 X509TrustManager")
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
        ssl.enabledProtocols = ssl.enabledProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }
            .ifEmpty { ssl.enabledProtocols }.toTypedArray()
        ssl.soTimeout = timeoutMs
        ssl.startHandshake()

        val cert = ssl.session.peerCertificates.firstOrNull() as? X509Certificate
            ?: throw IOException("TLS 对端未提供证书")
        verifyHostName(cert, sniHost)
        return ssl
    }

    /** 严格的域名 → 证书校验（等价于 HostnameVerifier 默认实现）。 */
    @Throws(IOException::class)
    fun verifyHostName(cert: X509Certificate, host: String) {
        val verifier = HttpsURLConnection.getDefaultHostnameVerifier()
        val wrapped = SessionShim(cert)
        if (!verifier.verify(host, wrapped)) {
            // 某些 ROM 的默认实现不完整的兜底：自行按 SAN 匹配
            if (!matchSan(cert, host)) {
                throw IOException("证书域名不匹配: $host")
            }
        }
    }

    private fun matchSan(cert: X509Certificate, host: String): Boolean {
        val h = host.lowercase().trimEnd('.')
        val sans = runCatching { cert.subjectAlternativeNames }.getOrNull() ?: return false
        for (entry in sans) {
            // 类型 2 = DNS，7 = IP
            val type = entry.getOrNull(0) as? Int ?: continue
            val value = entry.getOrNull(1)?.toString() ?: continue
            if (type == 2) {
                val p = value.lowercase().trimEnd('.')
                if (p == h) return true
                if (p.startsWith("*.")) {
                    val suffix = p.substring(1) // ".github.com"
                    if (h.endsWith(suffix) && h.length > suffix.length &&
                        h.substring(0, h.length - suffix.length).none { it == '.' }
                    ) return true
                }
            } else if (type == 7 && value == h) {
                return true
            }
        }
        return false
    }

    /** 供 HostnameVerifier.verify 使用的极简 SSLSession。 */
    private class SessionShim(private val cert: X509Certificate) : javax.net.ssl.SSLSession {
        override fun getPeerCertificates(): Array<java.security.cert.Certificate> = arrayOf(cert)
        override fun getCipherSuite(): String = "TLS"
        override fun getProtocol(): String = "TLSv1.3"
        override fun getPeerHost(): String = ""
        override fun getPeerPort(): Int = 443
        override fun getSessionContext(): javax.net.ssl.SSLSessionContext = DummyCtx
        override fun getPeerPrincipal(): java.security.Principal? = cert.subjectDN
        override fun getLocalPrincipal(): java.security.Principal? = null
        override fun getLocalCertificates(): Array<java.security.cert.Certificate>? = null
        override fun getCreationTime(): Long = 0L
        override fun getLastAccessedTime(): Long = 0L
        override fun getValue(name: String?): Any? = null
        override fun getValueNames(): Array<String> = emptyArray()
        override fun getId(): ByteArray = ByteArray(0)
        override fun invalidate() {}
        override fun isValid(): Boolean = true
        override fun putValue(name: String?, value: Any?) {}
        override fun removeValue(name: String?): Any? = null
        // 注意：getRequestedServerNames 是 API 24 才加入的方法，
        // 本工程 minSdk=23，因此不能在这里覆盖它（否则 23 上会 NoClassDefFoundError）。
        // 默认 HostnameVerifier 也不依赖它。
    }

    private object DummyCtx : javax.net.ssl.SSLSessionContext {
        override fun getSession(host: String?, port: Int, sslSession: javax.net.ssl.SSLSession?) {}
        override fun getSession(id: ByteArray?): javax.net.ssl.SSLSession? = null
        override fun getIds(): Array<ByteArray> = emptyArray()
        override fun getSessionCacheSize(): Int = 0
        override fun getSessionTimeout(): Int = 0
        override fun setSessionCacheSize(size: Int) {}
        override fun setSessionTimeout(seconds: Int) {}
    }

    /** 是否为"证书/握手不可恢复"的错误（换 IP 重试通常有用）。 */
    fun isRetriable(e: Throwable): Boolean =
        e is IOException && e !is java.net.SocketTimeoutException
}
