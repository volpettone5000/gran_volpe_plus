package it.granvolpe.nativecameraspike

import org.junit.Assert.*
import org.junit.Test

class Mission151AuditTest {
    private fun gt(id:String="a",at:Long=1_000_000_000L,physical:Boolean=true,segment:String="yes",direction:String="TOP_TO_BOTTOM")=
        Mission151Audit.Truth(id,at-20_000_000L,at+20_000_000L,physical,segment,direction)
    private fun ev(id:String="e",at:Long=1_000_000_000L,confirmed:Boolean=true,valid:Boolean?=true,inside:Boolean?=true)=
        Mission151Audit.Event(id,at,confirmed,valid,inside)

    @Test fun correctlyIgnoredReturnDoesNotCreateFinishDirectionFn() {
        val s=Mission151Audit.score(listOf(gt(direction="BOTTOM_TO_TOP")),emptyList(),100_000_000L,Mission151Audit.Mode.VALID_FINISH_DIRECTION)
        assertEquals(0,s.tp);assertEquals(0,s.fp);assertEquals(0,s.fn)
    }
    @Test fun erroneouslyConfirmedReturnIsFinishDirectionFp() {
        val s=Mission151Audit.score(listOf(gt(direction="BOTTOM_TO_TOP")),listOf(ev(valid=false)),100_000_000L,Mission151Audit.Mode.VALID_FINISH_DIRECTION)
        assertEquals(0,s.tp);assertEquals(1,s.fp);assertEquals(0,s.fn)
    }
    @Test fun approachWithoutCrossingIsNotPositiveAndCandidateIsFp() {
        val s=Mission151Audit.score(listOf(gt(physical=false)),listOf(ev()),100_000_000L,Mission151Audit.Mode.VALID_FINISH_DIRECTION)
        assertEquals(0,s.tp);assertEquals(1,s.fp);assertEquals(0,s.fn)
    }
    @Test fun outsideSegmentCrossingCountsOnlyInPhysicalMode() {
        val t=gt(segment="no");val e=ev(inside=false)
        assertEquals(1,Mission151Audit.score(listOf(t),emptyList(),100_000_000L,Mission151Audit.Mode.ALL_PHYSICAL_CROSSINGS).fn)
        val s=Mission151Audit.score(listOf(t),listOf(e),100_000_000L,Mission151Audit.Mode.VALID_FINISH_DIRECTION)
        assertEquals(0,s.fn);assertEquals(1,s.fp)
    }
    @Test fun unknownSegmentIsExcludedFromPrimaryDenominator() {
        assertFalse(Mission151Audit.eligible(gt(segment="unknown"),Mission151Audit.Mode.VALID_FINISH_DIRECTION))
        assertTrue(Mission151Audit.eligible(gt(segment="unknown"),Mission151Audit.Mode.ALL_PHYSICAL_CROSSINGS))
    }
    @Test fun diagonalValidCrossingDoesNotDependOnImageDirectionEnum() {
        val s=Mission151Audit.score(listOf(gt()),listOf(ev(valid=true)),100_000_000L,Mission151Audit.Mode.VALID_FINISH_DIRECTION)
        assertEquals(1,s.tp)
    }
    @Test fun diagonalReverseCrossingIsNotMatchedAsValidFinish() {
        val s=Mission151Audit.score(listOf(gt()),listOf(ev(valid=false)),100_000_000L,Mission151Audit.Mode.VALID_FINISH_DIRECTION)
        assertEquals(0,s.tp);assertEquals(1,s.fp);assertEquals(1,s.fn)
    }
    @Test fun maximumCardinalityThenMinimumTemporalError() {
        val truths=listOf(Mission151Audit.Truth("a",0,100,true,"yes","TOP_TO_BOTTOM"),Mission151Audit.Truth("b",90,200,true,"yes","TOP_TO_BOTTOM"))
        val events=listOf(ev("near-a",50,true),ev("near-b",95,true))
        val s=Mission151Audit.score(truths,events,100,Mission151Audit.Mode.VALID_FINISH_DIRECTION)
        assertEquals(2,s.tp);assertEquals(0,s.intervalErrorNs)
    }
    @Test fun twoCloseArrivalsRemainOneToOne() {
        val s=Mission151Audit.score(listOf(gt("a",1_000_000_000),gt("b",1_080_000_000)),listOf(ev("1",1_000_000_000),ev("2",1_080_000_000)),20_000_000,Mission151Audit.Mode.VALID_FINISH_DIRECTION)
        assertEquals(2,s.tp);assertEquals(0,s.fp);assertEquals(0,s.fn)
    }
    @Test fun uncertainCandidateCanBeRecoveredByReviewButNotAutomaticPolicy() {
        val t=listOf(gt());val e=listOf(ev(confirmed=false))
        assertEquals(0,Mission151Audit.score(t,e,100_000_000,Mission151Audit.Mode.VALID_FINISH_DIRECTION,"AUTOMATIC_CONFIRMED").tp)
        assertEquals(1,Mission151Audit.score(t,e,100_000_000,Mission151Audit.Mode.VALID_FINISH_DIRECTION,"REVIEW_ASSISTED").tp)
    }
    @Test fun uncertainCandidateAtNegativeControlRemainsFalsePositive() {
        val s=Mission151Audit.score(listOf(gt(physical=false)),listOf(ev(confirmed=false)),100_000_000,Mission151Audit.Mode.VALID_FINISH_DIRECTION,"ALL_CANDIDATES")
        assertEquals(1,s.fp);assertEquals(0,s.tp)
    }
    @Test fun eventOrderDoesNotChangeScore() {
        val t=listOf(gt("a",1_000_000_000),gt("b",1_100_000_000));val e=listOf(ev("a",1_010_000_000),ev("b",1_090_000_000))
        val a=Mission151Audit.score(t,e,200_000_000,Mission151Audit.Mode.VALID_FINISH_DIRECTION)
        val b=Mission151Audit.score(t,e.reversed(),200_000_000,Mission151Audit.Mode.VALID_FINISH_DIRECTION)
        assertEquals(a,b)
    }
    @Test fun toleranceSweepKeepsExistingExactMatches() {
        val t=listOf(gt(at=1_000_000_000));val e=listOf(ev(at=1_030_000_000))
        val scores=listOf(100,200,300,500,1000).map { Mission151Audit.score(t,e,it*1_000_000L,Mission151Audit.Mode.VALID_FINISH_DIRECTION) }
        assertTrue(scores.all { it.tp==1 });assertTrue(scores.zipWithNext().all { it.first.tp<=it.second.tp })
    }
    @Test fun schedulerHandlesVariableLatenciesWithoutConcurrentSubmissions() {
        val frames=(0..12).map { it*33_333_333L };val lat=listOf(50,90,120,40,100,75,180,60,95,55,80,110,45).map { it*1_000_000L }
        val result=Mission151Audit.simulate(frames,lat,66_666_667L,"SINGLE_FLIGHT_LATEST")
        result.accepted.zipWithNext().forEachIndexed { index,(a,b)->assertTrue("overlapping inference at $index",b>=a+lat[frames.indexOf(a)]) }
    }
}
