package it.granvolpe.nativecameraspike

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ReplayLabEndToEndTest {
    @Test fun validatesArchiveRunsAllVariantsAndRendersOfflineY() {
        val root=createTempDir(prefix="replay-e2e-");val recording=File(root,"recording")
        val config="""{"sessionId":"replay-e2e","geometry":{"finishLineA":[0.1,0.5],"finishLineB":[0.9,0.5],"validSide":-1},"aiTrackingConfig":{"visualTrackingEnabled":false}}"""
        val recorder=ContinuousReplayRecorder(recording,"replay-e2e",30,false,config)
        val source=ByteBuffer.wrap(ByteArray(16*8) { ((it*11)%255).toByte() })
        repeat(4) { i->
            recorder.recordY(source,16,1,16,8,ReplayFrameMetadata(i.toLong(),1_000_000_000L+i*33_333_333L,16,8,NormalizedCrop(0f,0f,1f,1f),0,
                AffineCoordinateTransform(1f,0f,0f,0f,1f,0f)))
        }
        recorder.recordJsonLine("detections.jsonl","""{"frameId":2,"sourceTimestampNs":1066666666,"completionElapsedRealtimeNs":9000,"sourceWidth":16,"sourceHeight":8,"previewToImage":[1,0,0,0,1,0],"rawDetectionCount":1,"detections":[{"classCategoryId":1,"confidence":0.9,"box":[0.2,0.2,0.4,0.7],"disposition":"CANDIDATE","reason":"test"}]}""",1)
        recorder.finish();assertTrue("replay writer did not finish within 30 s",recorder.awaitFinished(30_000))
        File(root,"session.json").writeText("""{"sessionId":"replay-e2e","events":[]}""")
        val archive=File(root,"replay.zip")
        ZipOutputStream(archive.outputStream()).use { zip->
            zip.putNextEntry(ZipEntry("session.json"));File(root,"session.json").inputStream().use { it.copyTo(zip) };zip.closeEntry()
            recording.walkTopDown().filter { it.isFile }.forEach { file->zip.putNextEntry(ZipEntry("replay/${file.relativeTo(recording).invariantSeparatorsPath}"));file.inputStream().use { it.copyTo(zip) };zip.closeEntry() }
        }
        val output=File(root,"result")
        val result=ReplayLab.run(archive,output,0.0,1.0)
        assertEquals(12,result.variants.size);assertEquals(4,result.yFrameCount);assertEquals(1,result.inferenceBatches)
        assertTrue(File(output,"report.md").isFile);assertTrue(File(output,"events.csv").isFile);assertTrue(File(output,"report.json").isFile)
        assertTrue(File(output,"visualization").listFiles().orEmpty().any { it.extension=="ppm" })
        System.getenv("REPLAY_TEST_KEEP_DIR")?.let { keep->val dest=File(keep,"synthetic-replay.zip");dest.parentFile?.mkdirs();archive.copyTo(dest,true) }
        root.deleteRecursively()
    }
}
