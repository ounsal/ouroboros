package com.ouroboros.ring.floor

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ouroboros.ring.capture.CaptureController
import com.ouroboros.ring.capture.ScreenVoices
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId

/**
 * The Floor tab (plan bigbrain-app, S7; J6): the cards floor_list gave, in
 * the door's order, each with its title, label, plain next line and band
 * color, one button per offered action, and a note field only for hold and
 * reject. Pull to refresh; `from <time>` when the list is the cached one.
 * A tap on a card selects it, so `approve` or `hold, waiting on the lawyer`
 * said on this tab acts on that card (FloorScreenVoice). Logic lives in
 * FloorRepo, FloorResolve and FloorModels; this file only draws.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FloorScreen() {
    val context = LocalContext.current
    val repo = remember { FloorRepo.get(context) }
    val capture = remember { CaptureController.get(context) }
    val scope = rememberCoroutineScope()

    var view by remember { mutableStateOf(FloorView(emptyList(), null, fromCache = true)) }
    var refreshing by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf<String?>(null) }
    var outcome by remember { mutableStateOf<Pair<String, PressOutcome>?>(null) }
    var noteFor by remember { mutableStateOf<Pair<String, FloorButton>?>(null) }
    var noteText by remember { mutableStateOf("") }

    fun refresh() {
        if (refreshing) return
        scope.launch {
            refreshing = true
            view = withContext(Dispatchers.IO) { repo.refresh() }
            refreshing = false
        }
    }

    fun select(card: FloorCard?) {
        selected = card?.key
        repo.selectedKey = card?.key
        capture.selectedFloorItem = card?.title
        capture.selectedFloorKey = card?.key
    }

    fun press(card: FloorCard, b: FloorButton, note: String?) {
        if (busy != null) return
        scope.launch {
            busy = b.target + "/" + b.action
            val o = withContext(Dispatchers.IO) { repo.press(b.action, b.target, note) }
            outcome = card.key to o
            o.view?.let { view = it }
            if (o.state != PressState.ASK) { noteFor = null; noteText = "" }
            busy = null
        }
    }

    fun retry(card: FloorCard, opId: String) {
        if (busy != null) return
        scope.launch {
            busy = opId
            val o = withContext(Dispatchers.IO) { repo.retry(opId) }
            outcome = card.key to o
            o.view?.let { view = it }
            busy = null
        }
    }

    LaunchedEffect(Unit) {
        view = withContext(Dispatchers.IO) { repo.cached() }
        refresh()
    }
    // A press (tap or voice) that leaves the outbox settled on Floor: read the list again.
    LaunchedEffect(Unit) {
        var seen = withContext(Dispatchers.IO) { repo.pressIds() }
        while (true) {
            delay(5_000)
            val now = withContext(Dispatchers.IO) { repo.pressIds() }
            if ((seen - now).isNotEmpty()) refresh()
            seen = now
        }
    }
    // The Floor screen handler: Floor verbs said on this tab, against the selected card.
    DisposableEffect(Unit) {
        val handler = FloorScreenVoice(items = { repo.items() }, selected = { repo.selectedItem() })
        capture.screens.register(ScreenVoices.FLOOR, handler)
        onDispose {
            capture.screens.unregister(ScreenVoices.FLOOR, handler)
            repo.selectedKey = null
            capture.selectedFloorItem = null
            capture.selectedFloorKey = null
        }
    }

    PullToRefreshBox(
        isRefreshing = refreshing,
        onRefresh = { refresh() },
        modifier = Modifier.fillMaxSize(),
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 160.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                Header(view, refreshing, onRefresh = { refresh() })
            }
            if (view.items.isEmpty()) {
                item {
                    Text(
                        if (view.loaded) "Nothing on Floor needs you." else "Floor has not loaded on this phone yet. Pull down to load it.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(view.cards, key = { it.key }) { card ->
                FloorCardView(
                    card = card,
                    selected = card.key == selected,
                    busy = busy,
                    outcome = outcome?.takeIf { it.first == card.key }?.second,
                    noteButton = noteFor?.takeIf { it.first == card.key }?.second,
                    noteText = noteText,
                    onNoteText = { noteText = it },
                    onSelect = { select(if (selected == card.key) null else card) },
                    onButton = { b ->
                        if (b.needsNote) { noteFor = card.key to b; noteText = "" }
                        else press(card, b, null)
                    },
                    onSendNote = { b -> press(card, b, noteText) },
                    onCancelNote = { noteFor = null; noteText = "" },
                    onRetry = { opId -> retry(card, opId) },
                )
            }
        }
    }
}

@Composable
private fun Header(view: FloorView, refreshing: Boolean, onRefresh: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Floor", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onRefresh, enabled = !refreshing) { Text(if (refreshing) "Loading" else "Refresh") }
        }
        val from = if (view.fromCache) FloorModels.fromLine(view.fetchedAt, Instant.now(), ZoneId.systemDefault()) else null
        val line = listOfNotNull(from, view.problem).joinToString(" - ")
        if (line.isNotEmpty()) {
            Text(line, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(
            "Tap a card to select it, then say approve, or hold and why.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun FloorCardView(
    card: FloorCard,
    selected: Boolean,
    busy: String?,
    outcome: PressOutcome?,
    noteButton: FloorButton?,
    noteText: String,
    onNoteText: (String) -> Unit,
    onSelect: () -> Unit,
    onButton: (FloorButton) -> Unit,
    onSendNote: (FloorButton) -> Unit,
    onCancelNote: () -> Unit,
    onRetry: (String) -> Unit,
) {
    val tone = toneColor(card.tone)
    Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onSelect),
        shape = RoundedCornerShape(14.dp),
        border = if (selected) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Row(Modifier.height(IntrinsicSize.Min)) {
            // The band as color: a stripe down the card's left edge.
            Box(Modifier.width(5.dp).fillMaxHeight().background(tone))
            Column(
                modifier = Modifier.fillMaxWidth().padding(start = 10.dp, end = 14.dp, top = 12.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(card.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    card.band?.let { band ->
                        Surface(color = tone.copy(alpha = 0.16f), shape = RoundedCornerShape(8.dp)) {
                            Text(band, color = tone, style = MaterialTheme.typography.labelMedium,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp))
                        }
                    }
                    card.label?.let {
                        Text(it, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                card.next?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                if (card.buttons.isNotEmpty()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        card.buttons.forEach { b ->
                            val inFlight = busy == b.target + "/" + b.action
                            OutlinedButton(onClick = { onButton(b) }, enabled = busy == null) {
                                Text(if (inFlight) "Sending" else b.label)
                            }
                        }
                    }
                }
                if (noteButton != null) {
                    OutlinedTextField(
                        value = noteText,
                        onValueChange = onNoteText,
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Why (${noteButton.label})") },
                        singleLine = false,
                        minLines = 1,
                        maxLines = 4,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { onSendNote(noteButton) }, enabled = busy == null && noteText.isNotBlank()) {
                            Text(noteButton.label)
                        }
                        TextButton(onClick = onCancelNote) { Text("Cancel") }
                    }
                }
                if (outcome != null) {
                    val color = when (outcome.state) {
                        PressState.REFUSED, PressState.STOPPED -> MaterialTheme.colorScheme.error
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    Text(outcome.line, style = MaterialTheme.typography.bodySmall, color = color)
                    val opId = outcome.opId
                    if (outcome.state == PressState.UNCONFIRMED && opId != null) {
                        TextButton(onClick = { onRetry(opId) }, enabled = busy == null) { Text("Retry") }
                    }
                }
            }
        }
    }
}

@Composable
private fun toneColor(tone: BandTone): Color = when (tone) {
    BandTone.NEEDS_YOU -> MaterialTheme.colorScheme.primary
    BandTone.RUNNING -> MaterialTheme.colorScheme.secondary
    BandTone.STUCK -> MaterialTheme.colorScheme.error
    BandTone.PAUSED -> MaterialTheme.colorScheme.outline
    BandTone.NONE -> MaterialTheme.colorScheme.outlineVariant
}
