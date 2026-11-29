package org.github.jcmuel.voltcheck.ble

import org.github.jcmuel.voltcheck.testutil.hexToBytes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoltCheckManagerNotificationTest : VoltCheckManagerTestBase() {
    @Test
    fun unparseableNotification_keepsLastReading() {
        connectAndSubscribe()
        device.notify(REAL_DATA_FRAME)
        val before = manager.state.value
        assertTrue(before is BleState.Receiving)

        // A header-less frame: the parser must reject it and keep the last reading.
        device.rawNotify(hexToBytes("C0C0C0C0C0C0C0C0C0"))
        assertEquals(before, manager.state.value)
    }

    @Test
    fun realDataAck_keepsLastReading() {
        connectAndSubscribe()
        device.notify(REAL_DATA_FRAME)
        val before = manager.state.value
        assertTrue(before is BleState.Receiving)

        device.notify(ACK_FRAME)
        assertEquals(before, manager.state.value)
    }

    @Test
    fun unknownFrame_keepsLastReading() {
        connectAndSubscribe()
        device.notify(REAL_DATA_FRAME)
        val before = manager.state.value
        assertTrue(before is BleState.Receiving)

        // A valid header with an unknown sub-command id.
        device.notify(hexToBytes("D15500AABBCCDD"))
        assertEquals(before, manager.state.value)
    }

    @Test
    fun malformedPayload_keepsLastReading() {
        connectAndSubscribe()
        device.notify(REAL_DATA_FRAME)
        val before = manager.state.value
        assertTrue(before is BleState.Receiving)

        // 3 bytes is not a whole cipher block: the manager drops it silently.
        device.rawNotify("ABC".toByteArray(Charsets.US_ASCII))
        assertEquals(before, manager.state.value)
    }

    @Test
    fun nonAsciiPlaintext_decodesToHex() {
        // Frames are decrypted to BINARY bytes; a byte >= 0x80 must
        // survive the decode as hex, so this frame (non-ASCII trailer) verifies that.
        connectAndSubscribe()
        // D155 07 | flag=00 | temp=19 (25C) | status=02 | power=01 | volt=04FE (12.78)
        // plus a non-ASCII trailer the parser ignores.
        device.notify(hexToBytes("D155070019020104FE" + "C080C080C080C080"))

        val state = manager.state.value
        assertTrue("expected Receiving but was $state", state is BleState.Receiving)
        val r = state as BleState.Receiving
        assertEquals(12.78f, r.voltage!!, 0.001f)
        assertEquals(25, r.temperatureC)
    }
}
