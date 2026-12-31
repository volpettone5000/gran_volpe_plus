# Camera Lab 2.4 — replay Y e riferimento inferiore

Release identity: versionName `2.4-spike`, versionCode `18`. The app adds a compact operator control that cycles the existing AI reference modes BOTTOM_CENTER, LOWER_BODY, and TORSO_ESTIMATE. The setting is saved and the advanced AI selector remains available. The offline Y-plane experiment does not run as an online detector and does not change the default crossing reference.

## Replay and visual hypotheses

The mission replay ZIP is `GranVolpePlus_20261229_143718_2.3.1_REPLAY.zip`. It contains 2668 native Y frames at 320×180, 476 inference batches, seven recorded events, and zero diagnostic loss. Session replay A–E each return seven events, two uncertain. Tentative-history recovery F returns 11 events, four uncertain/extra. Repeating the standard replay is deterministic.

For each recorded event, the experiment samples Y nearest to −200, −100, 0, +100 and +200 ms relative to the event timestamp. It applies the per-frame CameraX affine once and maps the exported detection box into native Y coordinates. Four proposals are compared:

- Local segmentation: strongest adjacent luminance edge through the lower 42% of the transformed box.
- Connected components: locally dark connected regions; choose the component nearest the transformed lower edge.
- Temporal median: median of component positions across the five event samples.
- MAD filter: discard temporal candidates beyond `max(0.025, 2.5 × MAD)` before taking the median.

All four methods return a proposal for each of the seven event windows. Median absolute line-distance values are 0.0471, 0.0490, 0.0489, and 0.0488 in the native normalized Y plane, respectively. These are geometric measurements, not foot localization error. The archive has no independently annotated foot coordinates per frame. None of these methods is promoted to runtime or used to claim improved crossing accuracy.

## Artifacts

Mission outputs are in `dist/mission-010.4.13-complete/`:

- `foot-reference-experiment.md` and `.csv`: per-event proposal positions and signed line distances.
- `foot-comparison-ppm/event_01.ppm` through `event_07.ppm`: four-panel visual comparison.
- `replay-diagnostico.mp4`: all 2668 Y frames, 30 fps, 88.93 s, H.264.
- `evento-6.mp4`, `evento-7.mp4`: four-second diagnostic clips.
- `confronto-affiancato.mp4`: seven event frames, four side-by-side estimator panels.

All MP4s were encoded with FFmpeg 9.1 and libx264 and decoded after encoding. They contain Y luminance only, without audio.

## Redmi and build results

Redmi `23108RN04Y`, requested 1280×720 and 30 fps, static indoor scene. A 63.975 s run measured 1885 frames received, completed, and analyzed; zero drops; 29.46 callback fps; 33.596 ms mean and 33.331 ms P95 sensor interval. The operator status showed about 5.6 AI inferences/s. PSS was 124.3 MiB during the run and 133.0 MiB after STOP. This is a pipeline and throughput check on a static scene, not a crossing-accuracy trial.

`testDebugUnitTest` passed (135 tests, 0 failures), as did `compileDebugAndroidTestKotlin`, `assembleRelease`, and `replayLab`. The instrumented run was attempted on the connected Redmi: Gradle fetched the missing UTP host plugin, then Android rejected installation of the test APK with `INSTALL_FAILED_USER_RESTRICTED`. No instrumented test case ran. The signed release APK is `dist/native-camera-spike-v2.4.apk`, SHA-256 `F513A8D061FFFA78C99690AAFD76F14979256D018C677F9108AF6B6ECD608501`; signer SHA-256 `a6fce6c2c363a8a6495b05afcaf14e41da3317704753fc829e19bc6a8fa8e07b`. It was installed and benchmarked on the Redmi before the UTP attempt. MIUI then rejected ADB reinstallation of the release and the final package check found it absent from the device. The APK artifact remains ready locally. No commit or push was made.

## Camera Lab 2.7 status note

The replay recorder in this version still writes `ai_inputs.bin` from the active model's preprocessed tensor. It is not a shared RGB source for SSD and EfficientDet and does not satisfy an end-to-end cross-detector comparison. Existing Y replay remains the common source available for diagnostics. Do not interpret current AI-input bytes as camera RGB.
