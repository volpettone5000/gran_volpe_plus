package it.granvolpe.nativecameraspike

/** Offline mission scorer. It intentionally does not alter the live detector or tracker. */
internal object Mission151Audit {
    enum class Mode { ALL_PHYSICAL_CROSSINGS, VALID_FINISH_DIRECTION }
    data class Truth(val id:String,val lo:Long,val hi:Long,val physical:Boolean,val segment:String,val direction:String)
    data class Event(val id:String,val at:Long,val confirmed:Boolean=true,val validSideTransition:Boolean?=null,val segmentHit:Boolean?=null)
    data class Score(val tp:Int,val fp:Int,val fn:Int,val intervalErrorNs:Long,val midpointErrorNs:Long)

    fun eligible(t:Truth,m:Mode)=t.physical && (m==Mode.ALL_PHYSICAL_CROSSINGS || (t.segment=="yes" && t.direction=="TOP_TO_BOTTOM"))
    fun score(truths:List<Truth>,events:List<Event>,toleranceNs:Long,mode:Mode,policy:String="ALL_CANDIDATES"):Score {
        val ts=truths.filter { eligible(it,mode) }.sortedBy { it.id }
        val es=events.filter { policy!="AUTOMATIC_CONFIRMED" || it.confirmed }.sortedWith(compareBy<Event>{it.at}.thenBy{it.id})
        data class State(val count:Int,val interval:Long,val midpoint:Long,val pairs:List<Pair<Int,Int>>)
        var states=mapOf(0 to State(0,0,0,emptyList()))
        es.forEachIndexed { ei,e ->
            val next=states.toMutableMap()
            states.forEach { (mask,s) -> ts.forEachIndexed { ti,t ->
                if(mask and (1 shl ti)!=0) return@forEachIndexed
                if(mode==Mode.VALID_FINISH_DIRECTION && e.validSideTransition==false) return@forEachIndexed
                if(e.segmentHit==false) return@forEachIndexed
                val interval=when { e.at<t.lo->t.lo-e.at;e.at>t.hi->e.at-t.hi;else->0L }
                if(interval>toleranceNs) return@forEachIndexed
                val nm=mask or (1 shl ti);val candidate=State(s.count+1,s.interval+interval,s.midpoint+kotlin.math.abs(e.at-(t.lo+t.hi)/2),s.pairs+ (ei to ti))
                val old=next[nm]
                if(old==null || candidate.interval<old.interval || candidate.interval==old.interval && candidate.midpoint<old.midpoint) next[nm]=candidate
            } }
            states=next
        }
        val best=states.values.minWith(compareBy<State>{-it.count}.thenBy{it.interval}.thenBy{it.midpoint}.thenBy{it.pairs.toString()})
        return Score(best.count,es.size-best.count,ts.size-best.count,best.interval,best.midpoint)
    }
    data class SchedulerResult(val accepted:List<Long>,val completionGaps:List<Long>)
    fun simulate(frameTimes:List<Long>,latencies:List<Long>,rateInterval:Long,mode:String):SchedulerResult {
        require(frameTimes.size==latencies.size)
        var lastGate=Long.MIN_VALUE/2;var lastAccepted=Long.MIN_VALUE/2;var busyUntil=Long.MIN_VALUE
        val accepted=mutableListOf<Long>()
        frameTimes.indices.forEach { i -> val t=frameTimes[i]
            when(mode) {
                "CURRENT_RATE_THEN_BUSY" -> { if(t-lastGate<rateInterval)return@forEach;lastGate=t;if(t<busyUntil)return@forEach }
                "ACCEPTED_SUBMISSION_LIMITER" -> if(t-lastAccepted<rateInterval || t<busyUntil)return@forEach
                "SINGLE_FLIGHT_LATEST" -> if(t<busyUntil)return@forEach
                "ADAPTIVE_LATENCY" -> if(t-lastAccepted<maxOf(rateInterval,latencies.take(accepted.size).takeLast(8).average().toLong()) || t<busyUntil)return@forEach
                else -> error("unknown scheduler")
            }
            accepted+=t;lastAccepted=t;busyUntil=t+latencies[i]
        }
        return SchedulerResult(accepted,accepted.zipWithNext().map { (a,b)->b-a })
    }
}
