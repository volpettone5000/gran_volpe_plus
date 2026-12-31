package it.granvolpe.nativecameraspike

import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max

const val REPLAY_Y_WIDTH = 320
const val REPLAY_Y_HEIGHT = 180
const val REPLAY_RGB_INPUT_BYTES = 300 * 300 * 3
const val REPLAY_RECORDER_MAX_BYTES = 512L * 1024L * 1024L

data class ReplayRecordingEstimate(val seconds:Int,val inferenceHz:Int,val yBytes:Long,val rgbBytes:Long,val metadataReserveBytes:Long,
                                   val colorBytes:Long=0L,val colorFps:Int=0) {
    val totalBytes:Long get()=yBytes+rgbBytes+colorBytes+metadataReserveBytes
    val totalMiB:Double get()=totalBytes / (1024.0*1024.0)
    companion object {
        fun calculate(seconds:Int,inferenceHz:Int=15,includeRgb:Boolean=false,colorFps:Int=0,includeColor:Boolean=false):ReplayRecordingEstimate {
            require(seconds in setOf(30,60,120));require(inferenceHz in 1..15)
            require(colorFps in setOf(0,10,15,30));require(!includeColor || colorFps>0)
            val y=REPLAY_Y_WIDTH.toLong()*REPLAY_Y_HEIGHT*30*seconds
            val rgb=if(includeRgb) REPLAY_RGB_INPUT_BYTES.toLong()*inferenceHz*seconds else 0L
            val color=if(includeColor) REPLAY_COLOR_FRAME_BYTES.toLong()*colorFps*seconds else 0L
            return ReplayRecordingEstimate(seconds,inferenceHz,y,rgb,max(1L*1024*1024,(y+rgb+color)/100),color,colorFps)
        }
    }
}

data class ReplayFrameMetadata(
    val frameId:Long,val sensorTimestampNs:Long,val sourceWidth:Int,val sourceHeight:Int,
    val crop:NormalizedCrop,val rotationDegrees:Int,val previewToImage:AffineCoordinateTransform?,val sessionId:String="",
    val previewWidth:Int=0,val previewHeight:Int=0
)

data class ReplayRecordingStatus(
    val sessionId:String,val recording:Boolean,val durationNs:Long,val targetDurationNs:Long,
    val framesWritten:Long,val aiInputsWritten:Long,val diagnosticsWritten:Long,val framesLost:Long,
    val bytesWritten:Long,val error:String?,val directory:File,val detectionsWritten:Long=0,
    val colorFramesWritten:Long=0,val colorFramesLost:Long=0,val queueBackpressure:Long=0,
    val colorFramesAvailable:Long=0,val colorFramesEligible:Long=0,val colorSkippedBySchedule:Long=0,
    val colorDeadlinesMissed:Long=0,val colorLostBackpressure:Long=0,val colorCopyErrors:Long=0,val complete:Boolean=false,
    val yFramesAvailable:Long=0,val yFramesLost:Long=0
)

/**
 * Bounded, sequential, uncompressed replay writer. CameraX never waits for disk I/O.
 * Pixel pools are bounded; color buffers are allocated only for a color-enabled session.
 */
class ContinuousReplayRecorder(
    val directory:File,
    val sessionId:String,
    val durationSeconds:Int,
    includeRgbInputs:Boolean,
    configurationJson:String="{}",
    private val queueCapacity:Int=8,
    includeColorFrames:Boolean=false,
    private val colorFps:Int=0,
    private val onFinished:(ReplayRecordingStatus)->Unit={}
):AutoCloseable {
    private sealed interface Record {
        data class Y(val buffer:ByteArray,val metadata:ReplayFrameMetadata):Record
        data class Rgb(val buffer:ByteArray,val frameId:Long,val timestampNs:Long):Record
        data class Color(val buffer:ByteArray,val metadata:ReplayFrameMetadata,val elapsedNs:Long,val index:Long):Record
        data class JsonLine(val name:String,val value:String,val detections:Int):Record
    }
    private val queue=ArrayBlockingQueue<Record>(queueCapacity)
    private val yBuffers=ArrayBlockingQueue<ByteArray>(4).apply { repeat(4) { add(ByteArray(REPLAY_Y_WIDTH*REPLAY_Y_HEIGHT)) } }
    private val rgbBuffers=ArrayBlockingQueue<ByteArray>(2).apply { repeat(2) { add(ByteArray(REPLAY_RGB_INPUT_BYTES)) } }
    private val colorBuffers=ArrayBlockingQueue<ByteArray>(2).apply { if(includeColorFrames) repeat(2) { add(ByteArray(REPLAY_COLOR_FRAME_BYTES)) } }
    private val includeRgb=includeRgbInputs
    private val includeColor=includeColorFrames
    private val targetNs=durationSeconds*1_000_000_000L
    private val writtenFrames=AtomicLong();private val writtenRgb=AtomicLong();private val writtenColor=AtomicLong();private val colorLost=AtomicLong()
    private val yAvailable=AtomicLong();private val yLost=AtomicLong()
    private val writtenJson=AtomicLong();private val writtenDetections=AtomicLong();private val lostFrames=AtomicLong();private val backpressure=AtomicLong();private val bytes=AtomicLong()
    private val colorAvailable=AtomicLong();private val colorEligible=AtomicLong();private val colorSkipped=AtomicLong();private val colorMissedDeadlines=AtomicLong()
    private val colorBackpressure=AtomicLong();private val colorCopyErrors=AtomicLong()
    private val reservedBytes=AtomicLong()
    private val firstTimestamp=AtomicLong(0);private val lastTimestamp=AtomicLong(0);private val accepting=AtomicReference(true);private val error=AtomicReference<String?>(null)
    private val colorSampler=CumulativeColorSampler(1_000_000_000L/colorFps.coerceAtLeast(1));private val nextColorIndex=AtomicLong()
    private val startWallMs=System.currentTimeMillis()
    @Volatile private var finished=false
    private val yFile=File(directory,"frames_y.bin");private val indexFile=File(directory,"frame_index.bin")
    private val rgbFile=File(directory,"ai_inputs.bin")
    private val colorFile=File(directory,"frames_color_i420.bin");private val colorIndexFile=File(directory,"color_index.jsonl")

    init {
        require(durationSeconds in setOf(30,60,120));require(queueCapacity in 2..16);require(sessionId.isNotBlank())
        require(colorFps in setOf(0,10,15,30));require(!includeColor || colorFps>0)
        require(ReplayRecordingEstimate.calculate(durationSeconds,includeRgb=includeRgbInputs,colorFps=colorFps,includeColor=includeColor).totalBytes<=REPLAY_RECORDER_MAX_BYTES) { "Estimated recording exceeds 512 MiB; reduce color FPS or select a shorter duration" }
        require(directory.mkdirs() || directory.isDirectory) { "Cannot create replay directory" }
        File(directory,"configuration.json").writeText(configurationJson);bytes.set(configurationJson.toByteArray(Charsets.UTF_8).size.toLong())
        File(directory,"manifest.incomplete.json").writeText("{\"schemaVersion\":2,\"sessionId\":\"${escape(sessionId)}\",\"complete\":false,\"recoverable\":true}")
        Thread(::writeLoop,"granvolpe-replay-writer").apply { isDaemon=true;start() }
    }

    val recording:Boolean get()=accepting.get() && !finished
    fun status():ReplayRecordingStatus {
        val first=firstTimestamp.get();val lastDuration=if(first==0L) 0L else minOf(targetNs,(lastTimestamp.get()-first).coerceAtLeast(0L))
        return ReplayRecordingStatus(sessionId,recording,lastDuration,targetNs,writtenFrames.get(),writtenRgb.get(),writtenJson.get(),lostFrames.get(),bytes.get(),error.get(),directory,
            colorFramesWritten=writtenColor.get(),colorFramesLost=colorLost.get(),queueBackpressure=backpressure.get(),
            colorFramesAvailable=colorAvailable.get(),colorFramesEligible=colorEligible.get(),colorSkippedBySchedule=colorSkipped.get(),
            colorDeadlinesMissed=colorMissedDeadlines.get(),colorLostBackpressure=colorBackpressure.get(),colorCopyErrors=colorCopyErrors.get(),complete=finished && error.get()==null,
            yFramesAvailable=yAvailable.get(),yFramesLost=yLost.get())
    }

    /** Copies nearest-neighbour Y into a pooled 320x180 slot; queue or disk pressure drops diagnostics. */
    fun recordY(source:ByteBuffer,rowStride:Int,pixelStride:Int,width:Int,height:Int,metadata:ReplayFrameMetadata):Boolean {
        if(!recording)return false
        yAvailable.incrementAndGet()
        val first=firstTimestamp.get()
        if(first==0L)firstTimestamp.compareAndSet(0,metadata.sensorTimestampNs)
        val actualFirst=firstTimestamp.get()
        if(metadata.sensorTimestampNs-actualFirst>=targetNs) { finish();return false }
        lastTimestamp.set(metadata.sensorTimestampNs)
        val slot=yBuffers.poll() ?: run { yLost.incrementAndGet();lostFrames.incrementAndGet();return false }
        try {
            val input=source.duplicate();val base=input.position()
            for(y in 0 until REPLAY_Y_HEIGHT) {
                val sy=(y.toLong()*height/REPLAY_Y_HEIGHT).toInt().coerceIn(0,height-1)
                for(x in 0 until REPLAY_Y_WIDTH) {
                    val sx=(x.toLong()*width/REPLAY_Y_WIDTH).toInt().coerceIn(0,width-1)
                    slot[y*REPLAY_Y_WIDTH+x]=input.get(base+sy*rowStride+sx*pixelStride)
                }
            }
            if(!offer(Record.Y(slot,metadata.copy(sessionId=sessionId)),slot.size+73L)) { yBuffers.offer(slot);yLost.incrementAndGet();return false }
            return true
        } catch(t:Throwable) { yBuffers.offer(slot);error.compareAndSet(null,"Y copy ${t.javaClass.simpleName}: ${t.message}");yLost.incrementAndGet();lostFrames.incrementAndGet();return false }
    }

    /** Samples source color independently of AI admission, copying to a pooled 320x180 I420 slot. */
    fun recordColor(
        y:ByteBuffer,yRow:Int,yPixel:Int,u:ByteBuffer,uRow:Int,uPixel:Int,v:ByteBuffer,vRow:Int,vPixel:Int,
        width:Int,height:Int,metadata:ReplayFrameMetadata,elapsedRealtimeNs:Long
    ):Boolean {
        if(!includeColor || !recording)return false
        colorAvailable.incrementAndGet()
        val decision=colorSampler.sample(elapsedRealtimeNs)
        if(!decision.eligible) { colorSkipped.incrementAndGet();return false }
        colorEligible.incrementAndGet();colorMissedDeadlines.addAndGet(decision.skippedDeadlines)
        val slot=colorBuffers.poll() ?: run { colorLost.incrementAndGet();colorBackpressure.incrementAndGet();lostFrames.incrementAndGet();backpressure.incrementAndGet();return false }
        try {
            ReplayColorFrameCodec.copyI420(y,yRow,yPixel,u,uRow,uPixel,v,vRow,vPixel,width,height,slot)
            val record=Record.Color(slot,metadata.copy(sessionId=sessionId),elapsedRealtimeNs,nextColorIndex.getAndIncrement())
            if(!offer(record,slot.size+160L)) { colorBuffers.offer(slot);colorLost.incrementAndGet();colorBackpressure.incrementAndGet();return false }
            return true
        } catch(t:Throwable) {
            colorBuffers.offer(slot);colorLost.incrementAndGet();colorCopyErrors.incrementAndGet();lostFrames.incrementAndGet()
            error.compareAndSet(null,"Color copy ${t.javaClass.simpleName}: ${t.message}");return false
        }
    }

    /** Input is exactly the 300x300x3 RGB tensor buffer passed to TFLite. */
    fun recordAiInput(frameId:Long,timestampNs:Long,input:ByteBuffer):Boolean {
        if(!includeRgb || !recording)return false
        val slot=rgbBuffers.poll() ?: run { lostFrames.incrementAndGet();return false }
        try {
            val duplicate=input.duplicate();duplicate.rewind()
            if(duplicate.remaining()<REPLAY_RGB_INPUT_BYTES)throw IllegalArgumentException("RGB input shorter than model tensor")
            duplicate.get(slot,0,REPLAY_RGB_INPUT_BYTES)
            if(!offer(Record.Rgb(slot,frameId,timestampNs),slot.size+20L)) { rgbBuffers.offer(slot);return false }
            return true
        } catch(t:Throwable) { rgbBuffers.offer(slot);error.compareAndSet(null,"RGB copy ${t.javaClass.simpleName}: ${t.message}");lostFrames.incrementAndGet();return false }
    }

    /** JSON Lines are copied into a bounded queue and written on the same sequential worker. */
    fun recordJsonLine(name:String,json:String,detectionCount:Int=0):Boolean {
        if(name !in setOf("detections.jsonl","tracking.jsonl","crossings.jsonl"))return false
        if(!recording)return false
        val line=json.trimEnd()+'\n'
        if(!offer(Record.JsonLine(name,line,detectionCount.coerceAtLeast(0)),line.toByteArray(Charsets.UTF_8).size.toLong()))return false
        return true
    }

    private fun offer(record:Record,estimatedBytes:Long):Boolean=synchronized(accepting) {
        if(!accepting.get()) { lostFrames.incrementAndGet();return@synchronized false }
        if(bytes.get()+reservedBytes.get()+estimatedBytes>REPLAY_RECORDER_MAX_BYTES) {
            error.compareAndSet(null,"Hard recording limit 512 MiB reached; diagnostic frames stopped")
            accepting.set(false);lostFrames.incrementAndGet();return@synchronized false
        }
        reservedBytes.addAndGet(estimatedBytes)
        if(queue.offer(record)) true else { reservedBytes.addAndGet(-estimatedBytes);lostFrames.incrementAndGet();backpressure.incrementAndGet();false }
    }

    /** Non-blocking for STOP/UI; writer drains queued records and then writes completion manifest. */
    fun finish() { synchronized(accepting) { accepting.set(false) } }
    override fun close()=finish()
    fun awaitFinished(timeoutMs:Long=10_000):Boolean {
        val deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while(!finished && System.nanoTime()<deadline) Thread.sleep(5)
        return finished
    }

    private fun writeLoop() {
        val index=DataOutputStream(BufferedOutputStream(FileOutputStream(indexFile)))
        val yOut=DataOutputStream(BufferedOutputStream(FileOutputStream(yFile)))
        val rgbOut=DataOutputStream(BufferedOutputStream(FileOutputStream(rgbFile)))
        val colorOut=DataOutputStream(BufferedOutputStream(FileOutputStream(colorFile)))
        val colorIndex=FileOutputStream(colorIndexFile).bufferedWriter(Charsets.UTF_8)
        val detections=DataOutputStream(BufferedOutputStream(FileOutputStream(File(directory,"detections.jsonl"))))
        val tracking=DataOutputStream(BufferedOutputStream(FileOutputStream(File(directory,"tracking.jsonl"))))
        val crossings=DataOutputStream(BufferedOutputStream(FileOutputStream(File(directory,"crossings.jsonl"))))
        try {
            directory.mkdirs()
            index.writeInt(0x47565949);index.writeInt(1);index.writeInt(REPLAY_Y_WIDTH);index.writeInt(REPLAY_Y_HEIGHT)
            rgbOut.writeInt(0x47565247);rgbOut.writeInt(1);rgbOut.writeInt(300);rgbOut.writeInt(300);rgbOut.writeInt(3)
            ReplayColorFrameCodec.writeHeader(colorOut)
            bytes.addAndGet(56)
            var colorOffset=20L
            while(true) {
                val record=queue.poll(50,TimeUnit.MILLISECONDS)
                if(record==null) { if(!accepting.get() && queue.isEmpty())break;continue }
                when(record) {
                    is Record.Y -> try {
                        val m=record.metadata
                        index.writeLong(m.frameId);index.writeLong(m.sensorTimestampNs);index.writeInt(m.sourceWidth);index.writeInt(m.sourceHeight);index.writeInt(m.rotationDegrees)
                        index.writeFloat(m.crop.left);index.writeFloat(m.crop.top);index.writeFloat(m.crop.right);index.writeFloat(m.crop.bottom)
                        val t=m.previewToImage;index.writeBoolean(t!=null)
                        if(t!=null){index.writeFloat(t.scaleX);index.writeFloat(t.skewX);index.writeFloat(t.translateX);index.writeFloat(t.skewY);index.writeFloat(t.scaleY);index.writeFloat(t.translateY)}
                        yOut.write(record.buffer);writtenFrames.incrementAndGet();bytes.addAndGet(record.buffer.size.toLong()+73L);reservedBytes.addAndGet(-(record.buffer.size+73L))
                    } finally { yBuffers.offer(record.buffer) }
                    is Record.Rgb -> try {
                        rgbOut.writeLong(record.frameId);rgbOut.writeLong(record.timestampNs);rgbOut.writeInt(REPLAY_RGB_INPUT_BYTES);rgbOut.write(record.buffer)
                        writtenRgb.incrementAndGet();bytes.addAndGet((REPLAY_RGB_INPUT_BYTES+20).toLong());reservedBytes.addAndGet(-(REPLAY_RGB_INPUT_BYTES+20L))
                    } finally { rgbBuffers.offer(record.buffer) }
                    is Record.Color -> try {
                        val m=record.metadata
                        val start=colorOffset;val crc=ReplayColorFrameCodec.crc32(record.buffer)
                        colorOut.writeUTF(sessionId);colorOut.writeLong(m.frameId);colorOut.writeLong(m.sensorTimestampNs);colorOut.writeLong(record.elapsedNs)
                        colorOut.writeInt(m.sourceWidth);colorOut.writeInt(m.sourceHeight);colorOut.writeInt(m.previewWidth);colorOut.writeInt(m.previewHeight);colorOut.writeInt(m.rotationDegrees)
                        colorOut.writeFloat(m.crop.left);colorOut.writeFloat(m.crop.top);colorOut.writeFloat(m.crop.right);colorOut.writeFloat(m.crop.bottom)
                        val transform=m.previewToImage;colorOut.writeBoolean(transform!=null)
                        if(transform!=null){colorOut.writeFloat(transform.scaleX);colorOut.writeFloat(transform.skewX);colorOut.writeFloat(transform.translateX);colorOut.writeFloat(transform.skewY);colorOut.writeFloat(transform.scaleY);colorOut.writeFloat(transform.translateY)}
                        colorOut.writeInt(record.buffer.size);colorOut.writeInt(crc.toInt());colorOut.write(record.buffer)
                        colorOffset+=2+sessionId.toByteArray(Charsets.UTF_8).size+8L*3+4L*5+16L+1L+(if(transform!=null)24 else 0)+8+record.buffer.size
                        val matrix=transform?.let { "[${it.scaleX},${it.skewX},${it.translateX},${it.skewY},${it.scaleY},${it.translateY}]" } ?: "null"
                        colorIndex.append("{\"schemaVersion\":1,\"sessionId\":\"${escape(sessionId)}\",\"recordIndex\":${record.index},\"frameId\":${m.frameId},\"sensorTimestampNs\":${m.sensorTimestampNs},\"sampleElapsedRealtimeNs\":${record.elapsedNs},\"width\":$REPLAY_COLOR_WIDTH,\"height\":$REPLAY_COLOR_HEIGHT,\"sourceWidth\":${m.sourceWidth},\"sourceHeight\":${m.sourceHeight},\"previewWidth\":${m.previewWidth},\"previewHeight\":${m.previewHeight},\"orientationDegrees\":${m.rotationDegrees},\"cropRect\":[${m.crop.left},${m.crop.top},${m.crop.right},${m.crop.bottom}],\"previewToImage\":$matrix,\"format\":\"I420\",\"yStride\":$REPLAY_COLOR_WIDTH,\"chromaStride\":${REPLAY_COLOR_WIDTH/2},\"file\":\"frames_color_i420.bin\",\"offset\":$start,\"recordBytes\":${colorOffset-start},\"payloadBytes\":${record.buffer.size},\"crc32\":\"${crc.toString(16)}\",\"integrity\":\"verified_on_write\"}\n")
                        writtenColor.incrementAndGet();bytes.addAndGet((record.buffer.size+160L));reservedBytes.addAndGet(-(record.buffer.size+160L))
                    } finally { colorBuffers.offer(record.buffer) }
                    is Record.JsonLine -> {
                        val stream=when(record.name){"detections.jsonl"->detections;"tracking.jsonl"->tracking;else->crossings}
                        val encoded=record.value.toByteArray(Charsets.UTF_8);stream.write(encoded);writtenJson.incrementAndGet();writtenDetections.addAndGet(record.detections.toLong());bytes.addAndGet(encoded.size.toLong());reservedBytes.addAndGet(-encoded.size.toLong())
                    }
                }
            }
            listOf(index,yOut,rgbOut,colorOut,detections,tracking,crossings).forEach { it.flush() };colorIndex.flush()
        } catch(t:Throwable) { error.compareAndSet(null,"Writer ${t.javaClass.simpleName}: ${t.message}") }
        finally {
            listOf(index,yOut,rgbOut,colorOut,detections,tracking,crossings).forEach { runCatching { it.close() } };runCatching { colorIndex.close() }
            val status=status().copy(recording=false)
            runCatching { File(directory,"manifest.incomplete.json").delete() }
            val files=directory.listFiles().orEmpty().filter { it.isFile }
            val manifest=buildString {
                append("{\"schemaVersion\":2,\"sessionId\":\"").append(escape(sessionId)).append("\",\"complete\":").append(error.get()==null)
                append(",\"durationSeconds\":").append(durationSeconds).append(",\"framesY\":").append(writtenFrames.get())
                append(",\"framesColor\":").append(writtenColor.get()).append(",\"colorFpsRequested\":").append(colorFps).append(",\"colorFpsEffective\":").append(if(status.durationNs>0)String.format(java.util.Locale.US,"%.3f",writtenColor.get()*1e9/status.durationNs) else "0")
                append(",\"aiInputsLegacyTensor\":").append(writtenRgb.get()).append(",\"jsonRecords\":").append(writtenJson.get())
                append(",\"diagnosticFramesLost\":").append(lostFrames.get()).append(",\"colorFramesLost\":").append(colorLost.get()).append(",\"queueBackpressure\":").append(backpressure.get()).append(",\"bytes\":").append(files.sumOf { it.length() })
                append(",\"colorFramesAvailable\":").append(colorAvailable.get()).append(",\"colorFramesEligible\":").append(colorEligible.get())
                append(",\"colorSkippedBySchedule\":").append(colorSkipped.get()).append(",\"colorDeadlinesMissed\":").append(colorMissedDeadlines.get())
                append(",\"colorLostBackpressure\":").append(colorBackpressure.get()).append(",\"colorCopyErrors\":").append(colorCopyErrors.get())
                append(",\"yFramesAvailable\":").append(yAvailable.get()).append(",\"yFramesLost\":").append(yLost.get())
                append(",\"startedUtcMs\":").append(startWallMs).append(",\"error\":").append(error.get()?.let { "\"${escape(it)}\"" } ?: "null")
                append(",\"files\":[").append(files.joinToString(",") { "{\"name\":\"${escape(it.name)}\",\"bytes\":${it.length()},\"sha256\":\"${sha256(it)}\"}" }).append("]}")
            }
            runCatching { File(directory,"manifest.json").writeText(manifest) }.onFailure { error.compareAndSet(null,"Manifest ${it.message}") }
            bytes.set(directory.listFiles().orEmpty().filter { it.isFile }.sumOf { it.length() })
            finished=true
            onFinished(status())
        }
    }

    private fun sha256(file:File):String {
        val digest=java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input -> val buffer=ByteArray(64*1024);while(true){val n=input.read(buffer);if(n<0)break;digest.update(buffer,0,n)} }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
    private fun escape(s:String)=s.replace("\\","\\\\").replace("\"","\\\"").replace("\n","\\n").replace("\r","\\r")
}
