package com.ouroboros.ring.capture

import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

/** What a finished WAV file is: the numbers the audio ref of a record carries. */
data class WavInfo(val bytes: Long, val durationMs: Long, val sha256: String, val dataBytes: Long)

/**
 * A PCM WAV file written as it is recorded (plan bigbrain-app, D9): 16 kHz,
 * mono, 16-bit by default. The 44-byte header is written first with a zero
 * length and rewritten by [finish], so a file cut short by a crash still
 * starts with a valid header. Plain Kotlin, no Android imports.
 *
 * sha256 and bytes are of the whole file (CONTRACT section 4, audio upload).
 */
class WavWriter(
    val file: File,
    val sampleRate: Int = SAMPLE_RATE,
    val channels: Int = 1,
    val bitsPerSample: Int = 16,
) : Closeable {

    private val raf: RandomAccessFile
    private var data = 0L
    private var finished: WavInfo? = null

    init {
        file.parentFile?.mkdirs()
        raf = RandomAccessFile(file, "rw")
        raf.setLength(0)
        raf.write(header(0, sampleRate, channels, bitsPerSample))
    }

    /** PCM bytes written so far (the header not counted). */
    val dataBytes: Long get() = data

    val bytesPerSecond: Int get() = sampleRate * channels * bitsPerSample / 8

    val durationMs: Long get() = durationMs(data, bytesPerSecond)

    @Synchronized
    fun append(buf: ByteArray, off: Int = 0, len: Int = buf.size - off) {
        check(finished == null) { "WAV already finished" }
        if (len <= 0) return
        raf.write(buf, off, len)
        data += len
    }

    /** Rewrite the header with the final length, close the file and hash it. Safe to call twice. */
    @Synchronized
    fun finish(): WavInfo {
        finished?.let { return it }
        raf.seek(0)
        raf.write(header(data, sampleRate, channels, bitsPerSample))
        raf.fd.sync()
        raf.close()
        val info = WavInfo(bytes = file.length(), durationMs = durationMs, sha256 = sha256(file), dataBytes = data)
        finished = info
        return info
    }

    /** Close without finishing (the file stays as written); [finish] is the normal end. */
    override fun close() {
        if (finished == null) runCatching { finish() }
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val HEADER_BYTES = 44

        fun durationMs(dataBytes: Long, bytesPerSecond: Int): Long =
            if (bytesPerSecond <= 0) 0 else dataBytes * 1000 / bytesPerSecond

        /** The canonical 44-byte PCM header for [dataLen] bytes of samples. */
        fun header(dataLen: Long, sampleRate: Int = SAMPLE_RATE, channels: Int = 1, bitsPerSample: Int = 16): ByteArray {
            val byteRate = sampleRate * channels * bitsPerSample / 8
            val blockAlign = channels * bitsPerSample / 8
            val b = ByteArray(HEADER_BYTES)
            fun ascii(at: Int, s: String) = s.forEachIndexed { i, c -> b[at + i] = c.code.toByte() }
            fun le32(at: Int, v: Long) { for (i in 0 until 4) b[at + i] = ((v shr (8 * i)) and 0xff).toByte() }
            fun le16(at: Int, v: Int) { b[at] = (v and 0xff).toByte(); b[at + 1] = ((v shr 8) and 0xff).toByte() }
            ascii(0, "RIFF")
            le32(4, 36 + dataLen)
            ascii(8, "WAVE")
            ascii(12, "fmt ")
            le32(16, 16)
            le16(20, 1) // PCM
            le16(22, channels)
            le32(24, sampleRate.toLong())
            le32(28, byteRate.toLong())
            le16(32, blockAlign)
            le16(34, bitsPerSample)
            ascii(36, "data")
            le32(40, dataLen)
            return b
        }

        /**
         * Rewrite the header of a WAV cut short (the process died while it
         * recorded, so the header still says zero bytes) from the file size.
         * The format fields the writer put first are kept; an odd trailing
         * byte (half a sample) is cut. Null when the file is missing or too
         * short to hold a header. Idempotent: a finished file stays as it is.
         */
        fun repair(file: File): WavInfo? {
            if (!file.exists() || file.length() < HEADER_BYTES) return null
            val head = ByteArray(HEADER_BYTES)
            val info = RandomAccessFile(file, "rw").use { raf ->
                raf.readFully(head)
                fun le16(at: Int) = (head[at].toInt() and 0xff) or ((head[at + 1].toInt() and 0xff) shl 8)
                fun le32(at: Int) = (0 until 4).fold(0L) { acc, i -> acc or ((head[at + i].toLong() and 0xff) shl (8 * i)) }
                val riff = String(head, 0, 4, Charsets.US_ASCII) == "RIFF" && String(head, 8, 4, Charsets.US_ASCII) == "WAVE"
                val channels = if (riff) le16(22).takeIf { it in 1..8 } ?: 1 else 1
                val rate = if (riff) le32(24).toInt().takeIf { it in 1_000..192_000 } ?: SAMPLE_RATE else SAMPLE_RATE
                val bits = if (riff) le16(34).takeIf { it == 8 || it == 16 || it == 24 || it == 32 } ?: 16 else 16
                val block = (channels * bits / 8).coerceAtLeast(1)
                var data = file.length() - HEADER_BYTES
                data -= data % block
                raf.setLength(HEADER_BYTES + data)
                raf.seek(0)
                raf.write(header(data, rate, channels, bits))
                raf.fd.sync()
                WavInfo(bytes = HEADER_BYTES + data, durationMs = durationMs(data, rate * channels * bits / 8),
                    sha256 = "", dataBytes = data)
            }
            return info.copy(sha256 = sha256(file))
        }

        /** Root mean square of a 16-bit PCM WAV's samples, 0 to 32768 (0 when unreadable or empty). */
        fun rms(file: File): Double {
            if (!file.exists() || file.length() <= HEADER_BYTES) return 0.0
            var sum = 0.0
            var n = 0L
            FileInputStream(file).use { input ->
                var skip = HEADER_BYTES.toLong()
                while (skip > 0) { val s = input.skip(skip); if (s <= 0) break; skip -= s }
                val buf = ByteArray(64 * 1024)
                var carry = -1
                while (true) {
                    val r = input.read(buf)
                    if (r < 0) break
                    var i = 0
                    if (carry >= 0 && r > 0) {
                        val v = ((buf[0].toInt() shl 8) or carry).toShort().toInt()
                        sum += v.toDouble() * v; n++; carry = -1; i = 1
                    }
                    while (i + 1 < r) {
                        val v = ((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xff)).toShort().toInt()
                        sum += v.toDouble() * v; n++
                        i += 2
                    }
                    if (i < r) carry = buf[i].toInt() and 0xff
                }
            }
            return if (n == 0L) 0.0 else Math.sqrt(sum / n)
        }

        /** Longer than [SPEECH_MIN_MS] of samples. */
        const val SPEECH_MIN_MS = 1_000L
        /** About -44 dBFS: room noise on a phone mic sits below it, a voice well above. */
        const val SPEECH_MIN_RMS = 200.0

        /**
         * True when a clip may hold speech: over 1.0 s and louder than a small
         * threshold. Only a clip that fails this may be deleted unasked
         * ("Nothing heard"); any other clip waits for his Send or Drop.
         */
        fun hasSpeechLevel(file: File, durationMs: Long): Boolean =
            durationMs > SPEECH_MIN_MS && rms(file) > SPEECH_MIN_RMS

        /** Lowercase hex sha256 of a whole file, streamed. */
        fun sha256(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
