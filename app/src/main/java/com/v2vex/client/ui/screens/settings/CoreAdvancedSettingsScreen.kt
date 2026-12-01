package com.v2vex.client.ui.screens.settings

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.Composable

@Composable
fun CoreAdvancedSettingsScreen(
    onBack: () -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {
    SettingsSubScreenScaffold(
        title = "Core & Advanced",
        subtitle = "Engine preference, GeoData, Fragment, Mux, Multi-Hop, and Balancer",
        onBack = onBack,
        content = content
    )
}
