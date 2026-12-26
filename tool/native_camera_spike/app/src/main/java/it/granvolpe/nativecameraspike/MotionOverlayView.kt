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
    var config = MotionConfig(); private var readiness = MotionReadiness.READY; private var regions: List<MotionRegion> = emptyList()
    private val zonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 4f }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = 0x3300ff00 }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 3f; color = 0xff00e5ff.toInt() }
    private val regionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3f; color = 0xffff9800.toInt() }
    private var downX = 0f; private var downY = 0f; private var original = config.zone; private var resizing = false
    fun update(result: MotionFrameResult?) { if (result != null) { readiness = result.readiness; regions = result.regions }; invalidate() }
    fun updateConfig(next: MotionConfig) { config = next; changed(next); invalidate() }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val z = RectF(config.zone.left*width, config.zone.top*height, config.zone.right*width, config.zone.bottom*height)
        zonePaint.color = when (readiness) { MotionReadiness.CONFIRMED -> 0xffff3333.toInt(); MotionReadiness.CANDIDATE -> 0xffffcc00.toInt(); else -> 0xff20e060.toInt() }
        fillPaint.color = when (readiness) { MotionReadiness.CONFIRMED -> 0x33ff0000; MotionReadiness.CANDIDATE -> 0x33ffff00; else -> 0x2200ff00 }
        canvas.drawRect(z, fillPaint); canvas.drawRect(z, zonePaint)
        if (config.lineAxis == MotionLineAxis.VERTICAL) { val x=z.left+z.width()*config.linePosition; canvas.drawLine(x,z.top,x,z.bottom,linePaint) }
        else { val y=z.top+z.height()*config.linePosition; canvas.drawLine(z.left,y,z.right,y,linePaint) }
        for (r in regions) {
            canvas.drawRect(r.left*width,r.top*height,r.right*width,r.bottom*height,regionPaint)
            canvas.drawText("T${r.temporaryId} ${r.state}",r.left*width,(r.top*height-4f).coerceAtLeast(14f),regionPaint)
        }
        canvas.drawCircle(z.right,z.bottom,16f,zonePaint)
    }
    override fun onTouchEvent(event: TouchEvent): Boolean {
        when (event.actionMasked) {
            TouchEvent.ACTION_DOWN -> { downX=event.x; downY=event.y; original=config.zone; resizing=event.x>original.right*width-34 && event.y>original.bottom*height-34; return true }
            TouchEvent.ACTION_MOVE -> {
                val dx=(event.x-downX)/width; val dy=(event.y-downY)/height
                val z=if(resizing) NormalizedZone(original.left,original.top,(original.right+dx).coerceIn(original.left+.15f,.98f),(original.bottom+dy).coerceIn(original.top+.15f,.98f))
                    else { val w=original.right-original.left; val h=original.bottom-original.top; val l=(original.left+dx).coerceIn(0f,1f-w); val t=(original.top+dy).coerceIn(0f,1f-h); NormalizedZone(l,t,l+w,t+h) }
                updateConfig(config.copy(zone=z)); return true
            }
            TouchEvent.ACTION_UP, TouchEvent.ACTION_CANCEL -> return true
        }
        return true
    }
}
