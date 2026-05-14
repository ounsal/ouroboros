package com.ouroboros.ring.journal

import android.Manifest
import android.content.pm.PackageManager
import android.speech.SpeechRecognizer
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Reusable voice-capture composable. Owns the RECORD_AUDIO permission
 * dance, the SpeechRecognizer flow, and the live-partial display.
 *
 * Three callback surfaces:
 *   - [onAccept] -- user tapped "Use this" with a non-empty transcript
 *   - [onSkip]   -- user wants to move past this prompt without saying anything
 *   - [onCancel] -- back out of the capture entirely (only standalone use)
 *
 * Used directly by [JournalScreen] (free-form journal) and step-by-step
 * inside [OnboardingScreen].
 */
@Composable
fun JournalCapture(
    title: String,
    prompt: String,
    onAccept: (String) -> Unit,
    onSkip: (() -> Unit)? = null,
    onCancel: (() -> Unit)? = null,
    stepLabel: String? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var permissionGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    val permLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted -> permissionGranted = granted }

    var listening by remember { mutableStateOf(false) }
    var partial by remember { mutableStateOf("") }
    var accumulated by remember { mutableStateOf("") }
    var finalText by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var listenJob by remember { mutableStateOf<Job?>(null) }
    var userStopped by remember { mutableStateOf(false) }

    fun runOneSession() {
        listenJob = scope.launch {
            SpeechIn.listen(context).collectLatest { ev ->
                when (ev) {
                    is SpeechEvent.Partial -> partial = ev.text
                    is SpeechEvent.Final -> {
                        // Append this session's transcript to running total.
                        val piece = ev.text.ifBlank { partial }.trim()
                        if (piece.isNotEmpty()) {
                            accumulated = (accumulated + " " + piece).trim()
                        }
                        partial = ""
                        if (userStopped) {
                            finalText = accumulated
                            listening = false
                        } else {
                            // Recognizer auto-stopped on silence -- restart so the
                            // user can keep going as long as they want. Brief delay
                            // avoids ERROR_RECOGNIZER_BUSY on tight back-to-back
                            // restarts.
                            delay(150)
                            runOneSession()
                        }
                    }
                    is SpeechEvent.Error -> {
                        // NO_MATCH and SPEECH_TIMEOUT are silent end-of-session;
                        // restart unless the user stopped. Other errors are real.
                        val recoverable = ev.code == SpeechRecognizer.ERROR_NO_MATCH ||
                            ev.code == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ||
                            ev.code == SpeechRecognizer.ERROR_RECOGNIZER_BUSY
                        if (recoverable && !userStopped) {
                            delay(250)
                            runOneSession()
                        } else {
                            error = ev.message
                            finalText = accumulated
                            listening = false
                        }
                    }
                    SpeechEvent.EndOfSpeech -> { /* ignored -- handled by Final/Error */ }
                    SpeechEvent.BeginningOfSpeech -> { /* ignored */ }
                    SpeechEvent.ReadyForSpeech -> { /* ignored */ }
                }
            }
        }
    }

    fun startListening() {
        if (!permissionGranted) {
            permLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        if (!SpeechIn.isAvailable(context)) {
            error = "No speech recognizer on this device. Install Google's offline pack in system settings."
            return
        }
        partial = ""
        accumulated = ""
        finalText = ""
        error = null
        userStopped = false
        listening = true
        runOneSession()
    }

    fun stopListening() {
        userStopped = true
        listenJob?.cancel()
        listenJob = null
        listening = false
        // Take whatever we have. Partial may contain words from the in-flight
        // session that hadn't fired Final yet.
        val tail = partial.trim()
        finalText = if (tail.isNotEmpty() && !accumulated.endsWith(tail))
            (accumulated + " " + tail).trim()
        else accumulated
    }

    LaunchedEffect(Unit) {
        // Re-check permission on entry in case the user granted it from settings.
        permissionGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }

    Box(modifier = Modifier.fillMaxSize().padding(20.dp)) {
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            stepLabel?.let {
                Text(
                    it.uppercase(),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
            Text(prompt, style = MaterialTheme.typography.bodyLarge)

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    when {
                        listening -> {
                            Text("Listening - tap Stop when you're done", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                            val running = listOf(accumulated, partial).filter { it.isNotBlank() }.joinToString(" ").trim()
                            Text(
                                if (running.isNotBlank()) running else "Speak whenever you're ready. Pauses are fine.",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        finalText.isNotBlank() -> {
                            Text("Heard:", style = MaterialTheme.typography.labelMedium)
                            Text(finalText, style = MaterialTheme.typography.bodyLarge)
                        }
                        else -> {
                            Text(
                                "Tap Record and speak. Audio stays on this device. Pauses won't end the recording -- tap Stop when you're done.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    error?.let {
                        Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                    }
                }
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!listening && finalText.isBlank()) {
                    Button(onClick = { startListening() }, modifier = Modifier.weight(1f)) {
                        Text(if (permissionGranted) "Record" else "Grant mic")
                    }
                } else if (listening) {
                    Button(onClick = { stopListening() }, modifier = Modifier.weight(1f)) {
                        Text("Stop")
                    }
                } else {
                    OutlinedButton(
                        onClick = { partial = ""; finalText = ""; error = null; startListening() },
                        modifier = Modifier.weight(1f),
                    ) { Text("Re-record") }
                    Button(
                        onClick = { onAccept(finalText) },
                        modifier = Modifier.weight(1f),
                    ) { Text("Use this") }
                }
            }

            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (onSkip != null) {
                    TextButton(onClick = onSkip) { Text("Skip") }
                }
                Spacer(Modifier.weight(1f))
                if (onCancel != null) {
                    TextButton(onClick = onCancel) { Text("Cancel") }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}
