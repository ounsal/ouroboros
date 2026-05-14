package com.ouroboros.ring.wellbeing

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * Single soft circle whose radius is driven by [scale] (0..1). The script
 * runner feeds the current orb scale on each tick; the orb just renders.
 *
 * Compose's animate*AsState is intentionally NOT used here -- the script's
 * linear interpolation is already the source of truth, and double-easing
 * makes the orb drift out of sync with the TTS cues.
 */
@Composable
fun Orb(
    scale: Float,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier.size(220.dp)) {
        val maxR = size.minDimension / 2f
        val r = maxR * scale.coerceIn(0.05f, 1f)
        val center = Offset(size.width / 2f, size.height / 2f)
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(color.copy(alpha = 0.35f), Color.Transparent),
                center = center,
                radius = r * 1.4f,
            ),
            radius = r * 1.4f,
            center = center,
        )
        drawCircle(color = color, radius = r, center = center)
    }
}
