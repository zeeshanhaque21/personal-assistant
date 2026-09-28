package app.notebuddy.core.probe

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import app.notebuddy.core.audio.WindowedWavReader
import app.notebuddy.core.stt.SttStreamState
import app.notebuddy.core.stt.SttTranscriber
import app.notebuddy.core.stt.google.GoogleOnDeviceTranscriber
import app.notebuddy.core.stt.google.MlKitTranscriber
import java.io.File
import kotlinx.coroutines.runBlocking

/**
 * Debug-only probe that runs one of the Google STT engines (P4) on a WAV in the app's files dir, from a normal
 * app process, and writes the transcript plus wall time to the app's external files dir.
 *
 * It exists because the two engines need AICore / the platform recognizer and a real device, and the ordinary
 * pipeline would also run diarization and the LLM. Input is a file, so the audio can be swapped without a rebuild.
 *
 *   adb shell am start-foreground-service -n app.notebuddy.agenttest/app.notebuddy.core.probe.SttProbeService \
 *     --es wav conv_005_a --es engine mlkit
 *
 * The WAV is read from `filesDir/probe/<name>.wav`; output lands in `getExternalFilesDir("probe")/<name>-<engine>.json`.
 */
class SttProbeService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()
        val wav = intent?.getStringExtra(EXTRA_WAV) ?: "conv_005_a"
        val engineName = intent?.getStringExtra(EXTRA_ENGINE) ?: "mlkit"
        Thread({ runProbe(wav, engineName) }, "stt-probe").start()
        return START_NOT_STICKY
    }

    private fun runProbe(wav: String, engineName: String) {
        val external = getExternalFilesDir("probe") ?: filesDir
        external.mkdirs()
        val out = File(external, "$wav-$engineName.json")
        // Pushed with `adb push <file> /sdcard/Android/data/<pkg>/files/probe/`, which needs no `run-as`; the
        // internal copy is accepted too so a file can be dropped by the app itself.
        val file = listOf(File(external, "$wav.wav"), File(File(filesDir, "probe"), "$wav.wav"))
            .firstOrNull { it.isFile } ?: File(external, "$wav.wav")
        val started = System.currentTimeMillis()
        val sb = StringBuilder()
        var wallMs = -1L
        var decodeMs = -1L
        var text = ""
        var wordsJson = "[]"
        var error: String? = null
        try {
            check(file.isFile) { "missing ${file.absolutePath}" }
            val reader = WindowedWavReader.open(file)
            val engine: SttTranscriber =
                if (engineName == "google") GoogleOnDeviceTranscriber(this) else MlKitTranscriber(this)
            val state = SttStreamState()
            val result = try {
                runBlocking { engine.transcribeStream(reader, state) }
            } finally {
                runCatching { engine.close() }
            }
            wallMs = System.currentTimeMillis() - started
            decodeMs = result.decodeMs
            text = result.text
            wordsJson = result.words.joinToString(",", "[", "]") { w ->
                val t = w.text.replace("\\", "\\\\").replace("\"", "\\\"")
                """{"text":"$t","startSec":${w.startSec},"endSec":${w.endSec}}"""
            }
            sb.append("engine=$engineName label=${engine.label} wall=${wallMs}ms decode=${decodeMs}ms words=${result.words.size}")
        } catch (t: Throwable) {
            error = "${t.javaClass.simpleName}: ${t.message}"
            wallMs = System.currentTimeMillis() - started
            sb.append("engine=$engineName FAILED after ${wallMs}ms: $error")
            Log.w(TAG, "probe failed", t)
        }
        val json = buildString {
            append("{\"engine\":\"").append(engineName).append("\",")
            append("\"file\":\"").append(wav).append("\",")
            append("\"wallMs\":").append(wallMs).append(',')
            append("\"decodeMs\":").append(decodeMs).append(',')
            append("\"words\":").append(wordsJson).append(',')
            append("\"text\":\"").append(text.replace("\\", "\\\\").replace("\"", "\\\"")).append("\",")
            append("\"error\":").append(if (error == null) "null" else "\"${error.replace("\"", "'")}\"").append('}')
        }
        runCatching { out.writeText(json) }
        runCatching { File(external, "$wav-$engineName.log").writeText(sb.toString()) }
        Log.i(TAG, sb.toString())
        stopSelf()
    }

    private fun startForegroundCompat() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Probe", NotificationManager.IMPORTANCE_LOW),
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle("STT probe")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private companion object {
        const val TAG = "NoteBuddySttProbe"
        const val CHANNEL = "note_buddy_probe"
        const val NOTIFICATION_ID = 4103
        const val EXTRA_WAV = "wav"
        const val EXTRA_ENGINE = "engine"
    }
}
