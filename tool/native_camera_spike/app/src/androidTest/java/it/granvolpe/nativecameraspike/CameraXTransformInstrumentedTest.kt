package it.granvolpe.nativecameraspike

import android.graphics.Matrix
import android.util.Size
import androidx.camera.view.transform.OutputTransform
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** Device-side Android framework test; uses synthetic CameraX transforms and never opens a camera. */
@RunWith(AndroidJUnit4::class)
class CameraXTransformInstrumentedTest {
    @Test fun cameraXCoordinateTransformMapsPreviewToImageAndBack() {
        val previewWidth=720;val previewHeight=840;val imageWidth=1280;val imageHeight=720
        val previewOutput=OutputTransform(Matrix(),Size(previewWidth,previewHeight))
        val imageMatrix=Matrix().apply { setScale(1.5f,.8f);postTranslate(10f,8f) }
        val imageOutput=OutputTransform(imageMatrix,Size(previewWidth,previewHeight))
        val mapper=CameraXFrameCoordinateMapper(previewOutput,imageOutput,previewWidth,previewHeight,imageWidth,imageHeight)
        for((x,y) in listOf(.2f to .2f,.5f to .5f,.8f to .7f)) {
            val official=mapper.previewToImage(x,y)
            val affine=mapper.normalizedPreviewToImage.map(x,y)
            assertEquals(official.x,affine.x,.0001f);assertEquals(official.y,affine.y,.0001f)
            val back=mapper.imageToPreview(official.x,official.y)
            assertEquals(x,back.x,.0001f);assertEquals(y,back.y,.0001f)
        }
    }
}
