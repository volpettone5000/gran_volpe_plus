package it.granvolpe.nativecameraspike

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

enum class MotionLineAxis { VERTICAL, HORIZONTAL }
enum class MotionDirection { LEFT_TO_RIGHT, RIGHT_TO_LEFT, TOP_TO_BOTTOM, BOTTOM_TO_TOP, BOTH, UNKNOWN }
enum class MotionReadiness { CALIBRATING, READY, CANDIDATE, CONFIRMED }
enum class TrackState { NEW, TRACKING, APPROACHING, CROSSED, EXITING, LOST }
enum class CrossingMode { VALID_DIRECTION, REVERSE_DIRECTION, BOTH_DIRECTIONS }
enum class CameraPositionMode { FRONTALE, OBLIQUA, LATERALE }
enum class ReferencePointKind { LOWER_BODY_ESTIMATE, CENTROID_FALLBACK }
enum class DiagnosticVisualMode { NORMALE, TRACKING, MOVIMENTO, GEOMETRIA }
data class NormalizedPoint(val x:Float,val y:Float) { init { require(x in 0f..1f && y in 0f..1f) } }
data class FinishLine(val a:NormalizedPoint,val b:NormalizedPoint,val validSide:Int=1) {
    init { require(validSide==1 || validSide == -1);require(kotlin.math.hypot((b.x-a.x).toDouble(),(b.y-a.y).toDouble())>=.06) { "Segmento traguardo troppo corto" } }
    companion object {
        val FRONT=FinishLine(NormalizedPoint(.15f,.78f),NormalizedPoint(.85f,.78f))
        val OBLIQUE=FinishLine(NormalizedPoint(.18f,.76f),NormalizedPoint(.82f,.62f))
        val LATERAL=FinishLine(NormalizedPoint(.5f,.10f),NormalizedPoint(.5f,.90f))
    }
}
data class NormalizedCrop(val left:Float=0f,val top:Float=0f,val right:Float=1f,val bottom:Float=1f) {
    init { require(left>=0f && top>=0f && right<=1f && bottom<=1f && left<right && top<bottom) }
    companion object { val FULL=NormalizedCrop() }
}
data class LineCrossing(val fraction:Float,val point:NormalizedPoint,val segmentFraction:Float,val fromSide:Int,val toSide:Int)
object FinishLineGeometry {
    fun signedDistance(line:FinishLine,p:NormalizedPoint):Float {
        val dx=line.b.x-line.a.x;val dy=line.b.y-line.a.y
        return (dx*(p.y-line.a.y)-dy*(p.x-line.a.x))/kotlin.math.hypot(dx.toDouble(),dy.toDouble()).toFloat()
    }
    fun intersection(line:FinishLine,from:NormalizedPoint,to:NormalizedPoint):LineCrossing? {
        val d0=signedDistance(line,from);val d1=signedDistance(line,to)
        if(d0==d1 || d0*d1>0f) return null
        val fraction=(d0/(d0-d1)).coerceIn(0f,1f)
        val x=from.x+(to.x-from.x)*fraction;val y=from.y+(to.y-from.y)*fraction
        val dx=line.b.x-line.a.x;val dy=line.b.y-line.a.y;val lengthSquared=dx*dx+dy*dy
        val segmentFraction=((x-line.a.x)*dx+(y-line.a.y)*dy)/lengthSquared
        return LineCrossing(fraction,NormalizedPoint(x.coerceIn(0f,1f),y.coerceIn(0f,1f)),segmentFraction,if(d0<0f)-1 else 1,if(d1<0f)-1 else 1)
    }
}

object PreviewCoordinateMapper {
    fun previewToImage(u0: Float,v0: Float,w: Int,h: Int,rotation: Int,viewWidth: Int,viewHeight: Int,crop:NormalizedCrop=NormalizedCrop.FULL): Pair<Float,Float> {
        val rot=((rotation%360)+360)%360
        val cropW=(crop.right-crop.left)*w;val cropH=(crop.bottom-crop.top)*h
        val sourceAspect=if(rot==90||rot==270) cropH/cropW else cropW/cropH
        val viewAspect=viewWidth.toFloat()/viewHeight
        val u:Float; val v:Float
        if(sourceAspect>viewAspect) { val visible=viewAspect/sourceAspect;u=(1-visible)/2+u0*visible;v=v0 }
        else { val visible=sourceAspect/viewAspect;u=u0;v=(1-visible)/2+v0*visible }
        val raw=when(rot) {90->v to (1-u);180->(1-u) to (1-v);270->(1-v) to u;else->u to v}
        return (crop.left+raw.first*(crop.right-crop.left)) to (crop.top+raw.second*(crop.bottom-crop.top))
    }
}

data class PlannedPhoto(val offsetMs:Int,val targetTimestampNs:Long)
object PhotoRequestPlanner {
    fun plan(eventTimestampNs:Long,offsetsMs:List<Int>)=offsetsMs.distinct().take(9).map { PlannedPhoto(it,eventTimestampNs+it*1_000_000L) }
    fun waitNs(targetTimestampNs:Long,currentTimestampNs:Long)=(targetTimestampNs-currentTimestampNs).coerceAtLeast(0L)
}
class BoundedRequestGate(capacity:Int) {
    private val permits=java.util.concurrent.Semaphore(capacity)
    fun tryAcquire()=permits.tryAcquire()
    fun release()=permits.release()
    fun inFlight()=capacity-permits.availablePermits()
    private val capacity=capacity
}

data class NormalizedZone(val left: Float = .22f, val top: Float = .14f, val right: Float = .78f, val bottom: Float = .88f) {
    init { require(left in 0f..1f && top in 0f..1f && right in 0f..1f && bottom in 0f..1f && left < right && top < bottom) }
}

data class MotionConfig(
    val zone: NormalizedZone = NormalizedZone(), val lineAxis: MotionLineAxis = MotionLineAxis.VERTICAL,
    val linePosition: Float = .5f, val direction: MotionDirection = MotionDirection.BOTH,
    val finishLine: FinishLine = FinishLine.LATERAL, val crossingMode: CrossingMode = CrossingMode.BOTH_DIRECTIONS,
    val sampleStep: Int = 8, val cellSize: Int = 32, val sensitivity: Int = 55,
    val minimumAreaPercent: Int = 2, val confirmationFrames: Int = 2,
    val lowerReferencePercent:Int=82,val lineHysteresis:Float=.012f
) {
    init { require(linePosition in .05f.. .95f && sampleStep in 4..32 && cellSize in 16..96 && sensitivity in 1..100 && minimumAreaPercent in 1..50 && confirmationFrames in 1..6 && lowerReferencePercent in 55..98 && lineHysteresis in .003f.. .08f) }
    val pixelThreshold: Int get() = (36 - sensitivity * .27).toInt().coerceIn(7, 34)
}

data class MotionRegion(val temporaryId: Long, val left: Float, val top: Float, val right: Float, val bottom: Float, val intensity: Double, val areaPercent: Double, val state: TrackState = TrackState.TRACKING, val referenceX:Float=(left+right)/2f,val referenceY:Float=bottom,val referenceKind:ReferencePointKind=ReferencePointKind.LOWER_BODY_ESTIMATE,
    val touchesRoiEdge:Boolean=false,val touchesFrameEdge:Boolean=false,val touchesCropEdge:Boolean=false)
data class MotionMask(val changedCells:List<NormalizedZone>,val rejectedRegions:List<NormalizedZone>) { companion object { val EMPTY=MotionMask(emptyList(),emptyList()) } }
data class MotionEvent(
    val id: Long, val eventTimestampNs: Long, val firstFrameTimestampNs: Long, val secondFrameTimestampNs: Long,
    val direction: MotionDirection, val intensity: Double, val regions: Int, val ambiguous: Boolean,
    val classification: MotionClassification = if (ambiguous) MotionClassification.UNCERTAIN else MotionClassification.SINGLE_PASS,
    val classificationReason: String = "", val crossingX: Float = .5f, val crossingY: Float = .5f,
    val trackIds: List<Long> = emptyList(), val trackState: TrackState = TrackState.CROSSED,
    val reassociated: Boolean = false, val crossedValidWay:Boolean=true, val referenceKind:ReferencePointKind=ReferencePointKind.LOWER_BODY_ESTIMATE,
    val previousSide:Int=0,val nextSide:Int=0,val distanceBefore:Float=0f,val distanceAfter:Float=0f,
    val trackBox:NormalizedZone?=null,val uncertaintyReason:String?=null
)
data class MotionFrameResult(val readiness: MotionReadiness, val regions: List<MotionRegion>, val events: List<MotionEvent>, val intensity: Double, val globalLightingChange: Boolean, val analysisNs: Long, val droppedRegions:Int=0,val mask:MotionMask=MotionMask.EMPTY)

/** Fixed-grid adaptive luminance detector. It reads Y directly and reuses all large work arrays. */
class MotionDetector(initialConfig: MotionConfig = MotionConfig()) {
    @Volatile var totalTracksCreated: Long = 0; private set
    @Volatile var totalReassociations: Long = 0; private set
    @Volatile var validCrossings:Long=0;private set
    @Volatile var reverseCrossings:Long=0;private set
    @Volatile var insufficientEvidenceCrossings:Long=0;private set
    @Volatile var outsideSegmentCrossings:Long=0;private set
    @Volatile var discardedCrossings:Long=0;private set
    @Volatile var config: MotionConfig = initialConfig
        set(value) {
            val reset = field.zone != value.zone || field.sampleStep != value.sampleStep || field.finishLine != value.finishLine
            field = value
            if(reset) resetModel()
        }
    private var width = 0; private var height = 0; private var bg = FloatArray(0); private var bgInitialized = false
    private var calibrationStartNs = 0L
    private var gridWidth = 0; private var gridHeight = 0
    private var cellActive = BooleanArray(0); private var cellSamples = IntArray(0); private var cellChanged = IntArray(0)
    private var visited = BooleanArray(0); private var queue = IntArray(0)
    private val tracks = Array(32) { Track() }
    private var nextTrackId = 1L; private var nextEventId = 1L
    private class Track {
        var id = 0L; var active = false; var x = 0f; var y = 0f; var previousX = 0f; var previousY = 0f
        var hits = 0; var misses = 0; var crossed = false; var pendingEventNs = 0L; var pendingFirstNs = 0L
        var pendingSecondNs = 0L; var lastTimestampNs = 0L
        var pendingCrossing=NormalizedPoint(.5f,.5f);var pendingFromSide=0;var pendingToSide=0;var pendingDistanceBefore=0f;var pendingDistanceAfter=0f
        var pendingDirection = MotionDirection.UNKNOWN; var intensity = 0.0; var area = 0.0
        var left=0f; var top=0f; var right=0f; var bottom=0f; var vx=0f; var vy=0f
        var stableSide=0; var stableX=0f;var stableY=0f;var stableTimestampNs=0L;var state=TrackState.NEW; var reassociated=false
        var stableSideHits=0; var pendingBeyondHits=0
    }
    private data class RawZone(val l: Int, val t: Int, val r: Int, val b: Int, val lineA:NormalizedPoint,val lineB:NormalizedPoint)
    private data class Component(val x: Float, val y: Float, val l: Int, val t: Int, val r: Int, val b: Int, val strength: Double, val area: Double,val referenceKind:ReferencePointKind,val accepted:Boolean)

    @Synchronized fun resetModel() { bgInitialized = false; calibrationStartNs = 0; totalTracksCreated=0;totalReassociations=0;validCrossings=0;reverseCrossings=0;insufficientEvidenceCrossings=0;outsideSegmentCrossings=0;discardedCrossings=0;tracks.forEach { it.active = false; it.hits = 0; it.misses = 0; it.crossed = false } }

    @Synchronized fun processY(buffer: ByteBuffer, rowStride: Int, pixelStride: Int, imageWidth: Int, imageHeight: Int,
                               rotationDegrees: Int, viewWidth: Int, viewHeight: Int, timestampNs: Long,crop:NormalizedCrop=NormalizedCrop.FULL,includeMask:Boolean=false): MotionFrameResult {
        val started = System.nanoTime()
        val c = config
        if (imageWidth != width || imageHeight != height || bg.size != ceil(imageWidth.toDouble() / c.sampleStep).toInt() * ceil(imageHeight.toDouble() / c.sampleStep).toInt()) {
            width = imageWidth; height = imageHeight
            bg = FloatArray(ceil(imageWidth.toDouble() / c.sampleStep).toInt() * ceil(imageHeight.toDouble() / c.sampleStep).toInt())
            bgInitialized = false; tracks.forEach { it.active = false }
        }
        val zone = rawZone(c, imageWidth, imageHeight, rotationDegrees, viewWidth.coerceAtLeast(1), viewHeight.coerceAtLeast(1),crop)
        val spanW = max(1, zone.r - zone.l); val spanH = max(1, zone.b - zone.t)
        gridWidth = ceil(spanW.toDouble() / c.cellSize).toInt().coerceAtLeast(1)
        gridHeight = ceil(spanH.toDouble() / c.cellSize).toInt().coerceAtLeast(1)
        val cellCount = (gridWidth * gridHeight).coerceAtMost(8192)
        if (cellActive.size != cellCount) { cellActive = BooleanArray(cellCount); cellSamples = IntArray(cellCount); cellChanged = IntArray(cellCount); visited = BooleanArray(cellCount); queue = IntArray(cellCount) }
        java.util.Arrays.fill(cellSamples, 0); java.util.Arrays.fill(cellChanged, 0); java.util.Arrays.fill(cellActive, false)
        val base = buffer.position(); val sampleStep = c.sampleStep
        if (!bgInitialized) {
            for (y in zone.t until zone.b step sampleStep) for (x in zone.l until zone.r step sampleStep) {
                bg[(y / sampleStep) * ceil(imageWidth.toDouble() / sampleStep).toInt() + x / sampleStep] = (buffer.get(base + y * rowStride + x * pixelStride).toInt() and 255).toFloat()
            }
            bgInitialized = true; calibrationStartNs = timestampNs
        }
        var sumDelta = 0L; var samples = 0; var movingSamples = 0
        val bgWidth = ceil(imageWidth.toDouble() / sampleStep).toInt()
        for (y in zone.t until zone.b step sampleStep) for (x in zone.l until zone.r step sampleStep) {
            val index = (y / sampleStep) * bgWidth + x / sampleStep
            val value = (buffer.get(base + y * rowStride + x * pixelStride).toInt() and 255).toFloat()
            val delta = abs(value - bg[index])
            sumDelta += delta.toLong(); samples++
            val cx = ((x - zone.l) / c.cellSize).coerceIn(0, gridWidth - 1); val cy = ((y - zone.t) / c.cellSize).coerceIn(0, gridHeight - 1)
            val ci = cy * gridWidth + cx; cellSamples[ci]++
            if (delta >= c.pixelThreshold) { movingSamples++; cellChanged[ci]++ }
            val alpha = if (delta >= c.pixelThreshold) .015f else .04f
            bg[index] += (value - bg[index]) * alpha
        }
        val meanDelta = if (samples == 0) 0.0 else sumDelta.toDouble() / samples
        val movingFraction = if (samples == 0) 0.0 else movingSamples.toDouble() / samples
        val global = meanDelta > c.pixelThreshold * 1.45 && movingFraction > .48
        if (global) {
            // Fast adaptation absorbs exposure flicker and broad illumination shifts.
            for (y in zone.t until zone.b step sampleStep) for (x in zone.l until zone.r step sampleStep) {
                val index = (y / sampleStep) * bgWidth + x / sampleStep
                val value = (buffer.get(base + y * rowStride + x * pixelStride).toInt() and 255).toFloat()
                bg[index] += (value - bg[index]) * .30f
            }
        }
        for (i in 0 until cellCount) cellActive[i] = !global && cellSamples[i] > 0 && cellChanged[i].toDouble() / cellSamples[i] >= .12
        val calibrating = timestampNs - calibrationStartNs < 2_500_000_000L
        if (calibrating) return MotionFrameResult(MotionReadiness.CALIBRATING, emptyList(), emptyList(), meanDelta, global, System.nanoTime() - started)
        val allComponents = findComponents(zone, c)
        val components=allComponents.filter { it.accepted }
        val rejectedComponents=allComponents.filterNot { it.accepted }
        val activeRatio = components.sumOf { it.area } * 100.0 / (spanW.toDouble() * spanH)
        val candidate = !global && components.isNotEmpty() && activeRatio >= c.minimumAreaPercent
        val outputRegions = ArrayList<MotionRegion>(components.size)
        val events = ArrayList<MotionEvent>(2)
        val matched = BooleanArray(tracks.size)
        var droppedRegions=0
        for (component in components) {
            var nearest=-1; var nearestCost=Float.POSITIVE_INFINITY
            for(i in tracks.indices) if(tracks[i].active && !matched[i]) {
                val tr=tracks[i]
                val dt=((timestampNs-tr.lastTimestampNs).coerceAtLeast(1L)/33_333_333f).coerceAtMost(9f)
                val px=tr.x+tr.vx*dt; val py=tr.y+tr.vy*dt
                val dx=px-component.x; val dy=py-component.y
                val oldScale=max(tr.right-tr.left,tr.bottom-tr.top)
                val newScale=max(component.r-component.l,component.b-component.t).toFloat()/max(width,height)
                val scale=max(.035f,max(oldScale,newScale)*.95f + tr.misses*.012f)
                val distance=(dx*dx+dy*dy)/(scale*scale)
                val overlap=boxIou(tr.left,tr.top,tr.right,tr.bottom,component.l.toFloat()/width,component.t.toFloat()/height,component.r.toFloat()/width,component.b.toFloat()/height)
                val cost=distance-overlap*.8f
                if(distance<4.0f && cost<nearestCost) { nearestCost=cost; nearest=i }
            }
            val match=nearest.takeIf { it>=0 }
            var trackIndex=match?:-1
            if(trackIndex<0) for(i in tracks.indices) if(!tracks[i].active || tracks[i].misses>8) { trackIndex=i; break }
            if(trackIndex<0) { droppedRegions++; continue }
            val tr = tracks[trackIndex]
            if (match == null) { totalTracksCreated++;tr.id = nextTrackId++; tr.active = true; tr.hits = 0; tr.crossed = false; tr.pendingEventNs = 0; tr.pendingBeyondHits=0;tr.stableSideHits=0; tr.x = component.x; tr.y = component.y; tr.vx=0f;tr.vy=0f;tr.stableSide=0;tr.stableX=component.x;tr.stableY=component.y;tr.stableTimestampNs=timestampNs;tr.reassociated=false;tr.state=TrackState.NEW;tr.lastTimestampNs = timestampNs }
            matched[trackIndex] = true
            tr.previousX = tr.x; tr.previousY = tr.y
            val priorTimestampNs = tr.lastTimestampNs
            val wasTracked = tr.hits > 0
            val wasMissing=tr.misses>0
            val oldX=tr.x;val oldY=tr.y
            tr.x = component.x; tr.y = component.y; tr.vx=tr.vx*.45f+(tr.x-oldX)*.55f;tr.vy=tr.vy*.45f+(tr.y-oldY)*.55f
            tr.hits++; tr.misses = 0; tr.intensity = component.strength; tr.area = component.area
            tr.left=component.l.toFloat()/width;tr.top=component.t.toFloat()/height;tr.right=component.r.toFloat()/width;tr.bottom=component.b.toFloat()/height
            if(wasMissing) { tr.reassociated=true;totalReassociations++ }
            val previousPoint=NormalizedPoint(tr.previousX.coerceIn(0f,1f),tr.previousY.coerceIn(0f,1f))
            val currentPoint=NormalizedPoint(tr.x.coerceIn(0f,1f),tr.y.coerceIn(0f,1f))
            val previousSide=FinishLineGeometry.signedDistance(zoneLine(zone),previousPoint)
            val currentSide=FinishLineGeometry.signedDistance(zoneLine(zone),currentPoint)
            val hysteresis=c.lineHysteresis
            val priorStableSide=tr.stableSide
            val priorSideHits=tr.stableSideHits
            val priorStablePoint=NormalizedPoint(tr.stableX.coerceIn(0f,1f),tr.stableY.coerceIn(0f,1f))
            val priorStableTimestampNs=tr.stableTimestampNs
            val currentStableSide=if(abs(currentSide)>hysteresis) if(currentSide<0) -1 else 1 else 0
            if(currentStableSide!=0) {
                if(priorStableSide==currentStableSide) {
                    tr.stableSideHits++
                    tr.stableX=tr.x;tr.stableY=tr.y;tr.stableTimestampNs=timestampNs
                } else {
                    tr.stableSideHits=1
                    tr.stableX=tr.x;tr.stableY=tr.y;tr.stableTimestampNs=timestampNs
                }
                tr.stableSide=currentStableSide
            }
            tr.state=when { tr.misses>0->TrackState.LOST; abs(currentSide)<=hysteresis->TrackState.APPROACHING; tr.crossed->TrackState.EXITING; tr.hits<2->TrackState.NEW; else->TrackState.TRACKING }
            if (wasTracked && tr.pendingEventNs == 0L && priorStableSide!=0 && priorSideHits>=2 && currentStableSide!=0 && currentStableSide!=priorStableSide) {
                val crossing=FinishLineGeometry.intersection(zoneLine(zone),priorStablePoint,currentPoint)
                if(crossing==null || crossing.segmentFraction !in 0f..1f) outsideSegmentCrossings++
                else {
                    val validWay=priorStableSide*zoneLine(zone).validSide<0 && currentStableSide*zoneLine(zone).validSide>0
                    val directionAllowed=when(c.crossingMode) { CrossingMode.BOTH_DIRECTIONS->true;CrossingMode.VALID_DIRECTION->validWay;CrossingMode.REVERSE_DIRECTION->!validWay }
                    if(directionAllowed) {
                        tr.pendingEventNs=priorStableTimestampNs+((timestampNs-priorStableTimestampNs).toDouble()*crossing.fraction.toDouble()).toLong()
                        tr.pendingFirstNs=priorStableTimestampNs;tr.pendingSecondNs=timestampNs
                        val displayFrom=rawPointToView(priorStablePoint.x,priorStablePoint.y,imageWidth,imageHeight,rotationDegrees,viewWidth,viewHeight,crop)
                        val displayTo=rawPointToView(currentPoint.x,currentPoint.y,imageWidth,imageHeight,rotationDegrees,viewWidth,viewHeight,crop)
                        tr.pendingDirection=direction(displayFrom.first,displayFrom.second,displayTo.first,displayTo.second)
                        tr.pendingCrossing=crossing.point;tr.pendingFromSide=priorStableSide;tr.pendingToSide=currentStableSide
                        tr.pendingDistanceBefore=FinishLineGeometry.signedDistance(zoneLine(zone),priorStablePoint)
                        tr.pendingDistanceAfter=FinishLineGeometry.signedDistance(zoneLine(zone),currentPoint)
                        tr.pendingBeyondHits=0
                        if(validWay) validCrossings++ else reverseCrossings++
                    } else { discardedCrossings++;if(validWay) validCrossings++ else reverseCrossings++ }
                }
            }
            tr.lastTimestampNs = timestampNs
            val rawBounds = intArrayOf(component.l, component.t, component.r, component.b)
            val displayBounds = rawBoundsToView(rawBounds, imageWidth, imageHeight, rotationDegrees, viewWidth, viewHeight,crop)
            val displayReference=rawPointToView(tr.x,tr.y,imageWidth,imageHeight,rotationDegrees,viewWidth,viewHeight,crop)
            val roiEdge=component.l<=zone.l+c.sampleStep || component.r>=zone.r-c.sampleStep || component.t<=zone.t+c.sampleStep || component.b>=zone.b-c.sampleStep
            val frameEdge=component.l<=c.sampleStep || component.t<=c.sampleStep || component.r>=imageWidth-c.sampleStep || component.b>=imageHeight-c.sampleStep
            val cropLeft=(crop.left*imageWidth).toInt();val cropTop=(crop.top*imageHeight).toInt();val cropRight=(crop.right*imageWidth).toInt();val cropBottom=(crop.bottom*imageHeight).toInt()
            val cropEdge=(cropLeft>0 && component.l<=cropLeft+c.sampleStep)||(cropTop>0 && component.t<=cropTop+c.sampleStep)||(cropRight<imageWidth && component.r>=cropRight-c.sampleStep)||(cropBottom<imageHeight && component.b>=cropBottom-c.sampleStep)
            outputRegions.add(MotionRegion(tr.id, displayBounds[0], displayBounds[1], displayBounds[2], displayBounds[3], component.strength, component.area * 100.0 / (spanW.toDouble() * spanH),tr.state,displayReference.first,displayReference.second,component.referenceKind,roiEdge,frameEdge,cropEdge))
            if(tr.pendingEventNs!=0L && currentStableSide!=0 && currentStableSide!=tr.pendingToSide) {
                insufficientEvidenceCrossings++;tr.pendingEventNs=0L;tr.pendingBeyondHits=0
            }
            if (tr.pendingEventNs != 0L && currentStableSide == tr.pendingToSide) tr.pendingBeyondHits++
            if (tr.pendingBeyondHits >= c.confirmationFrames && tr.pendingEventNs != 0L) {
                val wanted = c.direction == MotionDirection.BOTH || c.direction == tr.pendingDirection
                if (wanted) {
                    val baseClassification = MotionClassifier.classify(components.size, tr.hits,
                        component.area * 100.0 / (spanW.toDouble() * spanH), true, global,
                        component.referenceKind==ReferencePointKind.LOWER_BODY_ESTIMATE,frameEdge||cropEdge)
                    val classification=if(wasMissing && timestampNs-priorTimestampNs>100_000_000L) MotionClassificationResult(MotionClassification.UNCERTAIN,"riassociazione dopo intervallo senza osservazioni >100 ms") else baseClassification
                    val displayCrossing=rawPointToView(tr.pendingCrossing.x,tr.pendingCrossing.y,imageWidth,imageHeight,rotationDegrees,viewWidth,viewHeight,crop)
                    val displayBox=displayBounds
                    events.add(MotionEvent(nextEventId++, tr.pendingEventNs, tr.pendingFirstNs, tr.pendingSecondNs, tr.pendingDirection,
                        tr.intensity, components.size, classification.classification != MotionClassification.SINGLE_PASS,
                        classification.classification, classification.reason, displayCrossing.first, displayCrossing.second,listOf(tr.id),TrackState.CROSSED,tr.reassociated,
                        crossedValidWay=(tr.pendingFromSide*zoneLine(zone).validSide<0),referenceKind=component.referenceKind,
                        previousSide=tr.pendingFromSide,nextSide=tr.pendingToSide,distanceBefore=tr.pendingDistanceBefore,distanceAfter=tr.pendingDistanceAfter,
                        trackBox=displayBox.toZoneOrNull(),uncertaintyReason=classification.reason))
                    tr.crossed = true;tr.state=TrackState.CROSSED
                    tr.pendingEventNs=0L
                } else { discardedCrossings++;tr.pendingEventNs=0L }
            }
        }
        for (i in tracks.indices) if (tracks[i].active && !matched[i]) {
            tracks[i].misses++
            if (tracks[i].misses > 12) { if(tracks[i].pendingEventNs!=0L) insufficientEvidenceCrossings++;tracks[i].pendingEventNs=0L;tracks[i].pendingBeyondHits=0;tracks[i].active = false; tracks[i].hits = 0; tracks[i].state=TrackState.LOST }
        }
        val readiness = when { events.isNotEmpty() -> MotionReadiness.CONFIRMED; candidate -> MotionReadiness.CANDIDATE; else -> MotionReadiness.READY }
        val mask=if(includeMask) {
            val changed=ArrayList<NormalizedZone>()
            for(cy in 0 until gridHeight) for(cx in 0 until gridWidth) {
                val i=cy*gridWidth+cx
                if(i<cellActive.size && cellActive[i]) {
                    val box=rawBoundsToView(intArrayOf(zone.l+cx*c.cellSize,zone.t+cy*c.cellSize,min(zone.r,zone.l+(cx+1)*c.cellSize),min(zone.b,zone.t+(cy+1)*c.cellSize)),imageWidth,imageHeight,rotationDegrees,viewWidth,viewHeight,crop)
                    if(box[0]<box[2]&&box[1]<box[3]) changed.add(NormalizedZone(box[0],box[1],box[2],box[3]))
                }
            }
            val rejected=rejectedComponents.map { comp -> val box=rawBoundsToView(intArrayOf(comp.l,comp.t,comp.r,comp.b),imageWidth,imageHeight,rotationDegrees,viewWidth,viewHeight,crop);NormalizedZone(box[0].coerceIn(0f,.999f),box[1].coerceIn(0f,.999f),box[2].coerceIn(.001f,1f),box[3].coerceIn(.001f,1f)) }
            MotionMask(changed,rejected)
        } else MotionMask.EMPTY
        return MotionFrameResult(readiness, outputRegions, events, meanDelta, global, System.nanoTime() - started,droppedRegions,mask)
    }

    private fun findComponents(zone: RawZone, c: MotionConfig): List<Component> {
        java.util.Arrays.fill(visited, false)
        val result = ArrayList<Component>(8)
        for (start in 0 until gridWidth * gridHeight) {
            if (!cellActive[start] || visited[start]) continue
            var head = 0; var tail = 0; queue[tail++] = start; visited[start] = true
            var l = Int.MAX_VALUE; var t = Int.MAX_VALUE; var r = 0; var b = 0; var changed = 0; var total = 0
            while (head < tail) {
                val at = queue[head++]; val cx = at % gridWidth; val cy = at / gridWidth
                l = min(l, zone.l + cx * c.cellSize); t = min(t, zone.t + cy * c.cellSize)
                r = max(r, min(zone.r, zone.l + (cx + 1) * c.cellSize)); b = max(b, min(zone.b, zone.t + (cy + 1) * c.cellSize))
                changed += cellChanged[at]; total += cellSamples[at]
                for (direction in 0..3) {
                    val n=when(direction) { 0->at-1; 1->at+1; 2->at-gridWidth; else->at+gridWidth }
                    if (n < 0 || n >= gridWidth * gridHeight) continue
                    val nx = n % gridWidth; val ny = n / gridWidth
                    if (abs(nx - cx) + abs(ny - cy) != 1 || !cellActive[n] || visited[n]) continue
                    visited[n] = true; queue[tail++] = n
                }
            }
            val area = (r - l).toDouble() * (b - t)
            val accepted=area >= zoneArea(zone) * c.minimumAreaPercent / 100.0
            val refKind=if(b-t>=c.cellSize*2) ReferencePointKind.LOWER_BODY_ESTIMATE else ReferencePointKind.CENTROID_FALLBACK
            val refY=if(refKind==ReferencePointKind.LOWER_BODY_ESTIMATE) t+(b-t)*c.lowerReferencePercent/100f else (t+b)/2f
            result.add(Component((l + r) / 2f / width, refY / height, l, t, r, b,
                if (total == 0) 0.0 else changed.toDouble() / total, area,refKind,accepted))
        }
        return result
    }
    private fun zoneArea(zone: RawZone) = max(1, zone.r - zone.l) * max(1, zone.b - zone.t)
    private fun boxIou(al:Float,at:Float,ar:Float,ab:Float,bl:Float,bt:Float,br:Float,bb:Float):Float {
        val iw=(min(ar,br)-max(al,bl)).coerceAtLeast(0f);val ih=(min(ab,bb)-max(at,bt)).coerceAtLeast(0f)
        val inter=iw*ih;val union=(ar-al)*(ab-at)+(br-bl)*(bb-bt)-inter
        return if(union<=0f) 0f else inter/union
    }

    private fun FloatArray.toZoneOrNull(): NormalizedZone? {
        val l=this[0].coerceIn(0f,.998f);val t=this[1].coerceIn(0f,.998f)
        val r=this[2].coerceIn(l+.001f,1f);val b=this[3].coerceIn(t+.001f,1f)
        return runCatching { NormalizedZone(l,t,r,b) }.getOrNull()
    }
    private fun direction(x0:Float,y0:Float,x1:Float,y1:Float) = when {
        abs(x1-x0)>=abs(y1-y0) && x0<x1 -> MotionDirection.LEFT_TO_RIGHT
        abs(x1-x0)>=abs(y1-y0) -> MotionDirection.RIGHT_TO_LEFT
        y0<y1 -> MotionDirection.TOP_TO_BOTTOM
        else -> MotionDirection.BOTTOM_TO_TOP
    }
    private fun rawZone(c: MotionConfig, w: Int, h: Int, rotation: Int, vw: Int, vh: Int,crop:NormalizedCrop): RawZone {
        val pts = listOf(viewToRaw(c.zone.left, c.zone.top, w, h, rotation, vw, vh,crop), viewToRaw(c.zone.right, c.zone.bottom, w, h, rotation, vw, vh,crop))
        val l = (min(pts[0].first, pts[1].first) * w).toInt().coerceIn(0, w - 1)
        val r = (max(pts[0].first, pts[1].first) * w).toInt().coerceIn(l + 1, w)
        val t = (min(pts[0].second, pts[1].second) * h).toInt().coerceIn(0, h - 1)
        val b = (max(pts[0].second, pts[1].second) * h).toInt().coerceIn(t + 1, h)
        val line=c.finishLine
        val a=viewToRaw(line.a.x,line.a.y,w,h,rotation,vw,vh,crop);val p2=viewToRaw(line.b.x,line.b.y,w,h,rotation,vw,vh,crop)
        return RawZone(l,t,r,b,NormalizedPoint(a.first,a.second),NormalizedPoint(p2.first,p2.second))
    }
    private fun zoneLine(zone:RawZone)=FinishLine(zone.lineA,zone.lineB,config.finishLine.validSide)
    private fun viewToRaw(u0: Float, v0: Float, w: Int, h: Int, rot: Int, vw: Int, vh: Int,crop:NormalizedCrop): Pair<Float,Float> {
        return PreviewCoordinateMapper.previewToImage(u0,v0,w,h,rot,vw,vh,crop)
    }
    private fun rawBoundsToView(a: IntArray, w: Int, h: Int, rot: Int, vw: Int, vh: Int,crop:NormalizedCrop): FloatArray {
        val pts = listOf(a[0].toFloat()/w to a[1].toFloat()/h, a[2].toFloat()/w to a[3].toFloat()/h)
        val mapped = pts.map { (x,y) -> rawPointToView(x,y,w,h,rot,vw,vh,crop) }
        return floatArrayOf(mapped.minOf { it.first }.coerceIn(0f,1f),mapped.minOf { it.second }.coerceIn(0f,1f),mapped.maxOf { it.first }.coerceIn(0f,1f),mapped.maxOf { it.second }.coerceIn(0f,1f))
    }
    private fun rawPointToView(x:Float,y:Float,w:Int,h:Int,rot:Int,vw:Int,vh:Int,crop:NormalizedCrop):Pair<Float,Float> {
        val rx=(x-crop.left)/(crop.right-crop.left);val ry=(y-crop.top)/(crop.bottom-crop.top)
        val mapped=when (((rot%360)+360)%360) {90->(1f-ry) to rx;180->(1f-rx) to (1f-ry);270->ry to (1f-rx);else->rx to ry}
        val aspect=if(rot%180==0) ((crop.right-crop.left)*w)/((crop.bottom-crop.top)*h) else ((crop.bottom-crop.top)*h)/((crop.right-crop.left)*w);val va=vw.toFloat()/vh
        return if(aspect>va) { val vis=va/aspect;val cropOffset=(1-vis)/2;(mapped.first-cropOffset)/vis to mapped.second }
            else { val vis=aspect/va;val cropOffset=(1-vis)/2;mapped.first to (mapped.second-cropOffset)/vis }
    }
}
