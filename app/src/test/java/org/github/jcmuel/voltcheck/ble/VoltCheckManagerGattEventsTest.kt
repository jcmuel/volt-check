package org.github.jcmuel.voltcheck.ble

import android.bluetooth.BluetoothGatt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoltCheckManagerGattEventsTest : VoltCheckManagerTestBase() {
    @Test
    fun duplicateConnected_isIgnored_andBringUpCompletes() {
        manager.start()
        device.advertise()
        device.connect()
        advance(GATT_STEP_DELAY) // discoverStep fires; discovery auto-completes

        // A duplicate/stale CONNECTED for the same gatt must not re-run bring-up
        // (that would reset the phase and swallow the real onServicesDiscovered).
        device.connect()
        advance(GATT_STEP_DELAY)
        advance(GATT_STEP_DELAY) // armStep fires (version command)
        device.notify(VERSION_FRAME)
        advance(POLL_DELAY)
        device.notify(REAL_DATA_FRAME)

        val state = manager.state.value
        assertTrue("expected Receiving but was $state", state is BleState.Receiving)
    }

    @Test
    fun staleConnected_afterCloseGatt_isIgnored() {
        manager.start()
        device.advertise()
        device.connect()
        device.disconnect() // closeGatt runs; currentGatt is nulled
        advance(RECONNECT_DELAY) // reconnectRunnable re-scans

        // A late CONNECTED for the old (now-closed) gatt must not restart bring-up.
        device.connect()

        // The manager must still be in a clean state (Scanning from the re-scan),
        // not wedged in Connecting/Subscribing from the stale event.
        val state = manager.state.value
        assertTrue(
            "expected Scanning but was $state",
            state is BleState.Scanning,
        )
    }

    @Test
    fun staleNotification_afterCloseGatt_doesNotRepublishReceiving() {
        // A late notification on the old (now-closed) gatt must not republish
        // Receiving after Disconnected, which would corrupt the state timeline
        // and show an empty address.
        connectAndSubscribe()
        device.notify(REAL_DATA_FRAME)
        assertTrue(manager.state.value is BleState.Receiving)

        device.disconnect() // closeGatt nulls currentGatt
        assertEquals(
            BleState.Disconnected("Disconnected (status 0x00)"),
            manager.state.value,
        )

        // A late notification on the same (old) gatt must be ignored.
        device.notify(REAL_DATA_FRAME)
        assertEquals(
            BleState.Disconnected("Disconnected (status 0x00)"),
            manager.state.value,
        )
    }

    @Test
    fun staleServicesDiscovered_afterCloseGatt_isIgnored() {
        connectAndSubscribe()
        device.disconnect() // closeGatt nulls currentGatt
        assertEquals(
            BleState.Disconnected("Disconnected (status 0x00)"),
            manager.state.value,
        )

        // A stale onServicesDiscovered on the old gatt must not re-run subscribe.
        manager.handleServicesDiscovered(device.gatt(), BluetoothGatt.GATT_SUCCESS)
        assertEquals(
            BleState.Disconnected("Disconnected (status 0x00)"),
            manager.state.value,
        )
    }
}
