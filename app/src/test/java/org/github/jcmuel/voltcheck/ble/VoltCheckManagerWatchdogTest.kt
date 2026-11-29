package org.github.jcmuel.voltcheck.ble

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattDescriptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoltCheckManagerWatchdogTest : VoltCheckManagerTestBase() {
    @Test
    fun subscriptionWatchdog_firesWhenNoMeasurementArrives() {
        connectAndSubscribe()
        // The version frame already published a Receiving state (firmware only, no
        // measurement) — but the subscription is still armed, so the watchdog is live.
        assertTrue(manager.state.value is BleState.Receiving)

        // No real-data frame ever arrives — the device accepted the subscription
        // write but stays silent. Advance past the subscription watchdog.
        advance(SUBSCRIPTION_TIMEOUT)

        assertEquals(
            BleState.Disconnected("No measurement received; retrying..."),
            manager.state.value,
        )
    }

    @Test
    fun bringUpWatchdog_firesWhenConnectionNeverEstablishes() {
        manager.start()
        device.advertise()
        assertEquals(BleState.Connecting(device.address), manager.state.value)

        // No connect event ever fires (connectGatt returned a gatt, but the link
        // never comes up). Advance past the bring-up watchdog.
        advance(10_000L)

        val state = manager.state.value
        assertTrue(
            "expected Disconnected but was $state",
            state is BleState.Disconnected,
        )
    }

    @Test
    fun connectGattReturnsNull_schedulesReconnect() {
        // Robolectric's shadow always returns a non-null gatt from connectGatt,
        // so the seam is overridden to return one (same pattern as writeCccd).
        val nullGattManager =
            object : VoltCheckManager(app, scheduler, clock) {
                override fun connectGatt(device: BluetoothDevice): BluetoothGatt? = null
            }
        device.primeForConnection()
        nullGattManager.start()
        device.advertise()

        // connectGatt returned null: no GATT object, no callback — the manager
        // must not get stuck in Connecting.
        val state = nullGattManager.state.value
        assertTrue(
            "expected Disconnected but was $state",
            state is BleState.Disconnected,
        )

        // The reconnect is scheduled; advancing past the delay re-scans.
        advance(RECONNECT_DELAY)
        assertTrue(nullGattManager.state.value is BleState.Scanning)
    }

    @Test
    fun failedConnectionStatus_routesToReconnect() {
        manager.start()
        device.advertise()
        device.connect(status = 0x80) // GATT_FAILURE
        val state = manager.state.value
        assertTrue(
            "expected Disconnected but was $state",
            state is BleState.Disconnected,
        )
    }

    @Test
    fun failedCccdWrite_transitionsToError() {
        // Robolectric hardcodes the CCCD write status to GATT_SUCCESS with no hook to
        // simulate a failure, so the seam is overridden to return one.
        val failingManager =
            object : VoltCheckManager(app, scheduler, clock) {
                override fun writeCccd(
                    gatt: BluetoothGatt,
                    descriptor: BluetoothGattDescriptor,
                ): Int = BluetoothGatt.GATT_FAILURE
            }

        failingManager.start()
        device.advertise()
        device.connect()
        advance(GATT_STEP_DELAY) // discoverStep fires; discovery auto-completes
        advance(GATT_STEP_DELAY) // subscribeStep fires -> CCCD write fails

        val state = failingManager.state.value
        assertTrue(
            "expected an Error after a failed CCCD write but was $state",
            state is BleState.Error,
        )
        assertTrue(
            state.toString().contains("notification descriptor"),
        )
    }
}
