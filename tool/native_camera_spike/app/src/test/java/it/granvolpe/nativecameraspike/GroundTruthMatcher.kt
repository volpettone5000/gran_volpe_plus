package it.granvolpe.nativecameraspike

import kotlin.math.abs

/** Versioned, conservative one-to-one scoring for independently verified manual annotations. */
internal object GroundTruthMatcher {
    enum class DirectionMode { ALL_PHYSICAL_CROSSINGS, VALID_FINISH_DIRECTION }
    data class Tolerance(val milliseconds: Long, val tp: Int, val fp: Int, val fn: Int,
                         val precision: Double?, val recall: Double?, val f1: Double?,
                         val medianErrorMs: Double?, val p95ErrorMs: Double?, val maxErrorMs: Double?,
                         val medianPositionError:Double?, val maxPositionError:Double?,
                         val early: Int, val late: Int, val reverseDirectionCandidates: Int,
                         val outsideSegmentTruth: Int, val duplicateDetections: Int, val verifiedNegativeMatches:Int)
    data class Result(val verifiedPositiveCount: Int, val uncertainTruthCount: Int,
                      val verifiedNegativeCount:Int, val provisionalTruthCount: Int, val candidateUncertainCount: Int,
                      val identitySwitches: Int?, val fragmentations: Int?, val tolerances: List<Tolerance>)
    private data class Event(val row: Map<*,*>, val lo: Long, val hi: Long, val direction: String?, val person: String?,val position:Double?)
    private data class AssignmentState(val count:Int,val intervalError:Long,val positionError:Double,val pairs:List<Pair<Int,Int>>)

    fun evaluate(rows: List<Map<*,*>>, crossings: List<AiCrossing>, toleranceNs: Long,line:FinishLine?=null,
                 directionMode:DirectionMode=DirectionMode.VALID_FINISH_DIRECTION): Result {
        val parsed=rows.mapNotNull { r ->
            val lo=(r["timestampMinNs"] as? Number)?.toLong() ?: (r["startNs"] as? Number)?.toLong() ?: (r["timestampNs"] as? Number)?.toLong()
            val hi=(r["timestampMaxNs"] as? Number)?.toLong() ?: (r["endNs"] as? Number)?.toLong() ?: lo
            if(lo==null || hi==null) null else Event(r,minOf(lo,hi),maxOf(lo,hi),
                (r["direction"] as? String)?.takeUnless { it.equals("unknown",true) || it.equals("uncertain",true) },
                (r["personAnonymousId"] as? String)?.takeIf { it.isNotBlank() },(r["positionAlongAB"] as? Number)?.toDouble())
        }
        val verified=parsed.filter { e -> e.row["verified"]==true && e.row["physicalCrossing"]=="yes" && e.row["reliability"]!="low" &&
            (directionMode==DirectionMode.ALL_PHYSICAL_CROSSINGS || (e.row["segmentMembership"]=="yes" && e.direction=="TOP_TO_BOTTOM")) }
        // A verified crossing outside A–B is still a physical crossing, not a negative control.
        val negatives=parsed.filter { it.row["verified"]==true && it.row["physicalCrossing"]=="no" }
        val uncertain=parsed.count { it.row["physicalCrossing"]=="uncertain" || it.row["reliability"]=="low" }
        val provisional=parsed.count { it.row["verified"]!=true && it.row["physicalCrossing"]=="yes" }
        val definite=crossings.filterNot { it.uncertain }.sortedBy { it.timestampNs }
        val tolerances=listOf(100L,200L,300L,500L,1000L).map { ms -> score(verified,definite,parsed,negatives,ms*1_000_000L,line,directionMode) }
        @Suppress("UNUSED_VARIABLE") val legacyTolerance=toleranceNs
        return Result(verified.size,uncertain,negatives.size,provisional,crossings.count { it.uncertain },null,null,tolerances)
    }

    private fun score(gt:List<Event>, detections:List<AiCrossing>, allTruth:List<Event>, negatives:List<Event>, toleranceNs:Long,line:FinishLine?,mode:DirectionMode):Tolerance {
        val orderedGt=gt.sortedWith(compareBy<Event>{it.lo}.thenBy{it.hi}.thenBy{it.person.orEmpty()})
        val orderedDetections=detections.sortedWith(compareBy<AiCrossing>{it.timestampNs}.thenBy{it.trackId}.thenBy{it.eventId})
        val edges=orderedGt.mapIndexed { gi,g -> orderedDetections.indices.filter { di ->
            val c=orderedDetections[di]; val directionOk=line==null || crossingDirectionMatches(c,g.direction,line,mode)
            directionOk && c.timestampNs >= g.lo-toleranceNs && c.timestampNs <= g.hi+toleranceNs
        }.sortedWith(compareBy<Int> { intervalError(orderedDetections[it].timestampNs,orderedGt[gi]) }
            .thenBy { di->positionError(orderedDetections[di],orderedGt[gi],line)?:Double.POSITIVE_INFINITY }
            .thenBy { orderedDetections[it].timestampNs }.thenBy { it }) }
        require(orderedDetections.size<=60) { "Offline scorer supports up to 60 candidate events per replay" }
        var states=mapOf(0L to AssignmentState(0,0L,0.0,emptyList()))
        orderedGt.indices.forEach { gi ->
            val next=states.toMutableMap()
            states.forEach { (mask,state) -> edges[gi].forEach { di ->
                val bit=1L shl di;if(mask and bit!=0L)return@forEach
                val c=orderedDetections[di];val g=orderedGt[gi];val ie=intervalError(c.timestampNs,g)
                val candidate=AssignmentState(state.count+1,state.intervalError+ie,
                    state.positionError+(positionError(c,g,line)?:0.0),state.pairs+(di to gi))
                val key=mask or bit;val old=next[key]
                if(old==null || candidate.intervalError<old.intervalError || candidate.intervalError==old.intervalError &&
                    (candidate.positionError<old.positionError || candidate.positionError==old.positionError && candidate.pairs.toString()<old.pairs.toString())) next[key]=candidate
            } }
            states=next
        }
        val best=states.values.minWith(compareBy<AssignmentState>{-it.count}.thenBy{it.intervalError}.thenBy{it.positionError}.thenBy{it.pairs.toString()})
        val owner=IntArray(orderedDetections.size){-1};best.pairs.forEach { (di,gi)->owner[di]=gi }
        val tp=best.count
        val pairs=best.pairs.map { (di,gi)->val c=orderedDetections[di];val g=orderedGt[gi];Triple(c,g,when { c.timestampNs<g.lo->c.timestampNs-g.lo;c.timestampNs>g.hi->c.timestampNs-g.hi;else->0L }) }
        val errors=pairs.map { abs(it.third)/1e6 }.sorted();val fp=(detections.size-tp).coerceAtLeast(0);val fn=(gt.size-tp).coerceAtLeast(0)
        val positionErrors=pairs.mapNotNull { (c,g,_)->positionError(c,g,line) }.sorted()
        val precision=if(detections.isEmpty())null else tp.toDouble()/detections.size
        val recall=if(gt.isEmpty())null else tp.toDouble()/gt.size
        val f1=if(precision==null || recall==null || precision+recall==0.0)null else 2*precision*recall/(precision+recall)
        val matchedTruth=owner.filter { it>=0 }.toSet()
        val duplicate=owner.indices.count { di->owner[di]<0 && orderedGt.indices.any { gi->gi in matchedTruth &&
            crossingDirectionMatches(orderedDetections[di],orderedGt[gi].direction,line,mode) && orderedDetections[di].timestampNs in orderedGt[gi].lo-toleranceNs..orderedGt[gi].hi+toleranceNs } }
        val reverse=orderedDetections.indices.count { di->allTruth.any { g->g.direction!=null &&
            !crossingDirectionMatches(orderedDetections[di],g.direction,line,mode) && orderedDetections[di].timestampNs in g.lo-toleranceNs..g.hi+toleranceNs } }
        val outside=allTruth.count { it.row["segmentMembership"]=="no" && it.row["verified"]==true }
        val negativeMatches=orderedDetections.count { c->negatives.any { g->c.timestampNs in g.lo-toleranceNs..g.hi+toleranceNs } }
        return Tolerance((toleranceNs/1_000_000L),tp,fp,fn,precision,recall,f1,percentile(errors,.5),percentile(errors,.95),errors.lastOrNull(),percentile(positionErrors,.5),positionErrors.lastOrNull(),
            pairs.count { it.third<0 },pairs.count { it.third>0 },reverse,outside,duplicate,negativeMatches)
    }
    private fun intervalError(ts:Long,e:Event)=when { ts<e.lo -> e.lo-ts;ts>e.hi -> ts-e.hi;else -> 0L }
    private fun crossingDirectionMatches(c:AiCrossing,truthDirection:String?,line:FinishLine?,mode:DirectionMode):Boolean {
        if(line==null || truthDirection==null || truthDirection.equals("unknown",true) || truthDirection.equals("uncertain",true)) return true
        val before=c.distanceBefore*line.validSide;val after=c.distanceAfter*line.validSide
        return when(truthDirection) {
            "TOP_TO_BOTTOM" -> before<0f && after>0f
            "BOTTOM_TO_TOP" -> mode==DirectionMode.ALL_PHYSICAL_CROSSINGS && before>0f && after<0f
            else -> true // Image-axis enum is not a finish-line direction.
        }
    }
    private fun positionError(c:AiCrossing,g:Event,line:FinishLine?):Double? {
        val expected=g.position ?: return null;val l=line ?: return null
        val dx=(l.b.x-l.a.x).toDouble();val dy=(l.b.y-l.a.y).toDouble();val norm=dx*dx+dy*dy
        if(norm<=1e-12)return null
        val fraction=((c.crossingPoint.x.toDouble()-l.a.x)*dx+(c.crossingPoint.y.toDouble()-l.a.y)*dy)/norm
        return kotlin.math.abs(fraction-expected)
    }
    private fun percentile(sorted:List<Double>,p:Double):Double? { if(sorted.isEmpty())return null;return sorted[((sorted.size-1)*p).toInt()] }
}
