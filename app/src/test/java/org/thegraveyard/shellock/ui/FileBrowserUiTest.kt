package org.thegraveyard.shellock.ui

import android.content.Context
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.navigation.compose.rememberNavController
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.thegraveyard.shellock.ActivityGateway
import org.thegraveyard.shellock.core.Credentials
import org.thegraveyard.shellock.core.Hop
import org.thegraveyard.shellock.core.Session
import org.thegraveyard.shellock.core.SessionEvent
import org.thegraveyard.shellock.core.SshConfig
import org.thegraveyard.shellock.data.Connection
import org.thegraveyard.shellock.data.Protocol
import org.thegraveyard.shellock.data.SettingsStore
import org.thegraveyard.shellock.data.ShellockDatabase
import org.thegraveyard.shellock.session.Connector
import org.thegraveyard.shellock.session.FakeFiles
import org.thegraveyard.shellock.session.FakeFilesSession
import org.thegraveyard.shellock.session.FakeTransfer
import org.thegraveyard.shellock.session.FileBrowser
import org.thegraveyard.shellock.session.SessionManager
import org.thegraveyard.shellock.session.SnapshotStore
import org.thegraveyard.shellock.session.file
import org.thegraveyard.shellock.session.folder
import org.thegraveyard.shellock.vault.FakeDeviceKeys
import org.thegraveyard.shellock.vault.Vault

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h800dp-mdpi", application = android.app.Application::class)
class FileBrowserUiTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val temporary = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val database = Room.inMemoryDatabaseBuilder(context, ShellockDatabase::class.java).build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val deleted = mutableListOf<String>()
    private val remote = object : FakeFiles(
        mapOf(
            "/home/me" to listOf(file("/home/me/notes.txt"), folder("/home/me/photos"), file("/home/me/.profile"), file("/home/me/Zebra.txt")),
            "/home/me/photos" to listOf(file("/home/me/photos/a.jpg")),
            "/home/me/old" to listOf(file("/home/me/old/caf\uFFFD.txt").copy(exactName = false), file("/home/me/old/plain.txt")),
        ),
    ) {
        override fun remove(path: String) {
            deleted += path
        }
    }
    private val core = FakeFilesSession(remote)

    private val manager by lazy {
        val vault = Vault(database.vault(), FakeDeviceKeys(), { _, cipher -> cipher })
        val connector = object : Connector() {
            override fun files(config: SshConfig, credentials: Credentials, hops: List<Hop>): Session = core
        }
        SessionManager(
            context, database, vault, SettingsStore(context, scope), ActivityGateway(),
            SnapshotStore(File(temporary.root, "mosh"), vault), scope, connector, ::FakeTransfer,
        )
    }

    private fun browse(): FileBrowser {
        val browser = manager.browse(Connection(protocol = Protocol.SSH, host = "example.org", port = 22, name = "Server"))
        settle { browser.core != null }
        core.emit(SessionEvent.Connected)
        settle { browser.folder == "/home/me" }
        compose.setContent { Browser(browser, manager, rememberNavController()) }
        return browser
    }

    /** Runs what is posted to the main thread until [condition] holds. */
    private fun settle(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000
        while (!condition()) {
            shadowOf(Looper.getMainLooper()).idle()
            check(System.nanoTime() < deadline) { "timed out" }
            Thread.sleep(2)
        }
    }

    @After
    fun stop() {
        scope.cancel()
        database.close()
    }

    @Test
    fun `lists folders first and hides hidden files`() {
        browse()
        val top = { name: String -> compose.onNodeWithText(name).fetchSemanticsNode().boundsInRoot.top }
        assertTrue(top("photos") < top("notes.txt"))
        assertTrue(top("notes.txt") < top("Zebra.txt"))
        assertEquals(0, compose.onAllNodesWithText(".profile").fetchSemanticsNodes().size)
        compose.onNodeWithContentDescription("More").performClick()
        compose.onNodeWithText("Show hidden files").performClick()
        compose.onNodeWithText(".profile").assertIsDisplayed()
    }

    @Test
    fun `opens a folder, and goes back up from its path`() {
        val browser = browse()
        compose.onNodeWithText("photos").performClick()
        compose.waitUntil { browser.folder == "/home/me/photos" }
        compose.onNodeWithText("a.jpg").assertIsDisplayed()
        compose.onNodeWithText("me").performClick()
        compose.waitUntil { browser.folder == "/home/me" }
    }

    @Test
    fun `selects by holding, and deletes after asking`() {
        browse()
        compose.onNodeWithText("notes.txt").performTouchInput { longClick() }
        compose.onNodeWithText("1 selected").assertIsDisplayed()
        compose.onNodeWithText("Zebra.txt").performClick()
        compose.onNodeWithText("2 selected").assertIsDisplayed()
        compose.onNodeWithContentDescription("Delete").performClick()
        compose.onNodeWithText("Delete 2 items?").assertIsDisplayed()
        compose.onNodeWithText("Delete").performClick()
        compose.waitUntil { deleted.size == 2 }
        assertEquals(setOf("/home/me/notes.txt", "/home/me/Zebra.txt"), deleted.toSet())
    }

    @Test
    fun `a file offers what can be done with it`() {
        browse()
        compose.onNodeWithText("notes.txt").performClick()
        for (action in listOf("Open", "Download", "Save as…", "Rename")) compose.onNodeWithText(action).assertIsDisplayed()
        compose.onNodeWithText("/home/me/notes.txt").assertIsDisplayed()
    }

    @Test
    fun `shows a folder being listed, with a way to stop`() {
        val browser = browse()
        val listing = FileBrowser.Listing("photos", 1)
        listing.files = 3
        browser.listing = listing
        compose.onNodeWithText("Listing photos…").assertIsDisplayed()
        compose.onNodeWithText("3 files found so far").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        assertTrue(listing.cancelled.get())
    }

    @Test
    fun `offers a new folder in the menu, not under Upload`() {
        browse()
        compose.onNodeWithContentDescription("Upload").performClick()
        compose.onNodeWithText("Upload a folder").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("New folder").fetchSemanticsNodes().size)
        compose.onNodeWithText("Upload a folder").performTouchInput { swipeDown() }
        compose.onNodeWithContentDescription("More").performClick()
        compose.onNodeWithText("New folder").assertIsDisplayed()
    }

    @Test
    fun `a name that is not UTF-8 is shown, but neither opens nor is selected`() {
        val browser = browse()
        scope.launch { browser.show("/home/me/old") }
        settle { browser.folder == "/home/me/old" }
        compose.onNodeWithText("name not UTF-8", substring = true).assertExists()
        compose.onNodeWithText("caf\uFFFD.txt").performClick()
        compose.waitForIdle()
        compose.onAllNodesWithText("Rename").assertCountEquals(0)
        compose.onNodeWithText("caf\uFFFD.txt").performTouchInput { longClick() }
        compose.waitForIdle()
        compose.onAllNodesWithText("1 selected").assertCountEquals(0)
    }
}
