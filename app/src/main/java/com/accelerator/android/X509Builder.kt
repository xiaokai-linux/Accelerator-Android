package com.accelerator.android

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.cert.X509Certificate
import java.util.Date
import javax.security.auth.x500.X500Principal

/**
 * 极简 X.509 v3 证书生成器 —— 对应 FastGithub `CertGenerator.cs`（.NET 的 CertificateRequest）。
 *
 * Android 没有公开的 CertificateRequest API，这里直接手写 DER 编码，
 * **不引入任何第三方密码学库**（体积、合规都友好）。
 *
 * 生成的 CA 证书：
 *   - 版本 v3；
 *   - BasicConstraints CA=TRUE, pathLen=0（防止被用来签发下级 CA）；
 *   - KeyUsage = keyCertSign | cRLSign | digitalSignature；
 *   - SubjectKeyIdentifier = SHA-1(公钥)；
 *   - 签名算法 SHA256withRSA。
 *
 * 证书仅用于本地"调试/抓包对比"，默认不参与任何流量处理。
 */
internal object X509Builder {

    /** 生成自签 CA，并用自身公钥验证签名（自检，失败即抛异常）。 */
    fun buildCa(
        subject: X500Principal,
        privateKey: PrivateKey,
        publicKey: PublicKey,
        days: Int = 3650
    ): X509Certificate {
        val publicKeyEncoded = publicKey.encoded
        val tbs = buildTbsCertificate(subject, publicKeyEncoded, isCa = true, days = days)
        val sig = sign(tbs, privateKey)

        val certDer = sequence(
            tbs,
            algorithmIdentifier(),
            bitString(sig)
        )
        val cert = java.security.cert.CertificateFactory
            .getInstance("X.509")
            .generateCertificate(certDer.inputStream()) as X509Certificate
        cert.verify(publicKey) // 自检：签名必须可验证
        cert.publicKey // 触发解析
        return cert
    }

    /** 生成「由 CA 签发」的终端证书（预留：将来做 URL 改写时使用）。 */
    fun buildServer(
        caCert: X509Certificate,
        caKey: PrivateKey,
        domain: String,
        publicKey: PublicKey,
        days: Int = 397
    ): X509Certificate {
        val tbs = buildTbsCertificate(
            subject = X500Principal("CN=$domain"),
            publicKeyEncoded = publicKey.encoded,
            isCa = false,
            days = days,
            issuer = X500Principal(caCert.subjectDN.name),
            san = domain
        )
        val sig = sign(tbs, caKey)
        return java.security.cert.CertificateFactory.getInstance("X.509")
            .generateCertificate(sequence(tbs, algorithmIdentifier(), bitString(sig)).inputStream()) as X509Certificate
    }

    // ======================================================================

    private fun buildTbsCertificate(
        subject: X500Principal,
        publicKeyEncoded: ByteArray,
        isCa: Boolean,
        days: Int,
        issuer: X500Principal = subject,
        san: String? = null
    ): ByteArray {
        val notBefore = encodeTime(Date(System.currentTimeMillis() - 24L * 3600 * 1000))
        val notAfter = encodeTime(Date(System.currentTimeMillis() + days.toLong() * 24 * 3600 * 1000))
        val serial = BigInteger(64, java.security.SecureRandom()).abs().max(BigInteger.ONE)

        val extensions = ByteArrayOutputStream()
        // BasicConstraints
        extensions.write(extension(
            oid = OID_BASIC_CONSTRAINTS, critical = true,
            body = sequence(boolean(true), if (isCa) integer(0) else integer(0))
        ))
        // KeyUsage
        extensions.write(extension(
            oid = OID_KEY_USAGE, critical = true,
            body = keyUsage(isCa)
        ))
        // SubjectKeyIdentifier = SHA-1(SAN 编码的公钥比特串内容)（RFC 5280 §4.2.1.2）
        val ski = sha1(subjectKeyIdentifierOf(publicKeyEncoded))
        extensions.write(extension(
            oid = OID_SUBJECT_KEY_ID, critical = false,
            body = octetString(ski)
        ))
        // 终端证书附带 SAN
        if (san != null) {
            extensions.write(extension(
                oid = OID_SAN, critical = false,
                body = sequence(wrapBytes(0x82, san.toByteArray(Charsets.US_ASCII)))
            ))
        }
        val exts = extensions.toByteArray()

        return sequence(
            // version [0] EXPLICIT INTEGER 2
            wrapBytes(0xA0, integerBytes(2)),
            integerBytes(serial),
            algorithmIdentifier(),
            sequence(notBefore, notAfter),
            issuer.encoded,
            subject.encoded,
            publicKeyEncoded,
            // extensions [3] EXPLICIT SEQUENCE OF Extension
            wrapBytes(0xA3, sequence(exts))
        )
    }

    /** SubjectKeyIdentifier 的取值底料：公钥的 BIT STRING 内容 */
    private fun subjectKeyIdentifierOf(publicKeyEncoded: ByteArray): ByteArray {
        // publicKeyEncoded 是 SubjectPublicKeyInfo：SEQUENCE{ AlgorithmIdentifier, BIT STRING }
        var i = 0
        i += 1 // 0x30
        val len1 = readLen(publicKeyEncoded, i); i += len1.second
        // 跳过 AlgorithmIdentifier
        val len2 = readLen(publicKeyEncoded, i); i += len2.second + len2.first
        // BIT STRING
        i += 1
        val len3 = readLen(publicKeyEncoded, i); i += len3.second
        return publicKeyEncoded.copyOfRange(i + 1, i + len3.first) // 跳过 unused-bits 字节
    }

    private fun readLen(buf: ByteArray, at: Int): Pair<Int, Int> {
        val first = buf[at].toInt() and 0xFF
        if (first < 0x80) return first to 1
        val n = first and 0x7F
        var v = 0
        for (k in 1..n) v = (v shl 8) or (buf[at + k].toInt() and 0xFF)
        return v to (1 + n)
    }

    private fun keyUsage(isCa: Boolean): ByteArray {
        // BIT STRING，bit0 = digitalSignature, bit5 = keyCertSign, bit6 = cRLSign
        return if (isCa) {
            // 1100 0100 -> 0xC4，末尾 1 位未使用
            wrapBytes(0x03, byteArrayOf(0x01, 0xC4.toByte()))
        } else {
            // digitalSignature + keyEncipherment: 1010 0000 -> 0xA0
            wrapBytes(0x03, byteArrayOf(0x05, 0xA0.toByte()))
        }
    }

    private fun extension(oid: String, critical: Boolean, body: ByteArray): ByteArray =
        if (critical) sequence(oidBytes(oid), boolean(true), octetString(body))
        else sequence(oidBytes(oid), octetString(body))

    private fun algorithmIdentifier(): ByteArray =
        sequence(oidBytes(OID_SHA256_WITH_RSA), wrapBytes(0x05, ByteArray(0)))

    private fun sign(tbs: ByteArray, key: PrivateKey): ByteArray {
        val sig = Signature.getInstance("SHA256withRSA")
        sig.initSign(key)
        sig.update(tbs)
        return sig.sign()
    }

    // ---------------- DER 基础组件 ----------------
    //
    // 注意：这里刻意把"打包多个元素"和"包一个已编码的 body"拆成两个**不同名字**的函数。
    // 若都用 derArray(tag, vararg items) 与 derArray(tag, body: ByteArray) 重载，
    // 调用 derArray(0x06, someByteArray) 会产生重载歧义（Kotlin 无法决定走哪个）。

    /** 把多个已编码的 DER 元素拼成一个 TLV */
    private fun wrapItems(tag: Int, vararg items: ByteArray): ByteArray {
        val bos = ByteArrayOutputStream()
        for (item in items) bos.write(item)
        return wrapBytes(tag, bos.toByteArray())
    }

    /** 把一段原始字节包成一个 TLV */
    private fun wrapBytes(tag: Int, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val len = body.size
        when {
            len < 0x80 -> out.write(len)
            len < 0x100 -> { out.write(0x81); out.write(len) }
            len < 0x10000 -> { out.write(0x82); out.write(len ushr 8); out.write(len and 0xFF) }
            else -> { out.write(0x83); out.write(len ushr 16); out.write((len ushr 8) and 0xFF); out.write(len and 0xFF) }
        }
        out.write(body)
        return out.toByteArray()
    }

    private fun sequence(vararg items: ByteArray): ByteArray = wrapItems(0x30, *items)
    private fun boolean(b: Boolean): ByteArray = wrapBytes(0x01, byteArrayOf(if (b) 0xFF.toByte() else 0x00.toByte()))
    private fun integer(v: Int): ByteArray = integerBytes(v)
    private fun integerBytes(v: BigInteger): ByteArray = wrapBytes(0x02, unsignedBytes(v))
    private fun integerBytes(v: Int): ByteArray = wrapBytes(0x02, unsignedBytes(BigInteger.valueOf(v.toLong())))
    private fun octetString(data: ByteArray): ByteArray = wrapBytes(0x04, data)
    private fun bitString(data: ByteArray): ByteArray = wrapBytes(0x03, byteArrayOf(0x00) + data)

    /** DER INTEGER 要求最高位为 0 时补一个 0x00，保证被解释为正数 */
    private fun unsignedBytes(v: BigInteger): ByteArray {
        val b = v.toByteArray()
        return if (b.isNotEmpty() && (b[0].toInt() and 0x80) != 0) byteArrayOf(0x00) + b else b
    }

    private fun oidBytes(oid: String): ByteArray {
        val parts = oid.split('.').map { it.toLong() }
        val bos = ByteArrayOutputStream()
        bos.write((parts[0] * 40 + parts[1]).toInt())
        for (i in 2 until parts.size) {
            var v = parts[i]
            val stack = ArrayList<Int>()
            do {
                stack.add((v and 0x7F).toInt())
                v = v shr 7
            } while (v > 0)
            for (k in stack.indices.reversed()) {
                var b = stack[k]
                if (k != 0) b = b or 0x80
                bos.write(b)
            }
        }
        return wrapBytes(0x06, bos.toByteArray())
    }

    private fun encodeTime(date: Date): ByteArray {
        val y = date.year + 1900
        if (y in 1950..2049) {
            val fmt = java.text.SimpleDateFormat("yyMMddHHmmss'Z'", java.util.Locale.US)
            fmt.timeZone = java.util.TimeZone.getTimeZone("UTC")
            return wrapBytes(0x17, fmt.format(date).toByteArray(Charsets.US_ASCII))
        }
        val fmt = java.text.SimpleDateFormat("yyyyMMddHHmmss'Z'", java.util.Locale.US)
        fmt.timeZone = java.util.TimeZone.getTimeZone("UTC")
        return wrapBytes(0x18, fmt.format(date).toByteArray(Charsets.US_ASCII))
    }

    private fun sha1(data: ByteArray): ByteArray =
        java.security.MessageDigest.getInstance("SHA-1").digest(data)

    private const val OID_SHA256_WITH_RSA = "1.2.840.113549.1.1.11"
    private const val OID_BASIC_CONSTRAINTS = "2.5.29.19"
    private const val OID_KEY_USAGE = "2.5.29.15"
    private const val OID_SUBJECT_KEY_ID = "2.5.29.14"
    private const val OID_SAN = "2.5.29.17"
}
