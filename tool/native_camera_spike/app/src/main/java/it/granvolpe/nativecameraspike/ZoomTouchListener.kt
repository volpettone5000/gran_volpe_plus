package it.granvolpe.nativecameraspike

import android.graphics.Matrix
import android.view.MotionEvent as TouchEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.ImageView

class ZoomTouchListener(private val image: ImageView) : View.OnTouchListener {
    private val matrix = Matrix()
    private var scale = 1f
    private val detector = ScaleGestureDetector(image.context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            scale = (scale * detector.scaleFactor).coerceIn(1f, 6f)
            matrix.setScale(scale, scale, image.width / 2f, image.height / 2f)
            image.imageMatrix = matrix
            image.scaleType = ImageView.ScaleType.MATRIX
            return true
        }
    })
    override fun onTouch(v: View, event: TouchEvent): Boolean { detector.onTouchEvent(event); return true }
}
