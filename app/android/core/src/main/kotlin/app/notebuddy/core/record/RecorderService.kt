/*
 * Foreground service holding the microphone for an in-app recording.
 *
 * The audio loop reads 16 kHz mono s16 from [android.media.AudioRecord] straight into a [WavWriter] (header kept
 * current, so a kill leaves a playable file), meters the level, and feeds the same PCM to the streaming preview.
 * The preview runs on its own thread with a small drop-on-overflow queue so a slow decode can never stall capture.
 */
package app.notebuddy.core.record

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import app.notebuddy.domain.NoteStatus
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/** The capture loop: owns the AudioRecord, the WAV file and the preview. */
internal class RecordingLoop(private val context: Context, private val session: RecordingSession) {

    private val running = AtomicBoolean(true)
    private val paused = AtomicBoolean(false)
    private val previewQueue = ArrayBlockingQueue<FloatArray>(4)
    private val previewExec = Executors.newSingleThreadExecutor { r -> Thread(r, "notebuddy-live-preview") }
    /** Written by the preview thread once the streaming model has loaded; read by the capture thread. */
    @Volatile
    private var preview: LiveTranscript? = null

    /** Milliseconds of audio captured, excluding paused time. */
    var elapsedMs = 0L
        private set

    /** The running transcript; updated by the preview thread. */
    @Volatile
    private var partial = ""

    @Volatile
    private var level = 0f

    fun start(): Boolean {
        val min = AudioRecord.getMinBufferSize(SR, CHANNEL, ENCODING)
        if (min <= 0) {
            Log.w(TAG, "16 kHz mono capture unsupported (minBufferSize=$min)")
            return false
        }
        val rec = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SR, CHANNEL, ENCODING, min * 4)
        } catch (t: Throwable) {
            Log.w(TAG, "AudioRecord unavailable", t)
            return false
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { rec.release() }
            Log.w(TAG, "AudioRecord did not initialize")
            return false
        }

        // AudioRecord alone does not guarantee the CPU keeps running the read loop once the screen is off;
        // a partial wake lock is what makes an hour-long screen-off recording reliable. Released in finally.
        val power = context.getSystemService(PowerManager::class.java)
        val wake = power?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "notebuddy:record")?.apply {
            setReferenceCounted(false)
            runCatching { acquire(MAX_RECORD_MS) }
        }

        // Building the recognizer loads a 20M-param model (~1-2 s). Doing it here would delay the first read from
        // the microphone by that much, so it happens on the preview thread and the capture starts immediately.
        previewExec.execute {
            val p = LiveTranscript(*session.modelDirs.toTypedArray()).takeIf { it.available }
            preview = p
            if (p == null) Log.i(TAG, "no streaming model; recording without live preview")
            while (running.get() || !previewQueue.isEmpty()) {
                val chunk = runCatching { previewQueue.poll(200, TimeUnit.MILLISECONDS) }.getOrNull() ?: continue
                val text = p?.accept(chunk)
                if (text != null) partial = text
            }
        }

        session.audioFile.parentFile?.mkdirs()
        val writer = WavWriter(session.audioFile, SR)
        val shorts = ShortArray(CHUNK)
        val bytes = ByteArray(CHUNK * 2)
        var startedAt = SystemClock.elapsedRealtime()
        var lastPublish = 0L

        return try {
            rec.startRecording()
            while (running.get()) {
                if (paused.get()) {
                    if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        runCatching { rec.stop() }
                        writer.flush()
                        elapsedMs += SystemClock.elapsedRealtime() - startedAt
                        RecorderHub.publish(elapsedMs, partial, 0f, paused = true)
                    }
                    SystemClock.sleep(120)
                    continue
                }
                if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    rec.startRecording()
                    startedAt = SystemClock.elapsedRealtime()
                }
                val n = rec.read(shorts, 0, CHUNK)
                if (n <= 0) {
                    SystemClock.sleep(20)
                    continue
                }
                for (i in 0 until n) {
                    val s = shorts[i].toInt()
                    bytes[i * 2] = (s and 0xFF).toByte()
                    bytes[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
                }
                writer.append(bytes, n * 2)
                var sum = 0.0
                for (i in 0 until n) {
                    val v = shorts[i] / 32768.0
                    sum += v * v
                }
                level = sqrt(sum / n).toFloat().coerceIn(0f, 1f)
                if (preview != null) {
                    val f = FloatArray(n)
                    for (i in 0 until n) f[i] = shorts[i] / 32768f
                    previewQueue.offer(f)
                }
                elapsedMs += SystemClock.elapsedRealtime() - startedAt
                startedAt = SystemClock.elapsedRealtime()
                if (elapsedMs - lastPublish >= 250L) {
                    lastPublish = elapsedMs
                    RecorderHub.publish(elapsedMs, partial, level, paused = false)
                }
            }
            writer.close()
            true
        } catch (t: Throwable) {
            Log.w(TAG, "capture failed", t)
            runCatching { writer.close() }
            false
        } finally {
            runCatching { rec.stop() }
            runCatching { rec.release() }
            runCatching { wake?.release() }
            previewExec.execute { preview?.close() }
            previewExec.shutdown()
            RecorderHub.publish(elapsedMs, partial, 0f, paused = false)
        }
    }

    fun pause() {
        paused.set(true)
    }

    fun resume() {
        paused.set(false)
    }

    fun stop() {
        running.set(false)
    }

    private companion object {
        const val TAG = "NoteBuddyRecorder"
        const val SR = 16_000
        const val CHANNEL = AudioFormat.CHANNEL_IN_MONO
        const val ENCODING = AudioFormat.ENCODING_PCM_16BIT

        /** 100 ms per read: small enough to meter smoothly, large enough to keep the syscall rate low. */
        const val CHUNK = 1_600

        /** Upper bound on one wake lock; the capture loop releases it long before this in practice. */
        const val MAX_RECORD_MS = 6 * 60 * 60 * 1_000L
    }
}

/** Foreground service that owns one [RecordingLoop]. */
class RecorderService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START
        val session = RecorderHub.session
        if (session == null) {
            // A stale action after process death: go foreground briefly so the start is legal, then quit.
            startForegroundCompat("Preparing recorder", 0L)
            stopSelf()
            return START_NOT_STICKY
        }
        when (action) {
            ACTION_PAUSE -> {
                RecorderHub.loop?.pause()
                return START_NOT_STICKY
            }
            ACTION_RESUME -> {
                RecorderHub.loop?.resume()
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                RecorderHub.loop?.stop()
                return START_NOT_STICKY
            }
        }

        if (RecorderHub.loop == null) {
            startForegroundCompat("Recording", 0L)
            val loop = RecordingLoop(this, session)
            RecorderHub.loop = loop
            Thread({
                val ok = loop.start()
                finish(session, ok)
            }, "notebuddy-recorder").start()
            notifier = Thread({ tick(session) }, "notebuddy-recorder-ui").apply { isDaemon = true; start() }
        }
        return START_NOT_STICKY
    }

    /** Completes the note and hands it to the pipeline. */
    private fun finish(session: RecordingSession, captured: Boolean) {
        val note = session.notes.current().firstOrNull { it.uid == session.noteUid }
        val bytes = session.audioFile.length()
        val error = when {
            !captured -> "Recording failed: the microphone could not be opened"
            bytes <= WavWriter.HEADER.toLong() -> "Recording failed: no audio was captured"
            else -> null
        }
        // The WAV is the ground truth: under starvation AudioRecord drops samples, so wall-clock elapsed can
        // exceed what was actually captured. Duration must match the file the pipeline will transcribe.
        val capturedMs = ((bytes - WavWriter.HEADER) / 2) * 1_000 / 16_000
        val done = note?.copy(
            status = if (error == null) NoteStatus.QUEUED else NoteStatus.FAILED,
            durationMs = capturedMs,
            audioPath = session.audioFile.absolutePath,
            error = error,
        )
        if (done != null) {
            kotlinx.coroutines.runBlocking {
                session.notes.upsert(done)
                if (error == null) session.onRecorded(done)
            }
        }
        RecorderHub.closed()
        stopForegroundCompat()
        stopSelf()
    }

    private var notifier: Thread? = null

    /**
     * Rewrites the notification once a second so elapsed time ticks without a handler loop. The capture thread
     * can tear the service down between the check and the update, and an uncaught throw here would kill the
     * process with the recording still on disk, so every update is best-effort.
     */
    private fun tick(session: RecordingSession) {
        while (RecorderHub.session === session) {
            val s = RecorderHub.state.value
            runCatching {
                startForegroundCompat(
                    if (s.paused) "Paused ${clock(s.elapsedMs)}" else "Recording ${clock(s.elapsedMs)}",
                    s.elapsedMs,
                    s.paused,
                )
            }.onFailure { Log.w(TAG, "notification update skipped", it) }
            SystemClock.sleep(1_000)
        }
    }

    private fun startForegroundCompat(text: String, elapsedMs: Long, paused: Boolean = false) {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Recording", NotificationManager.IMPORTANCE_LOW),
            )
        }
        val open = PendingIntent.getActivity(
            this, 0,
            Intent().setClassName(packageName, "app.notebuddy.MainActivity"),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val toggle = if (paused) ACTION_RESUME else ACTION_PAUSE
        val builder = NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle("Note Buddy")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(
                0,
                if (paused) "Resume" else "Pause",
                PendingIntent.getService(this, 1, action(toggle), PendingIntent.FLAG_IMMUTABLE),
            )
            .addAction(
                0,
                "Stop",
                PendingIntent.getService(this, 2, action(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE),
            )
        if (elapsedMs > 0) builder.setWhen(System.currentTimeMillis() - elapsedMs).setUsesChronometer(true)
        val notification: Notification = builder.build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE)
        else @Suppress("DEPRECATION") stopForeground(true)
    }

    private fun action(a: String) = Intent(this, RecorderService::class.java).setAction(a)

    private fun clock(ms: Long): String {
        val total = ms / 1000
        return "%02d:%02d".format(total / 60, total % 60)
    }

    companion object {
        private const val TAG = "NoteBuddyRecorder"
        const val ACTION_START = "app.notebuddy.record.START"
        const val ACTION_PAUSE = "app.notebuddy.record.PAUSE"
        const val ACTION_RESUME = "app.notebuddy.record.RESUME"
        const val ACTION_STOP = "app.notebuddy.record.STOP"
        private const val CHANNEL = "recording"
        private const val NOTIFICATION_ID = 0x4E0B
    }
}
