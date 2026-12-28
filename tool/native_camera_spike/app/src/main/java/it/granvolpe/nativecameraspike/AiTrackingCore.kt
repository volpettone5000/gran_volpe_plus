package it.granvolpe.nativecameraspike

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

enum class AiTrackState { TENTATIVE, CONFIRMED, TEMPORARILY_LOST, TERMINATED }
enum class AiReferenceMode { BOTTOM_CENTER, LOWER_BODY, TORSO_ESTIMATE }
enum class AiCrossingState { APPROACHING, ARMED, CROSSING_PENDING, CROSSED, EXITED }
enum class AiDetectionDisposition { RAW, CANDIDATE, TRACKED, REJECTED_CLASS, REJECTED_CONFIDENCE, REJECTED_GEOMETRY, REJECTED_STALE_TIMESTAMP, DUPLICATE_SUPPRESSED }

/** Invalidates asynchronous results on STOP/session turnover without blocking the inference worker. */
class AiInferenceSessionGate {
    private val generation=java.util.concurrent.atomic.AtomicLong(0)
    fun token():Long=generation.get()
    fun invalidate():Long=generation.incrementAndGet()
    fun mayPublish(token:Long):Boolean=token==generation.get()
}

data class AiTrackingConfig(
    val createConfidence: Float = .60f,
    val maintainConfidence: Float = .35f,
    val candidateConfidence: Float = .20f,
    val minArea: Float = .002f,
    val maxArea: Float = .95f,
    val minHeight: Float = .035f,
    val maxAspectRatio: Float = 5f,
    val maxTrackAgeNs: Long = 700_000_000L,
    val confirmationHits: Int = 3,
    val hysteresis: Float = .018f,
    val stableSideHits: Int = 2,
    val maxCrossingIntervalNs: Long = 900_000_000L,
    val referenceMode: AiReferenceMode = AiReferenceMode.BOTTOM_CENTER,
    val torsoPercent: Float = .55f
) {
    init {
        require(candidateConfidence in 0f..maintainConfidence)
        require(maintainConfidence <= createConfidence && createConfidence <= 1f)
        require(minArea > 0f && maxArea <= 1f && minArea < maxArea)
        require(minHeight in .005f..1f && maxAspectRatio > 0f)
        require(maxTrackAgeNs > 0 && confirmationHits >= 2)
        require(hysteresis in .003f.. .15f && stableSideHits >= 1 && maxCrossingIntervalNs > 0)
        require(torsoPercent in .2f.. .8f)
    }
}

data class AiDetectionDiagnostic(val detection: AiPersonDetection, val disposition: AiDetectionDisposition, val reason: String)
data class AiCrossing(
    val eventId: Long,
    val trackId: Long,
    val direction: MotionDirection,
    val crossingPoint: NormalizedPoint,
    val firstTimestampNs: Long,
    val secondTimestampNs: Long,
    val timestampNs: Long,
    val distanceBefore: Float,
    val distanceAfter: Float,
    val confidence: Float,
    val uncertain: Boolean,
    val uncertaintyReason: String?
)
data class AiTrackingFrame(
    val observations: List<AiPersonDetection>,
    val crossings: List<AiCrossing>,
    val diagnostics: List<AiDetectionDiagnostic>,
    val rawCount: Int,
    val candidateCount: Int,
    val confirmedCount: Int,
    val lostCount: Int,
    val suppressedDuplicates: Int
)

/** Geometry-only tracker. It retains short-lived boxes and timestamps, never appearance features. */
class AiPersonTrackingCore(initialConfig: AiTrackingConfig = AiTrackingConfig()) {
    @Volatile var config = initialConfig
    private data class Track(
        val id: Long,
        var box: NormalizedZone,
        var reference: NormalizedPoint,
        var timestampNs: Long,
        var vx: Float = 0f,
        var vy: Float = 0f,
        var hits: Int = 1,
        var misses: Int = 0,
        var confidence: Float = 0f,
        var state: AiTrackState = AiTrackState.TENTATIVE,
        var crossingState: AiCrossingState = AiCrossingState.APPROACHING,
        var stableSide: Int = 0,
        var stableHits: Int = 0,
        var stablePoint: NormalizedPoint? = null,
        var stableTimestampNs: Long = 0,
        var stableDistance: Float = 0f,
        var lastCrossingNs: Long = 0,
        var pendingCrossing: AiCrossing? = null,
        val trajectory: ArrayDeque<NormalizedPoint> = ArrayDeque()
    )
    private val tracks = LinkedHashMap<Long, Track>()
    private var nextTrackId = 1L
    private var nextEventId = 1L
    private var lastUpdateTimestampNs=0L
    @Synchronized fun reset() { tracks.clear(); nextTrackId = 1; nextEventId = 1;lastUpdateTimestampNs=0L }

    @Synchronized fun update(raw: List<AiPersonDetection>, timestampNs: Long, line: FinishLine, mode: AiReferenceMode = config.referenceMode): AiTrackingFrame {
        require(timestampNs >= 0)
        val c = config
        if(timestampNs<=lastUpdateTimestampNs) {
            val stale=raw.map { AiDetectionDiagnostic(it,AiDetectionDisposition.REJECTED_STALE_TIMESTAMP,"source_timestamp_not_newer_than_previous_ai_observation") }
            return AiTrackingFrame(emptyList(),emptyList(),stale,raw.size,0,tracks.values.count { it.state==AiTrackState.CONFIRMED },tracks.values.count { it.state==AiTrackState.TEMPORARILY_LOST },0)
        }
        lastUpdateTimestampNs=timestampNs
        val diag = ArrayList<AiDetectionDiagnostic>(raw.size)
        val valid = ArrayList<Pair<Int, AiPersonDetection>>()
        raw.forEachIndexed { index, det ->
            val b = det.bounds
            val area = (b.right-b.left)*(b.bottom-b.top)
            val h = b.bottom-b.top
            val aspect = (b.right-b.left) / h.coerceAtLeast(.0001f)
            val reason = when {
                det.classId != AiPersonDetector.PERSON_COCO_CATEGORY_ID -> "class_id_not_person"
                det.confidence < c.candidateConfidence -> "confidence_below_candidate_floor"
                area !in c.minArea..c.maxArea -> "area_out_of_range"
                h < c.minHeight -> "height_below_minimum"
                aspect > c.maxAspectRatio -> "aspect_ratio_too_wide"
                else -> null
            }
            if (reason != null) diag += AiDetectionDiagnostic(det, if(det.classId != AiPersonDetector.PERSON_COCO_CATEGORY_ID) AiDetectionDisposition.REJECTED_CLASS else if(det.confidence<c.candidateConfidence) AiDetectionDisposition.REJECTED_CONFIDENCE else AiDetectionDisposition.REJECTED_GEOMETRY, reason)
            else { valid += index to det; diag += AiDetectionDiagnostic(det, AiDetectionDisposition.CANDIDATE, if(det.confidence<c.createConfidence) "candidate_below_create_threshold" else "confidence_at_or_above_create_threshold") }
        }

        // Conservative same-frame suppression: nested low-score boxes must be much smaller and
        // weaker than the containing box. Similar-size overlaps remain separate people.
        val suppressed = HashSet<Int>()
        for (i in valid.indices) for (j in i+1 until valid.size) {
            val (ii,a)=valid[i]; val (jj,b)=valid[j]
            if (ii in suppressed || jj in suppressed) continue
            val aa=area(a.bounds); val ab=area(b.bounds)
            val smallIndex:Int; val small:AiPersonDetection; val large:AiPersonDetection; val smallArea:Float; val largeArea:Float
            if(aa<=ab) { smallIndex=ii;small=a;large=b;smallArea=aa;largeArea=ab }
            else { smallIndex=jj;small=b;large=a;smallArea=ab;largeArea=aa }
            val intersection=intersection(small.bounds,large.bounds)
            val inside=intersection / smallArea.coerceAtLeast(.000001f)
            val centerDistance=distance(center(small.bounds),center(large.bounds))
            if(inside>=.88f && smallArea/largeArea<=.28f && small.confidence<=.50f && large.confidence-small.confidence>=.12f && centerDistance<.24f) {
                suppressed += smallIndex
                diag[smallIndex]=AiDetectionDiagnostic(small,AiDetectionDisposition.DUPLICATE_SUPPRESSED,"nested_weak_box_inside_stronger_detection; overlapMin=$inside; areaRatio=${smallArea/largeArea}")
            }
        }
        val candidates=valid.filter { it.first !in suppressed }
        val expired=tracks.values.filter { timestampNs-it.timestampNs>c.maxTrackAgeNs }
        expired.forEach { it.state=AiTrackState.TERMINATED; tracks.remove(it.id) }
        val live=tracks.values.toList()
        val pairs=ArrayList<Triple<Double,Long,Int>>()
        for(tr in live) for((_,det) in candidates) {
            val dt=((timestampNs-tr.timestampNs).coerceAtLeast(1L)/1e9).toFloat()
            val predicted=translate(tr.box,tr.vx*dt,tr.vy*dt)
            val iou=iou(predicted,det.bounds)
            val centerCost=(distance(center(predicted),center(det.bounds))/hypot(predicted.right-predicted.left,predicted.bottom-predicted.top).coerceAtLeast(.04f)).toDouble()
            val sizeRatio=(min(area(predicted),area(det.bounds))/max(area(predicted),area(det.bounds)).coerceAtLeast(.00001f)).toDouble()
            val cost=(1.0-iou)*.62+centerCost*.28+(1.0-sizeRatio)*.10
            if(iou>=.015f || centerCost<1.10) pairs += Triple(cost,tr.id,candidates.first { it.second===det }.first)
        }
        val assignedTrack=HashSet<Long>(); val assignedDetection=HashSet<Int>(); val assignment=HashMap<Int,Long>()
        pairs.sortedBy { it.first }.forEach { (cost,id,index) ->
            if(cost<1.35 && assignedTrack.add(id) && assignedDetection.add(index)) assignment[index]=id
        }
        val accepted=ArrayList<AiPersonDetection>()
        val observedTrackIds=HashSet<Long>()
        val crossings=ArrayList<AiCrossing>()
        for((index,det) in candidates) {
            val existingId=assignment[index]
            if(existingId==null && det.confidence<c.maintainConfidence) {
                diag[index]=AiDetectionDiagnostic(det,AiDetectionDisposition.REJECTED_CONFIDENCE,"isolated_detection_below_track_maintenance_threshold")
                continue
            }
            val ref=reference(det.bounds,mode,c.torsoPercent)
            val tr=if(existingId!=null) tracks.getValue(existingId) else Track(nextTrackId++,det.bounds,ref,timestampNs,confidence=det.confidence,
                state=if(det.confidence>=c.createConfidence) AiTrackState.CONFIRMED else AiTrackState.TENTATIVE).also { tracks[it.id]=it }
            observedTrackIds += tr.id
            val previousRef=tr.reference; val previousTs=tr.timestampNs
            if(existingId!=null) {
                val dt=((timestampNs-previousTs).coerceAtLeast(1L)/1e9).toFloat()
                val measuredX=(ref.x-previousRef.x)/dt; val measuredY=(ref.y-previousRef.y)/dt
                tr.vx=tr.vx*.45f+measuredX*.55f; tr.vy=tr.vy*.45f+measuredY*.55f
                if(det.confidence>=c.maintainConfidence) tr.hits++
                tr.misses=0; tr.confidence=det.confidence
                if(tr.hits>=c.confirmationHits || det.confidence>=c.createConfidence) tr.state=AiTrackState.CONFIRMED
            }
            tr.box=det.bounds;tr.reference=ref;tr.timestampNs=timestampNs
            tr.trajectory.addLast(ref);while(tr.trajectory.size>8) tr.trajectory.removeFirst()
            if(tr.state==AiTrackState.CONFIRMED) crossings += updateCrossing(tr,ref,timestampNs,line,c)
            accepted += det.copy(trackId=tr.id,predicted=false,state=tr.state,trajectory=tr.trajectory.toList(),velocityX=tr.vx,velocityY=tr.vy)
            diag[index]=AiDetectionDiagnostic(det,AiDetectionDisposition.TRACKED,if(tr.state==AiTrackState.CONFIRMED) "confirmed_track_${tr.id}" else "tentative_track_${tr.id}")
        }
        for(tr in tracks.values) if(tr.id !in observedTrackIds) {
            // Unmatched tracks are retained for real-time based prediction; no predicted position
            // is allowed to create crossing evidence.
            if(timestampNs-tr.timestampNs>0 && timestampNs-tr.timestampNs<=c.maxTrackAgeNs) { tr.state=AiTrackState.TEMPORARILY_LOST;tr.misses++ }
        }
        val predicted=tracks.values.filter { it.state==AiTrackState.TEMPORARILY_LOST && timestampNs-it.timestampNs in 1..c.maxTrackAgeNs }.map { tr ->
            val dt=(timestampNs-tr.timestampNs)/1e9f
            AiPersonDetection(translate(tr.box,tr.vx*dt,tr.vy*dt),tr.confidence,AiPersonDetector.PERSON_COCO_CATEGORY_ID,tr.id,true,tr.state,tr.trajectory.toList(),tr.vx,tr.vy)
        }
        return AiTrackingFrame(accepted+predicted,crossings,diag,raw.size,candidates.size,tracks.values.count { it.state==AiTrackState.CONFIRMED },tracks.values.count { it.state==AiTrackState.TEMPORARILY_LOST },suppressed.size)
    }

    private fun updateCrossing(tr:Track,p:NormalizedPoint,ts:Long,line:FinishLine,c:AiTrackingConfig):List<AiCrossing> {
        val d=FinishLineGeometry.signedDistance(line,p)
        val side=when { d>c.hysteresis -> 1; d< -c.hysteresis -> -1; else -> 0 }
        if(side==0) { tr.crossingState=if(tr.stableSide==0) AiCrossingState.APPROACHING else AiCrossingState.CROSSING_PENDING;return emptyList() }
        if(tr.stableSide==0 || side==tr.stableSide) {
            tr.stableHits=if(side==tr.stableSide) tr.stableHits+1 else 1
            tr.stableSide=side;tr.stablePoint=p;tr.stableTimestampNs=ts;tr.stableDistance=d
            val pending=tr.pendingCrossing
            if(pending!=null && tr.stableHits>=c.stableSideHits) {
                tr.lastCrossingNs=pending.timestampNs;tr.pendingCrossing=null;tr.crossingState=AiCrossingState.CROSSED
                return listOf(pending)
            }
            tr.crossingState=if(pending!=null) AiCrossingState.CROSSING_PENDING else if(tr.stableHits>=c.stableSideHits) AiCrossingState.ARMED else AiCrossingState.APPROACHING
            return emptyList()
        }
        val before=tr.stablePoint ?: p;val t0=tr.stableTimestampNs;val d0=tr.stableDistance
        val hit=FinishLineGeometry.intersection(line,before,p)
        val elapsed=ts-t0
        if(hit==null || hit.segmentFraction !in 0f..1f) { tr.crossingState=AiCrossingState.EXITED;tr.stableSide=side;tr.stablePoint=p;tr.stableTimestampNs=ts;tr.stableDistance=d;tr.stableHits=1;return emptyList() }
        if(elapsed<=0L || elapsed>c.maxCrossingIntervalNs) {
            tr.crossingState=AiCrossingState.EXITED;tr.stableSide=side;tr.stablePoint=p;tr.stableTimestampNs=ts;tr.stableDistance=d;tr.stableHits=1;return emptyList()
        }
        tr.crossingState=AiCrossingState.CROSSING_PENDING
        val acceptedWay=(tr.stableSide==-line.validSide && side==line.validSide)
        val alpha=(d0/(d0-d)).toDouble().coerceIn(0.0,1.0)
        val event=if(acceptedWay && tr.pendingCrossing==null) AiCrossing(
            nextEventId++,tr.id,if(abs(p.x-before.x)>=abs(p.y-before.y)) { if(p.x>before.x) MotionDirection.LEFT_TO_RIGHT else MotionDirection.RIGHT_TO_LEFT } else { if(p.y>before.y) MotionDirection.TOP_TO_BOTTOM else MotionDirection.BOTTOM_TO_TOP },
            hit.point,t0,ts,(t0+(elapsed*alpha).toLong()),d0,d,tr.confidence,
            elapsed>500_000_000L || tr.confidence<c.createConfidence,
            when { elapsed>500_000_000L -> "source_interval_over_500ms";tr.confidence<c.createConfidence -> "moderate_confidence_track";else -> null }
        ) else null
        tr.pendingCrossing=event
        tr.stableSide=side;tr.stablePoint=p;tr.stableTimestampNs=ts;tr.stableDistance=d;tr.stableHits=1
        tr.crossingState=if(event!=null) AiCrossingState.CROSSING_PENDING else AiCrossingState.EXITED
        return emptyList()
    }
    private fun reference(b:NormalizedZone,m:AiReferenceMode,torso:Float)=NormalizedPoint((b.left+b.right)/2f,when(m){AiReferenceMode.BOTTOM_CENTER->b.bottom;AiReferenceMode.LOWER_BODY->b.top+(b.bottom-b.top)*.85f;AiReferenceMode.TORSO_ESTIMATE->b.top+(b.bottom-b.top)*torso}.coerceIn(0f,1f))
    private fun center(b:NormalizedZone)=NormalizedPoint((b.left+b.right)/2f,(b.top+b.bottom)/2f)
    private fun area(b:NormalizedZone)=(b.right-b.left)*(b.bottom-b.top)
    private fun distance(a:NormalizedPoint,b:NormalizedPoint)=hypot(a.x-b.x,a.y-b.y)
    private fun intersection(a:NormalizedZone,b:NormalizedZone)=max(0f,min(a.right,b.right)-max(a.left,b.left))*max(0f,min(a.bottom,b.bottom)-max(a.top,b.top))
    private fun iou(a:NormalizedZone,b:NormalizedZone):Float { val i=intersection(a,b);return i/(area(a)+area(b)-i).coerceAtLeast(.000001f) }
    private fun translate(b:NormalizedZone,dx:Float,dy:Float)=NormalizedZone((b.left+dx).coerceIn(0f,.999f),(b.top+dy).coerceIn(0f,.999f),(b.right+dx).coerceIn(.001f,1f),(b.bottom+dy).coerceIn(.001f,1f))
}
