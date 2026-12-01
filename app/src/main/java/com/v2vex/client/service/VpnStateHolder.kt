package com.v2vex.client.service

import com.v2vex.client.model.TrafficSample
import com.v2vex.client.model.VpnConnectionState
import com.v2vex.client.model.VpnRuntimeSnapshot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/**
 * Low-frequency VPN connection status (emits only on state/profile/coreMode transitions,
 * never on 500ms telemetry ticks) so non-Dashboard screens do not recompose or wake telemetry.
 */
data class VpnConnectionStatus(
    val state: VpnConnectionState = VpnConnectionState.DISCONNECTED,
    val activeProfileId: String? = null,
    val activeProfileName: String = "",
    val activeProtocolBadge: String = "",
    val connectedSinceMs: Long = 0L,
    val coreMode: String = "Idle",
    val lastError: String? = null
)

object VpnStateHolder {
    private const val MAX_HISTORY = 60

    private val _connectionStatus = MutableStateFlow(VpnConnectionStatus())
    val connectionStatus: StateFlow<VpnConnectionStatus> = _connectionStatus.asStateFlow()

    private val _snapshot = MutableStateFlow(VpnRuntimeSnapshot())
    val telemetrySnapshot: StateFlow<VpnRuntimeSnapshot> = _snapshot.asStateFlow()
    val snapshot: StateFlow<VpnRuntimeSnapshot> = telemetrySnapshot

    /**
     * Reactive collector signal: true only while at least one UI leaf composable is actively
     * collecting [telemetrySnapshot] (e.g. via collectAsStateWithLifecycle on Dashboard).
     */
    val hasActiveTelemetryCollectors: Flow<Boolean> =
        _snapshot.subscriptionCount
            .map { it > 0 }
            .distinctUntilChanged()

    fun setConnecting(profileId: String, profileName: String, badge: String) {
        _connectionStatus.value = VpnConnectionStatus(
            state = VpnConnectionState.CONNECTING,
            activeProfileId = profileId,
            activeProfileName = profileName,
            activeProtocolBadge = badge,
            coreMode = "Starting engine..."
        )
        _snapshot.value = VpnRuntimeSnapshot(
            state = VpnConnectionState.CONNECTING,
            activeProfileId = profileId,
            activeProfileName = profileName,
            activeProtocolBadge = badge,
            coreMode = "Starting engine..."
        )
    }

    fun setConnected(profileId: String, profileName: String, badge: String, coreMode: String) {
        val now = System.currentTimeMillis()
        _connectionStatus.update {
            it.copy(
                state = VpnConnectionState.CONNECTED,
                activeProfileId = profileId,
                activeProfileName = profileName,
                activeProtocolBadge = badge,
                connectedSinceMs = if (it.connectedSinceMs > 0L && it.state == VpnConnectionState.CONNECTED) it.connectedSinceMs else now,
                coreMode = coreMode,
                lastError = null
            )
        }
        _snapshot.update {
            it.copy(
                state = VpnConnectionState.CONNECTED,
                activeProfileId = profileId,
                activeProfileName = profileName,
                activeProtocolBadge = badge,
                connectedSinceMs = if (it.connectedSinceMs > 0L && it.state == VpnConnectionState.CONNECTED) it.connectedSinceMs else now,
                coreMode = coreMode,
                lastError = null
            )
        }
    }

    /**
     * Updates the displayed active node in-place when Xray Load Balance switches outbounds,
     * preserving [connectedSinceMs] and ignoring late log lines if VPN is not CONNECTED.
     */
    fun updateActiveBalancerNode(profileId: String, profileName: String, badge: String) {
        _connectionStatus.update { cur ->
            if (cur.state != VpnConnectionState.CONNECTED || cur.activeProfileId == profileId) cur
            else cur.copy(
                activeProfileId = profileId,
                activeProfileName = profileName,
                activeProtocolBadge = badge
            )
        }
        _snapshot.update { cur ->
            if (cur.state != VpnConnectionState.CONNECTED || cur.activeProfileId == profileId) cur
            else cur.copy(
                activeProfileId = profileId,
                activeProfileName = profileName,
                activeProtocolBadge = badge
            )
        }
    }

    fun updateTelemetry(
        downloadBps: Long,
        uploadBps: Long,
        totalDownloadBytes: Long,
        totalUploadBytes: Long,
        screenOn: Boolean = true
    ) {
        if (!screenOn && downloadBps == 0L && uploadBps == 0L) return
        val sample = TrafficSample(
            timestampMs = System.currentTimeMillis(),
            downloadBps = downloadBps,
            uploadBps = uploadBps
        )
        _snapshot.update { cur ->
            val nextHistory = (cur.history + sample).takeLast(MAX_HISTORY)
            cur.copy(
                currentDownloadBps = downloadBps,
                currentUploadBps = uploadBps,
                totalDownloadBytes = totalDownloadBytes,
                totalUploadBytes = totalUploadBytes,
                history = nextHistory
            )
        }
    }

    fun setDisconnected(error: String? = null) {
        val state = if (error != null) VpnConnectionState.ERROR else VpnConnectionState.DISCONNECTED
        _connectionStatus.value = VpnConnectionStatus(
            state = state,
            lastError = error,
            coreMode = "Idle"
        )
        _snapshot.value = VpnRuntimeSnapshot(
            state = state,
            lastError = error,
            coreMode = "Idle"
        )
    }
}
