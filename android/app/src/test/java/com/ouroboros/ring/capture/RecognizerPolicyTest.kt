package com.ouroboros.ring.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Review round 1, finding 4: private audio reaches only the on-device recognizer, and a dictation only its opening. */
class RecognizerPolicyTest {

    @Test fun with_an_on_device_recognizer_both_kinds_feed_it_the_recording() {
        for (dictation in listOf(false, true)) {
            assertEquals(RecognizerPlan(RecognizerKind.ON_DEVICE, feed = true, record = true),
                RecognizerPolicy.plan(dictation, onDeviceAvailable = true, canFeed = true))
        }
        // Android 12: the on-device recognizer cannot read the app's recording; it reads the mic beside the file.
        assertEquals(RecognizerPlan(RecognizerKind.ON_DEVICE, feed = false, record = true),
            RecognizerPolicy.plan(dictation = false, onDeviceAvailable = true, canFeed = false))
        assertEquals(RecognizerPlan(RecognizerKind.NONE, feed = false, record = true),
            RecognizerPolicy.plan(dictation = true, onDeviceAvailable = true, canFeed = false))
    }

    @Test fun without_one_a_dictation_feeds_no_recognizer_and_a_short_utterance_takes_the_offline_preferred_path() {
        for (canFeed in listOf(true, false)) {
            val d = RecognizerPolicy.plan(dictation = true, onDeviceAvailable = false, canFeed = canFeed)
            assertEquals(RecognizerKind.NONE, d.recognizer)
            assertFalse(d.feed)
            assertTrue("the file still records for the GPU", d.record)
            val s = RecognizerPolicy.plan(dictation = false, onDeviceAvailable = false, canFeed = canFeed)
            assertEquals(RecognizerKind.DEFAULT_OFFLINE, s.recognizer)
            assertFalse("the default recognizer is never fed the app's recording", s.feed)
        }
    }

    @Test fun the_file_starts_at_the_press_for_every_utterance() {
        // Review round 2, finding 2: no opening is lost when a short utterance becomes a dictation.
        for (dictation in listOf(false, true)) for (onDevice in listOf(false, true)) for (canFeed in listOf(false, true)) {
            assertTrue("dictation=$dictation onDevice=$onDevice canFeed=$canFeed",
                RecognizerPolicy.plan(dictation, onDevice, canFeed).record)
        }
        // The accepted short path without an on-device recognizer stays, beside the file.
        assertEquals(RecognizerPlan(RecognizerKind.DEFAULT_OFFLINE, feed = false, record = true),
            RecognizerPolicy.plan(dictation = false, onDeviceAvailable = false, canFeed = false))
        // Round 3, finding 4: once the default recognizer's words switch the session to a dictation it stops
        // hearing at once, and the file from the press goes on (CaptureControllerTest drives the switch).
        assertFalse(RecognizerPolicy.mayHear(RecognizerKind.DEFAULT_OFFLINE, dictation = true, elapsedMs = 2_500))
    }

    @Test fun a_dictation_is_heard_on_the_phone_only_for_its_first_twenty_seconds_and_only_on_device() {
        assertTrue(RecognizerPolicy.mayHear(RecognizerKind.ON_DEVICE, dictation = true, elapsedMs = 19_999))
        assertFalse(RecognizerPolicy.mayHear(RecognizerKind.ON_DEVICE, dictation = true, elapsedMs = 20_000))
        assertFalse(RecognizerPolicy.mayHear(RecognizerKind.DEFAULT_OFFLINE, dictation = true, elapsedMs = 0))
        assertFalse(RecognizerPolicy.mayHear(RecognizerKind.NONE, dictation = false, elapsedMs = 0))
        assertTrue(RecognizerPolicy.mayHear(RecognizerKind.DEFAULT_OFFLINE, dictation = false, elapsedMs = 5_000))
        assertTrue(RecognizerPolicy.mayHear(RecognizerKind.ON_DEVICE, dictation = false, elapsedMs = 25_000))
    }

    @Test fun the_settings_line_says_when_the_recognizer_is_not_on_device() {
        assertTrue(RecognizerPolicy.statusLine(true).contains("on-device"))
        val off = RecognizerPolicy.statusLine(false)
        assertTrue(off.contains("no on-device recognizer"))
        assertTrue(off.contains("offline preferred"))
        assertTrue(off.contains("dictations go to the GPU only"))
        assertTrue("the fallback dictates by its opening phrase too", off.contains("dictation for"))
        assertTrue((off + RecognizerPolicy.statusLine(true)).all { it.code < 128 })
    }
}
