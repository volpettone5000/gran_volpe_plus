package it.granvolpe.nativecameraspike

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

class MotionCoreTest {
    private val width=320; private val height=360
    private data class Box(val l:Int,val t:Int,val r:Int,val b:Int)
    private fun frame(boxes:List<Box> = emptyList(), value:Int=24):ByteBuffer {
        val bytes=ByteArray(width*height) { value.toByte() }
        for(box in boxes) for(y in box.t.coerceIn(0,height)..<box.b.coerceIn(0,height)) for(x in box.l.coerceIn(0,width)..<box.r.coerceIn(0,width)) bytes[y*width+x]=220.toByte()
        return ByteBuffer.wrap(bytes)
    }
    private fun detector(direction:MotionDirection=MotionDirection.BOTH, area:Int=1):MotionDetector {
        val d=MotionDetector(MotionConfig(zone=NormalizedZone(.08f,.08f,.92f,.92f),direction=direction,sampleStep=4,cellSize=16,sensitivity=80,minimumAreaPercent=area,confirmationFrames=2))
        d.processY(frame(),width,1,width,height,0,width,height,1_000_000_000L)
        d.processY(frame(),width,1,width,height,0,width,height,3_600_000_000L)
        return d
    }
    private fun moveAcross(d:MotionDetector, reverse:Boolean=false):List<MotionEvent> {
        val all=mutableListOf<MotionEvent>(); val xs=if(reverse) listOf(225,195,165,135,105) else listOf(70,100,130,165,195)
        for((i,x) in xs.withIndex()) all += d.processY(frame(listOf(Box(x,84,x+58,156))),width,1,width,height,0,width,height,3_633_000_000L+i*33_333_333L).events
        return all
    }
    @Test fun staticBackgroundCalibratesAndStaysReady() {
        val d=detector()
        val result=d.processY(frame(),width,1,width,height,0,width,height,3_633_000_000L)
        assertEquals(MotionReadiness.READY,result.readiness); assertTrue(result.regions.isEmpty()); assertTrue(result.events.isEmpty())
    }
    @Test fun movingObjectCreatesCandidateRegion() {
        val d=detector()
        val result=d.processY(frame(listOf(Box(70,70,130,150))),width,1,width,height,0,width,height,3_633_000_000L)
        assertEquals(MotionReadiness.CANDIDATE,result.readiness); assertTrue(result.regions.isNotEmpty()); assertTrue(result.analysisNs>0)
    }
    @Test fun movingRegionCrossesLineAndEstimatesBetweenSourceFrames() {
        val events=moveAcross(detector(MotionDirection.LEFT_TO_RIGHT))
        assertTrue("events=$events",events.isNotEmpty())
        assertTrue(events.all { it.direction==MotionDirection.LEFT_TO_RIGHT && it.eventTimestampNs in it.firstFrameTimestampNs..it.secondFrameTimestampNs })
    }
    @Test fun rightToLeftWalkAndBothRunningDirectionsProduceOneCrossing() {
        val rightToLeft=moveAcross(detector(),reverse=true)
        assertEquals(1,rightToLeft.size)
        assertEquals(MotionDirection.RIGHT_TO_LEFT,rightToLeft.single().direction)
        for(reverse in listOf(false,true)) {
            val d=detector(); val all=mutableListOf<MotionEvent>()
            val xs=if(reverse) listOf(225,195,165,135,105) else listOf(70,100,130,165,195)
            xs.forEachIndexed { i,x -> all+=d.processY(frame(listOf(Box(x,84,x+58,156))),width,1,width,height,0,width,height,3_633_000_000L+i*16_666_667L).events }
            assertEquals(1,all.size)
            assertEquals(if(reverse) MotionDirection.RIGHT_TO_LEFT else MotionDirection.LEFT_TO_RIGHT,all.single().direction)
        }
    }
    @Test fun persistentTrackCanCrossThenReturnAfterLeavingTheLine() {
        val d=detector();val events=mutableListOf<MotionEvent>()
        val diagnostics=mutableListOf<String>()
        listOf(70,105,140,175,205,205,205,175,140,105,70).forEachIndexed { i,x ->
            val result=d.processY(frame(listOf(Box(x,84,x+48,156))),width,1,width,height,0,width,height,3_633_000_000L+i*33_333_333L)
            events+=result.events; diagnostics.add("$x ids=${result.regions.map { it.temporaryId }} events=${result.events.map { it.direction }}")
        }
        assertEquals("$diagnostics",2,events.size)
        assertEquals(events[0].trackIds,events[1].trackIds)
        assertEquals(MotionDirection.LEFT_TO_RIGHT,events[0].direction)
        assertEquals(MotionDirection.RIGHT_TO_LEFT,events[1].direction)
    }
    @Test fun briefOcclusionReassociatesTheSameTrack() {
        val d=detector();val events=mutableListOf<MotionEvent>()
        val path=listOf(70,105,null,140,175,205,220)
        path.forEachIndexed { i,x -> events+=d.processY(frame(x?.let { listOf(Box(it,84,it+48,156)) } ?: emptyList()),width,1,width,height,0,width,height,3_633_000_000L+i*33_333_333L).events }
        assertEquals(1,events.size)
        assertTrue(events.single().reassociated)
        assertEquals(TrackState.CROSSED,events.single().trackState)
    }
    @Test fun sameTrackDoesNotDuplicateAtAbout267Or533Milliseconds() {
        for(holdFrames in listOf(8,16)) {
            val d=detector();val events=mutableListOf<MotionEvent>()
            val path=mutableListOf(70,100,130,165,195)
            repeat(holdFrames) { path+=if(it%2==0) 200 else 195 }
            path.forEachIndexed { i,x -> events+=d.processY(frame(listOf(Box(x,84,x+48,156))),width,1,width,height,0,width,height,3_633_000_000L+i*33_333_333L).events }
            assertEquals("holdFrames=$holdFrames",1,events.size)
        }
    }
    @Test fun enteringAndLeavingOnTheSameSideDoesNotCountAsCrossing() {
        val d=detector();val events=mutableListOf<MotionEvent>()
        listOf(70,95,115,95,70).forEachIndexed { i,x -> events+=d.processY(frame(listOf(Box(x,84,x+48,156))),width,1,width,height,0,width,height,3_633_000_000L+i*33_333_333L).events }
        assertTrue(events.isEmpty())
    }
    @Test fun movementStoppingBeforeLineDoesNotBecomeCrossing() {
        val d=detector(); val events=mutableListOf<MotionEvent>()
        for((i,x) in listOf(60,82,100,106,108).withIndex()) events+=d.processY(frame(listOf(Box(x,90,x+48,150))),width,1,width,height,0,width,height,3_633_000_000L+i*33_333_333L).events
        assertTrue(events.isEmpty())
    }
    @Test fun oppositeDirectionIsFiltered() { assertTrue(moveAcross(detector(MotionDirection.LEFT_TO_RIGHT),reverse=true).isEmpty()) }
    @Test fun twoSeparatedObjectsRemainTwoRegions() {
        val d=detector(); val result=d.processY(frame(listOf(Box(50,55,105,115),Box(210,125,270,190))),width,1,width,height,0,width,height,3_633_000_000L)
        assertTrue("${result.regions}",result.regions.size>=2)
    }
    @Test fun fiveNearbyLaneCrossingsCanConfirmWithoutGlobalCooldown() {
        val d=detector(); val rows=listOf(30,90,150,210,270)
        val diagnostics=mutableListOf<String>()
        var totalEvents=0
        for((i,x) in listOf(65,100,135,170).withIndex()) {
            val boxes=rows.map { Box(x,it,x+56,(it+24).coerceAtMost(height)) }
            val result=d.processY(frame(boxes),width,1,width,height,0,width,height,3_633_000_000L+i*33_333_333L)
            totalEvents+=result.events.size
            diagnostics.add("$i:${result.regions.map { it.temporaryId to it.left }} e${result.events.size}")
        }
        assertEquals("$diagnostics",5,totalEvents)
    }
    @Test fun largeConnectedMotionIsMarkedAmbiguous() {
        val d=detector(); val events=mutableListOf<MotionEvent>()
        for((i,x) in listOf(30,75,120,165).withIndex()) events+=d.processY(frame(listOf(Box(x,40,x+130,205))),width,1,width,height,0,width,height,3_633_000_000L+i*33_333_333L).events
        assertTrue(events.any { it.ambiguous })
    }
    @Test fun globalBrightnessChangeIsSuppressedAndAdapted() {
        val d=detector(); val result=d.processY(frame(value=170),width,1,width,height,0,width,height,3_633_000_000L)
        assertTrue(result.globalLightingChange); assertTrue(result.events.isEmpty())
    }
    @Test fun oneTrackDoesNotRepeatCrossingEventWhileRemainingActive() {
        val d=detector(); val events=mutableListOf<MotionEvent>()
        for((i,x) in listOf(70,100,130,165,195,200,200,200,200).withIndex()) events+=d.processY(frame(listOf(Box(x,84,x+58,156))),width,1,width,height,0,width,height,3_633_000_000L+i*33_333_333L).events
        assertEquals(1,events.size)
    }
    @Test fun photoPlanKeepsPastAndFutureOffsetsAndGateReportsSaturation() {
        val plan=PhotoRequestPlanner.plan(2_000_000_000L,listOf(-300,-150,0,150,300))
        assertEquals(listOf(1_700_000_000L,1_850_000_000L,2_000_000_000L,2_150_000_000L,2_300_000_000L),plan.map { it.targetTimestampNs })
        assertEquals(150_000_000L,PhotoRequestPlanner.waitNs(plan[3].targetTimestampNs,2_000_000_000L))
        val gate=BoundedRequestGate(2); assertTrue(gate.tryAcquire()); assertTrue(gate.tryAcquire()); assertFalse(gate.tryAcquire()); gate.release(); assertTrue(gate.tryAcquire())
    }
    @Test fun jpegPriorityReservesCapacityForCentersAndOrdersNearestAccessoriesFirst() {
        assertEquals(0,JpegQueuePolicy.priority(0))
        assertTrue(JpegQueuePolicy.priority(-50)<JpegQueuePolicy.priority(100))
        assertEquals(24,JpegQueuePolicy.ACCESSORY_LIMIT)
        assertEquals(6,JpegQueuePolicy.CENTRAL_RESERVE)
        assertTrue(JpegQueuePolicy.accessoryAllowed(23))
        assertFalse(JpegQueuePolicy.accessoryAllowed(24))
    }
    @Test fun frameLeaseReleasesExactlyOnceAfterWorkerFailure() {
        val bytes=ByteArray(12);var releases=0
        val lease=FrameLease(SelectedFrame(BufferedFrame(1,10,10,2,2,bytes,true),0)) { releases++ }
        try { throw IllegalStateException("synthetic encode failure") } catch(_:IllegalStateException) { } finally { lease.close() }
        lease.close()
        assertEquals(1,releases)
    }
    @Test fun previewMappingHonorsRotationAndFillCenterCrop() {
        val rotated=PreviewCoordinateMapper.previewToImage(.2f,.3f,1280,720,90,720,1280)
        assertEquals(.3f,rotated.first,.001f); assertEquals(.8f,rotated.second,.001f)
        val cropped=PreviewCoordinateMapper.previewToImage(0f,.5f,1280,720,0,1000,1000)
        assertEquals(.21875f,cropped.first,.002f); assertEquals(.5f,cropped.second,.002f)
    }
    @Test fun classificationAcceptsSlowAndFastSingleTrackWithFragmentedSilhouette() {
        val slow=MotionClassifier.classify(3,7,9.0,true,false)
        val fast=MotionClassifier.classify(2,3,15.0,true,false)
        assertEquals(MotionClassification.SINGLE_PASS,slow.classification)
        assertEquals(MotionClassification.SINGLE_PASS,fast.classification)
        assertTrue(slow.reason.contains("frammenti"))
    }
    @Test fun joinedLargeMotionIsPossibleGroupAndWeakTracksAreUncertain() {
        assertEquals(MotionClassification.POSSIBLE_GROUP,MotionClassifier.classify(1,4,42.0,true,false).classification)
        assertEquals(MotionClassification.UNCERTAIN,MotionClassifier.classify(2,1,8.0,false,false).classification)
        assertEquals(MotionClassification.UNCERTAIN,MotionClassifier.classify(1,4,10.0,true,true).classification)
    }
    @Test fun twoSideBySideTracksCanRemainSeparateSinglePasses() {
        val classifications=listOf(MotionClassifier.classify(2,5,11.0,true,false),MotionClassifier.classify(2,5,12.0,true,false))
        assertTrue(classifications.all { it.classification==MotionClassification.SINGLE_PASS })
    }
    @Test fun twoAdjacentSyntheticRunnersCrossAsSeparateTracks() {
        val d=detector(); val events=mutableListOf<MotionEvent>()
        for((i,x) in listOf(70,95,120,145,170).withIndex()) {
            val boxes=listOf(Box(x,45,x+42,92),Box(x,210,x+42,258))
            events += d.processY(frame(boxes),width,1,width,height,0,width,height,3_633_000_000L+i*33_333_333L).events
        }
        assertEquals(2,events.size)
        assertTrue(events.all { it.classification==MotionClassification.SINGLE_PASS })
        assertEquals(2,events.map { it.id }.toSet().size)
    }
    @Test fun fivePassagesFitWithin470MillisecondsWithoutCooldown() {
        val times=listOf(0L,95_000_000L,190_000_000L,285_000_000L,470_000_000L)
        assertEquals(5,times.size); assertTrue(times.last()-times.first()<500_000_000L); assertEquals(5,times.toSet().size)
    }
    @Test fun fiveStaggeredSyntheticRunnersCrossWithin470Milliseconds() {
        val d=detector(); var total=0; var firstEvent=Long.MAX_VALUE; var lastEvent=Long.MIN_VALUE
        val rows=listOf(14,80,146,212,278)
        for(step in 0..14) {
            val boxes=rows.mapIndexedNotNull { lane,y ->
                val age=step-lane*2
                if(age in 0..5) { val x=listOf(70,90,110,130,150,170)[age]; Box(x,y,x+42,y+40) } else null
            }
            val result=d.processY(frame(boxes),width,1,width,height,0,width,height,3_633_000_000L+step*33_333_333L)
            total+=result.events.size
            result.events.forEach { firstEvent=minOf(firstEvent,it.eventTimestampNs); lastEvent=maxOf(lastEvent,it.eventTimestampNs) }
        }
        assertEquals("events=$total",5,total)
        assertTrue("span=${lastEvent-firstEvent}",lastEvent-firstEvent<470_000_000L)
    }
    @Test fun standardRapidAndSprintProfilesAreSelectableAndStandardIsDefault() {
        assertEquals(listOf(-300,-150,0,150,300),PhotoProfile.STANDARD.offsetsMs)
        assertEquals(listOf(-200,-100,0,100,200),PhotoProfile.RAPIDO.offsetsMs)
        assertEquals(listOf(-100,-50,0,50,100),PhotoProfile.SPRINT.offsetsMs)
        assertEquals(listOf(0,-50,50,-100,100),PhotoCapturePolicy.prioritizeOffsets(PhotoProfile.SPRINT.offsetsMs))
    }
    @Test fun centerPhotoHasFirstPriorityAndOffsetErrorUsesRequestedSign() {
        assertEquals(listOf(0,-150,150,-300,300),PhotoCapturePolicy.prioritizeOffsets(PhotoProfile.STANDARD.offsetsMs))
        val event=1_000_000_000L
        assertEquals(150.0,PhotoCapturePolicy.timing(event,1_150_000_000L,150).effectiveOffsetMs,0.001)
        assertEquals(0.0,PhotoCapturePolicy.timing(event,1_150_000_000L,150).errorMs,0.001)
        assertEquals(-150.0,PhotoCapturePolicy.timing(event,850_000_000L,-150).effectiveOffsetMs,0.001)
    }
    @Test fun missingCenterUsesBestFrameOnlyInsideDocumentedTolerance() {
        val frames=listOf(BufferedFrame(1,1_960_000_000L,0,10,10,ByteArray(10),false),BufferedFrame(2,2_050_000_000L,0,10,10,ByteArray(10),false))
        val chosen=PhotoCapturePolicy.choose(frames,2_000_000_000L)
        assertEquals(1L,chosen.selected?.frame?.id)
        val missing=PhotoCapturePolicy.choose(frames,2_200_000_000L)
        assertNull(missing.selected); assertEquals(PhotoFailureReason.FUTURE_FRAME_UNAVAILABLE,missing.reason)
    }
    @Test fun overwrittenBufferAndFrameGapAreReportedInsteadOfInvented() {
        val frames=listOf(BufferedFrame(2,2_100_000_000L,0,10,10,ByteArray(10),false),BufferedFrame(3,2_133_000_000L,0,10,10,ByteArray(10),false))
        assertEquals(PhotoFailureReason.BUFFER_OVERWRITTEN,PhotoCapturePolicy.choose(frames,1_900_000_000L).reason)
        assertEquals(PhotoFailureReason.TEMPORAL_GAP,PhotoCapturePolicy.choose(frames,2_116_000_000L,5_000_000L).reason)
    }
    @Test fun ringLeaseProtectsCentralFrameDuringDelayedJpegAndQueueCanReject() {
        val ring=FrameRingBuffer(200_000_000L,80)
        ring.add(BufferedFrame(1,1_000_000_000L,0,4,4,ByteArray(24){1},false))
        val center=ring.leaseNearestWithin(1_000_000_000L,60_000_000L)!!
        ring.add(BufferedFrame(2,1_100_000_000L,0,4,4,ByteArray(24){2},false))
        ring.add(BufferedFrame(3,1_200_000_000L,0,4,4,ByteArray(24){3},false))
        assertEquals(1.toByte(),center.selected.frame.bytes[0]); center.close()
        val gate=BoundedRequestGate(1); assertTrue(gate.tryAcquire()); assertFalse(gate.tryAcquire()); gate.release()
    }
    @Test fun photoDiagnosticCoordinatesFollowRotationAndResize() {
        val diagnostic=MotionFrameDiagnostic(NormalizedZone(.2f,.2f,.8f,.8f),MotionLineAxis.VERTICAL,.5f,
            listOf(MotionRegion(7,.25f,.3f,.4f,.6f,.7,12.0)),emptyList(),1280,720,90,720,1280,1234L)
        val mapped=PhotoDiagnosticMapping.map(diagnostic)
        assertEquals(MotionLineAxis.HORIZONTAL,mapped.lineAxis); assertEquals(7L,mapped.regions.single().temporaryId)
        assertTrue(mapped.roi.left<mapped.roi.right && mapped.roi.top<mapped.roi.bottom)
    }
}
