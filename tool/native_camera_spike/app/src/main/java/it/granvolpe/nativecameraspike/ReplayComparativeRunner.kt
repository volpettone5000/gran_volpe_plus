package it.granvolpe.nativecameraspike

import android.content.Context
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileWriter
import java.util.Locale

/** Local, offline replay of one archived RGB stream with the production model and tracking cores. */
class ReplayComparativeRunner(private val context: Context) {
    data class Result(val directory: File, val frames: Int, val elapsedMs: Long)

    fun run(recording: File): Result {
        val started=android.os.SystemClock.elapsedRealtime()
        val cfg=JSONObject(File(recording,"configuration.json").readText())
        val geometry=cfg.getJSONObject("geometry")
        val aa=geometry.getJSONArray("finishLineA");val bb=geometry.getJSONArray("finishLineB")
        val line=FinishLine(NormalizedPoint(aa.getDouble(0).toFloat(),aa.getDouble(1).toFloat()),NormalizedPoint(bb.getDouble(0).toFloat(),bb.getDouble(1).toFloat()),geometry.optInt("validSide",1))
        val base=cfg.optJSONObject("aiTrackingConfig") ?: JSONObject()
        val baseTracking=AiTrackingConfig(
            createConfidence=base.optDouble("createConfidence",.60).toFloat(),maintainConfidence=base.optDouble("maintainConfidence",.35).toFloat(),candidateConfidence=base.optDouble("candidateConfidence",.20).toFloat(),
            minArea=base.optDouble("minArea",.002).toFloat(),maxArea=base.optDouble("maxArea",.95).toFloat(),minHeight=base.optDouble("minHeight",.035).toFloat(),maxAspectRatio=base.optDouble("maxAspectRatio",5.0).toFloat(),
            maxTrackAgeNs=base.optLong("maxTrackAgeNs",700_000_000L),confirmationHits=base.optInt("confirmationHits",3),hysteresis=base.optDouble("hysteresis",.018).toFloat(),stableSideHits=base.optInt("stableSideHits",2),
            maxCrossingIntervalNs=base.optLong("maxCrossingIntervalNs",900_000_000L),referenceMode=runCatching { AiReferenceMode.valueOf(base.optString("referenceMode","BOTTOM_CENTER")) }.getOrDefault(AiReferenceMode.BOTTOM_CENTER),
            torsoPercent=base.optDouble("torsoPercent",.55).toFloat(),referenceDimensionJumpRatio=base.optDouble("referenceDimensionJumpRatio",1.8).toFloat(),referenceJumpFloor=base.optDouble("referenceJumpFloor",.14).toFloat(),
            referenceDimensionJumpRatioTight=base.optDouble("referenceDimensionJumpRatioTight",1.4).toFloat(),globalAssignmentEnabled=base.optBoolean("globalAssignmentEnabled",false),replayTentativeHistory=base.optBoolean("replayTentativeHistory",false),
            visualTrackingEnabled=base.optBoolean("visualTrackingEnabled",false),referenceExtremeJumpFloor=base.optDouble("referenceExtremeJumpFloor",.38).toFloat(),tightReferenceOutlierGuardEnabled=base.optBoolean("tightReferenceOutlierGuardEnabled",false),
            lostTrackReassociationEnabled=base.optBoolean("lostTrackReassociationEnabled",false),edgeAdaptiveConfirmationEnabled=base.optBoolean("edgeAdaptiveConfirmationEnabled",false),identityContinuityGuardEnabled=base.optBoolean("identityContinuityGuardEnabled",false),
            maxReassociationAgeNs=base.optLong("maxReassociationAgeNs",1_500_000_000L),edgeAdaptiveStartY=base.optDouble("edgeAdaptiveStartY",.82).toFloat(),edgeAdaptiveMinimumHits=base.optInt("edgeAdaptiveMinimumHits",4),edgeAdaptiveMinimumSpanNs=base.optLong("edgeAdaptiveMinimumSpanNs",250_000_000L))
        val output=File(recording,"comparison").apply { mkdirs() }
        val summary=File(output,"summary.csv").bufferedWriter();summary.appendLine("model,tracker,mode,frames_available,frames_processed,detections,tracks_created,crossings,crossings_uncertain,elapsed_ms,latency_profile")
        val detections=File(output,"detections.csv").bufferedWriter();detections.appendLine("model,mode,frame_id,timestamp_ns,class_id,confidence,left,top,right,bottom,disposition,reason")
        val tracks=File(output,"tracks.csv").bufferedWriter();tracks.appendLine("model,tracker,mode,frame_id,timestamp_ns,track_id,state,confidence,left,top,right,bottom")
        val crossings=File(output,"crossings.csv").bufferedWriter();crossings.appendLine("model,tracker,mode,event_id,track_id,timestamp_ns,uncertain,reason")
        val scheduler=File(output,"scheduler.csv").bufferedWriter();scheduler.appendLine("model,mode,frame_id,timestamp_ns,selected,cycle_ns,profile")
        val integrity=File(output,"frame-integrity.csv").bufferedWriter();integrity.appendLine("index,frame_id,timestamp_ns,session_id,crc32,integrity")
        var frames=0
        try {
            for(model in AiDetectorModel.entries) {
                val latency=loadCycles(model)
                for(mode in listOf("same_frames","simulated_live")) {
                    val modeStarted=android.os.SystemClock.elapsedRealtime()
                    val selected=if(mode=="same_frames") null else selectLatestFrame(recording,latency)
                    val standard=AiPersonTrackingCore(baseTracking.copy(byteTrackTwoStageEnabled=false))
                    val hybrid=AiPersonTrackingCore(baseTracking.copy(byteTrackTwoStageEnabled=true))
                    val standardIds=HashSet<Long>();val hybridIds=HashSet<Long>()
                    var processed=0;var detCount=0;var trackCount=0;var crossingCount=0;var uncertain=0
                    val detector=AiPersonDetector(context,{}, {},{line},model)
                    try {
                        DataInputStream(FileInputStream(File(recording,"frames_color_i420.bin")).buffered()).use { input ->
                            ReplayColorFrameCodec.readHeader(input)
                            var idx=0;var lastTs=0L;var session=""
                            while(true) {
                                val frame=ReplayColorFrameCodec.readFrame(input) ?: break
                                require(frame.frameId>0 && frame.sensorTimestampNs>lastTs) { "Frame IDs/timestamps not strictly increasing at ${frame.frameId}" }
                                if(session.isEmpty())session=frame.sessionId else require(session==frame.sessionId) { "Mixed session IDs in color stream" }
                                integrity.appendLine("$idx,${frame.frameId},${frame.sensorTimestampNs},${frame.sessionId},${frame.crc32},verified")
                                if(mode=="simulated_live") {
                                    val cycle=selected!![frame.frameId]
                                    scheduler.appendLine("${model.name},$mode,${frame.frameId},${frame.sensorTimestampNs},${cycle!=null},${cycle ?: 0},16A-${model.name}-latest-frame-cycleNs")
                                }
                                if(mode=="same_frames" || frame.frameId in selected!!) {
                                    val result=detector.processReplayColor(frame);val raw=result.diagnostics.map { it.detection }
                                    if(mode=="same_frames") scheduler.appendLine("${model.name},$mode,${frame.frameId},${frame.sensorTimestampNs},true,${(result.inferenceMs*1_000_000.0).toLong()},measured_on_Redmi_16B")
                                    for(d in result.diagnostics) { val p=d.detection;detections.appendLine("${model.name},$mode,${frame.frameId},${frame.sensorTimestampNs},${p.classId},${p.confidence},${p.bounds.left},${p.bounds.top},${p.bounds.right},${p.bounds.bottom},${d.disposition},\"${d.reason.replace("\"","'")}\"") }
                                    val a=standard.update(raw,frame.sensorTimestampNs,line);val b=hybrid.update(raw,frame.sensorTimestampNs,line)
                                    for((name,t) in listOf("STANDARD" to a,"H" to b)) {
                                        val ids=if(name=="STANDARD") standardIds else hybridIds
                                        ids.addAll(t.observations.filter { !it.predicted }.map { it.trackId })
                                        crossingCount+=t.crossings.size;uncertain+=t.crossings.count { it.uncertain }
                                        for(p in t.observations) tracks.appendLine("${model.name},$name,$mode,${frame.frameId},${frame.sensorTimestampNs},${p.trackId},${p.state},${p.confidence},${p.bounds.left},${p.bounds.top},${p.bounds.right},${p.bounds.bottom}")
                                        for(c in t.crossings) crossings.appendLine("${model.name},$name,$mode,${c.eventId},${c.trackId},${c.timestampNs},${c.uncertain},${c.uncertaintyReason.orEmpty()}")
                                    }
                                    detCount+=raw.count { it.classId==AiPersonDetector.PERSON_COCO_CATEGORY_ID };processed++
                                }
                                lastTs=frame.sensorTimestampNs;idx++;frames=maxOf(frames,idx)
                            }
                        }
                    } finally { detector.close() }
                    trackCount=if(mode=="same_frames") maxOf(standardIds.size,hybridIds.size) else maxOf(standardIds.size,hybridIds.size)
                    val profile=if(model==AiDetectorModel.SSD_MOBILENET_V1)"16A-SSD-latest-frame-cycleNs" else "16A-EfficientDet-latest-frame-cycleNs"
                    val elapsed=android.os.SystemClock.elapsedRealtime()-modeStarted
                    for(tracker in listOf("STANDARD","H"))summary.appendLine("${model.name},$tracker,$mode,$frames,$processed,$detCount,$trackCount,$crossingCount,$uncertain,$elapsed,$profile")
                }
            }
        } finally { summary.close();detections.close();tracks.close();crossings.close();scheduler.close();integrity.close() }
        val report=File(output,"report.md");report.writeText("""# Replay comparativo 16B

Frame colore I420 versionato, CRC32 verificato, modelli e decoder della release. Modalità `same_frames` processa tutti i frame; `simulated_live` usa frame selection latest-frame con cicli misurati sul Redmi in 16A. La simulazione non è un benchmark fisico. Tracker STANDARD e H consumano gli stessi candidati per ciascun detector.

Frame validati: $frames. Output CSV: summary, detections, tracks, crossings, scheduler e frame-integrity.
""".trimIndent())
        File(output,"report.json").writeText(JSONObject().put("schemaVersion",1).put("sourceSessionId",cfg.optString("sessionId")).put("frames",frames).put("offline",true).put("latencySource","16A Redmi trace").toString(2))
        return Result(output,frames,android.os.SystemClock.elapsedRealtime()-started)
    }

    private fun loadCycles(model:AiDetectorModel):LongArray = runCatching {
        val name=if(model==AiDetectorModel.SSD_MOBILENET_V1)"latency_ssd_16a.json" else "latency_efficientdet_16a.json"
        val array=org.json.JSONArray(context.assets.open(name).bufferedReader().use { it.readText() })
        LongArray(array.length()) { array.getLong(it) }.filter { it>0 }.toLongArray()
    }.getOrElse { longArrayOf(if(model==AiDetectorModel.SSD_MOBILENET_V1)125_222_877L else 84_369_752L) }

    private fun selectLatestFrame(recording:File,cycles:LongArray):Map<Long,Long> {
        val result=LinkedHashMap<Long,Long>();var cycleIndex=0;var nextGate=Long.MIN_VALUE;var busyUntil=Long.MIN_VALUE;var pending:Pair<Long,Long>?=null
        fun cycle()=cycles[cycleIndex++%cycles.size]
        DataInputStream(FileInputStream(File(recording,"frames_color_i420.bin")).buffered()).use { input ->
            ReplayColorFrameCodec.readHeader(input)
            while(true) { val frame=ReplayColorFrameCodec.readFrame(input) ?: break;val t=frame.sensorTimestampNs
                if(nextGate==Long.MIN_VALUE)nextGate=t
                if(t<nextGate)continue
                nextGate=t+66_666_667L
                while(busyUntil<=t && pending!=null) { val p=pending!!;pending=null;val latency=cycle();result[p.first]=latency;val start=maxOf(busyUntil,p.second);busyUntil=start+latency }
                if(busyUntil<=t) { val latency=cycle();result[frame.frameId]=latency;busyUntil=t+latency }
                else pending=frame.frameId to t
            }
            while(pending!=null) { val p=pending!!;pending=null;val latency=cycle();result[p.first]=latency;busyUntil=maxOf(busyUntil,p.second)+latency }
        }
        return result
    }
}
