# Hello World

基于 Hysteria 2 的 Android VPN 代理客户端，内置自研用户态 TCP/DNS 引擎、分应用绕过分流、局域网绕过、多线路管理，支持英 / 中 / 俄三语。

[English Documentation](README.md)

## 核心特性

- **Hysteria 2 核心 + 自动回退**
  - 默认走 `ss-local (127.0.0.1:1088) → Hysteria 2 转发 (127.0.0.1:18388)`，并等待 `18388` 就绪后再拉起 `ss-local`，避免重启瞬间的 `SOCKS5 status: 5`。
  - 自动检测服务端缺失 `ss`（或本地缺少 `libss-local.so`），命中后自动切换为 Hysteria 2 原生 `socks5: 127.0.0.1:1088`。
  - 已适配验证 Hysteria 2 `v2.14.1`（`quic-go v0.65.1`）。
  - 输出干净的 JSON 配置（`hysteria.json`），支持按线路配置可选 TLS `SNI` 与「允许不安全 TLS」开关（默认勾选，适配自签证书节点）。
- **自研用户态 VPN 引擎**
  - `VpnService` TUN 接口（`MTU 1400`、`SYN-ACK` `MSS=1360`、TCP 下行分片上限 `1360`）。
  - 开启 `TCP_NODELAY`、`128KB` Socket 缓冲、`64KB` 下行读缓冲、上传批量合并 `flush()`、有界上传队列背压防 OOM，以及非 SYN 残留包过滤。
  - **DNS 加速**：`1.1.1.1` / `8.8.8.8` 双路竞速、同域名并发去重（Single-flight）、DNS-over-TCP 长连接池复用、TTL 感知缓存、临期（`≤30s`）后台预刷，以及启动时并发预热热点域名。
- **分流与绕过**
  - 分应用绕过列表支持搜索 + 一键清空 `×` 按钮、**仅看已选**筛选、自动清理已卸载包名、`DiffUtil` 位移动画、图标内存缓存，以及与配置页一致的底部 **保存并应用** 栏。
  - 首页 **绕过清单** 行可直接点击跳转至分流页；**DNS 加速** 行可查看热点缓存详情。
  - 绕过局域网：Android 13+（API 33+）使用 `excludeRoute`；Android 8–12（API 26–32）使用精确公网 IPv4 CIDR 减除算法。
- **界面与多语言**
  - 开关按钮支持同心水波纹特效（`WaterRippleView`）：开启向外扩散、关闭向内轻收，空闲时 0 帧开销。
  - 支持英文（默认）、简体中文（`zh`）、俄文（`ru`），并在 Android 13+ 注册系统级应用语言切换（`locales_config.xml`）。
- **更新检查**
  - 零依赖检测 GitHub Releases（配置页手动「检查更新」+ 启动时每 24 小时静默检查），发现新版本后弹窗跳转浏览器下载 APK。

## 环境要求

- Android 8.0+（`minSdk 26`，`targetSdk 34`）
- ARM64（`arm64-v8a`）设备
- 预编译二进制需放置在 `app/src/main/jniLibs/arm64-v8a/`：
  - `libhysteria.so`（必需 — Android arm64 Hysteria 2 客户端）
  - `libss-local.so`（可选 — 缺失时自动使用 Hysteria 2 原生 SOCKS5）

## 构建

```bash
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

产物路径：`app/build/outputs/apk/debug/app-debug.apk`

## 端口与安全说明

- `127.0.0.1:1088` — 本地 SOCKS5 代理（仅本机回环）。
- `127.0.0.1:18388` — Hysteria 内部转发端口（仅本机回环）。
- `0.0.0.0:8118` — HTTP 代理（刻意监听 `0.0.0.0` 用于局域网共享；无密码认证，公共 Wi-Fi 下请注意风险）。
- 已设置 `android:allowBackup="false"`，防止系统备份带出节点凭证。
- 使用正规 CA 证书的服务端，可在「编辑线路」中取消勾选 **允许不安全 TLS** 并按需填写 `SNI`。

## 许可证

[MIT](LICENSE)
