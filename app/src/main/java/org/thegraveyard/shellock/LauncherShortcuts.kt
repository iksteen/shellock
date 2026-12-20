package org.thegraveyard.shellock

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.thegraveyard.shellock.data.Connection

private const val CONNECTION = "connection"

/** Connections as icons of their own on the home screen. */
class LauncherShortcuts(private val context: Context) {
    val isSupported get() = ShortcutManagerCompat.isRequestPinShortcutSupported(context)

    /** Lets the launcher offer to add the connection. Returns whether it can. */
    suspend fun add(connection: Connection): Boolean = withContext(Dispatchers.Default) {
        ShortcutManagerCompat.requestPinShortcut(context, shortcut(connection), null)
    }

    /** Follows changed names, and disables what belongs to a deleted connection: only the user can remove it. */
    suspend fun update(connections: List<Connection>) = withContext(Dispatchers.Default) {
        val current = connections.associateBy { id(it) }
        val pinned = ShortcutManagerCompat.getShortcuts(context, ShortcutManagerCompat.FLAG_MATCH_PINNED).filter { it.isEnabled }
        val deleted = pinned.map { it.id }.filter { it !in current }
        if (deleted.isNotEmpty()) {
            ShortcutManagerCompat.disableShortcuts(context, deleted, "This connection has been deleted from Shellock")
        }
        val renamed = pinned.mapNotNull { old -> current[old.id]?.takeIf { it.title != old.shortLabel.toString() } }
        if (renamed.isNotEmpty()) ShortcutManagerCompat.updateShortcuts(context, renamed.map(::shortcut))
    }

    private fun id(connection: Connection) = "$CONNECTION-${connection.id}"

    private fun shortcut(connection: Connection) = ShortcutInfoCompat.Builder(context, id(connection))
        .setShortLabel(connection.title)
        .setIcon(IconCompat.createWithResource(context, R.mipmap.ic_shortcut))
        .setIntent(
            Intent(context, ConnectActivity::class.java).setAction(Intent.ACTION_VIEW).putExtra(CONNECTION, connection.id),
        )
        .build()
}

/**
 * Where a shortcut leads. It is separate from [MainActivity], which every app can start: no other
 * app may make connections, which can run commands.
 */
class ConnectActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        container.requestedConnection.value = intent.getLongExtra(CONNECTION, 0)
        // As the launcher does it, so that both lead to the same task.
        startActivity(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .setClass(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        finish()
    }
}
