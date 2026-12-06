package com.accelerator.android

import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 自签 CA 管理 —— 对应 FastGithub 的 `Certs/CertService.cs`。
 *
 * FastGithub 会为每台主机生成 CA 并自动装进系统信任库；
 * 安卓上 App 无权自动改系统信任库，只能**生成 + 导出**，由用户手动安装。
 *
 * 用途：默认加速**不需要**安装证书（我们只做 TCP/DNS 层，不解密 TLS）。
 * 只有在你需要"调试抓包 / 对比明文请求"时才需要装它。
 */
internal class CaStore(private val context: FileCarrier) {

    interface FileCarrier {
        val filesDir: File
    }

    data class Info(
        val exists: Boolean,
        val subject: String = "—",
        val notBefore: String = "—",
        val notAfter: String = "—",
        val sha256: String = "—",
        val keyInfo: String = "—"
    )

    private val caDir = File(context.filesDir, "ca").apply { mkdirs() }
    private val p12 = File(caDir, "accelerator-ca.p12")
    private val crt = File(caDir, "accelerator-ca.crt")
    private val pass = "accelerator-android".toCharArray()

    fun info(): Info = try {
        val (cert, _) = load() ?: return Info(exists = false)
        val md = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
        val pub = cert.publicKey as? java.security.interfaces.RSAPublicKey
        Info(
            exists = true,
            subject = cert.subjectX500Principal.name,
            notBefore = fmt(cert.notBefore),
            notAfter = fmt(cert.notAfter),
            sha256 = md.joinToString(":") { String.format("%02X", it) },
            keyInfo = "${cert.sigAlgName} / RSA ${pub?.modulus?.bitLength() ?: 0} bit"
        )
    } catch (_: Exception) {
        Info(exists = false)
    }

    /** 确保存在，返回 .crt 文件 */
    fun ensure(): File {
        if (!p12.exists()) generate()
        if (!crt.exists() || crt.length() == 0L) export()
        return crt
    }

    fun certFile(): File? = if (crt.exists()) crt else null

    fun load(): Pair<X509Certificate, PrivateKey>? = try {
        if (!p12.exists()) null
        else {
            val ks = KeyStore.getInstance("PKCS12")
            p12.inputStream().use { ks.load(it, pass) }
            val key = ks.getKey(ALIAS, pass) as PrivateKey
            val cert = ks.getCertificate(ALIAS) as X509Certificate
            cert to key
        }
    } catch (_: Exception) {
        null
    }

    fun delete() {
        p12.delete()
        crt.delete()
    }

    private fun generate() {
        val kpg = java.security.KeyPairGenerator.getInstance("RSA")
        kpg.initialize(java.security.spec.RSAKeyGenParameterSpec(2048, java.security.spec.RSAKeyGenParameterSpec.F4))
        val kp = kpg.generateKeyPair()
        val dn = javax.security.auth.x500.X500Principal(
            "CN=Accelerator Android CA, OU=Local Debug, O=Accelerator, C=CN"
        )
        val cert = X509Builder.buildCa(dn, kp.private, kp.public, days = 3650)

        val ks = KeyStore.getInstance("PKCS12")
        ks.load(null, pass)
        ks.setKeyEntry(ALIAS, kp.private, pass, arrayOf(cert))
        p12.outputStream().use { ks.store(it, pass) }
        crt.outputStream().use { it.write(cert.encoded) }
    }

    private fun export() {
        val (cert, _) = load() ?: return
        crt.outputStream().use { it.write(cert.encoded) }
    }

    private fun fmt(d: Date): String = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(d)

    private companion object {
        const val ALIAS = "ca"
    }
}
