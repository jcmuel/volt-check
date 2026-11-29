package org.github.jcmuel.voltcheck.ui

import android.app.Application
import android.bluetooth.BluetoothManager
import android.content.Context
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.core.app.ApplicationProvider
import org.github.jcmuel.voltcheck.MainActivity
import org.github.jcmuel.voltcheck.ble.BleState
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/**
 * Renders [VoltCheckScreen] (via [MainActivity]) in the live-receiving states and
 * asserts the readout, the colour-coded flag line, and the detail lines — the
 * presentation-side handling of the values the parser accepts as-is.
 *
 * The activity runs under Robolectric with the real [org.github.jcmuel.voltcheck.ble.VoltCheckManager];
 * the state is driven through the manager (the same seam the activity's
 * [androidx.compose.runtime.collectAsState] observes), so no device is needed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VoltCheckScreenRenderTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(context).grantPermissions(
            android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.BLUETOOTH_CONNECT,
        )
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        @Suppress("UsePropertyAccessSyntax")
        shadowOf(adapter).setEnabled(true)
    }

    /** Publishes [state] through the activity's manager and lets Compose settle. */
    private fun render(state: BleState) {
        composeRule.activityRule.scenario.onActivity { it.manager.stateValueForTest(state) }
        ShadowLooper.shadowMainLooper().idle()
        composeRule.waitForIdle()
    }

    /** Asserts a node with [text] is present (exactly one match). */
    private fun present(text: String) {
        composeRule.onAllNodesWithText(text).assertCountEquals(1)
    }

    /** Asserts no node with [text] is present. */
    private fun absent(text: String) {
        composeRule.onAllNodesWithText(text).assertCountEquals(0)
    }

    private fun receiving(
        voltage: Float?,
        temperatureC: Int? = 25,
        status: Int? = 2,
        power: Int? = 1,
        firmwareVersion: Float? = 1.8f,
    ) = BleState.Receiving(
        address = "50:54:7B:81:5C:3B",
        voltage = voltage,
        temperatureC = temperatureC,
        status = status,
        power = power,
        firmwareVersion = firmwareVersion,
        lastUpdateMillis = 0L,
    )

    @Test
    fun healthyReading_showsReadoutAndNoFlag() {
        render(receiving(12.6f))
        // The big readout and the unit.
        present("12.60")
        present("V")
        // Full detail line: temperature, firmware, address.
        present("25 °C")
        present("Firmware v1.8")
        present("50:54:7B:81:5C:3B")
        // A healthy 12 V reading is within the normal band: no callout.
        absent("Battery critically low")
        absent("Reading impossible — meter may be faulty")
    }

    @Test
    fun criticalLowReading_showsCriticallyLowFlag() {
        render(receiving(8.5f))
        present("8.50")
        present("Battery critically low")
    }

    @Test
    fun zeroReading_showsFaultFlag() {
        // A passive meter cannot report a genuine 0 V; the reading is impossible.
        render(receiving(0f))
        present("0.00")
        present("Reading impossible — meter may be faulty")
    }

    @Test
    fun overRangeReading_showsFaultFlag() {
        render(receiving(40f))
        present("40.00")
        present("Reading impossible — meter may be faulty")
    }

    @Test
    fun noSensorAndNoMeasurement_hidesTemperatureAndAwaitsReading() {
        // No temperature sensor, and no measurement yet: the screen shows the
        // placeholder readout and the "waiting for data" line, with no callout.
        render(receiving(null, temperatureC = null))
        present("—.—")
        absent("25 °C")
        present("connected — waiting for data")
    }

    @Test
    fun connecting_showsAddressAndPlaceholder() {
        render(BleState.Connecting("50:54:7B:81:5C:3B"))
        // The address is shown while connecting; the readout is a placeholder.
        present("50:54:7B:81:5C:3B")
        present("—.—")
        // Not connected yet, so no "waiting" line (that only shows once connected).
        absent("connected — waiting for data")
    }

    @Test
    fun subscribing_showsAddressAndPlaceholder() {
        render(BleState.Subscribing("50:54:7B:81:5C:3B"))
        present("50:54:7B:81:5C:3B")
        present("—.—")
    }
}
