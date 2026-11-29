package org.github.jcmuel.voltcheck.testutil

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanRecord
import android.bluetooth.le.ScanResult
import android.content.Context
import org.github.jcmuel.voltcheck.ble.CommandCipher
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowBluetoothDevice
import org.robolectric.shadows.ShadowBluetoothGatt
import java.util.UUID

/** Decodes uppercase hex pairs to signed bytes. */
fun hexToBytes(s: String): ByteArray = s.chunked(2).map { (it.toInt(16) - 256).toByte() }.toByteArray()

/**
 * Drives the real [org.github.jcmuel.voltcheck.ble.VoltCheckManager] against a faked
 * BLE device, replaying a recorded nRF Connect session.
 *
 * The fake device owns the [BluetoothGatt] the manager connects to (installed via
 * [ShadowBluetoothDevice.setGattConnectionInterceptor]) and, because it holds that
 * object, can drive the manager's [BluetoothGattCallback] directly — including
 * [BluetoothGattCallback.onCharacteristicChanged] for notifications, which
 * Robolectric's [ShadowBluetoothGatt] cannot simulate.
 *
 * Every GATT write the manager issues returns [BluetoothGatt.GATT_SUCCESS] (that is
 * what Robolectric's shadow hardcodes; a failed CCCD write is driven in tests by
 * overriding [org.github.jcmuel.voltcheck.ble.VoltCheckManager.writeCccd] instead).
 */
class FakeDevice(
    private val context: Context,
    val address: String = "50:54:7B:81:5C:3B",
) {
    companion object {
        const val UUID_SERVICE = "0000fff0-0000-1000-8000-00805f9b34fb"
        const val UUID_NOTIFY = "0000fff4-0000-1000-8000-00805f9b34fb"
        const val UUID_COMMAND = "0000fff3-0000-1000-8000-00805f9b34fb"
        const val UUID_CCCD = "00002902-0000-1000-8000-00805f9b34fb"
    }

    /** When true the notify characteristic ships without a CCCD descriptor. */
    var exposeCccd: Boolean = true

    private val device: BluetoothDevice =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager)
            .adapter
            .getRemoteDevice(address)
    private val deviceShadow: ShadowBluetoothDevice = shadowOf(device)
    private var gatt: BluetoothGatt? = null

    private val notifyCharacteristic =
        BluetoothGattCharacteristic(
            UUID.fromString(UUID_NOTIFY),
            BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ,
        )

    private val commandCharacteristic =
        BluetoothGattCharacteristic(
            UUID.fromString(UUID_COMMAND),
            BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE,
        )

    private val cccd = BluetoothGattDescriptor(UUID.fromString(UUID_CCCD), 0)

    private var service = BluetoothGattService(UUID.fromString(UUID_SERVICE), BluetoothGattService.SERVICE_TYPE_PRIMARY)

    init {
        service.addCharacteristic(notifyCharacteristic)
        service.addCharacteristic(commandCharacteristic)
    }

    /**
     * Installs a different service into the gatt for the next connection. The
     * [primeForConnection] interceptor re-fires on every [BluetoothDevice.connectGatt],
     * so this takes effect when the manager reconnects.
     */
    fun primeWithService(newService: BluetoothGattService) {
        service = newService
    }

    /**
     * Installs the fake service into the GATT the manager will receive on
     * [BluetoothDevice.connectGatt]. Must be called before the manager connects.
     *
     * The interceptor re-fires on every connection (the shadow creates a fresh gatt
     * each time), which is what makes the manager's automatic reconnect work. The CCCD
     * descriptor is only attached once — [BluetoothGattCharacteristic.addDescriptor]
     * throws if the same descriptor is added to the same characteristic twice.
     */
    fun primeForConnection() {
        deviceShadow.setGattConnectionInterceptor { newGatt ->
            gatt = newGatt
            val gattShadow = shadowOf(newGatt)
            if (exposeCccd &&
                service.uuid == UUID.fromString(UUID_SERVICE) &&
                notifyCharacteristic.getDescriptor(UUID.fromString(UUID_CCCD)) == null
            ) {
                notifyCharacteristic.addDescriptor(cccd)
            }
            // The shadow's setCharacteristicNotification returns true only for
            // characteristics explicitly allowed — mirroring the device accepting
            // notification registration for its notify characteristic.
            gattShadow.allowCharacteristicNotification(notifyCharacteristic)
            gattShadow.addDiscoverableService(service)
        }
    }

    fun scanner(): BluetoothLeScanner =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager)
            .adapter
            ?.bluetoothLeScanner
            ?: error("bluetoothLeScanner not available")

    private fun gattOrThrow(): BluetoothGatt = gatt ?: error("manager has not connected yet")

    /**
     * Replays the advertisement: the device becomes visible in the running scan.
     *
     * API 36 made [ScanRecord] construction package-private (no more builder), so the
     * advertisement carries no scan record; the manager reads the name from the device
     * itself, which is set on the shadow.
     */
    fun advertise(
        name: String = "Battery Guard",
        rssi: Int = -55,
    ) {
        deviceShadow.setName(name)
        val result =
            ScanResult(
                device,
                0x3B,
                1,
                0,
                0,
                127,
                0,
                rssi,
                null,
                System.currentTimeMillis(),
            )
        // The manager's scan is already running; feed the callback directly instead of
        // queueing (queueing only replays on the next startScan).
        @Suppress("UsePropertyAccessSyntax") // getScanCallbacks() has no setter
        for (callback in shadowOf(scanner()).getScanCallbacks()) {
            callback.onScanResult(0, result)
        }
    }

    private fun callback(): BluetoothGattCallback =
        @Suppress("UsePropertyAccessSyntax") // setGattCallback is on the gatt, not the shadow
        shadowOf(gattOrThrow()).getGattCallback()
            ?: error("manager has not set a GATT callback yet")

    /**
     * Replays: the device accepted the connection.
     *
     * Device-level simulation so it works regardless of the shadow's internal
     * connection-state bookkeeping (a gatt the manager connected directly is not
     * "connected" from the shadow's point of view).
     */
    fun connect(status: Int = BluetoothGatt.GATT_SUCCESS) {
        deviceShadow.simulateGattConnectionChange(
            status,
            BluetoothProfile.STATE_CONNECTED,
        )
    }

    /**
     * Replays: the device dropped the connection.
     *
     * Uses [ShadowBluetoothDevice.simulateGattConnectionChange] rather than
     * [ShadowBluetoothGatt.notifyDisconnection]: the shadow's own connected flag is
     * false for a gatt the manager connected directly, so notifyDisconnection's
     * guard would swallow the callback. The device-level simulation fires
     * [BluetoothGattCallback.onConnectionStateChange] unconditionally.
     */
    fun disconnect() {
        deviceShadow.simulateGattConnectionChange(
            BluetoothGatt.GATT_SUCCESS,
            BluetoothProfile.STATE_DISCONNECTED,
        )
    }

    /**
     * Replays: a notification frame arrives on the notify characteristic. This is
     * the event Robolectric cannot simulate, so the fake device fires the
     * callback directly.
     *
     * The wire format mirrors the real device: the binary frame bytes are
     * AES-CBC-encrypted block by block with [CommandCipher]. The manager
     * decrypts the payload and hex-encodes the result before parsing.
     */
    fun notify(frame: ByteArray) {
        val payload = CommandCipher().encrypt(frame)
        rawNotify(payload)
    }

    /** Replays a notification with an arbitrary (possibly malformed) payload. */
    fun rawNotify(payload: ByteArray) {
        callback().onCharacteristicChanged(gattOrThrow(), notifyCharacteristic, payload)
    }

    fun gatt(): BluetoothGatt = gattOrThrow()

    /** The [BluetoothDevice] as the manager will see it in scan results. */
    fun device(): BluetoothDevice = device
}
