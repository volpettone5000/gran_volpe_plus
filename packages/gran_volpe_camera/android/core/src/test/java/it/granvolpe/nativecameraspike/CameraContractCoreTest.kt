package it.granvolpe.nativecameraspike

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CameraContractCoreTest {
    @Test fun extractedSchedulerAndTrackerAreCallableFromSharedModule() {
        val admission = AiSchedulerPolicy.admit(AiSchedulerMode.LATEST_FRAME, 100, 0, 50, false)
        assertEquals(true, admission.accepted)
        val tracker = AiPersonTrackingCore()
        val update = tracker.update(
            listOf(AiPersonDetection(NormalizedZone(.3f, .2f, .5f, .8f), .9f,
                PersonDetectionConstants.PERSON_COCO_CATEGORY_ID)),
            1_000_000_000L,
            FinishLine.FRONT,
        )
        assertEquals(1, update.observations.size)
    }

    @Test fun eventIdIsStableForSessionAndSequence() {
        assertEquals("session-1:42", StableCameraEventId("session-1", 42).value)
    }

    @Test fun timestampWireValueRetainsUnsignedDecimalPrecisionOfLong() {
        val timestamp = CameraTimestamp(9_223_372_036_854_775_000L, NativeTimestampDomain.ANDROID_SENSOR_UNKNOWN)
        assertEquals("9223372036854775000", timestamp.toWireValue())
    }

    @Test fun newEventKeepsUnknownClockUnconverted() {
        val session = "session-1"
        val event = CrossingEventV2(
            eventId = StableCameraEventId(session, 1).value,
            sessionId = session,
            deviceId = "android-local",
            sequenceNumber = 1,
            sourceTimestamp = CameraTimestamp(9_000_000L, NativeTimestampDomain.ANDROID_SENSOR_UNKNOWN),
            crossingTimestampNs = 9_050_000L,
            confirmationSensorTimestampNs = 9_100_000L,
            confirmationElapsedRealtimeNs = 9_100_000L,
            estimatedUtcEpochMs = null,
            timestampUncertaintyNs = null,
            detector = "EfficientDet-Lite0 INT8",
            tracking = "H",
            trackIdTemporary = 8,
            confidence = .84,
            crossingPoint = NormalizedCrossingPoint(.4f, .75f),
            positionAlongSegment = .5,
            geometricDirection = NativeCrossingDirection.TOP_TO_BOTTOM,
            predominantImageDirection = NativeCrossingDirection.TOP_TO_BOTTOM,
            classification = NativeCrossingClassification.CONFIRMED_MOTION,
            uncertaintyReason = null,
            photoAvailability = NativePhotoAvailability.PENDING,
            photoReferences = emptyList(),
            engineVersion = "2.7-spike",
            origin = NativeEventOrigin.SIMULATED,
        )
        assertNull(event.estimatedUtcEpochMs)
        assertEquals("9000000", event.sourceTimestamp.toWireValue())
        assertEquals(9_050_000L, event.crossingTimestampNs)
        assertEquals(9_100_000L, event.confirmationSensorTimestampNs)
    }
}
