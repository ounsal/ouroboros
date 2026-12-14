package com.ouroboros.ring.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.ouroboros.ring.train.TrainTab
import com.ouroboros.ring.wellbeing.ExerciseScript

/**
 * The Health module (plan bigbrain-app J1): the Ouroboros tabs behind one
 * inner row, Today, Train, Patterns and Ring. Ring shows the same pairing
 * and sync block as Settings. The selected section is held by the caller
 * (rememberSaveable in AppRoot) so it survives rotation and tab switches.
 */
@Composable
fun HealthTab(
    section: HealthSection,
    onSelectSection: (HealthSection) -> Unit,
    pairedMac: String?,
    pairedName: String?,
    onUnpair: () -> Unit,
    onPairRing: () -> Unit,
    onStartJournal: () -> Unit,
    onStartExercise: (ExerciseScript) -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        PrimaryTabRow(selectedTabIndex = section.ordinal) {
            HealthSection.entries.forEach { s ->
                Tab(
                    selected = s == section,
                    onClick = { onSelectSection(s) },
                    text = { Text(s.label) },
                )
            }
        }
        Box(modifier = Modifier.fillMaxSize()) {
            when (section) {
                HealthSection.Today -> TodayTab(onStartJournal = onStartJournal, onStartExercise = onStartExercise)
                HealthSection.Train -> TrainTab()
                HealthSection.Patterns -> PatternsTab()
                HealthSection.Ring -> Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Spacer(Modifier.height(16.dp))
                    Box(modifier = Modifier.fillMaxWidth()) {
                        RingCard(pairedMac = pairedMac, pairedName = pairedName, onUnpair = onUnpair, onPairRing = onPairRing)
                    }
                }
            }
        }
    }
}
