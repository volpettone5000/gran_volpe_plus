package it.granvolpe.nativecameraspike

import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer

class ContinuousReplayRecorderTest {
    @Test fun estimatesBoundedStorageIncludingRgbAndMetadata() {
        val yOnly=ReplayRecordingEstimate.calculate(120)
        val withRgb=ReplayRecordingEstimate.calculate(120,15,includeRgb=true)
        val color15=ReplayRecordingEstimate.calculate(120,colorFps=15,includeColor=true)
        assertEquals(207_360_000L,yOnly.yBytes)
        assertTrue(withRgb.totalBytes>yOnly.totalBytes)
        assertTrue(withRgb.totalBytes>REPLAY_RECORDER_MAX_BYTES)
        assertEquals(155_520_000L,color15.colorBytes)
        assertTrue(color15.totalBytes<REPLAY_RECORDER_MAX_BYTES)
    }

    @Test fun writesDownsampledFramesAndRoundTripsMetadataInOrder() {
        val dir=createTempDir(prefix="replay-y-")
        val recorder=ContinuousReplayRecorder(dir,"session-test",30,false)
        val src=ByteArray(16*8) { (it and 255).toByte() }
        val metadata=ReplayFrameMetadata(7,1_000_000_000,16,8,NormalizedCrop(0f,0f,1f,1f),90,
            AffineCoordinateTransform(1f,0f,0f,0f,1f,0f))
        repeat(3) { recorder.recordY(ByteBuffer.wrap(src),16,1,16,8,metadata.copy(frameId=7L+it,sensorTimestampNs=1_000_000_000L+it*33_333_333L)) }
        recorder.finish();assertTrue(recorder.awaitFinished())
        assertEquals(3,recorder.status().framesWritten)
        assertEquals(3L*REPLAY_Y_WIDTH*REPLAY_Y_HEIGHT,File(dir,"frames_y.bin").length())
        DataInputStream(File(dir,"frame_index.bin").inputStream()).use { input ->
            assertEquals(0x47565949,input.readInt());assertEquals(1,input.readInt());assertEquals(320,input.readInt());assertEquals(180,input.readInt())
            assertEquals(7L,input.readLong());assertEquals(1_000_000_000L,input.readLong());assertEquals(16,input.readInt());assertEquals(8,input.readInt());assertEquals(90,input.readInt())
        }
        assertTrue(File(dir,"manifest.json").readText().contains("\"complete\":true"))
        dir.deleteRecursively()
    }

    @Test fun capsQueueAndFinishesWithoutBlockingProducer() {
        val dir=createTempDir(prefix="replay-q-")
        val recorder=ContinuousReplayRecorder(dir,"session-pressure",30,false,queueCapacity=2)
        val src=ByteBuffer.wrap(ByteArray(16*8))
        repeat(100) { recorder.recordY(src,16,1,16,8,ReplayFrameMetadata(it.toLong(),1_000_000_000L+it,16,8,NormalizedCrop(0f,0f,1f,1f),0,null)) }
        assertTrue(recorder.status().framesLost>=0)
        recorder.finish();assertTrue(recorder.awaitFinished(20_000));assertFalse(recorder.status().recording)
        dir.deleteRecursively()
    }

    @Test fun i420RoundTripCarriesSourceIdentityGeometryAndCrc() {
        val frameBytes=ByteArray(REPLAY_COLOR_FRAME_BYTES) { (it*31).toByte() }
        val frame=ReplayColorFrame("session-color",42,987_654_321L,123_000_000L,1280,720,90,
            NormalizedCrop(.1f,.2f,.9f,.8f),AffineCoordinateTransform(1f,0f,.1f,0f,1f,.2f),20L,frameBytes,ReplayColorFrameCodec.crc32(frameBytes))
        val file=File(createTempDir(prefix="color-roundtrip-"),"frames.bin")
        DataOutputStream(file.outputStream()).use { out->ReplayColorFrameCodec.writeHeader(out);ReplayColorFrameCodec.writeFrame(out,frame) }
        DataInputStream(file.inputStream()).use { input->
            ReplayColorFrameCodec.readHeader(input)
            val decoded=requireNotNull(ReplayColorFrameCodec.readFrame(input,20L))
            assertEquals("session-color",decoded.sessionId);assertEquals(42L,decoded.frameId)
            assertEquals(987_654_321L,decoded.sensorTimestampNs);assertEquals(90,decoded.rotationDegrees)
            assertEquals(frame.crop,decoded.crop);assertArrayEquals(frameBytes,decoded.payload)
            assertNull(ReplayColorFrameCodec.readFrame(input))
        }
        file.parentFile?.deleteRecursively()
    }

    @Test fun colorCopyHonorsPaddedRowsAndNonUnitChromaStride() {
        val width=8;val height=4;val y=ByteArray(4*11);val u=ByteArray(2*9);val v=ByteArray(2*10)
        for(row in 0 until height)for(x in 0 until width)y[row*11+x]=(row*10+x).toByte()
        for(row in 0 until 2)for(x in 0 until 4){u[row*9+x*2]=(40+row*4+x).toByte();v[row*10+x*2]=(80+row*4+x).toByte()}
        val out=ByteArray(REPLAY_COLOR_FRAME_BYTES)
        ReplayColorFrameCodec.copyI420(ByteBuffer.wrap(y),11,1,ByteBuffer.wrap(u),9,2,ByteBuffer.wrap(v),10,2,width,height,out)
        assertEquals(y[0],out[0]);assertEquals(y[3*11+7],out[(REPLAY_COLOR_HEIGHT-1)*REPLAY_COLOR_WIDTH+REPLAY_COLOR_WIDTH-1])
        val chroma=REPLAY_COLOR_WIDTH*REPLAY_COLOR_HEIGHT
        assertEquals(u[0],out[chroma]);assertEquals(v[0],out[chroma+REPLAY_COLOR_WIDTH/2*REPLAY_COLOR_HEIGHT/2])
    }

    @Test fun colorSamplingIsIndependentAndWritesSynchronizedFrameIdWithManifestHash() {
        val dir=createTempDir(prefix="replay-color-")
        val recorder=ContinuousReplayRecorder(dir,"session-color",30,false,includeColorFrames=true,colorFps=10)
        val y=ByteBuffer.wrap(ByteArray(320*180));val u=ByteBuffer.wrap(ByteArray(160*90));val v=ByteBuffer.wrap(ByteArray(160*90))
        fun meta(id:Long)=ReplayFrameMetadata(id,1_000_000_000L+id*33_333_333L,320,180,NormalizedCrop(0f,0f,1f,1f),90,
            AffineCoordinateTransform(1f,0f,0f,0f,1f,0f),"session-color")
        assertTrue(recorder.recordY(y,320,1,320,180,meta(1)))
        assertTrue(recorder.recordColor(y,320,1,u,160,1,v,160,1,320,180,meta(1),0L))
        assertTrue(recorder.recordY(y,320,1,320,180,meta(2)))
        assertFalse(recorder.recordColor(y,320,1,u,160,1,v,160,1,320,180,meta(2),99_999_999L))
        assertTrue(recorder.recordY(y,320,1,320,180,meta(4)))
        assertTrue(recorder.recordColor(y,320,1,u,160,1,v,160,1,320,180,meta(4),100_000_000L))
        recorder.finish();assertTrue(recorder.awaitFinished(20_000))
        assertEquals(2,recorder.status().colorFramesWritten)
        assertEquals(3L,recorder.status().colorFramesAvailable)
        assertEquals(2L,recorder.status().colorFramesEligible)
        assertEquals(1L,recorder.status().colorSkippedBySchedule)
        assertEquals(0L,recorder.status().colorLostBackpressure)
        assertEquals(0L,recorder.status().colorCopyErrors)
        val index=File(dir,"color_index.jsonl").readLines()
        assertEquals(2,index.size);assertTrue(index[0].contains("\"frameId\":1"));assertTrue(index[1].contains("\"frameId\":4"))
        val manifest=File(dir,"manifest.json").readText();assertTrue(manifest.contains("\"framesColor\":2"));assertTrue(manifest.contains("\"complete\":true"))
        assertTrue(manifest.contains("\"colorFramesAvailable\":3"));assertTrue(manifest.contains("\"colorFramesEligible\":2"))
        val colorFile=File(dir,"frames_color_i420.bin")
        DataInputStream(colorFile.inputStream()).use { input->
            ReplayColorFrameCodec.readHeader(input)
            assertEquals(1L,requireNotNull(ReplayColorFrameCodec.readFrame(input)).frameId)
            assertEquals(4L,requireNotNull(ReplayColorFrameCodec.readFrame(input)).frameId)
        }
        dir.deleteRecursively()
    }

    @Test fun corruptedColorPayloadFailsCrcVerification() {
        val dir=createTempDir(prefix="color-corrupt-");val file=File(dir,"frames.bin")
        val payload=ByteArray(REPLAY_COLOR_FRAME_BYTES)
        val frame=ReplayColorFrame("s",1,2,3,320,180,0,NormalizedCrop(0f,0f,1f,1f),null,20,payload,0)
        DataOutputStream(file.outputStream()).use { ReplayColorFrameCodec.writeHeader(it);ReplayColorFrameCodec.writeFrame(it,frame) }
        val bytes=file.readBytes();bytes[bytes.lastIndex]=1;file.writeBytes(bytes)
        DataInputStream(file.inputStream()).use { input->ReplayColorFrameCodec.readHeader(input);assertThrows(IllegalArgumentException::class.java){ReplayColorFrameCodec.readFrame(input)} }
        dir.deleteRecursively()
    }

    @Test fun earlyStopDrainsCurrentWriterAndConsecutiveSessionsRemainIsolated() {
        val root=createTempDir(prefix="replay-consecutive-")
        val y=ByteBuffer.wrap(ByteArray(320*180));val u=ByteBuffer.wrap(ByteArray(160*90));val v=ByteBuffer.wrap(ByteArray(160*90))
        fun record(recorder:ContinuousReplayRecorder,id:Long,elapsedNs:Long) {
            val metadata=ReplayFrameMetadata(id,2_000_000_000L+id*33_333_333L,320,180,NormalizedCrop(0f,0f,1f,1f),0,null,recorder.sessionId)
            assertTrue(recorder.recordY(y,320,1,320,180,metadata))
            recorder.recordColor(y,320,1,u,160,1,v,160,1,320,180,metadata,elapsedNs)
            Thread.sleep(25)
        }
        val firstDir=File(root,"first");val first=ContinuousReplayRecorder(firstDir,"session-first",120,false,queueCapacity=16,includeColorFrames=true,colorFps=10)
        repeat(4) { record(first,it.toLong(),it*100_000_000L) }
        first.finish()
        assertTrue("early STOP must drain and complete",first.awaitFinished(20_000))
        val secondDir=File(root,"second");val second=ContinuousReplayRecorder(secondDir,"session-second",120,false,queueCapacity=16,includeColorFrames=true,colorFps=10)
        repeat(2) { record(second,(100+it).toLong(),it*100_000_000L) }
        second.finish()
        assertTrue(second.awaitFinished(20_000))
        val firstManifest=File(firstDir,"manifest.json").readText()
        val secondManifest=File(secondDir,"manifest.json").readText()
        assertTrue(firstManifest.contains("\"sessionId\":\"session-first\""));assertTrue(secondManifest.contains("\"sessionId\":\"session-second\""))
        assertTrue(firstManifest.contains("\"complete\":true"));assertTrue(secondManifest.contains("\"complete\":true"))
        assertEquals(4,first.status().framesWritten);assertEquals(2,second.status().framesWritten)
        assertTrue(first.status().colorFramesWritten>0);assertTrue(second.status().colorFramesWritten>0)
        assertEquals(first.status().colorFramesEligible,first.status().colorFramesWritten+first.status().colorLostBackpressure+first.status().colorCopyErrors)
        assertEquals(second.status().colorFramesEligible,second.status().colorFramesWritten+second.status().colorLostBackpressure+second.status().colorCopyErrors)
        assertTrue(File(firstDir,"color_index.jsonl").readText().contains("session-first"))
        assertFalse(File(firstDir,"color_index.jsonl").readText().contains("session-second"))
        assertTrue(File(secondDir,"color_index.jsonl").readText().contains("session-second"))
        root.deleteRecursively()
    }
}
