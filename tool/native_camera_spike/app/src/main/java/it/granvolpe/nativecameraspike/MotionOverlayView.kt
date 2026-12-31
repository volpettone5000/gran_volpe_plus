package it.granvolpe.nativecameraspike

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent as TouchEvent
import android.view.View
import kotlin.math.max
import kotlin.math.min

class MotionOverlayView(context: Context, private val changed: (MotionConfig) -> Unit) : View(context) {
    var visualMode=DiagnosticVisualMode.NORMALE
    var interactionEnabled=true
    var onGeometryEditFinished:(()->Unit)?=null
    var config = MotionConfig(); private var readiness = MotionReadiness.READY; private var regions: List<MotionRegion> = emptyList()
    private var events:List<MotionEvent> = emptyList()
    private var mask=MotionMask.EMPTY
    private val trajectories=HashMap<Long,java.util.ArrayDeque<Pair<Float,Float>>>()
    private var lineEditMode=false;private var lineStage=0;private var lineA:NormalizedPoint?=null;private var draggingEndpoint=0
    val lineDefinitionComplete:Boolean get()=lineStage==2
    private val zonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 4f }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = 0x3300ff00 }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 3f; color = 0xff00e5ff.toInt() }
    private val regionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3f; color = 0xffff9800.toInt() }
    private val endpointPaint=Paint(Paint.ANTI_ALIAS_FLAG).apply { style=Paint.Style.FILL; color=0xffffd740.toInt() }
    private val arrowPaint=Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth=5f;color=0xff00e676.toInt();style=Paint.Style.STROKE }
    private val referencePaint=Paint(Paint.ANTI_ALIAS_FLAG).apply { style=Paint.Style.FILL;color=0xff40c4ff.toInt() }
    private val trajectoryPaint=Paint(Paint.ANTI_ALIAS_FLAG).apply { style=Paint.Style.STROKE;strokeWidth=2f;color=0xff80deea.toInt() }
    private val velocityPaint=Paint(Paint.ANTI_ALIAS_FLAG).apply { style=Paint.Style.STROKE;strokeWidth=3f;color=0xffffd740.toInt() }
    private val crossingPaint=Paint(Paint.ANTI_ALIAS_FLAG).apply { style=Paint.Style.FILL;color=0xffff1744.toInt() }
    private val maskPaint=Paint(Paint.ANTI_ALIAS_FLAG).apply { style=Paint.Style.FILL;color=0x6632e875 }
    private val rejectedPaint=Paint(Paint.ANTI_ALIAS_FLAG).apply { style=Paint.Style.STROKE;strokeWidth=3f;color=0xffff4081.toInt() }
    private val arrowHeadPaint=Paint(Paint.ANTI_ALIAS_FLAG).apply { style=Paint.Style.FILL;color=0xff00c853.toInt() }
    private val arrowOutlinePaint=Paint(Paint.ANTI_ALIAS_FLAG).apply { style=Paint.Style.STROKE;strokeWidth=8f;color=0xff101820.toInt() }
    private val labelPaint=Paint(Paint.ANTI_ALIAS_FLAG).apply { style=Paint.Style.FILL;color=0xff101820.toInt();textSize=14f }
    private var downX = 0f; private var downY = 0f; private var original = config.zone; private var resizing = false
    private var lineDragOriginal:FinishLine?=null
    fun update(result: MotionFrameResult?) { if (result != null) { readiness = result.readiness; regions = result.regions;events=result.events;mask=result.mask
        regions.forEach { region -> val path=trajectories.getOrPut(region.temporaryId) { java.util.ArrayDeque() };path.addLast(region.referenceX to region.referenceY);while(path.size>12) path.removeFirst() }
        val live=regions.map { it.temporaryId }.toSet();trajectories.keys.retainAll(live)
    }; invalidate() }
    fun updateConfig(next: MotionConfig) { config = next; changed(next); invalidate() }
    fun beginFinishLineConfiguration() { lineEditMode=true;lineStage=0;lineA=null;draggingEndpoint=0;invalidate() }
    fun finishLineConfiguration() { lineEditMode=false;lineStage=0;lineA=null;draggingEndpoint=0;invalidate() }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val z = RectF(config.zone.left*width, config.zone.top*height, config.zone.right*width, config.zone.bottom*height)
        zonePaint.color = when (readiness) { MotionReadiness.CONFIRMED -> 0xffff3333.toInt(); MotionReadiness.CANDIDATE -> 0xffffcc00.toInt(); else -> 0xff20e060.toInt() }
        fillPaint.color = if(visualMode==DiagnosticVisualMode.GEOMETRIA) 0x1000ff00 else when (readiness) { MotionReadiness.CONFIRMED -> 0x33ff0000; MotionReadiness.CANDIDATE -> 0x33ffff00; else -> 0x1200ff00 }
        val showRoi=visualMode!=DiagnosticVisualMode.NORMALE || lineEditMode
        if(showRoi) { if(visualMode==DiagnosticVisualMode.GEOMETRIA) canvas.drawRect(z,fillPaint);canvas.drawRect(z,zonePaint) }
        if(visualMode==DiagnosticVisualMode.MOVIMENTO) {
            mask.changedCells.forEach { canvas.drawRect(it.left*width,it.top*height,it.right*width,it.bottom*height,maskPaint) }
            mask.rejectedRegions.forEach { canvas.drawRect(it.left*width,it.top*height,it.right*width,it.bottom*height,rejectedPaint) }
        }
        val line=config.finishLine
        val ax=line.a.x*width;val ay=line.a.y*height;val bx=line.b.x*width;val by=line.b.y*height
        canvas.drawLine(ax,ay,bx,by,linePaint)
        val mx=(ax+bx)/2;val my=(ay+by)/2;val dx=bx-ax;val dy=by-ay;val len=kotlin.math.hypot(dx.toDouble(),dy.toDouble()).toFloat().coerceAtLeast(1f)
        val nx=(-dy/len)*line.validSide;val ny=(dx/len)*line.validSide
        val tailX=mx-nx*dp(22);val tailY=my-ny*dp(22);val tipX=mx+nx*dp(22);val tipY=my+ny*dp(22)
        canvas.drawLine(tailX,tailY,tipX,tipY,arrowOutlinePaint);canvas.drawLine(tailX,tailY,tipX,tipY,arrowPaint)
        val backX=tipX-nx*dp(17);val backY=tipY-ny*dp(17);val wing=dp(12).toFloat();val path=android.graphics.Path().apply { moveTo(tipX,tipY);lineTo(backX-ny*wing,backY+nx*wing);lineTo(backX+ny*wing,backY-nx*wing);close() };canvas.drawPath(path,arrowHeadPaint);canvas.drawPath(path,arrowOutlinePaint)
        canvas.drawCircle(ax,ay,dp(9).toFloat(),endpointPaint);canvas.drawCircle(bx,by,dp(9).toFloat(),endpointPaint)
        canvas.drawText("A",ax+dp(8),ay-dp(6),endpointPaint);canvas.drawText("B",bx+dp(8),by-dp(6),endpointPaint)
        if(lineEditMode && lineStage==1) lineA?.let { canvas.drawCircle(it.x*width,it.y*height,dp(11).toFloat(),crossingPaint);canvas.drawText("A",it.x*width+dp(8),it.y*height-dp(6),crossingPaint) }
        val showTracking=visualMode==DiagnosticVisualMode.TRACKING
        if(showTracking) trajectories.values.forEach { path -> var previous:Pair<Float,Float>?=null;path.forEach { point -> previous?.let { canvas.drawLine(it.first*width,it.second*height,point.first*width,point.second*height,trajectoryPaint) };previous=point } }
        if(showTracking || visualMode==DiagnosticVisualMode.GEOMETRIA) for (r in regions) {
            canvas.drawRect(r.left*width,r.top*height,r.right*width,r.bottom*height,regionPaint)
            canvas.drawText("T${r.temporaryId} ${r.state}",r.left*width,(r.top*height-4f).coerceAtLeast(14f),regionPaint)
            canvas.drawCircle(r.referenceX*width,r.referenceY*height,dp(5).toFloat(),referencePaint)
            if(showTracking && (kotlin.math.abs(r.velocityX)+kotlin.math.abs(r.velocityY))>.002f) {
                val x1=r.referenceX*width;val y1=r.referenceY*height
                val x2=(r.referenceX+r.velocityX*4f).coerceIn(0f,1f)*width
                val y2=(r.referenceY+r.velocityY*4f).coerceIn(0f,1f)*height
                canvas.drawLine(x1,y1,x2,y2,velocityPaint)
            }
            if(r.referenceKind==ReferencePointKind.CENTROID_FALLBACK || r.touchesFrameEdge || r.touchesCropEdge) canvas.drawText("ref? frame=${r.touchesFrameEdge} crop=${r.touchesCropEdge} ROI=${r.touchesRoiEdge}",r.referenceX*width+dp(5),r.referenceY*height,endpointPaint)
        }
        if(showTracking) events.forEach { canvas.drawCircle(it.crossingX*width,it.crossingY*height,dp(7).toFloat(),crossingPaint) }
        val approachX=mx-nx*dp(42);val approachY=my-ny*dp(42);val arrivalX=mx+nx*dp(42);val arrivalY=my+ny*dp(42)
        fun label(text:String,x:Float,y:Float) {
            val pad=dp(5).toFloat();val textWidth=labelPaint.measureText(text)
            val bounds=RectF(x-pad,y-labelPaint.textSize-pad,x+textWidth+pad,y+pad)
            val background=Paint(Paint.ANTI_ALIAS_FLAG).apply { color=0xcc101820.toInt();style=Paint.Style.FILL }
            canvas.drawRoundRect(bounds,dp(5).toFloat(),dp(5).toFloat(),background)
            val readable=Paint(labelPaint).apply { color=android.graphics.Color.WHITE }
            canvas.drawText(text,x,y,readable)
        }
        label("PROVENIENZA",approachX-dp(36),approachY);label("ARRIVO",arrivalX-dp(18),arrivalY)
        if(visualMode==DiagnosticVisualMode.GEOMETRIA) canvas.drawText("A=(${"%.3f".format(config.finishLine.a.x)},${"%.3f".format(config.finishLine.a.y)}) B=(${"%.3f".format(config.finishLine.b.x)},${"%.3f".format(config.finishLine.b.y)})",dp(8).toFloat(),dp(20).toFloat(),labelPaint)
        canvas.drawCircle(z.right,z.bottom,16f,zonePaint)
    }
    override fun onTouchEvent(event: TouchEvent): Boolean {
        if(!interactionEnabled) return false
        when (event.actionMasked) {
            TouchEvent.ACTION_DOWN -> {
                downX=event.x;downY=event.y
                if(!lineEditMode) {
                    val line=config.finishLine
                    val ax=line.a.x*width;val ay=line.a.y*height;val bx=line.b.x*width;val by=line.b.y*height
                    val da=kotlin.math.hypot((event.x-ax).toDouble(),(event.y-ay).toDouble())
                    val db=kotlin.math.hypot((event.x-bx).toDouble(),(event.y-by).toDouble())
                    val dx=bx-ax;val dy=by-ay;val lengthSquared=(dx*dx+dy*dy).coerceAtLeast(1f)
                    val t=(((event.x-ax)*dx+(event.y-ay)*dy)/lengthSquared).coerceIn(0f,1f)
                    val distance=kotlin.math.hypot((event.x-(ax+t*dx)).toDouble(),(event.y-(ay+t*dy)).toDouble())
                    // 48dp diameter touch target, independent of the visible endpoint marker.
                    if(min(da,db)<dp(24)) { draggingEndpoint=if(da<db) 1 else 2;lineDragOriginal=line;return true }
                    if(distance<dp(24)) { draggingEndpoint=3;lineDragOriginal=line;return true }
                }
                if(lineEditMode) {
                    val p=NormalizedPoint((event.x/width.coerceAtLeast(1)).coerceIn(0f,1f),(event.y/height.coerceAtLeast(1)).coerceIn(0f,1f))
                    if(lineStage==0) { lineA=p;lineStage=1;invalidate();return true }
                    if(lineStage==1) {
                        val a=lineA ?: config.finishLine.a
                        val screenLength=kotlin.math.hypot(((p.x-a.x)*width).toDouble(),((p.y-a.y)*height).toDouble())
                        val normalizedLength=kotlin.math.hypot((p.x-a.x).toDouble(),(p.y-a.y).toDouble())
                        if(screenLength>=dp(28) && normalizedLength>=.06) {
                            runCatching { config.copy(finishLine=FinishLine(a,p,config.finishLine.validSide)) }.onSuccess { updateConfig(it);lineStage=2 }
                        } else {
                            android.widget.Toast.makeText(context,"Segmento troppo corto: scegli un punto B più distante",android.widget.Toast.LENGTH_SHORT).show()
                        }
                        invalidate();return true
                    }
                    val da=kotlin.math.hypot(((p.x-config.finishLine.a.x)*width).toDouble(),((p.y-config.finishLine.a.y)*height).toDouble())
                    val db=kotlin.math.hypot(((p.x-config.finishLine.b.x)*width).toDouble(),((p.y-config.finishLine.b.y)*height).toDouble())
                    draggingEndpoint=if(min(da,db)<dp(28)) if(da<db) 1 else 2 else 0
                    return true
                }
                if(visualMode==DiagnosticVisualMode.NORMALE) return false
                original=config.zone; resizing=event.x>original.right*width-34 && event.y>original.bottom*height-34; return true
            }
            TouchEvent.ACTION_MOVE -> {
                if(draggingEndpoint!=0 && (!lineEditMode || lineStage==2)) {
                    val p=NormalizedPoint((event.x/width.coerceAtLeast(1)).coerceIn(0f,1f),(event.y/height.coerceAtLeast(1)).coerceIn(0f,1f))
                    val start=lineDragOriginal ?: config.finishLine
                    val next=when(draggingEndpoint) {
                        1->start.copy(a=p)
                        2->start.copy(b=p)
                        else->{val dx=(event.x-downX)/width.coerceAtLeast(1);val dy=(event.y-downY)/height.coerceAtLeast(1)
                            val minX=min(start.a.x,start.b.x);val maxX=max(start.a.x,start.b.x);val minY=min(start.a.y,start.b.y);val maxY=max(start.a.y,start.b.y)
                            val sx=dx.coerceIn(-minX,1f-maxX);val sy=dy.coerceIn(-minY,1f-maxY)
                            start.copy(a=NormalizedPoint(start.a.x+sx,start.a.y+sy),b=NormalizedPoint(start.b.x+sx,start.b.y+sy))}
                    }
                    runCatching { config.copy(finishLine=next) }.onSuccess(::updateConfig);return true
                }
                val dx=(event.x-downX)/width; val dy=(event.y-downY)/height
                val z=if(resizing) NormalizedZone(original.left,original.top,(original.right+dx).coerceIn(original.left+.15f,.98f),(original.bottom+dy).coerceIn(original.top+.15f,.98f))
                    else { val w=original.right-original.left; val h=original.bottom-original.top; val l=(original.left+dx).coerceIn(0f,1f-w); val t=(original.top+dy).coerceIn(0f,1f-h); NormalizedZone(l,t,l+w,t+h) }
                updateConfig(config.copy(zone=z)); return true
            }
            TouchEvent.ACTION_UP, TouchEvent.ACTION_CANCEL -> { val changed=draggingEndpoint!=0;draggingEndpoint=0;lineDragOriginal=null;if(changed)onGeometryEditFinished?.invoke();return true }
        }
        return true
    }
    private fun dp(value:Int)=(value*resources.displayMetrics.density).toInt()
}
