package com.ouroboros.ring.bigbrain

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ouroboros.ring.capture.CaptureController
import com.ouroboros.ring.route.CardState
import com.ouroboros.ring.route.CardView
import com.ouroboros.ring.route.ProjectShortlist
import com.ouroboros.ring.route.RouteCard
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.time.Instant

/**
 * A card, the projects its chips offer first (the shortlist of its
 * transcript) and every active project the GPU served ("More projects").
 */
data class CardRow(val view: CardView, val projects: List<ProjectEntry>, val allProjects: List<ProjectEntry> = projects)

/**
 * One route card (plan bigbrain-app, J2): what was heard, where it goes,
 * the countdown with Undo for an auto route, the tap to file, the ask line,
 * Re-route chips, Retry for an unconfirmed door call, and a dictation's
 * server state and request ids. When it composes with its final route (not
 * the "Working out where this goes" placeholder) in a slot that may arm
 * ([canArm]: the newest card's fixed slot, or the sheet over other tabs),
 * the record's shown turns true; an auto route's undo window starts only
 * then (review round 1, finding 7). A history card never arms by itself: an
 * auto route there that was never seen waits for his tap.
 */
@Composable
fun RouteCardView(
    row: CardRow,
    controller: CaptureController,
    onOpenSetCard: () -> Unit,
    modifier: Modifier = Modifier,
    onDismiss: (() -> Unit)? = null,
    canArm: Boolean = true,
) {
    val card = row.view
    val scope = rememberCoroutineScope()
    val uid = card.utteranceId
    val routed = card.state != CardState.Heard
    LaunchedEffect(uid, routed, canArm) { if (routed && canArm) controller.markShown(uid) }

    // The countdown ticks from the controller's deadline; the record does not change while it runs.
    var now by remember { mutableStateOf(Instant.now()) }
    LaunchedEffect(uid, card.state) {
        while (card.state == CardState.Auto) {
            now = Instant.now()
            delay(250)
        }
    }
    var rerouting by remember(uid) { mutableStateOf(false) }
    var projectFor by remember(uid) { mutableStateOf<String?>(null) }
    var allProjects by remember(uid) { mutableStateOf(false) }

    ElevatedCard(modifier = modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "\"" + card.record.transcript.text.ifBlank { "(no words)" } + "\"",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
                if (onDismiss != null) TextButton(onClick = onDismiss) { Text("Hide") }
            }
            card.destination?.takeIf { card.state != CardState.Ask }?.let { d ->
                Text(
                    destinationLabel(d) + (card.projectId?.let { p -> " - " + projectName(p, row.projects) } ?: ""),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                summary(d, card.record.final?.payload ?: card.record.route.output?.payload)?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            when (card.state) {
                CardState.Heard -> Text("Working out where this goes...", style = MaterialTheme.typography.bodySmall)
                CardState.Auto -> {
                    val deadline = controller.deadline(uid)
                    if (deadline == null && !canArm) {
                        // Never seen in the newest slot: nothing files until he looks at it here.
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Not filed yet.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                            Button(onClick = { scope.launch { controller.markShown(uid) } }) { Text("File it") }
                            OutlinedButton(onClick = { scope.launch { controller.undo(uid) } }) { Text("Drop") }
                        }
                    } else {
                        val left = RouteCard.secondsLeft(now, deadline) ?: card.secondsLeft ?: 0
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Filing in ${left}s", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                            Button(onClick = { scope.launch { controller.undo(uid) } }) { Text("Undo") }
                        }
                    }
                }
                CardState.NeedsTap -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (card.onSetCard) {
                        // That set's own card, never a card another set shares (round 3, finding 3).
                        Button(onClick = { scope.launch { controller.showSetCard(uid) }; onOpenSetCard() }) { Text("Open set card") }
                    } else {
                        Button(onClick = { scope.launch { controller.confirm(uid) } }) { Text("File it") }
                    }
                    OutlinedButton(onClick = { scope.launch { controller.undo(uid) } }) { Text("Drop") }
                }
                CardState.Ask -> {
                    Text(card.askLine ?: RouteCard.askLine(card.record), style = MaterialTheme.typography.bodyMedium)
                    if (card.unrouted && projectFor == null) {
                        // Routing failed (finding 3): the chips below re-route it, or Drop.
                        OutlinedButton(onClick = { scope.launch { controller.drop(uid) } }) { Text("Drop") }
                    }
                    if (card.noWords && projectFor == null) {
                        // Sound but no words (finding 5): the clip waits for his Send or Drop.
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { projectFor = Destination.PROJECT_DICTATION }) { Text("Send to GPU") }
                            OutlinedButton(onClick = { scope.launch { controller.drop(uid) } }) { Text("Drop") }
                        }
                    }
                }
                CardState.Filing -> Text("Filing...", style = MaterialTheme.typography.bodySmall)
                CardState.Landed -> Text(
                    when (card.record.filed.state) {
                        FiledState.SENT -> "Sent to the GPU" + (card.dictationState?.let { " ($it)" } ?: "")
                        FiledState.WAITING -> "Waiting for the second agent"
                        else -> "Filed"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                CardState.Unconfirmed -> Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Sent, but no answer came back. It may have landed.",
                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    Button(onClick = { scope.launch { controller.retry(uid) } }) { Text("Retry") }
                    TextButton(onClick = { scope.launch { controller.undo(uid) } }) { Text("Undo") }
                }
                CardState.Failed -> Text(
                    "Not filed: " + (card.record.filed.error ?: "refused"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                CardState.Undone -> Text(
                    if (card.note == CaptureController.MAY_HAVE_LANDED || card.record.filed.error == CaptureController.MAY_HAVE_LANDED)
                        "Undone. The first filing may have landed." else "Undone. Nothing was sent.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            card.note?.takeIf { card.state != CardState.Undone }?.let {
                Text(it.replaceFirstChar { c -> c.uppercaseChar() } + ".", style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error)
            }
            if (card.firstItemStays) {
                Text("The first item had already gone; it stays there.", style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (card.requestIds.isNotEmpty()) {
                Text("Feature requests: " + card.requestIds.joinToString(", "), style = MaterialTheme.typography.labelSmall)
            } else if (card.record.kind == UtteranceKind.DICTATION && card.dictationState != null && card.state != CardState.Landed) {
                Text("GPU: " + card.dictationState, style = MaterialTheme.typography.labelSmall)
            }

            if (card.canReroute) {
                if (card.noWords && projectFor == null) {
                    // Send to GPU or Drop above; no destination chips for a clip with no words.
                } else if (!rerouting && card.state != CardState.Ask) {
                    // An Ask card shows its chips at once; other cards behind Re-route.
                    TextButton(onClick = { rerouting = true }) { Text("Re-route") }
                } else {
                    val pick = projectFor
                    if (pick == null) {
                        // A project note keeps its Project note chip: the same kind to another project (round 3, finding 5).
                        ChipRow(RouteCard.rerouteChoices(card.destination, card.state, card.record.audio != null)
                            .map { it to destinationLabel(it) }) { d ->
                            if (d == Destination.PROJECT_NOTE || d == Destination.PROJECT_DICTATION) projectFor = d
                            else scope.launch { act(controller, card, d, null); rerouting = false }
                        }
                    } else {
                        Text("Which project?", style = MaterialTheme.typography.labelMedium)
                        val onPick: (String) -> Unit = { p ->
                            scope.launch {
                                if (card.noWords) controller.sendToGpu(uid, p) else act(controller, card, pick, p)
                                projectFor = null; rerouting = false; allProjects = false
                            }
                        }
                        val more = ProjectShortlist.more(row.allProjects, row.projects)
                        ChipRow(row.projects.map { it.projectId to it.name.ifBlank { it.projectId } } +
                            (if (more.isNotEmpty()) listOf(MORE_PROJECTS to "More projects") else emptyList())) { p ->
                            if (p == MORE_PROJECTS) allProjects = true else onPick(p)
                        }
                        if (allProjects) {
                            // The whole active list the GPU served, in a full-screen scrolling picker with a
                            // filter, so the newest card's fixed slot reaches every project (review round 2, finding 5).
                            ProjectPicker(row.allProjects, onPick = onPick, onDismiss = { allProjects = false })
                        }
                        if (row.projects.isEmpty() && more.isEmpty()) Text("No projects yet; they arrive with the next sync.",
                            style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }
}

/**
 * Every active project, full screen (review round 2, finding 5): a filter
 * field he types into and a scrolling list (LazyColumn) of
 * ProjectShortlist.filter, so a registry of a hundred projects is reachable
 * from any card, the newest card's fixed slot included.
 */
@Composable
fun ProjectPicker(all: List<ProjectEntry>, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    var query by remember { mutableStateOf("") }
    val shown = remember(all, query) { ProjectShortlist.filter(all, query) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Which project?", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    TextButton(onClick = onDismiss) { Text("Close") }
                }
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("Type to filter") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("${shown.size} of ${all.distinctBy { it.projectId }.size} projects",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                    items(shown, key = { it.projectId }) { p ->
                        TextButton(onClick = { onPick(p.projectId) }, modifier = Modifier.fillMaxWidth()) {
                            Text(p.name.ifBlank { p.projectId }, modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            }
        }
    }
}

private suspend fun act(controller: CaptureController, card: CardView, destination: String, projectId: String?) {
    if (card.state == CardState.Ask) controller.answer(card.utteranceId, destination, projectId)
    else controller.reroute(card.utteranceId, destination, projectId)
}

@Composable
private fun ChipRow(items: List<Pair<String, String>>, onPick: (String) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        items.forEach { (key, label) -> AssistChip(onClick = { onPick(key) }, label = { Text(label) }) }
    }
}

/** The chip key of the "More projects" entry (never a project id: it has a space). */
private const val MORE_PROJECTS = "more projects"

fun destinationLabel(d: String): String = when (d) {
    Destination.HEALTH_SET -> "Health: set"
    Destination.HEALTH_DAY -> "Health: day item"
    Destination.HEALTH_NOTE -> "Health note"
    Destination.TASK -> "Task"
    Destination.PROJECT_NOTE -> "Project note"
    Destination.PROJECT_DICTATION -> "Dictation"
    Destination.FLOOR_ACTION -> "Floor"
    else -> "Not sure"
}

private fun projectName(id: String, projects: List<ProjectEntry>): String =
    projects.firstOrNull { it.projectId == id }?.name?.ifBlank { null } ?: id

private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.contentOrNull?.ifBlank { null }

/** One plain line of what will be filed. */
private fun summary(destination: String, p: JsonObject?): String? {
    p ?: return null
    return when (destination) {
        Destination.HEALTH_SET -> listOfNotNull(
            p.str("exercise"),
            p.str("sets")?.let { "$it sets" },
            p.str("load_value")?.let { it + " " + (p.str("unit") ?: "") },
            p.str("reps")?.let { "x $it" },
            p.str("distance_m")?.let { "$it m" },
            p.str("rir")?.let { "$it left" } ?: "RIR missing",
        ).joinToString(", ")
        Destination.HEALTH_DAY -> listOfNotNull(p.str("item"), p.str("kind")).joinToString(" ")
        Destination.TASK -> listOfNotNull(p.str("title"), p.str("due")?.let { "due $it" }).joinToString(", ")
        Destination.HEALTH_NOTE, Destination.PROJECT_NOTE -> p.str("text")
        Destination.FLOOR_ACTION -> listOfNotNull(p.str("action"), p.str("item_words"), p.str("note")).joinToString(" - ")
        else -> null
    }?.ifBlank { null }
}
