package com.ouroboros.ring.capture

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

class WavWriterTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun le(b: ByteArray) = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)

    @Test fun header_is_16k_mono_16_bit_pcm() {
        val h = WavWriter.header(32_000)
        assertEquals(44, h.size)
        assertEquals("RIFF", String(h, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(h, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(h, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(h, 36, 4, Charsets.US_ASCII))
        val b = le(h)
        assertEquals(36 + 32_000, b.getInt(4))
        assertEquals(16, b.getInt(16))
        assertEquals(1, b.getShort(20).toInt())
        assertEquals(1, b.getShort(22).toInt())
        assertEquals(16_000, b.getInt(24))
        assertEquals(32_000, b.getInt(28))
        assertEquals(2, b.getShort(32).toInt())
        assertEquals(16, b.getShort(34).toInt())
        assertEquals(32_000, b.getInt(40))
    }

    @Test fun append_and_finish_give_the_file_its_length_duration_and_sha256() {
        val f = File(tmp.root, "audio/a.wav")
        val w = WavWriter(f)
        val pcm = ByteArray(48_000) { (it % 251).toByte() }
        w.append(pcm, 0, 16_000)
        w.append(pcm, 16_000, 32_000)
        assertEquals(48_000L, w.dataBytes)
        val info = w.finish()
        assertEquals(44L + 48_000, info.bytes)
        assertEquals(f.length(), info.bytes)
        assertEquals(1_500L, info.durationMs)
        assertEquals(48_000L, info.dataBytes)
        val bytes = f.readBytes()
        assertArrayEquals(WavWriter.header(48_000), bytes.copyOfRange(0, 44))
        assertArrayEquals(pcm, bytes.copyOfRange(44, bytes.size))
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        assertEquals(sha, info.sha256)
        assertEquals(sha, WavWriter.sha256(f))
        // Finishing twice changes nothing.
        assertEquals(info, w.finish())
    }

    @Test fun an_empty_recording_is_a_valid_header_only_file() {
        val f = File(tmp.root, "b.wav")
        val info = WavWriter(f).finish()
        assertEquals(44L, info.bytes)
        assertEquals(0L, info.durationMs)
        assertArrayEquals(WavWriter.header(0), f.readBytes())
    }

    /** A file as a killed writer leaves it: the zero-length header, then the samples (and half a sample). */
    private fun killedWriterFile(f: File, pcm: ByteArray, oddByte: Boolean): File {
        f.parentFile?.mkdirs()
        f.writeBytes(WavWriter.header(0) + pcm + (if (oddByte) byteArrayOf(7) else ByteArray(0)))
        return f
    }

    private fun tone(ms: Int, amplitude: Int): ByteArray {
        val n = 16 * ms
        val out = ByteArray(n * 2)
        for (i in 0 until n) {
            val v = (amplitude * Math.sin(2 * Math.PI * 220 * i / 16_000.0)).toInt()
            out[2 * i] = (v and 0xff).toByte(); out[2 * i + 1] = ((v shr 8) and 0xff).toByte()
        }
        return out
    }

    @Test fun repair_rebuilds_the_header_of_a_file_cut_short_from_its_size() {
        val pcm = tone(3_000, 3_000)
        val f = killedWriterFile(File(tmp.root, "audio/k.wav"), pcm, oddByte = true)
        assertEquals(0, le(f.readBytes().copyOfRange(0, 44)).getInt(40))
        val info = WavWriter.repair(f)!!
        val bytes = f.readBytes()
        assertArrayEquals(WavWriter.header(pcm.size.toLong()), bytes.copyOfRange(0, 44))
        assertArrayEquals("the half sample is cut, the rest kept", pcm, bytes.copyOfRange(44, bytes.size))
        assertEquals(44L + pcm.size, info.bytes)
        assertEquals(pcm.size.toLong(), info.dataBytes)
        assertEquals(3_000L, info.durationMs)
        assertEquals(WavWriter.sha256(f), info.sha256)
        // Idempotent, and a finished file is left as it is.
        assertEquals(info, WavWriter.repair(f))
        assertEquals(null, WavWriter.repair(File(tmp.root, "missing.wav")))
    }

    @Test fun only_a_silent_or_very_short_clip_lacks_speech_level() {
        val loud = File(tmp.root, "loud.wav").also { WavWriter(it).apply { append(tone(1_500, 4_000)) }.finish() }
        val short = File(tmp.root, "short.wav").also { WavWriter(it).apply { append(tone(800, 4_000)) }.finish() }
        val quiet = File(tmp.root, "quiet.wav").also { WavWriter(it).apply { append(tone(3_000, 40)) }.finish() }
        assertEquals(4_000 / Math.sqrt(2.0), WavWriter.rms(loud), 30.0)
        assertTrue(WavWriter.hasSpeechLevel(loud, 1_500))
        assertFalse(WavWriter.hasSpeechLevel(short, 800))
        assertFalse(WavWriter.hasSpeechLevel(quiet, 3_000))
    }

    @Test fun fifteen_minutes_is_about_29_mb() {
        val bytesPerSecond = 16_000 * 2
        assertEquals(28_800_000L, 900L * bytesPerSecond)
        assertEquals(900_000L, WavWriter.durationMs(28_800_000L, bytesPerSecond))
    }
}
