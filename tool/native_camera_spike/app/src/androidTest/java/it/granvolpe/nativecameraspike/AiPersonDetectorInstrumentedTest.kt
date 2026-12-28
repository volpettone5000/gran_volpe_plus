package it.granvolpe.nativecameraspike

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class AiPersonDetectorInstrumentedTest {
    @Test fun bundledModelRunsOfflineOnSyntheticYuvFrame() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val latch = CountDownLatch(1)
        var delivered: AiFrameResult? = null
        AiPersonDetector(context, onResult = { delivered = it; latch.countDown() }).use { detector ->
            detector.inferenceHz = 15
            val w = 320; val h = 240
            val nv21 = ByteArray(w * h * 3 / 2)
            java.util.Arrays.fill(nv21, 0, w * h, 100.toByte())
            java.util.Arrays.fill(nv21, w * h, nv21.size, 128.toByte())
            detector.submitNv21(nv21, w, h, 123_456_789L, 42L,
                AffineCoordinateTransform(1f, 0f, 0f, 0f, 1f, 0f), w, h)
            assertTrue("model inference callback timed out", latch.await(15, TimeUnit.SECONDS))
        }
        assertEquals(42L, delivered?.frameId)
        assertEquals(123_456_789L, delivered?.timestampNs)
        assertEquals(320, delivered?.sourceWidth)
    }
}
