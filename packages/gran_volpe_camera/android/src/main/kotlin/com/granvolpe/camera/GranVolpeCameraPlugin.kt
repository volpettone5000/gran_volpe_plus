package com.granvolpe.camera

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.view.View
import android.widget.FrameLayout
import android.os.Build
import android.os.SystemClock
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.camera.view.transform.CoordinateTransform
import androidx.camera.view.transform.ImageProxyTransformFactory
import androidx.camera.view.transform.OutputTransform
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.Observer
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.PluginRegistry
import io.flutter.plugin.platform.PlatformView
import io.flutter.plugin.platform.PlatformViewFactory
import io.flutter.plugin.common.StandardMessageCodec
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import it.granvolpe.nativecameraspike.CameraTimestamp
import it.granvolpe.nativecameraspike.CrossingEventV2
import it.granvolpe.nativecameraspike.NativeCameraState
import it.granvolpe.nativecameraspike.NativeCrossingClassification
import it.granvolpe.nativecameraspike.NativeCrossingDirection
import it.granvolpe.nativecameraspike.NativeEventOrigin
import it.granvolpe.nativecameraspike.NativePhotoAvailability
import it.granvolpe.nativecameraspike.NativeTimestampDomain
import it.granvolpe.nativecameraspike.NormalizedCrossingPoint
import it.granvolpe.nativecameraspike.StableCameraEventId
import java.util.UUID

/** Local bridge only. Actual CameraX lifecycle is deliberately not claimed as implemented yet. */
class GranVolpeCameraPlugin : FlutterPlugin, MethodChannel.MethodCallHandler,
    EventChannel.StreamHandler, ActivityAware, PluginRegistry.RequestPermissionsResultListener {
    private lateinit var context: android.content.Context
    private lateinit var methods: MethodChannel
    private lateinit var events: EventChannel
    private var sink: EventChannel.EventSink? = null
    private var sessionId: String? = null
    private var sequence = 0L
    private val emittedEvents = mutableSetOf<String>()
    private var activity: Activity? = null
    private var previewView: PreviewView? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var analyzerExecutor: java.util.concurrent.ExecutorService? = null
    private var sessionIdReal: String? = null
    private var startedAtNs = 0L
    private var lastFrameNs = 0L
    private var framesReceived = 0L
    private var framesProcessed = 0L
    private var framesClosed = 0L
    private var framesDiscarded = 0L
    private var analyzerErrors = 0L
    private var staleCallbacks = 0L
    private val callbackIntervalsNs = java.util.ArrayDeque<Long>()
    private var lastCallbackAtNs = 0L
    private var sensorTimestampNs: Long? = null
    private var analysisWidth = 0
    private var analysisHeight = 0
    private var measuredGeometry: Map<String, Any?> = emptyMap()
    @Volatile private var previewOutputTransform: OutputTransform? = null
    @Volatile private var previewWidthPx = 0
    @Volatile private var previewHeightPx = 0
    @Volatile private var viewPortAspectRatio: android.util.Rational? = null
    @Volatile private var viewPortRotation: Int? = null
    private var previewStreamObserver: Observer<PreviewView.StreamState>? = null
    private var previewLayoutListener: View.OnLayoutChangeListener? = null
    private val imageTransformFactory = ImageProxyTransformFactory().apply {
        setUsingCropRect(true)
        setUsingRotationDegrees(false)
    }
    private var permissionResult: MethodChannel.Result? = null
    private var acquisitionActive = false
    private var lifecycleObserver: LifecycleEventObserver? = null

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        context = binding.applicationContext
        methods = MethodChannel(binding.binaryMessenger, "com.granvolpe.camera/methods")
        events = EventChannel(binding.binaryMessenger, "com.granvolpe.camera/events")
        methods.setMethodCallHandler(this)
        events.setStreamHandler(this)
        binding.platformViewRegistry.registerViewFactory("com.granvolpe.camera/preview", PreviewFactory())
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        methods.setMethodCallHandler(null)
        events.setStreamHandler(null)
        sink = null
        stopCamera()
        emittedEvents.clear()
        sessionId = null
    }

    override fun onListen(arguments: Any?, eventSink: EventChannel.EventSink) { sink = eventSink }
    override fun onCancel(arguments: Any?) { sink = null }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "isSupported" -> result.success(sdkSupported() && hasCamera())
            "getCapabilities" -> result.success(mapOf(
                "apiLevel" to Build.VERSION.SDK_INT,
                "minimumCameraApi" to 23,
                "cameraFeaturePresent" to hasCamera(),
                "platformSupported" to (sdkSupported() && hasCamera()),
                "engineImplementation" to "REAL CameraX",
                "preview" to "REAL CameraX PlatformView",
                "liveDetection" to "REAL ImageAnalysis; no AI",
                "photoCapture" to "NOT_IMPLEMENTED",
            ))
            "getEngineInfo" -> result.success(mapOf(
                "name" to "Gran Volpe Camera bridge",
                "referenceEngineVersion" to "2.7-spike / code 29",
                "implementationStatus" to "REAL CameraX preview + analyzer",
                "detectorsDeclared" to listOf("SSD MobileNet V1", "EfficientDet-Lite0 INT8"),
                "trackersDeclared" to listOf("STANDARD", "H"),
                "timestampDomain" to "UNKNOWN until a real CameraX session reports it",
            ))
            "initialize" -> initialize(result)
            "configure" -> result.success(mapOf("status" to "OK", "operation" to "configure"))
            "start" -> start(result)
            "stop" -> { stopCamera(); result.success(mapOf("status" to "OK", "operation" to "stop")) }
            "getPhotoReferences" -> result.success(emptyList<Any>())
            "getStatus" -> result.success(mapOf(
                "status" to if (acquisitionActive) "OK" else "UNAVAILABLE",
                "state" to if (acquisitionActive) "ACQUIRING" else "STOPPED",
                "detail" to "REAL CameraX",
                "origin" to "REAL",
                "acquisitionActive" to acquisitionActive,
                "sessionId" to sessionIdReal,
                "width" to analysisWidth, "height" to analysisHeight,
                "fps" to fps(), "framesReceived" to framesReceived, "framesProcessed" to framesProcessed,
                "framesDiscarded" to framesDiscarded, "framesClosed" to framesClosed, "staleCallbacks" to staleCallbacks,
                "analyzerErrors" to analyzerErrors,
                "callbackIntervalMeanMs" to callbackIntervalMeanMs(), "callbackIntervalP95Ms" to callbackIntervalP95Ms(),
                "sensorTimestampNs" to sensorTimestampNs?.toString(), "health" to health(),
                "geometry" to measuredGeometry,
            ))
            "dispose" -> { stopCamera(); result.success(mapOf("status" to "OK")) }
            "simulateDiagnosticEvent" -> emitSimulatedEvent(result)
            "simulatePhotoAvailable" -> emitSimulatedPhoto(call, result)
            else -> result.notImplemented()
        }
    }

    private fun initialize(result: MethodChannel.Result) {
        val host = activity
        if (host == null) { result.success(operation("UNAVAILABLE", "initialize", "Activity unavailable")); return }
        if (host.checkSelfPermission(Manifest.permission.CAMERA) == PERMISSION_GRANTED) {
            openProvider(host, result); return
        }
        permissionResult = result
        host.requestPermissions(arrayOf(Manifest.permission.CAMERA), 54120)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray): Boolean {
        if (requestCode != 54120) return false
        val pending = permissionResult ?: return true
        permissionResult = null
        val host = activity
        if (grantResults.firstOrNull() != PERMISSION_GRANTED || host == null) {
            pending.success(operation("UNAVAILABLE", "initialize", "Permesso fotocamera negato")); return true
        }
        openProvider(host, pending)
        return true
    }

    private fun openProvider(host: Activity, result: MethodChannel.Result) {
        val future = ProcessCameraProvider.getInstance(host)
        future.addListener({
            try {
                cameraProvider = future.get()
                result.success(operation("OK", "initialize"))
            } catch (error: Throwable) {
                result.success(operation("ERROR", "initialize", error.message ?: "CameraX indisponibile"))
            }
        }, androidx.core.content.ContextCompat.getMainExecutor(host))
    }

    private fun start(result: MethodChannel.Result) {
        if (acquisitionActive) { result.success(operation("OK", "start")); return }
        val host = activity
        val owner = host as? LifecycleOwner
        val provider = cameraProvider
        val view = previewView
        if (host == null || owner == null || provider == null || view == null) {
            result.success(operation("UNAVAILABLE", "start", "Inizializza il permesso e attendi la PreviewView")); return
        }
        try {
            analyzerExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
            val selector = ResolutionSelector.Builder().setResolutionStrategy(
                ResolutionStrategy(android.util.Size(1280, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
            ).build()
            val rotation = view.display?.rotation ?: android.view.Surface.ROTATION_0
            val preview = Preview.Builder().setTargetRotation(rotation).setResolutionSelector(selector).build().also { it.surfaceProvider = view.surfaceProvider }
            val analysis = ImageAnalysis.Builder().setResolutionSelector(selector)
                .setTargetRotation(rotation)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
            framesReceived = 0; framesProcessed = 0; framesClosed = 0; framesDiscarded = 0; staleCallbacks = 0; analyzerErrors = 0; analysisWidth = 0; analysisHeight = 0
            synchronized(callbackIntervalsNs) { callbackIntervalsNs.clear() }
            lastCallbackAtNs = 0L
            startedAtNs = SystemClock.elapsedRealtimeNanos(); lastFrameNs = 0L
            sessionIdReal = UUID.randomUUID().toString(); acquisitionActive = true
            host.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            val analyzerSessionId = sessionIdReal
            analysis.setAnalyzer(analyzerExecutor!!) { image ->
                if (framesReceived == 0L) android.util.Log.i("GranVolpeCamera", "ImageAnalysis first frame ${image.width}x${image.height}")
                val callbackNowNs = SystemClock.elapsedRealtimeNanos()
                val previousCallbackNs = lastCallbackAtNs
                if (previousCallbackNs > 0L && callbackNowNs > previousCallbackNs) {
                    synchronized(callbackIntervalsNs) {
                        if (callbackIntervalsNs.size >= 256) callbackIntervalsNs.removeFirst()
                        callbackIntervalsNs.addLast(callbackNowNs - previousCallbackNs)
                    }
                }
                lastCallbackAtNs = callbackNowNs
                framesReceived++
                if (!acquisitionActive || sessionIdReal != analyzerSessionId) { framesDiscarded++; staleCallbacks++ }
                else {
                    framesProcessed++
                    analysisWidth = image.width; analysisHeight = image.height
                    sensorTimestampNs = image.imageInfo.timestamp
                    lastFrameNs = SystemClock.elapsedRealtimeNanos()
                }
                try {
                    if (acquisitionActive && sessionIdReal == analyzerSessionId) {
                        measureGeometry(image)
                    }
                    // The analyzer is intentionally empty beyond geometry and telemetry.
                }
                catch (error: Throwable) {
                    android.util.Log.e("GranVolpeCamera", "ImageAnalysis callback failed", error)
                    analyzerErrors++
                    framesDiscarded++
                    emitFailure("ANALYZER_FAILURE", error.message ?: "Errore analyzer CameraX")
                }
                finally { image.close(); framesClosed++ }
            }
            view.post {
                try {
                    val viewPort = view.viewPort ?: throw IllegalStateException("ViewPort PreviewView non ancora disponibile")
                    val group = androidx.camera.core.UseCaseGroup.Builder().setViewPort(viewPort)
                        .addUseCase(preview).addUseCase(analysis).build()
                    provider.unbindAll()
                    provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, group)
                    android.util.Log.i("GranVolpeCamera", "CameraX bound Preview + ImageAnalysis; viewport=${viewPort.aspectRatio} rotation=${viewPort.rotation}")
                    viewPortAspectRatio = viewPort.aspectRatio
                    viewPortRotation = viewPort.rotation
                    val streamObserver = Observer<PreviewView.StreamState> { state ->
                        if (state == PreviewView.StreamState.STREAMING) updatePreviewTransform(view)
                    }
                    previewStreamObserver = streamObserver
                    view.previewStreamState.observe(owner, streamObserver)
                    val layoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                        if (view.previewStreamState.value == PreviewView.StreamState.STREAMING) updatePreviewTransform(view)
                    }
                    previewLayoutListener = layoutListener
                    view.addOnLayoutChangeListener(layoutListener)
                    updatePreviewTransform(view)
                    emitRealState("ACQUIRING", "CameraX Preview + ImageAnalysis attive")
                    result.success(operation("OK", "start"))
                } catch (error: Throwable) {
                    android.util.Log.e("GranVolpeCamera", "CameraX bind failed", error)
                    stopCamera()
                    emitFailure("CAMERA_BIND_FAILED", error.message ?: "Bind CameraX fallito")
                    result.success(operation("ERROR", "start", error.message ?: "Bind CameraX fallito"))
                }
            }
            lifecycleObserver?.let(owner.lifecycle::removeObserver)
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP) stopCamera()
            }
            lifecycleObserver = observer; owner.lifecycle.addObserver(observer)
        } catch (error: Throwable) {
            stopCamera()
            result.success(operation("ERROR", "start", error.message ?: "Avvio CameraX fallito"))
        }
    }

    private fun stopCamera() {
        acquisitionActive = false
        previewStreamObserver?.let { observer -> previewView?.previewStreamState?.removeObserver(observer) }
        previewStreamObserver = null
        previewLayoutListener?.let { listener -> previewView?.removeOnLayoutChangeListener(listener) }
        previewLayoutListener = null
        previewOutputTransform = null
        cameraProvider?.unbindAll()
        analyzerExecutor?.shutdownNow(); analyzerExecutor = null
        activity?.window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        lifecycleObserver?.let { observer -> (activity as? LifecycleOwner)?.lifecycle?.removeObserver(observer) }
        lifecycleObserver = null
        emitRealState("STOPPED", "Acquisizione CameraX ferma")
    }

    private fun fps(): Double = if (startedAtNs == 0L) 0.0 else framesProcessed * 1e9 / (SystemClock.elapsedRealtimeNanos() - startedAtNs).coerceAtLeast(1L)
    private fun health(): String = when { !acquisitionActive -> "STOPPED"; lastFrameNs == 0L -> "WARMING"; SystemClock.elapsedRealtimeNanos() - lastFrameNs > 1_000_000_000L -> "STALLED"; fps() >= 24 -> "GREEN"; fps() >= 15 -> "YELLOW"; else -> "RED" }
    private fun callbackIntervalMeanMs(): Double = synchronized(callbackIntervalsNs) {
        if (callbackIntervalsNs.isEmpty()) 0.0 else callbackIntervalsNs.average() / 1e6
    }
    private fun callbackIntervalP95Ms(): Double = synchronized(callbackIntervalsNs) {
        if (callbackIntervalsNs.isEmpty()) 0.0 else callbackIntervalsNs.sorted().let { it[((it.size - 1) * .95).toInt()] / 1e6 }
    }
    private fun operation(status: String, name: String, message: String? = null) = mapOf("status" to status, "operation" to name, "message" to message)
    private fun emitRealState(state: String, detail: String) {
        sink?.success(mapOf("schemaVersion" to 2, "type" to "stateChanged", "origin" to "LIVE", "state" to state, "detail" to detail))
    }
    private fun emitFailure(code: String, message: String) {
        sink?.success(mapOf("schemaVersion" to 2, "type" to "failure", "origin" to "LIVE", "code" to code, "message" to message, "recoverable" to true))
    }
    private fun updatePreviewTransform(view: PreviewView) {
        previewWidthPx = view.width
        previewHeightPx = view.height
        previewOutputTransform = view.outputTransform
    }
    private fun measureGeometry(image: androidx.camera.core.ImageProxy) {
        val previewOutput = previewOutputTransform ?: return
        val imageOutput = imageTransformFactory.getOutputTransform(image)
        val previewToImage = android.graphics.Matrix()
        CoordinateTransform(previewOutput, imageOutput).transform(previewToImage)
        val previewMatrix = FloatArray(9).also(previewOutput.matrix::getValues)
        val imageMatrix = FloatArray(9).also(imageOutput.matrix::getValues)
        val previewToImageValues = FloatArray(9).also(previewToImage::getValues)
        val crop = image.cropRect
        measuredGeometry = mapOf(
            "contract" to "NORMALIZED_PREVIEW_TO_IMAGE_V3_CAMERA_X_MEASURED",
            "previewViewWidthPx" to previewWidthPx,
            "previewViewHeightPx" to previewHeightPx,
            "imageWidthPx" to image.width,
            "imageHeightPx" to image.height,
            "cropRectBufferPx" to listOf(crop.left, crop.top, crop.right, crop.bottom),
            "rotationDegrees" to image.imageInfo.rotationDegrees,
            "imageFactoryUsesCropRect" to imageTransformFactory.isUsingCropRect,
            "imageFactoryUsesRotationDegrees" to imageTransformFactory.isUsingRotationDegrees,
            "viewPortAspectRatio" to viewPortAspectRatio?.let { ratio ->
                ratio.numerator.toDouble() / ratio.denominator.toDouble()
            },
            "viewPortRotation" to viewPortRotation,
            "previewOutputTransformMatrix" to previewMatrix.toList(),
            "imageOutputTransformMatrix" to imageMatrix.toList(),
            "previewToImageTransformMatrix" to previewToImageValues.toList(),
            "sensorTimestampNs" to image.imageInfo.timestamp.toString(),
        )
    }

    private inner class PreviewFactory : PlatformViewFactory(StandardMessageCodec.INSTANCE) {
        override fun create(context: Context, viewId: Int, args: Any?): PlatformView = object : PlatformView {
            private val container = FrameLayout(context)
            init {
                val preview = PreviewView(context).apply { scaleType = PreviewView.ScaleType.FILL_CENTER; implementationMode = PreviewView.ImplementationMode.COMPATIBLE }
                container.addView(preview, FrameLayout.LayoutParams(-1, -1))
                previewView = preview
            }
            override fun getView(): View = container
            override fun dispose() { stopCamera(); previewView = null }
        }
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) { activity = binding.activity; binding.addRequestPermissionsResultListener(this) }
    override fun onDetachedFromActivityForConfigChanges() { stopCamera(); activity = null }
    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) { onAttachedToActivity(binding) }
    override fun onDetachedFromActivity() { stopCamera(); activity = null }

    private fun emitSimulatedEvent(result: MethodChannel.Result) {
        if (!isDebugBuild()) {
            result.error("SIMULATION_DISABLED", "Diagnostic event simulation is debug-only.", null)
            return
        }
        if (sink == null) {
            result.error("EVENT_STREAM_NOT_LISTENING", "Subscribe to camera events before simulating.", null)
            return
        }
        val activeSession = sessionId ?: UUID.randomUUID().toString().also { sessionId = it; sequence = 0 }
        sequence += 1
        val now = SystemClock.elapsedRealtimeNanos()
        val identity = StableCameraEventId(activeSession, sequence)
        val event = CrossingEventV2(
            eventId = identity.value,
            sessionId = activeSession,
            deviceId = "android-local",
            sequenceNumber = sequence,
            sourceTimestamp = CameraTimestamp(now, NativeTimestampDomain.ANDROID_ELAPSED_REALTIME),
            confirmationElapsedRealtimeNs = now,
            estimatedUtcEpochMs = null,
            timestampUncertaintyNs = null,
            detector = "SIMULATED / EfficientDet-Lite0 INT8",
            tracking = "SIMULATED / H",
            trackIdTemporary = sequence,
            confidence = .95,
            crossingPoint = NormalizedCrossingPoint(.5f, .72f),
            positionAlongSegment = .5,
            geometricDirection = NativeCrossingDirection.TOP_TO_BOTTOM,
            predominantImageDirection = NativeCrossingDirection.TOP_TO_BOTTOM,
            classification = NativeCrossingClassification.UNCERTAIN,
            uncertaintyReason = "SIMULATED_DIAGNOSTIC_EVENT; no camera capture or race timing",
            photoAvailability = NativePhotoAvailability.NOT_IMPLEMENTED,
            photoReferences = emptyList(),
            engineVersion = "bridge-0.1.0",
            origin = NativeEventOrigin.SIMULATED,
        )
        emittedEvents += event.eventId
        sink?.success(event.toWireMap())
        result.success(mapOf("status" to "OK", "eventId" to event.eventId))
    }

    private fun emitSimulatedPhoto(call: MethodCall, result: MethodChannel.Result) {
        if (!isDebugBuild()) {
            result.error("SIMULATION_DISABLED", "Diagnostic event simulation is debug-only.", null)
            return
        }
        val eventId = call.argument<String>("eventId")
        if (eventId == null || eventId !in emittedEvents) {
            result.error("UNKNOWN_EVENT", "A simulated photo update needs a prior diagnostic event ID.", null)
            return
        }
        val photoId = "sim-photo-$eventId"
        sink?.success(mapOf(
            "schemaVersion" to 2,
            "type" to "photoAvailable",
            "eventId" to eventId,
            "origin" to NativeEventOrigin.SIMULATED.name,
            "photo" to mapOf(
                "photoId" to photoId,
                "eventId" to eventId,
                "frameId" to "0",
                "sensorTimestampNs" to "0",
                "requestedOffsetMs" to 0,
                "localReference" to "simulated://$photoId",
                "mimeType" to "image/jpeg",
                "simulated" to true,
            ),
        ))
        result.success(mapOf("status" to "OK", "eventId" to eventId, "simulated" to true))
    }

    private fun CrossingEventV2.toWireMap(): Map<String, Any?> = mapOf(
        "schemaVersion" to schemaVersion,
        "type" to "crossingDetected",
        "eventId" to eventId,
        "sessionId" to sessionId,
        "deviceId" to deviceId,
        "sequenceNumber" to sequenceNumber.toString(),
        "sourceTimestampNs" to sourceTimestamp.toWireValue(),
        "clockDomain" to sourceTimestamp.domain.name,
        "confirmationElapsedRealtimeNs" to confirmationElapsedRealtimeNs?.toString(),
        "estimatedUtcEpochMs" to estimatedUtcEpochMs?.toString(),
        "timestampUncertaintyNs" to timestampUncertaintyNs?.toString(),
        "detector" to detector,
        "tracking" to tracking,
        "trackIdTemporary" to trackIdTemporary?.toString(),
        "confidence" to confidence,
        "crossingPoint" to mapOf("x" to crossingPoint.x.toDouble(), "y" to crossingPoint.y.toDouble()),
        "positionAlongSegment" to positionAlongSegment,
        "geometricDirection" to geometricDirection.name,
        "predominantImageDirection" to predominantImageDirection.name,
        "classification" to classification.name,
        "uncertaintyReason" to uncertaintyReason,
        "photoAvailability" to photoAvailability.name,
        "photoReferences" to photoReferences,
        "engineVersion" to engineVersion,
        "origin" to origin.name,
    )

    private fun notImplemented(result: MethodChannel.Result, operation: String) =
        result.success(mapOf(
            "status" to "NOT_IMPLEMENTED",
            "operation" to operation,
            "message" to "The CameraX engine is not connected; no capture was started.",
        ))

    private fun sdkSupported() = Build.VERSION.SDK_INT >= 23
    private fun hasCamera() = context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
    private fun isDebugBuild() = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
}
