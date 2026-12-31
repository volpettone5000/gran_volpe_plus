# Gran Volpe Plus â€” Native Camera Spike (Missione 010.4.8)

Standalone Android benchmark app, isolated from Flutter. Application ID: `it.granvolpe.nativecameraspike`; display name: `Gran Volpe â€” Native Spike`.

## Architecture

CameraX `Preview` and `ImageAnalysis` use the rear camera and `YUV_420_888`, with `STRATEGY_KEEP_ONLY_LATEST`. The analyzer uses a single-thread executor and closes each `ImageProxy` immediately after any required YUV copy; ring insertion and JPEG work happen after the proxy has closed. The ring has byte and duration caps, recycles buffers, and leases selected frames so queued JPEG work cannot observe reused bytes. JPEG selection runs before submission to a separate bounded worker queue; each five-request stress batch selects all frames before encoding and encodes a repeated frame only once. The Y plane copy uses bulk row reads where pixel stride permits; chroma keeps the stride-aware VU path. No image travels through Flutter and there is no video recording. Both use `ResolutionSelector` with a 16:9 aspect-ratio strategy for 16:9 requests and a closest-higher-then-lower resolution strategy. Preview and ImageAnalysis output sizes and fallbacks are reported separately. FPS offers Auto and fixed 15/20/24/30 targets; fixed 60 is offered only for an advertised `[60,60]` range. Exact fixed AE ranges win over containing ranges. A Camera2 capture callback reports the AE range in `CaptureResult` when supplied. The app attempts to correlate `CaptureResult.SENSOR_TIMESTAMP` and frame number with analyzer timestamps in either callback order. Correlation and observed frame-number holes are diagnostic evidence, not proof that every sensor frame produced an ImageAnalysis image.

`STRATEGY_KEEP_ONLY_LATEST` intentionally favors recent frames and bounded latency under load. `STRATEGY_BLOCK_PRODUCER` can retain queued images and block the camera producer when analysis falls behind, which risks stalling Preview and increasing latency. The spike keeps KEEP_ONLY_LATEST for the timing comparison; it does not switch strategies dynamically during a run.

Modes Aâ€“E retain their prior benchmark, luminance, ring and JPEG behaviors. Mode F samples the Y plane directly on a fixed spatial grid, compares it with an adaptive background and merges changed cells into connected regions. A global brightness-change test adapts the background quickly and suppresses that frame. Regions are associated to at most 32 tracks using predicted centroid, smoothed velocity and bounding-box overlap, with a wider spatial gate for brief missing observations. A stable-side hysteresis around the line prevents edge jitter from repeatedly crossing; the same persistent track can report a later real reverse crossing after changing sides again. There is no global event cooldown. Track IDs and short-gap reassociation status are stored with event evidence. The displayed rectangle is draggable and resizable; the configured preview zone is mapped back to image coordinates with the same fill-center crop and rotation used by PreviewView. Mode F uses a configurable finite AB segment with valid, reverse or both crossing directions. Crossing time is interpolated between the original timestamps of the two source frames. Larger connected regions and simultaneous regions are marked ambiguous rather than labelled as people.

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
if (-not (Test-Path dist\native-camera-spike-v1.5-pre-mission.apk)) { Copy-Item dist\native-camera-spike.apk dist\native-camera-spike-v1.5-pre-mission.apk }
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

The release is optimized as versionCode 7 / versionName `1.6-spike` and signed with the same Android user key as earlier spike releases at `%USERPROFILE%\.android\debug.keystore`; `ANDROID_USER_HOME` must point to `%USERPROFILE%\.android` on every future build. The keystore stays outside the repository, and Gradle `clean` does not delete it. Keep a protected backup outside Git. Verify the APK certificate against the backed-up 1.4 APK before replacement. Do not replace the keystore or regenerate it, or in-place updates will fail. No build/install step uninstalls an app. This is not a Play Store signing setup. The application ID remains separate from the Flutter app.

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

The documented nearest-frame tolerance is Â±60 ms. If no buffered frame is within that distance, the request fails and records whether the buffer was overwritten, the request was before/after coverage, a temporal gap occurred, or selection exceeded tolerance. The event keeps its original interpolated sensor timestamp. Offset signs use `effective=(frameTimestamp-eventTimestamp)/1,000,000` and `error=effective-requested`; positive values mean after the event. Failure states include previous/future frame unavailable, timeout, temporal gap, outside tolerance, buffer overwrite, queue full, encoding error, persistence error and acquisition stop. These logs are stored with each event in private app storage.

Selectable photo profiles are STANDARD (-300/-150/0/+150/+300 ms), RAPIDO (-200/-100/0/+100/+200 ms) and SPRINT (-100/-50/0/+50/+100 ms); STANDARD is the default. Requests for the same selected frame share one JPEG encoding and each request reports whether it reused that JPEG. The history opens on the available offset closest to zero and includes an overlay toggle. The overlay is drawn over, not into, the JPEG and uses the selected frame's ROI, line, regions/track IDs and crossing marker mapped through that frame's rotation and preview crop.

The former ambiguity rule marked any frame with multiple components or more than 22% active bounding area as ambiguous. That rule conflated a fragmented person silhouette with a group. The consolidated heuristic labels a coherent track with at least two observations and up to four components as a single pass, a very broad connected region as a possible group, and weak/many-fragment evidence as uncertain; each classification includes its rationale. These are experimental visual heuristics, not people recognition. Spatial tracks are classified independently; no cooldown is used. Physical accuracy and group discrimination still require a new field trial.

The detector-analysis percentiles refresh once per second in the compact operator panel so the active view can show measured values instead of `n/d`; the analyzer still records each measured frame duration. Final summaries include effective FPS, single/group/uncertain events, center-photo success and total photo success. The tests cover classifier cases, both offset signs, central-frame priority/fallback, overwritten/gapped buffers, leases during delayed work and rotated overlay mapping. They do not validate field recall, false positives, lighting robustness or throughput on the Redmi.

## Mission 010.4.8.2 findings and changes

Code inspection confirms that the former tracker selected an unmatched region by raw centroid distance with a fixed normalized gate, did not predict motion or compare box overlap, and discarded a track after more than eight missing frames. Once discarded, the same person could receive a new track ID and cross the line a second time. This is a demonstrated weakness that can explain duplicate events after fragmentation or occlusion; the physical log alone does not prove that it caused events 6/7 or 9/10. The tracker now predicts from smoothed velocity, scores box overlap and distance, reconnects short gaps, and requires a stable change of side outside a spatial hysteresis band. A retained track can report a later return crossing. There is no global time cooldown. Component fragmentation, a particular background-adaptation effect, or a sensor/analyzer/preview/JPEG coordinate error as the cause of the two reported pairs remain unproven without the original frames. Mapping code applies CameraX rotation and PreviewView fill-center crop to the ROI and overlay, but source inspection cannot verify the phone's physical alignment.

The classifier's code marks a connected region spanning at least 28% of the ROI as a possible group. This can explain broad single-person silhouettes being overclassified, but the field summary has no saved per-event region dimensions to confirm which events met that threshold. One to four components on a persistent coherent track are treated as compatible fragments of one passage; other weak or highly fragmented evidence is uncertain. Regions remain motion regions, not identified people.

JPEG work now has a single worker, a 30-task admission cap, and center-first then nearest-offset queue ordering. Accessory work is capped at 24 admitted tasks, leaving six admission slots for central requests even when accessory work is saturated. The analyzer uses nonblocking admission. Each selected frame is held through a lease until the task exits, shared frame references are counted once for protected-memory diagnostics, and one encoded JPEG is reused for requests selecting the same frame. The report exposes queue capacity/high-water, center/accessory admission failures, center/accessory image failures, mean/max queue wait, JPEG reuse and protected-frame bytes. The physical `QUEUE_FULL` observations are consistent with the previous two-entry FIFO worker queue and 30-request lease gate: several event batches could reserve leases while the actual queue filled before all jobs were submitted. The recorded field summary does not contain queue-depth traces, so this is a code-supported likely mechanism rather than a proven per-request cause.

The profile selector is labeled `PROFILO FOTOGRAFICO`, presents all three offset lists, and defaults to STANDARD. A quick profile control and overlay toggle remain above the scrollable controls while Mode F is active, so both are reachable on short portrait screens. Profile offsets are displayed separately from manual extraction offset controls. The event stores the chosen profile name and preserves older history records with STANDARD as the fallback. History rows show event-to-event delta and direction, and event detail includes profile, classification evidence, trace IDs, reassociations and all five offset statuses, including failed requests. The overlay toggle is explicitly labeled and the live/photo overlays label trace IDs and states. Synthetic tests validate both crossing directions, fast and slow motion, a brief occlusion, later reverse crossing and center-reserved JPEG queue admission; these are synthetic regressions and do not reproduce the Redmi run. The physical test remains outstanding.


## Missione 010.4.8.3 — geometria del traguardo e ordine arrivi

Mode F shares one parametric detector across `FRONTALE`, `OBLIQUA` and `LATERALE`. The operator chooses a camera position, then taps `CONFIGURA TRAGUARDO`, taps A and B on the live PreviewView, optionally drags either endpoint and taps `CONFERMA`. Segments shorter than 28 dp in the UI (or 0.06 normalized units in the model) are rejected. `RIPRISTINA` selects the position's starting guide and requires a fresh confirmation. `INVERTI DIREZIONE` changes the valid side. The three direction choices are valid, reverse and both; a normal race should use valid only. The green arrow points from the negative/approach side toward the valid destination side. The yellow A/B markers label the finite segment; crossing its mathematical extension outside A–B is counted as outside and cannot create an arrival.

The default guides are front `(0.15,0.78)–(0.85,0.78)`, oblique `(0.18,0.76)–(0.82,0.62)` and lateral `(0.50,0.10)–(0.50,0.90)`, in normalized PreviewView coordinates. They are starting guides, not camera calibration. Preview and ImageAnalysis are bound in a CameraX UseCaseGroup sharing the PreviewView viewport. The mapper accounts for rotation, fill-center cropping and the ImageProxy crop rectangle, and converts the same endpoints into analysis, live overlay and stored-photo coordinates. The line and camera choice are frozen while capture is active. Saved values include camera position, A/B, valid side, direction, photo profile and camera/display/resolution/preview geometry signature. A signature mismatch makes F ask for a new confirmation. The RAPIDO selector is available in the always-visible quick row while F is selected and in the full profile control.

For each frame the detector computes signed distance to oriented segment AB for a normalized lower-body reference, applies a 0.012 normalized spatial hysteresis, and finds the true finite-segment intersection. The crossing instant is interpolated in nanoseconds between the last stable-side sample and the first sample on the other stable side; sensor timestamps are not rounded to milliseconds. Per-track predicted position and box overlap associate regions while apparent size changes; no global cooldown is used. Crossings outside the segment and valid/reverse accepted counts are reported separately.

The lower-body reference is an operational estimate at 82% of a sufficiently tall motion region, not a measured foot or ground-plane point. Short regions use their centroid and are marked as fallback/uncertain; edge-clipped silhouettes are also uncertain. It does not reconstruct 3-D perspective and can be biased by stride, shadows, merge/split motion or occlusion. Larger apparent size only affects the adaptive association gate; it is not required for an event. Connected silhouettes that cannot be separated remain possible-group/uncertain evidence rather than invented individual arrivals.

Arrival rank derives only from interpolated sensor crossing timestamps. Confirmation timestamp, JPEG completion elapsed time, selected-photo sensor timestamp and file writing remain separately stored. JPEG completion order never changes arrival rank. Overlapping source-frame brackets with a crossing gap no larger than their frame resolution are marked order-uncertain; deterministic display ordering is still by crossing time then event ID, with the uncertainty flag visible in history and diagnostics. UNKNOWN sensor clocks remain explicitly non-UTC. RAPIDO, STANDARD and SPRINT keep central-frame priority, bounded queues, six central reserved slots, frame leases, JPEG reuse and failure counts. Photo purpose is modeled as PASSAGE or IDENTIFICATION; no OCR or automatic bib selection is implemented.

### Practical setup on race day

1. Install `dist/native-camera-spike.apk` with `adb install -r`; open **F — Rilevamento automatico movimento**. Keep the rear camera fixed on a tripod and place the physical finish stripe clearly in frame. The guide coordinates are only a starting point.
2. Select **FRONTALE** for runners approaching the camera, with the camera beyond and outside the finish path. Place AB across the visible stripe at the apparent crossing depth. Inspect both ends against visible track/ground cues; a straight 2-D segment is only an image-space approximation.
3. Select **OBLIQUA** for combined depth and lateral motion. Place A and B on the visible finish stripe across the path, including its apparent slant in the image. Keep the complete useful crossing interval between the endpoints.
4. Select **LATERALE** for the prior transverse setup. Place AB across the stripe, usually near vertical in the preview. Check that the selected valid direction matches approach to post-finish travel.
5. For each position, drag A/B as needed, press **CONFERMA**, select the direction and photo profile, and verify the drawn arrow and endpoints. Start with **Verso valido** for race arrivals. A change to camera, display orientation, requested resolution or preview geometry requires reconfiguration. Start F, wait for background calibration, then walk through both sides and inspect synthetic-independent live evidence; do not treat these checks as a physical acceptance result.
6. Stop capture before changing position or line. Review history and copied diagnostics for `validi`, `inversi`, `fuoriSegmento`, groups, uncertain events/order, track reassociations and central/accessory JPEG failures. Save the report for the later device trial.

The synthetic JVM suite covers finite horizontal/vertical/oblique intersections, degenerate/extension rejection, inversion semantics, hysteresis crossings and nanosecond interpolation, 0/90/180/270 mapping, CameraX crop mapping, photo profiles/queue reserve/leases, old diagnostic defaults, and crossing-time rank/ambiguity. Existing tracking tests cover separate adjacent objects, short occlusion/reassociation, no repeated same-side event, return crossing, five staggered synthetic tracks and varying box size. These are deterministic algorithm checks only. They do not establish front-camera field recall, runner ordering under real occlusion, sub-2-ms Redmi performance, or device-specific crop alignment.

Physical acceptance remains outstanding. On the target Redmi, record camera/display orientation, PreviewView crop and output sizes, mount position/height/distance, lighting, actual FPS, average/P95 detector time, false positives and missed crossings. Run isolated runners, side-by-side pairs, one-behind-another pairs, pre/post-line overtakes, partial occlusions, five arrivals within 470 ms, and a group too merged to separate. Compare timestamp order against an independent high-frame-rate reference and inspect all uncertain flags and photo offsets. Repeat all three position modes and verify saved configuration after closing/reopening. Do not report the physical trial as passed until these measurements are collected.

## Missione 010.4.8.4 � coordinate, consolidamento e diagnostica

The detector consumes the ImageProxy Y plane using its row and pixel stride and the full image dimensions. The effective analysis rectangle is mapped from normalized PreviewView coordinates through the CameraX crop rectangle and right-angle rotation; component bounds are reconstructed from the detector grid in full-frame pixel coordinates. Event geometry is evaluated in analysis-image normalized coordinates against the mapped finite A�B segment. Direction labels are computed after mapping stable endpoints back to the oriented preview space. The live overlay receives preview-normalized boxes and points; stored JPEGs use the selected buffered frame ID and its original sensor timestamp, then rotate the full-frame JPEG once for display. Inspection found a demonstrated classifier bug: touching the configured ROI was passed as proof that a silhouette touched an image edge. This now separates ROI, image-frame and non-full crop edges; only the latter two can cause the edge uncertainty. No code evidence showed arbitrary JPEG/frame substitution: frame leases protect selected bytes until encoding, and the encoding cache is keyed by frame ID. Empty-room photos can therefore still be a false crossing, residual background motion or temporal offset selection; the field evidence alone cannot distinguish them.

The track keeps stable-side state across short occlusions and does not use a time cooldown. A direction-filtered crossing is counted as discarded and does not create an arrival. For an accepted crossing, its interpolated point, side pair and signed distances are retained until confirmation, so a later confirmation cannot lose the crossing because the current sample is already beyond the line. A re-associated track after a gap longer than 100 ms is retained as an event but classified for review. A real reverse crossing remains possible after the track has stable evidence on the other side. The existing lightweight spatial association can still merge or fragment overlapping people; it does not identify a person.

Four visible overlay modes are available in F. TRACKING draws current boxes, IDs, trajectories, reference points and crossing markers. MOVIMENTO draws the Y-plane active grid cells and rejected connected components at a throttled 10 Hz. GEOMETRIA labels normalized A/B and draws the ROI and valid direction. NORMAL keeps the live preview and finish guide. No per-frame RGB conversion is used. Physical camera displacement is not sensed; geometry compatibility is based on CameraX/display configuration, not an inertial phone-movement detector.

Detection settings are separate from STANDARD/RAPIDO/SPRINT photo offsets. BASE, INTERNO and ESTERNO use the current original detector defaults until field data supports tuning; CUSTOM preserves operator values. Values persist locally. Sensitivity is 1�100, minimum component area 1�50 percent, sampling step 4/8/12/16 pixels, confirmation 1�6 frames, lower reference 55�98 percent and line hysteresis 3�80 thousandths. Numeric controls show bounds, unit, direct entry, minus/plus and a slider or explicit discrete choices. Confirmation duration is indicative from the requested FPS. Buffer memory is 8�128 MiB in 8 MiB steps and duration is 500/1000/2000 ms. Larger sampling steps reduce work and spatial detail; larger area thresholds reject more regions; more confirmation frames delay decisions; higher hysteresis suppresses line oscillation but may delay crossing. Defaults remain those in MotionConfig (including sensitivity 55, area 2%, step 8 px, 2 frames, lower reference 82% and hysteresis .012).

Session report values are in nanoseconds internally and converted once for display; mean, percentiles and frozen post-stop duration share that conversion. Mode F is named F in gap rows. Event counts and photo-success ratios filter by session UUID. Crossing-time order ignores confirmation and JPEG completion time; overlapping frame brackets can leave order uncertain. History rows distinguish confirmed geometric single-pass estimates, possible groups and events needing review. A generic motion region remains evidence, not proof of a person or official arrival. Direction-rejected crossings are counted separately as discarded; their detailed rejected track is not retained as a history event.

On Android 10 and newer, session JSON and ZIP exports use MediaStore under Download/GranVolpePlus without broad storage permission. ZIP export requires confirmation. Export runs off the UI thread, shows progress, reports completion or error, and the last export can be shared from the Android share sheet. Event JSON includes source timestamps, track and crossing geometry, classification rationale, per-photo frame IDs/timestamps, selected offsets, request failures and detector/session configuration in the report text.

Synthetic unit coverage includes coordinate right-angle rotations/crop, mapping and finite-line intersection, track occlusion and return, adjacent and five staggered subjects, queue leases, numeric validation, profile separation, unit conversion and session-local ranking. Unit tests cannot demonstrate CameraX crop alignment on the Redmi, foreground/background robustness, JPEG visibility for a particular crossing, or sub-2-ms physical throughput. The Redmi physical trial remains outstanding. For the next trial, use a rigid mount; record image/preview sizes, crop, rotation and line A/B; walk a clearly visible single subject across and back, then repeat with partial occlusion, two side-by-side people and five arrivals within 470 ms. Preserve each session report and JSON export, inspect original frame timestamps/IDs and compare order to an independent high-frame-rate reference. Treat uncertain and discarded counts separately and do not claim physical acceptance from JVM results.
## 1.7-spike physical trial audit

The supplied session JSON and photos were inspected before code changes. No personal photographs or archive contents are stored in this repository.

### Demonstrated by the 1.6 export

- 79 distinct saved JPEGs are 720x1280. The report says ImageAnalysis 1280x720, rotation 0, preview 720x840 and full normalized crop. These values do not prove that preview, analysis and JPEG coordinates share one transform.
- 37 events: 21 single-pass estimates, 2 possible groups and 14 uncertain. All report previousSide=-1 and nextSide=1. There are 133 created tracks and 206 reassociations.
- 185 photo requests yielded 122 saved photos; central photos were saved for 27/37 events. Failures: 32 ACQUISITION_STOPPED, 26 OUTSIDE_TOLERANCE, 5 TEMPORAL_GAP.
- The mission brief lists 113 sensor gaps above 100 ms, maximum sensor gap 8607.809 ms and maximum callback gap 11928 ms. The embedded session JSON instead says 126 intervals above 100 ms and aggregate maxima 115341.822 ms sensor / 115365.778 ms callback. Its recent-gap list contains both the 8607.809 ms gap at t+101686.766 ms and a 115341.822 ms gap at t+222949.764 ms. The export has no pause timeline, so whether the 115 s interval was a deliberate suspension or an active acquisition gap is unknown. FPS=0.00 and duration=0.000 ms are inconsistent with 3047 processed callbacks and the nonzero timestamp intervals in the same report.
- Events 36 and 37 are 1,005,202 ns apart, have distinct track IDs, and share the same saved frames. This does not establish whether the two tracks were two people or fragments of one motion.
- Later saved images include an empty room. They show that some selected photos do not visibly contain a runner. The export lacks per-frame overlay evidence needed to determine which internal signal produced each event.

### Hypotheses and missing evidence

A rotation or crop mismatch is a credible cause of the apparent disagreement between visible movement and reported direction, but is not proven. CameraX preview transform metadata and per-frame mapping checks are absent. Adaptive background recovery, residual silhouettes, shadows, illumination changes, camera movement, fragmentation and incorrect reassociation are plausible false-event contributors; the supplied totals cannot separate them. The export has no full active/paused timeline, so it cannot attribute every long gap or all 32 stop failures to analyzer load, CameraX, lifecycle or deliberate stop. The ZIP alone cannot prove person identity or crossing direction.

The 1.7 tracking gate now requires stable observations on the source side and actual observations beyond the crossing before confirmation. It retains the original interpolated crossing timestamp. Photo failure attribution now distinguishes a completed unbind from a timeout while draining. Final FPS and duration use frozen session values after stop. These changes still require physical validation.

### COLLAUDO_FRONTALE starting profile

The profile sets 4 px sampling, 24 px cells, sensitivity 60, minimum area 1%, three-frame confirmation, lower reference 85% and line hysteresis 0.020. It does not configure or confirm line geometry. Confirm the live preview arrow after mounting.

### Next Redmi trial: expected outcomes

| Trial | Expected |
| --- | --- |
| Empty room for 60 seconds | 0 arrivals |
| 5 valid crossings | 5 arrivals |
| 5 reverse crossings | 0 arrivals |
| 5 forward-and-back passes | 5 arrivals |
| Movement close to line without crossing | 0 arrivals |
| Two people side by side | 2 arrivals or one group for review |
| Two people with spacing | 2 arrivals |
| Rotate phone before session | Settings retained; reconfirm geometry only if preview geometry changed |
| Export ZIP | Accessible file in Download |

Initial physical goals at 720p/30 FPS: central photos >=99%, total photos >=95%, no prolonged stall during active acquisition, sensor interval P95 near 33.33 ms and no empty-scene false arrival. These goals are not verified by unit tests. Use a rigid mount, test the valid and reverse directions separately, run the empty-room interval first and record whether each gap occurred during active capture, stop drain or lifecycle pause. Preserve the session report and inspect original photos alongside the live arrow and diagnostic overlay.

Exports in 1.7 use Android MediaStore on Android 10 and newer. JSON and ZIP are written to Download/GranVolpePlus without broad storage permission; a progress indicator and completion/error result are shown. The last exported file can be sent through the Android share sheet. Public export on Android 9 and older is not implemented in this spike.

## 1.8-spike (code 9) — CameraX audit and diagnostics

This version adds a canonical normalized coordinate space for the upright PreviewView content, explicit 0/90/180/270-degree and crop handling, and JVM round-trip checks across aspect ratios. CameraX Preview and ImageAnalysis now receive the current display target rotation. Finish-line mode refuses to arm when A-B is outside the ROI or when the ROI does not contain observable area on both sides. Session controls and overlay touch input are frozen while capture is active; screen orientation is locked for the active capture and restored after stop or a bind failure.

Stopping now drains the CameraX executor and prioritized JPEG queue before freezing counters and event records. JSON and ZIP exports use the frozen session snapshot, include per-photo frame diagnostics and geometry samples, and no longer call UI rendering from the export executor. Future photo requests include the configured timing tolerance and callback slack in their wakeup deadline. Photo history provides Original, Geometry, Tracks, and Complete overlays and adds the associated crossing marker to each photo diagnostic view.

The pure Kotlin `DetectionEngine` seam exposes timestamped, frame-identified observations. `ClassicMotionDetector` is the current implementation and maps its regions to `MOTION_REGION` with no confidence score. `DetectionReplay` runs synthetic Y-plane frames through the same seam. This is preparation for a replaceable inference backend; this version adds no AI model, runtime, network call, or app dependency.

JVM coverage includes geometry round trips, finish-line validation, source timestamp/frame identity, replay, immutable snapshot lists, persistent observation replay, and photo timing slack. The analyzer now maps each ImageProxy to the PreviewView through CameraX `OutputTransform` and `CoordinateTransform`, using the shared ViewPort and per-frame crop/rotation metadata. A synthetic Android instrumentation test checks direct and inverse mapping without opening a camera; it must compile on this host and run on an Android device. The Redmi comparison remains necessary to verify physical preview-to-sensor alignment, long-run FPS, false detections, photo coverage, and lifecycle behavior.

### Redmi verification protocol for 1.8-spike

Run these checks on the Redmi and attach the JSON/ZIP report to the trial record (keep the original photos unchanged):

- **A — Performance:** 1280x720, 30 FPS fixed, 120 seconds, static scene, minimum-performance mode on, no intentional movement. Record effective FPS, sensor P50/P95/P99/max, callback gaps/minute, and dropped frames.
- **B — Geometry:** compare the green ROI and cyan A-B line with a physical floor reference; check both endpoints, the green valid-direction arrow, and ROI placement on the original JPEGs. Verify that the detector frame geometry and exported samples agree.
- **C — Crossings:** one person, five valid passes and five reverse passes, with a pause between passes. Export a ZIP, inspect each original beside its dynamic overlay, and count confirmed, uncertain, missing-center and accessory photos.
- **D — Lifecycle:** stop, wait 30 seconds, copy the summary again and confirm it is unchanged; rotate while idle; close and reopen and check persisted settings. Repeat capture after reopening.

Targets to measure, not claims for this build: effective FPS near 30, sensor P95 near 33.33 ms, center photos >=99%, total photos >=95%, coherent final statistics, and retained settings. This branch has no Android instrumentation run and no physical Redmi result. The application-side geometry round-trip tests cannot substitute for preview-to-sensor transform verification on the device.

### 010.4.9 integration seam

Replace or complement `ClassicMotionDetector` behind `DetectionEngine`. Input `LumaFrame` carries source timestamp, frame ID, strides, dimensions and canonical geometry. Output `DetectionObservation` carries generic bounds, kind (`MOTION_REGION` or `PERSON`), optional confidence, reference point, source/interpolated/predicted provenance, track ID and state. Keep inference asynchronous and lower rate than CameraX; never await inference from the analyzer. The current implementation is classical motion only and reports no person confidence or keypoints.

The proposed boundary for the future GranVolpePlus Flutter plugin is documented in `FLUTTER_INTEGRATION.md`. `NativeCameraContracts.kt` is a versioned, UI-independent API draft only; the Android service and Flutter bridge are not implemented, and the Flutter application/database remain unchanged.

DiagnosticReplay persists versioned detector observations, geometry, tracks, crossing evidence, and source timestamps in a bounded binary file. It deliberately does not persist raw YUV/RGB frames or JPEGs, so it replays detector evidence and supports audit comparisons but cannot re-run motion detection against original pixels. Raw frame recording remains an open, separately budgeted performance and privacy task.

## 1.9-spike (code 10) — schermate operative e arresto con scadenza

L'interfaccia Android espone le viste **CONFIGURAZIONE**, **TRAGUARDO**, **RILEVAMENTO** e **RISULTATI** tramite navigazione dedicata. La configurazione usa uno scorrimento completo senza preview fissa; il traguardo e il rilevamento espandono la preview. Il preset **APPLICA CONFIGURAZIONE COLLAUDO** imposta F, 1280x720, 30 FPS richiesti, buffer colore da 1000 ms/64 MiB, FRONTALE, RAPIDO, COLLAUDO_FRONTALE e report attivo. La geometria personalizzata valida viene conservata. Le dimensioni effettive di analisi e preview continuano a mostrare i fallback CameraX.

STOP chiude l'ammissione di eventi e avvia il drain delle richieste fotografiche future. Il drain ordinario è limitato a 2.5 s; un watchdog sul main lo chiude comunque entro 3 s, marca come mancanti le richieste ancora WAITING/LEASED, congela uno snapshot immutabile e riabilita i controlli. Durante STOP il pulsante diventa **CHIUSURA FORZATA**. Lo snapshot evita che completamenti JPEG tardivi cambino l'export già congelato. La chiusura forzata non termina il processo e non ricicla direttamente i frame protetti da lease.

Verifica locale su questo host: `testDebugUnitTest`, `assembleAndroidTest` e `assembleRelease` completati con Gradle 9.5/JDK 17 e SDK 36. La compilazione instrumented è riuscita; i test instrumented non sono stati eseguiti perché ADB/emulatore non risultano disponibili. Non è stato installato né comandato il Redmi. La verifica visuale su device resta da fare.

Aggiornamento geometria 1.9: il preset frontale iniziale è ROI 0.05–0.95, A=(0.15,0.67), B=(0.85,0.67), verso valido verso il basso. Il preset di collaudo mantiene la geometria già valida dell'operatore. La suite contiene 66 test JVM; gli instrumented test sono compilati ma non eseguiti: ADB non riesce ad avviare il daemon e non è configurato alcun AVD.

## 1.9.1-spike (code 11) — schermata operativa stabile

L'apertura porta direttamente alla schermata operativa con una sola `PreviewView`, overlay geometrico e comandi **AVVIA**, **STOP**, **INVERTI**, **RISULTATI** e impostazioni. Configurazione e risultati si aprono come viste secondarie; il cambio tra pronto, modifica linea, avvio, arresto e rilevamento mantiene lo stesso contenitore preview. A/B e il segmento si trascinano direttamente sulla preview; al rilascio la validazione abilita o blocca AVVIA con una motivazione. La ROI frontale automatica resta al 90% del frame canonico e il suo bordo non compare nella vista normale.

La migrazione delle preferenze porta le vecchie installazioni alla modalità F, 1280x720, 30 FPS richiesti, buffer colore, 1000 ms/64 MiB e profilo frontale collaudo; la geometria salvata resta disponibile. Un cambio rilevato di campo visivo mostra la correzione direttamente sulla preview. La diagnostica registra stato CameraX, lifecycle Activity, misure e trasformazione/crop prima e dopo l'avvio. Se lo stream non si avvia, effettua un solo tentativo controllato e poi espone **RIPROVA FOTOCAMERA**.

I test JVM includono ora transizioni STOP idempotenti, callback dopo freeze, sessioni consecutive, scadenza watchdog e preset geometrico. La verifica Redmi/AVD rimane necessaria per controllare rendering, assenza di preview nera, crop fisico e accessibilità su schermi reali.


## 1.9.2-spike (code 12) ? coordinate-domain correction

The 1.9.1 exports showed a repeatable preview-space ceiling at y=0.699366. `ImageProxyTransformFactory` had rotation enabled while the detector sampled the native, unrotated ImageProxy Y plane. The exported normalized matrix mixed oriented transform output with native ImageProxy width/height; inverse projection of the native bottom edge consequently landed at preview y=0.69936597. The factory now keeps rotation disabled and still applies the frame crop and shared ViewPort mapping. Region boxes transform all four native corners before rebuilding their preview bounds.

New JVM regression checks pin the former field-matrix ceiling, the native-buffer rotation policy, the independent 720?1280-to-720?1078 `FILL_CENTER` reference, and synthetic crossings at 20%, 40%, 50%, 65%, 70%, 75%, 80%, 85%, and 87% in both directions. Per-photo JSON now has a structured `geometry` object with matrix domains, direct/inverse mappings, dimensions, crop, preview and ROI corners, A/B projections, reachable preview bounds, and grid round-trip error. See [COORDINATE_CONTRACT.md](COORDINATE_CONTRACT.md) for the canonical detector/AI coordinate contract. CameraX 1.6.2 is the version declared by this module.

Release signing is explicitly bound to `%USERPROFILE%\.android\debug.keystore`, the existing 1.9.1 signer; the key remains outside Git. The packaged APK signer SHA-256 was compared with the previous published APK before replacement.

## AI person engine (2.0-spike)

The offline CPU model, setup, license, transform contract, benchmark status, and current limits are documented in [AI_ENGINE.md](AI_ENGINE.md). Mode F starts with AI PERSONE; use the MOTORE button to select CLASSICO. Hold MOTORE to choose 3, 5, 8, 10, or 15 inference requests per second. No Redmi performance result is claimed.

## Native camera 2.1-spike

The isolated Android experiment now includes the offline TFLite person engine, geometric multi-person tracking, directed finish-line crossing, local arrival cues, event-photo scheduling and JSON/ZIP diagnostics. It remains separate from Flutter and the race database: native events provide timestamp, direction, track and photo references for a future bridge. See `tool/native_camera_spike/AI_ENGINE.md`, `FLUTTER_INTEGRATION.md` and `COORDINATE_CONTRACT.md` for limits and the quick field protocol. Version 2.1 is experimental; field crossing accuracy still requires an operator-run trial.

## Camera Lab 2.2-spike

Il modulo Android stand-alone e' `tool/native_camera_spike` e usa versionName 2.2-spike / versionCode 15. La preview mantiene disponibile la modifica del traguardo anche con il motore AI. Consultare AI_ENGINE.md e dist/mission-010.4.11-report.md per limiti e prove eseguite.

## Camera Lab 2.3-spike

Release identity: versionName `2.3-spike`, versionCode `16`. The version keeps the Camera Lab 2.2 operator layout and adds advanced diagnostic controls for global one-to-one assignment, sparse Y-plane visual association, and tentative-history crossing recovery. Visual association is experimental and off by default; it contributes only to track association and never creates a crossing. Tentative-history recovery is off by default because real-export replay increased crossings. See `HYBRID_TRACKING_REPLAY.md`, `AI_ENGINE.md`, and `dist/mission-010.4.12-report.md` for replay commands, field evidence, and limits.
## Camera Lab 2.4-spike

Release identity: versionName `2.4-spike`, versionCode `18`. The operator screen has a compact quick selector for BOTTOM_CENTER, LOWER_BODY, and TORSO_ESTIMATE. Offline replay compares local Y edges, connected components, temporal medians, and MAD outlier filtering on seven real events. The proposals remain offline and do not alter crossing decisions. Replay measurements, the MP4 comparison, Redmi static-scene benchmark, and release artifacts are recorded in `REPLAY_2.4.md` and `dist/mission-010.4.13-report.md`.
