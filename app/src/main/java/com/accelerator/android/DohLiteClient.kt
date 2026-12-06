package com.accelerator.android

import android.content.Context
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/**
 * 自研轻量 DNS 客户端，对标 FastGithub 的 `DnsClient.cs`（内部用 DNS.Client 库）。
 *
 * 与 Android 系统解析器的区别（也是 FastGithub 绕开污染的要点）：
 *   1. 可以指定任意上游服务器，而不受运营商 DNS 配置影响；
 *   2. 支持 DNS-over-TLS（DoT），密文通道无法被中间人投毒；
 *   3. 自己决定 TCP/UDP、超时与缓存 TTL，而不是被动接受系统值。
 *
 * 协议实现范围：标准查询（QD=1, RD=1），记录类型 A(1) / AAAA(28) / CNAME(5)。
 * 足以覆盖 GitHub 系域名的解析需求。
 */
internal class DohLiteClient(context: Context) {

    private val app = context.applicationContext

    /** 加密上游：国内可达的公共 DoT 服务器（IP + 证书 DNS 名） */
    private val dotServers = arrayOf(
        DotServer("223.5.5.5", "dns.alidns.com"),
        DotServer("119.29.29.29", "dot.pub"),
    )

    /** 回退上游：与 FastGithub 的 FallbackDns 一致（8.8.8.8 / 114.114.114.114），额外加 1.1.1.1 */
    private val fallbackServers = arrayOf("8.8.8.8", "1.1.1.1", "114.114.114.114")

    private data class DotServer(val ip: String, val host: String)
    private data class Entry(val addrs: Array<InetAddress>, val expireAt: Long)

    private val cache = ConcurrentHashMap<String, Entry>()

    /** 全局唯一，避免每次查询都构造 SecureRandom（开销大且会阻塞） */
    private val random = SecureRandom()

    /** 最近一次成功使用的上游，用于 UI 展示 */
    @Volatile
    var lastUsedServer: String = "—"
        private set

    /**
     * 解析域名。返回 A/AAAA 地址列表（非空时已按 DNS 返回顺序）。
     * @param host 域名
     */
    fun resolve(host: String): Array<InetAddress> {
        val key = host.lowercase()
        val now = System.currentTimeMillis()
        cache[key]?.let { if (it.expireAt > now) return it.addrs }

        val answers = mutableListOf<InetAddress>()

        // ① DoT 优先
        for (srv in dotServers) {
            val r = queryDot(srv, host)
            if (r.isNotEmpty()) {
                answers.addAll(r)
                lastUsedServer = "DoT ${srv.ip}"
                break
            }
        }

        // ② 明文 UDP 回退
        if (answers.isEmpty()) {
            for (srv in fallbackServers) {
                val r = queryUdp(srv, host)
                if (r.isNotEmpty()) {
                    answers.addAll(r)
                    lastUsedServer = "UDP $srv"
                    break
                }
            }
        }

        if (answers.isEmpty()) return emptyArray()

        // 去重 + 缓存 30 秒（与 FastGithub minTimeToLive 一致）
        val distinct = answers.distinctBy { it.hostAddress }
        cache[key] = Entry(distinct.toTypedArray(), now + CACHE_TTL)
        if (cache.size > MAX_CACHE) cache.clear()
        return distinct.toTypedArray()
    }

    /** 探测当前可用的上游，用于"连通性检测"展示 */
    fun probeUpstreams(): List<Pair<String, Boolean>> {
        val out = mutableListOf<Pair<String, Boolean>>()
        for (srv in dotServers) {
            out.add("DoT ${srv.ip}(${srv.host})" to isPortOpen(srv.ip, DOT_PORT, 2000))
        }
        for (srv in fallbackServers) {
            out.add("UDP $srv" to isPortOpen(srv, DNS_PORT, 2000))
        }
        return out
    }

    /** ---------------- DoT ---------------- */
    private fun queryDot(srv: DotServer, name: String): List<InetAddress> {
        val result = mutableListOf<InetAddress>()
        for (qt in arrayOf(TYPE_A, TYPE_AAAA)) {
            try {
                Socket().use { raw ->
                    raw.soTimeout = TIMEOUT_MS
                    raw.connect(InetSocketAddress(srv.ip, DOT_PORT), CONNECT_TIMEOUT_MS)
                    val ssl = TlsEngine.wrapClient(raw, srv.host)
                    ssl.soTimeout = TIMEOUT_MS
                    writeTcpQuery(ssl.outputStream, name, qt)
                    val rawResp = readTcpBody(ssl.inputStream)
                    result.addAll(parseAnswers(rawResp, qt))
                }
            } catch (e: Exception) {
                Log.d(TAG, "DoT ${srv.ip} 查询 $name(type=$qt) 失败: ${e.message}")
            }
        }
        return result
    }

    /** ---------------- UDP ---------------- */
    private fun queryUdp(server: String, name: String): List<InetAddress> {
        val result = mutableListOf<InetAddress>()
        for (qt in arrayOf(TYPE_A, TYPE_AAAA)) {
            try {
                DatagramSocket().use { ds ->
                    ds.soTimeout = TIMEOUT_MS
                    val req = buildQuery(name, qt, nextId())
                    val payload = req.toByteArray()
                    val addr = InetAddress.getByName(server)
                    ds.send(DatagramPacket(payload, payload.size, addr, DNS_PORT))
                    val buf = ByteArray(1500)
                    val pkt = DatagramPacket(buf, buf.size)
                    ds.receive(pkt)
                    val resp = buf.copyOfRange(0, pkt.length)
                    result.addAll(parseAnswers(resp, qt))
                }
            } catch (e: SocketTimeoutException) {
                Log.d(TAG, "UDP $server 超时 $name")
            } catch (e: Exception) {
                Log.d(TAG, "UDP $server 查询失败: ${e.message}")
            }
        }
        return result
    }

    // ================= DNS 报文编解码 =================

    private fun nextId(): Int = random.nextInt(0xFFFF)

    /** 构造查询报文 */
    private fun buildQuery(name: String, qtype: Int, id: Int): ByteArray {
        val bos = ByteArrayOutputStream()
        val out = DataOutputStream(bos)
        out.writeShort(id)
        out.writeShort(0x0100)         // RD = 1
        out.writeShort(1)              // QDCOUNT
        out.writeShort(0)              // ANCOUNT
        out.writeShort(0)              // NSCOUNT
        out.writeShort(0)              // ARCOUNT
        for (label in name.trimEnd('.').split('.')) {
            val bytes = label.toByteArray(Charsets.UTF_8)
            out.writeByte(bytes.size)
            out.write(bytes)
        }
        out.writeByte(0)
        out.writeShort(qtype)
        out.writeShort(1)              // IN
        out.flush()
        return bos.toByteArray()
    }

    /** 写 TCP 查询：2 字节长度前缀 */
    @Throws(IOException::class)
    private fun writeTcpQuery(out: java.io.OutputStream, name: String, qtype: Int) {
        val body = buildQuery(name, qtype, nextId())
        out.write(byteArrayOf(((body.size ushr 8) and 0xFF).toByte(), (body.size and 0xFF).toByte()))
        out.write(body)
        out.flush()
    }

    @Throws(IOException::class)
    private fun readTcpBody(input: java.io.InputStream): ByteArray {
        val lenHi = input.read()
        val lenLo = input.read()
        if (lenHi < 0 || lenLo < 0) throw IOException("连接被关闭")
        val len = (lenHi shl 8) or lenLo
        if (len <= 0 || len > 65535) throw IOException("非法报文长度 $len")
        val buf = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = input.read(buf, off, len - off)
            if (n < 0) throw IOException("报文不完整")
            off += n
        }
        return buf
    }

    /** 仅解析 ANSWER 段中的 A / AAAA，CNAME 链在答案中通常已包含最终记录 */
    private fun parseAnswers(resp: ByteArray, qtype: Int): List<InetAddress> {
        try {
            val input = DataInputStream(resp.inputStream())
            input.skipBytes(2)                        // ID
            val flags = input.readUnsignedShort()
            val rcode = flags and 0x000F
            if (rcode != 0) return emptyList()
            val qd = input.readUnsignedShort()
            val an = input.readUnsignedShort()
            input.readUnsignedShort()                 // NSCOUNT
            input.readUnsignedShort()                 // ARCOUNT

            for (i in 0 until qd) {
                skipName(input)
                input.skipBytes(4)                    // QTYPE + QCLASS
            }

            val out = mutableListOf<InetAddress>()
            for (i in 0 until an) {
                skipName(input)
                val type = input.readUnsignedShort()
                input.readUnsignedShort()             // CLASS
                input.skipBytes(4)                    // TTL
                val rdlen = input.readUnsignedShort()
                val rdata = ByteArray(rdlen)
                input.readFully(rdata)
                if ((type == TYPE_A && rdlen == 4) || (type == TYPE_AAAA && rdlen == 16)) {
                    runCatching { InetAddress.getByAddress(rdata) }.getOrNull()?.let { out.add(it) }
                }
                // CNAME(5) / 其他类型直接忽略：后续答案里会带真实地址
            }
            return out
        } catch (e: Exception) {
            Log.d(TAG, "解析应答失败: ${e.message}")
            return emptyList()
        }
    }

    /** 跳过（可能是压缩指针的）域名 */
    private fun skipName(input: DataInputStream) {
        var guard = 0
        while (true) {
            val len = input.readUnsignedByte()
            if (len == 0) return
            if (len and 0xC0 == 0xC0) {           // 压缩指针：占 2 字节
                input.skipBytes(1)
                return
            }
            input.skipBytes(len)
            if (++guard > 128) throw IOException("域名长度异常")
        }
    }

    private fun isPortOpen(host: String, port: Int, timeoutMs: Int): Boolean =
        try {
            Socket().use { it.connect(InetSocketAddress(host, port), timeoutMs); true }
        } catch (_: Exception) {
            false
        }

    fun clearCache() = cache.clear()

    companion object {
        private const val TAG = "DohLiteClient"
        private const val DNS_PORT = 53
        private const val DOT_PORT = 853
        private const val TIMEOUT_MS = 4_000
        private const val CONNECT_TIMEOUT_MS = 2_500
        private const val CACHE_TTL = 30_000L
        private const val MAX_CACHE = 512
        private const val TYPE_A = 1
        private const val TYPE_AAAA = 28
    }
}
