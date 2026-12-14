package com.ouroboros.ring.capture

/** The recognizers a mic session may use. */
enum class RecognizerKind {
    /** SpeechRecognizer.createOnDeviceSpeechRecognizer (Android 12+, when the phone has one). */
    ON_DEVICE,
    /** The default recognizer reading the mic itself with EXTRA_PREFER_OFFLINE (the Train tab's path). */
    DEFAULT_OFFLINE,
    /** No recognizer: the file alone, transcribed by the GPU. */
    NONE,
}

/** How one mic session runs: which recognizer, whether it reads the app's recording, whether a file is kept. */
data class RecognizerPlan(
    val recognizer: RecognizerKind,
    /** The recognizer reads the app's own recording through a pipe (EXTRA_AUDIO_SOURCE, Android 13+). */
    val feed: Boolean,
    /** The WAV file is recorded from the press (true in every plan: review round 2, finding 2). */
    val record: Boolean,
)

/**
 * Which recognizer hears what (review round 1, finding 4), and the file
 * (review round 2, finding 2):
 *
 *  - The WAV starts at the press, always, for every utterance: `record` is
 *    true in every plan, so no opening is lost when a short utterance turns
 *    into a dictation.
 *  - With an on-device recognizer (SpeechRecognizer.isOnDeviceRecognitionAvailable):
 *    a short utterance and the opening of a dictation use it. On Android 13+
 *    it reads the app's recording (one stream gives the file and the words);
 *    on 12 it reads the mic beside the recording, and a dictation started by
 *    a long press records with no recognizer.
 *  - Without one: a short utterance keeps the default recognizer with
 *    EXTRA_PREFER_OFFLINE on the mic (the path the Train tab shipped), the
 *    recording running beside it, and the Settings status line says so. A
 *    dictation feeds no recognizer at all: the file goes to the GPU.
 *  - A dictation feeds a recognizer only for its first [CLASSIFY_MS] (the
 *    words that classify it), and only the on-device one. A short session
 *    that turns into a dictation in DEFAULT_OFFLINE mode drops that
 *    recognizer at once; the recording from the press goes on.
 *  - The opening phrase (`dictation for <project>`) turns a short session
 *    into a dictation on every path, the default recognizer's included
 *    (round 3, finding 4): the controller switches before the short session
 *    can end, the recognizer stops hearing at once (mayHear), and the file
 *    from the press goes on until his Stop.
 *
 * Plain Kotlin: the Recorder asks it, the tests drive it.
 */
object RecognizerPolicy {
    /** The opening of a dictation the device may hear (the router's dictation_min_s default). */
    const val CLASSIFY_MS = 20_000L

    fun plan(dictation: Boolean, onDeviceAvailable: Boolean, canFeed: Boolean): RecognizerPlan = when {
        onDeviceAvailable && canFeed -> RecognizerPlan(RecognizerKind.ON_DEVICE, feed = true, record = true)
        dictation -> RecognizerPlan(RecognizerKind.NONE, feed = false, record = true)
        onDeviceAvailable -> RecognizerPlan(RecognizerKind.ON_DEVICE, feed = false, record = true)
        else -> RecognizerPlan(RecognizerKind.DEFAULT_OFFLINE, feed = false, record = true)
    }

    /**
     * May [kind] keep hearing a session [elapsedMs] in? A dictation only
     * while it is on-device and inside its first [CLASSIFY_MS].
     */
    fun mayHear(kind: RecognizerKind, dictation: Boolean, elapsedMs: Long): Boolean = when (kind) {
        RecognizerKind.NONE -> false
        RecognizerKind.DEFAULT_OFFLINE -> !dictation
        RecognizerKind.ON_DEVICE -> !dictation || elapsedMs < CLASSIFY_MS
    }

    /** The Settings status line. */
    fun statusLine(onDeviceAvailable: Boolean): String =
        if (onDeviceAvailable) "Speech: on-device recognizer. Dictations: the first 20 s heard on the phone, the rest by the GPU only."
        else "Speech: no on-device recognizer on this phone. Short phrases use the default recognizer " +
            "(offline preferred); say \"dictation for\" a project or talk past 20 s to dictate; dictations go to the GPU only."
}
