package com.accelerator.android

import java.net.InetAddress

/**
 * 建连执行体：给定「地址 + 端口」，返回一条**已连接且受保护**的 Socket。
 *
 * 由 [ConnectorSupport] 提供具体实现；[IpSelector] 与 [ProxySession] 共用。
 */
internal interface Connector {
    operator fun invoke(addr: InetAddress, port: Int): java.net.Socket
}
