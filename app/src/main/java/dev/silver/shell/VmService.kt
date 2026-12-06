package dev.silver.shell

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class VmService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            VmController.stop()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val config = VmConfig(
            memoryMb = intent?.getIntExtra(EXTRA_MEMORY, 1024) ?: 1024,
            kernel = intent?.getStringExtra(EXTRA_KERNEL) ?: "/data/local/tmp/silver/silver.img",
            disk = intent?.getStringExtra(EXTRA_DISK).orEmpty(),
        )

        createChannel()
        startForeground(NOTIFICATION_ID, notification())
        VmController.start(this, config)
        scope.launch {
            VmState.running.collect { running ->
                if (!running) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        VmController.stop()
        scope.cancel()
        super.onDestroy()
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel),
            NotificationManager.IMPORTANCE_LOW,
        )
        manager.createNotificationChannel(channel)
    }

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text))
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setContentIntent(open)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "silver_vm"
        private const val NOTIFICATION_ID = 42
        const val ACTION_START = "dev.silver.shell.action.START"
        const val ACTION_STOP = "dev.silver.shell.action.STOP"
        const val EXTRA_MEMORY = "memory"
        const val EXTRA_KERNEL = "kernel"
        const val EXTRA_DISK = "disk"

        fun start(context: Context, config: VmConfig) {
            val intent = Intent(context, VmService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_MEMORY, config.memoryMb)
                .putExtra(EXTRA_KERNEL, config.kernel)
                .putExtra(EXTRA_DISK, config.disk)
            androidx.core.content.ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, VmService::class.java).setAction(ACTION_STOP)
            )
        }
    }
}
