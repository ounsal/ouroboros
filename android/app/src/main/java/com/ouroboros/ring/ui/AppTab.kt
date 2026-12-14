package com.ouroboros.ring.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.ouroboros.ring.R

/**
 * Top-level tabs of the BIG BRAIN app (plan bigbrain-app, J1). Capture is
 * the front door and the start tab; Floor is the owner's dashboard; Health
 * is the Ouroboros module (Today, Train, Patterns, Ring); Settings keeps
 * everything dev-y plus the door and outbox state. [wire] is the
 * phone-utterance/1 `screen.tab` value.
 */
enum class AppTab(val label: String, val wire: String) {
    Capture("Capture", "capture"),
    Floor("Floor", "floor"),
    Health("Health", "health"),
    Settings("Settings", "settings"),
}

/** The inner row of the Health tab. [wire] is the record's `screen.detail` value. */
enum class HealthSection(val label: String, val wire: String) {
    Today("Today", "today"),
    Train("Train", "train"),
    Patterns("Patterns", "patterns"),
    Ring("Ring", "ring"),
}

/**
 * Tab icon. Health keeps the Ouroboros mark; the other tabs use Material
 * symbols as vector paths (kept inline so we don't pull in
 * material-icons-extended).
 */
@Composable
fun TabIcon(tab: AppTab, selected: Boolean) {
    val tint = if (selected) MaterialTheme.colorScheme.primary
        else MaterialTheme.colorScheme.onSurfaceVariant
    when (tab) {
        AppTab.Health -> Image(
            painter = painterResource(R.drawable.ic_ouroboros),
            contentDescription = tab.label,
            modifier = Modifier.size(22.dp),
            colorFilter = ColorFilter.tint(tint),
        )
        AppTab.Capture -> Icon(
            painter = painterResource(R.drawable.ic_tab_capture),
            contentDescription = tab.label,
            tint = tint,
            modifier = Modifier.size(22.dp),
        )
        AppTab.Floor -> Icon(
            painter = painterResource(R.drawable.ic_tab_floor),
            contentDescription = tab.label,
            tint = tint,
            modifier = Modifier.size(22.dp),
        )
        AppTab.Settings -> Icon(
            painter = painterResource(R.drawable.ic_tab_settings),
            contentDescription = tab.label,
            tint = tint,
            modifier = Modifier.size(22.dp),
        )
    }
}
