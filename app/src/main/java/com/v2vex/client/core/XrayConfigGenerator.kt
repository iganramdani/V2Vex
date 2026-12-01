package com.v2vex.client.core

import com.v2vex.client.model.AppSettings
import com.v2vex.client.model.ProxyProtocol
import com.v2vex.client.model.RoutingPreset
import com.v2vex.client.model.RuleMatchType
import com.v2vex.client.model.SecurityType
import com.v2vex.client.model.ServerProfile
import com.v2vex.client.model.TransportType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

object XrayConfigGenerator {

    private val prettyJson = Json { prettyPrint = true }

    private val FALLBACK_PRIVATE_CIDRS = listOf(
        "10.0.0.0/8",
        "127.0.0.0/8",
        "172.16.0.0/12",
        "192.168.0.0/16",
        "169.254.0.0/16",
        "::1/128",
        "fc00::/7"
    )

    fun generate(
        profile: ServerProfile,
        settings: AppSettings,
        hasGeoIp: Boolean = true,
        hasGeoSite: Boolean = true,
        chainProfile: ServerProfile? = null,
        failoverProfiles: List<ServerProfile> = emptyList(),
        validGeoIpTags: Set<String> = emptySet(),
        validGeoSiteTags: Set<String> = emptySet()
    ): String {
        if (profile.protocol == ProxyProtocol.RAW_JSON && profile.rawJson.isNotBlank()) {
            return profile.rawJson
        }

        val activeFailovers = if (settings.enableAutoFailover) {
            failoverProfiles.filter {
                it.id != profile.id &&
                    it.protocol != ProxyProtocol.RAW_JSON &&
                    it.protocol != ProxyProtocol.HYSTERIA2 &&
                    it.protocol != ProxyProtocol.TUIC
            }.take(4)
        } else emptyList()

        val effectiveLogLevel = if (
            activeFailovers.isNotEmpty() &&
            settings.logLevel in setOf("warning", "error", "none")
        ) "info" else settings.logLevel

        val root = buildJsonObject {
            putJsonObject("log") {
                put("loglevel", effectiveLogLevel)
            }

            // Xray Observatory Auto-Failover when multiple failover nodes are configured
            if (activeFailovers.isNotEmpty()) {
                putJsonObject("observatory") {
                    putJsonArray("subjectSelector") {
                        add("proxy")
                    }
                    put("probeUrl", settings.speedTest.pingUrl.ifBlank { "https://www.gstatic.com/generate_204" })
                    put("probeInterval", "5m")
                    put("enableConcurrency", true)
                }
            }

            // Proper root FakeDNS pool when enabled
            if (settings.dns.enableFakeDns) {
                putJsonArray("fakedns") {
                    add(buildJsonObject {
                        put("ipPool", "198.18.0.0/15")
                        put("poolSize", 65535)
                    })
                }
            }

            val usesGeoSite = hasGeoSite && (
                settings.routingPreset != RoutingPreset.GLOBAL ||
                    settings.customRules.any { it.enabled && it.values.contains("geosite:", ignoreCase = true) }
                )

            // DNS Engine
            put("dns", buildDns(settings, usesGeoSite))

            // Inbounds: Local SOCKS5 + HTTP
            put("inbounds", buildInbounds(settings))

            // Outbounds: Primary Proxy + Failover nodes + optional Chain Hop + Fragment + Direct + Block
            put("outbounds", buildOutbounds(profile, settings, chainProfile, activeFailovers))

            // Routing Engine (with optional balancer + safe GeoData fallbacks & validation)
            put(
                "routing",
                buildRouting(
                    settings = settings,
                    hasGeoIp = hasGeoIp,
                    hasGeoSite = hasGeoSite,
                    enableBalancer = activeFailovers.isNotEmpty(),
                    validGeoIpTags = validGeoIpTags,
                    validGeoSiteTags = validGeoSiteTags
                )
            )
        }

        return prettyJson.encodeToString(JsonObject.serializer(), root)
    }

    fun validateJson(raw: String): Result<Unit> = runCatching {
        prettyJson.parseToJsonElement(raw)
        Unit
    }

    /**
     * Generates a lightweight multi-outbound Xray config for concurrent Real Test Delay (HTTP 204)
     * across a bounded batch of Xray-compatible nodes. Each node gets its own 127.0.0.1 HTTP inbound
     * routed 1:1 to its proxy outbound, using direct https+local:// DNS.
     */
    fun generateRealDelayBatchConfig(
        nodesWithPorts: List<Pair<ServerProfile, Int>>,
        settings: AppSettings
    ): String {
        val root = buildJsonObject {
            putJsonObject("log") { put("loglevel", "none") }
            putJsonObject("dns") {
                put("queryStrategy", "UseIP")
                putJsonArray("servers") {
                    add("https+local://1.1.1.1/dns-query")
                    add("https+local://8.8.8.8/dns-query")
                }
            }
            putJsonArray("inbounds") {
                nodesWithPorts.forEachIndexed { idx, (_, port) ->
                    add(buildJsonObject {
                        put("tag", "in-$idx")
                        put("port", port)
                        put("listen", "127.0.0.1")
                        put("protocol", "http")
                        putJsonObject("settings") {}
                    })
                }
            }
            putJsonArray("outbounds") {
                nodesWithPorts.forEachIndexed { idx, (profile, _) ->
                    add(buildOutbound(tag = "out-$idx", profile = profile, settings = settings, dialerProxyTag = null))
                }
                add(buildJsonObject {
                    put("tag", "direct")
                    put("protocol", "freedom")
                    putJsonObject("settings") {}
                })
            }
            putJsonObject("routing") {
                put("domainStrategy", "AsIs")
                putJsonArray("rules") {
                    nodesWithPorts.forEachIndexed { idx, _ ->
                        add(buildJsonObject {
                            put("type", "field")
                            putJsonArray("inboundTag") { add("in-$idx") }
                            put("outboundTag", "out-$idx")
                        })
                    }
                }
            }
        }
        return prettyJson.encodeToString(JsonObject.serializer(), root)
    }

    private fun buildDns(settings: AppSettings, useGeoSitePrivate: Boolean): JsonObject = buildJsonObject {
        put("queryStrategy", settings.dns.queryStrategy)
        putJsonArray("servers") {
            if (settings.dns.enableFakeDns) {
                add("fakedns")
            }
            val added = linkedSetOf<String>()
            val primary = settings.dns.remoteDns.trim().ifBlank { "https://1.1.1.1/dns-query" }
            if (added.add(primary)) add(primary)
            val backup = settings.dns.backupDns.trim().ifBlank { "https://8.8.8.8/dns-query" }
            if (added.add(backup)) add(backup)
            // Direct local DoH fallback so a wedged proxy DoH pipe never deadlocks DNS
            if (added.add("https+local://1.1.1.1/dns-query")) add("https+local://1.1.1.1/dns-query")
            if (settings.dns.directDns.isNotBlank() && useGeoSitePrivate) {
                add(buildJsonObject {
                    put("address", settings.dns.directDns)
                    putJsonArray("domains") {
                        add("geosite:private")
                    }
                })
            }
        }
    }

    private fun buildInbounds(settings: AppSettings): JsonArray = buildJsonArray {
        val listenAddr = if (settings.allowLan) "0.0.0.0" else "127.0.0.1"
        val useLanAuth = settings.allowLan &&
            settings.lanProxyUsername.isNotBlank() &&
            settings.lanProxyPassword.isNotBlank()

        add(buildJsonObject {
            put("tag", "socks-in")
            put("port", settings.socksPort)
            put("listen", listenAddr)
            put("protocol", "socks")
            putJsonObject("settings") {
                put("auth", if (useLanAuth) "password" else "noauth")
                if (useLanAuth) {
                    putJsonArray("accounts") {
                        add(buildJsonObject {
                            put("user", settings.lanProxyUsername)
                            put("pass", settings.lanProxyPassword)
                        })
                    }
                }
                put("udp", true)
            }
            put("sniffing", buildSniffing(settings))
        })

        add(buildJsonObject {
            put("tag", "http-in")
            put("port", settings.httpPort)
            put("listen", listenAddr)
            put("protocol", "http")
            if (useLanAuth) {
                putJsonObject("settings") {
                    putJsonArray("accounts") {
                        add(buildJsonObject {
                            put("user", settings.lanProxyUsername)
                            put("pass", settings.lanProxyPassword)
                        })
                    }
                }
            }
            put("sniffing", buildSniffing(settings))
        })
    }

    private fun buildSniffing(settings: AppSettings): JsonObject = buildJsonObject {
        put("enabled", settings.sniffing.enabled || settings.dns.enableFakeDns)
        putJsonArray("destOverride") {
            if (settings.sniffing.destOverrideHttp) add("http")
            if (settings.sniffing.destOverrideTls) add("tls")
            if (settings.sniffing.destOverrideQuic) add("quic")
            if (settings.sniffing.destOverrideFakeDns || settings.dns.enableFakeDns) add("fakedns")
        }
        put("routeOnly", settings.sniffing.routeOnly)
    }

    private fun buildOutbounds(
        profile: ServerProfile,
        settings: AppSettings,
        chainProfile: ServerProfile?,
        failoverProfiles: List<ServerProfile>
    ): JsonArray = buildJsonArray {
        val useFragment = settings.fragment.enabled &&
            profile.protocol != ProxyProtocol.WIREGUARD &&
            chainProfile == null

        val useChain = chainProfile != null &&
            chainProfile.id != profile.id &&
            chainProfile.protocol != ProxyProtocol.RAW_JSON

        // Primary proxy outbound
        add(
            buildOutbound(
                tag = "proxy",
                profile = profile,
                settings = settings,
                dialerProxyTag = when {
                    useChain -> "proxy-hop"
                    useFragment -> "fragment"
                    else -> null
                }
            )
        )

        // Observatory failover backup outbounds (proxy-1, proxy-2, ...)
        failoverProfiles.forEachIndexed { idx, backup ->
            add(
                buildOutbound(
                    tag = "proxy-${idx + 1}",
                    profile = backup,
                    settings = settings,
                    dialerProxyTag = if (useFragment) "fragment" else null
                )
            )
        }

        // Optional Multi-Hop Chain outbound
        if (useChain && chainProfile != null) {
            val hopFragment = settings.fragment.enabled && chainProfile.protocol != ProxyProtocol.WIREGUARD
            add(
                buildOutbound(
                    tag = "proxy-hop",
                    profile = chainProfile,
                    settings = settings,
                    dialerProxyTag = if (hopFragment) "fragment" else null
                )
            )
            if (hopFragment) {
                add(buildFragmentOutbound(settings))
            }
        } else if (useFragment) {
            add(buildFragmentOutbound(settings))
        }

        // Direct outbound (Xray 26.11+: domainStrategy lives in streamSettings.sockopt)
        add(buildJsonObject {
            put("tag", "direct")
            put("protocol", "freedom")
            putJsonObject("settings") {}
            putJsonObject("streamSettings") {
                putJsonObject("sockopt") {
                    put("domainStrategy", settings.outboundDomainStrategy.takeIf { it != "AsIs" } ?: "UseIP")
                    put("tcpNoDelay", true)
                }
            }
        })

        // Built-in Xray DNS Outbound (hijacks port 53 to use encrypted DoH/DoT + Xray DNS cache)
        add(buildJsonObject {
            put("tag", "dns-out")
            put("protocol", "dns")
            putJsonObject("settings") {}
        })

        // Block outbound
        add(buildJsonObject {
            put("tag", "block")
            put("protocol", "blackhole")
            putJsonObject("settings") {
                putJsonObject("response") {
                    put("type", "http")
                }
            }
        })
    }

    private val rangeRegex = Regex("""^\d+(-\d+)?$""")

    private fun sanitizeRange(raw: String, fallback: String): String {
        val t = raw.trim()
        return if (rangeRegex.matches(t)) t else fallback
    }

    private fun buildFragmentOutbound(settings: AppSettings): JsonObject = buildJsonObject {
        val packetsRaw = settings.fragment.packets.trim()
        val safePackets = if (packetsRaw.equals("tlshello", ignoreCase = true) || rangeRegex.matches(packetsRaw)) {
            packetsRaw.lowercase()
        } else {
            "tlshello"
        }
        put("tag", "fragment")
        put("protocol", "freedom")
        putJsonObject("settings") {
            putJsonObject("fragment") {
                put("packets", safePackets)
                put("length", sanitizeRange(settings.fragment.length, "10-20"))
                put("interval", sanitizeRange(settings.fragment.interval, "10-20"))
            }
        }
        putJsonObject("streamSettings") {
            putJsonObject("sockopt") {
                put("tcpNoDelay", true)
            }
        }
    }

    private fun buildOutbound(
        tag: String,
        profile: ServerProfile,
        settings: AppSettings,
        dialerProxyTag: String?
    ): JsonObject = buildJsonObject {
        put("tag", tag)
        when (profile.protocol) {
            ProxyProtocol.VLESS -> {
                put("protocol", "vless")
                putJsonObject("settings") {
                    putJsonArray("vnext") {
                        add(buildJsonObject {
                            put("address", profile.address)
                            put("port", profile.port)
                            putJsonArray("users") {
                                add(buildJsonObject {
                                    put("id", profile.uuidOrPassword)
                                    put("encryption", profile.encryption.ifBlank { "none" })
                                    if (profile.flow.isNotBlank()) put("flow", profile.flow)
                                })
                            }
                        })
                    }
                }
            }

            ProxyProtocol.VMESS -> {
                put("protocol", "vmess")
                putJsonObject("settings") {
                    putJsonArray("vnext") {
                        add(buildJsonObject {
                            put("address", profile.address)
                            put("port", profile.port)
                            putJsonArray("users") {
                                add(buildJsonObject {
                                    put("id", profile.uuidOrPassword)
                                    put("alterId", profile.alterId)
                                    put("security", profile.encryption.ifBlank { "auto" })
                                })
                            }
                        })
                    }
                }
            }

            ProxyProtocol.TROJAN -> {
                put("protocol", "trojan")
                putJsonObject("settings") {
                    putJsonArray("servers") {
                        add(buildJsonObject {
                            put("address", profile.address)
                            put("port", profile.port)
                            put("password", profile.uuidOrPassword)
                        })
                    }
                }
            }

            ProxyProtocol.SHADOWSOCKS -> {
                put("protocol", "shadowsocks")
                putJsonObject("settings") {
                    putJsonArray("servers") {
                        add(buildJsonObject {
                            put("address", profile.address)
                            put("port", profile.port)
                            put("method", profile.encryption.ifBlank { "aes-256-gcm" })
                            put("password", profile.uuidOrPassword)
                        })
                    }
                }
            }

            ProxyProtocol.SOCKS -> {
                put("protocol", "socks")
                putJsonObject("settings") {
                    putJsonArray("servers") {
                        add(buildJsonObject {
                            put("address", profile.address)
                            put("port", profile.port)
                            if (profile.username.isNotBlank()) {
                                putJsonArray("users") {
                                    add(buildJsonObject {
                                        put("user", profile.username)
                                        put("pass", profile.uuidOrPassword)
                                    })
                                }
                            }
                        })
                    }
                }
            }

            ProxyProtocol.HTTP -> {
                put("protocol", "http")
                putJsonObject("settings") {
                    putJsonArray("servers") {
                        add(buildJsonObject {
                            put("address", profile.address)
                            put("port", profile.port)
                            if (profile.username.isNotBlank()) {
                                putJsonArray("users") {
                                    add(buildJsonObject {
                                        put("user", profile.username)
                                        put("pass", profile.uuidOrPassword)
                                    })
                                }
                            }
                        })
                    }
                }
            }

            ProxyProtocol.WIREGUARD -> {
                put("protocol", "wireguard")
                putJsonObject("settings") {
                    put("secretKey", profile.uuidOrPassword)
                    putJsonArray("address") {
                        profile.wgLocalAddress.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                            .forEach { add(it) }
                    }
                    putJsonArray("peers") {
                        add(buildJsonObject {
                            put("publicKey", profile.wgPeerPublicKey)
                            if (profile.wgPreSharedKey.isNotBlank()) {
                                put("preSharedKey", profile.wgPreSharedKey)
                            }
                            put("endpoint", "${profile.address}:${profile.port}")
                        })
                    }
                    if (profile.wgReserved.isNotBlank()) {
                        val nums = profile.wgReserved.split(",").mapNotNull { it.trim().toIntOrNull() }
                        if (nums.size == 3) {
                            putJsonArray("reserved") { nums.forEach { add(it) } }
                        }
                    }
                    put("mtu", profile.wgMtu)
                }
            }

            ProxyProtocol.HYSTERIA2, ProxyProtocol.TUIC, ProxyProtocol.RAW_JSON -> {
                put("protocol", "freedom")
            }
        }

        if (profile.protocol != ProxyProtocol.WIREGUARD) {
            put("streamSettings", buildStreamSettings(profile, settings, dialerProxyTag))
        }

        // Mux.Cool (auto-disabled when XTLS-Vision flow is active)
        if (settings.mux.enabled && profile.flow.isBlank() && profile.protocol != ProxyProtocol.WIREGUARD) {
            putJsonObject("mux") {
                put("enabled", true)
                put("concurrency", settings.mux.concurrency)
                put("xudpConcurrency", settings.mux.xudpConcurrency)
                put("xudpProxyUDP443", settings.mux.xudpProxyUDP443)
            }
        }
    }

    private val validUtlsFingerprints = setOf(
        "chrome", "firefox", "safari", "ios", "android", "edge", "360", "qq", "random", "randomized"
    )

    private fun buildStreamSettings(
        profile: ServerProfile,
        settings: AppSettings,
        dialerProxyTag: String?
    ): JsonObject = buildJsonObject {
        put("network", profile.transport.xrayName)
        val effectiveSecurity = if (profile.security == SecurityType.REALITY && profile.realityPublicKey.isBlank()) {
            SecurityType.TLS
        } else {
            profile.security
        }
        put("security", effectiveSecurity.xrayName)

        val safeFingerprint = profile.fingerprint.trim().lowercase().takeIf { it in validUtlsFingerprints }

        when (effectiveSecurity) {
            SecurityType.TLS -> {
                putJsonObject("tlsSettings") {
                    if (profile.sni.isNotBlank()) put("serverName", profile.sni)
                    // Xray 26.11+ removed allowInsecure; use verifyPeerCertByName when configured
                    if (profile.verifyPeerCertByName.isNotBlank()) {
                        put("verifyPeerCertByName", profile.verifyPeerCertByName)
                    }
                    if (!safeFingerprint.isNullOrBlank()) put("fingerprint", safeFingerprint)
                    if (profile.alpn.isNotBlank()) {
                        val alpns = profile.alpn.split(",")
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                            .let { list ->
                                // HTTPUpgrade requires http/1.1; filter out h2 if mixed improperly
                                if (profile.transport == TransportType.HTTPUPGRADE) {
                                    list.filterNot { it.equals("h2", ignoreCase = true) }.ifEmpty { listOf("http/1.1") }
                                } else list
                            }
                        if (alpns.isNotEmpty()) {
                            putJsonArray("alpn") { alpns.forEach { add(it) } }
                        }
                    }
                }
            }
            SecurityType.REALITY -> {
                putJsonObject("realitySettings") {
                    put("serverName", profile.sni.ifBlank { profile.address })
                    put("fingerprint", safeFingerprint ?: "chrome")
                    put("publicKey", profile.realityPublicKey)
                    put("shortId", profile.realityShortId)
                    if (profile.realitySpiderX.isNotBlank()) put("spiderX", profile.realitySpiderX)
                }
            }
            SecurityType.NONE -> Unit
        }

        when (profile.transport) {
            TransportType.WS -> {
                putJsonObject("wsSettings") {
                    put("path", profile.path.ifBlank { "/" })
                    if (profile.host.isNotBlank()) {
                        putJsonObject("headers") { put("Host", profile.host) }
                    }
                }
            }
            TransportType.GRPC -> {
                putJsonObject("grpcSettings") {
                    put("serviceName", profile.path)
                    put("multiMode", profile.grpcMode.equals("multi", ignoreCase = true))
                }
            }
            TransportType.HTTPUPGRADE -> {
                putJsonObject("httpupgradeSettings") {
                    put("path", profile.path.ifBlank { "/" })
                    if (profile.host.isNotBlank()) put("host", profile.host)
                }
            }
            TransportType.XHTTP -> {
                putJsonObject("xhttpSettings") {
                    put("path", profile.path.ifBlank { "/" })
                    if (profile.host.isNotBlank()) put("host", profile.host)
                    put("mode", profile.xhttpMode.ifBlank { "auto" })
                }
            }
            TransportType.H2 -> {
                putJsonObject("httpSettings") {
                    put("path", profile.path.ifBlank { "/" })
                    if (profile.host.isNotBlank()) {
                        putJsonArray("host") { add(profile.host) }
                    }
                }
            }
            TransportType.KCP -> {
                putJsonObject("kcpSettings") {
                    putJsonObject("header") { put("type", profile.headerType.ifBlank { "none" }) }
                }
            }
            TransportType.TCP -> {
                if (profile.headerType.equals("http", ignoreCase = true)) {
                    putJsonObject("tcpSettings") {
                        putJsonObject("header") {
                            put("type", "http")
                            putJsonObject("request") {
                                putJsonArray("path") { add(profile.path.ifBlank { "/" }) }
                                if (profile.host.isNotBlank()) {
                                    putJsonObject("headers") {
                                        putJsonArray("Host") { add(profile.host) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        val hasDialStrategy = settings.outboundDomainStrategy != "AsIs"
        putJsonObject("sockopt") {
            if (!dialerProxyTag.isNullOrBlank()) put("dialerProxy", dialerProxyTag)
            if (hasDialStrategy) put("domainStrategy", settings.outboundDomainStrategy)
            put("tcpNoDelay", true)
            put("tcpKeepAliveIdle", 30)
            put("tcpKeepAliveInterval", 10)
            put("tcpUserTimeout", 15000)
        }
    }

    private fun buildRouting(
        settings: AppSettings,
        hasGeoIp: Boolean,
        hasGeoSite: Boolean,
        enableBalancer: Boolean = false,
        validGeoIpTags: Set<String> = emptySet(),
        validGeoSiteTags: Set<String> = emptySet()
    ): JsonObject = buildJsonObject {
        put("domainStrategy", settings.domainStrategy)
        if (enableBalancer) {
            putJsonArray("balancers") {
                add(buildJsonObject {
                    put("tag", "auto-failover")
                    putJsonArray("selector") { add("proxy") }
                    putJsonObject("strategy") {
                        put("type", if (settings.balancerStrategy in setOf("leastPing", "random", "roundRobin")) settings.balancerStrategy else "leastPing")
                    }
                })
            }
        }
        putJsonArray("rules") {
            // Hijack port 53 DNS queries into Xray internal DoH/DoT + cache engine
            add(buildJsonObject {
                put("type", "field")
                putJsonArray("inboundTag") {
                    add("socks-in")
                    add("http-in")
                }
                put("port", 53)
                put("outboundTag", "dns-out")
            })

            // QUIC (UDP:443) Guard: prevents UDP-over-TCP pipe storms on HTTPUpgrade/WS/XHTTP
            if (settings.blockQuic) {
                add(buildJsonObject {
                    put("type", "field")
                    put("network", "udp")
                    put("port", 443)
                    put("outboundTag", "block")
                })
            }

            // User-defined custom rules (validated against real geosite.dat & geoip.dat tags!)
            settings.customRules.filter { it.enabled && it.values.isNotBlank() }.forEach { rule ->
                val rawItems = rule.values.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                val items = rawItems.mapNotNull { item ->
                    when (rule.matchType) {
                        RuleMatchType.DOMAIN -> {
                            val lower = item.lowercase()
                            when {
                                lower.startsWith("geoip:") -> null // wrong matchType, skip safely
                                lower.startsWith("geosite:") -> {
                                    if (!hasGeoSite) null
                                    else {
                                        val tagName = lower.removePrefix("geosite:").substringBefore("@").trim()
                                        if (tagName.isEmpty()) null
                                        else if (validGeoSiteTags.isNotEmpty() && tagName !in validGeoSiteTags) {
                                            LogBuffer.w("Routing", "Skipped unknown geosite tag '$lower' (not in geosite.dat)")
                                            null
                                        } else lower
                                    }
                                }
                                else -> item
                            }
                        }
                        RuleMatchType.IP -> {
                            val lower = item.lowercase()
                            when {
                                lower.startsWith("geosite:") -> null // wrong matchType, skip safely
                                lower.startsWith("geoip:") -> {
                                    if (!hasGeoIp) null
                                    else {
                                        val tagName = lower.removePrefix("geoip:").trim()
                                        if (tagName.isEmpty()) null
                                        else if (validGeoIpTags.isNotEmpty() && tagName !in validGeoIpTags) {
                                            LogBuffer.w("Routing", "Skipped unknown geoip tag '$lower' (not in geoip.dat)")
                                            null
                                        } else lower
                                    }
                                }
                                else -> item
                            }
                        }
                        RuleMatchType.PORT -> {
                            if (rangeRegex.matches(item)) item else null
                        }
                        RuleMatchType.PROTOCOL -> {
                            val lower = item.lowercase()
                            if (lower in setOf("http", "tls", "bittorrent", "quic")) lower else null
                        }
                    }
                }
                if (items.isNotEmpty()) {
                    add(buildJsonObject {
                        put("type", "field")
                        when (rule.matchType) {
                            RuleMatchType.DOMAIN -> putJsonArray("domain") { items.forEach { add(it) } }
                            RuleMatchType.IP -> putJsonArray("ip") { items.forEach { add(it) } }
                            RuleMatchType.PORT -> put("port", items.joinToString(","))
                            RuleMatchType.PROTOCOL -> putJsonArray("protocol") { items.forEach { add(it) } }
                        }
                        if (enableBalancer && rule.target.outboundTag == "proxy") {
                            put("balancerTag", "auto-failover")
                        } else {
                            put("outboundTag", rule.target.outboundTag)
                        }
                    })
                }
            }

            // Preset rules with safe CIDR fallback when GeoData is not yet downloaded
            when (settings.routingPreset) {
                RoutingPreset.GLOBAL -> Unit
                RoutingPreset.BYPASS_LAN -> {
                    add(buildJsonObject {
                        put("type", "field")
                        putJsonArray("ip") {
                            if (hasGeoIp) add("geoip:private")
                            else FALLBACK_PRIVATE_CIDRS.forEach { add(it) }
                        }
                        put("outboundTag", "direct")
                    })
                }
                RoutingPreset.ADBLOCK_BYPASS_LAN -> {
                    if (hasGeoSite) {
                        add(buildJsonObject {
                            put("type", "field")
                            putJsonArray("domain") { add("geosite:category-ads-all") }
                            put("outboundTag", "block")
                        })
                    }
                    add(buildJsonObject {
                        put("type", "field")
                        putJsonArray("ip") {
                            if (hasGeoIp) add("geoip:private")
                            else FALLBACK_PRIVATE_CIDRS.forEach { add(it) }
                        }
                        put("outboundTag", "direct")
                    })
                }
                RoutingPreset.CUSTOM -> Unit
            }

            if (enableBalancer) {
                add(buildJsonObject {
                    put("type", "field")
                    put("network", "tcp,udp")
                    put("balancerTag", "auto-failover")
                })
            }
        }
    }
}
