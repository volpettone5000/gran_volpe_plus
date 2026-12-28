package it.granvolpe.nativecameraspike

import android.content.Context
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

/** TensorFlow Detection Model Zoo SSD MobileNet V1 COCO TFLite adapter. */
class AiPersonDetector(context: Context, private val onResult: (AiFrameResult) -> Unit = {},
                       private val onError: (String) -> Unit = {},
                       private val finishLine: () -> FinishLine = { FinishGeometryPresets.FRONT_LINE }) : DetectionEngine, AutoCloseable {
    companion object {
        const val INPUT = 300
        const val MODEL_ASSET = "ssd_mobilenet_v1.tflite"
        // The TFLite class tensor uses a zero-based contiguous model index. COCO's
        // external category_id remains one-based; these values are not interchangeable.
        const val PERSON_OUTPUT_CLASS_INDEX = 0
        const val PERSON_COCO_CATEGORY_ID = 1
    }
    private val interpreter: Interpreter
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "granvolpe-ai-cpu") }
    private val busy = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val submitted = AtomicLong(); private val completed = AtomicLong(); private val skippedBusy = AtomicLong()
    private val skippedRate = AtomicLong()
    private val diagnosticLogCount=java.util.concurrent.atomic.AtomicInteger()
    private val inferenceEpoch=AiInferenceSessionGate()
    private val latencySamples = ArrayDeque<Double>()
    private val preprocessSamples = ArrayDeque<Double>()
    private val postprocessSamples = ArrayDeque<Double>()
    private val trackingSamples = ArrayDeque<Double>()
    private val modelSamples = ArrayDeque<Double>()
    private val trackingCore = AiPersonTrackingCore()
    var trackingConfig: AiTrackingConfig
        get() = trackingCore.config
        set(value) { trackingCore.config = value }
    @Volatile private var synchronousFrame: AiFrameResult? = null
    @Volatile var inferenceHz: Int = 8
    @Volatile var lastError: String? = null
        private set
    @Volatile var lastInferenceMs: Double = 0.0
        private set

    init {
        val afd = context.assets.openFd(MODEL_ASSET)
        interpreter = try {
            FileInputStream(afd.fileDescriptor).channel.use { channel ->
                val mapped = channel.map(FileChannel.MapMode.READ_ONLY, afd.startOffset, afd.declaredLength)
                Interpreter(mapped, Interpreter.Options().setNumThreads(2))
            }
        } finally { afd.close() }
        require(interpreter.getInputTensor(0).shape().contentEquals(intArrayOf(1, INPUT, INPUT, 3))) { "Shape input modello inattesa" }
        require(interpreter.getInputTensor(0).dataType().toString().contains("UINT8")) { "Il modello atteso richiede input uint8" }
        val outputs=(0 until interpreter.outputTensorCount).joinToString(";") { i ->
            val tensor=interpreter.getOutputTensor(i); "${tensor.name()} shape=${tensor.shape().contentToString()} type=${tensor.dataType()}"
        }
        android.util.Log.i("GranVolpeAI","MODEL_READY asset=$MODEL_ASSET bytes=${afdLength(context)} backend=CPU threads=2 input=${interpreter.getInputTensor(0).shape().contentToString()} type=${interpreter.getInputTensor(0).dataType()} inputQuantScale=${interpreter.getInputTensor(0).quantizationParams().scale} inputZeroPoint=${interpreter.getInputTensor(0).quantizationParams().zeroPoint} outputs=[$outputs] personOutputClassIndex=$PERSON_OUTPUT_CLASS_INDEX personCocoCategoryId=$PERSON_COCO_CATEGORY_ID confidenceCreate=${trackingCore.config.createConfidence} confidenceMaintain=${trackingCore.config.maintainConfidence} confidenceCandidateFloor=${trackingCore.config.candidateConfidence}")
    }

    /** Takes an owned NV21 copy. ImageProxy is already closed when inference starts. */
    fun submitNv21(bytes: ByteArray, width: Int, height: Int, timestampNs: Long, frameId: Long,
                   mapper: AffineCoordinateTransform, previewWidth: Int, previewHeight: Int) {
        val epoch=inferenceEpoch.token()
        if (!reserveInferenceSlot()) return
        enqueue(bytes, width, height, timestampNs, frameId, mapper, previewWidth, previewHeight,epoch)
    }
    fun submitPlanes(y: ByteBuffer, yRow: Int, yPixel: Int, u: ByteBuffer, uRow: Int, uPixel: Int,
                     v: ByteBuffer, vRow: Int, vPixel: Int, width: Int, height: Int,
                     timestampNs: Long, frameId: Long, mapper: AffineCoordinateTransform,
                     previewWidth: Int, previewHeight: Int) {
        val epoch=inferenceEpoch.token()
        if (!reserveInferenceSlot()) return
        val owned = ByteArray(width * height * 3 / 2)
        YuvCompact.copyInto(y, yRow, yPixel, u, uRow, uPixel, v, vRow, vPixel, width, height, false, owned)
        enqueue(owned, width, height, timestampNs, frameId, mapper, previewWidth, previewHeight,epoch)
    }
    private fun reserveInferenceSlot(): Boolean {
        if (closed.get()) return false
        val now = android.os.SystemClock.elapsedRealtimeNanos()
        val interval = 1_000_000_000L / inferenceHz.coerceIn(1, 15)
        if (now - lastAcceptedNs < interval) { skippedRate.incrementAndGet(); return false }
        lastAcceptedNs = now
        if (!busy.compareAndSet(false, true)) { skippedBusy.incrementAndGet(); return false }
        submitted.incrementAndGet()
        return true
    }
    private fun enqueue(bytes: ByteArray, width: Int, height: Int, timestampNs: Long, frameId: Long,
                        mapper: AffineCoordinateTransform, previewWidth: Int, previewHeight: Int,epoch:Long) {
        worker.execute {
            try {
                val start = android.os.SystemClock.elapsedRealtimeNanos()
                val result = infer(bytes, width, height, timestampNs, frameId, mapper, previewWidth, previewHeight,epoch)
                lastInferenceMs = (android.os.SystemClock.elapsedRealtimeNanos() - start) / 1e6
                synchronized(latencySamples) { latencySamples.addLast(lastInferenceMs); while(latencySamples.size>512) latencySamples.removeFirst() }
                completed.incrementAndGet(); lastError = null
                android.util.Log.i("GranVolpeAI","INFER_DONE frame=$frameId sensorNs=$timestampNs inferenceMs=${"%.2f".format(lastInferenceMs)} rawDetections=${result.rawDetectionCount} candidates=${result.candidateCount} confirmed=${result.confirmedTrackCount} detections=${result.people.size} crossings=${result.crossings.size} duplicateSuppressed=${result.suppressedDuplicateCount} preprocessMs=${result.preprocessMs} modelMs=${result.modelInferenceMs} postprocessMs=${result.postprocessMs} trackingMs=${result.trackingMs}")
                val detail=result.people.joinToString(prefix="[",postfix="]") { p ->
                    "track=${p.trackId},class=${p.classId},confidence=${"%.5f".format(p.confidence)},box=${p.bounds},predicted=${p.predicted}"
                }
                android.util.Log.i("GranVolpeAI","DETECTION_RESULT frame=$frameId timestampNs=$timestampNs simultaneousPeople=${result.confirmedTrackCount} detections=$detail")
                if(diagnosticLogCount.getAndIncrement()<80) {
                    val raw=result.diagnostics.joinToString(prefix="[",postfix="]") { d -> "class=${d.detection.classId},confidence=${d.detection.confidence},box=${d.detection.bounds},disposition=${d.disposition},reason=${d.reason}" }
                    val best=result.diagnostics.maxByOrNull { it.detection.confidence }
                    android.util.Log.i("GranVolpeAIDiag","RAW frame=$frameId numDetections=${result.rawDetectionCount} classIndices=${result.diagnostics.map { it.detection.classId-1 }} confidences=${result.diagnostics.map { it.detection.confidence }} boxes=${result.diagnostics.map { it.detection.bounds }} best=${best?.detection} exclusions=${result.diagnostics.filter { it.disposition !in setOf(AiDetectionDisposition.CANDIDATE,AiDetectionDisposition.TRACKED) }.map { it.reason }} duplicates=${result.suppressedDuplicateCount} detail=$raw")
                }
                if (!closed.get() && inferenceEpoch.mayPublish(epoch)) onResult(result.copy(inferenceMs = lastInferenceMs))
            } catch (t: Throwable) { lastError = "${t.javaClass.simpleName}: ${t.message}"; if(!closed.get()) onError(lastError!!) }
            finally { busy.set(false) }
        }
    }
    @Volatile private var lastAcceptedNs = 0L

    override fun process(frame: LumaFrame): DetectionResult {
        val begin = android.os.SystemClock.elapsedRealtimeNanos()
        val y = frame.pixels.duplicate()
        val nv21 = ByteArray(frame.width * frame.height * 3 / 2)
        for (row in 0 until frame.height) for (col in 0 until frame.width)
            nv21[row * frame.width + col] = y.get(row * frame.rowStride + col * frame.pixelStride)
        java.util.Arrays.fill(nv21, frame.width * frame.height, nv21.size, 128.toByte())
        val g = frame.geometry
        val result = infer(nv21, frame.width, frame.height, frame.timestampNs, frame.frameId,
            AffineCoordinateTransform(1f, 0f, 0f, 0f, 1f, 0f), g.previewWidth, g.previewHeight,inferenceEpoch.token())
        synchronousFrame = result
        return DetectionResult(MotionReadiness.READY, result.people.map { p -> DetectionObservation(
            frame.timestampNs, frame.frameId, p.bounds, ObservationKind.PERSON, p.confidence.toDouble(),
            NormalizedPoint((p.bounds.left+p.bounds.right)/2,when(trackingConfig.referenceMode){AiReferenceMode.BOTTOM_CENTER->p.bounds.bottom;AiReferenceMode.LOWER_BODY->p.bounds.top+(p.bounds.bottom-p.bounds.top)*.85f;AiReferenceMode.TORSO_ESTIMATE->p.bounds.top+(p.bounds.bottom-p.bounds.top)*trackingConfig.torsoPercent}),
            if(p.predicted) ObservationOrigin.PREDICTED else ObservationOrigin.CURRENT_FRAME,p.trackId,
            when(p.state){AiTrackState.TENTATIVE->TrackState.NEW;AiTrackState.CONFIRMED->TrackState.TRACKING;AiTrackState.TEMPORARILY_LOST->TrackState.LOST;AiTrackState.TERMINATED->TrackState.EXITING}) }, emptyList(), android.os.SystemClock.elapsedRealtimeNanos() - begin)
    }
    override fun reset() {
        inferenceEpoch.invalidate()
        PersonTrackAssociator.reset(); trackingCore.reset(); synchronousFrame = null
        synchronized(latencySamples) { latencySamples.clear();preprocessSamples.clear();modelSamples.clear();postprocessSamples.clear();trackingSamples.clear() }
        submitted.set(0); completed.set(0); skippedBusy.set(0); skippedRate.set(0)
        diagnosticLogCount.set(0)
        lastAcceptedNs=0L;lastError=null;lastInferenceMs=0.0
    }

    private fun infer(nv21: ByteArray, width: Int, height: Int, timestampNs: Long, frameId: Long,
                      map: AffineCoordinateTransform, previewWidth: Int, previewHeight: Int,epoch:Long): AiFrameResult {
        require(width > 0 && height > 0 && nv21.size >= width * height * 3 / 2)
        val preprocessStart=android.os.SystemClock.elapsedRealtimeNanos()
        // Model sees canonical upright PreviewView content. Letterbox there, then use
        // CameraX's native ImageProxy affine to sample the original unrotated YUV buffer.
        val ratio = min(INPUT.toFloat() / previewWidth, INPUT.toFloat() / previewHeight)
        val drawW = previewWidth * ratio; val drawH = previewHeight * ratio
        val padX = (INPUT - drawW) / 2f; val padY = (INPUT - drawH) / 2f
        val rgb = ByteBuffer.allocateDirect(INPUT * INPUT * 3).order(ByteOrder.nativeOrder())
        for (my in 0 until INPUT) for (mx in 0 until INPUT) {
            val px = (mx - padX) / ratio; val py = (my - padY) / ratio
            if (px < 0 || py < 0 || px >= previewWidth || py >= previewHeight) {
                rgb.put(0.toByte()); rgb.put(0.toByte()); rgb.put(0.toByte()); continue
            }
            val nx = px / previewWidth; val ny = py / previewHeight
            val ix = ((map.scaleX * nx + map.skewX * ny + map.translateX) * width).toInt().coerceIn(0, width - 1)
            val iy = ((map.skewY * nx + map.scaleY * ny + map.translateY) * height).toInt().coerceIn(0, height - 1)
            val yp = nv21[iy * width + ix].toInt() and 255
            val uv = width * height + (iy / 2) * width + (ix / 2) * 2
            val v = (nv21[uv].toInt() and 255) - 128; val u = (nv21[uv + 1].toInt() and 255) - 128
            val c = max(0, yp - 16)
            val red = ((298 * c + 409 * v + 128) shr 8).coerceIn(0, 255)
            val green = ((298 * c - 100 * u - 208 * v + 128) shr 8).coerceIn(0, 255)
            val blue = ((298 * c + 516 * u + 128) shr 8).coerceIn(0, 255)
            rgb.put(red.toByte()); rgb.put(green.toByte()); rgb.put(blue.toByte())
        }
        rgb.rewind()
        val preprocessMs=(android.os.SystemClock.elapsedRealtimeNanos()-preprocessStart)/1e6
        val indexes=(0 until interpreter.outputTensorCount).associateBy { interpreter.getOutputTensor(it).name() }
        val boxesIndex=indexes["TFLite_Detection_PostProcess"] ?: error("Output boxes assente")
        val classesIndex=indexes["TFLite_Detection_PostProcess:1"] ?: error("Output classi assente")
        val scoresIndex=indexes["TFLite_Detection_PostProcess:2"] ?: error("Output score assente")
        val countIndex=indexes["TFLite_Detection_PostProcess:3"] ?: error("Output count assente")
        val boxShape=interpreter.getOutputTensor(boxesIndex).shape()
        val scoreShape=interpreter.getOutputTensor(scoresIndex).shape()
        val classShape=interpreter.getOutputTensor(classesIndex).shape()
        require(boxShape.size==3 && boxShape[0]==1 && boxShape[2]==4 && scoreShape.contentEquals(intArrayOf(1,boxShape[1])) && classShape.contentEquals(scoreShape)) { "Shape output SSD inattese" }
        val capacity=boxShape[1]
        val boxes=Array(1) { Array(capacity) { FloatArray(4) } }
        val classes=Array(1) { FloatArray(capacity) }
        val scores=Array(1) { FloatArray(capacity) }
        val countTensor=FloatArray(1)
        val inferenceStart=android.os.SystemClock.elapsedRealtimeNanos()
        interpreter.runForMultipleInputsOutputs(arrayOf(rgb), mapOf(boxesIndex to boxes,classesIndex to classes,scoresIndex to scores,countIndex to countTensor))
        val modelMs=(android.os.SystemClock.elapsedRealtimeNanos()-inferenceStart)/1e6
        val count=countTensor[0].toInt().coerceIn(0,capacity)
        val out = ArrayList<AiPersonDetection>()
        val postStart=android.os.SystemClock.elapsedRealtimeNanos()
        for (i in 0 until count) {
            val top = boxes[0][i][0]; val left = boxes[0][i][1]; val bottom = boxes[0][i][2]; val right = boxes[0][i][3]
            // Remove letterbox padding and return to canonical preview coordinates.
            val l = ((left * INPUT - padX) / drawW).coerceIn(0f, 1f)
            val r = ((right * INPUT - padX) / drawW).coerceIn(0f, 1f)
            val t = ((top * INPUT - padY) / drawH).coerceIn(0f, 1f)
            val b = ((bottom * INPUT - padY) / drawH).coerceIn(0f, 1f)
            if (r > l && b > t) out += AiPersonDetection(NormalizedZone(l, t, r, b), scores[0][i], classes[0][i].toInt()+1)
        }
        val postprocessMs=(android.os.SystemClock.elapsedRealtimeNanos()-postStart)/1e6
        val trackingStart=android.os.SystemClock.elapsedRealtimeNanos()
        if(!inferenceEpoch.mayPublish(epoch)) return AiFrameResult(frameId,timestampNs,width,height,map,preprocessMs+modelMs+postprocessMs,emptyList(),rawDetectionCount=count,preprocessMs=preprocessMs,modelInferenceMs=modelMs,postprocessMs=postprocessMs)
        val tracked=trackingCore.update(out,timestampNs,finishLine())
        val trackingMs=(android.os.SystemClock.elapsedRealtimeNanos()-trackingStart)/1e6
        synchronized(latencySamples) {
            fun add(q:ArrayDeque<Double>,v:Double){q.addLast(v);while(q.size>512)q.removeFirst()}
            add(preprocessSamples,preprocessMs);add(modelSamples,modelMs);add(postprocessSamples,postprocessMs);add(trackingSamples,trackingMs)
        }
        return AiFrameResult(frameId,timestampNs,width,height,map,preprocessMs+modelMs+postprocessMs+trackingMs,
            tracked.observations,tracked.crossings,tracked.diagnostics,count,tracked.candidateCount,
            tracked.confirmedCount,tracked.lostCount,tracked.suppressedDuplicates,modelMs,preprocessMs,postprocessMs,trackingMs)
    }
    fun counters(): AiCounters {
        val values=synchronized(latencySamples) { latencySamples.toList().sorted() }
        val process=synchronized(latencySamples) { listOf(preprocessSamples.toList(),modelSamples.toList(),postprocessSamples.toList(),trackingSamples.toList()).map { if(it.isEmpty()) 0.0 else it.average() } }
        val mean=if(values.isEmpty()) 0.0 else values.average()
        val p95=if(values.isEmpty()) 0.0 else values[((values.size*.95).toInt().coerceAtMost(values.lastIndex))]
        return AiCounters(submitted.get(),completed.get(),skippedRate.get(),skippedBusy.get(),mean,p95,lastError,process[0],process[1],process[2],process[3])
    }
    private fun afdLength(context: Context): Long = context.assets.openFd(MODEL_ASSET).use { it.declaredLength }
    fun invalidatePendingResults() { inferenceEpoch.invalidate() }
    override fun close() {
        if(closed.compareAndSet(false,true)) {
            inferenceEpoch.invalidate();worker.shutdown()
            Thread({
                try { while(!worker.awaitTermination(1,java.util.concurrent.TimeUnit.SECONDS)) Unit }
                catch(_:InterruptedException) { Thread.currentThread().interrupt() }
                finally { runCatching { interpreter.close() } }
            },"granvolpe-ai-close").apply { isDaemon=true }.start()
        }
    }
}

/** [classId] is the external COCO category ID; tensor indices stay internal to the decoder. */
data class AiPersonDetection(val bounds: NormalizedZone, val confidence: Float, val classId: Int, val trackId: Long = 0,
                             val predicted: Boolean = false,val state:AiTrackState=AiTrackState.TENTATIVE,
                             val trajectory:List<NormalizedPoint> = emptyList(),val velocityX:Float=0f,val velocityY:Float=0f)
data class AiFrameResult(val frameId: Long, val timestampNs: Long, val sourceWidth: Int, val sourceHeight: Int,
                         val transform: AffineCoordinateTransform, val inferenceMs: Double, val people: List<AiPersonDetection>,
                         val crossings:List<AiCrossing> = emptyList(),val diagnostics:List<AiDetectionDiagnostic> = emptyList(),
                         val rawDetectionCount:Int=0,val candidateCount:Int=0,val confirmedTrackCount:Int=0,val lostTrackCount:Int=0,
                         val suppressedDuplicateCount:Int=0,val modelInferenceMs:Double=0.0,val preprocessMs:Double=0.0,
                         val postprocessMs:Double=0.0,val trackingMs:Double=0.0)
data class AiCounters(val submitted: Long, val completed: Long, val skippedRate: Long, val skippedBusy: Long,
                      val meanMs: Double, val p95Ms: Double, val error: String?,val preprocessMeanMs:Double=0.0,
                      val modelMeanMs:Double=0.0,val postprocessMeanMs:Double=0.0,val trackingMeanMs:Double=0.0)

/** Short-lived geometric IDs; no appearance, face, or biometric features are retained. */
object PersonTrackAssociator {
    private data class Track(val id: Long, val box: NormalizedZone, val timestamp: Long)
    private val tracks = LinkedHashMap<Long, Track>(); private var nextId = 1L
    @Synchronized fun update(detections: List<AiPersonDetection>, timestampNs: Long): List<AiPersonDetection> {
        tracks.entries.removeAll { timestampNs - it.value.timestamp > 700_000_000L }
        val candidates = tracks.values.flatMap { tr -> detections.indices.map { i -> Triple(iou(tr.box, detections[i].bounds), tr.id, i) } }
            .filter { it.first >= .12f }.sortedByDescending { it.first }
        val usedTracks = HashSet<Long>(); val usedDetections = HashSet<Int>(); val ids = HashMap<Int, Long>()
        candidates.forEach { (_, id, idx) -> if (usedTracks.add(id) && usedDetections.add(idx)) ids[idx] = id }
        val result = detections.mapIndexed { i, det ->
            val id = ids[i] ?: nextId++
            tracks[id] = Track(id, det.bounds, timestampNs)
            det.copy(trackId = id)
        }
        return result
    }
    @Synchronized fun reset() { tracks.clear(); nextId = 1L }
    private fun iou(a: NormalizedZone, b: NormalizedZone): Float {
        val w = max(0f, min(a.right, b.right) - max(a.left, b.left)); val h = max(0f, min(a.bottom, b.bottom) - max(a.top, b.top))
        val intersection = w * h; val union = (a.right-a.left)*(a.bottom-a.top) + (b.right-b.left)*(b.bottom-b.top) - intersection
        return if (union > 0) intersection / union else 0f
    }
}
