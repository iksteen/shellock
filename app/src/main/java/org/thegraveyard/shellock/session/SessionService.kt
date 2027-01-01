package org.thegraveyard.shellock.session

import android.annotation.SuppressLint
import android.app.ForegroundServiceStartNotAllowedException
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
import android.os.SystemClock
import android.text.format.Formatter
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import org.thegraveyard.shellock.MainActivity
import org.thegraveyard.shellock.R
import org.thegraveyard.shellock.container

/**
 * Keeps the process alive while SSH and telnet sessions are open, while a file browser has its own
 * login, and while files are transferred. Mosh sessions do not need it.
 */
class SessionService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = container.sessions
        // Required even when about to stop, because the system expects it after each start.
        runningType = start(notificationFor(manager), typeFor(manager))
        when (intent?.action) {
            ACTION_DISCONNECT -> manager.sessions.value.filter(manager::usesService).forEach(TerminalSession::disconnect)
            ACTION_CANCEL_TRANSFERS -> manager.transfers.cancelAll()
        }
        if (!needed(manager)) stopSelf()
        // A restarted process has no sessions left to keep alive.
        return START_NOT_STICKY
    }

    /** Starts or changes the foreground service; without data sync if Android refuses that. */
    private fun start(notification: Notification, type: Int): Int {
        try {
            ServiceCompat.startForeground(this, NOTIFICATION, notification, type)
            return type
        } catch (e: RuntimeException) {
            // Such as when data sync has used up its time for the day.
            if (type and DATA_SYNC == 0) throw e
            refuseDataSync()
            // Data sync is a type only from Android 14, where special use is too.
            @SuppressLint("InlinedApi")
            val without = (type and DATA_SYNC.inv()).takeIf { it != 0 } ?: ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            ServiceCompat.startForeground(this, NOTIFICATION, notification, without)
            return without
        }
    }

    /** Android 15 and later allow data sync some six hours a day, after which transfers stop. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        val manager = container.sessions
        refuseDataSync()
        manager.transfers.stopAll("Android allows transfers in the background for about 6 hours a day")
        if (needed(manager)) {
            runningType = start(notificationFor(manager), typeFor(manager))
        } else {
            stopSelf()
        }
    }

    override fun onDestroy() {
        runningType = null
        super.onDestroy()
    }

    companion object {
        private const val DATA_SYNC = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC

        /** After its time for the day is used up, Android refuses data sync for a day, or until the app is in the foreground. */
        private const val DATA_SYNC_REFUSED_FOR = 24 * 60 * 60 * 1000L

        /** The foreground types of the running service, or null while it does not run. Main thread only. */
        private var runningType: Int? = null
        private var dataSyncRefusedAt: Long? = null

        private fun needed(manager: SessionManager) =
            manager.sessions.value.any(manager::usesService) || manager.browsersOnline.isNotEmpty() ||
                (manager.transfers.active.isNotEmpty() && dataSyncAllowed())

        internal fun dataSyncAllowed() = dataSyncRefusedAt.let { it == null || SystemClock.elapsedRealtime() - it > DATA_SYNC_REFUSED_FOR }

        internal fun refuseDataSync() {
            dataSyncRefusedAt = SystemClock.elapsedRealtime()
        }

        /** Android gives data sync its full time again once the app is in the foreground. */
        fun appInForeground() {
            dataSyncRefusedAt = null
        }

        private fun typeFor(manager: SessionManager): Int {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return 0
            val others = manager.sessions.value.any(manager::usesService) || manager.browsersOnline.isNotEmpty()
            val transfers = manager.transfers.active.isNotEmpty() && dataSyncAllowed()
            return when {
                !transfers -> ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                !others -> ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                else -> ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
        }

        private fun Context.notificationFor(manager: SessionManager): Notification {
            val active = manager.sessions.value.filter(manager::usesService)
            val browsers = manager.browsersOnline
            return when {
                manager.transfers.active.isNotEmpty() -> transferNotification(manager.transfers, active)
                active.isEmpty() && browsers.isNotEmpty() -> browsingNotification(browsers)
                else -> notification(active)
            }
        }

        private fun Context.notification(active: List<TerminalSession>) = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_shellock)
            .setContentTitle(resources.getQuantityString(R.plurals.open_sessions, active.size, active.size))
            .setContentText(active.joinToString { it.title })
            .setOngoing(true)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(
                PendingIntent.getActivity(
                    this, 0,
                    Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .addAction(
                0, getString(R.string.disconnect),
                PendingIntent.getService(
                    this, 0,
                    Intent(this, SessionService::class.java).setAction(ACTION_DISCONNECT),
                    PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .build()

        /** While only file browsers keep a connection open: tapping it goes back to the browser. */
        private fun Context.browsingNotification(browsers: List<FileBrowser>) = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_shellock)
            .setContentTitle(getString(R.string.browsing_files))
            .setContentText(browsers.joinToString { it.title })
            .setOngoing(true)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(
                PendingIntent.getActivity(
                    this, 1,
                    Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra(EXTRA_BROWSER, browsers.first().id),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            .build()

        private fun Context.transferNotification(queue: TransferQueue, active: List<TerminalSession>): Notification {
            val transfers = queue.active
            // Over everything since the queue was idle, so that finished files still count.
            val batch = queue.batch.filter { it.state !is TransferState.Failed && it.state != TransferState.Cancelled }
            val total = batch.sumOf { it.total ?: 0L }
            val done = batch.sumOf { minOf(it.done, it.total ?: it.done) }
            val percent = if (total > 0) (done * 100 / total).toInt() else 0
            val text = listOfNotNull(
                queue.speed()?.let { Formatter.formatShortFileSize(this, it) + "/s" },
                "${Formatter.formatShortFileSize(this, done)} of ${Formatter.formatShortFileSize(this, total)}".takeIf { total > 0 },
                transfers.singleOrNull()?.name,
                resources.getQuantityString(R.plurals.open_sessions, active.size, active.size).takeIf { active.isNotEmpty() },
            ).joinToString(" · ")
            val browser = (transfers.first().owner as? FileBrowser)?.id
            return NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_shellock)
                .setContentTitle(resources.getQuantityString(R.plurals.transferring_files, transfers.size, transfers.size))
                .setContentText(text)
                .setProgress(100, percent, total <= 0)
                .setOngoing(true)
                .setSilent(true)
                .setOnlyAlertOnce(true)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .setContentIntent(
                    PendingIntent.getActivity(
                        this, 1,
                        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra(EXTRA_BROWSER, browser),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    ),
                )
                .addAction(
                    0, getString(R.string.cancel_transfers),
                    PendingIntent.getService(
                        this, 1,
                        Intent(this, SessionService::class.java).setAction(ACTION_CANCEL_TRANSFERS),
                        PendingIntent.FLAG_IMMUTABLE,
                    ),
                )
                .apply {
                    if (active.isNotEmpty()) {
                        addAction(
                            0, getString(R.string.disconnect),
                            PendingIntent.getService(this@transferNotification, 0, Intent(this@transferNotification, SessionService::class.java).setAction(ACTION_DISCONNECT), PendingIntent.FLAG_IMMUTABLE),
                        )
                    }
                }
                .build()
        }

        /** The file browser to show, from the notification. */
        const val EXTRA_BROWSER = "org.thegraveyard.shellock.BROWSER"
        private const val ACTION_CANCEL_TRANSFERS = "org.thegraveyard.shellock.CANCEL_TRANSFERS"
        private const val CHANNEL = "sessions"
        private const val NOTIFICATION = 1
        private const val ACTION_DISCONNECT = "org.thegraveyard.shellock.DISCONNECT"

        fun createChannel(context: Context) {
            val channel = NotificationChannel(
                CHANNEL, context.getString(R.string.sessions_channel), NotificationManager.IMPORTANCE_LOW,
            )
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }

        /**
         * Starts, refreshes or stops the service to match the open sessions. Android refuses to start
         * a foreground service from the background, also one that already runs: a running one gets
         * its notification directly, and is only asked to change its types.
         */
        fun update(context: Context, manager: SessionManager) {
            val intent = Intent(context, SessionService::class.java)
            if (!needed(manager)) {
                context.stopService(intent)
                return
            }
            val running = runningType
            if (running != null) {
                if (running != typeFor(manager)) {
                    try {
                        // A plain start: allowed while a foreground service runs.
                        context.startService(intent)
                        return
                    } catch (_: IllegalStateException) {
                    }
                }
                context.getSystemService(NotificationManager::class.java).notify(NOTIFICATION, context.notificationFor(manager))
                return
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: IllegalStateException) {
                // Only from the background, where the service is already running if allowed at all.
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || e !is ForegroundServiceStartNotAllowedException) throw e
            }
        }
    }
}
