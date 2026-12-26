package it.granvolpe.nativecameraspike

import java.util.ArrayDeque
import kotlin.math.abs

data class Percentiles(val mean: Double, val min: Long, val max: Long, val p50: Long, val p95: Long, val p99: Long)

object SpikeStatistics {
    fun summarize(input: List<Long>): Percentiles? {
        if (input.isEmpty()) return null
        val sorted = input.sorted()
        fun percentile(p: Double): Long = sorted[((sorted.size - 1) * p).toInt()]
        return Percentiles(input.average(), sorted.first(), sorted.last(), percentile(.50), percentile(.95), percentile(.99))
    }
}

/** Chooses an exact fixed AE range first, then a containing range, with deterministic fallback. */
object FpsRangeSelector {
    fun choose(target: Int?, available: List<FpsRange>): FpsRange? {
        if (target == null || available.isEmpty()) return null
        return available.firstOrNull { it.lower == target && it.upper == target }
            ?: available.filter { it.lower <= target && it.upper >= target }
                .minWithOrNull(compareBy<FpsRange> { it.upper - it.lower }.thenBy { it.lower })
            ?: available.minWithOrNull(compareBy<FpsRange> { kotlin.math.abs(it.upper - target) }.thenBy { it.upper - it.lower })
    }
}
data class FpsRange(val lower: Int, val upper: Int)

fun formatMillis(ns: Long): String = formatMillis(ns.toDouble())
fun formatMillis(ns: Double): String = "%.3f ms".format(java.util.Locale.US, ns / 1_000_000.0)
fun formatFps(value: Double): String = "%.2f".format(java.util.Locale.US, value)

data class BufferedFrame(val id: Long, val sensorNs: Long, val callbackNs: Long, val width: Int, val height: Int, val bytes: ByteArray, val luminanceOnly: Boolean, val copyNs: Long = 0, val rotationDegrees: Int = 0)
data class SelectedFrame(val frame: BufferedFrame, val errorNs: Long)

enum class PhotoProfile(val offsetsMs: List<Int>) {
    STANDARD(listOf(-300, -150, 0, 150, 300)),
    RAPIDO(listOf(-200, -100, 0, 100, 200)),
    SPRINT(listOf(-100, -50, 0, 50, 100))
}

enum class PhotoRequestStatus { WAITING, LEASED, SAVED, FAILED }
enum class PhotoPurpose { PASSAGE, IDENTIFICATION }
enum class DetectionProfile { BASE, INTERNO, ESTERNO, COLLAUDO_FRONTALE, PERSONALIZZATO }
object NumericSettingPolicy {
    fun parseInteger(text:String,min:Int,max:Int):Int?=text.trim().toIntOrNull()?.takeIf { it in min..max }
    fun confirmationMillis(frames:Int,fps:Int):Double?=if(frames>0&&fps>0) frames*1000.0/fps else null
}
object DetectionProfiles {
    fun apply(profile:DetectionProfile,current:MotionConfig):MotionConfig {
        if(profile==DetectionProfile.PERSONALIZZATO) return current
        if(profile==DetectionProfile.COLLAUDO_FRONTALE) return current.copy(
            sampleStep=4,cellSize=24,sensitivity=60,minimumAreaPercent=1,
            confirmationFrames=3,lowerReferencePercent=85,lineHysteresis=.02f)
        val base=MotionConfig()
        return current.copy(sampleStep=base.sampleStep,cellSize=base.cellSize,sensitivity=base.sensitivity,
            minimumAreaPercent=base.minimumAreaPercent,confirmationFrames=base.confirmationFrames,
            lowerReferencePercent=base.lowerReferencePercent,lineHysteresis=base.lineHysteresis)
    }
}
data class ArrivalObservation(val id:Long,val crossingTimestampNs:Long,val firstFrameTimestampNs:Long,val secondFrameTimestampNs:Long,
    val confirmationTimestampNs:Long=secondFrameTimestampNs,val jpegCompletedElapsedNs:Long=0L)
data class ArrivalRank(val id:Long,val rank:Int,val uncertain:Boolean)
object ArrivalOrderPolicy {
    fun rank(observations:List<ArrivalObservation>):List<ArrivalRank> {
        val ordered=observations.sortedWith(compareBy<ArrivalObservation> { it.crossingTimestampNs }.thenBy { it.id })
        val uncertain=HashSet<Long>()
        for(i in ordered.indices) for(j in i+1 until ordered.size) {
            val a=ordered[i];val b=ordered[j]
            val overlaps=maxOf(a.firstFrameTimestampNs,b.firstFrameTimestampNs)<=minOf(a.secondFrameTimestampNs,b.secondFrameTimestampNs)
            val resolution=maxOf(a.secondFrameTimestampNs-a.firstFrameTimestampNs,b.secondFrameTimestampNs-b.firstFrameTimestampNs)
            if(overlaps && kotlin.math.abs(a.crossingTimestampNs-b.crossingTimestampNs)<=resolution) { uncertain.add(a.id);uncertain.add(b.id) }
        }
        return ordered.mapIndexed { index,event -> ArrivalRank(event.id,index+1,event.id in uncertain) }
    }
}
object FinishLineConfigPolicy {
    fun compatible(wasConfirmed:Boolean,savedGeometrySignature:String?,currentGeometrySignature:String):Boolean =
        wasConfirmed && !savedGeometrySignature.isNullOrBlank() && savedGeometrySignature==currentGeometrySignature
}
object JpegQueuePolicy {
    const val CAPACITY = 30
    const val ACCESSORY_LIMIT = 24
    const val CENTRAL_RESERVE = CAPACITY - ACCESSORY_LIMIT
    fun priority(offsetMs: Int) = if(offsetMs==0) 0 else 10+kotlin.math.abs(offsetMs)
    fun accessoryAllowed(accessoriesInFlight:Int) = accessoriesInFlight < ACCESSORY_LIMIT
}
enum class PhotoFailureReason {
    PREVIOUS_FRAME_UNAVAILABLE, FUTURE_FRAME_UNAVAILABLE, TIMEOUT, TEMPORAL_GAP,
    OUTSIDE_TOLERANCE, BUFFER_OVERWRITTEN, QUEUE_FULL, ENCODING_ERROR,
    PERSISTENCE_ERROR, ACQUISITION_STOPPED, NO_COLOR_DATA
}

data class PhotoSelection(val selected: SelectedFrame?, val reason: PhotoFailureReason? = null)
data class PhotoTiming(val effectiveOffsetMs: Double, val errorMs: Double)

object PhotoCapturePolicy {
    const val DEFAULT_TOLERANCE_NS = 60_000_000L
    fun prioritizeOffsets(offsetsMs: List<Int>) = offsetsMs.distinct().sortedWith(compareBy<Int> { if(it==0) 0 else 1 }.thenBy { kotlin.math.abs(it) })
    fun timing(eventTimestampNs: Long, frameTimestampNs: Long, requestedOffsetMs: Int): PhotoTiming {
        val effective = (frameTimestampNs - eventTimestampNs) / 1_000_000.0
        return PhotoTiming(effective, effective - requestedOffsetMs)
    }
    fun choose(frames: List<BufferedFrame>, targetNs: Long, toleranceNs: Long = DEFAULT_TOLERANCE_NS): PhotoSelection {
        if (frames.isEmpty()) return PhotoSelection(null, PhotoFailureReason.PREVIOUS_FRAME_UNAVAILABLE)
        val selected = frames.minByOrNull { kotlin.math.abs(it.sensorNs - targetNs) }!!
        val error = selected.sensorNs - targetNs
        if (kotlin.math.abs(error) <= toleranceNs) return PhotoSelection(SelectedFrame(selected, error))
        val oldest = frames.first().sensorNs
        val newest = frames.last().sensorNs
        val reason = when {
            targetNs < oldest -> if (oldest - targetNs > toleranceNs * 2) PhotoFailureReason.BUFFER_OVERWRITTEN else PhotoFailureReason.PREVIOUS_FRAME_UNAVAILABLE
            targetNs > newest -> PhotoFailureReason.FUTURE_FRAME_UNAVAILABLE
            kotlin.math.abs(error) > toleranceNs * 2 -> PhotoFailureReason.TEMPORAL_GAP
            else -> PhotoFailureReason.OUTSIDE_TOLERANCE
        }
        return PhotoSelection(null, reason)
    }
}

enum class MotionClassification { SINGLE_PASS, POSSIBLE_GROUP, UNCERTAIN }
data class MotionClassificationResult(val classification: MotionClassification, val reason: String)

object MotionClassifier {
    /** A broad connected silhouette suggests a group; separated components alone can be limbs/shadows. */
    fun classify(componentCount: Int, trackPersistenceFrames: Int, componentAreaPercent: Double,
                 trajectoryCoherent: Boolean, illuminationChanged: Boolean,
                 lowerReferenceAvailable:Boolean=true,edgeClipped:Boolean=false): MotionClassificationResult = when {
        illuminationChanged -> MotionClassificationResult(MotionClassification.UNCERTAIN, "variazione globale di illuminazione durante l'evento")
        !lowerReferenceAvailable -> MotionClassificationResult(MotionClassification.UNCERTAIN, "zona inferiore non disponibile; usato il centroide come fallback")
        edgeClipped -> MotionClassificationResult(MotionClassification.UNCERTAIN, "sagoma parziale sul bordo: riferimento inferiore incompleto")
        componentAreaPercent >= 28.0 -> MotionClassificationResult(MotionClassification.POSSIBLE_GROUP, "regione connessa ampia (${"%.1f".format(java.util.Locale.US, componentAreaPercent)}% della ROI)")
        trajectoryCoherent && trackPersistenceFrames >= 2 && componentCount in 1..4 -> MotionClassificationResult(MotionClassification.SINGLE_PASS, "traiettoria coerente e persistente; frammenti compatibili con una singola sagoma")
        trajectoryCoherent && trackPersistenceFrames >= 3 && componentCount > 4 -> MotionClassificationResult(MotionClassification.UNCERTAIN, "molti frammenti o soggetti sovrapposti; numero non distinguibile")
        componentCount > 1 -> MotionClassificationResult(MotionClassification.UNCERTAIN, "regioni multiple senza persistenza sufficiente per separare sagoma e gruppo")
        else -> MotionClassificationResult(MotionClassification.UNCERTAIN, "traiettoria o persistenza insufficienti")
    }
}

/** Bounded time and byte ring. Images are copied out of ImageProxy before insertion. */
class FrameRingBuffer(var durationNs: Long, var maxBytes: Long) {
    private val frames = ArrayDeque<BufferedFrame>()
    private val pool = ArrayDeque<ByteArray>()
    private val leaseCounts = java.util.IdentityHashMap<ByteArray, Int>()
    private val retired = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<ByteArray, Boolean>())
    private var pooledBytes = 0L
    var bytesUsed: Long = 0; private set
    @Synchronized fun acquireBuffer(size: Int): ByteArray {
        val candidate = pool.firstOrNull { it.size == size }
        if (candidate != null) {
            pool.remove(candidate); pooledBytes -= candidate.size
            return candidate
        }
        return ByteArray(size)
    }
    @Synchronized fun add(frame: BufferedFrame) {
        if (frame.bytes.size > maxBytes) { recycle(frame.bytes); return }
        frames.addLast(frame); bytesUsed += frame.bytes.size
        val newest = frame.sensorNs
        while (frames.isNotEmpty() && (bytesUsed > maxBytes || newest - frames.first.sensorNs > durationNs)) {
            val removed = frames.removeFirst(); bytesUsed -= removed.bytes.size; recycle(removed.bytes)
        }
    }
    @Synchronized fun nearest(timestampNs: Long): SelectedFrame? {
        if (frames.isEmpty() || timestampNs < frames.first.sensorNs) return null
        return frames.minByOrNull { abs(it.sensorNs - timestampNs) }?.let { SelectedFrame(it, it.sensorNs - timestampNs) }
    }
    @Synchronized fun leaseNearest(timestampNs: Long): FrameLease? {
        val selected = nearest(timestampNs) ?: return null
        return lease(selected)
    }
    @Synchronized fun leaseNearestWithin(timestampNs: Long, toleranceNs: Long): FrameLease? {
        val selected = frames.minByOrNull { abs(it.sensorNs - timestampNs) } ?: return null
        if (abs(selected.sensorNs - timestampNs) > toleranceNs) return null
        return lease(SelectedFrame(selected, selected.sensorNs - timestampNs))
    }
    private fun lease(selected: SelectedFrame): FrameLease {
        val bytes = selected.frame.bytes
        leaseCounts[bytes] = (leaseCounts[bytes] ?: 0) + 1
        return FrameLease(selected) { release(bytes) }
    }
    @Synchronized fun snapshot(): List<BufferedFrame> = frames.toList()
    @Synchronized fun latestSensorNs(): Long? = frames.lastOrNull()?.sensorNs
    @Synchronized fun clear() { while (frames.isNotEmpty()) recycle(frames.removeFirst().bytes); bytesUsed = 0 }
    @Synchronized fun coverageNs(): Long = if (frames.size < 2) 0 else frames.last.sensorNs - frames.first.sensorNs
    @Synchronized fun size(): Int = frames.size
    @Synchronized private fun recycle(bytes: ByteArray) {
        if ((leaseCounts[bytes] ?: 0) > 0) { retired.add(bytes); return }
        val poolLimit = minOf(8L * 1024 * 1024, maxBytes / 4)
        if (poolLimit > 0 && pooledBytes + bytes.size <= poolLimit) { pool.addLast(bytes); pooledBytes += bytes.size }
    }
    @Synchronized private fun release(bytes: ByteArray) {
        val remaining = (leaseCounts[bytes] ?: return) - 1
        if (remaining > 0) leaseCounts[bytes] = remaining else {
            leaseCounts.remove(bytes)
            if (retired.remove(bytes)) recycle(bytes)
        }
    }
}

class FrameLease(val selected: SelectedFrame, private val releaseBuffer: () -> Unit) : AutoCloseable {
    private val closed = java.util.concurrent.atomic.AtomicBoolean(false)
    override fun close() { if (closed.compareAndSet(false, true)) releaseBuffer() }
}

data class TemporalGap(
    val relativeNs: Long, val intervalNs: Long, val mode: String, val previousCopyNs: Long,
    val previousProxyHoldNs: Long, val jpegBusy: Boolean, val jpegQueueDepth: Int, val measuredWaitNs: Long
)

/** Copies YUV_420_888 honoring independent row/pixel strides into compact NV21 or Y plane. */
object YuvCompact {
    fun copy(y: ByteArray, yRow: Int, yPixel: Int, u: ByteArray, uRow: Int, uPixel: Int,
             v: ByteArray, vRow: Int, vPixel: Int, width: Int, height: Int, lumaOnly: Boolean): ByteArray {
        val pixels = width * height
        val out = ByteArray(if (lumaOnly) pixels else pixels + pixels / 2)
        copyInto(y, yRow, yPixel, u, uRow, uPixel, v, vRow, vPixel, width, height, lumaOnly, out)
        return out
    }
    fun copyInto(y: ByteArray, yRow: Int, yPixel: Int, u: ByteArray, uRow: Int, uPixel: Int,
                 v: ByteArray, vRow: Int, vPixel: Int, width: Int, height: Int, lumaOnly: Boolean, out: ByteArray) {
        val pixels = width * height
        require(out.size >= if (lumaOnly) pixels else pixels + pixels / 2)
        for (row in 0 until height) for (col in 0 until width) out[row * width + col] = y[row * yRow + col * yPixel]
        if (!lumaOnly) {
            var at = pixels
            for (row in 0 until height / 2) for (col in 0 until width / 2) {
                out[at++] = v[row * vRow + col * vPixel]
                out[at++] = u[row * uRow + col * uPixel]
            }
        }
    }
    fun copyInto(y: java.nio.ByteBuffer, yRow: Int, yPixel: Int, u: java.nio.ByteBuffer, uRow: Int, uPixel: Int,
                 v: java.nio.ByteBuffer, vRow: Int, vPixel: Int, width: Int, height: Int, lumaOnly: Boolean, out: ByteArray) {
        val pixels = width * height
        require(out.size >= if (lumaOnly) pixels else pixels + pixels / 2)
        val yp = y.position(); val up = u.position(); val vp = v.position()
        if (yPixel == 1) {
            val source = y.duplicate()
            for (row in 0 until height) {
                source.position(yp + row * yRow)
                source.get(out, row * width, width)
            }
        } else for (row in 0 until height) for (col in 0 until width) out[row * width + col] = y.get(yp + row * yRow + col * yPixel)
        if (!lumaOnly) {
            var at = pixels
            for (row in 0 until height / 2) for (col in 0 until width / 2) {
                out[at++] = v.get(vp + row * vRow + col * vPixel)
                out[at++] = u.get(up + row * uRow + col * uPixel)
            }
        }
    }
}

data class ExtractionRequest(val requestedNs: Long, val requestedAtNs: Long)
data class ExtractionResult(val request: ExtractionRequest, val selected: SelectedFrame?, val selectionNs: Long, val copyNs: Long, val conversionNs: Long, val jpegNs: Long, val writeNs: Long, val totalNs: Long)

data class PauseClock(val activeNs: Long, val runningSinceNs: Long?, val pausedNs: Long) {
    fun elapsed(now: Long): Long = activeNs + (runningSinceNs?.let { now - it } ?: 0)
    fun pause(now: Long) = if (runningSinceNs == null) this else copy(activeNs = activeNs + now - runningSinceNs, runningSinceNs = null, pausedNs = pausedNs + now - runningSinceNs)
    fun resume(now: Long) = if (runningSinceNs != null) this else copy(runningSinceNs = now)
}

fun groupOffsets(baseNs: Long) = listOf(0L, 40L, 280L, 350L, 470L).map { baseNs + it * 1_000_000L }
