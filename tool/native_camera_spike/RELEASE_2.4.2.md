# Camera Lab 2.4.2-spike

Release identity: application ID `it.granvolpe.nativecameraspike`, version code 20, version name `2.4.2-spike`. APK: `dist/mission-010.4.13.2/native-camera-spike-v2.4.2.apk`. The previous 2.4.1 APK is copied beside it as a rollback artifact.

## CameraX coordinate contract

`CoordinateTransform` maps coordinates from one `OutputTransform` to another. The ImageProxy-to-PreviewView example in the CameraX API uses ImageProxy pixel-space rectangles as inputs. The mapper therefore converts normalized PreviewView coordinates to preview pixels, applies the CameraX matrix, and normalizes the ImageProxy pixel output. Each of the six affine coefficients is converted with the input and output dimensions appropriate to its axis. It does not interpret pixel translation as a normalized value.

The session takes its PreviewView transform after the Preview and ImageAnalysis use cases are bound in a shared UseCaseGroup. Frames are gated until that transform is ready. Geometry samples retain both matrices, preview/ImageProxy dimensions, cropRect, rotation, shared ViewPort description, and the derived normalized affine.

AI crossing metadata preserves the legacy `trackBox` field as an alias of the box observed at confirmation. Version 3 session JSON adds a separately timed crossing box and confirmation box, with origin, timestamp, and source frame IDs. Crossing-time boxes are exact observations when timestamps coincide, otherwise interpolations between bracketing observed boxes for the same track; predicted observations are excluded. Older session exports remain readable because new fields are optional.

## Verification

- JVM unit tests and offline replayLab were run on the supplied 2.3.1 replay. ReplayLab processed 2,668 Y frames and 476 inference batches across six deterministic variants.
- `compileDebugAndroidTestKotlin` completed. No connected Android tests or device installs were run.
- `assembleRelease` completed. The APK signature digest matches the archived 2.4.1 signing certificate.
- No model, confidence threshold, tracker threshold, Flutter code, or database schema changed.

Field geometry still requires a post-bind Redmi replay so the recorded PreviewView/ImageProxy matrices can be compared with the physical finish strip. No Redmi benchmark is claimed by this release.
