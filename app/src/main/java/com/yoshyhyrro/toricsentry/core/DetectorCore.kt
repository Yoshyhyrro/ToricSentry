package com.yoshyhyrro.toricsentry.core

import com.yoshyhyrro.toricsentry.filter.DeviceFilter
import com.yoshyhyrro.toricsentry.sensor.BleScanner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

object BleConstants {
    val SERVICE_UUID: UUID = UUID.fromString("0000FFF0-0000-1000-8000-00805F9B34FB")
    val CHAR_SENSOR_UUID: UUID = UUID.fromString("0000FFF1-0000-1000-8000-00805F9B34FB")
    val CHAR_BATTERY_UUID: UUID = UUID.fromString("0000180F-0000-1000-8000-00805F9B34FB")
    val DESCRIPTOR_CCC_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")

    const val SCAN_PERIOD_MS = 10_000L
    const val RSSI_THRESHOLD = -80
    const val RECONNECT_DELAY_MS = 3_000L
    const val MAX_CONNECTED_DEVICES = 16
}

data class SensorReading(
    val sensorId: String,
    val timestamp: Long,
    val value: Int,
    val batteryLevel: Int,
    val rssi: Int
)

data class GridPosition(val x: Int, val y: Int)

data class SensorNode(
    val position: GridPosition,
    val sensorId: String,
    @Volatile var lastReading: SensorReading? = null,
    @Volatile var isActive: Boolean = true,
    val neighbors: List<GridPosition> = emptyList()
)

data class ParityCheck(
    val topLeft: GridPosition,
    val topRight: GridPosition,
    val bottomLeft: GridPosition,
    val bottomRight: GridPosition,
    val expectedParity: Int = 0,
    val actualParity: Int,
    val isViolated: Boolean,
    val timestamp: Long = System.currentTimeMillis()
)

data class SkimmingEvent(
    val eventId: String,
    val detectedAt: Long,
    val violatedParityChecks: List<ParityCheck>,
    val affectedSensors: List<GridPosition>,
    val severity: SeverityLevel,
    var status: EventStatus
)

enum class SeverityLevel {
    LOW,
    MEDIUM,
    HIGH,
    CRITICAL
}

enum class EventStatus {
    DETECTED,
    INVESTIGATING,
    CONFIRMED,
    FALSE_ALARM,
    RESOLVED
}

data class BleDeviceInfo(
    val macAddress: String,
    val deviceName: String,
    val sensorId: String,
    @Volatile var connectionState: BleConnectionState = BleConnectionState.DISCONNECTED,
    @Volatile var lastRssi: Int = 0,
    @Volatile var lastSeenMs: Long = 0L
)

enum class BleConnectionState {
    SCANNING,
    CONNECTING,
    CONNECTED,
    SUBSCRIBING,
    READY,
    DISCONNECTED,
    ERROR
}

class BleDeviceManager(
    private val onReadingReceived: (SensorReading) -> Unit,
    private val scope: CoroutineScope,
    private val logger: (String) -> Unit = {}
) {
    private val deviceLock = Any()
    private val devices = ConcurrentHashMap<String, BleDeviceInfo>()
    private val reconnectJobs = ConcurrentHashMap<String, Job>()

    fun startScan() {
        logger("BLE scan start: ${BleConstants.SERVICE_UUID}")
    }

    fun stopScan() {
        logger("BLE scan stop")
    }

    fun onDeviceFound(macAddress: String, deviceName: String, rssi: Int) {
        if (rssi < BleConstants.RSSI_THRESHOLD) {
            logger("[$macAddress] Skip weak RSSI: $rssi")
            return
        }

        val shouldConnect: Boolean
        synchronized(deviceLock) {
            val existing = devices[macAddress]
            if (existing != null) {
                existing.lastRssi = rssi
                existing.lastSeenMs = System.currentTimeMillis()
                shouldConnect = false
            } else {
                if (devices.size >= BleConstants.MAX_CONNECTED_DEVICES) {
                    logger("Max connected devices reached: ${BleConstants.MAX_CONNECTED_DEVICES}")
                    return
                }
                val idx = devices.size
                val sensorId = "S_${idx / 4}_${idx % 4}"
                devices[macAddress] = BleDeviceInfo(
                    macAddress = macAddress,
                    deviceName = deviceName,
                    sensorId = sensorId,
                    connectionState = BleConnectionState.CONNECTING,
                    lastRssi = rssi,
                    lastSeenMs = System.currentTimeMillis()
                )
                logger("Found: $deviceName ($macAddress) -> $sensorId RSSI=$rssi")
                shouldConnect = true
            }
        }

        if (shouldConnect) {
            connectToDevice(macAddress)
        }
    }

    private fun connectToDevice(macAddress: String) {
        logger("Connecting: $macAddress")
    }

    fun onConnected(macAddress: String) {
        reconnectJobs.remove(macAddress)?.cancel()
        devices[macAddress]?.connectionState = BleConnectionState.CONNECTED
        logger("Connected: $macAddress")
    }

    fun onSubscribed(macAddress: String) {
        reconnectJobs.remove(macAddress)?.cancel()
        devices[macAddress]?.connectionState = BleConnectionState.READY
        logger("Notification subscribed: $macAddress")
    }

    fun onDisconnected(macAddress: String) {
        devices[macAddress]?.connectionState = BleConnectionState.DISCONNECTED
        logger("Disconnected: $macAddress. Reconnect in ${BleConstants.RECONNECT_DELAY_MS}ms")
        reconnectJobs.remove(macAddress)?.cancel()
        reconnectJobs[macAddress] = scope.launch {
            delay(BleConstants.RECONNECT_DELAY_MS)
            connectToDevice(macAddress)
        }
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

        val reading = SensorReading(
            sensorId = info.sensorId,
            timestamp = System.currentTimeMillis(),
            value = raw[0].toInt() and 0x01,
            batteryLevel = (raw[1].toInt() and 0xFF).coerceIn(0, 100),
            rssi = rssi
        )

        info.lastRssi = rssi
        info.lastSeenMs = System.currentTimeMillis()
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
}

class ToricCodeSkimmingDetector(
    private val gridWidth: Int,
    private val gridHeight: Int,
    private val detectionWindowMs: Long = 5_000L,
    private val historyMaxSize: Int = 1_000,
    private val logger: (String) -> Unit = {}
) {
    private val sensorNodes = ConcurrentHashMap<GridPosition, SensorNode>()
    private val sensorIndex = ConcurrentHashMap<String, GridPosition>()

    // Single-consumer state (accessed only inside processingScope)
    private val parityCheckHistory = ArrayDeque<ParityCheck>(historyMaxSize)
    private val activeViolations = LinkedHashMap<GridPosition, ParityCheck>()
    private val eventList = mutableListOf<SkimmingEvent>()
    private var totalChecksPerformed = 0L
    private var totalViolationsDetected = 0L

    private val _eventFlow = MutableSharedFlow<SkimmingEvent>(extraBufferCapacity = 64)
    val eventFlow: SharedFlow<SkimmingEvent> = _eventFlow.asSharedFlow()

    @Volatile
    private var latestStats: Map<String, Any> = buildStatisticsMap()

    private val readingChannel = Channel<SensorReading>(capacity = Channel.UNLIMITED)
    private val processingScope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    init {
        processingScope.launch {
            for (reading in readingChannel) {
                processReading(reading)
            }
        }
    }

    fun registerSensor(sensorId: String, position: GridPosition) {
        val (x, y) = position
        require(x in 0 until gridWidth && y in 0 until gridHeight) {
            "GridPosition out of bounds: $position"
        }
        sensorNodes[position] = SensorNode(
            position = position,
            sensorId = sensorId,
            neighbors = calculateNeighbors(position)
        )
        sensorIndex[sensorId] = position
        latestStats = buildStatisticsMap()
    }

    private fun calculateNeighbors(pos: GridPosition): List<GridPosition> = buildList {
        for (dx in -1..1) {
            for (dy in -1..1) {
                if (dx == 0 && dy == 0) continue
                add(
                    GridPosition(
                        (pos.x + dx + gridWidth) % gridWidth,
                        (pos.y + dy + gridHeight) % gridHeight
                    )
                )
            }
        }
    }

    fun updateSensorReading(reading: SensorReading) {
        readingChannel.trySend(reading)
    }

    private suspend fun processReading(reading: SensorReading) {
        val pos = sensorIndex[reading.sensorId] ?: return
        val node = sensorNodes[pos] ?: return
        node.lastReading = reading

        val violatedNow = checkSurroundingParity(pos)
        if (violatedNow) {
            analyzeViolation()
        }
        latestStats = buildStatisticsMap()
    }

    private fun checkSurroundingParity(pos: GridPosition): Boolean {
        var anyViolated = false
        for (dx in 0..1) {
            for (dy in 0..1) {
                val ox = (pos.x - dx + gridWidth) % gridWidth
                val oy = (pos.y - dy + gridHeight) % gridHeight
                if (checkParityAt(ox, oy)) {
                    anyViolated = true
                }
            }
        }
        return anyViolated
    }

    private fun checkParityAt(ox: Int, oy: Int): Boolean {
        val origin = GridPosition(ox, oy)
        val corners = listOf(
            origin,
            GridPosition((ox + 1) % gridWidth, oy),
            GridPosition(ox, (oy + 1) % gridHeight),
            GridPosition((ox + 1) % gridWidth, (oy + 1) % gridHeight)
        )

        val nodes = corners.map { sensorNodes[it] }
        if (nodes.any { it == null || !it.isActive || it.lastReading == null }) {
            return false
        }

        val xor = nodes.fold(0) { acc, node -> acc xor node!!.lastReading!!.value }
        val check = ParityCheck(
            topLeft = corners[0],
            topRight = corners[1],
            bottomLeft = corners[2],
            bottomRight = corners[3],
            actualParity = xor,
            isViolated = xor != 0
        )

        totalChecksPerformed++
        if (parityCheckHistory.size >= historyMaxSize) {
            parityCheckHistory.removeFirst()
        }
        parityCheckHistory.addLast(check)

        return if (check.isViolated) {
            totalViolationsDetected++
            activeViolations[origin] = check
            true
        } else {
            activeViolations.remove(origin)
            false
        }
    }

    private suspend fun analyzeViolation() {
        val now = System.currentTimeMillis()
        val activeChecks = activeViolations.values.toList()
        if (activeChecks.isEmpty()) return

        val positions = activeChecks
            .flatMap { listOf(it.topLeft, it.topRight, it.bottomLeft, it.bottomRight) }
            .distinct()

        val severity = when {
            positions.size > gridWidth * gridHeight / 4 -> SeverityLevel.CRITICAL
            positions.size > 5 -> SeverityLevel.HIGH
            positions.size > 2 -> SeverityLevel.MEDIUM
            else -> SeverityLevel.LOW
        }

        val event = SkimmingEvent(
            eventId = "SKIM_${UUID.randomUUID()}",
            detectedAt = now,
            violatedParityChecks = activeChecks,
            affectedSensors = positions,
            severity = severity,
            status = EventStatus.DETECTED
        )
        eventList.add(event)

        if (severity >= SeverityLevel.MEDIUM) {
            triggerAlert(event)
        }

        _eventFlow.emit(event)
    }

    private fun triggerAlert(event: SkimmingEvent) {
        logger("[ALERT] Skimming detected")
        logger("Severity: ${event.severity}")
        logger("Sensors: ${event.affectedSensors}")
        logger("Checks: ${event.violatedParityChecks.size} active violated plaquettes")
    }

    private fun buildStatisticsMap(): Map<String, Any> = mapOf(
        "gridSize" to "${gridWidth}x${gridHeight}",
        "registeredSensors" to sensorNodes.size,
        "activeSensors" to sensorNodes.values.count { it.isActive },
        "activeViolations" to activeViolations.size,
        "parityChecksPerformed" to totalChecksPerformed,
        "violationsDetected" to totalViolationsDetected,
        "eventsGenerated" to eventList.size,
        "latestSeverity" to (eventList.lastOrNull()?.severity ?: SeverityLevel.LOW)
    )

    fun getStatistics(): Map<String, Any> = latestStats

    fun shutdown() {
        readingChannel.close()
        processingScope.cancel()
    }
}

suspend fun runDetectorDemo(log: (String) -> Unit) {
    log("ToricCode Skimming Detector (Android) start")

    val detector = ToricCodeSkimmingDetector(
        gridWidth = 4,
        gridHeight = 4,
        detectionWindowMs = 3_000L,
        logger = log
    )

    val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    val eventJob = scope.launch {
        detector.eventFlow.collect { event ->
            log("Event: ${event.severity}, affected=${event.affectedSensors.size}")
        }
    }

    for (x in 0 until 4) {
        for (y in 0 until 4) {
            detector.registerSensor("S_${x}_${y}", GridPosition(x, y))
        }
    }
    log("16 sensors registered")

    // Trusted card reader MAC filter
    val filter = DeviceFilter()
    // Example: filter.addTrustedMac("11:22:33:44:55:66")

    val scanner = BleScanner(
        onReadingReceived = { reading ->
            detector.updateSensorReading(reading)
        },
        scope = scope,
        logger = log
    )

    scanner.startScan()
    for (i in 0 until 16) {
        val mac = "AA:BB:CC:DD:EE:%02X".format(i)
        if (!filter.shouldIgnore(mac)) {
            scanner.onDeviceFound(mac, "SkimSensor_$i", rssi = -45 - i)
            scanner.onConnected(mac)
            scanner.onSubscribed(mac)
        } else {
            log("[$mac] Ignored by DeviceFilter")
        }
    }

    delay(100)

    log("Test 1: parity matched")
    for (i in 0 until 16) {
        val mac = "AA:BB:CC:DD:EE:%02X".format(i)
        if (!filter.shouldIgnore(mac)) {
            scanner.simulateReading(macAddress = mac, value = 1, battery = 90, rssi = -50)
        }
    }

    delay(300)
    log("Stats: ${detector.getStatistics()}")

    log("Test 2: tampered values")
    scanner.simulateReading("AA:BB:CC:DD:EE:00", value = 0, battery = 85, rssi = -75)
    delay(100)
    listOf("AA:BB:CC:DD:EE:02", "AA:BB:CC:DD:EE:04", "AA:BB:CC:DD:EE:06").forEach { mac ->
        scanner.simulateReading(mac, value = 0, battery = 80, rssi = -78)
        delay(50)
    }

    delay(300)
    log("Stats: ${detector.getStatistics()}")

    log("Test 3: weak RSSI ignored")
    scanner.onDeviceFound("FF:FF:FF:FF:FF:FF", "WeakDevice", rssi = -95)

    log("Test 4: disconnect simulation")
    scanner.onDisconnected("AA:BB:CC:DD:EE:00")

    scanner.getAllDevices().sortedBy { it.sensorId }.forEach { d ->
        log("${d.sensorId} ${d.macAddress} RSSI=${d.lastRssi} ${d.connectionState}")
    }

    log("Final stats: ${detector.getStatistics()}")

    eventJob.cancel()
    detector.shutdown()
    scope.cancel()
    log("Shutdown completed")
}
