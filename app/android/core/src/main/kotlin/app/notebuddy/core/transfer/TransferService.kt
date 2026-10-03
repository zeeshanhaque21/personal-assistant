package app.notebuddy.core.transfer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import app.notebuddy.core.NoteBuddyCore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Foreground service that keeps a device transfer (and the processing that follows) alive while the app is in
 * the background. Started by [PendingScanReceiver] on a pending advertisement and by the UI's Sync action.
 */
class TransferService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()
        when (intent?.action) {
            ACTION_SYNC -> scope.launch {
                try {
                    NoteBuddyCore.services(this@TransferService)?.device?.syncNow()
                } finally {
                    stopSelf(startId)
                }
            }
            ACTION_SCAN_PENDING -> {
                val address = intent.getStringExtra(EXTRA_ADDRESS)
                if (address != null) {
                    scope.launch {
                        try {
                            NoteBuddyCore.services(this@TransferService)?.device?.let { d ->
                                (d as? app.notebuddy.core.device.DeviceRepositoryImpl)
                                    ?.onPendingAdvertised(address)?.onFailure { notifyNeedsAttention(it.message) }
                            }
                        } finally {
                            stopSelf(startId)
                        }
                    }
                } else {
                    stopSelf(startId)
                }
            }
            else -> stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun notifyNeedsAttention(message: String?) {
        val open = PendingIntent.getActivity(
            this, 1, Intent().setClassName(packageName, "app.notebuddy.MainActivity"), PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle("Notes waiting on your device")
            .setContentText(message ?: "Open Note Buddy to approve Wi-Fi and sync")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID + 1, notification) }
    }

    private fun startForegroundCompat() {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Transfers", NotificationManager.IMPORTANCE_LOW),
            )
        }
        val intent = PendingIntent.getActivity(
            this,
            0,
            Intent().setClassName(packageName, "app.notebuddy.MainActivity"),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle("Note Buddy")
            .setContentText("Receiving voice notes")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentIntent(intent)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val CHANNEL = "note_buddy_transfer"
        private const val NOTIFICATION_ID = 4101
        const val ACTION_SYNC = "app.notebuddy.core.SYNC"
        const val ACTION_SCAN_PENDING = "app.notebuddy.core.SCAN_PENDING"
        const val EXTRA_ADDRESS = "address"

        fun start(context: Context) {
            val i = Intent(context, TransferService::class.java).setAction(ACTION_SYNC)
            context.startForegroundService(i)
        }

        fun startPending(context: Context, address: String) {
            val i = Intent(context, TransferService::class.java)
                .setAction(ACTION_SCAN_PENDING)
                .putExtra(EXTRA_ADDRESS, address)
            context.startForegroundService(i)
        }
    }
}
