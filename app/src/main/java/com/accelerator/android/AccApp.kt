package com.accelerator.android

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build

/**
 * Application 入口：只做两件事
 *  1. 保存 application context，供无法拿到 Context 的工具类使用；
 *  2. 创建通知渠道（Android 8+ 前台服务必需）。
 */
class AccApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppGlobals.appContext = applicationContext
        createChannel()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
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
