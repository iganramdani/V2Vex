package com.v2vex.client.core

import com.v2vex.client.model.ProxyProtocol
import com.v2vex.client.model.ServerProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URL

/**
 * Dual-mode Latency Tester:
 * 1. Real Proxy URLTest (HTTP generate_204 through active local HTTP proxy — proves tunnel actually works!)
 * 2. Fast bounded-concurrency TCP RTT batch tester for quick multi-node scanning.
 */
object LatencyTester {

    /**
     * Real end-to-end delay through the active V2Vex local HTTP proxy (validates UUID/REALITY/server!).
     */
    suspend fun testRealProxyDelay(
        httpProxyPort: Int,
        probeUrl: String = "https://www.gstatic.com/generate_204",
        timeoutMs: Int = 5000,
        proxyUser: String = "",
        proxyPassword: String = ""
    ): Int = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        return@withContext try {
            val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", httpProxyPort))
            val startNs = System.nanoTime()
            conn = (URL(probeUrl).openConnection(proxy) as HttpURLConnection).apply {
                requestMethod = "HEAD"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                useCaches = false
                setRequestProperty("Connection", "close")
                if (proxyUser.isNotBlank() && proxyPassword.isNotBlank()) {
                    val token = java.util.Base64.getEncoder()
                        .encodeToString("$proxyUser:$proxyPassword".toByteArray(Charsets.UTF_8))
                    setRequestProperty("Proxy-Authorization", "Basic $token")
                }
            }
            val code = conn.responseCode
            if (code in 200..299) {
                ((System.nanoTime() - startNs) / 1_000_000L).toInt().coerceAtLeast(1)
            } else -1
        } catch (_: Throwable) {
            -1
        } finally {
            conn?.disconnect()
        }
    }

    suspend fun testSingle(profile: ServerProfile, timeoutMs: Int = 3000): Int = withContext(Dispatchers.IO) {
        if (profile.protocol == ProxyProtocol.RAW_JSON || profile.address.isBlank()) {
            return@withContext -1
        }
        val socket = Socket()
        return@withContext try {
            val startNs = System.nanoTime()
            socket.connect(InetSocketAddress(profile.address, profile.port), timeoutMs)
            ((System.nanoTime() - startNs) / 1_000_000L).toInt().coerceAtLeast(1)
        } catch (_: Throwable) {
            -1
        } finally {
            runCatching { socket.close() }
        }
    }

    suspend fun testBatch(
        profiles: List<ServerProfile>,
        maxConcurrency: Int = 12,
        onResult: (profileId: String, latencyMs: Int) -> Unit
    ): Map<String, Int> = coroutineScope {
        val sem = Semaphore(maxConcurrency)
        profiles.map { profile ->
            async(Dispatchers.IO) {
                sem.withPermit {
                    val ms = testSingle(profile)
                    onResult(profile.id, ms)
                    profile.id to ms
                }
            }
        }.awaitAll().toMap()
    }

    /**
     * Real Test Delay (HTTP 204 through each node's actual proxy tunnel) using chunked temporary
     * multi-outbound Xray instances (max 15 nodes/chunk) on ephemeral 127.0.0.1 HTTP ports.
     * Sing-box-only / RAW_JSON / allowInsecure-only profiles fall back to TCP RTT so one
     * incompatible profile never fails the Xray batch.
     */
    suspend fun testRealDelayBatch(
        profiles: List<ServerProfile>,
        coreManager: CoreManager,
        settings: com.v2vex.client.model.AppSettings,
        probeUrl: String = settings.speedTest.pingUrl.ifBlank { "https://www.gstatic.com/generate_204" },
        onResult: (profileId: String, realDelayMs: Int) -> Unit
    ): Map<String, Int> = withContext(Dispatchers.IO) {
        val results = java.util.concurrent.ConcurrentHashMap<String, Int>()
        val (binary, _) = coreManager.resolveExecutableBinary()
        if (binary == null || !binary.canExecute()) {
            LogBuffer.w("PING", "Real Test Delay unavailable: Xray binary not executable")
            return@withContext emptyMap()
        }

        val xrayCompatible = profiles.filter {
            it.protocol != ProxyProtocol.RAW_JSON &&
                it.protocol != ProxyProtocol.HYSTERIA2 &&
                it.protocol != ProxyProtocol.TUIC &&
                it.protocol != ProxyProtocol.WIREGUARD &&
                !(it.allowInsecure && it.verifyPeerCertByName.isBlank()) &&
                it.address.isNotBlank()
        }
        val excludedPorts = setOf(settings.socksPort, settings.httpPort, settings.apiPort)

        for (chunk in xrayCompatible.chunked(15)) {
            val nodesWithPorts = mutableListOf<Pair<ServerProfile, Int>>()
            val usedPorts = HashSet<Int>(excludedPorts)
            for (p in chunk) {
                val port = allocateEphemeralPort(usedPorts) ?: continue
                usedPorts.add(port)
                nodesWithPorts.add(p to port)
            }
            if (nodesWithPorts.isEmpty()) continue

            val cfgFile = java.io.File(coreManager.coreDir, "real_delay_batch.json")
            val cfgJson = XrayConfigGenerator.generateRealDelayBatchConfig(nodesWithPorts, settings)
            cfgFile.writeText(cfgJson)

            var proc: Process? = null
            try {
                val pb = ProcessBuilder(binary.absolutePath, "run", "-c", cfgFile.absolutePath)
                    .directory(coreManager.coreDir)
                    .redirectErrorStream(true)
                pb.environment()["XRAY_LOCATION_ASSET"] = coreManager.assetsDir.absolutePath
                proc = pb.start()
                kotlinx.coroutines.delay(350L)

                coroutineScope {
                    nodesWithPorts.map { (profile, port) ->
                        async(Dispatchers.IO) {
                            val ms = testRealProxyDelay(
                                httpProxyPort = port,
                                probeUrl = probeUrl,
                                timeoutMs = 5000
                            )
                            results[profile.id] = ms
                            onResult(profile.id, ms)
                        }
                    }.awaitAll()
                }
            } catch (t: Throwable) {
                LogBuffer.w("PING", "Real Test Delay batch error: ${t.message}")
            } finally {
                withContext(kotlinx.coroutines.NonCancellable) {
                    runCatching { proc?.destroyForcibly() }
                    runCatching { cfgFile.delete() }
                }
            }
        }
        results.toMap()
    }

    private fun allocateEphemeralPort(excluded: Set<Int>): Int? {
        repeat(10) {
            val port = runCatching {
                java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }
            }.getOrNull() ?: return null
            if (port !in excluded) return port
        }
        return null
    }
}
