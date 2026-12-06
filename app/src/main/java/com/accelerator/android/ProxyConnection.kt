package com.accelerator.android

import android.util.Log
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 一条双向转发的连接（客户端 Socket ⇄ 上游 Socket）。
 *
 * 与 FastGithub `TunnelMiddleware` 的 `CopyToAsync` 双向对拷等价：
 * 任一方向读到 EOF 或出错，就把整条连接关掉，避免半开连接堆积。
 */
internal class ProxyConnection(
    private val client: Socket,
    private val upstream: Socket
) : Runnable {

    private val closed = AtomicBoolean(false)
    val bytesUp = AtomicLong(0)      // 客户端 → 上游
    val bytesDown = AtomicLong(0)    // 上游 → 客户端
    val startedAt = System.currentTimeMillis()

    override fun run() {
        // 下载方向在当前线程跑，上传方向开后台线程，减少一次线程切换
        val down = Thread({ pump(upstream, client, bytesDown) }, "pipe-down").apply { isDaemon = true; start() }
        pump(client, upstream, bytesUp)
        runCatching { down.join(1_000) }
        close()
    }

    private fun pump(from: Socket, to: Socket, counter: AtomicLong) {
        val buf = ByteArray(BUFFER)
        try {
            val input = from.getInputStream()
            val output = to.getOutputStream()
            while (!closed.get()) {
                val n = input.read(buf)
                if (n < 0) break
                if (n == 0) continue
                output.write(buf, 0, n)
                output.flush()
                counter.addAndGet(n.toLong())
                TargetRegistry.bytesTotal.addAndGet(n.toLong())
            }
        } catch (_: IOException) {
            // 对端关闭 / RST：正常路径
        } catch (_: RuntimeException) {
            // socket 已被关闭
        } finally {
            close()
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        ProxyConnection.safeClose(client)
        ProxyConnection.safeClose(upstream)
    }

    fun isClosed(): Boolean = closed.get()

    override fun toString(): String =
        "${pendingUpstream()}"

    private fun pendingUpstream(): String {
        val a = upstream.remoteSocketAddress
        return if (a is InetSocketAddress) a.address?.hostAddress ?: "" else ""
    }

    companion object {
        private const val BUFFER = 64 * 1024
        private val open = java.util.concurrent.ConcurrentHashMap<ProxyConnection, Boolean>()

        /** 创建并登记一条连接。 */
        fun pipe(client: Socket, upstream: Socket): ProxyConnection {
            runCatching { client.tcpNoDelay = true; upstream.tcpNoDelay = true }
            val c = ProxyConnection(client, upstream)
            open[c] = true
            return c
        }

        fun safeClose(socket: Socket?) {
            if (socket == null) return
            runCatching { socket.close() }
        }

        /** 当前存活连接数 */
        fun activeCount(): Int = open.size

        /** 关闭所有连接，用于停止服务 */
        fun closeAll() {
            val list = open.keys.toList()
            list.forEach { it.close() }
            open.clear()
        }

        fun forget(c: ProxyConnection) {
            open.remove(c)
        }
    }
}
