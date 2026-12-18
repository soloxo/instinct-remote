package com.instinct.remote

import android.util.Base64
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * AES-256-GCM encryption/decryption helper.
 * Key = SHA-256(secret UTF-8 bytes), used as raw 32 bytes.
 * Wire format = Base64(12-byte nonce || ciphertext || 16-byte GCM tag).
 */
class CryptoManager(secret: String) {
    private val keySpec: SecretKeySpec
    private val secureRandom = SecureRandom()

    init {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(secret.toByteArray(Charsets.UTF_8))
        keySpec = SecretKeySpec(digest, "AES")
    }

    fun encrypt(plaintext: ByteArray): String {
        val nonce = ByteArray(NONCE_SIZE)
        secureRandom.nextBytes(nonce)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(TAG_BITS, nonce))
        val cipherTextWithTag = cipher.doFinal(plaintext)

        val combined = ByteArray(NONCE_SIZE + cipherTextWithTag.size)
        System.arraycopy(nonce, 0, combined, 0, NONCE_SIZE)
        System.arraycopy(cipherTextWithTag, 0, combined, NONCE_SIZE, cipherTextWithTag.size)
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    fun decrypt(base64Payload: String): ByteArray {
        val raw = Base64.decode(base64Payload.trim(), Base64.DEFAULT)
        if (raw.size < NONCE_SIZE + TAG_SIZE) {
            throw IllegalArgumentException("Payload too short (${raw.size} bytes)")
        }

        val nonce = raw.copyOfRange(0, NONCE_SIZE)
        val cipherTextWithTag = raw.copyOfRange(NONCE_SIZE, raw.size)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(TAG_BITS, nonce))
        return cipher.doFinal(cipherTextWithTag)
    }

    companion object {
        private const val NONCE_SIZE = 12
        private const val TAG_SIZE = 16
        private const val TAG_BITS = 128
    }
}
