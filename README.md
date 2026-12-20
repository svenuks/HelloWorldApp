# Hello World (v1.4.0)

<p align="center">
  <img src="app/src/main/res/drawable/ic_logo.xml" width="128" height="128" alt="Hello World Logo"/>
</p>

<p align="center">
  <strong>专为 Android 设计的免 Root 高性能多协议代理客户端</strong><br/>
  纯 Kotlin · 系统级 VpnService · SOCKS5 + Hysteria QUIC 双核驱动
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Platform-Android%207.0%2B-brightgreen?style=flat-square"/>
  <img src="https://img.shields.io/badge/Kotlin-1.9.0%2B-blueviolet?style=flat-square"/>
  <img src="https://img.shields.io/badge/Min%20SDK-24-orange?style=flat-square"/>
  <img src="https://img.shields.io/badge/Target%20SDK-34-blue?style=flat-square"/>
  <img src="https://img.shields.io/badge/License-MIT-lightgrey?style=flat-square"/>
</p>

---

## 📖 项目简介

`Hello World` 是一款专为 Android 平台量身打造的**免 Root 高性能多协议代理客户端**，采用纯 Kotlin 语言开发。它基于 Android 系统级 `VpnService` 接口，在用户态（User Space）实现了完整的 TUN 网络包处理管线，深度集成 **SOCKS5 直连核心**与 **Hysteria v2（QUIC/UDP）双核驱动**。

本项目融合了以下先进技术与设计理念：

- **赛博极光 Cyberpunk** 暗黑设计美学，带来极富科技感的视觉体验
- **主动式自愈（Self-Healing）** 机制，解决锁屏休眠后网络断连痛点
- **90 秒 NAT 保活** 定时器，穿透移动基站和运营商的 UDP NAT 超时回收
- **零 Wakelock** 省电设计，让 Android 系统能 100% 进入 Doze 深睡眠
- **Fake-DNS 分流** + 内核级路由表绕过 LAN，极致分流精度

---

## ✨ 核心特性

### 1. 🌌 赛博极光 Cyberpunk 暗黑设计美学

- **霓虹呼吸状态灯**：首页配备动态呼吸闪烁状态指示器，以赛博绿色（在线）与暗红色（离线）展现当前网盾状态，带来极富未来感的视觉交互体验
- **三色分层高精度面板**：所有流量与网速数据均采用单小数位精细化格式输出，配以白色（累计流量）与高辨识度霓虹蓝（实时速度），布局美观匀称
- **玻璃拟态底栏（Glassmorphism）**：配置与控制界面均采用悬浮式磨砂玻璃底栏设计，所有操作按键永久置于视口之内，告别繁琐的上下划动
- **极光粒子动画**：连接状态切换时触发全屏极光流动效果，视觉冲击力十足

### 2. ⚡ 双核驱动，极致网络吞吐

- **SOCKS5 直连协议**：完美支持标准 TCP SOCKS5 代理及用户名/密码认证（RFC 1928）
- **Hysteria v2 加速转发**：深度对接 Hysteria 核心（基于 UDP/QUIC 协议），内置 BBR 拥塞控制算法，上/下行配额各 100 Mbps，在弱网及移动网络下实现 **2–3× 的网络吞吐加速**
- **HTTP 代理（端口 8118）**：Hysteria 模式下同时开放本地 HTTP 代理监听（`127.0.0.1:8118`），满足 HTTP-only 应用场景
- **智能 DNS 安全解析（Fake-DNS）**：将 Fake-IP 网段（`198.18.0.0/16`）与安全 DNS 解析完全隔离，缓存 TTL 延长至 300 秒，避免后台应用发起重复冗余解析
- **Masquerade 伪装**：Hysteria 配置内置 `proxy masquerade`，将 QUIC 流量伪装为正常的 HTTPS/Bing 访问流量，有效规避 DPI 深度包检测

### 3. 🔋 100% 深度休眠，极致省电优化

- **零 Wakelock 设计**：彻底移除所有耗电的 `PARTIAL_WAKE_LOCK` 及 Wi-Fi 高性能锁。完全依靠系统底层套接字网络中断事件唤醒数据传输，使手机在闲置时能够 100% 进入系统深睡眠（Doze Mode）
- **AlarmManager 精准定时**：使用 `AlarmManager.setAndAllowWhileIdle()` 在 Doze 模式下精准调度保活心跳，不持有任何长期 Wakelock，对电池影响极低
- **即时会话回收机制**：TCP 会话在断开连接的瞬间，通过轻量级 Lambda 回调立即将其从 `ConcurrentHashMap` 中移出，彻底消除内存抖动和 GC 压力

### 4. 🛠️ 锁屏唤醒·主动自愈恢复（Self-Healing）

这是本项目最核心的技术亮点，专门解决以下痛点：

> **问题**：手机锁屏进入 Doze 休眠后，运营商/路由器会回收 UDP NAT 端口映射。解锁后 Hysteria 的 QUIC 隧道已"失效"，需要 3–5 秒重新建立，期间所有应用出现短暂"无网络"。

本项目通过以下三层防护机制彻底解决此问题：

#### 层 1：后台 90 秒 NAT 保活心跳（锁屏期间）

```
ACTION_SCREEN_OFF → scheduleKeepAliveAlarm() → 90s AlarmManager(Doze-Wakeup)
       ↓
sendKeepAlivePing() → 检测 Hysteria 进程存活 → 通过 SOCKS5 对 8.8.8.8:53 建立 TCP 握手
       ↓
关闭 Socket（仅用于刷新 UDP NAT 映射） → 重新调度下一次 90s 保活
```

- **为何是 90 秒**：绝大多数移动运营商和家庭路由器的 UDP NAT 超时时间在 120–180 秒之间。以 90 秒为周期发送心跳，能在最苛刻的网络环境下确保 NAT 映射永不超时
- **Phantom Process 监控**：每次保活心跳同时检测 Hysteria 进程是否已被 Android 系统的 Phantom Process Killer 强制杀死，若进程已死则立即原地拉起

#### 层 2：解锁瞬时连通性检测（亮屏时）

```
ACTION_USER_PRESENT（屏幕解锁）→ 取消保活闹钟 → runInstantUnlockConnectivityCheck()
       ↓
延迟 800ms（等待网络状态稳定）→ 尝试 SOCKS5 连通检测（最多重试 2 次，超时 1.5s）
       ↓
失败 → triggerHysteriaRestart()（5 秒防抖）→ restartHysteriaService()
```

- **精确触发时机**：监听 `ACTION_USER_PRESENT` 而非 `ACTION_SCREEN_ON`，确保只在用户真正解锁后才检测，避免亮屏不解锁的误触发
- **800ms 稳定等待**：解锁后先等待 800ms，让 Android 网络层完成路由重建
- **双重重试**：连通检测最多重试 2 次（间隔 1000ms），确保网络抖动不会误触发重启

#### 层 3：5 秒防抖自愈重启（triggerHysteriaRestart）

```kotlin
private fun triggerHysteriaRestart() {
    val now = System.currentTimeMillis()
    // 5 秒内只允许触发一次重启，防止保活失败与亮屏检测在同一时刻重合导致双重重启
    if (now - lastAutoRestartTime > 5000) {
        lastAutoRestartTime = now
        restartHysteriaService()  // → HysteriaService.ACTION_RESTART
    }
}
```

- **防止双重重启**：解锁检测失败与保活心跳失败可能同时触发，5 秒防抖确保只执行一次重启
- **全量清洁重启**：`ACTION_RESTART` 会先执行 `pkill` 杀死残留进程，再重新写入配置文件并拉起全新的 Hysteria 进程

### 5. 🛡️ 智能分流与局域网绕过（Bypass LAN）

- **RFC 1918 私有地址内核级排除**：开启"绕过局域网"后，不再进行慢速的应用层过滤，而是**直接在 Linux 内核路由表中动态注入 28+ 个精确公网 CIDR 网段**，从底层完全排除 `10.0.0.0/8`、`172.16.0.0/12`、`192.168.0.0/16`、`127.0.0.0/8`（回环）、`169.254.0.0/16`（链路本地）等私有地址范围。本地 NAS、打印机、局域网设备永远保持直连！
- **应用级精准分流**：支持**黑名单模式**（选中应用绕过代理，其余走 VPN）与**白名单模式**（仅选中应用走 VPN，其余直连）双模式切换
- **防回环死锁**：自动将应用自身包名（`com.example.socks5vpn`）从所有代理路由规则中排除，彻底杜绝因代理客户端流量被自身 VPN 截获而导致的路由死锁

### 6. 📊 高精度实时流量统计

- **秒级双向网速监测**：每 1 秒采样一次上下行字节数，计算精确的实时上传/下载速率（B/s 至 GB/s 自动换算），显示于首页面板
- **累计流量统计**：通过 `AtomicLong` 线程安全地累计上传/下载总量，支持手动一键清零重置
- **原子操作无锁统计**：使用 `AtomicLong.addAndGet()` 在任意线程中安全累积字节数，无需加锁，高并发下性能零损耗

---

## 🏗️ 技术架构

```
┌─────────────────────────────────────────────────────────────┐
│                         UI Layer                            │
│  MainActivity（霓虹仪表盘）· ConfigActivity（配置页）         │
│  AppSelectActivity（应用分流）· DnsActivity（DNS 设置）       │
└──────────────────────────┬──────────────────────────────────┘
                           │ Intent / Broadcast
┌──────────────────────────▼──────────────────────────────────┐
│                     Service Layer                           │
│                                                             │
│  ┌─────────────────────────────────────────────────────┐   │
│  │            Socks5VpnService (前台服务)                │   │
│  │  · TUN 网口建立 & 数据包读取循环                       │   │
│  │  · TCP 包解析 → processTcpPacket()                   │   │
│  │  · UDP/DNS 包解析 → DnsProcessor                     │   │
│  │  · 实时速率统计（speedCalcJob）                        │   │
│  │  · 屏幕事件监听（screenReceiver）                      │   │
│  │  · 网络变化监听（networkCallback）                     │   │
│  │  · 90s NAT 保活（keepAliveReceiver + AlarmManager）   │   │
│  │  · 解锁连通性检测 + 5s 防抖自愈重启                    │   │
│  └──────────────────────────┬──────────────────────────┘   │
│                             │ ACTION_RESTART                │
│  ┌──────────────────────────▼──────────────────────────┐   │
│  │            HysteriaService (前台服务)                 │   │
│  │  · 管理 libhysteria.so 子进程生命周期                  │   │
│  │  · 自动 3 秒崩溃重启（START_STICKY）                   │   │
│  │  · SOCKS5 监听 127.0.0.1:1088                        │   │
│  │  · HTTP 代理监听 127.0.0.1:8118                         │   │
│  │  · Masquerade 伪装为 Bing HTTPS 流量                  │   │
│  └─────────────────────────────────────────────────────┘   │
└─────────────────────────────────────────────────────────────┘
                           │
┌──────────────────────────▼──────────────────────────────────┐
│                    Protocol Layer                           │
│  TcpSession    · 完整 TCP 状态机（SYN/SYN-ACK/FIN/RST）    │
│  Socks5Client  · SOCKS5 握手 + 目标地址建立（RFC 1928）     │
│  DnsProcessor  · Fake-DNS 缓存（TTL 300s, 198.18.0.0/16）  │
│  IpPacket      · IPv4 头部解析与校验和计算                  │
│  TcpPacket     · TCP 头部解析（flags/seq/ack/options）      │
└─────────────────────────────────────────────────────────────┘
```

### 数据流向（Hysteria 模式）

```
App（网络请求）
    → Android TUN 接口（10.0.0.1/24）
    → Socks5VpnService 读取 IPv4 数据包
    → IpPacket 解析 → TcpPacket 解析
    → TcpSession（完整 TCP 状态机）
    → Socks5Client 连接本地 SOCKS5（127.0.0.1:1088）
    → HysteriaService（libhysteria.so 子进程）
    → QUIC/UDP 加密隧道 → 远端 Hysteria 服务器
    → 目标网站/服务
```

---

## 🚀 快速开始

### 环境要求

| 工具 | 最低版本 |
|------|---------|
| Android Studio | Hedgehog 2023.1+ |
| Android SDK | API 34（Target）/ API 24（Min） |
| Gradle | 8.0+ |
| Kotlin | 1.9.0+ |
| JDK | 17+ |

### 一键编译

```bash
# 克隆仓库
git clone https://github.com/svenuks/HelloWorldApp.git
cd HelloWorldApp

# 编译 Debug APK（无需签名）
./gradlew assembleDebug
```

编译成功后，APK 输出路径：
```
app/build/outputs/apk/debug/app-debug.apk
```

### USB 调试部署

连接 Android 手机并开启 USB 调试，一键安装：

```bash
adb install -r ./app/build/outputs/apk/debug/app-debug.apk
```

### 使用流程

1. **SOCKS5 直连模式**：进入"设置"页面，填写 SOCKS5 服务器地址、端口及认证信息，返回首页点击"连接"按钮
2. **Hysteria 模式**：进入"Hysteria 配置"页面，填写服务器地址（`host:port`）与认证密钥（auth），保存后返回首页开启连接
3. **应用分流**：进入"应用代理"，选择黑名单/白名单模式并勾选需要代理或绕过的应用
4. **局域网直连**：在设置页开启"绕过局域网"，本地 NAS、路由器管理界面等将自动直连

---

## 📂 项目结构

```
HelloWorldApp/
├── app/
│   ├── src/main/
│   │   ├── AndroidManifest.xml       # VPN/前台服务权限 & 组件声明
│   │   ├── java/com/example/socks5vpn/
│   │   │   ├── ui/
│   │   │   │   ├── MainActivity.kt         # 霓虹仪表盘主界面
│   │   │   │   ├── ConfigActivity.kt       # SOCKS5 & Hysteria 配置页
│   │   │   │   ├── AppSelectActivity.kt    # 应用分流选择页
│   │   │   │   └── DnsActivity.kt          # DNS 路由设置页
│   │   │   ├── service/
│   │   │   │   ├── Socks5VpnService.kt     # 核心 VPN 服务（TUN + 保活 + 自愈）
│   │   │   │   └── HysteriaService.kt      # Hysteria 子进程管理服务
│   │   │   ├── protocol/
│   │   │   │   ├── TcpSession.kt           # 完整 TCP 状态机实现
│   │   │   │   ├── Socks5Client.kt         # SOCKS5 RFC 1928 握手客户端
│   │   │   │   ├── DnsProcessor.kt         # Fake-DNS 处理器（TTL 300s）
│   │   │   │   ├── IpPacket.kt             # IPv4 包头解析 & 校验和
│   │   │   │   └── TcpPacket.kt            # TCP 包头解析（标志位/序列号）
│   │   │   ├── prefs/
│   │   │   │   └── PrefsManager.kt         # SharedPreferences 配置持久化
│   │   │   ├── data/
│   │   │   │   ├── Socks5Config.kt         # SOCKS5 配置数据模型
│   │   │   │   └── HysteriaConfig.kt       # Hysteria 配置数据模型
│   │   │   └── adapter/
│   │   │       └── AppListAdapter.kt       # 应用列表 RecyclerView 适配器
│   │   └── res/
│   │       ├── drawable/                   # 极光主题图标 & 矢量资源
│   │       ├── layout/                     # 赛博风 XML 布局文件
│   │       └── values/                     # 霓虹色系主题配置
│   └── jniLibs/
│       └── arm64-v8a/
│           └── libhysteria.so              # Hysteria v2 核心二进制（ARM64）
├── build.gradle
├── settings.gradle
└── local.properties                        # 本地 Android SDK 路径（不入 Git）
```

---

## ⚙️ Hysteria 配置详解

应用自动在 `filesDir/hysteria.yaml` 写入以下配置并启动 `libhysteria.so` 子进程：

```yaml
server: <your-server>:<port>
auth: <your-auth-key>
tls:
  insecure: true           # 允许自签名证书

bandwidth:
  up: 100 mbps             # 上行带宽配额（BBR 控制）
  down: 100 mbps           # 下行带宽配额（BBR 控制）

transport:
  type: udp                # 使用 UDP/QUIC 传输层

masquerade:
  type: proxy
  proxy:
    url: https://www.bing.com/   # 伪装为正常 HTTPS Bing 访问
    rewriteHost: true

socks5:
  listen: 127.0.0.1:1088    # 本地 SOCKS5 代理端口

http:
  listen: 127.0.0.1:8118    # 本地 HTTP 代理端口（可供浏览器直接使用）
```

---

## 🔬 自愈机制详解（开发者视角）

### 保活时序图

```
锁屏
  │
  ├─ ACTION_SCREEN_OFF
  │       └─ scheduleKeepAliveAlarm() → AlarmManager 90s（Doze 穿透）
  │
  │  [90s 后，即使 Doze 也会唤醒]
  │
  ├─ ACTION_KEEP_ALIVE（BroadcastReceiver）
  │       ├─ 检测 HysteriaService.isRunning && isProcessAlive()
  │       │       └─ 进程已死 → triggerHysteriaRestart()（立即拉起）
  │       ├─ Socks5Client.establishTunnel(8.8.8.8:53, timeout=1.5s)
  │       │       └─ 连接失败 → triggerHysteriaRestart()（自愈重启）
  │       └─ scheduleKeepAliveAlarm() → 再调度 90s
  │
解锁
  │
  ├─ ACTION_USER_PRESENT
  │       ├─ cancelKeepAliveAlarm()（停止保活循环）
  │       └─ runInstantUnlockConnectivityCheck()
  │               ├─ delay(800ms)（等待网络层稳定）
  │               ├─ 尝试 SOCKS5 连通（attempt 1, timeout=1.5s）
  │               │       └─ 失败 → delay(1000ms)
  │               ├─ 尝试 SOCKS5 连通（attempt 2, timeout=1.5s）
  │               │       └─ 失败 → triggerHysteriaRestart()
  │               └─ 成功 → 网络完全就绪，用户无感知
  │
  ├─ triggerHysteriaRestart()
  │       └─ 5s 防抖判断（lastAutoRestartTime）
  │               └─ 通过 → restartHysteriaService()
  │                           └─ HysteriaService.ACTION_RESTART
  │                                   ├─ pkill libhysteria.so（清理残留）
  │                                   ├─ 重写 hysteria.yaml
  │                                   └─ 启动全新子进程
  │
正常使用（网络完全恢复）
```

### 关键参数说明

| 参数 | 值 | 说明 |
|------|-----|------|
| 保活间隔 | 90 秒 | 低于大多数运营商 UDP NAT 超时（120–180s） |
| 解锁稳定等待 | 800 ms | 等待 Android 路由层重建完成 |
| SOCKS5 连通超时 | 1500 ms | 快速判定隧道是否存活 |
| 连通检测重试 | 2 次 | 容忍网络短暂抖动 |
| 自愈防抖间隔 | 5 秒 | 避免多事件同时触发导致双重重启 |
| Hysteria 崩溃重启 | 3 秒 | HysteriaService 自身崩溃后的自动重启延迟 |

---

## 🛡️ 权限说明

| 权限 | 用途 |
|------|------|
| `BIND_VPN_SERVICE` | 建立系统级 TUN 虚拟网卡 |
| `FOREGROUND_SERVICE` | 保持 VPN 和 Hysteria 服务在后台持续运行 |
| `FOREGROUND_SERVICE_SPECIAL_USE` | Android 14+ 前台服务类型声明 |
| `RECEIVE_BOOT_COMPLETED` | （预留）开机自启动 |
| `USE_EXACT_ALARM` | 精确调度 90s NAT 保活定时器 |

---

## 🤝 贡献与感谢

如果您觉得本项目对您有所帮助，欢迎为我们点上一个 **Star** 🌟！

本项目仍在持续优化迭代中，非常欢迎：
- 提交 **Issue** 反馈 Bug 或建议新功能
- 提交 **Pull Request** 改进代码质量或增加新特性
- 分享给有需要的朋友

---

## 📄 许可证

本项目基于 [MIT License](LICENSE) 开源发布。

> ⚠️ 本项目仅供学习交流与技术研究使用。请遵守当地法律法规，切勿用于任何违法用途。
