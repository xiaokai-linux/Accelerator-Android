package com.accelerator.android

import android.content.Context

/**
 * 运行配置 —— 对应 FastGithub 的 `appsettings.json`。
 *
 * 可调项（与 FastGithub 的 DomainConfig / FallbackDns 一一对应）：
 *  - dnsServers：纯净解析的上游（DoT 优先，IP 来自 FastGithub 的回退列表）
 *  - manualIps：给某个域名强制指定 IP（DomainConfig.IPAddress）
 *  - exemptPackages：不纳入 VPN 的 App（对应 Windows 上"不接管某些进程"）
 */
internal data class AccConfig(
    /** 是否启用 IPv6 结果 */
    val ipv6: Boolean = false,
    /** VPN 是否声明为"计费网络" */
    val metered: Boolean = true,
    /** 系统 DNS（仅在底层网络需要时使用，DoT 有自己的上游） */
    val dnsServers: List<String> = listOf("223.5.5.5", "119.29.29.29"),
    /** 被排除在 VPN 之外的应用包名 */
    val exemptPackages: Set<String> = emptySet(),
    /** 手动 IP 覆盖：域名 -> IP */
    val manualIps: Map<String, String> = emptyMap(),
) {
    companion object {
        fun load(context: Context): AccConfig {
            val sp = context.getSharedPreferences(Prefs.NAME, Context.MODE_PRIVATE)
            return AccConfig(
                ipv6 = sp.getBoolean("ipv6", false),
                metered = sp.getBoolean("metered", true),
                dnsServers = sp.getString("dns", "223.5.5.5,119.29.29.29")
                    .orEmpty()
                    .split(',')
                    .map { it.trim() }
                    .filter { it.isNotBlank() },
                exemptPackages = sp.getStringSet(Prefs.KEY_EXEMPT, emptySet()) ?: emptySet(),
                manualIps = sp.getString("manual_ips", "").orEmpty()
                    .split('\n')
                    .mapNotNull { line ->
                        val i = line.indexOf('=')
                        if (i <= 0) null
                        else line.substring(0, i).trim().lowercase() to line.substring(i + 1).trim()
                    }.toMap()
            )
        }

        fun save(context: Context, config: AccConfig) {
            context.getSharedPreferences(Prefs.NAME, Context.MODE_PRIVATE).edit()
                .putBoolean("ipv6", config.ipv6)
                .putBoolean("metered", config.metered)
                .putString("dns", config.dnsServers.joinToString(","))
                .putStringSet(Prefs.KEY_EXEMPT, config.exemptPackages)
                .putString(
                    "manual_ips",
                    config.manualIps.entries.joinToString("\n") { "${it.key}=${it.value}" }
                )
                .apply()
        }
    }
}
