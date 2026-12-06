package com.accelerator.android

import android.content.Intent
import android.os.Bundle
import android.webkit.WebView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.tabs.TabLayout
import java.io.File
import java.util.concurrent.Executors

/**
 * 证书与帮助页 —— 对应 FastGithub 的 `cacert/fastgithub.cer` 导出与安装说明，
 * 以及 README 里"安全性说明 / 合法性说明"两节。
 *
 * 两个标签页：
 *  1. 帮助：内置说明（原理对照、使用步骤、常见问题、合规声明）
 *  2. 已加速域名：当前白名单（取自 [DomainCatalog]）
 */
class HelpActivity : AppCompatActivity() {

    private lateinit var caStore: CaStore
    private lateinit var tvCaInfo: TextView
    private lateinit var web: WebView
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "ca-io").apply { isDaemon = true } }

    /** 让 CaStore 拿到 filesDir */
    private inner class Carrier(private val ctx: android.content.Context) : CaStore.FileCarrier {
        override val filesDir: File get() = ctx.filesDir
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_help)

        tvCaInfo = findViewById(R.id.tvCaInfo)
        web = findViewById(R.id.web)
        caStore = CaStore(Carrier(this))

        findViewById<MaterialToolbar>(R.id.toolbar)
            .setNavigationOnClickListener { finish() }

        val tabs = findViewById<TabLayout>(R.id.tabs)
        tabs.addTab(tabs.newTab().setText("帮助"))
        tabs.addTab(tabs.newTab().setText("已加速域名"))
        val initial = intent.getIntExtra(EXTRA_TAB, 0)
        tabs.getTabAt(initial)?.select()
        showTab(initial)

        tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) = showTab(tab.position)
            override fun onTabUnselected(tab: TabLayout.Tab) {}
            override fun onTabReselected(tab: TabLayout.Tab) {}
        })

        findViewById<MaterialButton>(R.id.btnGen).setOnClickListener { ensureAndExport() }
        findViewById<MaterialButton>(R.id.btnInstall).setOnClickListener { installCa() }
        findViewById<MaterialButton>(R.id.btnDelete).setOnClickListener { confirmDelete() }

        refreshCaInfo()

        // 首次进入若提示需要生成，给个轻提示
        if (!caStore.info().exists) {
            Toast.makeText(
                this,
                "默认加速不需要证书；要抓包/调试再点「生成/导出」",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        io.shutdownNow()
        runCatching { web.stopLoading(); web.destroy() }
    }

    // ------------------------------------------------------------- 标签页

    private fun showTab(index: Int) {
        val html = when (index) {
            1 -> domainsHtml()
            else -> loadAsset("help.html")
        }
        web.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
    }

    private fun loadAsset(name: String): String = try {
        assets.open(name).bufferedReader().use { it.readText() }
    } catch (e: Exception) {
        "<html><body><p>内置文档加载失败：${e.message}</p></body></html>"
    }

    private fun domainsHtml(): String {
        val allow = DomainCatalog.PATTERNS.joinToString("\n") { "  $it" }
        val deny = DomainCatalog.BYPASS_ALWAYS.joinToString("\n") { "  $it" }
        return """
        <!DOCTYPE html><html><head><meta charset="utf-8">
        <meta name="viewport" content="width=device-width,initial-scale=1">
        <style>
          body{font-family:-apple-system,"PingFang SC",sans-serif;padding:14px;line-height:1.7;font-size:14px;color:#222}
          pre{background:#f1f4f2;padding:10px;border-radius:10px;font-size:12.5px;overflow-x:auto}
          h3{color:#1B5E20;margin-top:18px}
        </style></head><body>
        <h3>加速清单（${DomainCatalog.PATTERNS.size} 条）</h3>
        <pre>$allow</pre>
        <h3>永远直连（${DomainCatalog.BYPASS_ALWAYS.size} 条）</h3>
        <pre>$deny</pre>
        <p style="color:#666;font-size:12.5px">匹配规则与 FastGithub 的 DomainPattern 一致：<code>*</code>
        只匹配除点之外的任意字符，因此 <code>*.github.com</code> 匹配 <code>api.github.com</code>，
        不匹配 <code>a.b.github.com</code>。要增删规则，改 <code>DomainCatalog.kt</code> 后重新打包。</p>
        </body></html>
        """.trimIndent()
    }

    // ------------------------------------------------------------- CA

    private fun refreshCaInfo() {
        val info = caStore.info()
        tvCaInfo.text = if (!info.exists) {
            "尚未生成"
        } else {
            buildString {
                append("主题：").append(info.subject).append('\n')
                append("算法：").append(info.keyInfo).append('\n')
                append("有效：").append(info.notBefore).append(" ~ ").append(info.notAfter).append('\n')
                append("SHA-256：").append(info.sha256)
            }
        }
    }

    private fun ensureAndExport() {
        val btn = findViewById<MaterialButton>(R.id.btnGen)
        if (btn.isEnabled.not()) return
        btn.isEnabled = false
        runOnUiThread { tvCaInfo.text = "正在生成 CA（RSA 2048，首次约 1~3 秒）…" }
        io.execute {
            val result = runCatching { caStore.ensure() }
            runOnUiThread {
                btn.isEnabled = true
                result.onSuccess { file ->
                    refreshCaInfo()
                    val shared = shareCertificate(file)
                    Toast.makeText(
                        this,
                        if (shared) "已导出，请在弹出的分享面板中保存到下载目录"
                        else "证书已生成：${file.absolutePath}",
                        Toast.LENGTH_LONG
                    ).show()
                }.onFailure { e ->
                    tvCaInfo.text = "生成失败：${e.message}"
                    Diag.e("CaStore", "生成 CA 失败: ${e.message}")
                }
            }
        }
    }

    /** 用系统分享面板把 .crt 交给文件管理器 / 系统设置 */
    private fun shareCertificate(file: File): Boolean = try {
        val uri = androidx.core.content.FileProvider.getUriForFile(
            this, "$packageName.fileprovider", file
        )
        val share = Intent(Intent.ACTION_SEND).apply {
            type = "application/x-x509-ca-cert"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(share, "保存或安装证书"))
        true
    } catch (e: Exception) {
        Diag.w("HelpActivity", "分享证书失败: ${e.message}")
        false
    }

    /** 直接调起系统"安装证书"（Android 11+ 可通过设置页的 CA 安装页进入） */
    private fun installCa() {
        val cert = caStore.certFile()
        if (cert == null || !cert.exists()) {
            Toast.makeText(this, "请先点「生成/导出」", Toast.LENGTH_SHORT).show()
            return
        }
        // 分享面板让用户把 .crt 存到"下载"目录（系统 CA 安装器只能从文件里选）
        shareCertificate(cert)
        AlertDialog.Builder(this)
            .setTitle("安装为受信任 CA")
            .setMessage(
                "步骤：\n" +
                    "1) 在弹出的分享面板里，把 accelerator-ca.crt 保存到「下载」目录；\n" +
                    "2) 系统设置 → 安全 → 加密与凭据 → 安装证书 → CA 证书；\n" +
                    "3) 若提示「已安装但不被信任」：设置 → 安全 → 信任的凭据 → 用户 → 该 CA → 应用 → 勾选「VPN 和应用」。\n\n" +
                    "注意：CA 私钥只在本机私有目录，请勿分享给他人。"
            )
            .setPositiveButton("打开系统安全设置") { _, _ ->
                runCatching {
                    startActivity(Intent("android.settings.SECURITY_SETTINGS"))
                }.onFailure {
                    runCatching { startActivity(Intent(android.provider.Settings.ACTION_SETTINGS)) }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmDelete() {
        if (!caStore.info().exists) {
            Toast.makeText(this, "当前没有 CA", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("删除本机 CA？")
            .setMessage("会删除私钥与证书文件。若你已在系统里安装过，请另行到「信任的凭据」中移除。")
            .setPositiveButton("删除") { _, _ ->
                io.execute {
                    caStore.delete()
                    runOnUiThread {
                        refreshCaInfo()
                        Diag.i("CaStore", "CA 已删除")
                        Toast.makeText(this, "已删除", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun nowStr(): String =
        java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.CHINA).format(java.util.Date())

    companion object {
        const val EXTRA_TAB = "tab"
    }
}
