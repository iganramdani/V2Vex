<div align="center">

<img src="docs/banner.svg" alt="V2Vex v4.1.1 — Two-Tone Minimalist Android Proxy Flagship" width="100%" />

<br/>

[![Latest Release](https://img.shields.io/github/v/release/iganramdani/V2Vex?style=for-the-badge&logo=github&color=F4F4F6&labelColor=121317)](https://github.com/iganramdani/V2Vex/releases/latest)
[![Build Status](https://img.shields.io/github/actions/workflow/status/iganramdani/V2Vex/build-release.yml?style=for-the-badge&logo=githubactions&color=10B981&labelColor=121317)](https://github.com/iganramdani/V2Vex/actions)
[![Android](https://img.shields.io/badge/Android-10%2B%20(API%2029--35)-10B981?style=for-the-badge&logo=android&logoColor=white&labelColor=121317)](https://github.com/iganramdani/V2Vex/releases/latest)
[![UX](https://img.shields.io/badge/UX-Two--Tone%20Minimalist-F4F4F6?style=for-the-badge&labelColor=121317)](#-whats-new-in-v411)
[![Credits](https://img.shields.io/badge/Open%20Source-Credits%20%26%20Respect-10B981?style=for-the-badge&labelColor=121317)](#-credits--open-source-respect)

<br/>

### ⚪⚫ Two-Tone Minimalist UX · 🛡️ Pure L3 TUN · ⚡ Dual-Core (Xray + Sing-box) · 🧪 BugHost Sniper · 🪵 Strict-Privacy `.txt` Log

[**⬇️ Download v4.1.1 APK**](https://github.com/iganramdani/V2Vex/releases/latest) •
[**🔥 What's New in v4.1.1**](#-whats-new-in-v411) •
[**🎯 Real-Device Calibration**](#-real-device-forensic-calibration) •
[**⚔️ vs Competitors**](#%EF%B8%8F-vs-competitors) •
[**🙏 Credits & Respect**](#-credits--open-source-respect) •
[**🛠️ Build**](#%EF%B8%8F-build--automation)

</div>

---

## 🚀 Download Ready-to-Install v4.1.1 APK

> [!IMPORTANT]
> **V2Vex v4.1.1** ships **ABI-split APKs** (`arm64-v8a`, `armeabi-v7a`, and `universal`) with pinned & SHA-256 verified **`XTLS/Xray-core`**, **`SagerNet/sing-box`**, native C **`hev-socks5-tunnel`**, and **`geoip.dat` & `geosite.dat`** — engineered for Pure L3 TUN telemetry, fast cached DoH DNS, and near-zero screen-off SystemUI wakeups.

<div align="center">

[![Download V2Vex v4.1.1 APK](https://img.shields.io/badge/%E2%AC%87%EF%B8%8F%20DOWNLOAD%20V2VEX%20v4.1.1%20APK%20(arm64%20%7C%20armv7%20%7C%20universal)-10B981?style=for-the-badge&logo=android&logoColor=032217)](https://github.com/iganramdani/V2Vex/releases/latest)

</div>

---

## ⚡ What's New in v4.1.1
- **Accurate 1-Second Notification Speed Meter**: Exact per-second download/upload speed and session totals in the VPN notification while screen is on, staying strictly 0 Hz when screen is off / Doze.
- **Live Load Balance Node Sync**: Automatically detects the active outbound (`proxy`, `proxy-1..N`) chosen by Xray Load Balance and updates the displayed active node across Notification, Dashboard, and NodesScreen in real time.
- **Real Test Delay & Xray 26.11.9 Fixes**: Chunked multi-outbound Real Test Delay in `NodesScreen` (used as Load Balance pool reference), removed `allowInsecure` from Xray 26.11.9 configs, and fixed `https+local://` DNS fallback.

## 🚀 What's New in v4.1.1 (Major Overhaul)
- **Long-Session Reliability**: OS-event-driven network handover (`networkHandle`/`interfaceName` diff + 1s debounce + 5s cooldown), liveness-gated Doze exit recovery (SOCKS5 TCP CONNECT check), 300s `hev-socks5-tunnel` `read-write-timeout`, Xray `sockopt` TCP keepalives, and encrypted DoH+DoT DNS fallback chain.
- **Zero-Wakeup Background**: 0 Hz idle telemetry (`combine(screenOnFlow, hasActiveTelemetryCollectors)`), state-transition-only notifications, batched `LogBuffer` disk writer (`Channel(512, DROP_OLDEST)` + atomic rotation), rolling 20-line crash tail in `XrayProcessManager`, and stripped unused Xray `stats`/`api`/`api-in` & `GLOBAL`-mode GeoData.
- **Deterministic Dual-Core**: Sing-box for Hysteria2/TUIC, Xray-core for all others (no cross-engine restart oscillation).
- **Decluttered UI**: Minimal 4-element `DashboardScreen` with leaf-scoped throughput, 4-category Settings Hub (*General*, *Routing & DNS*, *Core & Advanced*, *Diagnostics & Backup*), and low-frequency `connectionStatus` in `V2VexRoot`.

## 🩹 v4.1.1 Hotfix
- Sing-box 1.14: removed legacy `domain_strategy` (caused `FATAL` exit code 1) -> `route.default_domain_resolver` object.
- Health probe: 3 attempts x 8s (was 1 x 3.5s); hot-reload debounce 900ms (fixes reload loops / `p0 was cancelled`).
- Load balancer: selectable strategy (Least Ping / Random / Round Robin), observatory probe every 10s.

## 🔥 What's New in v4.1.1

| Pillar | v4.1.1 Engineering |
| :--- | :--- |
| 🛡️ **Hardened TLS & Privacy Security** | Never silently downgrades TLS verification (`insecure: true`) on Sing-box fallback when Safe SNI Spoofing (`verifyPeerCertByName`) is active; **Strict Privacy Redaction** (default ON) masks server addresses, SNI, hosts, and paths in `logV2Vex.txt`; optional **SOCKS5/HTTP username+password auth** when `Allow LAN` is enabled; 30-min auto-reset + Home pill for `debug` logs. |
| ⚡ **True Auto Dual-Core Health Failover** | Post-connect HTTP 204 health probe + mutex-guarded runtime crash failover between **Xray-core** and **Sing-box**; Sing-box Multi-Hop Chain (`detour`) support; honest `Xray-only` badges when Sing-box is active; in-memory binary probe cache eliminates redundant Go process spawns. |
| 📦 **ABI-Split APKs & Reproducible Builds** | Separate `arm64-v8a`, `armeabi-v7a`, and `universal` APKs + `SHA256SUMS.txt` cut download size cleanly; pinned core versions & SHA-256 checksums in [`scripts/core-versions.env`](scripts/core-versions.env). |
| 🎛️ **Settings, Routing & MIUI Polish** | Local editable state + inline validation + Apply for Port, MTU, DNS, and Fragment inputs (zero keystroke snapping or hot-reload churn); real installed-vs-latest version comparison in `Check Core`; MIUI Powerkeeper + Autostart deep-links & banner restore; GeoSite/GeoIP tag validation warnings & stable `packId` Quick Packs; SpeedLab metered network data warning. |
| 📊 **Pure L3 TUN Speed Meter** | Eliminates Android eBPF `127.0.0.1` loopback inflation by reading directly from native `TProxyGetStats()` (`hev-socks5-tunnel` TUN read/write counters) + `SpeedLabTrafficCounter`, paired with `PowerManager.isInteractive` screen-off power saving. |
| 🧪 **BugHost / CDN Sniper & 1-Click WARP** | Concurrent TLS SNI + HTTP HEAD scanner + Xray `verifyPeerCertByName` Safe SNI Spoofing, plus built-in pure-Kotlin RFC 7748 Curve25519 Cloudflare WARP generator ready for direct or Multi-Hop Chain (`Bug Node → WARP Clean IP`). |

---

## 🔬 Real-Device Forensic Calibration

V2Vex was forensically audited on real Android hardware (**Xiaomi Redmi Note 9 `M2003J15SC` · Helio G85 · Android 12 · IPv6/NAT64 Mobile Carrier**):

<details open>
<summary><b>🔍 Real-World Telemetry & Fixes (Click to inspect)</b></summary>

<br/>

1. **Solved Loopback UID Counter Inflation**: On Android 12+ eBPF, `TrafficStats.getUidTxBytes()` counts Xray writing downloaded data over `127.0.0.1` to `hev-socks5-tunnel` as "Upload". V2Vex reads pure L3 `tun0` counters directly from `TProxyGetStats()` (verified against `heiher/hev-socks5-tunnel` `src/hev-jni.c` & `hev-socks5-tunnel.c`: `stats[1]` = TUN read / upload, `stats[3]` = TUN write / download).
2. **Solved Raw UDP DNS Delay**: Added `protocol: "dns"` (`dns-out`) + top-priority port-53 hijack so DNS queries use encrypted DoH multiplexing + RAM cache instead of opening new UDP-over-HTTPUpgrade streams.
3. **Solved QUIC-over-HTTPUpgrade Pipe Storms**: Enabled 1-tap `QUIC 443 BLOCK` so YouTube/Instagram/Chrome immediately negotiate fast HTTP/2 over TCP instead of tunneling lossy UDP:443 over TCP transports.
4. **Solved Carrier NAT64 (`64:ff9b::/96`) & SNI-Spoof `x509` Errors**: Added `UseIPv4` outbound dial strategy + `verifyPeerCertByName` certificate pinning (with strict anti-downgrade guard on Dual-Core fallback).

</details>

---

## ⚔️ vs Competitors

| Capability | ⚪ **V2Vex v4.1.1** | v2rayNG | NekoBox | HTTP Custom | Hiddify |
| :--- | :---: | :---: | :---: | :---: | :---: |
| **UX Design** | **Two-Tone Minimalist (Compose M3)** | Legacy XML | Legacy XML | Ad-heavy XML | Heavy Flutter |
| **Pure L3 Speed Meter + Screen-Off Saver** | ✅ Verified `TProxyGetStats` | ⚠️ Basic | ⚠️ Basic | ❌ Basic | ⚠️ High RAM |
| **Strict-Privacy `.txt` Diagnostic Export** | ✅ Save & Share `logV2Vex.txt` | ❌ Raw text | ❌ Raw text | ❌ Minimal | ⚠️ Heavy |
| **Safe SNI Spoofing (`verifyPeerCertByName`)** | ✅ 1-Tap UI Pinning | ⚠️ Manual | ❌ Rare | ❌ Forces Insecure | ❌ No |
| **Built-in BugHost / CDN Sniper Studio** | ✅ Concurrent TLS/CDN Scanner | ❌ No | ❌ No | ⚠️ Separate tool | ❌ No |
| **1-Click Free Cloudflare WARP + Chain** | ✅ Zero-Dep X25519 | ❌ No | ❌ Manual | ❌ No | ✅ Built-in |
| **Multi-Stream SpeedLab v2 (True RTT)** | ✅ Keep-Alive + Metered Guard | ❌ Ping only | ❌ URL test | ❌ No | ❌ Ping only |

---

## 🙏 Credits & Open-Source Respect

**V2Vex** stands on the shoulders of giants. Full respect and gratitude to the open-source authors whose work makes V2Vex possible (see [CREDITS.md](CREDITS.md) and **Settings → Open-Source Credits & Respect** inside the app):

- 🛡️ **[@RPRX](https://github.com/RPRX) & Project X Contributors** — [**XTLS/Xray-core**](https://github.com/XTLS/Xray-core) (`MPL-2.0`): For engineering VLESS, XTLS-Vision, REALITY, XHTTP, and the core proxy runtime.
- ⚡ **Wanli He ([@heiher](https://github.com/heiher))** — [**heiher/hev-socks5-tunnel**](https://github.com/heiher/hev-socks5-tunnel) (`MIT`): For the ultra-fast, tiny native C L3 TUN-to-SOCKS5 engine (`libhev-socks5-tunnel.so`).
- 📦 **nekohasekai ([@nekohasekai](https://github.com/nekohasekai))** — [**SagerNet/sing-box**](https://github.com/SagerNet/sing-box) (`GPL-3.0`): For pioneering universal proxy schemas & Modular Dual-Core Hysteria2/TUIC interoperability.
- 🌍 **[@Loyalsoldier](https://github.com/Loyalsoldier)** — [**Loyalsoldier/v2ray-rules-dat**](https://github.com/Loyalsoldier/v2ray-rules-dat) (`GPL-3.0`): For maintaining high-precision `geoip.dat` & `geosite.dat` routing rules.
- 🧭 **[@2dust](https://github.com/2dust)** ([v2rayNG](https://github.com/2dust/v2rayNG)) & **[@MatsuriDayo](https://github.com/MatsuriDayo)** ([NekoBoxForAndroid](https://github.com/MatsuriDayo/NekoBoxForAndroid)): For pioneering Android V2Ray/Xray URI standards and community conventions.
- 🔐 **Jason A. Donenfeld** ([WireGuard](https://www.wireguard.com/)), **Daniel J. Bernstein** (X25519), **Cloudflare**, **JetBrains**, and **AOSP**.

---

## 🛠️ Build & Automation

<details>
<summary><b>🧑‍💻 Local Build, Pinned Cores, Unit Tests & Tasker Automation Intents</b></summary>

<br/>

```bash
# 1. Fetch pinned & SHA-256 verified Xray-core, Sing-box, hev-socks5-tunnel & GeoData
#    (Versions pinned in scripts/core-versions.env; pass --latest to check upstream latest)
chmod +x scripts/update-core.sh
./scripts/update-core.sh

# 2. Run unit tests & build ABI-split release APKs (arm64-v8a, armeabi-v7a, universal)
gradle testDebugUnitTest assembleRelease --no-daemon
```

### 🤖 Tasker / MacroDroid / ADB Broadcast Intents
```bash
adb shell am broadcast -a com.v2vex.client.AUTOMATION_CONNECT -n com.v2vex.client/.service.AutomationReceiver
adb shell am broadcast -a com.v2vex.client.AUTOMATION_DISCONNECT -n com.v2vex.client/.service.AutomationReceiver
adb shell am broadcast -a com.v2vex.client.AUTOMATION_TOGGLE -n com.v2vex.client/.service.AutomationReceiver
```

</details>

---

<div align="center">

**Engineered with precision · Minimalist by conviction · Respectful to Open Source.**

</div>
