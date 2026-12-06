package com.accelerator.android

import android.content.Context
import java.net.ServerSocket
import java.net.Socket

/**
 * 进程级全局状态。
 *
 * Android 不建议静态持有多处 Context，这里只放 application context，
 * 以及三个"让 Socket 绕过 VPN"的回调（由 [AcceleratorVpnService] 注入）。
 *
 * 为什么需要这些回调：
 *  开启 VpnService 后，本进程自己发出的 Socket 也会落入 VPN 路由，
 *  若不做 protect 会形成"代理连代理"的死循环。
 */
object AppGlobals {

    @Volatile var appContext: Context? = null

    /** 让一个普通 Socket 绕过 VPN（由 VpnService.protect 注入） */
    @Volatile var vpnProtectSocket: ((Socket) -> Boolean)? = null

    /** 让一个 ServerSocket 绕过 VPN */
    @Volatile var vpnProtectServerSocket: ((ServerSocket) -> Boolean)? = null

    /** 加速服务是否在运行 */
    @Volatile var running: Boolean = false

    /** 给 UI 看的一句话状态 */
    @Volatile var statusText: String = "未加速"

    /** 最近一次错误（人话） */
    @Volatile var lastError: String = ""

    /** 服务 / 统计有变化时通知 UI 重绘（已切到主线程） */
    @Volatile var uiRefresh: (() -> Unit)? = null
}

/** 统一入口：对任意类型的"可保护对象"尝试绕过 VPN */
internal fun vpnProtectAny(target: Any): Boolean = when (target) {
    is Socket -> AppGlobals.vpnProtectSocket?.invoke(target) ?: false
    is ServerSocket -> AppGlobals.vpnProtectServerSocket?.invoke(target) ?: false
    else -> false
}
