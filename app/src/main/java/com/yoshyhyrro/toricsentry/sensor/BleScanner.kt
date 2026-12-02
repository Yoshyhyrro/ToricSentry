package com.yoshyhyrro.toricsentry.sensor

import com.yoshyhyrro.toricsentry.core.BleConnectionState
import com.yoshyhyrro.toricsentry.core.BleConstants
import com.yoshyhyrro.toricsentry.core.BleDeviceInfo
import com.yoshyhyrro.toricsentry.core.SensorReading
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

interface BleTransport {
    fun startScan()
    fun stopScan()
    fun connect(macAddress: String)
    fun disconnect(macAddress: String)
}

class NoOpBleTransport(
    private val logger: (String) -> Unit = {}
) : BleTransport {
    override fun startScan() {
        logger("BLE scan start: ${BleConstants.SERVICE_UUID}")
    }

    override fun stopScan() {
        logger("BLE scan stop")
    }

    override fun connect(macAddress: String) {
        logger("Connecting: $macAddress")
    }

    override fun disconnect(macAddress: String) {
        logger("Disconnecting: $macAddress")
    }
}

class BleScanner(
    private val onReadingReceived: (SensorReading) -> Unit,
    private val scope: CoroutineScope,
    private val logger: (String) -> Unit = {},
    private val sensorMapping: Map<String, String> = emptyMap(),
    private val gridWidth: Int = 4,
    private val transport: BleTransport = NoOpBleTransport(logger)
) {
    private val deviceLock = Any()
    private val devices = ConcurrentHashMap<String, BleDeviceInfo>()
    private val reconnectJobs = ConcurrentHashMap<String, Job>()

    @Volatile
    private var isStopped = false

    fun startScan() {
        if (isStopped) return
        transport.startScan()
    }

    fun stopScan() {
        transport.stopScan()
    }

    fun onDeviceFound(macAddress: String, deviceName: String, rssi: Int) {
        if (isStopped) return
        if (rssi < BleConstants.RSSI_THRESHOLD) {
            logger("[$macAddress] Skip weak RSSI: $rssi")
            return
        }

        val shouldConnect: Boolean
        val now = System.currentTimeMillis()

        synchronized(deviceLock) {
            val existing = devices[macAddress]
            if (existing != null) {
                existing.lastRssi = rssi
                existing.lastSeenMs = now
                shouldConnect = false
            } else {
                if (devices.size >= BleConstants.MAX_CONNECTED_DEVICES) {
                    logger("Max connected devices reached: ${BleConstants.MAX_CONNECTED_DEVICES}")
                    return
                }
                val sensorId = sensorMapping[macAddress] ?: run {
                    val idx = devices.size
                    "S_${idx / gridWidth}_${idx % gridWidth}"
                }
                val info = BleDeviceInfo(
                    macAddress = macAddress,
                    deviceName = deviceName,
                    sensorId = sensorId,
                    connectionState = BleConnectionState.CONNECTING,
                    lastRssi = rssi,
                    lastSeenMs = now
                )
                devices[macAddress] = info
                logger("Found: $deviceName ($macAddress) -> $sensorId RSSI=$rssi")
                shouldConnect = true
            }
        }

        if (shouldConnect) {
            transport.connect(macAddress)
        }
    }

    fun onConnected(macAddress: String) {
        reconnectJobs.remove(macAddress)?.cancel()
        devices[macAddress]?.connectionState = BleConnectionState.CONNECTED
        logger("Connected: $macAddress")
    }

    fun onSubscribing(macAddress: String) {
        devices[macAddress]?.connectionState = BleConnectionState.SUBSCRIBING
    }

    fun onSubscribed(macAddress: String) {
        reconnectJobs.remove(macAddress)?.cancel()
        devices[macAddress]?.connectionState = BleConnectionState.READY
        logger("Notification subscribed: $macAddress")
    }

    fun onDisconnected(macAddress: String) {
        devices[macAddress]?.connectionState = BleConnectionState.DISCONNECTED
        if (isStopped) return

        logger("Disconnected: $macAddress. Reconnect in ${BleConstants.RECONNECT_DELAY_MS}ms")
        reconnectJobs.remove(macAddress)?.cancel()
        reconnectJobs[macAddress] = scope.launch {
            delay(BleConstants.RECONNECT_DELAY_MS)
            val info = devices[macAddress]
            if (!isStopped && info != null && info.connectionState == BleConnectionState.DISCONNECTED) {
                info.connectionState = BleConnectionState.CONNECTING
                transport.connect(macAddress)
            }
        }
    }

    fun onError(macAddress: String) {
        devices[macAddress]?.connectionState = BleConnectionState.ERROR
    }

    fun onRawDataReceived(macAddress: String, raw: ByteArray, rssi: Int) {
        val info = devices[macAddress] ?: return

        if (raw.size < 4) {
            logger("[$macAddress] Packet too short: ${raw.size}")
            return
        }

        val expected = (raw[0].toInt() xor raw[1].toInt() xor raw[2].toInt()) and 0xFF
        val actual = raw[3].toInt() and 0xFF
        if (expected != actual) {
            logger("[$macAddress] Checksum mismatch: expected=$expected actual=$actual")
            return
        }

        val now = System.currentTimeMillis()
        val reading = SensorReading(
            sensorId = info.sensorId,
            timestamp = now,
            value = raw[0].toInt() and 0x01,
            batteryLevel = (raw[1].toInt() and 0xFF).coerceIn(0, 100),
            rssi = rssi
        )

        info.lastRssi = rssi
        info.lastSeenMs = now
        info.connectionState = BleConnectionState.READY

        onReadingReceived(reading)
    }

    fun simulateReading(macAddress: String, value: Int, battery: Int = 90, rssi: Int = -50) {
        val checksum = (value xor battery xor 0x00) and 0xFF
        onRawDataReceived(
            macAddress = macAddress,
            raw = byteArrayOf(value.toByte(), battery.toByte(), 0x00, checksum.toByte()),
            rssi = rssi
        )
    }

    fun getReadyDevices(): List<BleDeviceInfo> =
        devices.values.filter { it.connectionState == BleConnectionState.READY }

    fun getAllDevices(): List<BleDeviceInfo> = devices.values.toList()

    fun shutdown() {
        isStopped = true
        transport.stopScan()
        reconnectJobs.values.forEach { it.cancel() }
        reconnectJobs.clear()
        devices.keys.forEach { transport.disconnect(it) }
    }
}
