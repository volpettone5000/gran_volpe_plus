package it.granvolpe.nativecameraspike

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.DashPathEffect
import android.view.View

class AiPersonOverlayView(context: Context) : View(context) {
    @Volatile private var frame: AiFrameResult? = null
    @Volatile var finishLine: FinishLine = FinishGeometryPresets.FRONT_LINE
    @Volatile var referenceMode:AiReferenceMode=AiReferenceMode.BOTTOM_CENTER
    @Volatile var torsoPercent:Float=.55f
    @Volatile private var crossingFeedback:List<AiCrossing> = emptyList()
    @Volatile private var crossingFeedbackAtMs=0L
    private val box = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3f }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; textSize = 30f; color = Color.WHITE }
    private val trail = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth=3f }
    private val marker = Paint(Paint.ANTI_ALIAS_FLAG).apply { style=Paint.Style.FILL }
    fun update(value: AiFrameResult) { frame = value;if(value.crossings.isNotEmpty()){crossingFeedback=value.crossings;crossingFeedbackAtMs=android.os.SystemClock.elapsedRealtime()};postInvalidateOnAnimation() }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        frame?.people?.forEach { person ->
            val bounds=person.bounds
            val left=bounds.left*width;val top=bounds.top*height;val right=bounds.right*width;val bottom=bounds.bottom*height
            val color=when { person.predicted->Color.rgb(255,165,40);person.state==AiTrackState.CONFIRMED->Color.rgb(40,230,120);else->Color.YELLOW }
            box.color=color;trail.color=color;marker.color=color
            box.pathEffect=if(person.predicted) DashPathEffect(floatArrayOf(12f,8f),0f) else null
            person.trajectory.zipWithNext().forEach { (from,to) -> canvas.drawLine(from.x*width,from.y*height,to.x*width,to.y*height,trail) }
            canvas.drawRect(left,top,right,bottom,box)
            box.pathEffect=null
            val pointY=when(referenceMode){AiReferenceMode.BOTTOM_CENTER->bottom;AiReferenceMode.LOWER_BODY->top+(bottom-top)*.85f;AiReferenceMode.TORSO_ESTIMATE->top+(bottom-top)*torsoPercent}
            canvas.drawCircle((left+right)/2f,pointY,8f,marker)
            canvas.drawText("ID ${person.trackId} · ${(person.confidence*100).toInt()}%",left,(top-10).coerceAtLeast(28f),label)
            canvas.drawLine((left+right)/2f,bottom,(left+right)/2f+person.velocityX*width*.08f,bottom+person.velocityY*height*.08f,trail)
        }
        if(android.os.SystemClock.elapsedRealtime()-crossingFeedbackAtMs<1_000L) crossingFeedback.forEach { crossing -> marker.color=Color.CYAN;canvas.drawCircle(crossing.crossingPoint.x*width,crossing.crossingPoint.y*height,14f,marker) }
    }
}
