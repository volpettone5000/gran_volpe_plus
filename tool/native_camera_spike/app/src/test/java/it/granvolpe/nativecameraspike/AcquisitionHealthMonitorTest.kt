package it.granvolpe.nativecameraspike

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AcquisitionHealthMonitorTest {
    @Test fun stableThirtyFpsTransitionsToGreenAfterWarmupAndHysteresis() {
        val monitor = AcquisitionHealthMonitor()
        monitor.start(0L)
        for (frame in 0L..300L) monitor.onCallback(frame * 33_333_333L)
        val snapshot = monitor.snapshot(10_000_000_000L)
        assertEquals(AcquisitionHealthState.GREEN, snapshot.state)
        assertTrue(snapshot.measuredFps >= 24.0)
        assertTrue("warm-up must not pollute minimum FPS", snapshot.minimumFps >= 24.0)
    }

    @Test fun degradedRatesBecomeYellowAndRedOnlyAfterThreeSeconds() {
        val yellow = AcquisitionHealthMonitor()
        yellow.start(0L)
        for (frame in 0L..70L) yellow.onCallback(frame * 50_000_000L)
        assertEquals(AcquisitionHealthState.WARMING, yellow.snapshot(3_500_000_000L).state)
        for (frame in 71L..110L) yellow.onCallback(frame * 50_000_000L)
        assertEquals(AcquisitionHealthState.YELLOW, yellow.snapshot(5_500_000_000L).state)

        val red = AcquisitionHealthMonitor()
        red.start(0L)
        for (frame in 0L..70L) red.onCallback(frame * 100_000_000L)
        assertEquals(AcquisitionHealthState.RED, red.snapshot(9_000_000_000L).state)
        red.noteCrossing(9_100_000_000L)
        assertEquals(1L, red.snapshot(9_100_000_000L).eventsDuringDegraded)
    }

    @Test fun silentCallbackStallIsDetectedAndRecoveryIsAutomatic() {
        val monitor = AcquisitionHealthMonitor()
        monitor.start(0L)
        for (frame in 0L..119L) monitor.onCallback(frame * 33_333_333L)
        val stalled = monitor.poll(5_100_000_000L)
        assertEquals(AcquisitionHealthState.STALLED, stalled.state)
        assertEquals(1, stalled.stallCount)
        for (frame in 0L..150L) monitor.onCallback(5_200_000_000L + frame * 33_333_333L)
        assertEquals(AcquisitionHealthState.GREEN, monitor.poll(10_250_000_000L).state)
    }

    @Test fun voluntaryStopNeverCreatesAStallWarning() {
        val monitor = AcquisitionHealthMonitor()
        monitor.start(0L)
        monitor.onCallback(2_100_000_000L)
        val stopped = monitor.stop(4_000_000_000L)
        assertEquals(AcquisitionHealthState.STOPPED, stopped.state)
        assertEquals(0, stopped.stallCount)
        assertTrue(stopped.transitions.none { it.state == AcquisitionHealthState.STALLED })
    }

    @Test fun callbackStreamStaysSeparateFromSlowAiWork() {
        val monitor = AcquisitionHealthMonitor()
        monitor.start(0L)
        // AI may complete at 5 Hz while ImageAnalysis callbacks continue at 30 Hz.
        for (frame in 0L..300L) monitor.onCallback(frame * 33_333_333L)
        val acquisition = monitor.snapshot(10_000_000_000L)
        assertEquals(AcquisitionHealthState.GREEN, acquisition.state)
        assertTrue(acquisition.measuredFps >= 24.0)
    }
}
