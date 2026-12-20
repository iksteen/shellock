package org.thegraveyard.shellock.session

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.thegraveyard.shellock.data.ShellockDatabase
import org.thegraveyard.shellock.vault.DeviceKeys
import org.thegraveyard.shellock.vault.Vault
import org.thegraveyard.shellock.vault.VaultException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class SnapshotStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val database = Room.inMemoryDatabaseBuilder(
        ApplicationProvider.getApplicationContext<Context>(),
        ShellockDatabase::class.java,
    ).build()
    private var cancel = false
    private val vault = Vault(
        database.vault(),
        object : DeviceKeys {
            private val key = SecretKeySpec(ByteArray(32), "AES")
            override fun encryptor(alias: String) =
                Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }

            override fun decryptor(alias: String, iv: ByteArray) =
                Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv)) }

            override fun delete(alias: String) {}
        },
        { _, cipher -> if (cancel) throw VaultException.Cancelled() else cipher },
    )
    private val directory by lazy { folder.root.resolve("mosh") }
    private val store by lazy { SnapshotStore(directory, vault) }
    private val info = SnapshotInfo("one", 7, "my \"host\"\nline", "example.org", 2222)
    private val snapshot = "session key".toByteArray()

    @After
    fun close() = database.close()

    @Test
    fun aSnapshotCanBeTakenOnce() = runTest {
        assertFalse(store.write(info, snapshot))
        vault.unlock()
        vault.lock()
        assertTrue(store.write(info, snapshot))
        assertEquals(listOf(info), store.list())
        assertFalse(directory.listFiles()!!.single().readText(Charsets.ISO_8859_1).contains("session key"))
        assertArrayEquals(snapshot, store.take("one"))
        assertNull(store.take("one"))
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    @Test
    fun cancellingTheUnlockKeepsIt() = runTest {
        vault.unlock()
        vault.lock()
        store.write(info, snapshot)
        cancel = true
        assertTrue(runCatching { store.take("one") }.exceptionOrNull() is VaultException.Cancelled)
        cancel = false
        assertArrayEquals(snapshot, store.take("one"))
    }

    @Test
    fun leftoversAndDamagedFilesAreIgnored() = runTest {
        vault.unlock()
        store.write(info, snapshot)
        directory.resolve("two.part").writeText("half")
        directory.resolve("three.mosh").writeText("garbage")
        assertEquals(listOf(info), store.list())
        assertFalse(directory.resolve("two.part").exists())
    }

    @Test
    fun filesWithoutAServerCanStillBeOpened() = runTest {
        // As written before the server was part of it.
        val old = SnapshotInfo("old", 7, "title")
        vault.unlock()
        store.write(old, snapshot)
        val header = directory.listFiles()!!.single().readText(Charsets.ISO_8859_1).substringBefore('\n')
        assertEquals("""{"id":"old","connectionId":7,"title":"title"}""", header)
        assertArrayEquals(snapshot, store.take("old"))
    }
}
