package com.accelerator.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * VPN 服务 —— Android 上唯一的官方流量接管入口。
 *
 * 与 FastGithub 的对应关系：
 *  - FastGithub(Win)：WinDivert 劫持 DNS 包把清单域名解析到 127.0.0.1，
 *    再改写 TCP 包到本地代理端口。
 *  - 本 App：建 TUN + 起本地代理；命中清单的域名由代理完成"纯净解析 + 优选 IP + 直连"。
 *
 * 为了避免自写用户态协议栈带来的复杂度与性能问题（Android VpnService 默认是
 * TUN 包 + 自己实现 TCP/IP 栈），本实现只把 TUN 作为"挡板"：读取即丢弃，
 * 真正的加速在 [LocalProxyServer] 完成。这也保证不会拖慢其它 App。
 */
class AcceleratorVpnService : VpnService() {

    @Volatile private var tun: ParcelFileDescriptor? = null
    @Volatile private var device: ParcelPacketDevice? = null
    @Volatile private var proxy: LocalProxyServer? = null
    @Volatile private var dns: DohLiteClient? = null
    @Volatile private var selector: IpSelector? = null
    @Volatile private var running = false

    private val started = AtomicBoolean(false)

    override fun onCreate() {
        super.onCreate()
        AppGlobals.appContext = applicationContext
        AppGlobals.vpnProtectSocket = { s: Socket -> protect(s) }
        AppGlobals.vpnProtectServerSocket = { ss: ServerSocket -> protect(ss) }
        createChannel()
        Diag.i(TAG, "服务已创建")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                if (!running && started.compareAndSet(false, true)) {
                    startAcceleration()
                }
            }
            else -> {
                if (!running && started.compareAndSet(false, true)) startAcceleration()
            }
        }
        return START_STICKY
    }

    // ---------------------------------------------------------------- 启动

    private fun startAcceleration() {
        running = true
        // Android 12(API 31) 起 startForeground 必须指明类型；Android 13+ 若用户拒绝
        // 通知权限，这里可能抛异常。用户拒绝通知不应导致加速不可用，故容错处理。
        val notification = buildNotification("正在建立加速通道…")
        runCatching {
            if (Build.VERSION.SDK_INT >= 34) {
                // FOREGROUND_SERVICE_TYPE_SPECIAL_USE = 1 << 30（API 34 新增）
                // 直接引用 ServiceInfo 常量在低版本会 NoSuchFieldError，这里用字面值。
                startForeground(NOTIF_ID, notification, 1 shl 30)
            } else {
                startForeground(NOTIF_ID, notification)
            }
        }.onFailure {
            Diag.w(TAG, "startForeground 失败（可能未授予通知权限）：${it.message}")
            // 继续运行：VPN 本身不依赖前台通知，只是更容易被系统回收
        }

        Thread({
            try {
                val config = AccConfig.load(this)

                // 1) 纯净解析器 + IP 优选器
                val dnsClient = DohLiteClient(applicationContext).also { dns = it }
                val sel = IpSelector().also { selector = it }

                // 2) 代理工厂（Socket 需 protect，否则会陷入 VPN 自身）
                val connectors = ConnectorSupport(this, null as android.net.Network?)

                // 3) 本地正向代理
                val server = LocalProxyServer(applicationContext, dnsClient, sel, connectors, config.ipv6)
                proxy = server
                val port = server.start()

                // 4) 启动 TUN
                val pfd = VpnSetup.establish(this, config, port)
                if (pfd == null) {
                    Diag.e(TAG, "建立 VPN 失败，已停止")
                    stopSelf()
                    return@Thread
                }
                tun = pfd
                val dev = ParcelPacketDevice(pfd)
                device = dev
                TunEngine.startReading(dev) { Diag.d(TAG, "TUN 读循环退出") }

                Diag.i(TAG, "加速已就绪 · 代理 127.0.0.1:$port · 清单 ${DomainCatalog.PATTERNS.size} 条")
                updateNotification("加速中 · 127.0.0.1:$port")
                AppGlobals.running = true
                AppGlobals.statusText = "加速中"
                AppGlobals.lastError = ""
                postUi()
            } catch (e: Exception) {
                Diag.e(TAG, "启动失败: ${e.message}")
                AppGlobals.lastError = describeError(e)
                AppGlobals.running = false
                AppGlobals.statusText = "启动失败"
                postUi()
                stopSelf()
            }
        }, "vpn-start").start()
    }

    // ---------------------------------------------------------------- 停止

    override fun onRevoke() {
        Diag.w(TAG, "系统撤销了 VPN 授权")
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        Diag.i(TAG, "服务销毁，清理资源")
        running = false
        started.set(false)
        runCatching { proxy?.shutdown() }
        runCatching { selector?.shutdown() }
        runCatching { dns?.clearCache() }
        runCatching { device?.close() }
        runCatching { tun?.close() }
        proxy = null
        selector = null
        dns = null
        device = null
        tun = null
        ProxyConnection.closeAll()
        AppGlobals.running = false
        AppGlobals.statusText = "未加速"
        AppGlobals.vpnProtectSocket = null
        AppGlobals.vpnProtectServerSocket = null
        postUi()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 通知

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, getString(R.string.channel_vpn), NotificationManager.IMPORTANCE_LOW)
                        .apply { setShowBadge(false); description = getString(R.string.notif_text) }
                )
            }
        }
    }

    private fun buildNotification(text: String): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat_accel)
            .setContentIntent(mainIntent())
            .setOngoing(true)
            .also {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    it.setCategory(Notification.CATEGORY_SERVICE)
                    it.setVisibility(Notification.VISIBILITY_PUBLIC)
                }
            }
            .build()
    }

    private fun updateNotification(text: String) {
        runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
        }
    }

    private fun mainIntent(): PendingIntent {
        val launch = runCatching { packageManager.getLaunchIntentForPackage(packageName) }.getOrNull()
            ?: Intent(this, MainActivity::class.java)
        launch.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        return PendingIntent.getActivity(this, 0, launch, flags)
    }

    private fun postUi() {
        val cb = AppGlobals.uiRefresh ?: return
        android.os.Handler(android.os.Looper.getMainLooper()).post { runCatching { cb() } }
    }

    companion object {
        private const val TAG = "VpnService"
        const val CHANNEL_ID = "accelerator_vpn"
        const val NOTIF_ID = 0x2001

        const val ACTION_START = "com.accelerator.android.START"
        const val ACTION_STOP = "com.accelerator.android.STOP"

        fun start(context: android.content.Context) {
            val i = Intent(context, AcceleratorVpnService::class.java).setAction(ACTION_START)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(i)
                } else {
                    context.startService(i)
                }
            }.onFailure { Diag.e("VpnService", "启动服务失败: ${it.message}") }
        }

        fun stop(context: android.content.Context) {
            runCatching { context.startService(Intent(context, AcceleratorVpnService::class.java).setAction(ACTION_STOP)) }
            runCatching { context.stopService(Intent(context, AcceleratorVpnService::class.java)) }
        }
    }
}
