package com.ouroboros.ring

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.ouroboros.ring.audio.SpeechOut
import com.ouroboros.ring.demo.DemoSeed
import com.ouroboros.ring.health.HealthSyncScheduler
import com.ouroboros.ring.journal.JournalScreen
import com.ouroboros.ring.journal.OnboardingScreen
import com.ouroboros.ring.prefs.RingPreferences
import com.ouroboros.ring.readout.GemmaInference
import com.ouroboros.ring.sync.SyncService
import com.ouroboros.ring.train.TrainTab
import com.ouroboros.ring.ui.AppTab
import com.ouroboros.ring.ui.PairingScreen
import com.ouroboros.ring.ui.PatternsTab
import com.ouroboros.ring.ui.ProfileScreen
import com.ouroboros.ring.ui.SettingsTab
import com.ouroboros.ring.ui.TabIcon
import com.ouroboros.ring.ui.TalkTab
import com.ouroboros.ring.ui.TodayTab
import com.ouroboros.ring.ui.theme.OuroborosTheme
import com.ouroboros.ring.wellbeing.ExerciseScreen
import com.ouroboros.ring.wellbeing.ExerciseScript
import kotlinx.coroutines.launch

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
 *   4. Main scaffold with bottom NavigationBar (Today / Talk / Patterns / Settings).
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
    var selectedTab by rememberSaveable { mutableStateOf(AppTab.Today) }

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
) {

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        bottomBar = {
            NavigationBar {
                AppTab.values().forEach { tab ->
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
        androidx.compose.foundation.layout.Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            when (selectedTab) {
                AppTab.Today -> TodayTab(
                    onStartJournal = onStartJournal,
                    onStartExercise = onStartExercise,
                )
                AppTab.Train -> TrainTab()
                AppTab.Talk -> TalkTab(onStartJournal = onStartJournal)
                AppTab.Patterns -> PatternsTab()
                AppTab.Settings -> SettingsTab(
                    pairedMac = pairedMac,
                    pairedName = pairedName,
                    onUnpair = onUnpair,
                    onPairRing = onPairRing,
                    onOpenProfile = onOpenProfile,
                )
            }
        }
    }
}
