package org.github.jcmuel.voltcheck.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.github.jcmuel.voltcheck.ble.BleState

/** Main display: voltage readout with temperature, status and device details. */
@Composable
fun VoltCheckScreen(
    state: BleState,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val receiving = state as? BleState.Receiving
        val voltage = receiving?.voltage
        val temperature = receiving?.temperatureC
        val firmwareVersion = receiving?.firmwareVersion
        val address =
            (state as? BleState.Receiving)?.address
                ?: (state as? BleState.Connecting)?.address
                ?: (state as? BleState.Subscribing)?.address

        Text(
            text = "Volt Check",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(modifier = Modifier.height(12.dp))

        VoltageReadout(voltage)
        Spacer(modifier = Modifier.height(4.dp))

        val voltageFlag = voltageFlag(voltage)
        if (voltageFlag != null) {
            Text(
                text = voltageFlag.message,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (voltageFlag.isFault) Color(0xFFB71C1C) else Color(0xFFD32F2F),
            )
            Spacer(modifier = Modifier.height(4.dp))
        }

        Spacer(modifier = Modifier.height(8.dp))

        MeasurementDetails(temperature, firmwareVersion, address)

        val status = receiving?.status
        if (status != null && !receiving.hasMeasurements) {
            Text(
                text = "connected — waiting for data",
                fontSize = 13.sp,
                color = Color.Gray,
            )
        }
    }
}

/** Secondary details under the readout: temperature, firmware version, device address. */
@Composable
private fun MeasurementDetails(
    temperature: Int?,
    firmwareVersion: Float?,
    address: String?,
) {
    if (temperature != null) {
        Text(
            text = "${formatTemperature(temperature)} °C",
            fontSize = 18.sp,
            color = Color.DarkGray,
        )
    }
    if (firmwareVersion != null) {
        Text(
            text = "Firmware v${formatFirmware(firmwareVersion)}",
            fontSize = 13.sp,
            color = Color.Gray,
        )
    }
    if (address != null) {
        Text(
            text = address,
            fontSize = 13.sp,
            color = Color.Gray,
        )
    }
}

/** Big readout: voltage with unit, or a placeholder while no data has arrived yet. */
@Composable
private fun VoltageReadout(voltage: Float?) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Text(
            text = voltage?.let { formatVolts(it) } ?: "—.—",
            fontSize = 56.sp,
            fontWeight = FontWeight.Bold,
            color = voltageColor(voltage),
        )
        if (voltage != null) {
            Text(
                text = "V",
                fontSize = 20.sp,
                color = Color.Gray,
            )
        }
    }
}

private fun formatVolts(v: Float): String = String.format(java.util.Locale.US, "%.2f", v)

private fun formatTemperature(c: Int): String = "$c"

private fun formatFirmware(v: Float): String = String.format(java.util.Locale.US, "%.1f", v)

/**
 * Sane operating window for a 12 V system: a fully charged lead-acid bank sits at
 * about 12.6–12.8 V and a healthy one stays above ~11 V under load. A reading below
 * this is a dying battery (the measurement this app exists to catch). The thresholds
 * live here (presentation) rather than in the parser, which accepts whatever the
 * device reports.
 */
private const val CRITICAL_VOLTAGE = 9.0f
private const val LOW_VOLTAGE = 11.5f
private const val MARGINAL_VOLTAGE = 12.2f
private const val MAX_PLAUSIBLE_VOLTAGE = 32.0f

private fun voltageColor(v: Float?): Color =
    when {
        v == null -> Color.Gray

        // red: low / critical
        v < LOW_VOLTAGE -> Color(0xFFD32F2F)

        // amber: marginal
        v < MARGINAL_VOLTAGE -> Color(0xFFF9A825)

        else -> Color(0xFF2E7D32) // green: healthy
    }

/**
 * A reading to flag in the status line, or null when the readout is green and needs
 * no callout. [isFault] marks a value that cannot come from a healthy meter.
 */
private data class VoltageFlag(
    val message: String,
    val isFault: Boolean,
)

private fun voltageFlag(v: Float?): VoltageFlag? =
    when {
        v == null -> {
            null
        }

        // The meter is passive — it draws its power from the battery it reads. A 0 V
        // reading therefore cannot be a dead battery (the device would be dead too);
        // it means the measurement failed. Likewise, a reading above the envelope is
        // not a plausible 12 V value. Both point at a faulty meter.
        v <= 0f || v > MAX_PLAUSIBLE_VOLTAGE -> {
            VoltageFlag(
                message = "Reading impossible — meter may be faulty",
                isFault = true,
            )
        }

        // A collapsed battery sags low but non-zero: the reading this app exists to catch.
        v < CRITICAL_VOLTAGE -> {
            VoltageFlag(
                message = "Battery critically low",
                isFault = false,
            )
        }

        else -> {
            null
        }
    }
