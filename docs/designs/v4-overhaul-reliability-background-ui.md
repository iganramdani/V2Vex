# V2Vex v4.0 Major Overhaul: Long-Session Reliability, Zero-Wakeup Background, and Decluttered UI

* **Author:** iganramdani
* **Date:** 2026-12-01

## Overview

V2Vex is an Android L3 TUN proxy client built on `hev-socks5-tunnel`, `Xray-core`, and `Sing-box`. After v3.3.1 fixed the Sing-box crash and reload loop, three core user problems remain:

1. **Silent "no internet" after long connections**: After extended idle/Doze periods or cellular handovers, apps report no internet while the VPN stays `CONNECTED`. In `logV2Vex_(1).txt`, this correlates with repeated `app/dns: Post "https://1.1.1.1/dns-query": io: read/write on closed pipe` errors, 60-second `hev-socks5-tunnel` read/write timeouts tearing down idle pipes, and missing Doze-exit/network-loss socket recovery.
2. **Heavy background footprint**: `V2VexVpnService` wakes the CPU every 2.5 seconds even when the screen is off (~1,440 wakeups/hour), allocates new list snapshots on every tick, fires continuous 10-second `observatory` HTTP probes 24/7 when failover is enabled, spawns a new coroutine and disk write per log line in `LogBuffer`, and keeps unused Xray `stats`/`api`/`api-in` enabled.
3. **Dense, stacked UI**: `DashboardScreen.kt` (502 lines) stacks 7 vertical sections including duplicated `SpeedLab` and Xray-only toggles, while `SettingsScreen.kt` (1,477 lines) packs 9 dense cards of basic and expert controls into a single flat scroll. `V2VexRoot.kt` also collects 16 `StateFlow`s (including 500ms telemetry) at the root composable.

This overhaul targets broad Android devices (not only the Xiaomi Redmi Note 9 test phone) and separates core network/background fixes from the UI redesign so regressions can be isolated and verified.

## Analysis

### 1. Core Contradictions & Inventive Resolutions

* **Contradiction A — Long-Session Reliability vs. Zero Background Wakeups**:
  * *Problem*: Keeping DoH HTTP/2 pools and upstream proxy sockets alive across Android Doze normally tempts periodic keepalive timers, which drain battery.
  * *Resolution (Inversion + Cheap Dispensables)*: Stop fighting Doze with timers. Treat idle upstream/DoH sockets as dispensable and recover strictly on OS events: listen to `ACTION_DEVICE_IDLE_MODE_CHANGED` (Doze exit), `ACTION_SCREEN_ON`, and `ConnectivityManager.NetworkCallback` (`onAvailable`, `onLost`, `onCapabilitiesChanged`) with debounce to flush/re-dial stale connections on wake or network handover. Pair this with `tcpKeepAliveIdle` / `tcpKeepAliveInterval` / `tcpUserTimeout` in Xray `sockopt`, a longer `hev-socks5-tunnel` `read-write-timeout`, and a non-stalling DNS fallback/bootstrap path.
  * *Trade-off*: First packet after Doze exit or network switch incurs ~100–300ms handshake latency.

* **Contradiction B — Live Speed Telemetry vs. Lightweight Background Execution**:
  * *Problem*: `startTelemetryLoop()` polls JNI `TProxyGetStats()` every 500ms (screen on) and 2500ms (screen off), updating `VpnStateHolder` and `NotificationManager` continuously.
  * *Resolution (Demand-Driven Execution)*: Suspend `telemetryJob` completely (0 Hz, 0 wakeups) when the screen is off and no UI collector is active. Resume polling only when the UI is visible (`Lifecycle.State.STARTED` / active collector). Update the foreground notification only on state transitions (`Connected`, `Reconnecting`, `Error`) instead of every second. Replace per-line `LogBuffer` disk coroutines with a batched channel flusher and keep a rolling tail buffer in `XrayProcessManager` for accurate crash attribution.
  * *Trade-off*: Brief ~200–500ms warm-up gap on the speed counter when reopening the app.

* **Contradiction C — Power-User Proxy Controls vs. Decluttered UI**:
  * *Problem*: Exposing every Xray/Sing-box knob on the main dashboard and a 1,477-line settings screen creates stacked cards and high cognitive load.
  * *Resolution (Segmentation + Progressive Disclosure)*: Strip `DashboardScreen` down to Connection Orb, Active Node selector, and compact live throughput (removing redundant `SpeedLab` strip and Xray-only quick toggles). Split `SettingsScreen` into a categorized hub (*General*, *Routing & DNS*, *Core & Advanced*, *Diagnostics*) with opinionated presets that reveal deep knobs only when drilled into. Scope `vpnSnapshot` collection strictly to leaf composables so non-dashboard tabs do not recompose every 500ms.
  * *Trade-off*: Power users take 1–2 extra taps to reach deep protocol settings.

### 2. Critical Technical Findings from Codebase Audit

* **Xray 26.11 Deprecations & Dead Overhead (`XrayConfigGenerator.kt`)**:
  * Move `freedom.domainStrategy` (`L285`) to `streamSettings.sockopt.domainStrategy`.
  * Migrate `nonIPQuery: "skip"` (`L294`) to the modern `rules` schema.
  * Strip unused `stats`, `policy.system`, `api`, and `api-in` (`dokodemo-door:10810`) since metering uses `TProxyGetStats()`.
  * Only load `geoip.dat` / `geosite.dat` when active rules actually reference them (skip in `GLOBAL` mode).
  * Remove continuous 10-second `observatory` probing during idle/Doze; make failover reactive or use long intervals paused on screen-off.
* **Dual-Core Auto-Fallback Risk (`V2VexVpnService.kt`)**:
  * Runtime cross-engine failover (Xray → Sing-box) and 3×8s blocking health probes can block `lifecycleMutex` for up to 24s and silently drop Xray-only `geosite:`/`geoip:`/fragment/mux rules on Sing-box. Deterministic per-protocol engine selection (Sing-box for Hysteria2/TUIC, Xray for the rest) is simpler and safer.
* **Settings Migration Safety (`SettingsModels.kt`)**:
  * Existing persisted JSON settings must remain backward-compatible (`ignoreUnknownKeys = true`, default values, `@SerialName` where needed) so upgrading users do not lose profiles or settings.

## Goals vs. Non-Goals

* **In-Scope Goals:**
  1. **Phase 1 — Core Reliability & Zero-Wakeup Background**:
     * Eliminate post-idle/Doze "no internet" blackholes (DoH pipe recovery, `hev-socks5-tunnel` timeout tuning, OS-event-driven handover/Doze-exit recovery, TCP keepalive sockopts).
     * Fix Xray 26.11 deprecation warnings (`freedom.domainStrategy`, `nonIPQuery`) and remove unused `stats`/`api`/`api-in` overhead.
     * Achieve 0 Hz telemetry polling when screen is off / UI is backgrounded, batch `LogBuffer` disk writes, fix `XrayProcessManager` crash-tail capture, and stop 24/7 10s observatory storms.
     * Verify with an automated unit test suite and a documented Doze soak-test protocol (`adb shell dumpsys deviceidle force-idle`).
  2. **Phase 2 — UI & Information Architecture Overhaul**:
     * Declutter `DashboardScreen` (Orb, Active Node, compact live throughput only).
     * Refactor monolithic `SettingsScreen` (1,477 lines) into categorized sub-screens/hub (*General*, *Routing & DNS*, *Core & Advanced*, *Diagnostics*).
     * Scope `vpnSnapshot` collection to leaf composables in `V2VexRoot` and support adaptive Material 3 layouts across screen sizes.

* **Out-of-Scope Non-Goals:**
  * Replacing `hev-socks5-tunnel`, `Xray-core`, or `Sing-box` with different native engines.
  * Moving `V2VexVpnService` to a separate Android process (`android:process=":vpn"`) with AIDL/IPC unless profiling proves single-process memory trimming fails LMKD on 3–4GB devices.
  * Adding new proxy protocols or rewriting `BugHostSniper`, `WarpGenerator`, `UriParser`, or `SpeedLab` benchmark logic.
  * Building a custom non-Material-3 UI component library.

## Alternatives Weighed

1. **Periodic Background Keepalive Timer (Rejected)**: Running a 30–60s background heartbeat to keep DoH/proxy sockets warm would directly violate the lightweight background requirement and drain battery. Replaced by OS-event-driven recovery on Doze exit / network handover.
2. **Multi-Process `:vpn` Architecture via AIDL (Deferred / Rejected for now)**: Isolating the VPN service in a separate OS process reduces UI heap retention, but introduces significant IPC serialization complexity and state-sync bugs. Deferred unless single-process trimming + 0-Hz idle telemetry proves insufficient on 3–4GB RAM devices.
3. **Keeping Runtime Dual-Core Health-Probe Failover (Challenged — Pending User Decision)**: Keeping live Xray ↔ Sing-box fallback adds up to 24s connect-path stalls and can silently bypass Xray-only routing/adblock rules. Deterministic per-protocol engine selection is the cleaner alternative.
4. **Shipping Core + UI Overhaul in One Unstaged Commit (Rejected)**: Bundling deep VPN lifecycle changes with a full multi-screen UI rewrite makes regressions hard to isolate. Staged into Phase 1 (Core/Background) and Phase 2 (UI).

## Key Decisions & Staging for Next Steps

1. **Staged Execution (Approved)**: Ship and verify **Phase 1 (Core Reliability + Zero-Wakeup Background)** first, followed by **Phase 2 (Decluttered UI Overhaul)** so network/background regressions are isolated from UI changes.
2. **Deterministic Engine Selection (Approved)**: Remove runtime cross-engine auto-failover (Xray ↔ Sing-box) and blocking 3×8s health probes; use deterministic per-protocol selection (Sing-box for Hysteria2/TUIC, Xray for the rest) so Xray-only rules are never silently dropped.
3. **Zero-Wakeup Observatory & Background Policy (Approved)**: Remove 24/7 10-second `observatory` probing during idle/Doze; use reactive failover or screen-on-only / long-interval probing, 0 Hz idle telemetry, and batched `LogBuffer` disk writes.
4. **Categorized Settings Hub & Minimal Dashboard (Approved)**: Declutter `DashboardScreen` (Orb, Active Node, compact throughput) and split `SettingsScreen` into *General*, *Routing & DNS*, *Core & Advanced*, and *Diagnostics*.
