package com.accelerator.android

import android.content.Context

/**
 * 进程级全局状态。
 *
 * Android 不建议静态持有多处 Context，这里只放 application context，
 * 进程级全局状态由 [AcceleratorVpnService] 初始化。
 */
object AppGlobals {

    @Volatile var appContext: Context? = null

    /** 加速服务是否在运行 */
    @Volatile var running: Boolean = false

    /** 给 UI 看的一句话状态 */
    @Volatile var statusText: String = "未加速"

    /** 最近一次错误（人话） */
    @Volatile var lastError: String = ""

    /** 服务 / 统计有变化时通知 UI 重绘（已切到主线程） */
    @Volatile var uiRefresh: (() -> Unit)? = null
}
