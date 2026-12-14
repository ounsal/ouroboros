package com.ouroboros.ring.bigbrain

import androidx.compose.runtime.Composable
import com.ouroboros.ring.floor.FloorScreen

/**
 * The Floor tab: the cards read through the door's floor_list and pressed
 * through floor_act (floor/FloorTab.kt). This entry point stays so
 * MainActivity has one name for the tab.
 */
@Composable
fun FloorTab() {
    FloorScreen()
}
