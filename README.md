# 加速器（安卓版）· FastGithub 原理移植

> 基于 `D:\downloads\FastGithub`（dotnetcore/FastGithub 的社区改版）原理，为 Android 平台重写的
> **GitHub 域名智能加速器**。这不是翻墙工具、不做流量加密、不提供任何境外信道。

---

## 0. 一句话原理

FastGithub 做的事可以拆成三步，安卓版一一对应：

| 步骤 | FastGithub（Windows/Linux/Mac） | 本 App（Android） | 代码 |
|---|---|---|---|
| ① 纯净解析 | 自建 DNSoverTLS 上游（dnscrypt-proxy :5533 + 8.8.8.8/114.114.114.114 回退）拿到未被污染的 IP | 自写 DNS 客户端：DoT 走 223.5.5.5/119.29.29.29，回退明文 UDP | `DohLiteClient.kt` |
| ② 优选 IP | 对同域名的全部 A/AAAA 并发 TCP 建连，按耗时排序，失败剔除，缓存 5 分钟 | 同样并发建连测速（2s 超时、6 路并行），最快者优先 | `IpSelector.kt` |
| ③ 域名分流 | WinDivert 劫持 DNS 包把清单域名解析到 127.0.0.1，再改写 TCP 包到本地代理 | `VpnService` 建 TUN + 127.0.0.1 本地正向代理，只接管清单内的域名 | `AcceleratorVpnService.kt` / `LocalProxyServer.kt` / `ProxySession.kt` |

**加速的本质**：GitHub 在国内的问题，绝大多数不是"带宽不够"，而是
**域名被解析到一个不通 / 绕远的 IP**。把 IP 选对，速度就回来了——这正是 FastGithub 的全部秘密，
也是本 App 只做 TCP/DNS 层就能生效的原因。

---

## 1. FastGithub 源码解析（读源码得出的结论）

### 1.1 工程结构

```
FastGithub.Configuration   → DomainPattern（通配符域名）、DomainConfig、TlsSniPattern、端口分配
FastGithub.DomainResolve   → DnsClient（多上游顺序尝试）、IPAddressService（测速）、DnscryptProxy
FastGithub.Http            → HttpClientHandler（拿优选 IP 做 TLS 直连，严格校验证书）
FastGithub.HttpServer      → Kestrel：HttpProxyMiddleware / TunnelMiddleware / TlsInvadeMiddleware
FastGithub.PacketIntercept → WinDivert：DNS 包改写到 127.0.0.1；TCP 端口重定向（22→随机、80/443→本地）
FastGithub.UI              → WinForms 界面（日志、流量）
```

### 1.2 关键代码路径（真读过的）

**`DomainPattern.cs`**：`*` 只匹配除 `.` 之外的字符，所以 `*.github.com` 匹配 `api.github.com`
但**不**匹配 `a.b.github.com`。有多层子域的站点（如 `user-images.githubusercontent.com`），
FastGithub 自己也是写 `*.*.*.fastly.net` 这种多条规则来覆盖的（见 `appsettings.fastly.json`）。

**`DnsClient.cs`**：
- `GetDnsServersAsync` 先给 dnscrypt-proxy 的本地端口（5533）**两次**机会，再逐个尝试 `FallbackDns`；
- `IsDnsAvailableAsync` 对每个上游做 **TCP 53 端口连通性探测**，2 秒超时，结果缓存 5 分钟；
- `OrderByConnectAnyAsync` 对同一域名的多个地址**并发建连**，`Task.WhenAny` 拿到最快的一个放首位，然后取消其余；
- `LookupCoreAsync` 里明确排除了回环地址，TTL 夹在 30s ~ 10min 之间。

**`IPAddressService.cs`**：每个 `IPEndPoint` 记录 connect 耗时，正常结果缓存 **5 分钟**，
本地网络类错误（`NetworkDown` / `NetworkUnreachable`）只缓存 **1 分钟**，建连超时 5 秒。

**`TunnelMiddleware.cs`**：CONNECT 请求进来后，若域名命中清单就交给 `domainResolver` 拿优选 IP 并直连；
**未命中就 `yield new DnsEndPoint(targetHost, targetPort)`——原样放过**，不做任何干预。这是"最小影响面"的设计。

**`HttpClientHandler.cs`**：先连 TCP，再在同一个 Socket 上 `SslStream.AuthenticateAsClientAsync`，
TLS 校验**严格**（除个别域名显式配置 `TlsIgnoreNameMismatch`）。

### 1.3 FastGithub 的"Windows 专属"手段，以及为什么安卓不能用

| Windows 手段 | 作用 | 安卓能否复用 |
|---|---|---|
| WinDivert 改 DNS 包 | 把清单域名 A 记录改成 127.0.0.1 | ❌ 需要内核驱动，Android 无对应 API |
| WinDivert 改 TCP 目的端口 | 22/80/443 → 本地代理端口 | ❌ 同上 |
| 改系统 hosts / 注册表 ProxyOverride | 强制走本地代理 | ❌ 需要 root；手机一般无法改 hosts |
| 自动安装 CA 到系统信任库 | 客户端无条件信任 | ❌ App 无权写系统信任库，只能导出让用户手动装 |

于是安卓端只能换一套"官方允许的方式"，这就是下一节。

---

## 2. 安卓端方案：为什么是「VpnService + 本地正向代理」

`VpnService` 是 Android 唯一允许 App 接管其它 App 流量的合法入口，但它给到你的**只是 IP 包**
（TUN 设备），要真正转发必须自己实现一份用户态 TCP/IP 栈（Netstack / smoltcp 那类），
工作量大、易出 bug，还会拖慢所有流量。

本实现因此走了另一条路：

```
┌──────────────────────────────────────────────────────────┐
│  AcceleratorVpnService                                   │
│   ├─ VpnSetup.establish()  → 建 TUN（10.8.0.2/32 + DNS） │
│   ├─ TunEngine.startReading() → 读 TUN 并丢弃（防堵塞）  │
│   └─ LocalProxyServer.start() → 127.0.0.1:随机端口        │
│            │                                             │
│            ├─ ProxySession：解析 CONNECT / Host          │
│            │     ├─ 命中清单 → DohLiteClient 纯净解析    │
│            │     │              → IpSelector 并发测速    │
│            │     │              → ConnectorSupport 建连  │
│            │     └─ 未命中   → protect() 后直连          │
│            └─ ProxyConnection：64KiB 双向对拷            │
└──────────────────────────────────────────────────────────┘
```

### 2.1 两个必须踩对的坑

**坑 1：VPN 自己吃掉自己的流量。**
开了 `VpnService` 之后，本进程发的 Socket 也会进 VPN 路由，形成"代理连代理"死循环。
解法：所有出站 Socket 在 `connect()` 之前先 `VpnService.protect(socket)`；
连 127.0.0.1 的 `ServerSocket` 也要 `protect`。
代码位置：`ConnectorSupport.connector()`、`LocalProxyServer.start()`（`vpnProtectAny(ss)`）。

**坑 2：TUN 不读会卡死整个 VPN。**
TUN 是有界环形缓冲，只建不读，内核写满后会判定 VPN 无响应，影响所有 App 联网。
解法：`TunEngine` 起一个专门的读线程，**读完即丢**。
因为真正的加速发生在本地代理里，不需要 TUN 转发任何包。

### 2.2 为什么"不下全局路由"也不影响其它 App

`VpnSetup` 只下发虚拟网卡地址与 DNS，不下 `0.0.0.0/0` 全局路由。
代价是"系统不会把其它 App 的流量塞进 VPN"，好处是**不会拖慢正常的国内上网**；
GitHub 相关的加速由本地代理按域名白名单完成，效果等价。

> 如果你需要真正的"全局接管"（例如为了统一做 DNS 优选），
> 在 `VpnSetup.establish()` 里加 `builder.addRoute("0.0.0.0", 0)` 即可，
> 但那样必须把 TUN 读循环改造成协议栈转发，超出本工程当前范围。

### 2.3 证书策略

FastGithub 会为每台机器生成自签 CA 并装进系统，以便对部分域名做"DNS 包改写 + TLS 介入"。
在 Android 上：
- **默认加速不需要证书**：我们只在 TCP/DNS 层工作，完全不碰 TLS 内容；
- 只有"抓包 / 对比明文"这类调试需求才需要 CA；
- `X509Builder.kt` 用纯 Kotlin 手写 DER 生成 X.509 v3 自签 CA（无第三方密码库依赖），
  `CaStore.kt` 负责持久化与导出，`HelpActivity` 负责走系统安装流程。

---

## 3. 目录结构

```
加速器安卓版/
├── settings.gradle.kts / build.gradle.kts / gradle.properties
├── gradle/wrapper/gradle-wrapper.properties
├── .github/workflows/build-apk.yml        # 推 GitHub 后自动出 APK
├── check_refs.js                          # 静态引用自检脚本（node 跑）
├── README.md / 原理对照.md / 构建说明.md / 使用指南.md
└── app/
    ├── build.gradle.kts / proguard-rules.pro
    └── src/
        ├── main/
        │   ├── AndroidManifest.xml
        │   ├── assets/help.html           # App 内置原理/使用说明
        │   ├── java/com/accelerator/android/   ← 27 个 Kotlin 文件
        │   └── res/  (layout / values / drawable / xml / mipmap)
        └── test/java/com/accelerator/android/DomainCatalogTest.kt
```

---

## 4. 构建与安装

### 4.1 本地构建（需 JDK 17 + Android SDK）

```bash
cd 加速器安卓版
# 首次用本机已有 gradle 生成 wrapper（当前目录只提供了 wrapper.properties）
gradle wrapper --gradle-version 8.9

./gradlew testDebugUnitTest      # 单元测试：域名匹配 + 请求头解析
./gradlew assembleDebug          # 产出 app/build/outputs/apk/debug/app-debug.apk
./gradlew assembleRelease        # 产出 release（默认 debug 签名，可直接安装）
```

国内网络访问不到 `dl.google.com` 时，把 `settings.gradle.kts` 里注释掉的
阿里云镜像放开即可。

### 4.2 不想装环境？让 GitHub 帮你编（推荐）

不需要 JDK、不需要 Android Studio，5 分钟拿到 APK。完整步骤见 [构建说明 §3](构建说明.md)，速览：

```powershell
# ① 先在 https://github.com/new 建一个空仓库（不要勾 README/.gitignore/license）
cd D:\deepseek_harness_workplace\加速器安卓版

git config --global user.name  "你的名字"          # 只需一次
git config --global user.email "你的邮箱@example.com"

git init -b main
git add .
git commit -m "init: Android GitHub 加速器"
git remote add origin https://github.com/你的用户名/accelerator-android.git
git push -u origin main
```

推送时 GitHub 要求认证：**密码框填 Personal Access Token**（Settings → Developer settings →
Personal access tokens → Tokens (classic)，勾 `repo`），不是账号密码。

推成功后：仓库 → **Actions** → **build-apk** → 等 3~6 分钟 → 页面最下方 **Artifacts** 下载
`accelerator-android-apk`，解压即得 `app-release.apk`。

### 4.3 安装与使用

1. 安装 APK → 打开 → 点「开始加速」；
2. 系统弹出 VPN 授权，点**允许**；
3. 状态变「加速中」，直接开 GitHub 网页 / App / `git clone`；
4. 停止点「停止加速」，或从通知栏关闭。

> 同一时间只能有一个 App 持有系统 VPN。若开着别的代理/VPN 软件，先关掉它。

---

## 5. 自检与调参

主界面「连通性自检」会并行跑两个路径并对比：

```
github.com              系统 失败        加速器 128ms (3IP)
api.github.com          系统 642ms       加速器  95ms (2IP)
```

- 左：运营商 DNS 解析 → 直连（≈ 没装加速器时的表现）
- 右：DoT 纯净解析 + 并发测速 → 最优 IP

常见调参点：

| 位置 | 参数 | 说明 |
|---|---|---|
| `DohLiteClient.kt` | `dotServers` | 换加密上游（需支持 DoT:853） |
| `DohLiteClient.kt` | `fallbackServers` | 明文回退上游，与 FastGithub 的 `FallbackDns` 对应 |
| `IpSelector.kt` | `PROBE_TIMEOUT_MS` | 测速超时，移动网络 2s 较稳 |
| `IpSelector.kt` | `TTL_OK` / `TTL_BAD` | 结果缓存时长（与 FastGithub 的 5min/1min 对齐） |
| `DomainCatalog.kt` | `PATTERNS` | 加速白名单 |
| `DomainCatalog.kt` | `BYPASS_ALWAYS` | 永远直连（系统、私有网络） |

---

## 6. 合规与安全（与 FastGithub README 一致）

- **不是翻墙工具**：不做隧道、不做额外加解密，流量始终走运营商正常的国际出入口通道；
- **不加速游戏**：只针对 GitHub 类域名的 TCP 连接质量；
- **上游证书严格校验**：使用系统 CA + 主机名校验（`TlsEngine.kt`），不做 blanket-trust；
- **日志不落盘**：`Diag` 只保留内存中最近 500 条，退出即清空；
- **私钥不出本机**：CA 私钥存于 App 私有目录 `files/ca/`，已排除云备份（`data_extraction_rules.xml`）。

---

## 7. 已知限制

1. **TUN 只读不转**：本实现不承担通用隧道功能，TUN 读到的包直接丢弃。
   因此"按域名接管"依赖本地代理与系统 DNS 的配合，而非包级转发。
2. **DoT 依赖运营商可达**：223.5.5.5 / 119.29.29.29 在部分定制网络上可能被限，失败会自动回退 UDP。
3. **部分 ROM 的 VPN 实现差异大**：MIUI / EMUI 等可能额外限制后台、或要求开启"始终开启 VPN"，
   若启动后立刻被撤权，检查系统设置。
4. **release 用 debug 签名**：便于直装；正式分发请替换成自己的 keystore 并妥善保管。
5. **未在真机验证**：本工程在无 JDK / Android SDK 的环境下编写完成，
   已做静态一致性核对（构造签名、资源引用、括号平衡、单元测试语义），
   首次构建若报错请以 Gradle 输出为准。
