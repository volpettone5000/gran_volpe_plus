package it.granvolpe.nativecameraspike

/** Geometry shared by Camera Lab and the Flutter camera plugin. Coordinates are normalized. */
data class NormalizedPoint(val x: Float, val y: Float) {
    init { require(x in 0f..1f && y in 0f..1f) }
}

data class FinishLine(val a: NormalizedPoint, val b: NormalizedPoint, val validSide: Int = 1) {
    init {
        require(validSide == 1 || validSide == -1)
        require(kotlin.math.hypot((b.x - a.x).toDouble(), (b.y - a.y).toDouble()) >= .06) {
            "Segmento traguardo troppo corto"
        }
    }

    companion object {
        val FRONT = FinishLine(NormalizedPoint(.15f, .78f), NormalizedPoint(.85f, .78f))
        val OBLIQUE = FinishLine(NormalizedPoint(.18f, .76f), NormalizedPoint(.82f, .62f))
        val LATERAL = FinishLine(NormalizedPoint(.5f, .10f), NormalizedPoint(.5f, .90f))
    }
}

data class NormalizedZone(
    val left: Float = .22f,
    val top: Float = .14f,
    val right: Float = .78f,
    val bottom: Float = .88f,
) {
    init {
        require(left in 0f..1f && top in 0f..1f && right in 0f..1f && bottom in 0f..1f)
        require(left < right && top < bottom)
    }
}

data class CameraTimestamp(val nanoseconds: Long, val domain: NativeTimestampDomain) {
    init { require(nanoseconds >= 0) }
    /** Decimal wire representation preserves all 64 bits in Dart/Web JSON consumers. */
    fun toWireValue(): String = nanoseconds.toString()
}

data class StableCameraEventId(val sessionId: String, val sequenceNumber: Long) {
    init { require(sessionId.isNotBlank() && sequenceNumber > 0) }
    val value: String get() = "$sessionId:$sequenceNumber"
}

enum class NativePhotoAvailability { NOT_REQUESTED, PENDING, READY, PARTIAL, UNAVAILABLE, NOT_IMPLEMENTED }
enum class NativeEventOrigin { LIVE, SIMULATED }

sealed interface NativeCameraNotificationV2 {
    val schemaVersion: Int
    val origin: NativeEventOrigin

    data class CrossingDetected(
        override val origin: NativeEventOrigin,
        val event: CrossingEventV2,
        override val schemaVersion: Int = 2,
    ) : NativeCameraNotificationV2

    data class PhotoAvailable(
        val eventId: String,
        val photo: NativePhotoReference,
        override val origin: NativeEventOrigin,
        override val schemaVersion: Int = 2,
    ) : NativeCameraNotificationV2

    data class StateChanged(
        val state: NativeCameraState,
        val detail: String?,
        override val origin: NativeEventOrigin = NativeEventOrigin.LIVE,
        override val schemaVersion: Int = 2,
    ) : NativeCameraNotificationV2

    data class Failure(
        val code: NativeFailureCode,
        val message: String,
        val recoverable: Boolean,
        override val origin: NativeEventOrigin = NativeEventOrigin.LIVE,
        override val schemaVersion: Int = 2,
    ) : NativeCameraNotificationV2

    data class SessionEnded(
        val sessionId: String,
        val reason: String,
        override val origin: NativeEventOrigin,
        override val schemaVersion: Int = 2,
    ) : NativeCameraNotificationV2
}

/** Schema V2 adds stable source identity, confirmation time and explicit display/photo status. */
data class CrossingEventV2(
    val schemaVersion: Int = 2,
    val eventId: String,
    val sessionId: String,
    val deviceId: String,
    val sequenceNumber: Long,
    val sourceTimestamp: CameraTimestamp,
    val crossingTimestampNs: Long? = null,
    val confirmationSensorTimestampNs: Long? = null,
    val confirmationElapsedRealtimeNs: Long?,
    val estimatedUtcEpochMs: Long?,
    val timestampUncertaintyNs: Long?,
    val detector: String,
    val tracking: String,
    val trackIdTemporary: Long?,
    val confidence: Double?,
    val crossingPoint: NormalizedCrossingPoint,
    val positionAlongSegment: Double?,
    val geometricDirection: NativeCrossingDirection,
    val predominantImageDirection: NativeCrossingDirection,
    val classification: NativeCrossingClassification,
    val uncertaintyReason: String?,
    val photoAvailability: NativePhotoAvailability,
    val photoReferences: List<NativePhotoReference>,
    val engineVersion: String,
    val origin: NativeEventOrigin,
) {
    init {
        require(schemaVersion == 2)
        require(eventId == StableCameraEventId(sessionId, sequenceNumber).value)
        require(deviceId.isNotBlank() && detector.isNotBlank() && tracking.isNotBlank() && engineVersion.isNotBlank())
        require(confirmationElapsedRealtimeNs == null || confirmationElapsedRealtimeNs >= 0)
        require(crossingTimestampNs == null || crossingTimestampNs >= 0)
        require(confirmationSensorTimestampNs == null || confirmationSensorTimestampNs >= 0)
        require(estimatedUtcEpochMs == null || estimatedUtcEpochMs >= 0)
        require(timestampUncertaintyNs == null || timestampUncertaintyNs >= 0)
        require(trackIdTemporary == null || trackIdTemporary > 0)
        require(confidence == null || confidence in 0.0..1.0)
        require(positionAlongSegment == null || positionAlongSegment in 0.0..1.0)
        require(photoReferences.all { it.eventId == eventId })
    }
}
