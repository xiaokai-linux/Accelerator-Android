package com.accelerator.android

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

/**
 * Application 入口：
 *  1. 保存 application context，供无法拿到 Context 的工具类使用；
 *  2. 创建通知渠道（Android 8+ 前台服务必需）；
 *  3. 安装全局崩溃捕获器，把崩溃堆栈写到私有目录 crash.txt，方便排查闪退。
 */
class AccApp : Application() {

    override fun onCreate() {
        super.onCreate()
        AppGlobals.appContext = applicationContext
        installCrashHandler()
        createChannel()
    }

    /**
     * 全局未捕获异常处理器。
     *
     * 目的：真机闪退时，用户往往看不到 Logcat。这里把堆栈写到
     *   /data/data/com.accelerator.android/files/crash.txt
     * 下次启动时可在「日志」页看到，也可以导出。
     *
     * 注意：不要把这里当成"吞掉崩溃"——写完后仍然交还给系统默认处理器，
     * 保证行为可预期。
     */
    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val sw = StringWriter()
                PrintWriter(sw).use { pw ->
                    pw.println("==== 崩溃时间: ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.CHINA).format(java.util.Date())}")
                    pw.println("==== 线程: ${thread.name}")
                    pw.println("==== 机型: ${Build.MANUFACTURER} ${Build.MODEL}")
                    pw.println("==== Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
                    pw.println("==== 应用版本: ${packageName}")
                    pw.println("==== 堆栈:")
                    throwable.printStackTrace(pw)
                }
                File(filesDir, "crash.txt").writeText(sw.toString())
                Log.e("CRASH", sw.toString())
            }
            // 交还给系统默认处理器
            previous?.uncaughtException(thread, throwable)
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                val nm = getSystemService(NotificationManager::class.java)
                if (nm.getNotificationChannel(AcceleratorVpnService.CHANNEL_ID) == null) {
                    val ch = NotificationChannel(
                        AcceleratorVpnService.CHANNEL_ID,
                        getString(R.string.channel_vpn),
                        NotificationManager.IMPORTANCE_LOW
                    )
                    ch.description = "加速器前台服务状态"
                    nm.createNotificationChannel(ch)
                }
            }
        }
    }
}
