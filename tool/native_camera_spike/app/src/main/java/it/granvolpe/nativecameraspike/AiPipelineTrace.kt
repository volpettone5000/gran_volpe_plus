package it.granvolpe.nativecameraspike

import java.io.File
import java.util.LinkedHashMap

/** Monotonic timestamps only. sensorTimestampNs is retained as a separate, uninterpreted camera clock. */
data class AiPipelineTrace(
    val sessionId:String, val frameId:Long, val sensorTimestampNs:Long,
    val analyzerEntryNs:Long=0, val rateGateNs:Long=0, val busyGateNs:Long=0,
    val copyStartNs:Long=0, val copyEndNs:Long=0, val proxyCloseNs:Long=0,
    val submissionNs:Long=0, val workerEntryNs:Long=0,
    val rgbStartNs:Long=0, val rgbEndNs:Long=0,
    val modelStartNs:Long=0, val modelEndNs:Long=0,
    val postStartNs:Long=0, val postEndNs:Long=0,
    val trackingStartNs:Long=0, val trackingEndNs:Long=0,
    val callbackStartNs:Long=0, val callbackEndNs:Long=0,
    val busyReleasedNs:Long=0, val nextAcceptedNs:Long=0, val overlayUpdatedNs:Long=0,
    val rateDecision:String="", val busyDecision:String="", val skipReason:String="",
    val replaced:Boolean=false, val modelMs:Double=0.0, val postMs:Double=0.0, val trackingMs:Double=0.0
) {
    fun cycleNs():Long=if(workerEntryNs>0 && busyReleasedNs>=workerEntryNs) busyReleasedNs-workerEntryNs else 0
    fun attributedNs():Long=listOf(modelMs,postMs,trackingMs).sumOf { (it*1e6).toLong() }
    fun unaccountedNs():Long=(cycleNs()-attributedNs()).coerceAtLeast(0)
}

data class TracePercentiles(val count:Int,val meanNs:Double,val medianNs:Long,val p95Ns:Long,val maxNs:Long)

/** Bounded in-memory recorder. Snapshot and file writes happen outside the analyzer. */
class AiPipelineTraceBuffer(private val capacity:Int=4096) {
    private val lock=Any(); private val records=LinkedHashMap<String,AiPipelineTrace>(capacity); private var evicted=0L;private var updateCostTotalNs=0L;private var updateCount=0L
    init { require(capacity in 64..65536) }
    private fun key(sessionId:String,frameId:Long)="$sessionId:$frameId"
    fun add(value:AiPipelineTrace) = synchronized(lock) { val k=key(value.sessionId,value.frameId);if(records.remove(k)!=null)evicted++;if(records.size==capacity){records.remove(records.keys.first());evicted++};records[k]=value }
    fun update(frameId:Long,sessionId:String,change:(AiPipelineTrace)->AiPipelineTrace) {
        val start=System.nanoTime()
        synchronized(lock) { val k=key(sessionId,frameId);records[k]?.let { records[k]=change(it) }
            updateCostTotalNs+=System.nanoTime()-start;updateCount++
        }
    }
    fun snapshot():List<AiPipelineTrace> = synchronized(lock){records.values.toList()}
    fun evictedCount():Long=synchronized(lock){evicted}
    fun meanUpdateCostNs():Double=synchronized(lock){if(updateCount==0L)0.0 else updateCostTotalNs.toDouble()/updateCount}
    fun writeTo(directory:File, prefix:String="ai_pipeline_trace") {
        require(directory.mkdirs() || directory.isDirectory)
        val copy=snapshot()
        File(directory,"$prefix.csv").bufferedWriter().use { out ->
            out.appendLine("sessionId,frameId,sensorTimestampNs,analyzerEntryNs,rateGateNs,busyGateNs,copyStartNs,copyEndNs,proxyCloseNs,submissionNs,workerEntryNs,rgbStartNs,rgbEndNs,modelStartNs,modelEndNs,postStartNs,postEndNs,trackingStartNs,trackingEndNs,callbackStartNs,callbackEndNs,overlayUpdatedNs,busyReleasedNs,nextAcceptedNs,rateDecision,busyDecision,skipReason,replaced,cycleNs,modelMs,postMs,trackingMs,unaccountedNs")
            copy.forEach { r -> out.appendLine(listOf(r.sessionId,r.frameId,r.sensorTimestampNs,r.analyzerEntryNs,r.rateGateNs,r.busyGateNs,r.copyStartNs,r.copyEndNs,r.proxyCloseNs,r.submissionNs,r.workerEntryNs,r.rgbStartNs,r.rgbEndNs,r.modelStartNs,r.modelEndNs,r.postStartNs,r.postEndNs,r.trackingStartNs,r.trackingEndNs,r.callbackStartNs,r.callbackEndNs,r.overlayUpdatedNs,r.busyReleasedNs,r.nextAcceptedNs,r.rateDecision,r.busyDecision,r.skipReason,r.replaced,r.cycleNs(),r.modelMs,r.postMs,r.trackingMs,r.unaccountedNs()).joinToString(",") { csv(it.toString()) }) }
        }
        File(directory,"$prefix.json").bufferedWriter().use { out ->
            val distributions=linkedMapOf(
                "cycle" to copy.map { it.cycleNs() }.filter { it>0 },
                "unaccounted" to copy.map { it.unaccountedNs() }.filter { it>0 },
                "executorWait" to copy.map { if(it.workerEntryNs>it.submissionNs)it.workerEntryNs-it.submissionNs else 0L }.filter { it>0 },
                "proxyHold" to copy.map { if(it.proxyCloseNs>it.analyzerEntryNs)it.proxyCloseNs-it.analyzerEntryNs else 0L }.filter { it>0 },
                "yuvCopy" to copy.map { if(it.copyEndNs>it.copyStartNs)it.copyEndNs-it.copyStartNs else 0L }.filter { it>0 },
                "model" to copy.map { (it.modelMs*1e6).toLong() }.filter { it>0 }
            )
            out.append("{\"schemaVersion\":1,\"clock\":\"elapsedRealtimeNanos\",\"sensorClockSubtracted\":false,\"capacity\":$capacity,\"evicted\":${evictedCount()},\"meanTraceUpdateCostNs\":${meanUpdateCostNs()},\"summary\":{")
            distributions.entries.forEachIndexed { i,(name,values) -> if(i>0)out.append(',');val q=summarizeTrace(values);out.append("\"$name\":{\"count\":${q.count},\"meanNs\":${q.meanNs},\"medianNs\":${q.medianNs},\"p95Ns\":${q.p95Ns},\"maxNs\":${q.maxNs}}") }
            out.append("},\"records\":[")
            copy.forEachIndexed { i,r -> if(i>0)out.append(',');out.append("{\"sessionId\":\"${json(r.sessionId)}\",\"frameId\":${r.frameId},\"sensorTimestampNs\":${r.sensorTimestampNs},\"analyzerEntryNs\":${r.analyzerEntryNs},\"rateGateNs\":${r.rateGateNs},\"busyGateNs\":${r.busyGateNs},\"copyStartNs\":${r.copyStartNs},\"copyEndNs\":${r.copyEndNs},\"proxyCloseNs\":${r.proxyCloseNs},\"submissionNs\":${r.submissionNs},\"workerEntryNs\":${r.workerEntryNs},\"rgbStartNs\":${r.rgbStartNs},\"rgbEndNs\":${r.rgbEndNs},\"modelStartNs\":${r.modelStartNs},\"modelEndNs\":${r.modelEndNs},\"postStartNs\":${r.postStartNs},\"postEndNs\":${r.postEndNs},\"trackingStartNs\":${r.trackingStartNs},\"trackingEndNs\":${r.trackingEndNs},\"callbackStartNs\":${r.callbackStartNs},\"callbackEndNs\":${r.callbackEndNs},\"overlayUpdatedNs\":${r.overlayUpdatedNs},\"busyReleasedNs\":${r.busyReleasedNs},\"nextAcceptedNs\":${r.nextAcceptedNs},\"rateDecision\":\"${json(r.rateDecision)}\",\"busyDecision\":\"${json(r.busyDecision)}\",\"skipReason\":\"${json(r.skipReason)}\",\"replaced\":${r.replaced},\"cycleNs\":${r.cycleNs()},\"modelMs\":${r.modelMs},\"postMs\":${r.postMs},\"trackingMs\":${r.trackingMs},\"unaccountedNs\":${r.unaccountedNs()}}") }
            out.append("]}")
        }
    }
    private fun csv(v:String)="\"${v.replace("\"","\"\"")}\""
    private fun json(v:String)=v.replace("\\","\\\\").replace("\"","\\\"").replace("\n","\\n")
}

fun summarizeTrace(values:List<Long>):TracePercentiles {
    if(values.isEmpty())return TracePercentiles(0,0.0,0,0,0)
    val sorted=values.sorted(); fun at(p:Double)=sorted[((sorted.size*p).toInt()).coerceIn(0,sorted.lastIndex)]
    return TracePercentiles(sorted.size,sorted.average(),at(.5),at(.95),sorted.last())
}
