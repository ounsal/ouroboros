package com.ouroboros.ring.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ouroboros.ring.db.JournalEntryEntity
import com.ouroboros.ring.db.RingDatabase

/**
 * The Talk tab is the user's main input modality. Per [[product-brief]]
 * the voice journal is the awareness loop -- typing is a poor fit for the
 * audience, so we make speaking the default action.
 *
 * Today this surface is two things: a big "Start talking" button (opens
 * JournalScreen as overlay) and the last few raw transcripts so the user
 * can see what they've shared. Inline edit / re-parse is the next item
 * on Slice 7's list (see PLAN.md).
 */
@Composable
fun TalkTab(onStartJournal: () -> Unit) {
    val context = LocalContext.current
    val db = remember { RingDatabase.get(context) }
    var recent by remember { mutableStateOf<List<JournalEntryEntity>>(emptyList()) }

    LaunchedEffect(Unit) {
        recent = db.journalEntryDao().recent(limit = 10)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Spacer(Modifier.height(16.dp))

        Text(
            "Talk to your ring",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            "Anything you say stays on this device. The agent will use it to make tomorrow's update more useful.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                FilledTonalButton(onClick = onStartJournal, modifier = Modifier.fillMaxWidth()) {
                    Text("Start talking")
                }
                Text(
                    "Tip: pauses are fine -- the recording keeps going until you tap Stop.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        if (recent.isNotEmpty()) {
            Text(
                "Recent",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Medium,
            )
            recent.forEach { e ->
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            relativeWhen(e.created_at),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            e.raw_transcript.ifBlank { "(empty)" },
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))
    }
}

private fun relativeWhen(ms: Long): String {
    val ago = System.currentTimeMillis() - ms
    val s = ago / 1000
    return when {
        s < 60 -> "just now"
        s < 3600 -> "${s / 60} min ago"
        s < 86400 -> "${s / 3600} hours ago"
        s < 7 * 86400 -> "${s / 86400} days ago"
        else -> "a while ago"
    }
}
