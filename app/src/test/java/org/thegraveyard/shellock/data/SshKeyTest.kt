package org.thegraveyard.shellock.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class SshKeyTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun theLineHasTheCurrentName() {
        val key = SshKey(1, "my phone", "ssh-ed25519", null, "AAAA", "", false, ByteArray(1))
        assertEquals("ssh-ed25519 AAAA my phone", key.publicLine())
        assertEquals("ssh-ed25519 AAAA tablet", key.publicLine("tablet"))
        assertEquals("ssh-ed25519 AAAA", key.publicLine(" "))
        // Nothing may start a line of its own in authorized_keys.
        assertEquals("ssh-ed25519 AAAA a ssh-rsa BBBB", key.publicLine("a\r\nssh-rsa BBBB\n"))
    }

    private fun createVersion1(vararg statements: String) = createDatabase(context, NAME, 1, *statements)

    @Test
    fun keysOfVersion1KeepOnlyTheKeyItself() = runTest {
        createVersion1(
            "INSERT INTO ssh_key VALUES (1, 'new name', 'ssh-ed25519', NULL, 'ssh-ed25519 AAAAC3Nz+/= old name here', 'SHA256:x', 0, x'0102')",
            "INSERT INTO ssh_key VALUES (2, 'b', 'ssh-rsa', 4096, 'ssh-rsa AAAAB3Nz', 'SHA256:y', 1, x'03')",
            "INSERT INTO identity VALUES (5, 'work', 'me', NULL, 1, 0)",
        )
        val database = Room.databaseBuilder(context, ShellockDatabase::class.java, NAME).addMigrations(*Migrations).build()
        try {
            val key = database.keys().get(1)!!
            assertEquals("AAAAC3Nz+/=", key.publicKey)
            assertEquals("ssh-ed25519 AAAAC3Nz+/= new name", key.publicLine())
            assertArrayEquals(byteArrayOf(1, 2), key.privateKey)
            assertEquals("AAAAB3Nz", database.keys().get(2)!!.publicKey)
            assertEquals("identities keep their key", 1L, database.identities().get(5)!!.keyId)
        } finally {
            database.close()
        }
    }

    @Test
    fun oldConnectionsFollowTheGlobalCopySetting() = runTest {
        createVersion1(
            "INSERT INTO connection (id, name, protocol, host, port, moshEcho, telnetAutoLogin) VALUES (3, 'web', 'MOSH', 'example.org', 22, 'ADAPTIVE', 0)",
        )
        val database = Room.databaseBuilder(context, ShellockDatabase::class.java, NAME).addMigrations(*Migrations).build()
        try {
            suspend fun load() = database.connections().all().first().single()
            assertEquals("web", load().name)
            for (choice in listOf(null, true, false)) {
                database.connections().save(load().copy(remoteCopy = choice), emptyList())
                assertEquals(choice, load().remoteCopy)
            }
        } finally {
            database.close()
        }
    }

    private companion object {
        const val NAME = "migration.db"
    }
}
