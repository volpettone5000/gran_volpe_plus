package it.granvolpe.nativecameraspike

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View

class AiPersonOverlayView(context: Context) : View(context) {
    @Volatile private var frame: AiFrameResult? = null
    private val box = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3f; color = Color.GREEN }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; textSize = 30f; color = Color.WHITE }
    fun update(value: AiFrameResult) { frame = value; postInvalidateOnAnimation() }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        frame?.people?.forEach { person ->
            val b = person.bounds
            val l = b.left * width; val t = b.top * height; val r = b.right * width; val bottom = b.bottom * height
            box.color = Color.rgb(40, 230, 120)
            canvas.drawRect(l, t, r, bottom, box)
            canvas.drawCircle((l + r) / 2f, bottom, 7f, box)
            canvas.drawText("ID ${person.trackId} · ${(person.confidence * 100).toInt()}%", l, (t - 10).coerceAtLeast(28f), label)
        }
    }
}
