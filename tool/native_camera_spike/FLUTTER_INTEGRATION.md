# GranVolpePlus native camera integration

Status: mission 010.5.0 implemented as a local Android library, Flutter plugin facade, and debug diagnostic flow. The native CameraX lifecycle is still owned by the spike app; the plugin reports native camera operations as `NOT_IMPLEMENTED`. The debug simulation exercises the channel end to end and is explicitly marked `SIMULATED`. No camera frame or JPEG crosses the Flutter channels.

## Implemented integration boundary (010.5.0)

`packages/gran_volpe_camera/android/core` is an Android library shared by the spike application and Flutter plugin. It contains platform-independent camera event contracts, geometry, AI scheduling and tracking primitives. `packages/gran_volpe_camera` is a local Flutter plugin with a typed Dart facade and Android MethodChannel/EventChannel implementation. The Flutter app depends on it by local path. `CameraDiagnosticsScreen` is reachable only in debug builds; it shows engine capabilities and status and can request explicitly simulated events/photos. The production race and capture screens do not consume camera events yet.

The plugin surface covers support/capability discovery, engine info/status, initialization, configuration, start/stop, event/photo snapshots and disposal. Methods requiring CameraX return `NOT_IMPLEMENTED`, because the spike's camera lifecycle has not been moved. No runtime permission is requested by the diagnostic flow. `CrossingEventV2` carries schema version, stable event/session IDs, origin, source clock domain, native monotonic nanoseconds as decimal text, optional UTC milliseconds, normalized point, direction, certainty flags and typed photo references. Native nanosecond values are strings on the wire and `BigInt` in Dart, avoiding JavaScript number precision loss. Simulated events use Android elapsed-realtime and never claim UTC.

The module boundary does not change `RacePassage`, the SQLite schema, race timing, or attribution. A candidate camera event is not an official passage. Production connection requires a later CameraX adapter and measured clock correlation, then an operator attribution flow and a separately reviewed persistence migration if native event IDs must be stored.

Gradle settings include the shared library in both the spike and Flutter Android builds. Keep its source package stable while consumers are wired. The dependency table below describes the current implementation; “shared core” entries are now extracted rather than planned.

## Existing repository architecture (read-only review)

The race feature is divided into domain, application, data, and presentation layers. `Race`, `RaceParticipation`, and `RacePassage` are the race-side models. `RacePassageSource` already distinguishes `manual`, `remote`, and `camera`. A persisted passage contains an effective UTC `DateTime`, participant attribution, passage number, and correction/cancellation history. `RaceTimingController.recordPassage` currently accepts a bib, checks that the race is running through the repository, and supplies `DateTime.now().toUtc()`. `RaceTimingCalculator` calculates laps and elapsed race time from `race.startedAt` and each passage's effective recorded time.

The capture feature has `CaptureSource`, `CaptureFrame`, `CapturedPhoto`, `CaptureCoordinator`, and capture outbox contracts. The current Flutter local camera source wraps the Flutter `camera` plugin and owns preview and photo capture; its plugin backend currently exposes an empty analysis-frame stream. The capture connection feature already models paired external sources and local HTTPS transfer through source IDs, authenticated session bindings, and outbox/inbox stores. These are useful seams for later work, but are separate from the CameraX spike and were not modified.

The current native spike still has a broad `MainActivity`: it binds CameraX Preview and ImageAnalysis, owns the frame ring and JPEG queues, calls the detector, records motion events, draws diagnostic UI, and exports files. Mode F obtains the PreviewView `OutputTransform` and maps each `ImageProxy` with CameraX `CoordinateTransform` through the shared ViewPort; physical Redmi alignment still needs confirmation. Pure geometry and AI scheduling/tracking primitives are extracted into the shared core, while CameraX acquisition and lifecycle remain in `MainActivity`. The V1 spike contracts remain there for backwards compatibility; the plugin-facing V2 contract is in the shared core. The activity does not yet consume the plugin service boundary.

## Proposed component boundary

```text
Flutter race UI / RaceTimingController
  - race lifecycle, athlete and bib attribution, lap and finish rules
  - consumes structured events and photo references
             │ local plugin API: commands + event stream
             ▼
Flutter plugin facade (`packages/gran_volpe_camera`; typed channel bridge implemented)
  - Dart API and versioned serialization only; never transports frame pixels
             │ Pigeon-generated API or MethodChannel + EventChannel
             ▼
NativeCameraService (contract in this spike)
  ├─ CameraX acquisition adapter: Preview, ImageAnalysis, lifecycle
  ├─ bounded frame/photo buffer and frame ownership
  ├─ geometry mapper and finish-line validator
  ├─ DetectionEngine (ClassicMotionDetector initially)
  ├─ tracker and crossing event production
  ├─ asynchronous photo requests and JPEG storage
  └─ immutable session statistics, event and diagnostic snapshots
```

The service owns camera-clock and frame-buffer details. The Flutter-facing layer receives a crossing before its JPEGs finish. `PhotoAvailable(eventId, photo)` later attaches each photo to the same event. Native motion detection reports physical observations only. It must not choose an athlete, bib, lap, ranking, official validity, cancellation, or corrected time. Those operations remain in GranVolpePlus's race feature after any required user attribution.

### Reusable versus spike-only code

| Component | Destination |
| --- | --- |
| Luma motion detector, `DetectionEngine`, observations, replay | Reusable Kotlin core; extract after contract and behavior stabilize |
| Canonical geometry, finish-line validation, crossing data | Reusable Kotlin core; no `View`, `Activity`, Flutter, or database dependency |
| Frame ring, lease, JPEG queue and capture policy | Reusable Android camera library; hide Android image types behind owned frame/photo values |
| CameraX binding, sensor clock mapping, session lifecycle | Android plugin implementation, reusable outside the spike UI |
| Native event and statistics DTOs | Versioned plugin contract; `NativeCameraContracts.kt` is the current draft |
| `MainActivity`, spike controls, debug panels, history dialog and test-export buttons | Temporary spike consumer; progressively reduce to a sample/debug shell |
| Race identity, bib/lap/finish decisions, SQLite repositories and sport corrections | Flutter app only; never move into the camera engine |

Do not extract the current `MainActivity` wholesale. First extract stable pure Kotlin pieces, then introduce an adapter that makes the spike UI a consumer. Keep the existing spike build runnable at each step. An Android library module can be created once the dependency boundary is tested; the application module can depend on that library while the future Flutter plugin also depends on it. Do not make the core depend on Flutter embedding classes.

## Native service API and asynchronous events

The contract currently names these operations: `initializeCamera`, `configureCamera`, `configureFinishLine`, `startPreview`, `startDetection`, `stopDetection`, `getSessionStatistics`, `getDetectedEvents`, `getEventPhotos`, `getClockCorrelation`, and `dispose`. Commands complete asynchronously with a typed result. A listener receives:

- camera state transitions;
- `CrossingDetected` as soon as the crossing is accepted, with zero or more photos;
- `PhotoAvailable` as each associated photo completes;
- `EventNeedsReview` for ambiguous evidence;
- recoverable or terminal errors;
- periodic statistics snapshots.

The event stream is a notification path, not the only record. `getDetectedEvents` and `getEventPhotos` provide snapshots so a Flutter consumer can recover after a screen or stream subscription is recreated. Commands must be serialized in the native service. Stop rejects new crossings, finishes bounded photo work, freezes one immutable session snapshot, then returns that snapshot. `dispose` releases CameraX, listeners, executors, leases, and surface resources even after an error.

The local Flutter plugin uses typed Dart models over MethodChannel commands and an EventChannel stream. Serialization is versioned and identifiers are stable. A fake/simulated engine seam supports Flutter tests. CameraX operations remain explicitly `NOT_IMPLEMENTED`; the debug simulation verifies only channel and model behavior.

## Crossing event schema

`CrossingEventV1` in `NativeCameraContracts.kt` carries:

- schema version, event ID, session ID, and engine version;
- original sensor timestamp and explicit timestamp domain;
- optional monotonic correlation and uncertainty;
- direction and normalized crossing point;
- track IDs, classification, optional confidence, and uncertainty reason;
- photo references, initially empty and appendable through later `PhotoAvailable` events.

The event ID must be unique within and across sessions (recommended: session ID plus a native monotonic sequence). A photo reference uses the event ID, frame ID, source sensor timestamp, requested offset, MIME type, and opaque local reference. Do not send an absolute private filesystem path as a cross-platform contract. Keep raw motion evidence and future person confidence distinct; a classic motion region is not a recognized person.

Flutter should treat this event as a candidate physical crossing. After operator attribution, the race layer may call its existing passage repository with `RacePassageSource.camera` and a UTC time derived by the clock-correlation policy below. The native event ID should be retained as an idempotency/source reference in a future schema migration, not smuggled into bib or passage-number fields. That database change is out of scope here.

## Timestamp domains and race START correlation

CameraX `ImageInfo.timestamp` is in the camera sensor timestamp domain. Android may report `SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME`, which is comparable to `SystemClock.elapsedRealtimeNanos`, or `UNKNOWN`, which is not guaranteed to share that clock. Neither value is UTC and neither should be sent as Dart `DateTime` without conversion. The spike records whether the sensor source is REALTIME or UNKNOWN; its current `sensorToElapsedOffsetNs` is diagnostic state, not yet a tested event-to-UTC conversion.

For a future bridge:

1. Retain the raw sensor nanoseconds and domain on every event.
2. For REALTIME sensors, correlate sensor time to Android elapsed-realtime time. Estimate and report uncertainty from offset variation and the crossing's source-frame bracket. For UNKNOWN sensors, do not claim exact monotonic correlation; use callback-arrival bounds and report larger uncertainty.
3. During plugin initialization, take repeated bridge clock samples that pair Android elapsed realtime with a Dart monotonic sample and UTC wall-clock sample. Prefer the lowest-round-trip samples and retain half-round-trip plus sensor-correlation uncertainty. Re-sample during a long race and detect wall-clock changes.
4. Record race START in the existing race time domain (currently UTC `DateTime`), plus the Dart monotonic anchor used at START. Convert a crossing to UTC through the sampled monotonic mapping only when the domain chain is valid. Preserve the raw native timestamp and uncertainty beside it.
5. If uncertainty exceeds the configured operator threshold, surface a review event instead of presenting a false-precision official time.

Never subtract Android sensor nanoseconds directly from `Race.startedAt` or Dart wall time. Flutter remains responsible for passage attribution, final sport rules, and any correction history. A PC-connected camera will need an explicit clock-sync protocol with measured round-trip uncertainty; this document does not add network communication.

## Lifecycle and preview surface

The Android implementation should have explicit uninitialized, ready, previewing, detecting, stopping, error, and disposed states. Camera permission and activity attachment belong to the plugin adapter. View recreation may replace a preview surface without silently resetting saved capture configuration. Detection stop and Android lifecycle pause must be distinguishable in the stop reason and event record. Releasing a Flutter texture or PlatformView must not drop pending owned photos or mutate a frozen session.

Keep all image acquisition, Y-plane processing, tracking, crossing calculation, buffer ownership and JPEG work native. Dart receives only low-rate structured events, statistics, and photo references. A future plugin may expose preview through a `Texture` or `PlatformView`; compare frame pacing, resize behavior, rotation, accessibility, and Android lifecycle on target devices before choosing. Do not copy YUV/RGB frames through a channel.

## Future plugin packaging and dependencies

The spike currently builds an Android application, not an Android library. Its Android dependencies are CameraX 1.6.2 (`camera-camera2`, `camera-lifecycle`, `camera-view`), AndroidX Core KTX 1.17.0, and Activity KTX 1.11.0. The proposed native service contract itself has no Flutter, database, or AI dependency.

After the core boundary stabilizes, create a local Flutter plugin package (for example `packages/granvolpe_native_camera`) with a small Dart facade/platform interface and an Android implementation module. Move reusable Kotlin source into a library consumed by both the plugin and spike. Pin compatible CameraX versions in one place. Keep `sqflite`, race repositories, athletes, and capture outbox policy in the app. The plugin may return a `content://` URI or an opaque photo handle; Flutter's capture archive can copy/import the completed photo into its own durable store.

## Incremental migration

1. **Contract gate:** keep `NativeCameraContracts.kt` pure Kotlin; add contract versioning, serialization tests, and event-before-photo tests.
2. **Core extraction:** move geometry, motion detector, tracking/crossing policies, frame DTOs, and replay into a Kotlin library without changing detector behavior. Keep the app as a compiling consumer.
3. **Camera adapter:** extract CameraX use cases, frame leases, photo scheduler, and session drain behind `NativeCameraService`. Add fake service tests and Android lifecycle tests.
4. **Spike adapter:** make `MainActivity` issue service commands and render service events/statistics. Keep diagnostics and trial export in the spike consumer.
5. **Local Flutter plugin:** add the plugin package and generated bridge; verify event replay/snapshot recovery, photo import, clock correlation, permission and surface lifecycle.
6. **Race integration:** add an application adapter that presents crossings for attribution and then uses existing race repositories. Keep manual timing working when no camera service is present.
7. **External and multi-device paths:** adapt the current remote capture abstractions to consume photo references and device IDs. Design a separate authenticated clock-sync/transport protocol only when needed; never couple the detector to a socket or PC.

## Scenarios and remaining risks

- **A, integrated Android phone:** plugin available; the race app can operate the native camera service.
- **B, no camera/manual timing:** existing manual `RaceTimingController` remains authoritative and does not depend on the plugin.
- **C, phone as external camera to PC:** existing capture connection has pairing, source IDs, heartbeat, and local HTTPS transfer concepts. Crossing timestamp sync and native-camera event transport still need explicit design; no network changes are made here.
- **D, multiple camera devices:** include device/source IDs in session and photo references, namespace event IDs, and preserve per-device clock uncertainty. Multi-camera association is future work.

Open items: the CameraX service is not yet implemented behind the plugin; acquisition and lifecycle remain in the spike activity; persistent diagnostic observation replay remains separate and excludes raw pixels; session restoration remains open; Android permission and texture lifecycle need instrumentation tests; physical CameraX transform alignment and sensor-clock correlation need device validation; event uncertainty needs a documented calibrated estimate; Flutter passage persistence needs an explicit idempotent native-event reference design; and remote/multi-device synchronization remains unimplemented. The debug diagnostics screen exercises the bridge but does not connect events to race timing.


## AI engine boundary (2.0-spike)

CameraX YUV sampling, LiteRT/TensorFlow Lite inference, and temporary person tracking remain native Kotlin. The current spike does not send frames to Dart or change the Flutter application. See [AI_ENGINE.md](AI_ENGINE.md) for the detector contract and limits.

## Native crossing event payload (2.1-spike)

`CrossingEventV1` is the proposed versioned boundary for a future Flutter bridge. It carries session/event IDs, source sensor timestamp and its domain, optional monotonic correlation/uncertainty, direction, normalized crossing point, temporary track IDs, classification, confidence, uncertainty reason, engine version and asynchronous photo references. A crossing event must be delivered before JPEG work finishes; later photo references arrive as separate events. The spike UI currently uses its existing local event/history/export path and has not been wired to Flutter or persisted into the race database. Event IDs are not athlete identities or bib numbers.

The 2.1 AI tracker keeps geometry-only IDs for a short configurable interval, associates observations one-to-one and distinguishes current observations from predicted lost-track overlays. Predictions do not count as crossing evidence. A native event may be confirmed or require manual review; Flutter must preserve that distinction and must not infer identity or lap rules from it. Tests in the native module cover the pure tracking, direction, timing and audio-router logic; camera, audio hardware and real-person crossing still require device verification.

### Android minimum SDK

The current native spike declares `minSdk 28` (Android 9). Any Flutter plugin wrapping this native service must either set its Android minimum to API 28 or guard the plugin so Flutter builds on lower API levels without loading the service. The parent GranVolpePlus app currently needs a separate compatibility decision before it can depend on this module; the spike's minSdk must not silently raise the whole app's supported Android floor. No Flutter or database code was changed by Camera Lab 2.7.

### Camera Lab 2.7 contract status

The UI can select the same two-stage H tracking flag used by ReplayLab, and the scheduler can select legacy or accepted-only admission. The latest-frame primitive is not yet wired into the production worker. Telemetry export does not yet include the complete per-stage timeline requested for 2.7. Existing RGB replay bytes are model tensors, not a common source format. Treat those as limitations when designing the later plugin API; do not expose the tensor recording as a detector-neutral replay contract.

## Camera Lab 2.7 final native boundary (16C)

The 16C release wires the production worker to latest-frame C admission, supports SSD MobileNet V1 and EfficientDet-Lite0 INT8, and records source I420 color plus the diagnostic Y stream independently of AI admission. `ContinuousReplayRecorder` owns the bounded writer queues, frame/index formats, counters, CRCs and completion manifest. `ReplayComparativeRunner` replays each saved color frame through either production detector and then each selected tracker, so the four variants share one source recording. `AiPipelineTrace`, `AiSchedulerCore`, `AiTrackingCore`, `MotionCore`, `CameraXFrameCoordinateMapper`, and the pure preset/archive policies are the leading extraction candidates. Keep the TFLite/MediaPipe adapters native and do not send image planes through Flutter.

`MainActivity` still owns CameraX binding, permission and preview lifecycle, operator preferences, line editing, sound and photos, the session facade, MediaStore export/share, and the temporary Camera Lab screens. The export path freezes a session, verifies its replay manifest and file hashes, streams one ZIP to `Download/GranVolpePlus`, then reads the ZIP back and checks required entries, session identity, recorded sizes and digests before showing success. This is a spike boundary, not a ready-made service API; extract those responsibilities behind `NativeCameraService` before adopting the code in the race app.

For every future bridge event, retain the UUID-like session ID and an event ID unique within that session (sequence plus session ID is sufficient). Preserve raw CameraX sensor nanoseconds and the reported timestamp domain. `SystemClock.elapsedRealtimeNanos` is the monotonic app/replay clock; UTC wall time is a separate domain. A camera crossing arrives before its photos; later photo callbacks refer back to the same event ID and carry their source frame/time, requested offset and opaque local reference. Preserve confirmed, ambiguous and uncertain classifications. Late photos after STOP may complete the frozen session by reference, but must never append to a different session. STOP rejects new events and drains owned writer/photo work; lifecycle pause and explicit STOP should remain distinct reasons. On restart, re-read persisted operator choices and rebind preview without changing normalized line endpoints unless the actual sensor/display geometry signature changed.

The trial preset is an operator shortcut: EfficientDet-Lite0 INT8, latest-frame C, H tracking with bottom-center reference, CameraX 1280x720/30 target, RAPIDO five-photo burst with offsets -200/-100/0/+100/+200 ms, confirmation audio, and color I420 plus Y replay. It preserves finish-line endpoints and `validSide`; duration and recorder color rate are explicit options constrained by estimated free space and the recorder hard limit. Model and tracker policy are configuration data for a future bridge, never global sport rules. The preset's previous native preferences can be restored; no Flutter preferences or race entities are altered here.

The Android spike remains `minSdk 28` (Android 9). A Flutter plugin consumer must declare or guard that floor. Do not silently raise the existing GranVolpePlus app floor: choose whether to gate camera support at runtime or adopt API 28 as a separate product decision. The intended remote scenario is a Redmi running the camera service and another Android device hosting the race UI. This release adds no network transport; a later design needs explicit device/session IDs, authentication, reconnect behavior, photo transfer, and clock correlation with measured uncertainty. Until then, a local plugin and manual timing must continue to work independently.

The previous 2.7 status paragraph above describes the 16B baseline and is superseded by this 16C final section. It remains useful as a record of what was pending before the final worker/export wiring.

## Gran Volpe Plus CameraX diagnostic bridge (010.5.1A work in progress)

`packages/gran_volpe_camera` now contains an initial Android adapter using CameraX 1.6.2: a `PreviewView` PlatformView with `FILL_CENTER`, a back-camera `Preview` and `ImageAnalysis` requested at 1280x720, `STRATEGY_KEEP_ONLY_LATEST`, and one shared PreviewView `ViewPort` for the use-case group. The analyzer closes each `ImageProxy` in `finally` and records callback, processed, discarded, closed, stale-callback, image-size and raw sensor timestamp values. It does not run AI or convert the sensor timestamp to elapsed realtime or UTC. Dart polls these counters at 1 Hz; frame buffers never cross a Flutter channel. Camera Lab remains a standalone consumer of the shared pure Kotlin core.

Android permission and Activity lifecycle are owned by the plugin. STOP and diagnostic-screen disposal unbind CameraX and release the analyzer executor; ON_STOP also stops acquisition. Start/stop and bind errors emit immediate state/failure events; the UI polls metrics at 1 Hz. Physical device validation, build validation and the Camera Lab comparison are still required before treating the adapter as accepted.

## 010.5.1B implementation status

The local `gran_volpe_camera` plugin now calls the shared `EfficientDetLite0Engine` and `AiPersonTrackingCore` from `packages/gran_volpe_camera/android/core`. Camera Lab's EfficientDet branch uses that detector adapter too; the EfficientDet model is kept once in the shared library asset directory with its original SHA-256 and license documentation in `AI_ENGINE.md`. The Flutter analyzer copies the YUV_420_888 planes into independent byte arrays, honoring each plane's row and pixel stride, then closes `ImageProxy`. An AI worker performs RGB conversion and letterboxing in canonical PreviewView coordinates, maps sample points through CameraX's normalized preview-to-image transform, and applies latest-frame C admission at a requested 15 Hz. Pixels and tensors never cross a Flutter channel. STANDARD or H tracking is selectable. The actual Redmi runs show the worker move keeps inference away from the CameraX callback, while preprocessing plus EfficientDet completes below the requested 15 Hz on this device; see the mission report for measured rates. The finish-line UI and overlay use normalized PreviewView coordinates.

The diagnostics UI supports dragging either finish-line endpoint or the whole segment, direction inversion, reset, persistence in plugin preferences, and editing lock during acquisition. A native overlay draws current person boxes, temporary IDs, confidence and track state without rebuilding Flutter for each inference. The event channel emits a typed `CrossingEventV2` wire payload with stable event/session IDs, source sensor time, interpolated crossing time, confirmation sensor time, explicit unknown sensor clock domain, direction, confidence and uncertainty. The event is not converted to UTC and does not create race passages. Pending frames and session IDs are cleared on STOP; old inference callbacks are ignored.

The shared MediaPipe dependency requires API 28. The app keeps its existing minSdk and uses an explicit API guard: CameraX may run below API 28, while EfficientDet is marked unsupported. Camera Lab remains minSdk 28. Detector setup is offline and no model download, photo, sound, database passage, athlete attribution or network path was added. See `dist/mission-010.5.1B-report.md` for test, replay and Redmi evidence; distinguish the archived color replay from current physical live inference and from human crossing validation.
