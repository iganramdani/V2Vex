package com.v2vex.client

import com.v2vex.client.core.XrayConfigGenerator
import com.v2vex.client.model.AppSettings
import com.v2vex.client.model.CustomRoutingRule
import com.v2vex.client.model.ProxyProtocol
import com.v2vex.client.model.RoutingPreset
import com.v2vex.client.model.RuleMatchType
import com.v2vex.client.model.RuleTarget
import com.v2vex.client.model.SecurityType
import com.v2vex.client.model.ServerProfile
import com.v2vex.client.model.TransportType
import kotlinx.serialization.json.Json
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V2VexV400UnitTest {
    private fun node(name: String, addr: String) = ServerProfile(
        name = name,
        protocol = ProxyProtocol.VLESS,
        address = addr,
        port = 443,
        uuidOrPassword = "11111111-2222-3333-4444-555555555555",
        transport = TransportType.XHTTP,
        security = SecurityType.TLS,
        sni = addr
    )

    @Test
    fun xrayConfigIsFreeOfDeprecationsAndDeadApiOverhead() {
        val json = XrayConfigGenerator.generate(
            profile = node("Primary", "a.example.com"),
            settings = AppSettings(routingPreset = RoutingPreset.GLOBAL)
        )
        assertTrue(XrayConfigGenerator.validateJson(json).isSuccess)
        assertFalse(json.contains("\"nonIPQuery\""))
        assertFalse(json.contains("\"api-in\""))
        assertFalse(json.contains("\"StatsService\""))
        assertFalse(json.contains("\"stats\""))
        assertTrue(json.contains("\"tcpKeepAliveIdle\": 30"))
        assertTrue(json.contains("\"tcpKeepAliveInterval\": 10"))
        assertTrue(json.contains("\"tcpUserTimeout\": 15000"))
        assertTrue(json.contains("https+local://1.1.1.1/dns-query"))
        assertFalse(json.contains("\"observatory\""))
        // GLOBAL mode without custom GeoData rules must not emit geosite:private
        assertFalse(json.contains("geosite:private"))
    }

    @Test
    fun globalModeLoadsGeoSiteWhenCustomGeoRuleExists() {
        val settings = AppSettings(
            routingPreset = RoutingPreset.GLOBAL,
            customRules = listOf(
                CustomRoutingRule(
                    name = "Ads",
                    matchType = RuleMatchType.DOMAIN,
                    values = "geosite:category-ads-all",
                    target = RuleTarget.BLOCK
                )
            )
        )
        val json = XrayConfigGenerator.generate(
            profile = node("Primary", "a.example.com"),
            settings = settings,
            hasGeoSite = true
        )
        assertTrue(XrayConfigGenerator.validateJson(json).isSuccess)
        assertTrue(json.contains("geosite:private"))
    }

    @Test
    fun observatoryUsesFiveMinuteIntervalOnlyWhenAutoFailoverEnabled() {
        val settings = AppSettings(enableAutoFailover = true, balancerStrategy = "roundRobin")
        val json = XrayConfigGenerator.generate(
            profile = node("A", "a.example.com"),
            settings = settings,
            failoverProfiles = listOf(node("B", "b.example.com"))
        )
        assertTrue(XrayConfigGenerator.validateJson(json).isSuccess)
        assertTrue(json.contains("\"probeInterval\": \"5m\""))
        assertTrue(json.contains("roundRobin"))
    }

    @Test
    fun legacySettingsJsonDeserializesCleanly() {
        val parser = Json { ignoreUnknownKeys = true }
        val decoded = parser.decodeFromString<AppSettings>("""{"autoHealthFallback":true,"blockQuic":true}""")
        assertTrue(decoded.blockQuic)
        assertTrue(decoded.autoHealthFallback)
        assertFalse(AppSettings().autoHealthFallback)
    }
}
