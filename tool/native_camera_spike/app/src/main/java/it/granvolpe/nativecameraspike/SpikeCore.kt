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

data class BufferedFrame(val id: Long, val sensorNs: Long, val callbackNs: Long, val width: Int, val height: Int, val bytes: ByteArray, val luminanceOnly: Boolean, val copyNs: Long = 0, val rotationDegrees: Int = 0)
data class SelectedFrame(val frame: BufferedFrame, val errorNs: Long)

/** Bounded time and byte ring. Images are copied out of ImageProxy before insertion. */
class FrameRingBuffer(var durationNs: Long, var maxBytes: Long) {
    private val frames = ArrayDeque<BufferedFrame>()
    private val pool = ArrayDeque<ByteArray>()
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
    @Synchronized fun snapshot(): List<BufferedFrame> = frames.toList()
    @Synchronized fun clear() { while (frames.isNotEmpty()) recycle(frames.removeFirst().bytes); bytesUsed = 0 }
    @Synchronized fun coverageNs(): Long = if (frames.size < 2) 0 else frames.last.sensorNs - frames.first.sensorNs
    @Synchronized fun size(): Int = frames.size
    @Synchronized private fun recycle(bytes: ByteArray) {
        val poolLimit = minOf(8L * 1024 * 1024, maxBytes / 4)
        if (poolLimit > 0 && pooledBytes + bytes.size <= poolLimit) { pool.addLast(bytes); pooledBytes += bytes.size }
    }
}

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
        for (row in 0 until height) for (col in 0 until width) out[row * width + col] = y.get(yp + row * yRow + col * yPixel)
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
