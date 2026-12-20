# Hello World

An Android VPN proxy client powered by Hysteria 2, featuring a custom user-space TCP/DNS engine, per-app bypass routing, LAN bypass, multi-profile management, and EN/ZH/RU localization.

[Simplified Chinese Documentation](README.zh-CN.md)

## Features

- **Hysteria 2 Core + Automatic Fallback**
  - Uses `ss-local` (`127.0.0.1:1088`) over Hysteria 2 forwarding (`127.0.0.1:18388`) by default, waiting for `18388` to listen before starting `ss-local`.
  - Automatically detects missing remote `ss` (or missing `libss-local.so`) and switches to Hysteria 2's native `socks5` listener on `127.0.0.1:1088`.
  - Tested with Hysteria 2 `v2.14.1` (`quic-go v0.65.1`).
  - Clean JSON config output (`hysteria.json`) and per-profile optional TLS `SNI` / insecure toggle (default `true` for self-signed servers).
- **Custom User-Space VPN Engine**
  - `VpnService` TUN interface (`MTU 1400`, `SYN-ACK` `MSS=1360`, TCP segment cap `1360`).
  - `TCP_NODELAY`, `128KB` socket buffers, `64KB` read buffer, batched upload writes, bounded upload queue with backpressure, and non-SYN stray packet filtering.
  - **DNS Acceleration**: concurrent dual-server race (`1.1.1.1` / `8.8.8.8`), single-flight deduplication, pooled DNS-over-TCP connections, TTL-aware caching, proactive pre-expiry refresh, and concurrent hot-domain preheating on startup.
- **Routing & Bypass**
  - Per-app bypass list with search + one-tap clear button, **Selected only** filter, automatic pruning of uninstalled packages, `DiffUtil` animations, icon caching, and bottom **Save & Apply** bar.
  - Overview **Bypass List** row links straight to the Routing tab; **DNS Cache** row opens the hot-domain list.
  - LAN bypass via `excludeRoute` on Android 13+ (API 33+) and exact public IPv4 CIDR subtraction on Android 8–12 (API 26–32).
- **UI & Multi-Language Support**
  - Concentric water-ripple animation on ON/OFF toggle (`WaterRippleView`, zero idle CPU/battery cost).
  - English (default), Simplified Chinese (`zh`), and Russian (`ru`), with Android 13+ per-app language selector (`locales_config.xml`).
- **Update Checker**
  - Zero-dependency GitHub Releases check (manual button in Config + silent check every 24h on launch), opening the system browser to download the latest APK.

## Requirements

- Android 8.0+ (`minSdk 26`, `targetSdk 34`)
- ARM64 (`arm64-v8a`) device
- Prebuilt native binaries placed under `app/src/main/jniLibs/arm64-v8a/`:
  - `libhysteria.so` (required — Hysteria 2 client for Android arm64)
  - `libss-local.so` (optional — falls back to native Hysteria 2 SOCKS5 if omitted)

## Build

```bash
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

Output APK: `app/build/outputs/apk/debug/app-debug.apk`

## Ports & Security Notes

- `127.0.0.1:1088` — Local SOCKS5 proxy (loopback only).
- `127.0.0.1:18388` — Internal Hysteria forwarding port (loopback only).
- `0.0.0.0:8118` — Local HTTP proxy intentionally exposed for LAN sharing (unauthenticated; use with care on public Wi-Fi).
- `android:allowBackup="false"` is enabled to prevent backing up profile credentials.
- For servers with valid CA certificates, uncheck **Allow insecure TLS** in the profile editor and set `SNI` if needed.

## License

[MIT](LICENSE)
