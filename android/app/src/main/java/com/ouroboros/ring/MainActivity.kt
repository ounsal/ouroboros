package com.ouroboros.ring

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.ouroboros.ring.audio.SpeechOut
import com.ouroboros.ring.bigbrain.CaptureSyncWorker
import com.ouroboros.ring.bigbrain.CaptureTab
import com.ouroboros.ring.bigbrain.CardRow
import com.ouroboros.ring.bigbrain.FloorTab
import com.ouroboros.ring.bigbrain.MicLine
import com.ouroboros.ring.bigbrain.RouteCardView
import com.ouroboros.ring.bigbrain.Screen
import com.ouroboros.ring.bigbrain.cardRows
import com.ouroboros.ring.capture.CaptureController
import com.ouroboros.ring.capture.CaptureEvent
import com.ouroboros.ring.capture.MicState
import com.ouroboros.ring.route.CardState
import com.ouroboros.ring.demo.DemoSeed
import com.ouroboros.ring.floor.FloorRepo
import com.ouroboros.ring.floor.FloorResolve
import com.ouroboros.ring.health.HealthSyncScheduler
import com.ouroboros.ring.journal.JournalScreen
import com.ouroboros.ring.journal.OnboardingScreen
import com.ouroboros.ring.prefs.RingPreferences
import com.ouroboros.ring.readout.GemmaInference
import com.ouroboros.ring.sync.SyncService
import com.ouroboros.ring.ui.AppTab
import com.ouroboros.ring.ui.HealthSection
import com.ouroboros.ring.ui.HealthTab
import com.ouroboros.ring.ui.PairingScreen
import com.ouroboros.ring.ui.ProfileScreen
import com.ouroboros.ring.ui.SettingsTab
import com.ouroboros.ring.ui.TabIcon
import com.ouroboros.ring.ui.theme.OuroborosTheme
import com.ouroboros.ring.wellbeing.ExerciseScreen
import com.ouroboros.ring.wellbeing.ExerciseScript
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Eager TTS init so the first Speak tap is instant. Engine lives
        // for process lifetime; shutdown only on Activity destroy.
        SpeechOut.init(applicationContext)
        // Health Connect reader: hourly unique periodic work (KEEP, so
        // repeat launches leave the schedule alone).
        HealthSyncScheduler.ensureScheduled(applicationContext)
        // BIG BRAIN capture outbox: one pass now plus the 15-minute backstop.
        CaptureSyncWorker.ensureScheduled(applicationContext)
        setContent {
            OuroborosTheme {
                AppRoot()
            }
        }
    }

    override fun onDestroy() {
        if (isFinishing) SpeechOut.shutdown()
        super.onDestroy()
    }
}

/**
 * Routing root.
 *
 * Order of gates:
 *   1. Active full-screen overlays (exercise, voice journal) -- always win.
 *   2. Onboarding -- first launch only.
 *   3. Pairing -- if no MAC stored, unless he chose "Continue without a
 *      ring" (then the main scaffold opens unpaired, Settings reachable).
 *   4. Main scaffold with bottom NavigationBar (Capture / Floor / Health / Settings);
 *      Health holds Today, Train, Patterns and Ring. The voice journal stays
 *      reachable from Health > Today. One floating mic on every tab (the
 *      app's CaptureController); on every tab but Capture the newest route
 *      card shows as a sheet above the bar.
 *
 * The continuous SyncService starts on first composition once we have a
 * paired ring. Eager Gemma model load also kicks here so the readout is
 * warm by the time the user looks for it.
 */
@Composable
fun AppRoot() {
    val context = LocalContext.current
    val prefs = remember { RingPreferences(context) }
    val scope = rememberCoroutineScope()
    val pairedMac by prefs.pairedMac.collectAsState(initial = null)
    val pairedName by prefs.pairedName.collectAsState(initial = null)
    val onboarded by prefs.onboarded.collectAsState(initial = false)
    val withoutRing by prefs.withoutRing.collectAsState(initial = false)
    // The open tab survives rotation, leaving the app and the overlays below (he was sent back to
    // Today on every rotation, 2026-12-13). Kept above every early return so its slot never moves.
    // Capture is the start tab of the BIG BRAIN app; the Health section is held here too.
    var selectedTab by rememberSaveable { mutableStateOf(AppTab.Capture) }
    var healthSection by rememberSaveable { mutableStateOf(HealthSection.Today) }

    // The one mic: it records which screen was in view, and a set waiting on the confirm card opens Train.
    val capture = remember { CaptureController.get(context) }
    // Floor actions said on any tab resolve against the cached floor_list.
    remember {
        val floor = FloorRepo.get(context)
        // The card selected when he spoke travels in the payload (item_key); the resolver never reads the
        // selection of the moment, so a correction never substitutes it (round 3, finding 1).
        capture.filer.floorResolver = FloorResolve(items = { floor.items() })
    }
    LaunchedEffect(Unit) { capture.restore() }
    LaunchedEffect(selectedTab, healthSection) {
        capture.screen = Screen(selectedTab.wire, if (selectedTab == AppTab.Health) healthSection.wire else null)
    }
    LaunchedEffect(Unit) {
        capture.events.collect { e ->
            if (e is CaptureEvent.OpenSetCard) {
                selectedTab = AppTab.Health
                healthSection = HealthSection.Train
            }
        }
    }

    // Tiny gate so the pairing/onboarding screens don't flash for returning
    // users while DataStore is loading on first composition.
    var loaded by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { kotlinx.coroutines.delay(80); loaded = true }
    if (!loaded) return

    var activeExercise by remember { mutableStateOf<ExerciseScript?>(null) }
    var activeJournal by remember { mutableStateOf(false) }
    var activeProfile by remember { mutableStateOf(false) }
    val current = activeExercise

    // Start the continuous sync service as soon as a ring is paired.
    // Skip for the demo MAC -- the synthetic ring has nothing to sync,
    // and on Android 16 a connected-device FGS without BLUETOOTH_CONNECT
    // runtime-granted will crash with SecurityException.
    LaunchedEffect(pairedMac) {
        if (pairedMac != null && pairedMac != DemoSeed.DEMO_MAC) {
            SyncService.start(context)
        }
    }
    // Eager-load Gemma in the background so first readout tap is near-instant.
    LaunchedEffect(Unit) {
        if (GemmaInference.isAnyAvailable(context)) {
            runCatching { GemmaInference.get(context) }
        }
    }

    val mac = pairedMac
    when {
        current != null -> ExerciseScreen(script = current, onExit = { activeExercise = null })
        activeJournal -> JournalScreen(onExit = { activeJournal = false })
        activeProfile -> ProfileScreen(onExit = { activeProfile = false })
        !onboarded -> OnboardingScreen(onComplete = { scope.launch { prefs.setOnboarded(true) } })
        mac == null && !withoutRing -> Scaffold(modifier = Modifier.fillMaxSize()) { padding ->
            PairingScreen(
                modifier = Modifier.padding(padding),
                onPair = { newMac, newName -> scope.launch { prefs.setPaired(newMac, newName) } },
                onContinueWithoutRing = { scope.launch { prefs.setWithoutRing(true) } },
            )
        }
        else -> MainScaffold(
            pairedMac = mac,
            pairedName = pairedName,
            onUnpair = { scope.launch { prefs.clearPaired() } },
            onPairRing = { scope.launch { prefs.setWithoutRing(false) } },
            onStartExercise = { activeExercise = it },
            onStartJournal = { activeJournal = true },
            onOpenProfile = { activeProfile = true },
            selectedTab = selectedTab,
            onSelectTab = { selectedTab = it },
            healthSection = healthSection,
            onSelectHealthSection = { healthSection = it },
        )
    }
}

@Composable
private fun MainScaffold(
    pairedMac: String?,
    pairedName: String?,
    onUnpair: () -> Unit,
    onPairRing: () -> Unit,
    onStartExercise: (ExerciseScript) -> Unit,
    onStartJournal: () -> Unit,
    onOpenProfile: () -> Unit,
    selectedTab: AppTab,
    onSelectTab: (AppTab) -> Unit,
    healthSection: HealthSection,
    onSelectHealthSection: (HealthSection) -> Unit,
) {
    val openSetCard = {
        onSelectTab(AppTab.Health)
        onSelectHealthSection(HealthSection.Train)
    }
    val onTrain = selectedTab == AppTab.Health && healthSection == HealthSection.Train

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        // The Train tab's own voice button sits at the bottom; the floating mic rises above it there.
        floatingActionButton = { MicFab(Modifier.padding(bottom = if (onTrain) 64.dp else 0.dp)) },
        bottomBar = {
            NavigationBar {
                AppTab.entries.forEach { tab ->
                    val selected = tab == selectedTab
                    NavigationBarItem(
                        selected = selected,
                        onClick = { onSelectTab(tab) },
                        icon = { TabIcon(tab, selected) },
                        label = { Text(tab.label) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = MaterialTheme.colorScheme.primary,
                            selectedTextColor = MaterialTheme.colorScheme.primary,
                            indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                            unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        ),
                    )
                }
            }
        },
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            when (selectedTab) {
                AppTab.Capture -> CaptureTab(onOpenSetCard = openSetCard)
                AppTab.Floor -> FloorTab()
                AppTab.Health -> HealthTab(
                    section = healthSection,
                    onSelectSection = onSelectHealthSection,
                    pairedMac = pairedMac,
                    pairedName = pairedName,
                    onUnpair = onUnpair,
                    onPairRing = onPairRing,
                    onStartJournal = onStartJournal,
                    onStartExercise = onStartExercise,
                )
                AppTab.Settings -> SettingsTab(
                    pairedMac = pairedMac,
                    pairedName = pairedName,
                    onUnpair = onUnpair,
                    onPairRing = onPairRing,
                    onOpenProfile = onOpenProfile,
                )
            }
            if (selectedTab != AppTab.Capture) {
                NewestCardSheet(
                    onOpenSetCard = openSetCard,
                    modifier = Modifier.align(Alignment.BottomCenter)
                        .padding(start = 12.dp, end = 12.dp, bottom = if (onTrain) 140.dp else 80.dp),
                )
            }
        }
    }
}

/**
 * The floating mic (plan bigbrain-app, D10): tap for a short utterance (tap
 * again to stop), hold for a dictation. It asks for the microphone once.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MicFab(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val capture = remember { CaptureController.get(context) }
    val mic by capture.state.collectAsState()
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) pending?.invoke()
        pending = null
    }
    fun withMic(action: () -> Unit) {
        val ok = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (ok) action() else { pending = action; launcher.launch(Manifest.permission.RECORD_AUDIO) }
    }
    val live = mic is MicState.Listening || mic is MicState.Dictating
    Surface(
        shape = CircleShape,
        color = if (live) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
        shadowElevation = 6.dp,
        modifier = modifier.size(64.dp).combinedClickable(
            onClick = { if (capture.listening) capture.stop() else withMic { capture.tap() } },
            onLongClick = { withMic { capture.longPress() } },
            onClickLabel = "Speak",
            onLongClickLabel = "Dictate",
        ),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                painter = painterResource(R.drawable.ic_tab_capture),
                contentDescription = if (live) "Stop" else "Speak",
                tint = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.size(28.dp),
            )
        }
    }
}

/**
 * The newest route card as a sheet over tabs other than Capture, while it
 * still needs him (countdown, tap, ask, retry, failure) or for a few
 * seconds after it filed. Composing it marks the record shown.
 */
@Composable
private fun NewestCardSheet(onOpenSetCard: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val capture = remember { CaptureController.get(context) }
    val version by capture.version.collectAsState()
    val mic by capture.state.collectAsState()
    var row by remember { mutableStateOf<CardRow?>(null) }
    val hidden = remember { mutableStateListOf<String>() }
    LaunchedEffect(version) {
        row = withContext(Dispatchers.IO) { cardRows(capture, 1).firstOrNull() }
    }
    val r = row
    Column(modifier.fillMaxWidth()) {
        if (mic !is MicState.Idle) MicLine(mic, onClear = { capture.clearLine() })
        if (r != null && r.view.utteranceId !in hidden && worthShowing(r)) {
            RouteCardView(r, capture, onOpenSetCard, onDismiss = { hidden += r.view.utteranceId })
        }
    }
}

private fun worthShowing(r: CardRow): Boolean {
    val s = r.view.state
    if (s == CardState.Auto || s == CardState.NeedsTap || s == CardState.Ask || s == CardState.Unconfirmed ||
        s == CardState.Failed || s == CardState.Heard || s == CardState.Filing) return true
    val at = runCatching { java.time.OffsetDateTime.parse(r.view.record.at).toInstant() }.getOrNull() ?: return false
    return java.time.Duration.between(at, java.time.Instant.now()).seconds < 30
}
