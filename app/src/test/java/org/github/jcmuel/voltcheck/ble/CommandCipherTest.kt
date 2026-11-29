package org.github.jcmuel.voltcheck.ble

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CommandCipherTest {
    private val cipher = CommandCipher()

    @Test
    fun encryptRealDataCommand() {
        // The 3-byte command is zero-extended to a block internally.
        val ciphertext = cipher.encrypt(byteArrayOf(0xD1.toByte(), 0x55, 0x07))
        assertArrayEquals(hexToBytes("697EA0B5D54CF024E794772355554114"), ciphertext)
    }

    @Test
    fun encryptVersionCommand() {
        val ciphertext = cipher.encrypt(byteArrayOf(0xD1.toByte(), 0x55, 0x01))
        assertArrayEquals(hexToBytes("1AD6F05E4990AB24B84D57DF81D8766E"), ciphertext)
    }

    @Test
    fun decryptRoundTrip() {
        val plaintext = ByteArray(32) { it.toByte() }
        assertArrayEquals(plaintext, cipher.decrypt(cipher.encrypt(plaintext)))
    }

    @Test
    fun zeroExtendsPartialBlockToWholeBlock() {
        // Sub-block commands must encrypt identically whether padded by the
        // caller or by the cipher internally.
        val short = byteArrayOf(0xD1.toByte(), 0x55, 0x07)
        assertArrayEquals(cipher.encrypt(padded(short)), cipher.encrypt(short))
    }

    @Test
    fun rejectsEmptyInput() {
        assertThrows(IllegalArgumentException::class.java) { cipher.encrypt(ByteArray(0)) }
    }

    private fun padded(b: ByteArray): ByteArray {
        val out = ByteArray(b.size / 16 + 1 * 16)
        System.arraycopy(b, 0, out, 0, b.size)
        return out
    }

    private fun hexToBytes(s: String): ByteArray = s.chunked(2).map { (it.toInt(16) - 256).toByte() }.toByteArray()
}
