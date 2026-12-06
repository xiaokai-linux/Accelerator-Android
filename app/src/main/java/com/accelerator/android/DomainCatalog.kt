package com.accelerator.android

/**
 * 域名清单 —— 对应 FastGithub 的 `DomainPattern` + `appsettings.*.json`。
 *
 * 匹配规则与 FastGithub 完全一致：
 *   - `*` 只匹配「除 `.` 以外的 0~多个字符」，所以 `*.github.com` 匹配 `api.github.com`
 *     但不匹配 `a.b.github.com`；
 *   - 因此像 `user-images.githubusercontent.com`（三段子域）这种更深的域名，
 *     必须单独写成 `*.*.githubusercontent.com`，这与 FastGithub 在
 *     `appsettings.fastly.json` 里写 `*.*.*.fastly.net` 是同一种做法。
 *
 * 只有命中白名单的域名才会被接管并加速，其余一律原样直连。
 */
object DomainCatalog {

    /** GitHub 主干域名（对应 appsettings.github.json，并按需补齐多层通配） */
    val PATTERNS: List<String> = listOf(
        "github.com",
        "*.github.com",
        "*.*.github.com",
        "*.github.io",
        // GitHub 静态资源 / 用户头像 / release 下载：经常有两层以上子域
        "*.githubusercontent.com",
        "*.*.githubusercontent.com",
        "*.githubassets.com",
        "*.*.githubassets.com",
        "*.githubapp.com",
        "*.github.dev",
        "ghcr.io",
        "*.ghcr.io",
        "git.io",
        "*.github-actions.io",
        // GitHub 加速镜像站（可按需删除）
        "ghproxy.com",
        "*.ghproxy.com",
        "ghproxy.net",
        "*.ghproxy.net",
        // Hugging Face（境外大文件下载，可按需删除）
        "huggingface.co",
        "*.huggingface.co",
        "hf.co",
        "*.hf.co",
    ).distinct()

    /**
     * 永远直连：本机回环、私有网络、系统必需域名。
     * 即使命中上面的模式也不接管，避免破坏系统更新与本地服务。
     */
    val BYPASS_ALWAYS: List<String> = listOf(
        "localhost",
        "*.local",
        "*.lan",
        "*.internal",
        "*.home.arpa",
        "*.in-addr.arpa",
        "*.ip6.arpa",
        // 系统 / 厂商服务
        "*.android.com",
        "*.googleapis.com",
        "*.google.cn",
        "*.gstatic.com",
        "connectivitycheck.gstatic.com",
        "*.microsoft.com",
        "*.windowsupdate.com",
        "dns.msftncsi.com",
        "*.apple.com",
        "*.icloud.com",
        "*.aliyun.com",
        "*.huawei.com",
        "*.miui.com",
        "*.xiaomi.com",
    )

    private val allowRules = PATTERNS.map(::Rule)
    private val denyRules = BYPASS_ALWAYS.map(::Rule)

    /**
     * 是否命中加速清单。
     * @param host 目标域名（不带端口、不含协议）
     */
    fun shouldAccelerate(host: String): Boolean {
        val h = host.trim().trimEnd('.').lowercase()
        if (h.isEmpty()) return false
        // 永远直连优先
        if (denyRules.any { it.matches(h) }) return false
        // 允许列表：取"权重"最高的规则（段数更多者优先）
        val hits = allowRules.filter { it.matches(h) }
        return hits.isNotEmpty()
    }

    /** 与 FastGithub 的 DomainPattern 一致：`*` 不跨 `.` */
    private class Rule(pattern: String) {
        private val segments: List<String> = pattern.lowercase().split('.')

        /** 段数越多越具体，用段数作权重 */
        val weight: Int get() = segments.size

        fun matches(host: String): Boolean {
            val parts = host.split('.')
            if (parts.size != segments.size) return false
            for (i in segments.indices) {
                val p = segments[i]
                if (p == "*") continue
                if (p.startsWith("*")) {
                    // 段内通配：*usercontent
                    if (!parts[i].endsWith(p.substring(1), ignoreCase = true)) return false
                } else if (!p.equals(parts[i], ignoreCase = true)) {
                    return false
                }
            }
            return true
        }
    }
}
