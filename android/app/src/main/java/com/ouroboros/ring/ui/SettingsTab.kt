package com.ouroboros.ring.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.health.connect.client.PermissionController
import com.ouroboros.ring.BuildConfig
import com.ouroboros.ring.health.HcContract
import com.ouroboros.ring.health.HealthCardState
import com.ouroboros.ring.health.HealthConnectSource
import com.ouroboros.ring.health.HealthSyncPrefs
import com.ouroboros.ring.health.HealthSyncScheduler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ouroboros.ring.audio.SpeechOut
import com.ouroboros.ring.bigbrain.CaptureSyncWorker
import com.ouroboros.ring.bigbrain.DoorResult
import com.ouroboros.ring.bigbrain.DoorTool
import com.ouroboros.ring.bigbrain.McpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import com.ouroboros.ring.ble.RecordedBleSource
import com.ouroboros.ring.db.BaselineProfileEntity
import com.ouroboros.ring.db.RingDatabase
import com.ouroboros.ring.prefs.RingPreferences
import com.ouroboros.ring.readout.GemmaInference
import com.ouroboros.ring.readout.StatsCache
import com.ouroboros.ring.sync.Phase
import com.ouroboros.ring.sync.SyncStatus
import com.ouroboros.ring.sync.SyncService
import com.ouroboros.ring.sync.drainAll
import kotlinx.coroutines.launch

/**
 * Settings tab gathers everything that doesn't belong on Today: the
 * read-only profile, ring pairing, voice options, the honesty pages
 * about hardware capabilities, and a collapsible debug section.
 *
 * Per [[product-brief]] every dev-leaking string lives here. Non-active
 * users won't visit this tab often and that's fine.
 */
@Composable
fun SettingsTab(
    pairedMac: String?,
    pairedName: String?,
    onUnpair: () -> Unit,
    onPairRing: () -> Unit,
    onOpenProfile: () -> Unit,
) {
    val context = LocalContext.current
    val db = remember { RingDatabase.get(context) }
    val prefs = remember { RingPreferences(context) }
    val scope = rememberCoroutineScope()
    val speakWarnings by prefs.speakWarnings.collectAsState(initial = false)
    var profile by remember { mutableStateOf<BaselineProfileEntity?>(null) }
    var debugExpanded by remember { mutableStateOf(false) }
    var trace by remember { mutableStateOf("traces/realistic.jsonl") }
    var debugStatus by remember { mutableStateOf("") }
    var confirmStartOver by remember { mutableStateOf(false) }
    var startingOver by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        profile = db.baselineProfileDao().get()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Spacer(Modifier.height(16.dp))
        Text("Settings", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)

        // PROFILE -- compact summary, tap to drill down to the editor
        ElevatedCard(
            modifier = Modifier.fillMaxWidth().clickable(onClick = onOpenProfile),
        ) {
            Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "About you",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f),
                    )
                    Text("Edit", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                }
                Text(
                    profileSummary(profile),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (profile == null || isProfileMostlyEmpty(profile)) {
                    Text(
                        "Tap to fill in what's missing -- by voice or by typing.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }

        // BIG BRAIN: the door and the capture outbox
        BigBrainSection()

        // RING + SYNC (also on Health > Ring)
        RingCard(pairedMac = pairedMac, pairedName = pairedName, onUnpair = onUnpair, onPairRing = onPairRing)

        // HEALTH CONNECT
        HealthConnectSection()

        // VOICE
        val ttsState by SpeechOut.state.collectAsState()
        val ttsSpeaking by SpeechOut.speaking.collectAsState()
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Voice", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
                Text(
                    "Voice engine: ${ttsStateLabel(ttsState)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (ttsState is SpeechOut.State.Failed) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    onClick = { SpeechOut.speak("Hello. Can you hear me?") },
                    enabled = ttsState is SpeechOut.State.Ready,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (ttsSpeaking) "Speaking..." else "Test voice") }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Read warnings out loud", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "When the ring spots something different, the agent will speak it aloud.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = speakWarnings,
                        onCheckedChange = { scope.launch { prefs.setSpeakWarnings(it) } },
                    )
                }
            }
        }

        // ABOUT -- the honesty pages, inline
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("What this ring measures", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
                AboutLine("Heart rate", "Continuous and resting, from a green-LED PPG sensor on the inside of the ring.")
                AboutLine("Heart rate variability", "Beat-to-beat timing -- a rough proxy for how recovered or stressed your body is.")
                AboutLine("Blood oxygen (SpO2)", "Red and infrared LEDs estimate oxygen saturation. Best taken at rest.")
                AboutLine("Movement", "An accelerometer tracks steps and infers when you're sleeping, walking, or still.")
                AboutLine("Skin temperature", "On the R11 only. Useful as a delta from your own baseline, not as a fever check.")

                Spacer(Modifier.height(4.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                Spacer(Modifier.height(4.dp))

                Text("What it doesn't measure (and why)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
                AboutLine("Blood pressure", "There's no cuff. Any ring app that shows BP is guessing or making it up.")
                AboutLine("Blood sugar / glucose", "Requires a blood sample or an interstitial sensor. A ring physically can't measure this.")
                AboutLine("Body composition", "Bioimpedance from a single finger isn't body fat. It's marketing.")
                AboutLine("Uric acid, lipids, cholesterol", "Need a blood test. The ring can't see them.")

                Spacer(Modifier.height(4.dp))
                Text(
                    "If you see another app showing these from this same ring hardware, the numbers are firmware fiction. We don't store or display them.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // DEBUG -- collapsed by default
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Diagnostics",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { debugExpanded = !debugExpanded }) {
                        Text(if (debugExpanded) "Hide" else "Show")
                    }
                }
                if (debugExpanded) {
                    val modelLabel = GemmaInference.loadedLabel()
                        ?: if (GemmaInference.isAnyAvailable(context)) "ready, not loaded" else "not on disk"
                    Text("Model: $modelLabel", style = MaterialTheme.typography.bodySmall)
                    val modelDir = GemmaInference.modelFile(context).parentFile?.absolutePath ?: ""
                    Text(
                        "Model files belong in: $modelDir/",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        "Preferred: ${GemmaInference.MODEL_E4B_NAME}\nSmaller: ${GemmaInference.MODEL_E2B_NAME}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Spacer(Modifier.height(4.dp))
                    Text("Replay a recorded BLE trace:", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedTextField(
                        value = trace,
                        onValueChange = { trace = it },
                        label = { Text("Asset path") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                debugStatus = "Replaying $trace ..."
                                runCatching {
                                    val source = RecordedBleSource(context, trace)
                                    val firstMac = source.scan().firstOrNull() ?: error("trace has no MAC")
                                    drainAll(scope, db, source.connect(firstMac))
                                }
                                    .onSuccess { ins ->
                                        StatsCache.invalidate()
                                        SyncStatus.synced(ins.totalNew)
                                        debugStatus = "Replayed: ${ins.summary()}"
                                    }
                                    .onFailure { debugStatus = "Replay failed: ${it.message}" }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Replay trace") }
                    if (debugStatus.isNotEmpty()) {
                        Text(debugStatus, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }

                    Spacer(Modifier.height(8.dp))
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                    Spacer(Modifier.height(4.dp))

                    Text(
                        "Wipes the local database and your pairing/onboarding state. " +
                            "Keeps the on-device model files and the system voice engine in place.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedButton(
                        onClick = { confirmStartOver = true },
                        enabled = !startingOver,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(if (startingOver) "Starting over..." else "Start over (keep models)") }
                }
            }
        }

        Spacer(Modifier.height(8.dp))
    }

    if (confirmStartOver) {
        AlertDialog(
            onDismissRequest = { confirmStartOver = false },
            title = { Text("Start over?") },
            text = {
                Text(
                    "This deletes the local database (heart rate, sleep, voice journal, " +
                        "everything Alex Kim's demo seeded) and un-pairs the ring. " +
                        "The Gemma model file stays. The phone's voice engine stays. " +
                        "You'll land back at the pairing screen.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmStartOver = false
                    startingOver = true
                    scope.launch {
                        runCatching {
                            db.clearAllTables()
                            prefs.clearAll()
                            StatsCache.invalidate()
                            SyncService.stop(context)
                        }
                        startingOver = false
                    }
                }) { Text("Start over") }
            },
            dismissButton = {
                TextButton(onClick = { confirmStartOver = false }) { Text("Cancel") }
            },
        )
    }
}

/**
 * The ring's pairing and sync block. Shown in Settings and on the Health
 * tab's Ring section (plan bigbrain-app S5).
 */
@Composable
fun RingCard(
    pairedMac: String?,
    pairedName: String?,
    onUnpair: () -> Unit,
    onPairRing: () -> Unit,
) {
    val context = LocalContext.current
    val syncSnapshot by SyncStatus.state.collectAsState()
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Ring", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
            if (pairedMac == null) {
                Text(
                    "No ring paired.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(onClick = onPairRing, modifier = Modifier.fillMaxWidth()) { Text("Pair a ring") }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(pairedName ?: "Paired ring", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        Text(pairedMac, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    TextButton(onClick = onUnpair) { Text("Unpair", color = MaterialTheme.colorScheme.primary) }
                }
                Text(syncDetailLine(syncSnapshot), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedButton(
                    onClick = { SyncService.tick(context) },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = syncSnapshot.phase !is Phase.Syncing,
                ) { Text(if (syncSnapshot.phase is Phase.Syncing) "Syncing..." else "Sync now") }
            }
        }
    }
}

private fun profileSummary(p: BaselineProfileEntity?): String {
    if (p == null) return "Nothing recorded yet."
    val parts = mutableListOf<String>()
    p.age?.let { parts += "${it}y" }
    p.sex?.let { parts += it }
    p.height_cm?.let { parts += "${it} cm" }
    p.weight_kg?.let { parts += "%.0f kg".format(it) }
    val basics = parts.joinToString(" - ").ifBlank { "Basics not recorded yet." }
    val notes = listOf(p.conditions, p.goals).filter { !it.isNullOrBlank() }
    return if (notes.isEmpty()) basics else "$basics\n\n${notes.first()!!.take(200)}"
}

private fun isProfileMostlyEmpty(p: BaselineProfileEntity?): Boolean {
    if (p == null) return true
    val filled = listOfNotNull(p.age, p.height_cm, p.weight_kg).size
    return filled < 2
}

private fun ttsStateLabel(s: SpeechOut.State): String = when (s) {
    SpeechOut.State.Idle -> "not started"
    SpeechOut.State.Initializing -> "warming up..."
    SpeechOut.State.Ready -> "ready"
    is SpeechOut.State.Failed -> s.message
}

@Composable
private fun AboutLine(title: String, body: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
        Text(body, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun syncDetailLine(s: com.ouroboros.ring.sync.SyncSnapshot): String {
    val ago = s.lastSuccessMs?.let { agoLong(System.currentTimeMillis() - it) }
    return when (s.phase) {
        Phase.Idle -> ago?.let { "Last successful sync $it" } ?: "Waiting for first sync."
        Phase.Syncing -> "Syncing now..."
        is Phase.Ok -> "Last sync ${ago ?: "just now"}."
        is Phase.Failed -> "Last attempt failed. Retrying. ${ago?.let { "Last good $it" } ?: ""}"
    }
}

private fun agoLong(millis: Long): String {
    val s = millis / 1000
    return when {
        s < 60 -> "less than a minute ago"
        s < 3600 -> "${s / 60} minutes ago"
        s < 86400 -> "${s / 3600} hours ago"
        else -> "${s / 86400} days ago"
    }
}

/**
 * Health Connect reader: SDK status, permissions out of 12 (Grant only
 * while one is missing), backfill progress per type, records posted this
 * pass, last sync, last error, Sync now, and the intake URL and masked
 * token overrides.
 */
@Composable
private fun HealthConnectSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val hcPrefs = remember { HealthSyncPrefs(context) }
    val lastSuccess by hcPrefs.lastSuccessFlow.collectAsState(initial = null)
    val lastError by hcPrefs.lastErrorFlow.collectAsState(initial = null)
    val urlOverride by hcPrefs.urlOverride.collectAsState(initial = "")
    val tokenOverride by hcPrefs.tokenOverride.collectAsState(initial = "")
    val running by remember { HealthSyncScheduler.running(context) }.collectAsState(initial = false)
    val typeSync by hcPrefs.typeSyncFlow.collectAsState(initial = emptyMap())
    val lastPassPosted by hcPrefs.lastPassPostedFlow.collectAsState(initial = null)

    var refresh by remember { mutableStateOf(0) }
    var sdk by remember { mutableStateOf(HcContract.SDK_UNAVAILABLE) }
    var granted by remember { mutableStateOf<Set<String>>(emptySet()) }
    var bgAvailable by remember { mutableStateOf(false) }
    var histAvailable by remember { mutableStateOf(false) }
    var urlField by remember { mutableStateOf<String?>(null) }
    var tokenField by remember { mutableStateOf<String?>(null) }
    var saved by remember { mutableStateOf("") }

    LaunchedEffect(refresh) {
        val source = HealthConnectSource(context)
        sdk = source.sdkStatus()
        if (sdk == HcContract.SDK_AVAILABLE) {
            granted = runCatching { source.grantedPermissions() }.getOrDefault(emptySet())
            // Check feature availability before asking for background and history.
            bgAvailable = source.backgroundReadAvailable()
            histAvailable = source.historyReadAvailable()
        }
    }

    val launcher = rememberLauncherForActivityResult(
        PermissionController.createRequestPermissionResultContract(),
    ) { _ ->
        refresh++
        scope.launch { HealthSyncScheduler.syncNow(context) }
    }

    val grantView = HealthCardState.grantView(granted, bgAvailable, histAvailable)

    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Health Connect", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
            Text(
                when (sdk) {
                    HcContract.SDK_AVAILABLE -> "Health Connect: available"
                    HcContract.SDK_UPDATE_REQUIRED -> "Health Connect: needs an update"
                    else -> "Health Connect: not available on this phone"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(grantView.line, style = MaterialTheme.typography.bodyMedium)
            if (sdk == HcContract.SDK_AVAILABLE && grantView.showGrantButton) {
                OutlinedButton(
                    onClick = {
                        launcher.launch(HealthConnectSource.permissionsToRequest(bgAvailable, histAvailable))
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Grant permissions") }
            } else if (sdk == HcContract.SDK_UPDATE_REQUIRED) {
                OutlinedButton(
                    onClick = {
                        val uri = Uri.parse(
                            "market://details?id=${HealthConnectSource.PROVIDER_PACKAGE}&url=healthconnect%3A%2F%2Fonboarding",
                        )
                        runCatching {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW, uri).setPackage("com.android.vending")
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Update Health Connect") }
            }

            Text(
                lastSuccess?.let { "Last sync ${agoLong(System.currentTimeMillis() - it.toEpochMilli())}" }
                    ?: "No sync yet.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            lastError?.let {
                Text("Last error: $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            if (sdk == HcContract.SDK_AVAILABLE) {
                HealthCardState.postedLine(lastPassPosted, running)?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall)
                }
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    HealthCardState.progressLines(typeSync, granted).forEach { line ->
                        Text(
                            line,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            OutlinedButton(
                onClick = { scope.launch { HealthSyncScheduler.syncNow(context) } },
                enabled = !running,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (running) "Syncing..." else "Sync now") }

            Spacer(Modifier.height(4.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            Text(
                "Server. Leave blank to use the address and token built into this app.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = urlField ?: urlOverride,
                onValueChange = { urlField = it; saved = "" },
                label = { Text("Intake URL") },
                placeholder = { Text(BuildConfig.HC_INTAKE_URL.ifBlank { "http://host:port" }) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = tokenField ?: tokenOverride,
                onValueChange = { tokenField = it; saved = "" },
                label = { Text("Intake token") },
                placeholder = {
                    Text(if (BuildConfig.HC_INTAKE_TOKEN.isNotBlank()) "built-in token" else "not set")
                },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    saved,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = {
                    scope.launch {
                        urlField?.let { hcPrefs.setUrlOverride(it) }
                        tokenField?.let { hcPrefs.setTokenOverride(it) }
                        urlField = null
                        tokenField = null
                        saved = "Saved."
                    }
                }) { Text("Save") }
            }
        }
    }
}

/** What the BIG BRAIN card shows about the capture outbox, read off the main thread. */
private data class OutboxView(
    val total: Int = 0,
    val waiting: Int = 0,
    val unconfirmed: Int = 0,
    val rejected: Int = 0,
    val oldestMin: Long? = null,
    val lastPass: String? = null,
    val error: String? = null,
)

/**
 * The door and the capture outbox (plan bigbrain-app S5): the door URL and
 * whether a door token is built into this APK (never the token), the outbox
 * count and its oldest age, the last pass and its error line, a Sync now
 * button and a Test door button that calls door_whoami.
 */
@Composable
private fun BigBrainSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { CaptureSyncWorker.store(context) }
    var view by remember { mutableStateOf(OutboxView()) }
    var doorLine by remember { mutableStateOf("") }
    var testing by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        while (true) {
            view = withContext(Dispatchers.IO) {
                val s = store.summary()
                val st = store.syncStatus()
                OutboxView(
                    total = s.total,
                    waiting = s.waiting,
                    unconfirmed = s.unconfirmed,
                    rejected = store.rejected().size,
                    oldestMin = s.oldestAge?.toMinutes(),
                    lastPass = st.lastPassAt,
                    error = st.error,
                )
            }
            delay(5_000)
        }
    }

    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("BIG BRAIN", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
            Text(
                "Door: " + BuildConfig.DOOR_URL.ifBlank { "not set in this build" },
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                if (BuildConfig.DOOR_TOKEN.isNotBlank()) "Door token: built in" else "Door token: not built in",
                style = MaterialTheme.typography.bodySmall,
                color = if (BuildConfig.DOOR_TOKEN.isNotBlank()) MaterialTheme.colorScheme.onSurfaceVariant
                    else MaterialTheme.colorScheme.error,
            )
            // Which recognizer hears the mic (capture/RecognizerPolicy): the user sees when it is not on-device.
            val speechLine = remember {
                com.ouroboros.ring.capture.RecognizerPolicy.statusLine(
                    com.ouroboros.ring.journal.SpeechIn.onDeviceAvailable(context))
            }
            Text(speechLine, style = MaterialTheme.typography.bodySmall)
            Text(
                when {
                    view.total == 0 -> "Outbox: empty"
                    else -> "Outbox: ${view.total} op(s), ${view.waiting} waiting" +
                        (view.oldestMin?.let { ", oldest $it min" } ?: "") +
                        (if (view.unconfirmed > 0) ", ${view.unconfirmed} unconfirmed" else "")
                },
                style = MaterialTheme.typography.bodySmall,
            )
            if (view.rejected > 0) {
                Text("Refused by the server: ${view.rejected}", style = MaterialTheme.typography.bodySmall)
            }
            Text(
                view.lastPass?.let { "Last pass $it" } ?: "No pass yet.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            view.error?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            OutlinedButton(
                onClick = { CaptureSyncWorker.enqueue(context) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Sync now") }
            OutlinedButton(
                onClick = {
                    testing = true
                    doorLine = "Asking the door..."
                    scope.launch {
                        val r = CaptureSyncWorker.door()
                            .call(DoorTool.WHOAMI, JsonObject(emptyMap()), McpClient.SESSION_SETTINGS)
                        doorLine = doorTestLine(r)
                        testing = false
                    }
                },
                enabled = !testing,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (testing) "Testing..." else "Test door") }
            if (doorLine.isNotEmpty()) {
                Text(doorLine, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

private fun doorTestLine(r: DoorResult): String = when (r) {
    is DoorResult.Ok -> "Door answered: " + r.structured.toString().take(200)
    is DoorResult.ToolError -> "Door refused: ${r.words.take(200)}"
    DoorResult.Unauthorized -> "The door refused this phone (401)."
    is DoorResult.NotSent -> "Could not reach the door: ${r.reason}"
    is DoorResult.Unconfirmed -> "No answer from the door: ${r.reason}"
    is DoorResult.NotConfigured -> "Not set up: ${r.reason}"
}
