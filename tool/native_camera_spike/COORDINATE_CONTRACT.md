# Camera coordinate contract

## Canonical coordinates

Operator geometry (ROI and A/B) is stored as normalized `(x, y)` in the visible `PreviewView` content. The origin is top left; x grows right and y grows down. This is the common contract for the classic detector and future detector observations.

`ImageAnalysis` delivers an `ImageProxy` whose Y plane is indexed in the native buffer order: integer pixels `[0, width) × [0, height)`, with row and pixel stride applied. `ImageInfo.rotationDegrees` is metadata; CameraX does not rotate the Y plane being sampled. `ImageProxy.cropRect` is in the same native pixel space.

At each frame, `PreviewView.outputTransform` and `ImageProxyTransformFactory` (crop enabled, rotation disabled) produce a CameraX `CoordinateTransform`. It maps preview pixel coordinates to native ImageProxy pixel coordinates. The mapper converts to normalized coordinates once by dividing x by `ImageProxy.width` and y by `ImageProxy.height`. The inverse maps native normalized coordinates back to preview normalized coordinates. Do not separately rotate these points or apply crop again: the `OutputTransform` already accounts for the shared CameraX viewport and frame crop.

The 1.9.1 field output used the rotation-enabled transform even though the detector sampled native, unrotated Y-plane coordinates. Its normalized matrix was therefore expressed against the wrong target dimensions. With the recorded `scaleY=1.2609419` and `translateY=0.11814015`, the inverse of `analysisY=1` is `previewY=0.69936597`; larger preview y values mapped beyond the native normalized domain and were clamped. This is the source of the observed 0.699366 ceiling. The correction disables rotation in the image output transform while retaining CameraX's crop and viewport mapping.

## JPEG and overlays

The Y-plane detector and native buffer use native ImageProxy coordinates. Saved JPEGs are rotated by the captured `rotationDegrees` once after compression, so native points must be rotated exactly once when drawing on that oriented JPEG. Preview overlays consume canonical preview coordinates directly. Bounding boxes are reconstructed from all four transformed native corners, especially when rotation changes the axis alignment.

## Independent check

For an already oriented 720×1280 image shown in a 720×1078 `FILL_CENTER` view, the theoretical preview-to-image normalized map is `xImage=xPreview`, `yImage=(101+1078*yPreview)/1280`, or `scaleY=0.8421875`, `translateY=0.07890625`. This is a reference-only calculation; actual CameraX viewport and crop metadata remain authoritative.

## Export diagnostics

Each frame photo diagnostic includes the direct and inverse normalized affine matrices, their domains, native/oriented/preview sizes, crop in normalized and pixel units, transformed preview and ROI corners, A/B in preview and analysis coordinates, the image-derived reachable preview bounds, and a 21×21 maximum round-trip error. Matrix values are not clipped in this section. Detector pixel-index conversion clips to the actual ImageProxy buffer.

## AI preprocessing (2.0-spike)

The AI sampler maps canonical PreviewView coordinates to native ImageProxy coordinates with the CameraX affine transform. It samples YUV_420_888 with plane row and pixel strides, letterboxes to 300x300, then removes padding from model boxes before returning normalized preview coordinates. Buffer rotation is not applied a second time. See [AI_ENGINE.md](AI_ENGINE.md).

## AI person tracking and finish-line timing (2.1-spike)

AI boxes are mapped by the existing CameraX affine transform into the same normalized, upright `PreviewView` coordinate system as A and B. The AI reference defaults to BOTTOM_CENTER; LOWER_BODY and TORSO_ESTIMATE are estimates, not measured foot/torso positions. `FinishLineGeometry.signedDistance` defines positive side with the directed A-to-B normal. A crossing is accepted only from `-validSide` to `validSide` and only when its intersection projects onto the finite A-B segment. The UI arrow follows that same normal. Swapping A/B changes the normal and accepted direction; it is not compensated by an empirical flip.

The event time is interpolated between two real AI observations using source sensor timestamps and signed distances. Store both endpoints, distances, source interval, interpolated point/time and confirmation time. This gives a sub-frame estimate only under a locally linear trajectory; it does not establish millisecond field accuracy. Sensor timestamps, monotonic time and UTC remain separate domains. Missing/long intervals and moderate-confidence tracks must remain reviewable.

A line projected in PreviewView is still an image-space line. BOTTOM_CENTER does not prove foot contact on the physical floor; perspective, occlusion, camera height and visible bounding-box truncation affect the estimate. A torso estimate refers to a different projected location and does not model a vertical plane. For an initial front-facing trial, place a physical floor line and configure BOTTOM_CENTER; validate calibration and direction on the device before interpreting event times as race timing.
