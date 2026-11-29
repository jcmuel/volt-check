package org.github.jcmuel.voltcheck.ble

import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * AES-128-CBC (no padding) block cipher used by the device's GATT command channel.
 *
 * The key and IV are hardcoded constants that match the car firmware's own
 * copy; nothing is exchanged at runtime. The cipher provides obfuscation
 * against casual sniffing, not confidentiality — there is no per-device
 * keying or key exchange.
 *
 * Commands shorter than one block are zero-extended to the next whole block; plaintext
 * and ciphertext must be whole-block sized. The cipher is stateless, so instances are
 * thread-safe.
 */
class CommandCipher {
    private val key = SecretKeySpec(KEY, "AES")
    private val iv = IvParameterSpec(ByteArray(BLOCK_SIZE))

    fun encrypt(plaintext: ByteArray): ByteArray {
        require(plaintext.isNotEmpty()) { "plaintext must not be empty" }
        if (plaintext.size % BLOCK_SIZE == 0) {
            return cipher(Cipher.ENCRYPT_MODE).doFinal(plaintext)
        }
        // Commands shorter than one block are zero-extended to a whole block
        // before encryption; the device expects the padded ciphertext.
        val padded = ByteArray((plaintext.size / BLOCK_SIZE + 1) * BLOCK_SIZE)
        System.arraycopy(plaintext, 0, padded, 0, plaintext.size)
        return cipher(Cipher.ENCRYPT_MODE).doFinal(padded)
    }

    fun decrypt(ciphertext: ByteArray): ByteArray {
        require(ciphertext.size >= BLOCK_SIZE && ciphertext.size % BLOCK_SIZE == 0) {
            "ciphertext must be a whole multiple of $BLOCK_SIZE bytes"
        }
        return cipher(Cipher.DECRYPT_MODE).doFinal(ciphertext)
    }

    private fun cipher(mode: Int): Cipher {
        val c = Cipher.getInstance("AES/CBC/NoPadding")
        c.init(mode, key, iv)
        return c
    }

    companion object {
        const val BLOCK_SIZE = 16

        private val KEY =
            byteArrayOf(
                0x6C,
                0x65,
                0x61,
                0x67,
                0x65,
                0x6E,
                0x64,
                0xFF.toByte(),
                0xFE.toByte(),
                0x30,
                0x31,
                0x30,
                0x30,
                0x30,
                0x30,
                0x39,
            )
    }
}
