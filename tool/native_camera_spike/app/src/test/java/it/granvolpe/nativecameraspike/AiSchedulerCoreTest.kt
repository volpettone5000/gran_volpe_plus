package it.granvolpe.nativecameraspike

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AiSchedulerCoreTest {
    @Test fun legacyBusyAttemptConsumesRateTimestampButAcceptedOnlyDoesNot() {
        val legacy = AiSchedulerPolicy.admit(AiSchedulerMode.LEGACY_26, 100, 0, 50, true)
        val acceptedOnly = AiSchedulerPolicy.admit(AiSchedulerMode.ACCEPTED_ONLY, 100, 0, 50, true)
        assertEquals("busy", legacy.reason); assertEquals(100, legacy.nextLastAcceptedNs)
        assertEquals("busy", acceptedOnly.reason); assertEquals(0, acceptedOnly.nextLastAcceptedNs)
        assertEquals("rate", AiSchedulerPolicy.admit(AiSchedulerMode.LEGACY_26, 120, legacy.nextLastAcceptedNs, 50, false).reason)
        assertTrue(AiSchedulerPolicy.admit(AiSchedulerMode.ACCEPTED_ONLY, 120, acceptedOnly.nextLastAcceptedNs, 50, false).accepted)
    }

    @Test fun latestSlotKeepsOnlyNewestOwnedFrameAndReturnsReplacedBuffer() {
        val slot = LatestFrameSlot<String>()
        assertNull(slot.replace("frame-1"))
        assertEquals("frame-1", slot.replace("frame-2"))
        assertEquals("frame-2", slot.replace("frame-3"))
        assertTrue(slot.hasPending())
        assertEquals("frame-3", slot.take())
        assertFalse(slot.hasPending())
        assertNull(slot.clear())
    }

    @Test fun latestSlotClearReleasesPendingFrameOnStop() {
        val slot = LatestFrameSlot<ByteArray>()
        slot.replace(ByteArray(16))
        assertEquals(16, slot.clear()!!.size)
        assertNull(slot.take())
    }

    @Test fun slowWorkerDoesNotBlockAnalyzerLatestFrameReplacement() {
        val slot = LatestFrameSlot<Int>()
        val workerStarted = CountDownLatch(1)
        val allowWorker = CountDownLatch(1)
        var consumed = -1
        val worker = Thread {
            workerStarted.countDown()
            allowWorker.await()
            consumed = requireNotNull(slot.take())
        }
        worker.start()
        slot.replace(1)
        assertTrue(workerStarted.await(1, TimeUnit.SECONDS))
        assertEquals(1, slot.replace(2))
        assertEquals(2, slot.replace(3))
        assertTrue("worker must still be blocked while analyzer publishes", allowWorker.count == 1L)
        allowWorker.countDown()
        worker.join(1_000)
        assertEquals(3, consumed)
    }
}
