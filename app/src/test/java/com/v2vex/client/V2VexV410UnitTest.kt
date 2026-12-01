package com.v2vex.client

import com.v2vex.client.core.XrayConfigGenerator
import com.v2vex.client.model.AppSettings
import com.v2vex.client.model.ProxyProtocol
import com.v2vex.client.model.SecurityType
import com.v2vex.client.model.ServerProfile
import com.v2vex.client.model.TransportType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V2VexV410UnitTest {
    private fun node(name: String, addr: String, allowInsecure: Boolean = false) = ServerProfile(
        name = name,
        protocol = ProxyProtocol.VLESS,
        address = addr,
        port = 443,
        uuidOrPassword = "11111111-2222-3333-4444-555555555555",
        transport = TransportType.HTTPUPGRADE,
        security = SecurityType.TLS,
        sni = addr,
        allowInsecure = allowInsecure
    )

    @Test
    fun xray2611NeverEmitsRemovedAllowInsecureOrInvalidTlsDnsScheme() {
        val json = XrayConfigGenerator.generate(
            profile = node("NodeA", "a.example.com", allowInsecure = true),
            settings = AppSettings()
        )
        assertTrue(XrayConfigGenerator.validateJson(json).isSuccess)
        assertFalse(json.contains("\"allowInsecure\""))
        assertFalse(json.contains("tls://1.1.1.1"))
        assertTrue(json.contains("https+local://1.1.1.1/dns-query"))
    }

    @Test
    fun realDelayBatchConfigGeneratesValidMultiInboundOutboundJson() {
        val batch = listOf(
            node("A", "a.example.com") to 21001,
            node("B", "b.example.com") to 21002
        )
        val json = XrayConfigGenerator.generateRealDelayBatchConfig(batch, AppSettings())
        assertTrue(XrayConfigGenerator.validateJson(json).isSuccess)
        assertTrue(json.contains("\"in-0\""))
        assertTrue(json.contains("\"in-1\""))
        assertTrue(json.contains("\"out-0\""))
        assertTrue(json.contains("\"out-1\""))
        assertTrue(json.contains("https+local://1.1.1.1/dns-query"))
        assertFalse(json.contains("\"allowInsecure\""))
    }
}
