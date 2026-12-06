package com.accelerator.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build

/**
 * 开机自启（可选，默认关闭）。
 *
 * 注意：Android Q 起禁止后台直接拉前台服务，因此只有用户**主动**在设置里
 * 打开"开机自启"时才动作；否则仅记录一条日志。
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val prefs = Prefs(context.getSharedPreferences(Prefs.NAME, Context.MODE_PRIVATE))
        if (!prefs.autoStart) return
        // 开机自启还需要用户在系统 VPN 授权过，否则 startForegroundService 会抛 SecurityException
        if (VpnService.prepare(context) != null) {
            Diag.w("BootReceiver", "已开启自启，但尚未授权 VPN，跳过")
            return
        }
        Diag.i("BootReceiver", "开机自启：启动加速服务")
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(Intent(context, AcceleratorVpnService::class.java))
            } else {
                context.startService(Intent(context, AcceleratorVpnService::class.java))
            }
        }
    }
}
