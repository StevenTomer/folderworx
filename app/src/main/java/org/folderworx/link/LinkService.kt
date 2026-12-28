package org.folderworx.link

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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.folderworx.FolderWorX
import org.folderworx.R
import org.folderworx.ui.MainActivity

/** Lets the person's other devices reach this one while the app is not on screen, and says so in a notification. */
class LinkService : Service() {
    private val links get() = (application as FolderWorX).graph.links
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Connected devices", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) },
        )
        scope.launch { combine(links.up, links.known, links.sharing) { _, _, _ -> }.collect { getSystemService(NotificationManager::class.java).notify(ID, notification()) } }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android wants this within seconds, even if the service is no longer needed.
        val ok = runCatching { ServiceCompat.startForeground(this, ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE) }.isSuccess
        if (intent?.action == STOP) scope.launch(Dispatchers.IO) { links.stopAll() }
        if (!ok || !links.wanted) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(startId) } else { running = true; links.resume() }
        return if (links.wanted) START_STICKY else START_NOT_STICKY
    }

    override fun onDestroy() { running = false; scope.cancel() }

    private fun notification(): Notification {
        val up = links.up.value
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_transfer)
            .setContentTitle(if (up.isEmpty()) "Ready for your other devices" else "Connected to " + up.keys.joinToString { links.nameOf(it) })
            .setContentText(if (up.isEmpty()) "Devices you confirmed can open files here" else up.values.distinct().joinToString { it.label })
            .setOngoing(true).setOnlyAlertOnce(true).setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE))
            .addAction(Notification.Action.Builder(null, "Stop", PendingIntent.getService(this, 9, Intent(this, LinkService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)).build())
            .build()
    }

    companion object {
        private const val CHANNEL = "devices"
        private const val ID = 2
        private const val STOP = "stop"
        @Volatile private var running = false
        /** Android refuses this from the background. The connection then works while the app is open. */
        fun start(context: Context) { if (!running) runCatching { context.startForegroundService(Intent(context, LinkService::class.java)) } }
        /** One that is still starting sees by itself that it isn't wanted; stopping it too early would crash the app. */
        fun stop(context: Context) { if (running) runCatching { context.stopService(Intent(context, LinkService::class.java)) } }
    }
}
