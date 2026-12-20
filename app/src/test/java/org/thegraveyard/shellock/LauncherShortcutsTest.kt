package org.thegraveyard.shellock

import android.content.Context
import android.content.pm.ShortcutManager
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.thegraveyard.shellock.data.Connection

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class LauncherShortcutsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val manager = context.getSystemService(ShortcutManager::class.java)
    private val shortcuts = LauncherShortcuts(context)

    private fun enabled() = manager.pinnedShortcuts.filter { it.isEnabled }.associate { it.id to it.shortLabel.toString() }

    @Test
    fun shortcutsFollowTheNamesOfTheirConnections() = runTest {
        shadowOf(manager).setIsRequestPinShortcutSupported(true)
        val work = Connection(1, "work", host = "a.example")
        val home = Connection(2, host = "b.example")
        assertTrue(shortcuts.add(work) && shortcuts.add(home))
        assertEquals(mapOf("connection-1" to "work", "connection-2" to "b.example"), enabled())

        shortcuts.update(listOf(work.copy(name = "office"), home, Connection(3, "never added", host = "c.example")))
        assertEquals(mapOf("connection-1" to "office", "connection-2" to "b.example"), enabled())
    }
}
