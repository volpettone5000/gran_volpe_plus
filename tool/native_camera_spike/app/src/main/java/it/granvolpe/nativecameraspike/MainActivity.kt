package it.granvolpe.nativecameraspike

import android.app.AlertDialog
import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.Matrix
import android.graphics.YuvImage
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Debug
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.SeekBar
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.ComponentActivity
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.core.*
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.camera.view.transform.ImageProxyTransformFactory
import androidx.camera.view.transform.CoordinateTransform
import androidx.camera.view.transform.OutputTransform
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.Executors
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.abs

class MainActivity : ComponentActivity() {
    private enum class AppScreen { CONFIGURATION, DETECTION, RESULTS }
    @Volatile private var currentScreen=AppScreen.CONFIGURATION
    private lateinit var preview: PreviewView
    private lateinit var previewFrame: FrameLayout
    private lateinit var appRoot: LinearLayout
    private lateinit var motionOverlay: MotionOverlayView
    private lateinit var aiOverlay: AiPersonOverlayView
    private lateinit var engineQuick: Button
    private lateinit var aiDetector: AiPersonDetector
    private lateinit var arrivalCueRouter: ArrivalCueRouter
    @Volatile private var toneGenerator:ToneGenerator?=null
    private val aiHistoryLock=Any()
    private val aiFrameHistory=ArrayDeque<AiFrameResult>()
    @Volatile private var useAiPersonEngine = true
    private lateinit var panel: TextView
    private lateinit var operatorStatus: TextView
    private lateinit var photoProfileQuick: Button
    private lateinit var overlayQuick: Button
    private lateinit var cameraPositionQuick: Button
    private lateinit var referenceQuick: Button
    private lateinit var image: ImageView
    private lateinit var resolution: Spinner
    private lateinit var mode: Spinner
    private lateinit var aiRateSpinner: Spinner
    private var aiDesiredHz=8
    private lateinit var fps: Spinner
    private lateinit var offset: Spinner
    private lateinit var duration: Spinner
    private lateinit var bufferType: Spinner
    private lateinit var memory: EditText
    private lateinit var roi: EditText
    private lateinit var motionControls: LinearLayout
    private lateinit var quickMotion: LinearLayout
    private lateinit var viewModeRow: LinearLayout
    private lateinit var settingsContainer: LinearLayout
    private lateinit var settingsScroll: ScrollView
    private lateinit var finishGeometryBody: LinearLayout
    private lateinit var resultActions: LinearLayout
    private lateinit var operationButtons: LinearLayout
    private lateinit var captureButtons: LinearLayout
    private lateinit var trialPresetButton:Button
    private lateinit var retryCameraButton: Button
    private lateinit var photoOffsets: EditText
    private lateinit var photoProfile: Spinner
    private lateinit var storageLimit: EditText
    private lateinit var hardwarePanel: TextView
    private lateinit var diagnosticsToggle: CheckBox
    private lateinit var minPerformanceToggle:CheckBox
    private lateinit var configureFinishLineButton: Button
    private lateinit var confirmFinishLineButton: Button
    private lateinit var directionSpinner: Spinner
    private lateinit var visualizationSpinner:Spinner
    private lateinit var detectionProfileSpinner:Spinner
    private lateinit var sensitivityInput:EditText
    private lateinit var minimumAreaInput:EditText
    private lateinit var confirmationFramesInput:EditText
    private lateinit var lowerReferenceInput:EditText
    private lateinit var hysteresisInput:EditText
    private lateinit var sampleStepSpinner:Spinner
    private lateinit var confirmationTimeText:TextView
    private lateinit var startButton: Button
    private lateinit var stopButton: Button
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private val acquisitionHealthMonitor = AcquisitionHealthMonitor()
    private val acquisitionTrace = AcquisitionPipelineTraceStore(4096)
    private val acquisitionHealthHandler = Handler(Looper.getMainLooper())
    @Volatile private var acquisitionAlertEnabled = false
    private var lastAcquisitionAlertNs = 0L
    private var lastHealthUiState=AcquisitionHealthState.STOPPED
    private val captureResultElapsedByTimestamp = HashMap<Long, Long>()
    private val healthTick = object : Runnable {
        override fun run() {
            if (!active || sessionState != SessionLifecycleState.RUNNING || sessionMode != 5) return
            val now = SystemClock.elapsedRealtimeNanos()
            val health = acquisitionHealthMonitor.poll(now)
            updateAcquisitionHealthUi(health)
            acquisitionHealthHandler.postDelayed(this, 250L)
        }
    }
    private val jpegExecutor = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, java.util.concurrent.PriorityBlockingQueue(), ThreadPoolExecutor.AbortPolicy())
    private val photoScheduler = ScheduledThreadPoolExecutor(1)
    private val eventIoExecutor = Executors.newSingleThreadExecutor()
    private val eventSavePending = AtomicBoolean(false)
    private val eventSaveDirty = AtomicBoolean(false)
    private val diagnosticYCaptureNextSession = AtomicBoolean(false)
    private val photoSlots = BoundedRequestGate(30)
    private val jpegTaskSlots = BoundedRequestGate(JpegQueuePolicy.CAPACITY)
    private val accessoryJpegSlots = BoundedRequestGate(JpegQueuePolicy.ACCESSORY_LIMIT)
    private val detector = MotionDetector()
    private val motionDiagnosticsByTimestamp = ConcurrentHashMap<Long, MotionFrameDiagnostic>()
    private val motionDiagnosticTimestampOrder = ConcurrentLinkedQueue<Long>()
    private val motionAnalysisNs = ArrayDeque<Long>()
    private val eventLock = Any()
    private val events = ArrayList<StoredMotionEvent>()
    private val eventSequence = AtomicLong()
    private val arrivalFeedbackGeneration = AtomicLong()
    @Volatile private var sessionStartEventSequence=0L
    private val candidateEvents = AtomicLong(); private val confirmedEvents = AtomicLong(); private val ambiguousEvents = AtomicLong()
    private val uncertainEvents = AtomicLong(); private val singleEvents = AtomicLong()
    private val imageRequests = AtomicLong(); private val imagesObtained = AtomicLong(); private val missingImages = AtomicLong()
    private val maxJpegDepth = AtomicInteger()
    private val jpegRejectedCenter = AtomicLong(); private val jpegRejectedAccessory = AtomicLong()
    private val centerPhotoFailed = AtomicLong(); private val accessoryPhotoFailed = AtomicLong(); private val jpegReusedCount = AtomicLong()
    private val jpegWaitTotalNs = AtomicLong(); private val jpegWaitMaxNs = AtomicLong(); private val jpegWaitSamples = AtomicLong()
    private val protectedFrameRefs = HashMap<Long, Pair<Int, Int>>()
    private val protectedFrameBytes = AtomicLong()
    private val droppedMotionRegions = AtomicLong()
    private data class AnalyzerSessionDiagnostics(
        val dropReasons:Map<String,AtomicLong> = listOf("image","geometry","detector","buffer_copy","buffer_insert","proxy_close","unexpected").associateWith { AtomicLong() },
        val detectorCalls:AtomicLong=AtomicLong(),val detectorReturns:AtomicLong=AtomicLong(),val ringFramesInserted:AtomicLong=AtomicLong(),
        val proxiesClosed:AtomicLong=AtomicLong(),val lateProxiesClosed:AtomicLong=AtomicLong(),
        val staleCallbacks:AtomicLong=AtomicLong(),val callbacksAfterStop:AtomicLong=AtomicLong(),
        @Volatile var lastFailure:String="none",@Volatile var frozen:Boolean=false
    )
    @Volatile private var analyzerSessionDiagnostics=AnalyzerSessionDiagnostics()
    private var startSensorTimestampNs = 0L
    @Volatile private var activeSessionId=java.util.UUID.randomUUID().toString()
    @Volatile private var sessionStartedUtcMs=System.currentTimeMillis()
    @Volatile private var diagnosticViewMode=DiagnosticVisualMode.NORMALE
    @Volatile private var lastObservedCrop=NormalizedCrop.FULL
    @Volatile private var lastObservedRotation=0
    @Volatile private var lastMaskBuildNs=0L
    private var latestMotionResult: MotionFrameResult? = null
    private var lastMotionOverlayUpdateNs = 0L
    private var lastDetailRenderNs = 0L
    private var lastMotionStatsUpdateNs = 0L
    private var detailedDiagnostics = true
    private var minimumPerformanceMode = false
    @Volatile private var sessionMotionConfig:MotionConfig?=null
    @Volatile private var sessionBufferDurationMs=1000L
    @Volatile private var sessionBufferMaxBytes=64L*1024*1024
    @Volatile private var sessionPreviewScaleTypeName="FILL_CENTER"
    @Volatile private var sessionGeometrySamples=ConcurrentHashMap.newKeySet<String>()
    @Volatile private var sessionMode=3
    private var autoDetecting = false
    @Volatile private var stopping = false
    @Volatile private var sessionState = SessionLifecycleState.IDLE
    private val sessionLifecycle=SessionLifecycleMachine()
    @Volatile private var sessionGeneration=0L
    @Volatile private var forceCloseAction:(()->Unit)?=null
    @Volatile private var acquisitionUnbound = false
    @Volatile private var cachedMotionStats: Percentiles? = null
    @Volatile private var activePhotoOffsets = listOf(-300,-150,0,150,300)
    @Volatile private var activeStorageLimitMiB = 512L
    private var lineAxis = MotionLineAxis.VERTICAL
    private var lineDirection = MotionDirection.BOTH
    private var linePosition = .5f
    private var cameraPositionMode=CameraPositionMode.FRONTALE
    private var crossingMode=CrossingMode.VALID_DIRECTION
    private var lineConfirmed=false
    private var lineEditing=false
    private var restoringOperatorConfig=false
    private var applyingDetectionProfile=false
    private var savedGeometrySignature:String?=null
    private val preferences by lazy { getSharedPreferences("finish-line-config-v2",Context.MODE_PRIVATE) }
    @Volatile private var configuredReplayDurationSeconds=0
    @Volatile private var recordReplayRgbInputs=false
    @Volatile private var recordReplayColorFrames=false
    @Volatile private var replayColorFps=15
    @Volatile private var replayRecorder:ContinuousReplayRecorder?=null
    private val trialPresetState by lazy { getSharedPreferences("camera-trial-preset-v1",Context.MODE_PRIVATE) }
    @Volatile private var replayDurationRemainingSeconds=0
    private val encodedPhotos = ConcurrentHashMap<Long, StoredEncoding>()
    private data class StoredEncoding(val file: File, val jpegNs: Long)
    private data class StoredPhoto(
        val offsetMs: Int, val requestedTimestampNs: Long, val frameId: Long, val frameTimestampNs: Long,
        val effectiveOffsetMs: Double, val errorMs: Double, val jpegNs: Long, val file: File, val reused: Boolean = false,
        val diagnostic: MotionFrameDiagnostic? = null,val jpegCompletedElapsedNs:Long=0,val purpose:PhotoPurpose=PhotoPurpose.PASSAGE
    )
    private data class StoredPhotoRequest(
        val offsetMs: Int, val requestedTimestampNs: Long, var selectedTimestampNs: Long? = null,
        var frameId: Long? = null, var effectiveOffsetMs: Double? = null, var errorMs: Double? = null,
        var status: PhotoRequestStatus = PhotoRequestStatus.WAITING, var reason: PhotoFailureReason? = null,
        var jpegNs: Long? = null, var reused: Boolean = false
    )
    private data class TrialExportProgress(val dialog:AlertDialog,val message:TextView,val bar:ProgressBar)
    private data class StoredMotionEvent(
        val sequence: Long, val source: MotionEvent, val relativeNs: Long, val kind: String,
        val direction: MotionDirection, val intensity: Double, val regionCount: Int, val ambiguous: Boolean,
        val photos: MutableList<StoredPhoto> = mutableListOf(), val requests: MutableList<StoredPhotoRequest> = mutableListOf(), var missing: Int = 0,
        val photoProfile: String = "STANDARD",val confirmationTimestampNs:Long=source.secondFrameTimestampNs,
        var arrivalRank:Int=0,var orderUncertain:Boolean=false,val sessionId:String="legacy",val sessionStartedUtcMs:Long=0,
        val crossingId:String?=null
    )
    private data class AutoPhotoTask(val event: StoredMotionEvent, val request: StoredPhotoRequest, val lease: FrameLease, val requestedAt: Long)
    private data class PrioritizedJpegTask(val priority: Int, val sequence: Long, val enqueuedNs: Long, val action: () -> Unit, val release: () -> Unit, val waited: (Long) -> Unit) : Runnable, Comparable<PrioritizedJpegTask> {
        override fun run() { waited((SystemClock.elapsedRealtimeNanos()-enqueuedNs).coerceAtLeast(0)); try { action() } finally { release() } }
        override fun compareTo(other: PrioritizedJpegTask) = compareValuesBy(this, other, PrioritizedJpegTask::priority, PrioritizedJpegTask::sequence)
    }
    private val eventImageDirectory: File by lazy { File(filesDir, "motion-events").apply { mkdirs() } }
    private val sessionFileToken = System.currentTimeMillis()
    private val frames = FrameRingBuffer(1_000_000_000L, 64L * 1024 * 1024)
    private val frameId = AtomicLong()
    private val requestId = AtomicLong()
    private val simulationId = AtomicLong()
    private val statsLock = Any()
    private val captureFrameByTimestamp = ConcurrentHashMap<Long, Long>()
    private val captureTimestampOrder = ConcurrentLinkedQueue<Long>()
    private val deliveredSensorTimestamps = ConcurrentHashMap.newKeySet<Long>()
    private val deliveredTimestampOrder = ConcurrentLinkedQueue<Long>()
    private val temporalGaps = ArrayDeque<TemporalGap>()
    private val jpegBusy = AtomicBoolean(false)
    private val sensorIntervals = ArrayDeque<Long>()
    private val callbackIntervals = ArrayDeque<Long>()
    private val sensorAnalyzerDelays = ArrayDeque<Long>()
    private var prevSensor = 0L; private var prevCallback = 0L
    private var previousCopyNs = 0L; private var previousProxyHoldNs = 0L
    private var captureResults = 0L; private var captureCorrelated = 0L; private var lastAnalyzerCaptureFrame = -1L
    private var captureFrameHoles = 0L; private var ringLockWaitNs = 0L; private var longGapCount = 0L
    private var received = 0L; private var processed = 0L; private var completed = 0L; private var appDrops = 0L
    @Volatile private var active = false
    private var sessionStart = 0L; private var lastUi = 0L
    private var aiBenchWindowStartNs=0L; private var aiBenchCameraFrames=0L
    private var aiBenchPrevSubmitted=0L; private var aiBenchPrevCompleted=0L; private var aiBenchPrevRateSkipped=0L; private var aiBenchPrevBusySkipped=0L
    private var frozenDurationNs = 0L
    private var startProcessed = 0L
    private var frozenProcessed = 0L
    @Volatile private var finalSessionSnapshot:FrozenSessionSnapshot?=null
    @Volatile private var lastExportUri: Uri? = null
    @Volatile private var lastExportMime: String? = null
    @Volatile private var lastExportSizeBytes=0L
    @Volatile private var stopRequestedElapsedNs = 0L
    @Volatile private var lastLumaMean = Double.NaN
    private var actualSize = "—"; private var previewSize = "—"; private var requestedFps = "Auto"; private var fpsRanges = "—"; private var timestampSource = "—"
    private var appliedFps = "Auto (CameraX)"; @Volatile private var observedFps = "in attesa di CaptureResult"
    private val jpegResults = mutableListOf<String>(); private val stressResults = mutableListOf<String>()
    private var lastJpeg: File? = null
    private var cameraProvider: ProcessCameraProvider? = null
    @Volatile private var previewOutputTransform:OutputTransform?=null
    @Volatile private var sessionPreviewOutputTransform:OutputTransform?=null
    @Volatile private var sessionPreviewTransformReady=false
    // The Y plane is consumed in ImageProxy buffer coordinates (native width/height).
    // Keep the OutputTransform in that same unrotated coordinate system; rotation is
    // already represented by PreviewView's transform and must not be applied twice.
    private val imageProxyTransformFactory=ImageProxyTransformFactory().apply { setUsingCropRect(true);setUsingRotationDegrees(FrameCoordinateContract.IMAGE_PROXY_TRANSFORM_USES_ROTATION_DEGREES) }
    @Volatile private var cameraSensorOrientation:Int?=null
    @Volatile private var cameraTargetRotation:Int=android.view.Surface.ROTATION_0
    @Volatile private var viewPortDescription="not-ready"
    @Volatile private var sensorToElapsedOffsetNs = 0L
    @Volatile private var sourceRealtime = false

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { if (it) initializeCamera() else status("Permesso camera necessario") }
    private val cameraTransitions=ConcurrentLinkedQueue<String>()
    @Volatile private var previewRecoveryAttempts=0
    @Volatile private var previewRecoveryGeneration=0L
    private fun recordCameraTransition(value:String) {
        val entry="${SystemClock.elapsedRealtime()}ms $value"
        cameraTransitions.add(entry);while(cameraTransitions.size>80) cameraTransitions.poll()
        android.util.Log.i("GranVolpeCamera",entry)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        makeUi()
        trialPresetButton.text=if(trialPresetState.getBoolean("active",false)) "AI\nATTIVO" else "COLLAUDO AI"
        useAiPersonEngine=preferences.getBoolean("aiPersonEngine",true)
        engineQuick.text=if(useAiPersonEngine) "MOTORE\nAI PERSONE" else "MOTORE\nCLASSICO"
        if(::referenceQuick.isInitialized) referenceQuick.text=quickReferenceLabel(runCatching { AiReferenceMode.valueOf(preferences.getString("aiReferenceMode",AiReferenceMode.BOTTOM_CENTER.name)!!) }.getOrDefault(AiReferenceMode.BOTTOM_CENTER))
        aiOverlay.visibility=if(useAiPersonEngine) View.VISIBLE else View.GONE
        motionOverlay.visibility=View.VISIBLE
        arrivalCueRouter=ArrivalCueRouter { double,volume ->
            runOnUiThread {
                toneGenerator?.release()
                toneGenerator=runCatching { ToneGenerator(AudioManager.STREAM_MUSIC,volume.coerceAtLeast(1)) }.getOrNull()
                toneGenerator?.startTone(ToneGenerator.TONE_PROP_BEEP,120)
                if(double) android.os.Handler(mainLooper).postDelayed({ toneGenerator?.startTone(ToneGenerator.TONE_PROP_BEEP,120) },210)
            }
        }
        arrivalCueRouter.enabled=preferences.getBoolean("arrivalSoundEnabled",true)
        arrivalCueRouter.doubleBeepEnabled=preferences.getBoolean("arrivalDoubleBeep",true)
        arrivalCueRouter.volumePercent=preferences.getInt("arrivalSoundVolume",70)
        acquisitionAlertEnabled=preferences.getBoolean("acquisitionHealthAlert",false)
        aiDetector=AiPersonDetector(this,{ result ->
            replayRecorder?.takeIf { it.recording }?.let { recorder ->
                val raw=org.json.JSONArray();result.diagnostics.forEach { d -> raw.put(org.json.JSONObject()
                    .put("classCategoryId",d.detection.classId).put("confidence",d.detection.confidence.toDouble())
                    .put("box",org.json.JSONArray(listOf(d.detection.bounds.left,d.detection.bounds.top,d.detection.bounds.right,d.detection.bounds.bottom)))
                    .put("disposition",d.disposition.name).put("reason",d.reason)) }
                recorder.recordJsonLine("detections.jsonl",org.json.JSONObject().put("frameId",result.frameId)
                    .put("sourceTimestampNs",result.timestampNs).put("completionElapsedRealtimeNs",result.inferenceCompletedElapsedNs)
                    .put("sourceWidth",result.sourceWidth).put("sourceHeight",result.sourceHeight)
                    .put("coordinateTransformEncoding","NORMALIZED_VIEWPORT_V2")
                    .put("previewToImage",org.json.JSONArray(listOf(result.transform.scaleX,result.transform.skewX,result.transform.translateX,result.transform.skewY,result.transform.scaleY,result.transform.translateY)))
                    .put("rawDetectionCount",result.rawDetectionCount).put("detections",raw).toString(),result.rawDetectionCount)
                val tracks=org.json.JSONArray();result.people.forEach { p -> tracks.put(org.json.JSONObject()
                    .put("trackId",p.trackId).put("confidence",p.confidence.toDouble()).put("state",p.state.name)
                    .put("origin",if(p.predicted) "PREDICTED" else "AI").put("box",org.json.JSONArray(listOf(p.bounds.left,p.bounds.top,p.bounds.right,p.bounds.bottom)))
                    .put("reference",p.stableReference?.let { org.json.JSONArray(listOf(it.x,it.y)) } ?: org.json.JSONObject.NULL)
                    .put("velocity",org.json.JSONArray(listOf(p.velocityX,p.velocityY))).put("trajectory",org.json.JSONArray(p.trajectory.map { org.json.JSONArray(listOf(it.x,it.y)) }))
                    .put("referenceAnomaly",p.referenceAnomaly ?: org.json.JSONObject.NULL)) }
                recorder.recordJsonLine("tracking.jsonl",org.json.JSONObject().put("frameId",result.frameId).put("sourceTimestampNs",result.timestampNs)
                    .put("completionElapsedRealtimeNs",result.inferenceCompletedElapsedNs).put("tracks",tracks).toString())
                result.crossings.forEach { c -> recorder.recordJsonLine("crossings.jsonl",org.json.JSONObject()
                    .put("crossingId","${recorder.sessionId}:${c.eventId}").put("trackId",c.trackId).put("sourceTimestampNs",c.timestampNs)
                    .put("firstTimestampNs",c.firstTimestampNs).put("secondTimestampNs",c.secondTimestampNs).put("direction",c.direction.name)
                    .put("accepted",true).put("uncertain",c.uncertain).put("reason",c.uncertaintyReason ?: "confirmed")
                    .put("point",org.json.JSONArray(listOf(c.crossingPoint.x,c.crossingPoint.y))).toString()) }
            }
            runOnUiThread {
                if(useAiPersonEngine) {
                    aiOverlay.finishLine=detector.config.finishLine
                    aiOverlay.referenceMode=aiDetector.trackingConfig.referenceMode
                    aiOverlay.torsoPercent=aiDetector.trackingConfig.torsoPercent
                    aiOverlay.update(result)
                    aiDetector.markOverlayUpdated(result.frameId,activeSessionId,SystemClock.elapsedRealtimeNanos())
                    if(active && sessionState==SessionLifecycleState.RUNNING) synchronized(aiHistoryLock) { aiFrameHistory.addLast(result);while(aiFrameHistory.size>500)aiFrameHistory.removeFirst() }
                    val elapsed=((SystemClock.elapsedRealtimeNanos()-sessionStart).coerceAtLeast(1L)/1e9).coerceAtLeast(.001)
                    val cameraFpsNow=if(active) synchronized(statsLock){received/elapsed} else 0.0
                    val aiFpsNow=aiDetector.counters().completed/elapsed
                    operatorStatus.text=operatorStatusSummary(cameraFpsNow,aiFpsNow)
                    updateAcquisitionHealthUi(acquisitionHealthMonitor.snapshot(SystemClock.elapsedRealtimeNanos()))
                    if(active && autoDetecting) result.crossings.forEach { crossing ->
                        acquisitionHealthMonitor.noteCrossing(SystemClock.elapsedRealtimeNanos())
                        val classification=if(crossing.uncertain) MotionClassification.UNCERTAIN else MotionClassification.SINGLE_PASS
                        val box=result.people.firstOrNull { it.trackId==crossing.trackId }?.bounds
                        val confirmationBox=box?.let { TimedTrackBox(it,TrackBoxOrigin.AI_OBSERVED,result.timestampNs,listOf(result.frameId),listOf(result.timestampNs)) }
                        val crossingBox=trackBoxAtTimestamp(crossing.trackId,crossing.timestampNs)
                        val motion=MotionEvent(crossing.eventId,crossing.timestampNs,crossing.firstTimestampNs,crossing.secondTimestampNs,
                            crossing.direction,crossing.confidence.toDouble(),1,crossing.uncertain,classification,
                            "ai_person_track_crossing",crossing.crossingPoint.x,crossing.crossingPoint.y,
                            listOf(crossing.trackId),TrackState.CROSSED,false,true,ReferencePointKind.LOWER_BODY_ESTIMATE,
                            if(crossing.distanceBefore<0) -1 else 1,if(crossing.distanceAfter<0) -1 else 1,
                            crossing.distanceBefore,crossing.distanceAfter,box,crossing.uncertaintyReason,crossingBox,confirmationBox)
                        acceptMotionEvent(motion,crossing.confirmedTimestampNs.takeIf { it>0L } ?: crossing.secondTimestampNs,"${activeSessionId}:${crossing.eventId}")
                        showArrivalFeedback(crossing.uncertain)
                        arrivalCueRouter.emit(crossing.eventId,if(crossing.uncertain) ArrivalCue.REVIEW else ArrivalCue.CONFIRMED)
                    }
                }
            }
        },{ error -> runOnUiThread { if(useAiPersonEngine) operatorStatus.text="AI non disponibile · $error · seleziona CLASSICO" } },{ detector.config.finishLine },
            runCatching { AiDetectorModel.valueOf(preferences.getString("aiDetectorModel",AiDetectorModel.SSD_MOBILENET_V1.name)!!) }.getOrDefault(AiDetectorModel.SSD_MOBILENET_V1))
        aiDetector.inferenceHz=preferences.getInt("aiInferenceHz",8).coerceIn(1,15)
        aiDetector.schedulerMode=runCatching { AiSchedulerMode.valueOf(preferences.getString("aiSchedulerMode",AiSchedulerMode.LEGACY_26.name)!!) }.getOrDefault(AiSchedulerMode.LEGACY_26)
        configuredReplayDurationSeconds=preferences.getInt("replayDurationSeconds",0).takeIf { it in setOf(0,30,60,120) } ?: 0
        recordReplayRgbInputs=preferences.getBoolean("replayRgbInputs",false)
        recordReplayColorFrames=preferences.getBoolean("replayColorFrames",false)
        replayColorFps=preferences.getInt("replayColorFps",15).takeIf { it in setOf(10,15,30) } ?: 15
        aiDetector.trackingConfig=AiTrackingConfig(
            createConfidence=preferences.getString("aiCreateConfidence",null)?.toFloatOrNull() ?: .60f,
            maintainConfidence=preferences.getString("aiMaintainConfidence",null)?.toFloatOrNull() ?: .35f,
            candidateConfidence=preferences.getString("aiCandidateConfidence",null)?.toFloatOrNull() ?: .20f,
            minArea=preferences.getString("aiMinArea",null)?.toFloatOrNull() ?: .002f,
            maxArea=preferences.getString("aiMaxArea",null)?.toFloatOrNull() ?: .95f,
            minHeight=preferences.getString("aiMinHeight",null)?.toFloatOrNull() ?: .035f,
            maxAspectRatio=preferences.getString("aiMaxAspect",null)?.toFloatOrNull() ?: 5f,
            maxTrackAgeNs=preferences.getLong("aiTrackRetentionMs",700).coerceIn(150,3000)*1_000_000L,
            confirmationHits=preferences.getInt("aiConfirmationHits",3).coerceIn(2,8),
            hysteresis=preferences.getString("aiHysteresis",null)?.toFloatOrNull() ?: .018f,
            stableSideHits=preferences.getInt("aiStableSideHits",2).coerceIn(1,5),
            maxCrossingIntervalNs=preferences.getLong("aiMaxCrossingIntervalMs",900).coerceIn(100,3000)*1_000_000L,
            referenceMode=runCatching { AiReferenceMode.valueOf(preferences.getString("aiReferenceMode","BOTTOM_CENTER")!!) }.getOrDefault(AiReferenceMode.BOTTOM_CENTER),
            torsoPercent=preferences.getString("aiTorsoPercent",null)?.toFloatOrNull() ?: .55f,
            globalAssignmentEnabled=preferences.getBoolean("aiGlobalAssignment",false),
            replayTentativeHistory=preferences.getBoolean("aiReplayTentativeHistory",false),
            visualTrackingEnabled=preferences.getBoolean("aiVisualTracking",false),
            tightReferenceOutlierGuardEnabled=preferences.getBoolean("aiTightReferenceOutlierGuard",false),
            byteTrackTwoStageEnabled=preferences.getBoolean("aiByteTrackTwoStage",false),
            lostTrackReassociationEnabled=preferences.getBoolean("aiLostTrackReassociation",false),
            edgeAdaptiveConfirmationEnabled=preferences.getBoolean("aiEdgeAdaptiveConfirmation",false),
            identityContinuityGuardEnabled=preferences.getBoolean("aiIdentityContinuityGuard",false))
        restoreOperatorConfig();configureDetectionProfileListener();loadEvents();sessionState=SessionLifecycleState.READY;sessionLifecycle.ready()
        if(hasPermission()) initializeCamera() else permission.launch(Manifest.permission.CAMERA)
    }

    /** Snapshot an observed box at a timestamp, or interpolate between adjacent observed boxes.
     * Predicted tracker boxes are excluded so an unavailable result stays explicitly unavailable. */
    private fun trackBoxAtTimestamp(trackId:Long,timestampNs:Long):TimedTrackBox? = synchronized(aiHistoryLock) {
        val samples=aiFrameHistory.flatMap { frame -> frame.people.map { person ->
            TrackBoxSample(person.trackId,frame.frameId,frame.timestampNs,person.bounds,person.predicted)
        } }
        TrackBoxSynchronizer.at(trackId,timestampNs,samples)
    }
    private fun hasPermission() = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun makeUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        appRoot = root
        previewFrame = FrameLayout(this)
        preview = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
        preview.addOnLayoutChangeListener { _,_,_,_,_,_,_,_,_ -> refreshPreviewOutputTransform() }
        preview.previewStreamState.observe(this) { streamState ->
            recordCameraTransition("PreviewStreamState=$streamState visible=${preview.visibility==View.VISIBLE} attached=${preview.isAttachedToWindow} size=${preview.width}x${preview.height}")
            if(streamState==PreviewView.StreamState.STREAMING) refreshPreviewOutputTransform()
            else { previewOutputTransform=null;if(preview.isAttachedToWindow&&preview.visibility==View.VISIBLE) schedulePreviewWatchdog() }
            if(streamState==PreviewView.StreamState.STREAMING) { previewRecoveryAttempts=0;previewRecoveryGeneration++ }
        }
        previewFrame.addView(preview, FrameLayout.LayoutParams(-1, -1))
        motionOverlay = MotionOverlayView(this) { next -> detector.config = next.copy(direction = MotionDirection.BOTH,crossingMode=crossingMode) }
        motionOverlay.onGeometryEditFinished={
            val error=FinishLineValidator.error(detector.config.zone,detector.config.finishLine)
            lineConfirmed=error==null
            operatorStatus.text=error ?: "Traguardo valido"
            if(::startButton.isInitialized) startButton.isEnabled=error==null
            if(::operationButtons.isInitialized && operationButtons.childCount>0) operationButtons.getChildAt(0).isEnabled=error==null && !active
            if(error!=null) Toast.makeText(this,error,Toast.LENGTH_LONG).show()
            if(error==null) saveOperatorConfig()
            if(::aiOverlay.isInitialized) aiOverlay.finishLine=detector.config.finishLine
        }
        motionOverlay.visibility = View.VISIBLE
        previewFrame.addView(motionOverlay, FrameLayout.LayoutParams(-1, -1))
        aiOverlay=AiPersonOverlayView(this).apply { visibility=View.GONE }
        previewFrame.addView(aiOverlay,FrameLayout.LayoutParams(-1,-1))
        root.addView(previewFrame, LinearLayout.LayoutParams(-1, dp(230)))
        operatorStatus = TextView(this).apply { textSize = 13f; text = "Pronto";maxLines=4;ellipsize=android.text.TextUtils.TruncateAt.END;setPadding(dp(8),dp(4),dp(8),dp(4));setOnClickListener {
            replayRecorder?.takeIf { it.recording }?.let { recorder -> recorder.finish();aiDetector.replayRecorder=null;Toast.makeText(this@MainActivity,"Arresto anticipato della registrazione replay",Toast.LENGTH_SHORT).show() }
        } }
        root.addView(operatorStatus)
        quickMotion=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL;visibility=View.GONE }
        cameraPositionQuick=Button(this).apply { text="POSIZIONE\nFRONTALE";textSize=10f;setOnClickListener { chooseCameraPosition() } }
        photoProfileQuick=Button(this).apply { text="PROFILO FOTOGRAFICO\nSTANDARD · 5 offset";textSize=10f;setOnClickListener {
            val labels=listOf("STANDARD · -300, -150, 0, +150, +300 ms","RAPIDO · -200, -100, 0, +100, +200 ms","SPRINT · -100, -50, 0, +50, +100 ms","Personalizzato")
            AlertDialog.Builder(this@MainActivity).setTitle("PROFILO FOTOGRAFICO").setItems(labels.toTypedArray()) { _,which ->
                photoProfile.setSelection(which,false)
                applyPhotoProfileSelection(which,persist=true)
            }.show()
        } }
        overlayQuick=Button(this).apply { text="Overlay diagnostico: OFF";textSize=10f;setOnClickListener { diagnosticsToggle.isChecked=!diagnosticsToggle.isChecked } }
        engineQuick=Button(this).apply { text="MOTORE\nAI PERSONE";textSize=10f;setOnClickListener { if(!active) { useAiPersonEngine=!useAiPersonEngine;preferences.edit().putBoolean("aiPersonEngine",useAiPersonEngine).apply();text=if(useAiPersonEngine) "MOTORE\nAI PERSONE" else "MOTORE\nCLASSICO";aiOverlay.visibility=if(useAiPersonEngine) View.VISIBLE else View.GONE;motionOverlay.visibility=View.VISIBLE;operatorStatus.text=if(useAiPersonEngine) "AI · CPU · inizializzazione" else "Rilevatore classico" } } }
        engineQuick.setOnLongClickListener { val rates=intArrayOf(3,5,8,10,15);val selected=rates.indexOf(aiDetector.inferenceHz).coerceAtLeast(0);AlertDialog.Builder(this).setTitle("FREQUENZA INFERENZA AI").setSingleChoiceItems(rates.map { "$it inferenze/s" }.toTypedArray(),selected) { dialog,which -> aiDetector.inferenceHz=rates[which];dialog.dismiss();Toast.makeText(this,"AI ${rates[which]} inferenze/s",Toast.LENGTH_SHORT).show() }.show();true }
        referenceQuick=Button(this).apply { contentDescription="Selettore rapido punto di riferimento AI";text=quickReferenceLabel(AiReferenceMode.BOTTOM_CENTER);textSize=9f;setOnClickListener { if(!active) { val modes=AiReferenceMode.entries;val next=modes[(aiDetector.trackingConfig.referenceMode.ordinal+1)%modes.size];aiDetector.trackingConfig=aiDetector.trackingConfig.copy(referenceMode=next);aiOverlay.referenceMode=next;preferences.edit().putString("aiReferenceMode",next.name).apply();text=quickReferenceLabel(next);operatorStatus.text="Riferimento AI: ${next.name}" } } }
        quickMotion.addView(cameraPositionQuick,LinearLayout.LayoutParams(0,dp(58),1f));quickMotion.addView(photoProfileQuick,LinearLayout.LayoutParams(0,dp(58),1f));quickMotion.addView(engineQuick,LinearLayout.LayoutParams(0,dp(58),1f));quickMotion.addView(referenceQuick,LinearLayout.LayoutParams(0,dp(58),1f));quickMotion.addView(overlayQuick,LinearLayout.LayoutParams(0,dp(58),1f))
        viewModeRow=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL;visibility=View.GONE;gravity=android.view.Gravity.CENTER_VERTICAL }
        viewModeRow.addView(TextView(this).apply { text="VISUALIZZAZIONE";setPadding(dp(8),0,dp(8),0) })
        visualizationSpinner=Spinner(this).apply { adapter=ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,listOf("NORMALE","TRACKING","MOVIMENTO","GEOMETRIA"));contentDescription="Modalità visualizzazione diagnostica" }
        viewModeRow.addView(visualizationSpinner,LinearLayout.LayoutParams(0,dp(48),1f))
        visualizationSpinner.onItemSelectedListener=simpleSelection { index -> diagnosticViewMode=DiagnosticVisualMode.entries[index.coerceIn(0,DiagnosticVisualMode.entries.lastIndex)];motionOverlay.visualMode=diagnosticViewMode;motionOverlay.invalidate() }
        val scroll = ScrollView(this);settingsScroll=scroll; val controls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(8), dp(4), dp(8), dp(8)) };settingsContainer=controls
        controls.addView(Button(this).apply { text="← OPERATIVO";minHeight=dp(52);setOnClickListener { showScreen(AppScreen.DETECTION) } })
        controls.addView(quickMotion);controls.addView(viewModeRow)
        scroll.addView(controls); root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        fun collapsible(parent:LinearLayout,title:String,expanded:Boolean=false):LinearLayout {
            val key="sectionOpen."+title.substringAfter(". ").lowercase().replace(' ','_')
            val initial=preferences.getBoolean(key,expanded)
            val body=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL;visibility=if(initial) View.VISIBLE else View.GONE }
            val header=Button(this).apply { text=(if(initial) "▾ " else "▸ ")+title;minHeight=dp(48);setOnClickListener { val show=body.visibility!=View.VISIBLE;body.visibility=if(show) View.VISIBLE else View.GONE;text=(if(show) "▾ " else "▸ ")+title;preferences.edit().putBoolean(key,show).apply() } }
            parent.addView(header);parent.addView(body);return body
        }
        val acquisitionBody=collapsible(controls,"1. ACQUISIZIONE",true)
        fun label(text: String) { acquisitionBody.addView(TextView(this).apply { this.text = text; textSize = 12f }) }
        fun spinner(items: List<String>): Spinner = Spinner(this).also { val a = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, items); it.adapter = a; acquisitionBody.addView(it) }
        label("Risoluzione richiesta"); resolution = spinner(listOf("640x480", "1280x720", "1920x1080")); resolution.setSelection(1)
        label("Modalità"); mode = spinner(listOf("A — Stream puro", "B — Luminanza", "C — Buffer circolare", "D — Estrazione JPEG", "E — Stress cinque passaggi")); mode.setSelection(5)
        mode.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("A", "B", "C", "D", "E", "F — Rilevamento automatico movimento"))
        mode.setSelection(5)
        label("Frequenza inferenza AI")
        aiRateSpinner=spinner(listOf("3 inferenze/s","5 inferenze/s","8 inferenze/s","10 inferenze/s","15 inferenze/s"))
        aiRateSpinner.setSelection(2)
        aiRateSpinner.onItemSelectedListener=simpleSelection { index ->
            aiDesiredHz=intArrayOf(3,5,8,10,15)[index.coerceIn(0,4)]
            if(::aiDetector.isInitialized) aiDetector.inferenceHz=aiDesiredHz
            if(!restoringOperatorConfig) preferences.edit().putInt("aiInferenceHz",aiDesiredHz).apply()
        }
        label("Target FPS"); fps = spinner(listOf("Auto", "15 FPS fissi", "20 FPS fissi", "24 FPS fissi", "30 FPS fissi"))
        fps.onItemSelectedListener=simpleSelection { updateConfirmationTime() }
        label("Durata buffer (ms) / offset manuale (ms)"); duration = spinner(listOf("500 ms", "1000 ms", "2000 ms")); duration.setSelection(1);duration.onItemSelectedListener=simpleSelection { if(!restoringOperatorConfig)saveDetectionConfig() }; offset = spinner(listOf("0", "100", "250", "500", "1000"))
        label("Buffer"); bufferType = spinner(listOf("Solo luminanza", "Completo a colori"))
        memory = integerParameter(acquisitionBody,"Limite memoria buffer",8,128,8,"MiB",64) { if(!restoringOperatorConfig)saveDetectionConfig() }
        roi = EditText(this).apply { hint = "ROI centrale: percentuale (default 100)"; setText("100"); inputType = 2 }; acquisitionBody.addView(roi)
        acquisitionBody.addView(Button(this).apply {
            text="COLLAUDO AI · RIEPILOGO E DURATA"
            setOnClickListener { showTrialPresetDialog() }
        })
        val buttons = LinearLayout(this).apply { orientation=LinearLayout.VERTICAL };captureButtons=buttons
        startButton=Button(this).apply { text="AVVIA"; setOnClickListener {
            if(mode.selectedItemPosition==5) {
                checkGeometryCompatibility()
                val geometryError=FinishLineValidator.error(detector.config.zone,detector.config.finishLine)
                if(geometryError!=null) { operatorStatus.text=geometryError;Toast.makeText(this@MainActivity,geometryError,Toast.LENGTH_LONG).show();return@setOnClickListener }
                if(!lineConfirmed) { operatorStatus.text="Correggi o riposiziona la linea sulla preview";return@setOnClickListener }
                autoDetecting=true;detector.resetModel();motionOverlay.finishLineConfiguration();lineEditing=false
                motionOverlay.interactionEnabled=false
            }
            startCapture()
        } }
        stopButton=Button(this).apply { text="STOP"; setOnClickListener { if(sessionState==SessionLifecycleState.STOPPING) forceCloseAction?.invoke() else { autoDetecting=false; stopCapture() } } }
        startButton.setBackgroundColor(0xff16803c.toInt());startButton.setTextColor(android.graphics.Color.WHITE)
        stopButton.setBackgroundColor(0xffb3261e.toInt());stopButton.setTextColor(android.graphics.Color.WHITE)
        buttons.addView(startButton,LinearLayout.LayoutParams(-1,dp(60))); buttons.addView(stopButton,LinearLayout.LayoutParams(-1,dp(60)))
        val actions = LinearLayout(this)
        fun act(text: String, action: () -> Unit) { actions.addView(Button(this).apply { this.text = text; textSize = 10f; setOnClickListener { action() } }, LinearLayout.LayoutParams(0, dp(48), 1f)) }
        act("Estrai") { extractSelected() }; act("5 passaggi") { simulateGroup() }; act("Storico") { showEventHistory() }; act("Copia riepilogo") { copySummary() }; controls.addView(actions)
        image = ImageView(this).apply { adjustViewBounds = true }; controls.addView(image, LinearLayout.LayoutParams(-1, dp(160)))
        panel = TextView(this).apply { textSize = 11f; setTextIsSelectable(true) }
        motionControls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE; setPadding(dp(4),dp(6),dp(4),dp(6)) }
        controls.addView(motionControls)
        val geometryBody=collapsible(motionControls,"2. POSIZIONE E TRAGUARDO",true)
        finishGeometryBody=geometryBody
        val detectionBody=collapsible(motionControls,"3. RILEVAMENTO",true)
        val photoBody=collapsible(motionControls,"4. PROFILO FOTOGRAFICO",false)
        val bufferBody=collapsible(motionControls,"5. BUFFER E MEMORIA",false)
        val diagnosticsBody=collapsible(motionControls,"6. DIAGNOSTICA",false)
        val historyBody=collapsible(motionControls,"7. STORICO",false)
        geometryBody.addView(TextView(this).apply { text="Coordinate normalizzate sull'anteprima. Trascina la ROI e usa CONFIGURA per gli estremi." })
        detectionProfileSpinner=Spinner(this).apply { adapter=ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,DetectionProfile.entries.map { it.name });contentDescription="Profilo di rilevamento";detectionBody.addView(this) }
        sensitivityInput=integerParameter(detectionBody,"Sensibilità luminanza",1,100,1,"/100",MotionConfig().sensitivity) { detector.config=detector.config.copy(sensitivity=it);onDetectionSettingsChanged() }
        minimumAreaInput=integerParameter(detectionBody,"Area minima componente",1,50,1,"percento ROI",MotionConfig().minimumAreaPercent) { detector.config=detector.config.copy(minimumAreaPercent=it);onDetectionSettingsChanged() }
        detectionBody.addView(TextView(this).apply { text="Passo spaziale (pixel del frame Y)" })
        sampleStepSpinner=Spinner(this).apply { adapter=ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,listOf("4 px · più fine","8 px · BASE","12 px","16 px · più leggero"));setSelection(listOf(4,8,12,16).indexOf(MotionConfig().sampleStep).coerceAtLeast(0));detectionBody.addView(this) }
        sampleStepSpinner.onItemSelectedListener=simpleSelection { i -> detector.config=detector.config.copy(sampleStep=listOf(4,8,12,16)[i]);onDetectionSettingsChanged() }
        confirmationTimeText=TextView(this).apply { text="Durata indicativa: 66.7 ms a 30 FPS";textSize=12f;detectionBody.addView(this) }
        confirmationFramesInput=integerParameter(detectionBody,"Conferma movimento",1,6,1,"frame consecutivi",MotionConfig().confirmationFrames) { detector.config=detector.config.copy(confirmationFrames=it);onDetectionSettingsChanged();updateConfirmationTime() }
        detectionBody.addView(Button(this).apply { text="IMPOSTAZIONI AVANZATE AI E AUDIO";setOnClickListener { showAiAdvancedSettings() } })
        detectionBody.addView(TextView(this).apply { text="Più sensibilità riduce la soglia Y; area minima elimina regioni piccole; passo maggiore riduce costo e dettaglio. La conferma è una persistenza temporale, non una classificazione persona." })
        lowerReferenceInput=integerParameter(detectionBody,"Riferimento inferiore sagoma",55,98,1,"percento altezza",MotionConfig().lowerReferencePercent) { detector.config=detector.config.copy(lowerReferencePercent=it);onDetectionSettingsChanged() }
        hysteresisInput=integerParameter(detectionBody,"Isteresi linea",3,80,1,"millesimi normalizzati",(MotionConfig().lineHysteresis*1000).toInt()) { detector.config=detector.config.copy(lineHysteresis=it/1000f);onDetectionSettingsChanged() }
        detectionBody.addView(TextView(this).apply { text="Punto inferiore stimato sulla regione Y con movimento; non identifica piedi o persone. Isteresi più alta riduce oscillazioni ma può ritardare il crossing." })
        geometryBody.addView(TextView(this).apply { text="TRAGUARDO FINITO · segmento A–B · la freccia verde indica il verso valido";textSize=14f })
        configureFinishLineButton=Button(this).apply { text="MODIFICA LINEA NELLA PREVIEW";setOnClickListener { if(active){Toast.makeText(this@MainActivity,"Arresta prima di modificare il traguardo",Toast.LENGTH_SHORT).show()}else{lineEditing=false;motionOverlay.finishLineConfiguration();operatorStatus.text="Trascina A, B o la linea intera; al rilascio la validazione è automatica.";showScreen(AppScreen.DETECTION)} } };geometryBody.addView(configureFinishLineButton)
        confirmFinishLineButton=Button(this).apply { text="CONFERMA (compatibilità)";visibility=View.GONE;isEnabled=false };geometryBody.addView(confirmFinishLineButton)
        geometryBody.addView(Button(this).apply { text="RIPRISTINA LINEA";setOnClickListener { if(!active){setDefaultFinishLine();lineConfirmed=FinishLineValidator.error(detector.config.zone,detector.config.finishLine)==null;motionOverlay.updateConfig(detector.config);if(lineConfirmed) saveOperatorConfig();operatorStatus.text=if(lineConfirmed) "Linea iniziale valida" else "Correggi la linea sulla preview"} } })
        geometryBody.addView(Button(this).apply { text="INVERTI DIREZIONE";setOnClickListener { if(!active){detector.config=detector.config.copy(finishLine=detector.config.finishLine.copy(validSide=-detector.config.finishLine.validSide));motionOverlay.updateConfig(detector.config);if(lineConfirmed)saveOperatorConfig()} } })
        geometryBody.addView(TextView(this).apply { text="DIREZIONE DI ATTRAVERSAMENTO" })
        directionSpinner=Spinner(this).apply { adapter=ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,listOf("Verso valido","Verso inverso","Entrambe le direzioni"));geometryBody.addView(this) }
        directionSpinner.onItemSelectedListener=simpleSelection { i -> if(!active){crossingMode=when(i){1->CrossingMode.REVERSE_DIRECTION;2->CrossingMode.BOTH_DIRECTIONS;else->CrossingMode.VALID_DIRECTION};detector.config=detector.config.copy(direction=MotionDirection.BOTH,crossingMode=crossingMode);if(lineConfirmed)saveOperatorConfig()} }
        photoProfile=Spinner(this).apply { contentDescription="Profilo fotografico attivo";minimumHeight=dp(48);adapter=ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,listOf("STANDARD · -300, -150, 0, +150, +300 ms","RAPIDO · -200, -100, 0, +100, +200 ms","SPRINT · -100, -50, 0, +50, +100 ms","Personalizzato"));photoBody.addView(this) }
        photoOffsets=EditText(this).apply { hint="Offset foto evento (ms, virgole)";setText("-300,-150,0,150,300");inputType=android.text.InputType.TYPE_CLASS_TEXT;isFocusable=false;isClickable=false };photoBody.addView(photoOffsets)
        photoProfile.onItemSelectedListener=simpleSelection { index -> applyPhotoProfileSelection(index,persist=true) }
        storageLimit=integerParameter(bufferBody,"Limite archivio foto",16,2048,16,"MiB",512) { }
        bufferBody.addView(Button(this).apply { text="Ricalibra sfondo";setOnClickListener { detector.resetModel();operatorStatus.text="Calibrazione sfondo…" } })
        diagnosticsToggle=CheckBox(this).apply { text="Report dettagliato";isChecked=false;setOnCheckedChangeListener { _,checked -> detailedDiagnostics=checked;panel.visibility=if(checked)View.VISIBLE else View.GONE;overlayQuick.text=if(checked)"Report diagnostico: ON" else "Report diagnostico: OFF" } };diagnosticsBody.addView(diagnosticsToggle)
        minPerformanceToggle=CheckBox(this).apply {
            text="PRESTAZIONI MINIME (overlay e diagnostica costosa disattivati)"
            setOnCheckedChangeListener { _,checked ->
                minimumPerformanceMode=checked
                if(checked) { diagnosticViewMode=DiagnosticVisualMode.NORMALE;visualizationSpinner.setSelection(0);motionOverlay.visualMode=DiagnosticVisualMode.NORMALE;detailedDiagnostics=false;diagnosticsToggle.isChecked=false;panel.visibility=View.GONE }
                savePersistentUiState()
            }
        };diagnosticsBody.addView(minPerformanceToggle)
        val hardwareButton=Button(this).apply { text="Capacità fotocamere Camera2";setOnClickListener { hardwarePanel.visibility=if(hardwarePanel.visibility==View.VISIBLE)View.GONE else View.VISIBLE;if(hardwarePanel.visibility==View.VISIBLE)hardwarePanel.text=hardwareReport() } };diagnosticsBody.addView(hardwareButton)
        hardwarePanel=TextView(this).apply { textSize=11f;setTextIsSelectable(true);visibility=View.GONE };diagnosticsBody.addView(hardwarePanel)
        diagnosticsBody.addView(Button(this).apply { text="Copia report hardware";setOnClickListener { copyText("Capacità Camera2",hardwareReport()) } })
        diagnosticsBody.addView(Button(this).apply { text="CATTURA UN FRAME Y · TORNA ALLA PREVIEW";setOnClickListener {
            diagnosticYCaptureNextSession.set(true)
            Toast.makeText(this@MainActivity,"Cattura Y armata: il primo frame della prossima sessione sarà esportato",Toast.LENGTH_LONG).show()
            showScreen(AppScreen.DETECTION)
        } })
        historyBody.addView(Button(this).apply { text="Storico eventi";setOnClickListener { showEventHistory() } })
        historyBody.addView(Button(this).apply { text="Esporta JSON sessione";setOnClickListener { exportSessionJson() } })
        historyBody.addView(Button(this).apply { text="Esporta ZIP sessione con foto…";setOnClickListener { confirmSessionZipExport() } })
        historyBody.addView(Button(this).apply { text="Condividi ultimo export";setOnClickListener { shareLastExport() } })
        controls.addView(panel)
        resultActions=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL;setPadding(dp(6),dp(6),dp(6),dp(12)) }
        fun resultAction(label:String,action:()->Unit) {
            resultActions.addView(Button(this).apply { text=label;minHeight=dp(52);setOnClickListener { action() } },
                LinearLayout.LayoutParams(-1,dp(54)))
        }
        resultAction("VISUALIZZA ARRIVI") { showEventHistory() }
        resultAction("STATISTICHE DETTAGLIATE") { detailedDiagnostics=true;render();finalSessionSnapshot=finalSessionSnapshot?.copy(summary=panel.text?.toString().orEmpty());showScreen(AppScreen.RESULTS) }
        resultAction("COPIA RIEPILOGO") { copySummary() }
        resultAction("ESPORTA JSON") { exportSessionJson() }
        resultAction("ESPORTA ZIP CON FOTO") { confirmSessionZipExport() }
        resultAction("ESPORTA COLLAUDO COMPLETO") { exportCompleteTrialZip() }
        resultAction("ESPORTA REPLAY") { exportReplayZip() }
        resultAction("CONFRONTO AI OFFLINE · 4 VARIANTI") { runComparativeReplay() }
        resultAction("CONDIVIDI") { shareLastExport() }
        resultAction("NUOVA SESSIONE") { finalSessionSnapshot=null;showScreen(AppScreen.DETECTION) }
        controls.addView(resultActions)
        operationButtons=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL }
        fun operationButton(label:String,action:()->Unit) {
            operationButtons.addView(Button(this).apply { text=label;minHeight=dp(52);setOnClickListener { action() } },LinearLayout.LayoutParams(0,dp(54),1f))
        }
        operationButton("INVERTI") { if(!active&&lineConfirmed) { detector.config=detector.config.copy(finishLine=detector.config.finishLine.copy(validSide=-detector.config.finishLine.validSide));motionOverlay.updateConfig(detector.config);saveOperatorConfig() } }
        operationButton("RISULTATI") { showScreen(AppScreen.RESULTS) }
        operationButton("IMPOSTAZIONI") { showScreen(AppScreen.CONFIGURATION) }
        trialPresetButton=Button(this).apply { text="COLLAUDO AI";textSize=11f;minHeight=dp(52);setOnClickListener { showTrialPresetDialog() } }
        operationButtons.addView(trialPresetButton,LinearLayout.LayoutParams(0,dp(54),1f))
        retryCameraButton=Button(this).apply { text="RIPROVA FOTOCAMERA";minHeight=dp(52);visibility=View.GONE;setOnClickListener { if(!active){previewRecoveryAttempts=0;initializeCamera()} } }
        operationButtons.addView(retryCameraButton,LinearLayout.LayoutParams(0,dp(54),1f))
        mode.onItemSelectedListener=simpleSelection { selected ->
            val isMotion=selected==5
            motionOverlay.visibility=if(isMotion) View.VISIBLE else View.GONE
            aiOverlay.visibility=if(isMotion&&useAiPersonEngine) View.VISIBLE else View.GONE
            motionControls.visibility=if(isMotion) View.VISIBLE else View.GONE
            quickMotion.visibility=if(isMotion&&currentScreen==AppScreen.CONFIGURATION) View.VISIBLE else View.GONE
            viewModeRow.visibility=if(isMotion&&currentScreen==AppScreen.CONFIGURATION) View.VISIBLE else View.GONE
            panel.visibility=if(isMotion && !detailedDiagnostics) View.GONE else View.VISIBLE
            startButton.text="AVVIA"
            stopButton.text="STOP"
            render()
        }
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window,false)
        root.removeAllViews()
        val diagnosticBuild=packageName.endsWith(".diagnostic")
        root.addView(TextView(this).apply {
            text=if(diagnosticBuild) "DIAGNOSTICA · Camera Lab 2.7" else "Gran Volpe Plus · Camera Lab 2.7"
            textSize=16f;setTypeface(typeface,android.graphics.Typeface.BOLD);setPadding(dp(10),dp(3),dp(10),dp(3))
        },LinearLayout.LayoutParams(-1,dp(36)))
        if(diagnosticBuild) root.addView(TextView(this).apply {
            text="VERSIONE DIAGNOSTICA — NON USARE IN GARA"
            textSize=12f;setTypeface(typeface,android.graphics.Typeface.BOLD)
            gravity=android.view.Gravity.CENTER
            setTextColor(android.graphics.Color.WHITE)
            setBackgroundColor(0xffb71c1c.toInt())
            setPadding(dp(6),dp(3),dp(6),dp(3))
        },LinearLayout.LayoutParams(-1,dp(28)))
        root.addView(previewFrame,LinearLayout.LayoutParams(-1,0,1f))
        root.addView(operatorStatus,LinearLayout.LayoutParams(-1,dp(48)))
        root.addView(buttons,LinearLayout.LayoutParams(-1,dp(60)))
        root.addView(operationButtons,LinearLayout.LayoutParams(-1,dp(58)))
        root.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
        setContentView(root)
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root) { view, windowInsets ->
            val inset=windowInsets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars() or androidx.core.view.WindowInsetsCompat.Type.displayCutout())
            view.setPadding(inset.left,inset.top,inset.right,inset.bottom)
            windowInsets
        }
        root.requestApplyInsets();detailedDiagnostics=false;panel.visibility=View.GONE;render();showScreen(AppScreen.DETECTION)
    }
    private fun showResultsScreenIfAvailable() { if(currentScreen!=AppScreen.RESULTS) showScreen(AppScreen.RESULTS) }
    private fun showScreen(destination:AppScreen) {
        if(!::previewFrame.isInitialized || active && destination!=AppScreen.DETECTION) return
        currentScreen=destination
        val isConfig=destination==AppScreen.CONFIGURATION
        val isDetection=destination==AppScreen.DETECTION
        val isResults=destination==AppScreen.RESULTS
        previewFrame.visibility=if(isDetection) View.VISIBLE else View.GONE
        previewFrame.layoutParams=LinearLayout.LayoutParams(-1,0,if(isDetection) 1f else 0f)
        operatorStatus.visibility=if(isDetection) View.VISIBLE else View.GONE
        captureButtons.visibility=if(isDetection) View.VISIBLE else View.GONE
        operationButtons.visibility=if(isDetection) View.VISIBLE else View.GONE
        startButton.visibility=if(isDetection&&!active) View.VISIBLE else View.GONE
        stopButton.visibility=if(isDetection&&active) View.VISIBLE else View.GONE
        startButton.isEnabled=lineConfirmed && FinishLineValidator.error(detector.config.zone,detector.config.finishLine)==null
        operationButtons.getChildAt(0)?.isEnabled=lineConfirmed&&!active
        quickMotion.visibility=if(isConfig && mode.selectedItemPosition==5) View.VISIBLE else View.GONE
        viewModeRow.visibility=if(isConfig&&mode.selectedItemPosition==5) View.VISIBLE else View.GONE
        settingsContainer.visibility=if(isConfig||isResults) View.VISIBLE else View.GONE
        settingsScroll.layoutParams=LinearLayout.LayoutParams(-1,0,if(isConfig||isResults) 1f else 0f)
        if(isConfig) {
            for(i in 0 until settingsContainer.childCount) {
                val child=settingsContainer.getChildAt(i)
                child.visibility=if(child===motionControls || child===quickMotion || child===viewModeRow) { if(mode.selectedItemPosition==5) View.VISIBLE else View.GONE } else View.VISIBLE
            }
        } else if(isResults) {
            for(i in 0 until settingsContainer.childCount) {
                val child=settingsContainer.getChildAt(i)
                child.visibility=if(child===panel || child===resultActions) View.VISIBLE else View.GONE
            }
        }
        motionControls.visibility=if(isConfig&&mode.selectedItemPosition==5) View.VISIBLE else View.GONE
        panel.visibility=if(isResults) View.VISIBLE else View.GONE
        if(isDetection && ::preview.isInitialized && preview.previewStreamState.value!=PreviewView.StreamState.STREAMING) schedulePreviewWatchdog()
    }
    private fun quickReferenceLabel(mode:AiReferenceMode)=when(mode){AiReferenceMode.BOTTOM_CENTER->"RIF.\nBOTTOM";AiReferenceMode.LOWER_BODY->"RIF.\nLOWER";AiReferenceMode.TORSO_ESTIMATE->"RIF.\nTORSO"}
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun updateConfirmationTime() {
        if(!::confirmationTimeText.isInitialized || !::confirmationFramesInput.isInitialized) return
        val selected=if(::fps.isInitialized) fps.selectedItem?.toString().orEmpty() else "Auto"
        val rate=selected.filter { it.isDigit() }.toIntOrNull()
        confirmationTimeText.text=if(rate==null) "Durata indicativa: ${confirmationFramesInput.text} frame; con Auto dipende dagli FPS effettivi" else "Durata indicativa: ${"%.1f".format(NumericSettingPolicy.confirmationMillis(confirmationFramesInput.text.toString().toIntOrNull()?:2,rate)?:0.0)} ms a $rate FPS"
    }
    private fun integerParameter(parent:LinearLayout,title:String,minimum:Int,maximum:Int,step:Int,unit:String,initial:Int,changed:(Int)->Unit):EditText {
        var current=initial.coerceIn(minimum,maximum);var sync=false
        val container=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL;setPadding(dp(4),dp(3),dp(4),dp(5)) }
        val labelRow=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL;gravity=android.view.Gravity.CENTER_VERTICAL }
        labelRow.addView(TextView(this).apply { text="$title ($unit) · limite $minimum–$maximum" },LinearLayout.LayoutParams(0,dp(38),1f))
        val input=EditText(this).apply { setText(current.toString());inputType=android.text.InputType.TYPE_CLASS_NUMBER;setSelectAllOnFocus(true);minWidth=dp(56);contentDescription="$title valore numerico";setSingleLine(true) }
        labelRow.addView(input);container.addView(labelRow)
        val controls=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL;gravity=android.view.Gravity.CENTER_VERTICAL }
        val decrement=Button(this).apply { text="−";minWidth=dp(44) };val increment=Button(this).apply { text="+";minWidth=dp(44) }
        val seek=SeekBar(this).apply { max=((maximum-minimum)/step).coerceAtLeast(1);progress=((current-minimum)/step).coerceIn(0,max);contentDescription="$title cursore" }
        controls.addView(decrement);controls.addView(seek,LinearLayout.LayoutParams(0,dp(48),1f));controls.addView(increment);container.addView(controls);parent.addView(container)
        fun apply(next:Int,updateInput:Boolean=true) { val v=next.coerceIn(minimum,maximum);current=v;sync=true;seek.progress=((v-minimum)/step).coerceIn(0,seek.max);if(updateInput) input.setText(v.toString());sync=false;changed(v) }
        seek.setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar:SeekBar?,progress:Int,fromUser:Boolean) { if(fromUser&&!sync) apply(minimum+progress*step) }
            override fun onStartTrackingTouch(bar:SeekBar?) {}
            override fun onStopTrackingTouch(bar:SeekBar?) {}
        })
        decrement.setOnClickListener { apply(current-step) };increment.setOnClickListener { apply(current+step) }
        input.addTextChangedListener(object:android.text.TextWatcher {
            override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int) {}
            override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int) {}
            override fun afterTextChanged(s:android.text.Editable?) { if(sync)return;val parsed=NumericSettingPolicy.parseInteger(s?.toString().orEmpty(),minimum,maximum);if(parsed!=null){current=parsed;sync=true;seek.progress=((parsed-minimum)/step).coerceIn(0,seek.max);sync=false;changed(parsed)} else input.error="Inserire un intero tra $minimum e $maximum" }
        })
        input.setOnFocusChangeListener { _,hasFocus -> if(!hasFocus && NumericSettingPolicy.parseInteger(input.text.toString(),minimum,maximum)==null) { sync=true;input.setText(current.toString());sync=false;input.error=null } }
        return input
    }
    private fun simpleSelection(action: (Int) -> Unit) = object : android.widget.AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) = action(position)
        override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
    }
    private fun status(s: String) { runOnUiThread { panel.text = s;operatorStatus.text=s } }
    private fun refreshPreviewOutputTransform() {
        if(!::preview.isInitialized || preview.width<=0 || preview.height<=0) { previewOutputTransform=null;return }
        previewOutputTransform=runCatching { preview.outputTransform }.getOrNull()
    }
    private fun geometryCheckpoint(stage:String) {
        if(!::preview.isInitialized) return
        val location=IntArray(2);preview.getLocationOnScreen(location)
        val line=detector.config.finishLine;val output=previewOutputTransform
        val transform=output?.let { value ->
            val matrix=FloatArray(9);value.matrix.getValues(matrix)
            "matrix=${matrix.joinToString(",")}"
        } ?: "unavailable"
        sessionGeometrySamples.add("checkpoint=$stage|preview=${preview.width}x${preview.height}|screen=${location[0]},${location[1]}|crop=$lastObservedCrop|rotation=$lastObservedRotation|targetRotation=$cameraTargetRotation|transform=$transform|roi=${detector.config.zone}|A=${line.a}|B=${line.b}|validSide=${line.validSide}")
    }
    private fun initializeCamera() {
        recordCameraTransition("initialize requested lifecycle=${lifecycle.currentState}")
        operatorStatus.text="INIZIALIZZAZIONE FOTOCAMERA…";retryCameraButton.visibility=View.GONE
        val future=ProcessCameraProvider.getInstance(this)
        future.addListener({
            runCatching { future.get() }.onSuccess { provider ->
                cameraProvider=provider
                bindPreviewOnly()
                operatorStatus.text="Fotocamera pronta · sistema la linea e premi AVVIA"
            }.onFailure { error ->
                recordCameraTransition("provider error=${error.message}")
                operatorStatus.text="Errore fotocamera · usa RIPROVA FOTOCAMERA"
                retryCameraButton.visibility=View.VISIBLE
            }
        },ContextCompat.getMainExecutor(this))
    }

    private fun bindPreviewOnly() {
        val provider=cameraProvider?:return
        if(active || !::preview.isInitialized) return
        runCatching {
            val selector=ResolutionSelector.Builder().setAspectRatioStrategy(AspectRatioStrategy(AspectRatio.RATIO_16_9,AspectRatioStrategy.FALLBACK_RULE_AUTO))
                .setResolutionStrategy(ResolutionStrategy(android.util.Size(1280,720),ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)).build()
            val previewOnly=Preview.Builder().setTargetRotation(preview.display?.rotation ?: android.view.Surface.ROTATION_0).setResolutionSelector(selector).build().also { it.setSurfaceProvider(preview.surfaceProvider) }
            provider.unbindAll();val camera=provider.bindToLifecycle(this,CameraSelector.DEFAULT_BACK_CAMERA,previewOnly)
            camera.cameraInfo.cameraState.observe(this) { cameraState ->
                recordCameraTransition("CameraState=${cameraState.type} error=${cameraState.error?.code ?: "none"}")
                if(cameraState.error!=null && !active) { operatorStatus.text="Errore fotocamera · usa RIPROVA FOTOCAMERA";retryCameraButton.visibility=View.VISIBLE }
            }
            preview.post { refreshPreviewOutputTransform();checkGeometryCompatibility();geometryCheckpoint("CAMERA_READY");schedulePreviewWatchdog() }
        }.onFailure { error -> recordCameraTransition("preview bind error=${error.message}");operatorStatus.text="Anteprima non disponibile · usa RIPROVA FOTOCAMERA";retryCameraButton.visibility=View.VISIBLE }
    }
    private fun schedulePreviewWatchdog() {
        val generation=++previewRecoveryGeneration
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            if(generation!=previewRecoveryGeneration || active || currentScreen!=AppScreen.DETECTION || !preview.isAttachedToWindow || preview.visibility!=View.VISIBLE) return@postDelayed
            if(preview.previewStreamState.value==PreviewView.StreamState.STREAMING) return@postDelayed
            if(previewRecoveryAttempts==0) {
                previewRecoveryAttempts++
                recordCameraTransition("preview watchdog recovery attempt=1")
                bindPreviewOnly()
            } else {
                recordCameraTransition("preview watchdog exhausted")
                operatorStatus.text="Fotocamera non pronta · usa RIPROVA FOTOCAMERA"
                retryCameraButton.visibility=View.VISIBLE
            }
        },5_000L)
    }

    private fun chooseCameraPosition() {
        if(active) { Toast.makeText(this,"Arresta prima di cambiare posizione",Toast.LENGTH_SHORT).show();return }
        val choices=arrayOf("FRONTALE · avvicinamento in profondità","OBLIQUA · laterale e profondità","LATERALE · attraversamento trasversale")
        AlertDialog.Builder(this).setTitle("POSIZIONE FOTOCAMERA").setSingleChoiceItems(choices,cameraPositionMode.ordinal) { dialog,which ->
            cameraPositionMode=CameraPositionMode.entries[which];setDefaultFinishLine();motionOverlay.updateConfig(detector.config);lineConfirmed=false
            cameraPositionQuick.text="POSIZIONE\n${cameraPositionMode.name}";saveOperatorConfig();dialog.dismiss()
        }.setNegativeButton("Chiudi",null).show()
    }
    private fun setDefaultFinishLine() {
        val line=when(cameraPositionMode) { CameraPositionMode.FRONTALE->FinishGeometryPresets.FRONT_LINE;CameraPositionMode.OBLIQUA->FinishLine.OBLIQUE;CameraPositionMode.LATERALE->FinishLine.LATERAL }
        val zone=if(cameraPositionMode==CameraPositionMode.FRONTALE) FinishGeometryPresets.FRONT_ZONE else detector.config.zone
        detector.config=detector.config.copy(zone=zone,finishLine=line,crossingMode=crossingMode,direction=MotionDirection.BOTH)
    }
    private fun showTrialPresetDialog() {
        if(active || stopping) { Toast.makeText(this,"Arresta la sessione prima di cambiare preset",Toast.LENGTH_LONG).show();return }
        val colorFps=15
        val maximum=TrialPresetPolicy.longestSustainableDuration(filesDir.usableSpace,colorFps)
        val choices=listOf(30,60,120)
        val recommended=maximum.takeIf { it>0 } ?: 0
        val selected=when {
            trialPresetState.getBoolean("active",false) && configuredReplayDurationSeconds in choices &&
                (recommended==0 || configuredReplayDurationSeconds<=recommended) -> configuredReplayDurationSeconds
            recommended>0 -> recommended
            else -> 30
        }
        val content=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL;setPadding(dp(20),dp(10),dp(20),dp(4)) }
        content.addView(TextView(this).apply { text="COLLAUDO AI\nEfficientDet · Tracking H\nReplay colore + Y · 15 FPS\nFotografie RAPIDO · 5 per evento\nAudio confermato e doppio bip attivo";textSize=16f })
        content.addView(TextView(this).apply { text="Durata";setPadding(0,dp(14),0,0) })
        val group=RadioGroup(this).apply { orientation=RadioGroup.VERTICAL }
        choices.forEach { seconds->
            val estimate=ReplayRecordingEstimate.calculate(seconds,15,colorFps=15,includeColor=true)
            val radio=RadioButton(this).apply { id=View.generateViewId();text="$seconds secondi · ${"%.0f".format(estimate.totalMiB)} MiB stimati";minHeight=dp(48);isEnabled=recommended>0 && seconds<=recommended }
            group.addView(radio);if(seconds==selected)group.check(radio.id)
        }
        content.addView(group)
        val freeMiB=filesDir.usableSpace/1048576.0
        content.addView(TextView(this).apply {
            text=if(recommended==0) "Spazio libero ${"%.0f".format(freeMiB)} MiB. Nessuna durata rientra nel limite di sicurezza di 32 MiB liberi oltre la stima."
            else "Durata massima sostenibile: $recommended s. Spazio libero ${"%.0f".format(freeMiB)} MiB. Limite recorder ${REPLAY_RECORDER_MAX_BYTES/1048576} MiB."
            textSize=13f;setPadding(0,dp(8),0,dp(8))
        })
        val builder=AlertDialog.Builder(this).setTitle("Preset collaudo")
            .setView(ScrollView(this).apply { addView(content) })
            .setNegativeButton("Chiudi",null)
            .setPositiveButton("APPLICA COLLAUDO AI",null)
        if(trialPresetState.getBoolean("active",false)) builder.setNeutralButton("RIPRISTINA CONFIGURAZIONE PRECEDENTE",null)
        val dialog=builder.create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled=recommended>0
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val checkedIndex=(0 until group.childCount).indexOfFirst { group.getChildAt(it).id==group.checkedRadioButtonId }
                val duration=choices.getOrElse(checkedIndex) { selected }
                applyTrialConfiguration(duration)
                dialog.dismiss()
            }
            if(trialPresetState.getBoolean("active",false)) dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                restoreTrialConfiguration();dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun saveTrialPreviousConfiguration() {
        if(trialPresetState.getBoolean("active",false))return
        savePersistentUiState()
        val snapshot=org.json.JSONObject()
        preferences.all.forEach { (key,value)->
            if(key.startsWith("trialPreset"))return@forEach
            val entry=org.json.JSONObject()
            when(value) {
                is String->entry.put("type","string").put("value",value)
                is Boolean->entry.put("type","boolean").put("value",value)
                is Int->entry.put("type","int").put("value",value)
                is Long->entry.put("type","long").put("value",value)
                is Float->entry.put("type","float").put("value",value.toDouble())
                else->Unit
            }
            if(entry.has("type"))snapshot.put(key,entry)
        }
        check(trialPresetState.edit().putString("previous",snapshot.toString()).putBoolean("active",true).commit()) { "Impossibile salvare la configurazione precedente" }
    }

    private fun restoreTrialConfiguration() {
        val raw=trialPresetState.getString("previous",null) ?: run { trialPresetState.edit().clear().commit();recreate();return }
        val snapshot=org.json.JSONObject(raw)
        val editor=preferences.edit().clear()
        val keys=snapshot.keys()
        while(keys.hasNext()) {
            val key=keys.next();val item=snapshot.getJSONObject(key)
            when(item.getString("type")) {
                "string"->editor.putString(key,item.getString("value"))
                "boolean"->editor.putBoolean(key,item.getBoolean("value"))
                "int"->editor.putInt(key,item.getInt("value"))
                "long"->editor.putLong(key,item.getLong("value"))
                "float"->editor.putFloat(key,item.getDouble("value").toFloat())
            }
        }
        check(editor.commit()) { "Impossibile ripristinare la configurazione" }
        trialPresetState.edit().clear().commit()
        recreate()
    }

    private fun applyTrialConfiguration(replayDurationSeconds:Int) {
        if(active || stopping) { Toast.makeText(this,"Arresta la sessione prima di applicare la configurazione",Toast.LENGTH_LONG).show();return }
        val estimate=ReplayRecordingEstimate.calculate(replayDurationSeconds,15,colorFps=15,includeColor=true)
        if(estimate.totalBytes+32L*1024*1024>filesDir.usableSpace || estimate.totalBytes>REPLAY_RECORDER_MAX_BYTES) {
            Toast.makeText(this,"Durata non sostenibile con lo spazio libero; scegli una durata inferiore",Toast.LENGTH_LONG).show();return
        }
        saveTrialPreviousConfiguration()
        val priorConfig=detector.config
        val priorResolution=preferences.getInt("resolution",resolution.selectedItemPosition)
        val priorCameraPosition=cameraPositionMode
        restoringOperatorConfig=true
        mode.setSelection(5);resolution.setSelection(1);fps.setSelection(4);bufferType.setSelection(1)
        duration.setSelection(1);memory.setText("64");cameraPositionMode=CameraPositionMode.FRONTALE
        useAiPersonEngine=true;engineQuick.text="MOTORE\nAI PERSONE"
        aiRateSpinner.setSelection(4);aiDetector.inferenceHz=15
        photoProfile.setSelection(PhotoProfile.RAPIDO.ordinal);applyPhotoProfileSelection(PhotoProfile.RAPIDO.ordinal,persist=false)
        detectionProfileSpinner.setSelection(DetectionProfile.COLLAUDO_FRONTALE.ordinal)
        detector.config=TrialPresetPolicy.preserveOperatorGeometry(DetectionProfiles.apply(DetectionProfile.COLLAUDO_FRONTALE,detector.config),priorConfig)
        aiDetector.trackingConfig=aiDetector.trackingConfig.copy(referenceMode=AiReferenceMode.BOTTOM_CENTER,byteTrackTwoStageEnabled=true)
        aiOverlay.referenceMode=AiReferenceMode.BOTTOM_CENTER
        aiDetector.schedulerMode=AiSchedulerMode.LATEST_FRAME
        arrivalCueRouter.enabled=true;arrivalCueRouter.doubleBeepEnabled=true
        configuredReplayDurationSeconds=replayDurationSeconds;recordReplayColorFrames=true;replayColorFps=15;recordReplayRgbInputs=false
        diagnosticsToggle.isChecked=true;detailedDiagnostics=false;minPerformanceToggle.isChecked=false;minimumPerformanceMode=false
        preferences.edit().putBoolean("aiPersonEngine",true).putInt("aiInferenceHz",15)
            .putString("aiDetectorModel",AiDetectorModel.EFFICIENTDET_LITE0_INT8.name)
            .putString("aiReferenceMode",AiReferenceMode.BOTTOM_CENTER.name).putBoolean("aiByteTrackTwoStage",true)
            .putString("aiSchedulerMode",AiSchedulerMode.LATEST_FRAME.name)
            .putInt("replayDurationSeconds",replayDurationSeconds).putBoolean("replayColorFrames",true).putInt("replayColorFps",15).putBoolean("replayRgbInputs",false)
            .putBoolean("arrivalSoundEnabled",true).putBoolean("arrivalDoubleBeep",true).putBoolean("detailedDiagnostics",false)
            .putBoolean("minimumPerformance",false).putInt("fps",4).putInt("resolution",1).putInt("mode",5).putInt("photoProfile",PhotoProfile.RAPIDO.ordinal).apply()
        restoringOperatorConfig=false
        updateConfirmationTime();motionOverlay.updateConfig(detector.config)
        if(priorResolution!=1 || priorCameraPosition!=CameraPositionMode.FRONTALE)lineConfirmed=false
        lineConfirmed=lineConfirmed&&FinishLineValidator.error(detector.config.zone,detector.config.finishLine)==null
        cameraPositionQuick.text="POSIZIONE\nFRONTALE";referenceQuick.text=quickReferenceLabel(AiReferenceMode.BOTTOM_CENTER)
        saveOperatorConfig();saveDetectionConfig();savePersistentUiState()
        preferences.edit().putString("aiDetectorModel",AiDetectorModel.EFFICIENTDET_LITE0_INT8.name).apply()
        trialPresetButton.text="AI\nATTIVO"
        if(aiDetector.detectorModel!=AiDetectorModel.EFFICIENTDET_LITE0_INT8) {
            operatorStatus.text="COLLAUDO AI configurato · inizializzo EfficientDet"
            recreate();return
        }
        operatorStatus.text=if(lineConfirmed) "COLLAUDO AI · EfficientDet · Tracking H · replay ${replayDurationSeconds}s"
            else "COLLAUDO AI · riallinea e conferma la linea per la nuova geometria camera"
        showScreen(AppScreen.DETECTION)
        Toast.makeText(this,"COLLAUDO AI pronto · linea e verso preservati",Toast.LENGTH_LONG).show()
    }
    private fun geometrySignature():String {
        val manager=getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
        val cameraId=manager.cameraIdList.firstOrNull { manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING)==CameraCharacteristics.LENS_FACING_BACK } ?: "back-default"
        val orientation=runCatching { manager.getCameraCharacteristics(cameraId).get(CameraCharacteristics.SENSOR_ORIENTATION) ?: -1 }.getOrDefault(-1)
        return "$cameraId|sensor=$orientation|display=${preview.display?.rotation ?: 0}|request=${resolution.selectedItem ?: "1280x720"}|cameraPosition=$cameraPositionMode|scale=${preview.scaleType}"
    }
    private fun checkGeometryCompatibility() {
        val current=geometrySignature();savedGeometrySignature=preferences.getString("geometrySignature",null)
        if(savedGeometrySignature==null) {
            lineConfirmed=FinishLineValidator.error(detector.config.zone,detector.config.finishLine)==null
            if(lineConfirmed) saveOperatorConfig()
        } else if(!FinishLineConfigPolicy.compatible(true,savedGeometrySignature,current)) {
            lineConfirmed=false;operatorStatus.text="Campo visivo cambiato: trascina la linea sulla preview per riallinearla."
        } else lineConfirmed=FinishLineValidator.error(detector.config.zone,detector.config.finishLine)==null
        if(::startButton.isInitialized) startButton.isEnabled=lineConfirmed
        if(::operationButtons.isInitialized && operationButtons.childCount>0) operationButtons.getChildAt(0).isEnabled=lineConfirmed && !active
    }
    private fun saveOperatorConfig() {
        val line=detector.config.finishLine
        savedGeometrySignature=geometrySignature()
        preferences.edit().putString("cameraPosition",cameraPositionMode.name).putString("crossingMode",crossingMode.name)
            .putFloat("lineAx",line.a.x).putFloat("lineAy",line.a.y).putFloat("lineBx",line.b.x).putFloat("lineBy",line.b.y).putInt("lineSide",line.validSide)
            .putInt("photoProfile",photoProfile.selectedItemPosition).putString("photoOffsets",photoOffsets.text.toString())
            .putInt("storageLimitMiB",storageLimit.text.toString().toIntOrNull()?.coerceIn(16,2048)?:512)
            .putBoolean("lineConfirmed",lineConfirmed).putString("geometrySignature",savedGeometrySignature).apply()
    }
    private fun applyPhotoProfileSelection(index:Int,persist:Boolean) {
        if(index<PhotoProfile.entries.size) {
            photoOffsets.setText(PhotoProfile.entries[index].offsetsMs.joinToString(","))
            photoOffsets.isFocusable=false;photoOffsets.isClickable=false
        } else {
            photoOffsets.isFocusableInTouchMode=true;photoOffsets.isClickable=true
            photoOffsets.hint="Offset personalizzati (ms, virgole)"
        }
        val name=if(index<PhotoProfile.entries.size) PhotoProfile.entries[index].name else "Personalizzato"
        photoProfileQuick.text="PROFILO FOTOGRAFICO\n$name · ${photoOffsets.text} ms"
        if(persist && !restoringOperatorConfig && ::storageLimit.isInitialized) saveOperatorConfig()
    }
    private fun saveDetectionConfig() {
        val c=detector.config
        preferences.edit().putString("detectionProfile",DetectionProfile.entries[detectionProfileSpinner.selectedItemPosition.coerceIn(0,DetectionProfile.entries.lastIndex)].name)
            .putInt("detectionSensitivity",c.sensitivity).putInt("detectionMinimumArea",c.minimumAreaPercent).putInt("detectionSampleStep",c.sampleStep)
            .putInt("detectionConfirmationFrames",c.confirmationFrames).putInt("detectionLowerReference",c.lowerReferencePercent).putFloat("detectionHysteresis",c.lineHysteresis)
            .putFloat("roiLeft",c.zone.left).putFloat("roiTop",c.zone.top).putFloat("roiRight",c.zone.right).putFloat("roiBottom",c.zone.bottom)
            .putInt("bufferMemoryMiB",memory.text.toString().toIntOrNull()?.coerceIn(8,128)?:64).putInt("bufferDurationMs",duration.selectedItem.toString().substringBefore(' ').toIntOrNull()?:1000).apply()
    }
    private fun savePersistentUiState() {
        if(!::mode.isInitialized) return
        saveOperatorConfig()
        preferences.edit().putInt("mode",mode.selectedItemPosition).putInt("resolution",resolution.selectedItemPosition)
            .putInt("fps",fps.selectedItemPosition).putInt("bufferType",bufferType.selectedItemPosition)
            .putInt("visualization",visualizationSpinner.selectedItemPosition).putBoolean("detailedDiagnostics",detailedDiagnostics).putBoolean("minimumPerformance",minimumPerformanceMode)
            .putString("photoOffsets",photoOffsets.text.toString()).apply()
        if(::detectionProfileSpinner.isInitialized) saveDetectionConfig()
    }
    private fun onDetectionSettingsChanged() {
        if(restoringOperatorConfig || applyingDetectionProfile) return
        if(::detectionProfileSpinner.isInitialized && detectionProfileSpinner.selectedItemPosition!=DetectionProfile.PERSONALIZZATO.ordinal) detectionProfileSpinner.setSelection(DetectionProfile.PERSONALIZZATO.ordinal)
        if(::detectionProfileSpinner.isInitialized) saveDetectionConfig()
    }
    private fun configureDetectionProfileListener() {
        detectionProfileSpinner.onItemSelectedListener=simpleSelection { index ->
            if(!restoringOperatorConfig && index<DetectionProfile.PERSONALIZZATO.ordinal) {
                applyingDetectionProfile=true
                detector.config=DetectionProfiles.apply(DetectionProfile.entries[index],detector.config)
                sensitivityInput.setText(detector.config.sensitivity.toString());minimumAreaInput.setText(detector.config.minimumAreaPercent.toString())
                confirmationFramesInput.setText(detector.config.confirmationFrames.toString());lowerReferenceInput.setText(detector.config.lowerReferencePercent.toString())
                hysteresisInput.setText((detector.config.lineHysteresis*1000).toInt().toString())
                sampleStepSpinner.setSelection(listOf(4,8,12,16).indexOf(detector.config.sampleStep).coerceAtLeast(0))
                applyingDetectionProfile=false;updateConfirmationTime();saveDetectionConfig()
            }
        }
    }
    private fun restoreOperatorConfig() {
        restoringOperatorConfig=true
        mode.setSelection(preferences.getInt("mode",5).coerceIn(0,5))
        aiRateSpinner.setSelection(listOf(3,5,8,10,15).indexOf(preferences.getInt("aiInferenceHz",8)).takeIf { it>=0 } ?: 2)
        resolution.setSelection(preferences.getInt("resolution",1).coerceIn(0,2))
        fps.setSelection(preferences.getInt("fps",0).coerceIn(0,fps.adapter.count-1))
        bufferType.setSelection(preferences.getInt("bufferType",bufferType.selectedItemPosition).coerceIn(0,bufferType.adapter.count-1))
        visualizationSpinner.setSelection(preferences.getInt("visualization",0).coerceIn(0,visualizationSpinner.adapter.count-1))
        diagnosticViewMode=DiagnosticVisualMode.entries[visualizationSpinner.selectedItemPosition]
        motionOverlay.visualMode=diagnosticViewMode
        detailedDiagnostics=preferences.getBoolean("detailedDiagnostics",false)
        diagnosticsToggle.isChecked=detailedDiagnostics
        minimumPerformanceMode=preferences.getBoolean("minimumPerformance",false)
        minPerformanceToggle.isChecked=minimumPerformanceMode
        if(minimumPerformanceMode) { detailedDiagnostics=false;diagnosticsToggle.isChecked=false;visualizationSpinner.setSelection(0);diagnosticViewMode=DiagnosticVisualMode.NORMALE;motionOverlay.visualMode=diagnosticViewMode }
        panel.visibility=if(detailedDiagnostics) View.VISIBLE else View.GONE
        val base=MotionConfig()
        val profile=runCatching { DetectionProfile.valueOf(preferences.getString("detectionProfile",DetectionProfile.BASE.name)!!) }.getOrDefault(DetectionProfile.BASE)
        val savedZone=runCatching { NormalizedZone(preferences.getFloat("roiLeft",FinishGeometryPresets.FRONT_ZONE.left),preferences.getFloat("roiTop",FinishGeometryPresets.FRONT_ZONE.top),preferences.getFloat("roiRight",FinishGeometryPresets.FRONT_ZONE.right),preferences.getFloat("roiBottom",FinishGeometryPresets.FRONT_ZONE.bottom)) }.getOrDefault(FinishGeometryPresets.FRONT_ZONE)
        detector.config=detector.config.copy(zone=savedZone,sensitivity=preferences.getInt("detectionSensitivity",base.sensitivity).coerceIn(1,100),minimumAreaPercent=preferences.getInt("detectionMinimumArea",base.minimumAreaPercent).coerceIn(1,50),sampleStep=preferences.getInt("detectionSampleStep",base.sampleStep).takeIf { it in listOf(4,8,12,16) }?:base.sampleStep,confirmationFrames=preferences.getInt("detectionConfirmationFrames",base.confirmationFrames).coerceIn(1,6),lowerReferencePercent=preferences.getInt("detectionLowerReference",base.lowerReferencePercent).coerceIn(55,98),lineHysteresis=preferences.getFloat("detectionHysteresis",base.lineHysteresis).coerceIn(.003f,.08f))
        sensitivityInput.setText(detector.config.sensitivity.toString());minimumAreaInput.setText(detector.config.minimumAreaPercent.toString());confirmationFramesInput.setText(detector.config.confirmationFrames.toString());lowerReferenceInput.setText(detector.config.lowerReferencePercent.toString());hysteresisInput.setText((detector.config.lineHysteresis*1000).toInt().toString())
        sampleStepSpinner.setSelection(listOf(4,8,12,16).indexOf(detector.config.sampleStep).coerceAtLeast(0));detectionProfileSpinner.setSelection(profile.ordinal)
        memory.setText(preferences.getInt("bufferMemoryMiB",64).coerceIn(8,128).toString());duration.setSelection(listOf(500,1000,2000).indexOf(preferences.getInt("bufferDurationMs",1000)).takeIf { it>=0 }?:1)
        storageLimit.setText(preferences.getInt("storageLimitMiB",512).coerceIn(16,2048).toString())
        cameraPositionMode=runCatching { CameraPositionMode.valueOf(preferences.getString("cameraPosition",CameraPositionMode.FRONTALE.name)!!) }.getOrDefault(CameraPositionMode.FRONTALE)
        crossingMode=runCatching { CrossingMode.valueOf(preferences.getString("crossingMode",CrossingMode.VALID_DIRECTION.name)!!) }.getOrDefault(CrossingMode.VALID_DIRECTION)
        if(!preferences.contains("lineAx")) cameraPositionMode=CameraPositionMode.FRONTALE
        val defaults=when(cameraPositionMode) { CameraPositionMode.FRONTALE->FinishGeometryPresets.FRONT_LINE;CameraPositionMode.OBLIQUA->FinishLine.OBLIQUE;CameraPositionMode.LATERALE->FinishLine.LATERAL }
        val line=runCatching { FinishLine(NormalizedPoint(preferences.getFloat("lineAx",defaults.a.x),preferences.getFloat("lineAy",defaults.a.y)),NormalizedPoint(preferences.getFloat("lineBx",defaults.b.x),preferences.getFloat("lineBy",defaults.b.y)),preferences.getInt("lineSide",defaults.validSide)) }.getOrDefault(defaults)
        detector.config=detector.config.copy(finishLine=line,crossingMode=crossingMode,direction=MotionDirection.BOTH)
        photoProfile.setSelection(preferences.getInt("photoProfile",PhotoProfile.RAPIDO.ordinal).coerceIn(0,PhotoProfile.entries.size))
        if(photoProfile.selectedItemPosition==PhotoProfile.entries.size) photoOffsets.setText(preferences.getString("photoOffsets",photoOffsets.text.toString()))
        directionSpinner.setSelection(crossingMode.ordinal)
        cameraPositionQuick.text="POSIZIONE\n${cameraPositionMode.name}"
        savedGeometrySignature=preferences.getString("geometrySignature",null)
        motionOverlay.updateConfig(detector.config)
        lineConfirmed=preferences.getBoolean("lineConfirmed",FinishLineValidator.error(detector.config.zone,detector.config.finishLine)==null)
        val schema=preferences.getInt("uiSchemaVersion",0)
        if(schema<11) {
            mode.setSelection(5);resolution.setSelection(1);fps.setSelection(4);bufferType.setSelection(1)
            duration.setSelection(1);memory.setText("64")
            if(!preferences.contains("cameraPosition")) cameraPositionMode=CameraPositionMode.FRONTALE
            if(!preferences.contains("detectionProfile") || profile!=DetectionProfile.PERSONALIZZATO) {
                detectionProfileSpinner.setSelection(DetectionProfile.COLLAUDO_FRONTALE.ordinal)
                detector.config=DetectionProfiles.apply(DetectionProfile.COLLAUDO_FRONTALE,detector.config)
            }
            if(!preferences.contains("photoProfile")) photoProfile.setSelection(PhotoProfile.RAPIDO.ordinal)
            diagnosticsToggle.isChecked=true;detailedDiagnostics=true;minPerformanceToggle.isChecked=false;minimumPerformanceMode=false
            visualizationSpinner.setSelection(DiagnosticVisualMode.NORMALE.ordinal);motionOverlay.visualMode=DiagnosticVisualMode.NORMALE
            lineConfirmed=lineConfirmed || FinishLineValidator.error(detector.config.zone,detector.config.finishLine)==null
            preferences.edit().putInt("uiSchemaVersion",11).apply()
        }
        restoringOperatorConfig=false
    }

    private fun startCapture() {
        val provider = cameraProvider ?: return
        if (active) return
        if(mode.selectedItemPosition==5 && useAiPersonEngine) {
            aiDetector.reset();arrivalCueRouter.reset()
            synchronized(aiHistoryLock) { aiFrameHistory.clear() }
        }
        var validatedPreviewTransform:OutputTransform?=null
        if(mode.selectedItemPosition==5) {
            checkGeometryCompatibility()
            if(!lineConfirmed){operatorStatus.text="Trascina A, B o la linea per riallinearla";return}
            FinishLineValidator.error(detector.config.zone,detector.config.finishLine)?.let { operatorStatus.text=it;Toast.makeText(this,it,Toast.LENGTH_LONG).show();return }
            refreshPreviewOutputTransform()
            if(previewOutputTransform==null || preview.viewPort==null) {
                val message="Geometria CameraX non pronta: attendi la preview e riprova."
                operatorStatus.text=message;Toast.makeText(this,message,Toast.LENGTH_LONG).show();return
            }
            validatedPreviewTransform=previewOutputTransform
        }
        sessionGeneration=sessionLifecycle.begin()
        activeSessionId=java.util.UUID.randomUUID().toString();sessionStartedUtcMs=System.currentTimeMillis()
        if(::aiDetector.isInitialized) aiDetector.traceSessionId=activeSessionId
        sessionStartEventSequence=eventSequence.get()
        finalSessionSnapshot=null
        acquisitionTrace.reset()
        synchronized(statsLock) { captureResultElapsedByTimestamp.clear() }
        acquisitionUnbound=false
        val selectedPhotoProfile=photoProfile.selectedItemPosition
        if(selectedPhotoProfile in PhotoProfile.entries.indices) {
            val expectedOffsets=PhotoProfile.entries[selectedPhotoProfile].offsetsMs
            if(parsePhotoOffsets()!=expectedOffsets) photoOffsets.setText(expectedOffsets.joinToString(","))
        }
        activePhotoOffsets=parsePhotoOffsets()
        sessionMode=mode.selectedItemPosition
        // The Preview use case is rebound below. Its pre-bind OutputTransform can describe
        // the preview-only viewport, so do not feed it to ImageAnalysis for this session.
        sessionPreviewOutputTransform=null
        sessionPreviewTransformReady=mode.selectedItemPosition!=5
        activeStorageLimitMiB=storageLimit.text.toString().toLongOrNull()?.coerceIn(16,2048)?:512
        sessionBufferDurationMs=duration.selectedItem.toString().substringBefore(' ').toLongOrNull()?:1000L
        sessionBufferMaxBytes=(memory.text.toString().toLongOrNull()?:64L)*1024*1024
        sessionPreviewScaleTypeName=preview.scaleType.name
        sessionMotionConfig=detector.config
        sessionGeometrySamples=ConcurrentHashMap.newKeySet()
        replayRecorder=null;aiDetector.replayRecorder=null
        if(configuredReplayDurationSeconds>0) {
            val estimate=ReplayRecordingEstimate.calculate(configuredReplayDurationSeconds,aiDetector.inferenceHz,recordReplayRgbInputs,replayColorFps,recordReplayColorFrames)
            val required=estimate.totalBytes+32L*1024*1024
            if(estimate.totalBytes>REPLAY_RECORDER_MAX_BYTES || filesDir.usableSpace<required) {
                Toast.makeText(this,"Replay non avviato: stima ${"%.0f".format(estimate.totalMiB)} MiB, limite 512 MiB o spazio libero insufficiente",Toast.LENGTH_LONG).show()
            } else runCatching {
                ContinuousReplayRecorder(File(filesDir,"replay/$activeSessionId"),activeSessionId,configuredReplayDurationSeconds,
                    recordReplayRgbInputs,replayConfigurationJson(estimate).toString(),includeColorFrames=recordReplayColorFrames,
                    colorFps=if(recordReplayColorFrames) replayColorFps else 0) { completedReplay ->
                    runOnUiThread {
                        if(replayRecorder?.sessionId==completedReplay.sessionId) aiDetector.replayRecorder=null
                        Toast.makeText(this,"Replay ${completedReplay.durationNs/1_000_000_000}s · Y ${completedReplay.framesWritten} · colore ${completedReplay.colorFramesWritten} (persi ${completedReplay.colorFramesLost}) · ${completedReplay.bytesWritten/1048576} MiB · ${completedReplay.error ?: completedReplay.directory.absolutePath}",Toast.LENGTH_LONG).show()
                        if(active) render()
                    }
                }.also { replayRecorder=it;aiDetector.replayRecorder=it }
            }.onFailure { Toast.makeText(this,"Replay non avviato: ${it.message}",Toast.LENGTH_LONG).show() }
        }
        refreshPreviewOutputTransform();geometryCheckpoint("BEFORE_START")
        val size = when (resolution.selectedItemPosition) { 0 -> android.util.Size(640, 480); 2 -> android.util.Size(1920, 1080); else -> android.util.Size(1280, 720) }
        requestedFps = fps.selectedItem.toString()
        val ratio = if (size.width * 9 == size.height * 16) AspectRatio.RATIO_16_9 else AspectRatio.RATIO_4_3
        val selector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy(ratio, AspectRatioStrategy.FALLBACK_RULE_AUTO))
            .setResolutionStrategy(ResolutionStrategy(size, ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)).build()
        val targetRotation=preview.display?.rotation ?: android.view.Surface.ROTATION_0
        cameraTargetRotation=targetRotation
        val pBuilder = Preview.Builder().setTargetRotation(targetRotation).setResolutionSelector(selector)
        val aBuilder = ImageAnalysis.Builder().setTargetRotation(targetRotation).setResolutionSelector(selector).setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
        val target = when (fps.selectedItemPosition) { 1 -> 15; 2 -> 20; 3 -> 24; 4 -> 30; 5 -> 60; else -> 0 }
        val manager = getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
        val backId = manager.cameraIdList.firstOrNull { manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK }
        val available = backId?.let { manager.getCameraCharacteristics(it).get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList() }.orEmpty()
        fpsRanges = available.joinToString().ifEmpty { "non esposti" }
        val fpsChoices = mutableListOf("Auto", "15 FPS fissi", "20 FPS fissi", "24 FPS fissi", "30 FPS fissi")
        if (available.any { it.lower == 60 && it.upper == 60 }) fpsChoices += "60 FPS fissi"
        val priorTarget = target
        fps.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, fpsChoices)
        fps.setSelection(when (priorTarget) { 15 -> 1; 20 -> 2; 24 -> 3; 30 -> 4; 60 -> 5; else -> 0 }.coerceAtMost(fpsChoices.lastIndex))
        val selectedChoice = FpsRangeSelector.choose(target.takeIf { it > 0 }, available.map { FpsRange(it.lower, it.upper) })
        val selectedRange = selectedChoice?.let { choice -> available.firstOrNull { it.lower == choice.lower && it.upper == choice.upper } }
        if (target > 0 && selectedRange != null) {
            appliedFps = "richiesto [$target,$target], configurato $selectedRange"
            Camera2Interop.Extender(pBuilder).setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, selectedRange)
            Camera2Interop.Extender(aBuilder).setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, selectedRange)
        } else if (target > 0) appliedFps = "richiesto [$target,$target], nessun range compatibile; Auto CameraX"
        else appliedFps = "Auto intenzionale; range deciso da CameraX"
        Camera2Interop.Extender(pBuilder).setSessionCaptureCallback(object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                result.get(CaptureResult.CONTROL_AE_TARGET_FPS_RANGE)?.let { observedFps = "CaptureResult $it" }
                val sensorTimestamp = result.get(CaptureResult.SENSOR_TIMESTAMP)
                val callbackElapsedNs = SystemClock.elapsedRealtimeNanos()
                synchronized(statsLock) {
                    captureResults++
                    if (sensorTimestamp != null) {
                        captureResultElapsedByTimestamp[sensorTimestamp] = callbackElapsedNs
                        if (deliveredSensorTimestamps.remove(sensorTimestamp)) noteCaptureCorrelation(result.frameNumber)
                        else {
                            captureFrameByTimestamp[sensorTimestamp] = result.frameNumber
                            captureTimestampOrder.add(sensorTimestamp)
                            while (captureFrameByTimestamp.size > 512) captureTimestampOrder.poll()?.let { expired ->
                                captureFrameByTimestamp.remove(expired)
                                captureResultElapsedByTimestamp.remove(expired)
                            }
                        }
                    }
                }
            }
        })
        val p = pBuilder.build(); p.setSurfaceProvider(preview.surfaceProvider)
        val analyzer = aBuilder.build()
        val analyzerSessionId = activeSessionId
        val analyzerSessionGeneration = sessionGeneration
        val callbackDiagnostics = AnalyzerSessionDiagnostics()
        analyzerSessionDiagnostics = callbackDiagnostics
        analyzer.setAnalyzer(cameraExecutor) { proxy ->
            val entered = SystemClock.elapsedRealtimeNanos()
            if (analyzerSessionId != activeSessionId || analyzerSessionGeneration != sessionGeneration) {
                closeLateAnalyzerProxy(proxy,callbackDiagnostics,stale=true)
                return@setAnalyzer
            }
            if(sessionState!=SessionLifecycleState.RUNNING) {
                closeLateAnalyzerProxy(proxy,callbackDiagnostics,stale=false)
                return@setAnalyzer
            }
            val imageInfo = proxy.imageInfo
            val sensor = imageInfo.timestamp
            val activeMode = sessionMode
            val analyzerFrameId=frameId.incrementAndGet()
            var copyNs = 0L
            var acquired = false
            var failed = false
            var failureStage = "image"
            var failureMessage = ""
            var gapRecorded = false
            var deferredFrame: BufferedFrame? = null
            var motionEventsThisFrame: List<MotionEvent> = emptyList()
            var motionResult: MotionFrameResult? = null
            var sensorIntervalNs=0L
            var callbackIntervalNs=0L
            var captureToAnalyzerNs=0L
            var recorderYNs=0L
            var recorderColorNs=0L
            var visualLumaNs=0L
            var aiSubmissionNs=0L
            var ringAcquireNs=0L
            var ringCopyNs=0L
            var proxyCloseNs=0L
            val analyzerThread=Thread.currentThread()
            acquisitionHealthMonitor.onCallback(entered)
            synchronized(statsLock) {
                received++
                if (startSensorTimestampNs == 0L) startSensorTimestampNs = sensor
                captureResultElapsedByTimestamp.remove(sensor)?.let { captureElapsed ->
                    captureToAnalyzerNs=(entered-captureElapsed).coerceAtLeast(0L)
                }
                val matchedCaptureFrame = captureFrameByTimestamp.remove(sensor)
                if (matchedCaptureFrame != null) noteCaptureCorrelation(matchedCaptureFrame) else {
                    deliveredSensorTimestamps.add(sensor)
                    deliveredTimestampOrder.add(sensor)
                    while (deliveredSensorTimestamps.size > 512) deliveredTimestampOrder.poll()?.let(deliveredSensorTimestamps::remove)
                }
                if (prevSensor > 0 && sensor > prevSensor) {
                    val gap = sensor - prevSensor
                    sensorIntervalNs=gap
                    addInterval(sensorIntervals, gap)
                    if (gap > 100_000_000L) {
                        gapRecorded = true
                        longGapCount++
                        if (temporalGaps.size == 20) temporalGaps.removeFirst()
                        temporalGaps.addLast(TemporalGap(entered - sessionStart, gap, modeName(activeMode), previousCopyNs,
                            previousProxyHoldNs, jpegBusy.get(), jpegExecutor.queue.size, 0L))
                    }
                }
                if (prevCallback > 0 && entered > prevCallback) {
                    callbackIntervalNs=entered-prevCallback
                    addInterval(callbackIntervals, callbackIntervalNs)
                }
                if (sourceRealtime && entered >= sensor) addInterval(sensorAnalyzerDelays, entered - sensor)
                prevSensor = sensor; prevCallback = entered
                sensorToElapsedOffsetNs = entered - sensor
            }
            try {
                val img = proxy.image ?: throw IllegalStateException("ImageProxy senza immagine")
                if (activeMode == 1) {
                    val plane = img.planes[0]
                    val buf = plane.buffer.duplicate()
                    val pct = (roi.text.toString().toIntOrNull() ?: 100).coerceIn(1, 100) / 100.0
                    val rw = (img.width * pct).toInt().coerceAtLeast(1); val rh = (img.height * pct).toInt().coerceAtLeast(1)
                    val left = (img.width - rw) / 2; val top = (img.height - rh) / 2
                    var sum = 0L; var count = 0L
                    for (y in top until top + rh step 2) for (x in left until left + rw step 2) { sum += buf.get(y * plane.rowStride + x * plane.pixelStride).toInt() and 255; count++ }
                    lastLumaMean = if (count > 0) sum.toDouble() / count else Double.NaN
                } else if (activeMode == 5) {
                    failureStage = "geometry"
                    val plane=img.planes[0]
                    val proxyCrop=proxy.cropRect
                    val actualCrop=NormalizedCrop(proxyCrop.left.toFloat()/img.width,proxyCrop.top.toFloat()/img.height,proxyCrop.right.toFloat()/img.width,proxyCrop.bottom.toFloat()/img.height)
                    lastObservedCrop=actualCrop
                    lastObservedRotation=imageInfo.rotationDegrees
                    if(!sessionPreviewTransformReady) error("Trasformazione PreviewView post-bind non ancora disponibile")
                    val previewTransform=sessionPreviewOutputTransform ?: error("Trasformazione PreviewView post-bind non disponibile")
                    val imageTransform=imageProxyTransformFactory.getOutputTransform(proxy)
                    val coordinateMapper=CameraXFrameCoordinateMapper(
                        preview.width.coerceAtLeast(1),preview.height.coerceAtLeast(1),img.width,img.height,
                        ImageProxyPixelCrop(proxyCrop.left,proxyCrop.top,proxyCrop.right,proxyCrop.bottom),imageInfo.rotationDegrees)
                    if(sessionGeometrySamples.size<16) {
                        val previewMatrix=FloatArray(9);previewTransform.matrix.getValues(previewMatrix)
                        val imageMatrix=FloatArray(9);imageTransform.matrix.getValues(imageMatrix)
                        val cameraXRawMatrix=Matrix();CoordinateTransform(previewTransform,imageTransform).transform(cameraXRawMatrix)
                        val cameraXMatrix=FloatArray(9);cameraXRawMatrix.getValues(cameraXMatrix)
                        val previewViewport=outputTransformViewPortSize(previewTransform)
                        val imageViewport=outputTransformViewPortSize(imageTransform)
                        sessionGeometrySamples.add("frame=$analyzerFrameId|sourceTimestampNs=$sensor|previewPixels=${preview.width}x${preview.height}|imageProxyPixels=${img.width}x${img.height}|imageProxyCropRect=$proxyCrop|androidImageCropRect=${img.cropRect}|imageRotationDegrees=${imageInfo.rotationDegrees}|imageFactoryCropRect=${imageProxyTransformFactory.isUsingCropRect}|imageFactoryRotationDegrees=${imageProxyTransformFactory.isUsingRotationDegrees}|previewOutputViewPort=$previewViewport|imageOutputViewPort=$imageViewport|sharedViewPort=$viewPortDescription|previewMatrix=${previewMatrix.joinToString(",")}|imageMatrix=${imageMatrix.joinToString(",")}|cameraXPreviewToImageMatrix=${cameraXMatrix.joinToString(",")}|normalizedPreviewToImage=${coordinateMapper.normalizedPreviewToImage}")
                    }
                    if(diagnosticYCaptureNextSession.compareAndSet(true,false)) captureDiagnosticYFrame(
                        plane.buffer,plane.rowStride,plane.pixelStride,img.width,img.height,proxyCrop,img.cropRect,imageInfo.rotationDegrees,
                        previewTransform,imageTransform,analyzerFrameId,sensor,coordinateMapper.normalizedPreviewToImage
                    )
                    replayRecorder?.takeIf { it.recording }?.let { recorder ->
                        val replayMetadata=ReplayFrameMetadata(analyzerFrameId,sensor,img.width,img.height,actualCrop,imageInfo.rotationDegrees,coordinateMapper.normalizedPreviewToImage,analyzerSessionId,
                            preview.width.coerceAtLeast(1),preview.height.coerceAtLeast(1))
                        val yRecordStart=SystemClock.elapsedRealtimeNanos()
                        recorder.recordY(plane.buffer,plane.rowStride,plane.pixelStride,img.width,img.height,replayMetadata)
                        recorderYNs=SystemClock.elapsedRealtimeNanos()-yRecordStart
                        val colorRecordStart=SystemClock.elapsedRealtimeNanos()
                        recorder.recordColor(img.planes[0].buffer,img.planes[0].rowStride,img.planes[0].pixelStride,
                            img.planes[1].buffer,img.planes[1].rowStride,img.planes[1].pixelStride,
                            img.planes[2].buffer,img.planes[2].rowStride,img.planes[2].pixelStride,
                            img.width,img.height,replayMetadata,entered)
                        recorderColorNs=SystemClock.elapsedRealtimeNanos()-colorRecordStart
                    }
                    if(useAiPersonEngine) {
                        if(aiBenchWindowStartNs==0L) aiBenchWindowStartNs=entered
                        aiBenchCameraFrames++
                        val benchElapsed=entered-aiBenchWindowStartNs
                        if(benchElapsed>=1_000_000_000L) {
                            val c=aiDetector.counters();val seconds=benchElapsed/1e9
                            android.util.Log.i("GranVolpeBench","window cameraFps=${"%.2f".format(aiBenchCameraFrames/seconds)} inferenceSubmittedPerSec=${"%.2f".format((c.submitted-aiBenchPrevSubmitted)/seconds)} inferenceCompletedPerSec=${"%.2f".format((c.completed-aiBenchPrevCompleted)/seconds)} skippedRate=${c.skippedRate-aiBenchPrevRateSkipped} skippedBusy=${c.skippedBusy-aiBenchPrevBusySkipped} frameReplaced=${c.replacedFrames} latencyMeanMs=${"%.2f".format(c.meanMs)} latencyP95Ms=${"%.2f".format(c.p95Ms)} preprocessMeanMs=${"%.2f".format(c.preprocessMeanMs)} modelMeanMs=${"%.2f".format(c.modelMeanMs)} postprocessMeanMs=${"%.2f".format(c.postprocessMeanMs)} trackingMeanMs=${"%.2f".format(c.trackingMeanMs)} traceUpdateMeanNs=${"%.0f".format(aiDetector.traceUpdateMeanNs())} error=${c.error ?: "none"}")
                            aiBenchWindowStartNs=entered;aiBenchCameraFrames=0;aiBenchPrevSubmitted=c.submitted;aiBenchPrevCompleted=c.completed;aiBenchPrevRateSkipped=c.skippedRate;aiBenchPrevBusySkipped=c.skippedBusy
                        }
                        failureStage="ai_copy"
                        val planes=img.planes
                    if(aiDetector.trackingConfig.visualTrackingEnabled) {
                        failureStage="visual_luma_copy"
                        val visualStart=SystemClock.elapsedRealtimeNanos()
                        aiDetector.observeLumaFrame(planes[0].buffer, img.width, img.height, planes[0].rowStride, planes[0].pixelStride, sensor)
                        visualLumaNs=SystemClock.elapsedRealtimeNanos()-visualStart
                    }
                        val aiSubmitStart=SystemClock.elapsedRealtimeNanos()
                        aiDetector.submitPlanes(planes[0].buffer,planes[0].rowStride,planes[0].pixelStride,
                            planes[1].buffer,planes[1].rowStride,planes[1].pixelStride,
                            planes[2].buffer,planes[2].rowStride,planes[2].pixelStride,
                            img.width,img.height,sensor,analyzerFrameId,coordinateMapper.normalizedPreviewToImage,
                            preview.width.coerceAtLeast(1),preview.height.coerceAtLeast(1),entered,analyzerSessionId)
                        aiSubmissionNs=SystemClock.elapsedRealtimeNanos()-aiSubmitStart
                    } else {
                    val maskNow=SystemClock.elapsedRealtimeNanos();val includeMask=!minimumPerformanceMode && diagnosticViewMode==DiagnosticVisualMode.MOVIMENTO && maskNow-lastMaskBuildNs>=100_000_000L
                    if(includeMask) lastMaskBuildNs=maskNow
                    failureStage = "detector"
                    callbackDiagnostics.detectorCalls.incrementAndGet()
                    val result=detector.processY(plane.buffer,plane.rowStride,plane.pixelStride,img.width,img.height,
                        imageInfo.rotationDegrees,preview.width.coerceAtLeast(1),preview.height.coerceAtLeast(1),sensor,
                        actualCrop,includeMask,coordinateMapper)
                    callbackDiagnostics.detectorReturns.incrementAndGet()
                    motionResult=result
                    motionEventsThisFrame=result.events
                    val frameConfig=sessionMotionConfig ?: detector.config
                    failureStage = "geometry"
                    sessionGeometrySamples.add("analysis=${img.width}x${img.height}|rotationDegrees=${imageInfo.rotationDegrees}|targetRotation=$cameraTargetRotation|sensorOrientation=$cameraSensorOrientation|crop=$actualCrop|preview=${preview.width}x${preview.height}|scaleType=$sessionPreviewScaleTypeName|viewPort=$viewPortDescription|previewToImage=${coordinateMapper.normalizedPreviewToImage}")
                    if(!minimumPerformanceMode) {
                        motionDiagnosticsByTimestamp[sensor]=MotionFrameDiagnostic(frameConfig.zone,frameConfig.lineAxis,
                            frameConfig.linePosition,result.regions.toList(),result.events.toList(),img.width,img.height,
                            imageInfo.rotationDegrees,preview.width.coerceAtLeast(1),preview.height.coerceAtLeast(1),sensor,frameConfig.finishLine,frameConfig.crossingMode,
                            actualCrop,analyzerFrameId,coordinateMapper.normalizedPreviewToImage)
                        motionDiagnosticTimestampOrder.add(sensor)
                        while(motionDiagnosticsByTimestamp.size>512) motionDiagnosticTimestampOrder.poll()?.let(motionDiagnosticsByTimestamp::remove)
                    }
                    if(result.droppedRegions>0) droppedMotionRegions.addAndGet(result.droppedRegions.toLong())
                    synchronized(statsLock) { motionAnalysisNs.addLast(result.analysisNs); while(motionAnalysisNs.size>2000) motionAnalysisNs.removeFirst() }
                    if(result.readiness==MotionReadiness.CANDIDATE) candidateEvents.incrementAndGet()
                    val motionNow=SystemClock.elapsedRealtimeNanos()
                    if(motionNow-lastMotionOverlayUpdateNs>100_000_000L) {
                        lastMotionOverlayUpdateNs=motionNow
                        latestMotionResult=result
                        runOnUiThread {
                            motionOverlay.update(result)
                            operatorStatus.text=when(result.readiness) {
                                MotionReadiness.CALIBRATING -> "Calibrazione sfondo…"
                                MotionReadiness.READY -> "Pronto · eventi ${eventSequence.get()}"
                                MotionReadiness.CANDIDATE -> "Movimento candidato"
                                MotionReadiness.CONFIRMED -> if(result.events.any { it.classification==MotionClassification.SINGLE_PASS }) "Attraversamento geometrico confermato · identità da verificare" else "EVENTO DA VERIFICARE"
                            }
                        }
                    }
                    }
                }
                if (activeMode in 2..5) {
                    failureStage = "buffer_copy"
                    val luma = bufferType.selectedItemPosition == 0 && activeMode == 2
                    val copyBegin = SystemClock.elapsedRealtimeNanos()
                    val pixelCount = img.width * img.height
                    val needed = if (luma) pixelCount else pixelCount + pixelCount / 2
                    val waitStart = SystemClock.elapsedRealtimeNanos()
                    val bytes = synchronized(frames) { frames.acquireBuffer(needed) }
                    val acquireWaitNs = SystemClock.elapsedRealtimeNanos() - waitStart
                    ringAcquireNs=acquireWaitNs
                    val ringCopyStart=SystemClock.elapsedRealtimeNanos()
                    YuvCompact.copyInto(img.planes[0].buffer, img.planes[0].rowStride, img.planes[0].pixelStride,
                        img.planes[1].buffer, img.planes[1].rowStride, img.planes[1].pixelStride,
                        img.planes[2].buffer, img.planes[2].rowStride, img.planes[2].pixelStride,
                        img.width, img.height, luma, bytes)
                    ringCopyNs=SystemClock.elapsedRealtimeNanos()-ringCopyStart
                    copyNs = SystemClock.elapsedRealtimeNanos() - copyBegin
                    deferredFrame = BufferedFrame(analyzerFrameId, sensor, entered, img.width, img.height, bytes, luma, copyNs, imageInfo.rotationDegrees)
                    synchronized(statsLock) {
                        ringLockWaitNs += acquireWaitNs
                        if (gapRecorded && temporalGaps.isNotEmpty()) {
                            val last = temporalGaps.removeLast()
                            temporalGaps.addLast(last.copy(measuredWaitNs = acquireWaitNs))
                        }
                    }
                    acquired = true
                }
            } catch (error: Throwable) {
                failed = true
                failureMessage = "${error.javaClass.simpleName}: ${error.message ?: "no message"}"
                callbackDiagnostics.dropReasons[failureStage]?.incrementAndGet()
                callbackDiagnostics.lastFailure = "stage=$failureStage session=$analyzerSessionId frame=$analyzerFrameId $failureMessage"
                val stageDrops = callbackDiagnostics.dropReasons[failureStage]?.get() ?: 1L
                if (stageDrops <= 3 || stageDrops % 100L == 0L) android.util.Log.e("GranVolpeAnalyzer", callbackDiagnostics.lastFailure, error)
            }
            finally {
                val proxyCloseStart=SystemClock.elapsedRealtimeNanos()
                try {
                    proxy.close()
                    callbackDiagnostics.proxiesClosed.incrementAndGet()
                    if(activeMode==5 && useAiPersonEngine) aiDetector.markProxyClosed(analyzerFrameId,analyzerSessionId,SystemClock.elapsedRealtimeNanos())
                } catch (error: Throwable) {
                    failed = true
                    callbackDiagnostics.dropReasons["proxy_close"]?.incrementAndGet()
                    failureMessage = "${error.javaClass.simpleName}: ${error.message ?: "no message"}"
                    callbackDiagnostics.lastFailure = "stage=proxy_close session=$analyzerSessionId frame=$analyzerFrameId $failureMessage"
                    android.util.Log.e("GranVolpeAnalyzer", callbackDiagnostics.lastFailure, error)
                }
                val proxyCloseEnd=SystemClock.elapsedRealtimeNanos()
                proxyCloseNs=proxyCloseEnd-proxyCloseStart
                val holdNs = proxyCloseEnd - entered
                if (acquired && deferredFrame != null) synchronized(frames) {
                    try {
                        failureStage = "buffer_insert"
                        frames.durationNs = sessionBufferDurationMs * 1_000_000L
                        frames.maxBytes = sessionBufferMaxBytes
                        frames.add(deferredFrame!!)
                        callbackDiagnostics.ringFramesInserted.incrementAndGet()
                    } catch (error: Throwable) {
                        failed = true
                        callbackDiagnostics.dropReasons["buffer_insert"]?.incrementAndGet()
                        failureMessage = "${error.javaClass.simpleName}: ${error.message ?: "no message"}"
                        callbackDiagnostics.lastFailure = "stage=buffer_insert session=$analyzerSessionId frame=$analyzerFrameId $failureMessage"
                        android.util.Log.e("GranVolpeAnalyzer", callbackDiagnostics.lastFailure, error)
                    }
                }
                synchronized(statsLock) {
                    completed++
                    if (failed) appDrops++ else processed++
                    previousCopyNs = copyNs
                    previousProxyHoldNs = holdNs
                }
                acquisitionTrace.add(AcquisitionFrameTrace(
                    analyzerSessionId,analyzerFrameId,sensor,sensorIntervalNs,callbackIntervalNs,captureToAnalyzerNs,entered,
                    analyzerThread.name,analyzerThread.id,recorderYNs,recorderColorNs,visualLumaNs,aiSubmissionNs,
                    ringAcquireNs,ringCopyNs,holdNs,proxyCloseNs,SystemClock.elapsedRealtimeNanos()-entered,
                    activeMode==5 && useAiPersonEngine,if(failed) failureStage else null
                ))
            }
            if (activeMode == 5 && autoDetecting) motionEventsThisFrame.forEach { acceptMotionEvent(it,sensor) }
            val now = SystemClock.elapsedRealtimeNanos()
            if (now - lastUi > 1_000_000_000L) { lastUi = now; runOnUiThread { render() } }
        }
        provider.unbindAll()
        synchronized(statsLock) {
            sensorIntervals.clear(); callbackIntervals.clear(); sensorAnalyzerDelays.clear(); temporalGaps.clear()
            received = 0; processed = 0; completed = 0; appDrops = 0
            captureResults = 0; captureCorrelated = 0; captureFrameHoles = 0; ringLockWaitNs = 0; longGapCount = 0
            previousCopyNs = 0; previousProxyHoldNs = 0; lastAnalyzerCaptureFrame = -1
            prevSensor = 0; prevCallback = 0; startProcessed = 0
            motionAnalysisNs.clear()
        }
        startSensorTimestampNs=0L
        cachedMotionStats=null
        candidateEvents.set(0); confirmedEvents.set(0); ambiguousEvents.set(0); uncertainEvents.set(0); singleEvents.set(0)
        imageRequests.set(0); imagesObtained.set(0); missingImages.set(0); maxJpegDepth.set(0)
        jpegRejectedCenter.set(0);jpegRejectedAccessory.set(0);centerPhotoFailed.set(0);accessoryPhotoFailed.set(0);jpegReusedCount.set(0)
        jpegWaitTotalNs.set(0);jpegWaitMaxNs.set(0);jpegWaitSamples.set(0);synchronized(protectedFrameRefs){protectedFrameRefs.clear();protectedFrameBytes.set(0)}
        droppedMotionRegions.set(0)
        if(mode.selectedItemPosition==5) detector.resetModel()
        captureFrameByTimestamp.clear(); captureTimestampOrder.clear(); deliveredSensorTimestamps.clear(); deliveredTimestampOrder.clear()
        frames.clear()
        sessionStart = SystemClock.elapsedRealtimeNanos(); frozenDurationNs = 0
        val targetHealthFps = fps.selectedItem?.toString()?.filter(Char::isDigit)?.toIntOrNull()?.coerceAtLeast(1) ?: 30
        acquisitionHealthMonitor.start(sessionStart, targetHealthFps)
        aiBenchWindowStartNs=0L;aiBenchCameraFrames=0L;aiBenchPrevSubmitted=aiDetector.counters().submitted;aiBenchPrevCompleted=aiDetector.counters().completed;aiBenchPrevRateSkipped=aiDetector.counters().skippedRate;aiBenchPrevBusySkipped=aiDetector.counters().skippedBusy
        frozenProcessed = 0; stopRequestedElapsedNs = 0
        synchronized(statsLock) {
            received=0;processed=0;completed=0;appDrops=0;startProcessed=0
            sensorIntervals.clear();callbackIntervals.clear();sensorAnalyzerDelays.clear();temporalGaps.clear()
            captureResults=0;captureCorrelated=0;captureFrameHoles=0;ringLockWaitNs=0;longGapCount=0
            previousCopyNs=0;previousProxyHoldNs=0;lastAnalyzerCaptureFrame=-1
            prevSensor=0;prevCallback=0
        }
            active = true;sessionState=SessionLifecycleState.RUNNING;directionSpinner.isEnabled=false
            acquisitionHealthHandler.removeCallbacks(healthTick)
            acquisitionHealthHandler.postDelayed(healthTick,250L)
            showScreen(AppScreen.DETECTION)
            requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LOCKED
            motionOverlay.interactionEnabled=false
            mode.isEnabled=false;resolution.isEnabled=false;fps.isEnabled=false;duration.isEnabled=false;bufferType.isEnabled=false;memory.isEnabled=false;photoProfile.isEnabled=false
            setTreeEnabled(motionControls,false)
        requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LOCKED
        motionOverlay.interactionEnabled=false
        setTreeEnabled(motionControls,false)
        setForegroundKeepScreenOn(true)
        try {
            val sharedViewPort=preview.viewPort
            if(sessionMode==5 && sharedViewPort==null) error("ViewPort PreviewView non disponibile; attendi che la preview sia pronta.")
            viewPortDescription=sharedViewPort?.let { "aspectRatio=${it.aspectRatio},rotation=${it.rotation}" } ?: "unavailable"
            val group=androidx.camera.core.UseCaseGroup.Builder().addUseCase(p).addUseCase(analyzer)
            sharedViewPort?.let { group.setViewPort(it) }
            val camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, group.build())
            camera.cameraInfo.cameraState.observe(this) { cameraState -> recordCameraTransition("Capture CameraState=${cameraState.type} error=${cameraState.error?.code ?: "none"}") }
            val c2 = Camera2CameraInfo.from(camera.cameraInfo)
            cameraSensorOrientation=c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_ORIENTATION)
            val chars = c2.getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            fpsRanges = chars?.joinToString() ?: "non esposti"
            timestampSource = when (c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)) { CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME -> "REALTIME (boottime)"; CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN -> "UNKNOWN"; else -> "non dichiarato" }
            sourceRealtime = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
            preview.post { refreshBoundSessionPreviewTransform(0) }
            render()
            preview.post {
                analyzer.resolutionInfo?.resolution?.let {
                    actualSize = "${it.width}x${it.height}" + if (it == size) "" else " (fallback da $size)"
                }
                p.resolutionInfo?.resolution?.let {
                    previewSize = "${it.width}x${it.height}" + if (it == size) "" else " (fallback da $size)"
                }
                render()
            }
        } catch (e: Exception) {
            active = false;sessionState=SessionLifecycleState.ERROR;sessionLifecycle.fail(sessionGeneration);directionSpinner.isEnabled=true;motionOverlay.interactionEnabled=true
            requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
            mode.isEnabled=true;resolution.isEnabled=true;fps.isEnabled=true;duration.isEnabled=true;bufferType.isEnabled=true;memory.isEnabled=true;photoProfile.isEnabled=true
            setTreeEnabled(motionControls,true)
            status("Avvio CameraX fallito: ${e.message}")
        }
    }

    private fun refreshBoundSessionPreviewTransform(attempt:Int) {
        if(!active || sessionMode!=5) return
        refreshPreviewOutputTransform()
        val bound=previewOutputTransform
        if(bound!=null && preview.viewPort!=null) {
            sessionPreviewOutputTransform=bound
            sessionPreviewTransformReady=true
            geometryCheckpoint("AFTER_START_BIND")
            return
        }
        if(attempt<20) preview.postDelayed({ refreshBoundSessionPreviewTransform(attempt+1) },50L)
        else runOnUiThread { operatorStatus.text="Trasformazione CameraX post-bind non disponibile; fermare e riavviare la sessione." }
    }

    private fun replayConfigurationJson(estimate:ReplayRecordingEstimate):org.json.JSONObject {
        val ai=aiDetector.trackingConfig
        val motion=detector.config
        val line=motion.finishLine
        return org.json.JSONObject().put("schemaVersion",2).put("replayFormatVersion",2).put("sessionId",activeSessionId).put("appVersion",packageManager.getPackageInfo(packageName,0).versionName)
            .put("coordinateTransformEncoding","NORMALIZED_PREVIEW_TO_IMAGE_V3")
            .put("replayDurationSeconds",configuredReplayDurationSeconds).put("includeAiRgbInputs",recordReplayRgbInputs)
            .put("includeColorFrames",recordReplayColorFrames).put("colorFormat","I420").put("colorFrameSize",org.json.JSONArray(listOf(REPLAY_COLOR_WIDTH,REPLAY_COLOR_HEIGHT)))
            .put("colorFpsRequested",if(recordReplayColorFrames) replayColorFps else 0).put("yFpsRequested",30)
            .put("colorSamplingPolicy","cumulative monotonic deadlines; at most one source frame per deadline; no frame duplication")
            .put("colorSampleIntervalNs",if(recordReplayColorFrames) 1_000_000_000L/replayColorFps else 0L)
            .put("estimatedBytes",estimate.totalBytes).put("maximumBytes",REPLAY_RECORDER_MAX_BYTES)
            .put("liveDetector",aiDetector.detectorModel.name).put("scheduler",aiDetector.schedulerMode.name)
            .put("trackingProfile",if(aiDetector.trackingConfig.byteTrackTwoStageEnabled) "H" else "STANDARD")
            .put("photoProfile",PhotoProfile.entries.getOrNull(photoProfile.selectedItemPosition)?.name ?: "CUSTOM")
            .put("photoOffsetsMs",org.json.JSONArray(activePhotoOffsets.toList()))
            .put("camera",org.json.JSONObject().put("requestedResolution",resolution.selectedItem.toString()).put("requestedFps",fps.selectedItem.toString())
                .put("previewScaleType",preview.scaleType.name).put("analysisYWidth",REPLAY_Y_WIDTH).put("analysisYHeight",REPLAY_Y_HEIGHT))
            .put("geometry",org.json.JSONObject().put("roi",org.json.JSONArray(listOf(motion.zone.left,motion.zone.top,motion.zone.right,motion.zone.bottom)))
                .put("finishLineA",org.json.JSONArray(listOf(line.a.x,line.a.y))).put("finishLineB",org.json.JSONArray(listOf(line.b.x,line.b.y)))
                .put("validSide",line.validSide).put("crossingMode",motion.crossingMode.name).put("direction",motion.direction.name))
            .put("motionConfig",org.json.JSONObject().put("sensitivity",motion.sensitivity).put("minimumAreaPercent",motion.minimumAreaPercent)
                .put("sampleStep",motion.sampleStep).put("cellSize",motion.cellSize).put("confirmationFrames",motion.confirmationFrames)
                .put("lowerReferencePercent",motion.lowerReferencePercent).put("lineHysteresis",motion.lineHysteresis))
            .put("aiTrackingConfig",org.json.JSONObject().put("createConfidence",ai.createConfidence).put("maintainConfidence",ai.maintainConfidence)
                .put("candidateConfidence",ai.candidateConfidence).put("minArea",ai.minArea).put("maxArea",ai.maxArea).put("minHeight",ai.minHeight)
                .put("maxAspectRatio",ai.maxAspectRatio).put("maxTrackAgeNs",ai.maxTrackAgeNs).put("confirmationHits",ai.confirmationHits)
                .put("hysteresis",ai.hysteresis).put("stableSideHits",ai.stableSideHits).put("maxCrossingIntervalNs",ai.maxCrossingIntervalNs)
                .put("referenceMode",ai.referenceMode.name).put("torsoPercent",ai.torsoPercent).put("referenceDimensionJumpRatio",ai.referenceDimensionJumpRatio)
                .put("referenceJumpFloor",ai.referenceJumpFloor).put("referenceDimensionJumpRatioTight",ai.referenceDimensionJumpRatioTight)
                .put("globalAssignmentEnabled",ai.globalAssignmentEnabled).put("replayTentativeHistory",ai.replayTentativeHistory)
                .put("visualTrackingEnabled",ai.visualTrackingEnabled).put("referenceExtremeJumpFloor",ai.referenceExtremeJumpFloor)
                .put("tightReferenceOutlierGuardEnabled",ai.tightReferenceOutlierGuardEnabled)
                .put("byteTrackTwoStageEnabled",ai.byteTrackTwoStageEnabled).put("lostTrackReassociationEnabled",ai.lostTrackReassociationEnabled)
                .put("edgeAdaptiveConfirmationEnabled",ai.edgeAdaptiveConfirmationEnabled).put("identityContinuityGuardEnabled",ai.identityContinuityGuardEnabled)
                .put("maxReassociationAgeNs",ai.maxReassociationAgeNs).put("edgeAdaptiveStartY",ai.edgeAdaptiveStartY)
                .put("edgeAdaptiveMinimumHits",ai.edgeAdaptiveMinimumHits).put("edgeAdaptiveMinimumSpanNs",ai.edgeAdaptiveMinimumSpanNs))
    }

    private fun replayStatusSuffix():String {
        val recorder=replayRecorder ?: return ""
        val s=recorder.status()
        val elapsed=(s.durationNs/1_000_000_000L).coerceAtLeast(0L)
        val target=(s.targetDurationNs/1_000_000_000L)
        if(s.recording) {
            val remaining=(target-elapsed).coerceAtLeast(0L)
            return "REC %02d:%02d".format(remaining/60,remaining%60)
        }
        return if(s.complete) "REPLAY COMPLETATO" else "REPLAY IN CHIUSURA"
    }

    private fun operatorStatusSummary(cameraFps:Double,aiFps:Double):String {
        val model=if(!useAiPersonEngine) "CLASSICO" else when(aiDetector.detectorModel) {
            AiDetectorModel.SSD_MOBILENET_V1 -> "SSD MobileNet"
            AiDetectorModel.EFFICIENTDET_LITE0_INT8 -> "EfficientDet"
        }
        val replay=replayStatusSuffix().ifEmpty { "REC OFF" }
        val arrivals=confirmedEvents.get()+ambiguousEvents.get()+uncertainEvents.get()
        return "ATTIVO · $model · CAM ${"%.1f".format(cameraFps)} FPS · AI ${"%.1f".format(aiFps)}/s\nARRIVI $arrivals · VERIFICA ${uncertainEvents.get()} · $replay"
    }

    private fun updateAcquisitionHealthUi(health:AcquisitionHealthSnapshot) {
        if(!::operatorStatus.isInitialized) return
        val elapsed=(SystemClock.elapsedRealtimeNanos()-sessionStart).coerceAtLeast(1L)/1e9
        val aiFps=if(::aiDetector.isInitialized)aiDetector.counters().completed/elapsed else 0.0
        val label=when(health.state) {
            AcquisitionHealthState.GREEN -> "ACQUISIZIONE VERDE Â· ${"%.1f".format(health.measuredFps)} FPS"
            AcquisitionHealthState.YELLOW -> "ACQUISIZIONE RIDOTTA Â· ${"%.1f".format(health.measuredFps)} FPS"
            AcquisitionHealthState.RED,AcquisitionHealthState.STALLED -> "ACQUISIZIONE DEGRADATA\nPOSSIBILI ARRIVI PERSI"
            AcquisitionHealthState.WARMING -> "ACQUISIZIONE IN AVVIO"
            AcquisitionHealthState.STOPPED -> "ACQUISIZIONE FERMA"
        }
        operatorStatus.text=operatorStatusSummary(health.measuredFps,aiFps)+"\n"+label
        if(lastHealthUiState!=health.state) {
            lastHealthUiState=health.state
            operatorStatus.setBackgroundColor(when(health.state) {
                AcquisitionHealthState.YELLOW -> 0x55ffb300
                AcquisitionHealthState.RED,AcquisitionHealthState.STALLED -> 0x66d32f2f
                else -> android.graphics.Color.TRANSPARENT
            })
            val now=SystemClock.elapsedRealtimeNanos()
            if(acquisitionAlertEnabled && (health.state==AcquisitionHealthState.RED || health.state==AcquisitionHealthState.STALLED) && now-lastAcquisitionAlertNs>=30_000_000_000L) {
                lastAcquisitionAlertNs=now
                runCatching { ToneGenerator(AudioManager.STREAM_NOTIFICATION,55).also { it.startTone(ToneGenerator.TONE_PROP_BEEP,350);it.release() } }
            }
        }
    }

    private fun showArrivalFeedback(uncertain:Boolean) {
        val generation=arrivalFeedbackGeneration.incrementAndGet()
        operatorStatus.setBackgroundColor(if(uncertain) 0x55ff9800 else 0x5532cd65)
        operatorStatus.postDelayed({ if(arrivalFeedbackGeneration.get()==generation) operatorStatus.background=null },500L)
    }

    private fun setTreeEnabled(view:View,enabled:Boolean) {
        view.isEnabled=enabled
        if(view is android.view.ViewGroup) for(i in 0 until view.childCount) setTreeEnabled(view.getChildAt(i),enabled)
    }
    private fun closeLateAnalyzerProxy(proxy:ImageProxy,diagnostics:AnalyzerSessionDiagnostics,stale:Boolean) {
        synchronized(diagnostics) {
            if(!diagnostics.frozen) {
                if(stale) diagnostics.staleCallbacks.incrementAndGet() else diagnostics.callbacksAfterStop.incrementAndGet()
            }
        }
        try {
            proxy.close()
            synchronized(diagnostics) { if(!diagnostics.frozen) diagnostics.lateProxiesClosed.incrementAndGet() }
        } catch(error:Throwable) {
            synchronized(diagnostics) {
                if(!diagnostics.frozen) {
                    diagnostics.dropReasons["proxy_close"]?.incrementAndGet()
                    diagnostics.lastFailure="stage=proxy_close-late ${error.javaClass.simpleName}: ${error.message ?: "no message"}"
                }
            }
            android.util.Log.e("GranVolpeAnalyzer","late ImageProxy close failed",error)
        }
    }
    private fun addInterval(q: ArrayDeque<Long>, v: Long) { q.addLast(v); while (q.size > 20000) q.removeFirst() }
    private fun noteCaptureCorrelation(frameNumber: Long) {
        captureCorrelated++
        if (lastAnalyzerCaptureFrame >= 0 && frameNumber > lastAnalyzerCaptureFrame + 1) captureFrameHoles += frameNumber - lastAnalyzerCaptureFrame - 1
        if (frameNumber > lastAnalyzerCaptureFrame) lastAnalyzerCaptureFrame = frameNumber
    }
    private fun modeName(index: Int) = when (index) { 0 -> "A"; 1 -> "B"; 2 -> "C"; 3 -> "D"; 4 -> "E"; 5 -> "F"; else -> "?" }
    private fun stopCapture(afterDrain: () -> Unit = {}) {
        if (!active) { afterDrain(); return }
        if (sessionState == SessionLifecycleState.STOPPING || !sessionLifecycle.requestStop(sessionGeneration)) return
        if(useAiPersonEngine) aiDetector.invalidatePendingResults()
        replayRecorder?.finish();aiDetector.replayRecorder=null
        if(mode.selectedItemPosition==5) autoDetecting=false
        acquisitionHealthMonitor.stop(SystemClock.elapsedRealtimeNanos())
        acquisitionHealthHandler.removeCallbacks(healthTick)
        active = false
        sessionState = SessionLifecycleState.STOPPING
        stopRequestedElapsedNs = SystemClock.elapsedRealtimeNanos()
        directionSpinner.isEnabled=true
        stopping = true
        val finalized = AtomicBoolean(false)
        val stopGeneration = activeSessionId
        val stopToken=sessionGeneration
        val finalize = { timedOut:Boolean ->
            if (finalized.compareAndSet(false,true) && sessionLifecycle.finishStop(stopToken)) {
                synchronized(eventLock) {
                    events.filter { it.sessionId==stopGeneration }.forEach { event ->
                        event.requests.filter { it.status==PhotoRequestStatus.WAITING || it.status==PhotoRequestStatus.LEASED }
                            .forEach { request ->
                                request.status=PhotoRequestStatus.FAILED
                                request.reason=if(timedOut) PhotoFailureReason.ACQUISITION_STOPPED else PhotoFailureReason.TIMEOUT
                                event.missing++
                                missingImages.incrementAndGet()
                            }
                    }
                }
                if (timedOut) {
                    cameraProvider?.unbindAll()
                    acquisitionUnbound=true
                }
                runOnUiThread {
                    frozenDurationNs = (stopRequestedElapsedNs - sessionStart).coerceAtLeast(0L)
                    synchronized(statsLock) { prevSensor = 0; prevCallback = 0 }
                    if (mode.selectedItemPosition==5) {
                        sessionState=SessionLifecycleState.COMPLETED
                    } else sessionState=SessionLifecycleState.IDLE
                    if(sessionMode==5) {
                        synchronized(analyzerSessionDiagnostics) { analyzerSessionDiagnostics.frozen=true }
                        finalSessionSnapshot=freezeSessionSnapshot()
                        frozenProcessed=(finalSessionSnapshot?.diagnostics?.processed?.minus(startProcessed) ?: 0L).coerceAtLeast(0L)
                        render()
                        finalSessionSnapshot=finalSessionSnapshot?.copy(summary=panel.text?.toString().orEmpty())
                        eventIoExecutor.execute {
                            aiDetector.awaitIdle(5_000)
                            getExternalFilesDir("diagnostics")?.let { root -> runCatching {
                                val sessionDiagnostics=File(root,stopGeneration)
                                aiDetector.writePipelineTrace(sessionDiagnostics)
                                acquisitionTrace.writeTo(sessionDiagnostics,acquisitionHealthMonitor.snapshot(SystemClock.elapsedRealtimeNanos()))
                            } }
                        }
                    }
                    afterDrain()
                    stopping = false
                    forceCloseAction=null
                    stopButton.text=if(sessionMode==5) "STOP" else "Arresta"
                    requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
                    motionOverlay.interactionEnabled=true
                    aiOverlay.finishLine=detector.config.finishLine
                    mode.isEnabled=true;resolution.isEnabled=true;fps.isEnabled=true;duration.isEnabled=true;bufferType.isEnabled=true;memory.isEnabled=true;photoProfile.isEnabled=true
                    setTreeEnabled(motionControls,true)
                    if(sessionMode==5) { configureFinishLineButton.isEnabled=true;confirmFinishLineButton.isEnabled=false;bindPreviewOnly() }
                    if (timedOut) operatorStatus.text="Chiusura forzata · risultati congelati · richieste foto pendenti segnate come mancanti"
                    render()
                    if (sessionMode==5) showResultsScreenIfAvailable()
                }
            }
        }
        forceCloseAction={ finalize(true) }
        val finishStop = {
            cameraProvider?.unbindAll()
            acquisitionUnbound=true
            cameraExecutor.execute {
                try { jpegExecutor.execute(PrioritizedJpegTask(Int.MAX_VALUE,Long.MAX_VALUE,SystemClock.elapsedRealtimeNanos(),{ finalize(false) },{},{})) }
                catch(_:java.util.concurrent.RejectedExecutionException) { finalize(false) }
            }
        }
        if(mode.selectedItemPosition==5) {
            operatorStatus.text="Chiusura acquisizione · attendo foto successive"
            stopButton.text="CHIUSURA FORZATA"
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                if (!finalized.get()) {
                    operatorStatus.text="Timeout arresto · chiusura forzata controllata"
                    finalize(true)
                }
            },StopDrainPolicy.WATCHDOG_MS)
            val graceMs=StopDrainPolicy.normalDrainMillis(activePhotoOffsets.maxOrNull()?:0)
            photoScheduler.schedule(finishStop,graceMs,TimeUnit.MILLISECONDS)
        } else finishStop()
    }
    private fun resetStats() = stopCapture {
        synchronized(statsLock) {
            received = 0; processed = 0; completed = 0; appDrops = 0
            sensorIntervals.clear(); callbackIntervals.clear(); sensorAnalyzerDelays.clear(); temporalGaps.clear()
            captureResults = 0; captureCorrelated = 0; captureFrameHoles = 0; ringLockWaitNs = 0; longGapCount = 0
            prevSensor = 0; prevCallback = 0; previousCopyNs = 0; previousProxyHoldNs = 0
            lastAnalyzerCaptureFrame = -1
        }
        captureFrameByTimestamp.clear(); captureTimestampOrder.clear(); deliveredSensorTimestamps.clear(); deliveredTimestampOrder.clear()
        frozenDurationNs = 0
        frames.clear()
        synchronized(jpegResults) { jpegResults.clear() }
        synchronized(stressResults) { stressResults.clear() }
        finalSessionSnapshot=null
        render()
    }

    private data class PendingJpeg(
        val id: Long, val label: String, val requestedSensorNs: Long, val configuredOffsetMs: Long?,
        val estimatedOffsetMs: Double, val latestFrameDeltaMs: Double?, val requestedAtNs: Long,
        val enqueuedAtNs: Long, val selectionNs: Long, val lease: FrameLease
    )
    private data class EncodedFrame(val file: File, val conversionNs: Long, val compressionNs: Long, val writeNs: Long)
    private data class DiagnosticsSnapshot(
        val sensor: Percentiles?, val callback: Percentiles?, val delay: Percentiles?,
        val received: Long, val processed: Long, val completed: Long, val drops: Long,
        val captureResults: Long, val correlated: Long, val frameHoles: Long, val ringWaitNs: Long,
        val longGapCount: Long, val gaps: List<TemporalGap>, val analyzerDropReasons: Map<String,Long>,
        val detectorCalls:Long,val detectorReturns:Long,val ringFramesInserted:Long,val proxiesClosed:Long,
        val lateProxiesClosed:Long,val staleAnalyzerCallbacks:Long,val callbacksAfterStop:Long,val lastAnalyzerFailure:String
    )
    private data class FrozenPhotoRequest(val offsetMs:Int,val requestedTimestampNs:Long,val selectedTimestampNs:Long?,val frameId:Long?,
        val effectiveOffsetMs:Double?,val errorMs:Double?,val status:PhotoRequestStatus,val reason:PhotoFailureReason?,val jpegNs:Long?,val reused:Boolean)
    private data class FrozenSessionEvent(val sequence:Long,val source:MotionEvent,val photos:List<StoredPhoto>,val requests:List<FrozenPhotoRequest>,val sessionId:String,val crossingId:String?)
    private data class FrozenSessionSnapshot(
        val sessionId:String,val startedUtcMs:Long,val durationNs:Long,val diagnostics:DiagnosticsSnapshot,
        val config:MotionConfig,val geometrySamples:List<String>,val mode:Int,
        val trackCount:Long,val reassociations:Long,val validCrossings:Long,val reverseCrossings:Long,
        val outsideSegmentCrossings:Long,val directionFilteredCrossings:Long,val insufficientEvidence:Long,
        val events:List<FrozenSessionEvent>,val jpegRequests:Long,val jpegObtained:Long,val jpegMissing:Long,
        val photoProfile:String,val photoOffsets:List<Int>,val requestedResolution:String,val analysisSize:String,val previewSize:String,
        val requestedFps:String,val appliedFps:String,val observedFps:String,val rotation:Int,val crop:NormalizedCrop,
        val targetRotation:Int,val sensorOrientation:Int?,
        val cameraPosition:CameraPositionMode,val bufferDurationMs:Long,val bufferMaxBytes:Long,val bufferColor:Boolean,
        val timestampSource:String,val detectionProfile:String,val summary:String=""
    )

    private fun freezeSessionSnapshot():FrozenSessionSnapshot {
        val diagnostic=synchronized(statsLock) {
            val analyzerDiagnostics=analyzerSessionDiagnostics
            DiagnosticsSnapshot(stats(sensorIntervals),stats(callbackIntervals),stats(sensorAnalyzerDelays),
                received,processed,completed,appDrops,captureResults,captureCorrelated,captureFrameHoles,
                ringLockWaitNs,longGapCount,ImmutableSnapshot.list(temporalGaps),
                analyzerDiagnostics.dropReasons.mapValues { it.value.get() },analyzerDiagnostics.detectorCalls.get(),analyzerDiagnostics.detectorReturns.get(),
                analyzerDiagnostics.ringFramesInserted.get(),analyzerDiagnostics.proxiesClosed.get(),analyzerDiagnostics.lateProxiesClosed.get(),analyzerDiagnostics.staleCallbacks.get(),
                analyzerDiagnostics.callbacksAfterStop.get(),analyzerDiagnostics.lastFailure)
        }
        val eventSnapshot=synchronized(eventLock) { ImmutableSnapshot.list(events.filter { it.sessionId==activeSessionId }.map { e ->
            val source=e.source.copy(trackIds=ImmutableSnapshot.list(e.source.trackIds))
            val photos=ImmutableSnapshot.list(e.photos.map { p -> p.copy(diagnostic=p.diagnostic?.let { d ->
                d.copy(regions=ImmutableSnapshot.list(d.regions.map { it.copy(trajectory=ImmutableSnapshot.list(it.trajectory)) }),events=ImmutableSnapshot.list(d.events.map { it.copy(trackIds=ImmutableSnapshot.list(it.trackIds)) }))
            }) })
            val requests=ImmutableSnapshot.list(e.requests.map { r -> FrozenPhotoRequest(r.offsetMs,r.requestedTimestampNs,r.selectedTimestampNs,r.frameId,r.effectiveOffsetMs,r.errorMs,r.status,r.reason,r.jpegNs,r.reused) })
            FrozenSessionEvent(e.sequence,source,photos,requests,e.sessionId,e.crossingId)
        }) }
        return FrozenSessionSnapshot(activeSessionId,sessionStartedUtcMs,frozenDurationNs,diagnostic,
            sessionMotionConfig ?: detector.config,ImmutableSnapshot.list(sessionGeometrySamples.toList().sorted()),sessionMode,
            detector.totalTracksCreated,detector.totalReassociations,detector.validCrossings,detector.reverseCrossings,
            detector.outsideSegmentCrossings,detector.discardedCrossings,detector.insufficientEvidenceCrossings,
            eventSnapshot,imageRequests.get(),imagesObtained.get(),missingImages.get(),
            photoProfile.selectedItemPosition.let { if(it<PhotoProfile.entries.size) PhotoProfile.entries[it].name else "PERSONALIZZATO" },ImmutableSnapshot.list(activePhotoOffsets),
            resolution.selectedItem?.toString().orEmpty(),actualSize,previewSize,requestedFps,appliedFps,observedFps,
            lastObservedRotation,lastObservedCrop,cameraTargetRotation,cameraSensorOrientation,cameraPositionMode,sessionBufferDurationMs,sessionBufferMaxBytes,
            bufferType.selectedItemPosition==1,timestampSource,detectionProfileSpinner.selectedItem?.toString().orEmpty())
    }

    private fun extractSelected() {
        val requestAt = SystemClock.elapsedRealtimeNanos()
        val sensorNow = estimatedSensorNow()
        val configuredOffsetMs = offset.selectedItem.toString().toLong()
        val requestedNs = sensorNow - configuredOffsetMs * 1_000_000L
        enqueueJpeg(prepareJpeg("manual", requestedNs, configuredOffsetMs, requestAt))
    }

    private fun prepareJpeg(label: String, requestedNs: Long, configuredOffsetMs: Long?, requestedAtNs: Long): PendingJpeg? {
        val selectionStart = SystemClock.elapsedRealtimeNanos()
        val latest = synchronized(frames) { frames.latestSensorNs() }
        val lease = synchronized(frames) { frames.leaseNearest(requestedNs) }
        val selectedAt = SystemClock.elapsedRealtimeNanos()
        if (lease == null) {
            synchronized(jpegResults) { jpegResults.add("$label: istante non coperto dal buffer") }
            return null
        }
        val nowSensor = estimatedSensorNow()
        return PendingJpeg(requestId.incrementAndGet(), label, requestedNs, configuredOffsetMs,
            (nowSensor - requestedNs) / 1e6, latest?.let { (it - requestedNs) / 1e6 }, requestedAtNs,
            selectedAt, selectedAt - selectionStart, lease)
    }

    private fun enqueueJpeg(request: PendingJpeg?) {
        if (request == null) { render(); return }
        val accepted=submitJpeg(10,request.id,listOf(request.lease.selected.frame)) {
                val encoded = HashMap<Long, EncodedFrame>()
                jpegBusy.set(true)
                try { processJpeg(request, encoded, SystemClock.elapsedRealtimeNanos()) }
                finally { jpegBusy.set(false); request.lease.close() }
        }
        if(accepted) {
            recordJpegQueueDepth()
        } else {
            jpegRejectedAccessory.incrementAndGet()
            request.lease.close()
            synchronized(jpegResults) { jpegResults.add("${request.label} #${request.id}: coda JPEG piena, richiesta rifiutata") }
                        val detailWasEnabled=detailedDiagnostics
                        detailedDiagnostics=true
                        render()
                        finalSessionSnapshot=freezeSessionSnapshot().copy(summary=panel.text?.toString().orEmpty())
                        detailedDiagnostics=detailWasEnabled
        }
    }

    private fun submitJpeg(priority:Int, sequence:Long, protectedFrames:List<BufferedFrame> = emptyList(), central:Boolean=false, action:()->Unit):Boolean {
        if(!central && !accessoryJpegSlots.tryAcquire()) return false
        if(!jpegTaskSlots.tryAcquire()) { if(!central) accessoryJpegSlots.release();return false }
        maxJpegDepth.updateAndGet { maxOf(it,jpegTaskSlots.inFlight()) }
        val uniqueFrames=protectedFrames.distinctBy { it.id }
        synchronized(protectedFrameRefs) { uniqueFrames.forEach { frame -> val prior=protectedFrameRefs[frame.id];if(prior==null) protectedFrameBytes.addAndGet(frame.bytes.size.toLong());protectedFrameRefs[frame.id]=frame.bytes.size to ((prior?.second?:0)+1) } }
        val enqueuedNs=SystemClock.elapsedRealtimeNanos()
        return try {
            jpegExecutor.execute(PrioritizedJpegTask(priority,sequence,enqueuedNs,action, {
                synchronized(protectedFrameRefs) { uniqueFrames.forEach { frame -> val prior=protectedFrameRefs[frame.id] ?: return@forEach;if(prior.second<=1){protectedFrameRefs.remove(frame.id);protectedFrameBytes.addAndGet(-prior.first.toLong())}else protectedFrameRefs[frame.id]=prior.copy(second=prior.second-1) } }
                if(!central) accessoryJpegSlots.release()
                jpegTaskSlots.release()
            }, { wait -> jpegWaitTotalNs.addAndGet(wait);jpegWaitSamples.incrementAndGet();jpegWaitMaxNs.updateAndGet { maxOf(it,wait) } }) )
            true
        } catch(_:java.util.concurrent.RejectedExecutionException) {
            synchronized(protectedFrameRefs) { uniqueFrames.forEach { frame -> val prior=protectedFrameRefs[frame.id] ?: return@forEach;if(prior.second<=1){protectedFrameRefs.remove(frame.id);protectedFrameBytes.addAndGet(-prior.first.toLong())}else protectedFrameRefs[frame.id]=prior.copy(second=prior.second-1) } }
            if(!central) accessoryJpegSlots.release()
            jpegTaskSlots.release(); false
        }
    }

    private fun processJpeg(request: PendingJpeg, encoded: MutableMap<Long, EncodedFrame>, taskStartedNs: Long) {
        val selected = request.lease.selected.frame
        val queueWaitNs = taskStartedNs - request.enqueuedAtNs
        val existing = encoded[selected.id]
        val reusedEncoding = existing != null
        val output = existing ?: run {
            val conversionStart = SystemClock.elapsedRealtimeNanos()
            val out = ByteArrayOutputStream()
            val yuv = if (selected.luminanceOnly) null else YuvImage(selected.bytes, ImageFormat.NV21, selected.width, selected.height, null)
            val jpegStart = SystemClock.elapsedRealtimeNanos()
            yuv?.compressToJpeg(Rect(0, 0, selected.width, selected.height), 90, out)
            var jpegBytes = out.toByteArray()
            var jpegNs = SystemClock.elapsedRealtimeNanos() - jpegStart
            if (jpegBytes.isNotEmpty() && selected.rotationDegrees % 360 != 0) {
                val bitmap = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
                if (bitmap != null) {
                    val matrix = Matrix().apply { postRotate(selected.rotationDegrees.toFloat()) }
                    val rotated = android.graphics.Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
                    val oriented = ByteArrayOutputStream(); val rotateStart = SystemClock.elapsedRealtimeNanos()
                    rotated.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, oriented)
                    jpegNs += SystemClock.elapsedRealtimeNanos() - rotateStart
                    jpegBytes = oriented.toByteArray(); bitmap.recycle(); if (rotated !== bitmap) rotated.recycle()
                }
            }
            val conversionNs = SystemClock.elapsedRealtimeNanos() - conversionStart - jpegNs
            val writeStart = SystemClock.elapsedRealtimeNanos()
            val file = File(cacheDir, "frame-${selected.id}-request-${request.id}.jpg")
            if (jpegBytes.isNotEmpty()) file.writeBytes(jpegBytes)
            val writeNs = SystemClock.elapsedRealtimeNanos() - writeStart
            EncodedFrame(file, conversionNs, jpegNs, writeNs).also { encoded[selected.id] = it }
        }
        val processingNs = SystemClock.elapsedRealtimeNanos() - taskStartedNs
        val totalNs = SystemClock.elapsedRealtimeNanos() - request.requestedAtNs
        val errorMs = request.lease.selected.errorNs / 1e6
        val result = "${request.label} #${request.id}: configurato=${request.configuredOffsetMs?.let { "${it}ms" } ?: "stress"} offsetStimato=${"%.3f".format(request.estimatedOffsetMs)}ms deltaUltimoFrame=${request.latestFrameDeltaMs?.let { "%.3f".format(it) + "ms" } ?: "n/d"} erroreSelezione=${"%.3f".format(errorMs)}ms targetTs=${request.requestedSensorNs} frame=${selected.id} tsFrame=${selected.sensorNs} jpeg=${if (reusedEncoding) "riusato" else "codificato"} coda=${formatMillis(queueWaitNs)} selezione=${formatMillis(request.selectionNs)} copiaEstrazione=0.000 ms copiaYUV=${formatMillis(selected.copyNs)} conversione=${formatMillis(output.conversionNs)} JPEG=${formatMillis(output.compressionNs)} scrittura=${formatMillis(output.writeNs)} elaborazione=${formatMillis(processingNs)} totaleDaRichiesta=${formatMillis(totalNs)}"
        synchronized(jpegResults) { jpegResults.add(result) }
        runOnUiThread {
            if (output.file.exists() && output.file.length() > 0) {
                lastJpeg = output.file
                image.setImageBitmap(BitmapFactory.decodeFile(output.file.absolutePath))
            }
            render()
        }
    }
    private fun estimatedSensorNow(): Long = if (sourceRealtime) SystemClock.elapsedRealtimeNanos() else SystemClock.elapsedRealtimeNanos() - sensorToElapsedOffsetNs
    private fun simulateGroup() {
        val simulation = simulationId.incrementAndGet()
        val requestAt = SystemClock.elapsedRealtimeNanos()
        val base = estimatedSensorNow() - 470_000_000L
        val requested = groupOffsets(base)
        val selected = requested.mapIndexed { i, t -> prepareJpeg("sim-$simulation-r${i + 1}", t, null, requestAt) }
        val valid = selected.filterNotNull()
        synchronized(stressResults) {
            val chosen = valid.joinToString { "r#${it.id}=f${it.lease.selected.frame.id}/err${"%.3f".format(it.lease.selected.errorNs / 1e6)}ms" }
            stressResults.add("sim-$simulation: selezionate=${valid.size}/5 frameDistinti=${valid.map { it.lease.selected.frame.id }.distinct().size} $chosen")
        }
        if (valid.isEmpty()) { render(); return }
        val requests = valid
        val accepted=submitJpeg(20,simulation,requests.map { it.lease.selected.frame }) {
                val encoded = HashMap<Long, EncodedFrame>()
                jpegBusy.set(true)
                val workerStarted = SystemClock.elapsedRealtimeNanos()
                try { requests.forEach { processJpeg(it, encoded, workerStarted) } }
                finally { requests.forEach { it.lease.close() }; jpegBusy.set(false) }
        }
        if(accepted) {
            recordJpegQueueDepth()
        } else {
            jpegRejectedAccessory.incrementAndGet()
            requests.forEach { it.lease.close() }
            synchronized(jpegResults) { jpegResults.add("sim-$simulation: coda JPEG piena, richieste rifiutate") }
        }
        render()
    }

    private fun showAiAdvancedSettings() {
        val cfg=aiDetector.trackingConfig
        val body=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL;setPadding(dp(18),dp(8),dp(18),dp(4)) }
        body.addView(TextView(this).apply { text="Detector persone · ${aiDetector.detectorModel.displayName}" })
        val detectorModel=Spinner(this).apply { adapter=ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,AiDetectorModel.entries.map { it.displayName });setSelection(aiDetector.detectorModel.ordinal);body.addView(this) }
        body.addView(TextView(this).apply { text="Il cambio di detector si applica al prossimo avvio dell’app." })
        fun field(title:String,value:String,decimal:Boolean=false):EditText {
            body.addView(TextView(this).apply { text=title })
            return EditText(this).apply { setText(value);inputType=if(decimal) android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL else android.text.InputType.TYPE_CLASS_NUMBER;body.addView(this) }
        }
        val create=field("Confidence crea traccia (${cfg.createConfidence})",cfg.createConfidence.toString(),true)
        val maintain=field("Confidence mantieni traccia (${cfg.maintainConfidence})",cfg.maintainConfidence.toString(),true)
        val candidate=field("Confidence minima candidata (${cfg.candidateConfidence})",cfg.candidateConfidence.toString(),true)
        val minArea=field("Area minima normalizzata (${cfg.minArea})",cfg.minArea.toString(),true)
        val maxArea=field("Area massima normalizzata (${cfg.maxArea})",cfg.maxArea.toString(),true)
        val minHeight=field("Altezza minima normalizzata (${cfg.minHeight})",cfg.minHeight.toString(),true)
        val maxAspect=field("Rapporto larghezza/altezza massimo (${cfg.maxAspectRatio})",cfg.maxAspectRatio.toString(),true)
        val retention=field("Mantenimento traccia persa, ms (${cfg.maxTrackAgeNs/1_000_000})",(cfg.maxTrackAgeNs/1_000_000).toString())
        val confirmationHits=field("Osservazioni coerenti per confermare (${cfg.confirmationHits})",cfg.confirmationHits.toString())
        val hysteresis=field("Isteresi linea (${cfg.hysteresis})",cfg.hysteresis.toString(),true)
        val stableHits=field("Osservazioni stabili per lato (${cfg.stableSideHits})",cfg.stableSideHits.toString())
        val interval=field("Intervallo massimo crossing, ms (${cfg.maxCrossingIntervalNs/1_000_000})",(cfg.maxCrossingIntervalNs/1_000_000).toString())
        val torso=field("Percentuale stimata busto (${cfg.torsoPercent})",cfg.torsoPercent.toString(),true)
        body.addView(TextView(this).apply { text="Punto di riferimento" })
        val ref=Spinner(this).apply { adapter=ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,AiReferenceMode.entries.map { it.name });setSelection(cfg.referenceMode.ordinal);body.addView(this) }
        val globalAssignment=CheckBox(this).apply { text="ASSOCIAZIONE GLOBALE 1:1 (A/B diagnostico)";isChecked=cfg.globalAssignmentEnabled;body.addView(this) }
        val replayTentative=CheckBox(this).apply { text="RECUPERO CROSSING DOPO CONFERMA (sperimentale)";isChecked=cfg.replayTentativeHistory;body.addView(this) }
        body.addView(TextView(this).apply { text="TRACKING";setTypeface(typeface,android.graphics.Typeface.BOLD) })
        val trackingMode=RadioGroup(this).apply { orientation=RadioGroup.VERTICAL }
        val geometricMode=RadioButton(this).apply { text="AI GEOMETRICO";id=View.generateViewId() }
        val hybridMode=RadioButton(this).apply { text="AI IBRIDO · tracking Y sperimentale";id=View.generateViewId() }
        trackingMode.addView(geometricMode);trackingMode.addView(hybridMode);trackingMode.check(if(cfg.visualTrackingEnabled) hybridMode.id else geometricMode.id);body.addView(trackingMode)
        val tightReferenceGuard=CheckBox(this).apply { text="GUARD STRETTO SALTO RIFERIMENTO / DIMENSIONE (A/B diagnostico)";isChecked=cfg.tightReferenceOutlierGuardEnabled;body.addView(this) }
        body.addView(TextView(this).apply { text="PROFILO TRACKING";setTypeface(typeface,android.graphics.Typeface.BOLD) })
        val standardTracking=RadioButton(this).apply { text="TRACKING STANDARD";id=View.generateViewId() }
        val twoStageTracking=RadioButton(this).apply { text="TRACKING DUE STADI · H (sperimentale)";id=View.generateViewId() }
        val trackingH=RadioGroup(this).apply { orientation=RadioGroup.VERTICAL;addView(standardTracking);addView(twoStageTracking);check(if(cfg.byteTrackTwoStageEnabled) twoStageTracking.id else standardTracking.id);body.addView(this) }
        body.addView(TextView(this).apply { text="SCHEDULER AI";setTypeface(typeface,android.graphics.Typeface.BOLD) })
        val scheduler=Spinner(this).apply { adapter=ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,AiSchedulerMode.entries.map { it.label });setSelection(aiDetector.schedulerMode.ordinal);body.addView(this) }
        val reassociation=CheckBox(this).apply { text="RIASSOCIAZIONE tracce confermate perse (sperimentale)";isChecked=cfg.lostTrackReassociationEnabled;body.addView(this) }
        val edgeAdaptive=CheckBox(this).apply { text="CONFERMA ADATTIVA crossing vicino al bordo (sperimentale)";isChecked=cfg.edgeAdaptiveConfirmationEnabled;body.addView(this) }
        val continuityGuard=CheckBox(this).apply { text="GUARD continuità identità / scala / direzione (sperimentale)";isChecked=cfg.identityContinuityGuardEnabled;body.addView(this) }
        body.addView(TextView(this).apply { text="REGISTRAZIONE REPLAY";setTypeface(typeface,android.graphics.Typeface.BOLD) })
        val replayDurations=listOf(0,30,60,120)
        val replayDuration=Spinner(this).apply { adapter=ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,listOf("OFF","30 s","60 s","120 s"));setSelection(replayDurations.indexOf(configuredReplayDurationSeconds).coerceAtLeast(0));body.addView(this) }
        val replayColor=CheckBox(this).apply { text="REPLAY COLORE + Y · frame sorgente comune ai detector";isChecked=recordReplayColorFrames;body.addView(this) }
        body.addView(TextView(this).apply { text="Frequenza colore" })
        val colorRates=listOf(10,15,30)
        val replayColorRate=Spinner(this).apply { adapter=ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,colorRates.map { "$it FPS" });setSelection(colorRates.indexOf(replayColorFps).coerceAtLeast(0));isEnabled=recordReplayColorFrames;body.addView(this) }
        val replayEstimate=TextView(this).apply { body.addView(this) }
        fun updateReplayEstimate() {
            val seconds=replayDurations[replayDuration.selectedItemPosition]
            if(seconds==0) { replayEstimate.text="Stima spazio replay: non attivo";return }
            val includeColor=replayColor.isChecked
            val estimate=ReplayRecordingEstimate.calculate(seconds,aiDetector.inferenceHz,recordReplayRgbInputs,colorRates[replayColorRate.selectedItemPosition],includeColor)
            val free=filesDir.usableSpace/1048576.0
            replayEstimate.text="Stima non compressa: Y ${"%.1f".format(estimate.yBytes/1048576.0)} MiB · colore ${"%.1f".format(estimate.colorBytes/1048576.0)} MiB${if(recordReplayRgbInputs) " · tensor legacy ${"%.1f".format(estimate.rgbBytes/1048576.0)} MiB" else ""} · totale ${"%.1f".format(estimate.totalMiB)} MiB · libero ${"%.0f".format(free)} MiB · durata $seconds s${if(estimate.totalBytes>REPLAY_RECORDER_MAX_BYTES || estimate.totalBytes+32L*1024*1024>filesDir.usableSpace) " · spazio insufficiente o oltre limite" else ""}"
        }
        replayDuration.onItemSelectedListener=simpleSelection { updateReplayEstimate() }
        replayColor.setOnCheckedChangeListener { _,checked-> replayColorRate.isEnabled=checked;updateReplayEstimate() }
        replayColorRate.onItemSelectedListener=simpleSelection { updateReplayEstimate() }
        updateReplayEstimate()
        val sound=CheckBox(this).apply { text="Conferma sonora ON";isChecked=arrivalCueRouter.enabled;body.addView(this) }
        val double=CheckBox(this).apply { text="Doppio bip per arrivo da verificare";isChecked=arrivalCueRouter.doubleBeepEnabled;body.addView(this) }
        val healthAlert=CheckBox(this).apply { text="Avviso acustico acquisizione degradata (opzionale)";isChecked=acquisitionAlertEnabled;body.addView(this) }
        val volume=field("Volume relativo, 0–100",arrivalCueRouter.volumePercent.toString())
        body.addView(Button(this).apply { text="PROVA BIP";setOnClickListener { playTestBeep() } })
        AlertDialog.Builder(this).setTitle("PARAMETRI AI SPERIMENTALI").setView(ScrollView(this).apply { addView(body) })
            .setNegativeButton("Annulla",null).setPositiveButton("Salva") { _,_ ->
                runCatching {
                    val next=AiTrackingConfig(
                        createConfidence=create.text.toString().toFloat(),maintainConfidence=maintain.text.toString().toFloat(),candidateConfidence=candidate.text.toString().toFloat(),
                        minArea=minArea.text.toString().toFloat(),maxArea=maxArea.text.toString().toFloat(),minHeight=minHeight.text.toString().toFloat(),maxAspectRatio=maxAspect.text.toString().toFloat(),
                        maxTrackAgeNs=retention.text.toString().toLong()*1_000_000L,confirmationHits=confirmationHits.text.toString().toInt(),hysteresis=hysteresis.text.toString().toFloat(),stableSideHits=stableHits.text.toString().toInt(),
                        maxCrossingIntervalNs=interval.text.toString().toLong()*1_000_000L,referenceMode=AiReferenceMode.entries[ref.selectedItemPosition],torsoPercent=torso.text.toString().toFloat(),
                        globalAssignmentEnabled=globalAssignment.isChecked,replayTentativeHistory=replayTentative.isChecked,visualTrackingEnabled=trackingMode.checkedRadioButtonId==hybridMode.id,
                        tightReferenceOutlierGuardEnabled=tightReferenceGuard.isChecked,byteTrackTwoStageEnabled=trackingH.checkedRadioButtonId==twoStageTracking.id,
                        lostTrackReassociationEnabled=reassociation.isChecked,edgeAdaptiveConfirmationEnabled=edgeAdaptive.isChecked,
                        identityContinuityGuardEnabled=continuityGuard.isChecked)
                    aiDetector.trackingConfig=next;arrivalCueRouter.enabled=sound.isChecked;arrivalCueRouter.doubleBeepEnabled=double.isChecked;arrivalCueRouter.volumePercent=volume.text.toString().toInt().coerceIn(0,100)
                    acquisitionAlertEnabled=healthAlert.isChecked
                    aiDetector.schedulerMode=AiSchedulerMode.entries[scheduler.selectedItemPosition]
                    preferences.edit().putString("aiCreateConfidence",next.createConfidence.toString()).putString("aiMaintainConfidence",next.maintainConfidence.toString())
                        .putString("aiCandidateConfidence",next.candidateConfidence.toString()).putString("aiMinArea",next.minArea.toString()).putString("aiMaxArea",next.maxArea.toString()).putString("aiMinHeight",next.minHeight.toString())
                        .putString("aiMaxAspect",next.maxAspectRatio.toString()).putLong("aiTrackRetentionMs",next.maxTrackAgeNs/1_000_000).putInt("aiConfirmationHits",next.confirmationHits).putString("aiHysteresis",next.hysteresis.toString()).putInt("aiStableSideHits",next.stableSideHits)
                        .putLong("aiMaxCrossingIntervalMs",next.maxCrossingIntervalNs/1_000_000).putString("aiReferenceMode",next.referenceMode.name)
                        .putString("aiTorsoPercent",next.torsoPercent.toString()).putBoolean("aiGlobalAssignment",next.globalAssignmentEnabled).putBoolean("aiReplayTentativeHistory",next.replayTentativeHistory).putBoolean("aiVisualTracking",next.visualTrackingEnabled)
                        .putInt("replayDurationSeconds",replayDurations[replayDuration.selectedItemPosition]).putBoolean("replayRgbInputs",recordReplayRgbInputs)
                        .putBoolean("replayColorFrames",replayColor.isChecked).putInt("replayColorFps",colorRates[replayColorRate.selectedItemPosition])
                        .putBoolean("aiTightReferenceOutlierGuard",next.tightReferenceOutlierGuardEnabled)
                        .putBoolean("aiByteTrackTwoStage",next.byteTrackTwoStageEnabled).putBoolean("aiLostTrackReassociation",next.lostTrackReassociationEnabled)
                        .putString("aiSchedulerMode",aiDetector.schedulerMode.name)
                        .putBoolean("aiEdgeAdaptiveConfirmation",next.edgeAdaptiveConfirmationEnabled).putBoolean("aiIdentityContinuityGuard",next.identityContinuityGuardEnabled)
                        .putBoolean("arrivalSoundEnabled",arrivalCueRouter.enabled).putBoolean("arrivalDoubleBeep",arrivalCueRouter.doubleBeepEnabled).putInt("arrivalSoundVolume",arrivalCueRouter.volumePercent)
                        .putBoolean("acquisitionHealthAlert",acquisitionAlertEnabled)
                        .putString("aiDetectorModel",AiDetectorModel.entries[detectorModel.selectedItemPosition].name).apply()
                    configuredReplayDurationSeconds=replayDurations[replayDuration.selectedItemPosition];recordReplayColorFrames=replayColor.isChecked
                    replayColorFps=colorRates[replayColorRate.selectedItemPosition]
                    status("Parametri salvati · detector applicato al prossimo avvio")
                }.onFailure { Toast.makeText(this,"Parametri non validi: ${it.message}",Toast.LENGTH_LONG).show() }
            }.show()
    }
    private fun playTestBeep() { if(::arrivalCueRouter.isInitialized) arrivalCueRouter.emit(SystemClock.elapsedRealtimeNanos(),ArrivalCue.CONFIRMED) }

    private fun parsePhotoOffsets(): List<Int> = photoOffsets.text.toString().split(',').mapNotNull { it.trim().toIntOrNull() }
        .filter { it in -1000..1000 }.distinct().take(9).ifEmpty { listOf(-300,-150,0,150,300) }

    private fun acceptMotionEvent(source: MotionEvent, currentSensorTimestampNs: Long, crossingId:String?=null) {
        acquisitionHealthMonitor.noteCrossing(SystemClock.elapsedRealtimeNanos())
        val sequence=eventSequence.incrementAndGet()
        val relative=(source.eventTimestampNs-startSensorTimestampNs).coerceAtLeast(0)
        val kind=when(source.classification) {
            MotionClassification.SINGLE_PASS -> "Passaggio singolo"
            MotionClassification.POSSIBLE_GROUP -> "Possibile gruppo"
            MotionClassification.UNCERTAIN -> "Rilevamento incerto"
        }
        val profile=photoProfile.selectedItemPosition.takeIf { it in PhotoProfile.entries.indices }?.let { PhotoProfile.entries[it].name } ?: "Personalizzato"
        val record=StoredMotionEvent(sequence,source,relative,kind,source.direction,source.intensity,source.regions,
            source.classification != MotionClassification.SINGLE_PASS, photoProfile=profile,confirmationTimestampNs=currentSensorTimestampNs,sessionId=activeSessionId,sessionStartedUtcMs=sessionStartedUtcMs,crossingId=crossingId)
        PhotoCapturePolicy.prioritizeOffsets(activePhotoOffsets)
            .forEach { record.requests.add(StoredPhotoRequest(it,source.eventTimestampNs+it*1_000_000L)) }
        synchronized(eventLock) {
            events.add(record)
            recomputeArrivalOrderingLocked()
            while(events.size>250) events.removeAt(0)
        }
        scheduleEventSave()
        when(source.classification) {
            MotionClassification.SINGLE_PASS -> { singleEvents.incrementAndGet();confirmedEvents.incrementAndGet() }
            MotionClassification.POSSIBLE_GROUP -> ambiguousEvents.incrementAndGet()
            MotionClassification.UNCERTAIN -> uncertainEvents.incrementAndGet()
        }
        for(request in record.requests) {
            val offsetMs=request.offsetMs
            imageRequests.incrementAndGet()
            if(!photoSlots.tryAcquire()) { if(offsetMs==0) jpegRejectedCenter.incrementAndGet() else jpegRejectedAccessory.incrementAndGet();markPhotoMissing(record,request,PhotoFailureReason.QUEUE_FULL); continue }
            val waitNs=PhotoRequestPlanner.futureCompletionWaitNs(request.requestedTimestampNs,currentSensorTimestampNs)
            if(waitNs==0L) requestAutoPhoto(record,request)
            else try { photoScheduler.schedule({ requestAutoPhoto(record,request) },waitNs,TimeUnit.NANOSECONDS) }
                catch(_:java.util.concurrent.RejectedExecutionException) { photoSlots.release(); markPhotoMissing(record,request,PhotoFailureReason.ACQUISITION_STOPPED) }
        }
        runOnUiThread { operatorStatus.text="Evento #$sequence · ${record.kind} · ${record.direction}"; render() }
    }

    private fun recomputeArrivalOrderingLocked() {
        val ranks=events.filter { !it.sessionId.startsWith("legacy-") }.groupBy { it.sessionId }.values.flatMap { group -> ArrivalOrderPolicy.rank(group.map { ArrivalObservation(it.sequence,it.source.eventTimestampNs,it.source.firstFrameTimestampNs,it.source.secondFrameTimestampNs,it.confirmationTimestampNs,it.photos.maxOfOrNull { p -> p.jpegCompletedElapsedNs } ?: 0L) }) }.associateBy { it.id }
        events.forEach { event -> ranks[event.sequence]?.let { event.arrivalRank=it.rank;event.orderUncertain=it.uncertain } }
        events.sortWith(compareBy<StoredMotionEvent> { it.sessionStartedUtcMs }.thenBy { it.source.eventTimestampNs }.thenBy { it.sequence })
    }

    private fun requestAutoPhoto(event: StoredMotionEvent, request: StoredPhotoRequest) {
        if(event.sessionId!=activeSessionId || finalSessionSnapshot?.sessionId==event.sessionId || !sessionLifecycle.callbackMayCommit(sessionGeneration)) { photoSlots.release();return }
        val requestedAt=SystemClock.elapsedRealtimeNanos()
        val lease=synchronized(frames) { frames.leaseNearestWithin(request.requestedTimestampNs,PhotoCapturePolicy.DEFAULT_TOLERANCE_NS) }
        if(lease==null) {
            photoSlots.release()
            val snapshot=synchronized(frames) { frames.snapshot() }
            val selection=PhotoCapturePolicy.choose(snapshot,request.requestedTimestampNs)
            val reason=when {
                acquisitionUnbound && request.offsetMs>0 -> PhotoFailureReason.ACQUISITION_STOPPED
                request.offsetMs>0 && (snapshot.isEmpty() || request.requestedTimestampNs > snapshot.last().sensorNs) -> PhotoFailureReason.TIMEOUT
                else -> selection.reason ?: PhotoFailureReason.TIMEOUT
            }
            markPhotoMissing(event,request,reason); return
        }
        val frame=lease.selected.frame
        val timing=PhotoCapturePolicy.timing(event.source.eventTimestampNs,frame.sensorNs,request.offsetMs)
        synchronized(eventLock) {
            request.selectedTimestampNs=frame.sensorNs; request.frameId=frame.id
            request.effectiveOffsetMs=timing.effectiveOffsetMs; request.errorMs=timing.errorMs
            request.status=PhotoRequestStatus.LEASED; request.reason=null
        }
        scheduleEventSave()
        val task=AutoPhotoTask(event,request,lease,requestedAt)
        val accepted=submitJpeg(JpegQueuePolicy.priority(request.offsetMs),event.sequence*10L+request.offsetMs.toLong()+1000L,listOf(frame),central=request.offsetMs==0) {
                try { saveAutoPhoto(task) }
                catch(_:Exception) { markPhotoMissing(event,request,PhotoFailureReason.PERSISTENCE_ERROR) }
                finally { lease.close(); photoSlots.release() }
        }
        if(accepted) {
            recordJpegQueueDepth()
        } else {
            if(request.offsetMs==0) jpegRejectedCenter.incrementAndGet() else jpegRejectedAccessory.incrementAndGet()
            lease.close(); photoSlots.release(); markPhotoMissing(event,request,PhotoFailureReason.QUEUE_FULL)
        }
    }

    private fun saveAutoPhoto(task: AutoPhotoTask) {
        if(task.event.sessionId!=activeSessionId || finalSessionSnapshot?.sessionId==task.event.sessionId || !sessionLifecycle.callbackMayCommit(sessionGeneration)) return
        val frame=task.lease.selected.frame
        val cached=encodedPhotos[frame.id]
        val reusedEncoding=cached!=null
        if(reusedEncoding) jpegReusedCount.incrementAndGet()
        val encoding=cached ?: run {
            val started=SystemClock.elapsedRealtimeNanos()
            val out=ByteArrayOutputStream()
            val yuv=if(frame.luminanceOnly) null else YuvImage(frame.bytes,ImageFormat.NV21,frame.width,frame.height,null)
            try { yuv?.compressToJpeg(Rect(0,0,frame.width,frame.height),90,out) }
            catch(_:Exception) { markPhotoMissing(task.event,task.request,PhotoFailureReason.ENCODING_ERROR); return }
            var bytes=out.toByteArray()
            if(bytes.isNotEmpty() && frame.rotationDegrees%360!=0) {
                val bitmap=BitmapFactory.decodeByteArray(bytes,0,bytes.size)
                if(bitmap!=null) {
                    val matrix=Matrix().apply { postRotate(frame.rotationDegrees.toFloat()) }
                    val rotated=android.graphics.Bitmap.createBitmap(bitmap,0,0,bitmap.width,bitmap.height,matrix,true)
                    val rotatedOut=ByteArrayOutputStream(); rotated.compress(android.graphics.Bitmap.CompressFormat.JPEG,90,rotatedOut)
                    bytes=rotatedOut.toByteArray(); bitmap.recycle(); if(rotated!==bitmap) rotated.recycle()
                }
            }
            val jpegNs=SystemClock.elapsedRealtimeNanos()-started
            if(bytes.isEmpty()) { markPhotoMissing(task.event,task.request,PhotoFailureReason.NO_COLOR_DATA); return }
            val limitMb=activeStorageLimitMiB
            if(directoryBytes(eventImageDirectory)+bytes.size>limitMb*1024L*1024L) { markPhotoMissing(task.event,task.request,PhotoFailureReason.PERSISTENCE_ERROR); return }
            val file=File(eventImageDirectory,"frame-${sessionFileToken}-${frame.id}.jpg")
            val temp=File(eventImageDirectory,"frame-${sessionFileToken}-${frame.id}.tmp")
            temp.writeBytes(bytes)
            if(!temp.renameTo(file)) { temp.delete(); markPhotoMissing(task.event,task.request,PhotoFailureReason.PERSISTENCE_ERROR); return }
            val value=StoredEncoding(file,jpegNs)
            if(encodedPhotos.size<256) encodedPhotos[frame.id]=value
            value
        }
        val timing=PhotoCapturePolicy.timing(task.event.source.eventTimestampNs,frame.sensorNs,task.request.offsetMs)
        val photo=StoredPhoto(task.request.offsetMs,task.request.requestedTimestampNs,frame.id,frame.sensorNs,
            timing.effectiveOffsetMs,timing.errorMs,encoding.jpegNs,encoding.file,reusedEncoding,motionDiagnosticsByTimestamp[frame.sensorNs],SystemClock.elapsedRealtimeNanos(),PhotoPurpose.PASSAGE)
        synchronized(eventLock) {
            task.event.photos.add(photo); task.event.photos.sortBy { it.offsetMs }
            task.request.status=PhotoRequestStatus.SAVED; task.request.jpegNs=encoding.jpegNs; task.request.reused=reusedEncoding
        }
        scheduleEventSave()
        imagesObtained.incrementAndGet()
        synchronized(jpegResults) { jpegResults.add("evento #${task.event.sequence} offset=${task.request.offsetMs}ms tsRichiesto=${task.request.requestedTimestampNs} tsSelezionato=${frame.sensorNs} offsetEffettivo=${"%.3f".format(timing.effectiveOffsetMs)}ms errore=${"%.3f".format(timing.errorMs)}ms stato=SALVATO${if(reusedEncoding) " JPEG condiviso" else " JPEG nuovo"}") }
        runOnUiThread { render() }
    }

    private fun markPhotoMissing(event: StoredMotionEvent, request: StoredPhotoRequest, reason: PhotoFailureReason) {
        if(event.sessionId!=activeSessionId || finalSessionSnapshot?.sessionId==event.sessionId || !sessionLifecycle.callbackMayCommit(sessionGeneration)) return
        synchronized(eventLock) {
            if(request.status != PhotoRequestStatus.FAILED) { event.missing++;if(request.offsetMs==0) centerPhotoFailed.incrementAndGet() else accessoryPhotoFailed.incrementAndGet() }
            request.status=PhotoRequestStatus.FAILED; request.reason=reason
        }
        scheduleEventSave()
        missingImages.incrementAndGet()
        synchronized(jpegResults) { jpegResults.add("evento #${event.sequence} offset=${request.offsetMs}ms tsRichiesto=${request.requestedTimestampNs} tsSelezionato=${request.selectedTimestampNs ?: "n/d"} errore=${request.errorMs?.let { "%.3f".format(it)+"ms" } ?: "n/d"} stato=FALLITO motivo=$reason") }
        runOnUiThread { render() }
    }
    private fun recordJpegQueueDepth() { val depth=jpegTaskSlots.inFlight(); maxJpegDepth.updateAndGet { maxOf(it,depth) } }
    private fun directoryBytes(dir: File): Long = dir.listFiles()?.sumOf { if(it.isFile) it.length() else 0L } ?: 0L
    private fun scheduleEventSave() {
        eventSaveDirty.set(true)
        if(!eventSavePending.compareAndSet(false,true)) return
        try {
            eventIoExecutor.execute {
                do {
                    eventSaveDirty.set(false)
                    val snapshot=synchronized(eventLock) { events.map { it.copy(photos=it.photos.toMutableList()) } }
                    persistEvents(snapshot)
                } while(eventSaveDirty.get())
                eventSavePending.set(false)
                if(eventSaveDirty.get()) scheduleEventSave()
            }
        } catch(_:java.util.concurrent.RejectedExecutionException) { eventSavePending.set(false) }
    }
    private fun timedTrackBoxToJson(value:TimedTrackBox?):org.json.JSONObject = if(value==null) {
        org.json.JSONObject().put("origin",TrackBoxOrigin.UNAVAILABLE.name).put("box",org.json.JSONObject.NULL)
    } else org.json.JSONObject().put("origin",value.origin.name)
        .put("box",value.box?.let { org.json.JSONArray(listOf(it.left,it.top,it.right,it.bottom)) } ?: org.json.JSONObject.NULL)
        .put("timestampNs",value.timestampNs).put("frameIds",org.json.JSONArray(value.frameIds))
        .put("sourceTimestampsNs",org.json.JSONArray(value.sourceTimestampsNs))
    private fun timedTrackBoxFromJson(json:org.json.JSONObject?):TimedTrackBox? {
        if(json==null || json.isNull("box")) return null
        val boxJson=json.optJSONArray("box") ?: return null
        if(boxJson.length()<4) return null
        val box=runCatching { NormalizedZone(boxJson.getDouble(0).toFloat(),boxJson.getDouble(1).toFloat(),boxJson.getDouble(2).toFloat(),boxJson.getDouble(3).toFloat()) }.getOrNull() ?: return null
        val frames=json.optJSONArray("frameIds") ?: org.json.JSONArray()
        val timestamps=json.optJSONArray("sourceTimestampsNs") ?: org.json.JSONArray()
        return TimedTrackBox(box,runCatching { TrackBoxOrigin.valueOf(json.optString("origin")) }.getOrDefault(TrackBoxOrigin.UNAVAILABLE),
            json.optLong("timestampNs"),List(frames.length()) { frames.optLong(it) },List(timestamps.length()) { timestamps.optLong(it) })
    }
    private fun persistEvents(snapshot:List<StoredMotionEvent>) {
        try {
            val array=org.json.JSONArray()
            for(e in snapshot) {
                val obj=org.json.JSONObject().put("sequence",e.sequence).put("relativeNs",e.relativeNs).put("kind",e.kind)
                    .put("stableEventId","${e.sessionId}:${e.sequence}").put("crossingId",e.crossingId ?: org.json.JSONObject.NULL)
                    .put("direction",e.direction.name).put("intensity",e.intensity).put("regionCount",e.regionCount)
                    .put("ambiguous",e.ambiguous).put("eventTimestampNs",e.source.eventTimestampNs)
                    .put("firstFrameTimestampNs",e.source.firstFrameTimestampNs).put("secondFrameTimestampNs",e.source.secondFrameTimestampNs).put("missing",e.missing)
                    .put("classification",e.source.classification.name).put("classificationReason",e.source.classificationReason)
                    .put("photoProfile",e.photoProfile).put("trackIds",org.json.JSONArray(e.source.trackIds)).put("trackState",e.source.trackState.name).put("reassociated",e.source.reassociated)
                    .put("crossedValidWay",e.source.crossedValidWay).put("referenceKind",e.source.referenceKind.name).put("confirmationTimestampNs",e.confirmationTimestampNs)
                    .put("arrivalRank",e.arrivalRank).put("orderUncertain",e.orderUncertain).put("sessionId",e.sessionId).put("sessionStartedUtcMs",e.sessionStartedUtcMs)
                    .put("previousSide",e.source.previousSide).put("nextSide",e.source.nextSide).put("distanceBefore",e.source.distanceBefore).put("distanceAfter",e.source.distanceAfter)
                    .put("crossingX",e.source.crossingX).put("crossingY",e.source.crossingY).put("uncertaintyReason",e.source.uncertaintyReason ?: org.json.JSONObject.NULL)
                    .put("trackBox",e.source.trackBox?.let { org.json.JSONArray(listOf(it.left,it.top,it.right,it.bottom)) } ?: org.json.JSONObject.NULL)
                    .put("crossingTrackBox",timedTrackBoxToJson(e.source.crossingTrackBox))
                    .put("confirmationTrackBox",timedTrackBoxToJson(e.source.confirmationTrackBox))
                val photos=org.json.JSONArray()
                for(p in e.photos) photos.put(org.json.JSONObject().put("offsetMs",p.offsetMs).put("requestedTimestampNs",p.requestedTimestampNs)
                    .put("frameId",p.frameId).put("frameTimestampNs",p.frameTimestampNs).put("effectiveOffsetMs",p.effectiveOffsetMs)
                    .put("errorMs",p.errorMs).put("jpegNs",p.jpegNs).put("jpegCompletedElapsedNs",p.jpegCompletedElapsedNs).put("purpose",p.purpose.name).put("file",p.file.name).put("reused",p.reused)
                    .put("diagnostic",p.diagnostic?.let(::diagnosticToJson) ?: org.json.JSONObject.NULL))
                val requests=org.json.JSONArray()
                for(r in e.requests) requests.put(org.json.JSONObject().put("offsetMs",r.offsetMs).put("requestedTimestampNs",r.requestedTimestampNs)
                    .put("selectedTimestampNs",r.selectedTimestampNs ?: org.json.JSONObject.NULL).put("frameId",r.frameId ?: org.json.JSONObject.NULL)
                    .put("effectiveOffsetMs",r.effectiveOffsetMs ?: org.json.JSONObject.NULL).put("errorMs",r.errorMs ?: org.json.JSONObject.NULL)
                    .put("status",r.status.name).put("reason",r.reason?.name ?: org.json.JSONObject.NULL).put("jpegNs",r.jpegNs ?: org.json.JSONObject.NULL).put("reused",r.reused))
                obj.put("photos",photos).put("requests",requests); array.put(obj)
            }
            val file=File(eventImageDirectory,"events.json"); val temp=File(eventImageDirectory,"events.json.tmp")
            temp.writeText(array.toString()); temp.renameTo(file)
        } catch (_: Exception) { }
    }
    private fun loadEvents() {
        try {
            val file=File(eventImageDirectory,"events.json"); if(!file.exists()) return
            val array=org.json.JSONArray(file.readText())
            for(i in 0 until array.length()) {
                val o=array.getJSONObject(i); val classification=runCatching { MotionClassification.valueOf(o.optString("classification")) }.getOrDefault(if(o.optBoolean("ambiguous")) MotionClassification.UNCERTAIN else MotionClassification.SINGLE_PASS)
                val trackArray=o.optJSONArray("trackIds") ?: org.json.JSONArray();val trackIds=(0 until trackArray.length()).mapNotNull { trackArray.optLong(it).takeIf { id -> id>0 } }
                val trackBoxJson=o.optJSONArray("trackBox");val trackBox=if(trackBoxJson!=null && trackBoxJson.length()>=4) runCatching { NormalizedZone(trackBoxJson.getDouble(0).toFloat(),trackBoxJson.getDouble(1).toFloat(),trackBoxJson.getDouble(2).toFloat(),trackBoxJson.getDouble(3).toFloat()) }.getOrNull() else null
                val source=MotionEvent(o.getLong("sequence"),o.getLong("eventTimestampNs"),o.getLong("firstFrameTimestampNs"),o.getLong("secondFrameTimestampNs"),MotionDirection.valueOf(o.getString("direction")),o.getDouble("intensity"),o.getInt("regionCount"),o.getBoolean("ambiguous"),classification,o.optString("classificationReason"),o.optDouble("crossingX",.5).toFloat(),o.optDouble("crossingY",.5).toFloat(),trackIds,runCatching { TrackState.valueOf(o.optString("trackState")) }.getOrDefault(TrackState.CROSSED),o.optBoolean("reassociated"),o.optBoolean("crossedValidWay",true),runCatching { ReferencePointKind.valueOf(o.optString("referenceKind")) }.getOrDefault(ReferencePointKind.CENTROID_FALLBACK),o.optInt("previousSide"),o.optInt("nextSide"),o.optDouble("distanceBefore").toFloat(),o.optDouble("distanceAfter").toFloat(),trackBox,o.optString("uncertaintyReason").takeIf { it.isNotBlank() },timedTrackBoxFromJson(o.optJSONObject("crossingTrackBox")),timedTrackBoxFromJson(o.optJSONObject("confirmationTrackBox")))
                val oldSession=o.optString("sessionId").isBlank();val e=StoredMotionEvent(o.getLong("sequence"),source,o.getLong("relativeNs"),o.getString("kind"),source.direction,source.intensity,source.regions,source.ambiguous,missing=o.optInt("missing"),photoProfile=o.optString("photoProfile","STANDARD"),confirmationTimestampNs=o.optLong("confirmationTimestampNs",source.secondFrameTimestampNs),arrivalRank=o.optInt("arrivalRank",i+1),orderUncertain=o.optBoolean("orderUncertain")||oldSession,sessionId=if(oldSession)"legacy-${o.getLong("sequence")}" else o.getString("sessionId"),sessionStartedUtcMs=o.optLong("sessionStartedUtcMs",0),crossingId=o.optString("crossingId").takeIf { it.isNotBlank() })
                val photos=o.getJSONArray("photos")
                for(j in 0 until photos.length()) { val p=photos.getJSONObject(j); val fileRef=File(eventImageDirectory,p.getString("file")); if(fileRef.exists()) e.photos.add(StoredPhoto(p.getInt("offsetMs"),p.getLong("requestedTimestampNs"),p.getLong("frameId"),p.getLong("frameTimestampNs"),p.getDouble("effectiveOffsetMs"),p.getDouble("errorMs"),p.getLong("jpegNs"),fileRef,p.optBoolean("reused"),if(p.isNull("diagnostic")) null else readDiagnostic(p.getJSONObject("diagnostic")),p.optLong("jpegCompletedElapsedNs"),runCatching { PhotoPurpose.valueOf(p.optString("purpose")) }.getOrDefault(PhotoPurpose.PASSAGE))) }
                val requests=o.optJSONArray("requests") ?: org.json.JSONArray()
                for(j in 0 until requests.length()) { val r=requests.getJSONObject(j); val requested=r.getLong("requestedTimestampNs")
                    val nullableLong=if(r.isNull("selectedTimestampNs")) null else r.getLong("selectedTimestampNs")
                    e.requests.add(StoredPhotoRequest(r.getInt("offsetMs"),requested,nullableLong,if(r.isNull("frameId")) null else r.getLong("frameId"),
                        if(r.isNull("effectiveOffsetMs")) null else r.getDouble("effectiveOffsetMs"),if(r.isNull("errorMs")) null else r.getDouble("errorMs"),
                        runCatching { PhotoRequestStatus.valueOf(r.getString("status")) }.getOrDefault(PhotoRequestStatus.FAILED),
                        if(r.isNull("reason")) null else runCatching { PhotoFailureReason.valueOf(r.getString("reason")) }.getOrNull(),
                        if(r.isNull("jpegNs")) null else r.getLong("jpegNs"),r.optBoolean("reused"))) }
                events.add(e); eventSequence.updateAndGet { maxOf(it,e.sequence) }
            }
            synchronized(eventLock) { recomputeArrivalOrderingLocked() }
        } catch (_: Exception) { }
    }
    private fun diagnosticToJson(d:MotionFrameDiagnostic):org.json.JSONObject {
        val zone=org.json.JSONArray(listOf(d.zone.left,d.zone.top,d.zone.right,d.zone.bottom))
        val regions=org.json.JSONArray(); d.regions.forEach { region ->
            val trajectory=org.json.JSONArray();region.trajectory.forEach { trajectory.put(org.json.JSONArray(listOf(it.x,it.y))) }
            regions.put(org.json.JSONObject().put("id",region.temporaryId).put("left",region.left).put("top",region.top).put("right",region.right).put("bottom",region.bottom)
                .put("intensity",region.intensity).put("area",region.areaPercent).put("state",region.state.name).put("referenceX",region.referenceX).put("referenceY",region.referenceY)
                .put("referenceKind",region.referenceKind.name).put("touchesRoiEdge",region.touchesRoiEdge).put("touchesFrameEdge",region.touchesFrameEdge).put("touchesCropEdge",region.touchesCropEdge)
                .put("previousReferenceX",region.previousReferenceX).put("previousReferenceY",region.previousReferenceY).put("velocityX",region.velocityX).put("velocityY",region.velocityY)
                .put("stableSide",region.stableSide).put("trajectory",trajectory))
        }
        val events=org.json.JSONArray(); d.events.forEach { events.put(org.json.JSONObject().put("id",it.id).put("timestamp",it.eventTimestampNs).put("firstFrameTimestampNs",it.firstFrameTimestampNs).put("secondFrameTimestampNs",it.secondFrameTimestampNs).put("direction",it.direction.name).put("x",it.crossingX).put("y",it.crossingY).put("classification",it.classification.name).put("classificationReason",it.classificationReason).put("trackIds",org.json.JSONArray(it.trackIds)).put("trackState",it.trackState.name).put("reassociated",it.reassociated).put("crossedValidWay",it.crossedValidWay).put("referenceKind",it.referenceKind.name).put("previousSide",it.previousSide).put("nextSide",it.nextSide).put("distanceBefore",it.distanceBefore).put("distanceAfter",it.distanceAfter).put("uncertaintyReason",it.uncertaintyReason ?: org.json.JSONObject.NULL)) }
        val line=org.json.JSONArray(listOf(d.finishLine.a.x,d.finishLine.a.y,d.finishLine.b.x,d.finishLine.b.y,d.finishLine.validSide))
        val crop=org.json.JSONArray(listOf(d.crop.left,d.crop.top,d.crop.right,d.crop.bottom))
        val affine=d.cameraXTransform?.let { org.json.JSONArray(listOf(it.scaleX,it.skewX,it.translateX,it.skewY,it.scaleY,it.translateY)) } ?: org.json.JSONObject.NULL
        return org.json.JSONObject().put("zone",zone).put("lineAxis",d.lineAxis.name).put("linePosition",d.linePosition).put("finishLine",line).put("crossingMode",d.crossingMode.name).put("crop",crop).put("cameraXTransform",affine).put("geometry",geometryDiagnostic(d)).put("regions",regions).put("events",events)
            .put("imageWidth",d.imageWidth).put("imageHeight",d.imageHeight).put("rotation",d.rotation).put("previewWidth",d.previewWidth).put("previewHeight",d.previewHeight).put("sensorTimestampNs",d.sensorTimestampNs).put("frameId",d.frameId)
    }
    /** Machine-readable contract: preview-normalized <-> native ImageProxy-buffer-normalized. */
    private fun geometryDiagnostic(d:MotionFrameDiagnostic):org.json.JSONObject {
        val direct=d.cameraXTransform ?: return org.json.JSONObject().put("available",false).put("reason","CameraX OutputTransform non disponibile")
        val det=direct.scaleX*direct.scaleY-direct.skewX*direct.skewY
        val inverse=if(kotlin.math.abs(det)>1e-8f) AffineCoordinateTransform(
            direct.scaleY/det,-direct.skewX/det,(direct.skewX*direct.translateY-direct.scaleY*direct.translateX)/det,
            -direct.skewY/det,direct.scaleX/det,(direct.skewY*direct.translateX-direct.scaleX*direct.translateY)/det
        ) else null
        fun point(x:Float,y:Float)=org.json.JSONArray(listOf(x,y))
        fun mapped(m:AffineCoordinateTransform,x:Float,y:Float)=point(m.scaleX*x+m.skewX*y+m.translateX,m.skewY*x+m.scaleY*y+m.translateY)
        fun corners(l:Float,t:Float,r:Float,b:Float)=listOf(point(l,t),point(r,t),point(l,b),point(r,b))
        val previewCorners=corners(0f,0f,1f,1f)
        val roiCorners=corners(d.zone.left,d.zone.top,d.zone.right,d.zone.bottom)
        val toAnalysis=org.json.JSONArray();for(p in previewCorners) toAnalysis.put(mapped(direct,p.getDouble(0).toFloat(),p.getDouble(1).toFloat()))
        val roiAnalysis=org.json.JSONArray();for(p in roiCorners) roiAnalysis.put(mapped(direct,p.getDouble(0).toFloat(),p.getDouble(1).toFloat()))
        val lineSpaces=org.json.JSONObject().put("preview",org.json.JSONArray(listOf(point(d.finishLine.a.x,d.finishLine.a.y),point(d.finishLine.b.x,d.finishLine.b.y))))
            .put("analysisNative",org.json.JSONArray(listOf(mapped(direct,d.finishLine.a.x,d.finishLine.a.y),mapped(direct,d.finishLine.b.x,d.finishLine.b.y))))
        fun nativeToJpeg(p:org.json.JSONArray):org.json.JSONArray {
            val x=p.getDouble(0);val y=p.getDouble(1)
            return when(((d.rotation%360)+360)%360) { 90->point((1-y).toFloat(),x.toFloat());180->point((1-x).toFloat(),(1-y).toFloat());270->point(y.toFloat(),(1-x).toFloat());else->point(x.toFloat(),y.toFloat()) }
        }
        val lineAnalysis=lineSpaces.getJSONArray("analysisNative")
        lineSpaces.put("orientedJpeg",org.json.JSONArray(listOf(nativeToJpeg(lineAnalysis.getJSONArray(0)),nativeToJpeg(lineAnalysis.getJSONArray(1)))))
        val inverseJson=inverse?.let { org.json.JSONArray(listOf(it.scaleX,it.skewX,it.translateX,it.skewY,it.scaleY,it.translateY)) } ?: org.json.JSONObject.NULL
        var maxRoundTrip=0.0
        if(inverse!=null) for(iy in 0..20) for(ix in 0..20) {
            val x=ix/20f;val y=iy/20f;val q=mapped(direct,x,y);val back=mapped(inverse,q.getDouble(0).toFloat(),q.getDouble(1).toFloat())
            maxRoundTrip=maxOf(maxRoundTrip,kotlin.math.hypot((back.getDouble(0)-x).toDouble(),(back.getDouble(1)-y).toDouble()))
        }
        val nativeCorners=corners(0f,0f,1f,1f);val reachable=org.json.JSONArray()
        if(inverse!=null) for(p in nativeCorners) reachable.put(mapped(inverse,p.getDouble(0).toFloat(),p.getDouble(1).toFloat()))
        val orientedWidth=if(d.rotation%180==0) d.imageWidth else d.imageHeight
        val orientedHeight=if(d.rotation%180==0) d.imageHeight else d.imageWidth
        return org.json.JSONObject().put("available",true)
            .put("coordinateContract","normalized PreviewView -> normalized unrotated ImageProxy buffer; origin top-left")
            .put("nativeImageProxy",org.json.JSONObject().put("width",d.imageWidth).put("height",d.imageHeight))
            .put("orientedImage",org.json.JSONObject().put("width",orientedWidth).put("height",orientedHeight))
            .put("preview",org.json.JSONObject().put("width",d.previewWidth).put("height",d.previewHeight))
            .put("cropRectNormalized",cropArray(d.crop,d.imageWidth,d.imageHeight))
            .put("rotationDegrees",d.rotation)
            .put("matrixDomains",org.json.JSONObject().put("direct","preview normalized -> native ImageProxy normalized").put("inverse","native ImageProxy normalized -> preview normalized"))
            .put("direct",org.json.JSONArray(listOf(direct.scaleX,direct.skewX,direct.translateX,direct.skewY,direct.scaleY,direct.translateY)))
            .put("inverse",inverseJson).put("previewCornersInAnalysis",toAnalysis).put("roiCornersPreview",org.json.JSONArray(roiCorners)).put("roiCornersInAnalysis",roiAnalysis)
            .put("finishLine",lineSpaces).put("reachablePreviewCornersFromAnalysis",reachable)
            .put("reachablePreviewBounds",if(reachable.length()>0) boundsJson(reachable) else org.json.JSONObject.NULL)
            .put("maxPreviewRoundTripErrorNormalized",maxRoundTrip).put("clipping","Detector coordinates are clipped to native buffer bounds when converted to pixel indices")
    }
    private fun cropArray(crop:NormalizedCrop,width:Int,height:Int)=org.json.JSONObject()
        .put("left",crop.left).put("top",crop.top).put("right",crop.right).put("bottom",crop.bottom)
        .put("leftPx",crop.left*width).put("topPx",crop.top*height).put("rightPx",crop.right*width).put("bottomPx",crop.bottom*height)
    private fun boundsJson(points:org.json.JSONArray):org.json.JSONObject {
        val xs=(0 until points.length()).map { points.getJSONArray(it).getDouble(0) };val ys=(0 until points.length()).map { points.getJSONArray(it).getDouble(1) }
        return org.json.JSONObject().put("left",xs.minOrNull()).put("top",ys.minOrNull()).put("right",xs.maxOrNull()).put("bottom",ys.maxOrNull())
    }
    private fun readDiagnostic(o:org.json.JSONObject):MotionFrameDiagnostic {
        val z=o.getJSONArray("zone"); val zone=NormalizedZone(z.getDouble(0).toFloat(),z.getDouble(1).toFloat(),z.getDouble(2).toFloat(),z.getDouble(3).toFloat())
        val regionsJson=o.getJSONArray("regions"); val regions=ArrayList<MotionRegion>()
        for(i in 0 until regionsJson.length()) {
            val r=regionsJson.getJSONObject(i);val trajectoryJson=r.optJSONArray("trajectory")?:org.json.JSONArray()
            val trajectory=(0 until trajectoryJson.length()).mapNotNull { j -> runCatching { val p=trajectoryJson.getJSONArray(j);NormalizedPoint(p.getDouble(0).toFloat(),p.getDouble(1).toFloat()) }.getOrNull() }
            regions.add(MotionRegion(r.getLong("id"),r.getDouble("left").toFloat(),r.getDouble("top").toFloat(),r.getDouble("right").toFloat(),r.getDouble("bottom").toFloat(),r.getDouble("intensity"),r.getDouble("area"),runCatching { TrackState.valueOf(r.optString("state")) }.getOrDefault(TrackState.TRACKING),r.optDouble("referenceX",(r.getDouble("left")+r.getDouble("right"))/2).toFloat(),r.optDouble("referenceY",r.getDouble("bottom")).toFloat(),runCatching { ReferencePointKind.valueOf(r.optString("referenceKind")) }.getOrDefault(ReferencePointKind.CENTROID_FALLBACK),r.optBoolean("touchesRoiEdge"),r.optBoolean("touchesFrameEdge"),r.optBoolean("touchesCropEdge"),r.optDouble("previousReferenceX",r.optDouble("referenceX",.5)).toFloat(),r.optDouble("previousReferenceY",r.optDouble("referenceY",.5)).toFloat(),r.optDouble("velocityX").toFloat(),r.optDouble("velocityY").toFloat(),r.optInt("stableSide"),trajectory))
        }
        val eventsJson=o.getJSONArray("events"); val eventList=ArrayList<MotionEvent>()
        for(i in 0 until eventsJson.length()) { val e=eventsJson.getJSONObject(i); val classification=MotionClassification.valueOf(e.getString("classification"));val ids=e.optJSONArray("trackIds")?:org.json.JSONArray();eventList.add(MotionEvent(e.getLong("id"),e.getLong("timestamp"),e.optLong("firstFrameTimestampNs",e.getLong("timestamp")),e.optLong("secondFrameTimestampNs",e.getLong("timestamp")),MotionDirection.valueOf(e.getString("direction")),0.0,regions.size,classification!=MotionClassification.SINGLE_PASS,classification,e.optString("classificationReason"),e.getDouble("x").toFloat(),e.getDouble("y").toFloat(),(0 until ids.length()).map { ids.getLong(it) },runCatching { TrackState.valueOf(e.optString("trackState")) }.getOrDefault(TrackState.CROSSED),e.optBoolean("reassociated"),e.optBoolean("crossedValidWay",true),runCatching { ReferencePointKind.valueOf(e.optString("referenceKind")) }.getOrDefault(ReferencePointKind.CENTROID_FALLBACK),e.optInt("previousSide"),e.optInt("nextSide"),e.optDouble("distanceBefore").toFloat(),e.optDouble("distanceAfter").toFloat(),uncertaintyReason=e.optString("uncertaintyReason").takeIf { it.isNotBlank() })) }
        val lj=o.optJSONArray("finishLine");val line=if(lj!=null && lj.length()>=5) FinishLine(NormalizedPoint(lj.getDouble(0).toFloat(),lj.getDouble(1).toFloat()),NormalizedPoint(lj.getDouble(2).toFloat(),lj.getDouble(3).toFloat()),lj.getInt(4)) else FinishLine.LATERAL
        val cj=o.optJSONArray("crop");val crop=if(cj!=null && cj.length()>=4) runCatching { NormalizedCrop(cj.getDouble(0).toFloat(),cj.getDouble(1).toFloat(),cj.getDouble(2).toFloat(),cj.getDouble(3).toFloat()) }.getOrDefault(NormalizedCrop.FULL) else NormalizedCrop.FULL
        val affineJson=o.optJSONArray("cameraXTransform")
        val affine=if(affineJson!=null && affineJson.length()>=6) AffineCoordinateTransform(affineJson.getDouble(0).toFloat(),affineJson.getDouble(1).toFloat(),affineJson.getDouble(2).toFloat(),affineJson.getDouble(3).toFloat(),affineJson.getDouble(4).toFloat(),affineJson.getDouble(5).toFloat()) else null
        return MotionFrameDiagnostic(zone,MotionLineAxis.valueOf(o.getString("lineAxis")),o.getDouble("linePosition").toFloat(),regions,eventList,o.getInt("imageWidth"),o.getInt("imageHeight"),o.getInt("rotation"),o.getInt("previewWidth"),o.getInt("previewHeight"),o.getLong("sensorTimestampNs"),line,runCatching { CrossingMode.valueOf(o.optString("crossingMode")) }.getOrDefault(CrossingMode.BOTH_DIRECTIONS),crop,o.optLong("frameId"),affine)
    }

    private fun showEventHistory() {
        val snapshot=synchronized(eventLock) { events.sortedWith(compareBy<StoredMotionEvent> { it.sessionStartedUtcMs }.thenBy { it.source.eventTimestampNs }.thenBy { it.sequence }) }
        val list=ListView(this)
        list.adapter=object: android.widget.BaseAdapter() {
            override fun getCount()=snapshot.size
            override fun getItem(position:Int)=snapshot[position]
            override fun getItemId(position:Int)=snapshot[position].sequence
            override fun getView(position:Int,convertView:View?,parent:android.view.ViewGroup?):View {
                val e=snapshot[position]
                val row=LinearLayout(this@MainActivity).apply { orientation=LinearLayout.HORIZONTAL; setPadding(dp(6),dp(6),dp(6),dp(6)) }
                val thumb=ImageView(this@MainActivity).apply { scaleType=ImageView.ScaleType.CENTER_CROP; layoutParams=LinearLayout.LayoutParams(dp(72),dp(60)); e.photos.firstOrNull()?.let { setImageBitmap(BitmapFactory.decodeFile(it.file.absolutePath)) } }
                row.addView(thumb)
                val previous=snapshot.getOrNull(position-1)?.takeIf { it.sessionId==e.sessionId }
                val comparison=previous?.let { "Δ=${formatMillis(e.source.eventTimestampNs-it.source.eventTimestampNs)} · ${it.direction} → ${e.direction}" } ?: "primo evento"
                val classLabel=when(e.source.classification) { MotionClassification.SINGLE_PASS -> "ATTRAVERSAMENTO CONFERMATO";MotionClassification.POSSIBLE_GROUP -> "POSSIBILE GRUPPO";MotionClassification.UNCERTAIN -> "EVENTO DA VERIFICARE" }
                row.addView(TextView(this@MainActivity).apply { text="$classLabel${if(e.orderUncertain) " · ORDINE INCERTO" else ""} · evento ${e.sequence} +${formatMillis(e.relativeNs)} ${e.kind}\n${e.direction} · $comparison · profilo=${e.photoProfile}\ntracce=${e.source.trackIds} riassociata=${e.source.reassociated} · ref=${e.source.referenceKind}\nfoto=${e.photos.size} mancanti=${e.missing}"; setPadding(dp(8),0,0,0) })
                return row
            }
        }
        list.setOnItemClickListener { _,_,position,_ -> showEventDetail(snapshot[position]) }
        AlertDialog.Builder(this).setTitle("Storico eventi movimento").setView(list)
            .setNeutralButton("Cancella prove") { _,_ -> confirmClearTrials() }.setPositiveButton("Chiudi",null).show()
    }
    private fun showEventDetail(event: StoredMotionEvent) {
        if(event.photos.isEmpty()) { AlertDialog.Builder(this).setMessage("Evento #${event.sequence}: nessuna immagine disponibile; profilo=${event.photoProfile}; mancanti=${event.missing}\n"+event.requests.joinToString("\n") { "${it.offsetMs}ms: ${it.status} ${it.reason ?: ""}" }).setPositiveButton("OK",null).show(); return }
        var index=event.photos.indices.minByOrNull { kotlin.math.abs(event.photos[it].offsetMs) } ?: 0
        var overlayChoice=0
        val root=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(dp(8),dp(8),dp(8),dp(8)) }
        val view=ImageView(this).apply { adjustViewBounds=true; scaleType=ImageView.ScaleType.FIT_CENTER }
        val overlay=PhotoDiagnosticOverlay(this).apply { visibility=View.GONE }
        val imageFrame=FrameLayout(this).apply { addView(view,FrameLayout.LayoutParams(-1,-1)); addView(overlay,FrameLayout.LayoutParams(-1,-1)) }
        val info=TextView(this)
        val requestInfo=TextView(this).apply { textSize=11f }
        val thumbs=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL }
        fun update() {
            val p=event.photos[index]; val bitmap=BitmapFactory.decodeFile(p.file.absolutePath); view.setImageBitmap(bitmap)
            overlay.bitmapWidth=bitmap?.width ?: 1; overlay.bitmapHeight=bitmap?.height ?: 1
            overlay.data=p.diagnostic?.let { PhotoDiagnosticMapping.map(it,event.source) }; overlay.invalidate()
            requestInfo.text=event.requests.joinToString("\n") { r -> "offset ${r.offsetMs}ms · richiesto=${r.requestedTimestampNs} · selezionato=${r.selectedTimestampNs ?: "n/d"} · errore=${r.errorMs?.let { "%.3f ms".format(it) } ?: "n/d"} · ${r.status}${r.reason?.let { " ($it)" } ?: ""}${if(r.reused) " · JPEG condiviso" else ""}" }
            info.text="ARRIVO ${event.arrivalRank}${if(event.orderUncertain) " · ORDINE INCERTO" else ""} · evento ${event.sequence} · foto ${index+1}/${event.photos.size} · profilo=${event.photoProfile}\ntSensore=${event.source.eventTimestampNs} tConferma=${event.confirmationTimestampNs} · ${if(sourceRealtime) "REALTIME" else "UNKNOWN/non UTC"}\ntracce=${event.source.trackIds} direzione=${event.direction} versoValido=${event.source.crossedValidWay} riassociata=${event.source.reassociated}\n${event.source.classification}: ${event.source.classificationReason} · riferimento=${event.source.referenceKind}\nframe=${p.frameId} tFotoSensore=${p.frameTimestampNs} tJPEGElapsed=${p.jpegCompletedElapsedNs} tipo=${p.purpose}\noffset richiesto=${p.offsetMs}ms effettivo=${"%.3f".format(p.effectiveOffsetMs)}ms errore=${"%.3f".format(p.errorMs)}ms JPEG=${formatMillis(p.jpegNs)}"
            if(p.diagnostic==null) info.append("`nDiagnostica frame: non disponibile")
        }
        view.setOnTouchListener(ZoomTouchListener(view) { scale -> overlay.scaleX=scale;overlay.scaleY=scale })
        root.addView(imageFrame,LinearLayout.LayoutParams(-1,dp(360))); root.addView(info)
        root.addView(requestInfo)
        root.addView(Button(this).apply {
            val labels=listOf("Originale","Geometria","Tracce","Completa")
            text="Overlay: ${labels[overlayChoice]}"
            setOnClickListener { overlayChoice=(overlayChoice+1)%labels.size;text="Overlay: ${labels[overlayChoice]}";overlay.visibility=if(overlayChoice==0) View.GONE else View.VISIBLE;overlay.mode=when(overlayChoice){1->PhotoDiagnosticOverlay.Mode.GEOMETRIA;2->PhotoDiagnosticOverlay.Mode.TRACCE;else->PhotoDiagnosticOverlay.Mode.COMPLETA};overlay.invalidate() }
        })
        root.addView(Button(this).apply { text="Esporta foto annotata";setOnClickListener { exportAnnotatedPhoto(event,event.photos[index]) } })
        val nav=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL }
        nav.addView(Button(this).apply { text="‹"; setOnClickListener { index=(index-1+event.photos.size)%event.photos.size; update() } },LinearLayout.LayoutParams(0,dp(48),1f))
        nav.addView(Button(this).apply { text="›"; setOnClickListener { index=(index+1)%event.photos.size; update() } },LinearLayout.LayoutParams(0,dp(48),1f))
        root.addView(nav); event.photos.forEachIndexed { i,p -> thumbs.addView(ImageView(this).apply { setImageBitmap(BitmapFactory.decodeFile(p.file.absolutePath)); scaleType=ImageView.ScaleType.CENTER_CROP; layoutParams=LinearLayout.LayoutParams(dp(64),dp(56)); setOnClickListener { index=i; update() } }) }; root.addView(thumbs)
        update()
        AlertDialog.Builder(this).setTitle(event.kind).setView(root).setPositiveButton("Chiudi",null).show()
    }
    private fun confirmClearTrials() { AlertDialog.Builder(this).setMessage("Cancellare immagini e storico delle prove locali?").setNegativeButton("Annulla",null).setPositiveButton("Cancella") { _,_ -> clearTrials() }.show() }
    private fun exportAnnotatedPhoto(event:StoredMotionEvent,photo:StoredPhoto) {
        val source=photo.diagnostic
        if(source==null) { Toast.makeText(this,"Diagnostica frame non disponibile per questa foto",Toast.LENGTH_LONG).show();return }
        val progress=exportProgress("Esportazione foto annotata")
        val renderOverlay=PhotoDiagnosticOverlay(this).apply { data=PhotoDiagnosticMapping.map(source,event.source);mode=PhotoDiagnosticOverlay.Mode.COMPLETA }
        val rendered=runCatching {
            val original=BitmapFactory.decodeFile(photo.file.absolutePath) ?: error("JPEG originale non leggibile")
            renderOverlay.bitmapWidth=original.width;renderOverlay.bitmapHeight=original.height
            renderOverlay.measure(View.MeasureSpec.makeMeasureSpec(original.width,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(original.height,View.MeasureSpec.EXACTLY))
            renderOverlay.layout(0,0,original.width,original.height)
            Bitmap.createBitmap(original.width,original.height,Bitmap.Config.ARGB_8888).also { bitmap ->
                val canvas=android.graphics.Canvas(bitmap);canvas.drawBitmap(original,0f,0f,null);renderOverlay.draw(canvas)
            }.also { original.recycle() }
        }
        if(rendered.isFailure) { progress.dismiss();Toast.makeText(this,"Annotazione non riuscita: ${rendered.exceptionOrNull()?.message}",Toast.LENGTH_LONG).show();return }
        val annotated=rendered.getOrThrow()
        eventIoExecutor.execute {
            val result=runCatching {
                val values=ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME,"GranVolpePlus_event_${event.sequence}_frame_${photo.frameId}_annotata.png");put(MediaStore.MediaColumns.MIME_TYPE,"image/png");put(MediaStore.MediaColumns.RELATIVE_PATH,"${android.os.Environment.DIRECTORY_DOWNLOADS}/GranVolpePlus");put(MediaStore.MediaColumns.IS_PENDING,1) }
                val uri=contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,values) ?: error("Impossibile creare file in Download")
                try { contentResolver.openOutputStream(uri,"w")?.use { if(!annotated.compress(Bitmap.CompressFormat.PNG,100,it)) error("Compressione PNG fallita") } ?: error("Impossibile aprire il file");contentResolver.update(uri,ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING,0) },null,null);uri }
                catch(error:Throwable) { contentResolver.delete(uri,null,null);throw error }
            }
            annotated.recycle()
            runOnUiThread { progress.dismiss();result.onSuccess { Toast.makeText(this,"Foto annotata in Download/GranVolpePlus",Toast.LENGTH_LONG).show() }.onFailure { Toast.makeText(this,"Esportazione non riuscita: ${it.message}",Toast.LENGTH_LONG).show() } }
        }
    }
    private fun clearTrials() {
        if(active || photoSlots.inFlight()>0) { Toast.makeText(this,"Arresta la prova e attendi le immagini pendenti",Toast.LENGTH_LONG).show(); return }
        autoDetecting=false
        try {
            eventIoExecutor.execute {
                synchronized(eventLock) { events.clear(); eventImageDirectory.listFiles()?.forEach { it.delete() } }
                encodedPhotos.clear(); eventSequence.set(0); confirmedEvents.set(0); ambiguousEvents.set(0); uncertainEvents.set(0); singleEvents.set(0); candidateEvents.set(0); imagesObtained.set(0); imageRequests.set(0); missingImages.set(0)
                runOnUiThread { render(); operatorStatus.text="Prove cancellate" }
            }
        } catch(_:java.util.concurrent.RejectedExecutionException) { Toast.makeText(this,"Pulizia storage non disponibile",Toast.LENGTH_SHORT).show() }
    }

    private fun hardwareReport(): String {
        val manager=getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
        val out=StringBuilder("CAPACITÀ DICHIARATE DAL DISPOSITIVO\n")
        for(id in manager.cameraIdList) try {
            val chars=manager.getCameraCharacteristics(id)
            if(chars.get(CameraCharacteristics.LENS_FACING)!=CameraCharacteristics.LENS_FACING_BACK) continue
            val level=when(chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) { CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY->"LEGACY";CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED->"LIMITED";CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL->"FULL";CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3->"LEVEL_3";CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL->"EXTERNAL";else->"UNKNOWN" }
            val map=chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes=map?.getOutputSizes(ImageFormat.YUV_420_888).orEmpty().sortedByDescending { it.width.toLong()*it.height }
            val fps=chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty().joinToString()
            out.append("\nCamera ID $id · supporto $level · timestamp ${chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)}\n")
            out.append("YUV ImageAnalysis compatibili dichiarate: ${sizes.joinToString { s -> "${s.width}x${s.height}(minFrame=${formatMillis(map?.getOutputMinFrameDuration(ImageFormat.YUV_420_888,s)?:0L)})" }}\nAE FPS dichiarati: $fps\n")
            val highSizes=map?.highSpeedVideoSizes.orEmpty()
            out.append("High-speed video: ${highSizes.joinToString { s -> "$s=${map?.getHighSpeedVideoFpsRangesFor(s)?.joinToString()}" }.ifEmpty { "non dichiarato" }}\n")
            out.append("60+ dichiarati: ${chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty().any { it.upper>=60 }}\n")
        } catch(e:Exception) { out.append("\nCamera ID $id non accessibile: ${e.message}\n") }
        out.append("\nVERIFICATO NELLO SPIKE: Preview=$previewSize · ImageAnalysis=$actualSize · AE=$observedFps · sorgente=$timestampSource\n")
        out.append("Compatibilità ImageAnalysis: risoluzioni di output YUV dichiarate sopra; configurazione realmente verificata indicata separatamente.")
        return out.toString()
    }
    private fun copyText(label:String,text:String) { (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText(label,text)); Toast.makeText(this,"Report copiato",Toast.LENGTH_SHORT).show() }
    private fun processMemory(): Debug.MemoryInfo = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }
    private fun stats(q: ArrayDeque<Long>) = SpikeStatistics.summarize(q.toList())
    private fun render() {
        if(active) {
            val now=SystemClock.elapsedRealtimeNanos()
            val current=synchronized(statsLock) { Triple(received,processed,appDrops) }
            val elapsed=(now-sessionStart).coerceAtLeast(0L)
            val fpsNow=if(elapsed>0) current.second*1e9/elapsed else 0.0
            val seconds=elapsed/1e9
            val cameraFpsNow=if(seconds>0) current.first/seconds else 0.0
            val aiFpsNow=if(seconds>0) aiDetector.counters().completed/seconds else 0.0
            panel.text="Acquisizione attiva · sessione=$activeSessionId · ricevuti=${current.first} elaborati=${current.second} scarti=${current.third} · durata=${formatMillis(elapsed)} · FPS=${formatFps(fpsNow)} · eventi=${confirmedEvents.get()+ambiguousEvents.get()+uncertainEvents.get()} · foto=${imagesObtained.get()}/${imageRequests.get()} pendenti=${photoSlots.inFlight()}"
            operatorStatus.text=operatorStatusSummary(cameraFpsNow,aiFpsNow)
            return
        }
        if (mode.selectedItemPosition == 5 && !detailedDiagnostics) {
            val now=SystemClock.elapsedRealtimeNanos()
            if(cachedMotionStats==null || now-lastMotionStatsUpdateNs>=1_000_000_000L) {
                cachedMotionStats=synchronized(statsLock) { stats(motionAnalysisNs) }; lastMotionStatsUpdateNs=now
            }
            val ms=cachedMotionStats
            val elapsedNow=if(active) now-sessionStart else frozenDurationNs
            val effectiveFps=if(elapsedNow>0) (if(active) synchronized(statsLock) { (processed-startProcessed).toDouble() } else frozenProcessed.toDouble())*1e9/elapsedNow else 0.0
            val sessionEvents=synchronized(eventLock) { events.filter { it.sessionId==activeSessionId } }
            val counts=Pair(sessionEvents.sumOf { e -> e.requests.count { it.offsetMs==0 && it.status==PhotoRequestStatus.SAVED } },sessionEvents.sumOf { it.photos.size })
            panel.text = "F: ${if(autoDetecting) "rilevamento attivo" else "fermo"} · sessione=$activeSessionId · eventi=${sessionEvents.size} candidati=${candidateEvents.get()} attraversamentiConfermati=${confirmedEvents.get()} gruppi=${ambiguousEvents.get()} daVerificare=${uncertainEvents.get()} scartati=${detector.discardedCrossings} · immagini ${imagesObtained.get()}/${imageRequests.get()} mancanti=${missingImages.get()} · profilo=${photoProfile.selectedItemPosition.let { if(it<PhotoProfile.entries.size) PhotoProfile.entries[it].name else "Personalizzato" }} · JPEG ${jpegTaskSlots.inFlight()}/30"
            panel.append(" · analisi media=${ms?.let { formatMillis(it.mean) } ?: "n/d"} P95=${ms?.let { formatMillis(it.p95) } ?: "n/d"} max=${ms?.let { formatMillis(it.max) } ?: "n/d"} regioniScartate=${droppedMotionRegions.get()}")
            panel.append(" FPS=${formatFps(effectiveFps)} singoli=${singleEvents.get()} incerti=${uncertainEvents.get()} fotoCentrali=${counts.first}/${eventSequence.get()} fotoTotali=${counts.second}/${imageRequests.get()}")
            return
        }
        val snapshot = synchronized(statsLock) {
            val analyzerDiagnostics=analyzerSessionDiagnostics
            DiagnosticsSnapshot(stats(sensorIntervals), stats(callbackIntervals), stats(sensorAnalyzerDelays),
                received, processed, completed, appDrops, captureResults, captureCorrelated, captureFrameHoles,
                ringLockWaitNs, longGapCount, temporalGaps.toList(),analyzerDiagnostics.dropReasons.mapValues { it.value.get() },
                analyzerDiagnostics.detectorCalls.get(),analyzerDiagnostics.detectorReturns.get(),analyzerDiagnostics.ringFramesInserted.get(),analyzerDiagnostics.proxiesClosed.get(),
                analyzerDiagnostics.lateProxiesClosed.get(),analyzerDiagnostics.staleCallbacks.get(),analyzerDiagnostics.callbacksAfterStop.get(),analyzerDiagnostics.lastFailure)
        }
        val s = snapshot.sensor; val c = snapshot.callback; val delay = snapshot.delay
        val elapsed = if (active) SystemClock.elapsedRealtimeNanos() - sessionStart else frozenDurationNs
        val activeSec = elapsed / 1e9; val text = buildString {
            append("Stato: ${if (active) "acquisizione" else "ferma"} | Preview: $previewSize | ImageAnalysis: $actualSize | richiesta: ${resolution.selectedItem}\n")
            append("Lifecycle CameraX: ${cameraTransitions.toList().takeLast(12).joinToString(" | ")}\n")
            append("FPS richiesti: $requestedFps | impostazione: $appliedFps | osservato: $observedFps | range supportati: $fpsRanges | timestamp source: $timestampSource | offset richiesta in dominio sensore${if (sourceRealtime) " (clock confrontabile boottime)" else " (stimato dal callback; non confrontabile con UTC)"}\n")
            append("Sessione=$activeSessionId · avvioUTCms=$sessionStartedUtcMs\n")
            val sessionProcessed=(snapshot.processed-startProcessed).coerceAtLeast(0L)
            append("FPS osservati (callback): ${formatFps(if (activeSec > 0) sessionProcessed/activeSec else 0.0)} | ricevuti=${snapshot.received} completati=${snapshot.completed} elaborati=$sessionProcessed scarti=${snapshot.drops} pendenti=${snapshot.received-snapshot.completed} | durata=${formatMillis(elapsed)} | luminanza ROI=${if (lastLumaMean.isNaN()) "—" else "%.1f".format(lastLumaMean)}\n")
            append("ImageAnalysis: detector=${snapshot.detectorReturns}/${snapshot.detectorCalls} ringInseriti=${snapshot.ringFramesInserted} proxyChiusiInSessione=${snapshot.proxiesClosed}/${snapshot.completed} proxyChiusiDopoSTOP=${snapshot.lateProxiesClosed} callbackSessioneObsoleta=${snapshot.staleAnalyzerCallbacks} callbackDopoSTOP=${snapshot.callbacksAfterStop} motiviScarto=${snapshot.analyzerDropReasons} ultimoErrore=${snapshot.lastAnalyzerFailure}\n")
            append("Sensore intervalli ms: ${s?.let { "media=${formatMillis(it.mean)} min=${formatMillis(it.min)} max=${formatMillis(it.max)} p50=${formatMillis(it.p50)} p95=${formatMillis(it.p95)} p99=${formatMillis(it.p99)}" } ?: "nessun dato"} | callback ms: ${c?.let { "media=${formatMillis(it.mean)} min=${formatMillis(it.min)} max=${formatMillis(it.max)} p50=${formatMillis(it.p50)} p95=${formatMillis(it.p95)} p99=${formatMillis(it.p99)}" } ?: "nessun dato"}\n")
            append("Ritardo sensore→analyzer: ${if (sourceRealtime) delay else "non calcolato: clock non confrontabili"}\n")
            val over50 = synchronized(statsLock) { sensorIntervals.count { it > 50_000_000 } }
            val over100 = synchronized(statsLock) { sensorIntervals.count { it > 100_000_000 } }
            val over150 = synchronized(statsLock) { sensorIntervals.count { it > 150_000_000 } }
            val over250 = synchronized(statsLock) { sensorIntervals.count { it > 250_000_000 } }
            append("Intervalli >50=$over50 >100=$over100 >150=$over150 >250=$over250 | >100/min=${if (activeSec > 0) "%.2f".format(snapshot.longGapCount * 60.0 / activeSec) else "0.00"}\n")
            val runtime = Runtime.getRuntime(); val mem = processMemory()
            val (bufferFrames, bufferBytes, bufferCoverage) = synchronized(frames) { Triple(frames.size(), frames.bytesUsed, frames.coverageNs()) }
            append("Buffer: $bufferFrames frame, ${"%.2f".format(bufferBytes/1048576.0)} MiB/${memory.text} MiB, copertura=${formatMillis(bufferCoverage)}\n")
            append("Memoria Java/Kotlin: usata=${"%.2f".format((runtime.totalMemory()-runtime.freeMemory())/1048576.0)} MiB allocata=${"%.2f".format(runtime.totalMemory()/1048576.0)} MiB max=${"%.2f".format(runtime.maxMemory()/1048576.0)} MiB | heap nativo PSS=${"%.2f".format(mem.nativePss/1024.0)} MiB | processo totale PSS=${"%.2f".format(mem.totalPss/1024.0)} MiB\n")
            val runtimeStats = Debug.getRuntimeStats()
            append("GC count=${runtimeStats["art.gc.gc-count"] ?: "n/d"} pause=${runtimeStats["art.gc.gc-time"] ?: "n/d"}ms | CaptureResult=${snapshot.captureResults} correlati=${snapshot.correlated} gapFrameNumberCorrelati=${snapshot.frameHoles} ringLockWait=${formatMillis(snapshot.ringWaitNs)} jpegBusy=$jpegBusy codaJPEG=${jpegExecutor.queue.size}\n")
            val motionStats=synchronized(statsLock) { stats(motionAnalysisNs) }
            append("Movimento analisi media=${motionStats?.let { formatMillis(it.mean) } ?: "n/d"} P95=${motionStats?.let { formatMillis(it.p95) } ?: "n/d"} max=${motionStats?.let { formatMillis(it.max) } ?: "n/d"} · candidati=${candidateEvents.get()} confermati=${confirmedEvents.get()} ambigui=${ambiguousEvents.get()} regioniScartate=${droppedMotionRegions.get()} · immagini richieste/ottenute=${imageRequests.get()}/${imagesObtained.get()} mancanti=${missingImages.get()}\n")
            if(useAiPersonEngine) {
                val ai=aiDetector.counters();val latest=synchronized(aiHistoryLock) { aiFrameHistory.lastOrNull() }
                append("AI ${aiDetector.detectorModel.displayName} requested=${aiDetector.inferenceHz}/s completate=${ai.completed} (~${"%.2f".format(ai.completed/activeSec.coerceAtLeast(.001))}/s) mean=${formatMillis((ai.meanMs*1e6).toLong())} p95=${formatMillis((ai.p95Ms*1e6).toLong())} preprocessing=${"%.2f".format(ai.preprocessMeanMs)}ms model=${"%.2f".format(ai.modelMeanMs)}ms post=${"%.2f".format(ai.postprocessMeanMs)}ms tracking=${"%.2f".format(ai.trackingMeanMs)}ms scartiRate=${ai.skippedRate} occupato=${ai.skippedBusy} persone=${latest?.confirmedTrackCount ?: 0} candidate=${latest?.candidateCount ?: 0} duplicateSoppressi=${latest?.suppressedDuplicateCount ?: 0}\n")
            }
            append("Coda JPEG: capacità=${JpegQueuePolicy.CAPACITY} (riserva accessorie=${JpegQueuePolicy.ACCESSORY_LIMIT}, ${JpegQueuePolicy.CENTRAL_RESERVE} slot centrali) occupazione=${jpegTaskSlots.inFlight()} massimo=${maxJpegDepth.get()} rifiutiCentro=${jpegRejectedCenter.get()} rifiutiAccessori=${jpegRejectedAccessory.get()} centraliFallite=${centerPhotoFailed.get()} accessorieFallite=${accessoryPhotoFailed.get()} attesaMedia=${if(jpegWaitSamples.get()>0) formatMillis(jpegWaitTotalNs.get().toDouble()/jpegWaitSamples.get()) else "n/d"} attesaMassima=${formatMillis(jpegWaitMaxNs.get())} JPEGriusati=${jpegReusedCount.get()} byteFrameProtetti=${protectedFrameBytes.get()}\n")
            val sessionEvents=synchronized(eventLock) { events.filter { it.sessionId==activeSessionId } }
            val central=sessionEvents.sumOf { e -> e.requests.count { it.offsetMs==0 && it.status==PhotoRequestStatus.SAVED } }
            val directionCounts=sessionEvents.groupingBy { it.direction }.eachCount()
            val failures=sessionEvents.flatMap { it.requests }.filter { it.status==PhotoRequestStatus.FAILED }.groupingBy { it.reason ?: PhotoFailureReason.TIMEOUT }.eachCount()
            append("Eventi sessione: attraversamenti geometrico-singoli=${singleEvents.get()} gruppi=${ambiguousEvents.get()} daVerificare=${uncertainEvents.get()} scartati=${detector.discardedCrossings} direzioniImmagine=$directionCounts · foto centrali=$central/${sessionEvents.size} · JPEG totali=${imagesObtained.get()}/${imageRequests.get()} · fallimenti=$failures\n")
            val orderUncertain=sessionEvents.count { it.orderUncertain }
            val line=detector.config.finishLine
            append("Traguardo: posizione=$cameraPositionMode rotazione=${preview.display?.rotation} preview=${preview.width}x${preview.height} imageAnalysis=$actualSize cropRect=$lastObservedCrop ROI=${detector.config.zone} A=(${line.a.x},${line.a.y}) B=(${line.b.x},${line.b.y}) validSide=${line.validSide} direzione=$crossingMode confermata=$lineConfirmed\n")
            append("Rilevamento: profilo=${detectionProfileSpinner.selectedItem} sensibilità=${detector.config.sensitivity}/100 areaMin=${detector.config.minimumAreaPercent}% sampleStep=${detector.config.sampleStep}px cella=${detector.config.cellSize}px conferma=${detector.config.confirmationFrames} frame (≈${"%.1f".format(detector.config.confirmationFrames*1000.0/(fps.selectedItem.toString().filter { it.isDigit() }.toIntOrNull()?:30))} ms) riferimentoInferiore=${detector.config.lowerReferencePercent}% isteresi=${detector.config.lineHysteresis}\n")
            append("Riferimento inferiore: stima percentuale della regione; fallback centroide. ROI-edge, frame-edge e crop-edge sono distinti; una zona generica di movimento non equivale a identità persona. attraversamentiValidi=${detector.validCrossings} inversi=${detector.reverseCrossings} fuoriSegmento=${detector.outsideSegmentCrossings} scartatiDirezione=${detector.discardedCrossings} evidenzaInsufficiente=${detector.insufficientEvidenceCrossings} ordiniIncerti=$orderUncertain\n")
            append("Timestamp ordine: crossing interpolato in ns con intervallo sorgente; conferma=${sessionEvents.lastOrNull()?.confirmationTimestampNs ?: 0L}; JPEG e scrittura non riordinano gli arrivi · sorgente=$timestampSource\n")
            val appInfo=packageManager.getPackageInfo(packageName,0)
            val versionCode=if(android.os.Build.VERSION.SDK_INT>=28) appInfo.longVersionCode else appInfo.versionCode.toLong()
            append("Profilo rilevamento=${detectionProfileSpinner.selectedItem} · profilo foto=${photoProfile.selectedItemPosition.let { if(it<PhotoProfile.entries.size) PhotoProfile.entries[it].name else "Personalizzato" }} offset=$activePhotoOffsets · APK=${appInfo.versionName} ($versionCode) · tracce create=${detector.totalTracksCreated} riassociate=${detector.totalReassociations} · attraversamenti filtrati=${detector.discardedCrossings}\n")
            append("Perdite stimate: non deducibili con certezza; confrontare gap timestamp sorgente e callback.\n")
            append("Gap temporali >100 ms (ultimi ${snapshot.gaps.size}):\n")
            append(snapshot.gaps.joinToString("\n") { "t+=${formatMillis(it.relativeNs)} gap=${formatMillis(it.intervalNs)} modo=${it.mode} copiaPrec=${formatMillis(it.previousCopyNs)} proxyPrec=${formatMillis(it.previousProxyHoldNs)} JPEGbusy=${it.jpegBusy} coda=${it.jpegQueueDepth} attesa=${formatMillis(it.measuredWaitNs)}" })
            append("\nJPEG:\n${synchronized(jpegResults) { jpegResults.takeLast(8).joinToString("\n") }}\nStress:\n${synchronized(stressResults) { stressResults.takeLast(5).joinToString("\n") }}")
        }; panel.text = text
    }
    private fun copySummary() {
        finalSessionSnapshot?.takeIf { !active }?.let { copyText("Native camera spike",it.summary);return }
        val previous=detailedDiagnostics
        detailedDiagnostics=true
        render()
        copyText("Native camera spike",panel.text.toString())
        detailedDiagnostics=previous
        panel.visibility=if(mode.selectedItemPosition==5 && !previous) View.GONE else View.VISIBLE
    }
    private fun sessionExportJson(snapshot:FrozenSessionSnapshot):org.json.JSONObject {
        val config=snapshot.config
        val motionSessionEvents=snapshot.events
        val root=org.json.JSONObject().put("schemaVersion",3).put("sessionId",snapshot.sessionId)
            .put("sessionStartedUtcMs",snapshot.startedUtcMs).put("exportedUtcMs",System.currentTimeMillis())
            .put("applicationId",packageName).put("versionName",packageManager.getPackageInfo(packageName,0).versionName)
            .put("summary",snapshot.summary).put("events",org.json.JSONArray())
        root.put("acquisitionHealth",org.json.JSONObject(acquisitionHealthMonitor.snapshot(SystemClock.elapsedRealtimeNanos()).toJson()))
        val line=config.finishLine
        root.put("configuration",org.json.JSONObject()
            .put("requestedResolution",snapshot.requestedResolution).put("effectiveAnalysisSize",snapshot.analysisSize).put("previewSize",snapshot.previewSize)
            .put("requestedFps",snapshot.requestedFps).put("appliedFps",snapshot.appliedFps).put("observedFps",snapshot.observedFps)
            .put("cameraPosition",snapshot.cameraPosition.name).put("rotationDegrees",snapshot.rotation)
            .put("targetRotation",snapshot.targetRotation).put("sensorOrientation",snapshot.sensorOrientation ?: org.json.JSONObject.NULL)
            .put("coordinateTransformMode","PREVIEW_FILL_CENTER_IMAGEPROXY_CROP_TO_Y_BUFFER")
            .put("crop",org.json.JSONArray(listOf(snapshot.crop.left,snapshot.crop.top,snapshot.crop.right,snapshot.crop.bottom)))
            .put("roi",org.json.JSONArray(listOf(config.zone.left,config.zone.top,config.zone.right,config.zone.bottom)))
            .put("finishLineAB",org.json.JSONObject().put("A",org.json.JSONArray(listOf(line.a.x,line.a.y))).put("B",org.json.JSONArray(listOf(line.b.x,line.b.y))).put("validSide",line.validSide))
            .put("crossingMode",config.crossingMode.name).put("detectionProfile",snapshot.detectionProfile)
            .put("photoProfile",snapshot.photoProfile)
            .put("photoOffsetsMs",org.json.JSONArray(snapshot.photoOffsets)).put("sensitivity",config.sensitivity)
            .put("minimumAreaPercent",config.minimumAreaPercent).put("sampleStepPixels",config.sampleStep)
            .put("cellSizePixels",config.cellSize).put("confirmationFrames",config.confirmationFrames)
            .put("lowerReferencePercent",config.lowerReferencePercent).put("lineHysteresis",config.lineHysteresis)
            .put("bufferMemoryMiB",snapshot.bufferMaxBytes/1048576L).put("bufferDurationMs",snapshot.bufferDurationMs)
            .put("bufferColor",snapshot.bufferColor).put("timestampSource",snapshot.timestampSource))
        root.put("audio",org.json.JSONObject().put("arrivalConfirmationEnabled",arrivalCueRouter.enabled)
            .put("uncertainArrivalDoubleBeepEnabled",arrivalCueRouter.doubleBeepEnabled).put("volumePercent",arrivalCueRouter.volumePercent)
            .put("policy","one beep confirmed; double beep review; no cue discarded return or detection"))
        root.put("trialPreset",org.json.JSONObject().put("active",trialPresetState.getBoolean("active",false))
            .put("replayDurationSeconds",configuredReplayDurationSeconds).put("replayColorEnabled",recordReplayColorFrames)
            .put("replayColorFps",if(recordReplayColorFrames) replayColorFps else 0)
            .put("scheduler",aiDetector.schedulerMode.name).put("tracking",if(aiDetector.trackingConfig.byteTrackTwoStageEnabled) "H" else "STANDARD"))
        replayRecorder?.takeIf { it.sessionId==snapshot.sessionId }?.let { recorder ->
            val replayStatus=recorder.status()
            root.put("replayRecording",org.json.JSONObject().put("sessionId",replayStatus.sessionId).put("complete",replayStatus.complete)
                .put("durationNs",replayStatus.durationNs).put("targetDurationNs",replayStatus.targetDurationNs)
                .put("yFramesAvailable",replayStatus.yFramesAvailable).put("yFramesWritten",replayStatus.framesWritten).put("yFramesLost",replayStatus.yFramesLost)
                .put("colorFramesAvailable",replayStatus.colorFramesAvailable).put("colorFramesEligible",replayStatus.colorFramesEligible)
                .put("colorSkippedBySchedule",replayStatus.colorSkippedBySchedule).put("colorDeadlinesMissed",replayStatus.colorDeadlinesMissed)
                .put("colorFramesWritten",replayStatus.colorFramesWritten).put("colorFramesLost",replayStatus.colorFramesLost)
                .put("colorLostBackpressure",replayStatus.colorLostBackpressure).put("colorCopyErrors",replayStatus.colorCopyErrors)
                .put("queueBackpressure",replayStatus.queueBackpressure).put("bytesWritten",replayStatus.bytesWritten)
                .put("error",replayStatus.error ?: org.json.JSONObject.NULL))
        }
        root.put("geometrySamples",org.json.JSONArray(snapshot.geometrySamples))
        val d=snapshot.diagnostics
        root.put("statistics",org.json.JSONObject().put("receivedFrames",d.received).put("processedFrames",d.processed).put("completedFrames",d.completed)
            .put("applicationDrops",d.drops).put("durationNs",snapshot.durationNs)
            .put("geometricValidCrossings",snapshot.validCrossings).put("geometricReverseCrossings",snapshot.reverseCrossings)
            .put("outsideSegmentCrossings",snapshot.outsideSegmentCrossings).put("directionFilteredCrossings",snapshot.directionFilteredCrossings)
            .put("trackCount",snapshot.trackCount).put("reassociations",snapshot.reassociations)
            .put("captureResults",d.captureResults).put("captureCorrelated",d.correlated).put("captureFrameHoles",d.frameHoles)
            .put("sensorP50Ns",d.sensor?.p50 ?: org.json.JSONObject.NULL).put("sensorP95Ns",d.sensor?.p95 ?: org.json.JSONObject.NULL)
            .put("callbackP50Ns",d.callback?.p50 ?: org.json.JSONObject.NULL).put("callbackP95Ns",d.callback?.p95 ?: org.json.JSONObject.NULL)
            .put("jpegQueueMax",maxJpegDepth.get()).put("jpegRejectedCenter",jpegRejectedCenter.get()).put("jpegRejectedAccessory",jpegRejectedAccessory.get())
            .put("jpegMeanQueueWaitNs",if(jpegWaitSamples.get()>0) jpegWaitTotalNs.get()/jpegWaitSamples.get() else 0L).put("jpegMaxQueueWaitNs",jpegWaitMaxNs.get())
            .put("singlePassEvents",motionSessionEvents.count { it.source.classification==MotionClassification.SINGLE_PASS })
            .put("possibleGroups",motionSessionEvents.count { it.source.classification==MotionClassification.POSSIBLE_GROUP })
            .put("eventsForReview",motionSessionEvents.count { it.source.classification==MotionClassification.UNCERTAIN })
            .put("jpegRequests",imageRequests.get()).put("jpegObtained",imagesObtained.get()).put("jpegMissing",missingImages.get())
            )
        val aiCounters=aiDetector.counters();val aiConfig=aiDetector.trackingConfig
        val aiFrames=org.json.JSONArray()
        synchronized(aiHistoryLock) { aiFrameHistory.forEach { frame ->
            val detections=org.json.JSONArray();frame.diagnostics.forEach { diag -> detections.put(org.json.JSONObject()
                .put("classCategoryId",diag.detection.classId).put("confidence",diag.detection.confidence.toDouble())
                .put("box",org.json.JSONArray(listOf(diag.detection.bounds.left,diag.detection.bounds.top,diag.detection.bounds.right,diag.detection.bounds.bottom)))
                .put("disposition",diag.disposition.name).put("reason",diag.reason)) }
            val people=org.json.JSONArray();frame.people.forEach { person -> people.put(org.json.JSONObject()
                .put("trackId",person.trackId).put("confidence",person.confidence.toDouble()).put("state",person.state.name)
                .put("predicted",person.predicted).put("box",org.json.JSONArray(listOf(person.bounds.left,person.bounds.top,person.bounds.right,person.bounds.bottom)))
                .put("sourceReference",person.sourceReference?.let { org.json.JSONArray(listOf(it.x,it.y)) } ?: org.json.JSONObject.NULL)
                .put("stableReference",person.stableReference?.let { org.json.JSONArray(listOf(it.x,it.y)) } ?: org.json.JSONObject.NULL)
                .put("referenceAnomaly",person.referenceAnomaly ?: org.json.JSONObject.NULL)
                .put("trajectory",org.json.JSONArray(person.trajectory.map { org.json.JSONArray(listOf(it.x,it.y)) }))) }
            val crossings=org.json.JSONArray();frame.crossings.forEach { crossing -> crossings.put(org.json.JSONObject()
                .put("eventId",crossing.eventId).put("stableCrossingId","${activeSessionId}:${crossing.eventId}").put("trackId",crossing.trackId).put("direction",crossing.direction.name)
                .put("timestampNs",crossing.timestampNs).put("firstTimestampNs",crossing.firstTimestampNs).put("secondTimestampNs",crossing.secondTimestampNs)
                .put("distanceBefore",crossing.distanceBefore).put("distanceAfter",crossing.distanceAfter)
                .put("point",org.json.JSONArray(listOf(crossing.crossingPoint.x,crossing.crossingPoint.y))).put("confidence",crossing.confidence.toDouble())
                .put("referenceBefore",org.json.JSONArray(listOf(crossing.referenceBefore.x,crossing.referenceBefore.y)))
                .put("referenceAfter",org.json.JSONArray(listOf(crossing.referenceAfter.x,crossing.referenceAfter.y)))
                .put("confirmationTimestampNs",crossing.confirmedTimestampNs).put("temporalUncertaintyNs",crossing.temporalUncertaintyNs)
                .put("uncertain",crossing.uncertain).put("uncertaintyReason",crossing.uncertaintyReason ?: org.json.JSONObject.NULL)) }
            aiFrames.put(org.json.JSONObject().put("frameId",frame.frameId).put("sourceTimestampNs",frame.timestampNs)
                .put("rawDetectionCount",frame.rawDetectionCount).put("candidateCount",frame.candidateCount).put("confirmedTrackCount",frame.confirmedTrackCount)
                .put("lostTrackCount",frame.lostTrackCount).put("suppressedDuplicates",frame.suppressedDuplicateCount)
                .put("preprocessMs",frame.preprocessMs).put("modelInferenceMs",frame.modelInferenceMs).put("postprocessMs",frame.postprocessMs).put("trackingMs",frame.trackingMs)
                .put("visualTrackingMs",frame.visualTrackingMs).put("visualTrackCount",frame.visualTrackCount)
                .put("visualTrackedPoints",frame.visualTrackedPoints).put("visualMeanInlierRatio",frame.visualMeanInlierRatio).put("visualMeanSad",frame.visualMeanSad)
                .put("detections",detections).put("people",people).put("crossings",crossings))
        } }
        root.put("ai",org.json.JSONObject().put("modelAsset",if(aiDetector.detectorModel==AiDetectorModel.EFFICIENTDET_LITE0_INT8) AiPersonDetector.EFFICIENTDET_ASSET else AiPersonDetector.MODEL_ASSET)
            .put("detectorModel",aiDetector.detectorModel.name).put("backend",if(aiDetector.detectorModel==AiDetectorModel.EFFICIENTDET_LITE0_INT8) "MediaPipe Tasks CPU" else "TFLite CPU; 2 threads")
            .put("personOutputClassIndex",AiPersonDetector.PERSON_OUTPUT_CLASS_INDEX).put("personCocoCategoryId",AiPersonDetector.PERSON_COCO_CATEGORY_ID)
            .put("input",org.json.JSONObject().put("shape",org.json.JSONArray(listOf(1,300,300,3))).put("type","UINT8"))
            .put("requestedInferenceHz",aiDetector.inferenceHz).put("submitted",aiCounters.submitted).put("completed",aiCounters.completed)
            .put("skippedRate",aiCounters.skippedRate).put("skippedBusy",aiCounters.skippedBusy).put("latencyMeanMs",aiCounters.meanMs).put("latencyP95Ms",aiCounters.p95Ms)
            .put("preprocessMeanMs",aiCounters.preprocessMeanMs).put("modelMeanMs",aiCounters.modelMeanMs).put("postprocessMeanMs",aiCounters.postprocessMeanMs).put("trackingMeanMs",aiCounters.trackingMeanMs)
            .put("error",aiCounters.error ?: org.json.JSONObject.NULL)
            .put("trackingConfig",org.json.JSONObject().put("createConfidence",aiConfig.createConfidence).put("maintainConfidence",aiConfig.maintainConfidence)
                .put("candidateConfidence",aiConfig.candidateConfidence).put("minArea",aiConfig.minArea).put("minHeight",aiConfig.minHeight)
                .put("referenceDimensionJumpRatio",aiConfig.referenceDimensionJumpRatio).put("referenceJumpFloor",aiConfig.referenceJumpFloor)
                .put("maxAspectRatio",aiConfig.maxAspectRatio).put("retentionMs",aiConfig.maxTrackAgeNs/1_000_000).put("hysteresis",aiConfig.hysteresis)
                .put("maxCrossingIntervalMs",aiConfig.maxCrossingIntervalNs/1_000_000).put("referenceMode",aiConfig.referenceMode.name)
                .put("referenceDimensionJumpRatioTight",aiConfig.referenceDimensionJumpRatioTight).put("globalAssignmentEnabled",aiConfig.globalAssignmentEnabled)
                .put("replayTentativeHistory",aiConfig.replayTentativeHistory).put("visualTrackingEnabled",aiConfig.visualTrackingEnabled)
                .put("referenceExtremeJumpFloor",aiConfig.referenceExtremeJumpFloor).put("tightReferenceOutlierGuardEnabled",aiConfig.tightReferenceOutlierGuardEnabled)
                .put("byteTrackTwoStageEnabled",aiConfig.byteTrackTwoStageEnabled).put("lostTrackReassociationEnabled",aiConfig.lostTrackReassociationEnabled)
                .put("edgeAdaptiveConfirmationEnabled",aiConfig.edgeAdaptiveConfirmationEnabled).put("identityContinuityGuardEnabled",aiConfig.identityContinuityGuardEnabled)
                .put("maxReassociationAgeNs",aiConfig.maxReassociationAgeNs).put("edgeAdaptiveStartY",aiConfig.edgeAdaptiveStartY)
                .put("edgeAdaptiveMinimumHits",aiConfig.edgeAdaptiveMinimumHits).put("edgeAdaptiveMinimumSpanNs",aiConfig.edgeAdaptiveMinimumSpanNs))
            .put("soundEnabled",arrivalCueRouter.enabled).put("doubleBeepEnabled",arrivalCueRouter.doubleBeepEnabled).put("soundVolumePercent",arrivalCueRouter.volumePercent)
            .put("frames",aiFrames))
        val aiSessionEvents=motionSessionEvents.filter { it.source.classificationReason=="ai_person_track_crossing" }
        root.put("aiStatistics",org.json.JSONObject().put("engine",aiDetector.detectorModel.name)
            .put("inferenceCompleted",aiCounters.completed).put("crossingsConfirmed",aiSessionEvents.size)
            .put("eventsForReview",aiSessionEvents.count { it.source.classification==MotionClassification.UNCERTAIN })
            .put("confirmedEvents",aiSessionEvents.count { it.source.classification!=MotionClassification.UNCERTAIN })
            .put("recentReferenceOutliersHeld",synchronized(aiHistoryLock) { aiFrameHistory.sumOf { f -> f.diagnostics.count { it.disposition==AiDetectionDisposition.REFERENCE_OUTLIER_HELD } } }))
        fun timedTrackBoxJson(value:TimedTrackBox?):org.json.JSONObject = if(value==null) {
            org.json.JSONObject().put("origin",TrackBoxOrigin.UNAVAILABLE.name).put("box",org.json.JSONObject.NULL)
        } else org.json.JSONObject().put("origin",value.origin.name)
            .put("box",value.box?.let { org.json.JSONArray(listOf(it.left,it.top,it.right,it.bottom)) } ?: org.json.JSONObject.NULL)
            .put("timestampNs",value.timestampNs).put("frameIds",org.json.JSONArray(value.frameIds))
            .put("sourceTimestampsNs",org.json.JSONArray(value.sourceTimestampsNs))
        val array=root.getJSONArray("events")
        motionSessionEvents.forEach { e ->
            val photos=org.json.JSONArray();e.photos.forEach { p -> photos.put(org.json.JSONObject().put("offsetMs",p.offsetMs).put("frameId",p.frameId).put("frameTimestampNs",p.frameTimestampNs).put("requestedTimestampNs",p.requestedTimestampNs).put("effectiveOffsetMs",p.effectiveOffsetMs).put("errorMs",p.errorMs).put("jpegNs",p.jpegNs).put("file",p.file.name).put("jpegCompletedElapsedNs",p.jpegCompletedElapsedNs).put("diagnostic",p.diagnostic?.let(::diagnosticToJson) ?: org.json.JSONObject.NULL)) }
            val requests=org.json.JSONArray();e.requests.forEach { p -> requests.put(org.json.JSONObject().put("offsetMs",p.offsetMs).put("requestedTimestampNs",p.requestedTimestampNs).put("selectedTimestampNs",p.selectedTimestampNs ?: org.json.JSONObject.NULL).put("frameId",p.frameId ?: org.json.JSONObject.NULL).put("status",p.status.name).put("reason",p.reason?.name ?: org.json.JSONObject.NULL)) }
            array.put(org.json.JSONObject().put("sequence",e.sequence).put("stableEventId","${e.sessionId}:${e.sequence}").put("crossingId",e.crossingId ?: org.json.JSONObject.NULL).put("classification",e.source.classification.name).put("classificationReason",e.source.classificationReason)
                .put("uncertaintyReason",e.source.uncertaintyReason ?: org.json.JSONObject.NULL).put("timestampNs",e.source.eventTimestampNs)
                .put("firstFrameTimestampNs",e.source.firstFrameTimestampNs).put("secondFrameTimestampNs",e.source.secondFrameTimestampNs).put("trackIds",org.json.JSONArray(e.source.trackIds))
                .put("directionImage",e.source.direction.name).put("crossing",org.json.JSONArray(listOf(e.source.crossingX,e.source.crossingY)))
                .put("trackBox",e.source.trackBox?.let { org.json.JSONArray(listOf(it.left,it.top,it.right,it.bottom)) } ?: org.json.JSONObject.NULL)
                .put("trackBoxConvention",if(e.source.classificationReason=="ai_person_track_crossing") "legacy-compatible alias for trackBoxAtConfirmation" else "legacy field; origin not recorded")
                .put("trackBoxAtCrossing",timedTrackBoxJson(e.source.crossingTrackBox))
                .put("trackBoxAtConfirmation",timedTrackBoxJson(e.source.confirmationTrackBox))
                .put("previousSide",e.source.previousSide).put("nextSide",e.source.nextSide).put("distanceBefore",e.source.distanceBefore).put("distanceAfter",e.source.distanceAfter)
                .put("reassociated",e.source.reassociated).put("photos",photos).put("photoRequests",requests))
        }
        return root
    }
    private fun buildSummaryText():String { render();return panel.text?.toString().orEmpty() }
    private fun exportSessionJson() {
        val frozen=finalSessionSnapshot ?: freezeSessionSnapshot().also { finalSessionSnapshot=it.copy(summary=panel.text?.toString().orEmpty()) }
        val progress=exportProgress("Esportazione JSON")
        eventIoExecutor.execute {
            val result=runCatching {
                val json=sessionExportJson(frozen).toString(2).toByteArray(Charsets.UTF_8)
                createPublicDownload(exportName("json"),"application/json") { it.write(json) }
            }
            runOnUiThread {
                progress.dismiss()
                result.onSuccess { uri -> lastExportUri=uri;lastExportMime="application/json";Toast.makeText(this,"JSON in Download/GranVolpePlus",Toast.LENGTH_LONG).show() }
                    .onFailure { Toast.makeText(this,"Esportazione JSON non riuscita: ${it.message}",Toast.LENGTH_LONG).show() }
            }
        }
    }
    private fun confirmSessionZipExport() {
        AlertDialog.Builder(this).setTitle("Esportare foto e metadati?")
            .setMessage("Crea localmente uno ZIP con il JSON e le fotografie della sessione corrente.")
            .setNegativeButton("Annulla",null).setPositiveButton("Esporta ZIP") { _,_ -> exportSessionZip() }.show()
    }
    private fun exportSessionZip() {
        val frozen=finalSessionSnapshot ?: freezeSessionSnapshot().also { finalSessionSnapshot=it.copy(summary=panel.text?.toString().orEmpty()) }
        val progress=exportProgress("Creazione ZIP con foto")
        eventIoExecutor.execute {
            val result=runCatching {
                val snapshot=frozen.events
                createPublicDownload(exportName("zip"),"application/zip") { output ->
                    ZipOutputStream(output).use { zip ->
                        zip.putNextEntry(ZipEntry("session.json"));zip.write(sessionExportJson(frozen).toString(2).toByteArray(Charsets.UTF_8));zip.closeEntry()
                        snapshot.flatMap { it.photos }.distinctBy { it.file.absolutePath }.filter { it.file.isFile }.forEach { photo ->
                            zip.putNextEntry(ZipEntry("photos/${photo.file.name}"));photo.file.inputStream().use { it.copyTo(zip) };zip.closeEntry()
                        }
                    }
                }
            }
            runOnUiThread {
                progress.dismiss()
                result.onSuccess { uri -> lastExportUri=uri;lastExportMime="application/zip";Toast.makeText(this,"ZIP in Download/GranVolpePlus",Toast.LENGTH_LONG).show() }
                    .onFailure { Toast.makeText(this,"Esportazione ZIP non riuscita: ${it.message}",Toast.LENGTH_LONG).show() }
            }
        }
    }
    private fun exportReplayZip() {
        val recorder=replayRecorder
        if(recorder==null) { Toast.makeText(this,"Questa sessione non ha una registrazione replay",Toast.LENGTH_LONG).show();return }
        if(recorder.recording) { Toast.makeText(this,"Arresta prima la sessione o la registrazione replay",Toast.LENGTH_LONG).show();return }
        val frozen=finalSessionSnapshot ?: freezeSessionSnapshot().also { finalSessionSnapshot=it.copy(summary=panel.text?.toString().orEmpty()) }
        if(frozen.sessionId!=recorder.sessionId) { Toast.makeText(this,"Replay e sessione non coincidono",Toast.LENGTH_LONG).show();return }
        val progress=exportProgress("Esportazione replay")
        eventIoExecutor.execute {
            val result=runCatching {
                check(recorder.awaitFinished(30_000)) { "Chiusura archivio replay non completata" }
                check(File(recorder.directory,"manifest.json").isFile) { "Manifest replay mancante" }
                val stamp=java.text.SimpleDateFormat("yyyyMMdd_HHmmss",java.util.Locale.US).format(java.util.Date(frozen.startedUtcMs))
                val name="GranVolpePlus_${stamp}_2.7-16B_REPLAY.zip"
                createPublicDownload(name,"application/zip") { output ->
                    ZipOutputStream(output).use { zip ->
                        zip.setLevel(java.util.zip.Deflater.NO_COMPRESSION)
                        fun putBytes(entry:String,bytes:ByteArray) { zip.putNextEntry(ZipEntry(entry));zip.write(bytes);zip.closeEntry() }
                        putBytes("session.json",sessionExportJson(frozen).toString(2).toByteArray(Charsets.UTF_8))
                        recorder.directory.walkTopDown().filter { it.isFile }.forEach { file ->
                            val path="replay/${file.relativeTo(recorder.directory).invariantSeparatorsPath}"
                            zip.putNextEntry(ZipEntry(path));file.inputStream().use { it.copyTo(zip,64*1024) };zip.closeEntry()
                        }
                        frozen.events.flatMap { it.photos }.distinctBy { it.file.absolutePath }.filter { it.file.isFile }.forEach { photo ->
                            zip.putNextEntry(ZipEntry("photos/${photo.file.name}"));photo.file.inputStream().use { it.copyTo(zip,64*1024) };zip.closeEntry()
                        }
                    }
                }
            }
            runOnUiThread {
                progress.dismiss()
                result.onSuccess { uri -> lastExportUri=uri;lastExportMime="application/zip";Toast.makeText(this,"Replay in Download/GranVolpePlus",Toast.LENGTH_LONG).show() }
                    .onFailure { Toast.makeText(this,"Export replay non riuscito: ${it.message}",Toast.LENGTH_LONG).show() }
            }
        }
    }

    private fun exportCompleteTrialZip() {
        val recorder=replayRecorder
        if(active) { Toast.makeText(this,"Premi ARRESTA prima di esportare il collaudo",Toast.LENGTH_LONG).show();return }
        if(recorder==null || recorder.sessionId!=activeSessionId) {
            Toast.makeText(this,"Nessun replay Y + colore della sessione corrente. Avvia una sessione COLLAUDO AI.",Toast.LENGTH_LONG).show();return
        }
        val frozen=finalSessionSnapshot ?: freezeSessionSnapshot().also { finalSessionSnapshot=it.copy(summary=panel.text?.toString().orEmpty()) }
        if(frozen.sessionId!=recorder.sessionId) { Toast.makeText(this,"Sessione e replay non coincidono",Toast.LENGTH_LONG).show();return }
        val includeColor=runCatching { org.json.JSONObject(File(recorder.directory,"configuration.json").readText()).optBoolean("includeColorFrames",false) }.getOrDefault(false)
        val progress=trialExportProgress()
        eventIoExecutor.execute {
            var created:Uri?=null
            val result=runCatching {
                progressMessage(progress,"Completo la scrittura del replay e controllo il manifest")
                check(recorder.awaitFinished(60_000)) { "Il writer replay non ha terminato entro 60 s" }
                verifyReplayDirectory(recorder.directory,recorder.sessionId,includeColor)
                val sessionBytes=sessionExportJson(frozen).toString(2).toByteArray(Charsets.UTF_8)
                val replayFiles=recorder.directory.walkTopDown().filter { it.isFile && it.name!="manifest.incomplete.json" }.sortedBy { it.relativeTo(recorder.directory).invariantSeparatorsPath }.toList()
                val diagnosticFiles=getExternalFilesDir("diagnostics")?.let { File(it,recorder.sessionId).listFiles().orEmpty().filter { file->file.isFile }.sortedBy { it.name } }.orEmpty()
                val photos=frozen.events.flatMap { it.photos }.distinctBy { it.file.absolutePath }.filter { it.file.isFile }
                val totalBytes=(sessionBytes.size.toLong()+replayFiles.sumOf { it.length() }+diagnosticFiles.sumOf { it.length() }+photos.sumOf { it.file.length() }).coerceAtLeast(1L)
                val stamp=java.text.SimpleDateFormat("yyyyMMdd_HHmmss",java.util.Locale.US).format(java.util.Date(frozen.startedUtcMs))
                val outputName="GranVolpePlus_${stamp}_2.7-spike_COLLAUDO.zip"
                created=createPublicDownload(outputName,"application/zip") { output ->
                    ZipOutputStream(BufferedOutputStream(output,64*1024)).use { zip ->
                        zip.setLevel(java.util.zip.Deflater.NO_COMPRESSION)
                        val manifestEntries=org.json.JSONArray()
                        var copied=0L
                        fun putBytes(name:String,bytes:ByteArray) {
                            zip.putNextEntry(ZipEntry(name));zip.write(bytes);zip.closeEntry()
                            val digest=java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                            manifestEntries.put(org.json.JSONObject().put("name",name).put("bytes",bytes.size).put("sha256",digest))
                            copied+=bytes.size
                        }
                        fun putFile(name:String,file:File) {
                            zip.putNextEntry(ZipEntry(name))
                            val digest=java.security.MessageDigest.getInstance("SHA-256")
                            file.inputStream().buffered(64*1024).use { input ->
                                val buffer=ByteArray(64*1024)
                                while(true) {
                                    val count=input.read(buffer);if(count<0)break
                                    zip.write(buffer,0,count);digest.update(buffer,0,count);copied+=count
                                    if(copied%(4L*1024*1024)<64*1024) progressFraction(progress,"Scrivo ${File(name).name}",copied.toDouble()/totalBytes)
                                }
                            }
                            zip.closeEntry()
                            manifestEntries.put(org.json.JSONObject().put("name",name).put("bytes",file.length())
                                .put("sha256",digest.digest().joinToString("") { "%02x".format(it) }))
                        }
                        putBytes("session.json",sessionBytes)
                        diagnosticFiles.forEach { file -> putFile("diagnostics/${file.name}",file) }
                        replayFiles.forEach { file -> putFile("replay/${file.relativeTo(recorder.directory).invariantSeparatorsPath}",file) }
                        photos.forEach { photo -> putFile("photos/${photo.file.name}",photo.file) }
                        val exportManifest=org.json.JSONObject().put("schemaVersion",1).put("sessionId",frozen.sessionId)
                            .put("complete",true).put("entries",manifestEntries)
                        putBytes("export-manifest.json",exportManifest.toString(2).toByteArray(Charsets.UTF_8))
                    }
                }
                progressMessage(progress,"Verifico CRC ZIP, manifest, sessionId e file richiesti")
                verifyCompleteArchive(created!!,recorder.sessionId,includeColor)
                created!!
            }
            runOnUiThread {
                progress.dialog.dismiss()
                result.onSuccess { uri ->
                    lastExportUri=uri;lastExportMime="application/zip";lastExportSizeBytes=queryExportSize(uri)
                    val displayName=queryExportDisplayName(uri)
                    val location="Download/GranVolpePlus/$displayName"
                    AlertDialog.Builder(this).setTitle("ESPORTAZIONE VERIFICATA")
                        .setMessage("File: $displayName\nDimensione: ${"%.1f".format(lastExportSizeBytes/1048576.0)} MiB\nPosizione: $location\nManifest e CRC ZIP verificati.")
                        .setNegativeButton("Chiudi",null).setPositiveButton("CONDIVIDI") { _,_ -> shareLastExport() }.show()
                }.onFailure { error ->
                    created?.let { runCatching { contentResolver.delete(it,null,null) } }
                    AlertDialog.Builder(this).setTitle("ESPORTAZIONE NON COMPLETATA")
                        .setMessage(error.message ?: error.javaClass.simpleName).setPositiveButton("OK",null).show()
                }
            }
        }
    }

    private fun verifyReplayDirectory(directory:File,sessionId:String,includeColor:Boolean) {
        val manifestFile=File(directory,"manifest.json")
        check(manifestFile.isFile) { "Manifest replay mancante" }
        val manifest=org.json.JSONObject(manifestFile.readText(Charsets.UTF_8))
        check(manifest.optBoolean("complete",false)) { "Replay incompleto: ${manifest.optString("error","writer error")}" }
        check(manifest.optString("sessionId")==sessionId) { "SessionId del replay non corrisponde" }
        val listed=manifest.optJSONArray("files") ?: error("Lista file replay mancante")
        val names=HashSet<String>()
        for(index in 0 until listed.length()) {
            val item=listed.getJSONObject(index);val name=item.getString("name");names+=name
            val file=File(directory,name)
            check(file.isFile && file.length()==item.getLong("bytes")) { "Replay mancante o dimensione errata: $name" }
            check(sha256File(file).equals(item.getString("sha256"),true)) { "SHA-256 replay errato: $name" }
        }
        val required=setOf("configuration.json","frame_index.bin","frames_y.bin","detections.jsonl","tracking.jsonl","crossings.jsonl")+
            if(includeColor)setOf("frames_color_i420.bin","color_index.jsonl") else emptySet()
        check(names.containsAll(required)) { "Replay incompleto: ${required-names}" }
    }

    private fun verifyCompleteArchive(uri:Uri,sessionId:String,includeColor:Boolean) {
        val seen=HashSet<String>();val observed=HashMap<String,Pair<Long,String>>()
        var sessionJson:org.json.JSONObject?=null;var archiveManifest:org.json.JSONObject?=null
        val input=contentResolver.openInputStream(uri) ?: error("Impossibile rileggere lo ZIP esportato")
        java.util.zip.ZipInputStream(BufferedInputStream(input,64*1024)).use { zip ->
            while(true) {
                val entry=zip.nextEntry ?: break
                if(!entry.isDirectory) {
                    check(seen.add(entry.name)) { "Entry ZIP duplicata: ${entry.name}" }
                    val capture=entry.name=="session.json" || entry.name=="export-manifest.json"
                    val memory=if(capture)ByteArrayOutputStream() else null
                    val digest=java.security.MessageDigest.getInstance("SHA-256");var size=0L
                    val buffer=ByteArray(64*1024)
                    while(true) {
                        val count=zip.read(buffer);if(count<0)break
                        digest.update(buffer,0,count);size+=count;memory?.write(buffer,0,count)
                    }
                    observed[entry.name]=size to digest.digest().joinToString("") { "%02x".format(it) }
                    if(entry.name=="session.json")sessionJson=org.json.JSONObject(requireNotNull(memory).toString(Charsets.UTF_8))
                    if(entry.name=="export-manifest.json")archiveManifest=org.json.JSONObject(requireNotNull(memory).toString(Charsets.UTF_8))
                }
                zip.closeEntry()
            }
        }
        val missing=CompleteSessionArchivePolicy.missingEntries(seen,includeColor)
        check(missing.isEmpty()) { "ZIP senza file richiesti: $missing" }
        check(sessionJson?.optString("sessionId")==sessionId) { "SessionId session.json errato" }
        val manifest=archiveManifest ?: error("Manifest principale ZIP mancante")
        check(manifest.optBoolean("complete",false) && manifest.optString("sessionId")==sessionId) { "Manifest principale ZIP non valido" }
        val entries=manifest.optJSONArray("entries") ?: error("Elenco entry ZIP mancante")
        val recorded=HashSet<String>()
        for(index in 0 until entries.length()) {
            val item=entries.getJSONObject(index);val name=item.getString("name")
            check(recorded.add(name)) { "Entry duplicata nel manifest ZIP: $name" }
            val actual=observed[name] ?: error("Entry indicata ma assente: $name")
            check(actual.first==item.getLong("bytes")) { "Dimensione ZIP errata: $name" }
            check(actual.second.equals(item.getString("sha256"),true)) { "SHA-256 ZIP errato: $name" }
        }
        check(recorded==seen-setOf("export-manifest.json")) { "Manifest principale non corrisponde alle entry ZIP" }
    }

    private fun sha256File(file:File):String {
        val digest=java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered(64*1024).use { input -> val buffer=ByteArray(64*1024);while(true){val count=input.read(buffer);if(count<0)break;digest.update(buffer,0,count)} }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
    private fun queryExportSize(uri:Uri):Long = runCatching {
        contentResolver.query(uri,arrayOf(MediaStore.MediaColumns.SIZE),null,null,null)?.use { cursor -> if(cursor.moveToFirst())cursor.getLong(0) else 0L } ?: 0L
    }.getOrDefault(0L)
    private fun queryExportDisplayName(uri:Uri):String = runCatching {
        contentResolver.query(uri,arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),null,null,null)?.use { cursor -> if(cursor.moveToFirst())cursor.getString(0) else "archivio collaudo.zip" } ?: "archivio collaudo.zip"
    }.getOrDefault("archivio collaudo.zip")
    private fun trialExportProgress():TrialExportProgress {
        val message=TextView(this).apply { text="Preparazione sessione e manifest";setPadding(dp(20),dp(12),dp(20),dp(8));textSize=14f }
        val bar=ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply { max=1000;isIndeterminate=false;progress=0;setPadding(dp(20),dp(8),dp(20),dp(20)) }
        val body=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL;addView(message);addView(bar) }
        val dialog=AlertDialog.Builder(this).setTitle("ESPORTA COLLAUDO COMPLETO").setView(body).setCancelable(false).create().also { it.show() }
        return TrialExportProgress(dialog,message,bar)
    }
    private fun progressMessage(ui:TrialExportProgress,message:String) { runOnUiThread { ui.message.text=message } }
    private fun progressFraction(ui:TrialExportProgress,message:String,fraction:Double) { runOnUiThread { ui.message.text=message;ui.bar.progress=(fraction.coerceIn(0.0,1.0)*950).toInt() } }

    private fun runComparativeReplay() {
        val recorder=replayRecorder
        if(recorder==null || recorder.recording || !File(recorder.directory,"frames_color_i420.bin").isFile) {
            Toast.makeText(this,"Serve una registrazione replay colore conclusa",Toast.LENGTH_LONG).show();return
        }
        val progress=exportProgress("Replay locale SSD / EfficientDet")
        eventIoExecutor.execute {
            val result=runCatching { check(recorder.awaitFinished(30_000)) { "Chiusura replay in corso" };ReplayComparativeRunner(this).run(recorder.directory) }
            runOnUiThread {
                progress.dismiss()
                result.onSuccess { Toast.makeText(this,"Confronto completato: ${it.frames} frame · ${it.elapsedMs/1000}s · ${it.directory.name}",Toast.LENGTH_LONG).show() }
                    .onFailure { Toast.makeText(this,"Replay non completato: ${it.message}",Toast.LENGTH_LONG).show() }
            }
        }
    }
    private fun exportName(extension:String):String {
        val stamp=java.text.SimpleDateFormat("yyyyMMdd_HHmmss",java.util.Locale.US).format(java.util.Date())
        val info=packageManager.getPackageInfo(packageName,0)
        return "GranVolpePlus_${stamp}_${info.versionName}.$extension"
    }
    private fun outputTransformViewPortSize(output:OutputTransform):android.util.Size? = runCatching {
        output.javaClass.declaredFields.firstOrNull { it.type==android.util.Size::class.java }?.let { field ->
            field.isAccessible=true
            field.get(output) as? android.util.Size
        }
    }.getOrNull()
    private fun captureDiagnosticYFrame(
        source:java.nio.ByteBuffer,rowStride:Int,pixelStride:Int,width:Int,height:Int,proxyCrop:Rect,imageCrop:Rect,rotationDegrees:Int,
        previewOutput:OutputTransform,imageOutput:OutputTransform,frameId:Long,sensorTimestampNs:Long,affine:AffineCoordinateTransform
    ) {
        val buffer=source.duplicate();val base=buffer.position();val y=ByteArray(width*height)
        for(row in 0 until height) for(column in 0 until width) {
            y[row*width+column]=buffer.get(base+row*rowStride+column*pixelStride)
        }
        val previewMatrix=FloatArray(9).also(previewOutput.matrix::getValues)
        val imageMatrix=FloatArray(9).also(imageOutput.matrix::getValues)
        val metadata=org.json.JSONObject()
            .put("versionName",packageManager.getPackageInfo(packageName,0).versionName)
            .put("frameId",frameId).put("sensorTimestampNs",sensorTimestampNs)
            .put("width",width).put("height",height).put("rowStride",rowStride).put("pixelStride",pixelStride)
            .put("imageProxyCropRect",org.json.JSONArray(listOf(proxyCrop.left,proxyCrop.top,proxyCrop.right,proxyCrop.bottom)))
            .put("androidImageCropRect",org.json.JSONArray(listOf(imageCrop.left,imageCrop.top,imageCrop.right,imageCrop.bottom)))
            .put("rotationDegrees",rotationDegrees).put("previewViewSize",org.json.JSONArray(listOf(preview.width,preview.height)))
            .put("sharedViewPort",viewPortDescription)
            .put("previewOutputViewPortSize",outputTransformViewPortSize(previewOutput)?.let { org.json.JSONArray(listOf(it.width,it.height)) } ?: org.json.JSONObject.NULL)
            .put("imageOutputViewPortSize",outputTransformViewPortSize(imageOutput)?.let { org.json.JSONArray(listOf(it.width,it.height)) } ?: org.json.JSONObject.NULL)
            .put("imageFactoryUsesCropRect",imageProxyTransformFactory.isUsingCropRect())
            .put("imageFactoryUsesRotationDegrees",imageProxyTransformFactory.isUsingRotationDegrees())
            .put("previewMatrix",org.json.JSONArray(previewMatrix.toList()))
            .put("imageMatrix",org.json.JSONArray(imageMatrix.toList()))
            .put("normalizedPreviewToImage",org.json.JSONArray(listOf(affine.scaleX,affine.skewX,affine.translateX,affine.skewY,affine.scaleY,affine.translateY)))
        eventIoExecutor.execute {
            val result=runCatching {
                val bitmap=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888)
                val pixels=IntArray(width*height) { index -> val luma=y[index].toInt() and 255;android.graphics.Color.rgb(luma,luma,luma) }
                bitmap.setPixels(pixels,0,width,0,0,width,height)
                val imageUri=createPublicDownload(exportName("Y_frame.png"),"image/png") { output ->
                    check(bitmap.compress(Bitmap.CompressFormat.PNG,100,output)) { "PNG Y non codificato" }
                }
                val metadataUri=createPublicDownload(exportName("Y_frame.json"),"application/json") { it.write(metadata.toString(2).toByteArray(Charsets.UTF_8)) }
                imageUri to metadataUri
            }
            runOnUiThread {
                result.onSuccess { (imageUri,metadataUri) ->
                    Toast.makeText(this,"Frame Y e metadati in Download/GranVolpePlus",Toast.LENGTH_LONG).show()
                    android.util.Log.i("GranVolpeGeometryAudit","Y capture image=$imageUri metadata=$metadataUri frame=$frameId")
                }.onFailure { error ->
                    Toast.makeText(this,"Export frame Y fallito: ${error.message}",Toast.LENGTH_LONG).show()
                    android.util.Log.e("GranVolpeGeometryAudit","Y capture failed",error)
                }
            }
        }
    }
    private fun createPublicDownload(name:String,mime:String,write:(java.io.OutputStream)->Unit):Uri {
        check(android.os.Build.VERSION.SDK_INT>=29) { "Export pubblico Download richiede Android 10 o successivo" }
        val values=ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME,name);put(MediaStore.MediaColumns.MIME_TYPE,mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH,"${android.os.Environment.DIRECTORY_DOWNLOADS}/GranVolpePlus")
            put(MediaStore.MediaColumns.IS_PENDING,1)
        }
        val uri=contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,values) ?: error("Impossibile creare file in Download")
        try {
            contentResolver.openOutputStream(uri,"w")?.use(write) ?: error("Impossibile aprire il file esportato")
            contentResolver.update(uri,ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING,0) },null,null)
            return uri
        } catch(error:Throwable) { contentResolver.delete(uri,null,null);throw error }
    }
    private fun exportProgress(label:String):AlertDialog = AlertDialog.Builder(this).setTitle(label)
        .setView(ProgressBar(this).apply { isIndeterminate=true;setPadding(dp(24),dp(16),dp(24),dp(16)) })
        .setCancelable(false).create().also { it.show() }
    private fun shareLastExport() {
        val uri=lastExportUri ?: run { Toast.makeText(this,"Esporta prima un JSON o uno ZIP",Toast.LENGTH_SHORT).show();return }
        val mime=lastExportMime ?: "application/octet-stream"
        val intent=Intent(Intent.ACTION_SEND).apply { type=mime;putExtra(Intent.EXTRA_STREAM,uri);clipData=android.content.ClipData.newUri(contentResolver,"GranVolpePlus diagnostics",uri);addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        startActivity(Intent.createChooser(intent,"Condividi diagnostica"))
    }
    private fun setForegroundKeepScreenOn(enabled:Boolean) {
        val keep=enabled && !isFinishing && !isDestroyed
        if(::appRoot.isInitialized) appRoot.keepScreenOn=keep
        if(keep) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
    override fun onResume() {
        super.onResume()
        setForegroundKeepScreenOn(true)
        recordCameraTransition("Activity.onResume keepScreenOn=${window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0} attached=${::preview.isInitialized && preview.isAttachedToWindow}")
        if(::preview.isInitialized && preview.visibility==View.VISIBLE && preview.previewStreamState.value!=PreviewView.StreamState.STREAMING) schedulePreviewWatchdog()
    }
    override fun onPause() {
        recordCameraTransition("Activity.onPause")
        setForegroundKeepScreenOn(false)
        savePersistentUiState()
        super.onPause()
        if (active) { autoDetecting=false; stopCapture(); status("Acquisizione interrotta dal lifecycle; durata congelata") }
    }
    override fun onDestroy() {
        recordCameraTransition("Activity.onDestroy")
        setForegroundKeepScreenOn(false)
        savePersistentUiState();autoDetecting=false;aiDetector.close();toneGenerator?.release();toneGenerator=null;cameraExecutor.shutdown();jpegExecutor.shutdown();photoScheduler.shutdown();eventIoExecutor.shutdown();super.onDestroy()
    }
}
