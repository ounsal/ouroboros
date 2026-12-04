package com.ouroboros.ring.health

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ouroboros.ring.ui.theme.OuroborosTheme

/**
 * Health Connect privacy rationale. Shown by the Health Connect
 * permission screen (ACTION_SHOW_PERMISSIONS_RATIONALE on Android 13 and
 * lower, VIEW_PERMISSION_USAGE alias on 14 and higher).
 */
class HealthRationaleActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            OuroborosTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier
                            .safeDrawingPadding()
                            .verticalScroll(rememberScrollState())
                            .padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Text(
                            "How Ouroboros uses Health Connect",
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(RATIONALE, style = MaterialTheme.typography.bodyMedium)
                        TextButton(onClick = { finish() }) { Text("Close") }
                    }
                }
            }
        }
    }

    private companion object {
        const val RATIONALE =
            "Ouroboros only reads from Health Connect. It never writes, edits or deletes anything there.\n\n" +
                "It reads steps, distance, exercise sessions, sleep, heart rate, resting heart rate, " +
                "heart rate variability, blood oxygen, weight and body fat.\n\n" +
                "About once an hour, and in the background, it sends a copy of those records to your own " +
                "home server over your private Tailscale network. Nothing goes to any other company or service.\n\n" +
                "Past data access lets it copy your history once, so your server has the full record.\n\n" +
                "You can remove any of these permissions at any time in Health Connect. " +
                "Ouroboros then stops reading that data and tells your server what is missing."
    }
}
