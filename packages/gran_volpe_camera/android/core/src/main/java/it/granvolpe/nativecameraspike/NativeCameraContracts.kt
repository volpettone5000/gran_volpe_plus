package it.granvolpe.nativecameraspike

/** Versioned, UI-independent contract intended for a future local Flutter plugin. */
const val CROSSING_EVENT_SCHEMA_V1 = 1

enum class NativeCameraState { UNINITIALIZED, READY, PREVIEWING, DETECTING, STOPPING, ERROR, DISPOSED }
enum class NativeTimestampDomain { ANDROID_SENSOR_REALTIME, ANDROID_SENSOR_UNKNOWN, ANDROID_ELAPSED_REALTIME }
enum class NativeCrossingDirection { LEFT_TO_RIGHT, RIGHT_TO_LEFT, TOP_TO_BOTTOM, BOTTOM_TO_TOP, UNKNOWN }
enum class NativeCrossingClassification { CONFIRMED_MOTION, POSSIBLE_GROUP, UNCERTAIN }
enum class NativeAiTrackState { TENTATIVE, CONFIRMED, TEMPORARILY_LOST, TERMINATED }
enum class NativeAiReferencePoint { BOTTOM_CENTER, LOWER_BODY, TORSO_ESTIMATE }
enum class NativeFailureCode { PERMISSION, CAMERA_UNAVAILABLE, INVALID_CONFIGURATION, CAMERA_ERROR, STORAGE, LIFECYCLE, INTERNAL }

data class NormalizedCrossingPoint(val x: Float, val y: Float) {
    init { require(x in 0f..1f && y in 0f..1f) }
}

data class NativeAiTrackObservation(
    val trackId:Long,val sourceTimestampNs:Long,val bounds:NormalizedZone,val confidence:Double,
    val state:NativeAiTrackState,val predicted:Boolean,val reference:NormalizedCrossingPoint,
    val trajectory:List<NormalizedCrossingPoint>,val velocityXPerSecond:Double,val velocityYPerSecond:Double
) { init { require(trackId>0 && sourceTimestampNs>=0 && confidence in 0.0..1.0);require(trajectory.size<=16) } }
data class NativeAiTrackingUpdate(
    val sessionId:String,val sourceTimestampNs:Long,val referencePoint:NativeAiReferencePoint,
    val rawDetections:Int,val candidateDetections:Int,val confirmedPeople:Int,val lostTracks:Int,
    val detectionsPerSecond:Double,val latencyMeanMs:Double,val latencyP95Ms:Double,val tracks:List<NativeAiTrackObservation>
) { init { require(sessionId.isNotBlank() && sourceTimestampNs>=0 && tracks.size<=32) } }

data class NativeFinishLineConfiguration(
    val regionOfInterest: NormalizedZone,
    val finishLine: FinishLine,
    val validSide: Int
) { init { require(validSide == -1 || validSide == 1) } }

data class NativeCameraConfiguration(
    val requestedWidth: Int = 1280,
    val requestedHeight: Int = 720,
    val requestedFps: Int = 30,
    val photoBufferDurationMs: Long = 1_000,
    val photoBufferBytes: Long = 64L * 1024 * 1024,
    val minimumPerformanceMode: Boolean = false
) {
    init {
        require(requestedWidth > 0 && requestedHeight > 0)
        require(requestedFps > 0)
        require(photoBufferDurationMs > 0 && photoBufferBytes > 0)
    }
}

data class NativePhotoReference(
    val photoId: String,
    val eventId: String,
    val frameId: Long,
    val sensorTimestampNs: Long,
    val requestedOffsetMs: Int,
    /** Opaque local URI/token. Never assume a filesystem path is portable to Dart. */
    val localReference: String,
    val mimeType: String = "image/jpeg"
)

/** A crossing is emitted immediately; photoReferences can be empty and arrive later. */
data class CrossingEventV1(
    val schemaVersion: Int = CROSSING_EVENT_SCHEMA_V1,
    val eventId: String,
    val sessionId: String,
    val sensorTimestampNs: Long,
    val timestampDomain: NativeTimestampDomain,
    val monotonicTimestampNs: Long?,
    val timestampUncertaintyNs: Long?,
    val direction: NativeCrossingDirection,
    val crossingPoint: NormalizedCrossingPoint,
    val trackIds: List<Long>,
    val classification: NativeCrossingClassification,
    val confidence: Double?,
    val uncertaintyReason: String?,
    val photoReferences: List<NativePhotoReference> = emptyList(),
    val engineVersion: String
) {
    init {
        require(schemaVersion > 0)
        require(eventId.isNotBlank() && sessionId.isNotBlank() && engineVersion.isNotBlank())
        require(sensorTimestampNs >= 0)
        require(monotonicTimestampNs == null || monotonicTimestampNs >= 0)
        require(timestampUncertaintyNs == null || timestampUncertaintyNs >= 0)
        require(confidence == null || confidence in 0.0..1.0)
        require(photoReferences.all { it.eventId == eventId })
    }
}

data class NativeSessionStatistics(
    val sessionId: String,
    val elapsedNs: Long,
    val receivedFrames: Long,
    val processedFrames: Long,
    val droppedFrames: Long,
    val sensorP95Ns: Long?,
    val effectiveFps: Double,
    val detectedEvents: Int,
    val pendingPhotos: Int
)

data class NativeClockCorrelation(
    val sensorDomain: NativeTimestampDomain,
    val sensorTimestampNs: Long,
    val nativeElapsedRealtimeNs: Long?,
    val wallClockUtcEpochMs: Long,
    val uncertaintyNs: Long?
)

sealed interface NativeCameraEvent {
    data class StateChanged(val state: NativeCameraState, val detail: String? = null) : NativeCameraEvent
    data class CrossingDetected(val event: CrossingEventV1) : NativeCameraEvent
    data class PersonTrackingUpdated(val value:NativeAiTrackingUpdate) : NativeCameraEvent
    data class PhotoAvailable(val eventId: String, val photo: NativePhotoReference) : NativeCameraEvent
    data class EventNeedsReview(val event: CrossingEventV1) : NativeCameraEvent
    data class Failure(val code: NativeFailureCode, val message: String, val recoverable: Boolean) : NativeCameraEvent
    data class Statistics(val value: NativeSessionStatistics) : NativeCameraEvent
}

sealed interface NativeCommandResult<out T> {
    data class Success<T>(val value: T) : NativeCommandResult<T>
    data class Failure(val code: NativeFailureCode, val message: String, val recoverable: Boolean) : NativeCommandResult<Nothing>
}

fun interface NativeCameraEventListener { fun onEvent(event: NativeCameraEvent) }
fun interface NativeCommandCallback<T> { fun complete(result: NativeCommandResult<T>) }

/** No Android View, Flutter type, race identity, lap, or persistence dependency. */
interface NativeCameraService {
    fun addListener(listener: NativeCameraEventListener): AutoCloseable
    fun initializeCamera(callback: NativeCommandCallback<Unit>)
    fun configureCamera(configuration: NativeCameraConfiguration, callback: NativeCommandCallback<Unit>)
    fun configureFinishLine(configuration: NativeFinishLineConfiguration, callback: NativeCommandCallback<Unit>)
    fun startPreview(callback: NativeCommandCallback<Unit>)
    fun startDetection(callback: NativeCommandCallback<String>)
    fun stopDetection(callback: NativeCommandCallback<NativeSessionStatistics>)
    fun getSessionStatistics(): NativeSessionStatistics?
    fun getDetectedEvents(): List<CrossingEventV1>
    fun getEventPhotos(eventId: String): List<NativePhotoReference>
    fun getClockCorrelation(): NativeClockCorrelation?
    fun dispose(callback: NativeCommandCallback<Unit>)
}

