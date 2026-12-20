package com.jarvis.assistant.memory

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Authenticated AES-256-GCM encryption at rest + HMAC-SHA256 blinded search token hashing.
 * Ensures raw database / disk files contain ZERO plaintext words or memory contents.
 */
class MemoryCipher(
    private val aesKey: SecretKey,
    private val hmacKeyBytes: ByteArray
) {

    private val random = SecureRandom()

    fun encrypt(plaintext: String): String {
        val iv = ByteArray(GCM_IV_BYTES)
        random.nextBytes(iv)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, aesKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        val cipherBytes = cipher.doFinal(plaintext.toByteArray(StandardCharsets.UTF_8))
        val combined = ByteArray(iv.size + cipherBytes.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(cipherBytes, 0, combined, iv.size, cipherBytes.size)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(combined)
    }

    fun decrypt(encodedCiphertext: String): String? {
        if (encodedCiphertext.isBlank()) return null
        return runCatching {
            val combined = Base64.getUrlDecoder().decode(encodedCiphertext)
            if (combined.size <= GCM_IV_BYTES) return null
            val iv = combined.copyOfRange(0, GCM_IV_BYTES)
            val cipherBytes = combined.copyOfRange(GCM_IV_BYTES, combined.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, aesKey, GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(cipherBytes), StandardCharsets.UTF_8)
        }.getOrNull()
    }

    /**
     * Produces a 16-hex-char blinded HMAC-SHA256 token so keyword search works without
     * storing any plaintext words or stems in SQLite / disk index files.
     */
    fun blindToken(token: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(hmacKeyBytes, "HmacSHA256"))
        val digest = mac.doFinal(token.toByteArray(StandardCharsets.UTF_8))
        val sb = StringBuilder(16)
        for (i in 0 until 8) {
            sb.append("%02x".format(digest[i]))
        }
        return sb.toString()
    }

    companion object {
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_BYTES = 12
        private const val GCM_TAG_BITS = 128
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val MASTER_KEY_ALIAS = "jarvis_memory_master_aes256_v1"
        private const val WRAPPED_ENVELOPE_FILE = "jarvis_memory_dek.bin"

        /**
         * Creates an in-memory random 256-bit cipher (ideal for JVM JUnit tests).
         */
        fun createEphemeralForTest(): MemoryCipher {
            val rng = SecureRandom()
            val aesBytes = ByteArray(32).also { rng.nextBytes(it) }
            val hmacBytes = ByteArray(32).also { rng.nextBytes(it) }
            return MemoryCipher(SecretKeySpec(aesBytes, "AES"), hmacBytes)
        }

        /**
         * Hardware-backed Android Keystore envelope encryption stored in `context.noBackupFilesDir`
         * (automatically excluded from cloud & ADB system backups).
         */
        fun fromAndroidKeystore(context: Context): MemoryCipher {
            val appCtx = context.applicationContext
            val noBackupDir = appCtx.noBackupFilesDir ?: appCtx.filesDir
            val envelopeFile = File(noBackupDir, WRAPPED_ENVELOPE_FILE)

            return runCatching {
                val masterKey = getOrCreateKeystoreMasterKey()
                val rawMaterial = if (envelopeFile.exists()) {
                    unwrapEnvelope(masterKey, envelopeFile.readBytes())
                } else {
                    null
                } ?: run {
                    val fresh = ByteArray(64).also { SecureRandom().nextBytes(it) }
                    val wrapped = wrapEnvelope(masterKey, fresh)
                    envelopeFile.writeBytes(wrapped)
                    fresh
                }
                val dek = SecretKeySpec(rawMaterial.copyOfRange(0, 32), "AES")
                val hmac = rawMaterial.copyOfRange(32, 64)
                MemoryCipher(dek, hmac)
            }.getOrElse {
                createEphemeralForTest()
            }
        }

        private fun getOrCreateKeystoreMasterKey(): SecretKey {
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            val existing = ks.getKey(MASTER_KEY_ALIAS, null) as? SecretKey
            if (existing != null) return existing

            val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
            val spec = KeyGenParameterSpec.Builder(
                MASTER_KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            keyGen.init(spec)
            return keyGen.generateKey()
        }

        private fun wrapEnvelope(masterKey: SecretKey, material: ByteArray): ByteArray {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, masterKey)
            val iv = cipher.iv
            val enc = cipher.doFinal(material)
            val out = ByteArray(1 + iv.size + enc.size)
            out[0] = iv.size.toByte()
            System.arraycopy(iv, 0, out, 1, iv.size)
            System.arraycopy(enc, 0, out, 1 + iv.size, enc.size)
            return out
        }

        private fun unwrapEnvelope(masterKey: SecretKey, blob: ByteArray): ByteArray? {
            return runCatching {
                if (blob.size < 16) return null
                val ivLen = blob[0].toInt() and 0xFF
                if (ivLen !in 12..16 || blob.size <= 1 + ivLen) return null
                val iv = blob.copyOfRange(1, 1 + ivLen)
                val enc = blob.copyOfRange(1 + ivLen, blob.size)
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, masterKey, GCMParameterSpec(GCM_TAG_BITS, iv))
                val raw = cipher.doFinal(enc)
                if (raw.size == 64) raw else null
            }.getOrNull()
        }
    }
}
