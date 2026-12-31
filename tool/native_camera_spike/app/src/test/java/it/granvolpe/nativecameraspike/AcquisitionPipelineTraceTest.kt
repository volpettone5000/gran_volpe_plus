package it.granvolpe.nativecameraspike

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AcquisitionPipelineTraceTest {
    @Test fun traceIsBoundedAndExportsClockSeparatedPercentilesAndSlowTimeline() {
        val directory = createTempDir(prefix = "acquisition-trace-")
        try {
            val store = AcquisitionPipelineTraceStore(64)
            repeat(70) { index ->
                store.add(AcquisitionFrameTrace("s", index.toLong(), index * 33_000_000L,
                    if (index == 69) 200_000_000L else 33_000_000L, 33_000_000L, 2_000_000L,
                    index * 33_000_000L, "camera-analyzer", 12, 100_000L, 200_000L, 0, 400_000L,
                    10_000L, 500_000L, 2_000_000L, 20_000L, 3_000_000L, true, null))
            }
            val health = AcquisitionHealthMonitor().also { it.start(1L); it.stop(2L) }.snapshot(2L)
            store.writeTo(directory, health)
            val snapshot = store.snapshot()
            assertEquals(64, snapshot.first.size)
            assertEquals(6L, snapshot.second)
            val json = File(directory, "acquisition_trace.json").readText()
            assertTrue(json.contains("\"sensorClockSubtracted\":false"))
            assertTrue(json.contains("p99Ns"))
            assertTrue(json.contains("intervalsOver100ms"))
            val csv = File(directory, "acquisition_trace.csv").readText()
            assertTrue(csv.contains("captureToAnalyzerNs"))
            assertTrue(csv.contains("proxyHoldNs"))
        } finally {
            directory.deleteRecursively()
        }
    }
}
