package com.v2vex.client

import com.v2vex.client.core.SingBoxConfigGenerator
import com.v2vex.client.core.XrayConfigGenerator
import com.v2vex.client.model.AppSettings
import com.v2vex.client.model.ProxyProtocol
import com.v2vex.client.model.SecurityType
import com.v2vex.client.model.ServerProfile
import com.v2vex.client.model.TransportType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V2VexV331UnitTest {
    private fun node(name: String, addr: String) = ServerProfile(
        name = name, protocol = ProxyProtocol.VLESS, address = addr, port = 443,
        uuidOrPassword = "11111111-2222-3333-4444-555555555555",
        transport = TransportType.HTTPUPGRADE, security = SecurityType.TLS, sni = addr
    )

    @Test
    fun singBoxConfigHasNoRemovedLegacyDomainStrategy() {
        for (strat in listOf("AsIs", "UseIPv4", "UseIPv6")) {
            val json = SingBoxConfigGenerator.generate(node("A", "a.example.com"), AppSettings(outboundDomainStrategy = strat))
            assertTrue(XrayConfigGenerator.validateJson(json).isSuccess)
            assertFalse(json.contains("\"domain_strategy\""))
            assertTrue(json.contains("default_domain_resolver"))
        }
    }

    @Test
    fun balancerStrategyIsConfigurableWithSafeDefault() {
        val settings = AppSettings(enableAutoFailover = true, balancerStrategy = "roundRobin")
        val json = XrayConfigGenerator.generate(node("A", "a.example.com"), settings, failoverProfiles = listOf(node("B", "b.example.com")))
        assertTrue(json.contains("roundRobin"))
        assertTrue(json.contains("\"probeInterval\": \"10s\""))
        val bad = XrayConfigGenerator.generate(node("A", "a.example.com"), settings.copy(balancerStrategy = "bogus"), failoverProfiles = listOf(node("B", "b.example.com")))
        assertTrue(bad.contains("leastPing"))
    }
}
