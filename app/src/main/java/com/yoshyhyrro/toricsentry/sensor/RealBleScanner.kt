package com.yoshyhyrro.toricsentry.sensor

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.yoshyhyrro.toricsentry.filter.DeviceFilter
import java.util.concurrent.ConcurrentHashMap

class RealBleScanner(
    context: Context,
    private val filter: DeviceFilter,
    private val onResult: (line: String) -> Unit = {},
    private val reportThrottleMs: Long = 2_000L
) {
    companion object {
        const val TAG = "ToricSentry.BLE"
    }

    private val appContext: Context = context.applicationContext
    private val bluetoothManager: BluetoothManager? =
        appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val isDebuggable: Boolean =
        (appContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    private val lastReportedAtMs = ConcurrentHashMap<String, Long>()

    @Volatile
    private var isScanning = false

    private val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            handleScanResult(result)
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            results.forEach { handleScanResult(it) }
        }

        override fun onScanFailed(errorCode: Int) {
            isScanning = false
            val msg = "BLE scan failed: errorCode=$errorCode"
            logError(msg)
            onResult("[ERROR] $msg")
        }
    }

    fun startScan(): Boolean {
        if (isScanning) {
            return true
        }
        if (!hasScanPermission()) {
            val msg = "Missing Bluetooth scan permission"
            logError(msg)
            onResult("[ERROR] $msg")
            return false
        }

        val scanner = currentScanner()
        if (scanner == null) {
            val msg = "BluetoothLeScanner unavailable (Bluetooth OFF?)"
            logError(msg)
            onResult("[ERROR] $msg")
            return false
        }

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        return try {
            startLeScan(scanner, settings)
            lastReportedAtMs.clear()
            isScanning = true
            logInfo("Real BLE scan started")
            onResult("[BLE] Scan started - watching for nearby devices...")
            true
        } catch (e: SecurityException) {
            isScanning = false
            val msg = "SecurityException while starting BLE scan"
            logError(msg, e)
            onResult("[ERROR] $msg")
            false
        }
    }

    fun stopScan() {
        if (!isScanning) {
            return
        }
        isScanning = false
        lastReportedAtMs.clear()

        if (!hasScanPermission()) {
            logError("Skipping stopScan: missing Bluetooth scan permission")
            return
        }

        val scanner = currentScanner() ?: return
        try {
            stopLeScan(scanner)
            logInfo("Real BLE scan stopped")
            onResult("[BLE] Scan stopped")
        } catch (e: SecurityException) {
            logError("SecurityException while stopping BLE scan", e)
        }
    }

    private fun handleScanResult(result: ScanResult) {
        val mac = result.device.address ?: return
        val now = System.currentTimeMillis()
        if (reportThrottleMs > 0L) {
            val prev = lastReportedAtMs[mac]
            if (prev != null && (now - prev) < reportThrottleMs) {
                return
            }
            lastReportedAtMs[mac] = now
        }

        val name = resolveDeviceName(result)
        val rssi = result.rssi
        val vendorIds = extractVendorIds(result)
        val primaryVendorId = vendorIds.firstOrNull()

        val ignored = if (vendorIds.isEmpty()) {
            filter.shouldIgnore(mac, null)
        } else {
            vendorIds.any { filter.shouldIgnore(mac, it) }
        }

        val status = if (ignored) "TRUSTED/IGNORED" else "*** SUSPICIOUS ***"
        val vendorStr = primaryVendorId?.let { "0x%04X".format(it) } ?: "none"

        val line = "[$status] $name | MAC=$mac | RSSI=$rssi dBm | Vendor=$vendorStr"
        logInfo(line)
        onResult(line)
    }

    private fun extractVendorIds(result: ScanResult): List<Int> {
        val msd = result.scanRecord?.manufacturerSpecificData ?: return emptyList()
        if (msd.size() == 0) return emptyList()
        return buildList(msd.size()) {
            for (i in 0 until msd.size()) {
                add(msd.keyAt(i))
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun resolveDeviceName(result: ScanResult): String {
        val recordName = result.scanRecord?.deviceName?.takeIf { it.isNotBlank() }
        if (recordName != null) return recordName

        if (!hasConnectPermission()) return "(unknown)"
        return try {
            result.device.name?.takeIf { it.isNotBlank() } ?: "(unknown)"
        } catch (_: SecurityException) {
            "(unknown)"
        }
    }

    @SuppressLint("MissingPermission")
    private fun startLeScan(scanner: BluetoothLeScanner, settings: ScanSettings) {
        scanner.startScan(null, settings, callback)
    }

    @SuppressLint("MissingPermission")
    private fun stopLeScan(scanner: BluetoothLeScanner) {
        scanner.stopScan(callback)
    }

    private fun currentScanner(): BluetoothLeScanner? {
        val adapter = bluetoothManager?.adapter ?: return null
        if (!adapter.isEnabled) return null
        return adapter.bluetoothLeScanner
    }

    private fun hasScanPermission(): Boolean {
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Manifest.permission.BLUETOOTH_SCAN
        } else {
            Manifest.permission.ACCESS_FINE_LOCATION
        }
        return ContextCompat.checkSelfPermission(appContext, permission) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun hasConnectPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.BLUETOOTH_CONNECT
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun logInfo(message: String) {
        if (isDebuggable) {
            Log.i(TAG, message)
        }
    }

    private fun logError(message: String, throwable: Throwable? = null) {
        if (isDebuggable) {
            Log.e(TAG, message, throwable)
        }
    }
}
