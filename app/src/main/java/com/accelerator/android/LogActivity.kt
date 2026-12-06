package com.accelerator.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.NestedScrollView
import com.google.android.material.button.MaterialButton

/**
 * 日志页 —— 对应 FastGithub UI 的日志窗口。
 *
 * 日志全部来自内存环形缓冲（[Diag]），最多 500 条，退出即清空，不落盘。
 */
class LogActivity : AppCompatActivity() {

    private lateinit var tvLog: TextView
    private lateinit var scroll: NestedScrollView
    private lateinit var btnAll: MaterialButton
    private lateinit var btnIssue: MaterialButton

    private var issueOnly = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_log)

        tvLog = findViewById(R.id.tvLog)
        scroll = findViewById(R.id.scroll)
        btnAll = findViewById(R.id.btnFilterAll)
        btnIssue = findViewById(R.id.btnFilterIssue)

        findViewById<com.google.android.material.appbar.MaterialToolbar>(R.id.toolbar)
            .setNavigationOnClickListener { finish() }
        btnAll.setOnClickListener {
            issueOnly = false
            markFilter()
            render()
        }
        btnIssue.setOnClickListener {
            issueOnly = true
            markFilter()
            render()
        }
        findViewById<MaterialButton>(R.id.btnCopy).setOnClickListener {
            val text = currentText()
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("accelerator-log", text))
            Toast.makeText(this, "已复制 ${text.length} 字符", Toast.LENGTH_SHORT).show()
        }
        findViewById<MaterialButton>(R.id.btnClear).setOnClickListener {
            Diag.clear()
            render()
        }

        markFilter()
        render()
    }

    private fun markFilter() {
        // 用背景色区分当前筛选（简单可靠，不依赖主题色）
        btnAll.isEnabled = !issueOnly
        btnIssue.isEnabled = issueOnly
        btnAll.alpha = if (!issueOnly) 1f else 0.55f
        btnIssue.alpha = if (issueOnly) 1f else 0.55f
    }

    private fun render() {
        val text = currentText()
        val wasBottom = scroll.childCount > 0 &&
            scroll.getChildAt(0).bottom - (scroll.height + scroll.scrollY) < 80
        tvLog.text = text.ifEmpty { "（暂无日志）" }
        if (wasBottom) scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun currentText(): String {
        val lines = Diag.snapshot()
        val filtered = if (issueOnly) {
            lines.filter { it.level == Diag.Level.WARN || it.level == Diag.Level.ERROR }
        } else {
            lines
        }
        return buildString {
            append("加速器日志 · 仅内存保存 · 共 ").append(filtered.size).append(" 条\n")
            append("=".repeat(40)).append("\n")
            for (l in filtered) {
                append(fmtTime(l.time)).append(' ')
                append(l.level.name.padEnd(5)).append(' ')
                append('[').append(l.tag).append("] ")
                append(l.text).append('\n')
            }
        }
    }

    private fun fmtTime(t: Long): String =
        java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date(t))
}
