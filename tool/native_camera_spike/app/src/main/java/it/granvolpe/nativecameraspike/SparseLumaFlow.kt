package it.granvolpe.nativecameraspike

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Downsampled luminance frame suitable for bounded diagnostic experiments. */
data class SparseLumaFrame(val width:Int,val height:Int,val pixels:ByteArray,val sourceTimestampNs:Long) {
    init { require(width>0 && height>0 && pixels.size==width*height && sourceTimestampNs>=0) }
    companion object {
        fun fromNv21(nv21:ByteArray,width:Int,height:Int,timestampNs:Long,step:Int=4):SparseLumaFrame {
            require(width>0 && height>0 && nv21.size>=width*height && step in 2..16)
            val sw=(width+step-1)/step;val sh=(height+step-1)/step;val out=ByteArray(sw*sh)
            for(oy in 0 until sh) for(ox in 0 until sw) out[oy*sw+ox]=nv21[(oy*step)*width+ox*step]
            return SparseLumaFrame(sw,sh,out,timestampNs)
        }
        fun copyFrom(y:ByteBuffer,width:Int,height:Int,rowStride:Int,pixelStride:Int,timestampNs:Long,step:Int=4):SparseLumaFrame {
            require(width>0 && height>0 && rowStride>0 && pixelStride>0 && step in 2..16)
            val sw=(width+step-1)/step;val sh=(height+step-1)/step;val out=ByteArray(sw*sh);val src=y.duplicate()
            for(oy in 0 until sh) for(ox in 0 until sw) out[oy*sw+ox]=src.get((oy*step)*rowStride+(ox*step)*pixelStride)
            return SparseLumaFrame(sw,sh,out,timestampNs)
        }
    }
}

data class SparseLumaFlowResult(
    val accepted:Boolean,val dxPixels:Float,val dyPixels:Float,val seedPoints:Int,val trackedPoints:Int,
    val inlierRatio:Float,val meanSad:Float,val sourceIntervalNs:Long,val reason:String
)

/** Sparse, bounded block matching on Y. Prototype only: no RGB conversion and no appearance IDs. */
object SparseLumaFlow {
    fun estimate(previous:SparseLumaFrame,current:SparseLumaFrame,region:NormalizedZone,
                 searchRadius:Int=5,patchRadius:Int=2):SparseLumaFlowResult {
        require(previous.width==current.width && previous.height==current.height)
        require(current.sourceTimestampNs>previous.sourceTimestampNs)
        require(searchRadius in 1..12 && patchRadius in 1..4)
        val w=previous.width;val h=previous.height
        val left=(region.left*w).toInt().coerceIn(patchRadius+searchRadius,w-patchRadius-searchRadius-1)
        val right=(region.right*w).toInt().coerceIn(left+1,w-patchRadius-searchRadius)
        val top=(region.top*h).toInt().coerceIn(patchRadius+searchRadius,h-patchRadius-searchRadius-1)
        val bottom=(region.bottom*h).toInt().coerceIn(top+1,h-patchRadius-searchRadius)
        val points=ArrayList<Pair<Int,Int>>()
        val columns=5;val rows=7
        for(row in 0 until rows) for(col in 0 until columns) {
            val x=left+(right-left)*(col+1)/(columns+1);val y=top+(bottom-top)*(row+1)/(rows+1)
            if(texture(previous,x,y,patchRadius)>=5.0) points+=x to y
        }
        data class Match(val dx:Int,val dy:Int,val sad:Double)
        val matches=ArrayList<Match>()
        for((x,y) in points) {
            var best=Double.POSITIVE_INFINITY;var second=Double.POSITIVE_INFINITY;var bestDx=0;var bestDy=0
            for(dy in -searchRadius..searchRadius) for(dx in -searchRadius..searchRadius) {
                val cost=sad(previous,current,x,y,dx,dy,patchRadius)
                if(cost<best) { second=best;best=cost;bestDx=dx;bestDy=dy } else if(cost<second) second=cost
            }
            if(best<=34.0 && second-best>=1.2) matches+=Match(bestDx,bestDy,best)
        }
        val minPoints=max(3,(points.size*.30f).toInt())
        if(matches.size<minPoints) return SparseLumaFlowResult(false,0f,0f,points.size,matches.size,0f,0f,current.sourceTimestampNs-previous.sourceTimestampNs,"insufficient_unique_luma_matches")
        val dx=median(matches.map { it.dx });val dy=median(matches.map { it.dy })
        val inliers=matches.filter { abs(it.dx-dx)<=1.25 && abs(it.dy-dy)<=1.25 }
        val ratio=inliers.size.toFloat()/matches.size
        val mean=inliers.map { it.sad }.average().toFloat()
        val accepted=inliers.size>=minPoints && ratio>=.55f
        return SparseLumaFlowResult(accepted,dx.toFloat(),dy.toFloat(),points.size,inliers.size,ratio,mean,current.sourceTimestampNs-previous.sourceTimestampNs,
            if(accepted) "sparse_block_match_consistent" else "sparse_block_match_divergent")
    }
    private fun texture(frame:SparseLumaFrame,x:Int,y:Int,r:Int):Double {
        var total=0L;var n=0
        for(oy in -r until r) for(ox in -r until r) { val a=frame.pixels[(y+oy)*frame.width+x+ox].toInt() and 255;val b=frame.pixels[(y+oy)*frame.width+x+ox+1].toInt() and 255;total+=abs(a-b);n++ }
        return if(n==0)0.0 else total.toDouble()/n
    }
    private fun sad(a:SparseLumaFrame,b:SparseLumaFrame,x:Int,y:Int,dx:Int,dy:Int,r:Int):Double {
        var total=0L;var n=0
        for(oy in -r..r) for(ox in -r..r) { val p=a.pixels[(y+oy)*a.width+x+ox].toInt() and 255;val q=b.pixels[(y+dy+oy)*b.width+x+dx+ox].toInt() and 255;total+=abs(p-q);n++ }
        return total.toDouble()/n
    }
    private fun median(values:List<Int>):Double { val sorted=values.sorted();val m=sorted.size/2;return if(sorted.size%2==1) sorted[m].toDouble() else (sorted[m-1]+sorted[m])/2.0 }
}
