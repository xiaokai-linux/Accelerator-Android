package com.accelerator.android

import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log

/**
 * 建立 TUN + 路由 —— 对应 FastGithub 的 `KestrelServerExtensions`（监听端口）+ `GlobalListener`（选端口）。
 *
 * 动手前必读：Android 的 `VpnService` 本质是一个"用户态 TCP/IP 栈"的入口——
 * 内核把 VPN 范围内的所有 IP 包丢给你从 TUN 读，要转发就得自己实现一份协议栈
 * （Netstack / smoltcp 那类），工作量大、易出 bug，还会拖慢所有流量。
 *
 * 本方案的取舍：
 *  - **不实现用户态协议栈**，真正的加速交给 127.0.0.1 上的本地正向代理；
 *  - VPN 只声明会话与虚拟网卡，并用 `addDnsServer` 给出可用 DNS；
 *  - 代理自己的 Socket 全部 `protect()` 绕过 VPN，避免回环；
 *  - 不下发 `0.0.0.0/0` 全局路由，所以**不影响其它 App 的上网**。
 */
internal object VpnSetup {

    private const val TAG = "VpnSetup"

    /** VPN 虚拟网卡地址（与 FastGithub 无关，是常见的私网段选择） */
    private const val VA4 = "10.8.0.2"
    private const val VA6 = "fd00:1:fd00:1::2"
    private const val MTU = 1400

    /**
     * 建立 VPN 接口。成功返回 TUN 的 ParcelFileDescriptor，失败返回 null。
     *
     * @param service 调用方 VpnService
     * @param config  用户配置
     * @param proxyPort 本机代理端口（当前仅用于日志，未来做 DNS 重写时会用到）
     */
    fun establish(service: VpnService, config: AccConfig, proxyPort: Int): ParcelFileDescriptor? {
        val builder = service.Builder()
            .setSession(service.getString(R.string.vpn_label))
            .addAddress(VA4, 32)
            .setMtu(MTU)

        if (config.ipv6) {
            runCatching { builder.addAddress(VA6, 128) }
        }

        // DNS：交给底层网络，保证非加速流量解析正常
        config.dnsServers.take(2).forEach { srv ->
            runCatching { builder.addDnsServer(srv) }
        }

        // 排除自身：防止代理流量被 VPN 拖回自己
        runCatching { builder.addDisallowedApplication(service.packageName) }
        // 用户手动排除的 App
        for (pkg in config.exemptPackages) {
            runCatching { builder.addDisallowedApplication(pkg) }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { builder.setMetered(config.metered) }
        }
        // allowFamily 在 API 21 起可用（AF_INET = 2 / AF_INET6 = 10）
        runCatching { builder.allowFamily(android.system.OsConstants.AF_INET) }
        if (config.ipv6) {
            runCatching { builder.allowFamily(android.system.OsConstants.AF_INET6) }
        }

        return try {
            val pfd = builder.establish()
            Diag.i(TAG, "TUN 建立${if (pfd == null) "失败" else "成功"} proxyPort=$proxyPort")
            pfd
        } catch (e: Exception) {
            Log.e(TAG, "establish 异常", e)
            Diag.e(TAG, "establish 异常: ${describeError(e)}")
            null
        }
    }

    /** UI / 日志用的配置摘要 */
    fun describe(config: AccConfig): String =
        "IPv4 $VA4/32" +
            (if (config.ipv6) " + IPv6 $VA6/128" else "") +
            "，MTU=$MTU，DNS=${config.dnsServers.joinToString(",")}"
}
