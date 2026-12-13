package com.ouroboros.ring.train

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SuggestTest {
    private val rdl = TrainExercise(
        id = "romanian_deadlift", name = "Romanian deadlift", equipment = "barbell", sets = 3,
        repMin = 8, repMax = 10,
        target = TrainTarget(loadKg = 22.68, displayLoad = 50.0, displayUnit = "lb", sets = 2, repMin = 8, repMax = 10,
            rirMin = 3, rirMax = 4),
        last = listOf(LoggedSet(setIndex = 1, loadValue = 50.0, unit = "lb", reps = 8, rir = 4)),
    )

    @Test fun firstSetComesFromTheTarget() {
        val v = suggestedSet(rdl, emptyList())
        assertEquals(1, v.setIndex)
        assertEquals(50.0, v.loadValue!!, 0.0)
        assertEquals("lb", v.unit)
        assertEquals(10, v.reps)
        assertEquals(3, v.rir)
        assertEquals("50 lb x 10 reps, 3 left", suggestionLine(v, rdl))
    }

    @Test fun laterSetsRepeatWhatHeLoggedToday() {
        val v = suggestedSet(rdl, listOf(LoggedSet(setIndex = 1, loadValue = 55.0, unit = "lb", reps = 9, rir = 2)))
        assertEquals(2, v.setIndex)
        assertEquals(55.0, v.loadValue!!, 0.0)
        assertEquals(9, v.reps)
        assertEquals(2, v.rir)
    }

    @Test fun bodyweightAndDistance() {
        val bug = TrainExercise(id = "dead_bug", loadStep = LoadStep(kind = "none"), repMax = 8,
            target = TrainTarget(repMax = 8, rirMin = 3))
        assertEquals(0.0, suggestedSet(bug, emptyList()).loadValue!!, 0.0)
        val carry = TrainExercise(id = "suitcase_carry", measure = "distance_m", distanceM = 30.0, perSide = true,
            target = TrainTarget(displayLoad = 40.0, displayUnit = "lb", distanceM = 30.0, rirMin = 3))
        val v = suggestedSet(carry, emptyList())
        assertNull(v.reps)
        assertEquals(30.0, v.distanceM!!, 0.0)
        assertEquals("40 lb x 30 m per side, 3 left", suggestionLine(v, carry))
    }

    @Test fun oneWordCommands() {
        assertEquals(VoiceCommand.DONE, VoiceCommand.of("Done."))
        assertEquals(VoiceCommand.DONE, VoiceCommand.of("Record"))
        assertEquals(VoiceCommand.DONE, VoiceCommand.of("Okay"))
        assertEquals(VoiceCommand.STRETCH, VoiceCommand.of("Stretch"))
        assertEquals(VoiceCommand.WARMUP, VoiceCommand.of("warm up done"))
        assertNull(VoiceCommand.of("bench 25 pounds 10 reps done"))
        assertNull(VoiceCommand.of("left knee a bit sore"))
    }
}
