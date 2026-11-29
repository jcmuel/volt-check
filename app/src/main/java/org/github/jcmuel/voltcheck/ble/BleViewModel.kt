package org.github.jcmuel.voltcheck.ble

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import kotlinx.coroutines.flow.StateFlow

/**
 * Activity-scoped owner of [VoltCheckManager].
 *
 * The manager holds the live GATT session; keeping it in a [ViewModel] instead of the
 * activity means the session survives configuration changes and activity recreation
 * (rotation, process restore), where a fresh activity-level manager would otherwise
 * open a second GATT connection to the same device. The manager is created from the
 * application context and torn down in [onCleared], which the framework invokes when
 * the owning activity is permanently finished (or the process is reclaimed) — not on
 * a plain recreation.
 */
class BleViewModel(
    application: Application,
) : AndroidViewModel(application) {
    private val manager: VoltCheckManager = VoltCheckManager(application)

    /** The state machine's current state; the UI collects this. */
    val state: StateFlow<BleState> get() = manager.state

    /** Starts a fresh session, tearing down anything in flight first. */
    fun resume() = manager.resume()

    /** Stops the session: scan, GATT link, polling, reconnect. */
    fun stop() = manager.stop()

    /** True when the app holds the permissions the scan needs. */
    fun hasRequiredPermissions(): Boolean = manager.hasRequiredPermissions()

    /** The permissions the scan needs. */
    fun requiredPermissions(): Array<String> = manager.requiredPermissions()

    /** True when this device ships a Bluetooth adapter. */
    fun hasBluetoothAdapter(): Boolean = manager.hasBluetoothAdapter()

    /** True when the system Bluetooth radio is on. */
    fun isBluetoothEnabled(): Boolean = manager.isBluetoothEnabled()

    /** Marks the state as "permissions missing" for the UI. */
    fun markPermissionMissing() = manager.markPermissionMissing()

    /** Marks the state as "Bluetooth is off" for the UI. */
    fun markBluetoothOff() = manager.markBluetoothOff()

    /**
     * Publishes [state] directly, bypassing the state machine. Exists only so UI
     * tests can render a specific [BleState] without driving a full device session;
     * production code never calls it.
     */
    internal fun stateValueForTest(state: BleState) = manager.stateValueForTest(state)

    /**
     * Closes the GATT session. Invoked by the framework when the owning activity is
     * permanently finished — an ordinary recreation does NOT clear the view model, so
     * the session survives it.
     */
    override fun onCleared() {
        manager.destroy()
    }
}
