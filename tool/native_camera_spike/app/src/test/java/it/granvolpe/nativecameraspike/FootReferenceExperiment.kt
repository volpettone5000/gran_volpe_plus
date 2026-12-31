package it.granvolpe.nativecameraspike

import java.io.File
import java.io.RandomAccessFile
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Offline-only luminance foot-cue experiment. Outputs hypotheses, never tracker ground truth. */
internal object FootReferenceExperiment {
    data class Frame(val timestampNs: Long, val offset: Long, val transform: AffineCoordinateTransform)
    data class Proposal(val x: Double, val y: Double, val score: Double, val components: Int, val u: Double = .5, val s: Double = 0.0)

    fun run(out: File, file: File, frames: List<Frame>, events: List<Map<*, *>>, firstTs: Long, line: FinishLine) {
        if (events.isEmpty() || frames.isEmpty()) return
        val rows = ArrayList<String>()
        val width = REPLAY_Y_WIDTH
        val height = REPLAY_Y_HEIGHT
        val pixels = ByteArray(width * height)
        val output = File(out, "foot-reference-experiment.csv")
        val comparisonDir=File(out,"foot-comparison-ppm").apply { mkdirs() }
        RandomAccessFile(file, "r").use { input ->
            events.forEachIndexed { index, event ->
                val ts = (event["timestampNs"] as? Number)?.toLong() ?: return@forEachIndexed
                val box = (event["trackBox"] as? List<*>)?.takeIf { it.size == 4 }?.map { (it as Number).toDouble() } ?: return@forEachIndexed
                val candidates = listOf(-200L, -100L, 0L, 100L, 200L).mapNotNull { delta ->
                    val meta = frames.minByOrNull { abs((it.timestampNs - ts) / 1_000_000L - delta) } ?: return@mapNotNull null
                    if (abs((meta.timestampNs - ts) / 1_000_000L - delta) > 65L) return@mapNotNull null
                    input.seek(meta.offset); input.readFully(pixels)
                    fun map(x:Double,y:Double)=NormalizedPoint((meta.transform.scaleX*x+meta.transform.skewX*y+meta.transform.translateX).toFloat(),(meta.transform.skewY*x+meta.transform.scaleY*y+meta.transform.translateY).toFloat())
                    val corners=listOf(map(box[0],box[1]),map(box[2],box[1]),map(box[0],box[3]),map(box[2],box[3]))
                    val local = localEdge(pixels, meta.transform, box, width, height)
                    val component = darkComponents(pixels, meta.transform, box, width, height)
                    Triple(meta.timestampNs, local, component)
                }
                if (candidates.isEmpty()) return@forEachIndexed
                val middle = candidates.minBy { abs(it.first - ts) }
                val raw = middle.third
                val temporal = medianProposal(candidates.mapNotNull { it.third })
                val ys=candidates.mapNotNull { it.third?.y };val center=median(ys)
                val mad=center?.let { median(ys.map { y->abs(y-it) }) } ?: 0.0
                val inliers=if(center==null) emptyList() else candidates.mapNotNull { it.third }.filter { abs(it.y-center)<=max(.025,mad*2.5) }
                val filtered = medianProposal(inliers)
                val centralFrame=frames.minBy { abs(it.timestampNs-middle.first) };input.seek(centralFrame.offset);input.readFully(pixels)
                writeComparison(comparisonDir,index+1,pixels,width,height,centralFrame.transform,line,listOf(middle.second,raw,temporal,filtered))
                listOf("local_edge" to middle.second, "connected_component" to raw, "temporal_median" to temporal, "temporal_outlier_filtered" to filtered).forEach { (method, p) ->
                    if (p == null) rows += "${index+1},${ts},${method},NA,NA,NA,0,${candidates.size}"
                    else {
                        val signed = signedDistance(frames.minBy { abs(it.timestampNs-middle.first) }.transform, line, p.x, p.y)
                        rows += "${index+1},${ts},${method},${f(p.x)},${f(p.y)},${f(signed)},${p.components},${candidates.size}"
                    }
                }
            }
        }
        output.writeText("event,timestamp_ns,method,x_y_norm,y_y_norm,signed_line_distance,component_count,temporal_samples\n" + rows.joinToString("\n", postfix="\n"))
        val md = buildString {
            appendLine("# Piano Y: esperimento sul riferimento inferiore")
            appendLine()
            appendLine("Replay reale: ${events.size} eventi esportati; ${frames.size} campioni Y. I metodi proposti sono proxy luminanza e non pose estimation. Le posizioni sono espresse nel buffer Y normalizzato e la distanza firmata usa la linea esportata.")
            appendLine()
            appendLine("| Evento | Metodo | xY | yY | distanza linea | componenti | campioni temporali |")
            appendLine("|---:|---|---:|---:|---:|---:|---:|")
            rows.forEach { row -> val c=row.split(',');appendLine("| ${c[0]} | ${c[2]} | ${c[3]} | ${c[4]} | ${c[5]} | ${c[6]} | ${c[7]} |") }
            appendLine()
            appendLine("Segmentazione locale = massimo gradiente perpendicolare al bordo inferiore trasformato, sul 18-82% della larghezza e nella fascia inferiore 42% del box. Componente = componenti connesse di pixel localmente scuri, scegliendo quella piu vicina al bordo inferiore. Temporale = mediana spaziale dei candidati sui cinque campioni a +/-200 ms. Il filtro outlier elimina campioni oltre max(0.025 normalizzato; 2.5 MAD). Tutti i campioni usano l'affine CameraX per restare nel sistema nativo Y. Il filtro non e ground truth e puo spostare il contatto quando cambia posa.")
            appendLine()
            appendLine("Le immagini per evento sono in `foot-comparison-ppm/`; ogni fotogramma mostra quattro pannelli: gradiente locale, componente, mediana temporale e mediana filtrata. I marker sono proposte automatiche a bassa risoluzione, non annotazioni manuali.")
            appendLine()
            appendLine("Il confronto quantitativo misura la distanza dalla linea e la disponibilita del cue, non precisione/recall dei piedi: il replay non contiene annotazioni frame-level indipendenti. Nessuna variante e promossa automaticamente.")
        }
        File(out, "foot-reference-experiment.md").writeText(md)
    }

    private fun point(map:AffineCoordinateTransform,box:List<Double>,u:Double,s:Double,w:Int,h:Int):Pair<Double,Double> {
        val px=box[0]+(box[2]-box[0])*(.18+.64*u);val py=box[3]-(box[3]-box[1])*(.02+.42*s)
        return (map.scaleX*px+map.skewX*py+map.translateX) to (map.skewY*px+map.scaleY*py+map.translateY)
    }
    private fun sampleGrid(p:ByteArray,map:AffineCoordinateTransform,box:List<Double>,width:Int,height:Int):Array<IntArray> {
        val grid=Array(42){IntArray(64)}
        for(s in grid.indices)for(u in grid[s].indices){val (x,y)=point(map,box,u.toDouble()/(grid[s].size-1),s.toDouble()/(grid.size-1),width,height);grid[s][u]=y.toFloat().times(height).toInt().coerceIn(0,height-1)*width+x.toFloat().times(width).toInt().coerceIn(0,width-1)}
        return grid
    }
    private fun localEdge(p:ByteArray,map:AffineCoordinateTransform,box:List<Double>,w:Int,h:Int):Proposal? {
        val grid=sampleGrid(p,map,box,w,h);var bestS=-1;var score=0.0
        for(s in 1 until grid.size){var row=0.0;for(u in grid[s].indices)row+=abs((p[grid[s][u]].toInt() and 255)-(p[grid[s-1][u]].toInt() and 255));row/=grid[s].size
            if(row>score){score=row;bestS=s}}
        if(bestS<0||score<5)return null
        val (x,y)=point(map,box,.5,bestS.toDouble()/(grid.size-1),w,h)
        return Proposal(x,y,score,0,.5,bestS.toDouble()/(grid.size-1))
    }
    private fun darkComponents(p:ByteArray,map:AffineCoordinateTransform,box:List<Double>,w:Int,h:Int):Proposal? {
        val grid=sampleGrid(p,map,box,w,h);val rw=grid[0].size;val rh=grid.size;val mask=BooleanArray(rw*rh)
        for(s in 0 until rh){val vals=grid[s].map { p[it].toInt() and 255 }.sorted();val base=vals[vals.size/2];for(u in 0 until rw)mask[s*rw+u]=(p[grid[s][u]].toInt() and 255)<base-18}
        val seen=BooleanArray(mask.size);val queue=IntArray(mask.size);var best:Proposal?=null;var count=0
        for(i in mask.indices)if(mask[i]&&!seen[i]){var head=0;var tail=0;queue[tail++]=i;seen[i]=true;var su=0;var ss=0;var n=0
            while(head<tail){val at=queue[head++];val u=at%rw;val s=at/rw;su+=u;ss+=s;n++;val ns=intArrayOf(if(u>0)at-1 else -1,if(u+1<rw)at+1 else -1,if(s>0)at-rw else -1,if(s+1<rh)at+rw else -1);ns.forEach { q->if(q>=0&&mask[q]&&!seen[q]){seen[q]=true;queue[tail++]=q} }}
            if(n in 4..100){count++;val u=su.toDouble()/n/(rw-1);val s=ss.toDouble()/n/(rh-1);val (x,y)=point(map,box,u,s,w,h);val c=Proposal(x,y,n.toDouble(),0,u,s);if(best==null||c.s<best!!.s)best=c}}
        return best?.copy(components=count)
    }
    private fun medianProposal(values:List<Proposal>):Proposal? {if(values.isEmpty())return null;val x=median(values.map{it.x})!!;val y=median(values.map{it.y})!!;return values.minBy { abs(it.x-x)+abs(it.y-y) }.copy(x=x,y=y,components=values.sumOf{it.components})}
    private fun writeComparison(dir:File,event:Int,gray:ByteArray,w:Int,h:Int,map:AffineCoordinateTransform,line:FinishLine,proposals:List<Proposal?>) {
        val outW=w*2;val outH=h*2;val rgb=ByteArray(outW*outH*3)
        val titles=listOf("LOCAL_EDGE","CONNECTED_COMPONENT","TEMPORAL_MEDIAN","OUTLIER_FILTER")
        for(panel in 0..3){val ox=(panel%2)*w;val oy=(panel/2)*h
            for(y in 0 until h)for(x in 0 until w){val v=gray[y*w+x];val i=((oy+y)*outW+ox+x)*3;rgb[i]=v;rgb[i+1]=v;rgb[i+2]=v}
            val c=when(panel){0->intArrayOf(255,60,60);1->intArrayOf(50,255,90);2->intArrayOf(255,230,30);else->intArrayOf(30,220,255)}
            fun mapped(p:NormalizedPoint)=NormalizedPoint(map.scaleX*p.x+map.skewX*p.y+map.translateX,map.skewY*p.x+map.scaleY*p.y+map.translateY)
            val a=mapped(line.a);val b=mapped(line.b);drawLine(rgb,outW,outH,ox+(a.x*w).toInt(),oy+(a.y*h).toInt(),ox+(b.x*w).toInt(),oy+(b.y*h).toInt(),0,220,255)
            val p=proposals[panel];if(p!=null)drawDisc(rgb,outW,outH,ox+(p.x*w).toInt(),oy+(p.y*h).toInt(),5,c[0],c[1],c[2])
            drawLabel(rgb,outW,outH,ox+4,oy+12,titles[panel])
        }
        val name="event_${event.toString().padStart(2,'0')}.ppm";File(dir,name).outputStream().use { it.write("P6\n$outW $outH\n255\n".toByteArray());it.write(rgb) }
    }
    private fun drawLine(rgb:ByteArray,w:Int,h:Int,xA:Int,yA:Int,xB:Int,yB:Int,r:Int,g:Int,b:Int){var x=xA.coerceIn(0,w-1);var y=yA.coerceIn(0,h-1);val tx=xB.coerceIn(0,w-1);val ty=yB.coerceIn(0,h-1);val dx=abs(tx-x);val sx=if(x<tx)1 else -1;val dy=-abs(ty-y);val sy=if(y<ty)1 else -1;var err=dx+dy;while(true){pixel(rgb,w,h,x,y,r,g,b);if(x==tx&&y==ty)break;val e=2*err;if(e>=dy){err+=dy;x+=sx};if(e<=dx){err+=dx;y+=sy}}}
    private fun drawDisc(rgb:ByteArray,w:Int,h:Int,cx:Int,cy:Int,radius:Int,r:Int,g:Int,b:Int){for(y in -radius..radius)for(x in -radius..radius)if(x*x+y*y<=radius*radius){val px=cx+x;val py=cy+y;if(px in 0 until w&&py in 0 until h)pixel(rgb,w,h,px,py,r,g,b)}}
    private fun drawLabel(rgb:ByteArray,w:Int,h:Int,x:Int,y:Int,text:String){var at=x;for(ch in text){val pattern=when(ch){'A'->intArrayOf(14,17,17,31,17,17,17);'C'->intArrayOf(14,17,16,16,16,17,14);'D'->intArrayOf(30,17,17,17,17,17,30);'E'->intArrayOf(31,16,16,30,16,16,31);'F'->intArrayOf(31,16,16,30,16,16,16);'I'->intArrayOf(31,4,4,4,4,4,31);'L'->intArrayOf(16,16,16,16,16,16,31);'M'->intArrayOf(17,27,21,21,17,17,17);'N'->intArrayOf(17,25,21,19,17,17,17);'O'->intArrayOf(14,17,17,17,17,17,14);'P'->intArrayOf(30,17,17,30,16,16,16);'R'->intArrayOf(30,17,17,30,20,18,17);'T'->intArrayOf(31,4,4,4,4,4,4);'U'->intArrayOf(17,17,17,17,17,17,14);'_'->intArrayOf(0,0,0,0,0,0,31);else->intArrayOf(0,0,0,0,0,0,0)};for(row in pattern.indices)for(bit in 0..4)if(pattern[row] and (1 shl (4-bit))!=0)pixel(rgb,w,h,at+bit,y-6+row,255,255,255);at+=6}}
    private fun pixel(rgb:ByteArray,w:Int,h:Int,x:Int,y:Int,r:Int,g:Int,b:Int){if(x !in 0 until w||y !in 0 until h)return;val i=(y*w+x)*3;rgb[i]=r.toByte();rgb[i+1]=g.toByte();rgb[i+2]=b.toByte()}
    private fun signedDistance(map:AffineCoordinateTransform,line:FinishLine,x:Double,y:Double):Double {
        fun point(p:NormalizedPoint)=NormalizedPoint(map.scaleX*p.x+map.skewX*p.y+map.translateX,map.skewY*p.x+map.scaleY*p.y+map.translateY)
        val a=point(line.a);val b=point(line.b);val dx=b.x-a.x;val dy=b.y-a.y
        return (dx*(y-a.y)-dy*(x-a.x))/kotlin.math.sqrt((dx*dx+dy*dy).toDouble())
    }
    private fun median(values:List<Double>):Double? { if(values.isEmpty())return null;val s=values.sorted();return s[s.size/2] }
    private fun f(v:Double)=String.format(Locale.US,"%.5f",v)
}
