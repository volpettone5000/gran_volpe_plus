package it.granvolpe.nativecameraspike

import android.content.Context
import android.graphics.Bitmap
import org.tensorflow.lite.Interpreter
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

/** TensorFlow Detection Model Zoo SSD MobileNet V1 COCO TFLite adapter. */
enum class AiDetectorModel(val displayName:String) { SSD_MOBILENET_V1("SSD MobileNet V1"), EFFICIENTDET_LITE0_INT8("EfficientDet-Lite0 INT8") }

class AiPersonDetector(context: Context, private val onResult: (AiFrameResult) -> Unit = {},
                       private val onError: (String) -> Unit = {},
                       private val finishLine: () -> FinishLine = { FinishGeometryPresets.FRONT_LINE },
                       val detectorModel:AiDetectorModel=AiDetectorModel.SSD_MOBILENET_V1) : DetectionEngine, AutoCloseable {
    companion object {
        const val INPUT = 300
        const val MODEL_ASSET = "ssd_mobilenet_v1.tflite"
        const val EFFICIENTDET_ASSET = "efficientdet_lite0_int8.tflite"
        // The TFLite class tensor uses a zero-based contiguous model index. COCO's
        // external category_id remains one-based; these values are not interchangeable.
        const val PERSON_OUTPUT_CLASS_INDEX = 0
        const val PERSON_COCO_CATEGORY_ID = 1
    }
    private var interpreter: Interpreter? = null
    private var efficientDetector:ObjectDetector?=null
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "granvolpe-ai-cpu") }
    private val busy = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val submitted = AtomicLong(); private val completed = AtomicLong(); private val skippedBusy = AtomicLong()
    private val skippedRate = AtomicLong()
    private val diagnosticLogCount=java.util.concurrent.atomic.AtomicInteger()
    private val inferenceEpoch=AiInferenceSessionGate()
    private val latestLock=Any()
    private val latestPending=LatestFrameSlot<InferenceJob>()
    private val ownedYuvBuffers=ArrayBlockingQueue<ByteArray>(2)
    private val pipelineTrace=AiPipelineTraceBuffer(4096)
    private val latestReplaced=AtomicLong()
    @Volatile private var lastTraceKey:Pair<String,Long>?=null
    @Volatile var traceSessionId:String="unassigned"
    @Volatile var tracingEnabled:Boolean=true
    private data class InferenceJob(val bytes:ByteArray,val width:Int,val height:Int,val timestampNs:Long,val frameId:Long,
                                    val mapper:AffineCoordinateTransform,val previewWidth:Int,val previewHeight:Int,
                                    val epoch:Long,val sessionId:String,val trace:Boolean)
    private val latencySamples = ArrayDeque<Double>()
    private val preprocessSamples = ArrayDeque<Double>()
    private val postprocessSamples = ArrayDeque<Double>()
    private val trackingSamples = ArrayDeque<Double>()
    private val modelSamples = ArrayDeque<Double>()
    private val trackingCore = AiPersonTrackingCore()
    private val sparseLumaLock=Any()
    private val sparseLumaHistory=ArrayDeque<SparseLumaFrame>()
    private var lastVisualSourceTimestampNs=0L
    private val sparseLumaHistoryCapacity=72
    @Volatile var replayRecorder:ContinuousReplayRecorder?=null
    private data class VisualShiftBatch(val shifts:Map<Long,Pair<Float,Float>> = emptyMap(),val sampledPoints:Int=0,val meanInlierRatio:Float=0f,val meanSad:Float=0f)
    var trackingConfig: AiTrackingConfig
        get() = trackingCore.config
        set(value) { trackingCore.config = value }
    @Volatile private var synchronousFrame: AiFrameResult? = null
    @Volatile var inferenceHz: Int = 8
    /** Legacy preserves the 2.6 gate order. ACCEPTED_ONLY does not consume rate budget on a busy worker. */
    @Volatile var schedulerMode: AiSchedulerMode = AiSchedulerMode.LEGACY_26
    @Volatile var lastError: String? = null
        private set
    @Volatile var lastInferenceMs: Double = 0.0
        private set

    init {
        if(detectorModel==AiDetectorModel.EFFICIENTDET_LITE0_INT8) {
            val options=ObjectDetector.ObjectDetectorOptions.builder().setBaseOptions(BaseOptions.builder().setModelAssetPath(EFFICIENTDET_ASSET).build())
                .setScoreThreshold(.20f).setMaxResults(30).build()
            efficientDetector=ObjectDetector.createFromOptions(context,options)
            android.util.Log.i("GranVolpeAI","MODEL_READY asset=$EFFICIENTDET_ASSET bytes=${afdLength(context,EFFICIENTDET_ASSET)} backend=MediaPipe Tasks CPU input=320x320 uint8 person=categoryName")
        } else {
            val afd = context.assets.openFd(MODEL_ASSET)
            interpreter = try { FileInputStream(afd.fileDescriptor).channel.use { channel ->
                val mapped = channel.map(FileChannel.MapMode.READ_ONLY, afd.startOffset, afd.declaredLength)
                Interpreter(mapped, Interpreter.Options().setNumThreads(2))
            } } finally { afd.close() }
            val active=interpreter!!
            require(active.getInputTensor(0).shape().contentEquals(intArrayOf(1, INPUT, INPUT, 3))) { "Shape input modello inattesa" }
            require(active.getInputTensor(0).dataType().toString().contains("UINT8")) { "Il modello atteso richiede input uint8" }
            val outputs=(0 until active.outputTensorCount).joinToString(";") { i -> val tensor=active.getOutputTensor(i); "${tensor.name()} shape=${tensor.shape().contentToString()} type=${tensor.dataType()}" }
            android.util.Log.i("GranVolpeAI","MODEL_READY asset=$MODEL_ASSET bytes=${afdLength(context,MODEL_ASSET)} backend=CPU threads=2 input=${active.getInputTensor(0).shape().contentToString()} type=${active.getInputTensor(0).dataType()} outputs=[$outputs] personOutputClassIndex=$PERSON_OUTPUT_CLASS_INDEX personCocoCategoryId=$PERSON_COCO_CATEGORY_ID")
        }
    }

    /** Takes an owned NV21 copy. ImageProxy is already closed when inference starts. */
    fun submitNv21(bytes: ByteArray, width: Int, height: Int, timestampNs: Long, frameId: Long,
                   mapper: AffineCoordinateTransform, previewWidth: Int, previewHeight: Int) {
        val epoch=inferenceEpoch.token()
        if(schedulerMode==AiSchedulerMode.LATEST_FRAME) {
            val owned=acquireOwnedYuv(width,height);System.arraycopy(bytes,0,owned,0,min(bytes.size,owned.size))
            submitLatest(InferenceJob(owned,width,height,timestampNs,frameId,mapper,previewWidth,previewHeight,epoch,traceSessionId,tracingEnabled));return
        }
        if (!reserveInferenceSlot()) return
        val owned=acquireOwnedYuv(width,height);System.arraycopy(bytes,0,owned,0,min(bytes.size,owned.size))
        enqueue(owned, width, height, timestampNs, frameId, mapper, previewWidth, previewHeight,epoch,traceSessionId,tracingEnabled)
    }
    /** Copies only downsampled Y into a 72-frame bounded history; callers close ImageProxy normally. */
    fun observeLumaFrame(y:ByteBuffer,width:Int,height:Int,rowStride:Int,pixelStride:Int,timestampNs:Long) {
        val sample=SparseLumaFrame.copyFrom(y,width,height,rowStride,pixelStride,timestampNs,step=4)
        synchronized(sparseLumaLock) {
            if(sparseLumaHistory.lastOrNull()?.sourceTimestampNs?.let { timestampNs<=it }==true) return
            sparseLumaHistory.addLast(sample);while(sparseLumaHistory.size>sparseLumaHistoryCapacity)sparseLumaHistory.removeFirst()
        }
    }
    fun submitPlanes(y: ByteBuffer, yRow: Int, yPixel: Int, u: ByteBuffer, uRow: Int, uPixel: Int,
                     v: ByteBuffer, vRow: Int, vPixel: Int, width: Int, height: Int,
                     timestampNs: Long, frameId: Long, mapper: AffineCoordinateTransform,
                     previewWidth: Int, previewHeight: Int, analyzerEntryNs:Long=0L, sessionId:String=traceSessionId) {
        val epoch=inferenceEpoch.token()
        val traceOn=tracingEnabled
        val trace=AiPipelineTrace(sessionId,frameId,timestampNs,analyzerEntryNs=analyzerEntryNs)
        val rateAt=android.os.SystemClock.elapsedRealtimeNanos()
        if(schedulerMode==AiSchedulerMode.LATEST_FRAME) {
            val interval=1_000_000_000L/inferenceHz.coerceIn(1,15)
            synchronized(latestLock) {
                if(rateAt-lastAcceptedNs<interval) {
                    skippedRate.incrementAndGet()
                    if(traceOn)pipelineTrace.add(trace.copy(rateGateNs=rateAt,rateDecision="reject",skipReason="rate"))
                    return
                }
                lastAcceptedNs=rateAt
            }
            val owned=acquireOwnedYuv(width,height);val copyStart=android.os.SystemClock.elapsedRealtimeNanos()
            try { YuvCompact.copyInto(y,yRow,yPixel,u,uRow,uPixel,v,vRow,vPixel,width,height,false,owned) }
            catch(t:Throwable) { releaseOwnedYuv(owned);if(traceOn)pipelineTrace.add(trace.copy(rateGateNs=rateAt,copyStartNs=copyStart,copyEndNs=android.os.SystemClock.elapsedRealtimeNanos(),rateDecision="accept",skipReason="copy_error"));onError("YUV copy ${t.javaClass.simpleName}: ${t.message}");return }
            val copyEnd=android.os.SystemClock.elapsedRealtimeNanos()
            val job=InferenceJob(owned,width,height,timestampNs,frameId,mapper,previewWidth,previewHeight,epoch,sessionId,traceOn)
            if(traceOn)pipelineTrace.add(trace.copy(rateGateNs=rateAt,busyGateNs=copyEnd,copyStartNs=copyStart,copyEndNs=copyEnd,
                submissionNs=copyEnd,rateDecision="accept",busyDecision="pending_or_start"))
            submitLatest(job)
            return
        }
        val beforeAccepted=lastAcceptedNs
        val wasRateEligible=rateAt-beforeAccepted >= 1_000_000_000L/inferenceHz.coerceIn(1,15)
        if(traceOn)pipelineTrace.add(trace.copy(rateGateNs=rateAt,rateDecision=if(wasRateEligible)"accept" else "reject"))
        if (!reserveInferenceSlot()) {
            if(traceOn)pipelineTrace.update(frameId,sessionId){it.copy(busyGateNs=android.os.SystemClock.elapsedRealtimeNanos(),busyDecision=if(wasRateEligible)"reject" else "not_checked",skipReason=if(wasRateEligible)"busy" else "rate")}
            return
        }
        val copyStart=android.os.SystemClock.elapsedRealtimeNanos()
        val owned = acquireOwnedYuv(width,height)
        try { YuvCompact.copyInto(y, yRow, yPixel, u, uRow, uPixel, v, vRow, vPixel, width, height, false, owned) }
        catch(t:Throwable) { releaseOwnedYuv(owned);busy.set(false);lastError="YUV copy ${t.javaClass.simpleName}: ${t.message}";onError(lastError!!);return }
        val copyEnd=android.os.SystemClock.elapsedRealtimeNanos()
        if(traceOn)pipelineTrace.update(frameId,sessionId) { it.copy(busyGateNs=copyStart,copyStartNs=copyStart,copyEndNs=copyEnd,submissionNs=copyEnd,rateDecision="accept",busyDecision="accept") }
        enqueue(owned, width, height, timestampNs, frameId, mapper, previewWidth, previewHeight,epoch,sessionId,traceOn)
    }
    private fun reserveInferenceSlot(): Boolean {
        if (closed.get()) return false
        val now = android.os.SystemClock.elapsedRealtimeNanos()
        val interval = 1_000_000_000L / inferenceHz.coerceIn(1, 15)
        if (now - lastAcceptedNs < interval) { skippedRate.incrementAndGet(); return false }
        if (schedulerMode == AiSchedulerMode.LEGACY_26) lastAcceptedNs = now
        if (!busy.compareAndSet(false, true)) { skippedBusy.incrementAndGet(); return false }
        lastAcceptedNs = now
        submitted.incrementAndGet()
        return true
    }
    private fun acquireOwnedYuv(width:Int,height:Int):ByteArray = ownedYuvBuffers.poll() ?: ByteArray(width*height*3/2)
    private fun releaseOwnedYuv(bytes:ByteArray) { ownedYuvBuffers.offer(bytes) }
    private fun submitLatest(job:InferenceJob) {
        var startWorker=false
        synchronized(latestLock) {
            if(closed.get() || !inferenceEpoch.mayPublish(job.epoch)) { releaseOwnedYuv(job.bytes);return }
            if(busy.compareAndSet(false,true)) { submitted.incrementAndGet();startWorker=true }
            else {
                val old=latestPending.replace(job);if(old!=null)latestReplaced.incrementAndGet()
                if(old!=null)releaseOwnedYuv(old.bytes)
                if(job.trace)pipelineTrace.update(job.frameId,job.sessionId) { it.copy(busyGateNs=android.os.SystemClock.elapsedRealtimeNanos(),busyDecision=if(old==null)"pending" else "replace_pending",replaced=old!=null) }
            }
        }
        if(startWorker) enqueueLatestLoop(job)
    }
    private fun enqueueLatestLoop(first:InferenceJob) {
        try { worker.execute {
            var current=first
            while(true) {
                try { processJob(current) } finally { releaseOwnedYuv(current.bytes) }
                if(current.trace)pipelineTrace.update(current.frameId,current.sessionId){it.copy(busyReleasedNs=android.os.SystemClock.elapsedRealtimeNanos())}
                synchronized(latestLock) {
                    val next=if(closed.get()) null else latestPending.take()
                    if(next==null)busy.set(false) else submitted.incrementAndGet()
                    if(next!=null)current=next
                    if(next==null) return@execute
                }
            }
        } } catch(_:java.util.concurrent.RejectedExecutionException) { releaseOwnedYuv(first.bytes);busy.set(false) }
    }
    private fun enqueue(bytes: ByteArray, width: Int, height: Int, timestampNs: Long, frameId: Long,
                        mapper: AffineCoordinateTransform, previewWidth: Int, previewHeight: Int,epoch:Long,sessionId:String,trace:Boolean) {
        val job=InferenceJob(bytes,width,height,timestampNs,frameId,mapper,previewWidth,previewHeight,epoch,sessionId,trace)
        try { worker.execute { try { processJob(job) } finally { releaseOwnedYuv(bytes);busy.set(false);if(trace)pipelineTrace.update(frameId,sessionId){it.copy(busyReleasedNs=android.os.SystemClock.elapsedRealtimeNanos())} } } }
        catch(_:java.util.concurrent.RejectedExecutionException) { releaseOwnedYuv(bytes);busy.set(false) }
    }
    private fun processJob(job:InferenceJob) {
            val bytes=job.bytes;val width=job.width;val height=job.height;val timestampNs=job.timestampNs;val frameId=job.frameId
            val mapper=job.mapper;val previewWidth=job.previewWidth;val previewHeight=job.previewHeight;val epoch=job.epoch
            val workerStart=android.os.SystemClock.elapsedRealtimeNanos()
            lastTraceKey?.let { (sid,fid) -> if(job.trace)pipelineTrace.update(fid,sid){it.copy(nextAcceptedNs=workerStart)} }
            if(job.trace)pipelineTrace.update(frameId,job.sessionId){it.copy(workerEntryNs=workerStart)}
            try {
                if(closed.get() || !inferenceEpoch.mayPublish(epoch)) {
                    if(job.trace)pipelineTrace.update(frameId,job.sessionId){it.copy(skipReason="stale_before_worker")}
                    return
                }
                val start = workerStart
                val result = infer(bytes, width, height, timestampNs, frameId, mapper, previewWidth, previewHeight,epoch,job.sessionId,job.trace)
                lastInferenceMs = (android.os.SystemClock.elapsedRealtimeNanos() - start) / 1e6
                synchronized(latencySamples) { latencySamples.addLast(lastInferenceMs); while(latencySamples.size>512) latencySamples.removeFirst() }
                completed.incrementAndGet(); lastError = null
                android.util.Log.i("GranVolpeAI","INFER_DONE frame=$frameId sensorNs=$timestampNs inferenceMs=${"%.2f".format(lastInferenceMs)} rawDetections=${result.rawDetectionCount} candidates=${result.candidateCount} confirmed=${result.confirmedTrackCount} detections=${result.people.size} crossings=${result.crossings.size} duplicateSuppressed=${result.suppressedDuplicateCount} preprocessMs=${result.preprocessMs} modelMs=${result.modelInferenceMs} postprocessMs=${result.postprocessMs} trackingMs=${result.trackingMs} visualTrackingMs=${result.visualTrackingMs} visualTracks=${result.visualTrackCount}")
                val detail=result.people.joinToString(prefix="[",postfix="]") { p ->
                    "track=${p.trackId},class=${p.classId},confidence=${"%.5f".format(p.confidence)},box=${p.bounds},predicted=${p.predicted}"
                }
                android.util.Log.i("GranVolpeAI","DETECTION_RESULT frame=$frameId timestampNs=$timestampNs simultaneousPeople=${result.confirmedTrackCount} detections=$detail")
                if(diagnosticLogCount.getAndIncrement()<80) {
                    val raw=result.diagnostics.joinToString(prefix="[",postfix="]") { d -> "class=${d.detection.classId},confidence=${d.detection.confidence},box=${d.detection.bounds},disposition=${d.disposition},reason=${d.reason}" }
                    val best=result.diagnostics.maxByOrNull { it.detection.confidence }
                    android.util.Log.i("GranVolpeAIDiag","RAW frame=$frameId numDetections=${result.rawDetectionCount} classIndices=${result.diagnostics.map { it.detection.classId-1 }} confidences=${result.diagnostics.map { it.detection.confidence }} boxes=${result.diagnostics.map { it.detection.bounds }} best=${best?.detection} exclusions=${result.diagnostics.filter { it.disposition !in setOf(AiDetectionDisposition.CANDIDATE,AiDetectionDisposition.TRACKED) }.map { it.reason }} duplicates=${result.suppressedDuplicateCount} detail=$raw")
                }
                if (!closed.get() && inferenceEpoch.mayPublish(epoch)) {
                    val callbackStart=android.os.SystemClock.elapsedRealtimeNanos()
                    if(job.trace)pipelineTrace.update(frameId,job.sessionId){it.copy(callbackStartNs=callbackStart)}
                    onResult(result.copy(inferenceMs = lastInferenceMs,inferenceCompletedElapsedNs=callbackStart))
                    if(job.trace)pipelineTrace.update(frameId,job.sessionId){it.copy(callbackEndNs=android.os.SystemClock.elapsedRealtimeNanos())}
                }
            } catch (t: Throwable) { lastError = "${t.javaClass.simpleName}: ${t.message}"; if(!closed.get()) onError(lastError!!) }
            finally { if(job.trace)lastTraceKey=job.sessionId to job.frameId }
    }
    @Volatile private var lastAcceptedNs = 0L

    override fun process(frame: LumaFrame): DetectionResult {
        val begin = android.os.SystemClock.elapsedRealtimeNanos()
        val y = frame.pixels.duplicate()
        val nv21 = ByteArray(frame.width * frame.height * 3 / 2)
        for (row in 0 until frame.height) for (col in 0 until frame.width)
            nv21[row * frame.width + col] = y.get(row * frame.rowStride + col * frame.pixelStride)
        java.util.Arrays.fill(nv21, frame.width * frame.height, nv21.size, 128.toByte())
        val g = frame.geometry
        val result = infer(nv21, frame.width, frame.height, frame.timestampNs, frame.frameId,
            AffineCoordinateTransform(1f, 0f, 0f, 0f, 1f, 0f), g.previewWidth, g.previewHeight,inferenceEpoch.token())
        synchronousFrame = result
        return DetectionResult(MotionReadiness.READY, result.people.map { p -> DetectionObservation(
            frame.timestampNs, frame.frameId, p.bounds, ObservationKind.PERSON, p.confidence.toDouble(),
            NormalizedPoint((p.bounds.left+p.bounds.right)/2,when(trackingConfig.referenceMode){AiReferenceMode.BOTTOM_CENTER->p.bounds.bottom;AiReferenceMode.LOWER_BODY->p.bounds.top+(p.bounds.bottom-p.bounds.top)*.85f;AiReferenceMode.TORSO_ESTIMATE->p.bounds.top+(p.bounds.bottom-p.bounds.top)*trackingConfig.torsoPercent}),
            if(p.predicted) ObservationOrigin.PREDICTED else ObservationOrigin.CURRENT_FRAME,p.trackId,
            when(p.state){AiTrackState.TENTATIVE->TrackState.NEW;AiTrackState.CONFIRMED->TrackState.TRACKING;AiTrackState.TEMPORARILY_LOST->TrackState.LOST;AiTrackState.TERMINATED->TrackState.EXITING}) }, emptyList(), android.os.SystemClock.elapsedRealtimeNanos() - begin)
    }
    override fun reset() {
        inferenceEpoch.invalidate()
        synchronized(latestLock) { latestPending.clear()?.let { releaseOwnedYuv(it.bytes) } }
        PersonTrackAssociator.reset(); trackingCore.reset();synchronized(sparseLumaLock) { sparseLumaHistory.clear();lastVisualSourceTimestampNs=0L }; synchronousFrame = null
        synchronized(latencySamples) { latencySamples.clear();preprocessSamples.clear();modelSamples.clear();postprocessSamples.clear();trackingSamples.clear() }
        submitted.set(0); completed.set(0); skippedBusy.set(0); skippedRate.set(0)
        latestReplaced.set(0);lastTraceKey=null
        diagnosticLogCount.set(0)
        lastAcceptedNs=0L;lastError=null;lastInferenceMs=0.0
    }

    private fun infer(nv21: ByteArray, width: Int, height: Int, timestampNs: Long, frameId: Long,
                      map: AffineCoordinateTransform, previewWidth: Int, previewHeight: Int,epoch:Long,
                      traceSessionId:String="unassigned",trace:Boolean=false): AiFrameResult {
        require(width > 0 && height > 0 && nv21.size >= width * height * 3 / 2)
        val inputSize=if(detectorModel==AiDetectorModel.EFFICIENTDET_LITE0_INT8) 320 else INPUT
        val preprocessStart=android.os.SystemClock.elapsedRealtimeNanos()
        // Model sees canonical upright PreviewView content. Letterbox there, then use
        // CameraX's native ImageProxy affine to sample the original unrotated YUV buffer.
        val ratio = min(inputSize.toFloat() / previewWidth, inputSize.toFloat() / previewHeight)
        val drawW = previewWidth * ratio; val drawH = previewHeight * ratio
        val padX = (inputSize - drawW) / 2f; val padY = (inputSize - drawH) / 2f
        val rgb = ByteBuffer.allocateDirect(inputSize * inputSize * 3).order(ByteOrder.nativeOrder())
        val rgbStart=android.os.SystemClock.elapsedRealtimeNanos()
        for (my in 0 until inputSize) for (mx in 0 until inputSize) {
            val px = (mx - padX) / ratio; val py = (my - padY) / ratio
            if (px < 0 || py < 0 || px >= previewWidth || py >= previewHeight) {
                rgb.put(0.toByte()); rgb.put(0.toByte()); rgb.put(0.toByte()); continue
            }
            val nx = px / previewWidth; val ny = py / previewHeight
            val ix = ((map.scaleX * nx + map.skewX * ny + map.translateX) * width).toInt().coerceIn(0, width - 1)
            val iy = ((map.skewY * nx + map.scaleY * ny + map.translateY) * height).toInt().coerceIn(0, height - 1)
            val yp = nv21[iy * width + ix].toInt() and 255
            val uv = width * height + (iy / 2) * width + (ix / 2) * 2
            val v = (nv21[uv].toInt() and 255) - 128; val u = (nv21[uv + 1].toInt() and 255) - 128
            val c = max(0, yp - 16)
            val red = ((298 * c + 409 * v + 128) shr 8).coerceIn(0, 255)
            val green = ((298 * c - 100 * u - 208 * v + 128) shr 8).coerceIn(0, 255)
            val blue = ((298 * c + 516 * u + 128) shr 8).coerceIn(0, 255)
            rgb.put(red.toByte()); rgb.put(green.toByte()); rgb.put(blue.toByte())
        }
        rgb.rewind()
        val rgbEnd=android.os.SystemClock.elapsedRealtimeNanos()
        if(trace)pipelineTrace.update(frameId,traceSessionId){it.copy(rgbStartNs=rgbStart,rgbEndNs=rgbEnd)}
        replayRecorder?.recordAiInput(frameId,timestampNs,rgb)
        val preprocessMs=(android.os.SystemClock.elapsedRealtimeNanos()-preprocessStart)/1e6
        val inferenceStart=android.os.SystemClock.elapsedRealtimeNanos()
        if(trace)pipelineTrace.update(frameId,traceSessionId){it.copy(modelStartNs=inferenceStart)}
        val out = ArrayList<AiPersonDetection>()
        var rawCount=0
        val postStart:Long
        val modelMs:Double
        if(detectorModel==AiDetectorModel.EFFICIENTDET_LITE0_INT8) {
            val bytes=ByteArray(inputSize*inputSize*3);rgb.get(bytes)
            val colors=IntArray(inputSize*inputSize)
            for(i in colors.indices){val q=i*3;colors[i]=android.graphics.Color.rgb(bytes[q].toInt() and 255,bytes[q+1].toInt() and 255,bytes[q+2].toInt() and 255)}
            val bitmap=Bitmap.createBitmap(colors,inputSize,inputSize,Bitmap.Config.ARGB_8888)
            val result=efficientDetector?.detect(BitmapImageBuilder(bitmap).build()) ?: error("EfficientDet Task non inizializzato")
            modelMs=(android.os.SystemClock.elapsedRealtimeNanos()-inferenceStart)/1e6
            if(trace)pipelineTrace.update(frameId,traceSessionId){it.copy(modelEndNs=android.os.SystemClock.elapsedRealtimeNanos(),modelMs=modelMs)}
            postStart=android.os.SystemClock.elapsedRealtimeNanos()
            rawCount=result.detections().size
            for(detection in result.detections()) {
                val person=detection.categories().firstOrNull { it.categoryName().equals("person",true) } ?: continue
                val rect=detection.boundingBox()
                val l=((rect.left-padX)/drawW).coerceIn(0f,1f);val r=((rect.right-padX)/drawW).coerceIn(0f,1f)
                val t=((rect.top-padY)/drawH).coerceIn(0f,1f);val b=((rect.bottom-padY)/drawH).coerceIn(0f,1f)
                if(r>l&&b>t)out+=AiPersonDetection(NormalizedZone(l,t,r,b),person.score(),PERSON_COCO_CATEGORY_ID)
            }
            bitmap.recycle()
        } else {
            val active=interpreter ?: error("SSD MobileNet non inizializzato")
            val indexes=(0 until active.outputTensorCount).associateBy { active.getOutputTensor(it).name() }
            val boxesIndex=indexes["TFLite_Detection_PostProcess"] ?: error("Output boxes SSD assente")
            val classesIndex=indexes["TFLite_Detection_PostProcess:1"] ?: error("Output classi SSD assente")
            val scoresIndex=indexes["TFLite_Detection_PostProcess:2"] ?: error("Output score SSD assente")
            val countIndex=indexes["TFLite_Detection_PostProcess:3"] ?: error("Output count SSD assente")
            val boxShape=active.getOutputTensor(boxesIndex).shape();val scoreShape=active.getOutputTensor(scoresIndex).shape();val classShape=active.getOutputTensor(classesIndex).shape()
            require(boxShape.size==3&&boxShape[0]==1&&boxShape[2]==4&&scoreShape.contentEquals(intArrayOf(1,boxShape[1]))&&classShape.contentEquals(scoreShape)){"Shape output SSD inattese"}
            val capacity=boxShape[1];val boxes=Array(1){Array(capacity){FloatArray(4)}};val classes=Array(1){FloatArray(capacity)};val scores=Array(1){FloatArray(capacity)};val countTensor=FloatArray(1)
            active.runForMultipleInputsOutputs(arrayOf(rgb),mapOf(boxesIndex to boxes,classesIndex to classes,scoresIndex to scores,countIndex to countTensor))
            modelMs=(android.os.SystemClock.elapsedRealtimeNanos()-inferenceStart)/1e6;postStart=android.os.SystemClock.elapsedRealtimeNanos()
            if(trace)pipelineTrace.update(frameId,traceSessionId){it.copy(modelEndNs=postStart,modelMs=modelMs)}
            rawCount=countTensor[0].toInt().coerceIn(0,capacity)
            for(i in 0 until rawCount){val top=boxes[0][i][0];val left=boxes[0][i][1];val bottom=boxes[0][i][2];val right=boxes[0][i][3]
                val l=((left*inputSize-padX)/drawW).coerceIn(0f,1f);val r=((right*inputSize-padX)/drawW).coerceIn(0f,1f)
                val t=((top*inputSize-padY)/drawH).coerceIn(0f,1f);val b=((bottom*inputSize-padY)/drawH).coerceIn(0f,1f)
                if(r>l&&b>t)out+=AiPersonDetection(NormalizedZone(l,t,r,b),scores[0][i],classes[0][i].toInt()+1)
            }
        }
        val postprocessMs=(android.os.SystemClock.elapsedRealtimeNanos()-postStart)/1e6
        if(trace)pipelineTrace.update(frameId,traceSessionId){it.copy(postStartNs=postStart,postEndNs=android.os.SystemClock.elapsedRealtimeNanos(),postMs=postprocessMs)}
        val trackingStart=android.os.SystemClock.elapsedRealtimeNanos()
        if(trace)pipelineTrace.update(frameId,traceSessionId){it.copy(trackingStartNs=trackingStart)}
        if(!inferenceEpoch.mayPublish(epoch)) return AiFrameResult(frameId,timestampNs,width,height,map,preprocessMs+modelMs+postprocessMs,emptyList(),rawDetectionCount=rawCount,preprocessMs=preprocessMs,modelInferenceMs=modelMs,postprocessMs=postprocessMs)
        val activeConfig=trackingCore.config
        val visualStart=android.os.SystemClock.elapsedRealtimeNanos()
        val visualFrames=if(activeConfig.visualTrackingEnabled) synchronized(sparseLumaLock) { sparseLumaHistory.filter { it.sourceTimestampNs>=lastVisualSourceTimestampNs && it.sourceTimestampNs<=timestampNs } } else emptyList()
        val visualBatch=if(visualFrames.size>=2) visualShifts(visualFrames,map,trackingCore.snapshotTrackBoxes()) else VisualShiftBatch()
        if(activeConfig.visualTrackingEnabled) synchronized(sparseLumaLock) { lastVisualSourceTimestampNs=timestampNs;sparseLumaHistory.removeAll { it.sourceTimestampNs<timestampNs } }
        val visualMs=(android.os.SystemClock.elapsedRealtimeNanos()-visualStart)/1e6
        val tracked=trackingCore.update(out,timestampNs,finishLine(),visualShifts=visualBatch.shifts)
        val trackingMs=(android.os.SystemClock.elapsedRealtimeNanos()-trackingStart)/1e6
        if(trace)pipelineTrace.update(frameId,traceSessionId){it.copy(trackingEndNs=android.os.SystemClock.elapsedRealtimeNanos(),trackingMs=trackingMs)}
        synchronized(latencySamples) {
            fun add(q:ArrayDeque<Double>,v:Double){q.addLast(v);while(q.size>512)q.removeFirst()}
            add(preprocessSamples,preprocessMs);add(modelSamples,modelMs);add(postprocessSamples,postprocessMs);add(trackingSamples,trackingMs)
        }
        return AiFrameResult(frameId,timestampNs,width,height,map,preprocessMs+modelMs+postprocessMs+trackingMs,
            tracked.observations,tracked.crossings,tracked.diagnostics,rawCount,tracked.candidateCount,
            tracked.confirmedCount,tracked.lostCount,tracked.suppressedDuplicates,modelMs,preprocessMs,postprocessMs,trackingMs,
            visualMs,visualBatch.shifts.size,visualBatch.sampledPoints,visualBatch.meanInlierRatio,visualBatch.meanSad)
    }
    private fun visualShifts(frames:List<SparseLumaFrame>,map:AffineCoordinateTransform,boxes:Map<Long,NormalizedZone>):VisualShiftBatch {
        val determinant=map.scaleX*map.scaleY-map.skewX*map.skewY
        if(kotlin.math.abs(determinant)<1e-6f) return VisualShiftBatch()
        val result=HashMap<Long,Pair<Float,Float>>()
        var pointsTotal=0;val inlierRatios=ArrayList<Float>();val sadValues=ArrayList<Float>()
        for((id,box) in boxes) {
            val corners=listOf(NormalizedPoint(box.left,box.top),NormalizedPoint(box.right,box.top),NormalizedPoint(box.left,box.bottom),NormalizedPoint(box.right,box.bottom))
                .map { p -> NormalizedPoint(map.scaleX*p.x+map.skewX*p.y+map.translateX,map.skewY*p.x+map.scaleY*p.y+map.translateY) }
            var native=NormalizedZone(corners.minOf { it.x }.coerceIn(0f,.999f),corners.minOf { it.y }.coerceIn(0f,.999f),
                corners.maxOf { it.x }.coerceIn(.001f,1f),corners.maxOf { it.y }.coerceIn(.001f,1f))
            var dxTotal=0f;var dyTotal=0f;var acceptedPairs=0;var failed=false
            for(index in 1 until frames.size) {
                val previous=frames[index-1];val current=frames[index]
                val flow=runCatching { SparseLumaFlow.estimate(previous,current,native) }.getOrNull()
                if(flow==null || !flow.accepted) { failed=true;break }
                pointsTotal+=flow.trackedPoints;inlierRatios+=flow.inlierRatio;sadValues+=flow.meanSad
                val dxImage=flow.dxPixels/current.width;val dyImage=flow.dyPixels/current.height
                native=NormalizedZone((native.left+dxImage).coerceIn(0f,.998f),(native.top+dyImage).coerceIn(0f,.998f),
                    (native.right+dxImage).coerceIn(.002f,1f),(native.bottom+dyImage).coerceIn(.002f,1f))
                dxTotal+=dxImage;dyTotal+=dyImage;acceptedPairs++
            }
            if(failed || acceptedPairs==0) continue
            val dxPreview=(map.scaleY*dxTotal-map.skewX*dyTotal)/determinant
            val dyPreview=(-map.skewY*dxTotal+map.scaleX*dyTotal)/determinant
            result[id]=dxPreview to dyPreview
        }
        return VisualShiftBatch(result,pointsTotal,if(inlierRatios.isEmpty()) 0f else inlierRatios.average().toFloat(),if(sadValues.isEmpty()) 0f else sadValues.average().toFloat())
    }
    fun counters(): AiCounters {
        val values=synchronized(latencySamples) { latencySamples.toList().sorted() }
        val process=synchronized(latencySamples) { listOf(preprocessSamples.toList(),modelSamples.toList(),postprocessSamples.toList(),trackingSamples.toList()).map { if(it.isEmpty()) 0.0 else it.average() } }
        val mean=if(values.isEmpty()) 0.0 else values.average()
        val p95=if(values.isEmpty()) 0.0 else values[((values.size*.95).toInt().coerceAtMost(values.lastIndex))]
        return AiCounters(submitted.get(),completed.get(),skippedRate.get(),skippedBusy.get(),mean,p95,lastError,process[0],process[1],process[2],process[3],latestReplaced.get())
    }
    fun markProxyClosed(frameId:Long,sessionId:String,atNs:Long=android.os.SystemClock.elapsedRealtimeNanos()) { if(tracingEnabled)pipelineTrace.update(frameId,sessionId){it.copy(proxyCloseNs=atNs)} }
    fun markOverlayUpdated(frameId:Long,sessionId:String=traceSessionId,atNs:Long=android.os.SystemClock.elapsedRealtimeNanos()) { if(tracingEnabled)pipelineTrace.update(frameId,sessionId){it.copy(overlayUpdatedNs=atNs)} }
    fun writePipelineTrace(directory:java.io.File) = pipelineTrace.writeTo(directory)
    fun pipelineTraceSnapshot():List<AiPipelineTrace> = pipelineTrace.snapshot()
    fun latestFramesReplaced():Long=latestReplaced.get()
    fun traceUpdateMeanNs():Double=pipelineTrace.meanUpdateCostNs()

    /** Synchronous archived-frame entry; uses the exact production color conversion and model decoder. */
    fun processReplayColor(frame:ReplayColorFrame):AiFrameResult {
        require(frame.payload.size==REPLAY_COLOR_FRAME_BYTES) { "Replay color frame size mismatch" }
        val width=REPLAY_COLOR_WIDTH;val height=REPLAY_COLOR_HEIGHT;val ySize=width*height;val chromaSize=ySize/4
        val nv21=ByteArray(ySize+chromaSize*2)
        System.arraycopy(frame.payload,0,nv21,0,ySize)
        val uBase=ySize;val vBase=ySize+chromaSize
        for(i in 0 until chromaSize) { nv21[ySize+i*2]=frame.payload[vBase+i];nv21[ySize+i*2+1]=frame.payload[uBase+i] }
        val identity=AffineCoordinateTransform(1f,0f,0f,0f,1f,0f)
        return infer(nv21,width,height,frame.sensorTimestampNs,frame.frameId,frame.previewToImage ?: identity,
            frame.previewWidth.takeIf { it>0 } ?: width,frame.previewHeight.takeIf { it>0 } ?: height,
            inferenceEpoch.token(),frame.sessionId,false)
    }

    fun awaitIdle(timeoutMs:Long):Boolean {
        val deadline=android.os.SystemClock.elapsedRealtime()+timeoutMs.coerceAtLeast(0L)
        while(busy.get() && android.os.SystemClock.elapsedRealtime()<deadline) try { Thread.sleep(5) } catch(_:InterruptedException){Thread.currentThread().interrupt();return false}
        return !busy.get()
    }
    private fun afdLength(context: Context,asset:String): Long = context.assets.openFd(asset).use { it.declaredLength }
    fun invalidatePendingResults() {
        inferenceEpoch.invalidate()
        synchronized(latestLock) { latestPending.clear()?.let { releaseOwnedYuv(it.bytes) } }
    }
    override fun close() {
        if(closed.compareAndSet(false,true)) {
            inferenceEpoch.invalidate();synchronized(latestLock) { latestPending.clear()?.let { releaseOwnedYuv(it.bytes) } };worker.shutdown()
            Thread({
                try { while(!worker.awaitTermination(1,java.util.concurrent.TimeUnit.SECONDS)) Unit }
                catch(_:InterruptedException) { Thread.currentThread().interrupt() }
                finally { runCatching { interpreter?.close() };runCatching { efficientDetector?.close() } }
            },"granvolpe-ai-close").apply { isDaemon=true }.start()
        }
    }
}

/** [classId] is the external COCO category ID; tensor indices stay internal to the decoder. */
data class AiPersonDetection(val bounds: NormalizedZone, val confidence: Float, val classId: Int, val trackId: Long = 0,
                             val predicted: Boolean = false,val state:AiTrackState=AiTrackState.TENTATIVE,
                             val trajectory:List<NormalizedPoint> = emptyList(),val velocityX:Float=0f,val velocityY:Float=0f,
                             val sourceReference:NormalizedPoint?=null,val stableReference:NormalizedPoint?=null,val referenceAnomaly:String?=null)
data class AiFrameResult(val frameId: Long, val timestampNs: Long, val sourceWidth: Int, val sourceHeight: Int,
                         val transform: AffineCoordinateTransform, val inferenceMs: Double, val people: List<AiPersonDetection>,
                         val crossings:List<AiCrossing> = emptyList(),val diagnostics:List<AiDetectionDiagnostic> = emptyList(),
                         val rawDetectionCount:Int=0,val candidateCount:Int=0,val confirmedTrackCount:Int=0,val lostTrackCount:Int=0,
                         val suppressedDuplicateCount:Int=0,val modelInferenceMs:Double=0.0,val preprocessMs:Double=0.0,
                         val postprocessMs:Double=0.0,val trackingMs:Double=0.0,val visualTrackingMs:Double=0.0,
                         val visualTrackCount:Int=0,val visualTrackedPoints:Int=0,val visualMeanInlierRatio:Float=0f,val visualMeanSad:Float=0f,
                         val inferenceCompletedElapsedNs:Long=0L)
data class AiCounters(val submitted: Long, val completed: Long, val skippedRate: Long, val skippedBusy: Long,
                      val meanMs: Double, val p95Ms: Double, val error: String?,val preprocessMeanMs:Double=0.0,
                      val modelMeanMs:Double=0.0,val postprocessMeanMs:Double=0.0,val trackingMeanMs:Double=0.0,val replacedFrames:Long=0)

/** Short-lived geometric IDs; no appearance, face, or biometric features are retained. */
object PersonTrackAssociator {
    private data class Track(val id: Long, val box: NormalizedZone, val timestamp: Long)
    private val tracks = LinkedHashMap<Long, Track>(); private var nextId = 1L
    @Synchronized fun update(detections: List<AiPersonDetection>, timestampNs: Long): List<AiPersonDetection> {
        tracks.entries.removeAll { timestampNs - it.value.timestamp > 700_000_000L }
        val candidates = tracks.values.flatMap { tr -> detections.indices.map { i -> Triple(iou(tr.box, detections[i].bounds), tr.id, i) } }
            .filter { it.first >= .12f }.sortedByDescending { it.first }
        val usedTracks = HashSet<Long>(); val usedDetections = HashSet<Int>(); val ids = HashMap<Int, Long>()
        candidates.forEach { (_, id, idx) -> if (usedTracks.add(id) && usedDetections.add(idx)) ids[idx] = id }
        val result = detections.mapIndexed { i, det ->
            val id = ids[i] ?: nextId++
            tracks[id] = Track(id, det.bounds, timestampNs)
            det.copy(trackId = id)
        }
        return result
    }
    @Synchronized fun reset() { tracks.clear(); nextId = 1L }
    private fun iou(a: NormalizedZone, b: NormalizedZone): Float {
        val w = max(0f, min(a.right, b.right) - max(a.left, b.left)); val h = max(0f, min(a.bottom, b.bottom) - max(a.top, b.top))
        val intersection = w * h; val union = (a.right-a.left)*(a.bottom-a.top) + (b.right-b.left)*(b.bottom-b.top) - intersection
        return if (union > 0) intersection / union else 0f
    }
}
