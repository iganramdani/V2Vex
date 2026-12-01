package com.v2vex.client.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.v2vex.client.core.SpeedMath
import com.v2vex.client.model.AppSettings
import com.v2vex.client.model.CoreInfo
import com.v2vex.client.model.ServerProfile
import com.v2vex.client.model.SpeedUnit
import com.v2vex.client.model.VpnConnectionState
import com.v2vex.client.service.VpnConnectionStatus
import com.v2vex.client.service.VpnStateHolder
import com.v2vex.client.ui.components.ConnectionOrb
import com.v2vex.client.ui.theme.XrayAmber
import com.v2vex.client.ui.theme.XrayCoral
import com.v2vex.client.ui.theme.XrayEmerald
import kotlinx.coroutines.delay

/**
 * Decluttered v4.0 Dashboard:
 * 1. Compact header (brand + active engine status + Logs pill)
 * 2. ConnectionOrb + status/error line
 * 3. Active Node selector card
 * 4. Leaf-scoped live throughput strip (collectAsStateWithLifecycle -> 0 Hz when off-screen!)
 */
@Composable
fun DashboardScreen(
    status: VpnConnectionStatus,
    selectedProfile: ServerProfile?,
    settings: AppSettings,
    coreInfo: CoreInfo,
    onToggleVpn: () -> Unit,
    onOpenNodes: () -> Unit,
    onOpenLogs: () -> Unit,
    onPingSelected: () -> Unit
) {
    val isConnected = status.state == VpnConnectionState.CONNECTED

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // 1. Compact Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "V2Vex",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = if (isConnected) status.coreMode else "L3 TUN · ${coreInfo.installedVersion.take(18)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.clickable { onOpenLogs() }
            ) {
                Text(
                    text = "Logs",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp)
                )
            }
        }

        Spacer(Modifier.height(28.dp))

        // 2. Connection Orb
        ConnectionOrb(
            state = status.state,
            durationLabel = if (isConnected) "Active" else "Tap to connect",
            onToggle = onToggleVpn
        )

        Spacer(Modifier.height(14.dp))

        val statusLabel = when (status.state) {
            VpnConnectionState.CONNECTED -> "Connected"
            VpnConnectionState.CONNECTING -> "Connecting..."
            VpnConnectionState.DISCONNECTING -> "Disconnecting..."
            VpnConnectionState.ERROR -> status.lastError ?: "Connection failed"
            VpnConnectionState.DISCONNECTED -> "Tap to connect"
        }
        Text(
            text = statusLabel,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = when (status.state) {
                VpnConnectionState.CONNECTED -> XrayEmerald
                VpnConnectionState.ERROR -> XrayCoral
                VpnConnectionState.CONNECTING -> XrayAmber
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )

        Spacer(Modifier.height(24.dp))

        // 3. Active Node Selector Card
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onOpenNodes() },
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(if (isConnected) XrayEmerald else MaterialTheme.colorScheme.outline)
                )
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    val liveName = if (isConnected && status.activeProfileName.isNotBlank()) {
                        status.activeProfileName
                    } else {
                        selectedProfile?.name ?: "No server selected"
                    }
                    val liveBadge = if (isConnected && status.activeProtocolBadge.isNotBlank()) {
                        status.activeProtocolBadge
                    } else {
                        selectedProfile?.shortBadge() ?: "Tap to add or import a node"
                    }
                    Text(
                        text = liveName,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = liveBadge,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (selectedProfile != null) {
                    val pingText = selectedProfile.latencyMs?.takeIf { it > 0 }?.let { "${it} ms" } ?: "—"
                    Text(
                        text = pingText,
                        style = MaterialTheme.typography.labelMedium,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.primary
                    )
                    IconButton(onClick = onPingSelected) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = "Ping node",
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                    contentDescription = "Switch node",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Spacer(Modifier.height(16.dp))

        // 4. Leaf-Scoped Live Throughput Strip (only collects telemetry when Dashboard is visible!)
        if (isConnected) {
            LeafLiveThroughputStrip(
                connectedSinceMs = status.connectedSinceMs,
                speedUnit = settings.speedUnit
            )
        }
    }
}

@Composable
private fun LeafLiveThroughputStrip(
    connectedSinceMs: Long,
    speedUnit: SpeedUnit
) {
    val telemetry by VpnStateHolder.telemetrySnapshot.collectAsStateWithLifecycle()
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(connectedSinceMs) {
        while (true) {
            nowMs = System.currentTimeMillis()
            delay(1000L)
        }
    }
    val durationStr = remember(connectedSinceMs, nowMs) {
        if (connectedSinceMs > 0L) {
            val sec = ((nowMs - connectedSinceMs) / 1000L).coerceAtLeast(0L)
            String.format("%02d:%02d:%02d", sec / 3600, (sec % 3600) / 60, sec % 60)
        } else {
            "00:00:00"
        }
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            ThroughputMetric(
                icon = Icons.Rounded.KeyboardArrowDown,
                tint = XrayEmerald,
                speed = SpeedMath.formatSpeed(telemetry.currentDownloadBps, speedUnit),
                total = SpeedMath.formatBytes(telemetry.totalDownloadBytes)
            )
            ThroughputMetric(
                icon = Icons.Rounded.KeyboardArrowUp,
                tint = MaterialTheme.colorScheme.primary,
                speed = SpeedMath.formatSpeed(telemetry.currentUploadBps, speedUnit),
                total = SpeedMath.formatBytes(telemetry.totalUploadBytes)
            )
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = durationStr,
                    style = MaterialTheme.typography.titleSmall,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "Session",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun ThroughputMetric(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    tint: Color,
    speed: String,
    total: String
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(imageVector = icon, contentDescription = null, tint = tint, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(4.dp))
        Column {
            Text(
                text = speed,
                style = MaterialTheme.typography.titleSmall,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = total,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
