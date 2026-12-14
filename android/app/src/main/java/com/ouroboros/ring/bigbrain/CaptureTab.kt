package com.ouroboros.ring.bigbrain

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ouroboros.ring.capture.CaptureController
import com.ouroboros.ring.capture.MicState
import com.ouroboros.ring.route.ProjectShortlist
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.Duration
import java.time.Instant

/**
 * The Capture tab, the app's start tab (plan bigbrain-app, J2 and J5): the
 * mic state, the newest route cards with what was heard, where each went,
 * the countdown with Undo, Re-route chips and the ask line, the outbox line
 * when the oldest waiting op is over 2 minutes old, and each dictation's
 * server state and request ids. The floating mic is MainActivity's. Open
 * dictations are polled every 60 seconds while this tab is in view.
 *
 * The newest card sits in a fixed slot above the history list, so it is in
 * view whatever the list's scroll; only that slot arms an auto route's undo
 * window. The history scrolls back to its top when a new utterance starts
 * (review round 1, finding 7).
 */
@Composable
fun CaptureTab(onOpenSetCard: () -> Unit) {
    val context = LocalContext.current
    val controller = remember { CaptureController.get(context) }
    val store = controller.store
    val version by controller.version.collectAsState()
    val mic by controller.state.collectAsState()
    var line by remember { mutableStateOf<String?>(null) }
    var rows by remember { mutableStateOf<List<CardRow>>(emptyList()) }
    var tick by remember { mutableStateOf(0) }

    LaunchedEffect(version, tick) {
        withContext(Dispatchers.IO) {
            line = store.waitingLine()
            rows = cardRows(controller, RECENT)
        }
    }
    // The pass and the worker write records through their own store; look again every few seconds.
    LaunchedEffect(Unit) {
        while (true) {
            delay(5_000)
            controller.reconcile()
            tick++
        }
    }
    LaunchedEffect(Unit) {
        while (true) {
            if (withContext(Dispatchers.IO) { store.openDictations().isNotEmpty() }) CaptureSyncWorker.enqueue(context)
            delay(60_000)
        }
    }

    val history = rememberLazyListState()
    val live = mic is MicState.Listening || mic is MicState.Dictating
    LaunchedEffect(live) { if (live) history.animateScrollToItem(0) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Spacer(Modifier.height(16.dp))
        Text("Capture", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
        MicLine(mic, onClear = { controller.clearLine() })
        line?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        if (rows.isEmpty()) {
            Text(
                "Tap the mic and say it: a set, a task, a note for a project. Hold the mic for a dictation.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // The newest card: a fixed slot, always in view, and the only one here that arms a window.
        rows.firstOrNull()?.let { newest -> key(newest.view.utteranceId) { RouteCardView(newest, controller, onOpenSetCard) } }
        LazyColumn(
            state = history,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(bottom = 88.dp),
        ) {
            items(rows.drop(1), key = { it.view.utteranceId }) { r ->
                RouteCardView(r, controller, onOpenSetCard, canArm = false)
            }
        }
    }
}

/** What the mic is doing, in one line (shared with the floating mic's sheet). */
@Composable
fun MicLine(mic: MicState, onClear: () -> Unit) {
    when (mic) {
        MicState.Idle -> Unit
        is MicState.Listening -> StateCard("Listening" + (mic.heard.takeIf { it.isNotBlank() }?.let { ": \"$it\"" } ?: "..."))
        is MicState.Dictating -> {
            var now by remember { mutableStateOf(Instant.now()) }
            LaunchedEffect(mic.since) { while (true) { now = Instant.now(); delay(1_000) } }
            val s = Duration.between(mic.since, now).seconds.coerceAtLeast(0)
            StateCard("Dictating %d:%02d. Tap the mic to stop.".format(s / 60, s % 60) +
                (mic.heard.takeIf { it.isNotBlank() }?.let { "\n\"$it\"" } ?: ""))
        }
        MicState.Routing -> StateCard("Working out where it goes...")
        is MicState.Line -> Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
            Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(mic.text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                TextButton(onClick = onClear) { Text("OK") }
            }
        }
    }
}

@Composable
private fun StateCard(text: String) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
        Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.fillMaxWidth().padding(12.dp))
    }
}

/** The newest cards with their project chips; call off the main thread. */
fun cardRows(controller: CaptureController, limit: Int): List<CardRow> {
    val projects = controller.store.config().projects
    val recent = CaptureController.recentProjects(controller.store)
    return controller.cards(limit).map { v ->
        CardRow(v, ProjectShortlist.build(v.record.transcript.text, projects, recent), projects)
    }
}

private const val RECENT = 20
