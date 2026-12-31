package it.granvolpe.nativecameraspike

/** Pixel bounds of ImageProxy.cropRect inside the unrotated Y-plane buffer. */
data class ImageProxyPixelCrop(val left:Int,val top:Int,val right:Int,val bottom:Int) {
    init { require(right>left && bottom>top) }
    val width:Int get()=right-left
    val height:Int get()=bottom-top
}

/**
 * Maps PreviewView-normalized points to absolute, unrotated ImageProxy Y-buffer coordinates.
 *
 * The PreviewView is FILL_CENTER. ImageProxy.cropRect is the one viewport crop to map through;
 * its coordinates are then translated back to the full Y buffer exactly once. ImageProxy's
 * rotationDegrees describes display orientation, but the Y plane itself remains unrotated.
 */
class CameraXFrameCoordinateMapper(
    private val previewWidth:Int,
    private val previewHeight:Int,
    private val imageWidth:Int,
    private val imageHeight:Int,
    private val crop:ImageProxyPixelCrop,
    private val rotationDegrees:Int
) : FrameCoordinateMapper {
    private val rotation=((rotationDegrees%360)+360)%360
    private val rotatedCropWidth=if(rotation==90 || rotation==270) crop.height else crop.width
    private val rotatedCropHeight=if(rotation==90 || rotation==270) crop.width else crop.height
    private val fillScale=maxOf(previewWidth.toFloat()/rotatedCropWidth,previewHeight.toFloat()/rotatedCropHeight)
    private val displayedWidth=rotatedCropWidth*fillScale
    private val displayedHeight=rotatedCropHeight*fillScale
    private val fillCropLeft=(displayedWidth-previewWidth)/2f
    private val fillCropTop=(displayedHeight-previewHeight)/2f

    init {
        require(previewWidth>0 && previewHeight>0 && imageWidth>0 && imageHeight>0)
        require(rotation in setOf(0,90,180,270))
        require(crop.left>=0 && crop.top>=0 && crop.right<=imageWidth && crop.bottom<=imageHeight)
    }

    private fun mapUnclamped(x:Float,y:Float):NormalizedPoint {
        val rotatedX=(x*previewWidth+fillCropLeft)/fillScale
        val rotatedY=(y*previewHeight+fillCropTop)/fillScale
        val imageX:Float
        val imageY:Float
        when(rotation) {
            90 -> { imageX=crop.left+rotatedY;imageY=crop.top+crop.height-rotatedX }
            180 -> { imageX=crop.left+crop.width-rotatedX;imageY=crop.top+crop.height-rotatedY }
            270 -> { imageX=crop.left+crop.width-rotatedY;imageY=crop.top+rotatedX }
            else -> { imageX=crop.left+rotatedX;imageY=crop.top+rotatedY }
        }
        return NormalizedPoint(imageX/imageWidth,imageY/imageHeight)
    }

    override fun previewToImage(x:Float,y:Float):NormalizedPoint=mapUnclamped(x,y).let {
        NormalizedPoint(it.x.coerceIn(0f,1f),it.y.coerceIn(0f,1f))
    }

    override fun imageToPreview(x:Float,y:Float):NormalizedPoint {
        val a=normalizedPreviewToImage
        val det=a.scaleX*a.scaleY-a.skewX*a.skewY
        if(kotlin.math.abs(det)<1e-8f) return NormalizedPoint(.5f,.5f)
        val dx=x-a.translateX;val dy=y-a.translateY
        return NormalizedPoint(((a.scaleY*dx-a.skewX*dy)/det).coerceIn(0f,1f),
            ((-a.skewY*dx+a.scaleX*dy)/det).coerceIn(0f,1f))
    }

    override val normalizedPreviewToImage:AffineCoordinateTransform by lazy {
        val p00=mapUnclamped(0f,0f);val p10=mapUnclamped(1f,0f);val p01=mapUnclamped(0f,1f)
        AffineCoordinateTransform(p10.x-p00.x,p01.x-p00.x,p00.x,
            p10.y-p00.y,p01.y-p00.y,p00.y)
    }
}

/** Convert an independently inspected CameraX OutputTransform matrix to its output pixel domain. */
internal fun normalizedAffineFromCameraXValues(
    values:FloatArray,previewWidth:Int,previewHeight:Int,imageWidth:Int,imageHeight:Int
):AffineCoordinateTransform {
    require(values.size>=9)
    require(previewWidth>0 && previewHeight>0 && imageWidth>0 && imageHeight>0)
    return AffineCoordinateTransform(
        values[android.graphics.Matrix.MSCALE_X]*previewWidth/imageWidth,
        values[android.graphics.Matrix.MSKEW_X]*previewHeight/imageWidth,
        values[android.graphics.Matrix.MTRANS_X]/imageWidth,
        values[android.graphics.Matrix.MSKEW_Y]*previewWidth/imageHeight,
        values[android.graphics.Matrix.MSCALE_Y]*previewHeight/imageHeight,
        values[android.graphics.Matrix.MTRANS_Y]/imageHeight
    )
}
