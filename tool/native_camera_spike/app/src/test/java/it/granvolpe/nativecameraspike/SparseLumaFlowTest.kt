package it.granvolpe.nativecameraspike

import org.junit.Assert.*
import org.junit.Test

class SparseLumaFlowTest {
    private fun textured(width:Int,height:Int):ByteArray=ByteArray(width*height) { index ->
        val x=index%width;val y=index/width
        ((x*37+y*19+x*y*11+(x xor (y*3))*7) and 255).toByte()
    }
    private fun shifted(source:ByteArray,width:Int,height:Int,dx:Int,dy:Int):ByteArray=ByteArray(width*height) { index ->
        val x=index%width-dx;val y=index/width-dy
        if(x in 0 until width && y in 0 until height) source[y*width+x] else 0
    }

    @Test fun sparseYBlockMatchingRecoversKnownSyntheticTranslation() {
        val w=96;val h=96;val source=textured(w,h)
        val previous=SparseLumaFrame(w,h,source,1_000_000_000L)
        val current=SparseLumaFrame(w,h,shifted(source,w,h,3,-2),1_033_333_333L)
        val result=SparseLumaFlow.estimate(previous,current,NormalizedZone(.15f,.12f,.85f,.88f))
        assertTrue(result.reason,result.accepted)
        assertEquals(3f,result.dxPixels,.01f);assertEquals(-2f,result.dyPixels,.01f)
        assertTrue(result.inlierRatio>=.55f);assertTrue(result.sourceIntervalNs>0)
    }

    @Test fun flatLumaRegionDoesNotClaimVisualMotion() {
        val pixels=ByteArray(96*96){(128).toByte()}
        val result=SparseLumaFlow.estimate(SparseLumaFrame(96,96,pixels,1),SparseLumaFrame(96,96,pixels.copyOf(),2),NormalizedZone(.1f,.1f,.9f,.9f))
        assertFalse(result.accepted)
        assertEquals("insufficient_unique_luma_matches",result.reason)
    }
}
