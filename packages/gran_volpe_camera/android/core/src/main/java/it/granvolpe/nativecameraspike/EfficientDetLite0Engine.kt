package it.granvolpe.nativecameraspike

import android.content.Context
import android.graphics.Bitmap
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector

/** Shared offline EfficientDet adapter. The model asset is packaged once in this Android library. */
class EfficientDetLite0Engine(context: Context) : AutoCloseable {
    data class Detection(val left: Float, val top: Float, val right: Float, val bottom: Float,
                         val confidence: Float, val classId: Int)

    private val detector = ObjectDetector.createFromOptions(context,
        ObjectDetector.ObjectDetectorOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL_ASSET).build())
            .setScoreThreshold(.20f).setMaxResults(30).build())

    @Synchronized fun detect(bitmap: Bitmap): List<Detection> = detector
        .detect(BitmapImageBuilder(bitmap).build()).detections().mapNotNull { item ->
            val category = item.categories().firstOrNull() ?: return@mapNotNull null
            if (!category.categoryName().equals("person", ignoreCase = true)) return@mapNotNull null
            val box = item.boundingBox()
            Detection(box.left.toFloat(), box.top.toFloat(), box.right.toFloat(), box.bottom.toFloat(),
                category.score(), PersonDetectionConstants.PERSON_COCO_CATEGORY_ID)
        }

    override fun close() = detector.close()

    companion object {
        const val MODEL_ASSET = "efficientdet_lite0_int8.tflite"
        const val SHA256 = "0720bf247bd76e6594ea28fa9c6f7c5242be774818997dbbeffc4da460c723bb"
    }
}
