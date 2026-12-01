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

    @Test
    fun loadBalanceAutoElevatesXrayLogLevelToInfo() {
        val withLb = XrayConfigGenerator.generate(
            profile = node("A", "a.example.com"),
            settings = AppSettings(enableAutoFailover = true, logLevel = "warning"),
            failoverProfiles = listOf(node("B", "b.example.com"))
        )
        assertTrue(withLb.contains("\"loglevel\": \"info\""))

        val withoutLb = XrayConfigGenerator.generate(
            profile = node("A", "a.example.com"),
            settings = AppSettings(enableAutoFailover = false, logLevel = "warning")
        )
        assertTrue(withoutLb.contains("\"loglevel\": \"warning\""))
    }

    @Test
    fun vpnStateHolderUpdatesActiveBalancerNodeOnlyWhenConnected() {
        com.v2vex.client.service.VpnStateHolder.setDisconnected()
        com.v2vex.client.service.VpnStateHolder.updateActiveBalancerNode("n2", "Node 2", "VLESS")
        assertTrue(com.v2vex.client.service.VpnStateHolder.connectionStatus.value.activeProfileId == null)

        com.v2vex.client.service.VpnStateHolder.setConnected("n1", "Node 1", "VLESS", "Xray")
        val since = com.v2vex.client.service.VpnStateHolder.connectionStatus.value.connectedSinceMs
        com.v2vex.client.service.VpnStateHolder.updateActiveBalancerNode("n2", "Node 2", "VLESS · TLS")
        val status = com.v2vex.client.service.VpnStateHolder.connectionStatus.value
        assertTrue(status.activeProfileId == "n2")
        assertTrue(status.activeProfileName == "Node 2")
        assertTrue(status.connectedSinceMs == since)
        com.v2vex.client.service.VpnStateHolder.setDisconnected()
    }

    @Test
    fun logBufferExtractsActiveProxyTagWithOneSecondThrottle() {
        val emitted = mutableListOf<String>()
        com.v2vex.client.core.LogBuffer.resetProxyTagTracker()
        com.v2vex.client.core.LogBuffer.onActiveProxyTagChanged = { emitted.add(it) }
        try {
            com.v2vex.client.core.LogBuffer.log(
                com.v2vex.client.core.LogLevel.INFO,
                "Xray-core",
                "from tcp:127.0.0.1:48582 accepted tcp:3.33.139.205:443 [socks-in -> direct]"
            )
            assertTrue(emitted.isEmpty())

            com.v2vex.client.core.LogBuffer.log(
                com.v2vex.client.core.LogLevel.INFO,
                "Xray-core",
                "from tcp:127.0.0.1:48582 accepted tcp:3.33.139.205:443 [socks-in -> proxy-2]"
            )
            assertTrue(emitted == listOf("proxy-2"))

            // Immediate second tag within 1s must be throttled
            com.v2vex.client.core.LogBuffer.log(
                com.v2vex.client.core.LogLevel.INFO,
                "Xray-core",
                "from tcp:127.0.0.1:48583 accepted tcp:3.33.139.205:443 [http-in -> proxy-3]"
            )
            assertTrue(emitted == listOf("proxy-2"))
        } finally {
            com.v2vex.client.core.LogBuffer.onActiveProxyTagChanged = null
        }
    }
}
