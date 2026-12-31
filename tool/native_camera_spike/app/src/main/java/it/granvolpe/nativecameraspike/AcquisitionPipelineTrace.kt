package it.granvolpe.nativecameraspike

import java.io.File
import java.util.ArrayDeque

data class AcquisitionFrameTrace(
    val sessionId: String,
    val frameId: Long,
    val sensorTimestampNs: Long,
    val sensorIntervalNs: Long,
    val callbackIntervalNs: Long,
    val captureToAnalyzerNs: Long,
    val analyzerEntryNs: Long,
    val threadName: String,
    val threadId: Long,
    val recorderYNs: Long,
    val recorderColorNs: Long,
    val visualLumaNs: Long,
    val aiSubmissionNs: Long,
    val ringAcquireNs: Long,
    val ringCopyNs: Long,
    val proxyHoldNs: Long,
    val proxyCloseNs: Long,
    val analyzerTotalNs: Long,
    val aiEnabled: Boolean,
    val failedStage: String?,
)

/** Bounded trace sink; callbacks only append an immutable row, file work runs after STOP. */
class AcquisitionPipelineTraceStore(private val capacity: Int = 4096) {
    private val lock = Any()
    private val records = ArrayDeque<AcquisitionFrameTrace>()
    private var evicted = 0L

    init { require(capacity in 64..65_536) }

    fun reset() = synchronized(lock) { records.clear(); evicted = 0L }

    fun add(value: AcquisitionFrameTrace) = synchronized(lock) {
        if (records.size == capacity) { records.removeFirst(); evicted++ }
        records.addLast(value)
    }

    fun snapshot(): Pair<List<AcquisitionFrameTrace>, Long> = synchronized(lock) { records.toList() to evicted }

    fun writeTo(directory: File, health: AcquisitionHealthSnapshot, prefix: String = "acquisition_trace") {
        require(directory.mkdirs() || directory.isDirectory)
        val (rows, removed) = snapshot()
        val metrics = linkedMapOf(
            "sensorIntervalNs" to rows.map { it.sensorIntervalNs }.filter { it > 0 },
            "callbackIntervalNs" to rows.map { it.callbackIntervalNs }.filter { it > 0 },
            "captureToAnalyzerNs" to rows.map { it.captureToAnalyzerNs }.filter { it > 0 },
            "recorderYNs" to rows.map { it.recorderYNs }.filter { it > 0 },
            "recorderColorNs" to rows.map { it.recorderColorNs }.filter { it > 0 },
            "visualLumaNs" to rows.map { it.visualLumaNs }.filter { it > 0 },
            "aiSubmissionNs" to rows.map { it.aiSubmissionNs }.filter { it > 0 },
            "ringAcquireNs" to rows.map { it.ringAcquireNs }.filter { it > 0 },
            "ringCopyNs" to rows.map { it.ringCopyNs }.filter { it > 0 },
            "proxyHoldNs" to rows.map { it.proxyHoldNs }.filter { it > 0 },
            "proxyCloseNs" to rows.map { it.proxyCloseNs }.filter { it > 0 },
            "analyzerTotalNs" to rows.map { it.analyzerTotalNs }.filter { it > 0 },
        )
        File(directory, "$prefix.csv").bufferedWriter().use { out ->
            out.appendLine("sessionId,frameId,sensorTimestampNs,sensorIntervalNs,callbackIntervalNs,captureToAnalyzerNs,analyzerEntryNs,threadName,threadId,recorderYNs,recorderColorNs,visualLumaNs,aiSubmissionNs,ringAcquireNs,ringCopyNs,proxyHoldNs,proxyCloseNs,analyzerTotalNs,aiEnabled,failedStage")
            rows.forEach { row ->
                val values = listOf(row.sessionId, row.frameId, row.sensorTimestampNs, row.sensorIntervalNs,
                    row.callbackIntervalNs, row.captureToAnalyzerNs, row.analyzerEntryNs, row.threadName,
                    row.threadId, row.recorderYNs, row.recorderColorNs, row.visualLumaNs, row.aiSubmissionNs,
                    row.ringAcquireNs, row.ringCopyNs, row.proxyHoldNs, row.proxyCloseNs, row.analyzerTotalNs,
                    row.aiEnabled, row.failedStage ?: "")
                out.appendLine(values.joinToString(",") { csv(it.toString()) })
            }
        }
        File(directory, "$prefix.json").bufferedWriter().use { out ->
            out.append("{\"schemaVersion\":1,\"clock\":\"elapsedRealtimeNanos\",\"sensorClockSubtracted\":false,\"capacity\":$capacity,\"evicted\":$removed,\"rows\":${rows.size},\"health\":")
            out.append(health.toJson())
            out.append(",\"summary\":{")
            metrics.entries.forEachIndexed { index, (name, values) ->
                if (index > 0) out.append(',')
                out.append('\"').append(name).append("\":").append(summarize(values))
            }
            val slow = rows.filter { it.sensorIntervalNs > 100_000_000L || it.callbackIntervalNs > 100_000_000L }
            out.append("},\"intervalsOver100ms\":[")
            slow.forEachIndexed { index, row ->
                if (index > 0) out.append(',')
                out.append("{\"frameId\":${row.frameId},\"sensorTimestampNs\":${row.sensorTimestampNs},\"sensorIntervalNs\":${row.sensorIntervalNs},\"callbackIntervalNs\":${row.callbackIntervalNs}}")
            }
            out.append("]}")
        }
    }

    private fun summarize(values: List<Long>): String {
        if (values.isEmpty()) return "{\"count\":0,\"meanNs\":0,\"p50Ns\":0,\"p95Ns\":0,\"p99Ns\":0,\"maxNs\":0}"
        val sorted = values.sorted()
        fun percentile(p: Double) = sorted[((sorted.lastIndex * p).toInt()).coerceIn(0, sorted.lastIndex)]
        return "{\"count\":${sorted.size},\"meanNs\":${sorted.average()},\"p50Ns\":${percentile(.50)},\"p95Ns\":${percentile(.95)},\"p99Ns\":${percentile(.99)},\"maxNs\":${sorted.last()}}"
    }

    private fun csv(value: String) = "\"${value.replace("\"", "\"\"")}\""
}

fun AcquisitionHealthSnapshot.toJson(): String = buildString {
    append("{\"active\":$active,\"state\":\"${state.name}\",\"targetFps\":$targetFps,\"measuredFps\":$measuredFps,\"minimumFps\":$minimumFps,\"lastCallbackAgeNs\":${lastCallbackAgeNs ?: "null"},\"degradedDurationNs\":$degradedDurationNs,\"stallCount\":$stallCount,\"eventsDuringDegraded\":$eventsDuringDegraded,\"transitions\":[")
    transitions.forEachIndexed { index, item ->
        if (index > 0) append(',')
        append("{\"elapsedSinceStartNs\":${item.elapsedSinceStartNs},\"state\":\"${item.state.name}\",\"measuredFps\":${item.measuredFps}}")
    }
    append("]}")
}
