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
 * Top-level tabs in the bottom NavigationBar. Order is meaningful:
 * Today is the front door, Talk is the user's main input modality,
 * Patterns is opt-in for the curious, Settings hides everything dev-y
 * plus the honesty pages.
 *
 * Per [[product-brief]]: minimum surface, plain language, awareness > metrics.
 */
enum class AppTab(val label: String) {
    Today("Today"),
    Train("Train"),
    Talk("Talk"),
    Patterns("Patterns"),
    Settings("Settings"),
}

/**
 * Tab icon. We reuse the Ouroboros mark for Today; the other tabs use
 * Material symbols as a vector path stub (kept inline so we don't pull in
 * material-icons-extended).
 */
@Composable
fun TabIcon(tab: AppTab, selected: Boolean) {
    val tint = if (selected) MaterialTheme.colorScheme.primary
        else MaterialTheme.colorScheme.onSurfaceVariant
    when (tab) {
        AppTab.Today -> Image(
            painter = painterResource(R.drawable.ic_ouroboros),
            contentDescription = tab.label,
            modifier = Modifier.size(22.dp),
            colorFilter = ColorFilter.tint(tint),
        )
        AppTab.Train -> Icon(
            painter = painterResource(R.drawable.ic_tab_train),
            contentDescription = tab.label,
            tint = tint,
            modifier = Modifier.size(22.dp),
        )
        AppTab.Talk -> Icon(
            painter = painterResource(R.drawable.ic_tab_talk),
            contentDescription = tab.label,
            tint = tint,
            modifier = Modifier.size(22.dp),
        )
        AppTab.Patterns -> Icon(
            painter = painterResource(R.drawable.ic_tab_patterns),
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
