# Gran Volpe Plus — Native Camera Spike (Missione 010.4.7)

Standalone Android benchmark app, isolated from Flutter. Application ID: `it.granvolpe.nativecameraspike`; display name: `Gran Volpe — Native Spike`.

## Architecture

CameraX `Preview` and `ImageAnalysis` use the rear camera and `YUV_420_888`, with `STRATEGY_KEEP_ONLY_LATEST`. A dedicated single-thread camera executor always closes each `ImageProxy` in `finally`. A second worker serializes selection and JPEG work with a queue capped at eight requests. No image travels through Flutter and there is no video recording. Camera2 interop requests an AE range only when the back camera advertises a range whose upper value matches the selected target; otherwise CameraX stays on automatic FPS. Requested FPS, advertised ranges and delivered analysis resolution are shown independently.

Mode A only counts callbacks and timestamps. B samples the central Y plane at configurable ROI percentage. C copies compact Y or NV21 into a bounded ring. D and E copy color NV21 for JPEG extraction. Y/U/V row and pixel strides are honored without materializing three source-plane byte arrays. The ring reuses buffers and evicts oldest entries against both time and byte limits. It never retains an `ImageProxy`. Selection, ring snapshot copy, conversion, JPEG compression, orientation correction and file writing run on the extraction worker while CameraX remains bound.

`SpikeCore.kt` holds portable statistics, bounded-ring, pause-clock, YUV-layout and request-timing primitives. JVM tests cover these units. The activity exposes preview, resolution/FPS/mode/buffer controls, live diagnostics, JPEG preview, group simulation and clipboard export.

## Timestamp meaning and limits

`ImageProxy.imageInfo.timestamp` is recorded in nanoseconds as supplied by CameraX. `SENSOR_INFO_TIMESTAMP_SOURCE` is read from Camera2 characteristics. `REALTIME` means the sensor timestamp uses the elapsed-realtime/boottime basis, allowing comparisons with `SystemClock.elapsedRealtimeNanos()`; it is still not UTC. For `UNKNOWN`/other sources, analyzer entry is recorded separately on elapsed realtime. Requests are mapped into the sensor domain using the most recent analyzer-entry minus sensor offset, so the result is an estimate and sensor-to-analyzer latency is not reported as physical latency for incomparable clocks. The UI shows the clock source. Original sensor intervals and callback-entry intervals are summarized separately.

For race timing, a future synchronization layer should estimate a mapping from each device's monotonic clock to the race time reference using repeated hardware timestamped synchronization exchanges, track drift and uncertainty, and preserve the original sensor timestamp plus mapping version. Do not label sensor time as UTC or synchronize devices in this spike.

## Dependencies

- Gradle wrapper 9.5.0
- Android Gradle Plugin 9.3.1 (built-in Kotlin support)
- Android SDK compile 36, minimum 23, target 35
- CameraX `camera-camera2`, `camera-lifecycle`, `camera-view`: 1.6.2
- AndroidX Core KTX 1.17.0; Activity KTX 1.11.0
- JUnit 4.13.2

## Build and tests

From repository root in PowerShell with JDK 17:

```powershell
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-17.0.2'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
.\tool\native_camera_spike\gradlew.bat -p tool\native_camera_spike :app:testDebugUnitTest :app:assembleRelease
Copy-Item tool\native_camera_spike\app\build\outputs\apk\release\app-release.apk dist\native-camera-spike.apk -Force
```

Install and launch (replace `SERIAL` when more than one device is connected):

```powershell
$adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
& $adb devices -l
& $adb -s SERIAL install -r dist\native-camera-spike.apk
& $adb -s SERIAL shell monkey -p it.granvolpe.nativecameraspike 1
```

The release is optimized and signed with the local debug certificate for lab installation. It is not a Play Store signing setup. A different application ID allows it to be installed alongside the Flutter app and prior Flutter spike.

## Physical comparison procedure

1. Use the same lighting, camera orientation, device power mode and scene for Flutter 010.4.6 and this app. Keep devices cool and note OS/build/camera firmware.
2. Run each resolution/mode/FPS target independently for at least 10 minutes; record actual resolution, advertised FPS ranges and actual FPS. Do not count requested targets as achieved results.
3. Compare sensor timestamp intervals (mean/min/max/P50/P95/P99), callback intervals, stalls over 50/100/150/250 ms, application drops, process and ring memory, ring coverage and extraction timing. Retain the clipboard report from each run.
4. Repeat D with color buffer and offsets 0/100/250/500/1000 ms, then run E several times with the five requested instants. Check JPEG orientation and visible continuity of the stream. Record uncovered requests and reused frame IDs.
5. Report results per device. Do not claim experimental goals met without these physical runs.

## Known spike limits

No device is connected during repository builds, so hardware FPS, thermals, camera-specific range behavior, sensor timestamp integrity and ten-minute stability remain unverified. YUV-to-NV21/JPEG is a CPU baseline; JPEG output is a derived image, not sensor-native JPEG. Estimated lost frames are intentionally not inferred from a single timestamp gap because source behavior varies. Lifecycle stops freeze the elapsed active run and reset interval anchors; the app does not yet present separate per-segment history.
