package org.github.jcmuel.voltcheck.ui

import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import org.github.jcmuel.voltcheck.ble.BleState
import kotlin.math.ceil

/** Connect / disconnect control plus a short status line. */
@Composable
fun ConnectButton(
    state: BleState,
    onStart: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val running =
        state is BleState.Scanning ||
            state is BleState.Connecting ||
            state is BleState.Subscribing ||
            state is BleState.Receiving

    Button(
        modifier = modifier.testTag("connect_button"),
        onClick = {
            if (running) onStop() else onStart()
        },
    ) {
        Text(text = if (running) "Stop" else "Connect")
    }
}

@Composable
fun StatusLine(
    state: BleState,
    modifier: Modifier = Modifier,
) {
    val text =
        when (state) {
            is BleState.Idle -> {
                "Press Connect to look for the battery monitor"
            }

            is BleState.PermissionMissing -> {
                "Location/BT permissions are required to scan"
            }

            is BleState.BluetoothOff -> {
                "Bluetooth is off"
            }

            is BleState.Scanning -> {
                "Scanning… ${ceil(state.remainingMillis / 1000.0).toLong()}s"
            }

            is BleState.DeviceNotFound -> {
                "Device not found"
            }

            is BleState.Connecting -> {
                "Connecting to ${state.address}…"
            }

            is BleState.Subscribing -> {
                "Subscribing…"
            }

            is BleState.Receiving -> {
                if (state.hasMeasurements) {
                    "Live"
                } else {
                    "Connected — awaiting first reading"
                }
            }

            is BleState.Disconnected -> {
                state.reason
            }

            is BleState.Error -> {
                state.message
            }
        }
    Text(text = text, modifier = modifier.testTag("status_line"))
}
