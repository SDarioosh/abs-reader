package com.absreader.data.secure

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

/** Encrypts tokens with an AES-GCM key that never leaves the Android Keystore. */
@Singleton
class TokenCipher internal constructor(private val keyProvider: () -> SecretKey) {
    @Inject constructor() : this(keystoreKey())

    private val lock = Any()

    // Synchronized so two first-time callers can't each generate a key and orphan one ciphertext.
    private fun key(): SecretKey = synchronized(lock) { keyProvider() }

    fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
        val out = cipher.iv + cipher.doFinal(plain.toByteArray())
        return Base64.getEncoder().encodeToString(out)
    }

    /** Throws if [encoded] can't be decrypted; prefer [decryptOrNull] for stored values. */
    fun decrypt(encoded: String): String {
        val bytes = Base64.getDecoder().decode(encoded)
        if (bytes.size <= IV_SIZE) throw GeneralSecurityException("Ciphertext too short")
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, IV_SIZE))
        }
        return String(cipher.doFinal(bytes, IV_SIZE, bytes.size - IV_SIZE))
    }

    /**
     * Null when the value can't be decrypted: the Keystore key was lost or replaced (the app's data
     * moved to a new device, a Keystore reset, a restored backup) or the value is corrupt. Callers
     * treat that like a missing token, so the user is asked to sign in again instead of the app
     * crashing on every start.
     */
    fun decryptOrNull(encoded: String): String? = try {
        decrypt(encoded)
    } catch (_: GeneralSecurityException) {
        null
    } catch (_: IllegalArgumentException) {
        null // not Base64
    } catch (_: java.security.ProviderException) {
        null // some Keystore implementations wrap key failures in this
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "abs_reader_tokens"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_SIZE = 12

        fun keystoreKey(): () -> SecretKey {
            val keyStore by lazy { KeyStore.getInstance(KEYSTORE).apply { load(null) } }
            return {
                (keyStore.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
                    ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).apply {
                        init(
                            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                                .setKeySize(256)
                                .build()
                        )
                    }.generateKey()
            }
        }
    }
}
