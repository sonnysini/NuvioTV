package com.nuvio.tv.ui.screens.settings

// Fork feature (sonnysini): switch for the LAN diagnostics API (core/forkapi/ForkApi.kt).

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.tv.core.forkapi.ForkApi

@Composable
internal fun ForkApiRow() {
    val on by ForkApi.enabled.collectAsStateWithLifecycle()
    val where = "${ForkApi.lanAddress() ?: "?"}:${ForkApi.PORT}"
    SettingsToggleRow(
        title = "API diagnostica (LAN)",
        subtitle = if (on) "Attiva su $where · token ${ForkApi.token()}" else "Spenta",
        checked = on,
        onToggle = { ForkApi.setEnabled(!on) }
    )
}
