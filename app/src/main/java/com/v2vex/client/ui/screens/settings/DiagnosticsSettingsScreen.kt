package com.v2vex.client.ui.screens.settings

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.Composable

@Composable
fun DiagnosticsSettingsScreen(
    onBack: () -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {
    SettingsSubScreenScaffold(
        title = "Diagnostics & Backup",
        subtitle = "Real-time logs, .txt report export, backup/restore, and credits",
        onBack = onBack,
        content = content
    )
}
