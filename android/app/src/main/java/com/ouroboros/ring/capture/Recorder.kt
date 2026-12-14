package com.ouroboros.ring.capture

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import com.ouroboros.ring.bigbrain.AudioReason
import com.ouroboros.ring.journal.SpeechEvent
import com.ouroboros.ring.journal.SpeechIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The one owner of the microphone (plan bigbrain-app, D9). AudioRecord
 * records 16 kHz mono 16-bit PCM into a WAV file under the capture audio
 * folder. On Android 13 and later the same stream feeds SpeechRecognizer
 * through EXTRA_AUDIO_SOURCE (a pipe), so one recording gives both the file
 * and the device transcript.
 *
 * Which recognizer hears what is RecognizerPolicy's (review round 1,
 * finding 4): only the on-device recognizer is ever fed the recording, and
 * a dictation only for its first 20 seconds. The WAV starts at the press,
 * always, for every utterance (review round 2, finding 2), so a short
 * utterance that turns into a dictation keeps its opening. Without an
 * on-device recognizer a short utterance uses the default recognizer with
 * EXTRA_PREFER_OFFLINE on the mic beside the recording, and a dictation
 * records the file with no recognizer at all; the GPU transcribes it.
 *
 * Fallback: when the recognizer refuses the feed (an error before it heard
 * anything), the recording goes on and a short utterance's recognizer
 * reads the mic instead (the file is kept); a dictation keeps recording
 * with no device transcript. Only when the recording itself fails does a
 * short utterance run on the recognizer alone (audio null); if it then
 * turns into a dictation the recognizer frees the mic and the recording
 * starts from that moment.
 *
 * Every recording reports its file to the listener the moment it starts
 * (MicListener.onRecording), so the controller journals it before a kill
 * could lose it.
 *
 * Neither path can be proven without his phone; the record says which ran.
 * Callbacks reach the listener on the main thread.
 */
class Recorder(
    private val context: Context,
    private val audioDir: File,
    private val scope: CoroutineScope,
    private val onDeviceAvailable: () -> Boolean = { SpeechIn.onDeviceAvailable(context) },
) : Mic {

    override fun start(dictation: Boolean, listener: MicListener): MicSession =
        Session(dictation, listener).also { it.begin() }

    private inner class Session(@Volatile var dictation: Boolean, val listener: MicListener) : MicSession {
        val audioId: String = UUID.randomUUID().toString()
        val file = File(audioDir, "$audioId.wav")

        private var writer: WavWriter? = null
        private var record: AudioRecord? = null
        private var readThread: Thread? = null
        @Volatile private var running = false

        private var feedOut: OutputStream? = null
        private var feedQueue: LinkedBlockingQueue<ByteArray>? = null
        private var feedThread: Thread? = null

        private var recognizer: Job? = null
        private var capJob: Job? = null
        private var kind = RecognizerKind.NONE
        private val startedMs = SystemClock.elapsedRealtime()
        private var transcript = ""
        private var partial = ""
        private var reason: String? = null
        private var fellBack = false
        private var ended = false

        fun begin() {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                reason = AudioReason.PERMISSION
                end()
                return
            }
            val plan = RecognizerPolicy.plan(dictation, onDeviceAvailable(), SpeechIn.canFeed())
            kind = plan.recognizer
            // The file starts at the press, for every utterance (review round 2, finding 2).
            val recording = startRecording()
            when {
                recording && kind != RecognizerKind.NONE -> startRecognizer(feed = plan.feed)
                recording -> Unit // a dictation: the file alone, the GPU transcribes it
                dictation || kind == RecognizerKind.NONE -> { reason = AudioReason.ERROR; end() }
                else -> {
                    // The recording failed: the recognizer alone on the mic, no file.
                    reason = if (kind == RecognizerKind.DEFAULT_OFFLINE) AudioReason.RECOGNIZER_ONLY else AudioReason.ERROR
                    startRecognizer(feed = false)
                }
            }
        }

        private fun elapsedMs() = SystemClock.elapsedRealtime() - startedMs

        /** The recognizer stops hearing; the recording (if any) goes on. */
        private fun stopRecognizer() {
            capJob?.cancel(); capJob = null
            recognizer?.cancel(); recognizer = null
            stopFeed()
        }

        /** A dictation's recognizer hears its opening only: stop it at CLASSIFY_MS (or now when past it). */
        private fun capRecognizer() {
            if (recognizer == null) return
            if (!RecognizerPolicy.mayHear(kind, dictation, elapsedMs())) { stopRecognizer(); return }
            if (!dictation) return
            capJob?.cancel()
            capJob = scope.launch(Dispatchers.Main) {
                delay((RecognizerPolicy.CLASSIFY_MS - elapsedMs()).coerceAtLeast(0))
                if (!ended && !RecognizerPolicy.mayHear(kind, dictation, elapsedMs())) stopRecognizer()
            }
        }

        override fun toDictation() {
            if (dictation || ended) return
            dictation = true
            if (record == null) {
                // The recording failed at the press, so the recognizer holds the mic alone. Keep what it heard and record from here.
                stopRecognizer()
                if (transcript.isBlank()) transcript = partial
                if (startRecording()) reason = null else reason = AudioReason.ERROR
            } else {
                capRecognizer()
            }
        }

        override fun stop() = end()

        // -------------------------------------------------------- recognizer

        private fun startRecognizer(feed: Boolean) {
            val pipe = if (feed) runCatching { ParcelFileDescriptor.createPipe() }.getOrNull() else null
            if (pipe != null) startFeed(pipe[1])
            val source = pipe?.get(0)
            recognizer = scope.launch(Dispatchers.Main) {
                var heardSpeech = false
                var error: Int? = null
                try {
                    SpeechIn.listen(context, LANGUAGE, shortUtterance = true, audioSource = source,
                        onDevice = kind == RecognizerKind.ON_DEVICE).collect { ev ->
                        when (ev) {
                            SpeechEvent.BeginningOfSpeech -> heardSpeech = true
                            is SpeechEvent.Partial -> { heardSpeech = true; partial = ev.text; listener.onPartial(ev.text) }
                            is SpeechEvent.Final -> { transcript = ev.text.ifBlank { partial }; listener.onFinal(transcript) }
                            is SpeechEvent.Error -> error = ev.code
                            else -> Unit
                        }
                    }
                } finally {
                    runCatching { source?.close() }
                }
                recognizerDone(feed && pipe != null, heardSpeech || transcript.isNotBlank(), error)
            }
            capRecognizer()
        }

        private fun recognizerDone(fed: Boolean, heardSomething: Boolean, error: Int?) {
            stopFeed()
            if (ended) return
            val refused = fed && !heardSomething && error != null &&
                error != SpeechRecognizer.ERROR_NO_MATCH && error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT
            if (refused && !fellBack) {
                fellBack = true
                if (dictation) return // the file keeps recording; no device transcript
                // The file from the press goes on; the recognizer reads the mic instead of the feed.
                startRecognizer(feed = false)
                return
            }
            if (!dictation) end()
        }

        // -------------------------------------------------------- feed

        private fun startFeed(write: ParcelFileDescriptor) {
            val out = ParcelFileDescriptor.AutoCloseOutputStream(write)
            val q = LinkedBlockingQueue<ByteArray>(FEED_QUEUE)
            feedOut = out
            feedQueue = q
            feedThread = Thread({
                try {
                    while (true) {
                        val b = q.poll(500, TimeUnit.MILLISECONDS) ?: if (feedOut == null) break else continue
                        if (b.isEmpty()) break
                        out.write(b)
                    }
                } catch (_: IOException) {
                    // The recognizer closed its end: stop feeding, keep recording.
                } catch (_: InterruptedException) {
                } finally {
                    runCatching { out.close() }
                }
            }, "capture-feed").also { it.start() }
        }

        private fun stopFeed() {
            val q = feedQueue ?: return
            feedQueue = null
            feedOut = null
            q.clear()
            q.offer(ByteArray(0))
        }

        // -------------------------------------------------------- recording

        @SuppressLint("MissingPermission")
        private fun startRecording(): Boolean {
            val rate = WavWriter.SAMPLE_RATE
            val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (min <= 0) return false
            val r = try {
                AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, maxOf(min * 2, rate))
            } catch (_: Exception) {
                return false
            }
            if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); return false }
            val w = try { WavWriter(file) } catch (_: IOException) { r.release(); return false }
            try {
                r.startRecording()
            } catch (_: Exception) {
                r.release(); w.close(); file.delete(); return false
            }
            record = r
            writer = w
            running = true
            // The controller journals the file now: a kill from here on still leaves it recoverable.
            runCatching { listener.onRecording(audioId, file.name) }
            readThread = Thread({
                val buf = ByteArray(READ_BYTES)
                while (running) {
                    val n = r.read(buf, 0, buf.size)
                    if (n > 0) {
                        runCatching { w.append(buf, 0, n) }
                        feedQueue?.offer(buf.copyOf(n))
                    } else if (n < 0) break
                }
            }, "capture-record").also { it.start() }
            return true
        }

        /** Stop and finish the file; null when deleted or empty. Runs off the main thread when it hashes. */
        private fun stopRecording(delete: Boolean): CapturedAudio? {
            val r = record ?: return null
            running = false
            runCatching { readThread?.join(1_000) }
            runCatching { r.stop() }
            r.release()
            record = null
            val w = writer ?: return null
            writer = null
            val info = runCatching { w.finish() }.getOrNull()
            if (delete || info == null || info.dataBytes == 0L) {
                file.delete()
                return null
            }
            return CapturedAudio(audioId, file.name, info.sha256, info.bytes, info.durationMs)
        }

        private fun end() {
            if (ended) return
            ended = true
            capJob?.cancel()
            recognizer?.cancel()
            stopFeed()
            scope.launch(Dispatchers.Main) {
                val audio = withContext(Dispatchers.IO) { stopRecording(delete = false) }
                listener.onEnded(MicResult(
                    transcript = transcript.ifBlank { partial },
                    language = LANGUAGE,
                    audio = audio,
                    audioReason = if (audio == null) reason ?: AudioReason.ERROR else null,
                ))
            }
        }
    }

    companion object {
        /** 40 ms of 16 kHz mono 16-bit audio per read. */
        private const val READ_BYTES = 1_280
        /** About 10 seconds of feed held while the recognizer is slow; chunks past that are dropped. */
        private const val FEED_QUEUE = 256
    }
}
