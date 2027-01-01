package com.granvolpe.camera

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.view.View
import android.widget.FrameLayout
import android.os.Build
import android.os.SystemClock
import android.util.Range
import androidx.camera.core.CameraSelector
import androidx.camera.core.AspectRatio
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.core.resolutionselector.AspectRatioStrategy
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
import org.json.JSONObject

private class FixedSampleWindow(private val capacity: Int = 16_384) {
    private val values = LongArray(capacity)
    private var size = 0
    private var cursor = 0
    private var total = 0L

    @Synchronized fun reset() { size = 0; cursor = 0; total = 0L }

    @Synchronized fun add(value: Long) {
        if (value < 0L) return
        values[cursor] = value
        cursor = (cursor + 1) % capacity
        if (size < capacity) size++
        total++
    }

    @Synchronized fun summaryMs(): Map<String, Any> {
        if (size == 0) return mapOf("count" to total, "sampleCount" to 0, "meanMs" to 0.0,
            "p50Ms" to 0.0, "p95Ms" to 0.0, "p99Ms" to 0.0, "minMs" to 0.0, "maxMs" to 0.0)
        val sorted = values.copyOf(size)
        sorted.sort()
        val mean = sorted.fold(0.0) { sum, value -> sum + value.toDouble() } / size / 1e6
        fun percentile(p: Double) = sorted[((size - 1) * p).toInt()].toDouble() / 1e6
        return mapOf("count" to total, "sampleCount" to size, "windowed" to (total > size),
            "meanMs" to mean, "p50Ms" to percentile(.50), "p95Ms" to percentile(.95),
            "p99Ms" to percentile(.99), "minMs" to sorted.first().toDouble() / 1e6,
            "maxMs" to sorted.last().toDouble() / 1e6)
    }
}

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
    private var firstCallbackAtNs = 0L
    private var lastCallbackAtNs = 0L
    private var lastFrameNs = 0L
    private var framesReceived = 0L
    private var framesProcessed = 0L
    private var framesClosed = 0L
    private var framesDiscarded = 0L
    private var analyzerErrors = 0L
    private var staleCallbacks = 0L
    private var sensorTimestampNs: Long? = null
    private var analyzerFirstTimestampNs: Long? = null
    private var analyzerLastTimestampNs: Long? = null
    @Volatile private var captureResultCount = 0L
    @Volatile private var captureFirstTimestampNs: Long? = null
    @Volatile private var captureLastTimestampNs: Long? = null
    @Volatile private var selectedAeRange = "not observed"
    @Volatile private var exposureTimeNs: Long? = null
    private var requestedFps = 30
    private var lockAeTargetFps = false
    private var geometryEveryFrame = true
    private var usePerformancePreview = false
    private var selectedCameraId = "not observed"
    private var supportedAeRanges = "not observed"
    private var appliedAeRange = "AUTO"
    private var stoppedAtNs = 0L
    private var geometryProcessed = 0L
    private var geometrySkipped = 0L
    private val captureLock = Any()
    private val sensorIntervals = FixedSampleWindow()
    private val callbackIntervals = FixedSampleWindow()
    private val analyzerDurations = FixedSampleWindow()
    private val geometryDurations = FixedSampleWindow()
    private val proxyHoldDurations = FixedSampleWindow()
    private val proxyCloseDurations = FixedSampleWindow()
    private var analysisWidth = 0
    private var analysisHeight = 0
    private var measuredGeometry: Map<String, Any?> = emptyMap()
    @Volatile private var previewOutputTransform: OutputTransform? = null
    @Volatile private var previewWidthPx = 0
    @Volatile private var previewHeightPx = 0
    @Volatile private var viewPortAspectRatio: android.util.Rational? = null
    @Volatile private var viewPortRotation: Int? = null
    @Volatile private var previewTransformGeneration = 0L
    private var geometryTransformGeneration = -1L
    private var lastGeometryWidth = 0
    private var lastGeometryHeight = 0
    private var lastGeometryRotation = -1
    private var lastGeometryCrop: android.graphics.Rect? = null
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
            "configure" -> {
                val args = call.arguments as? Map<*, *> ?: emptyMap<Any, Any>()
                requestedFps = (args["requestedFps"] as? Number)?.toInt()?.coerceIn(1, 120) ?: 30
                lockAeTargetFps = args["lockAeTargetFps"] == true
                geometryEveryFrame = args["geometryEveryFrame"] != false
                usePerformancePreview = args["usePerformancePreview"] == true
                result.success(mapOf("status" to "OK", "operation" to "configure"))
            }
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
                "callbackIntervalMeanMs" to callbackIntervals.summaryMs()["meanMs"],
                "callbackIntervalP95Ms" to callbackIntervals.summaryMs()["p95Ms"],
                "sensorTimestampNs" to sensorTimestampNs?.toString(), "health" to health(),
                "performance" to performanceSnapshot(),
                "sessionDurationMs" to sessionDurationNs() / 1e6,
                "sensorTimestampFirstNs" to analyzerFirstTimestampNs?.toString(),
                "sensorTimestampLastNs" to analyzerLastTimestampNs?.toString(),
                "sensorThroughputFps" to sensorThroughputFps(),
                "captureResultCount" to captureResultCount,
                "captureSensorTimestampFirstNs" to captureFirstTimestampNs?.toString(),
                "captureSensorTimestampLastNs" to captureLastTimestampNs?.toString(),
                "captureResultThroughputFps" to captureResultThroughputFps(),
                "sensorIntervalStats" to sensorIntervals.summaryMs(),
                "callbackIntervalStats" to callbackIntervals.summaryMs(),
                "analyzerDurationStats" to analyzerDurations.summaryMs(),
                "geometryDurationStats" to geometryDurations.summaryMs(),
                "proxyHoldStats" to proxyHoldDurations.summaryMs(),
                "proxyCloseStats" to proxyCloseDurations.summaryMs(),
                "geometryProcessed" to geometryProcessed,
                "geometrySkipped" to geometrySkipped,
                "cameraId" to selectedCameraId,
                "requestedFps" to requestedFps,
                "supportedAeRanges" to supportedAeRanges,
                "appliedAeRange" to appliedAeRange,
                "observedAeRange" to selectedAeRange,
                "exposureTimeNs" to exposureTimeNs?.toString(),
                "previewImplementation" to if (usePerformancePreview) "PERFORMANCE" else "COMPATIBLE",
                "geometryEveryFrame" to geometryEveryFrame,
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
            val selector = ResolutionSelector.Builder()
                .setAspectRatioStrategy(
                    AspectRatioStrategy(AspectRatio.RATIO_16_9, AspectRatioStrategy.FALLBACK_RULE_AUTO)
                )
                .setResolutionStrategy(
                    ResolutionStrategy(android.util.Size(1280, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                )
                .build()
            val rotation = view.display?.rotation ?: android.view.Surface.ROTATION_0
            view.implementationMode = if (usePerformancePreview) PreviewView.ImplementationMode.PERFORMANCE else PreviewView.ImplementationMode.COMPATIBLE
            val cameraInfo = Camera2CameraInfo.from(provider.getCameraInfo(CameraSelector.DEFAULT_BACK_CAMERA))
            selectedCameraId = cameraInfo.cameraId
            val availableRanges = cameraInfo.getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                ?: emptyArray()
            supportedAeRanges = availableRanges.joinToString { "[${it.lower},${it.upper}]" }
            val exactRequestedRange = if (lockAeTargetFps) {
                availableRanges.firstOrNull { it.lower == requestedFps && it.upper == requestedFps }
            } else null
            appliedAeRange = exactRequestedRange?.let { "[${it.lower},${it.upper}]" } ?: "AUTO"
            val previewBuilder = Preview.Builder().setTargetRotation(rotation).setResolutionSelector(selector)
            val analysisBuilder = ImageAnalysis.Builder().setResolutionSelector(selector)
                .setTargetRotation(rotation)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            exactRequestedRange?.let { range ->
                Camera2Interop.Extender(previewBuilder).setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
                Camera2Interop.Extender(analysisBuilder).setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
            }
            Camera2Interop.Extender(previewBuilder).setSessionCaptureCallback(object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                    val sensorNs = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                    synchronized(captureLock) {
                        if (captureResultCount == 0L) captureFirstTimestampNs = sensorNs
                        captureLastTimestampNs?.let { previous ->
                            if (sensorNs > previous) sensorIntervals.add(sensorNs - previous)
                        }
                        captureLastTimestampNs = sensorNs
                        captureResultCount++
                        result.get(CaptureResult.CONTROL_AE_TARGET_FPS_RANGE)?.let { selectedAeRange = "[${it.lower},${it.upper}]" }
                        exposureTimeNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                    }
                }
            })
            val preview = previewBuilder.build().also { it.surfaceProvider = view.surfaceProvider }
            val analysis = analysisBuilder.build()
            framesReceived = 0; framesProcessed = 0; framesClosed = 0; framesDiscarded = 0; staleCallbacks = 0; analyzerErrors = 0; analysisWidth = 0; analysisHeight = 0
            captureResultCount = 0L; captureFirstTimestampNs = null; captureLastTimestampNs = null; selectedAeRange = "not observed"; exposureTimeNs = null
            sensorIntervals.reset(); callbackIntervals.reset(); analyzerDurations.reset(); geometryDurations.reset(); proxyHoldDurations.reset(); proxyCloseDurations.reset()
            stoppedAtNs = 0L; geometryProcessed = 0L; geometrySkipped = 0L; analyzerFirstTimestampNs = null; analyzerLastTimestampNs = null
            lastGeometryWidth = 0; lastGeometryHeight = 0; lastGeometryRotation = -1; lastGeometryCrop = null; geometryTransformGeneration = -1L
            lastCallbackAtNs = 0L
            firstCallbackAtNs = 0L
            startedAtNs = SystemClock.elapsedRealtimeNanos(); lastFrameNs = 0L
            sessionIdReal = UUID.randomUUID().toString(); acquisitionActive = true
            host.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            val analyzerSessionId = sessionIdReal
            analysis.setAnalyzer(analyzerExecutor!!) { image ->
                if (framesReceived == 0L) android.util.Log.i("GranVolpeCamera", "ImageAnalysis first frame ${image.width}x${image.height}")
                val callbackNowNs = SystemClock.elapsedRealtimeNanos()
                val previousCallbackNs = lastCallbackAtNs
                if (previousCallbackNs > 0L && callbackNowNs > previousCallbackNs) {
                    callbackIntervals.add(callbackNowNs - previousCallbackNs)
                }
                if (firstCallbackAtNs == 0L) firstCallbackAtNs = callbackNowNs
                lastCallbackAtNs = callbackNowNs
                framesReceived++
                if (!acquisitionActive || sessionIdReal != analyzerSessionId) { framesDiscarded++; staleCallbacks++ }
                else {
                    framesProcessed++
                    analysisWidth = image.width; analysisHeight = image.height
                    sensorTimestampNs = image.imageInfo.timestamp
                    if (analyzerFirstTimestampNs == null) analyzerFirstTimestampNs = image.imageInfo.timestamp
                    analyzerLastTimestampNs = image.imageInfo.timestamp
                    lastFrameNs = SystemClock.elapsedRealtimeNanos()
                }
                try {
                    if (acquisitionActive && sessionIdReal == analyzerSessionId) {
                        measureGeometry(image)?.let(geometryDurations::add)
                    }
                    // The analyzer is intentionally empty beyond geometry and telemetry.
                }
                catch (error: Throwable) {
                    android.util.Log.e("GranVolpeCamera", "ImageAnalysis callback failed", error)
                    analyzerErrors++
                    framesDiscarded++
                    emitFailure("ANALYZER_FAILURE", error.message ?: "Errore analyzer CameraX")
                }
                finally {
                    val closeStartedNs = SystemClock.elapsedRealtimeNanos()
                    try { image.close() }
                    finally {
                        val closedAtNs = SystemClock.elapsedRealtimeNanos()
                        proxyCloseDurations.add(closedAtNs - closeStartedNs)
                        proxyHoldDurations.add(closedAtNs - callbackNowNs)
                        analyzerDurations.add(closedAtNs - callbackNowNs)
                        framesClosed++
                    }
                }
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
        val wasActive = acquisitionActive
        if (wasActive) stoppedAtNs = SystemClock.elapsedRealtimeNanos()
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
        if (wasActive) {
            android.util.Log.i("GranVolpePerf", "SESSION_JSON ${JSONObject(performanceSnapshot()).toString()}")
        }
        emitRealState("STOPPED", "Acquisizione CameraX ferma")
    }

    private fun sessionDurationNs(): Long = if (startedAtNs == 0L) 0L else
        ((if (stoppedAtNs > 0L) stoppedAtNs else SystemClock.elapsedRealtimeNanos()) - startedAtNs).coerceAtLeast(0L)
    private fun callbackThroughputFps(): Double = if (framesProcessed < 2 || lastCallbackAtNs <= firstCallbackAtNs) 0.0
        else (framesProcessed - 1) * 1e9 / (lastCallbackAtNs - firstCallbackAtNs)
    private fun sensorThroughputFps(): Double = if (analyzerFirstTimestampNs == null || analyzerLastTimestampNs == null ||
        analyzerLastTimestampNs!! <= analyzerFirstTimestampNs!!) 0.0
        else (framesProcessed - 1).coerceAtLeast(0) * 1e9 / (analyzerLastTimestampNs!! - analyzerFirstTimestampNs!!)
    private fun captureResultThroughputFps(): Double = if (captureResultCount < 2 || captureFirstTimestampNs == null ||
        captureLastTimestampNs == null || captureLastTimestampNs!! <= captureFirstTimestampNs!!) 0.0
        else (captureResultCount - 1) * 1e9 / (captureLastTimestampNs!! - captureFirstTimestampNs!!)
    private fun fps(): Double = callbackThroughputFps()
    private fun health(): String = when { !acquisitionActive -> "STOPPED"; lastFrameNs == 0L -> "WARMING"; SystemClock.elapsedRealtimeNanos() - lastFrameNs > 1_000_000_000L -> "STALLED"; fps() >= 24 -> "GREEN"; fps() >= 15 -> "YELLOW"; else -> "RED" }
    private fun performanceSnapshot(): Map<String, Any?> = mapOf(
        "schemaVersion" to 1,
        "sessionId" to sessionIdReal,
        "startElapsedRealtimeNs" to startedAtNs,
        "stopElapsedRealtimeNs" to stoppedAtNs,
        "effectiveDurationMs" to sessionDurationNs() / 1e6,
        "cameraId" to selectedCameraId,
        "requestedResolution" to "1280x720",
        "effectiveAnalysisResolution" to "${analysisWidth}x${analysisHeight}",
        "previewImplementation" to if (usePerformancePreview) "PERFORMANCE" else "COMPATIBLE",
        "backpressure" to "KEEP_ONLY_LATEST",
        "requestedFps" to requestedFps,
        "lockAeTargetFps" to lockAeTargetFps,
        "supportedAeRanges" to supportedAeRanges,
        "appliedAeRange" to appliedAeRange,
        "observedAeRange" to selectedAeRange,
        "exposureTimeNs" to exposureTimeNs,
        "captureResults" to captureResultCount,
        "captureSensorFirstNs" to captureFirstTimestampNs,
        "captureSensorLastNs" to captureLastTimestampNs,
        "captureSensorThroughputFps" to captureResultThroughputFps(),
        "analyzerReceived" to framesReceived,
        "analyzerProcessed" to framesProcessed,
        "analyzerDiscarded" to framesDiscarded,
        "imageProxyClosed" to framesClosed,
        "analyzerErrors" to analyzerErrors,
        "staleCallbacks" to staleCallbacks,
        "sensorFirstNs" to analyzerFirstTimestampNs,
        "sensorLastNs" to analyzerLastTimestampNs,
        "sensorThroughputFps" to sensorThroughputFps(),
        "callbackThroughputFps" to callbackThroughputFps(),
        "sensorIntervals" to sensorIntervals.summaryMs(),
        "callbackIntervals" to callbackIntervals.summaryMs(),
        "analyzerDuration" to analyzerDurations.summaryMs(),
        "geometryDuration" to geometryDurations.summaryMs(),
        "proxyHold" to proxyHoldDurations.summaryMs(),
        "proxyClose" to proxyCloseDurations.summaryMs(),
        "geometryProcessed" to geometryProcessed,
        "geometrySkipped" to geometrySkipped,
        "geometryEveryFrame" to geometryEveryFrame,
    )

    private fun operation(status: String, name: String, message: String? = null) = mapOf("status" to status, "operation" to name, "message" to message)
    private fun emitRealState(state: String, detail: String) {
        sink?.success(mapOf("schemaVersion" to 2, "type" to "stateChanged", "origin" to "LIVE", "state" to state, "detail" to detail))
    }
    private fun emitFailure(code: String, message: String) {
        sink?.success(mapOf("schemaVersion" to 2, "type" to "failure", "origin" to "LIVE", "code" to code, "message" to message, "recoverable" to true))
    }
    private fun updatePreviewTransform(view: PreviewView) {
        val nextTransform = view.outputTransform
        val previous = previewOutputTransform
        val matrixChanged = if (previous == null || nextTransform == null) previous !== nextTransform else {
            val before = FloatArray(9).also(previous.matrix::getValues)
            val after = FloatArray(9).also(nextTransform.matrix::getValues)
            !before.contentEquals(after)
        }
        if (previewWidthPx != view.width || previewHeightPx != view.height || matrixChanged) {
            previewTransformGeneration++
        }
        previewWidthPx = view.width
        previewHeightPx = view.height
        previewOutputTransform = nextTransform
    }
    private fun measureGeometry(image: androidx.camera.core.ImageProxy): Long? {
        val crop = image.cropRect
        val rotation = image.imageInfo.rotationDegrees
        if (!geometryEveryFrame && measuredGeometry.isNotEmpty() &&
            geometryTransformGeneration == previewTransformGeneration && lastGeometryWidth == image.width &&
            lastGeometryHeight == image.height && lastGeometryRotation == rotation && lastGeometryCrop == crop) {
            geometrySkipped++
            return null
        }
        val started = SystemClock.elapsedRealtimeNanos()
        val previewOutput = previewOutputTransform ?: return null
        val imageOutput = imageTransformFactory.getOutputTransform(image)
        val previewToImage = android.graphics.Matrix()
        CoordinateTransform(previewOutput, imageOutput).transform(previewToImage)
        val previewMatrix = FloatArray(9).also(previewOutput.matrix::getValues)
        val imageMatrix = FloatArray(9).also(imageOutput.matrix::getValues)
        val previewToImageValues = FloatArray(9).also(previewToImage::getValues)
        measuredGeometry = mapOf(
            "contract" to "NORMALIZED_PREVIEW_TO_IMAGE_V3_CAMERA_X_MEASURED",
            "previewViewWidthPx" to previewWidthPx,
            "previewViewHeightPx" to previewHeightPx,
            "imageWidthPx" to image.width,
            "imageHeightPx" to image.height,
            "cropRectBufferPx" to listOf(crop.left, crop.top, crop.right, crop.bottom),
            "rotationDegrees" to rotation,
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
        lastGeometryWidth = image.width
        lastGeometryHeight = image.height
        lastGeometryRotation = rotation
        lastGeometryCrop = android.graphics.Rect(crop)
        geometryTransformGeneration = previewTransformGeneration
        geometryProcessed++
        return (SystemClock.elapsedRealtimeNanos() - started).coerceAtLeast(0L)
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
