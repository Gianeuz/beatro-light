package com.beatro.bandcontroller

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.util.ArrayDeque
import java.util.UUID

data class ScannedBand(
    val address: String,
    val name: String,
    val rssi: Int,
    val isBeatro: Boolean
)

enum class ConnectionState {
    DISCONNECTED,
    SCANNING,
    CONNECTING,
    CONNECTED
}

enum class WriteChannel {
    LIGHT,
    EVENT
}

@SuppressLint("MissingPermission")
class BeatroBleManager(
    private val context: Context,
    private val listener: Listener
) {
    interface Listener {
        fun onStateChanged(state: ConnectionState, deviceName: String?, address: String?)
        fun onScanResultsUpdated(devices: List<ScannedBand>)
        fun onBatteryUpdated(percent: Int?)
        fun onLog(message: String)
        fun onError(message: String)
    }

    private data class QueuedOp(
        val uuid: UUID,
        val payload: ByteArray,
        val isRead: Boolean = false
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val bluetoothManager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter?
        get() = bluetoothManager.adapter

    private var gatt: BluetoothGatt? = null
    private var lightChar: BluetoothGattCharacteristic? = null
    private var eventChar: BluetoothGattCharacteristic? = null
    private var batteryChar: BluetoothGattCharacteristic? = null

    private var isScanning = false
    private var connectedName: String? = null
    private var connectedAddress: String? = null
    private var state: ConnectionState = ConnectionState.DISCONNECTED

    private val discoveredMap = LinkedHashMap<String, ScannedBand>()

    // Serialized GATT operation queue + coalesced latest color frame
    private val opLock = Any()
    private val opQueue = ArrayDeque<QueuedOp>()
    private var pendingCoalescedLight: ByteArray? = null
    private var opInFlight = false
    private var lastColorSendAt = 0L
    private val minColorIntervalMs = 55L

    private val opTimeoutRunnable = Runnable {
        synchronized(opLock) {
            if (opInFlight) {
                opInFlight = false
                emitLog("BLE write timeout — recovering queue")
                drainQueueLocked()
            }
        }
    }

    private val scanStopRunnable = Runnable {
        if (isScanning) {
            stopScan()
        }
    }

    private val delayedColorFlushRunnable = Runnable {
        synchronized(opLock) {
            if (!opInFlight) {
                drainQueueLocked()
            }
        }
    }

    fun isBluetoothEnabled(): Boolean = adapter?.isEnabled == true

    fun isConnected(): Boolean = state == ConnectionState.CONNECTED && lightChar != null

    fun currentAddress(): String? = connectedAddress

    fun startScan(timeoutMs: Long = 12_000L) {
        val btAdapter = adapter
        if (btAdapter == null || !btAdapter.isEnabled) {
            listener.onError("Please turn on Bluetooth first.")
            return
        }
        val scanner = btAdapter.bluetoothLeScanner
        if (scanner == null) {
            listener.onError("BLE scanner unavailable on this device.")
            return
        }

        if (isScanning) stopScan()
        discoveredMap.clear()
        listener.onScanResultsUpdated(emptyList())

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        isScanning = true
        if (state == ConnectionState.DISCONNECTED) {
            updateState(ConnectionState.SCANNING, null, null)
        }
        emitLog("Scanning for BEATRO wristbands...")
        scanner.startScan(null, settings, scanCallback)
        mainHandler.removeCallbacks(scanStopRunnable)
        mainHandler.postDelayed(scanStopRunnable, timeoutMs)
    }

    fun stopScan() {
        mainHandler.removeCallbacks(scanStopRunnable)
        if (!isScanning) return
        isScanning = false
        try {
            adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Throwable) {
        }
        if (state == ConnectionState.SCANNING) {
            updateState(ConnectionState.DISCONNECTED, null, null)
        }
    }

    fun connect(address: String, displayName: String? = null) {
        val btAdapter = adapter
        if (btAdapter == null || !btAdapter.isEnabled) {
            listener.onError("Please turn on Bluetooth first.")
            return
        }
        stopScan()
        closeGattInternal()

        val device: BluetoothDevice = try {
            btAdapter.getRemoteDevice(address.uppercase())
        } catch (e: IllegalArgumentException) {
            listener.onError("Invalid Bluetooth address: $address")
            return
        }

        connectedAddress = device.address
        connectedName = displayName ?: safeDeviceName(device) ?: device.address
        updateState(ConnectionState.CONNECTING, connectedName, connectedAddress)
        emitLog("Connecting to $connectedName ($connectedAddress)...")

        gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    fun disconnect(sendGoodbye: Boolean = false) {
        if (sendGoodbye && state == ConnectionState.CONNECTED && eventChar != null) {
            emitLog("Sending BLEGOODBYE handshake...")
            enqueueWrite(WriteChannel.EVENT, BeatroProtocol.buildGoodbyePacket())
            mainHandler.postDelayed({
                closeGattInternal()
                updateState(ConnectionState.DISCONNECTED, null, null)
            }, 350L)
        } else {
            closeGattInternal()
            updateState(ConnectionState.DISCONNECTED, null, null)
        }
    }

    fun sendLightCoalesced(packet: ByteArray) {
        if (!isConnected()) return
        synchronized(opLock) {
            pendingCoalescedLight = packet.copyOf()
            if (!opInFlight) {
                val elapsed = System.currentTimeMillis() - lastColorSendAt
                if (elapsed >= minColorIntervalMs) {
                    drainQueueLocked()
                } else {
                    mainHandler.removeCallbacks(delayedColorFlushRunnable)
                    mainHandler.postDelayed(
                        delayedColorFlushRunnable,
                        minColorIntervalMs - elapsed
                    )
                }
            }
        }
    }

    fun enqueueWrite(channel: WriteChannel, packet: ByteArray) {
        val targetUuid = when (channel) {
            WriteChannel.LIGHT -> BeatroProtocol.CHAR_LIGHT_UUID
            WriteChannel.EVENT -> BeatroProtocol.CHAR_EVENT_UUID
        }
        if (BeatroProtocol.isBlockedDfuUuid(targetUuid)) {
            emitLog("Blocked attempt to write to DFU characteristic.")
            return
        }
        if (!isConnected()) {
            listener.onError("Connect to your bracelet first.")
            return
        }
        synchronized(opLock) {
            if (channel == WriteChannel.EVENT) {
                pendingCoalescedLight = null
            }
            opQueue.addLast(QueuedOp(targetUuid, packet.copyOf(), isRead = false))
            if (!opInFlight) {
                drainQueueLocked()
            }
        }
    }

    fun requestBatteryRead() {
        val bChar = batteryChar ?: return
        synchronized(opLock) {
            opQueue.addLast(QueuedOp(bChar.uuid, ByteArray(0), isRead = true))
            if (!opInFlight) {
                drainQueueLocked()
            }
        }
    }

    fun release() {
        stopScan()
        closeGattInternal()
        mainHandler.removeCallbacksAndMessages(null)
    }

    private fun closeGattInternal() {
        mainHandler.removeCallbacks(opTimeoutRunnable)
        mainHandler.removeCallbacks(delayedColorFlushRunnable)
        synchronized(opLock) {
            opQueue.clear()
            pendingCoalescedLight = null
            opInFlight = false
        }
        lightChar = null
        eventChar = null
        batteryChar = null
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (_: Throwable) {
        }
        gatt = null
        mainHandler.post { listener.onBatteryUpdated(null) }
    }

    private fun drainQueueLocked() {
        val currentGatt = gatt ?: return
        if (opInFlight) return

        val nextOp: QueuedOp? = when {
            opQueue.isNotEmpty() -> opQueue.removeFirst()
            pendingCoalescedLight != null -> {
                val elapsed = System.currentTimeMillis() - lastColorSendAt
                if (elapsed < minColorIntervalMs) {
                    mainHandler.removeCallbacks(delayedColorFlushRunnable)
                    mainHandler.postDelayed(
                        delayedColorFlushRunnable,
                        minColorIntervalMs - elapsed
                    )
                    return
                }
                val bytes = pendingCoalescedLight!!
                pendingCoalescedLight = null
                lastColorSendAt = System.currentTimeMillis()
                QueuedOp(BeatroProtocol.CHAR_LIGHT_UUID, bytes, isRead = false)
            }
            else -> null
        }

        if (nextOp == null) return

        if (nextOp.isRead) {
            val c = batteryChar ?: return
            opInFlight = true
            mainHandler.removeCallbacks(opTimeoutRunnable)
            mainHandler.postDelayed(opTimeoutRunnable, 1500L)
            val ok = currentGatt.readCharacteristic(c)
            if (!ok) {
                opInFlight = false
                mainHandler.removeCallbacks(opTimeoutRunnable)
                drainQueueLocked()
            }
            return
        }

        if (BeatroProtocol.isBlockedDfuUuid(nextOp.uuid)) {
            drainQueueLocked()
            return
        }

        val targetChar = when (nextOp.uuid) {
            BeatroProtocol.CHAR_LIGHT_UUID -> lightChar
            BeatroProtocol.CHAR_EVENT_UUID -> eventChar
            else -> null
        } ?: return

        val writeType = resolveWriteType(targetChar)
        opInFlight = true
        mainHandler.removeCallbacks(opTimeoutRunnable)
        mainHandler.postDelayed(opTimeoutRunnable, 1500L)

        val ok = writeCompat(currentGatt, targetChar, nextOp.payload, writeType)
        val tag = if (nextOp.uuid == BeatroProtocol.CHAR_EVENT_UUID) "1004" else "1002"
        if (ok) {
            emitLog("TX [$tag] ${BeatroProtocol.toHexString(nextOp.payload)}")
        } else {
            emitLog("TX failed [$tag]")
            opInFlight = false
            mainHandler.removeCallbacks(opTimeoutRunnable)
            drainQueueLocked()
        }
    }

    private fun resolveWriteType(characteristic: BluetoothGattCharacteristic): Int {
        val props = characteristic.properties
        return if ((props and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        }
    }

    @Suppress("DEPRECATION")
    private fun writeCompat(
        currentGatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        data: ByteArray,
        writeType: Int
    ): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val status = currentGatt.writeCharacteristic(characteristic, data, writeType)
            status == BluetoothGatt.GATT_SUCCESS
        } else {
            characteristic.writeType = writeType
            characteristic.value = data
            currentGatt.writeCharacteristic(characteristic)
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device ?: return
            val addr = device.address ?: return
            val advName = result.scanRecord?.deviceName ?: safeDeviceName(device)
            val serviceUuids = result.scanRecord?.serviceUuids.orEmpty()
            val hasBeatroService = serviceUuids.any {
                it == ParcelUuid(BeatroProtocol.SERVICE_UUID)
            }
            val isBeatro = hasBeatroService || BeatroProtocol.isLikelyBeatroDevice(advName)
            val displayName = advName?.takeIf { it.isNotBlank() } ?: "Unnamed BLE"

            discoveredMap[addr] = ScannedBand(
                address = addr,
                name = displayName,
                rssi = result.rssi,
                isBeatro = isBeatro
            )

            val sorted = discoveredMap.values.sortedWith(
                compareByDescending<ScannedBand> { it.isBeatro }
                    .thenByDescending { it.name != "Unnamed BLE" }
                    .thenByDescending { it.rssi }
            )
            mainHandler.post { listener.onScanResultsUpdated(sorted) }
        }

        override fun onScanFailed(errorCode: Int) {
            isScanning = false
            updateState(ConnectionState.DISCONNECTED, null, null)
            mainHandler.post { listener.onError("BLE scan failed (code $errorCode)") }
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(
            gatt: BluetoothGatt,
            status: Int,
            newState: Int
        ) {
            if (status != BluetoothGatt.GATT_SUCCESS && newState != BluetoothProfile.STATE_CONNECTED) {
                emitLog("Disconnected (status=$status)")
                closeGattInternal()
                updateState(ConnectionState.DISCONNECTED, null, null)
                return
            }

            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    emitLog("Connected! Discovering BEATRO services...")
                    gatt.discoverServices()
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    emitLog("Link closed.")
                    closeGattInternal()
                    updateState(ConnectionState.DISCONNECTED, null, null)
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                emitLog("Service discovery failed (status=$status)")
                closeGattInternal()
                updateState(ConnectionState.DISCONNECTED, null, null)
                mainHandler.post { listener.onError("Service discovery failed.") }
                return
            }

            val beatroService = gatt.getService(BeatroProtocol.SERVICE_UUID)
            if (beatroService == null) {
                emitLog("BEATRO service 8ec91001 not found on this device.")
                closeGattInternal()
                updateState(ConnectionState.DISCONNECTED, null, null)
                mainHandler.post {
                    listener.onError("This device does not expose BEATRO service 8ec91001.")
                }
                return
            }

            lightChar = beatroService.getCharacteristic(BeatroProtocol.CHAR_LIGHT_UUID)
            eventChar = beatroService.getCharacteristic(BeatroProtocol.CHAR_EVENT_UUID)
            batteryChar = gatt.getService(BeatroProtocol.BATTERY_SERVICE_UUID)
                ?.getCharacteristic(BeatroProtocol.BATTERY_LEVEL_UUID)

            if (lightChar == null) {
                emitLog("Light characteristic 8ec91002 missing.")
                closeGattInternal()
                updateState(ConnectionState.DISCONNECTED, null, null)
                mainHandler.post { listener.onError("Light control characteristic not found.") }
                return
            }

            val finalName = safeDeviceName(gatt.device) ?: connectedName ?: gatt.device.address
            connectedName = finalName
            connectedAddress = gatt.device.address
            emitLog("Ready! Found 8ec91002 (Light) & 8ec91004 (Event).")
            updateState(ConnectionState.CONNECTED, connectedName, connectedAddress)
            requestBatteryRead()
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            mainHandler.removeCallbacks(opTimeoutRunnable)
            synchronized(opLock) {
                opInFlight = false
                drainQueueLocked()
            }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                @Suppress("DEPRECATION")
                handleBatteryRead(characteristic, characteristic.value, status)
            }
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            handleBatteryRead(characteristic, value, status)
        }
    }

    private fun handleBatteryRead(
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray?,
        status: Int
    ) {
        mainHandler.removeCallbacks(opTimeoutRunnable)
        if (status == BluetoothGatt.GATT_SUCCESS &&
            characteristic.uuid == BeatroProtocol.BATTERY_LEVEL_UUID &&
            value != null && value.isNotEmpty()
        ) {
            val raw = value[0].toInt() and 0xFF
            // BEATRO nRF52 sometimes reports 255 right after boot
            val pct = if (raw in 0..100) raw else null
            emitLog("Battery: ${pct?.let { "$it%" } ?: "N/A (raw=$raw)"}")
            mainHandler.post { listener.onBatteryUpdated(pct) }
        }
        synchronized(opLock) {
            opInFlight = false
            drainQueueLocked()
        }
    }

    private fun safeDeviceName(device: BluetoothDevice): String? =
        try {
            device.name
        } catch (_: Throwable) {
            null
        }

    private fun updateState(newState: ConnectionState, name: String?, addr: String?) {
        state = newState
        mainHandler.post { listener.onStateChanged(newState, name, addr) }
    }

    private fun emitLog(msg: String) {
        mainHandler.post { listener.onLog(msg) }
    }
}
