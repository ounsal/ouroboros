package com.ouroboros.ring.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import com.ouroboros.ring.R
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ouroboros.ring.ble.DiscoveredRing
import com.ouroboros.ring.ble.RealBleSource
import com.ouroboros.ring.ble.rememberBlePermissionState
import com.ouroboros.ring.demo.DemoSeed
import kotlinx.coroutines.launch

/**
 * First-launch pairing screen. Scans for YuCheng-protocol rings and lets
 * the user pick one. Manual MAC entry is always present as a fallback
 * (the emulator can't BLE-scan; some Androids hide the advertised name).
 *
 * Pairing is sticky: once [onPair] is called the app stores the MAC in
 * DataStore and won't show this screen again until the user explicitly
 * unpairs from the home screen.
 */
@Composable
fun PairingScreen(
    onPair: (mac: String, name: String?) -> Unit,
    onContinueWithoutRing: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val perms = rememberBlePermissionState()

    var scanning by remember { mutableStateOf(false) }
    var found by remember { mutableStateOf<List<DiscoveredRing>>(emptyList()) }
    var status by remember { mutableStateOf("Tap Scan to look for nearby rings.") }
    var manualMac by remember { mutableStateOf("") }
    var seeding by remember { mutableStateOf(false) }

    suspend fun doScan() {
        scanning = true
        status = "Scanning (6s)..."
        val rings = runCatching { RealBleSource(context).scanForRings(timeoutMillis = 6_000) }
            .getOrElse { emptyList() }
        found = rings
        scanning = false
        status = when {
            rings.isEmpty() -> "No rings found. Wake the ring (tap or move it), or enter the MAC manually below."
            rings.size == 1 -> "Found 1 ring. Tap to pair."
            else -> "Found ${rings.size} rings. Tap to pair."
        }
    }

    // Auto-fire one scan once perms are granted so first-launch is one tap, not two.
    LaunchedEffect(perms.granted) {
        if (perms.granted && found.isEmpty() && !scanning) doScan()
    }

    Column(
        modifier = modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Spacer(Modifier.height(8.dp))

        Row(verticalAlignment = Alignment.CenterVertically) {
            Image(
                painter = painterResource(R.drawable.ic_ouroboros),
                contentDescription = null,
                modifier = Modifier.size(36.dp),
                colorFilter = ColorFilter.tint(MaterialTheme.colorScheme.primary),
            )
            Spacer(Modifier.width(12.dp))
            Column {
                Text("Ouroboros", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
                Text("Pair your ring to get started.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        // No ring: open the app as is (no fake pairing, no sample data).
        // Kept at the top so it is on screen however long the list grows.
        TextButton(onClick = onContinueWithoutRing) {
            Text("Continue without a ring (Health Connect and settings)")
        }

        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Nearby rings", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    if (scanning) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    }
                }
                Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

                if (found.isNotEmpty()) {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = PaddingValues(vertical = 4.dp),
                    ) {
                        items(found, key = { it.mac }) { ring ->
                            RingRow(ring = ring, onTap = { onPair(ring.mac, ring.name) })
                        }
                    }
                }

                Button(
                    onClick = {
                        if (!perms.granted) { perms.request(); status = "Grant BLE permissions, then tap Scan."; return@Button }
                        scope.launch { doScan() }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !scanning,
                ) { Text(if (scanning) "Scanning..." else "Scan for rings") }
            }
        }

        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Or pair by MAC", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    "Useful when the ring is asleep, or for emulator testing.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = manualMac,
                    onValueChange = { manualMac = it.uppercase().trim() },
                    label = { Text("XX:XX:XX:XX:XX:XX") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    enabled = manualMac.length == 17,
                    onClick = { onPair(manualMac, null) },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Pair this MAC") }
            }
        }

        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Don't have a ring?", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    "Try the app with a sample two-week history. Nothing leaves your phone.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    enabled = !seeding,
                    onClick = {
                        seeding = true
                        scope.launch {
                            runCatching { DemoSeed.seed(context) }
                                .onFailure { status = "Demo seed failed: ${it.message}" }
                                .onSuccess { onPair(DemoSeed.DEMO_MAC, DemoSeed.DEMO_NAME) }
                            seeding = false
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (seeding) "Loading demo..." else "Try with demo data") }
            }
        }
    }
}

@Composable
private fun RingRow(ring: DiscoveredRing, onTap: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClick = onTap),
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(modifier = Modifier.size(10.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary))
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(ring.name ?: "Unknown ring", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                Text(ring.mac, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            ring.rssi?.let {
                Text("${it} dBm", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
