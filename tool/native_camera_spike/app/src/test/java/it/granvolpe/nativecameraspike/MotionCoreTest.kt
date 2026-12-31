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
        val all=mutableListOf<MotionEvent>(); val xs=if(reverse) listOf(225,195,165,135,105,75) else listOf(70,100,130,165,195,225)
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
            val xs=if(reverse) listOf(225,195,165,135,105,75) else listOf(70,100,130,165,195,225)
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
    @Test fun crossingNeedsStableProvenanceAndTwoObservedFramesPastLine() {
        val d=detector(); val events=mutableListOf<MotionEvent>()
        val xs=listOf(70,100,130,195)
        xs.forEachIndexed { i,x -> events+=d.processY(frame(listOf(Box(x,84,x+58,156))),width,1,width,height,0,width,height,3_633_000_000L+i*33_333_333L).events }
        assertTrue("one observation beyond the line must remain pending: $events",events.isEmpty())
        events+=d.processY(frame(listOf(Box(215,84,273,156))),width,1,width,height,0,width,height,3_633_000_000L+4*33_333_333L).events
        assertEquals(1,events.size)
        assertTrue(events.single().eventTimestampNs in events.single().firstFrameTimestampNs..events.single().secondFrameTimestampNs)
    }
    @Test fun returnAcrossLineCancelsTheEarlierUnconfirmedCandidate() {
        val d=detector();val events=mutableListOf<MotionEvent>()
        listOf(70,100,130,195,130,100,70).forEachIndexed { i,x ->
            events+=d.processY(frame(listOf(Box(x,84,x+58,156))),width,1,width,height,0,width,height,3_633_000_000L+i*33_333_333L).events
        }
        assertTrue(events.isEmpty())
        assertEquals(1L,d.insufficientEvidenceCrossings)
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
    @Test fun canonicalCoordinateTransformsRoundTripAllRotationsCropsAndAspectRatios() {
        for(rotation in listOf(0,90,180,270)) for(view in listOf(720 to 840,1280 to 720,900 to 900)) {
            val geometry=CanonicalFrameGeometry(1280,720,rotation,view.first,view.second,NormalizedCrop(.05f,.08f,.95f,.92f))
            val points=listOf(.1f to .2f,.5f to .5f,.9f to .8f)
            for((x,y) in points) {
                val raw=geometry.previewToAnalysis(x,y)
                val preview=geometry.analysisToPreview(raw.x,raw.y)
                assertEquals("rotation=$rotation view=$view",x,preview.x,.0001f)
                assertEquals("rotation=$rotation view=$view",y,preview.y,.0001f)
                val jpeg=geometry.analysisToJpeg(raw.x,raw.y)
                val inverse=geometry.jpegToAnalysis(jpeg.x,jpeg.y)
                assertEquals(raw.x,inverse.x,.0001f);assertEquals(raw.y,inverse.y,.0001f)
                val previewJpeg=geometry.previewToJpeg(x,y)
                val jpegPreview=geometry.jpegToPreview(previewJpeg.x,previewJpeg.y)
                assertEquals("preview/JPEG round trip rotation=$rotation view=$view",x,jpegPreview.x,.0001f)
                assertEquals("preview/JPEG round trip rotation=$rotation view=$view",y,jpegPreview.y,.0001f)
            }
        }
    }
    @Test fun cameraXPixelAffineConvertsScaleAndTranslationIntoNormalizedDomains() {
        assertFalse("native ImageProxy plane coordinates must not be rotated by ImageProxyTransformFactory",FrameCoordinateContract.IMAGE_PROXY_TRANSFORM_USES_ROTATION_DEGREES)
        val cameraXValues=floatArrayOf(0f,1f,159f,-1f,0f,720f,0f,0f,1f)
        val map=normalizedAffineFromCameraXValues(cameraXValues,720,962,1280,720)
        assertEquals(0f,map.scaleX,.00001f)
        assertEquals(962f/1280f,map.skewX,.00001f)
        assertEquals(159f/1280f,map.translateX,.00001f)
        assertEquals(-1f,map.skewY,.00001f)
        assertEquals(0f,map.scaleY,.00001f)
        assertEquals(1f,map.translateY,.00001f)
        for((x,y) in listOf(.1f to .2f,.4f to .5f,.9f to .9f)) {
            val mapped=map.map(x,y)
            assertEquals((962f*y+159f)/1280f,mapped.x,.00001f)
            assertEquals(1f-x,mapped.y,.00001f)
        }
    }
    @Test fun cameraXAffineHandlesDecenteredCropAndDifferentAspectRatios() {
        val decentered=normalizedAffineFromCameraXValues(floatArrayOf(0f,1f,220f,-1f,0f,720f,0f,0f,1f),720,962,1280,720)
        assertEquals(220f/1280f,decentered.translateX,.00001f)
        assertEquals(962f/1280f,decentered.skewX,.00001f)
        val mixed=normalizedAffineFromCameraXValues(floatArrayOf(1.5f,.25f,10f,-.1f,.8f,8f,0f,0f,1f),720,840,1280,720)
        assertEquals(1.5f*720f/1280f,mixed.scaleX,.00001f)
        assertEquals(.25f*840f/1280f,mixed.skewX,.00001f)
        assertEquals(10f/1280f,mixed.translateX,.00001f)
        assertEquals(-.1f,mixed.skewY,.00001f)
        assertEquals(.8f*840f/720f,mixed.scaleY,.00001f)
        assertEquals(8f/720f,mixed.translateY,.00001f)
        val corners=listOf(mixed.map(0f,0f),mixed.map(1f,0f),mixed.map(0f,1f),mixed.map(1f,1f))
        assertEquals(4,corners.toSet().size)
    }
    @Test fun fillCenterMapperMapsViewportCropBackIntoAbsoluteYBufferOnce() {
        val full=CameraXFrameCoordinateMapper(720,962,1280,720,ImageProxyPixelCrop(0,0,1280,720),90)
        val cropped=CameraXFrameCoordinateMapper(720,962,1280,720,ImageProxyPixelCrop(159,0,1121,720),90)
        for(map in listOf(full,cropped)) {
            val line=map.previewToImage(.5f,.67f)
            assertEquals((159f+962f*.67f)/1280f,line.x,.0001f)
            assertEquals(.5f,line.y,.0001f)
            val center=map.previewToImage(.5f,.5f)
            assertEquals(.5f,center.x,.0001f);assertEquals(.5f,center.y,.0001f)
            val restored=map.imageToPreview(line.x,line.y)
            assertEquals(.5f,restored.x,.0001f);assertEquals(.67f,restored.y,.0001f)
        }
    }
    @Test fun trackBoxSynchronizerDistinguishesCoincidentInterpolatedAndConfirmationBoxes() {
        val first=TrackBoxSample(46,2152,100L,NormalizedZone(.2f,.3f,.4f,.7f))
        val second=TrackBoxSample(46,2160,300L,NormalizedZone(.4f,.5f,.6f,.9f))
        val exact=TrackBoxSynchronizer.at(46,100L,listOf(first,second))!!
        assertEquals(TrackBoxOrigin.AI_OBSERVED,exact.origin)
        assertEquals(listOf(2152L),exact.frameIds)
        val middle=TrackBoxSynchronizer.at(46,200L,listOf(first,second))!!
        assertEquals(TrackBoxOrigin.INTERPOLATED,middle.origin)
        assertEquals(.3f,middle.box!!.left,.00001f);assertEquals(.4f,middle.box.top,.00001f)
        assertEquals(.5f,middle.box.right,.00001f);assertEquals(.8f,middle.box.bottom,.00001f)
        assertEquals(listOf(2152L,2160L),middle.frameIds)
        val confirmation=TrackBoxSample(46,2170,500L,NormalizedZone(.5f,.6f,.7f,1f))
        val stable=TrackBoxSynchronizer.at(46,200L,listOf(first,second,confirmation))!!
        // A later tracker observation cannot mutate a previously captured event box.
        assertEquals(middle,stable)
        assertEquals(.3f,middle.box!!.left,.00001f);assertEquals(.4f,middle.box.top,.00001f)
        assertEquals(.5f,middle.box.right,.00001f);assertEquals(.8f,middle.box.bottom,.00001f)
        assertNull(TrackBoxSynchronizer.at(46,500L,listOf(first,second)))
        assertNull(TrackBoxSynchronizer.at(46,200L,listOf(first,confirmation.copy(predicted=true))))
        assertNull(TrackBoxSynchronizer.at(99,200L,listOf(first,second)))
    }
    @Test fun independentSyntheticScenePinsRotationCropAndRendererCrossingGeometry() {
        for(rotation in listOf(0,90,180,270)) for(crop in listOf(NormalizedCrop(.1f,.1f,.9f,.9f),NormalizedCrop(.05f,.2f,.85f,.95f))) {
            val geometry=CanonicalFrameGeometry(1280,720,rotation,720,962,crop)
            for(y in listOf(.20f,.50f,.70f,.80f,.90f)) {
                val a=NormalizedPoint(.02f,y)
                val b=NormalizedPoint(.98f,y-.04f)
                val pa=geometry.previewToAnalysis(a.x,a.y);val pb=geometry.previewToAnalysis(b.x,b.y)
                val jpegA=geometry.analysisToJpeg(pa.x,pa.y);val jpegB=geometry.analysisToJpeg(pb.x,pb.y)
                assertTrue("synthetic rotation=$rotation crop=$crop line y=$y",jpegA.x in 0f..1f && jpegA.y in 0f..1f && jpegB.x in 0f..1f && jpegB.y in 0f..1f)
                val center=NormalizedPoint((a.x+b.x)/2,(a.y+b.y)/2)
                val before=NormalizedPoint(center.x,center.y-.03f);val after=NormalizedPoint(center.x,center.y+.03f)
                val crossing=FinishLineGeometry.intersection(FinishLine(a,b),before,after)
                assertNotNull("renderer/crossing share finite segment rotation=$rotation y=$y",crossing)
                assertTrue("crossing is on configured line",kotlin.math.abs(crossing!!.point.y-(center.y-.02f))<.045f)
            }
        }
    }
    @Test fun syntheticGeometricCrossingsCoverRequestedHeightsAndBothDirections() {
        for(y in listOf(.20f,.40f,.50f,.65f,.70f,.75f,.80f,.85f,.87f)) {
            val line=FinishLine(NormalizedPoint(.1f,y),NormalizedPoint(.9f,y))
            val up=FinishLineGeometry.intersection(line,NormalizedPoint(.5f,y-.04f),NormalizedPoint(.5f,y+.04f))
            val down=FinishLineGeometry.intersection(line,NormalizedPoint(.5f,y+.04f),NormalizedPoint(.5f,y-.04f))
            assertNotNull("downward crossing at $y",up);assertNotNull("upward crossing at $y",down)
            assertEquals(y,up!!.point.y,.00001f);assertEquals(y,down!!.point.y,.00001f)
            assertEquals(-up.fromSide,up.toSide);assertEquals(-down.fromSide,down.toSide)
        }
    }
    @Test fun finishLineValidationRejectsLineOutsideRoiAndInsufficientClearance() {
        val roi=NormalizedZone(.1f,.1f,.9f,.74f)
        val outside=FinishLine(NormalizedPoint(.2f,.825f),NormalizedPoint(.8f,.86f))
        assertTrue(FinishLineValidator.error(roi,outside)!!.contains("dentro la ROI"))
        val inside=FinishLine(NormalizedPoint(.15f,.73f),NormalizedPoint(.85f,.73f))
        assertTrue(FinishLineValidator.error(roi,inside)!!.contains("entrambi i lati"))
        assertNull(FinishLineValidator.error(NormalizedZone(.1f,.1f,.9f,.9f),FinishLine.FRONT))
    }
    @Test fun engineSeamKeepsSourceTimestampAndMarksClassicOutputAsMotion() {
        val engine:DetectionEngine=ClassicMotionDetector()
        val ts=9_876_543_210L
        val geometry=CanonicalFrameGeometry(width,height,0,width,height)
        val result=engine.process(LumaFrame(frame(),width,1,width,height,ts,42,geometry))
        assertTrue(result.processingNs>0)
        assertTrue(result.observations.all { it.timestampNs==ts && it.frameId==42L && it.kind==ObservationKind.MOTION_REGION })
        engine.reset()
    }
    @Test fun syntheticYPlaneReplayPreservesFrameIdentityAndFuturePhotoSlack() {
        val engine:DetectionEngine=ClassicMotionDetector()
        val geometry=CanonicalFrameGeometry(width,height,0,width,height)
        val frames=(0L..4L).map { index -> LumaFrame(frame(),width,1,width,height,5_000_000_000L+index*33_333_333L,100L+index,geometry) }
        val replay=DetectionReplay.run(engine,frames)
        assertEquals(5,replay.size)
        assertTrue(replay.all { it.observations.all { observation -> observation.frameId in 100L..104L } })
        assertEquals(180_000_000L,PhotoRequestPlanner.futureCompletionWaitNs(1_100_000_000L,1_000_000_000L))
        assertEquals(0L,PhotoRequestPlanner.futureCompletionWaitNs(1_000_000_000L,1_000_000_000L))
    }
    @Test fun flutterFacingCrossingContractAllowsPhotosToArriveAfterEvent() {
        val event=CrossingEventV1(eventId="session-1:42",sessionId="session-1",sensorTimestampNs=9_000_000L,
            timestampDomain=NativeTimestampDomain.ANDROID_SENSOR_UNKNOWN,monotonicTimestampNs=null,timestampUncertaintyNs=null,
            direction=NativeCrossingDirection.TOP_TO_BOTTOM,crossingPoint=NormalizedCrossingPoint(.4f,.7f),trackIds=listOf(7L),
            classification=NativeCrossingClassification.UNCERTAIN,confidence=null,uncertaintyReason="occlusion",engineVersion="classic-1.8")
        assertTrue(event.photoReferences.isEmpty())
        val photo=NativePhotoReference("photo-1",event.eventId,43,9_033_333L,0,"content://opaque/photo-1")
        assertEquals(event.eventId,event.copy(photoReferences=listOf(photo)).photoReferences.single().eventId)
    }
    @Test fun observationReplayFileRoundTripsVersionedGeometryTrackingAndCrossing() {
        val config=ReplayConfiguration(NormalizedZone(.1f,.1f,.9f,.9f),FinishLine.FRONT,CrossingMode.VALID_DIRECTION,55,2,8,32,2,82,.012f)
        val geometry=ReplayGeometry(1280,720,90,720,840,NormalizedCrop(.05f,.02f,.95f,.98f),AffineCoordinateTransform(.1f,0f,.2f,0f,.15f,.1f))
        val observation=ReplayObservation(8,NormalizedZone(.3f,.4f,.5f,.8f),NormalizedPoint(.4f,.75f),TrackState.CROSSED,ObservationOrigin.CURRENT_FRAME,.84,NormalizedPoint(.38f,.7f),.02f,.05f,1,listOf(NormalizedPoint(.2f,.3f),NormalizedPoint(.4f,.75f)))
        val crossing=ReplayCrossing(9,8_765_432_100L,8_700_000_000L,8_800_000_000L,MotionDirection.TOP_TO_BOTTOM,NormalizedPoint(.4f,.72f),listOf(8),MotionClassification.SINGLE_PASS,"stable two-side crossing",-1,1)
        val session=DiagnosticReplaySession(sessionId="session-test",engineVersion="classic-1.8",configuration=config,geometry=geometry,frames=listOf(ReplayObservationFrame(77,8_800_000_000L,listOf(observation),listOf(crossing))))
        assertEquals(session,DiagnosticReplayCodec.decode(DiagnosticReplayCodec.encode(session)))
        val file=java.io.File.createTempFile("gv-replay-",".bin")
        try { DiagnosticReplayCodec.write(file,session);assertEquals(session,DiagnosticReplayCodec.read(file)) } finally { file.delete() }
    }
    @Test fun immutableSessionSnapshotListsCopyAndRejectMutation() {
        val source=mutableListOf("crossing-1")
        val frozen=ImmutableSnapshot.list(source)
        source.add("late-callback")
        assertEquals(listOf("crossing-1"),frozen)
        assertTrue(runCatching { @Suppress("UNCHECKED_CAST") (frozen as MutableList<String>).add("mutation") }.isFailure)
    }
    @Test fun previewLayoutKeepsMoreControlsVisibleInLandscape() {
        assertEquals(420,SpikeLayoutPolicy.previewHeightDp(true,false))
        assertEquals(260,SpikeLayoutPolicy.previewHeightDp(true,true))
        assertEquals(180,SpikeLayoutPolicy.previewHeightDp(false,true))
    }
    @Test fun realCollaudo17GeometryRemainsInvalidAndCanonicalMapsPhotoRotation() {
        val roi=NormalizedZone(.3695185f,0f,.92951846f,.74f)
        val line=FinishLine(NormalizedPoint(.375f,.825f),NormalizedPoint(.94305557f,.8666667f))
        assertTrue(FinishLineValidator.error(roi,line)!!.contains("dentro la ROI"))
        val geometry=CanonicalFrameGeometry(1280,720,90,720,840,NormalizedCrop.FULL)
        val start=geometry.previewToJpeg(.375f,.825f)
        val back=geometry.jpegToAnalysis(start.x,start.y)
        assertTrue(start.x in 0f..1f && start.y in 0f..1f)
        assertTrue(back.x in 0f..1f && back.y in 0f..1f)
        assertEquals(.375f,geometry.analysisToPreview(back.x,back.y).x,.0001f)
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
    @Test fun frontalApproachTracksGrowingSilhouetteAndUsesLowerReference() {
        val d=MotionDetector(MotionConfig(zone=NormalizedZone(.08f,.08f,.92f,.92f),finishLine=FinishLine.FRONT,
            crossingMode=CrossingMode.VALID_DIRECTION,sampleStep=4,cellSize=16,sensitivity=80,minimumAreaPercent=1,confirmationFrames=2))
        d.processY(frame(),width,1,width,height,0,width,height,1_000_000_000L)
        d.processY(frame(),width,1,width,height,0,width,height,3_600_000_000L)
        val boxes=listOf(Box(140,145,180,185),Box(136,185,184,231),Box(132,215,188,267),Box(126,232,194,288),Box(120,240,200,300))
        val events=boxes.mapIndexedNotNull { i,box -> d.processY(frame(listOf(box)),width,1,width,height,0,width,height,3_633_000_000L+i*33_333_333L).events.singleOrNull() }
        assertEquals(1,events.size)
        assertEquals(ReferencePointKind.LOWER_BODY_ESTIMATE,events.single().referenceKind)
        assertTrue(events.single().crossedValidWay)
        assertEquals(.78f,events.single().crossingY,.04f)
        assertEquals(1,d.totalTracksCreated)
    }
    @Test fun standardRapidAndSprintProfilesAreSelectableAndStandardIsDefault() {
        assertEquals(listOf(-300,-150,0,150,300),PhotoProfile.STANDARD.offsetsMs)
        assertEquals(listOf(-200,-100,0,100,200),PhotoProfile.RAPIDO.offsetsMs)
        assertEquals(listOf(-100,-50,0,50,100),PhotoProfile.SPRINT.offsetsMs)
        assertEquals(listOf(0,-50,50,-100,100),PhotoCapturePolicy.prioritizeOffsets(PhotoProfile.SPRINT.offsetsMs))
    }
    @Test fun frontalTrialProfileUsesDocumentedConservativeTemporalSettings() {
        val config=DetectionProfiles.apply(DetectionProfile.COLLAUDO_FRONTALE,MotionConfig())
        assertEquals(4,config.sampleStep);assertEquals(24,config.cellSize);assertEquals(60,config.sensitivity)
        assertEquals(1,config.minimumAreaPercent);assertEquals(3,config.confirmationFrames)
        assertEquals(85,config.lowerReferencePercent);assertEquals(.02f,config.lineHysteresis,.0001f)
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
        val crossing=MotionEvent(id=9,eventTimestampNs=1_001_234L,firstFrameTimestampNs=900_000L,secondFrameTimestampNs=1_000_000L,
            direction=MotionDirection.TOP_TO_BOTTOM,intensity=.8,regions=1,ambiguous=false,crossingX=.5f,crossingY=.6f)
        val withCrossing=PhotoDiagnosticMapping.map(diagnostic.copy(events=listOf(crossing)))
        assertEquals(ObservationOrigin.INTERPOLATED,withCrossing.markers.single().origin)
        assertEquals(1.0,withCrossing.markers.single().relativeMs,.0001)
        assertEquals(1234L,withCrossing.sensorTimestampNs)
    }
    @Test fun finiteFinishLineGeometryHandlesHorizontalVerticalAndObliqueSegments() {
        val horizontal=FinishLine(NormalizedPoint(.2f,.5f),NormalizedPoint(.8f,.5f))
        val vertical=FinishLine(NormalizedPoint(.5f,.2f),NormalizedPoint(.5f,.8f))
        val oblique=FinishLine(NormalizedPoint(.2f,.2f),NormalizedPoint(.8f,.8f))
        assertNotNull(FinishLineGeometry.intersection(horizontal,NormalizedPoint(.5f,.3f),NormalizedPoint(.5f,.7f)))
        assertNotNull(FinishLineGeometry.intersection(vertical,NormalizedPoint(.3f,.5f),NormalizedPoint(.7f,.5f)))
        val diagonal=FinishLineGeometry.intersection(oblique,NormalizedPoint(.5f,.3f),NormalizedPoint(.5f,.7f))!!
        assertEquals(.5f,diagonal.point.x,.001f);assertEquals(.5f,diagonal.point.y,.001f)
    }
    @Test fun finiteSegmentRejectsItsExtensionAndDegenerateSegments() {
        val line=FinishLine(NormalizedPoint(.3f,.5f),NormalizedPoint(.7f,.5f))
        val outside=FinishLineGeometry.intersection(line,NormalizedPoint(.1f,.3f),NormalizedPoint(.1f,.7f))!!
        assertFalse(outside.segmentFraction in 0f..1f)
        assertThrows(IllegalArgumentException::class.java) { FinishLine(NormalizedPoint(.4f,.4f),NormalizedPoint(.42f,.42f)) }
    }
    @Test fun finishLineInversionReversesOnlyTheValidSideAndKeepsNanoseconds() {
        val line=FinishLine(NormalizedPoint(.2f,.5f),NormalizedPoint(.8f,.5f),1)
        val reverse=line.copy(validSide=-1)
        val a=NormalizedPoint(.5f,.4f);val b=NormalizedPoint(.5f,.6f)
        assertTrue(FinishLineGeometry.signedDistance(line,a)<0)
        assertTrue(FinishLineGeometry.signedDistance(line,a)*line.validSide<0)
        assertTrue(FinishLineGeometry.signedDistance(reverse,a)*reverse.validSide>0)
        val crossing=FinishLineGeometry.intersection(line,a,b)!!
        val t0=123_456_789_012L;val t1=t0+33_333_333L
        val estimate=t0+((t1-t0).toDouble()*crossing.fraction.toDouble()).toLong()
        assertTrue(estimate in t0..t1);assertNotEquals(0L,estimate%1_000_000L)
    }
    @Test fun previewMappingSupportsAllRightAngleRotations() {
        assertEquals(.2f to .3f,PreviewCoordinateMapper.previewToImage(.2f,.3f,200,100,0,200,100))
        assertEquals(.3f to .8f,PreviewCoordinateMapper.previewToImage(.2f,.3f,200,100,90,100,200))
        assertEquals(.8f to .7f,PreviewCoordinateMapper.previewToImage(.2f,.3f,200,100,180,200,100))
        assertEquals(.7f to .2f,PreviewCoordinateMapper.previewToImage(.2f,.3f,200,100,270,100,200))
    }
    @Test fun previewMappingUsesCameraXCropCoordinates() {
        val crop=NormalizedCrop(.1f,.2f,.9f,.8f)
        val left=PreviewCoordinateMapper.previewToImage(0f,.5f,200,100,0,200,100,crop)
        val top=PreviewCoordinateMapper.previewToImage(.5f,0f,200,100,0,200,100,crop)
        assertEquals(.2f,left.first,.001f);assertEquals(.5f,left.second,.001f)
        assertEquals(.5f,top.first,.001f);assertEquals(.2f,top.second,.001f)
    }
    @Test fun arrivalOrderUsesInterpolatedSensorCrossingNotCompletionOrderAndMarksAmbiguity() {
        val ranked=ArrivalOrderPolicy.rank(listOf(
            ArrivalObservation(9,1_080_000_000L,1_050_000_000L,1_100_000_000L,1_700_000_000L,900_000_000L),
            ArrivalObservation(4,1_060_000_000L,1_050_000_000L,1_100_000_000L,1_200_000_000L,2_000_000_000L),
            ArrivalObservation(7,1_400_000_000L,1_366_000_000L,1_433_000_000L)))
        assertEquals(listOf(4L,9L,7L),ranked.map { it.id })
        assertTrue(ranked[0].uncertain);assertTrue(ranked[1].uncertain);assertFalse(ranked[2].uncertain)
    }
    @Test fun persistedLineNeedsMatchingCameraPreviewGeometry() {
        assertTrue(FinishLineConfigPolicy.compatible(true,"back|rot=90|crop=16:9","back|rot=90|crop=16:9"))
        assertFalse(FinishLineConfigPolicy.compatible(false,"same","same"))
        assertFalse(FinishLineConfigPolicy.compatible(true,"old-crop","new-crop"))
        assertFalse(FinishLineConfigPolicy.compatible(true,null,"current"))
    }
}
