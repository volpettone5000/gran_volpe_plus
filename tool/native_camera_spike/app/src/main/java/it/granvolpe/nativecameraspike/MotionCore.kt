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

object PreviewCoordinateMapper {
    fun previewToImage(u0: Float,v0: Float,w: Int,h: Int,rotation: Int,viewWidth: Int,viewHeight: Int): Pair<Float,Float> {
        val rot=((rotation%360)+360)%360
        val sourceAspect=if(rot==90||rot==270) h.toFloat()/w else w.toFloat()/h
        val viewAspect=viewWidth.toFloat()/viewHeight
        val u:Float; val v:Float
        if(sourceAspect>viewAspect) { val visible=viewAspect/sourceAspect;u=(1-visible)/2+u0*visible;v=v0 }
        else { val visible=sourceAspect/viewAspect;u=u0;v=(1-visible)/2+v0*visible }
        return when(rot) {90->v to (1-u);180->(1-u) to (1-v);270->(1-v) to u;else->u to v}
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
    val sampleStep: Int = 8, val cellSize: Int = 32, val sensitivity: Int = 55,
    val minimumAreaPercent: Int = 2, val confirmationFrames: Int = 2
) {
    init { require(linePosition in .05f.. .95f && sampleStep in 4..32 && cellSize in 16..96 && sensitivity in 1..100 && minimumAreaPercent in 1..50 && confirmationFrames in 1..6) }
    val pixelThreshold: Int get() = (36 - sensitivity * .27).toInt().coerceIn(7, 34)
}

data class MotionRegion(val temporaryId: Long, val left: Float, val top: Float, val right: Float, val bottom: Float, val intensity: Double, val areaPercent: Double, val state: TrackState = TrackState.TRACKING)
data class MotionEvent(
    val id: Long, val eventTimestampNs: Long, val firstFrameTimestampNs: Long, val secondFrameTimestampNs: Long,
    val direction: MotionDirection, val intensity: Double, val regions: Int, val ambiguous: Boolean,
    val classification: MotionClassification = if (ambiguous) MotionClassification.UNCERTAIN else MotionClassification.SINGLE_PASS,
    val classificationReason: String = "", val crossingX: Float = .5f, val crossingY: Float = .5f,
    val trackIds: List<Long> = emptyList(), val trackState: TrackState = TrackState.CROSSED,
    val reassociated: Boolean = false
)
data class MotionFrameResult(val readiness: MotionReadiness, val regions: List<MotionRegion>, val events: List<MotionEvent>, val intensity: Double, val globalLightingChange: Boolean, val analysisNs: Long, val droppedRegions:Int=0)

/** Fixed-grid adaptive luminance detector. It reads Y directly and reuses all large work arrays. */
class MotionDetector(initialConfig: MotionConfig = MotionConfig()) {
    @Volatile var totalTracksCreated: Long = 0; private set
    @Volatile var totalReassociations: Long = 0; private set
    @Volatile var config: MotionConfig = initialConfig
        set(value) {
            val reset = field.zone != value.zone || field.sampleStep != value.sampleStep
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
        var pendingDirection = MotionDirection.UNKNOWN; var intensity = 0.0; var area = 0.0
        var left=0f; var top=0f; var right=0f; var bottom=0f; var vx=0f; var vy=0f
        var stableSide=0; var state=TrackState.NEW; var reassociated=false
    }
    private data class RawZone(val l: Int, val t: Int, val r: Int, val b: Int, val lineIsVertical: Boolean, val line: Float)
    private data class Component(val x: Float, val y: Float, val l: Int, val t: Int, val r: Int, val b: Int, val strength: Double, val area: Double)

    @Synchronized fun resetModel() { bgInitialized = false; calibrationStartNs = 0; totalTracksCreated=0;totalReassociations=0;tracks.forEach { it.active = false; it.hits = 0; it.misses = 0; it.crossed = false } }

    @Synchronized fun processY(buffer: ByteBuffer, rowStride: Int, pixelStride: Int, imageWidth: Int, imageHeight: Int,
                               rotationDegrees: Int, viewWidth: Int, viewHeight: Int, timestampNs: Long): MotionFrameResult {
        val started = System.nanoTime()
        val c = config
        if (imageWidth != width || imageHeight != height || bg.size != ceil(imageWidth.toDouble() / c.sampleStep).toInt() * ceil(imageHeight.toDouble() / c.sampleStep).toInt()) {
            width = imageWidth; height = imageHeight
            bg = FloatArray(ceil(imageWidth.toDouble() / c.sampleStep).toInt() * ceil(imageHeight.toDouble() / c.sampleStep).toInt())
            bgInitialized = false; tracks.forEach { it.active = false }
        }
        val zone = rawZone(c, imageWidth, imageHeight, rotationDegrees, viewWidth.coerceAtLeast(1), viewHeight.coerceAtLeast(1))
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
        val components = findComponents(zone, c)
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
                val scale=max(.035f, max(tr.right-tr.left,tr.bottom-tr.top)*.9f + tr.misses*.012f)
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
            if (match == null) { totalTracksCreated++;tr.id = nextTrackId++; tr.active = true; tr.hits = 0; tr.crossed = false; tr.pendingEventNs = 0; tr.x = component.x; tr.y = component.y; tr.vx=0f;tr.vy=0f;tr.stableSide=0;tr.reassociated=false;tr.state=TrackState.NEW;tr.lastTimestampNs = timestampNs }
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
            val previousSide = if (zone.lineIsVertical) tr.previousX - zone.line else tr.previousY - zone.line
            val currentSide = if (zone.lineIsVertical) tr.x - zone.line else tr.y - zone.line
            val hysteresis=.012f
            val priorStableSide=tr.stableSide
            val currentStableSide=if(abs(currentSide)>hysteresis) if(currentSide<0) -1 else 1 else 0
            if(currentStableSide!=0) tr.stableSide=currentStableSide
            tr.state=when { tr.misses>0->TrackState.LOST; abs(currentSide)<=hysteresis->TrackState.APPROACHING; tr.crossed->TrackState.EXITING; tr.hits<2->TrackState.NEW; else->TrackState.TRACKING }
            if (wasTracked && tr.pendingEventNs == 0L && priorStableSide!=0 && currentStableSide!=0 && currentStableSide!=priorStableSide) {
                val ratio = (abs(previousSide) / (abs(previousSide) + abs(currentSide))).coerceIn(0f, 1f)
                tr.pendingEventNs = priorTimestampNs + ((timestampNs - priorTimestampNs) * ratio).toLong()
                tr.pendingFirstNs = priorTimestampNs
                tr.pendingSecondNs = timestampNs
                tr.pendingDirection = direction(priorStableSide.toFloat(), currentStableSide.toFloat(), zone.lineIsVertical)
            }
            tr.lastTimestampNs = timestampNs
            val rawBounds = intArrayOf(component.l, component.t, component.r, component.b)
            val displayBounds = rawBoundsToView(rawBounds, imageWidth, imageHeight, rotationDegrees, viewWidth, viewHeight)
            outputRegions.add(MotionRegion(tr.id, displayBounds[0], displayBounds[1], displayBounds[2], displayBounds[3], component.strength, component.area * 100.0 / (spanW.toDouble() * spanH),tr.state))
            if (tr.hits >= c.confirmationFrames && tr.pendingEventNs != 0L) {
                val wanted = c.direction == MotionDirection.BOTH || c.direction == tr.pendingDirection
                if (wanted) {
                    val classification = MotionClassifier.classify(components.size, tr.hits,
                        component.area * 100.0 / (spanW.toDouble() * spanH), true, global)
                    val ratio = if (zone.lineIsVertical) (zone.line - tr.previousX) / (tr.x - tr.previousX) else (zone.line - tr.previousY) / (tr.y - tr.previousY)
                    val crossX = if (zone.lineIsVertical) zone.line else tr.previousX + (tr.x - tr.previousX) * ratio
                    val crossY = if (zone.lineIsVertical) tr.previousY + (tr.y - tr.previousY) * ratio else zone.line
                    events.add(MotionEvent(nextEventId++, tr.pendingEventNs, tr.pendingFirstNs, tr.pendingSecondNs, tr.pendingDirection,
                        tr.intensity, components.size, classification.classification != MotionClassification.SINGLE_PASS,
                        classification.classification, classification.reason, crossX, crossY,listOf(tr.id),TrackState.CROSSED,tr.reassociated))
                    tr.crossed = true;tr.state=TrackState.CROSSED
                    tr.pendingEventNs=0L
                }
            }
        }
        for (i in tracks.indices) if (tracks[i].active && !matched[i]) {
            tracks[i].misses++
            if (tracks[i].misses > 12) { tracks[i].active = false; tracks[i].hits = 0; tracks[i].state=TrackState.LOST }
        }
        val readiness = when { events.isNotEmpty() -> MotionReadiness.CONFIRMED; candidate -> MotionReadiness.CANDIDATE; else -> MotionReadiness.READY }
        return MotionFrameResult(readiness, outputRegions, events, meanDelta, global, System.nanoTime() - started,droppedRegions)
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
            if (area < zoneArea(zone) * c.minimumAreaPercent / 100.0) continue
            result.add(Component((l + r) / 2f / width, (t + b) / 2f / height, l, t, r, b,
                if (total == 0) 0.0 else changed.toDouble() / total, area))
        }
        return result
    }
    private fun zoneArea(zone: RawZone) = max(1, zone.r - zone.l) * max(1, zone.b - zone.t)
    private fun boxIou(al:Float,at:Float,ar:Float,ab:Float,bl:Float,bt:Float,br:Float,bb:Float):Float {
        val iw=(min(ar,br)-max(al,bl)).coerceAtLeast(0f);val ih=(min(ab,bb)-max(at,bt)).coerceAtLeast(0f)
        val inter=iw*ih;val union=(ar-al)*(ab-at)+(br-bl)*(bb-bt)-inter
        return if(union<=0f) 0f else inter/union
    }
    private fun direction(a: Float, b: Float, vertical: Boolean) = when {
        vertical && a < b -> MotionDirection.LEFT_TO_RIGHT
        vertical -> MotionDirection.RIGHT_TO_LEFT
        a < b -> MotionDirection.TOP_TO_BOTTOM
        else -> MotionDirection.BOTTOM_TO_TOP
    }
    private fun rawZone(c: MotionConfig, w: Int, h: Int, rotation: Int, vw: Int, vh: Int): RawZone {
        val pts = listOf(viewToRaw(c.zone.left, c.zone.top, w, h, rotation, vw, vh), viewToRaw(c.zone.right, c.zone.bottom, w, h, rotation, vw, vh))
        val l = (min(pts[0].first, pts[1].first) * w).toInt().coerceIn(0, w - 1)
        val r = (max(pts[0].first, pts[1].first) * w).toInt().coerceIn(l + 1, w)
        val t = (min(pts[0].second, pts[1].second) * h).toInt().coerceIn(0, h - 1)
        val b = (max(pts[0].second, pts[1].second) * h).toInt().coerceIn(t + 1, h)
        val vertical = if (rotation % 180 == 0) c.lineAxis == MotionLineAxis.VERTICAL else c.lineAxis == MotionLineAxis.HORIZONTAL
        val disp = if (c.lineAxis == MotionLineAxis.VERTICAL) viewToRaw(c.zone.left + (c.zone.right-c.zone.left)*c.linePosition, c.zone.top, w,h,rotation,vw,vh)
                   else viewToRaw(c.zone.left, c.zone.top + (c.zone.bottom-c.zone.top)*c.linePosition,w,h,rotation,vw,vh)
        return RawZone(l,t,r,b,vertical, if (vertical) disp.first else disp.second)
    }
    private fun viewToRaw(u0: Float, v0: Float, w: Int, h: Int, rot: Int, vw: Int, vh: Int): Pair<Float,Float> {
        return PreviewCoordinateMapper.previewToImage(u0,v0,w,h,rot,vw,vh)
    }
    private fun rawBoundsToView(a: IntArray, w: Int, h: Int, rot: Int, vw: Int, vh: Int): FloatArray {
        val pts = listOf(a[0].toFloat()/w to a[1].toFloat()/h, a[2].toFloat()/w to a[3].toFloat()/h)
        val mapped = pts.map { (x,y) -> when (((rot%360)+360)%360) { 90 -> (1-y) to x; 180 -> (1-x) to (1-y); 270 -> y to (1-x); else -> x to y } }
        val aspect = if (rot%180==0) w.toFloat()/h else h.toFloat()/w
        val va=vw.toFloat()/vh
        val u0:Float; val u1:Float; val v0:Float; val v1:Float
        if (aspect>va) { val vis=va/aspect; val crop=(1-vis)/2; u0=(mapped[0].first-crop)/vis;u1=(mapped[1].first-crop)/vis;v0=mapped[0].second;v1=mapped[1].second }
        else { val vis=aspect/va; val crop=(1-vis)/2; u0=mapped[0].first;u1=mapped[1].first;v0=(mapped[0].second-crop)/vis;v1=(mapped[1].second-crop)/vis }
        return floatArrayOf(min(u0,u1).coerceIn(0f,1f),min(v0,v1).coerceIn(0f,1f),max(u0,u1).coerceIn(0f,1f),max(v0,v1).coerceIn(0f,1f))
    }
}
