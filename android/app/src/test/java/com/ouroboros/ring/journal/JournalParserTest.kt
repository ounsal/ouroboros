package com.ouroboros.ring.journal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JournalParserTest {

    @Test
    fun `extracts simple lab value with explicit unit`() {
        val ex = JournalParser.extract("My LDL is 130 mg/dL.")
        assertEquals(1, ex.labs.size)
        assertEquals("ldl", ex.labs[0].test_name)
        assertEquals(130f, ex.labs[0].value, 0.001f)
        assertEquals("mg/dL", ex.labs[0].unit)
    }

    @Test
    fun `canonicalizes a1c to hba1c with default percent unit`() {
        val ex = JournalParser.extract("My a1c was 5.4")
        assertEquals(1, ex.labs.size)
        assertEquals("hba1c", ex.labs[0].test_name)
        assertEquals(5.4f, ex.labs[0].value, 0.001f)
        assertEquals("%", ex.labs[0].unit)
    }

    @Test
    fun `splits blood pressure into systolic and diastolic rows`() {
        val ex = JournalParser.extract("Blood pressure 120 over 80 today.")
        assertEquals(2, ex.labs.size)
        val sys = ex.labs.first { it.test_name == "bp_systolic" }
        val dia = ex.labs.first { it.test_name == "bp_diastolic" }
        assertEquals(120f, sys.value, 0.001f)
        assertEquals(80f, dia.value, 0.001f)
        assertEquals("mmHg", sys.unit)
    }

    @Test
    fun `weight in pounds is converted to kg`() {
        val ex = JournalParser.extract("I weigh 165 lbs.")
        assertNotNull(ex.baseline.weightKg)
        // 165 lb = 74.84 kg
        assertEquals(74.84f, ex.baseline.weightKg!!, 0.05f)
    }

    @Test
    fun `weight in kg passes through`() {
        val ex = JournalParser.extract("Weight is 75 kg.")
        assertEquals(75f, ex.baseline.weightKg!!, 0.001f)
    }

    @Test
    fun `height in feet-inches converts to cm`() {
        val ex = JournalParser.extract("I am 5 feet 11 inches tall.")
        // (5*12 + 11) * 2.54 = 71 * 2.54 = 180.34 -> 180
        assertEquals(180, ex.baseline.heightCm)
    }

    @Test
    fun `mood keyword maps to controlled vocabulary`() {
        val ex = JournalParser.extract("I'm feeling pretty exhausted today, didn't sleep well.")
        assertNotNull(ex.wellbeing)
        assertEquals("low", ex.wellbeing!!.mood)
    }

    @Test
    fun `meal type is captured from explicit framing`() {
        val ex = JournalParser.extract("Breakfast was oatmeal with berries.")
        assertEquals(1, ex.foods.size)
        assertEquals("breakfast", ex.foods[0].meal_type)
        assertTrue(ex.foods[0].items.contains("oatmeal"))
    }

    @Test
    fun `untyped meal falls back to ATE pattern`() {
        val ex = JournalParser.extract("I ate a burger and fries earlier.")
        assertEquals(1, ex.foods.size)
        assertNull(ex.foods[0].meal_type)
        assertTrue(ex.foods[0].items.contains("burger"))
    }

    @Test
    fun `empty transcript returns clean empty extraction`() {
        val ex = JournalParser.extract("")
        assertTrue(ex.isEmpty)
        assertEquals("empty transcript", ex.parserNotes)
    }

    @Test
    fun `parser notes summarize what was extracted`() {
        val ex = JournalParser.extract("LDL 130 mg/dL. I weigh 75 kg. Feeling great.")
        // Expect labs:1, baseline, mood:great
        assertTrue(ex.parserNotes.contains("labs:1"))
        assertTrue(ex.parserNotes.contains("baseline"))
        assertTrue(ex.parserNotes.contains("mood:great"))
    }
}
