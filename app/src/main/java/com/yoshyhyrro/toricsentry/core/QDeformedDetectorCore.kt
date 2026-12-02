package com.yoshyhyrro.toricsentry.core

import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

data class Complex(val re: Double, val im: Double) {
    operator fun plus(other: Complex) = Complex(re + other.re, im + other.im)

    operator fun times(other: Complex) = Complex(
        re * other.re - im * other.im,
        re * other.im + im * other.re
    )

    fun abs() = sqrt(re * re + im * im)

    fun angle() = atan2(im, re)

    companion object {
        fun fromPolar(r: Double, theta: Double) = Complex(r * cos(theta), r * sin(theta))

        val ONE = Complex(1.0, 0.0)
        val ZERO = Complex(0.0, 0.0)
    }
}

class QPauliOperator(private val q: Complex) {
    fun measureZ(rssiDelta: Double): Complex {
        val theta = rssiDelta * PI / 20.0
        return Complex.fromPolar(1.0, theta)
    }

    fun measureX(phaseDelta: Double): Complex {
        return Complex.fromPolar(1.0, phaseDelta)
    }

    fun measureTwisted(rssiDelta: Double, phaseDelta: Double, cornerIndex: Int): Complex {
        val baseAngle = (rssiDelta * PI / 20.0) + phaseDelta
        val weight = 1.0 + cornerIndex * q.angle()
        return Complex.fromPolar(q.abs(), baseAngle * weight)
    }
}

data class HybridReading(
    val sensorId: String,
    val rssi: Double,
    val csiPhase: Double,
    val timestamp: Long = System.currentTimeMillis()
)

data class QParityCheck(
    val pos: Pair<Int, Int>,
    val syndrome: Complex,
    val deviation: Double,
    val isViolated: Boolean
)

class QToricDetector(
    private val width: Int,
    private val height: Int,
    private val qFactor: Complex = Complex.fromPolar(1.0, PI / 18.0),
    private val baselineRssi: Double = -50.0,
    private val violationThreshold: Double = 0.5,
    private val logger: (String) -> Unit = {}
) {
    private val gridLock = Any()
    private val grid = Array(width) { Array<HybridReading?>(height) { null } }
    private val sensorMap = ConcurrentHashMap<String, Pair<Int, Int>>()
    private val op = QPauliOperator(qFactor)

    fun register(id: String, x: Int, y: Int) {
        require(x in 0 until width && y in 0 until height) {
            "Coordinates out of bounds: ($x, $y)"
        }
        sensorMap[id] = x to y
    }

    fun update(reading: HybridReading) {
        val position = sensorMap[reading.sensorId] ?: return
        synchronized(gridLock) {
            grid[position.first][position.second] = reading
            evaluateSurroundingPlaquettes(position.first, position.second)
        }
    }

    private fun evaluateSurroundingPlaquettes(px: Int, py: Int) {
        for (dx in 0..1) {
            for (dy in 0..1) {
                val ox = (px - dx + width) % width
                val oy = (py - dy + height) % height
                evaluatePlaquette(ox, oy)
            }
        }
    }

    private fun evaluatePlaquette(x: Int, y: Int) {
        val nodes = listOf(
            x to y,
            (x + 1) % width to y,
            x to (y + 1) % height,
            (x + 1) % width to (y + 1) % height
        ).map { grid[it.first][it.second] }

        if (nodes.any { it == null }) {
            return
        }

        var totalSyndrome = Complex.ONE
        nodes.forEachIndexed { index, reading ->
            val sample = requireNotNull(reading)
            val twistedNode = op.measureTwisted(
                rssiDelta = sample.rssi - baselineRssi,
                phaseDelta = sample.csiPhase,
                cornerIndex = index
            )
            totalSyndrome *= twistedNode
        }

        val deviation = sqrt((totalSyndrome.re - 1.0).pow(2) + totalSyndrome.im.pow(2))
        val check = QParityCheck(
            pos = x to y,
            syndrome = totalSyndrome,
            deviation = deviation,
            isViolated = deviation > violationThreshold
        )

        if (check.isViolated) {
            val devText = String.format(Locale.US, "%.3f", check.deviation)
            val degText = String.format(Locale.US, "%.2f", check.syndrome.angle() * 180.0 / PI)
            logger("[Q-Anomaly] Plaquette(${check.pos.first}, ${check.pos.second}) deviation=$devText phase=${degText}deg")
        }
    }

    fun simulateSkimmer(x: Int, y: Int) {
        logger("[Simulation] Physical skimmer at ($x, $y)")
        val ids = listOf(
            "S_${x}_${y}",
            "S_${(x + 1) % width}_${y}",
            "S_${x}_${(y + 1) % height}",
            "S_${(x + 1) % width}_${(y + 1) % height}"
        )

        ids.forEach { id ->
            update(HybridReading(id, -75.0, PI / 4))
        }
    }
}

suspend fun runQDeformedDetectorDemo(log: (String) -> Unit) {
    val detector = QToricDetector(4, 4, logger = log)

    for (x in 0..3) {
        for (y in 0..3) {
            detector.register("S_${x}_${y}", x, y)
        }
    }

    log("Q-Deformed Toric Code Detector initialized")
    log("Test 1: baseline state")

    for (x in 0..3) {
        for (y in 0..3) {
            detector.update(HybridReading("S_${x}_${y}", -50.0, 0.0))
        }
    }

    log("Test 2: skimmer simulation")
    detector.simulateSkimmer(1, 1)
    log("Q-Deformed detector completed")
}
