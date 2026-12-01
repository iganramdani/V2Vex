# V2Vex v4.0 Major Overhaul: Long-Session Reliability, Zero-Wakeup Background, and Decluttered UI

* **Author:** iganramdani
* **Status:** In Review
* **Date:** 2026-12-01

--------------------------------------------------------------------------------

## Overview

V2Vex is an Android L3 TUN proxy client built on `hev-socks5-tunnel`, `Xray-core`, and `Sing-box`. While v3.3.1 resolved the Sing-box startup crash and reload loop, long-running sessions on real Android devices still hit three structural failures: silent loss of internet after idle/Doze periods, continuous background wakeups and disk I/O, and a dense, stacked UI across the Dashboard and Settings screens.

This design defines a two-phase v4.0 overhaul targeting broad Android devices (with Xiaomi Redmi Note 9 / Android 12 as the reference test device):

* **Phase 1 (Core Reliability & Zero-Wakeup Background)** fixes post-idle connectivity stalls, updates deprecated Xray 26.11 config fields, removes cross-engine restart oscillation, and eliminates screen-off polling wakeups.
* **Phase 2 (UI & Information Architecture Overhaul)** declutters the Dashboard, splits the 1,477-line `SettingsScreen` into categorized sub-screens, and scopes live telemetry collection to leaf composables.

## The Problem

1. **Silent "No Internet" After Long Connections**: After extended idle/Doze periods or cellular network handovers, apps report no internet connection even though V2Vex remains `CONNECTED`. Diagnostic logs (`logV2Vex_(1).txt`) show repeated `app/dns: Post "https://1.1.1.1/dns-query": io: read/write on closed pipe` failures. Because `hev-socks5-tunnel` enforces a 60-second `read-write-timeout`, Xray holds stale HTTP/2 DoH connections without TCP keepalives, and `V2VexVpnService` ignores `onLost`/`onCapabilitiesChanged` and Doze-exit events, DNS and outbound streams stall until the user manually reconnects.
2. **Heavy Background Footprint**: Even when the screen is off and no UI is visible, `V2VexVpnService.startTelemetryLoop()` wakes the CPU every 2,500ms (~1,440 wakeups/hour), allocates new list snapshots on every tick, and updates notifications. When node-level Auto-Failover (`enableAutoFailover`) is enabled, Xray's `observatory` sends HTTPS probes every 10 seconds 24/7. `LogBuffer` spawns a new coroutine and disk write per log line, and `XrayConfigGenerator` enables unused `stats`/`policy`/`api`/`api-in` services.
3. **Dense, Stacked UI**: `DashboardScreen` (502 lines) stacks 7 vertical sections including duplicated `SpeedLab` and Xray-only toggles. `SettingsScreen` (1,477 lines) packs 9 dense cards of basic and expert controls into a single flat scroll. `V2VexRoot` collects 16 `StateFlow`s (including 500ms telemetry) at the root composable, causing unnecessary recomposition across tabs.

## Goals

* **Zero post-idle connectivity stalls**: Survive 30+ minutes of Android Doze (`adb shell dumpsys deviceidle force-idle`) and Wi-Fi ↔ Cellular handovers without requiring manual reconnect; DNS and HTTPS requests succeed on the first user request after wake.
* **Zero-wakeup idle background**: Achieve 0 Hz telemetry polling and 0 `NotificationManager.notify()` ticks when the screen is off and the app UI is backgrounded (and 0 `observatory` HTTP probes in the default configuration when node-level `enableAutoFailover` is off).
* **Zero Xray 26.11 deprecation warnings & dead overhead**: Migrate `freedom.domainStrategy` to `streamSettings.sockopt.domainStrategy`, remove deprecated `nonIPQuery` DNS fields, strip unused `stats`/`api`/`api-in`, and skip loading `geoip.dat`/`geosite.dat` in `GLOBAL` mode.
* **Deterministic engine selection**: Remove runtime cross-engine auto-failover (`autoHealthFallback`, Xray ↔ Sing-box) and blocking 3×8s health probes; select Sing-box for Hysteria2/TUIC and Xray for all other protocols.
* **Decluttered UI**: Reduce `DashboardScreen` to Connection Orb, Active Node selector, and compact live throughput; split `SettingsScreen` into a 4-category hub (*General*, *Routing & DNS*, *Core & Advanced*, *Diagnostics*); scope `vpnSnapshot` collection to leaf composables.
* **Backward-compatible settings migration**: Preserve all existing user profiles and `AppSettings` JSON data on upgrade.

## Non-Goals

* Replacing `hev-socks5-tunnel`, `Xray-core`, or `Sing-box` with different native engines.
* Moving `V2VexVpnService` into a separate Android process (`android:process=":vpn"`) with AIDL/IPC unless post-overhaul profiling proves single-process memory trimming fails LMKD on 3–4GB devices.
* Adding new proxy protocols or rewriting `BugHostSniper`, `WarpGenerator`, `UriParser`, or `SpeedLab` benchmark logic.
* Building a custom non-Material-3 UI component library or tablet-specific `NavigationRail` layout (deferred to keep Phase 2 focused on phone decluttering).

## Open Questions

* None currently open; all architectural decisions from the brainstorm RFC are resolved.

## Critical User Journeys (CUJs)

### CUJ 1: Long-Lived VPN Session Across Android Doze
* **Given**: V2Vex is connected on cellular or Wi-Fi with DoH enabled, and the device enters deep Doze for 30+ minutes (screen off, app backgrounded).
* **When**: The user unlocks the device and opens any app (e.g., browser, Instagram, Shopee).
* **Then**: DNS resolves without `io: read/write on closed pipe` stalls, and the app loads content on the first request without manual reconnect.

### CUJ 2: Lightweight Background Operation
* **Given**: V2Vex is connected in default configuration (`enableAutoFailover = false`) and the user locks the screen or switches to another app.
* **When**: The device sits idle for 1 hour.
* **Then**: `V2VexVpnService` executes 0 telemetry polling ticks, 0 periodic `observatory` HTTP probes, and 0 per-line disk writes while keeping the native TUN data plane alive.

### CUJ 3: Network Handover (Wi-Fi ↔ Cellular)
* **Given**: V2Vex is connected over Wi-Fi.
* **When**: Wi-Fi drops and Android switches to Cellular (changing the underlying `Network` handle / interface).
* **Then**: `V2VexVpnService` debounces the handover, updates `setUnderlyingNetworks`, flushes stale upstream/DNS sockets via an in-place core process restart, and resumes traffic without stalling.

### CUJ 4: Daily Usage & Power-User Configuration
* **Given**: A user opens V2Vex on any Android phone.
* **When**: They view the Dashboard to connect/switch nodes, or open Settings to adjust DNS, Routing, or Core options.
* **Then**: The Dashboard displays only the Connection Orb, Active Node, and compact throughput; Settings opens a 4-category hub where basic options are separated from expert Xray/Sing-box controls in dedicated sub-screens.

## Technical Plan (Architecture)

The overhaul is structured into two decoupled phases so network/background fixes can be verified independently of UI changes.

```text
+-----------------------------------------------------------------------+
|                       UI Layer (Phase 2)                              |
|  V2VexRoot (NavigationBar; NO root vpnSnapshot collection)            |
|   ├── DashboardScreen (Orb + Active Node + Leaf-scoped Throughput)    |
|   ├── NodesScreen (Profile list & quick switch)                       |
|   ├── SpeedLabScreen (Benchmarks)                                     |
|   └── SettingsHubScreen                                               |
|        ├── GeneralSettingsScreen (Theme, Split Tunnel, Battery)       |
|        ├── RoutingDnsSettingsScreen (Presets, Rules, DNS, QUIC)       |
|        ├── CoreAdvancedSettingsScreen (Engine, Frag, Mux, Failover)   |
|        └── DiagnosticsSettingsScreen (Logs, Export .txt, Backup)      |
+----------------------------------+------------------------------------+
                                   | StateFlow (collectAsStateWithLifecycle)
+----------------------------------v------------------------------------+
|              VPN & Background Layer (Phase 1)                         |
|  V2VexVpnService (0 Hz when screen-off & UI hidden)                   |
|   ├── OsEventRecoveryController                                       |
|   │    ├── ConnectivityManager.NetworkCallback (handle/iface diff)    |
|   │    ├── ACTION_DEVICE_IDLE_MODE_CHANGED (liveness-gated recovery)  |
|   │    └── ACTION_SCREEN_ON / ACTION_SCREEN_OFF (Telemetry gating)    |
|   ├── Demand-Driven Telemetry (runs ONLY when screenOn && collectors) |
|   ├── Deterministic Engine Selector (HY2/TUIC -> Sing-box; else Xray) |
|   ├── Batched LogBuffer (bounded Channel, DROP_OLDEST, atomic rotate) |
|   └── XrayProcessManager (rolling 20-line crash tail)                 |
+----------------------------------+------------------------------------+
                                   | Local SOCKS5 (127.0.0.1:10808)
+----------------------------------v------------------------------------+
|                   Native Data Plane (Unchanged)                       |
|  TUN fd -> hev-socks5-tunnel (read-write-timeout: 300000ms)           |
|         -> Xray-core 26.11 (updated schema, sockopt keepalives)       |
|         -> Sing-box 1.14 (route.default_domain_resolver, shipped 3.3.1)|
+-----------------------------------------------------------------------+
```

### Phase 1: Core Reliability & Zero-Wakeup Background

1. **OS-Event-Driven Handover & Doze-Exit Recovery (`V2VexVpnService.kt`)**:
   * Expand `ConnectivityManager.NetworkCallback` to handle `onAvailable`, `onLost`, and `onCapabilitiesChanged` (ignoring `TRANSPORT_VPN`).
   * **Exact network-change predicate**: Compare `Network.networkHandle` and `LinkProperties.interfaceName` (ignoring benign signal/bandwidth `onCapabilitiesChanged` flaps). Only when the underlying network handle or interface changes—debounced by 1,000ms with a 5-second cooldown—call `setUnderlyingNetworks` and trigger an **in-place core reload** (restarting the `Xray-core`/`Sing-box` child process under `lifecycleMutex` while keeping the Android TUN fd and `hev-socks5-tunnel` running).
   * Register a dynamic `BroadcastReceiver` for `PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED`, `Intent.ACTION_SCREEN_ON`, and `Intent.ACTION_SCREEN_OFF` tied to the VPN tunnel lifecycle. On Doze exit (`!pm.isDeviceIdleMode` after idle), rely first on `sockopt` TCP keepalives and encrypted DNS fallback; trigger an in-place core reload only if a fast, non-blocking liveness check confirms a wedged DoH/upstream pool (preventing spurious reloads during Doze maintenance windows).
   * Tune `tproxy.yml` `read-write-timeout` from `60000` ms to `300000` ms (5 minutes) so long-lived idle TCP/WebSocket/DoH flows are not prematurely severed by `hev-socks5-tunnel`.

2. **Xray 26.11 Updated Schema, Encrypted DNS Resilience & Keepalives (`XrayConfigGenerator.kt`, `SettingsModels.kt`)**:
   * Migrate `freedom.domainStrategy` to `streamSettings.sockopt.domainStrategy`.
   * Remove deprecated `nonIPQuery: "skip"` from DNS config (relying on Xray 26.11's default DNS/routing rule handling).
   * Enable outbound TCP keepalives (`tcpKeepAliveIdle`, `tcpKeepAliveInterval`, `tcpUserTimeout`) in `sockopt` so half-open proxy sockets are detected and recycled.
   * Configure DNS with an **encrypted** non-stalling fallback chain: primary DoH (`https://1.1.1.1/dns-query`) + secondary encrypted DoH/DoT over direct IP (`https://8.8.8.8/dns-query`, `tls://1.1.1.1`) routed through the proxy/bootstrap path, avoiding any silent downgrade to cleartext UDP DNS.
   * Strip unused `stats`, `policy.system`, `api`, and `api-in` (`dokodemo-door:10810`) blocks since traffic metering uses `TProxyService.TProxyGetStats()` (the JNI bridge to `hev-socks5-tunnel`).
   * Skip loading `geoip.dat` and `geosite.dat` rules when `routingPreset == GLOBAL` and no custom rules reference `geoip:`/`geosite:`.
   * Distinguish **node-level Auto-Failover (`enableAutoFailover`)** from **cross-engine Auto-Fallback (`autoHealthFallback`)**: `enableAutoFailover` remains an opt-in Xray node-balancer feature (default `false`) with a conservative `probeInterval` (`"5m"`, reduced from `"10s"`). When `enableAutoFailover` is `false` (default), `observatory` is omitted entirely (0 probes/hour).

3. **Deterministic Engine Selection (`V2VexVpnService.kt`)**:
   * Remove runtime cross-engine auto-failover (`autoHealthFallback` / `runProxyHealthProbe` 3×8s loop and cross-engine restart oscillation).
   * In `AUTO` mode, select `Sing-box` strictly for `HYSTERIA2` and `TUIC`, and `Xray-core` for all other protocols. Manual `XRAY` and `SING_BOX` overrides remain available in Core settings.

4. **Zero-Wakeup Idle Telemetry & Batched Logging (`V2VexVpnService.kt`, `VpnStateHolder.kt`, `LogBuffer.kt`, `XrayProcessManager.kt`)**:
   * Gate `startTelemetryLoop()` on `screenOn && VpnStateHolder.hasActiveUiCollectors()` (driven by `MutableStateFlow.subscriptionCount` paired with `collectAsStateWithLifecycle()` on Dashboard leaf composables). When the screen turns off or UI collectors drop to zero, suspend the loop completely (0 Hz, 0 JNI calls, 0 list allocations).
   * Update the foreground notification only on VPN state transitions (`CONNECTING`, `CONNECTED`, `DISCONNECTING`, `DISCONNECTED`, `ERROR`) instead of every second.
   * Replace per-line disk coroutines in `LogBuffer.kt` with a bounded async batch writer (flushing immediately on `ERR`/shutdown) with atomic log rotation.
   * Maintain a rolling 20-line tail buffer in `XrayProcessManager.kt` so unexpected runtime exits report actual crash output instead of stale startup lines.

### Phase 2: Decluttered UI & Information Architecture Overhaul

1. **Minimal Dashboard (`DashboardScreen.kt`)**:
   * Retain only: compact status header (VPN state + active engine pill), `ConnectionOrb`, Active Node selector card, and a leaf-scoped compact live throughput strip (Down/Up + session duration).
   * Remove the redundant `SpeedLab` launch strip (already in bottom nav) and the 4-column Xray-only quick-toggle bar (`ROUTING`, `QUIC 443`, `DPI FRAG`, `MUX`).

2. **Categorized Settings Hub (`SettingsScreen.kt` → `ui/screens/settings/`)**:
   * Replace the 1,477-line flat scroll with a 4-category hub using standard Material 3 `ListItem` rows:
     * **General**: Theme, Split Tunneling, LAN sharing, Battery optimization guide.
     * **Routing & DNS**: Routing presets, Custom Rules, QUIC 443 guard, DNS/DoH/FakeDNS.
     * **Core & Advanced**: Core engine preference, GeoData packs, DPI Fragment, Mux, Multi-Hop, Node Auto-Failover & Balancer Strategy, Ports/MTU.
     * **Diagnostics**: Live Logs viewer, Export `.txt` (with privacy redaction), Backup/Restore, Credits.

3. **Leaf-Scoped State (`V2VexRoot.kt`)**:
   * Remove `vpnSnapshot` collection from `V2VexRoot`; collect it via `collectAsStateWithLifecycle()` only inside the throughput/orb leaf composables on `DashboardScreen`.

## Alternatives Considered

### Alternative A: Periodic Background Keepalive Timer (30–60s Heartbeat)
* **Pros**: Keeps upstream proxy and DoH HTTP/2 sockets warm during idle periods without waiting for OS wake events.
* **Cons**: Forces continuous CPU and cellular radio wakeups during Android Doze, increasing battery drain and directly violating the lightweight background requirement.
* **Reason for Rejection**: OS-event-driven recovery on network handover and liveness-gated Doze exit achieves post-idle reliability with zero idle wakeups.

### Alternative B: Multi-Process `:vpn` Service Architecture via AIDL
* **Pros**: Isolates the Compose UI heap from `V2VexVpnService`, reducing memory footprint when Android LMKD kills background UI processes on 3–4GB devices.
* **Cons**: Introduces significant cross-process Binder/AIDL serialization complexity, state synchronization bugs between UI and service, and higher maintenance overhead.
* **Reason for Rejection**: Deferred unless profiling after 0-Hz idle telemetry and UI memory trimming proves single-process operation cannot survive LMKD on target devices.

### Alternative C: Keeping Runtime Dual-Core Auto-Failover (Xray ↔ Sing-box Health Probe)
* **Pros**: Automatically attempts to switch to Sing-box if Xray fails an HTTP 204 health probe at connect time.
* **Cons**: Blocks `lifecycleMutex` for up to 24 seconds (3×8s probes), triggers cross-engine restart oscillation, and silently drops Xray-only features (`geosite:`, `geoip:`, fragment, mux, `verifyPeerCertByName`) when falling back to Sing-box.
* **Reason for Rejection**: Deterministic per-protocol engine selection (Sing-box for Hysteria2/TUIC, Xray for the rest) is predictable and preserves user routing and security rules.

### Alternative D: Shipping Core Reliability and Full UI Overhaul in One Unstaged Wave
* **Pros**: Delivers all changes in a single release cycle.
* **Cons**: Coupling deep VPN/DNS lifecycle changes with a full multi-screen UI rewrite expands regression scope and makes failures difficult to isolate during testing.
* **Reason for Rejection**: Staged execution (Phase 1 Core/Background, then Phase 2 UI Overhaul) keeps verification isolated and reversible.

## Risks & Mitigations

* **Transient SOCKS5 Restart Window (`127.0.0.1:10808`)**: During an in-place core reload, `hev-socks5-tunnel` remains active while `Xray-core`/`Sing-box` restarts (~200–400ms), causing brief `ECONNREFUSED` for in-flight connections. *Mitigation*: Only trigger reloads on real `networkHandle`/`interfaceName` changes (debounced 1,000ms with 5s cooldown) or confirmed post-Doze liveness failure, serialized under `lifecycleMutex`.
* **DNS Privacy Downgrade**: Adding an unencrypted UDP fallback could leak DNS queries to ISPs. *Mitigation*: Restrict automatic fallback strictly to encrypted transports (secondary DoH/DoT over direct IP).
* **Observatory Idle Wakeups When Opt-In Failover Is Enabled**: Xray's native `observatory` is unaware of Android Doze and will send 12 probes/hour (`"5m"`) if the user explicitly enables `enableAutoFailover`. *Mitigation*: Default `enableAutoFailover = false` (0 probes/hour) and document the battery trade-off in Core & Advanced settings.
* **Single-Process Memory Pressure on 3–4GB Devices**: Sharing one process between Compose UI and `V2VexVpnService` keeps UI heap alive until Android trims memory. *Mitigation*: Scope `vpnSnapshot` to leaf composables, avoid per-tick list allocations when idle, and strip unused Xray `stats`/`api`/GeoData in `GLOBAL` mode.
* **LogBuffer Overflow Under Error Storms**: A bounded `Channel(512, DROP_OLDEST)` drops oldest debug lines during extreme bursts. *Mitigation*: Never block the native stdout reader; flush immediately on `ERR` entries so critical failures are persisted.

## Non-Functional Requirements

* **Backward Compatibility & Settings Migration**: All changes to `AppSettings` and nested models in `SettingsModels.kt` must preserve `kotlinx.serialization` backward compatibility (`ignoreUnknownKeys = true`, default values for any new/deprecated fields) so existing user profiles and settings migrate without data loss.
* **Privacy & Diagnostics**: Strict Privacy Redaction in exported `.txt` logs must continue masking secrets, hosts, SNI, and paths. Batched `LogBuffer` writes flush immediately on `ERR` and graceful service shutdown so `ERR`-level entries and graceful-shutdown diagnostics are persisted.
* **Battery & Memory**: Zero telemetry wakeups when screen is off and UI is backgrounded, and zero `observatory` HTTP probes in default configuration (`enableAutoFailover = false`). No `stats`/`api`/`api-in` goroutines or unused GeoIP/GeoSite files loaded in `GLOBAL` mode.
* **Verification**: Phase 1 requires unit tests covering Xray 26.11 config generation, batched `LogBuffer` behavior, and `VpnStateHolder` collector gating (Sing-box 1.14 config generation is already covered by `V2VexV331UnitTest`), plus a manual 30+ minute Android Doze soak test (`adb shell dumpsys deviceidle force-idle`).

## Detailed Implementation Plan

### Target Files to Create/Modify

#### Phase 1 — Core Reliability & Zero-Wakeup Background

1. **`app/src/main/java/com/v2vex/client/service/V2VexVpnService.kt`** (Modify)
   * **Type / Scope**: Android `VpnService` lifecycle, network/Doze recovery, telemetry gating.
   * **Proposed Changes**:
     * Extend `ConnectivityManager.NetworkCallback` with `onLost` and `onCapabilitiesChanged` (filtering out `TRANSPORT_VPN`); track `lastNetworkHandle` and `lastInterfaceName`, debouncing real handovers by 1,000ms with a 5s cooldown before calling `setUnderlyingNetworks` and triggering an in-place core reload under `lifecycleMutex`.
     * Register/unregister a dynamic `BroadcastReceiver` for `PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED`, `Intent.ACTION_SCREEN_ON`, and `Intent.ACTION_SCREEN_OFF` tied to tunnel start/stop. Track `wasInDeviceIdle: Boolean`; on Doze exit (`wasInDeviceIdle && !pm.isDeviceIdleMode`), run a single non-blocking SOCKS5 TCP CONNECT liveness check via `127.0.0.1:${settings.socksPort}` to `1.1.1.1:443` (2,000ms timeout, 1 attempt) and trigger an in-place core reload under `lifecycleMutex` (respecting the 5s cooldown) only if the check fails or times out.
     * Combine `screenOnFlow` (`MutableStateFlow<Boolean>`) with `VpnStateHolder.hasActiveTelemetryCollectors` (`Flow<Boolean>`) via `combine(...).collectLatest { active -> if (active) { ... } }` so `startTelemetryLoop()` suspends completely at 0 Hz when screen is off or no UI collector is attached, and resumes immediately on screen-on or collector attach.
     * Update the foreground notification strictly on `VpnConnectionState` transitions (`CONNECTING`, `CONNECTED`, `DISCONNECTING`, `DISCONNECTED`, `ERROR`).
     * Remove `runProxyHealthProbe()`, `shouldRunHealthFallback()`, runtime crash cross-engine failover in `handleUnexpectedEngineExit()`, startup cross-engine fallback in `launchEngineWithDualCoreFallback()` (Attempt 3), and the `ProxyProtocol.SHADOWSOCKS` Sing-box branch in `shouldUseSingBox()`; use deterministic per-protocol engine selection (Sing-box for `HYSTERIA2`/`TUIC`, Xray for all others, respecting manual overrides).
     * Increase `tproxy.yml` `read-write-timeout` from `60000` to `300000` ms in `writeTProxyConfig()`.

2. **`app/src/main/java/com/v2vex/client/service/VpnStateHolder.kt`** (Modify)
   * **Type / Scope**: Shared VPN runtime state & reactive UI collector tracking.
   * **Proposed Changes**:
     * Split a low-frequency `connectionStatus: StateFlow<VpnConnectionStatus>` (emitting only on `state`, `profileId`, `profileName`, `coreMode`, `errorMessage` changes) from the high-frequency `telemetrySnapshot: StateFlow<VpnTelemetrySnapshot>` (speed, bytes, history).
     * Expose `val hasActiveTelemetryCollectors: Flow<Boolean>` derived from `telemetrySnapshot.subscriptionCount.map { it > 0 }.distinctUntilChanged()`.
     * Skip `history` list allocation when `downloadBps == 0L && uploadBps == 0L` and screen is off.

3. **`app/src/main/java/com/v2vex/client/core/XrayConfigGenerator.kt`** (Modify)
   * **Type / Scope**: Xray-core 26.11 JSON config generation.
   * **Proposed Changes**:
     * Move `freedom.domainStrategy` to `streamSettings.sockopt.domainStrategy`.
     * Remove deprecated `nonIPQuery: "skip"` from `outbounds[tag="dns-out"].settings` (`buildOutbounds()`).
     * Add `tcpKeepAliveIdle: 30`, `tcpKeepAliveInterval: 10`, and `tcpUserTimeout: 15000` to outbound `sockopt`.
     * Emit an encrypted `dns.servers` fallback chain in `buildDns()`: primary user `remoteDns` (default `https://1.1.1.1/dns-query`), secondary encrypted backup (`backupDns`, default `https://8.8.8.8/dns-query`), and `tls://1.1.1.1` (if not already present), preserving `fakedns` when `enableFakeDns == true` and never emitting cleartext UDP fallback.
     * Gate `"domains": ["geosite:private"]` in `buildDns()` AND `geoip:`/`geosite:` rules in `buildRouting()` so `GLOBAL` mode without custom GeoData rules does not load `geoip.dat`/`geosite.dat`.
     * Remove unused `stats`, `policy.system`, `api`, `api-in` (`dokodemo-door:10810`), and the orphaned `{ "inboundTag": ["api-in"], "outboundTag": "api" }` rule in `buildRouting()`.
     * Change `observatory.probeInterval` from `"10s"` to `"5m"` (omitted completely when `enableAutoFailover == false`).

4. **`app/src/main/java/com/v2vex/client/core/LogBuffer.kt`** (Modify)
   * **Type / Scope**: Real-time diagnostic logger & disk persistence.
   * **Proposed Changes**:
     * Replace per-line `scope.launch { appendToDisk(...) }` with a bounded `Channel<String>(512, BufferOverflow.DROP_OLDEST)` drained by a single coroutine that flushes in batches every 1,500ms (or immediately on `ERR` and `flush()`/`close()`).
     * Perform atomic log rotation (write temp file + rename).

5. **`app/src/main/java/com/v2vex/client/core/XrayProcessManager.kt`** (Modify)
   * **Type / Scope**: Native core process management & crash diagnostics.
   * **Proposed Changes**:
     * Replace `startupLines` (first 20 lines) with a rolling 20-line tail `ArrayDeque<String>` so unexpected runtime exits report actual crash output.

6. **`app/src/main/java/com/v2vex/client/model/SettingsModels.kt`** (Modify)
   * **Type / Scope**: Persistent settings schema.
   * **Proposed Changes**:
     * Keep `autoHealthFallback: Boolean = false` for backward-compatible JSON deserialization (`ignoreUnknownKeys = true`), while removing its runtime cross-engine failover usage.

7. **`app/src/test/java/com/v2vex/client/V2VexV400UnitTest.kt`** (Create)
   * **Type / Scope**: Unit tests for Phase 1.
   * **Proposed Changes**:
     * Verify Xray 26.11 config has no `freedom.domainStrategy`, no `nonIPQuery`, no `api-in`/`stats`/orphaned `api` rule, includes `tcpKeepAliveIdle`/`tcpUserTimeout`, emits encrypted DNS fallback chain (`https://` + `tls://`), omits `geosite:private`/GeoData in `GLOBAL` mode (and keeps GeoData in `GLOBAL` when custom `geoip:`/`geosite:` rules exist), omits `observatory` by default, and uses `"5m"` when `enableAutoFailover == true`.
     * Verify backward-compatible `AppSettings` JSON deserialization with legacy `autoHealthFallback`, `LogBuffer` `DROP_OLDEST` + immediate `ERR` flush, and `VpnStateHolder.hasActiveTelemetryCollectors` transitions.

#### Phase 2 — Decluttered UI & Information Architecture Overhaul

8. **`app/src/main/java/com/v2vex/client/ui/V2VexRoot.kt`** (Modify)
   * **Type / Scope**: Root navigation scaffold & low-frequency state wiring.
   * **Proposed Changes**:
     * Replace root-level `vpnSnapshot` collection with low-frequency `connectionStatus` (`VpnStateHolder.connectionStatus.collectAsStateWithLifecycle()`) so `LogsScreen`, `SpeedLabScreen`, and `SettingsScreen` receive `state`/`coreMode` without waking 500ms telemetry polling.

9. **`app/src/main/java/com/v2vex/client/ui/screens/DashboardScreen.kt`** (Modify)
   * **Type / Scope**: Primary home screen decluttering.
   * **Proposed Changes**:
     * Strip down to 4 elements: compact status header (VPN state + active engine pill), `ConnectionOrb`, Active Node selector card, and a leaf-scoped live throughput strip collecting `VpnStateHolder.telemetrySnapshot.collectAsStateWithLifecycle()`.
     * Remove the redundant `SpeedLab` launch card and the 4-column Xray-only quick-toggle bar (`ROUTING`, `QUIC 443`, `DPI FRAG`, `MUX`).

10. **`app/src/main/java/com/v2vex/client/ui/screens/SettingsScreen.kt`** (Modify) and 4 new sub-screen files (Create):
    * `app/src/main/java/com/v2vex/client/ui/screens/settings/GeneralSettingsScreen.kt`
    * `app/src/main/java/com/v2vex/client/ui/screens/settings/RoutingDnsSettingsScreen.kt`
    * `app/src/main/java/com/v2vex/client/ui/screens/settings/CoreAdvancedSettingsScreen.kt` (also removes the deprecated `autoHealthFallback` toggle)
    * `app/src/main/java/com/v2vex/client/ui/screens/settings/DiagnosticsSettingsScreen.kt`
    * **Type / Scope**: Categorized Settings Hub using local `rememberSaveable` enum state (`SettingsSection?`) + `BackHandler` inside `SettingsScreen.kt` to navigate between the Material 3 `ListItem` hub and the 4 categorized sub-screens.

11. **`app/build.gradle.kts`** & **`README.md`** (Modify)
    * **Type / Scope**: Version bump (`4.0.0`, `versionCode = 10`) and release notes.

### Verification Plan

* **Phase 1 Gate**:
  * **Compilation & Build**: `gradle assembleRelease --no-daemon -x lintVitalRelease -x lintVitalAnalyzeRelease -x lintVitalReportRelease`
  * **Unit Tests**: `gradle testDebugUnitTest --no-daemon` (all existing unit tests plus `V2VexV400UnitTest` passing).
  * **Doze Soak Test (Manual on Redmi Note 9 / Android 12)**:
    1. Connect V2Vex on cellular (default `enableAutoFailover = false`), lock screen, run `adb shell dumpsys deviceidle force-idle`.
    2. Wait 30+ minutes; verify `logV2Vex.txt` shows 0 telemetry ticks and 0 observatory probes during idle.
    3. Unlock screen (`adb shell dumpsys deviceidle unforce`) and open browser/Instagram/Shopee; verify pages load on the first request with 0 `io: read/write on closed pipe` stalls.
* **Phase 2 Gate**:
  * **Build & Tests**: `gradle testDebugUnitTest assembleRelease --no-daemon -x lintVitalRelease -x lintVitalAnalyzeRelease -x lintVitalReportRelease`
  * **UI Smoke Test (on `< 400dp` width phone, e.g. Redmi Note 9)**: Verify no clipped controls on Dashboard/Nodes/SpeedLab, hub ↔ 4 Settings sub-screens navigation and system Back press work cleanly, and settings changes persist across app restart.

--------------------------------------------------------------------------------

*Drafted with EGM*
