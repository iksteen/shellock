package org.thegraveyard.shellock.vault

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.thegraveyard.shellock.data.Identity
import org.thegraveyard.shellock.data.ShellockDatabase
import org.thegraveyard.shellock.data.SshKey

/** Stands in for the Keystore. */
private class FakeDeviceKeys : DeviceKeys {
    val keys = mutableMapOf<String, ByteArray>()

    override fun encryptor(alias: String): Cipher {
        val key = newDataKey().also { keys[alias] = it }
        return Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES")) }
    }

    override fun decryptor(alias: String, iv: ByteArray): Cipher {
        val key = keys[alias] ?: throw VaultException.Lost()
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
        }
    }

    override fun delete(alias: String) {
        keys.remove(alias)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class VaultTest {
    private val database = Room.inMemoryDatabaseBuilder(
        ApplicationProvider.getApplicationContext<Context>(),
        ShellockDatabase::class.java,
    ).build()
    private val deviceKeys = FakeDeviceKeys()
    private var prompts = 0
    private var cancel = false

    private fun vault() = Vault(database.vault(), deviceKeys, { _, cipher ->
        prompts++
        if (cancel) throw VaultException.Cancelled()
        cipher
    })

    private val secret = "correct horse".toByteArray()

    @After
    fun close() = database.close()

    @Test
    fun promptsOnceUntilLocked() = runTest {
        val vault = vault()
        val sealed = vault.access { it.seal(Secret.PASSWORD, secret) }
        assertFalse(String(sealed, Charsets.ISO_8859_1).contains("correct"))
        assertArrayEquals(secret, vault.access { it.open(Secret.PASSWORD, sealed) })
        assertEquals(1, prompts)

        vault.lock()
        assertFalse(vault.unlocked.value)
        assertArrayEquals(secret, vault.access { it.open(Secret.PASSWORD, sealed) })
        assertEquals(2, prompts)

        // A new process starts locked.
        assertArrayEquals(secret, vault().access { it.open(Secret.PASSWORD, sealed) })
        assertEquals(3, prompts)
    }

    @Test
    fun simultaneousRequestsShareOnePrompt() = runTest {
        val vault = vault()
        List(5) { async { vault.unlock() } }.awaitAll()
        assertEquals(1, prompts)
    }

    @Test
    fun alwaysAskPromptsEveryTimeAndUsesItsOwnKey() = runTest {
        val vault = vault()
        val sealed = vault.accessAskingAlways { it.seal(Secret.PASSWORD, secret) }
        repeat(2) {
            assertArrayEquals(secret, vault.accessAskingAlways { it.open(Secret.PASSWORD, sealed) })
        }
        assertEquals(3, prompts)
        assertFalse(vault.unlocked.value)
        val error = runCatching { vault.access { it.open(Secret.PASSWORD, sealed) } }.exceptionOrNull()
        assertTrue(error is VaultException.Failed)
    }

    @Test
    fun aKeyCanStartAndStopAskingEveryTime() = runTest {
        val vault = vault()
        val sealed = vault.access { it.seal(Secret.PRIVATE_KEY, secret) }
        val id = database.keys().insert(SshKey(0, "key", "ssh-ed25519", null, "", "", false, sealed))
        suspend fun stored() = database.keys().get(id)!!
        for (alwaysAsk in listOf(true, false)) {
            prompts = 0
            cancel = true
            val refused = runCatching { database.setAlwaysAsk(vault, id, alwaysAsk) }.exceptionOrNull()
            assertTrue(refused is VaultException.Cancelled)
            assertEquals(!alwaysAsk, stored().alwaysAsk)

            // Even though the vault is open.
            cancel = false
            database.setAlwaysAsk(vault, id, alwaysAsk)
            assertEquals(2, prompts)
            val key = stored()
            assertEquals(alwaysAsk, key.alwaysAsk)
            assertArrayEquals(secret, vault.access(alwaysAsk) { it.open(Secret.PRIVATE_KEY, key.privateKey) })
            val other = runCatching { vault.access(!alwaysAsk) { it.open(Secret.PRIVATE_KEY, key.privateKey) } }
            assertTrue(other.exceptionOrNull() is VaultException.Failed)
        }
    }

    @Test
    fun aKeyKeepsAskingForAnIdentityThatAsksEveryTime() = runTest {
        val vault = vault()
        val sealed = vault.accessAskingAlways { it.seal(Secret.PRIVATE_KEY, secret) }
        val id = database.keys().insert(SshKey(0, "key", "ssh-ed25519", null, "", "", true, sealed))
        database.identities().save(Identity(1, "relaxed", null, null, id, alwaysAsk = false))
        database.identities().save(Identity(2, "strict", null, null, id, alwaysAsk = true))
        assertTrue(runCatching { database.setAlwaysAsk(vault, id, false) }.exceptionOrNull() is IllegalStateException)
        assertTrue(database.keys().get(id)!!.alwaysAsk)

        database.identities().delete(2)
        database.setAlwaysAsk(vault, id, false)
        assertFalse(database.keys().get(id)!!.alwaysAsk)
    }

    @Test
    fun aSecretCannotBePassedOffAsAnother() = runTest {
        val vault = vault()
        val sealed = vault.access { it.seal(Secret.PASSWORD, secret) }
        val other = runCatching { vault.access { it.open(Secret.PRIVATE_KEY, sealed) } }.exceptionOrNull()
        assertTrue(other is VaultException.Failed)
        sealed[sealed.size - 1] = (sealed.last() + 1).toByte()
        val damaged = runCatching { vault.access { it.open(Secret.PASSWORD, sealed) } }.exceptionOrNull()
        assertTrue(damaged is VaultException.Failed)
    }

    @Test
    fun cancellingCreatesNothing() = runTest {
        val vault = vault()
        cancel = true
        try {
            vault.unlock()
            fail("expected an exception")
        } catch (_: VaultException.Cancelled) {
        }
        assertTrue(database.vault().keys().first().isEmpty())
        cancel = false
        vault.unlock()
        assertTrue(vault.unlocked.value)
    }

    @Test
    fun snapshotsAreWrittenWhileLockedButNeedAnUnlockToRead() = runTest {
        val vault = vault()
        assertNull(vault.sealForLater("a", secret))
        vault.unlock()
        vault.lock()
        val sealed = vault.sealForLater("a", secret)!!
        assertEquals(1, prompts)
        assertArrayEquals(secret, vault.openForLater("a", sealed))
        assertEquals(2, prompts)
        val swapped = runCatching { vault.openForLater("b", sealed) }.exceptionOrNull()
        assertTrue(swapped is VaultException.Failed)
    }

    @Test
    fun aLostVaultCanBeResetAndKeepsWhatIsNotSecret() = runTest {
        val vault = vault()
        val sealed = vault.access { it.seal(Secret.PASSWORD, secret) }
        database.keys().insert(SshKey(1, "k", "ssh-ed25519", null, "AAAA", "SHA256:x", false, sealed))
        database.identities().save(Identity(1, "work", "me", sealed, 1, false))
        vault.lock()
        deviceKeys.keys.clear()
        try {
            vault.unlock()
            fail("expected an exception")
        } catch (_: VaultException.Lost) {
        }
        vault.reset()
        val identity = database.identities().get(1)!!
        assertEquals("me", identity.username)
        assertNull(identity.password)
        assertNull(identity.keyId)
        vault.unlock()
        assertTrue(vault.unlocked.value)
    }

    @Test
    fun locksAfterTheTimeoutEvenIfTheTimerWasFrozen() = runTest {
        val clock = TestTimeSource()
        var locks = 0
        val autoLock = AutoLock(backgroundScope, { 5.minutes }, clock) { locks++ }
        autoLock.onBackground()
        clock += 4.minutes
        autoLock.onForeground()
        assertEquals(0, locks)

        autoLock.onBackground()
        clock += 6.minutes
        autoLock.onForeground()
        assertEquals(1, locks)

        autoLock.onBackground()
        advanceTimeBy(6.minutes)
        assertEquals(2, locks)
    }

    @Test
    fun envelopesRejectForeignKeys() {
        val sealed = Envelope.seal(Envelope.newKeyPair().publicKey, "x", secret)
        assertThrows(java.security.GeneralSecurityException::class.java) {
            Envelope.open(Envelope.newKeyPair().privateKey, "x", sealed)
        }
    }

    @Test
    fun aPromptThatHasToWaitDoesNotKeepTheVaultOpen() = runTest {
        val ready = kotlinx.coroutines.CompletableDeferred<Unit>()
        val vault = Vault(database.vault(), deviceKeys, object : Authenticator {
            override suspend fun authenticate(title: String, cipher: Cipher) = cipher
            override suspend fun awaitReady() = ready.await()
        })
        val sealing = async { vault.accessAskingAlways { it.seal(Secret.PASSWORD, "a".toByteArray()) } }
        testScheduler.runCurrent()
        vault.lock()
        assertFalse(vault.unlocked.value)
        assertFalse(sealing.isCompleted)
        ready.complete(Unit)
        sealing.await()
    }
}
