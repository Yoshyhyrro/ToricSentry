import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

// -----------------------------------------------------------------------------
// Logger abstraction
// -----------------------------------------------------------------------------

fun interface DetectionLogger {
    fun log(level: Level, message: String)

    enum class Level { DEBUG, INFO, WARN, ERROR }
}

object NoOpLogger : DetectionLogger {
    override fun log(level: DetectionLogger.Level, message: String) = Unit
}

// -----------------------------------------------------------------------------
// BLE constants & transport abstraction
// -----------------------------------------------------------------------------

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

interface BleTransport {
    fun startScan()
    fun stopScan()
    fun connect(macAddress: String)
    fun disconnect(macAddress: String)
}

class NoOpBleTransport(
    private val logger: DetectionLogger = NoOpLogger
) : BleTransport {
    override fun startScan() {
        logger.log(DetectionLogger.Level.INFO, "BLE scan started (SERVICE_UUID=${BleConstants.SERVICE_UUID})")
    }

    override fun stopScan() {
        logger.log(DetectionLogger.Level.INFO, "BLE scan stopped")
    }

    override fun connect(macAddress: String) {
        logger.log(DetectionLogger.Level.DEBUG, "Connecting to $macAddress")
    }

    override fun disconnect(macAddress: String) {
        logger.log(DetectionLogger.Level.DEBUG, "Disconnecting $macAddress")
    }
}

// -----------------------------------------------------------------------------
// Domain models
// -----------------------------------------------------------------------------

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
    val status: EventStatus
)

enum class SeverityLevel {
    LOW, MEDIUM, HIGH, CRITICAL
}

enum class EventStatus {
    DETECTED, INVESTIGATING, CONFIRMED, FALSE_ALARM, RESOLVED
}

data class DetectorStatistics(
    val gridSize: String,
    val registeredSensors: Int,
    val activeSensors: Int,
    val activeViolatedPlaquettes: Int,
    val parityChecksPerformed: Long,
    val totalViolationsDetected: Long,
    val eventsGenerated: Int,
    val latestSeverity: SeverityLevel
)

// -----------------------------------------------------------------------------
// BLE device manager
// -----------------------------------------------------------------------------

data class BleDeviceInfo(
    val macAddress: String,
    val deviceName: String,
    val sensorId: String,
    val connectionState: BleConnectionState = BleConnectionState.DISCONNECTED,
    val lastRssi: Int = 0,
    val lastSeenMs: Long = 0L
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
    parentScope: CoroutineScope,
    private val transport: BleTransport = NoOpBleTransport(),
    private val sensorMapping: Map<String, String> = emptyMap(),
    private val gridWidth: Int = 4,
    private val logger: DetectionLogger = NoOpLogger
) {
    private val managerJob = SupervisorJob(parentScope.coroutineContext[Job])
    private val managerScope = CoroutineScope(parentScope.coroutineContext + managerJob)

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
            logger.log(DetectionLogger.Level.DEBUG, "Skipped weak device: rssi=$rssi")
            return
        }

        val shouldConnect: Boolean
        val now = System.currentTimeMillis()

        synchronized(deviceLock) {
            val existing = devices[macAddress]
            if (existing != null) {
                devices[macAddress] = existing.copy(lastRssi = rssi, lastSeenMs = now)
                shouldConnect = false
            } else {
                if (devices.size >= BleConstants.MAX_CONNECTED_DEVICES) {
                    logger.log(DetectionLogger.Level.WARN, "Max connected devices reached (${BleConstants.MAX_CONNECTED_DEVICES})")
                    return
                }
                val sensorId = sensorMapping[macAddress] ?: run {
                    val idx = devices.size
                    "S_${idx / gridWidth}_${idx % gridWidth}"
                }
                devices[macAddress] = BleDeviceInfo(
                    macAddress = macAddress,
                    deviceName = deviceName,
                    sensorId = sensorId,
                    connectionState = BleConnectionState.CONNECTING,
                    lastRssi = rssi,
                    lastSeenMs = now
                )
                logger.log(DetectionLogger.Level.INFO, "Discovered $deviceName -> $sensorId (rssi=$rssi)")
                shouldConnect = true
            }
        }

        if (shouldConnect) {
            transport.connect(macAddress)
        }
    }

    fun onConnected(macAddress: String) {
        reconnectJobs.remove(macAddress)?.cancel()
        devices.computeIfPresent(macAddress) { _, info ->
            info.copy(connectionState = BleConnectionState.CONNECTED)
        }
        logger.log(DetectionLogger.Level.INFO, "Connected: $macAddress")
    }

    fun onSubscribing(macAddress: String) {
        devices.computeIfPresent(macAddress) { _, info ->
            info.copy(connectionState = BleConnectionState.SUBSCRIBING)
        }
    }

    fun onSubscribed(macAddress: String) {
        reconnectJobs.remove(macAddress)?.cancel()
        devices.computeIfPresent(macAddress) { _, info ->
            info.copy(connectionState = BleConnectionState.READY)
        }
        logger.log(DetectionLogger.Level.INFO, "Subscribed: $macAddress")
    }

    fun onDisconnected(macAddress: String) {
        devices.computeIfPresent(macAddress) { _, info ->
            info.copy(connectionState = BleConnectionState.DISCONNECTED)
        }
        if (isStopped) return

        logger.log(DetectionLogger.Level.WARN, "Disconnected: $macAddress; scheduling reconnect")
        reconnectJobs.remove(macAddress)?.cancel()
        reconnectJobs[macAddress] = managerScope.launch {
            delay(BleConstants.RECONNECT_DELAY_MS)
            if (!isStopped) {
                devices.computeIfPresent(macAddress) { _, info ->
                    info.copy(connectionState = BleConnectionState.CONNECTING)
                }
                transport.connect(macAddress)
            }
        }
    }

    fun onError(macAddress: String) {
        devices.computeIfPresent(macAddress) { _, info ->
            info.copy(connectionState = BleConnectionState.ERROR)
        }
    }

    fun onRawDataReceived(macAddress: String, raw: ByteArray, rssi: Int) {
        val info = devices[macAddress] ?: return

        if (raw.size < 4) {
            logger.log(DetectionLogger.Level.WARN, "Packet too short from ${info.sensorId}: ${raw.size} bytes")
            return
        }

        val expected = (raw[0].toInt() xor raw[1].toInt() xor raw[2].toInt()) and 0xFF
        val actual = raw[3].toInt() and 0xFF
        if (expected != actual) {
            logger.log(DetectionLogger.Level.WARN, "Checksum mismatch from ${info.sensorId}: expected=$expected actual=$actual")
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

        devices.computeIfPresent(macAddress) { _, current ->
            current.copy(
                lastRssi = rssi,
                lastSeenMs = now,
                connectionState = BleConnectionState.READY
            )
        }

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
        managerJob.cancel()
    }
}

// -----------------------------------------------------------------------------
// Toric-code skimming detector
// -----------------------------------------------------------------------------

class ToricCodeSkimmingDetector(
    private val gridWidth: Int,
    private val gridHeight: Int,
    private val historyMaxSize: Int = 1_000,
    private val logger: DetectionLogger = NoOpLogger
) {
    private val sensorNodes = ConcurrentHashMap<GridPosition, SensorNode>()
    private val sensorIndex = ConcurrentHashMap<String, GridPosition>()

    // Single-consumer state (accessed only from processingScope)
    private val parityCheckHistory = ArrayDeque<ParityCheck>(historyMaxSize)
    private val activeViolations = LinkedHashMap<GridPosition, ParityCheck>()
    private val eventList = mutableListOf<SkimmingEvent>()
    private var parityChecksPerformed = 0L
    private var totalViolationsDetected = 0L

    private val _eventFlow = MutableSharedFlow<SkimmingEvent>(extraBufferCapacity = 64)
    val eventFlow: SharedFlow<SkimmingEvent> = _eventFlow.asSharedFlow()

    private val _stats = MutableStateFlow(buildStatsSnapshot())
    val stats: StateFlow<DetectorStatistics> = _stats.asStateFlow()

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
        require(position.x in 0 until gridWidth && position.y in 0 until gridHeight) {
            "Position out of bounds: $position"
        }
        sensorNodes[position] = SensorNode(
            position = position,
            sensorId = sensorId,
            neighbors = calculateNeighbors(position)
        )
        sensorIndex[sensorId] = position
        _stats.value = buildStatsSnapshot()
    }

    private fun calculateNeighbors(pos: GridPosition): List<GridPosition> = buildList {
        for (dx in -1..1) {
            for (dy in -1..1) {
                if (dx == 0 && dy == 0) continue
                add(
                    GridPosition(
                        x = (pos.x + dx + gridWidth) % gridWidth,
                        y = (pos.y + dy + gridHeight) % gridHeight
                    )
                )
            }
        }
    }

    fun updateSensorReading(reading: SensorReading) {
        readingChannel.trySend(reading)
    }

    private fun processReading(reading: SensorReading) {
        val pos = sensorIndex[reading.sensorId] ?: return
        val node = sensorNodes[pos] ?: return
        node.lastReading = reading

        val newViolationDetected = checkSurroundingParity(pos)
        if (newViolationDetected) {
            emitSkimmingEvent()
        }
        _stats.value = buildStatsSnapshot()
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

        val xor = nodes.fold(0) { acc, n -> acc xor n!!.lastReading!!.value }
        val check = ParityCheck(
            topLeft = corners[0],
            topRight = corners[1],
            bottomLeft = corners[2],
            bottomRight = corners[3],
            actualParity = xor,
            isViolated = xor != 0
        )

        parityChecksPerformed++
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

    private fun emitSkimmingEvent() {
        val now = System.currentTimeMillis()
        val currentViolations = activeViolations.values.toList()
        val positions = currentViolations
            .flatMap { listOf(it.topLeft, it.topRight, it.bottomLeft, it.bottomRight) }
            .distinct()

        val totalPlaquettes = gridWidth * gridHeight
        val severity = when {
            currentViolations.size >= totalPlaquettes / 2 -> SeverityLevel.CRITICAL
            currentViolations.size >= 5 -> SeverityLevel.HIGH
            currentViolations.size >= 2 -> SeverityLevel.MEDIUM
            else -> SeverityLevel.LOW
        }

        val event = SkimmingEvent(
            eventId = "SKIM_${UUID.randomUUID()}",
            detectedAt = now,
            violatedParityChecks = currentViolations,
            affectedSensors = positions,
            severity = severity,
            status = EventStatus.DETECTED
        )
        eventList.add(event)

        if (severity >= SeverityLevel.MEDIUM) {
            logger.log(
                DetectionLogger.Level.WARN,
                "Skimming detected: severity=${event.severity}, plaquettes=${currentViolations.size}, sensors=${positions.size}"
            )
        }
        _eventFlow.tryEmit(event)
    }

    private fun buildStatsSnapshot(): DetectorStatistics = DetectorStatistics(
        gridSize = "${gridWidth}x${gridHeight}",
        registeredSensors = sensorNodes.size,
        activeSensors = sensorNodes.values.count { it.isActive },
        activeViolatedPlaquettes = activeViolations.size,
        parityChecksPerformed = parityChecksPerformed,
        totalViolationsDetected = totalViolationsDetected,
        eventsGenerated = eventList.size,
        latestSeverity = eventList.lastOrNull()?.severity ?: SeverityLevel.LOW
    )

    fun getStatistics(): DetectorStatistics = _stats.value

    fun shutdown() {
        readingChannel.close()
        processingScope.cancel()
    }
}

// -----------------------------------------------------------------------------
// Simulation entry point (move to src/test/ as JUnit tests for Android builds)
// -----------------------------------------------------------------------------

fun main(): Unit = runBlocking {
    val stdoutLogger = DetectionLogger { level, msg -> println("[$level] $msg") }

    val detector = ToricCodeSkimmingDetector(
        gridWidth = 4,
        gridHeight = 4,
        logger = stdoutLogger
    )

    val eventJob = launch {
        detector.eventFlow.collect { event ->
            println("[Event] ${event.severity} - ${event.violatedParityChecks.size} plaquettes, ${event.affectedSensors.size} sensors")
        }
    }

    val macToSensor = mutableMapOf<String, String>()
    for (x in 0 until 4) {
        for (y in 0 until 4) {
            val idx = x * 4 + y
            val mac = "AA:BB:CC:DD:EE:%02X".format(idx)
            val sensorId = "S_${x}_${y}"
            macToSensor[mac] = sensorId
            detector.registerSensor(sensorId, GridPosition(x, y))
        }
    }

    val bleManager = BleDeviceManager(
        onReadingReceived = { reading -> detector.updateSensorReading(reading) },
        parentScope = this,
        transport = NoOpBleTransport(stdoutLogger),
        sensorMapping = macToSensor,
        logger = stdoutLogger
    )

    bleManager.startScan()
    for (i in 0 until 16) {
        val mac = "AA:BB:CC:DD:EE:%02X".format(i)
        bleManager.onDeviceFound(mac, "SkimSensor_$i", rssi = -45 - i)
        bleManager.onConnected(mac)
        bleManager.onSubscribed(mac)
    }

    // Test 1: Normal parity
    for (i in 0 until 16) {
        bleManager.simulateReading("AA:BB:CC:DD:EE:%02X".format(i), value = 1, battery = 90, rssi = -50)
    }
    delay(200)
    println("After Test 1: ${detector.getStatistics()}")

    // Test 2: Tampered readings
    for (mac in listOf("AA:BB:CC:DD:EE:00", "AA:BB:CC:DD:EE:02", "AA:BB:CC:DD:EE:04", "AA:BB:CC:DD:EE:06")) {
        bleManager.simulateReading(mac, value = 0, battery = 80, rssi = -75)
        delay(50)
    }
    delay(200)
    println("After Test 2: ${detector.getStatistics()}")

    // Test 3: Weak RSSI ignored
    bleManager.onDeviceFound("FF:FF:FF:FF:FF:FF", "WeakDevice", rssi = -95)

    // Test 4: Disconnect and clean shutdown (no 3s hang)
    bleManager.onDisconnected("AA:BB:CC:DD:EE:00")
    bleManager.shutdown()

    eventJob.cancel()
    detector.shutdown()
    println("Final stats: ${detector.getStatistics()}")
}
