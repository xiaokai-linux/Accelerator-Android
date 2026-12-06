package com.accelerator.android

import java.net.InetAddress

/**
 * 建连执行体：给定「地址 + 端口」，返回一条**已连接且受保护**的 Socket。
 *
 * 由 [ConnectorSupport] 提供具体实现；[IpSelector] 与 [ProxySession] 共用。
 *
 * 注意：必须是 `fun interface` 才能用 lambda 字面量 `{ addr, port -> ... }` 构造
 * （Kotlin 的 SAM 转换只对 fun interface 生效）。
 */
internal fun interface Connector {
    fun connect(addr: InetAddress, port: Int): java.net.Socket
}
