package it.granvolpe.nativecameraspike

import org.junit.Assert.*
import org.junit.Test

class SpikeCoreTest {
    @Test fun percentilesAndIntervals() {
        val s = SpikeStatistics.summarize(listOf(10,20,30,40,50))!!
        assertEquals(30.0, s.mean, 0.0); assertEquals(10, s.min); assertEquals(50, s.max)
        assertEquals(30, s.p50); assertEquals(40, s.p95); assertEquals(40, s.p99)
        assertNull(SpikeStatistics.summarize(emptyList()))
    }
    @Test fun ringHonorsTimeAndByteLimitsAndTemporalSelection() {
        val ring = FrameRingBuffer(100, 8)
        val firstBuffer = ring.acquireBuffer(4); ring.add(frame(1,0,4).copy(bytes = firstBuffer)); ring.add(frame(2,50,4)); assertEquals(2, ring.size())
        assertEquals(2, ring.nearest(45)!!.frame.id); assertEquals(5, ring.nearest(45)!!.errorNs)
        ring.add(frame(3,120,4)); assertEquals(listOf(2L,3L), ring.snapshot().map { it.id })
        assertSame(firstBuffer, ring.acquireBuffer(4))
        ring.add(frame(4,130,6)); assertTrue(ring.bytesUsed <= 8); assertTrue(ring.size() <= 2)
    }
    @Test fun missingOffsetsReturnNullAndClearResets() {
        val ring = FrameRingBuffer(500, 100); assertNull(ring.nearest(1)); ring.add(frame(1,10,5)); assertNull(ring.nearest(9))
        ring.clear(); assertEquals(0, ring.size()); assertEquals(0, ring.bytesUsed)
    }
    @Test fun pauseClockExcludesPausedWallTime() {
        val running = PauseClock(0, 100, 0); val paused = running.pause(200)
        assertEquals(100, paused.elapsed(500)); assertEquals(100, paused.pausedNs)
        assertEquals(150, paused.resume(700).elapsed(750))
    }
    @Test fun yuvCopyRespectsDifferentRowAndPixelStrides() {
        val y = byteArrayOf(1,99,2,99,3,99,4,99)
        val u = byteArrayOf(9,7); val v = byteArrayOf(8,6)
        val result = YuvCompact.copy(y,4,2,u,2,2,v,2,2,2,2,false)
        assertArrayEquals(byteArrayOf(1,2,3,4,8,9), result)
        assertArrayEquals(byteArrayOf(1,2,3,4), YuvCompact.copy(y,4,2,u,2,2,v,2,2,2,2,true))
    }
    @Test fun fivePassageRequestsAreOrderedAndConcurrentSelectionsMayReuseFrames() {
        val reqs = groupOffsets(1000)
        assertEquals(listOf(1000L,40_001_000L,280_001_000L,350_001_000L,470_001_000L), reqs)
        val ring = FrameRingBuffer(1_000_000_000,1000); ring.add(frame(1,1000,4))
        val pool = java.util.concurrent.Executors.newFixedThreadPool(5)
        try {
            val selected = pool.invokeAll(reqs.map { t -> java.util.concurrent.Callable { ring.nearest(t) } }).mapNotNull { it.get() }
            assertEquals(5, selected.size)
            assertEquals(1, selected.map { it.frame.id }.distinct().size)
        } finally { pool.shutdownNow() }
    }
    private fun frame(id: Long, t: Long, n: Int) = BufferedFrame(id,t,t,2,2,ByteArray(n),true)
}
