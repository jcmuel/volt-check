package org.github.jcmuel.voltcheck.ble

import android.bluetooth.BluetoothGatt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoltCheckManagerDisconnectTest : VoltCheckManagerTestBase() {
    @Test
    fun disconnectSchedulesReconnect() {
        connectAndSubscribe()
        device.notify(REAL_DATA_FRAME)
        assertTrue(manager.state.value is BleState.Receiving)

        device.disconnect()
        assertEquals(
            BleState.Disconnected("Disconnected (status 0x00)"),
            manager.state.value,
        )

        // Reconnect fires after RECONNECT_DELAY; the manager re-scans.
        advance(RECONNECT_DELAY)
        assertTrue(manager.state.value is BleState.Scanning)
    }

    @Test
    fun stopPreventsReconnectAfterDisconnect() {
        connectAndSubscribe()
        device.disconnect()
        manager.stop()
        advance(RECONNECT_DELAY)
        assertEquals(BleState.Idle, manager.state.value)
    }

    @Test
    fun strayDisconnect_afterStopAndResume_isIgnored() {
        // A disconnect callback delivered by stop()'s own gatt.disconnect() can
        // arrive after a fresh resume has already started. Acting on it would
        // overwrite the new Scanning with Disconnected and post a stray reconnect.
        connectAndSubscribe()
        device.notify(REAL_DATA_FRAME)
        assertTrue(manager.state.value is BleState.Receiving)

        // Stop tears down the gatt (closeGatt nulls currentGatt).
        manager.stop()
        assertEquals(BleState.Idle, manager.state.value)

        // A fresh resume starts a new scan.
        manager.start()
        assertTrue(manager.state.value is BleState.Scanning)

        // The stray disconnect for the old (already closed) gatt arrives now:
        // the identity guard must swallow it.
        manager.onConnectionLost(device.gatt(), BluetoothGatt.GATT_SUCCESS)
        assertTrue(
            "stray disconnect must not overwrite the fresh scan: ${manager.state.value}",
            manager.state.value is BleState.Scanning,
        )

        // And no stray reconnect was posted: a reconnect would re-scan and reset
        // the scan deadline to SCAN_TIMEOUT. Advancing past the reconnect delay
        // only decrements the remaining counter by the tick amount.
        val scanBefore = manager.state.value as BleState.Scanning
        val deadlineBefore = clock.now().toEpochMilliseconds() + scanBefore.remainingMillis
        advance(RECONNECT_DELAY)
        val scanAfter = manager.state.value as BleState.Scanning
        val deadlineAfter = clock.now().toEpochMilliseconds() + scanAfter.remainingMillis
        assertEquals(deadlineBefore, deadlineAfter)
    }

    @Test
    fun protocolError_autoReconnects() {
        // A transient protocol failure (missing service on a flaky discovery)
        // must auto-reconnect like a disconnect does.
        val failingManager =
            object : VoltCheckManager(app, scheduler, clock) {
                override fun handleServicesDiscovered(
                    gatt: BluetoothGatt,
                    status: Int,
                ) {
                    super.handleServicesDiscovered(gatt, BluetoothGatt.GATT_FAILURE)
                }
            }
        failingManager.start()
        device.advertise()
        device.connect()
        advance(GATT_STEP_DELAY) // discoverStep fires; shadow auto-callback hits the seam

        assertTrue(
            "expected Error but was ${failingManager.state.value}",
            failingManager.state.value is BleState.Error,
        )

        // The reconnect is scheduled; advancing past the delay re-scans.
        advance(RECONNECT_DELAY)
        assertTrue(failingManager.state.value is BleState.Scanning)
    }

    @Test
    fun stopPreventsReconnectAfterProtocolError() {
        // A user stop after a protocol error must not reconnect. The terminal
        // Error state is preserved (not overwritten with Idle) so the
        // diagnostic stays visible; the button shows Connect from there.
        val failingManager =
            object : VoltCheckManager(app, scheduler, clock) {
                override fun handleServicesDiscovered(
                    gatt: BluetoothGatt,
                    status: Int,
                ) {
                    super.handleServicesDiscovered(gatt, BluetoothGatt.GATT_FAILURE)
                }
            }
        failingManager.start()
        device.advertise()
        device.connect()
        advance(GATT_STEP_DELAY) // discoverStep fires; shadow auto-callback hits the seam
        val error = failingManager.state.value as BleState.Error
        failingManager.stop()
        advance(RECONNECT_DELAY)
        assertEquals(
            "stop() must preserve the terminal Error state",
            error,
            failingManager.state.value,
        )
    }
}
