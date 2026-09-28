package app.notebuddy.ui.note

import android.media.AudioAttributes
import android.media.MediaPlayer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import java.io.File

/** MediaPlayer wrapped as Compose state. Position updates every frame while playing. */
@Stable
class PlayerState internal constructor(knownDurationMs: Long) {
    var ready by mutableStateOf(false)
        internal set
    var error by mutableStateOf<String?>(null)
        internal set
    var playing by mutableStateOf(false)
        internal set
    var positionMs by mutableLongStateOf(0L)
        internal set
    var durationMs by mutableLongStateOf(knownDurationMs)
        internal set
    var speed by mutableFloatStateOf(1f)
        private set

    internal var player: MediaPlayer? = null

    val progress: Float get() = if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f

    fun toggle() {
        val p = player ?: return
        if (!ready) return
        if (playing) {
            p.pause()
            playing = false
        } else {
            if (positionMs >= durationMs - 80) seekTo(0)
            p.start()
            if (speed != 1f) p.playbackParams = p.playbackParams.setSpeed(speed)
            playing = true
        }
    }

    fun pause() {
        if (playing) {
            player?.pause()
            playing = false
        }
    }

    fun seekTo(ms: Long) {
        val target = ms.coerceIn(0L, durationMs.coerceAtLeast(0L))
        player?.seekTo(target, MediaPlayer.SEEK_CLOSEST)
        positionMs = target
    }

    fun seekToFraction(f: Float) = seekTo((durationMs * f.coerceIn(0f, 1f)).toLong())

    fun skip(deltaMs: Long) = seekTo(positionMs + deltaMs)

    fun cycleSpeed() {
        speed = when (speed) {
            1f -> 1.5f
            1.5f -> 2f
            else -> 1f
        }
        val p = player
        if (playing && p != null) p.playbackParams = p.playbackParams.setSpeed(speed)
    }
}

@Composable
fun rememberPlayer(path: String?, knownDurationMs: Long): PlayerState {
    val state = remember(path) { PlayerState(knownDurationMs) }
    DisposableEffect(path) {
        if (path == null) return@DisposableEffect onDispose {}
        val mp = MediaPlayer()
        try {
            if (!File(path).exists()) throw IllegalStateException("missing")
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            mp.setDataSource(path)
            mp.setOnPreparedListener {
                if (it.duration > 0) state.durationMs = it.duration.toLong()
                state.ready = true
            }
            mp.setOnCompletionListener {
                state.playing = false
                state.positionMs = state.durationMs
            }
            mp.setOnErrorListener { _, _, _ ->
                state.playing = false
                state.error = "This recording could not be played."
                true
            }
            mp.prepareAsync()
            state.player = mp
        } catch (e: Exception) {
            state.error = "The audio file for this note is missing."
            mp.release()
        }
        onDispose {
            state.player = null
            state.playing = false
            mp.release()
        }
    }
    LaunchedEffect(state, state.playing) {
        while (state.playing) {
            withFrameMillis { }
            state.player?.let { if (state.playing) state.positionMs = it.currentPosition.toLong() }
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { state.pause() }
    return state
}
