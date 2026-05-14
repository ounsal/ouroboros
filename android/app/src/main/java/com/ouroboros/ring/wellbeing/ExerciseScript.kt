package com.ouroboros.ring.wellbeing

/**
 * The pure data + math for a guided practice. Phases loop continuously
 * for [ExerciseScript.totalDurationSec]; the runner just feeds elapsed
 * milliseconds to [tickAt] to figure out where we are.
 */

enum class ExerciseKind(val storageKey: String, val displayName: String, val openingCue: String) {
    BREATHING("breathing", "Slow down", "Let's slow down together."),
    SQUATS("squats", "Wake up", "Let's wake the body up."),
}

data class Phase(
    val label: String,
    val durationMs: Long,
    val startScale: Float,   // 0..1 -- orb radius at start of phase
    val endScale: Float,     // 0..1 -- orb radius at end of phase
    val cue: String,         // TTS cue (empty = silent for that phase)
)

data class ExerciseScript(
    val kind: ExerciseKind,
    val totalDurationSec: Int,
    val phases: List<Phase>,
)

object ExerciseScripts {
    /**
     * 4-2-6-2 breath cycle (14s/cycle). The longer exhale than inhale is
     * what actually engages the parasympathetic vagal brake -- equal
     * inhale/exhale doesn't drop HR the same way. ~12 cycles in 3 minutes.
     */
    val BREATHING_3MIN = ExerciseScript(
        kind = ExerciseKind.BREATHING,
        totalDurationSec = 180,
        phases = listOf(
            Phase("Inhale", 4000, 0.30f, 1.00f, "Inhale"),
            Phase("Hold",   2000, 1.00f, 1.00f, ""),
            Phase("Exhale", 6000, 1.00f, 0.30f, "Exhale"),
            Phase("Hold",   2000, 0.30f, 0.30f, ""),
        ),
    )

    /**
     * 2s-down 2s-up controlled-pace squats. ~30 reps in 2 minutes. The
     * runner appends rep count to the "Up" cue so the user hears a coach.
     */
    val SQUATS_2MIN = ExerciseScript(
        kind = ExerciseKind.SQUATS,
        totalDurationSec = 120,
        phases = listOf(
            Phase("Down", 2000, 1.00f, 0.30f, "Down"),
            Phase("Up",   2000, 0.30f, 1.00f, "Up"),
        ),
    )
}

data class Tick(
    val phaseIndex: Int,
    val phaseLabel: String,
    val phaseProgress: Float,   // 0..1 within the current phase
    val orbScale: Float,        // 0..1 interpolated radius
    val elapsedMs: Long,        // capped at totalMs
    val totalMs: Long,
    val cycleIndex: Int,        // 0-based count of full phase-cycles completed
)

fun tickAt(elapsedMs: Long, script: ExerciseScript): Tick {
    val cycleMs = script.phases.sumOf { it.durationMs }
    val totalMs = script.totalDurationSec * 1000L
    val capped = elapsedMs.coerceAtMost(totalMs)
    val cycleElapsed = capped % cycleMs
    val cycleIndex = (capped / cycleMs).toInt()
    var acc = 0L
    for ((i, p) in script.phases.withIndex()) {
        if (cycleElapsed < acc + p.durationMs) {
            val pp = ((cycleElapsed - acc).toFloat() / p.durationMs.toFloat()).coerceIn(0f, 1f)
            val scale = p.startScale + (p.endScale - p.startScale) * pp
            return Tick(
                phaseIndex = i,
                phaseLabel = p.label,
                phaseProgress = pp,
                orbScale = scale,
                elapsedMs = capped,
                totalMs = totalMs,
                cycleIndex = cycleIndex,
            )
        }
        acc += p.durationMs
    }
    val last = script.phases.last()
    return Tick(
        phaseIndex = script.phases.lastIndex,
        phaseLabel = last.label,
        phaseProgress = 1f,
        orbScale = last.endScale,
        elapsedMs = capped,
        totalMs = totalMs,
        cycleIndex = cycleIndex,
    )
}
