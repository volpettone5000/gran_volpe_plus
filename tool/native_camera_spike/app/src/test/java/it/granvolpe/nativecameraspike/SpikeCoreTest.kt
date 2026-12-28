package it.granvolpe.nativecameraspike

import org.junit.Assert.*
import org.junit.Test

class SpikeCoreTest {
    @Test fun stopDrainIsFiniteForEmptyNegativeAndLongPhotoOffsets() {
        assertEquals(100L,StopDrainPolicy.normalDrainMillis(0))
        assertEquals(100L,StopDrainPolicy.normalDrainMillis(-300))
        assertEquals(400L,StopDrainPolicy.normalDrainMillis(300))
        assertEquals(StopDrainPolicy.MAX_NORMAL_DRAIN_MS,StopDrainPolicy.normalDrainMillis(Int.MAX_VALUE))
        assertEquals(3_000L,StopDrainPolicy.WATCHDOG_MS)
    }
    @Test fun frontGeometryPresetMatchesCanonicalGuideAndLeavesRoomOnBothSides() {
        val roi=FinishGeometryPresets.FRONT_ZONE
        val line=FinishGeometryPresets.FRONT_LINE
        assertEquals(.05f,roi.left,0f);assertEquals(.05f,roi.top,0f)
        assertEquals(.95f,roi.right,0f);assertEquals(.95f,roi.bottom,0f)
        assertEquals(.15f,line.a.x,0f);assertEquals(.67f,line.a.y,0f)
        assertEquals(.85f,line.b.x,0f);assertEquals(.67f,line.b.y,0f)
        assertEquals(1,line.validSide)
        assertNull(FinishLineValidator.error(roi,line))
    }
    @Test fun lifecycleMachineStopsCleanlyWithoutEvents() {
        val machine=SessionLifecycleMachine();machine.ready();val token=machine.begin()
        assertTrue(machine.requestStop(token));assertTrue(machine.finishStop(token))
        assertEquals(SessionLifecycleState.COMPLETED,machine.state())
        assertFalse(machine.callbackMayCommit(token))
    }
    @Test fun lifecycleMachineAcceptsImmediateStopAndRejectsRepeatedStop() {
        val machine=SessionLifecycleMachine();machine.ready();val token=machine.begin()
        assertTrue(machine.requestStop(token));assertFalse(machine.requestStop(token))
        assertTrue(machine.finishStop(token));assertFalse(machine.finishStop(token))
    }
    @Test fun lifecycleMachineAllowsPendingPhotoWorkUntilStopCompletesThenFreezesIt() {
        val machine=SessionLifecycleMachine();machine.ready();val token=machine.begin()
        assertTrue(machine.requestStop(token))
        assertTrue(machine.callbackMayCommit(token)) // The bounded drain can finish pending JPEG work.
        assertTrue(machine.finishStop(token)) // Normal drain or watchdog freezes the generation.
        assertFalse(machine.callbackMayCommit(token))
    }
    @Test fun lifecycleMachineRejectsLateCallbacksAcrossConsecutiveSessions() {
        val machine=SessionLifecycleMachine();machine.ready();val first=machine.begin()
        assertTrue(machine.requestStop(first));assertTrue(machine.finishStop(first))
        val second=machine.begin()
        assertNotEquals(first,second);assertFalse(machine.callbackMayCommit(first));assertTrue(machine.callbackMayCommit(second))
    }
    @Test fun lifecycleWatchdogDeadlineIsFiniteAndFinalizationIsIdempotent() {
        val machine=SessionLifecycleMachine();machine.ready();val token=machine.begin()
        assertEquals(3_000L,StopDrainPolicy.WATCHDOG_MS)
        assertTrue(machine.requestStop(token))
        assertTrue(machine.finishStop(token)) // Represents watchdog completion after the bounded deadline.
        assertFalse(machine.finishStop(token))
        assertFalse(machine.callbackMayCommit(token))
    }
    @Test fun exactFixedFpsWinsOverContainingRanges() {
        val ranges = listOf(FpsRange(5, 30), FpsRange(15, 30), FpsRange(30, 30))
        assertEquals(FpsRange(30, 30), FpsRangeSelector.choose(30, ranges))
        assertEquals(FpsRange(15, 15), FpsRangeSelector.choose(15, listOf(FpsRange(5, 30), FpsRange(15, 30), FpsRange(15, 15))))
        assertNull(FpsRangeSelector.choose(null, ranges))
    }
    @Test fun fixedFpsUsesNarrowestContainingRangeThenClearFallback() {
        assertEquals(FpsRange(15, 20), FpsRangeSelector.choose(18, listOf(FpsRange(5, 30), FpsRange(15, 20))))
        assertEquals(FpsRange(30, 30), FpsRangeSelector.choose(60, listOf(FpsRange(15, 30), FpsRange(30, 30))))
        assertEquals("69.920 ms", formatMillis(69_920_000L))
        assertEquals("13.80", formatFps(13.8))
    }
    @Test fun ringLeaseProtectsSelectedBytesFromReuseUntilJpegFinishes() {
        val ring = FrameRingBuffer(100, 16)
        val first = ring.acquireBuffer(4)
        ring.add(frame(1, 0, 4).copy(bytes = first))
        ring.add(frame(2, 50, 4))
        val lease = ring.leaseNearest(0)!!
        ring.add(frame(3, 120, 4)) // Evicts the leased first frame.
        val duringLease = ring.acquireBuffer(4)
        assertNotSame(first, duringLease)
        lease.close()
        assertSame(first, ring.acquireBuffer(4))
    }
    @Test fun byteBufferLumaCopyUsesRowsAndHonorsPadding() {
        val y = java.nio.ByteBuffer.wrap(byteArrayOf(1, 2, 3, 99, 4, 5, 6, 99))
        val u = java.nio.ByteBuffer.wrap(byteArrayOf(0))
        val v = java.nio.ByteBuffer.wrap(byteArrayOf(0))
        val output = ByteArray(6)
        YuvCompact.copyInto(y, 4, 1, u, 1, 1, v, 1, 1, 3, 2, true, output)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6), output)
    }
    @Test fun percentilesAndIntervals() {
        val s = SpikeStatistics.summarize(listOf(10,20,30,40,50))!!
        assertEquals(30.0, s.mean, 0.0); assertEquals(10, s.min); assertEquals(50, s.max)
        assertEquals(30, s.p50); assertEquals(40, s.p95); assertEquals(40, s.p99)
        assertNull(SpikeStatistics.summarize(emptyList()))
    }
    @Test fun numericDetectionControlsValidateAndConvertFrameDuration() {
        assertEquals(55,NumericSettingPolicy.parseInteger("55",1,100))
        assertNull(NumericSettingPolicy.parseInteger("101",1,100))
        assertNull(NumericSettingPolicy.parseInteger("x",1,100))
        assertEquals(66.666,NumericSettingPolicy.confirmationMillis(2,30)!!,.001)
        assertEquals("33.495 ms",formatMillis(33_494_744.243))
    }
    @Test fun namedDetectionProfilesRemainSeparateFromPhotoProfiles() {
        val base=MotionConfig()
        assertEquals(base,DetectionProfiles.apply(DetectionProfile.BASE,base))
        assertEquals(base,DetectionProfiles.apply(DetectionProfile.INTERNO,base))
        assertEquals(base,DetectionProfiles.apply(DetectionProfile.ESTERNO,base))
        val tuned=base.copy(sensitivity=80,minimumAreaPercent=5)
        assertEquals(tuned,DetectionProfiles.apply(DetectionProfile.PERSONALIZZATO,tuned))
        assertEquals(PhotoProfile.RAPIDO,PhotoProfile.entries.first { it.name=="RAPIDO" })
    }
    @Test fun sessionArrivalRankingIsIndependentAndUsesCrossingTimestamp() {
        val first=ArrivalOrderPolicy.rank(listOf(ArrivalObservation(1,20,10,30,90,900),ArrivalObservation(2,10,10,30,40,5)))
        val second=ArrivalOrderPolicy.rank(listOf(ArrivalObservation(3,8,7,9,80,900)))
        assertEquals(listOf(2L,1L),first.map { it.id })
        assertEquals(1,second.single().rank)
    }
    @Test fun ringHonorsTimeAndByteLimitsAndTemporalSelection() {
        val ring = FrameRingBuffer(100, 16)
        val firstBuffer = ring.acquireBuffer(4); ring.add(frame(1,0,4).copy(bytes = firstBuffer)); ring.add(frame(2,50,4)); assertEquals(2, ring.size())
        assertEquals(2, ring.nearest(45)!!.frame.id); assertEquals(5, ring.nearest(45)!!.errorNs)
        ring.add(frame(3,120,4)); assertEquals(listOf(2L,3L), ring.snapshot().map { it.id })
        assertSame(firstBuffer, ring.acquireBuffer(4))
        ring.add(frame(4,130,6)); assertTrue(ring.bytesUsed <= 16); assertTrue(ring.size() <= 3)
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
