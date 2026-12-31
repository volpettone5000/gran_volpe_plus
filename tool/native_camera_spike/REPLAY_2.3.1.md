# Camera Lab 2.3.1 continuous replay recorder

Release identity: versionName `2.3.1-spike`, versionCode `17`. The optional diagnostic recorder is OFF by default and starts with an AI session after selecting OFF/30/60/120 s in Advanced AI settings. It captures Y at 320x180 for every analyzed camera frame, including frames with no person detection. Optional RGB records are the exact 300x300x3 tensor bytes passed to TFLite. RGB can exceed the 512 MiB cap; the settings dialog displays the estimate and the recorder refuses an over-limit combination. 120 s Y-only is supported. Sensor timestamp is preserved; Y frame-index schema v1 stores frame id, timestamp, source dimensions, rotation, normalized crop, and optional affine transform. `configuration.json` stores session and tracking/camera/geometry settings. JSONL contains raw detector results, tracks and confirmed crossings. The recorder uses a single sequential writer and bounded reusable pixel buffers; queue overflow increments diagnostic loss rather than blocking CameraX. Manual stop is available by tapping the active status; recording also ends at its selected sensor-time duration. On STOP, the writer drains asynchronously and seals a manifest with file lengths, SHA-256, session id, completion flag and loss count.

The diagnostic ZIP is independent of the regular session ZIP. After STOP, use **ESPORTA REPLAY** to save `Download/GranVolpePlus/GranVolpePlus_YYYYMMDD_HHMMSS_2.3.1_REPLAY.zip`. It contains `session.json` and a `replay/` directory. Both use the same session id. Local sharing uses the Android share sheet. No photos or replay files are automatically added to ordinary exports.

## PC replay and outputs

From the repository root in PowerShell, with JDK 17 and the Android SDK configured:

```powershell
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-17.0.2'
$env:ANDROID_USER_HOME = "$env:USERPROFILE\.android"
$env:GRADLE_USER_HOME = "$env:USERPROFILE\.gradle"
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
$archive = 'C:\path\to\GranVolpePlus_20261229_120000_2.3.1_REPLAY.zip'
$out = Join-Path $env:TEMP 'granvolpe-replay'
.\tool\native_camera_spike\gradlew.bat -p tool\native_camera_spike :app:replayLab "-PreplayArchive=$archive" "-PreplayOut=$out" -PreplayFromSeconds=20 -PreplayToSeconds=25 --console=plain
```

The task validates archive session id, schema, complete manifest, sizes and hashes; it reruns standard 2.3, hybrid Y, global assignment, global+hybrid, tight dimension guard, and tentative-history configurations, then repeats the baseline for determinism. Outputs are `report.md`, `report.json`, `events.csv`, and up to 200 sampled PPM frames plus `visualization/annotations.csv`. Add an optional seventh combination without changing source using `-PreplayBase=geometric|hybrid`, and any of `-PreplayGlobal=true`, `-PreplayVisual=true`, `-PreplayTight=true`, `-PreplayHistory=true|false`. Outputs include that combination and the six standard variants. PPM currently draws native luminance, transformed finish line, and green raw AI boxes; the CSV identifies frame/time and raw confidence. It does not yet draw tracked IDs, motion vectors, trajectories, or rejected crossings. `--groundTruth path.json` can be passed directly to the Java CLI, with `{"events":[{"timestampNs":123}]}` or start/end intervals. Current metrics match events one-to-one by time only; anonymous identity, direction and simultaneous-person attribution are not yet used.

Example archive transfer after export:

```powershell
$adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
& $adb devices -l
& $adb -s K79HQGZ9CEBAGI9T pull /sdcard/Download/GranVolpePlus/GranVolpePlus_20261229_120000_2.3.1_REPLAY.zip $env:TEMP
```

The PPM sequence is a simple offline diagnostic artifact rather than a video. Use the `from` and `to` Gradle properties to limit it to an interval. Preserve the replay ZIP outside Git; it can contain local scene imagery and session diagnostics.

## Missione 010.4.13 — risultato replay 2.4

Replay dei due archivi reali, geometria A–B, audit delle 35 foto e confronto delle sei varianti sono documentati in `dist/mission-010.4.13-report.md`. Tutte le varianti geometriche esistenti riproducono i sette crossing; l’opzione tentativi aggiunge duplicati. I JPEG centrali mostrano l’anticipo di BOTTOM_CENTER rispetto ai piedi. Poiché manca una misura inferiore automatica con confidenza e annotazione di riferimento, nessuna correzione è stata resa default e non è stata pubblicata una APK 2.4.
