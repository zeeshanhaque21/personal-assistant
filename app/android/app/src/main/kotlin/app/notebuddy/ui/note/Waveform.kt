package app.notebuddy.ui.note

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import app.notebuddy.domain.SpeakerSegment
import app.notebuddy.ui.Format
import app.notebuddy.ui.theme.NoteBuddyTheme
import app.notebuddy.ui.theme.speaker
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Streams a PCM WAV once and returns [buckets] normalized loudness values (0..1). */
object WavPeaks {
    fun compute(path: String, buckets: Int = 240): FloatArray? = runCatching {
        DataInputStream(BufferedInputStream(FileInputStream(File(path)), 1 shl 16)).use { input ->
            fun int32(): Int = Integer.reverseBytes(input.readInt())
            fun int16(): Int = java.lang.Short.reverseBytes(input.readShort()).toInt()
            fun tag(): String = String(ByteArray(4).also { input.readFully(it) }, Charsets.US_ASCII)

            require(tag() == "RIFF")
            int32()
            require(tag() == "WAVE")
            var format = 1
            var channels = 1
            var bits = 16
            var dataSize = -1L
            while (dataSize < 0) {
                val id = tag()
                val size = int32().toLong() and 0xFFFFFFFFL
                when (id) {
                    "fmt " -> {
                        format = int16()
                        channels = int16()
                        int32() // sample rate
                        int32() // byte rate
                        int16() // block align
                        bits = int16()
                        input.skipBytes((size - 16).toInt().coerceAtLeast(0))
                    }
                    "data" -> dataSize = size
                    else -> input.skipBytes((size + (size and 1)).toInt())
                }
            }
            if (format == 0xFFFE) format = if (bits == 32) 3 else 1
            val bytesPerSample = bits / 8
            val frameBytes = bytesPerSample * channels
            val frames = dataSize / frameBytes
            require(frames > 0)
            val perBucket = max(1L, frames / buckets)
            val out = FloatArray(buckets)
            val buf = ByteArray(frameBytes * 4096)
            var frame = 0L
            var sumSq = 0.0
            var peak = 0f
            var inBucket = 0L
            var bucket = 0
            while (frame < frames && bucket < buckets) {
                val want = (minOf(frames - frame, 4096L) * frameBytes).toInt()
                var read = 0
                while (read < want) {
                    val r = input.read(buf, read, want - read)
                    if (r <= 0) break
                    read += r
                }
                if (read < frameBytes) break
                var i = 0
                while (i + frameBytes <= read) {
                    val v: Float = when {
                        format == 3 && bits == 32 -> Float.fromBits(
                            (buf[i].toInt() and 0xFF) or ((buf[i + 1].toInt() and 0xFF) shl 8) or
                                ((buf[i + 2].toInt() and 0xFF) shl 16) or (buf[i + 3].toInt() shl 24),
                        )
                        bits == 8 -> ((buf[i].toInt() and 0xFF) - 128) / 128f
                        bits == 16 -> ((buf[i].toInt() and 0xFF) or (buf[i + 1].toInt() shl 8)) / 32768f
                        bits == 24 -> ((buf[i].toInt() and 0xFF) or ((buf[i + 1].toInt() and 0xFF) shl 8) or (buf[i + 2].toInt() shl 16)) / 8388608f
                        bits == 32 -> ((buf[i].toInt() and 0xFF) or ((buf[i + 1].toInt() and 0xFF) shl 8) or
                            ((buf[i + 2].toInt() and 0xFF) shl 16) or (buf[i + 3].toInt() shl 24)) / 2147483648f
                        else -> 0f
                    }
                    val a = kotlin.math.abs(v)
                    sumSq += a * a
                    if (a > peak) peak = a
                    inBucket++
                    frame++
                    if (inBucket == perBucket) {
                        out[bucket] = sqrt(sumSq / inBucket).toFloat() * 0.9f + peak * 0.1f
                        bucket++
                        sumSq = 0.0
                        peak = 0f
                        inBucket = 0
                        if (bucket >= buckets) break
                    }
                    i += frameBytes
                }
            }
            // Normalize to the 95th percentile so one loud spike does not flatten everything, then
            // expand slightly so pauses read as dips.
            val ref = out.sorted()[(out.size * 0.95f).toInt().coerceAtMost(out.lastIndex)].takeIf { it > 0f } ?: 1f
            for (k in out.indices) out[k] = (out[k] / ref).coerceIn(0f, 1f).let { it * it.pow(0.35f) }
            out
        }
    }.getOrNull()
}

@Composable
fun rememberPeaks(path: String?): FloatArray? {
    val peaks by produceState<FloatArray?>(null, path) {
        value = path?.let { withContext(Dispatchers.IO) { WavPeaks.compute(it) } }
    }
    return peaks
}

/**
 * Bar waveform, colored by who is speaking at each point. Played bars are solid, the rest dimmed.
 * Tap or drag to seek; TalkBack can set the position directly.
 */
@Composable
fun Waveform(
    peaks: FloatArray?,
    progress: Float,
    durationMs: Long,
    segments: List<SpeakerSegment>,
    onSeek: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = NoteBuddyTheme.colors
    val seek by rememberUpdatedState(onSeek)
    Canvas(
        modifier
            .semantics {
                contentDescription = "Playback position"
                stateDescription = "${Format.durationSpoken((durationMs * progress).toLong())} of ${Format.durationSpoken(durationMs)}"
                progressBarRangeInfo = ProgressBarRangeInfo(progress, 0f..1f)
                setProgress { seek(it); true }
            }
            .pointerInput(Unit) { detectTapGestures { seek((it.x / size.width).coerceIn(0f, 1f)) } }
            .pointerInput(Unit) {
                detectHorizontalDragGestures { change, _ -> seek((change.position.x / size.width).coerceIn(0f, 1f)) }
            },
    ) {
        val barW = 3.dp.toPx()
        val gap = 2.dp.toPx()
        val n = ((size.width + gap) / (barW + gap)).toInt().coerceAtLeast(1)
        val step = (size.width - barW) / (n - 1).coerceAtLeast(1)
        val minH = 3.dp.toPx()
        for (i in 0 until n) {
            val f = (i + 0.5f) / n
            val amp = if (peaks == null || peaks.isEmpty()) {
                0f
            } else {
                val from = (i * peaks.size / n).coerceIn(0, peaks.lastIndex)
                val to = ((i + 1) * peaks.size / n).coerceIn(from + 1, peaks.size)
                var m = 0f
                for (k in from until to) m = max(m, peaks[k])
                m
            }
            val h = max(minH, amp * size.height)
            val t = (durationMs * f).toLong()
            val color: Color = segments.firstOrNull { t >= it.startMs && t < it.endMs }?.let { c.speaker(it.speakerId) } ?: c.accent
            val played = f <= progress
            drawRoundRect(
                color = if (played) color else color.copy(alpha = if (c.isDark) 0.30f else 0.28f),
                topLeft = Offset(i * step, (size.height - h) / 2f),
                size = Size(barW, h),
                cornerRadius = CornerRadius(barW / 2f, barW / 2f),
            )
        }
    }
}
