package org.github.jcmuel.voltcheck.ble

import android.bluetooth.le.ScanResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf

class VoltCheckManagerScanTest : VoltCheckManagerTestBase() {
    @Test
    fun scanToReceiving_happyPath() {
        manager.start()
        assertTrue(manager.state.value is BleState.Scanning)

        device.advertise()
        assertEquals(BleState.Connecting(device.address), manager.state.value)

        device.connect()
        // Paced bring-up: connect -> discover -> subscribe -> arm.
        advance(GATT_STEP_DELAY) // discoverStep fires; the shadow auto-completes
        // discovery and the manager schedules subscribeStep
        advance(GATT_STEP_DELAY) // subscribeStep fires (CCCD write)
        advance(GATT_STEP_DELAY) // armStep fires (version command)
        device.notify(VERSION_FRAME)
        advance(POLL_DELAY)
        device.notify(REAL_DATA_FRAME)

        val state = manager.state.value
        assertTrue("expected Receiving but was $state", state is BleState.Receiving)
        val r = state as BleState.Receiving
        assertEquals(12.6f, r.voltage!!, 0.001f)
        assertEquals(25, r.temperatureC)
        assertEquals(1.8f, r.firmwareVersion!!, 0.001f)
    }

    @Test
    fun scanTimesOut_whenNoDeviceFound() {
        manager.start()
        assertTrue(manager.state.value is BleState.Scanning)

        // No advertisement ever arrives. Advance past the 15 s scan timeout.
        advance(SCAN_TIMEOUT)

        assertEquals(BleState.DeviceNotFound, manager.state.value)
    }

    @Test
    fun scanTimesOut_evenIfUnrelatedDeviceAdvertises() {
        manager.start()
        device.advertise(name = "Other Device")
        advance(SCAN_TIMEOUT)
        assertEquals(BleState.DeviceNotFound, manager.state.value)
    }

    @Test
    fun scanTimeoutIsTerminal_noAutoRescan() {
        manager.start()
        advance(SCAN_TIMEOUT)
        assertEquals(BleState.DeviceNotFound, manager.state.value)

        // Time passing on its own must not restart the scan: the user presses
        // Connect to start a fresh window.
        advance(60_000)
        assertEquals(BleState.DeviceNotFound, manager.state.value)
    }

    @Test
    fun scanCountdownDecreases_overTime() {
        manager.start()
        val initial = (manager.state.value as BleState.Scanning).remainingMillis
        assertEquals(SCAN_TIMEOUT, initial)

        // A second has elapsed; the tick has republished the remaining time.
        advance(SCAN_TICK)
        val after = (manager.state.value as BleState.Scanning).remainingMillis
        val upperBound = SCAN_TIMEOUT - SCAN_TICK
        assertTrue("expected <= $upperBound ms but was $after", after <= upperBound)
        assertTrue("expected > 0 ms but was $after", after > 0)
    }

    @Test
    fun connectTapWhileScanning_refreshesCountdown() {
        manager.start()
        advance(SCAN_TICK)
        // A repeat Connect tap must not restart the window; it only republishes.
        manager.start()
        val state = manager.state.value as? BleState.Scanning
        assertTrue("expected Scanning but was $state", state != null)
        assertTrue(state!!.remainingMillis <= SCAN_TIMEOUT - SCAN_TICK)
    }

    @Test
    fun resumeWhileScanning_restartsScanWindow() {
        // resume() is the "user wants a session now" entry point (app launch,
        // return from background, Connect tap). Unlike start(), it must tear down
        // a scan still counting down and begin a fresh window.
        manager.start()
        advance(SCAN_TICK)
        manager.resume()
        val state = manager.state.value as? BleState.Scanning
        assertTrue("expected Scanning but was $state", state != null)
        assertEquals(SCAN_TIMEOUT, state!!.remainingMillis)
    }

    @Test
    fun resumeWhileReceiving_tearsDownGattAndRescans() {
        manager.start()
        device.advertise()
        device.connect()
        advance(GATT_STEP_DELAY) // discover
        advance(GATT_STEP_DELAY) // subscribe
        advance(GATT_STEP_DELAY) // arm
        device.notify(VERSION_FRAME)
        advance(POLL_DELAY)
        device.notify(REAL_DATA_FRAME)
        assertTrue(manager.state.value is BleState.Receiving)

        manager.resume()
        // The GATT link is closed and a fresh scan window has begun.
        assertTrue(manager.state.value is BleState.Scanning)
    }

    @Test
    fun scanFailure_setsError() {
        manager.start()
        @Suppress("UsePropertyAccessSyntax") // getScanCallbacks() has no setter
        for (callback in shadowOf(device.scanner()).getScanCallbacks()) {
            callback.onScanFailed(1)
        }
        assertEquals(BleState.Error("BLE scan failed: 1"), manager.state.value)
    }

    @Test
    fun batchScanResults_alsoMatched() {
        manager.start()
        // The same advertisement, delivered via the batch path instead of onScanResult.
        shadowOf(device.device()).setName("Battery Guard")
        val batch =
            mutableListOf(
                ScanResult(
                    device.device(),
                    0x3B,
                    1,
                    0,
                    0,
                    127,
                    0,
                    -55,
                    null,
                    System.currentTimeMillis(),
                ),
            )
        @Suppress("UsePropertyAccessSyntax") // getScanCallbacks() has no setter
        shadowOf(device.scanner()).getScanCallbacks().first().onBatchScanResults(batch)
        assertEquals(BleState.Connecting(device.address), manager.state.value)
    }
}
