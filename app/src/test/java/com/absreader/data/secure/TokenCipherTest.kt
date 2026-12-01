package com.absreader.data.secure

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class TokenCipherTest {
    private fun newKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test fun `round trips`() {
        val key = newKey()
        val cipher = TokenCipher { key }
        assertEquals("token", cipher.decryptOrNull(cipher.encrypt("token")))
    }

    @Test fun `value encrypted with a lost key reads as missing instead of throwing`() {
        // The Keystore key doesn't move with the app's data (device transfer, Keystore reset).
        val old = TokenCipher(newKey().let { k -> { k } })
        val encrypted = old.encrypt("token")
        val replaced = TokenCipher(newKey().let { k -> { k } })
        assertNull(replaced.decryptOrNull(encrypted))
    }

    @Test fun `garbage reads as missing`() {
        val cipher = TokenCipher(newKey().let { k -> { k } })
        assertNull(cipher.decryptOrNull("not base64 !!"))
        assertNull(cipher.decryptOrNull(""))
        assertNull(cipher.decryptOrNull("AAAA"))
    }
}
