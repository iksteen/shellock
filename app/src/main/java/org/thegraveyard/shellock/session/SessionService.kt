package org.thegraveyard.shellock.session

import android.app.ForegroundServiceStartNotAllowedException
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
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import org.thegraveyard.shellock.MainActivity
import org.thegraveyard.shellock.R
import org.thegraveyard.shellock.container

/** Keeps the process alive while SSH and telnet sessions are open. Mosh does not need it. */
class SessionService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = container.sessions
        val active = manager.sessions.value.filter(manager::usesService)
        // Required even when about to stop, because the system expects it after each start.
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION, notification(active), type)
        if (intent?.action == ACTION_DISCONNECT) active.forEach(TerminalSession::disconnect)
        if (active.isEmpty()) stopSelf()
        // A restarted process has no sessions left to keep alive.
        return START_NOT_STICKY
    }

    private fun notification(active: List<TerminalSession>) = NotificationCompat.Builder(this, CHANNEL)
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

    companion object {
        private const val CHANNEL = "sessions"
        private const val NOTIFICATION = 1
        private const val ACTION_DISCONNECT = "org.thegraveyard.shellock.DISCONNECT"

        fun createChannel(context: Context) {
            val channel = NotificationChannel(
                CHANNEL, context.getString(R.string.sessions_channel), NotificationManager.IMPORTANCE_LOW,
            )
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }

        /** Starts, refreshes or stops the service to match the open sessions. */
        fun update(context: Context, manager: SessionManager) {
            val intent = Intent(context, SessionService::class.java)
            if (manager.sessions.value.none(manager::usesService)) {
                context.stopService(intent)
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
