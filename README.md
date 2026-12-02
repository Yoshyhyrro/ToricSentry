# ToricSentry

**ToricSentry** is an experimental Android application designed to detect hidden, malicious BLE (Bluetooth Low Energy) devices—such as card skimmers—by modeling the physical radio environment through the lens of quantum error correction (**Toric Code Model**).

Instead of relying solely on static blocklists, ToricSentry maps spatial and temporal anomalies across a 2D periodic sensor lattice. When local tampering or erratic radio behavior occurs, adjacent lattice plaquettes exhibit parity violations (**error syndromes**) that the detection engine captures mathematically.

## Core Features

- **Real-Time BLE Scanning (`RealBleScanner`)**: Actively monitors nearby BLE advertising packets via Android's `BluetoothLeScanner` (focusing strictly on 2.4 GHz BLE channels, independent of Classic Bluetooth or 13.56 MHz NFC).
- **Noise & Allowlist Filtering (`DeviceFilter`)**:
  - Supports a thread-safe **MAC address allowlist** for known trusted devices.
  - Provides **Bluetooth SIG Company Identifier (Vendor ID)** recognition for common consumer hardware (Apple, Microsoft, Google, Samsung, Sony, Bose, Square, etc.), while excluding DIY microcontroller vendors commonly used in custom beacons and allowing strict MAC-only mode against spoofed advertising IDs.
- **Topological Anomaly Detection (`core`)**:
  - **Standard Toric-Code Mode (`ToricCodeSkimmingDetector`)**: Evaluates $\mathbb{Z}_2$ XOR parity across 4-sensor plaquettes on a 4×4 periodic grid and tracks active syndrome violations.
  - **Q-Deformed Mode (`QToricDetector`)**: Uses complex phase/amplitude weighting over continuous inputs (RSSI deltas and CSI phase) to detect localized and multi-node deviations around a plaquette.

## Current Status & Roadmap

- **Current**:
  - Live hardware BLE scanning and filtering (`RealBleScanner` + `DeviceFilter`)
  - Standalone simulation demos for both Standard $\mathbb{Z}_2$ and Q-Deformed Toric detectors (`MainActivity`)
- **Planned**:
  - Streaming live RSSI / sensor telemetry directly into `QToricDetector` and `ToricCodeSkimmingDetector`
  - Syndrome decoding to localize the most probable tampered node(s)
  - Unit test suite for parity checks, Q-deformed syndrome math, and filter rules

## Project Structure

- `app/src/main/java/com/yoshyhyrro/toricsentry/MainActivity.kt`: Demo UI, log viewer, and Android runtime permission handling.
- `app/src/main/java/com/yoshyhyrro/toricsentry/sensor/RealBleScanner.kt`: Android `BluetoothLeScanner` wrapper that scans surrounding BLE devices and applies `DeviceFilter`.
- `app/src/main/java/com/yoshyhyrro/toricsentry/sensor/BleScanner.kt`: Virtual/GATT sensor stream manager and checksum validator used by the Toric simulation pipeline.
- `app/src/main/java/com/yoshyhyrro/toricsentry/filter/DeviceFilter.kt`: Thread-safe MAC allowlist and Bluetooth SIG Company ID filter.
- `app/src/main/java/com/yoshyhyrro/toricsentry/core/`: Mathematical Toric Code (`DetectorCore.kt`) and Q-Deformed (`QToricDetector`) detection engines.
- `app/src/main/AndroidManifest.xml`: BLE permissions (`BLUETOOTH_SCAN` with `neverForLocation` and `BLUETOOTH_CONNECT` for Android 12+, legacy Bluetooth & Fine Location for Android 11 and lower).

## Build Instructions (Android 14 / API 34+)

1. Ensure Android SDK Platform 34 and Build-Tools are installed.
2. Configure your Android SDK path in `local.properties` (if not set via `ANDROID_HOME`):
   ```properties
   sdk.dir=C:\\Users\\<your-user>\\AppData\\Local\\Android\\Sdk
   ```
3. Build the project with Gradle:
   - Windows (PowerShell):
     ```powershell
     .\gradlew.bat clean assembleDebug
     ```
   - macOS / Linux:
     ```bash
     ./gradlew clean assembleDebug
     ```
4. Install the debug APK to a connected device:
   ```bash
   adb install app/build/outputs/apk/debug/app-debug.apk
   ```

## UI Operations

- **BLE Scan Start / Stop**: Runs live hardware BLE scanning via `RealBleScanner`, classifying nearby devices with `DeviceFilter` and streaming results to the on-screen log.
- **Run Standard Toric Test**: Executes the 4×4 $\mathbb{Z}_2$ Toric Code simulation (`runDetectorDemo`), testing normal parity, tampered sensor flips, RSSI threshold filtering, and disconnect handling.
- **Run Q-Deformed Toric Test**: Executes the complex-phase Q-Deformed Toric simulation (`runQDeformedDetectorDemo`), comparing baseline equilibrium against a simulated physical skimmer anomaly.

*Note: Any root-level legacy `.kt` prototype file remains in the repository as an early algorithm reference.*

## Disclaimer

ToricSentry is an experimental research prototype for educational and defensive security exploration. Do not rely on it as a sole production anti-skimming control.
