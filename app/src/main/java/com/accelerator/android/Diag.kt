package com.accelerator.android

import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 诊断记录 —— 对应 FastGithub UI 里的日志窗口。
 *
 * 只保存在内存里（环形缓冲 500 条），App 退出即清空，
 * 不写文件、不上传，避免泄漏。
 */
object Diag {

    data class Line(val time: Long, val level: Level, val tag: String, val text: String)
    enum class Level { DEBUG, INFO, WARN, ERROR }

    private const val CAPACITY = 500

    /**
     * 环形缓冲。
     *
     * 注意：这里用 **java.util.LinkedList** 而不是 kotlin.collections.ArrayDeque。
     * ArrayDeque 的 removeFirst() 是 Java 21 / API 33 才加的，
     * 老版本 Android 上调用可能抛 NoSuchMethodError；
     * LinkedList 的 addLast/removeFirst 在各版本都稳妥。
     */
    private val ring: java.util.LinkedList<Line> = java.util.LinkedList()
    private val lock = Any()

    @Volatile var onChange: (() -> Unit)? = null

    val errorCount = AtomicLong(0)
    val warnCount = AtomicLong(0)

    /** 各模块最近一次状态，UI 面板展示 */
    val moduleStatus = ConcurrentHashMap<String, String>()

    fun d(tag: String, text: String) = add(Level.DEBUG, tag, text)
    fun i(tag: String, text: String) = add(Level.INFO, tag, text)
    fun w(tag: String, text: String) {
        warnCount.incrementAndGet()
        add(Level.WARN, tag, text)
        Log.w(tag, text)
    }

    fun e(tag: String, text: String) {
        errorCount.incrementAndGet()
        add(Level.ERROR, tag, text)
        Log.e(tag, text)
    }

    fun status(module: String, value: String) {
        moduleStatus[module] = value
    }

    private fun add(level: Level, tag: String, text: String) {
        synchronized(lock) {
            if (ring.size >= CAPACITY) ring.removeFirst()
            ring.addLast(Line(System.currentTimeMillis(), level, tag, text))
        }
        // 回调可能在工作线程被触发，调用方需自行切主线程
        runCatching { onChange?.invoke() }
    }

    fun snapshot(): List<Line> = synchronized(lock) { ring.toList() }

    fun text(): String = buildString {
        for (l in snapshot()) {
            append(timeStr(l.time)).append(' ')
            append(l.level.name.padEnd(5)).append(' ')
            append('[').append(l.tag).append("] ").append(l.text).append('\n')
        }
    }

    fun clear() {
        synchronized(lock) { ring.clear() }
        errorCount.set(0)
        warnCount.set(0)
        // 注意：这里**不**触发 onChange，避免调用方（LogActivity）在 clear 时
        // 又被回调进来重复渲染；需要刷新由调用方自己调 render()。
    }

    private fun timeStr(t: Long): String {
        val d = java.util.Date(t)
        return java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(d)
    }
}
