package org.thegraveyard.shellock.vault

import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Stands in for the Keystore. */
class FakeDeviceKeys : DeviceKeys {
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
