package it.granvolpe.nativecameraspike

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** Device-side Android framework test; uses synthetic CameraX transforms and never opens a camera. */
@RunWith(AndroidJUnit4::class)
class CameraXTransformInstrumentedTest {
    @Test fun cameraXCoordinateTransformMapsPreviewToImageAndBack() {
        val previewWidth=720;val previewHeight=840;val imageWidth=1280;val imageHeight=720
        val mapper=CameraXFrameCoordinateMapper(previewWidth,previewHeight,imageWidth,imageHeight,
            ImageProxyPixelCrop(159,0,1121,720),90)
        for((x,y) in listOf(.2f to .2f,.5f to .5f,.8f to .7f)) {
            val official=mapper.previewToImage(x,y)
            val affine=mapper.normalizedPreviewToImage.map(x,y)
            assertEquals(official.x,affine.x,.0001f);assertEquals(official.y,affine.y,.0001f)
            val back=mapper.imageToPreview(official.x,official.y)
            assertEquals(x,back.x,.0001f);assertEquals(y,back.y,.0001f)
        }
    }
}
