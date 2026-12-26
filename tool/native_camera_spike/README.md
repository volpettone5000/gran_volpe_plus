# Gran Volpe Plus — Native Camera Spike (Missione 010.4.8)

Standalone Android benchmark app, isolated from Flutter. Application ID: `it.granvolpe.nativecameraspike`; display name: `Gran Volpe — Native Spike`.

## Architecture

CameraX `Preview` and `ImageAnalysis` use the rear camera and `YUV_420_888`, with `STRATEGY_KEEP_ONLY_LATEST`. The analyzer uses a single-thread executor and closes each `ImageProxy` immediately after any required YUV copy; ring insertion and JPEG work happen after the proxy has closed. The ring has byte and duration caps, recycles buffers, and leases selected frames so queued JPEG work cannot observe reused bytes. JPEG selection runs before submission to a separate bounded worker queue; each five-request stress batch selects all frames before encoding and encodes a repeated frame only once. The Y plane copy uses bulk row reads where pixel stride permits; chroma keeps the stride-aware VU path. No image travels through Flutter and there is no video recording. Both use `ResolutionSelector` with a 16:9 aspect-ratio strategy for 16:9 requests and a closest-higher-then-lower resolution strategy. Preview and ImageAnalysis output sizes and fallbacks are reported separately. FPS offers Auto and fixed 15/20/24/30 targets; fixed 60 is offered only for an advertised `[60,60]` range. Exact fixed AE ranges win over containing ranges. A Camera2 capture callback reports the AE range in `CaptureResult` when supplied. The app attempts to correlate `CaptureResult.SENSOR_TIMESTAMP` and frame number with analyzer timestamps in either callback order. Correlation and observed frame-number holes are diagnostic evidence, not proof that every sensor frame produced an ImageAnalysis image.

`STRATEGY_KEEP_ONLY_LATEST` intentionally favors recent frames and bounded latency under load. `STRATEGY_BLOCK_PRODUCER` can retain queued images and block the camera producer when analysis falls behind, which risks stalling Preview and increasing latency. The spike keeps KEEP_ONLY_LATEST for the timing comparison; it does not switch strategies dynamically during a run.

Modes A–E retain their prior benchmark, luminance, ring and JPEG behaviors. Mode F samples the Y plane directly on a fixed spatial grid, compares it with an adaptive background and merges changed cells into connected regions. A global brightness-change test adapts the background quickly and suppresses that frame. Regions are associated to at most 32 tracks using predicted centroid, smoothed velocity and bounding-box overlap, with a wider spatial gate for brief missing observations. A stable-side hysteresis around the line prevents edge jitter from repeatedly crossing; the same persistent track can report a later real reverse crossing after changing sides again. There is no global event cooldown. Track IDs and short-gap reassociation status are stored with event evidence. The displayed rectangle is draggable and resizable; the configured preview zone is mapped back to image coordinates with the same fill-center crop and rotation used by PreviewView. Horizontal and vertical virtual lines support both directions or a selected direction. Crossing time is interpolated between the original timestamps of the two source frames. Larger connected regions and simultaneous regions are marked ambiguous rather than labelled as people.

Mode F always places color NV21 in the bounded ring while the detector reads Y directly. Candidate events protect pre-event frames with ring leases immediately, then schedule post-event offsets on a separate scheduler. JPEG conversion and private-file writes use a single worker and a 30-task admission limit; queued work is prioritized by center offset, then distance from the center. Requests share a cached encoding when they select the same frame; saturated admission/worker queues and unavailable frames increment visible missing-image counts. Event metadata and photos use only `filesDir/motion-events`; the default configurable storage ceiling is 512 MiB and the operator can explicitly clear the local trial history. No database or network is used. The history includes thumbnails, image navigation, pinch zoom and preceding/following photo comparison.

The expandable Camera2 report lists each accessible rear camera's hardware level, YUV output sizes and minimum frame durations, AE FPS ranges, high-speed video configurations and timestamp source. These are declared capabilities. The report separately labels ImageAnalysis-compatible YUV sizes and the current Preview/ImageAnalysis/AE values observed in the spike. The report can be copied. It does not reconfigure the working 30 FPS stream to probe high-speed modes.

`SpikeCore.kt` and `MotionCore.kt` hold portable statistics, bounded-ring and lease, YUV-layout, motion-detector, coordinate-mapping and photo-planning primitives. JVM tests use synthetic luminance frames for calibration, crossings, direction, grouping, global illumination, duplicate prevention, rotation/crop mapping and photo-queue limits. The activity exposes preview, resolution/FPS/mode/buffer controls, live diagnostics, JPEG preview, stress simulation, event history and clipboard export.

## Timestamp meaning and limits

`ImageProxy.imageInfo.timestamp` is recorded in nanoseconds as supplied by CameraX. `SENSOR_INFO_TIMESTAMP_SOURCE` is read from Camera2 characteristics. `REALTIME` means the sensor timestamp uses the elapsed-realtime/boottime basis, allowing comparisons with `SystemClock.elapsedRealtimeNanos()`; it is still not UTC. For `UNKNOWN`/other sources, analyzer entry is recorded separately on elapsed realtime. Requests are mapped into the sensor domain using the most recent analyzer-entry minus sensor offset, so the result is an estimate and sensor-to-analyzer latency is not reported as physical latency for incomparable clocks. The UI shows the clock source. Original sensor intervals and callback-entry intervals are summarized separately, in milliseconds with three decimals. Callback FPS and elapsed duration use two decimals. Manual extraction reports its configured offset, estimated offset, target delta from the latest buffered frame, and selected-frame error separately. JPEG details split queue wait, selection, YUV copy, conversion, compression, writing and end-to-end request time. The last 20 sensor gaps over 100 ms include relative time, mode, preceding copy/proxy hold, JPEG worker state, queue depth and measured ring-lock wait. The report also includes gap count per minute and received/completed/processed counters. Memory distinguishes Java/Kotlin heap, native heap PSS and whole-process PSS.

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
$env:ANDROID_USER_HOME = "$env:USERPROFILE\.android"
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
.\tool\native_camera_spike\gradlew.bat -p tool\native_camera_spike :app:testDebugUnitTest :app:assembleRelease
if (-not (Test-Path dist\native-camera-spike-v1.apk)) { Copy-Item dist\native-camera-spike.apk dist\native-camera-spike-v1.apk }
Copy-Item tool\native_camera_spike\app\build\outputs\apk\release\app-release.apk dist\native-camera-spike.apk -Force
$apksigner = Get-ChildItem "$env:LOCALAPPDATA\Android\Sdk\build-tools" -Filter apksigner.bat -Recurse | Sort-Object FullName -Descending | Select-Object -First 1 -ExpandProperty FullName
& $apksigner verify dist\native-camera-spike.apk
```

Install and launch (replace `SERIAL` when more than one device is connected):

```powershell
$adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
& $adb devices -l
& $adb -s SERIAL install -r dist\native-camera-spike.apk
& $adb -s SERIAL shell monkey -p it.granvolpe.nativecameraspike 1
```

The release is optimized as versionCode 5 / versionName `1.4-spike` and signed with the same Android user key as earlier spike releases at `%USERPROFILE%\.android\debug.keystore`; `ANDROID_USER_HOME` must point to `%USERPROFILE%\.android` on every future build. The keystore stays outside the repository, and Gradle `clean` does not delete it. Keep a protected backup outside Git. Verify the APK certificate against the distributed 1.3 APK before replacement. Do not replace the keystore or regenerate it, or in-place updates will fail. No build/install step uninstalls an app. This is not a Play Store signing setup. The application ID remains separate from the Flutter app.

## Physical comparison procedure

1. Use the same lighting, camera orientation, device power mode and scene for Flutter 010.4.6 and this app. Keep devices cool and note OS/build/camera firmware.
2. Run each resolution/mode/FPS target independently for at least 10 minutes; record actual resolution, advertised FPS ranges and actual FPS. Do not count requested targets as achieved results.
3. Compare sensor timestamp intervals (mean/min/max/P50/P95/P99), callback intervals, stalls over 50/100/150/250 ms, application drops, process and ring memory, ring coverage and extraction timing. Retain the clipboard report from each run.
4. Repeat D with color buffer and offsets 0/100/250/500/1000 ms, then run E several times with the five requested instants. Check JPEG orientation and visible continuity of the stream. Record uncovered requests and reused frame IDs.
5. Report results per device. Do not claim experimental goals met without these physical runs.

For Mode F, mount the device rigidly, frame a clear crossing lane, adjust the zone and line on the preview, then wait for the green ready state after background calibration. Start detection, walk through each configured direction, pause before the line, and repeat with two separated walkers and a close group. Review candidate/confirmed/ambiguous counts, frame timestamps and image offsets. Repeat with detailed diagnostics off and on. Check actual output sizes and AE range in the copied hardware report. Treat all crossings as experimental estimates and inspect missed-image counters and storage usage; do not use these results as official race times.

## Known spike limits

No device was connected for this implementation, so hardware FPS, detector timing under field load, thermals, camera-specific ranges, event recall, false-positive rate, frame timestamp integrity and long-run stability remain unverified. The detector is a lightweight luminance heuristic; shadows, auto-exposure, camera vibration and overlapping subjects can still produce missed or ambiguous events. Regions are not people, and interpolated crossings are not official or certain. The test target validates synthetic cases, not real runners. Color YUV-to-NV21/JPEG is a CPU path; post-event photos depend on the stream remaining active through the selected future offsets. Queue/storage limits explicitly mark missing requests, but abrupt process termination can interrupt work that has not yet been persisted.

## Mission 010.4.8.1 consolidation

The prior field summary reported 26/30 photos and a missing center frame but did not retain per-offset timestamps, queue state or failure reason. Code inspection shows that the old event loop requested -300 ms and -150 ms before 0 ms; it acquired ring leases before JPEG encoding, but a bounded admission/JPEG queue rejection or an unavailable/out-of-tolerance ring frame could still lose the center. The aggregate field report cannot distinguish those causes after the fact. The new per-request history records requested and selected sensor timestamps, effective offset, signed selection error, status and reason. Offset 0 is leased and submitted first. Other already-available offsets are leased next; positive offsets wait asynchronously. No analyzer wait is added.

The documented nearest-frame tolerance is ±60 ms. If no buffered frame is within that distance, the request fails and records whether the buffer was overwritten, the request was before/after coverage, a temporal gap occurred, or selection exceeded tolerance. The event keeps its original interpolated sensor timestamp. Offset signs use `effective=(frameTimestamp-eventTimestamp)/1,000,000` and `error=effective-requested`; positive values mean after the event. Failure states include previous/future frame unavailable, timeout, temporal gap, outside tolerance, buffer overwrite, queue full, encoding error, persistence error and acquisition stop. These logs are stored with each event in private app storage.

Selectable photo profiles are STANDARD (-300/-150/0/+150/+300 ms), RAPIDO (-200/-100/0/+100/+200 ms) and SPRINT (-100/-50/0/+50/+100 ms); STANDARD is the default. Requests for the same selected frame share one JPEG encoding and each request reports whether it reused that JPEG. The history opens on the available offset closest to zero and includes an overlay toggle. The overlay is drawn over, not into, the JPEG and uses the selected frame's ROI, line, regions/track IDs and crossing marker mapped through that frame's rotation and preview crop.

The former ambiguity rule marked any frame with multiple components or more than 22% active bounding area as ambiguous. That rule conflated a fragmented person silhouette with a group. The consolidated heuristic labels a coherent track with at least two observations and up to four components as a single pass, a very broad connected region as a possible group, and weak/many-fragment evidence as uncertain; each classification includes its rationale. These are experimental visual heuristics, not people recognition. Spatial tracks are classified independently; no cooldown is used. Physical accuracy and group discrimination still require a new field trial.

The detector-analysis percentiles refresh once per second in the compact operator panel so the active view can show measured values instead of `n/d`; the analyzer still records each measured frame duration. Final summaries include effective FPS, single/group/uncertain events, center-photo success and total photo success. The tests cover classifier cases, both offset signs, central-frame priority/fallback, overwritten/gapped buffers, leases during delayed work and rotated overlay mapping. They do not validate field recall, false positives, lighting robustness or throughput on the Redmi.

## Mission 010.4.8.2 findings and changes

Code inspection confirms that the former tracker selected an unmatched region by raw centroid distance with a fixed normalized gate, did not predict motion or compare box overlap, and discarded a track after more than eight missing frames. Once discarded, the same person could receive a new track ID and cross the line a second time. This is a demonstrated weakness that can explain duplicate events after fragmentation or occlusion; the physical log alone does not prove that it caused events 6/7 or 9/10. The tracker now predicts from smoothed velocity, scores box overlap and distance, reconnects short gaps, and requires a stable change of side outside a spatial hysteresis band. A retained track can report a later return crossing. There is no global time cooldown. Component fragmentation, a particular background-adaptation effect, or a sensor/analyzer/preview/JPEG coordinate error as the cause of the two reported pairs remain unproven without the original frames. Mapping code applies CameraX rotation and PreviewView fill-center crop to the ROI and overlay, but source inspection cannot verify the phone's physical alignment.

The classifier's code marks a connected region spanning at least 28% of the ROI as a possible group. This can explain broad single-person silhouettes being overclassified, but the field summary has no saved per-event region dimensions to confirm which events met that threshold. One to four components on a persistent coherent track are treated as compatible fragments of one passage; other weak or highly fragmented evidence is uncertain. Regions remain motion regions, not identified people.

JPEG work now has a single worker, a 30-task admission cap, and center-first then nearest-offset queue ordering. Accessory work is capped at 24 admitted tasks, leaving six admission slots for central requests even when accessory work is saturated. The analyzer uses nonblocking admission. Each selected frame is held through a lease until the task exits, shared frame references are counted once for protected-memory diagnostics, and one encoded JPEG is reused for requests selecting the same frame. The report exposes queue capacity/high-water, center/accessory admission failures, center/accessory image failures, mean/max queue wait, JPEG reuse and protected-frame bytes. The physical `QUEUE_FULL` observations are consistent with the previous two-entry FIFO worker queue and 30-request lease gate: several event batches could reserve leases while the actual queue filled before all jobs were submitted. The recorded field summary does not contain queue-depth traces, so this is a code-supported likely mechanism rather than a proven per-request cause.

The profile selector is labeled `PROFILO FOTOGRAFICO`, presents all three offset lists, and defaults to STANDARD. A quick profile control and overlay toggle remain above the scrollable controls while Mode F is active, so both are reachable on short portrait screens. Profile offsets are displayed separately from manual extraction offset controls. The event stores the chosen profile name and preserves older history records with STANDARD as the fallback. History rows show event-to-event delta and direction, and event detail includes profile, classification evidence, trace IDs, reassociations and all five offset statuses, including failed requests. The overlay toggle is explicitly labeled and the live/photo overlays label trace IDs and states. Synthetic tests validate both crossing directions, fast and slow motion, a brief occlusion, later reverse crossing and center-reserved JPEG queue admission; these are synthetic regressions and do not reproduce the Redmi run. The physical test remains outstanding.
