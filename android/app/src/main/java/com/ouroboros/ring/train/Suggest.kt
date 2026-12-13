package com.ouroboros.ring.train

/**
 * The prefilled next set and the short voice commands (his feedback 2026-12-13: "they should be
 * prefilled so all i do is say 'record' or tap 'done'").
 */

/**
 * The suggested next set for [ex] given today's logged sets [done]:
 * - load: today's last set when one is logged, else the progression target, else last time's set;
 * - reps (or meters): today's last set, else the top of the target range, else last time's;
 * - RIR: today's last set, else the week's lowest target RIR (the program's goal), else 3.
 * A bodyweight move carries load 0.
 */
fun suggestedSet(ex: TrainExercise?, done: List<LoggedSet>): SetValues {
    val today = done.maxByOrNull { it.setIndex }
    val before = ex?.last?.maxByOrNull { it.setIndex }
    val t = ex?.target
    val load: Double?
    val unit: String
    when {
        ex?.isBodyweight == true -> { load = 0.0; unit = today?.unit ?: before?.unit ?: t?.displayUnit ?: "kg" }
        today?.loadValue != null -> { load = today.loadValue; unit = today.unit }
        t?.displayLoad != null -> { load = t.displayLoad; unit = t.displayUnit ?: "kg" }
        t?.loadKg != null -> { load = t.loadKg; unit = "kg" }
        before?.loadValue != null -> { load = before.loadValue; unit = before.unit }
        else -> { load = null; unit = today?.unit ?: before?.unit ?: "kg" }
    }
    val distance = ex?.isDistance == true
    return SetValues(
        exerciseId = ex?.id,
        setIndex = TrainRepo.nextSetIndex(done),
        loadValue = load,
        unit = unit,
        reps = if (distance) null else today?.reps ?: t?.repMax ?: ex?.repMax ?: before?.reps,
        distanceM = if (distance) today?.distanceM ?: t?.distanceM ?: ex?.distanceM ?: before?.distanceM else null,
        rir = today?.rir ?: t?.rirMin ?: 3,
    )
}

/** "50 lb x 10 reps, 3 left" for the Done button and the logged message. */
fun suggestionLine(v: SetValues, ex: TrainExercise?): String {
    val load = when {
        ex?.isBodyweight == true -> "bodyweight"
        v.loadValue == null -> "no load"
        else -> LoadSteps.show(v.loadValue) + " " + (v.unit ?: "kg")
    }
    val work = if (ex?.isDistance == true) LoadSteps.show(v.distanceM) + " m" else "${v.reps ?: "?"} reps"
    val side = if (ex?.perSide == true) " per side" else ""
    return "$load x $work$side" + (v.rir?.let { ", $it left" } ?: "")
}

/**
 * Short commands said into the mic. The recognizer often returns one word ("Done", "Stretch",
 * "Okay": the server's parse rows of 2026-12-08 and 12-09), which the set parser kept as silent
 * notes. These are matched first, on the whole utterance only, so a sentence with a set in it
 * ("bench 25 pounds 10 reps done") still goes to the parser.
 */
enum class VoiceCommand {
    DONE, STRETCH, WARMUP;

    companion object {
        private val DONE_WORDS = setOf(
            "done", "record", "record it", "recorded", "log", "log it", "logged", "save", "save it",
            "finished", "complete", "completed", "done with it", "i'm done", "im done", "that's done",
            "yes", "yep", "ok", "okay", "next", "set done",
        )
        private val STRETCH_WORDS = setOf("stretch", "stretching", "stretched", "stretch done", "stretching done", "done stretching")
        private val WARMUP_WORDS = setOf("warm up", "warmup", "warm-up", "warm up done", "warmup done", "done warming up", "warmed up")

        fun of(transcript: String): VoiceCommand? {
            val s = transcript.lowercase().replace(Regex("[^a-z' -]"), " ").replace(Regex("\\s+"), " ").trim()
            return when (s) {
                in DONE_WORDS -> DONE
                in STRETCH_WORDS -> STRETCH
                in WARMUP_WORDS -> WARMUP
                else -> null
            }
        }
    }
}
