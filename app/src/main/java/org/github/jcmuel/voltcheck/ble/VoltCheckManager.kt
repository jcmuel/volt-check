package org.github.jcmuel.voltcheck.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.github.jcmuel.voltcheck.ble.ResponseParser.RealTime
import org.github.jcmuel.voltcheck.ble.ResponseParser.Response
import java.util.UUID
import kotlin.time.Clock

/**
 * Manages the BLE connection to the car-battery monitor.
 *
 * The device speaks a binary BLE protocol: commands are AES-encrypted 16-byte blocks
 * written to a command characteristic, responses arrive as ASCII-hex notification
 * frames on a separate characteristic. The manager is fully autonomous: it scans by
 * device name (no hardware service-UUID filters), connects, subscribes, then polls
 * for measurements on a fixed cadence.
 *
 * Time and scheduling are injected ([clock], [scheduler]) so the state machine is
 * deterministically testable: tests advance a virtual clock and replay recorded
 * GATT events instead of waiting on a real device.
 *
 * Threading: the non-executor [connectGatt] overload delivers GATT callbacks on a
 * binder thread, while scan results and scheduled runnables run on the main looper.
 * The plain `var`s (e.g. [gattPhase], [subscriptionsArmed], [commandWriteInFlight])
 * are mutated from both threads with no synchronization. This is safe today only
 * because the single-connection design bounds concurrent access to a short hand-off
 * between the two threads; every new callback handler must either be thread-safe or
 * confined to the main thread.
 */
@Suppress(
    "TooManyFunctions",
    // Count is inflated by the eight mandatory BluetoothGattCallback/ScanCallback
    // overrides; the remaining functions form a single, tightly-coupled BLE state
    // machine that would not benefit from being split into smaller modules.
)
open class VoltCheckManager(
    private val context: Context,
    private val scheduler: Scheduler = HandlerScheduler(),
    private val clock: Clock = Clock.System,
) {
    private val bluetoothManager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager.adapter
    private val cipher = CommandCipher()

    private val _state = MutableStateFlow<BleState>(BleState.Idle)
    val state: StateFlow<BleState> = _state.asStateFlow()

    private var currentGatt: BluetoothGatt? = null
    private var commandCharacteristic: BluetoothGattCharacteristic? = null
    private var isUserStopped = true
    private var isScanning = false
    private var lastRealTime: RealTime? = null
    private var firmwareVersion: Float? = null

    /**
     * The GATT bring-up proceeds through distinct phases, each paced by
     * [GATT_STEP_DELAY_MILLIS] so the device's radio settles between operations:
     * [CONNECTED] (link established, not yet discovering), [DISCOVERING] (service
     * scan in flight), [SUBSCRIBING] (notification registration in flight), and
     * [ARMED] (subscriptions live, ready to send commands).
     */
    private enum class GattPhase { CONNECTED, DISCOVERING, SUBSCRIBING, ARMED }

    private var gattPhase: GattPhase = GattPhase.CONNECTED

    // True from the moment the CCCD write is issued until the first measurement arrives.
    private var subscriptionsArmed = false

    /** Remaining retries for the in-flight command write before it becomes fatal. */
    private var commandRetriesLeft = 0

    /** True between issuing a command write and its final outcome (success, retry, or fatal failure). */
    private var commandWriteInFlight = false

    /** Remaining time of the current scan window, recomputed on every tick. */
    private var scanDeadlineMillis: Long = 0L

    private val scanTimeoutRunnable =
        Runnable {
            if (isScanning) {
                stopScan()
                publishScanning()
                _state.value = BleState.DeviceNotFound
            }
        }

    /** Republishes [BleState.Scanning] with a fresh countdown value. */
    private val scanTickRunnable =
        Runnable { onScanTick() }

    private val reconnectRunnable =
        Runnable {
            if (!isUserStopped) start()
        }

    private val pollRunnable =
        Runnable {
            if (isUserStopped) return@Runnable
            // Defer polling while a command write is being retried: the retry
            // step will re-issue the write and the poll must not stomp on it.
            if (commandWriteInFlight) {
                startPolling()
                return@Runnable
            }
            sendCommand(CMD_REAL_DATA, "real data")
            startPolling()
        }

    // Defensive watchdog: the CCCD write is synchronous (it returns the final GATT status),
    // so a failure should surface immediately. This only guards against a wedged session in
    // which the write reported success but no measurement ever arrives.
    private val subscriptionWatchdog =
        Runnable {
            if (!subscriptionsArmed || isUserStopped) return@Runnable
            onSubscriptionTimeout()
        }

    /**
     * Watchdog for the GATT bring-up chain (connect → discover → subscribe → arm).
     *
     * The chain has no per-step deadline: if `connectGatt` returns null (no callback
     * will ever fire), the link fails with a non-success status (no disconnect
     * callback follows), or `discoverServices` hangs (`onServicesDiscovered` never
     * fires), the state would stay `Connecting`/`Subscribing` forever. This watchdog
     * catches all three by timing out the whole chain and routing into the existing
     * [onConnectionLost] reconnect path. Canceled in [armStep] once bring-up
     * completes.
     */
    private val bringUpWatchdog =
        Runnable {
            if (isUserStopped) return@Runnable
            val gatt = currentGatt
            if (gatt == null) {
                // connectGatt returned null — no GATT object to tear down.
                _state.value = BleState.Disconnected("Connection attempt failed; retrying...")
                scheduleReconnect()
                return@Runnable
            }
            Log.i(TAG, "Bring-up watchdog fired (no ARMED state within ${BRING_UP_TIMEOUT_MILLIS}ms)")
            onConnectionLost(gatt, GATT_FAILURE)
        }

    /** Paces the service-discovery step after the GATT link is established. */
    @SuppressLint("MissingPermission")
    @Suppress("UnreachableCode") // elvis-return guard; detekt type-resolution false positive
    private val discoverStep =
        Runnable {
            val gatt = currentGatt ?: return@Runnable
            gattPhase = GattPhase.DISCOVERING
            gatt.discoverServices()
        }

    /** Paces the notification-registration step after services are discovered. */
    @Suppress("UnreachableCode") // elvis-return guard; detekt type-resolution false positive
    private val subscribeStep =
        Runnable {
            val gatt = currentGatt ?: return@Runnable
            val notifyChar = gatt.getService(SERVICE_DATA_UUID)?.getCharacteristic(CHAR_NOTIFY_UUID)
            val commandChar = gatt.getService(SERVICE_DATA_UUID)?.getCharacteristic(CHAR_COMMAND_UUID)
            if (notifyChar == null || commandChar == null) {
                Log.w(
                    TAG,
                    "GATT service/characteristics missing: " +
                        "service=${gatt.getService(SERVICE_DATA_UUID) != null}, " +
                        "notify=${notifyChar != null}, command=${commandChar != null}",
                )
                failProtocol(gatt, "Required GATT service or characteristics missing")
                return@Runnable
            }
            commandCharacteristic = commandChar
            enableNotifications(gatt, notifyChar)
        }

    /** Paces the first command write after the subscription is armed. */
    private val armStep =
        Runnable {
            gattPhase = GattPhase.ARMED
            scheduler.removeCallbacks(bringUpWatchdog)
            sendCommand(CMD_VERSION, "version")
            startPolling()
            scheduler.removeCallbacks(subscriptionWatchdog)
            scheduler.postDelayed(subscriptionWatchdog, SUBSCRIPTION_TIMEOUT_MILLIS)
        }

    /** Retries the last command write after a transient `GATT_ERROR`. */
    @Suppress("UnreachableCode") // elvis-return guard; detekt type-resolution false positive
    private val commandRetryStep =
        Runnable {
            val gatt = currentGatt ?: return@Runnable
            val characteristic = commandCharacteristic ?: return@Runnable
            val plaintext = lastCommandPlaintext ?: return@Runnable
            if (gattPhase != GattPhase.ARMED) return@Runnable
            commandWriteInFlight = true
            issueCommandWrite(gatt, characteristic, plaintext, "retry")
        }

    /** The last command plaintext, retained for retries. */
    private var lastCommandPlaintext: ByteArray? = null

    private val scanCallback =
        object : ScanCallback() {
            override fun onScanResult(
                callbackType: Int,
                result: ScanResult,
            ) {
                handleScanResult(result)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach(::handleScanResult)
            }

            override fun onScanFailed(errorCode: Int) {
                isScanning = false
                _state.value = BleState.Error("BLE scan failed: $errorCode")
            }
        }

    private val gattCallback =
        object : BluetoothGattCallback() {
            @Suppress(
                "ReturnCount",
                // Three mutually-exclusive state transitions (disconnect, failed connect,
                // stale/duplicate connect), each ending in a guard-clause return.
            )
            override fun onConnectionStateChange(
                gatt: BluetoothGatt,
                status: Int,
                newState: Int,
            ) {
                Log.i(TAG, "onConnectionStateChange status=0x${hex(status)} newState=$newState")
                Log.i(TAG, "  addr=${gatt.device.address}")
                if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    onConnectionLost(gatt, status)
                    return
                }
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    // Drop a stale or duplicate CONNECTED for a gatt that is no longer
                    // current (a late event after closeGatt, or a re-fired callback).
                    // Re-running bring-up on it would reset the phase to CONNECTED and
                    // make the real onServicesDiscovered fail its DISCOVERING guard,
                    // wedging the session in "Subscribing".
                    if (gatt !== currentGatt) return
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        // A failed link establishment (e.g. device out of range, peer
                        // terminated auth) delivers CONNECTED with a non-success status
                        // and no follow-up disconnect callback — route it into the
                        // reconnect path or the state would stay "Connecting" forever.
                        onConnectionLost(gatt, status)
                        return
                    }
                    gattPhase = GattPhase.CONNECTED
                    scheduler.removeCallbacks(discoverStep)
                    scheduler.postDelayed(discoverStep, GATT_STEP_DELAY_MILLIS)
                }
            }

            override fun onServicesDiscovered(
                gatt: BluetoothGatt,
                status: Int,
            ) {
                Log.i(TAG, "onServicesDiscovered status=0x${hex(status)}")
                handleServicesDiscovered(gatt, status)
            }

            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int,
            ) {
                Log.i(TAG, "onCharacteristicWrite ${characteristic.uuid} status=0x${hex(status)}")
            }

            override fun onDescriptorWrite(
                gatt: BluetoothGatt,
                descriptor: BluetoothGattDescriptor,
                status: Int,
            ) {
                Log.i(TAG, "onDescriptorWrite ${descriptor.uuid} status=0x${hex(status)}")
            }

            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
            ) {
                Log.i(TAG, "onCharacteristicChanged ${characteristic.uuid} len=${value.size}")
                handleNotification(gatt, characteristic.uuid, value)
            }
        }

    fun hasBluetoothAdapter(): Boolean = bluetoothAdapter != null

    fun isBluetoothEnabled(): Boolean = bluetoothAdapter?.isEnabled == true

    fun requiredPermissions(): Array<String> =
        arrayOf(
            android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.BLUETOOTH_CONNECT,
        )

    fun hasRequiredPermissions(): Boolean =
        requiredPermissions().all { permission ->
            ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        }

    fun markPermissionMissing() {
        _state.value = BleState.PermissionMissing
    }

    fun markBluetoothOff() {
        _state.value = BleState.BluetoothOff
    }

    /** The [BleState] that blocks a scan (permission/Bluetooth preconditions), else null. */
    private fun blockedState(): BleState? =
        when {
            !hasRequiredPermissions() -> BleState.PermissionMissing
            !hasBluetoothAdapter() -> BleState.Error("Bluetooth is not available on this device")
            !isBluetoothEnabled() -> BleState.BluetoothOff
            else -> null
        }

    @SuppressLint("MissingPermission")
    @Suppress(
        "ReturnCount",
        // Three precondition guards (blocked state, already active, no scanner) —
        // each maps 1:1 to a distinct BleState the UI must distinguish.
    )
    fun start() {
        isUserStopped = false
        scheduler.removeCallbacks(reconnectRunnable)

        val blocked = blockedState()
        if (blocked != null) {
            _state.value = blocked
            return
        }
        // Already scanning: refresh the countdown so a repeat tap gives feedback.
        // (A live GATT session is not re-entered here — the button shows Stop.)
        if (isScanning) {
            publishScanning()
            return
        }
        if (currentGatt != null) return

        val scanner = bluetoothAdapter?.bluetoothLeScanner
        if (scanner == null) {
            _state.value = BleState.Error("BLE scanner is unavailable")
            return
        }

        // Intentionally no ScanFilter: the device advertises with rotating service
        // data, and filtering by service UUID is known to be unreliable against it.
        scanDeadlineMillis = clock.now().toEpochMilliseconds() + SCAN_TIMEOUT_MILLIS
        isScanning = true
        publishScanning()
        scanner.startScan(
            null,
            ScanSettings
                .Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build(),
            scanCallback,
        )
        scheduler.postDelayed(scanTickRunnable, SCAN_TICK_MILLIS)
        scheduler.postDelayed(scanTimeoutRunnable, SCAN_TIMEOUT_MILLIS)
    }

    /**
     * Starts a fresh session, first tearing down anything in flight (a scan still
     * counting down, a live GATT link). [start()] alone would short-circuit while a
     * scan is active, which would swallow a retry issued right after the app was
     * backgrounded and restored.
     */
    fun resume() {
        stop()
        start()
    }

    /**
     * Publishes [state] directly, bypassing the state machine. Exists only so UI
     * tests can render a specific [BleState] without driving a full device session;
     * production code never calls it.
     */
    internal fun stateValueForTest(state: BleState) {
        _state.value = state
    }

    fun stop() {
        // Terminal states (Error, DeviceNotFound) are not overwritten with Idle:
        // a user Stop while in those states would hide the diagnostic. The
        // button already shows Connect from there, so stop() is not reachable
        // from the UI in those states.
        isUserStopped = true
        subscriptionsArmed = false
        gattPhase = GattPhase.CONNECTED
        scheduler.removeCallbacks(scanTimeoutRunnable)
        scheduler.removeCallbacks(scanTickRunnable)
        scheduler.removeCallbacks(reconnectRunnable)
        scheduler.removeCallbacks(pollRunnable)
        scheduler.removeCallbacks(subscriptionWatchdog)
        scheduler.removeCallbacks(bringUpWatchdog)
        scheduler.removeCallbacks(discoverStep)
        scheduler.removeCallbacks(subscribeStep)
        scheduler.removeCallbacks(armStep)
        scheduler.removeCallbacks(commandRetryStep)
        stopScan()
        closeGatt(currentGatt)
        if (_state.value !is BleState.Error && _state.value !is BleState.DeviceNotFound) {
            _state.value = BleState.Idle
        }
    }

    fun destroy() {
        stop()
    }

    internal fun currentAddress(): String = currentGatt?.device?.address.orEmpty()

    /** Called when the device drops the connection (or a connect attempt fails). */
    internal fun onConnectionLost(
        gatt: BluetoothGatt,
        status: Int,
    ) {
        // Ignore a late disconnect for a gatt that has already been closed and
        // nulled (e.g. the callback delivered by stop()'s own disconnect racing a
        // fresh resume): acting on it would overwrite the new state with
        // Disconnected and post a stray reconnect.
        if (gatt !== currentGatt) return
        Log.i(TAG, "onConnectionLost status=0x${hex(status)}")
        closeGatt(gatt)
        if (isUserStopped) {
            _state.value = BleState.Idle
            return
        }
        _state.value = BleState.Disconnected("Disconnected (status 0x${hex(status)})")
        scheduleReconnect()
    }

    /** Called when the subscription watchdog fires: the CCCD write succeeded but no
     * measurement ever arrived. Resets the session and retries from scratch. */
    internal fun onSubscriptionTimeout() {
        Log.i(TAG, "Subscription timed out; resetting session")
        subscriptionsArmed = false
        _state.value = BleState.Disconnected("No measurement received; retrying...")
        closeGatt(currentGatt)
        scheduleReconnect()
    }

    private fun publishReceiving(extra: BleState.Receiving.() -> Unit = {}) {
        val realTime = lastRealTime
        _state.value =
            BleState
                .Receiving(
                    address = currentAddress(),
                    voltage = realTime?.voltageV,
                    temperatureC = realTime?.temperatureC,
                    status = realTime?.status,
                    power = realTime?.power,
                    firmwareVersion = firmwareVersion,
                    lastUpdateMillis = clock.now().toEpochMilliseconds(),
                ).also(extra)
    }

    /**
     * Handles the [BluetoothGattCallback.onServicesDiscovered] event.
     *
     * Extracted as a seam so tests can override it to inject a non-success status:
     * Robolectric's shadow always fires `onServicesDiscovered` with
     * [BluetoothGatt.GATT_SUCCESS]
     * when `discoverServices()` is called, with no hook to simulate a failure.
     */
    internal open fun handleServicesDiscovered(
        gatt: BluetoothGatt,
        status: Int,
    ) {
        if (gatt !== currentGatt) return
        if (gattPhase != GattPhase.DISCOVERING) return
        if (status != BluetoothGatt.GATT_SUCCESS) {
            failProtocol(gatt, "Service discovery failed: $status")
            return
        }
        Log.i(TAG, "GATT service discovered; scheduling notification registration")
        scheduler.removeCallbacks(subscribeStep)
        scheduler.postDelayed(subscribeStep, GATT_STEP_DELAY_MILLIS)
    }

    @SuppressLint("MissingPermission")
    @Suppress("UnreachableCode") // elvis-return guard; detekt type-resolution false positive
    private fun handleScanResult(result: ScanResult) {
        val device = result.device ?: return
        val scanName = result.scanRecord?.deviceName
        val deviceName = runCatching { device.name }.getOrNull()
        val name = scanName ?: deviceName
        if (name != DEVICE_NAME) return

        Log.i(TAG, "Scan hit: name=$name addr=${device.address} rssi=${result.rssi}")
        stopScan()
        _state.value = BleState.Connecting(device.address)
        scheduler.removeCallbacks(bringUpWatchdog)
        scheduler.postDelayed(bringUpWatchdog, BRING_UP_TIMEOUT_MILLIS)
        connect(device)
    }

    @SuppressLint("MissingPermission")
    private fun connect(device: BluetoothDevice) {
        if (currentGatt != null) return
        _state.value = BleState.Connecting(device.address)
        gattPhase = GattPhase.CONNECTED
        commandRetriesLeft = 0
        lastCommandPlaintext = null
        val gatt = connectGatt(device)
        if (gatt == null) {
            // connectGatt returned null (adapter busy, permission revoked mid-flight):
            // no GATT callback will ever fire, so route directly into the reconnect
            // path instead of waiting for the bring-up watchdog.
            _state.value = BleState.Disconnected("Connection attempt failed; retrying...")
            scheduleReconnect()
            return
        }
        currentGatt = gatt
    }

    @SuppressLint("MissingPermission")
    private fun stopScan() {
        if (!isScanning) return
        bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback)
        isScanning = false
        scheduler.removeCallbacks(scanTimeoutRunnable)
        scheduler.removeCallbacks(scanTickRunnable)
    }

    /** Milliseconds left in the current scan window (clamped at zero). */
    private fun remainingScanMillis(): Long {
        val remaining = scanDeadlineMillis - clock.now().toEpochMilliseconds()
        return remaining.coerceAtLeast(0L)
    }

    private fun onScanTick() {
        if (!isScanning) return
        publishScanning()
        if (remainingScanMillis() > 0) {
            scheduler.postDelayed(scanTickRunnable, SCAN_TICK_MILLIS)
        }
    }

    private fun publishScanning() {
        _state.value = BleState.Scanning(remainingScanMillis())
    }

    @SuppressLint("MissingPermission")
    @Suppress(
        "ReturnCount",
        // Three precondition guards (missing CCCD, local notification flag, CCCD write status) —
        // each maps 1:1 to a distinct protocol failure the user needs to see.
    )
    private fun enableNotifications(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
    ) {
        _state.value = BleState.Subscribing(currentAddress())
        gattPhase = GattPhase.SUBSCRIBING
        val descriptor = characteristic.getDescriptor(CCCD_UUID)
        if (descriptor == null) {
            failProtocol(gatt, "Notification descriptor missing")
            return
        }
        if (!gatt.setCharacteristicNotification(characteristic, true)) {
            failProtocol(gatt, "Could not enable local notifications")
            return
        }
        // API 33+ writeDescriptor is synchronous: it returns the final GATT status, so a
        // non-success here means the notification registration failed and no data will arrive.
        val status = writeCccd(gatt, descriptor)
        Log.i(TAG, "CCCD write issued, synchronous status=0x${hex(status)}")
        if (status != BluetoothGatt.GATT_SUCCESS) {
            failProtocol(gatt, "Could not write notification descriptor: $status")
            return
        }
        subscriptionsArmed = true
        firmwareVersion = null
        Log.i(TAG, "Subscription armed; scheduling first command write")
        // The device's GATT stack needs a beat to settle after the CCCD write
        // before it will accept the first command write.
        scheduler.removeCallbacks(armStep)
        scheduler.postDelayed(armStep, GATT_STEP_DELAY_MILLIS)
    }

    /**
     * Issues the CCCD enable-notification write.
     *
     * On API 33+ this call is synchronous and returns the final GATT status. Robolectric
     * hardcodes that status to [BluetoothGatt.GATT_SUCCESS] with no hook to simulate a
     * failure, so tests override this seam to drive the failed-write path.
     */
    @SuppressLint("MissingPermission")
    internal open fun writeCccd(
        gatt: BluetoothGatt,
        descriptor: BluetoothGattDescriptor,
    ): Int = gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)

    /**
     * Issues the [BluetoothDevice.connectGatt] call.
     *
     * Robolectric's shadow always returns a non-null gatt, so tests override this seam
     * to drive the null-return path (adapter busy, permission revoked mid-flight).
     */
    @SuppressLint("MissingPermission")
    internal open fun connectGatt(device: BluetoothDevice): BluetoothGatt? {
        // Deprecated overload is intentional (kept, not suppressed): the
        // connectGatt(BluetoothGattConnectionSettings, Executor, callback)
        // replacement is API 37+, so tests running at minSdk 36 cannot use it.
        // Migrate once minSdk reaches 37 (blocked on the Compose BOM upgrade).
        return device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    @SuppressLint("MissingPermission")
    @Suppress("UnreachableCode") // elvis-return guard; detekt type-resolution false positive
    private fun sendCommand(
        plaintext: ByteArray,
        label: String,
    ) {
        val gatt = currentGatt ?: return
        val characteristic = commandCharacteristic ?: return
        lastCommandPlaintext = plaintext
        commandRetriesLeft = MAX_COMMAND_RETRIES
        commandWriteInFlight = true
        issueCommandWrite(gatt, characteristic, plaintext, label)
    }

    /**
     * Performs the encrypted write of [plaintext] to the command characteristic and
     * returns the synchronous GATT status.
     *
     * A [GATT_ERROR] is treated as transient: the radio was still busy with the
     * previous GATT operation. The command is retried after a short backoff, up to
     * [MAX_COMMAND_RETRIES] times. Any other non-success status is fatal.
     */
    @SuppressLint("MissingPermission")
    private fun issueCommandWrite(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        plaintext: ByteArray,
        label: String? = null,
    ) {
        val status = performCommandWrite(gatt, characteristic, plaintext, label)
        if (status == GATT_ERROR) {
            if (commandRetriesLeft > 0) {
                commandRetriesLeft--
                Log.i(TAG, "GATT_ERROR on command write; scheduling retry ($commandRetriesLeft left)")
                scheduler.removeCallbacks(commandRetryStep)
                scheduler.postDelayed(commandRetryStep, GATT_STEP_DELAY_MILLIS)
            } else {
                commandWriteInFlight = false
                failProtocol(gatt, "Could not send ${label ?: "command"}: GATT_ERROR (retries exhausted)")
            }
        } else if (status != BluetoothGatt.GATT_SUCCESS) {
            commandWriteInFlight = false
            failProtocol(gatt, "Could not send ${label ?: "command"}: $status")
        } else {
            commandWriteInFlight = false
        }
    }

    /**
     * Issues the raw encrypted write and returns the synchronous GATT status.
     *
     * Robolectric hardcodes [BluetoothGatt.writeCharacteristic] to
     * [BluetoothGatt.GATT_SUCCESS]
     * with no hook to simulate a failure, so tests override this seam to drive the
     * [GATT_ERROR] retry path.
     */
    @SuppressLint("MissingPermission")
    internal open fun performCommandWrite(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        plaintext: ByteArray,
        label: String? = null,
    ): Int {
        val ciphertext = cipher.encrypt(plaintext)
        val status =
            gatt.writeCharacteristic(
                characteristic,
                ciphertext,
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE,
            )
        Log.i(TAG, "writeCharacteristic ${label ?: "retry"} len=${ciphertext.size} sync status=0x${hex(status)}")
        return status
    }

    private fun handleNotification(
        gatt: BluetoothGatt,
        characteristicUuid: UUID,
        value: ByteArray,
    ) {
        // A late notification on a gatt that is no longer current (in the reconnect
        // window after closeGatt) must not republish Receiving after Disconnected —
        // that would corrupt the state timeline and show an empty address.
        if (gatt !== currentGatt) return
        if (gattPhase != GattPhase.ARMED) return
        if (characteristicUuid != CHAR_NOTIFY_UUID) return
        val hex = decodeNotification(value) ?: return
        Log.i(TAG, "notification decrypted len=${value.size} hex=$hex")
        when (val response = ResponseParser.parse(hex)) {
            is Response.RealData -> {
                lastRealTime = response.realtime
                if (subscriptionsArmed) {
                    subscriptionsArmed = false
                    scheduler.removeCallbacks(subscriptionWatchdog)
                }
                publishReceiving()
            }

            is Response.Version -> {
                firmwareVersion = response.info.version
                publishReceiving()
            }

            is Response.RealDataAck -> {
                // Ack for the previous polling command — no new data.
            }

            // Periodic ack from the device, carries no new data.
            is Response.Unknown -> {
                // Keep the last reading.
            }

            // Unparseable frame — keep the last reading.
            null -> {
                // Keep the last reading.
            }
        }
    }

    /**
     * Decrypts a notification payload to its frame text, or null when the payload is
     * malformed (not a whole cipher block).
     *
     * Each 16-byte AES-CBC block decrypts to one binary frame, which is hex-encoded so
     * the parser can read it as text; the zero-extension used for short frames becomes
     * trailing "00" hex digits, which the parser ignores.
     */
    private fun decodeNotification(value: ByteArray): String? {
        val result =
            runCatching { cipher.decrypt(value).toHexString() }
                .onFailure { e ->
                    Log.d(TAG, "Ignoring malformed notification payload: len=${value.size}", e)
                }.getOrNull()
        return result?.ifEmpty { null }
    }

    private fun startPolling() {
        scheduler.removeCallbacks(pollRunnable)
        scheduler.postDelayed(pollRunnable, POLL_DELAY_MILLIS)
    }

    private fun scheduleReconnect() {
        if (isUserStopped) return
        scheduler.removeCallbacks(reconnectRunnable)
        scheduler.postDelayed(reconnectRunnable, RECONNECT_DELAY_MILLIS)
    }

    private fun failProtocol(
        gatt: BluetoothGatt,
        message: String,
    ) {
        closeGatt(gatt)
        _state.value = BleState.Error(message)
        // Reconnect so a transient protocol failure (missing service on a
        // flaky discovery, CCCD rejected while the radio is still settling)
        // recovers like a disconnect does.
        scheduleReconnect()
    }

    @SuppressLint("MissingPermission")
    internal fun closeGatt(gatt: BluetoothGatt?) {
        if (gatt == null) return
        scheduler.removeCallbacks(pollRunnable)
        scheduler.removeCallbacks(subscriptionWatchdog)
        scheduler.removeCallbacks(bringUpWatchdog)
        scheduler.removeCallbacks(discoverStep)
        scheduler.removeCallbacks(subscribeStep)
        scheduler.removeCallbacks(armStep)
        scheduler.removeCallbacks(commandRetryStep)
        // Close runs even if disconnect throws: skipping it would leak the gatt handle.
        runCatching { gatt.disconnect() }
        runCatching { gatt.close() }
        if (currentGatt === gatt) {
            currentGatt = null
            commandCharacteristic = null
            lastCommandPlaintext = null
            commandWriteInFlight = false
            gattPhase = GattPhase.CONNECTED
        }
        if (isUserStopped) {
            _state.value = BleState.Idle
        }
    }

    companion object {
        const val DEVICE_NAME = "Battery Guard"
        private const val TAG = "VoltCheck"

        /** Hex digits for GATT status codes in log output. */
        private const val HEX_RADIX = 16

        /** Mask that widens a signed byte to an unsigned 0..255 int. */
        private const val BYTE_MASK = 0xFF

        /** Formats a GATT status code as "0xNN" for log output. */
        private fun hex(status: Int): String = (status and BYTE_MASK).toString(HEX_RADIX).padStart(2, '0')

        /** Encodes bytes as uppercase hex pairs (e.g. 0xD1 0x55 -> "D155"). */
        private fun ByteArray.toHexString(): String =
            joinToString("") { byte -> (byte.toInt() and BYTE_MASK).toString(HEX_RADIX).padStart(2, '0') }

        private const val SCAN_TIMEOUT_MILLIS = 15_000L

        /** Cadence of the scan countdown republishes. */
        private const val SCAN_TICK_MILLIS = 1_000L
        private const val RECONNECT_DELAY_MILLIS = 2_000L
        private const val POLL_DELAY_MILLIS = 5_000L
        private const val SUBSCRIPTION_TIMEOUT_MILLIS = 10_000L

        /**
         * Maximum time allowed for the entire GATT bring-up chain
         * (connect → discover → subscribe → arm). If the chain has not reached
         * ARMED within this window, the session is torn down and reconnected.
         */
        private const val BRING_UP_TIMEOUT_MILLIS = 10_000L

        /**
         * The device's GATT stack rejects a descriptor write that lands too soon after the
         * previous GATT operation. Each phase of the bring-up sequence is paced
         * by this delay so the radio settles between operations.
         */
        private const val GATT_STEP_DELAY_MILLIS = 150L

        /**
         * A `GATT_ERROR` (0xC9) on a command write is usually transient: the
         * radio was still processing the previous operation. Retry up to this
         * many times before giving up.
         */
        private const val MAX_COMMAND_RETRIES = 3

        /** Generic GATT failure — the radio was still busy with the previous operation. */
        private const val GATT_ERROR = 0xC9

        /** Generic GATT failure status — the link could not be established. */
        private const val GATT_FAILURE = 0x80

        private val SERVICE_DATA_UUID: UUID =
            UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb")
        private val CHAR_NOTIFY_UUID: UUID =
            UUID.fromString("0000fff4-0000-1000-8000-00805f9b34fb")
        private val CHAR_COMMAND_UUID: UUID =
            UUID.fromString("0000fff3-0000-1000-8000-00805f9b34fb")
        private val CCCD_UUID: UUID =
            UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        private val CMD_VERSION = byteArrayOf(0xD1.toByte(), 0x55, 0x01)
        private val CMD_REAL_DATA = byteArrayOf(0xD1.toByte(), 0x55, 0x07)
    }
}
