package org.github.jcmuel.voltcheck.ble

/** UI-facing snapshot of the connection and measurement state. */
sealed interface BleState {
    data object Idle : BleState

    data object PermissionMissing : BleState

    /**
     * Bluetooth is (or was) off. Shown both when a Connect tap finds the adapter
     * disabled and when it is switched off mid-session; the STATE_ON broadcast
     * auto-resumes the session from either situation.
     */
    data object BluetoothOff : BleState

    /** Scan in progress. [remainingMillis] drives the countdown shown to the user. */
    data class Scanning(
        val remainingMillis: Long,
    ) : BleState {
        init {
            require(remainingMillis >= 0) { "remainingMillis must not be negative" }
        }
    }

    /** The bounded scan window elapsed without finding the device. */
    data object DeviceNotFound : BleState

    data class Connecting(
        val address: String,
    ) : BleState

    data class Subscribing(
        val address: String,
    ) : BleState

    data class Receiving(
        val address: String,
        val voltage: Float?,
        val temperatureC: Int?,
        val status: Int?,
        val power: Int?,
        val firmwareVersion: Float?,
        val lastUpdateMillis: Long,
    ) : BleState {
        val hasMeasurements: Boolean
            get() = voltage != null || temperatureC != null
    }

    data class Disconnected(
        val reason: String,
    ) : BleState

    data class Error(
        val message: String,
    ) : BleState
}
