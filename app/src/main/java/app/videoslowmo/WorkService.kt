package app.videoslowmo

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
import androidx.core.content.ContextCompat
import kotlin.math.roundToInt

/**
 * Foreground service that keeps the process alive (screen off / app in background) while an
 * export or jump analysis runs, and shows a progress notification with a Cancel button.
 * The work itself still runs in the ViewModel; this just holds the process and the notification.
 */
class WorkService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            ForegroundWork.cancelAll()
        }
        ensureChannel(this)
        val notification = ForegroundWork.buildNotification(this)
        if (notification == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            when {
                Build.VERSION.SDK_INT >= 35 -> startForeground(
                    NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING,
                )
                Build.VERSION.SDK_INT >= 29 -> startForeground(
                    NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                )
                else -> startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            // Could not enter the foreground (e.g. started from the background): work carries on in-app.
            stopSelf()
        }
        return START_NOT_STICKY
    }

    companion object {
        const val CHANNEL_ID = "work"
        const val NOTIFICATION_ID = 1
        const val DONE_NOTIFICATION_ID = 2
        const val ACTION_CANCEL = "app.videoslowmo.CANCEL"

        fun ensureChannel(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "Export and analysis", NotificationManager.IMPORTANCE_LOW),
                )
            }
        }

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, WorkService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, WorkService::class.java))
        }
    }
}

/** Tracks the running jobs (export, analysis) so the service can show progress and cancel them. */
object ForegroundWork {
    private class Task(val title: String, var progress: Float, val onCancel: () -> Unit)

    private val tasks = LinkedHashMap<String, Task>()
    private var appContext: Context? = null

    @Synchronized
    fun begin(context: Context, key: String, title: String, onCancel: () -> Unit) {
        appContext = context.applicationContext
        tasks[key] = Task(title, 0f, onCancel)
        WorkService.start(context.applicationContext)
        refresh()
    }

    @Synchronized
    fun progress(key: String, value: Float) {
        val t = tasks[key] ?: return
        // Only touch the notification when the shown percentage changes.
        if ((t.progress * 100).roundToInt() == (value * 100).roundToInt()) return
        t.progress = value
        refresh()
    }

    /** Ends a task; [doneText] (if any) is posted as a separate "finished" notification. */
    @Synchronized
    fun end(key: String, doneTitle: String? = null, doneText: String? = null) {
        tasks.remove(key) ?: return
        val ctx = appContext ?: return
        if (tasks.isEmpty()) WorkService.stop(ctx) else refresh()
        if (doneTitle != null) postDone(ctx, doneTitle, doneText)
    }

    @Synchronized
    fun cancelAll() {
        val copy = tasks.values.toList()
        copy.forEach { it.onCancel() }
    }

    @Synchronized
    fun buildNotification(context: Context): Notification? {
        val first = tasks.values.firstOrNull() ?: return null
        val extra = if (tasks.size > 1) " (+${tasks.size - 1} more)" else ""
        val pct = (first.progress * 100).roundToInt()
        val open = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val cancel = PendingIntent.getService(
            context, 1,
            Intent(context, WorkService::class.java).setAction(WorkService.ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(context, WorkService.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_work)
            .setContentTitle(first.title + extra)
            .setContentText("$pct%")
            .setProgress(100, pct, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "Cancel", cancel)
            .build()
    }

    private fun refresh() {
        val ctx = appContext ?: return
        val n = buildNotification(ctx) ?: return
        try {
            ctx.getSystemService(NotificationManager::class.java).notify(WorkService.NOTIFICATION_ID, n)
        } catch (_: SecurityException) {
        }
    }

    private fun postDone(ctx: Context, title: String, text: String?) {
        WorkService.ensureChannel(ctx)
        val open = PendingIntent.getActivity(
            ctx, 2,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = NotificationCompat.Builder(ctx, WorkService.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_work)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        try {
            ctx.getSystemService(NotificationManager::class.java).notify(WorkService.DONE_NOTIFICATION_ID, n)
        } catch (_: SecurityException) {
        }
    }
}
