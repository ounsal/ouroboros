package com.ouroboros.ring.train

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The offline fallback for a demo video: a two-pose stick figure on a
 * Canvas, chosen by the exercise's figure key. The renderer is a port of
 * the rotation log page's figure code (forward kinematics plus two-bone
 * IK, facing right, coordinates relative to the hip, y down); squat,
 * lunge, hinge and dead bug reuse that page's poses.
 */
object Figures {
    // Segment lengths from the rotation log.
    private const val T = 26f
    private const val UA = 14f
    private const val FA = 13f
    private const val TH = 21f
    private const val SH = 20f
    const val HEAD = 5f
    private const val FOOT = 5f
    private const val RAD = (PI / 180.0).toFloat()

    /**
     * One pose. Feet [f1]/[f2] and hands [h1]/[h2] are IK targets relative
     * to the hip; without one, [l1]/[l2] (thigh, shin) and [a1]/[a2] (upper
     * arm, forearm) are angles from straight down. [t] is the torso angle.
     */
    data class Pose(
        val t: Float = 0f,
        val f1: Offset? = null, val f2: Offset? = null,
        val l1: Pair<Float, Float>? = null, val l2: Pair<Float, Float>? = null,
        val h1: Offset? = null, val h2: Offset? = null,
        val a1: Pair<Float, Float>? = null, val a2: Pair<Float, Float>? = null,
        val kb1: Float = -1f, val kb2: Float = -1f,
        val eb1: Float = 1f, val eb2: Float = 1f,
        val ff1: Float = 90f, val ff2: Float = 90f,
        val hd: Float = 0f,
        /** Floor line in pose coordinates when it is not under the lowest point. */
        val floor: Float? = null,
        /** Props: bar, db, bench, seat, box, cable_low, cable_high, pad. */
        val props: List<String> = emptyList(),
    )

    data class Solved(
        val hip: Offset, val sh: Offset, val head: Offset,
        val k1: Offset, val a1: Offset, val k2: Offset, val a2: Offset,
        val e1: Offset, val hand1: Offset, val e2: Offset, val hand2: Offset,
        val toe1: Offset, val toe2: Offset,
    ) {
        fun points() = listOf(hip, sh, head, k1, a1, k2, a2, e1, hand1, e2, hand2, toe1, toe2)
    }

    private fun dirDown(deg: Float, len: Float) = Offset(sin(deg * RAD) * len, cos(deg * RAD) * len)

    private fun ik(b: Offset, tg: Offset, l1: Float, l2: Float, bend: Float): Pair<Offset, Offset> {
        val dx = tg.x - b.x
        val dy = tg.y - b.y
        val d = sqrt(dx * dx + dy * dy)
        val dc = min(max(d, abs(l1 - l2) + 0.05f), l1 + l2 - 0.05f)
        val phi = atan2(dy, dx)
        val c = ((l1 * l1 + dc * dc - l2 * l2) / (2 * l1 * dc)).coerceIn(-1f, 1f)
        val ang = phi + bend * acos(c)
        return Offset(b.x + cos(ang) * l1, b.y + sin(ang) * l1) to Offset(b.x + cos(phi) * dc, b.y + sin(phi) * dc)
    }

    fun solve(p: Pose): Solved {
        val t = p.t * RAD
        val hip = Offset(0f, 0f)
        val sh = Offset(sin(t) * T, -cos(t) * T)
        val hd = (p.t + p.hd) * RAD
        val head = Offset(sh.x + sin(hd) * (HEAD + 4), sh.y - cos(hd) * (HEAD + 4))
        fun leg(f: Offset?, l: Pair<Float, Float>?, b: Float): Pair<Offset, Offset> {
            if (f != null) return ik(hip, f, TH, SH, b)
            val (a, s) = l ?: (0f to 0f)
            val k = dirDown(a, TH)
            return k to (k + dirDown(s, SH))
        }
        fun arm(h: Offset?, a: Pair<Float, Float>?, b: Float): Pair<Offset, Offset> {
            if (h != null) return ik(sh, h, UA, FA, b)
            val (u, f) = a ?: (0f to 0f)
            val e = sh + dirDown(u, UA)
            return e to (e + dirDown(f, FA))
        }
        val (k1, an1) = leg(p.f1, p.l1, p.kb1)
        val (k2, an2) = leg(p.f2, p.l2, p.kb2)
        val (e1, h1) = arm(p.h1, p.a1, p.eb1)
        val (e2, h2) = arm(p.h2, p.a2, p.eb2)
        return Solved(hip, sh, head, k1, an1, k2, an2, e1, h1, e2, h2,
            an1 + dirDown(p.ff1, FOOT), an2 + dirDown(p.ff2, FOOT))
    }

    fun lerp(a: Pose, b: Pose, f: Float): Pose {
        fun o(x: Offset?, y: Offset?) = if (x != null && y != null) x + (y - x) * f else if (f < 0.5f) x else y
        fun p(x: Pair<Float, Float>?, y: Pair<Float, Float>?) =
            if (x != null && y != null) (x.first + (y.first - x.first) * f) to (x.second + (y.second - x.second) * f)
            else if (f < 0.5f) x else y
        fun n(x: Float, y: Float) = x + (y - x) * f
        return Pose(
            t = n(a.t, b.t), f1 = o(a.f1, b.f1), f2 = o(a.f2, b.f2), l1 = p(a.l1, b.l1), l2 = p(a.l2, b.l2),
            h1 = o(a.h1, b.h1), h2 = o(a.h2, b.h2), a1 = p(a.a1, b.a1), a2 = p(a.a2, b.a2),
            kb1 = if (f < 0.5f) a.kb1 else b.kb1, kb2 = if (f < 0.5f) a.kb2 else b.kb2,
            eb1 = if (f < 0.5f) a.eb1 else b.eb1, eb2 = if (f < 0.5f) a.eb2 else b.eb2,
            ff1 = n(a.ff1, b.ff1), ff2 = n(a.ff2, b.ff2), hd = n(a.hd, b.hd),
            floor = if (a.floor != null && b.floor != null) n(a.floor, b.floor) else a.floor ?: b.floor,
            props = if (f < 0.5f) a.props else b.props,
        )
    }

    private fun o(x: Float, y: Float) = Offset(x, y)
    private val ST = Pose(t = 0f, f1 = o(0f, 41f), f2 = o(-4f, 41f), a1 = 4f to 4f, a2 = -4f to -4f)
    private val SEATED = Pose(l1 = 90f to 0f, l2 = 92f to 2f, floor = 21f, props = listOf("seat"))
    private val HANG = o(3f, 0f)

    /** Two poses per figure key. */
    val POSES: Map<String, List<Pose>> = mapOf(
        "squat" to listOf(
            ST.copy(a1 = null, a2 = null, h1 = o(10f, -10f), h2 = o(9f, -10f)),
            Pose(t = 40f, f1 = o(14f, 22f), f2 = o(13f, 22f), h1 = o(26f, -14f), h2 = o(26f, -14f)),
        ),
        "hinge" to listOf(
            ST.copy(a1 = null, a2 = null, h1 = HANG, h2 = HANG, props = listOf("bar")),
            Pose(t = 65f, f1 = o(10f, 39f), f2 = o(8f, 39f), h1 = o(23f, 15f), h2 = o(23f, 15f), props = listOf("bar")),
        ),
        "lunge" to listOf(
            Pose(t = 0f, f1 = o(16f, 41f), f2 = o(-16f, 38f), ff2 = 30f, h1 = HANG, h2 = HANG, props = listOf("db")),
            Pose(t = 2f, f1 = o(18f, 28f), f2 = o(-20f, 26f), ff2 = 20f, h1 = o(3f, 12f), h2 = o(3f, 12f), floor = 28f, props = listOf("db")),
        ),
        "push_horizontal" to listOf(
            Pose(t = -90f, f1 = o(18f, 20f), f2 = o(19f, 20f), h1 = o(-25f, -26f), h2 = o(-24f, -26f), floor = 20f, props = listOf("bench", "db")),
            Pose(t = -90f, f1 = o(18f, 20f), f2 = o(19f, 20f), h1 = o(-24f, -6f), h2 = o(-23f, -6f), eb1 = -1f, eb2 = -1f, floor = 20f, props = listOf("bench", "db")),
        ),
        "push_vertical" to listOf(
            SEATED.copy(h1 = o(5f, -34f), h2 = o(4f, -34f), eb1 = -1f, eb2 = -1f, props = listOf("seat", "db")),
            SEATED.copy(h1 = o(1f, -51f), h2 = o(0f, -51f), props = listOf("seat", "db")),
        ),
        "pull_horizontal" to listOf(
            Pose(t = 45f, f1 = o(4f, 41f), f2 = o(0f, 41f), h1 = o(22f, 8f), h2 = o(21f, 8f), props = listOf("pad")),
            Pose(t = 45f, f1 = o(4f, 41f), f2 = o(0f, 41f), h1 = o(12f, -8f), h2 = o(11f, -8f), eb1 = -1f, eb2 = -1f, props = listOf("pad")),
        ),
        "pull_vertical" to listOf(
            SEATED.copy(t = -8f, h1 = o(-2f, -52f), h2 = o(-1f, -52f), props = listOf("seat", "bar", "cable_high")),
            SEATED.copy(t = -12f, h1 = o(2f, -30f), h2 = o(3f, -30f), eb1 = -1f, eb2 = -1f, props = listOf("seat", "bar", "cable_high")),
        ),
        "anti_rotation" to listOf(
            ST.copy(a1 = null, a2 = null, f2 = o(-8f, 41f), f1 = o(8f, 41f), h1 = o(8f, -18f), h2 = o(8f, -18f), eb1 = -1f, eb2 = -1f, props = listOf("cable_mid")),
            ST.copy(a1 = null, a2 = null, f2 = o(-8f, 41f), f1 = o(8f, 41f), h1 = o(26f, -18f), h2 = o(26f, -18f), props = listOf("cable_mid")),
        ),
        "leg_press" to listOf(
            Pose(t = -60f, f1 = o(20f, -12f), f2 = o(21f, -12f), kb1 = -1f, kb2 = -1f, h1 = o(-2f, 4f), h2 = o(-1f, 4f), floor = 10f, props = listOf("sled")),
            Pose(t = -60f, f1 = o(34f, -22f), f2 = o(35f, -22f), kb1 = -1f, kb2 = -1f, h1 = o(-2f, 4f), h2 = o(-1f, 4f), floor = 10f, props = listOf("sled")),
        ),
        "hip_abduction" to listOf(
            Pose(t = -90f, l1 = 90f to 90f, l2 = 88f to 88f, h1 = o(-30f, -6f), h2 = o(-8f, -2f), ff1 = 180f, ff2 = 180f, floor = 4f),
            Pose(t = -90f, l1 = 90f to 90f, l2 = 125f to 125f, h1 = o(-30f, -6f), h2 = o(-8f, -2f), ff1 = 180f, ff2 = 215f, floor = 4f),
        ),
        "heel_raise" to listOf(
            Pose(t = 0f, f1 = o(0f, 41f), f2 = o(-10f, 30f), ff2 = 30f, h1 = o(14f, -8f), h2 = o(13f, -8f), floor = 41f, props = listOf("wall")),
            Pose(t = 0f, f1 = o(0f, 37f), f2 = o(-10f, 26f), ff1 = 25f, ff2 = 30f, h1 = o(14f, -12f), h2 = o(13f, -12f), floor = 41f, props = listOf("wall")),
        ),
        "leg_raise" to listOf(
            Pose(t = -90f, f1 = o(24f, 3f), l2 = 90f to 90f, kb1 = 1f, h1 = o(-12f, 3f), h2 = o(-10f, 3f), ff2 = 180f, floor = 4f),
            Pose(t = -90f, f1 = o(24f, 3f), l2 = 118f to 118f, kb1 = 1f, h1 = o(-12f, 3f), h2 = o(-10f, 3f), ff2 = 208f, floor = 4f),
        ),
        "carry" to listOf(
            Pose(t = 0f, f1 = o(9f, 40f), f2 = o(-9f, 40f), h1 = HANG, h2 = HANG, floor = 41f, props = listOf("db")),
            Pose(t = 0f, f1 = o(-9f, 40f), f2 = o(9f, 40f), h1 = HANG, h2 = HANG, floor = 41f, props = listOf("db")),
        ),
        "step_up" to listOf(
            Pose(t = 8f, f1 = o(14f, 24f), f2 = o(-2f, 41f), h1 = HANG, h2 = HANG, floor = 41f, props = listOf("box", "db")),
            Pose(t = 2f, f1 = o(2f, 41f), f2 = o(-8f, 34f), ff2 = 40f, h1 = HANG, h2 = HANG, floor = 58f, props = listOf("box_under", "db")),
        ),
        "dead_bug" to listOf(
            Pose(t = -90f, f1 = o(20f, -21f), f2 = o(22f, -22f), kb1 = -1f, h1 = o(-26f, -25f), h2 = o(-24f, -26f), floor = 4f),
            Pose(t = -90f, f1 = o(40f, -2f), f2 = o(22f, -22f), kb1 = -1f, h1 = o(-26f, -25f), h2 = o(-52f, -1f), floor = 4f),
        ),
        "curl" to listOf(
            ST.copy(a1 = null, a2 = null, h1 = o(2f, 0f), h2 = o(1f, 0f), props = listOf("db")),
            ST.copy(a1 = null, a2 = null, h1 = o(9f, -24f), h2 = o(8f, -24f), eb1 = -1f, eb2 = -1f, props = listOf("db")),
        ),
        "pushdown" to listOf(
            Pose(t = 8f, f1 = o(4f, 41f), f2 = o(-2f, 41f), h1 = o(10f, -16f), h2 = o(9f, -16f), eb1 = -1f, eb2 = -1f, props = listOf("cable_high")),
            Pose(t = 8f, f1 = o(4f, 41f), f2 = o(-2f, 41f), h1 = o(7f, 0f), h2 = o(6f, 0f), eb1 = -1f, eb2 = -1f, props = listOf("cable_high")),
        ),
    )

    fun posesFor(key: String?): List<Pose> = POSES[key] ?: listOf(ST)
}

/** The drawn figure for [figureKey], moving slowly between its two poses. */
@Composable
fun Figure(figureKey: String?, modifier: Modifier = Modifier) {
    val poses = remember(figureKey) { Figures.posesFor(figureKey) }
    val transition = rememberInfiniteTransition(label = "figure")
    val f by transition.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1600, easing = LinearEasing), RepeatMode.Reverse),
        label = "pose",
    )
    val ink = MaterialTheme.colorScheme.onSurface
    val prop = MaterialTheme.colorScheme.primary
    val line = MaterialTheme.colorScheme.outlineVariant
    // Bounds over both poses so the frame does not jump.
    val bounds = remember(figureKey) {
        val all = poses.flatMap { Figures.solve(it).points() }
        var minX = all.minOf { it.x }; var maxX = all.maxOf { it.x }
        var minY = all.minOf { it.y } - Figures.HEAD
        var maxY = max(all.maxOf { it.y }, poses.mapNotNull { it.floor }.maxOrNull() ?: Float.NEGATIVE_INFINITY)
        minX -= 10f; maxX += 10f; minY -= 6f; maxY += 2f
        floatArrayOf(minX, minY, maxX, maxY)
    }
    Canvas(modifier = modifier.fillMaxWidth().aspectRatio(1.5f)) {
        val pose = if (poses.size < 2) poses[0] else Figures.lerp(poses[0], poses[1], easeInOut(f))
        drawFigure(pose, bounds, ink, prop, line)
    }
}

private fun easeInOut(x: Float) = (0.5f - cos(x * PI.toFloat()) / 2f)

private fun DrawScope.drawFigure(p: Figures.Pose, b: FloatArray, ink: Color, prop: Color, line: Color) {
    val s = Figures.solve(p)
    val w = b[2] - b[0]
    val h = b[3] - b[1]
    val sc = min(size.width / w, size.height / h)
    val ox = (size.width - w * sc) / 2f - b[0] * sc
    val oy = (size.height - h * sc) / 2f - b[1] * sc
    fun m(q: Offset) = Offset(q.x * sc + ox, q.y * sc + oy)
    val stroke = 3.2f * sc
    val floorY = m(Offset(0f, p.floor ?: s.points().maxOf { it.y })).y
    drawLine(line, Offset(0f, floorY), Offset(size.width, floorY), strokeWidth = 1.5f * sc)

    // Props behind the body.
    val hip = m(s.hip)
    p.props.forEach { pr ->
        when (pr) {
            "bench" -> drawRect(line, Offset(m(Offset(-30f, 0f)).x, hip.y + 1.5f * sc), Size(44f * sc, 3f * sc))
            "seat" -> drawRect(line, Offset(hip.x - 8f * sc, hip.y + 1.5f * sc), Size(18f * sc, 3f * sc))
            "pad" -> drawLine(line, m(Offset(6f, -2f)), m(Offset(22f, -18f)), strokeWidth = 3f * sc)
            "box" -> drawRect(line, m(Offset(6f, 24f + 1.5f)), Size(20f * sc, (41f - 25.5f) * sc))
            "box_under" -> drawRect(line, m(Offset(-10f, 41f + 1.5f)), Size(22f * sc, (58f - 42.5f) * sc))
            "wall" -> drawLine(line, m(Offset(20f, -40f)), Offset(m(Offset(20f, 0f)).x, floorY), strokeWidth = 2f * sc)
            "sled" -> drawLine(line, m(Offset(26f, -30f)), m(Offset(44f, -6f)), strokeWidth = 3f * sc)
            "cable_high" -> drawLine(line, m(s.hand1), Offset(m(s.hand1).x + 6f * sc, 0f), strokeWidth = 1.2f * sc)
            "cable_mid" -> drawLine(line, m(s.hand1), Offset(0f, m(s.hand1).y), strokeWidth = 1.2f * sc)
        }
    }

    fun poly(pts: List<Offset>) {
        val path = Path()
        pts.forEachIndexed { i, q -> val mq = m(q); if (i == 0) path.moveTo(mq.x, mq.y) else path.lineTo(mq.x, mq.y) }
        drawPath(path, ink, style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
    poly(listOf(s.hip, s.k2, s.a2, s.toe2))
    poly(listOf(s.sh, s.e2, s.hand2))
    poly(listOf(s.hip, s.sh))
    poly(listOf(s.hip, s.k1, s.a1, s.toe1))
    poly(listOf(s.sh, s.e1, s.hand1))
    drawCircle(ink, radius = Figures.HEAD * sc, center = m(s.head), style = Stroke(width = stroke))

    // Props in the hands.
    if ("db" in p.props) {
        listOf(s.hand1, s.hand2).forEach { hnd ->
            val c = m(hnd)
            drawRect(prop, Offset(c.x - 4f * sc, c.y - 1.5f * sc), Size(8f * sc, 3f * sc))
        }
    }
    if ("bar" in p.props) {
        drawCircle(prop, radius = 3.2f * sc, center = m(s.hand1))
    }
}
