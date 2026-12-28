package it.granvolpe.nativecameraspike

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import kotlin.math.max

data class PhotoMarker(val x: Float, val y: Float, val direction: MotionDirection, val relativeMs: Double,
    val origin:ObservationOrigin=ObservationOrigin.INTERPOLATED)
data class MotionFrameDiagnostic(
    val zone: NormalizedZone, val lineAxis: MotionLineAxis, val linePosition: Float,
    val regions: List<MotionRegion>, val events: List<MotionEvent>, val imageWidth: Int, val imageHeight: Int,
    val rotation: Int, val previewWidth: Int, val previewHeight: Int, val sensorTimestampNs: Long,
    val finishLine:FinishLine=FinishLine.LATERAL,val crossingMode:CrossingMode=CrossingMode.BOTH_DIRECTIONS,
    val crop:NormalizedCrop=NormalizedCrop.FULL,val frameId:Long=0L,
    val cameraXTransform:AffineCoordinateTransform?=null
)
data class PhotoOverlayData(
    val roi: NormalizedZone,
    val lineAxis: MotionLineAxis,
    val linePosition: Float,
    val regions: List<MotionRegion>,
    val markers: List<PhotoMarker>,val finishLine:FinishLine=FinishLine.LATERAL,
    val frameId:Long=0,val sensorTimestampNs:Long=0,val previousSide:Int?=null,val nextSide:Int?=null,
    val classification:String?=null,val classificationReason:String?=null
)

object PhotoDiagnosticMapping {
    fun map(d: MotionFrameDiagnostic,event:MotionEvent?=null): PhotoOverlayData {
        fun point(u: Float, v: Float): Pair<Float, Float> {
            val geometry=CanonicalFrameGeometry(d.imageWidth,d.imageHeight,d.rotation,d.previewWidth,d.previewHeight,d.crop)
            val raw=d.cameraXTransform?.map(u,v) ?: geometry.previewToAnalysis(u,v)
            val p=geometry.analysisToJpeg(raw.x,raw.y)
            return p.x to p.y
        }
        fun bounds(l:Float,t:Float,r:Float,b:Float): FloatArray {
            val pts=listOf(point(l,t),point(r,t),point(l,b),point(r,b))
            return floatArrayOf(pts.minOf { it.first },pts.minOf { it.second },pts.maxOf { it.first },pts.maxOf { it.second })
        }
        val z=d.zone
        val rz=bounds(z.left,z.top,z.right,z.bottom)
        val linePts=listOf(point(d.finishLine.a.x,d.finishLine.a.y),point(d.finishLine.b.x,d.finishLine.b.y))
        val axis=if(kotlin.math.abs(linePts[0].first-linePts[1].first)>=kotlin.math.abs(linePts[0].second-linePts[1].second)) MotionLineAxis.VERTICAL else MotionLineAxis.HORIZONTAL
        val mappedZone=NormalizedZone(rz[0].coerceIn(0f,.999f),rz[1].coerceIn(0f,.999f),rz[2].coerceIn(.001f,1f),rz[3].coerceIn(.001f,1f))
        val globalPosition=if(axis==MotionLineAxis.VERTICAL) (linePts[0].first+linePts[1].first)/2 else (linePts[0].second+linePts[1].second)/2
        val position=if(axis==MotionLineAxis.VERTICAL) (globalPosition-mappedZone.left)/(mappedZone.right-mappedZone.left) else (globalPosition-mappedZone.top)/(mappedZone.bottom-mappedZone.top)
        val regions=d.regions.map { region ->
            val b=bounds(region.left,region.top,region.right,region.bottom)
            val reference=point(region.referenceX,region.referenceY)
            val previous=point(region.previousReferenceX,region.previousReferenceY)
            val path=region.trajectory.map { point(it.x,it.y) }.map { NormalizedPoint(it.first.coerceIn(0f,1f),it.second.coerceIn(0f,1f)) }
            region.copy(left=b[0],top=b[1],right=b[2],bottom=b[3],referenceX=reference.first,referenceY=reference.second,
                previousReferenceX=previous.first,previousReferenceY=previous.second,velocityX=reference.first-previous.first,velocityY=reference.second-previous.second,trajectory=path)
        }
        val markers=(d.events+(event?.let { listOf(it) } ?: emptyList()).filterNot { crossing -> d.events.any { it.id==crossing.id } }).map { crossing ->
            val p=point(crossing.crossingX,crossing.crossingY)
            PhotoMarker(p.first,p.second,crossing.direction,(crossing.eventTimestampNs-d.sensorTimestampNs)/1_000_000.0,ObservationOrigin.INTERPOLATED)
        }
        return PhotoOverlayData(mappedZone,axis,position.coerceIn(0f,1f),regions,markers,FinishLine(NormalizedPoint(linePts[0].first.coerceIn(0f,1f),linePts[0].second.coerceIn(0f,1f)),NormalizedPoint(linePts[1].first.coerceIn(0f,1f),linePts[1].second.coerceIn(0f,1f)),d.finishLine.validSide),d.frameId,d.sensorTimestampNs,event?.previousSide,event?.nextSide,event?.classification?.name,event?.classificationReason)
    }
}

class PhotoDiagnosticOverlay(context: Context) : View(context) {
    enum class Mode { GEOMETRIA, TRACCE, COMPLETA }
    var data: PhotoOverlayData? = null
    var mode:Mode=Mode.COMPLETA
    var bitmapWidth: Int = 1
    var bitmapHeight: Int = 1
    private val roiPaint=Paint(Paint.ANTI_ALIAS_FLAG).apply { style=Paint.Style.STROKE; strokeWidth=3f; color=0xff35e875.toInt() }
    private val linePaint=Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth=3f; color=0xff00d9ff.toInt() }
    private val regionPaint=Paint(Paint.ANTI_ALIAS_FLAG).apply { style=Paint.Style.STROKE; strokeWidth=2f; color=0xffff3030.toInt() }
    private val markerPaint=Paint(Paint.ANTI_ALIAS_FLAG).apply { style=Paint.Style.FILL; color=0xffffeb3b.toInt() }
    private val crossingPaint=Paint(Paint.ANTI_ALIAS_FLAG).apply { style=Paint.Style.FILL; color=0xffd500f9.toInt() }
    private val trajectoryPaint=Paint(Paint.ANTI_ALIAS_FLAG).apply { style=Paint.Style.STROKE;strokeWidth=3f;color=0xffd500f9.toInt() }
    private val labelPaint=Paint(Paint.ANTI_ALIAS_FLAG).apply { style=Paint.Style.FILL; color=0xffff7043.toInt(); textSize=16f }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val d=data ?: return
        val imageAspect=bitmapWidth.toFloat()/max(1,bitmapHeight)
        val viewAspect=width.toFloat()/max(1,height)
        val drawW:Float; val drawH:Float; val left:Float; val top:Float
        if(imageAspect>viewAspect) { drawW=width.toFloat(); drawH=drawW/imageAspect; left=0f; top=(height-drawH)/2f }
        else { drawH=height.toFloat(); drawW=drawH*imageAspect; top=0f; left=(width-drawW)/2f }
        fun x(u:Float)=left+u*drawW
        fun y(v:Float)=top+v*drawH
        val z=RectF(x(d.roi.left),y(d.roi.top),x(d.roi.right),y(d.roi.bottom))
        if(mode!=Mode.TRACCE) canvas.drawRect(z,roiPaint)
        val ax=x(d.finishLine.a.x);val ay=y(d.finishLine.a.y);val bx=x(d.finishLine.b.x);val by=y(d.finishLine.b.y)
        if(mode!=Mode.TRACCE) canvas.drawLine(ax,ay,bx,by,linePaint)
        val dx=bx-ax;val dy=by-ay;val len=kotlin.math.hypot(dx.toDouble(),dy.toDouble()).toFloat().coerceAtLeast(1f);val mx=(ax+bx)/2;val my=(ay+by)/2
        val nx=(-dy/len)*d.finishLine.validSide;val ny=(dx/len)*d.finishLine.validSide
        if(mode!=Mode.TRACCE) canvas.drawLine(mx-nx*20,my-ny*20,mx+nx*20,my+ny*20,linePaint)
        if(mode!=Mode.TRACCE) {
            val tipX=mx+nx*24;val tipY=my+ny*24;val baseX=mx+nx*13;val baseY=my+ny*13;val wing=7f
            val path=android.graphics.Path().apply { moveTo(tipX,tipY);lineTo(baseX-ny*wing,baseY+nx*wing);lineTo(baseX+ny*wing,baseY-nx*wing);close() }
            canvas.drawPath(path,linePaint)
        }
        if(mode!=Mode.GEOMETRIA) d.regions.forEach { region ->
            canvas.drawRect(x(region.left),y(region.top),x(region.right),y(region.bottom),regionPaint)
            canvas.drawText("T${region.temporaryId} OSSERVATA F${d.frameId} ${region.state}",x(region.left),y(region.top)-3,labelPaint)
            if(mode==Mode.TRACCE||mode==Mode.COMPLETA) {
                var previous:NormalizedPoint?=null
                region.trajectory.forEach { point -> previous?.let { canvas.drawLine(x(it.x),y(it.y),x(point.x),y(point.y),trajectoryPaint) };previous=point }
                val px=x(region.previousReferenceX);val py=y(region.previousReferenceY);val rx=x(region.referenceX);val ry=y(region.referenceY)
                canvas.drawLine(px,py,rx,ry,crossingPaint);canvas.drawCircle(rx,ry,5f,markerPaint)
            } else canvas.drawCircle(x(region.referenceX),y(region.referenceY),5f,markerPaint)
        }
        if(mode!=Mode.GEOMETRIA) d.markers.forEach { canvas.drawCircle(x(it.x),y(it.y),8f,crossingPaint); canvas.drawText("X ${it.direction} ${"%.1f".format(it.relativeMs)}ms · F${d.frameId}",x(it.x)+8,y(it.y),labelPaint) }
        if(mode!=Mode.GEOMETRIA) canvas.drawText("X=INTERPOLATED; delta t uses sensor timestamp domain",8f,40f,labelPaint)
        if(mode!=Mode.GEOMETRIA) canvas.drawText("t=${d.sensorTimestampNs} ns · frame=${d.frameId} · lato ${d.previousSide?:"n/d"} → ${d.nextSide?:"n/d"} · ${d.classification?:"evento non associato"} ${d.classificationReason.orEmpty()}",8f,20f,labelPaint)
    }
}
