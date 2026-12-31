package it.granvolpe.nativecameraspike

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

enum class AiTrackState { TENTATIVE, CONFIRMED, TEMPORARILY_LOST, TERMINATED }
enum class AiReferenceMode { BOTTOM_CENTER, LOWER_BODY, TORSO_ESTIMATE }
enum class AiCrossingState { APPROACHING, ARMED, CROSSING_PENDING, CROSSED, EXITED }
enum class AiDetectionDisposition { RAW, CANDIDATE, TRACKED, REASSOCIATED, WEAK_ASSOCIATED, REJECTED_CLASS, REJECTED_CONFIDENCE, REJECTED_GEOMETRY, REJECTED_STALE_TIMESTAMP, DUPLICATE_SUPPRESSED, REFERENCE_OUTLIER_HELD }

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
    val torsoPercent: Float = .55f,
    val referenceDimensionJumpRatio: Float = 1.8f,
    val referenceJumpFloor: Float = .14f,
    val referenceDimensionJumpRatioTight: Float = 1.4f,
    val globalAssignmentEnabled:Boolean = false,
    val replayTentativeHistory:Boolean = false,
    val visualTrackingEnabled:Boolean = false,
    val referenceExtremeJumpFloor:Float = .38f,
    val tightReferenceOutlierGuardEnabled:Boolean = false,
    val byteTrackTwoStageEnabled:Boolean = false,
    val lostTrackReassociationEnabled:Boolean = false,
    val edgeAdaptiveConfirmationEnabled:Boolean = false,
    val identityContinuityGuardEnabled:Boolean = false,
    val maxReassociationAgeNs:Long = 1_500_000_000L,
    val edgeAdaptiveStartY:Float = .82f,
    val edgeAdaptiveMinimumHits:Int = 4,
    val edgeAdaptiveMinimumSpanNs:Long = 250_000_000L
) {
    init {
        require(candidateConfidence in 0f..maintainConfidence)
        require(maintainConfidence <= createConfidence && createConfidence <= 1f)
        require(minArea > 0f && maxArea <= 1f && minArea < maxArea)
        require(minHeight in .005f..1f && maxAspectRatio > 0f)
        require(maxTrackAgeNs > 0 && confirmationHits >= 2)
        require(hysteresis in .003f.. .15f && stableSideHits >= 1 && maxCrossingIntervalNs > 0)
        require(torsoPercent in .2f.. .8f)
        require(referenceDimensionJumpRatio in 1.2f..4f && referenceJumpFloor in .05f.. .4f)
        require(referenceDimensionJumpRatioTight in 1.2f..referenceDimensionJumpRatio)
        require(referenceExtremeJumpFloor in .2f.. .7f)
        require(maxReassociationAgeNs in maxTrackAgeNs..5_000_000_000L)
        require(edgeAdaptiveStartY in .7f.. .98f && edgeAdaptiveMinimumHits>=3 && edgeAdaptiveMinimumSpanNs>=0L)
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
    val uncertaintyReason: String?,
    val confirmedTimestampNs: Long = 0L,
    val referenceBefore: NormalizedPoint = crossingPoint,
    val referenceAfter: NormalizedPoint = crossingPoint,
    val temporalUncertaintyNs: Long = (secondTimestampNs-firstTimestampNs).coerceAtLeast(0L)/2
)
data class AiTrackingFrame(
    val observations: List<AiPersonDetection>,
    val crossings: List<AiCrossing>,
    val diagnostics: List<AiDetectionDiagnostic>,
    val rawCount: Int,
    val candidateCount: Int,
    val confirmedCount: Int,
    val lostCount: Int,
    val suppressedDuplicates: Int,
    val reassociatedCount:Int = 0
)

/** Geometry-only tracker. It retains short-lived boxes and timestamps, never appearance features. */
class AiPersonTrackingCore(initialConfig: AiTrackingConfig = AiTrackingConfig()) {
    @Volatile var config = initialConfig
    private data class Track(
        val id: Long,
        var box: NormalizedZone,
        var reference: NormalizedPoint,
        var timestampNs: Long,
        var referenceTimestampNs: Long = timestampNs,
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
        val trajectory: ArrayDeque<NormalizedPoint> = ArrayDeque(),
        val recentHeights: ArrayDeque<Float> = ArrayDeque(),
        val referenceHistory: ArrayDeque<ReferenceSample> = ArrayDeque()
    )
    private data class ReferenceSample(val point:NormalizedPoint,val timestampNs:Long)
    private val tracks = LinkedHashMap<Long, Track>()
    private val lostTrackMemory = ArrayList<Track>()
    private var nextTrackId = 1L
    private var nextEventId = 1L
    private var lastUpdateTimestampNs=0L
    @Synchronized fun reset() { tracks.clear();lostTrackMemory.clear(); nextTrackId = 1; nextEventId = 1;lastUpdateTimestampNs=0L }
    @Synchronized fun snapshotTrackBoxes():Map<Long,NormalizedZone> = tracks.values.filter { it.state!=AiTrackState.TERMINATED }.associate { it.id to it.box }

    @Synchronized fun update(raw: List<AiPersonDetection>, timestampNs: Long, line: FinishLine, mode: AiReferenceMode = config.referenceMode,
                             visualShifts:Map<Long,Pair<Float,Float>> = emptyMap()): AiTrackingFrame {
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
                det.classId != PersonDetectionConstants.PERSON_COCO_CATEGORY_ID -> "class_id_not_person"
                det.confidence < c.candidateConfidence -> "confidence_below_candidate_floor"
                area !in c.minArea..c.maxArea -> "area_out_of_range"
                h < c.minHeight -> "height_below_minimum"
                aspect > c.maxAspectRatio -> "aspect_ratio_too_wide"
                else -> null
            }
            if (reason != null) diag += AiDetectionDiagnostic(det, if(det.classId != PersonDetectionConstants.PERSON_COCO_CATEGORY_ID) AiDetectionDisposition.REJECTED_CLASS else if(det.confidence<c.candidateConfidence) AiDetectionDisposition.REJECTED_CONFIDENCE else AiDetectionDisposition.REJECTED_GEOMETRY, reason)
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
        lostTrackMemory.removeAll { timestampNs-it.timestampNs>c.maxReassociationAgeNs }
        val expired=tracks.values.filter { timestampNs-it.timestampNs>c.maxTrackAgeNs }
        expired.forEach { tr->
            tracks.remove(tr.id)
            if(c.lostTrackReassociationEnabled && tr.state!=AiTrackState.TENTATIVE) {
                tr.state=AiTrackState.TEMPORARILY_LOST
                if(lostTrackMemory.none { it.id==tr.id }) lostTrackMemory+=tr
            } else tr.state=AiTrackState.TERMINATED
        }
        val live=tracks.values.toList()
        fun assign(ts:Long,trackSet:List<Track>,detectionSet:List<Pair<Int,AiPersonDetection>>):Map<Int,Long> =
            if(c.globalAssignmentEnabled || c.visualTrackingEnabled || c.byteTrackTwoStageEnabled || c.identityContinuityGuardEnabled)
                globalAssignment(trackSet,detectionSet,ts,mode,c,visualShifts)
            else greedyAssignment(trackSet,detectionSet,ts,mode,c)
        val assignment=if(c.byteTrackTwoStageEnabled) {
            val high=candidates.filter { it.second.confidence>=c.maintainConfidence }
            val weak=candidates.filter { it.second.confidence<c.maintainConfidence }
            val first=assign(timestampNs,live,high)
            val used=first.values.toSet()
            val eligible=live.filter { it.id !in used && it.state==AiTrackState.CONFIRMED }
            first+assign(timestampNs,eligible,weak)
        } else assign(timestampNs,live,candidates)
        val reassociated=HashMap<Int,Long>()
        if(c.lostTrackReassociationEnabled && lostTrackMemory.isNotEmpty()) {
            val unused=candidates.filter { it.first !in assignment && it.second.confidence>=c.candidateConfidence }
            reassociateLostTracks(lostTrackMemory,unused,timestampNs)?.forEach { (index,tr)->
                lostTrackMemory.removeAll { it.id==tr.id }
                tr.state=AiTrackState.CONFIRMED;tr.misses=0;tracks[tr.id]=tr
                reassociated[index]=tr.id
            }
        }
        val allAssignments=assignment+reassociated
        val accepted=ArrayList<AiPersonDetection>()
        val observedTrackIds=HashSet<Long>()
        val crossings=ArrayList<AiCrossing>()
        for((index,det) in candidates) {
            val existingId=allAssignments[index]
            if(existingId==null && det.confidence<c.maintainConfidence) {
                diag[index]=AiDetectionDiagnostic(det,AiDetectionDisposition.REJECTED_CONFIDENCE,"isolated_detection_below_track_maintenance_threshold")
                continue
            }
            val ref=reference(det.bounds,mode,c.torsoPercent)
            val tr=if(existingId!=null) tracks.getValue(existingId) else Track(nextTrackId++,det.bounds,ref,timestampNs,confidence=det.confidence,
                state=if(det.confidence>=c.createConfidence) AiTrackState.CONFIRMED else AiTrackState.TENTATIVE).also { tracks[it.id]=it }
            observedTrackIds += tr.id
            val wasConfirmed=tr.state==AiTrackState.CONFIRMED
            val previousRef=tr.reference; val previousTs=tr.referenceTimestampNs
            val boxHeight=(det.bounds.bottom-det.bounds.top).coerceAtLeast(.0001f)
            val medianHeight=median(tr.recentHeights)
            val dimensionRatio=if(medianHeight>0f) max(boxHeight/medianHeight,medianHeight/boxHeight) else 1f
            val latestHeight=tr.recentHeights.lastOrNull() ?: medianHeight
            val latestRatio=if(latestHeight>0f) max(boxHeight/latestHeight,latestHeight/boxHeight) else 1f
            val jumpLimit=max(c.referenceJumpFloor,medianHeight*.4f)
            val referenceJump=abs(ref.y-previousRef.y)
            val referenceOutlier=existingId!=null && medianHeight>0f && abs(ref.y-previousRef.y)>jumpLimit &&
                (dimensionRatio>c.referenceDimensionJumpRatio || (c.tightReferenceOutlierGuardEnabled && latestRatio>c.referenceDimensionJumpRatioTight && referenceJump>c.referenceExtremeJumpFloor))
            if(existingId!=null) {
                val dt=((timestampNs-previousTs).coerceAtLeast(1L)/1e9).toFloat()
                if(!referenceOutlier) {
                    val measuredX=(ref.x-previousRef.x)/dt; val measuredY=(ref.y-previousRef.y)/dt
                    tr.vx=tr.vx*.45f+measuredX*.55f; tr.vy=tr.vy*.45f+measuredY*.55f
                    tr.reference=ref;tr.referenceTimestampNs=timestampNs
                }
                if(det.confidence>=c.maintainConfidence) tr.hits++
                tr.misses=0; tr.confidence=det.confidence
                if(tr.hits>=c.confirmationHits || det.confidence>=c.createConfidence) tr.state=AiTrackState.CONFIRMED
            }
            tr.box=det.bounds;tr.timestampNs=timestampNs
            if(existingId==null) { tr.reference=ref;tr.referenceTimestampNs=timestampNs }
            if(!referenceOutlier) {
                tr.recentHeights.addLast(boxHeight);while(tr.recentHeights.size>7)tr.recentHeights.removeFirst()
                tr.trajectory.addLast(tr.reference);while(tr.trajectory.size>8) tr.trajectory.removeFirst()
                tr.referenceHistory.addLast(ReferenceSample(tr.reference,timestampNs));while(tr.referenceHistory.size>16)tr.referenceHistory.removeFirst()
            }
            if(tr.state==AiTrackState.CONFIRMED && !referenceOutlier) {
                val samples=if(!wasConfirmed && c.replayTentativeHistory) tr.referenceHistory.toList() else listOf(ReferenceSample(tr.reference,timestampNs))
                if(!wasConfirmed) { tr.stableSide=0;tr.stableHits=0;tr.stablePoint=null;tr.pendingCrossing=null;tr.crossingState=AiCrossingState.APPROACHING }
                samples.forEach { crossings += updateCrossing(tr,it.point,it.timestampNs,line,c) }
            }
            accepted += det.copy(trackId=tr.id,predicted=false,state=tr.state,trajectory=tr.trajectory.toList(),velocityX=tr.vx,velocityY=tr.vy,sourceReference=ref,stableReference=tr.reference,referenceAnomaly=if(referenceOutlier) "box_height_jump_ratio_${"%.2f".format(dimensionRatio)}_reference_held" else null)
            diag[index]=when {
                referenceOutlier -> AiDetectionDiagnostic(det,AiDetectionDisposition.REFERENCE_OUTLIER_HELD,"box_height_jump_ratio_${"%.2f".format(dimensionRatio)}_reference_held")
                index in reassociated -> AiDetectionDiagnostic(det,AiDetectionDisposition.REASSOCIATED,"lost_track_reassociated_${tr.id}")
                existingId!=null && c.byteTrackTwoStageEnabled && det.confidence<c.maintainConfidence -> AiDetectionDiagnostic(det,AiDetectionDisposition.WEAK_ASSOCIATED,"byte_track_low_score_associated_to_confirmed_track_${tr.id}")
                else -> AiDetectionDiagnostic(det,AiDetectionDisposition.TRACKED,if(tr.state==AiTrackState.CONFIRMED) "confirmed_track_${tr.id}" else "tentative_track_${tr.id}")
            }
        }
        for(tr in tracks.values) if(tr.id !in observedTrackIds) {
            // Unmatched tracks are retained for real-time based prediction; no predicted position
            // is allowed to create crossing evidence.
            if(timestampNs-tr.timestampNs>0 && timestampNs-tr.timestampNs<=c.maxTrackAgeNs) { tr.state=AiTrackState.TEMPORARILY_LOST;tr.misses++ }
        }
        val predicted=tracks.values.filter { it.state==AiTrackState.TEMPORARILY_LOST && timestampNs-it.timestampNs in 1..c.maxTrackAgeNs }.map { tr ->
            val dt=(timestampNs-tr.timestampNs)/1e9f
            AiPersonDetection(translate(tr.box,tr.vx*dt,tr.vy*dt),tr.confidence,PersonDetectionConstants.PERSON_COCO_CATEGORY_ID,tr.id,true,tr.state,tr.trajectory.toList(),tr.vx,tr.vy)
        }
        val orderedCrossings=crossings.sortedBy { it.timestampNs }.map { it.copy(eventId=nextEventId++) }
        return AiTrackingFrame(accepted+predicted,orderedCrossings,diag,raw.size,candidates.size,tracks.values.count { it.state==AiTrackState.CONFIRMED },tracks.values.count { it.state==AiTrackState.TEMPORARILY_LOST },suppressed.size,reassociated.size)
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
                return listOf(pending.copy(eventId=0L,confirmedTimestampNs=ts))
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
            0L,tr.id,if(abs(p.x-before.x)>=abs(p.y-before.y)) { if(p.x>before.x) MotionDirection.LEFT_TO_RIGHT else MotionDirection.RIGHT_TO_LEFT } else { if(p.y>before.y) MotionDirection.TOP_TO_BOTTOM else MotionDirection.BOTTOM_TO_TOP },
            hit.point,t0,ts,(t0+(elapsed*alpha).toLong()),d0,d,tr.confidence,
            elapsed>500_000_000L || tr.confidence<c.createConfidence,
            when { elapsed>500_000_000L -> "source_interval_over_500ms";tr.confidence<c.createConfidence -> "moderate_confidence_track";else -> null },
            0L,before,p,elapsed/2
        ) else null
        val historyStart=tr.referenceHistory.firstOrNull()?.timestampNs ?: t0
        if(event!=null && c.edgeAdaptiveConfirmationEnabled && hit.point.y>=c.edgeAdaptiveStartY &&
            tr.hits>=c.edgeAdaptiveMinimumHits && ts-historyStart>=c.edgeAdaptiveMinimumSpanNs) {
            tr.pendingCrossing=null;tr.lastCrossingNs=event.timestampNs;tr.crossingState=AiCrossingState.CROSSED
            tr.stableSide=side;tr.stablePoint=p;tr.stableTimestampNs=ts;tr.stableDistance=d;tr.stableHits=1
            return listOf(event.copy(uncertain=true,uncertaintyReason=event.uncertaintyReason?:"edge_adaptive_confirmed_from_real_crossing_evidence",confirmedTimestampNs=ts))
        }
        tr.pendingCrossing=event
        tr.stableSide=side;tr.stablePoint=p;tr.stableTimestampNs=ts;tr.stableDistance=d;tr.stableHits=1
        tr.crossingState=if(event!=null) AiCrossingState.CROSSING_PENDING else AiCrossingState.EXITED
        return emptyList()
    }

    /** Global one-to-one assignment for the small person counts in a camera frame. */
    private fun globalAssignment(live:List<Track>,candidates:List<Pair<Int,AiPersonDetection>>,ts:Long,mode:AiReferenceMode,c:AiTrackingConfig,
                                 visualShifts:Map<Long,Pair<Float,Float>>):Map<Int,Long> {
        if(live.isEmpty() || candidates.isEmpty()) return emptyMap()
        val n=candidates.size
        val costs=Array(live.size) { DoubleArray(n) { Double.POSITIVE_INFINITY } }
        live.forEachIndexed { ti,tr -> candidates.forEachIndexed { di,pair ->
            val det=pair.second
            val dt=((ts-tr.timestampNs).coerceAtLeast(1L)/1e9).toFloat()
            val visual=visualShifts[tr.id]
            val predicted=translate(tr.box,visual?.first ?: tr.vx*dt,visual?.second ?: tr.vy*dt)
            val overlap=iou(predicted,det.bounds)
            val diagonal=hypot(predicted.right-predicted.left,predicted.bottom-predicted.top).coerceAtLeast(.04f)
            val centerDistance=distance(center(predicted),center(det.bounds))/diagonal
            val predictedReference=NormalizedPoint((tr.reference.x+(visual?.first ?: tr.vx*dt)).coerceIn(0f,1f),(tr.reference.y+(visual?.second ?: tr.vy*dt)).coerceIn(0f,1f))
            val footDistance=distance(predictedReference,reference(det.bounds,mode,c.torsoPercent))/(predicted.bottom-predicted.top).coerceAtLeast(.08f)
            val sizeRatio=(min(area(predicted),area(det.bounds))/max(area(predicted),area(det.bounds)).coerceAtLeast(.00001f))
            if((overlap<.005f && centerDistance>.8f) || (footDistance>1.5f && centerDistance>.45f)) return@forEachIndexed
            if(c.identityContinuityGuardEnabled) {
                val oldAspect=(predicted.right-predicted.left)/(predicted.bottom-predicted.top).coerceAtLeast(.001f)
                val newAspect=(det.bounds.right-det.bounds.left)/(det.bounds.bottom-det.bounds.top).coerceAtLeast(.001f)
                val aspectRatio=max(oldAspect/newAspect,newAspect/oldAspect)
                val heightRatio=max((predicted.bottom-predicted.top)/(det.bounds.bottom-det.bounds.top).coerceAtLeast(.001f),
                    (det.bounds.bottom-det.bounds.top)/(predicted.bottom-predicted.top).coerceAtLeast(.001f))
                if((heightRatio>2.6f && centerDistance>.32f) || (aspectRatio>2.8f && centerDistance>.32f) || (sizeRatio<.12f && centerDistance>.28f)) return@forEachIndexed
                val priorSpeed=hypot(tr.vx.toDouble(),tr.vy.toDouble())
                val measuredX=center(det.bounds).x-center(tr.box).x;val measuredY=center(det.bounds).y-center(tr.box).y
                val motionLength=hypot(measuredX.toDouble(),measuredY.toDouble())
                if(dt<.65f && priorSpeed>.18 && motionLength>.10 && tr.vx*measuredX+tr.vy*measuredY < -0.02f) return@forEachIndexed
            }
            costs[ti][di]=(1.0-overlap)*.35+centerDistance*.20+(1.0-sizeRatio)*.15+min(footDistance,2f)*.15
        } }
        if(n>20) {
            val used=HashSet<Int>();val result=HashMap<Int,Long>()
            live.forEachIndexed { ti,tr -> val di=(0 until n).filter { it !in used }.minByOrNull { costs[ti][it] };if(di!=null && costs[ti][di]<1.15) { used+=di;result[candidates[di].first]=tr.id } }
            return result
        }
        data class Choice(val cost:Double,val pairs:Map<Int,Long>)
        val memo=HashMap<Long,Choice>()
        val maskLimit=1 shl n
        fun solve(trackIndex:Int,mask:Int):Choice {
            if(trackIndex>=live.size) return Choice(0.0,emptyMap())
            val key=trackIndex.toLong()*maskLimit+mask
            memo[key]?.let{return it}
            val skipped=solve(trackIndex+1,mask)
            var best=Choice(skipped.cost+1.15,skipped.pairs)
            for(di in 0 until n) {
                val cost=costs[trackIndex][di]
                if(mask and (1 shl di)!=0 || cost>=1.15) continue
                val tail=solve(trackIndex+1,mask or (1 shl di))
                if(tail.cost+cost<best.cost) best=Choice(tail.cost+cost,tail.pairs+(candidates[di].first to live[trackIndex].id))
            }
            memo[key]=best;return best
        }
        return solve(0,0).pairs
    }

    private fun reassociateLostTracks(memory:List<Track>,detections:List<Pair<Int,AiPersonDetection>>,ts:Long):Map<Int,Track> {
        if(memory.isEmpty() || detections.isEmpty())return emptyMap()
        data class Edge(val track:Track,val detectionIndex:Int,val cost:Double)
        val edges=ArrayList<Edge>()
        for(tr in memory) for((index,det) in detections) {
            val dt=((ts-tr.timestampNs).coerceAtLeast(1L)/1e9).toFloat()
            if(dt<=0f || dt>config.maxReassociationAgeNs/1e9f)continue
            val predicted=translate(tr.box,tr.vx*dt,tr.vy*dt)
            val overlap=iou(predicted,det.bounds)
            val diagonal=hypot(predicted.right-predicted.left,predicted.bottom-predicted.top).coerceAtLeast(.05f)
            val centerDistance=distance(center(predicted),center(det.bounds))/diagonal
            val oldHeight=(tr.box.bottom-tr.box.top).coerceAtLeast(.001f);val newHeight=(det.bounds.bottom-det.bounds.top).coerceAtLeast(.001f)
            val heightRatio=max(oldHeight/newHeight,newHeight/oldHeight)
            if(heightRatio>3.2f || (overlap<.025f && centerDistance>.55f))continue
            val predictedFoot=tr.reference.y+tr.vy*dt
            val footDistance=abs(predictedFoot-reference(det.bounds,config.referenceMode,config.torsoPercent).y)/newHeight
            if(footDistance>2.4f && centerDistance>.3f)continue
            val cost=(1.0-overlap)*.55+centerDistance*.30+min(footDistance,2.4f)*.10+min(heightRatio-1.0f,2.2f)*.05
            edges+=Edge(tr,index,cost)
        }
        val ambiguousDet=edges.groupBy { it.detectionIndex }.filterValues { list->list.sortedBy { it.cost }.let { it.size>1 && it[1].cost-it[0].cost<.12 } }.keys
        val ambiguousTrack=edges.groupBy { it.track.id }.filterValues { list->list.sortedBy { it.cost }.let { it.size>1 && it[1].cost-it[0].cost<.12 } }.keys
        val usedTracks=HashSet<Long>();val usedDetections=HashSet<Int>();val result=HashMap<Int,Track>()
        edges.filter { it.detectionIndex !in ambiguousDet && it.track.id !in ambiguousTrack }.sortedBy { it.cost }.forEach { edge->
            if(edge.cost<1.10 && usedTracks.add(edge.track.id) && usedDetections.add(edge.detectionIndex)) result[edge.detectionIndex]=edge.track
        }
        return result
    }

    private fun greedyAssignment(live:List<Track>,candidates:List<Pair<Int,AiPersonDetection>>,ts:Long,mode:AiReferenceMode,c:AiTrackingConfig):Map<Int,Long> {
        val edges=ArrayList<Triple<Double,Long,Int>>()
        live.forEach { tr -> candidates.forEach { (index,det) ->
            val dt=((ts-tr.timestampNs).coerceAtLeast(1L)/1e9).toFloat();val predicted=translate(tr.box,tr.vx*dt,tr.vy*dt)
            val overlap=iou(predicted,det.bounds)
            val centerCost=distance(center(predicted),center(det.bounds))/hypot(predicted.right-predicted.left,predicted.bottom-predicted.top).coerceAtLeast(.04f)
            val sizeRatio=min(area(predicted),area(det.bounds))/max(area(predicted),area(det.bounds)).coerceAtLeast(.00001f)
            val cost=(1.0-overlap)*.62+centerCost*.28+(1.0-sizeRatio)*.10
            if(overlap>=.015f || centerCost<1.10f) edges+=Triple(cost,tr.id,index)
        } }
        val result=HashMap<Int,Long>();val tracksUsed=HashSet<Long>();val detectionsUsed=HashSet<Int>()
        edges.sortedBy { it.first }.forEach { (cost,id,index) -> if(cost<1.35 && tracksUsed.add(id) && detectionsUsed.add(index)) result[index]=id }
        return result
    }
    private fun reference(b:NormalizedZone,m:AiReferenceMode,torso:Float)=NormalizedPoint((b.left+b.right)/2f,when(m){AiReferenceMode.BOTTOM_CENTER->b.bottom;AiReferenceMode.LOWER_BODY->b.top+(b.bottom-b.top)*.85f;AiReferenceMode.TORSO_ESTIMATE->b.top+(b.bottom-b.top)*torso}.coerceIn(0f,1f))
    private fun median(values:Collection<Float>):Float { if(values.isEmpty())return 0f;val sorted=values.sorted();return sorted[sorted.size/2] }
    private fun center(b:NormalizedZone)=NormalizedPoint((b.left+b.right)/2f,(b.top+b.bottom)/2f)
    private fun area(b:NormalizedZone)=(b.right-b.left)*(b.bottom-b.top)
    private fun distance(a:NormalizedPoint,b:NormalizedPoint)=hypot(a.x-b.x,a.y-b.y)
    private fun intersection(a:NormalizedZone,b:NormalizedZone)=max(0f,min(a.right,b.right)-max(a.left,b.left))*max(0f,min(a.bottom,b.bottom)-max(a.top,b.top))
    private fun iou(a:NormalizedZone,b:NormalizedZone):Float { val i=intersection(a,b);return i/(area(a)+area(b)-i).coerceAtLeast(.000001f) }
    private fun translate(b:NormalizedZone,dx:Float,dy:Float)=NormalizedZone((b.left+dx).coerceIn(0f,.999f),(b.top+dy).coerceIn(0f,.999f),(b.right+dx).coerceIn(.001f,1f),(b.bottom+dy).coerceIn(.001f,1f))
}
