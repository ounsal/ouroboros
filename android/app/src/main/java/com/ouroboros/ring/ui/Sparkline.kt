package com.ouroboros.ring.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Minimal inline trend line. Draws [values] across the available width,
 * normalised to its own min/max so even a small range like 56..68 bpm
 * uses the full vertical space. Use it next to a hero stat -- not as a
 * standalone chart.
 *
 * Visual: a smooth single-stroke line with a thin "now" dot at the end so
 * the eye lands on the most-recent value.
 */
@Composable
fun Sparkline(
    values: List<Float>,
    modifier: Modifier = Modifier,
    color: Color,
    strokeDp: Dp = 1.6.dp,
    height: Dp = 28.dp,
) {
    Canvas(modifier = modifier.fillMaxWidth().height(height)) {
        if (values.size < 2) return@Canvas
        val mn = values.min()
        val mx = values.max()
        val range = (mx - mn).coerceAtLeast(1f)
        val sx = size.width / (values.size - 1)
        val pad = 2.dp.toPx()
        val usable = size.height - 2 * pad

        val path = Path()
        var lastPx = Offset(0f, 0f)
        values.forEachIndexed { i, v ->
            val x = i * sx
            val y = pad + (1f - (v - mn) / range) * usable
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            lastPx = Offset(x, y)
        }
        drawPath(
            path = path,
            color = color,
            style = Stroke(width = strokeDp.toPx(), cap = StrokeCap.Round),
        )
        // "Now" dot.
        drawCircle(color = color, radius = 2.6.dp.toPx(), center = lastPx)
    }
}
