package it.granvolpe.nativecameraspike

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class AiPipelineTraceTest {
    @Test fun boundedRingEvictsOldestAndKeepsSessionFrameIdentity() {
        val trace=AiPipelineTraceBuffer(64)
        repeat(70){trace.add(AiPipelineTrace("s",it.toLong(),999_000_000_000L+it))}
        assertEquals(6,trace.evictedCount())
        assertEquals(64,trace.snapshot().size)
        assertEquals(6,trace.snapshot().first().frameId)
    }
    @Test fun updateAndPercentileSummaryUseMonotonicDurationsOnly() {
        val trace=AiPipelineTraceBuffer(64)
        trace.add(AiPipelineTrace("s",1,Long.MAX_VALUE,workerEntryNs=100,busyReleasedNs=210,modelMs=.00005,postMs=.00001))
        trace.update(1,"s"){it.copy(overlayUpdatedNs=205)}
        val row=trace.snapshot().single()
        assertEquals(205,row.overlayUpdatedNs)
        assertEquals(50,row.unaccountedNs())
        val summary=summarizeTrace(listOf(10,20,30,40,50))
        assertEquals(30,summary.medianNs);assertEquals(50,summary.p95Ns);assertEquals(30.0,summary.meanNs,0.0)
    }
    @Test fun csvAndJsonExportsRetainSensorClockWithoutCrossDomainSubtraction() {
        val trace=AiPipelineTraceBuffer(64)
        trace.add(AiPipelineTrace("session",7,1234567890123L,analyzerEntryNs=500,workerEntryNs=700,busyReleasedNs=900))
        val dir=createTempDir(prefix="ai-trace-")
        trace.writeTo(dir)
        val csv=File(dir,"ai_pipeline_trace.csv").readText()
        val json=File(dir,"ai_pipeline_trace.json").readText()
        assertTrue(csv.contains("1234567890123"));assertTrue(json.contains("1234567890123"))
        assertTrue(json.contains("\"sensorClockSubtracted\":false"))
        assertTrue(json.contains("\"unaccountedNs\":200"))
    }
}
