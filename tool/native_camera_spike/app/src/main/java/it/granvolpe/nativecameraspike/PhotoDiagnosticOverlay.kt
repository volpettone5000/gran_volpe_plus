package it.granvolpe.nativecameraspike

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import kotlin.math.max

data class PhotoMarker(val x: Float, val y: Float, val direction: MotionDirection, val relativeMs: Double)
data class MotionFrameDiagnostic(
    val zone: NormalizedZone, val lineAxis: MotionLineAxis, val linePosition: Float,
    val regions: List<MotionRegion>, val events: List<MotionEvent>, val imageWidth: Int, val imageHeight: Int,
    val rotation: Int, val previewWidth: Int, val previewHeight: Int, val sensorTimestampNs: Long,
    val finishLine:FinishLine=FinishLine.LATERAL,val crossingMode:CrossingMode=CrossingMode.BOTH_DIRECTIONS,
    val crop:NormalizedCrop=NormalizedCrop.FULL
)
data class PhotoOverlayData(
    val roi: NormalizedZone,
    val lineAxis: MotionLineAxis,
    val linePosition: Float,
    val regions: List<MotionRegion>,
    val markers: List<PhotoMarker>,val finishLine:FinishLine=FinishLine.LATERAL
)

object PhotoDiagnosticMapping {
    fun map(d: MotionFrameDiagnostic): PhotoOverlayData {
        fun point(u: Float, v: Float): Pair<Float, Float> {
            val raw=PreviewCoordinateMapper.previewToImage(u,v,d.imageWidth,d.imageHeight,d.rotation,d.previewWidth,d.previewHeight,d.crop)
            return rotateToJpeg(raw.first,raw.second,d.rotation)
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
            region.copy(left=b[0],top=b[1],right=b[2],bottom=b[3],referenceX=reference.first,referenceY=reference.second)
        }
        val markers=d.events.map { event ->
            val p=point(event.crossingX,event.crossingY)
            PhotoMarker(p.first,p.second,event.direction,(event.eventTimestampNs-d.sensorTimestampNs)/1_000_000.0)
        }
        return PhotoOverlayData(mappedZone,axis,position.coerceIn(0f,1f),regions,markers,FinishLine(NormalizedPoint(linePts[0].first.coerceIn(0f,1f),linePts[0].second.coerceIn(0f,1f)),NormalizedPoint(linePts[1].first.coerceIn(0f,1f),linePts[1].second.coerceIn(0f,1f)),d.finishLine.validSide))
    }
    private fun rotateToJpeg(u:Float,v:Float,rotation:Int)=when(((rotation%360)+360)%360) {
        90 -> (1f-v) to u
        180 -> (1f-u) to (1f-v)
        270 -> v to (1f-u)
        else -> u to v
    }
}

class PhotoDiagnosticOverlay(context: Context) : View(context) {
    var data: PhotoOverlayData? = null
    var bitmapWidth: Int = 1
    var bitmapHeight: Int = 1
    private val roiPaint=Paint(Paint.ANTI_ALIAS_FLAG).apply { style=Paint.Style.STROKE; strokeWidth=3f; color=0xff35e875.toInt() }
    private val linePaint=Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth=3f; color=0xffffe040.toInt() }
    private val regionPaint=Paint(Paint.ANTI_ALIAS_FLAG).apply { style=Paint.Style.STROKE; strokeWidth=2f; color=0xffff7043.toInt() }
    private val markerPaint=Paint(Paint.ANTI_ALIAS_FLAG).apply { style=Paint.Style.FILL; color=0xffff3030.toInt() }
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
        canvas.drawRect(z,roiPaint)
        val ax=x(d.finishLine.a.x);val ay=y(d.finishLine.a.y);val bx=x(d.finishLine.b.x);val by=y(d.finishLine.b.y)
        canvas.drawLine(ax,ay,bx,by,linePaint)
        val dx=bx-ax;val dy=by-ay;val len=kotlin.math.hypot(dx.toDouble(),dy.toDouble()).toFloat().coerceAtLeast(1f);val mx=(ax+bx)/2;val my=(ay+by)/2
        val nx=(-dy/len)*d.finishLine.validSide;val ny=(dx/len)*d.finishLine.validSide
        canvas.drawLine(mx-nx*20,my-ny*20,mx+nx*20,my+ny*20,linePaint)
        d.regions.forEach { canvas.drawRect(x(it.left),y(it.top),x(it.right),y(it.bottom),regionPaint); canvas.drawText("T${it.temporaryId} ${it.state}",x(it.left),y(it.top)-3,labelPaint);canvas.drawCircle(x(it.referenceX),y(it.referenceY),5f,markerPaint) }
        d.markers.forEach { canvas.drawCircle(x(it.x),y(it.y),7f,markerPaint); canvas.drawText("${it.direction} ${"%.1f".format(it.relativeMs)}ms",x(it.x)+8,y(it.y),markerPaint) }
    }
}
