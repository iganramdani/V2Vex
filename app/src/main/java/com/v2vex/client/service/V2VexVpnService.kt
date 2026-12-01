package com.v2vex.client.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.v2vex.client.MainActivity
import com.v2vex.client.R
import com.v2vex.client.V2VexApp
import com.v2vex.client.core.LogBuffer
import com.v2vex.client.core.SingBoxConfigGenerator
import com.v2vex.client.core.SpeedLabTrafficCounter
import com.v2vex.client.core.SpeedMath
import com.v2vex.client.core.XrayConfigGenerator
import com.v2vex.client.core.XrayProcessManager
import com.v2vex.client.model.AppSettings
import com.v2vex.client.model.CoreEnginePreference
import com.v2vex.client.model.ProxyProtocol
import com.v2vex.client.model.ServerProfile
import com.v2vex.client.model.SplitTunnelMode
import com.v2vex.client.model.VpnConnectionState
import hev.htproxy.TProxyService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket

/**
 * V2Vex v3.0 Flagship L3 VpnService:
 * - Native C hev-socks5-tunnel + Xray-core / Sing-box Modular Dual-Core
 * - Zero-Loopback Speed Meter: strictly TProxyGetStats() + SpeedLabTrafficCounter (0% loopback error!)
 * - Screen-State Battery Saver: pauses SystemUI notification wakeups when screen is off
 * - Seamless Wi-Fi <-> Cellular 0-Drop Network Handover via NetworkCallback + setUnderlyingNetworks
 */
class V2VexVpnService : VpnService() {

    companion object {
        const val ACTION_START = "com.v2vex.client.START_VPN"
        const val ACTION_STOP = "com.v2vex.client.STOP_VPN"
        const val ACTION_RELOAD = "com.v2vex.client.RELOAD_VPN"
        private const val CHANNEL_ID = "v2vex_vpn_channel"
        private const val NOTIF_ID = 9901

        fun start(context: Context) {
            val intent = Intent(context, V2VexVpnService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun reloadIfRunning(context: Context) {
            if (VpnStateHolder.snapshot.value.state == VpnConnectionState.CONNECTED) {
                val intent = Intent(context, V2VexVpnService::class.java).setAction(ACTION_RELOAD)
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, V2VexVpnService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lifecycleMutex = Mutex()
    private var vpnInterface: ParcelFileDescriptor? = null
    private var xrayProcess: XrayProcessManager? = null
    private var telemetryJob: Job? = null
    private var reloadJob: Job? = null
    private var handoverJob: Job? = null
    private var tproxyActive = false
    private var networkCallbackRegistered = false
    private var powerReceiverRegistered = false
    private val screenOnFlow = MutableStateFlow(true)
    @Volatile private var wasInDeviceIdle: Boolean = false
    @Volatile private var lastNetworkHandle: Long = -1L
    @Volatile private var lastInterfaceName: String? = null
    @Volatile private var lastHandoverReloadMs: Long = 0L
    @Volatile private var lastGoodConfigJson: String? = null
    @Volatile private var lastGoodUseSingBox: Boolean = false
    @Volatile private var lastGoodCoreStatus: String = ""
    @Volatile private var balancerTagMap: Map<String, ServerProfile> = emptyMap()

    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON -> screenOnFlow.value = true
                Intent.ACTION_SCREEN_OFF -> screenOnFlow.value = false
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                    val pm = getSystemService(PowerManager::class.java) ?: return
                    val isIdle = pm.isDeviceIdleMode
                    if (isIdle) {
                        wasInDeviceIdle = true
                    } else if (wasInDeviceIdle && tproxyActive) {
                        wasInDeviceIdle = false
                        serviceScope.launch(Dispatchers.IO) {
                            val socksPort = (application as V2VexApp).repository.settings.value.socksPort
                            val alive = checkSocks5Liveness(socksPort)
                            if (!alive) {
                                val now = SystemClock.elapsedRealtime()
                                if (now - lastHandoverReloadMs >= 5_000L) {
                                    lastHandoverReloadMs = now
                                    LogBuffer.w("NET", "Doze exit liveness check failed — reloading core in-place")
                                    reloadCoreOnly()
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun checkSocks5Liveness(socksPort: Int): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            Socket().use { sock ->
                sock.soTimeout = 2000
                sock.connect(InetSocketAddress("127.0.0.1", socksPort), 2000)
                val out = sock.getOutputStream()
                val inp = sock.getInputStream()
                // SOCKS5 greeting: version 5, 1 method, NO AUTH (0x00)
                out.write(byteArrayOf(0x05, 0x01, 0x00))
                out.flush()
                val g = ByteArray(2)
                if (inp.read(g) != 2 || g[0] != 0x05.toByte()) return@use false
                // SOCKS5 CONNECT to 1.1.1.1:443
                out.write(byteArrayOf(0x05, 0x01, 0x00, 0x01, 1, 1, 1, 1, 0x01, 0xBB.toByte()))
                out.flush()
                val resp = ByteArray(10)
                val n = inp.read(resp)
                n >= 2 && resp[0] == 0x05.toByte() && resp[1] == 0x00.toByte()
            }
        }.getOrDefault(false)
    }

    private fun handleUnderlyingNetworkUpdate(network: Network) {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val caps = cm.getNetworkCapabilities(network) ?: return
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return
        val handle = network.networkHandle
        val iface = runCatching { cm.getLinkProperties(network)?.interfaceName }.getOrNull()
        val changed = (lastNetworkHandle != -1L && (handle != lastNetworkHandle || iface != lastInterfaceName))
        lastNetworkHandle = handle
        lastInterfaceName = iface
        runCatching { setUnderlyingNetworks(arrayOf(network)) }
        if (!changed || !tproxyActive) return

        val transportName = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "CELLULAR"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ETHERNET"
            else -> "OTHER"
        }
        handoverJob?.cancel()
        handoverJob = serviceScope.launch(Dispatchers.IO) {
            delay(1000L)
            val now = SystemClock.elapsedRealtime()
            if (now - lastHandoverReloadMs < 5_000L) return@launch
            lastHandoverReloadMs = now
            LogBuffer.i("NET", "Underlying network handover -> $transportName ($iface) — reloading core in-place")
            reloadCoreOnly()
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = handleUnderlyingNetworkUpdate(network)
        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            if (!networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                handleUnderlyingNetworkUpdate(network)
            }
        }
        override fun onLost(network: Network) {
            if (network.networkHandle == lastNetworkHandle) {
                LogBuffer.i("NET", "Underlying network lost ($lastInterfaceName)")
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val app = application as V2VexApp
        xrayProcess = XrayProcessManager(this, app.coreManager)
        screenOnFlow.value = getSystemService(PowerManager::class.java)?.isInteractive != false
        LogBuffer.d("VPN", "V2VexVpnService v4.0.0 ready")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopTunnel()
                return START_NOT_STICKY
            }
            ACTION_RELOAD -> {
                reloadCoreOnly()
                return START_STICKY
            }
            ACTION_START, null -> {
                startTunnel()
                return START_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun startTunnel() {
        val app = application as V2VexApp
        app.repository.ensureLoaded()
        val profile = app.repository.getSelectedProfile()
        if (profile == null) {
            LogBuffer.e("VPN", "Cannot start VPN: no server profile selected")
            VpnStateHolder.setDisconnected("No server profile selected")
            stopSelf()
            return
        }
        // Issue #8: Auto-reset debug log level back to warning after 30 minutes
        val initialSettings = app.repository.settings.value
        val settings = if (
            initialSettings.logLevel == "debug" &&
            initialSettings.debugLogEnabledAtMs > 0L &&
            System.currentTimeMillis() - initialSettings.debugLogEnabledAtMs > 30L * 60L * 1000L
        ) {
            app.repository.updateSettings { it.copy(logLevel = "warning", debugLogEnabledAtMs = 0L) }
            LogBuffer.i("VPN", "Auto-reset debug log level -> warning after 30 minutes")
            app.repository.settings.value
        } else {
            initialSettings
        }

        VpnStateHolder.setConnecting(profile.id, profile.name, profile.shortBadge())
        startForeground(
            NOTIF_ID,
            buildNotification("V2Vex · Connecting...", "${profile.name} · Initializing L3 TUN")
        )

        serviceScope.launch(Dispatchers.IO) {
            lifecycleMutex.withLock {
                try {
                    app.coreManager.ensureBundledGeoAssets()
                    val launchRes = launchEngineWithDualCoreFallback(app, profile, settings)
                    if (!launchRes.ok) {
                        stopTunnel(launchRes.status)
                        return@withLock
                    }

                    lastGoodConfigJson = launchRes.configJson
                    lastGoodUseSingBox = launchRes.useSingBox
                    lastGoodCoreStatus = launchRes.status

                    val pfd = establishTunInterface(profile, settings)
                    val tproxyCfg = writeTProxyConfig(settings)
                    val startedTun = TProxyService.TProxyStartService(tproxyCfg.absolutePath, pfd.fd)
                    if (!startedTun) {
                        LogBuffer.e("TUN", "TProxyStartService returned false! fd=${pfd.fd}")
                        stopTunnel("Failed to start L3 hev-socks5-tunnel engine")
                        return@withLock
                    }
                    tproxyActive = true
                    registerNetworkHandoverCallback()

                    LogBuffer.i(
                        "TUN",
                        "L3 TUN ACTIVE | fd=${pfd.fd} | MTU=${settings.vpnMtu} | SOCKS=127.0.0.1:${settings.socksPort}"
                    )

                    VpnStateHolder.setConnected(
                        profileId = profile.id,
                        profileName = profile.name,
                        badge = profile.shortBadge(),
                        coreMode = "${launchRes.status} · L3 TUN"
                    )
                    getSystemService(NotificationManager::class.java)?.notify(
                        NOTIF_ID,
                        buildNotification("V2Vex · Connected", "${profile.name} · L3 TUN active")
                    )
                    startTelemetryLoop(profile)
                } catch (t: Throwable) {
                    LogBuffer.e("VPN", "Tunnel start failed: ${t.javaClass.simpleName}: ${t.message}")
                    stopTunnel(error = t.message ?: "Failed to start VPN")
                }
            }
        }
    }

    private data class EngineLaunchResult(
        val ok: Boolean,
        val status: String,
        val configJson: String,
        val useSingBox: Boolean
    )

    private fun handleUnexpectedEngineExit(exitCode: Int, reason: String?) {
        serviceScope.launch(Dispatchers.IO) {
            lifecycleMutex.withLock {
                val msg = if (!reason.isNullOrBlank()) "Core exited ($exitCode): $reason" else "Core exited ($exitCode)"
                stopTunnel(msg)
            }
        }
    }

    /**
     * Deterministic Engine Launcher (v4.0):
     * 1. Enforces Safe SNI Spoofing TLS security (never downgrades verifyPeerCertByName on Sing-box).
     * 2. Picks engine deterministically: Sing-box for Hysteria2/TUIC, Xray-core for all other protocols (unless manually overridden).
     * 3. If Xray fails while node Auto-Failover pool is active, retries primary node alone.
     */
    private suspend fun launchEngineWithDualCoreFallback(
        app: V2VexApp,
        profile: ServerProfile,
        settings: AppSettings
    ): EngineLaunchResult {
        val unsafeForSingBox = SingBoxConfigGenerator.requiresUnsupportedSafeSniSpoof(profile)
        if (settings.coreEngine == CoreEnginePreference.SING_BOX && unsafeForSingBox) {
            val msg = "Safe SNI Spoofing (verifyPeerCertByName) requires Xray-core when allowInsecure=false. Switch Core Engine to Xray or Auto."
            LogBuffer.e("VPN", msg)
            return EngineLaunchResult(false, msg, "", true)
        }

        val primarySingBox = shouldUseSingBox(profile, settings) && !unsafeForSingBox
        val onCrash: (Int, String?) -> Unit = ::handleUnexpectedEngineExit

        // Attempt 1: Deterministic engine with full settings
        var cfg = buildEngineConfig(app, profile, settings, primarySingBox, includeFailoverPool = true)
        LogBuffer.i(
            "VPN",
            "Config ready (${cfg.length}B) | engine=${if (primarySingBox) "Sing-box" else "Xray"} | mode=${settings.coreEngine} | node='${profile.name}' (${profile.shortBadge()}) | routing=${settings.routingPreset} | blockQuic=${settings.blockQuic} | dialStrat=${settings.outboundDomainStrategy} | frag=${settings.fragment.enabled} | mux=${settings.mux.enabled}"
        )
        var (ok, status) = xrayProcess?.start(cfg, serviceScope, primarySingBox, onCrash)
            ?: (false to "Core manager unavailable")

        if (ok) {
            return EngineLaunchResult(true, status, cfg, primarySingBox)
        }
        if (status == "Superseded" || status == "Superseded by newer start") {
            return EngineLaunchResult(false, status, cfg, primarySingBox)
        }

        // Attempt 2: If Xray failed while Auto-Failover pool was enabled, retry primary node ONLY
        if (!primarySingBox && settings.enableAutoFailover) {
            LogBuffer.w("VPN", "Xray failed with Auto-Failover pool ($status) — retrying primary node '${profile.name}' alone")
            cfg = buildEngineConfig(app, profile, settings, useSingBox = false, includeFailoverPool = false)
            val retry = xrayProcess?.start(cfg, serviceScope, useSingBox = false, onCrash)
                ?: (false to "Core manager unavailable")
            ok = retry.first
            status = retry.second
            if (ok) return EngineLaunchResult(true, "$status (Primary-Only)", cfg, false)
        }

        return EngineLaunchResult(false, status, cfg, primarySingBox)
    }

    private fun shouldUseSingBox(profile: ServerProfile, settings: AppSettings): Boolean = when (settings.coreEngine) {
        CoreEnginePreference.SING_BOX -> true
        CoreEnginePreference.XRAY -> false
        CoreEnginePreference.AUTO -> when {
            profile.protocol == ProxyProtocol.HYSTERIA2 || profile.protocol == ProxyProtocol.TUIC -> true
            // Xray 26.11+ removed allowInsecure; route self-signed allowInsecure profiles to Sing-box
            profile.allowInsecure && profile.verifyPeerCertByName.isBlank() && profile.protocol != ProxyProtocol.RAW_JSON -> true
            else -> false
        }
    }

    private fun buildEngineConfig(
        app: V2VexApp,
        profile: ServerProfile,
        settings: AppSettings,
        useSingBox: Boolean,
        includeFailoverPool: Boolean = true
    ): String {
        val chainProfile = app.repository.getProfileById(settings.chainProfileId)
        if (useSingBox) {
            balancerTagMap = emptyMap()
            return SingBoxConfigGenerator.generate(profile, settings, chainProfile = chainProfile)
        }
        val failovers = if (includeFailoverPool && settings.enableAutoFailover) {
            val selectedIds = settings.failoverNodeIds.toSet()
            val candidates = app.repository.profiles.value.filter {
                it.id != profile.id &&
                    it.protocol != ProxyProtocol.RAW_JSON &&
                    it.protocol != ProxyProtocol.HYSTERIA2 &&
                    it.protocol != ProxyProtocol.TUIC &&
                    !(it.allowInsecure && it.verifyPeerCertByName.isBlank()) &&
                    it.realDelayMs != -1 // Exclude nodes proven dead by Real Test Delay
            }
            val chosen = if (selectedIds.isNotEmpty()) {
                candidates.filter { it.id in selectedIds }
                    .sortedBy { it.realDelayMs?.takeIf { d -> d > 0 } ?: it.latencyMs?.takeIf { d -> d > 0 } ?: Int.MAX_VALUE }
            } else {
                // Tier 1: Verified Real Test Delay > 0 sorted ascending
                val realVerified = candidates.filter { (it.realDelayMs ?: 0) > 0 }
                    .sortedBy { it.realDelayMs }
                    .take(3)
                if (realVerified.isNotEmpty()) {
                    realVerified
                } else {
                    // Tier 2: Fallback to TCP RTT > 0 when Real Test Delay hasn't been run yet
                    candidates.filter { (it.latencyMs ?: -1) > 0 }
                        .sortedBy { it.latencyMs }
                        .take(3)
                }
            }
            if (chosen.isNotEmpty()) {
                val summary = chosen.joinToString { p ->
                    val d = p.realDelayMs?.takeIf { it > 0 }?.let { "${it}ms(real)" }
                        ?: p.latencyMs?.takeIf { it > 0 }?.let { "${it}ms(tcp)" } ?: "untested"
                    "${p.name}=$d"
                }
                LogBuffer.i("VPN", "Load balance pool (${settings.balancerStrategy}): $summary")
            }
            chosen
        } else emptyList()

        balancerTagMap = if (failovers.isNotEmpty()) {
            buildMap {
                put("proxy", profile)
                failovers.take(4).forEachIndexed { idx, p -> put("proxy-${idx + 1}", p) }
            }
        } else {
            emptyMap()
        }

        val validGeoIp = app.coreManager.availableGeoIpTags().toSet()
        val validGeoSite = app.coreManager.availableGeoSiteTags().toSet()

        return XrayConfigGenerator.generate(
            profile = profile,
            settings = settings,
            hasGeoIp = app.coreManager.hasGeoIp(),
            hasGeoSite = app.coreManager.hasGeoSite(),
            chainProfile = chainProfile,
            failoverProfiles = failovers,
            validGeoIpTags = validGeoIp,
            validGeoSiteTags = validGeoSite
        )
    }

    private fun reloadCoreOnly() {
        // Coalesce rapid setting taps into a single clean reload — eliminates exit-143/141 races!
        reloadJob?.cancel()
        reloadJob = serviceScope.launch(Dispatchers.IO) {
            delay(900)
            lifecycleMutex.withLock {
                if (!tproxyActive) return@withLock
                val app = application as V2VexApp
                val profile = app.repository.getSelectedProfile() ?: return@withLock
                val settings = app.repository.settings.value
                try {
                    val launchRes = launchEngineWithDualCoreFallback(app, profile, settings)
                    if (launchRes.ok) {
                        lastGoodConfigJson = launchRes.configJson
                        lastGoodUseSingBox = launchRes.useSingBox
                        lastGoodCoreStatus = launchRes.status
                        VpnStateHolder.setConnected(
                            profileId = profile.id,
                            profileName = profile.name,
                            badge = profile.shortBadge(),
                            coreMode = "${launchRes.status} · L3 TUN"
                        )
                        getSystemService(NotificationManager::class.java)?.notify(
                            NOTIF_ID,
                            buildNotification("V2Vex · Connected", "${profile.name} · L3 TUN active")
                        )
                        LogBuffer.i(
                            "VPN",
                            "Hot-reloaded '${profile.name}' (engine=${if (launchRes.useSingBox) "Sing-box" else "Xray"}, blockQuic=${settings.blockQuic}, dial=${settings.outboundDomainStrategy}, log=${settings.logLevel})"
                        )
                    } else if (launchRes.status != "Superseded" && launchRes.status != "Superseded by newer start") {
                        LogBuffer.w("VPN", "Hot-reload rejected (${launchRes.status}) — rolling back to last healthy config")
                        val fallbackJson = lastGoodConfigJson
                        if (!fallbackJson.isNullOrBlank()) {
                            val (rolledBack, rbStatus) = xrayProcess?.start(
                                configJson = fallbackJson,
                                scope = serviceScope,
                                useSingBox = lastGoodUseSingBox,
                                onUnexpectedExit = ::handleUnexpectedEngineExit
                            ) ?: (false to "Rollback failed")
                            if (rolledBack) {
                                LogBuffer.i("VPN", "Rollback succeeded ($rbStatus) — tunnel preserved!")
                            } else {
                                stopTunnel(launchRes.status)
                            }
                        } else {
                            stopTunnel(launchRes.status)
                        }
                    }
                } catch (t: Throwable) {
                    LogBuffer.e("VPN", "Hot-reload failed: ${t.message}")
                }
            }
        }
    }

    private fun writeTProxyConfig(settings: AppSettings): File {
        val mtu = settings.vpnMtu.coerceIn(1280, 9000)
        val ipv6Line = if (settings.enableIpv6) "  ipv6: 'fd99:2026::1'\n" else ""
        val useAuth = settings.allowLan && settings.lanProxyUsername.isNotBlank() && settings.lanProxyPassword.isNotBlank()
        val authLines = if (useAuth) {
            val u = settings.lanProxyUsername.replace("'", "''")
            val p = settings.lanProxyPassword.replace("'", "''")
            "  username: '$u'\n  password: '$p'\n"
        } else ""
        val yaml = """
            tunnel:
              mtu: $mtu
              ipv4: 10.99.0.1
            ${ipv6Line}socks5:
              port: ${settings.socksPort}
              address: 127.0.0.1
              udp: 'udp'
            ${authLines}misc:
              task-stack-size: 81920
              connect-timeout: 5000
              read-write-timeout: 300000
              log-level: warn
        """.trimIndent()
        return File(filesDir, "tproxy.yml").apply { writeText(yaml) }
    }

    private fun establishTunInterface(profile: ServerProfile, settings: AppSettings): ParcelFileDescriptor {
        stopTProxy()
        vpnInterface?.close()

        val builder = Builder()
            .setSession("V2Vex · ${profile.name}")
            .setMtu(settings.vpnMtu.coerceIn(1280, 9000))
            .addAddress("10.99.0.1", 30)
            .addRoute("0.0.0.0", 0)
            .addDnsServer(settings.dns.directDns.ifBlank { "1.1.1.1" })

        if (settings.enableIpv6) {
            runCatching {
                builder.addAddress("fd99:2026::1", 126)
                builder.addRoute("::", 0)
            }
        }

        when (settings.splitTunnelMode) {
            SplitTunnelMode.ALL_APPS -> {
                runCatching { builder.addDisallowedApplication(packageName) }
            }
            SplitTunnelMode.BYPASS_SELECTED -> {
                runCatching { builder.addDisallowedApplication(packageName) }
                settings.splitTunnelPackages.forEach { pkg ->
                    runCatching { builder.addDisallowedApplication(pkg) }
                }
            }
            SplitTunnelMode.PROXY_ONLY_SELECTED -> {
                val allowed = settings.splitTunnelPackages - packageName
                if (allowed.isEmpty()) {
                    runCatching { builder.addDisallowedApplication(packageName) }
                } else {
                    allowed.forEach { pkg ->
                        runCatching { builder.addAllowedApplication(pkg) }
                    }
                }
            }
        }

        val pfd = builder.establish()
            ?: error("VPN permission revoked or TUN interface could not be established")
        vpnInterface = pfd
        return pfd
    }

    /**
     * Accurate 1-Second Pure L3 TUN Speed Meter (v4.1.1):
     * - Runs at exact 1,000ms intervals while screen is ON, updating both live telemetry and
     *   the foreground notification with exact per-second speed and live Load-Balance active node.
     * - Suspends completely (0 Hz, 0 JNI calls, 0 wakeups) when screen is OFF / Doze.
     */
    private fun startTelemetryLoop(profile: ServerProfile) {
        telemetryJob?.cancel()
        LogBuffer.resetProxyTagTracker()
        LogBuffer.onActiveProxyTagChanged = { tag ->
            val matched = balancerTagMap[tag]
            if (matched != null) {
                VpnStateHolder.updateActiveBalancerNode(
                    profileId = matched.id,
                    profileName = matched.name,
                    badge = matched.shortBadge()
                )
            }
        }
        telemetryJob = serviceScope.launch(Dispatchers.Default) {
            val nm = getSystemService(NotificationManager::class.java)
            var prevTunTx = 0L
            var prevTunRx = 0L
            var prevLabTx = SpeedLabTrafficCounter.txBytes.get()
            var prevLabRx = SpeedLabTrafficCounter.rxBytes.get()
            var totalSessionDl = 0L
            var totalSessionUl = 0L

            screenOnFlow.collectLatest { screenOn ->
                if (!screenOn) return@collectLatest

                // Re-anchor baseline on screen-on so idle traffic does not spike instant speed
                val initStats = runCatching { TProxyService.TProxyGetStats() }.getOrNull()
                val initTunTx = initStats?.getOrNull(1)?.coerceAtLeast(0L) ?: prevTunTx
                val initTunRx = initStats?.getOrNull(3)?.coerceAtLeast(0L) ?: prevTunRx
                totalSessionDl += (initTunRx - prevTunRx).coerceAtLeast(0L)
                totalSessionUl += (initTunTx - prevTunTx).coerceAtLeast(0L)
                prevTunTx = initTunTx
                prevTunRx = initTunRx
                prevLabTx = SpeedLabTrafficCounter.txBytes.get()
                prevLabRx = SpeedLabTrafficCounter.rxBytes.get()
                var prevNs = SystemClock.elapsedRealtimeNanos()

                while (isActive) {
                    delay(1000L)
                    val nowNs = SystemClock.elapsedRealtimeNanos()
                    val deltaSec = (nowNs - prevNs).coerceAtLeast(1L) / 1_000_000_000.0
                    prevNs = nowNs

                    val stats = runCatching { TProxyService.TProxyGetStats() }.getOrNull()
                    val curTunTx = stats?.getOrNull(1)?.coerceAtLeast(0L) ?: prevTunTx
                    val curTunRx = stats?.getOrNull(3)?.coerceAtLeast(0L) ?: prevTunRx
                    val tunTxDelta = (curTunTx - prevTunTx).coerceAtLeast(0L)
                    val tunRxDelta = (curTunRx - prevTunRx).coerceAtLeast(0L)
                    prevTunTx = curTunTx
                    prevTunRx = curTunRx

                    val curLabTx = SpeedLabTrafficCounter.txBytes.get()
                    val curLabRx = SpeedLabTrafficCounter.rxBytes.get()
                    val labTxDelta = (curLabTx - prevLabTx).coerceAtLeast(0L)
                    val labRxDelta = (curLabRx - prevLabRx).coerceAtLeast(0L)
                    prevLabTx = curLabTx
                    prevLabRx = curLabRx

                    val rxDelta = tunRxDelta + labRxDelta
                    val txDelta = tunTxDelta + labTxDelta

                    totalSessionDl += rxDelta
                    totalSessionUl += txDelta

                    val exactDlBps = ((rxDelta * 8.0) / deltaSec).toLong()
                    val exactUlBps = ((txDelta * 8.0) / deltaSec).toLong()

                    VpnStateHolder.updateTelemetry(
                        downloadBps = exactDlBps,
                        uploadBps = exactUlBps,
                        totalDownloadBytes = totalSessionDl,
                        totalUploadBytes = totalSessionUl,
                        screenOn = true
                    )

                    val unit = (application as V2VexApp).repository.settings.value.speedUnit
                    val activeName = VpnStateHolder.connectionStatus.value.activeProfileName.ifBlank { profile.name }
                    val title = "↓ ${SpeedMath.formatSpeed(exactDlBps, unit)}  ↑ ${SpeedMath.formatSpeed(exactUlBps, unit)}"
                    val subtitle = "$activeName · ↓ ${SpeedMath.formatBytes(totalSessionDl)} ↑ ${SpeedMath.formatBytes(totalSessionUl)}"
                    nm?.notify(NOTIF_ID, buildNotification(title, subtitle))
                }
            }
        }
    }

    private fun registerNetworkHandoverCallback() {
        if (!networkCallbackRegistered) {
            runCatching {
                val cm = getSystemService(ConnectivityManager::class.java) ?: return
                cm.registerDefaultNetworkCallback(networkCallback)
                networkCallbackRegistered = true
            }
        }
        if (!powerReceiverRegistered) {
            runCatching {
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    registerReceiver(powerReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    registerReceiver(powerReceiver, filter)
                }
                powerReceiverRegistered = true
            }
        }
    }

    private fun unregisterNetworkHandoverCallback() {
        if (networkCallbackRegistered) {
            runCatching {
                val cm = getSystemService(ConnectivityManager::class.java) ?: return
                cm.unregisterNetworkCallback(networkCallback)
            }
            networkCallbackRegistered = false
        }
        if (powerReceiverRegistered) {
            runCatching { unregisterReceiver(powerReceiver) }
            powerReceiverRegistered = false
        }
    }

    private fun stopTProxy() {
        if (tproxyActive) {
            runCatching { TProxyService.TProxyStopService() }
            tproxyActive = false
        }
    }

    private fun stopTunnel(error: String? = null) {
        LogBuffer.onActiveProxyTagChanged = null
        balancerTagMap = emptyMap()
        handoverJob?.cancel()
        handoverJob = null
        reloadJob?.cancel()
        reloadJob = null
        telemetryJob?.cancel()
        telemetryJob = null
        unregisterNetworkHandoverCallback()
        stopTProxy()
        xrayProcess?.stop()
        runCatching { vpnInterface?.close() }
        vpnInterface = null
        VpnStateHolder.setDisconnected(error)
        LogBuffer.i("VPN", "Tunnel stopped${if (error != null) " ($error)" else ""}")
        LogBuffer.flushDiskSync()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onRevoke() {
        stopTunnel("VPN permission revoked by system")
        super.onRevoke()
    }

    override fun onDestroy() {
        LogBuffer.onActiveProxyTagChanged = null
        balancerTagMap = emptyMap()
        handoverJob?.cancel()
        reloadJob?.cancel()
        telemetryJob?.cancel()
        unregisterNetworkHandoverCallback()
        stopTProxy()
        xrayProcess?.stop()
        runCatching { vpnInterface?.close() }
        LogBuffer.flushDiskSync()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.vpn_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.vpn_channel_desc)
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(title: String, text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, V2VexVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_vpn_tile)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(openIntent)
            .addAction(0, "Disconnect", stopIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }
}
