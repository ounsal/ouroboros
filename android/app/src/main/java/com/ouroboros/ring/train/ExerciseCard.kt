package com.ouroboros.ring.train

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.pierfrancescosoffritti.androidyoutubeplayer.core.player.PlayerConstants
import com.pierfrancescosoffritti.androidyoutubeplayer.core.player.YouTubePlayer
import com.pierfrancescosoffritti.androidyoutubeplayer.core.player.listeners.AbstractYouTubePlayerListener
import com.pierfrancescosoffritti.androidyoutubeplayer.core.player.options.IFramePlayerOptions
import com.pierfrancescosoffritti.androidyoutubeplayer.core.player.views.YouTubePlayerView

fun isOnline(context: Context): Boolean {
    val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
    val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
    return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
}

/**
 * The YouTube IFrame player in an AndroidView, bound to the screen's
 * lifecycle (paused on stop, released when it leaves composition). The
 * video streams from its public source; nothing is downloaded.
 */
@Composable
fun YouTubeDemo(
    videoId: String,
    modifier: Modifier = Modifier,
    onError: () -> Unit = {},
    onEnded: () -> Unit = {},
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val errorCb by rememberUpdatedState(onError)
    val endedCb by rememberUpdatedState(onEnded)
    AndroidView(
        modifier = modifier.fillMaxWidth().aspectRatio(16f / 9f),
        factory = { ctx ->
            YouTubePlayerView(ctx).apply {
                enableAutomaticInitialization = false
                lifecycle.addObserver(this)
                val options = IFramePlayerOptions.Builder(ctx).controls(1).rel(0).build()
                initialize(object : AbstractYouTubePlayerListener() {
                    override fun onReady(youTubePlayer: YouTubePlayer) {
                        youTubePlayer.cueVideo(videoId, 0f)
                    }
                    override fun onError(youTubePlayer: YouTubePlayer, error: PlayerConstants.PlayerError) {
                        errorCb()
                    }
                    override fun onStateChange(youTubePlayer: YouTubePlayer, state: PlayerConstants.PlayerState) {
                        if (state == PlayerConstants.PlayerState.ENDED) endedCb()
                    }
                }, true, options)
            }
        },
        onRelease = { view ->
            lifecycle.removeObserver(view)
            view.release()
        },
    )
}

/** Target line: "3 x 6-8 at 100 kg, RIR 1-3". */
fun targetLine(ex: TrainExercise): String {
    val t = ex.target
    val sets = ex.targetSets.takeIf { it > 0 }
    val work = if (ex.isDistance) {
        LoadSteps.show(t?.distanceM ?: ex.distanceM) + " m"
    } else {
        val lo = t?.repMin ?: ex.repMin
        val hi = t?.repMax ?: ex.repMax
        if (lo != null && hi != null && lo != hi) "$lo-$hi" else (hi ?: lo)?.toString() ?: "?"
    }
    val side = if (ex.perSide) " per side" else ""
    val load = when {
        ex.isBodyweight -> "bodyweight"
        t?.displayLoad != null -> "at " + LoadSteps.show(t.displayLoad) + " " + (t.displayUnit ?: "kg")
        t?.loadKg != null -> "at " + LoadSteps.show(t.loadKg) + " kg"
        else -> "load: you set it"
    }
    val rir = if (t?.rirMin != null && t.rirMax != null) ", RIR ${t.rirMin}-${t.rirMax}" else ""
    return (if (sets != null) "$sets x " else "") + work + side + " " + load + rir
}

fun setLine(s: LoggedSet, ex: TrainExercise?): String {
    val load = if (s.loadValue != null && (s.loadValue > 0 || ex?.isBodyweight != true)) LoadSteps.show(s.loadValue) + " " + s.unit else "bodyweight"
    val work = if (s.distanceM != null) LoadSteps.show(s.distanceM) + " m" else (s.reps?.toString() ?: "?") + " reps"
    val rir = s.rir?.let { ", $it left" } ?: ""
    return "Set ${s.setIndex}: $load, $work$rir"
}

/**
 * One exercise, opened inside the Train tab: demo video (or the drawn
 * figure when offline, on a player error, or while a rejected video waits
 * for a replacement), three cues, channel and reason, last time's sets and
 * today's, and the logging buttons.
 */
@Composable
fun ExerciseCard(
    ex: TrainExercise,
    loggedToday: List<LoggedSet>,
    canLog: Boolean,
    videoRejected: Boolean,
    onBack: () -> Unit,
    suggestion: SetValues?,
    listening: Boolean,
    onDone: () -> Unit,
    onMic: () -> Unit,
    onTap: () -> Unit,
    onRejectVideo: () -> Unit,
) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    var playerFailed by remember(ex.id) { mutableStateOf(false) }
    val online = remember(ex.id) { isOnline(context) }
    val videoId = ex.video?.youtubeId
    val showVideo = videoId != null && online && !playerFailed && !videoRejected && ex.video.state != "waiting"

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Spacer(Modifier.height(8.dp))
        TextButton(onClick = onBack) { Text("< Back") }
        Text(ex.name, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
        Text(targetLine(ex), style = MaterialTheme.typography.bodyLarge)
        if (canLog && suggestion != null) {
            // The next set, prefilled: one tap on Done or "done" / "record" by voice logs it as shown.
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Next: set ${suggestion.setIndex}", style = MaterialTheme.typography.titleMedium)
                    Text(suggestionLine(suggestion, ex), style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.SemiBold)
                    Button(onClick = onDone, modifier = Modifier.fillMaxWidth().height(56.dp)) { Text("Done") }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = onTap, modifier = Modifier.weight(1f)) { Text("Edit") }
                        OutlinedButton(onClick = onMic, modifier = Modifier.weight(1f)) {
                            Text(if (listening) "Listening..." else "Voice")
                        }
                    }
                    Text("Say \"done\" or \"record\" to log it as shown, or say the set: \"25 pounds, 8 reps, 3 left\".",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onPrimaryContainer)
                }
            }
        }
        ex.target?.reason?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        if (showVideo) {
            YouTubeDemo(videoId!!, onError = { playerFailed = true })
        } else {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Figure(ex.figure)
                    Text(
                        when {
                            videoRejected || ex.video?.state == "waiting" -> "Video set aside; a new one comes with the next program version."
                            videoId == null -> "No demo video yet."
                            !online -> "Offline: the drawn figure stands in for the video."
                            else -> "The video did not play; the drawn figure stands in."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        ex.cues.take(3).forEachIndexed { i, c -> Text("${i + 1}. $c", style = MaterialTheme.typography.bodyLarge) }
        ex.guide?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        ex.video?.let { v ->
            if (v.channel != null || v.reason != null) {
                Text(
                    listOfNotNull(v.channel, v.reason).joinToString(": "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (videoId != null && !videoRejected && ex.video.state != "waiting") {
            TextButton(onClick = onRejectVideo) { Text("Not this video") }
        }

        if (loggedToday.isNotEmpty()) {
            Text("Today", style = MaterialTheme.typography.titleMedium)
            loggedToday.sortedBy { it.setIndex }.forEach { Text(setLine(it, ex), style = MaterialTheme.typography.bodyMedium) }
        }
        Text("Last time", style = MaterialTheme.typography.titleMedium)
        if (ex.last.isEmpty()) {
            Text("No sets yet.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            ex.last.sortedBy { it.setIndex }.forEach { Text(setLine(it, ex), style = MaterialTheme.typography.bodyMedium) }
        }
        Spacer(Modifier.height(24.dp))
    }
}
