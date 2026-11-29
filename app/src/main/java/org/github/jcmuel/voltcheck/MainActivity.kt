package org.github.jcmuel.voltcheck

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import org.github.jcmuel.voltcheck.ble.BleState
import org.github.jcmuel.voltcheck.ble.BleViewModel
import org.github.jcmuel.voltcheck.ui.ConnectButton
import org.github.jcmuel.voltcheck.ui.StatusLine
import org.github.jcmuel.voltcheck.ui.VoltCheckScreen

class MainActivity : ComponentActivity() {
    /**
     * Owns the [org.github.jcmuel.voltcheck.ble.VoltCheckManager] and its live GATT
     * session. Activity-scoped, so the session survives a configuration change or
     * activity recreation instead of being orphaned and re-opened.
     */
    private val viewModel: BleViewModel by lazy { ViewModelProvider(this)[BleViewModel::class.java] }

    /**
     * True while the user's last explicit action was Stop. [onPause] tears down a
     * live session when the app is backgrounded, but that is not a user intent to
     * stop: the user may have merely locked the screen. The flag records a
     * deliberate Stop tap so [onResume] (and the Bluetooth STATE_ON auto-resume) do
     * not restart a session the user asked to end. A Connect tap clears it.
     */
    private var userExplicitlyStopped = false

    /** The Bluetooth adapter, resolved once (non-null on devices that ship BLE). */
    private val bluetoothAdapter: BluetoothAdapter? by lazy {
        (getSystemService(BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            if (results.values.all { it } && viewModel.hasRequiredPermissions()) {
                viewModel.resume()
            } else {
                viewModel.markPermissionMissing()
            }
        }

    /** System dialog asking the user to switch Bluetooth on. */
    private val enableBluetoothLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            // The STATE_ON broadcast drives the auto-resume; the result code is not
            // needed. The call still goes through the launcher so the activity is
            // registered for the round-trip.
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            MaterialTheme {
                Scaffold { padding ->
                    val state by viewModel.state.collectAsState()

                    LaunchedEffect(state) {
                        // Keep the screen lit while a session is live so the scan and
                        // the GATT session are not interrupted by the display timing
                        // out. An explicit screen lock or backgrounding the app still
                        // stops the session (see onPause).
                        if (sessionIsLive(state)) {
                            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        } else {
                            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        }
                    }

                    Column(
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .padding(padding)
                                .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        VoltCheckScreen(state)
                        ConnectButton(
                            state = state,
                            // A tap is an explicit "start now": tear down anything in
                            // flight and begin a fresh scan (see VoltCheckManager.resume).
                            // A deliberate start also clears the Stop intent so a
                            // later backgrounding resumes the session.
                            onStart = {
                                userExplicitlyStopped = false
                                startSession()
                            },
                            onStop = {
                                userExplicitlyStopped = true
                                viewModel.stop()
                            },
                        )
                        StatusLine(state)
                    }
                }
            }
        }
    }

    override fun onPause() {
        // The user locked the screen or backgrounded the app: end any live session
        // so the scan and GATT link do not keep running (and the screen lit) in the
        // background. Inactive states are left as-is — there is nothing to tear
        // down, and a terminal state such as DeviceNotFound must survive the round
        // trip so the user sees why the last attempt ended. Whether onResume
        // restarts depends on userExplicitlyStopped: a background stop is a pause,
        // not an intent to end the session, so it resumes; a deliberate Stop tap
        // does not.
        super.onPause()
        if (sessionIsLive(viewModel.state.value)) {
            viewModel.stop()
        }
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onResume() {
        // Being foregrounded means "the user wants the meter now" — unless their
        // last explicit action was Stop. A fresh launch, a return from another app,
        // and a return from the system Bluetooth dialog all funnel through here;
        // re-check the preconditions and (re)start. The checks re-mark
        // PermissionMissing/BluetoothOff and re-ask when needed, so a refused
        // Bluetooth enablement simply re-prompts on the next resume.
        //
        // If the user deliberately pressed Stop (and then backgrounded the app),
        // honor that intent: do not restart the session on resume.
        super.onResume()
        registerBluetoothStateReceiver()
        if (!userExplicitlyStopped) {
            startSession()
        }
    }

    override fun onDestroy() {
        unregisterBluetoothStateReceiver()
        super.onDestroy()
    }

    /** Exposed for UI tests, which assert on the manager state after the activity is backgrounded. */
    internal val manager: BleViewModel
        get() = viewModel

    /**
     * True while a scan or a live GATT session is in progress. Such a session must
     * not be interrupted by the display timing out, and a Bluetooth switch-off while
     * one is live must stop it (see the state receiver).
     */
    private fun sessionIsLive(state: BleState) =
        state is BleState.Scanning ||
            state is BleState.Connecting ||
            state is BleState.Subscribing ||
            state is BleState.Receiving

    /**
     * The receiver is registered in [onResume]. When the system "turn on Bluetooth"
     * dialog is up, the app is in [onPause], so by the time the user accepts and the
     * STATE_ON broadcast arrives the state is inactive (Idle or BluetoothOff), not a
     * live session. The condition under which a scan resumes is therefore the
     * absence of a live session: any inactive state means a scan was intended and
     * must proceed now that Bluetooth is back. [startSession] re-checks the
     * preconditions, so this is safe even if the broadcast arrives for an unrelated
     * reason (e.g. Bluetooth was toggled from the quick-settings shade while the
     * app is idle).
     */

    private val bluetoothStateReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context,
                intent: Intent,
            ) {
                if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)
                if (state == BluetoothAdapter.STATE_ON) {
                    // Bluetooth was just switched on: start the session that was
                    // waiting for it (the state is Idle or BluetoothOff), unless the
                    // user deliberately pressed Stop.
                    if (!userExplicitlyStopped && !sessionIsLive(viewModel.state.value)) {
                        startSession()
                    }
                } else if (state == BluetoothAdapter.STATE_OFF) {
                    // Bluetooth was switched off while a session was live: the scan
                    // and any GATT link are dead. Stop them and tell the user.
                    val current = viewModel.state.value
                    if (sessionIsLive(current)) {
                        viewModel.stop()
                        viewModel.markBluetoothOff()
                    }
                }
            }
        }

    // ACTION_STATE_CHANGED is a platform protected broadcast (see
    // frameworks/base core/res/AndroidManifest.xml): only the privileged
    // bluetooth stack can send it, so an exported receiver is not an attack
    // surface. The flag is functionally required — the broadcast does not
    // originate from the system UID, so RECEIVER_NOT_EXPORTED would never
    // receive it and the bluetooth state tracking would silently stop working.
    //
    // S5322 is a false positive here: the rule cannot see the platform
    // manifest's protected-broadcast declaration. Suppressed for SonarQube
    // via the NOSONAR comment below.
    private fun registerBluetoothStateReceiver() {
        if (!isFinishing && !isDestroyed) {
            registerReceiver( // NOSONAR S5322 — protected broadcast, see above
                bluetoothStateReceiver,
                IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                RECEIVER_EXPORTED,
            )
        }
    }

    private fun unregisterBluetoothStateReceiver() {
        runCatching { unregisterReceiver(bluetoothStateReceiver) }
    }

    /**
     * Re-checks the preconditions (permissions, Bluetooth) and starts a fresh
     * session. Called from [onResume] and on a Connect tap;
     * [BleViewModel.resume] tears down anything in flight first so a repeat
     * start is always a clean scan.
     */
    private fun startSession() {
        if (!viewModel.hasRequiredPermissions()) {
            viewModel.markPermissionMissing()
            permissionLauncher.launch(viewModel.requiredPermissions())
            return
        }
        if (viewModel.hasBluetoothAdapter() && !viewModel.isBluetoothEnabled()) {
            // Ask the system to switch Bluetooth on; the STATE_ON broadcast
            // starts the session when the user accepts (or onResume re-asks).
            viewModel.markBluetoothOff()
            requestEnableBluetooth()
            return
        }
        viewModel.resume()
    }

    /** Shows the system dialog that asks the user to enable Bluetooth. */
    @Suppress("UnreachableCode") // elvis-return guard; detekt type-resolution false positive
    private fun requestEnableBluetooth() {
        val adapter = bluetoothAdapter ?: return
        if (adapter.isEnabled) return
        val intent = Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
        runCatching { enableBluetoothLauncher.launch(intent) }
    }
}
