package com.accelerator.android

import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 主界面。
 *
 * 只做三件事：
 *  1. 申请 VPN 授权并启停 [AcceleratorVpnService]；
 *  2. 展示实时统计（命中数、流量、活跃连接）与模块状态；
 *  3. 跑一次"系统 vs 加速器"的连通性对比。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var tvDetail: TextView
    private lateinit var btnToggle: com.google.android.material.button.MaterialButton
    private lateinit var tvStats: TextView
    private lateinit var tvModules: TextView
    private lateinit var tvTargets: TextView
    private lateinit var testContainer: LinearLayout
    private lateinit var btnTest: com.google.android.material.button.MaterialButton

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val testRunning = AtomicBoolean(false)

    /** 每次 onResume 刷新一次的可取消刷新器 */
    private val refreshTask = object : Runnable {
        override fun run() {
            safeRender()
            if (!isFinishing) mainHandler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        tvDetail = findViewById(R.id.tvDetail)
        btnToggle = findViewById(R.id.btnToggle)
        tvStats = findViewById(R.id.tvStats)
        tvModules = findViewById(R.id.tvModules)
        tvTargets = findViewById(R.id.tvTargets)
        testContainer = findViewById(R.id.testContainer)
        btnTest = findViewById(R.id.btnTest)

        btnToggle.setOnClickListener { toggle() }
        btnTest.setOnClickListener { runSelfTest() }
        findViewById<com.google.android.material.button.MaterialButton>(R.id.btnLogs).setOnClickListener {
            startActivity(android.content.Intent(this, LogActivity::class.java))
        }
        findViewById<com.google.android.material.button.MaterialButton>(R.id.btnCa).setOnClickListener {
            startActivity(android.content.Intent(this, HelpActivity::class.java))
        }
        findViewById<com.google.android.material.button.MaterialButton>(R.id.btnHelp).setOnClickListener {
            startActivity(android.content.Intent(this, HelpActivity::class.java).putExtra(HelpActivity.EXTRA_TAB, 1))
        }

        AppGlobals.uiRefresh = {
            mainHandler.post { safeRender() }
        }
        TargetRegistry.onChanged = {
            mainHandler.post { safeRenderStats() }
        }

        AppGlobals.appContext = applicationContext

        // 上次启动如果崩溃过，把记录直接显示出来，不用翻日志
        val crash = lastCrash()
        if (crash != null) {
            tvDetail.text = "上次启动崩溃：\n" + crash.take(1500)
            Diag.e("MainActivity", "检测到上次崩溃记录")
        }

        requestNotificationPermissionIfNeeded()
        safeRender()
    }

    /**
     * 渲染的安全包装：任何一处渲染异常都不允许把 App 弄崩，
     * 否则用户只会看到"闪退"且拿不到任何信息。
     */
    private fun safeRender() {
        runCatching { render() }.onFailure {
            val msg = describeError(it)
            Diag.e("MainActivity", "render 失败: $msg")
            runCatching { tvDetail.text = "界面渲染异常：$msg" }
        }
    }

    private fun safeRenderStats() {
        runCatching { renderStats() }.onFailure {
            Diag.e("MainActivity", "renderStats 失败: ${describeError(it)}")
        }
    }

    /** 读取上次崩溃记录（由 AccApp 写入） */
    private fun lastCrash(): String? = runCatching {
        val f = java.io.File(filesDir, "crash.txt")
        if (f.exists() && f.length() > 0) f.readText() else null
    }.getOrNull()

    override fun onResume() {
        super.onResume()
        mainHandler.removeCallbacks(refreshTask)
        mainHandler.post(refreshTask)
        // 首次进入自动跑一次自检（不阻塞 UI）
        if (testContainer.childCount == 0 && !testRunning.get()) {
            mainHandler.postDelayed({ runSelfTest() }, 400)
        }
    }

    override fun onPause() {
        super.onPause()
        mainHandler.removeCallbacks(refreshTask)
    }

    override fun onDestroy() {
        super.onDestroy()
        AppGlobals.uiRefresh = null
        TargetRegistry.onChanged = null
    }

    // ----------------------------------------------------------- 启停

    private fun toggle() {
        if (AppGlobals.running) {
            AcceleratorVpnService.stop(this)
            AppGlobals.statusText = "正在停止…"
            safeRender()
            mainHandler.postDelayed({ safeRender() }, 800)
            return
        }

        val intent = VpnService.prepare(this)
        if (intent != null) {
            // 还没授权：跳系统授权页，回来后 onActivityResult 继续
            startActivityForResult(intent, REQ_VPN)
            return
        }
        startVpn()
    }

    private fun startVpn() {
        AppGlobals.statusText = getString(R.string.status_starting)
        AppGlobals.lastError = ""
        safeRender()
        AcceleratorVpnService.start(this)
    }

    @Deprecated("Android 11+ 仍可用，且 VpnService.prepare 的授权只能靠它")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_VPN) return
        if (resultCode == RESULT_OK) {
            startVpn()
        } else {
            Toast.makeText(this, "未获得 VPN 授权，无法加速", Toast.LENGTH_LONG).show()
            AppGlobals.statusText = getString(R.string.status_idle)
            safeRender()
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                runCatching {
                    requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
                }
            }
        }
    }

    // ----------------------------------------------------------- 渲染

    private fun render() {
        val running = AppGlobals.running
        tvStatus.text = AppGlobals.statusText.ifBlank {
            if (running) getString(R.string.status_running) else getString(R.string.status_idle)
        }
        btnToggle.text = if (running) getString(R.string.btn_stop) else getString(R.string.btn_start)
        btnToggle.setBackgroundResource(if (running) R.drawable.bg_btn_stop else R.drawable.bg_btn_start)

        val lines = mutableListOf<String>()
        lines += if (running) "状态：已接管 GitHub 相关域名的连接路径" else "状态：未接管任何流量"
        lines += "清单：${DomainCatalog.PATTERNS.size} 条规则 · 永远直连 ${DomainCatalog.BYPASS_ALWAYS.size} 条"
        lines += "解析：DNS-over-TLS（223.5.5.5 / 119.29.29.29），失败回退 UDP"
        lines += "优选：并发 TCP 测速 ${IpSelector.PROBE_PARALLELISM_HINT} 路，2 秒超时"
        if (AppGlobals.lastError.isNotBlank()) lines += "最近错误：${AppGlobals.lastError}"
        tvDetail.text = lines.joinToString("\n")

        renderStats()
        renderModules()
    }

    private fun renderStats() {
        val accel = TargetRegistry.acceleratedTotal.get()
        val bypass = TargetRegistry.bypassTotal.get()
        val conns = ProxyConnection.activeCount()
        tvStats.text = buildString {
            append("加速命中：").append(accel).append(" 次\n")
            append("直连放行：").append(bypass).append(" 次\n")
            append("活跃连接：").append(conns).append(" 条\n")
            append("累计流量：").append(fmtBytes(TargetRegistry.bytesTotal.get())).append("\n")
            append("警告 / 错误：").append(Diag.warnCount.get()).append(" / ").append(Diag.errorCount.get())
        }
        val top = TargetRegistry.top(8)
        tvTargets.text = if (top.isEmpty()) {
            "尚无记录（加速服务启动后，命中的 GitHub 域名会出现在这里）"
        } else {
            top.joinToString("\n") { s ->
                val ms = if (s.lastMs > 0) fmtMs(s.lastMs) else "—"
                "${s.host}  ${s.count.get()}次  ${s.lastIp}  $ms"
            }
        }
    }

    private fun renderModules() {
        val m = Diag.moduleStatus
        if (m.isEmpty()) {
            tvModules.text = "模块状态：尚未启动"
            return
        }
        tvModules.text = "模块：" + m.entries.joinToString(" · ") { "${it.key}=${it.value}" }
    }

    // ----------------------------------------------------------- 自检

    private fun runSelfTest() {
        if (!testRunning.compareAndSet(false, true)) return
        btnTest.isEnabled = false
        btnTest.text = "测速中…"
        renderPlaceholder("正在解析并测速…")

        Thread({
            val results = try {
                SelfTest(applicationContext).run()
            } catch (e: Exception) {
                Diag.w("SelfTest", "自检异常: ${describeError(e)}")
                emptyList()
            }
            mainHandler.post {
                renderResults(results)
                testRunning.set(false)
                btnTest.isEnabled = true
                btnTest.text = "重新测速"
            }
        }, "selftest").start()
    }

    private fun renderPlaceholder(text: String) {
        testContainer.removeAllViews()
        testContainer.addView(row("", text, "", subtitle = true))
    }

    private fun renderResults(results: List<SelfTest.Result>) {
        testContainer.removeAllViews()
        if (results.isEmpty()) {
            testContainer.addView(row("", "自检未返回结果（检查网络）", ""))
            return
        }
        for (r in results) {
            val system = if (r.systemMs >= 0) fmtMs(r.systemMs) else "失败"
            val accel = if (r.accelMs >= 0) fmtMs(r.accelMs) else "失败"
            val better = r.accelMs in 1 until r.systemMs
            testContainer.addView(row(r.host, system, accel, highlight = better))
            if (r.note.isNotBlank()) {
                val hint = TextView(this).apply {
                    text = "  ↳ ${r.note}"
                    textSize = 11f
                    setTextColor(getColor(R.color.text_secondary))
                }
                testContainer.addView(hint)
            }
        }
        val tip = TextView(this).apply {
            text = "左：运营商 DNS 解析后直连  右：DoT 纯净解析 + 优选 IP\n（右侧更短 = 加速生效）"
            textSize = 11f
            setTextColor(getColor(R.color.text_secondary))
            setPadding(0, dp(6), 0, 0)
        }
        testContainer.addView(tip)
    }

    private fun row(host: String, sys: String, acc: String, highlight: Boolean = false, subtitle: Boolean = false): LinearLayout {
        val ll = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        if (subtitle) {
            val tv = TextView(this).apply {
                text = host + sys + acc
                textSize = 12f
                setTextColor(getColor(R.color.text_secondary))
            }
            ll.addView(tv)
            return ll
        }
        val hostView = TextView(this).apply {
            text = host
            textSize = 13f
            setTextColor(getColor(R.color.text_primary))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f)
            ellipsize = android.text.TextUtils.TruncateAt.END
            maxLines = 1
        }
        val sysView = TextView(this).apply {
            text = sys
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(if (sys == "失败") getColor(R.color.bad) else getColor(R.color.text_secondary))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val accView = TextView(this).apply {
            text = acc
            textSize = 12f
            gravity = Gravity.END
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(
                when {
                    acc == "失败" -> getColor(R.color.bad)
                    highlight -> getColor(R.color.ok)
                    else -> getColor(R.color.text_primary)
                }
            )
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        ll.addView(hostView)
        ll.addView(sysView)
        ll.addView(accView)
        return ll
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val REQ_VPN = 1001
        private const val REQ_NOTIF = 1002
    }
}
