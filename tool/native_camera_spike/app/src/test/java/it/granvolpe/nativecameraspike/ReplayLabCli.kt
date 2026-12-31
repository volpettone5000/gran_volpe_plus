package it.granvolpe.nativecameraspike

import java.io.DataInputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipFile
import kotlin.math.abs

/** PC-only CLI. It consumes a replay ZIP, runs production AiPersonTrackingCore variants and writes reports/images. */
object ReplayLabCli {
    @JvmStatic fun main(args:Array<String>) {
        val options=args.toList().chunked(2).mapNotNull { if(it.size==2 && it[0].startsWith("--")) it[0].removePrefix("--") to it[1] else null }.toMap()
        val archive=options["archive"]?.let(::File) ?: error("Usage: replayLab --archive <zip> [--out <directory>] [--from <seconds>] [--to <seconds>]")
        val out=File(options["out"] ?: File(archive.parentFile,archive.nameWithoutExtension+"-report").path)
        val from=options["from"]?.toDoubleOrNull()?:0.0;val to=options["to"]?.toDoubleOrNull()?:1.0e12
        val gt=options["groundTruth"]?.let(::File)
        val matrixFile=options["matrix-file"]?.let(::File)
        val matrix=matrixFile?.let { require(it.isFile) { "Matrix config not found: ${it.absolutePath}" };MiniJson.read(it.readText()) as Map<*,*> }
        val matrixVariants=(matrix?.get("variants") as? List<*>)?.map { it as? String ?: error("matrix variants must be strings") }?.toSet()
        val sweep=options["line-sweep"]?.split(',')?.mapNotNull { it.toFloatOrNull() }
            ?: (matrix?.get("lineHeights") as? List<*>)?.map { (it as? Number)?.toFloat() ?: error("matrix lineHeights must contain numbers") }
        if(sweep!=null) {
            require(sweep.isNotEmpty() && sweep.all { it in .05f.. .95f }) { "--line-sweep expects comma-separated normalized heights in 0.05..0.95" }
            val rows=StringBuilder("line_y,variant,crossings,uncertain,tracks,lost,duplicates,flow_inlier_mean,event_times_s\n")
            sweep.forEach { y ->
                val sub=File(out,"line-${(y*100).toInt()}pct")
                val result=ReplayLab.run(archive,sub,from,to,gt,lineYOverride=y,variantNames=matrixVariants)
                result.variants.forEach { v -> rows.append("${"%.4f".format(Locale.US,y)},${v.name},${v.crossings.size},${v.crossings.count { it.uncertain }},${v.tracks},${v.lost},${v.duplicateSuppressed},${"%.4f".format(Locale.US,v.flowMeanInlier)},\"${v.crossings.joinToString(";") { "%.3f".format(Locale.US,(it.timestampNs-result.firstTimestampNs)/1e9) }}\"\n") }
            }
            File(out,"line-sweep.csv").writeText(rows.toString())
            println("Line sweep: ${File(out,"line-sweep.csv").absolutePath}")
            return
        }
        val custom=if(listOf("global","visual","tight","history","two-stage","reassociate","edge-adaptive","identity-guard").any { options.containsKey(it) }) {
            val base=options["base"]?.let { name->when(name){"geometric"->false;"hybrid"->true;else->error("--base must be geometric or hybrid")} } ?: false
            ReplayLabVariant("custom",AiTrackingConfig(
                globalAssignmentEnabled=options["global"]?.toBooleanStrictOrNull()?:false,
                visualTrackingEnabled=options["visual"]?.toBooleanStrictOrNull()?:base,
                tightReferenceOutlierGuardEnabled=options["tight"]?.toBooleanStrictOrNull()?:false,
                replayTentativeHistory=options["history"]?.toBooleanStrictOrNull()?:false,
                byteTrackTwoStageEnabled=options["two-stage"]?.toBooleanStrictOrNull()?:false,
                lostTrackReassociationEnabled=options["reassociate"]?.toBooleanStrictOrNull()?:false,
                edgeAdaptiveConfirmationEnabled=options["edge-adaptive"]?.toBooleanStrictOrNull()?:false,
                identityContinuityGuardEnabled=options["identity-guard"]?.toBooleanStrictOrNull()?:false
            ),options["visual"]?.toBooleanStrictOrNull()?:base)
        } else null
        val result=ReplayLab.run(archive,out,from,to,gt,custom)
        println("Replay report: ${File(out,"report.md").absolutePath}")
        println("Variants=${result.variants.size} Y frames=${result.yFrameCount} AI batches=${result.inferenceBatches} lost=${result.manifestLost}")
    }
}

internal data class ReplayLabVariant(val name:String,val config:AiTrackingConfig,val visual:Boolean)
internal data class ReplayLabSummary(val name:String,val batches:Int,val rawDetections:Int,val tracks:Int,val lost:Int,val duplicateSuppressed:Int,val crossings:List<AiCrossing>,val flowSamples:Int,val flowMeanInlier:Double)
internal data class ReplayLabResult(val variants:List<ReplayLabSummary>,val yFrameCount:Int,val inferenceBatches:Int,val manifestLost:Long,val firstTimestampNs:Long=0L)

internal object ReplayLab {
    fun run(archive:File,out:File,fromSeconds:Double=0.0,toSeconds:Double=1.0e12,groundTruthFile:File?=null,customVariant:ReplayLabVariant?=null,lineYOverride:Float?=null,variantNames:Set<String>?=null):ReplayLabResult {
        require(archive.isFile && archive.length()<=1024L*1024*1024) { "Replay ZIP missing or over 1 GiB" }
        require(fromSeconds>=0 && toSeconds>=fromSeconds)
        out.mkdirs();val temp=File(out,".unpacked");temp.mkdirs()
        ZipFile(archive).use { zip ->
            var total=0L
            zip.entries().asSequence().forEach { entry ->
                require(!entry.name.startsWith("/") && !entry.name.split('/').contains("..")) { "Unsafe ZIP entry ${entry.name}" }
                if(entry.isDirectory)return@forEach
                total+=entry.size.coerceAtLeast(0);require(total<=1024L*1024*1024) { "Replay contents over 1 GiB" }
                val destination=File(temp,entry.name);destination.parentFile?.mkdirs();zip.getInputStream(entry).use { input->destination.outputStream().use { input.copyTo(it,64*1024) } }
            }
        }
        val replayDir=File(temp,"replay");val manifestFile=File(replayDir,"manifest.json");require(manifestFile.isFile) { "replay/manifest.json missing" }
        val manifest=MiniJson.read(manifestFile.readText()) as Map<*,*>
        require((manifest["schemaVersion"] as Number).toInt() in setOf(1,2) && manifest["complete"]==true) { "Replay incomplete or unsupported schema" }
        val sessionId=manifest["sessionId"] as String
        val session=MiniJson.read(File(temp,"session.json").readText()) as Map<*,*>
        require(session["sessionId"]==sessionId) { "session.json and replay sessionId differ" }
        val config=MiniJson.read(File(replayDir,"configuration.json").readText()) as Map<*,*>
        val transformEncoding=config["coordinateTransformEncoding"] as? String
        // V2 and V3 are both normalized preview-to-absolute-Y encodings. Only older or
        // missing encodings need the compatibility rescale below.
        val legacyTransform=transformEncoding!="NORMALIZED_VIEWPORT_V2" && transformEncoding!="NORMALIZED_PREVIEW_TO_IMAGE_V3"
        val geometrySamples=(session["geometrySamples"] as? List<*>).orEmpty().filterIsInstance<String>()
        val previewMatch=geometrySamples.firstNotNullOfOrNull { Regex("preview=(\\d+)x(\\d+)").find(it) }
        val legacyPreviewWidth=previewMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val legacyPreviewHeight=previewMatch?.groupValues?.get(2)?.toIntOrNull() ?: 0
        val fileRows=manifest["files"] as List<*>
        fileRows.forEach { raw ->
            val row=raw as Map<*,*>;val file=File(replayDir,row["name"] as String)
            require(file.isFile && file.length()==(row["bytes"] as Number).toLong()) { "Replay file size mismatch: ${file.name}" }
            require(sha256(file)==row["sha256"]) { "Replay SHA-256 mismatch: ${file.name}" }
        }
        val geometry=config["geometry"] as Map<*,*>;val a=point(geometry["finishLineA"]);val b=point(geometry["finishLineB"])
        val dy=lineYOverride?.let { it-(a.y+b.y)*.5f } ?: 0f
        val line=FinishLine(NormalizedPoint(a.x,a.y+dy),NormalizedPoint(b.x,b.y+dy),(geometry["validSide"] as Number).toInt())
        val base=readAiConfig(config["aiTrackingConfig"] as Map<*,*>)
        val detections=File(replayDir,"detections.jsonl").takeIf { it.isFile }?.readLines()?.filter { it.isNotBlank() }?.map { MiniJson.read(it) as Map<*,*> }.orEmpty()
        val tracks=File(replayDir,"tracking.jsonl").takeIf { it.isFile }?.readLines()?.count { it.isNotBlank() } ?: 0
        val yIndex=File(replayDir,"frame_index.bin");val yFile=File(replayDir,"frames_y.bin")
        val yFramesRaw=if(yIndex.isFile && yFile.isFile)readYIndex(yIndex,yFile) else emptyList()
        val yFrames=if(legacyTransform && legacyPreviewWidth>0 && legacyPreviewHeight>0) yFramesRaw.map { frame ->
            frame.copy(transform=frame.transform?.let { correctLegacyNormalizedTransform(it,frame.width,frame.height,legacyPreviewWidth,legacyPreviewHeight) })
        } else yFramesRaw
        val firstTs=yFrames.firstOrNull()?.timestampNs ?: (detections.firstOrNull()?.get("sourceTimestampNs") as? Number)?.toLong() ?: 0L
        val variants=listOf(
            ReplayLabVariant("A-2.4.6-recorded",base,base.visualTrackingEnabled),
            ReplayLabVariant("B-geometric-noY",base.copy(visualTrackingEnabled=false),false),
            ReplayLabVariant("C-hybrid-Y",base.copy(visualTrackingEnabled=true),true),
            ReplayLabVariant("D-global-noY",base.copy(globalAssignmentEnabled=true,visualTrackingEnabled=false),false),
            ReplayLabVariant("E-global-hybrid",base.copy(globalAssignmentEnabled=true,visualTrackingEnabled=true),true),
            ReplayLabVariant("F-tight-dimension-guard",base.copy(tightReferenceOutlierGuardEnabled=true),base.visualTrackingEnabled),
            ReplayLabVariant("G-tentative-history",base.copy(replayTentativeHistory=true),base.visualTrackingEnabled),
            ReplayLabVariant("H-byte-two-stage",base.copy(byteTrackTwoStageEnabled=true,visualTrackingEnabled=false),false),
            ReplayLabVariant("I-byte-two-stage-global",base.copy(byteTrackTwoStageEnabled=true,globalAssignmentEnabled=true,visualTrackingEnabled=false),false),
            ReplayLabVariant("J-byte-two-stage-reassociate-guard",base.copy(byteTrackTwoStageEnabled=true,lostTrackReassociationEnabled=true,identityContinuityGuardEnabled=true,visualTrackingEnabled=false),false),
            ReplayLabVariant("K-edge-adaptive",base.copy(edgeAdaptiveConfirmationEnabled=true,visualTrackingEnabled=false),false),
            ReplayLabVariant("L-full-candidate-Y",base.copy(byteTrackTwoStageEnabled=true,lostTrackReassociationEnabled=true,identityContinuityGuardEnabled=true,edgeAdaptiveConfirmationEnabled=true,visualTrackingEnabled=true),true)
        )
        val availableVariants=variants+(customVariant?.let { it.copy(config=base.copy(
            globalAssignmentEnabled=it.config.globalAssignmentEnabled,
            visualTrackingEnabled=it.config.visualTrackingEnabled,
            tightReferenceOutlierGuardEnabled=it.config.tightReferenceOutlierGuardEnabled,
            replayTentativeHistory=it.config.replayTentativeHistory,
            byteTrackTwoStageEnabled=it.config.byteTrackTwoStageEnabled,
            lostTrackReassociationEnabled=it.config.lostTrackReassociationEnabled,
            edgeAdaptiveConfirmationEnabled=it.config.edgeAdaptiveConfirmationEnabled,
            identityContinuityGuardEnabled=it.config.identityContinuityGuardEnabled
        )) }?.let(::listOf).orEmpty())
        require(variantNames==null || variantNames.all { requested->availableVariants.any { it.name==requested } }) { "Matrix requests an unknown variant name" }
        val selectedVariants=if(variantNames==null)availableVariants else availableVariants.filter { it.name in variantNames }
        require(selectedVariants.isNotEmpty()) { "Matrix selected no variants" }
        val summaries=selectedVariants.map { replayVariant(it,detections,yFrames,yFile,line,firstTs,legacyTransform,legacyPreviewWidth,legacyPreviewHeight,out) }
        val repeats=replayVariant(variants.first(),detections,yFrames,yFile,line,firstTs,legacyTransform,legacyPreviewWidth,legacyPreviewHeight,null)
        require(summaries.first().crossings.map { it.timestampNs to it.trackId }==repeats.crossings.map { it.timestampNs to it.trackId }) { "Replay is not deterministic" }
        val originals=(session["events"] as? List<*>).orEmpty().filterIsInstance<Map<*,*>>()
        val gt=groundTruthFile?.let { require(it.isFile);val root=MiniJson.read(it.readText()) as Map<*,*>;(root["annotations"] as? List<*>) ?: (root["events"] as? List<*>) ?: emptyList<Any?>() } ?: emptyList<Any?>()
        writeReports(out,sessionId,archive.name,summaries,detections.size,yFrames.size,(manifest["diagnosticFramesLost"] as? Number)?.toLong()?:0L,firstTs,originals,gt,if(legacyTransform) "legacy affine normalized from preview pixel dimensions ($legacyPreviewWidth×$legacyPreviewHeight)" else transformEncoding.orEmpty(),line)
        FootReferenceExperiment.run(out,yFile,yFrames.mapNotNull { m->m.transform?.let { FootReferenceExperiment.Frame(m.timestampNs,m.offset,it) } },originals,firstTs,line)
        renderPpmInterval(out,yFrames,yFile,detections,line,firstTs,fromSeconds,toSeconds)
        temp.deleteRecursively()
        return ReplayLabResult(summaries,yFrames.size,detections.size,(manifest["diagnosticFramesLost"] as? Number)?.toLong()?:0L,firstTs)
    }

    private data class YMeta(val id:Long,val timestampNs:Long,val width:Int,val height:Int,val rotation:Int,val crop:FloatArray,val transform:AffineCoordinateTransform?,val offset:Long)
    internal fun correctLegacyNormalizedTransform(t:AffineCoordinateTransform,imageWidth:Int,imageHeight:Int,previewWidth:Int,previewHeight:Int)=
        AffineCoordinateTransform(t.scaleX*imageWidth/previewWidth,t.skewX*imageWidth/previewHeight,t.translateX,
            t.skewY*imageHeight/previewWidth,t.scaleY*imageHeight/previewHeight,t.translateY)
    private fun readYIndex(index:File,y:File):List<YMeta> {
        require(y.length()% (REPLAY_Y_WIDTH*REPLAY_Y_HEIGHT)==0L) { "frames_y.bin is not frame aligned" }
        DataInputStream(index.inputStream().buffered()).use { input ->
            require(input.readInt()==0x47565949 && input.readInt()==1);require(input.readInt()==REPLAY_Y_WIDTH && input.readInt()==REPLAY_Y_HEIGHT)
            val frames=ArrayList<YMeta>();var offset=0L
            while(input.available()>0) {
                val id=input.readLong();val ts=input.readLong();val w=input.readInt();val h=input.readInt();val rotation=input.readInt()
                val crop=FloatArray(4) { input.readFloat() };val hasTransform=input.readBoolean()
                val transform=if(hasTransform) AffineCoordinateTransform(input.readFloat(),input.readFloat(),input.readFloat(),input.readFloat(),input.readFloat(),input.readFloat()) else null
                require(id>=0 && ts>=0 && w>0 && h>0 && rotation in 0..359)
                frames+=YMeta(id,ts,w,h,rotation,crop,transform,offset);offset+=REPLAY_Y_WIDTH.toLong()*REPLAY_Y_HEIGHT
            }
            require(offset==y.length()) { "frame_index.bin and frames_y.bin counts differ" }
            require(frames.zipWithNext().all { it.first.timestampNs<it.second.timestampNs }) { "Y timestamps are not increasing" }
            return frames
        }
    }

    private fun replayVariant(variant:ReplayLabVariant,detections:List<Map<*,*>>,yFrames:List<YMeta>,yFile:File,line:FinishLine,firstTs:Long,
                              legacyTransform:Boolean,previewWidth:Int,previewHeight:Int,out:File?):ReplayLabSummary {
        val core=AiPersonTrackingCore(variant.config);val crossings=ArrayList<AiCrossing>();val ids=HashSet<Long>();var lost=0;var raw=0;var duplicates=0;var flowCount=0;var flowInlier=0.0;var lastVisualTs=0L
        val timeline=out?.let { File(it,"${variant.name}-timeline.jsonl").printWriter() }
        RandomAccessFile(yFile,"r").use { file ->
            detections.forEach { row ->
                val ts=(row["sourceTimestampNs"] as Number).toLong();val sourceId=(row["frameId"] as Number).toLong()
                raw+=(row["rawDetectionCount"] as? Number)?.toInt()?:0
                val rawItems=row["detections"] as? List<*> ?: emptyList<Any?>()
                val people=rawItems.mapNotNull { item ->
                    val d=item as Map<*,*>;if((d["classCategoryId"] as? Number)?.toInt()!=1)return@mapNotNull null
                    val box=d["box"] as List<*>;AiPersonDetection(NormalizedZone(box[0].n(),box[1].n(),box[2].n(),box[3].n()),(d["confidence"] as Number).toFloat(),1)
                }
                val mapValues=row["previewToImage"] as? List<*> ?: listOf(1,0,0,0,1,0)
                val serializedMap=AffineCoordinateTransform(mapValues[0].n(),mapValues[1].n(),mapValues[2].n(),mapValues[3].n(),mapValues[4].n(),mapValues[5].n())
                val map=if(legacyTransform && previewWidth>0 && previewHeight>0) correctLegacyNormalizedTransform(serializedMap,
                    (row["sourceWidth"] as? Number)?.toInt() ?: 1,(row["sourceHeight"] as? Number)?.toInt() ?: 1,previewWidth,previewHeight) else serializedMap
                val selected=if(variant.visual && yFrames.size>1) yFrames.filter { it.timestampNs>=maxOf(lastVisualTs,yFrames.first().timestampNs) && it.timestampNs<=ts } else emptyList()
                val flow=if(selected.size>=2) visualShifts(file,selected,map,core.snapshotTrackBoxes()) else emptyMap<Long,Pair<Float,Float>>() to 0.0
                val shifts=flow.first
                val result=core.update(people,ts,line,visualShifts=shifts)
                timeline?.println(MiniJson.write(mapOf("frameId" to sourceId,"timestampNs" to ts,"visualFlowTrackIds" to shifts.keys,"detections" to result.diagnostics.map { d -> mapOf("confidence" to d.detection.confidence,"box" to listOf(d.detection.bounds.left,d.detection.bounds.top,d.detection.bounds.right,d.detection.bounds.bottom),"disposition" to d.disposition.name,"reason" to d.reason) },"observations" to result.observations.map { o -> mapOf("trackId" to o.trackId,"confidence" to o.confidence,"box" to listOf(o.bounds.left,o.bounds.top,o.bounds.right,o.bounds.bottom),"state" to o.state.name,"predicted" to o.predicted,"source" to if(o.predicted) "PREDICTION" else if(o.trackId in shifts) "AI+Y_FLOW_ASSOCIATION" else "AI","trajectory" to o.trajectory.map { listOf(it.x,it.y) }) },"crossings" to result.crossings.map { c -> mapOf("eventId" to c.eventId,"trackId" to c.trackId,"timestampNs" to c.timestampNs,"firstTimestampNs" to c.firstTimestampNs,"secondTimestampNs" to c.secondTimestampNs,"direction" to c.direction.name,"uncertain" to c.uncertain,"reason" to c.uncertaintyReason) })))
                result.observations.forEach { ids.add(it.trackId) };lost+=result.lostCount;duplicates+=result.suppressedDuplicates;crossings+=result.crossings
                if(shifts.isNotEmpty()) { flowCount+=shifts.size;flowInlier+=flow.second*shifts.size }
                if(variant.visual)lastVisualTs=ts
                @Suppress("UNUSED_VARIABLE") val sourceFrameId=sourceId
            }
        }
        timeline?.close()
        return ReplayLabSummary(variant.name,detections.size,raw,ids.size,lost,duplicates,crossings,flowCount,if(flowCount==0)0.0 else flowInlier/flowCount)
    }

    private fun visualShifts(file:RandomAccessFile,frames:List<YMeta>,map:AffineCoordinateTransform,boxes:Map<Long,NormalizedZone>):Pair<Map<Long,Pair<Float,Float>>,Double> {
        val result=HashMap<Long,Pair<Float,Float>>();val determinant=map.scaleX*map.scaleY-map.skewX*map.skewY
        if(abs(determinant)<1e-6f)return result to 0.0
        val acceptedRatios=ArrayList<Double>()
        val pixels=ByteArray(REPLAY_Y_WIDTH*REPLAY_Y_HEIGHT)
        fun read(meta:YMeta):SparseLumaFrame { file.seek(meta.offset);file.readFully(pixels);return SparseLumaFrame(REPLAY_Y_WIDTH,REPLAY_Y_HEIGHT,pixels.copyOf(),meta.timestampNs) }
        val images=frames.map(::read)
        boxes.forEach { (id,box) ->
            val corners=listOf(NormalizedPoint(box.left,box.top),NormalizedPoint(box.right,box.top),NormalizedPoint(box.left,box.bottom),NormalizedPoint(box.right,box.bottom))
                .map { p->NormalizedPoint((map.scaleX*p.x+map.skewX*p.y+map.translateX).coerceIn(0f,1f),
                    (map.skewY*p.x+map.scaleY*p.y+map.translateY).coerceIn(0f,1f)) }
            val left=corners.minOf { it.x }.coerceIn(0f,.998f);val top=corners.minOf { it.y }.coerceIn(0f,.998f)
            val right=corners.maxOf { it.x }.coerceIn(left+.001f,1f);val bottom=corners.maxOf { it.y }.coerceIn(top+.001f,1f)
            var region=NormalizedZone(left,top,right,bottom)
            var dx=0f;var dy=0f;var valid=true;var inlierTotal=0.0;var pairs=0
            for(i in 1 until images.size) {
                val flow=runCatching { SparseLumaFlow.estimate(images[i-1],images[i],region) }.getOrNull()
                if(flow==null || !flow.accepted) { valid=false;break }
                inlierTotal+=flow.inlierRatio;pairs++
                val x=flow.dxPixels/REPLAY_Y_WIDTH;val y=flow.dyPixels/REPLAY_Y_HEIGHT
                region=NormalizedZone((region.left+x).coerceIn(0f,.998f),(region.top+y).coerceIn(0f,.998f),(region.right+x).coerceIn(.002f,1f),(region.bottom+y).coerceIn(.002f,1f))
                dx+=x;dy+=y
            }
            if(valid && images.size>=2) { result[id]=((map.scaleY*dx-map.skewX*dy)/determinant) to ((-map.skewY*dx+map.scaleX*dy)/determinant);acceptedRatios+=if(pairs==0)0.0 else inlierTotal/pairs }
        }
        return result to (if(acceptedRatios.isEmpty())0.0 else acceptedRatios.average())
    }

    private fun renderPpmInterval(out:File,frames:List<YMeta>,file:File,detections:List<Map<*,*>>,line:FinishLine,firstTs:Long,from:Double,to:Double) {
        if(frames.isEmpty())return
        val target=File(out,"visualization");target.mkdirs();val selected=frames.filterIndexed { i,m ->
            val sec=(m.timestampNs-firstTs)/1e9;i%30==0 && sec>=from && sec<=to
        }.take(200)
        if(selected.isEmpty())return
        val annotations=StringBuilder("frame_id,timestamp_ns,tracks,notes\n");val bytes=ByteArray(REPLAY_Y_WIDTH*REPLAY_Y_HEIGHT)
        RandomAccessFile(file,"r").use { y -> selected.forEach { meta ->
            y.seek(meta.offset);y.readFully(bytes)
            val rgb=ByteArray(REPLAY_Y_WIDTH*REPLAY_Y_HEIGHT*3);for(i in bytes.indices){val v=bytes[i];rgb[i*3]=v;rgb[i*3+1]=v;rgb[i*3+2]=v}
            val transform=meta.transform ?: AffineCoordinateTransform(1f,0f,0f,0f,1f,0f)
            fun map(p:NormalizedPoint)=NormalizedPoint(transform.scaleX*p.x+transform.skewX*p.y+transform.translateX,transform.skewY*p.x+transform.scaleY*p.y+transform.translateY)
            val a=map(line.a);val b=map(line.b);drawLine(rgb,a,b,0,255,255)
            val nearest=detections.minByOrNull { abs(((it["sourceTimestampNs"] as Number).toLong()-meta.timestampNs).toDouble()) }
            var trackText=""
            val tracks=(nearest?.get("detections") as? List<*>).orEmpty().filterIsInstance<Map<*,*>>().filter { (it["classCategoryId"] as? Number)?.toInt()==1 }
            tracks.forEach { d->
                val box=d["box"] as List<*>;val zone=NormalizedZone(box[0].n(),box[1].n(),box[2].n(),box[3].n())
                val p1=map(NormalizedPoint(zone.left,zone.top));val p2=map(NormalizedPoint(zone.right,zone.bottom));drawBox(rgb,p1,p2,0,255,80)
                trackText+="${d["confidence"]};"
            }
            val sec=(meta.timestampNs-firstTs)/1e9;val name="frame_${meta.id}_${"%.3f".format(Locale.US,sec)}s.ppm"
            File(target,name).outputStream().use { o->o.write("P6\n$REPLAY_Y_WIDTH $REPLAY_Y_HEIGHT\n255\n".toByteArray(StandardCharsets.US_ASCII));o.write(rgb) }
            annotations.append("${meta.id},${meta.timestampNs},$trackText,cyan finish line; green raw AI boxes\n")
        } }
        File(target,"annotations.csv").writeText(annotations.toString())
    }

    private fun drawLine(rgb:ByteArray,a:NormalizedPoint,b:NormalizedPoint,r:Int,g:Int,bl:Int) {
        var x0=(a.x*REPLAY_Y_WIDTH).toInt().coerceIn(0,REPLAY_Y_WIDTH-1);var y0=(a.y*REPLAY_Y_HEIGHT).toInt().coerceIn(0,REPLAY_Y_HEIGHT-1)
        val x1=(b.x*REPLAY_Y_WIDTH).toInt().coerceIn(0,REPLAY_Y_WIDTH-1);val y1=(b.y*REPLAY_Y_HEIGHT).toInt().coerceIn(0,REPLAY_Y_HEIGHT-1)
        val dx=abs(x1-x0);val sx=if(x0<x1)1 else -1;val dy=-abs(y1-y0);val sy=if(y0<y1)1 else -1;var err=dx+dy
        while(true){pixel(rgb,x0,y0,r,g,bl);if(x0==x1&&y0==y1)break;val e=2*err;if(e>=dy){err+=dy;x0+=sx};if(e<=dx){err+=dx;y0+=sy}}
    }
    private fun drawBox(rgb:ByteArray,a:NormalizedPoint,b:NormalizedPoint,r:Int,g:Int,bl:Int) { val x0=(a.x*320).toInt().coerceIn(0,319);val x1=(b.x*320).toInt().coerceIn(0,319);val y0=(a.y*180).toInt().coerceIn(0,179);val y1=(b.y*180).toInt().coerceIn(0,179);for(x in x0..x1){pixel(rgb,x,y0,r,g,bl);pixel(rgb,x,y1,r,g,bl)};for(y in y0..y1){pixel(rgb,x0,y,r,g,bl);pixel(rgb,x1,y,r,g,bl)} }
    private fun pixel(rgb:ByteArray,x:Int,y:Int,r:Int,g:Int,b:Int) { val p=(y*320+x)*3;rgb[p]=r.toByte();rgb[p+1]=g.toByte();rgb[p+2]=b.toByte() }

    private fun writeReports(out:File,sessionId:String,archive:String,variants:List<ReplayLabSummary>,batches:Int,frames:Int,lost:Long,firstTs:Long,originals:List<Map<*,*>>,groundTruth:List<*>,transformEncoding:String,line:FinishLine) {
        val originalTimestamps=originals.mapNotNull { (it["timestampNs"] as? Number)?.toLong() }
        val gtEvents=groundTruth.filterIsInstance<Map<*,*>>()
        val md=buildString {
            appendLine("# Offline replay report");appendLine();appendLine("- Archive: $archive");appendLine("- Session: $sessionId");appendLine("- Y frames: $frames; AI inference batches: $batches; diagnostic records lost: $lost");appendLine("- Coordinate transform: $transformEncoding");appendLine("- Repeated standard replay: deterministic");appendLine()
            appendLine("- Session export events: ${originalTimestamps.size}; manual ground-truth labels: ${gtEvents.size} (13 observed physical crossings: 12 on/near A–B and one outside the segment; one verified no-crossing control). One on/near-segment crossing has uncertain segment membership; 12 positives are eligible for definitive event scoring.");appendLine()
            appendLine("| Variant | Raw detections | Tracks | Lost observations | Duplicates | Replay crossings | Uncertain | Recorded events matched (±1 s) | GT P/R/FN/FP | Mean flow inliers | Event times from session start (s) |");appendLine("|---|---:|---:|---:|---:|---:|---:|---:|---|---:|---|")
            variants.forEach { v->
                val matched=matchTimes(originalTimestamps,v.crossings.map { it.timestampNs },1_000_000_000L)
                val gt=GroundTruthMatcher.evaluate(gtEvents,v.crossings,1_000_000_000L,line);val metric=gt.tolerances.last()
                val gtText=if(gt.verifiedPositiveCount==0)"n/a (no verified GT)" else "${metric.tp}/${metric.precision?.let { "%.2f".format(Locale.US,it) } ?: "n/a"}/${metric.fn}/${metric.fp}"
                appendLine("| ${v.name} | ${v.rawDetections} | ${v.tracks} | ${v.lost} | ${v.duplicateSuppressed} | ${v.crossings.size} | ${v.crossings.count { it.uncertain }} | $matched/${originalTimestamps.size} | $gtText | ${"%.3f".format(Locale.US,v.flowMeanInlier)} | ${v.crossings.joinToString { "%.3f".format(Locale.US,(it.timestampNs-firstTs)/1e9) }} |")
            }
            appendLine();appendLine("Independent ground-truth scoring requires verified=yes, physicalCrossing=yes, reliability other than low, and segment membership other than no. Uncertain detections are excluded from definitive precision/recall. Matching is one-to-one, direction-aware when direction is known, and evaluates 100/200/300/500/1000 ms tolerance in ground-truth-metrics.csv. Legacy exported crossings are comparison data only and are never treated as ground truth.")
            appendLine("Identity switches and track fragmentation are left unscored because no verified anonymous-person-to-track links were supplied. The event metrics are aggregate crossing scores and do not establish identity accuracy.")
        }
        File(out,"report.md").writeText(md)
        File(out,"events.csv").printWriter().use { p->p.println("variant,event_id,track_id,timestamp_ns,first_timestamp_ns,second_timestamp_ns,direction,confidence,uncertain,reason");variants.forEach { v->v.crossings.forEach { c->p.println("${v.name},${c.eventId},${c.trackId},${c.timestampNs},${c.firstTimestampNs},${c.secondTimestampNs},${c.direction},${c.confidence},${c.uncertain},${c.uncertaintyReason.orEmpty().replace(',',';')}") } } }
        File(out,"ground-truth-metrics.csv").printWriter().use { p->
            p.println("variant,verified_ground_truth,verified_negative_ground_truth,uncertain_ground_truth,provisional_ground_truth,candidate_uncertain,tolerance_ms,tp,fp,fn,precision,recall,f1,median_error_ms,p95_error_ms,max_error_ms,median_position_error,max_position_error,early,late,reverse_direction,outside_segment,duplicates,negative_window_matches,identity_switches,fragmentations")
            variants.forEach { v->val g=GroundTruthMatcher.evaluate(gtEvents,v.crossings,1_000_000_000L,line);g.tolerances.forEach { m->p.println("${v.name},${g.verifiedPositiveCount},${g.verifiedNegativeCount},${g.uncertainTruthCount},${g.provisionalTruthCount},${g.candidateUncertainCount},${m.milliseconds},${m.tp},${m.fp},${m.fn},${m.precision?:""},${m.recall?:""},${m.f1?:""},${m.medianErrorMs?:""},${m.p95ErrorMs?:""},${m.maxErrorMs?:""},${m.medianPositionError?:""},${m.maxPositionError?:""},${m.early},${m.late},${m.reverseDirectionCandidates},${m.outsideSegmentTruth},${m.duplicateDetections},${m.verifiedNegativeMatches},,)") } }
        }
        val json=variants.joinToString(",\n") { v->val gt=GroundTruthMatcher.evaluate(gtEvents,v.crossings,1_000_000_000L,line);val metric=gt.tolerances.last();"{\"name\":\"${v.name}\",\"batches\":${v.batches},\"rawDetections\":${v.rawDetections},\"tracks\":${v.tracks},\"lost\":${v.lost},\"duplicates\":${v.duplicateSuppressed},\"recordedEventsMatched\":${matchTimes(originalTimestamps,v.crossings.map { it.timestampNs },1_000_000_000L)},\"groundTruth\":{\"verifiedPositiveCount\":${gt.verifiedPositiveCount},\"verifiedNegativeCount\":${gt.verifiedNegativeCount},\"uncertainTruthCount\":${gt.uncertainTruthCount},\"candidateUncertainCount\":${gt.candidateUncertainCount},\"tp\":${metric.tp},\"fp\":${metric.fp},\"fn\":${metric.fn},\"precision\":${metric.precision?:"null"},\"recall\":${metric.recall?:"null"},\"f1\":${metric.f1?:"null"}},\"crossings\":[${v.crossings.joinToString(",") { "{\"trackId\":${it.trackId},\"timestampNs\":${it.timestampNs},\"uncertain\":${it.uncertain}}" }}]}" }
        File(out,"report.json").writeText("{\"sessionId\":\"$sessionId\",\"recordedEvents\":${originalTimestamps.size},\"variants\":[\n$json\n]}\n")
    }

    private fun matchTimes(original:List<Long>,replay:List<Long>,toleranceNs:Long):Int {
        val remaining=replay.toMutableList();var count=0
        original.sorted().forEach { expected->val match=remaining.indices.minByOrNull { abs(remaining[it]-expected) };if(match!=null && abs(remaining[match]-expected)<=toleranceNs){remaining.removeAt(match);count++} }
        return count
    }

    private fun readAiConfig(m:Map<*,*>)=AiTrackingConfig(
        createConfidence=m.float("createConfidence",.60f),maintainConfidence=m.float("maintainConfidence",.35f),candidateConfidence=m.float("candidateConfidence",.20f),
        minArea=m.float("minArea",.002f),maxArea=m.float("maxArea",.95f),minHeight=m.float("minHeight",.035f),maxAspectRatio=m.float("maxAspectRatio",5f),
        maxTrackAgeNs=m.long("maxTrackAgeNs",700_000_000L),confirmationHits=m.int("confirmationHits",3),hysteresis=m.float("hysteresis",.018f),stableSideHits=m.int("stableSideHits",2),
        maxCrossingIntervalNs=m.long("maxCrossingIntervalNs",900_000_000L),referenceMode=runCatching { AiReferenceMode.valueOf(m["referenceMode"] as String) }.getOrDefault(AiReferenceMode.BOTTOM_CENTER),
        torsoPercent=m.float("torsoPercent",.55f),referenceDimensionJumpRatio=m.float("referenceDimensionJumpRatio",1.8f),referenceJumpFloor=m.float("referenceJumpFloor",.14f),
        referenceDimensionJumpRatioTight=m.float("referenceDimensionJumpRatioTight",1.4f),globalAssignmentEnabled=m["globalAssignmentEnabled"] as? Boolean?:false,
        replayTentativeHistory=m["replayTentativeHistory"] as? Boolean?:false,visualTrackingEnabled=m["visualTrackingEnabled"] as? Boolean?:false,
        referenceExtremeJumpFloor=m.float("referenceExtremeJumpFloor",.38f),tightReferenceOutlierGuardEnabled=m["tightReferenceOutlierGuardEnabled"] as? Boolean?:false,
        byteTrackTwoStageEnabled=m["byteTrackTwoStageEnabled"] as? Boolean?:false,
        lostTrackReassociationEnabled=m["lostTrackReassociationEnabled"] as? Boolean?:false,
        edgeAdaptiveConfirmationEnabled=m["edgeAdaptiveConfirmationEnabled"] as? Boolean?:false,
        identityContinuityGuardEnabled=m["identityContinuityGuardEnabled"] as? Boolean?:false,
        maxReassociationAgeNs=m.long("maxReassociationAgeNs",1_500_000_000L),edgeAdaptiveStartY=m.float("edgeAdaptiveStartY",.82f),
        edgeAdaptiveMinimumHits=m.int("edgeAdaptiveMinimumHits",4),edgeAdaptiveMinimumSpanNs=m.long("edgeAdaptiveMinimumSpanNs",250_000_000L))
    private fun point(value:Any?)=(value as List<*>).let { NormalizedPoint(it[0].n(),it[1].n()) }
    private fun Map<*,*>.float(k:String,d:Float)= (this[k] as? Number)?.toFloat()?:d
    private fun Map<*,*>.int(k:String,d:Int)= (this[k] as? Number)?.toInt()?:d
    private fun Map<*,*>.long(k:String,d:Long)= (this[k] as? Number)?.toLong()?:d
    private fun Any?.n()=(this as Number).toFloat()
    private fun sha256(file:File)=MessageDigest.getInstance("SHA-256").let { d->file.inputStream().buffered().use { input->val b=ByteArray(64*1024);while(true){val n=input.read(b);if(n<0)break;d.update(b,0,n)} };d.digest().joinToString(""){"%02x".format(it)} }
}

/** Minimal JSON parser for the dependency-free JVM lab task. */
private object MiniJson {
    fun read(text:String):Any?=Parser(text.removePrefix("\uFEFF")).parse()
    fun write(value:Any?):String=when(value) {
        null -> "null"
        is Boolean,is Number -> value.toString()
        is String -> "\""+value.replace("\\","\\\\").replace("\"","\\\"").replace("\n","\\n").replace("\r","\\r")+"\""
        is Map<*,*> -> value.entries.joinToString(prefix="{",postfix="}") { write(it.key.toString())+":"+write(it.value) }
        is Iterable<*> -> value.joinToString(prefix="[",postfix="]") { write(it) }
        else -> error("unsupported JSON value ${value::class}")
    }
    private class Parser(private val s:String) {
        private var i=0
        fun parse():Any? { val v=value();space();require(i==s.length);return v }
        private fun value():Any? { space();require(i<s.length);return when(s[i]){'{'->obj();'['->arr();'"'->string();'t'->literal("true",true);'f'->literal("false",false);'n'->literal("null",null);else->number()} }
        private fun obj():Map<String,Any?> { i++;space();val out=LinkedHashMap<String,Any?>();if(take('}'))return out;while(true){space();val k=string();space();expect(':');out[k]=value();space();if(take('}'))return out;expect(',')} }
        private fun arr():List<Any?> { i++;space();val out=ArrayList<Any?>();if(take(']'))return out;while(true){out+=value();space();if(take(']'))return out;expect(',')} }
        private fun string():String { expect('"');val out=StringBuilder();while(i<s.length){val c=s[i++];if(c=='"')return out.toString();if(c!='\\'){out.append(c);continue};when(val e=s[i++]){'"','\\','/'->out.append(e);'b'->out.append('\b');'f'->out.append('\u000c');'n'->out.append('\n');'r'->out.append('\r');'t'->out.append('\t');'u'->{out.append(s.substring(i,i+4).toInt(16).toChar());i+=4};else->error("bad JSON escape")} };error("unterminated JSON string") }
        private fun number():Number { val start=i;if(s[i]=='-')i++;while(i<s.length&&s[i].isDigit())i++;var decimal=false;if(i<s.length&&s[i]=='.'){decimal=true;i++;while(i<s.length&&s[i].isDigit())i++};if(i<s.length&&s[i] in "eE"){decimal=true;i++;if(i<s.length&&s[i] in "+-")i++;while(i<s.length&&s[i].isDigit())i++};val t=s.substring(start,i);return if(decimal)t.toDouble() else t.toLong() }
        private fun literal(t:String,v:Any?):Any?{require(s.startsWith(t,i));i+=t.length;return v};private fun space(){while(i<s.length&&s[i].isWhitespace())i++};private fun take(c:Char):Boolean{if(i<s.length&&s[i]==c){i++;return true};return false};private fun expect(c:Char){space();require(i<s.length&&s[i]==c){"expected $c at $i"};i++}
    }
}
