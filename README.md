# Hello World

An Android VPN proxy client powered by Hysteria 2, featuring a custom user-space TCP/DNS engine, per-app bypass routing, LAN bypass, multi-profile management, and EN/ZH/RU localization.

[中文文档](README.zh-CN.md)

## Features

- **Hysteria 2 Core + Automatic Fallback**
  - Uses `ss-local` (`127.0.0.1:1088`) over Hysteria 2 forwarding (`127.0.0.1:18388`) by default.
  - Automatically detects missing remote `ss` (or missing `libss-local.so`) and switches to Hysteria 2's native `socks5` listener on `127.0.0.1:1088`.
  - Clean JSON config output (`hysteria.json`), loopback-only local proxy binding (`127.0.0.1`), and per-profile optional TLS `SNI` / insecure toggle (default `true` for self-signed servers).
- **Custom User-Space VPN Engine**
  - `VpnService` TUN interface (`MTU 1400`, TCP segment cap `1360`).
  - Bounded upload channel with TCP backpressure and non-SYN stray packet filtering.
  - DNS caching (`1.1.1.1` / `8.8.8.8`) with TTL tracking and persisted hot-domain stats.
- **Routing & Bypass**
  - Per-app bypass mode with search.
  - LAN bypass via `excludeRoute` on Android 13+ (API 33+) and exact public IPv4 CIDR subtraction on Android 8–12 (API 26–32).
- **Multi-Language Support**
  - English (default), Simplified Chinese (`zh`), and Russian (`ru`), with Android 13+ per-app language selector (`locales_config.xml`).
- **Update Checker**
  - Zero-dependency GitHub Releases check (manual button in Config + silent check every 24h on launch), opening the system browser to download the latest APK.

## Requirements

- Android 8.0+ (`minSdk 26`, `targetSdk 34`)
- ARM64 (`arm64-v8a`) device
- Prebuilt native binaries placed under `app/src/main/jniLibs/arm64-v8a/`:
  - `libhysteria.so` (required — Hysteria 2 client compiled for Android arm64)
  - `libss-local.so` (optional — falls back to native Hysteria 2 SOCKS5 if omitted)

## Build

```bash
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

Output APK: `app/build/outputs/apk/debug/app-debug.apk`

## Security Notes

- `android:allowBackup="false"` is enabled to prevent backing up profile credentials.
- Local SOCKS5 (`1088`) and HTTP (`8118`) listeners are normalized to `127.0.0.1`.
- For production servers with valid CA certificates, uncheck **Allow insecure TLS** in the profile editor and set `SNI` if needed.

## License

[MIT](LICENSE)
