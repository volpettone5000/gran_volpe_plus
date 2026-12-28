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
                       private val onError: (String) -> Unit = {}) : DetectionEngine, AutoCloseable {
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
    private val latencySamples = ArrayDeque<Double>()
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
        android.util.Log.i("GranVolpeAI","MODEL_READY asset=$MODEL_ASSET bytes=${afdLength(context)} backend=CPU threads=2 input=${interpreter.getInputTensor(0).shape().contentToString()} type=${interpreter.getInputTensor(0).dataType()} inputQuantScale=${interpreter.getInputTensor(0).quantizationParams().scale} inputZeroPoint=${interpreter.getInputTensor(0).quantizationParams().zeroPoint} outputs=[$outputs] personOutputClassIndex=$PERSON_OUTPUT_CLASS_INDEX personCocoCategoryId=$PERSON_COCO_CATEGORY_ID confidenceThreshold=0.35")
    }

    /** Takes an owned NV21 copy. ImageProxy is already closed when inference starts. */
    fun submitNv21(bytes: ByteArray, width: Int, height: Int, timestampNs: Long, frameId: Long,
                   mapper: AffineCoordinateTransform, previewWidth: Int, previewHeight: Int) {
        if (!reserveInferenceSlot()) return
        enqueue(bytes, width, height, timestampNs, frameId, mapper, previewWidth, previewHeight)
    }
    fun submitPlanes(y: ByteBuffer, yRow: Int, yPixel: Int, u: ByteBuffer, uRow: Int, uPixel: Int,
                     v: ByteBuffer, vRow: Int, vPixel: Int, width: Int, height: Int,
                     timestampNs: Long, frameId: Long, mapper: AffineCoordinateTransform,
                     previewWidth: Int, previewHeight: Int) {
        if (!reserveInferenceSlot()) return
        val owned = ByteArray(width * height * 3 / 2)
        YuvCompact.copyInto(y, yRow, yPixel, u, uRow, uPixel, v, vRow, vPixel, width, height, false, owned)
        enqueue(owned, width, height, timestampNs, frameId, mapper, previewWidth, previewHeight)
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
                        mapper: AffineCoordinateTransform, previewWidth: Int, previewHeight: Int) {
        worker.execute {
            try {
                val start = android.os.SystemClock.elapsedRealtimeNanos()
                val result = infer(bytes, width, height, timestampNs, frameId, mapper, previewWidth, previewHeight)
                lastInferenceMs = (android.os.SystemClock.elapsedRealtimeNanos() - start) / 1e6
                synchronized(latencySamples) { latencySamples.addLast(lastInferenceMs); while(latencySamples.size>512) latencySamples.removeFirst() }
                completed.incrementAndGet(); lastError = null
                android.util.Log.i("GranVolpeAI","INFER_DONE frame=$frameId sensorNs=$timestampNs inferenceMs=${"%.2f".format(lastInferenceMs)} detections=${result.people.size}")
                val detail=result.people.joinToString(prefix="[",postfix="]") { p ->
                    "track=${p.trackId},class=${p.classId},confidence=${"%.5f".format(p.confidence)},box=${p.bounds},predicted=${p.predicted}"
                }
                android.util.Log.i("GranVolpeAI","DETECTION_RESULT frame=$frameId timestampNs=$timestampNs simultaneousPeople=${result.people.size} detections=$detail")
                if (!closed.get()) onResult(result.copy(inferenceMs = lastInferenceMs))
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
            AffineCoordinateTransform(1f, 0f, 0f, 0f, 1f, 0f), g.previewWidth, g.previewHeight)
        synchronousFrame = result
        return DetectionResult(MotionReadiness.READY, result.people.map { p -> DetectionObservation(
            frame.timestampNs, frame.frameId, p.bounds, ObservationKind.PERSON, p.confidence.toDouble(),
            NormalizedPoint((p.bounds.left + p.bounds.right) / 2, p.bounds.bottom), ObservationOrigin.CURRENT_FRAME,
            p.trackId, TrackState.TRACKING) }, emptyList(), android.os.SystemClock.elapsedRealtimeNanos() - begin)
    }
    override fun reset() {
        PersonTrackAssociator.reset(); synchronousFrame = null
        synchronized(latencySamples) { latencySamples.clear() }
        submitted.set(0); completed.set(0); skippedBusy.set(0); skippedRate.set(0)
        lastAcceptedNs=0L;lastError=null;lastInferenceMs=0.0
    }

    private fun infer(nv21: ByteArray, width: Int, height: Int, timestampNs: Long, frameId: Long,
                      map: AffineCoordinateTransform, previewWidth: Int, previewHeight: Int): AiFrameResult {
        require(width > 0 && height > 0 && nv21.size >= width * height * 3 / 2)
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
        interpreter.runForMultipleInputsOutputs(arrayOf(rgb), mapOf(boxesIndex to boxes,classesIndex to classes,scoresIndex to scores,countIndex to countTensor))
        val count=countTensor[0].toInt().coerceIn(0,capacity)
        val out = ArrayList<AiPersonDetection>()
        for (i in 0 until count) {
            if (classes[0][i].toInt() != PERSON_OUTPUT_CLASS_INDEX || scores[0][i] < .35f) continue
            val top = boxes[0][i][0]; val left = boxes[0][i][1]; val bottom = boxes[0][i][2]; val right = boxes[0][i][3]
            // Remove letterbox padding and return to canonical preview coordinates.
            val l = ((left * INPUT - padX) / drawW).coerceIn(0f, 1f)
            val r = ((right * INPUT - padX) / drawW).coerceIn(0f, 1f)
            val t = ((top * INPUT - padY) / drawH).coerceIn(0f, 1f)
            val b = ((bottom * INPUT - padY) / drawH).coerceIn(0f, 1f)
            if (r > l && b > t) out += AiPersonDetection(NormalizedZone(l, t, r, b), scores[0][i], PERSON_COCO_CATEGORY_ID)
        }
        return AiFrameResult(frameId, timestampNs, width, height, map, 0.0,
            PersonTrackAssociator.update(out, timestampNs))
    }
    fun counters(): AiCounters {
        val values=synchronized(latencySamples) { latencySamples.toList().sorted() }
        val mean=if(values.isEmpty()) 0.0 else values.average()
        val p95=if(values.isEmpty()) 0.0 else values[((values.size*.95).toInt().coerceAtMost(values.lastIndex))]
        return AiCounters(submitted.get(),completed.get(),skippedRate.get(),skippedBusy.get(),mean,p95,lastError)
    }
    private fun afdLength(context: Context): Long = context.assets.openFd(MODEL_ASSET).use { it.declaredLength }
    override fun close() { if (closed.compareAndSet(false, true)) { worker.shutdownNow(); interpreter.close() } }
}

/** [classId] is the external COCO category ID; tensor indices stay internal to the decoder. */
data class AiPersonDetection(val bounds: NormalizedZone, val confidence: Float, val classId: Int, val trackId: Long = 0, val predicted: Boolean = false)
data class AiFrameResult(val frameId: Long, val timestampNs: Long, val sourceWidth: Int, val sourceHeight: Int,
                         val transform: AffineCoordinateTransform, val inferenceMs: Double, val people: List<AiPersonDetection>)
data class AiCounters(val submitted: Long, val completed: Long, val skippedRate: Long, val skippedBusy: Long,
                      val meanMs: Double, val p95Ms: Double, val error: String?)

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
