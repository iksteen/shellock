package org.thegraveyard.shellock.vault

import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.spec.MGF1ParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec

const val GCM_IV_BYTES = 12
const val GCM_TAG_BITS = 128
private const val KEY_BYTES = 32
private const val RSA_BITS = 3072

fun randomBytes(size: Int) = ByteArray(size).also(SecureRandom()::nextBytes)

fun newDataKey() = randomBytes(KEY_BYTES)

/** AES-256-GCM with a random nonce in front. The context is authenticated, not stored. */
object Aead {
    fun seal(key: ByteArray, context: String, data: ByteArray): ByteArray {
        val iv = randomBytes(GCM_IV_BYTES)
        return iv + cipher(Cipher.ENCRYPT_MODE, key, iv, context).doFinal(data)
    }

    /** @throws GeneralSecurityException if the data was damaged or made for something else. */
    fun open(key: ByteArray, context: String, sealed: ByteArray): ByteArray {
        if (sealed.size <= GCM_IV_BYTES) throw GeneralSecurityException("sealed data is too short")
        val iv = sealed.copyOf(GCM_IV_BYTES)
        return cipher(Cipher.DECRYPT_MODE, key, iv, context)
            .doFinal(sealed, GCM_IV_BYTES, sealed.size - GCM_IV_BYTES)
    }

    private fun cipher(mode: Int, key: ByteArray, iv: ByteArray, context: String) =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            updateAAD(context.toByteArray())
        }
}

/** Encryption that needs only a public key, for data written while the vault is locked. */
object Envelope {
    class KeyPair(val publicKey: ByteArray, val privateKey: ByteArray)

    private val oaep = OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT)

    fun newKeyPair(): KeyPair {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(RSA_BITS) }.generateKeyPair()
        return KeyPair(pair.public.encoded, pair.private.encoded)
    }

    fun seal(publicKey: ByteArray, context: String, data: ByteArray): ByteArray {
        val recipient = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(publicKey))
        val dataKey = newDataKey()
        try {
            val wrapped = rsa(Cipher.ENCRYPT_MODE, recipient).doFinal(dataKey)
            return wrapped + Aead.seal(dataKey, context, data)
        } finally {
            dataKey.fill(0)
        }
    }

    fun open(privateKey: ByteArray, context: String, sealed: ByteArray): ByteArray {
        val recipient = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(privateKey))
        val wrappedSize = RSA_BITS / 8
        if (sealed.size <= wrappedSize) throw GeneralSecurityException("sealed data is too short")
        val dataKey = rsa(Cipher.DECRYPT_MODE, recipient).doFinal(sealed, 0, wrappedSize)
        try {
            return Aead.open(dataKey, context, sealed.copyOfRange(wrappedSize, sealed.size))
        } finally {
            dataKey.fill(0)
        }
    }

    private fun rsa(mode: Int, key: java.security.Key) =
        Cipher.getInstance("RSA/ECB/OAEPPadding").apply { init(mode, key, oaep) }
}
