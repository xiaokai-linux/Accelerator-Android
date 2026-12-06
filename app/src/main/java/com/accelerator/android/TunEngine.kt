package com.accelerator.android

import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

/**
 * TUN 设备读写封装。
 *
 * 这里刻意与 [android.os.ParcelFileDescriptor] 解耦，方便单元测试里替换成假实现。
 */
internal interface PacketIO : java.io.Closeable {
    /** 读一个 IP 包；返回长度，0 表示没有数据，-1 表示 fd 已关闭 */
    fun read(buffer: ByteArray): Int

    /** 写一个 IP 包 */
    fun write(buffer: ByteArray, len: Int): Boolean

    val fd: FileDescriptor?
}

/** 真实实现：直接读写 ParcelFileDescriptor */
internal class ParcelPacketDevice(private val pfd: android.os.ParcelFileDescriptor) : PacketIO {

    private val input = FileInputStream(pfd.fileDescriptor)
    private val output = FileOutputStream(pfd.fileDescriptor)

    override fun read(buffer: ByteArray): Int = try {
        input.read(buffer)
    } catch (_: IOException) {
        -1
    }

    override fun write(buffer: ByteArray, len: Int): Boolean = try {
        output.write(buffer, 0, len)
        output.flush()
        true
    } catch (_: IOException) {
        false
    }

    override val fd: FileDescriptor get() = pfd.fileDescriptor

    override fun close() {
        runCatching { input.close() }
        runCatching { output.close() }
        runCatching { pfd.close() }
    }
}

/**
 * TUN 读循环。
 *
 * 本方案不用 TUN 转发数据（真正的加速在 [LocalProxyServer] 完成），
 * 但必须**持续消费** TUN 里的包，否则内核缓冲会写满、导致 VPN 被判定为"无响应"，
 * 甚至影响其它 App 的网络。因此这里读完即丢。
 */
internal object TunEngine {

    private const val TAG = "TunEngine"
    private const val MAX_PACKET = 32 * 1024

    fun startReading(device: PacketIO, onStop: () -> Unit = {}): Thread {
        val t = Thread({
            Diag.i(TAG, "TUN 读循环已启动")
            var dropped = 0L
            val buf = ByteArray(MAX_PACKET)
            while (true) {
                val n = try {
                    device.read(buf)
                } catch (_: Exception) {
                    -1
                }
                if (n < 0) {
                    Diag.i(TAG, "TUN 读循环结束")
                    break
                }
                if (n == 0) continue
                dropped += n.toLong()
                // 每 1000 包记录一次，避免刷屏
                if (dropped % 1_000_000L < n) {
                    Diag.d(TAG, "已消费 TUN 包 $dropped 字节（本方案不使用 TUN 转发）")
                }
            }
            runCatching { device.close() }
            onStop()
        }, "tun-reader")
        t.isDaemon = true
        t.start()
        return t
    }
}
