package it.granvolpe.nativecameraspike

import android.view.MotionEvent as TouchEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.ImageView

class ZoomTouchListener(private val image: ImageView, private val onScaleChanged:(Float)->Unit = {}) : View.OnTouchListener {
    private var scale = 1f
    private val detector = ScaleGestureDetector(image.context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            scale = (scale * detector.scaleFactor).coerceIn(1f, 6f)
            image.scaleX=scale;image.scaleY=scale
            onScaleChanged(scale)
            return true
        }
    })
    override fun onTouch(v: View, event: TouchEvent): Boolean { detector.onTouchEvent(event); return true }
}
