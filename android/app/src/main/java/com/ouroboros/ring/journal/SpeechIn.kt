package com.ouroboros.ring.journal

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import java.util.Locale

/**
 * Coroutine-flow wrapper around Android [SpeechRecognizer].
 *
 * Each call to [listen] starts a fresh recognition session and emits a
 * [SpeechEvent] stream. Cancelling the flow cancels and frees the
 * recognizer. We pass `EXTRA_PREFER_OFFLINE = true` so audio doesn't
 * leave the device when an offline pack is installed -- matches the
 * privacy invariant that ring data never goes off-device.
 *
 * SpeechRecognizer methods MUST be called on the main thread, hence the
 * `mainHandler.post { ... }` shells inside the Flow body.
 *
 * BIG BRAIN capture (plan bigbrain-app, D9): on Android 13 and later the
 * recognizer can read the app's own recording instead of the microphone.
 * [SpeechIn.listen] takes the read end of a pipe as `audioSource`, fed
 * 16 kHz mono 16-bit PCM by the one AudioRecord owner (capture/Recorder),
 * so the WAV file and the transcript come from one stream.
 */
sealed interface SpeechEvent {
    data object ReadyForSpeech : SpeechEvent
    data object BeginningOfSpeech : SpeechEvent
    data class Partial(val text: String) : SpeechEvent
    data class Final(val text: String) : SpeechEvent
    data class Error(val code: Int, val message: String) : SpeechEvent
    data object EndOfSpeech : SpeechEvent
}

object SpeechIn {

    fun isAvailable(context: Context): Boolean =
        SpeechRecognizer.isRecognitionAvailable(context.applicationContext)

    fun listen(
        context: Context,
        languageTag: String = Locale.getDefault().toLanguageTag(),
        /**
         * Short utterances (one set between sets): skip the three journal
         * silence extras so the recognizer ends on its default short pause.
         */
        shortUtterance: Boolean = false,
        /**
         * Android 13+: read audio from this pipe (16 kHz mono PCM 16-bit)
         * instead of the microphone. Ignored below Android 13.
         */
        audioSource: ParcelFileDescriptor? = null,
        /**
         * BIG BRAIN capture: use SpeechRecognizer.createOnDeviceSpeechRecognizer
         * (Android 12+), so the audio never leaves the phone. The caller checks
         * [onDeviceAvailable] first (capture/RecognizerPolicy).
         */
        onDevice: Boolean = false,
    ): Flow<SpeechEvent> = callbackFlow {
        val app = context.applicationContext
        val mainHandler = Handler(Looper.getMainLooper())
        var recognizer: SpeechRecognizer? = null

        // Defaults are tuned for short voice queries (~1.5s silence = end).
        // For journal-length answers we want the user to think between
        // sentences, so bump the silence windows aggressively. Combined with
        // JournalCapture's auto-restart loop, the user gets effectively
        // unbounded recording until they tap Stop.
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            if (audioSource != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, audioSource)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, FEED_SAMPLE_RATE)
            }
            if (!shortUtterance) {
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 15_000L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 3_000L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2_500L)
            }
        }

        val listener = object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { trySend(SpeechEvent.ReadyForSpeech) }
            override fun onBeginningOfSpeech() { trySend(SpeechEvent.BeginningOfSpeech) }
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() { trySend(SpeechEvent.EndOfSpeech) }
            override fun onError(error: Int) {
                trySend(SpeechEvent.Error(error, errorMessage(error)))
                close()
            }
            override fun onResults(results: Bundle?) {
                val text = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull().orEmpty()
                trySend(SpeechEvent.Final(text))
                close()
            }
            override fun onPartialResults(partial: Bundle?) {
                val text = partial
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull().orEmpty()
                if (text.isNotBlank()) trySend(SpeechEvent.Partial(text))
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        }

        mainHandler.post {
            val r = if (onDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(app)
            } else {
                SpeechRecognizer.createSpeechRecognizer(app)
            }
            recognizer = r
            r.setRecognitionListener(listener)
            r.startListening(intent)
        }

        awaitClose {
            mainHandler.post {
                runCatching { recognizer?.stopListening() }
                runCatching { recognizer?.cancel() }
                runCatching { recognizer?.destroy() }
                recognizer = null
            }
        }
    }

    /** The feed format the capture Recorder writes into [listen]'s audioSource. */
    const val FEED_SAMPLE_RATE = 16_000

    /** True when the phone has an on-device recognizer (Android 12+ and SpeechRecognizer says so). */
    fun onDeviceAvailable(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context.applicationContext) }.getOrDefault(false)

    /** True when this Android can feed the recognizer from the app's recording (EXTRA_AUDIO_SOURCE). */
    fun canFeed(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

    fun errorMessage(code: Int): String = when (code) {
        SpeechRecognizer.ERROR_AUDIO -> "Audio recording error"
        SpeechRecognizer.ERROR_CLIENT -> "Client side error"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission missing"
        SpeechRecognizer.ERROR_NETWORK -> "Network error"
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Network timeout"
        SpeechRecognizer.ERROR_NO_MATCH -> "No speech recognized"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Recognizer busy"
        SpeechRecognizer.ERROR_SERVER -> "Server error"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Speech timeout (silence)"
        else -> "Unknown error ($code)"
    }
}
