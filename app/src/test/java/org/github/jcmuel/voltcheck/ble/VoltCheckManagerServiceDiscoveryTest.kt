package org.github.jcmuel.voltcheck.ble

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattService
import org.github.jcmuel.voltcheck.testutil.FakeDevice
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class VoltCheckManagerServiceDiscoveryTest : VoltCheckManagerTestBase() {
    @Test
    fun serviceDiscoveryFailure_transitionsToError() {
        val failingManager =
            object : VoltCheckManager(app, scheduler, clock) {
                override fun handleServicesDiscovered(
                    gatt: BluetoothGatt,
                    status: Int,
                ) {
                    // Inject a non-success status: the shadow's auto-callback
                    // always reports GATT_SUCCESS with no hook to vary it.
                    super.handleServicesDiscovered(gatt, BluetoothGatt.GATT_FAILURE)
                }
            }
        failingManager.start()
        device.advertise()
        device.connect()
        advance(GATT_STEP_DELAY) // discoverStep fires; shadow auto-callback hits the seam

        val state = failingManager.state.value
        assertTrue("expected Error but was $state", state is BleState.Error)
        assertTrue(state.toString().contains("Service discovery failed"))
    }

    @Test
    fun missingService_transitionsToError() {
        // A device that exposes a different (unrelated) service: the UUID lookup
        // returns null. A fresh fake device so its GATT discovers only the wrong
        // service (the shadow's discoverable-service set is additive, so adding to
        // the primary device would leave the correct service discoverable too).
        val wrongDevice = FakeDevice(app, "AA:BB:CC:DD:EE:FF")
        wrongDevice.primeWithService(
            BluetoothGattService(
                UUID.fromString("0000dead-0000-1000-8000-00805f9b34fb"),
                BluetoothGattService.SERVICE_TYPE_PRIMARY,
            ),
        )
        wrongDevice.primeForConnection()

        manager.start()
        wrongDevice.advertise()
        wrongDevice.connect()
        advance(GATT_STEP_DELAY) // discoverStep fires; discovery auto-completes
        advance(GATT_STEP_DELAY) // subscribeStep fires -> missing characteristics

        val state = manager.state.value
        assertTrue("expected Error but was $state", state is BleState.Error)
        assertTrue(state.toString().contains("missing"))
    }
}
