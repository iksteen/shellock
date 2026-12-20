package org.thegraveyard.shellock.vault

import java.security.GeneralSecurityException
import javax.crypto.Cipher
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.thegraveyard.shellock.data.VaultDao
import org.thegraveyard.shellock.data.VaultKey

sealed class VaultException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class Cancelled : VaultException("Unlocking was cancelled")

    class NoScreenLock(cause: Throwable? = null) :
        VaultException("Set a screen lock on this device to save passwords and keys", cause)

    /** Android destroys the keys when the screen lock is removed. */
    class Lost(cause: Throwable? = null) :
        VaultException("The screen lock was removed, so Android destroyed the vault's key. Reset the vault under Settings", cause)

    class Failed(message: String, cause: Throwable? = null) : VaultException(message, cause)
}

/** Shows the system prompt that makes a [DeviceKeys] cipher usable. */
fun interface Authenticator {
    /** @throws VaultException if the user did not authenticate. */
    suspend fun authenticate(title: String, cipher: Cipher): Cipher

    /** Waits until a prompt can be shown: not while the app is in the background. */
    suspend fun awaitReady() {}
}

/** What a sealed value is, so that one cannot be passed off as another. */
enum class Secret { PRIVATE_KEY, PASSWORD }

/** Access to one data key, valid only inside the block it was passed to. */
class Sealer internal constructor(private val dataKey: ByteArray) {
    fun seal(kind: Secret, data: ByteArray) = Aead.seal(dataKey, kind.name, data)

    fun open(kind: Secret, sealed: ByteArray): ByteArray = try {
        Aead.open(dataKey, kind.name, sealed)
    } catch (e: GeneralSecurityException) {
        throw VaultException.Failed("This saved secret is damaged", e)
    }
}

/**
 * Keeps secrets encrypted under data keys, which are themselves encrypted by keys in the
 * Android Keystore that need the user's fingerprint, face or screen lock.
 *
 * The main data key stays in memory until [lock]. The one for "always ask" secrets is
 * discarded after each use.
 */
class Vault(
    private val dao: VaultDao,
    private val deviceKeys: DeviceKeys,
    private val authenticator: Authenticator,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val mutex = Mutex()
    private var mainKey: ByteArray? = null

    private val _unlocked = MutableStateFlow(false)
    val unlocked: StateFlow<Boolean> = _unlocked.asStateFlow()

    /** Unlocks, or creates the vault when used for the first time. */
    suspend fun unlock() = access { }

    suspend fun <T> access(block: (Sealer) -> T): T = withMainKey { key -> withContext(io) { block(Sealer(key)) } }

    private suspend fun <T> withMainKey(block: suspend (ByteArray) -> T): T {
        // Outside the mutex: waiting must not keep the vault from being locked.
        if (mainKey == null) authenticator.awaitReady()
        return mutex.withLock {
            val key = mainKey ?: dataKey(MAIN).also {
                mainKey = it
                _unlocked.value = true
            }
            block(key)
        }
    }

    /** Like [access], but always shows the prompt. */
    suspend fun <T> accessAskingAlways(block: (Sealer) -> T): T {
        authenticator.awaitReady()
        return mutex.withLock {
            val key = dataKey(ALWAYS_ASK)
            try {
                withContext(io) { block(Sealer(key)) }
            } finally {
                key.fill(0)
            }
        }
    }

    /** Waits for an operation in progress, so that it does not lose its key halfway. */
    suspend fun lock() = mutex.withLock { wipe() }

    /** Forgets everything that is encrypted. The way out of [VaultException.Lost]. */
    suspend fun reset() = mutex.withLock {
        wipe()
        dao.reset()
        withContext(io) { listOf(MAIN, ALWAYS_ASK).forEach(deviceKeys::delete) }
    }

    /** Whether [sealForLater] works. Not yet with only secrets that ask every time. */
    val canSealForLater: Flow<Boolean> = dao.keys().map { keys -> keys.any { it.name == ENVELOPE_PUBLIC } }

    /** Encrypts data that only an unlocked vault can read. Null if there is no vault for it yet. */
    suspend fun sealForLater(context: String, data: ByteArray): ByteArray? {
        val recipient = dao.get(ENVELOPE_PUBLIC) ?: return null
        return withContext(io) { Envelope.seal(recipient.sealed, context, data) }
    }

    suspend fun openForLater(context: String, sealed: ByteArray): ByteArray {
        val stored = dao.get(ENVELOPE_PRIVATE) ?: throw VaultException.Lost()
        return withMainKey { key ->
            withContext(io) {
                try {
                    val private = Aead.open(key, ENVELOPE_PRIVATE, stored.sealed)
                    try {
                        Envelope.open(private, context, sealed)
                    } finally {
                        private.fill(0)
                    }
                } catch (e: GeneralSecurityException) {
                    throw VaultException.Failed("The saved data is damaged", e)
                }
            }
        }
    }

    private fun wipe() {
        mainKey?.fill(0)
        mainKey = null
        _unlocked.value = false
    }

    private suspend fun dataKey(name: String): ByteArray {
        val stored = dao.get(name) ?: return createDataKey(name)
        val iv = stored.sealed.copyOf(GCM_IV_BYTES)
        val locked = withContext(io) { deviceKeys.decryptor(name, iv) }
        val cipher = authenticator.authenticate("Unlock Shellock", locked)
        return withContext(io) {
            finish { cipher.doFinal(stored.sealed, GCM_IV_BYTES, stored.sealed.size - GCM_IV_BYTES) }
        }
    }

    private suspend fun createDataKey(name: String): ByteArray {
        val locked = withContext(io) { deviceKeys.encryptor(name) }
        val cipher = authenticator.authenticate("Protect your passwords and keys", locked)
        return withContext(io) {
            val key = newDataKey()
            val rows = mutableListOf(VaultKey(name, cipher.iv + finish { cipher.doFinal(key) }))
            if (name == MAIN) {
                val pair = Envelope.newKeyPair()
                rows += VaultKey(ENVELOPE_PUBLIC, pair.publicKey)
                rows += VaultKey(ENVELOPE_PRIVATE, Aead.seal(key, ENVELOPE_PRIVATE, pair.privateKey))
                pair.privateKey.fill(0)
            }
            dao.insert(rows)
            key
        }
    }

    private inline fun finish(block: () -> ByteArray) = try {
        block()
    } catch (e: GeneralSecurityException) {
        throw VaultException.Failed("The vault could not be opened", e)
    }

    private companion object {
        const val MAIN = "main"
        const val ALWAYS_ASK = "always_ask"
        const val ENVELOPE_PUBLIC = "envelope_public"
        const val ENVELOPE_PRIVATE = "envelope_private"
    }
}
