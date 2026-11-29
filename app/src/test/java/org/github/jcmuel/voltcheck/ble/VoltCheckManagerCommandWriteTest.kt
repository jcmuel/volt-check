package org.github.jcmuel.voltcheck.ble

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoltCheckManagerCommandWriteTest : VoltCheckManagerTestBase() {
    @Test
    fun gattErrorOnVersionCommand_retriesThenSucceeds() {
        var writeCount = 0
        val retryingManager =
            object : VoltCheckManager(app, scheduler, clock) {
                override fun performCommandWrite(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    plaintext: ByteArray,
                    label: String?,
                ): Int {
                    writeCount++
                    // First write hits a transient GATT_ERROR; the retry succeeds.
                    return if (writeCount == 1) {
                        GATT_ERROR
                    } else {
                        super.performCommandWrite(
                            gatt,
                            characteristic,
                            plaintext,
                            label,
                        )
                    }
                }
            }

        retryingManager.start()
        device.advertise()
        device.connect()
        advance(GATT_STEP_DELAY) // discoverStep
        advance(GATT_STEP_DELAY) // subscribeStep
        advance(GATT_STEP_DELAY) // armStep -> first write fails with GATT_ERROR

        // The retry is scheduled; advance to fire it.
        advance(GATT_STEP_DELAY) // commandRetryStep -> second write succeeds
        assertEquals(2, writeCount)

        // The version frame arrives and the manager reaches Receiving.
        device.notify(VERSION_FRAME)
        assertTrue(retryingManager.state.value is BleState.Receiving)
    }

    @Test
    fun gattErrorExhaustsRetries_transitionsToError() {
        val failingManager =
            object : VoltCheckManager(app, scheduler, clock) {
                override fun performCommandWrite(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    plaintext: ByteArray,
                    label: String?,
                ): Int = GATT_ERROR
            }

        failingManager.start()
        device.advertise()
        device.connect()
        advance(GATT_STEP_DELAY) // discoverStep
        advance(GATT_STEP_DELAY) // subscribeStep
        advance(GATT_STEP_DELAY) // armStep -> first write fails

        // Each retry is paced by GATT_STEP_DELAY; advance through all retries.
        advance(GATT_STEP_DELAY) // retry 1
        advance(GATT_STEP_DELAY) // retry 2
        advance(GATT_STEP_DELAY) // retry 3 (retries exhausted)

        val state = failingManager.state.value
        assertTrue("expected Error after exhausting retries but was $state", state is BleState.Error)
        assertTrue(state.toString().contains("GATT_ERROR"))
    }
}
