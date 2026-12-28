package org.folderworx.ops

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.folderworx.FolderWorX
import org.folderworx.R
import org.folderworx.ui.MainActivity
import org.folderworx.ui.formatSize

/** Keeps file operations going when the app is not on screen, with progress in the notification. */
class TransferService : Service() {
    private val jobs get() = (application as FolderWorX).graph.jobs
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "File operations", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) },
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            PAUSE -> current()?.let { jobs.pause(it.id) }
            RESUME -> current()?.let { jobs.resume(it.id) }
            CANCEL -> current()?.let { jobs.cancel(it.id) }
            else -> {
                ServiceCompat.startForeground(this, ID, notification(current()), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                if (!watching) {
                    watching = true
                    scope.launch {
                        jobs.jobs.collect { list ->
                            if (list.none { it.active }) {
                                stopForeground(STOP_FOREGROUND_REMOVE)
                                stopSelf()
                            } else getSystemService(NotificationManager::class.java).notify(ID, notification(current()))
                        }
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private var watching = false
    private fun current() = jobs.jobs.value.run { firstOrNull { it.state == JobState.RUNNING || it.state == JobState.PAUSED } ?: firstOrNull { it.active } }

    /** Android 15 and later stop this kind of work after 6 hours a day; the app must let go within seconds. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        jobs.pauseAll("Android's daily limit for background work was reached. Open FolderWorX to continue.")
        stopForeground(STOP_FOREGROUND_DETACH)
        stopSelf()
    }

    override fun onDestroy() = scope.cancel()

    private fun action(name: String, action: String, code: Int) = Notification.Action.Builder(
        null, name,
        PendingIntent.getService(this, code, Intent(this, TransferService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE),
    ).build()

    private fun notification(job: Job?): Notification {
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_transfer)
            .setContentTitle(job?.title ?: "Working on files")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setContentIntent(
                PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE),
            )
        if (job == null) return b.build()
        val p = job.progress
        b.setContentText(job.pauseReason ?: if (p.totalBytes > 0) "${formatSize(p.bytes)} of ${formatSize(p.totalBytes)}" else p.current)
        b.setProgress(1000, fraction(p), p.totalBytes == 0L && p.totalFiles == 0)
        b.addAction(if (job.state == JobState.PAUSED) action("Resume", RESUME, 1) else action("Pause", PAUSE, 2))
        b.addAction(action("Cancel", CANCEL, 3))
        return b.build()
    }

    companion object {
        private const val CHANNEL = "transfers"
        private const val ID = 1
        private const val PAUSE = "pause"
        private const val RESUME = "resume"
        private const val CANCEL = "cancel"

        /** Out of 1000. */
        fun fraction(p: Progress): Int = when {
            p.totalBytes > 0 -> (p.bytes * 1000 / p.totalBytes).toInt().coerceIn(0, 1000)
            p.totalFiles > 0 -> p.files * 1000 / p.totalFiles
            else -> 0
        }

        /** Android refuses this from the background. The work then simply runs without a notification. */
        @SuppressLint("ImplicitSamInstance")
        fun start(context: Context) {
            runCatching { context.startForegroundService(Intent(context, TransferService::class.java)) }
        }
    }
}
