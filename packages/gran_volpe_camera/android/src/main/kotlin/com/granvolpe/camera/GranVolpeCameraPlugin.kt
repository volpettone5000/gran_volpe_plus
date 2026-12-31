package com.granvolpe.camera

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import io.flutter.embedding.engine.plugins.FlutterPlugin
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
    EventChannel.StreamHandler {
    private lateinit var context: android.content.Context
    private lateinit var methods: MethodChannel
    private lateinit var events: EventChannel
    private var sink: EventChannel.EventSink? = null
    private var sessionId: String? = null
    private var sequence = 0L
    private val emittedEvents = mutableSetOf<String>()

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        context = binding.applicationContext
        methods = MethodChannel(binding.binaryMessenger, "com.granvolpe.camera/methods")
        events = EventChannel(binding.binaryMessenger, "com.granvolpe.camera/events")
        methods.setMethodCallHandler(this)
        events.setStreamHandler(this)
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        methods.setMethodCallHandler(null)
        events.setStreamHandler(null)
        sink = null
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
                "minimumCameraApi" to 28,
                "cameraFeaturePresent" to hasCamera(),
                "platformSupported" to (sdkSupported() && hasCamera()),
                "engineImplementation" to "BRIDGE_ONLY",
                "preview" to "NOT_IMPLEMENTED",
                "liveDetection" to "NOT_IMPLEMENTED",
                "photoCapture" to "NOT_IMPLEMENTED",
            ))
            "getEngineInfo" -> result.success(mapOf(
                "name" to "Gran Volpe Camera bridge",
                "referenceEngineVersion" to "2.7-spike / code 29",
                "implementationStatus" to "BRIDGE_ONLY",
                "detectorsDeclared" to listOf("SSD MobileNet V1", "EfficientDet-Lite0 INT8"),
                "trackersDeclared" to listOf("STANDARD", "H"),
                "timestampDomain" to "UNKNOWN until a real CameraX session reports it",
            ))
            "initialize", "configure", "start", "stop", "getPhotoReferences" ->
                notImplemented(result, call.method)
            "getStatus" -> result.success(mapOf(
                "status" to "NOT_IMPLEMENTED",
                "state" to NativeCameraState.UNINITIALIZED.name,
                "detail" to "CameraX service is not connected to this bridge yet.",
            ))
            "dispose" -> result.success(mapOf("status" to "OK"))
            "simulateDiagnosticEvent" -> emitSimulatedEvent(result)
            "simulatePhotoAvailable" -> emitSimulatedPhoto(call, result)
            else -> result.notImplemented()
        }
    }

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

    private fun sdkSupported() = Build.VERSION.SDK_INT >= 28
    private fun hasCamera() = context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
    private fun isDebugBuild() = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
}
