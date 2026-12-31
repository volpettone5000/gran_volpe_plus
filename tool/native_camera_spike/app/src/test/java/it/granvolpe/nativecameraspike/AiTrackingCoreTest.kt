package it.granvolpe.nativecameraspike

import org.junit.Assert.*
import org.junit.Test

class AiTrackingCoreTest {
    private val horizontal=FinishLine(NormalizedPoint(.1f,.5f),NormalizedPoint(.9f,.5f),1)
    private fun det(x:Float=.45f,bottom:Float=.4f,confidence:Float=.9f,w:Float=.16f,h:Float=.34f,id:Int=1):AiPersonDetection =
        AiPersonDetection(NormalizedZone(x-w/2,bottom-h,x+w/2,bottom),confidence,id)
    private fun core(config:AiTrackingConfig=AiTrackingConfig(maxCrossingIntervalNs=2_000_000_000L))=AiPersonTrackingCore(config)
    private fun step(c:AiPersonTrackingCore,t:Long,bottom:Float,x:Float=.45f,confidence:Float=.9f,line:FinishLine=horizontal)=c.update(listOf(det(x,bottom,confidence)),t,line)
    private fun armAndCross(c:AiPersonTrackingCore,start:Long=1_000_000_000L):AiCrossing {
        step(c,start,.39f);step(c,start+100_000_000L,.40f)
        step(c,start+200_000_000L,.60f)
        return c.update(listOf(det(bottom=.62f)),start+300_000_000L,horizontal).crossings.single()
    }

    @Test fun byteTrackWeakDetectionContinuesConfirmedTrackButCannotCreateOne() {
        val c=core(AiTrackingConfig(byteTrackTwoStageEnabled=true,maxCrossingIntervalNs=2_000_000_000L))
        val first=c.update(listOf(det(.45f,.40f,.92f)),1_000_000_000L,horizontal)
        val id=first.observations.single().trackId
        val weak=c.update(listOf(det(.45f,.41f,.27f)),1_100_000_000L,horizontal)
        assertEquals(id,weak.observations.single().trackId)
        assertEquals(AiDetectionDisposition.WEAK_ASSOCIATED,weak.diagnostics.single().disposition)
        val isolated=core(AiTrackingConfig(byteTrackTwoStageEnabled=true)).update(listOf(det(.45f,.40f,.27f)),1_000_000_000L,horizontal)
        assertTrue(isolated.observations.isEmpty())
        assertEquals(AiDetectionDisposition.REJECTED_CONFIDENCE,isolated.diagnostics.single().disposition)
    }

    @Test fun lostConfirmedTrackCanBeReassociatedWithoutLosingItsLogicalId() {
        val c=core(AiTrackingConfig(lostTrackReassociationEnabled=true,maxTrackAgeNs=700_000_000L,maxReassociationAgeNs=1_500_000_000L))
        val first=c.update(listOf(det(.40f,.42f,.92f)),1_000_000_000L,horizontal)
        val id=first.observations.single().trackId
        c.update(emptyList(),1_750_000_000L,horizontal)
        val recovered=c.update(listOf(det(.405f,.425f,.74f)),1_850_000_000L,horizontal)
        assertEquals(id,recovered.observations.single().trackId)
        assertEquals(1,recovered.reassociatedCount)
        assertEquals(AiDetectionDisposition.REASSOCIATED,recovered.diagnostics.single().disposition)
    }

    @Test fun identityContinuityGuardRejectsAbruptOppositeVelocityAssignment() {
        val c=core(AiTrackingConfig(globalAssignmentEnabled=true,identityContinuityGuardEnabled=true,maxCrossingIntervalNs=2_000_000_000L))
        val first=c.update(listOf(det(.45f,.40f,.92f)),1_000_000_000L,horizontal).observations.single().trackId
        val second=c.update(listOf(det(.55f,.40f,.90f)),1_100_000_000L,horizontal).observations.single().trackId
        assertEquals(first,second)
        val reversal=c.update(listOf(det(.35f,.40f,.90f)),1_200_000_000L,horizontal)
        assertNotEquals("opposite-direction jump must not inherit the previous identity",first,reversal.observations.first { !it.predicted }.trackId)
    }

    @Test fun edgeAdaptiveConfirmationUsesObservedCrossingAndMarksItUncertain() {
        val edge=FinishLine(NormalizedPoint(.1f,.90f),NormalizedPoint(.9f,.90f),1)
        val c=core(AiTrackingConfig(edgeAdaptiveConfirmationEnabled=true,edgeAdaptiveStartY=.82f,edgeAdaptiveMinimumHits=4,
            edgeAdaptiveMinimumSpanNs=250_000_000L,maxCrossingIntervalNs=2_000_000_000L))
        step(c,1_000_000_000L,.82f,line=edge);step(c,1_100_000_000L,.84f,line=edge);step(c,1_200_000_000L,.86f,line=edge)
        val result=step(c,1_300_000_000L,.94f,line=edge)
        assertEquals(1,result.crossings.size)
        assertTrue(result.crossings.single().uncertain)
        assertTrue(result.crossings.single().uncertaintyReason!!.contains("edge_adaptive"))
    }

    @Test fun stationaryPersonCanBeConfirmedWithoutMotionDetector() {
        val c=core();repeat(4){step(c,1_000_000_000L+it*180_000_000L,.4f)}
        assertEquals(1,c.update(listOf(det(bottom=.4f)),1_800_000_000L,horizontal).confirmedCount)
    }
    @Test fun isolatedModerateFalsePositiveStaysTentative() {
        val f=core().update(listOf(det(bottom=.4f,confidence=.48f)),1_000_000_000L,horizontal)
        assertEquals(0,f.confirmedCount);assertTrue(f.observations.single().state==AiTrackState.TENTATIVE)
    }
    @Test fun persistentModerateDetectionPromotesAfterCoherentHits() {
        val c=core();repeat(3){c.update(listOf(det(bottom=.4f,confidence=.48f)),1_000_000_000L+it*100_000_000L,horizontal)}
        assertEquals(1,c.update(listOf(det(bottom=.4f,confidence=.48f)),1_300_000_000L,horizontal).confirmedCount)
    }
    @Test fun confirmationReplaysRealPreconfirmationEvidenceAndKeepsSourceCrossingTime() {
        val c=core(AiTrackingConfig(confirmationHits=3,maxCrossingIntervalNs=2_000_000_000L,replayTentativeHistory=true))
        step(c,1_000_000_000L,.39f,confidence=.48f);step(c,1_100_000_000L,.40f,confidence=.48f)
        assertTrue(step(c,1_200_000_000L,.61f,confidence=.48f).crossings.isEmpty())
        val crossing=step(c,1_300_000_000L,.62f,confidence=.48f).crossings.single()
        assertTrue(crossing.timestampNs in 1_100_000_000L..1_200_000_000L)
        assertEquals(1_300_000_000L,crossing.confirmedTimestampNs)
        assertTrue(crossing.uncertain)
    }
    @Test fun lateConfirmationCannotInventCrossingForPersonFirstSeenPastLine() {
        val c=core(AiTrackingConfig(confirmationHits=3))
        repeat(5) { assertTrue(step(c,1_000_000_000L+it*100_000_000L,.62f,confidence=.48f).crossings.isEmpty()) }
    }
    @Test fun isolatedWeakDetectionCannotCreateTrack() {
        val f=core().update(listOf(det(bottom=.4f,confidence=.25f)),1_000_000_000L,horizontal)
        assertTrue(f.observations.isEmpty());assertEquals(AiDetectionDisposition.REJECTED_CONFIDENCE,f.diagnostics.single().disposition)
    }
    @Test fun weakerNestedDuplicateIsSuppressedWithReason() {
        val c=core();val outer=det(bottom=.7f,confidence=.9f,w=.5f,h=.65f);val inner=det(x=.46f,bottom=.48f,confidence=.39f,w=.11f,h=.2f)
        val f=c.update(listOf(outer,inner),1_000_000_000L,horizontal)
        assertEquals(1,f.suppressedDuplicates);assertTrue(f.diagnostics.any { it.disposition==AiDetectionDisposition.DUPLICATE_SUPPRESSED })
    }
    @Test fun smallerModerateChildIsNotAutomaticallySuppressed() {
        val c=core();val adult=det(x=.45f,bottom=.8f,confidence=.9f,w=.5f,h=.8f);val child=det(x=.46f,bottom=.58f,confidence=.72f,w=.2f,h=.38f)
        assertEquals(2,c.update(listOf(adult,child),1_000_000_000L,horizontal).observations.size)
    }
    @Test fun twoSideBySidePeopleReceiveDifferentTracks() {
        val f=core().update(listOf(det(x=.28f),det(x=.72f)),1_000_000_000L,horizontal)
        assertEquals(2,f.observations.map { it.trackId }.distinct().size)
    }
    @Test fun shortOcclusionRetainsIdentity() {
        val c=core();val first=step(c,1_000_000_000L,.4f).observations.single().trackId
        c.update(emptyList(),1_400_000_000L,horizontal)
        val resumed=step(c,1_550_000_000L,.42f).observations.single().trackId
        assertEquals(first,resumed)
    }
    @Test fun longOcclusionExpiresIdentity() {
        val c=core();val first=step(c,1_000_000_000L,.4f).observations.single().trackId
        c.update(emptyList(),1_800_000_001L,horizontal)
        val resumed=step(c,1_800_000_002L,.4f).observations.single().trackId
        assertNotEquals(first,resumed)
    }
    @Test fun trackIdentityContinuesAcrossSmallBoxChanges() {
        val c=core();val a=step(c,1_000_000_000L,.4f).observations.single().trackId
        val b=c.update(listOf(det(x=.46f,bottom=.41f)),1_150_000_000L,horizontal).observations.single().trackId
        assertEquals(a,b)
    }
    @Test fun validTopToBottomCrossingUsesInterpolatedSensorTime() {
        val c=core();val event=armAndCross(c)
        assertEquals(MotionDirection.TOP_TO_BOTTOM,event.direction)
        assertTrue(kotlin.math.abs(event.timestampNs-1_150_000_000L)<1_000_000L)
        assertEquals(1_200_000_000L,event.secondTimestampNs)
    }
    @Test fun reverseCrossingDoesNotEmitArrival() {
        val c=core();step(c,1_000_000_000L,.61f);step(c,1_100_000_000L,.60f)
        val f=step(c,1_200_000_000L,.39f);assertTrue(f.crossings.isEmpty())
    }
    @Test fun lineValidSideControlsAcceptedWay() {
        val c=core();val reversed=horizontal.copy(validSide=-1);step(c,1_000_000_000L,.39f,line=reversed);step(c,1_100_000_000L,.4f,line=reversed)
        val f=step(c,1_200_000_000L,.6f,line=reversed);assertTrue(f.crossings.isEmpty())
    }
    @Test fun slantedLineCrossingUsesFiniteSegmentIntersection() {
        val line=FinishLine(NormalizedPoint(.2f,.65f),NormalizedPoint(.8f,.35f),1);val c=core()
        val x=.5f;val firstBottom=.40f;val secondBottom=.65f
        step(c,1_000_000_000L,firstBottom,x,line=line);step(c,1_100_000_000L,firstBottom+.01f,x,line=line)
        c.update(listOf(det(x=x,bottom=secondBottom)),1_200_000_000L,line)
        val f=c.update(listOf(det(x=x,bottom=secondBottom+.02f)),1_300_000_000L,line)
        assertEquals(1,f.crossings.size)
    }
    @Test fun crossingBeyondFiniteSegmentIsRejected() {
        val c=core();step(c,1_000_000_000L,.39f,x=.92f);step(c,1_100_000_000L,.4f,x=.92f)
        assertTrue(step(c,1_200_000_000L,.6f,x=.92f).crossings.isEmpty())
    }
    @Test fun parallelMovementDoesNotCross() {
        val vertical=FinishLine(NormalizedPoint(.5f,.1f),NormalizedPoint(.5f,.9f),1);val c=core()
        c.update(listOf(det(x=.25f,bottom=.4f)),1_000_000_000L,vertical);c.update(listOf(det(x=.35f,bottom=.4f)),1_100_000_000L,vertical)
        assertTrue(c.update(listOf(det(x=.45f,bottom=.4f)),1_200_000_000L,vertical).crossings.isEmpty())
    }
    @Test fun personAppearingDirectlyPastLineDoesNotCross() {
        val c=core();repeat(4){assertTrue(step(c,1_000_000_000L+it*100_000_000L,.65f).crossings.isEmpty())}
    }
    @Test fun approachingAndStoppingShortDoesNotCross() {
        val c=core();step(c,1_000_000_000L,.35f);step(c,1_100_000_000L,.4f)
        repeat(5){assertTrue(step(c,1_200_000_000L+it*100_000_000L,.48f).crossings.isEmpty())}
    }
    @Test fun standingNearLineDoesNotRepeatCrossings() {
        val c=core();step(c,1_000_000_000L,.39f);step(c,1_100_000_000L,.4f);step(c,1_200_000_000L,.51f)
        repeat(5){assertTrue(step(c,1_300_000_000L+it*100_000_000L,.51f).crossings.isEmpty())}
    }
    @Test fun sameTrackCanReturnAndCrossAgainAfterStableReturn() {
        val c=core();val first=armAndCross(c);val id=first.trackId
        step(c,1_400_000_000L,.61f);step(c,1_500_000_000L,.6f);step(c,1_600_000_000L,.39f);step(c,1_700_000_000L,.4f)
        step(c,1_800_000_000L,.61f)
        val second=step(c,1_900_000_000L,.62f).crossings.single()
        assertEquals(id,second.trackId)
    }
    @Test fun twoNearlySimultaneousArrivalsAreIndependent() {
        val c=core();c.update(listOf(det(x=.28f,bottom=.39f),det(x=.72f,bottom=.39f)),1_000_000_000L,horizontal)
        c.update(listOf(det(x=.28f,bottom=.4f),det(x=.72f,bottom=.4f)),1_100_000_000L,horizontal)
        c.update(listOf(det(x=.28f,bottom=.61f),det(x=.72f,bottom=.61f)),1_200_000_000L,horizontal)
        val f=c.update(listOf(det(x=.28f,bottom=.62f),det(x=.72f,bottom=.62f)),1_300_000_000L,horizontal)
        assertEquals(2,f.crossings.map { it.trackId }.distinct().size)
    }
    @Test fun closeIndependentTracksWithDistinctCrossingPointsAreNotMerged() {
        val c=core();val line=FinishLine(NormalizedPoint(.05f,.5f),NormalizedPoint(.95f,.5f),1)
        c.update(listOf(det(x=.48f,bottom=.39f,w=.12f),det(x=.55f,bottom=.39f,w=.12f)),1_000_000_000L,line)
        c.update(listOf(det(x=.48f,bottom=.40f,w=.12f),det(x=.55f,bottom=.40f,w=.12f)),1_100_000_000L,line)
        c.update(listOf(det(x=.48f,bottom=.61f,w=.12f),det(x=.55f,bottom=.61f,w=.12f)),1_200_000_000L,line)
        val events=c.update(listOf(det(x=.48f,bottom=.62f,w=.12f),det(x=.55f,bottom=.62f,w=.12f)),1_300_000_000L,line).crossings
        assertEquals(2,events.size);assertEquals(2,events.map { it.trackId }.distinct().size)
    }
    @Test fun predictionsAreNotEmittedAsObservationsOrCrossings() {
        val c=core();step(c,1_000_000_000L,.39f);step(c,1_100_000_000L,.4f)
        val lost=c.update(emptyList(),1_300_000_000L,horizontal)
        assertEquals(1,lost.observations.size);assertTrue(lost.observations.single().predicted);assertTrue(lost.crossings.isEmpty());assertEquals(1,lost.lostCount)
    }
    @Test fun excessiveSourceIntervalDoesNotClaimPreciseCrossing() {
        val c=core(AiTrackingConfig(maxCrossingIntervalNs=300_000_000L));step(c,1_000_000_000L,.39f);step(c,1_100_000_000L,.4f)
        assertTrue(step(c,1_600_000_000L,.61f).crossings.isEmpty())
    }
    @Test fun crossingCarriesOriginalSourceTimesAndDistances() {
        val e=armAndCross(core());assertTrue(e.firstTimestampNs>0);assertTrue(e.secondTimestampNs>e.firstTimestampNs)
        assertTrue(e.distanceBefore*e.distanceAfter<0f)
    }
    @Test fun referenceBottomCenterUsesBoxBottom() {
        val c=core(AiTrackingConfig(referenceMode=AiReferenceMode.BOTTOM_CENTER));val f=step(c,1_000_000_000L,.43f)
        assertEquals(.43f,f.observations.single().bounds.bottom)
    }
    @Test fun referenceLowerBodyUsesEightyFivePercentHeight() {
        val c=core(AiTrackingConfig(referenceMode=AiReferenceMode.LOWER_BODY));val f=step(c,1_000_000_000L,.43f)
        val b=f.observations.single().bounds;assertEquals(b.top+(b.bottom-b.top)*.85f,f.observations.single().trajectory.single().y,.0001f)
    }
    @Test fun abruptBoxScaleAndBottomJumpCannotCreateCrossingEvidence() {
        val c=core();step(c,1_000_000_000L,.39f);step(c,1_100_000_000L,.40f)
        val frame=c.update(listOf(det(bottom=.68f,h=.65f)),1_200_000_000L,horizontal)
        assertTrue(frame.crossings.isEmpty())
        assertEquals(AiDetectionDisposition.REFERENCE_OUTLIER_HELD,frame.diagnostics.single().disposition)
        assertEquals(.40f,frame.observations.single().stableReference!!.y,.0001f)
        assertTrue(frame.observations.single().referenceAnomaly!!.contains("box_height_jump_ratio"))
    }
    @Test fun largeReferenceJumpIsHeldEvenWhenHistoricalMedianDilutesScaleRatio() {
        val config=AiTrackingConfig(referenceMode=AiReferenceMode.TORSO_ESTIMATE,torsoPercent=.8f,maxCrossingIntervalNs=2_000_000_000L,tightReferenceOutlierGuardEnabled=true)
        val c=core(config);val stable=AiPersonDetection(NormalizedZone(.37f,0f,.53f,.5f),.9f,1)
        repeat(3){c.update(listOf(stable),1_000_000_000L+it*100_000_000L,horizontal)}
        val jump=c.update(listOf(AiPersonDetection(NormalizedZone(.37f,.15f,.53f,1f),.9f,1)),1_366_000_000L,horizontal)
        assertTrue(jump.crossings.isEmpty())
        assertEquals(AiDetectionDisposition.REFERENCE_OUTLIER_HELD,jump.diagnostics.single().disposition)
        assertEquals(.4f,jump.observations.single().stableReference!!.y,.0001f)
    }
    @Test fun stableBoxScaleCanResumeAfterOneRejectedReferenceOutlier() {
        val c=core();step(c,1_000_000_000L,.39f);step(c,1_100_000_000L,.40f)
        c.update(listOf(det(bottom=.68f,h=.65f)),1_200_000_000L,horizontal)
        val resumed=step(c,1_300_000_000L,.41f)
        assertNull(resumed.observations.single().referenceAnomaly)
        assertEquals(.41f,resumed.observations.single().stableReference!!.y,.0001f)
    }
    @Test fun moderateAndWeakThresholdsAreOrderedAndConfigurable() {
        val c=core(AiTrackingConfig(createConfidence=.7f,maintainConfidence=.4f,candidateConfidence=.15f))
        assertEquals(AiDetectionDisposition.REJECTED_CONFIDENCE,c.update(listOf(det(confidence=.3f)),1,horizontal).diagnostics.single().disposition)
    }
    @Test fun timestampIntervalsMayVaryWithoutAssumingFixedCadence() {
        val c=core();step(c,1_000_000_000L,.39f);step(c,1_180_000_000L,.4f)
        step(c,1_430_000_000L,.61f)
        val e=step(c,1_530_000_000L,.62f).crossings.single();assertTrue(kotlin.math.abs(e.timestampNs-1_299_047_619L)<5_000_000L)
    }
    @Test fun confidentDetectionCanCreateConfirmedTrackImmediately() {
        assertEquals(1,step(core(),1_000_000_000L,.4f).confirmedCount)
    }
    @Test fun reviewCrossingIsExplicitlyMarked() {
        val c=core();val start=1_000_000_000L;step(c,start,.39f);step(c,start+100_000_000L,.4f)
        step(c,start+800_000_000L,.61f)
        val e=step(c,start+900_000_000L,.62f).crossings.single();assertTrue(e.uncertain)
        assertEquals("source_interval_over_500ms",e.uncertaintyReason)
    }

    @Test fun oneCuePerLogicalEventEvenIfRepeatedByFrames() {
        val plays=mutableListOf<Pair<Boolean,Int>>();val router=ArrivalCueRouter { d,v -> plays += d to v }
        assertTrue(router.emit(1,ArrivalCue.CONFIRMED));assertFalse(router.emit(1,ArrivalCue.CONFIRMED));assertEquals(1,plays.size)
    }
    @Test fun uncertainEventCanEmitTwoBips() {
        var double=false;val router=ArrivalCueRouter { d,_ -> double=d };router.emit(3,ArrivalCue.REVIEW);assertTrue(double)
    }
    @Test fun disabledDoubleBeepFallsBackToSingleBeep() {
        var double=true;val router=ArrivalCueRouter { d,_ -> double=d };router.doubleBeepEnabled=false;router.emit(4,ArrivalCue.REVIEW);assertFalse(double)
    }
    @Test fun reverseAndPersonOnlyNeverSound() {
        var count=0;val router=ArrivalCueRouter { _,_ -> count++ };router.emit(8,ArrivalCue.REVERSE);router.emit(9,ArrivalCue.PERSON_ONLY);assertEquals(0,count)
    }
    @Test fun soundDisabledNeverSounds() {
        var count=0;val router=ArrivalCueRouter { _,_ -> count++ };router.enabled=false;router.emit(10,ArrivalCue.CONFIRMED);assertEquals(0,count)
    }
    @Test fun audioVolumeIsBoundedWithoutChangingSystemVolume() {
        var volume=-1;val router=ArrivalCueRouter { _,v -> volume=v };router.volumePercent=150;router.emit(11,ArrivalCue.CONFIRMED);assertEquals(100,volume)
    }
    @Test fun photoRequestsUseInterpolatedCrossingTimestamp() {
        val event=armAndCross(core());val plan=PhotoRequestPlanner.plan(event.timestampNs,listOf(-200,-100,0,100,200))
        assertEquals(event.timestampNs,plan[2].targetTimestampNs);assertEquals(event.timestampNs-200_000_000L,plan.first().targetTimestampNs)
    }
    @Test fun oscillationInsideLineHysteresisDoesNotCreateCrossing() {
        val c=core();step(c,1_000_000_000L,.39f);step(c,1_100_000_000L,.4f)
        listOf(.49f,.51f,.48f,.52f).forEachIndexed { i,y -> assertTrue(step(c,1_200_000_000L+i*100_000_000L,y).crossings.isEmpty()) }
    }
    @Test fun changingTrackIdAcrossLineDoesNotInventCrossing() {
        val c=core();val a=step(c,1_000_000_000L,.39f,x=.25f).observations.single().trackId
        step(c,1_100_000_000L,.4f,x=.25f)
        val other=step(c,1_200_000_000L,.61f,x=.8f)
        assertTrue(other.crossings.isEmpty());assertNotEquals(a,other.observations.first { !it.predicted }.trackId)
    }
    @Test fun associationRemainsOneToOneForCrossingPaths() {
        val c=core();val first=c.update(listOf(det(x=.35f),det(x=.65f)),1_000_000_000L,horizontal).observations
        val second=c.update(listOf(det(x=.45f),det(x=.55f)),1_100_000_000L,horizontal).observations
        assertEquals(2,second.map { it.trackId }.distinct().size);assertEquals(first.map { it.trackId }.toSet(),second.map { it.trackId }.toSet())
    }
    @Test fun delayedOutOfOrderInferenceCannotRewriteTrackOrCross() {
        val c=core();step(c,1_000_000_000L,.39f);step(c,1_100_000_000L,.4f)
        val delayed=c.update(listOf(det(bottom=.62f)),1_050_000_000L,horizontal)
        assertTrue(delayed.crossings.isEmpty());assertEquals(AiDetectionDisposition.REJECTED_STALE_TIMESTAMP,delayed.diagnostics.single().disposition)
    }
    @Test fun stopInvalidatesPendingInferenceWithoutBlocking() {
        val gate=AiInferenceSessionGate();val pending=gate.token();gate.invalidate();assertFalse(gate.mayPublish(pending))
    }
    @Test fun consecutiveSessionsAcceptOnlyNewGenerationResults() {
        val gate=AiInferenceSessionGate();val first=gate.token();gate.invalidate();val second=gate.token()
        assertFalse(gate.mayPublish(first));assertTrue(gate.mayPublish(second))
    }
    @Test fun diagnosticsKeepRawAndRejectedReasonsSeparate() {
        val c=core();val f=c.update(listOf(det(confidence=.9f),det(x=.75f,confidence=.15f)),1_000_000_000L,horizontal)
        assertEquals(2,f.rawCount);assertTrue(f.diagnostics.any { it.disposition==AiDetectionDisposition.REJECTED_CONFIDENCE })
    }
    @Test fun rejectedReverseCrossingDoesNotReachAudioRouter() {
        var plays=0;val router=ArrivalCueRouter { _,_ -> plays++ };router.emit(99,ArrivalCue.REVERSE);assertEquals(0,plays)
    }
    @Test fun eventPhotosKeepOriginalFrameSchedulerIndependentFromAudio() {
        val event=armAndCross(core());var played=false;ArrivalCueRouter { _,_ -> played=true }.emit(event.eventId,ArrivalCue.CONFIRMED)
        val targets=PhotoRequestPlanner.plan(event.timestampNs,listOf(-200,-100,0,100,200))
        assertTrue(played);assertEquals(listOf(-200,-100,0,100,200),targets.map { ((it.targetTimestampNs-event.timestampNs)/1_000_000L).toInt() })
    }
}
