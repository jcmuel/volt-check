package org.github.jcmuel.voltcheck.ble

import android.Manifest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.Shadows.shadowOf

class VoltCheckManagerPreconditionsTest : VoltCheckManagerTestBase() {
    @Test
    fun startWhenBluetoothOff_setsBluetoothOff() {
        @Suppress("UsePropertyAccessSyntax") // ShadowBluetoothAdapter.isEnabled() is protected
        shadowOf(adapter).setEnabled(false)
        manager.start()
        assertEquals(BleState.BluetoothOff, manager.state.value)
    }

    @Test
    fun startWhenPermissionsMissing_setsPermissionMissing() {
        appShadow.denyPermissions(Manifest.permission.BLUETOOTH_SCAN)
        manager.start()
        assertEquals(BleState.PermissionMissing, manager.state.value)
    }
}
