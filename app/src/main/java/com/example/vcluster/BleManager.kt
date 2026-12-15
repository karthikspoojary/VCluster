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

data class FoundDevice(val name: String, val address: String, val rssi: Int, val device: BluetoothDevice)

/** All Bluetooth work. The UI reads the state fields and calls startScan / connect / autoConnect /
 *  disconnect / sendNav / sendSpeed. Permissions are checked by the UI. */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
object BleManager {

    var state by mutableStateOf(ConnState.IDLE)
    var statusText by mutableStateOf("Tap scan to find the cluster")
    var fuelPercent by mutableStateOf<Int?>(null)
    var batteryMv by mutableStateOf<Int?>(null)
    var mapReady by mutableStateOf(false)          // true when the cluster offers the live-map characteristics
        private set
    val devices = mutableStateListOf<FoundDevice>()
    val mapSupported: Boolean get() = mapReady

    private const val SCAN_TIMEOUT_MS = 10_000L
    private const val RECONNECT_DELAY_MS = 3_000L
    private const val OP_TIMEOUT_MS = 3_000L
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
    private var roadsChar: BluetoothGattCharacteristic? = null
    private var routeChar: BluetoothGattCharacteristic? = null
    private var posChar: BluetoothGattCharacteristic? = null
    private var ctrlChar: BluetoothGattCharacteristic? = null

    private var lastDevice: BluetoothDevice? = null
    private var userDisconnect = false
    private var failureMessage: String? = null
    private var failCount = 0
    private var connectedOnce = false

    // One queue for every GATT operation, because Android allows only one at a time.
    // tag: 0 = navigation/speed, 1 = map frame, 2 = car position, 3 = map clear
    private sealed class Op {
        class Notify(val c: BluetoothGattCharacteristic) : Op()
        class Read(val c: BluetoothGattCharacteristic) : Op()
        class Write(val c: BluetoothGattCharacteristic, val data: ByteArray, val tag: Int = 0) : Op()
    }

    private val ops = ArrayDeque<Op>()
    private var busy = false
    private var current: Op? = null
    private val opTimeout = Runnable { current = null; busy = false; pump() }   // a lost callback must not freeze the queue

    fun init(context: Context) {
        if (::appContext.isInitialized) return
        appContext = context.applicationContext
        val manager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        adapter = manager.adapter
    }

    private fun prefs() = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ----- Scanning: matches the service UUID first, then the name -----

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
        try { scanner?.stopScan(scanCallback) } catch (_: Exception) { }
        if (state == ConnState.SCANNING) {
            state = ConnState.IDLE
            statusText = if (devices.isEmpty()) {
                "No cluster found. Check that it is powered on and nearby."
            } else "Tap your cluster to connect"
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device
            val record = result.scanRecord
            val name = record?.deviceName ?: device.name ?: ""
            val hasService = record?.serviceUuids?.any { it.uuid == GattSpec.SERVICE } == true
            if (!hasService && !name.equals(GattSpec.DEVICE_NAME, ignoreCase = true)) return
            main.post {
                if (devices.none { it.address == device.address }) {
                    devices.add(FoundDevice(name.ifEmpty { GattSpec.DEVICE_NAME }, device.address, result.rssi, device))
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

    fun autoConnect() {
        if (state != ConnState.IDLE) return
        val a = adapter ?: return
        if (!a.isEnabled) return
        val address = prefs().getString(KEY_LAST_ADDRESS, null) ?: return
        val device = try { a.getRemoteDevice(address) } catch (_: IllegalArgumentException) { return }
        userDisconnect = false; failureMessage = null; failCount = 0; connectedOnce = false
        lastDevice = device
        state = ConnState.CONNECTING
        statusText = "Connecting to your cluster..."
        openGatt(device)
    }

    fun connect(found: FoundDevice) {
        userDisconnect = false; failureMessage = null; failCount = 0; connectedOnce = false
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
            g.disconnect()   // handleDisconnected() runs from the callback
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
        navChar = null; speedChar = null
        roadsChar = null; routeChar = null; posChar = null; ctrlChar = null
        mapReady = false
        ops.clear()
        busy = false
        current = null
        main.removeCallbacks(opTimeout)
        fuelPercent = null
        batteryMv = null
        MapStreamer.reset()      // the cluster forgets its map when the link drops
        g?.close()               // always close the old object before reconnecting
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
                if (g !== gatt) { g.close(); return@post }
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

                if (status != BluetoothGatt.GATT_SUCCESS || nav == null || speed == null ||
                    fuel == null || battery == null
                ) {
                    failureMessage = "This device is not a compatible cluster"
                    userDisconnect = true
                    g.disconnect()
                    return@post
                }

                navChar = nav
                speedChar = speed
                // The map characteristics are optional: older firmware simply does not have them.
                roadsChar = service.getCharacteristic(GattSpec.ROADS)
                routeChar = service.getCharacteristic(GattSpec.ROUTE)
                posChar = service.getCharacteristic(GattSpec.POSITION)
                ctrlChar = service.getCharacteristic(GattSpec.CONTROL)
                mapReady = roadsChar != null && routeChar != null && posChar != null && ctrlChar != null

                failCount = 0
                connectedOnce = true
                prefs().edit().putString(KEY_LAST_ADDRESS, g.device.address).apply()
                state = ConnState.CONNECTED
                statusText = "Connected"

                // Re-subscribe on every connection (including the cluster's zoom requests), then read.
                for (c in listOfNotNull(fuel, battery, ctrlChar)) {
                    g.setCharacteristicNotification(c, true)
                    ops.add(Op.Notify(c))
                }
                ops.add(Op.Read(fuel))
                ops.add(Op.Read(battery))
                try { g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) } catch (_: Exception) { }
                pump()
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            main.post { if (g === gatt) opDone() }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            main.post { if (g === gatt) opDone() }
        }

        // Android 13 and newer
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            main.post {
                if (g !== gatt) return@post
                if (status == BluetoothGatt.GATT_SUCCESS) applyValue(c.uuid, value)
                opDone()
            }
        }

        // Android 12 and older
        @Deprecated("Deprecated in Java")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            val v = c.value?.copyOf()
            main.post {
                if (g !== gatt) return@post
                if (status == BluetoothGatt.GATT_SUCCESS && v != null) applyValue(c.uuid, v)
                opDone()
            }
        }

        // Android 13 and newer
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            main.post { applyValue(c.uuid, value) }
        }

        // Android 12 and older
        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            val v = c.value?.copyOf() ?: return
            main.post { applyValue(c.uuid, v) }
        }
    }

    private fun applyValue(uuid: UUID, value: ByteArray) {
        when (uuid) {
            GattSpec.FUEL -> GattSpec.decodeFuel(value)?.let { fuelPercent = it }
            GattSpec.BATTERY -> GattSpec.decodeBatteryMv(value)?.let { batteryMv = it }
            GattSpec.CONTROL -> MapStreamer.onControl(String(value, Charsets.UTF_8).trim { it <= ' ' })
        }
    }

    // ----- The operation queue -----

    private fun pump() {
        if (busy) return
        val g = gatt ?: return
        while (true) {
            val op = ops.removeFirstOrNull() ?: return
            val started = try { start(g, op) } catch (_: Exception) { false }
            if (started) {
                busy = true
                current = op
                main.removeCallbacks(opTimeout)
                main.postDelayed(opTimeout, OP_TIMEOUT_MS)
                return
            }
        }
    }

    private fun opDone() {
        main.removeCallbacks(opTimeout)
        current = null
        busy = false
        pump()
    }

    private fun start(g: BluetoothGatt, op: Op): Boolean = when (op) {
        is Op.Notify -> {
            val d = op.c.getDescriptor(GattSpec.CCCD)
            if (d == null) false
            else if (Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
            } else {
                d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                g.writeDescriptor(d)
            }
        }
        is Op.Read -> g.readCharacteristic(op.c)
        is Op.Write -> if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(op.c, op.data, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
                    BluetoothStatusCodes.SUCCESS
        } else {
            op.c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            op.c.value = op.data
            g.writeCharacteristic(op.c)
        }
    }

    private fun ready() = state == ConnState.CONNECTED && gatt != null

    // ----- Navigation and speed (always jump the queue) -----

    fun sendNav(maneuver: GattSpec.Maneuver, distanceMetres: Int, street: String) {
        enqueueWrite(navChar, GattSpec.encodeNav(maneuver, distanceMetres, street))
    }

    fun sendSpeed(kmh: Int) {
        enqueueWrite(speedChar, GattSpec.encodeSpeed(kmh))
    }

    /** A newer write replaces an older one for the same characteristic that has not been sent yet. */
    private fun enqueueWrite(c: BluetoothGattCharacteristic?, data: ByteArray) {
        if (c == null) return
        main.post {
            if (!ready()) return@post
            ops.removeAll { it is Op.Write && it.tag == 0 && it.c.uuid == c.uuid }
            ops.addFirst(Op.Write(c, data, 0))
            pump()
        }
    }

    // ----- Live map -----

    /** True while part of a map frame is still waiting to be sent. */
    fun mapPending(): Boolean =
        ops.any { it is Op.Write && it.tag == 1 } || ((current as? Op.Write)?.tag == 1)

    private fun mapCharFor(text: String): BluetoothGattCharacteristic? = when (text.firstOrNull()) {
        'R' -> roadsChar
        'P' -> routeChar
        'V' -> posChar
        else -> ctrlChar               // BEGIN, END, CLEAR
    }

    /** Sends BEGIN, roads, route, position and END in order. A new frame replaces an unfinished one. */
    fun sendMapFrame(packets: List<String>) {
        main.post {
            if (!ready() || !mapReady) return@post
            ops.removeAll { it is Op.Write && (it.tag == 1 || it.tag == 2) }
            for (p in packets) {
                val c = mapCharFor(p) ?: continue
                ops.add(Op.Write(c, p.toByteArray(Charsets.UTF_8), 1))
            }
            pump()
        }
    }

    /** "V,id,x,y,heading": moves the car on the current frame. */
    fun sendMapPose(text: String) {
        main.post {
            if (!ready() || !mapReady || mapPending()) return@post
            val c = posChar ?: return@post
            ops.removeAll { it is Op.Write && it.tag == 2 }
            ops.addFirst(Op.Write(c, text.toByteArray(Charsets.UTF_8), 2))
            pump()
        }
    }

    fun sendMapClear() {
        main.post {
            if (!ready() || !mapReady) return@post
            val c = ctrlChar ?: return@post
            ops.removeAll { it is Op.Write && (it.tag == 1 || it.tag == 2) }
            ops.addFirst(Op.Write(c, "CLEAR".toByteArray(Charsets.UTF_8), 3))
            pump()
        }
    }
}
