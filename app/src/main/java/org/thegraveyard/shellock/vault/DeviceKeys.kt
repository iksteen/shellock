package org.thegraveyard.shellock.vault

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import java.security.GeneralSecurityException
import java.security.InvalidAlgorithmParameterException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Keys that never leave the device's secure hardware. */
interface DeviceKeys {
    /** Creates the key if needed. The cipher works only after the user authenticates. */
    fun encryptor(alias: String): Cipher

    /** @throws VaultException.Lost if the key is gone. */
    fun decryptor(alias: String, iv: ByteArray): Cipher

    fun delete(alias: String)
}

class AndroidDeviceKeys : DeviceKeys {
    private val store = KeyStore.getInstance(PROVIDER).apply { load(null) }

    override fun encryptor(alias: String): Cipher {
        // A leftover key would belong to a vault that no longer exists.
        val key = try {
            try {
                generate(alias, strongBox = true)
            } catch (_: StrongBoxUnavailableException) {
                generate(alias, strongBox = false)
            }
        } catch (e: InvalidAlgorithmParameterException) {
            // How the Keystore reports a missing screen lock.
            throw VaultException.NoScreenLock(e)
        } catch (e: IllegalStateException) {
            throw VaultException.NoScreenLock(e)
        }
        return cipher().apply { init(Cipher.ENCRYPT_MODE, key) }
    }

    override fun decryptor(alias: String, iv: ByteArray): Cipher {
        try {
            val key = store.getKey(alias, null) as SecretKey? ?: throw VaultException.Lost()
            return cipher().apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv)) }
        } catch (e: KeyPermanentlyInvalidatedException) {
            throw VaultException.Lost(e)
        } catch (e: GeneralSecurityException) {
            throw VaultException.Failed(e.message ?: "the Keystore refused the key", e)
        }
    }

    override fun delete(alias: String) = store.deleteEntry(alias)

    private fun cipher() = Cipher.getInstance("AES/GCM/NoPadding")

    private fun generate(alias: String, strongBox: Boolean): SecretKey {
        val purposes = KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        val spec = KeyGenParameterSpec.Builder(alias, purposes)
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setUserAuthenticationRequired(true)
            // Zero seconds: every use needs its own authentication.
            .setUserAuthenticationParameters(
                0,
                KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL,
            )
            .setUnlockedDeviceRequired(true)
            .setIsStrongBoxBacked(strongBox)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).run {
            init(spec)
            generateKey()
        }
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
    }
}
