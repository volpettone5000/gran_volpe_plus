
# Hybrid tracking and replay (2.3)

## What runs

`SparseLumaFlow` is sparse block matching on downsampled CameraX Y. In the experimental advanced AI settings, the app keeps at most 72 samples at 1/4 width and 1/4 height. At 1280x720 this is 4.15 MiB of luminance payload. The copy is bounded and does not convert frames to RGB. For each AI track, matching is restricted to that track's last AI box; the median consistent displacement across intermediate CameraX samples is transformed into preview coordinates and used by global one-to-one association. Failed or divergent matches are ignored. It stores no appearance descriptor and performs no face or biometric recognition.

Visual tracking does not create crossing evidence. Crossings still require source-timestamped AI observations on both sides of the finite oriented line. Consequently this version can improve association between detections but does not claim sub-frame crossing precision. The visual option is off by default pending Redmi benchmark and human-crossing validation.

The legacy greedy association and global one-to-one assignment are selectable in advanced AI diagnostics. Tentative-history recovery is also selectable but off by default: replay creates substantial surplus crossings when enabled, so it is not safe to activate until a conservative duplicate resolver is validated.

## Local export replay

`AiExportReplayTest` reads `session.json` from each private archive and feeds its person detections, source timestamps, boxes, confidence, finish line, and tracking parameters through the production Kotlin tracker. It compares recorded and replayed IDs/timestamps and checks strictly increasing source timestamps. It reports four variants: legacy greedy, global assignment, tentative-history recovery, and global plus tentative-history recovery.

Extract the two ZIPs to a local temporary directory, then in PowerShell set:

```powershell
$env:MISSION_REPLAY_21_JSON = "$env:TEMP\mission-010412-input\2.1\session.json"
$env:MISSION_REPLAY_22_JSON = "$env:TEMP\mission-010412-input\2.2\session.json"
$env:GRADLE_USER_HOME = "$env:USERPROFILE\.gradle"
$env:JAVA_HOME = "C:\Program Files\Java\jdk-17.0.2"
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
.\gradlew.bat testDebugUnitTest --tests it.granvolpe.nativecameraspike.AiExportReplayTest --console=plain
```

The ZIPs, JSON, and photographs stay outside Git. Existing exports contain detections and inference snapshots but no complete intermediate pixel stream; they cannot validate optical flow. `SparseLumaFlowTest` uses synthetic translated luminance patterns with known ground truth.

## Known replay findings

Replay results from the current production core are: 2.1 recorded 4, baseline 2, baseline with the 2.2 guard 2, global assignment 4, tentative history 8, and global plus tentative history 9. The 2.2 archive has 8 recorded, baseline 7, baseline with the 2.2 guard 4, global assignment 9, tentative history 13, and global plus tentative history 20. These are replay differences, not ground-truth identity labels. The fixture uses exported person detections and configuration fields; fields not present in the export retain current defaults, so counts do not exactly reproduce the installed 2.2 app.

The 2.2 export has 8 recorded events and 40/40 photographs. Frames 1348-1369 around events 2 and 3 show one adult pass across both photo groups; the 87 ms separation, overlapping detections, and continuous photo sequence support a duplicate hypothesis. Because the archived detections do not carry synchronized box overlays or intermediate pixels, keep both events available for review rather than suppressing on time alone.

At event 6 (track 54), source references move from approximately (0.660,0.496) to (0.921,0.973) in 166.651 ms. The latter detection box changes height from about 0.496 to 0.966. The optional tighter recent-height plus reference-jump guard reduces the replay count, but is not enabled by default because it also drops other crossings. Event 8's RIGHT_TO_LEFT label is the dominant 2D image-motion component; image direction and finish-line normal direction are separate quantities.

The first 2.2 pass near 22 s has track 5 observed before the line and track 6 created at the line with strongly overlapping boxes. Its later source observations continue on the far side. This supports a fragmented/duplicate-track explanation, but the export has no pre-event photos or intermediate pixels to establish identity. Tentative-history recovery can generate two close crossings for this passage, so it remains experimental and disabled by default.
