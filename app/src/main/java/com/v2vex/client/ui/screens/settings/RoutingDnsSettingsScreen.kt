package com.v2vex.client.ui.screens.settings

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.Composable

@Composable
fun RoutingDnsSettingsScreen(
    onBack: () -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {
    SettingsSubScreenScaffold(
        title = "Routing & DNS",
        subtitle = "Routing presets, custom rules, QUIC guard, and encrypted DNS",
        onBack = onBack,
        content = content
    )
}
