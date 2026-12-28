package it.granvolpe.nativecameraspike

import android.graphics.Matrix
import androidx.camera.view.transform.CoordinateTransform
import androidx.camera.view.transform.OutputTransform

/** Official CameraX mapping between a PreviewView and ImageAnalysis OutputTransforms. */
class CameraXFrameCoordinateMapper(
    previewOutput: OutputTransform,
    imageOutput: OutputTransform,
    private val previewWidth: Int,
    private val previewHeight: Int,
    private val imageWidth: Int,
    private val imageHeight: Int
) : FrameCoordinateMapper {
    private val previewToImageTransform = CoordinateTransform(previewOutput, imageOutput)
    private val imageToPreviewTransform = CoordinateTransform(imageOutput, previewOutput)

    init { require(previewWidth > 0 && previewHeight > 0 && imageWidth > 0 && imageHeight > 0) }

    override val normalizedPreviewToImage: AffineCoordinateTransform = run {
        val matrix = Matrix()
        previewToImageTransform.transform(matrix)
        val values = FloatArray(9)
        matrix.getValues(values)
        AffineCoordinateTransform(
            values[Matrix.MSCALE_X] * previewWidth / imageWidth,
            values[Matrix.MSKEW_X] * previewHeight / imageWidth,
            values[Matrix.MTRANS_X] / imageWidth,
            values[Matrix.MSKEW_Y] * previewWidth / imageHeight,
            values[Matrix.MSCALE_Y] * previewHeight / imageHeight,
            values[Matrix.MTRANS_Y] / imageHeight
        )
    }

    override fun previewToImage(x: Float, y: Float): NormalizedPoint {
        val points = floatArrayOf(x * previewWidth, y * previewHeight)
        previewToImageTransform.mapPoints(points)
        // A preview point should land inside the shared ImageAnalysis viewport.
        // Do not clamp here: out-of-domain mappings must remain detectable.
        return NormalizedPoint(points[0] / imageWidth,points[1] / imageHeight)
    }

    override fun imageToPreview(x: Float, y: Float): NormalizedPoint {
        val points = floatArrayOf(x * imageWidth, y * imageHeight)
        imageToPreviewTransform.mapPoints(points)
        return NormalizedPoint((points[0] / previewWidth).coerceIn(0f,1f),(points[1] / previewHeight).coerceIn(0f,1f))
    }
}
