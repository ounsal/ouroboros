package com.ouroboros.ring.audio

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.UUID

/**
 * Process-wide TextToSpeech wrapper. The engine is lazily initialized on
 * the first [init] call and lives until process death. Two state flows
 * back the UI: [state] tracks engine readiness, [speaking] tracks whether
 * an utterance is currently being rendered.
 *
 * Voice selection prefers offline voices for the active locale so the
 * morning readout works with no network -- matches the privacy invariant
 * that ring data never leaves the user's phone.
 */
object SpeechOut {

    sealed interface State {
        object Idle : State
        object Initializing : State
        object Ready : State
        data class Failed(val message: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    private val _speaking = MutableStateFlow(false)
    val speaking: StateFlow<Boolean> = _speaking.asStateFlow()

    @Volatile private var tts: TextToSpeech? = null

    private const val TAG = "Ouroboros.tts"

    /**
     * Engine packages we'll try in order. Pinning to a specific engine
     * sidesteps the per-Android-user `tts_default_synth` setting, which
     * doesn't transfer between profiles on Samsung devices -- the app may
     * land in a secondary user (uid 95xxxxx) where the user-0 default is
     * meaningless.
     */
    private val ENGINE_CANDIDATES = listOf(
        "com.samsung.SMT",          // Samsung text-to-speech (pre-installed on Galaxy)
        "com.google.android.tts",   // Speech Services by Google
    )

    private fun installedEngine(context: Context): String? {
        val pm = context.packageManager
        return ENGINE_CANDIDATES.firstOrNull { pkg ->
            runCatching { pm.getApplicationInfo(pkg, 0).enabled }.getOrDefault(false)
        }
    }

    fun init(context: Context) {
        val current = _state.value
        if (current is State.Ready || current is State.Initializing) return
        _state.value = State.Initializing
        val app = context.applicationContext
        android.util.Log.i(TAG, "init() requested")
        val pinnedEngine = installedEngine(app)
        android.util.Log.i(TAG, "pinned engine: ${pinnedEngine ?: "(default)"}")
        // Build the engine first, store the reference, THEN install the
        // init listener via constructor. The constructor returns before the
        // callback fires (it's queued on the main looper), so by the time
        // the listener runs, [tts] is already assigned. The closure also
        // closes over a local fallback in case Samsung surprises us.
        lateinit var engineRef: TextToSpeech
        val listener = TextToSpeech.OnInitListener { status ->
            android.util.Log.i(TAG, "init callback status=$status")
            if (status == TextToSpeech.SUCCESS) {
                val t = tts ?: engineRef
                val langResult = t.setLanguage(Locale.getDefault())
                android.util.Log.i(TAG, "setLanguage ${Locale.getDefault()} -> $langResult")
                if (langResult == TextToSpeech.LANG_MISSING_DATA || langResult == TextToSpeech.LANG_NOT_SUPPORTED) {
                    // Fall back to US English so the user at least hears something.
                    t.setLanguage(Locale.US)
                    android.util.Log.w(TAG, "locale not supported, falling back to en-US")
                }
                val pref = t.voices?.firstOrNull { v -> v.locale == Locale.getDefault() && !v.isNetworkConnectionRequired }
                if (pref != null) {
                    t.voice = pref
                    android.util.Log.i(TAG, "selected voice ${pref.name}")
                }
                t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        android.util.Log.i(TAG, "utterance start id=$utteranceId")
                        _speaking.value = true
                    }
                    override fun onDone(utteranceId: String?) {
                        android.util.Log.i(TAG, "utterance done id=$utteranceId")
                        _speaking.value = false
                    }
                    @Deprecated("Old API; replaced by onError(id, code)")
                    override fun onError(utteranceId: String?) {
                        android.util.Log.w(TAG, "utterance error (legacy) id=$utteranceId")
                        _speaking.value = false
                    }
                    override fun onError(utteranceId: String?, errorCode: Int) {
                        android.util.Log.w(TAG, "utterance error id=$utteranceId code=$errorCode")
                        _speaking.value = false
                    }
                })
                _state.value = State.Ready
            } else {
                _state.value = State.Failed(
                    "TTS init failed (status=$status). Open Settings -> General management -> Text-to-speech and pick an engine.",
                )
            }
        }
        engineRef = if (pinnedEngine != null) {
            TextToSpeech(app, listener, pinnedEngine)
        } else {
            TextToSpeech(app, listener)
        }
        tts = engineRef
    }

    fun speak(text: String, flush: Boolean = true) {
        val s = _state.value
        if (s !is State.Ready) {
            android.util.Log.w(TAG, "speak() ignored, state=$s")
            return
        }
        if (text.isBlank()) {
            android.util.Log.w(TAG, "speak() ignored, blank text")
            return
        }
        val mode = if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        val id = UUID.randomUUID().toString()
        // Force the music stream so volume rocker affects it. Some Samsung
        // builds default to STREAM_NOTIFICATION which is muted in DND.
        val params = Bundle().apply {
            putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, id)
            putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, android.media.AudioManager.STREAM_MUSIC)
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1f)
        }
        val result = tts?.speak(text, mode, params, id)
        android.util.Log.i(TAG, "speak() len=${text.length} mode=$mode result=$result")
    }

    fun stop() {
        tts?.stop()
        _speaking.value = false
    }

    fun shutdown() {
        runCatching { tts?.stop(); tts?.shutdown() }
        tts = null
        _state.value = State.Idle
        _speaking.value = false
    }
}
