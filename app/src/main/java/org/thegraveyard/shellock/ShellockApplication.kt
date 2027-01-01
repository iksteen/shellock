package org.thegraveyard.shellock

import android.app.Application
import android.content.Context
import android.os.SystemClock
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.room.Room
import org.thegraveyard.shellock.data.SettingsStore
import org.thegraveyard.shellock.data.Migrations
import org.thegraveyard.shellock.data.ShellockDatabase
import org.thegraveyard.shellock.session.SessionManager
import org.thegraveyard.shellock.session.SessionService
import org.thegraveyard.shellock.session.SnapshotStore
import org.thegraveyard.shellock.vault.AndroidDeviceKeys
import org.thegraveyard.shellock.vault.AutoLock
import org.thegraveyard.shellock.vault.Vault
import java.io.File
import kotlin.time.AbstractLongTimeSource
import kotlin.time.Duration.Companion.minutes
import kotlin.time.DurationUnit
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** Time that keeps counting while the device sleeps. */
private object ElapsedRealtime : AbstractLongTimeSource(DurationUnit.NANOSECONDS) {
    override fun read() = SystemClock.elapsedRealtimeNanos()
}

/** The app's long-lived objects. */
class AppContainer(context: Context) {
    val scope = MainScope()
    val gateway = ActivityGateway()
    val database = Room.databaseBuilder(context, ShellockDatabase::class.java, "shellock.db").addMigrations(*Migrations).build()
    val settings = SettingsStore(context, scope)
    val vault = Vault(database.vault(), AndroidDeviceKeys(), gateway)
    val autoLock = AutoLock(
        scope,
        { settings.settings.value.vaultTimeoutMinutes.minutes },
        ElapsedRealtime,
        vault::lock,
    )
    private val snapshots = SnapshotStore(File(context.noBackupFilesDir, "mosh"), vault)
    val sessions = SessionManager(context, database, vault, settings, gateway, snapshots, scope)
    val shortcuts = LauncherShortcuts(context)

    /** The connection of a shortcut that was tapped, until it is shown. */
    val requestedConnection = MutableStateFlow<Long?>(null)

    /** Files that another app shared, until the user says where they go or gives up. */
    val shared = MutableStateFlow<List<org.thegraveyard.shellock.session.UploadSource>?>(null)

    /** The file browser of a transfer notification that was tapped, until it is shown. */
    val requestedBrowser = MutableStateFlow<String?>(null)

    init {
        scope.launch { database.connections().all().collect(shortcuts::update) }
    }
}

val Context.container get() = (applicationContext as ShellockApplication).container

class ShellockApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        SessionService.createChannel(this)
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                container.scope.launch { container.autoLock.onForeground() }
                container.sessions.onForeground()
            }

            override fun onStop(owner: LifecycleOwner) {
                container.autoLock.onBackground()
                container.sessions.onBackground()
            }
        })
    }
}
