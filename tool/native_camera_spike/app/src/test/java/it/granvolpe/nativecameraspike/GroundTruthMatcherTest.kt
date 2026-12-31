package it.granvolpe.nativecameraspike

import org.junit.Assert.*
import org.junit.Test

class GroundTruthMatcherTest {
    private fun gt(id:String,at:Long,person:String="P1",direction:String="TOP_TO_BOTTOM",verified:Boolean=true,crossed:String="yes")=mapOf<String,Any?>(
        "annotationId" to id,"timestampMinNs" to at-10_000_000L,"timestampMaxNs" to at+10_000_000L,
        "personAnonymousId" to person,"direction" to direction,"verified" to verified,
        "physicalCrossing" to crossed,"segmentMembership" to "yes","reliability" to "high")
    private fun crossing(at:Long,dir:MotionDirection=MotionDirection.LEFT_TO_RIGHT,track:Long=1,uncertain:Boolean=false)=AiCrossing(
        0,track,dir,NormalizedPoint(.5f,.5f),at-1,at+1,at,0f,0f,.9f,uncertain,null)

    @Test fun oneDetectionCannotScoreTwoPeople() {
        val result=GroundTruthMatcher.evaluate(listOf(gt("a",1_000_000_000L),gt("b",1_030_000_000L,"P2")),listOf(crossing(1_015_000_000L)),1_000_000_000L)
        assertEquals(1,result.tolerances.last().tp);assertEquals(1,result.tolerances.last().fn);assertEquals(0,result.tolerances.last().fp)
    }
    @Test fun twoCloseArrivalsRemainDistinctAndMatchOneToOne() {
        val truths=listOf(gt("a",1_000_000_000L),gt("b",1_080_000_000L,"P2"))
        val result=GroundTruthMatcher.evaluate(truths,listOf(crossing(1_000_000_000L,track=1),crossing(1_080_000_000L,track=2)),100_000_000L)
        assertEquals(2,result.tolerances.first().tp);assertEquals(0,result.tolerances.first().fp);assertEquals(0,result.tolerances.first().fn)
    }
    @Test fun uncertainAndUnverifiedTruthAndCrossingsAreExcluded() {
        val truths=listOf(gt("ok",1_000_000_000L),gt("uncertain",2_000_000_000L,verified=true,crossed="uncertain"),gt("draft",3_000_000_000L,verified=false))
        val result=GroundTruthMatcher.evaluate(truths,listOf(crossing(1_000_000_000L),crossing(2_000_000_000L,uncertain=true)),100_000_000L)
        val m=result.tolerances.first();assertEquals(1,result.verifiedPositiveCount);assertEquals(1,result.uncertainTruthCount);assertEquals(1,result.provisionalTruthCount)
        assertEquals(1,result.candidateUncertainCount);assertEquals(1,m.tp);assertEquals(0,m.fp);assertEquals(0,m.fn)
    }
    @Test fun imageAxisDirectionDoesNotOverrideFinishCrossingMatch() {
        val result=GroundTruthMatcher.evaluate(listOf(gt("a",1_000_000_000L)),listOf(crossing(1_000_000_000L,MotionDirection.RIGHT_TO_LEFT)),100_000_000L)
        val m=result.tolerances.first();assertEquals(1,m.tp);assertEquals(0,m.fp);assertEquals(0,m.fn)
    }
    @Test fun validFinishModeExcludesReturnsWhilePhysicalModeKeepsThem() {
        val truths=listOf(gt("arrival",1_000_000_000L),gt("return",2_000_000_000L,direction="BOTTOM_TO_TOP"))
        val finish=GroundTruthMatcher.evaluate(truths,listOf(crossing(1_000_000_000L)),100_000_000L,directionMode=GroundTruthMatcher.DirectionMode.VALID_FINISH_DIRECTION)
        val all=GroundTruthMatcher.evaluate(truths,listOf(crossing(1_000_000_000L)),100_000_000L,directionMode=GroundTruthMatcher.DirectionMode.ALL_PHYSICAL_CROSSINGS)
        assertEquals(1,finish.verifiedPositiveCount);assertEquals(0,finish.tolerances.first().fn)
        assertEquals(2,all.verifiedPositiveCount);assertEquals(1,all.tolerances.first().fn)
    }
    @Test fun widerToleranceCannotWorsenOptimalTemporalAssignment() {
        val a=gt("a",1_000_000_000L).toMutableMap().also { it["timestampMinNs"]=1_000_000_000L;it["timestampMaxNs"]=1_000_000_000L }
        val b=gt("b",1_851_137_091L).toMutableMap().also { it["timestampMinNs"]=1_851_137_091L;it["timestampMaxNs"]=1_851_137_091L }
        val detections=listOf(crossing(1_000_000_000L),crossing(1_000_000_000L+851_137_091L,track=2))
        val result=GroundTruthMatcher.evaluate(listOf(a,b),detections,1_000_000_000L)
        assertEquals(2,result.tolerances[2].tp);assertEquals(2,result.tolerances.last().tp)
        assertTrue(result.tolerances.last().maxErrorMs!! <= result.tolerances[2].maxErrorMs!!)
    }
    @Test fun outsideSegmentCrossingIsNotANegativeControl() {
        val outside=gt("outside",1_000_000_000L).toMutableMap().also { it["segmentMembership"]="no" }
        val negative=gt("negative",2_000_000_000L,crossed="no")
        val result=GroundTruthMatcher.evaluate(listOf(outside,negative),listOf(crossing(1_000_000_000L)),100_000_000L)
        assertEquals(0,result.verifiedPositiveCount);assertEquals(1,result.verifiedNegativeCount)
        assertEquals(1,result.tolerances.first().outsideSegmentTruth);assertEquals(0,result.tolerances.first().verifiedNegativeMatches)
    }
    @Test fun exactIntervalHasZeroTemporalErrorAndTolerancesAreAllPresent() {
        val event=gt("a",1_000_000_000L).toMutableMap().also { it["timestampMinNs"]=1_000_000_000L;it["timestampMaxNs"]=1_100_000_000L }
        val result=GroundTruthMatcher.evaluate(listOf(event),listOf(crossing(1_070_000_000L)),100_000_000L)
        assertEquals(listOf(100L,200L,300L,500L,1000L),result.tolerances.map { it.milliseconds });assertEquals(0.0,result.tolerances.first().medianErrorMs!!,0.0)
    }
}
