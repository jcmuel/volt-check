package org.github.jcmuel.voltcheck.ui

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ApplicationProvider
import org.github.jcmuel.voltcheck.MainActivity
import org.github.jcmuel.voltcheck.ble.BleState
import org.github.jcmuel.voltcheck.ble.VoltCheckManager
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowApplication
import org.robolectric.shadows.ShadowLooper

/**
 * Verifies the UI state transition when Bluetooth is switched off mid-session and
 * back on, exercising the STATE_ON auto-resume path in [MainActivity].
 *
 * The activity runs under Robolectric with the real [VoltCheckManager]; only the
 * state transitions are asserted, not the full scan-to-receive pipeline, so
 * real-time delays are irrelevant.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BluetoothOffResumeTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private lateinit var appShadow: ShadowApplication

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        appShadow = shadowOf(context)
        appShadow.grantPermissions(
            android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.BLUETOOTH_CONNECT,
        )
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        @Suppress("UsePropertyAccessSyntax")
        shadowOf(adapter).setEnabled(true)
    }

    /** Delivers a Bluetooth state-changed broadcast to the activity's receiver. */
    private fun deliverBluetoothState(state: Int) {
        val intent = Intent(BluetoothAdapter.ACTION_STATE_CHANGED)
        intent.putExtra(BluetoothAdapter.EXTRA_STATE, state)
        composeRule.activityRule.scenario.onActivity { it.sendBroadcast(intent) }
        ShadowLooper.shadowMainLooper().idle()
    }

    /**
     * A live session stopped by a Bluetooth switch-off shows "Bluetooth is off";
     * the subsequent STATE_ON broadcast auto-resumes the session.
     */
    @Test
    fun bluetoothOffThenOn_autoResumesFromUI() {
        composeRule.waitForIdle()

        // The rule launches the activity before @Before grants permissions, so
        // onResume's precondition check saw PermissionMissing (the permission dialog
        // is a no-op under Robolectric, so the launcher callback never fires).
        composeRule.onNodeWithTag("status_line").assertTextEquals("Location/BT permissions are required to scan")

        // Now that permissions are granted in @Before, tap Connect to start a scan.
        composeRule.onNodeWithTag("connect_button").performClick()
        composeRule.waitForIdle()
        // The status line countdown ticks every second via the real scheduler, so
        // assert the stable button label instead.
        composeRule.onNodeWithTag("connect_button").assertTextEquals("Stop")

        // Bluetooth switched off mid-session: the receiver stops the session.
        deliverBluetoothState(BluetoothAdapter.STATE_OFF)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("status_line").assertTextEquals("Bluetooth is off")
        composeRule.onNodeWithTag("connect_button").assertTextEquals("Connect")

        // Bluetooth switched back on: the receiver auto-resumes the session.
        deliverBluetoothState(BluetoothAdapter.STATE_ON)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("connect_button").assertTextEquals("Stop")
    }

    /**
     * A live session that is backgrounded without an explicit Stop tap resumes on
     * the next foreground: backgrounding is a pause, not an intent to end the
     * session. While backgrounded the Compose hierarchy is gone, so the state is
     * asserted through the manager, not the UI.
     */
    @Test
    fun backgroundWithoutStopTap_resumesOnForeground() {
        composeRule.waitForIdle()
        // Skip the initial PermissionMissing state (see the other test) and start
        // a live scan.
        composeRule.onNodeWithTag("connect_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("connect_button").assertTextEquals("Stop")

        // Background the activity (simulates the user locking the screen).
        composeRule.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        ShadowLooper.shadowMainLooper().idle()
        // onPause tore down the live scan.
        composeRule.activityRule.scenario.onActivity {
            assertTrue(
                "expected Idle after backgrounding, was ${it.manager.state.value}",
                it.manager.state.value is BleState.Idle,
            )
        }

        // Foreground without a Stop tap: the session resumes.
        composeRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        ShadowLooper.shadowMainLooper().idle()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("connect_button").assertTextEquals("Stop")
    }

    /**
     * A deliberate Stop tap followed by backgrounding/foregrounding does NOT resume
     * the session: the user's last explicit action was Stop, and [MainActivity]
     * honours that intent on [MainActivity.onResume].
     */
    @Test
    fun stopTapThenBackground_doesNotResumeOnForeground() {
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("connect_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("connect_button").assertTextEquals("Stop")

        // The user explicitly taps Stop.
        composeRule.onNodeWithTag("connect_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("connect_button").assertTextEquals("Connect")

        // Background and foreground: the Stop intent must survive the round trip.
        composeRule.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        ShadowLooper.shadowMainLooper().idle()
        composeRule.waitForIdle()
        composeRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        ShadowLooper.shadowMainLooper().idle()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("connect_button").assertTextEquals("Connect")
    }
}
