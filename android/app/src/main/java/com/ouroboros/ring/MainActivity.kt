package com.ouroboros.ring

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.ouroboros.ring.ble.BleSource
import com.ouroboros.ring.ble.HistoryType
import com.ouroboros.ring.ble.RecordedBleSource
import com.ouroboros.ring.ble.SensorRecord
import com.ouroboros.ring.db.HeartRateEntity
import com.ouroboros.ring.db.RingDatabase
import com.ouroboros.ring.ui.theme.OuroborosTheme
import kotlinx.coroutines.launch

/**
 * Slice 1 minimal UI: a "Sync from trace" button that pulls heart_rate
 * records from a [RecordedBleSource], persists them to Room, and shows the
 * latest reading + count.
 *
 * The real-ring path (RealBleSource + Kable) lands next; this screen wires
 * the recorded path end-to-end first.
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            OuroborosTheme {
                Scaffold(modifier = Modifier.fillMaxSize()) { padding ->
                    LastReadingScreen(modifier = Modifier.padding(padding))
                }
            }
        }
    }
}

@Composable
fun LastReadingScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val db = remember { RingDatabase.get(context) }
    val scope = rememberCoroutineScope()
    val source: BleSource = remember { RecordedBleSource(context) }

    val latest by db.heartRateDao().observeLatest().collectAsState(initial = null)
    var status by remember { mutableStateOf("Idle.") }
    var count by remember { mutableIntStateOf(0) }

    LaunchedEffect(Unit) {
        count = db.heartRateDao().count()
    }

    Column(
        modifier = modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.Start,
    ) {
        Text("Ouroboros", style = MaterialTheme.typography.headlineMedium)
        Text("Slice 1 -- recorded BLE source", style = MaterialTheme.typography.bodyMedium)

        Text(
            text = latest?.let {
                "Latest HR: ${it.heart_rate} bpm at ts=${it.timestamp} (mac=${it.mac_address})"
            } ?: "No readings yet.",
            style = MaterialTheme.typography.titleMedium,
        )
        Text("Rows in DB: $count", style = MaterialTheme.typography.bodyMedium)
        Text("Status: $status", style = MaterialTheme.typography.bodyMedium)

        Button(onClick = {
            scope.launch {
                status = "Connecting..."
                val mac = source.scan().firstOrNull()
                if (mac == null) {
                    status = "No MAC in trace."
                    return@launch
                }
                val session = source.connect(mac)
                val rows = mutableListOf<HeartRateEntity>()
                val job = scope.launch {
                    session.records().collect { rec ->
                        if (rec is SensorRecord.HeartRate) {
                            rows.add(
                                HeartRateEntity(
                                    mac_address = rec.macAddress,
                                    timestamp = rec.timestamp.toEpochMilliseconds(),
                                    heart_rate = rec.heartRate,
                                    mode = rec.mode,
                                )
                            )
                        }
                    }
                }
                session.pullHistory(HistoryType.HEART_RATE)
                session.close()
                job.join()   // wait for the consumer to drain the channel

                val inserted = db.heartRateDao().insertAll(rows)
                count = db.heartRateDao().count()
                status = "Pulled ${rows.size} rows; inserted ${inserted.count { it != -1L }} new."
            }
        }) {
            Text("Sync from recorded trace")
        }
    }
}
