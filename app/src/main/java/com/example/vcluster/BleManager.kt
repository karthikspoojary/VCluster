package com.example.vcluster

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.UUID

enum class ConnState { IDLE, SCANNING, CONNECTING, CONNECTED, RECONNECTING }

data class FoundDevice(
    val name: String,
    val address: String,
    val rssi: Int,
    val device: BluetoothDevice
)

/**
 * Single place for all Bluetooth work. The UI only reads the state fields and calls
 * startScan / connect / autoConnect / disconnect / sendNav / sendSpeed.
 * Permissions are checked by the UI.
 */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
object BleManager {

    // ----- State read by the UI -----
    var state by mutableStateOf(ConnState.IDLE)
    var statusText by mutableStateOf("Tap scan to find the cluster")
    var fuelPercent by mutableStateOf<Int?>(null)
    var batteryMv by mutableStateOf<Int?>(null)
    val devices = mutableStateListOf<FoundDevice>()

    private const val SCAN_TIMEOUT_MS = 10_000L
    private const val RECONNECT_DELAY_MS = 3_000L
    private const val MAX_ATTEMPTS_FIRST_CONNECT = 5
    private const val MAX_ATTEMPTS_AFTER_CONNECT = 20
    private const val PREFS = "vcluster"
    private const val KEY_LAST_ADDRESS = "last_address"

    private val main = Handler(Looper.getMainLooper())
    private lateinit var appContext: Context
    private var adapter: BluetoothAdapter? = null
    private var scanner: BluetoothLeScanner? = null

    private var gatt: BluetoothGatt? = null
    private var navChar: BluetoothGattCharacteristic? = null
    private var speedChar: BluetoothGattCharacteristic? = null

    private var lastDevice: BluetoothDevice? = null
    private var userDisconnect = false
    private var failureMessage: String? = null
    private var failCount = 0
    private var connectedOnce = false

    private val notifyQueue = ArrayDeque<BluetoothGattCharacteristic>()
    private val writeQueue = ArrayDeque<Pair<BluetoothGattCharacteristic, ByteArray>>()
    private var writing = false

    fun init(context: Context) {
        if (::appContext.isInitialized) return
        appContext = context.applicationContext
        val manager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        adapter = manager.adapter
    }

    private fun prefs() = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ----- Scanning -----

    fun startScan() {
        val a = adapter
        if (a == null || !a.isEnabled) {
            statusText = "Turn Bluetooth on, then scan again"
            return
        }
        if (state == ConnState.CONNECTED || state == ConnState.CONNECTING ||
            state == ConnState.RECONNECTING
        ) return

        devices.clear()
        scanner = a.bluetoothLeScanner
        scanner?.startScan(scanCallback)
        state = ConnState.SCANNING
        statusText = "Looking for ${GattSpec.DEVICE_NAME}..."
        main.removeCallbacks(stopScanRunnable)
        main.postDelayed(stopScanRunnable, SCAN_TIMEOUT_MS)
    }

    private val stopScanRunnable = Runnable { stopScan() }

    private fun stopScan() {
        main.removeCallbacks(stopScanRunnable)
        try {
            scanner?.stopScan(scanCallback)
        } catch (_: Exception) {
        }
        if (state == ConnState.SCANNING) {
            state = ConnState.IDLE
            statusText = if (devices.isEmpty()) {
                "No cluster found. Check that it is powered on and nearby."
            } else {
                "Tap your cluster to connect"
            }
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device
            val record = result.scanRecord
            val name = record?.deviceName ?: device.name ?: ""
            val hasService = record?.serviceUuids?.any { it.uuid == GattSpec.SERVICE } == true
            if (name != GattSpec.DEVICE_NAME && !hasService) return
            main.post {
                if (devices.none { it.address == device.address }) {
                    devices.add(
                        FoundDevice(
                            name.ifEmpty { GattSpec.DEVICE_NAME },
                            device.address,
                            result.rssi,
                            device
                        )
                    )
                }
            }
        }

        override fun onScanFailed(errorCode: Int) {
            main.post {
                state = ConnState.IDLE
                statusText = "Scan failed (code $errorCode). Try again."
            }
        }
    }

    // ----- Connecting -----

    /** Called when the app opens: reconnects to the last cluster, if there is one. */
    fun autoConnect() {
        if (state != ConnState.IDLE) return
        val a = adapter ?: return
        if (!a.isEnabled) return
        val address = prefs().getString(KEY_LAST_ADDRESS, null) ?: return
        val device = try {
            a.getRemoteDevice(address)
        } catch (_: IllegalArgumentException) {
            return
        }
        userDisconnect = false
        failureMessage = null
        failCount = 0
        connectedOnce = false
        lastDevice = device
        state = ConnState.CONNECTING
        statusText = "Connecting to your cluster..."
        openGatt(device)
    }

    fun connect(found: FoundDevice) {
        userDisconnect = false
        failureMessage = null
        failCount = 0
        connectedOnce = false
        lastDevice = found.device
        stopScan()
        state = ConnState.CONNECTING
        statusText = "Connecting to ${found.name}..."
        openGatt(found.device)
    }

    fun disconnect() {
        userDisconnect = true
        main.removeCallbacks(reconnectRunnable)
        stopScan()
        val g = gatt
        if (g != null && state == ConnState.CONNECTED) {
            g.disconnect() // handleDisconnected() runs from the callback
        } else {
            closeGatt()
            state = ConnState.IDLE
            statusText = "Disconnected"
        }
    }

    private fun openGatt(device: BluetoothDevice) {
        closeGatt()
        gatt = device.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    private fun closeGatt() {
        val g = gatt
        gatt = null
        navChar = null
        speedChar = null
        notifyQueue.clear()
        writeQueue.clear()
        writing = false
        fuelPercent = null
        batteryMv = null
        g?.close()
    }

    private val reconnectRunnable = Runnable {
        val d = lastDevice
        if (state == ConnState.RECONNECTING && d != null) openGatt(d)
    }

    private fun handleDisconnected() {
        closeGatt()
        val message = failureMessage
        failureMessage = null
        if (userDisconnect || lastDevice == null) {
            state = ConnState.IDLE
            statusText = message ?: "Disconnected"
            return
        }

        failCount++
        val limit = if (connectedOnce) MAX_ATTEMPTS_AFTER_CONNECT else MAX_ATTEMPTS_FIRST_CONNECT
        if (failCount > limit) {
            state = ConnState.IDLE
            statusText = "Could not reach the cluster. Tap scan to find it."
            return
        }

        state = ConnState.RECONNECTING
        statusText = if (connectedOnce) "Connection lost. Reconnecting..." else "Looking for your cluster..."
        main.removeCallbacks(reconnectRunnable)
        main.postDelayed(reconnectRunnable, RECONNECT_DELAY_MS)
    }

    private val gattCallback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            main.post {
                if (g !== gatt) {
                    g.close()
                    return@post
                }
                when (newState) {
                    BluetoothProfile.STATE_CONNECTED -> {
                        statusText = "Connected. Setting up..."
                        g.discoverServices()
                    }
                    BluetoothProfile.STATE_DISCONNECTED -> handleDisconnected()
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            main.post {
                if (g !== gatt) return@post
                val service = g.getService(GattSpec.SERVICE)
                val nav = service?.getCharacteristic(GattSpec.NAV)
                val speed = service?.getCharacteristic(GattSpec.SPEED)
                val fuel = service?.getCharacteristic(GattSpec.FUEL)
                val battery = service?.getCharacteristic(GattSpec.BATTERY)

                if (status != BluetoothGatt.GATT_SUCCESS ||
                    nav == null || speed == null || fuel == null || battery == null
                ) {
                    failureMessage = "This device is not a compatible cluster"
                    userDisconnect = true
                    g.disconnect()
                    return@post
                }

                navChar = nav
                speedChar = speed
                failCount = 0
                connectedOnce = true
                prefs().edit().putString(KEY_LAST_ADDRESS, g.device.address).apply()
                state = ConnState.CONNECTED
                statusText = "Connected"

                for (c in listOf(fuel, battery)) {
                    g.setCharacteristicNotification(c, true)
                    notifyQueue.add(c)
                }
                writing = true
                enableNextNotification()
            }
        }

        override fun onDescriptorWrite(
            g: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            main.post { enableNextNotification() }
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            main.post {
                writing = false
                pumpWrites()
            }
        }

        // Android 13 and newer
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleNotify(characteristic.uuid, value)
        }

        // Android 12 and older
        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            val v = characteristic.value ?: return
            handleNotify(characteristic.uuid, v)
        }
    }

    // ----- Notifications (fuel, battery) -----

    private fun enableNextNotification() {
        val g = gatt ?: return
        val c = notifyQueue.removeFirstOrNull()
        if (c == null) {            // setup finished
            writing = false
            pumpWrites()
            return
        }
        val descriptor = c.getDescriptor(GattSpec.CCCD)
        if (descriptor == null) {
            enableNextNotification()
            return
        }
        if (Build.VERSION.SDK_INT >= 33) {
            g.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
        } else {
            descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            g.writeDescriptor(descriptor)
        }
    }

    private fun handleNotify(uuid: UUID, value: ByteArray) {
        main.post {
            when (uuid) {
                GattSpec.FUEL -> fuelPercent = GattSpec.decodeFuel(value)
                GattSpec.BATTERY -> batteryMv = GattSpec.decodeBatteryMv(value)
            }
        }
    }

    // ----- Writes (navigation, speed) -----

    fun sendNav(maneuver: GattSpec.Maneuver, distanceMetres: Int, street: String) {
        enqueueWrite(navChar, GattSpec.encodeNav(maneuver, distanceMetres, street))
    }

    fun sendSpeed(kmh: Int) {
        enqueueWrite(speedChar, GattSpec.encodeSpeed(kmh))
    }

    /** BLE allows one operation at a time, so writes go through a queue. A newer write replaces
     *  an older one that has not been sent yet for the same characteristic. */
    private fun enqueueWrite(c: BluetoothGattCharacteristic?, data: ByteArray) {
        if (c == null) return
        main.post {
            if (state != ConnState.CONNECTED) return@post
            writeQueue.removeAll { it.first.uuid == c.uuid }
            writeQueue.add(c to data)
            pumpWrites()
        }
    }

    private fun pumpWrites() {
        if (writing) return
        val g = gatt ?: return
        val (c, data) = writeQueue.removeFirstOrNull() ?: return
        writing = true
        val started = if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(c, data, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
                    BluetoothStatusCodes.SUCCESS
        } else {
            c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            c.value = data
            g.writeCharacteristic(c)
        }
        if (!started) writing = false
    }
}