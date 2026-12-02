package com.yoshyhyrro.toricsentry

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.yoshyhyrro.toricsentry.core.runDetectorDemo
import com.yoshyhyrro.toricsentry.core.runQDeformedDetectorDemo
import com.yoshyhyrro.toricsentry.filter.DeviceFilter
import com.yoshyhyrro.toricsentry.sensor.RealBleScanner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Collections

class MainActivity : AppCompatActivity() {

    companion object {
        private const val MAX_LOG_LINES = 300
    }

    private lateinit var runButton: Button
    private lateinit var runQDeformedButton: Button
    private lateinit var scanButton: Button
    private lateinit var logText: TextView

    private val logLines = ArrayDeque<String>(MAX_LOG_LINES)
    private var realScanner: RealBleScanner? = null
    private var isScanning = false

    private val requestPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
            val allGranted = grants.isNotEmpty() && grants.values.all { it }
            if (allGranted) {
                startRealScan()
            } else {
                updateScanButton(scanning = false)
                appendLog("Bluetooth permission denied. Unable to start scan.")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        runButton = findViewById(R.id.runDemoButton)
        runQDeformedButton = findViewById(R.id.runQDeformedDemoButton)
        scanButton = findViewById(R.id.scanRealBleButton)
        logText = findViewById(R.id.logText)

        updateScanButton(scanning = false)

        runButton.setOnClickListener {
            runDemo(
                primaryButton = runButton,
                secondaryButton = runQDeformedButton,
                startMessage = "Running detector demo..."
            ) { logs -> runDetectorDemo { line -> logs.add(line) } }
        }

        runQDeformedButton.setOnClickListener {
            runDemo(
                primaryButton = runQDeformedButton,
                secondaryButton = runButton,
                startMessage = "Running Q-Deformed detector demo..."
            ) { logs -> runQDeformedDetectorDemo { line -> logs.add(line) } }
        }

        scanButton.setOnClickListener {
            if (isScanning) {
                stopRealScan()
            } else {
                checkAndRequestBluetoothPermissions()
            }
        }

        realScanner = RealBleScanner(
            context = this,
            filter = DeviceFilter(),
            onResult = { line -> appendLog(line) }
        )
    }

    override fun onStop() {
        super.onStop()
        if (isScanning) {
            stopRealScan()
        }
    }

    override fun onDestroy() {
        realScanner?.stopScan()
        realScanner = null
        super.onDestroy()
    }

    private fun checkAndRequestBluetoothPermissions() {
        val needed = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (!hasPermission(Manifest.permission.BLUETOOTH_SCAN)) {
                    add(Manifest.permission.BLUETOOTH_SCAN)
                }
                if (!hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) {
                    add(Manifest.permission.BLUETOOTH_CONNECT)
                }
            } else {
                if (!hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)) {
                    add(Manifest.permission.ACCESS_FINE_LOCATION)
                }
            }
        }

        if (needed.isEmpty()) {
            startRealScan()
        } else {
            requestPermissions.launch(needed.toTypedArray())
        }
    }

    private fun startRealScan() {
        isScanning = true
        updateScanButton(scanning = true)
        resetLog("BLE scanning...")
        realScanner?.startScan()
    }

    private fun stopRealScan() {
        isScanning = false
        updateScanButton(scanning = false)
        realScanner?.stopScan()
    }

    private fun updateScanButton(scanning: Boolean) {
        if (scanning) {
            scanButton.text = "Stop BLE Scan"
            scanButton.backgroundTintList = getColorStateList(android.R.color.holo_red_dark)
        } else {
            scanButton.text = "Start BLE Scan"
            scanButton.backgroundTintList = getColorStateList(android.R.color.holo_green_dark)
        }
    }

    private fun resetLog(initialLine: String) {
        if (isFinishing || isDestroyed) return
        logLines.clear()
        logLines.addLast(initialLine)
        logText.text = initialLine
    }

    private fun appendLog(line: String) {
        if (isFinishing || isDestroyed) return
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            if (logLines.size >= MAX_LOG_LINES) {
                logLines.removeFirst()
            }
            logLines.addLast(line)
            logText.text = logLines.joinToString(separator = "\n")
        }
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun runDemo(
        primaryButton: Button,
        secondaryButton: Button,
        startMessage: String,
        block: suspend (MutableList<String>) -> Unit
    ) {
        if (isScanning) {
            stopRealScan()
        }

        primaryButton.isEnabled = false
        secondaryButton.isEnabled = false
        resetLog(startMessage)

        lifecycleScope.launch(Dispatchers.Default) {
            val logs = Collections.synchronizedList(mutableListOf<String>())
            block(logs)
            val combined = synchronized(logs) { logs.joinToString(separator = "\n") }

            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                logLines.clear()
                combined.lines().takeLast(MAX_LOG_LINES).forEach { logLines.addLast(it) }
                logText.text = logLines.joinToString(separator = "\n")
                primaryButton.isEnabled = true
                secondaryButton.isEnabled = true
            }
        }
    }
}
