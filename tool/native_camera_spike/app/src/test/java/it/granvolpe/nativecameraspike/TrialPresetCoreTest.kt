package it.granvolpe.nativecameraspike

import org.junit.Assert.*
import org.junit.Test

class TrialPresetCoreTest {
    @Test fun presetKeepsOperatorFinishLineAndDirection() {
        val line=FinishLine(NormalizedPoint(.17f,.61f),NormalizedPoint(.82f,.66f),validSide=-1)
        val current=MotionConfig(zone=NormalizedZone(.11f,.08f,.9f,.93f),finishLine=line,crossingMode=CrossingMode.BOTH_DIRECTIONS)
        val preset=TrialPresetPolicy.preserveOperatorGeometry(MotionConfig(zone=FinishGeometryPresets.FRONT_ZONE,finishLine=FinishGeometryPresets.FRONT_LINE),current)
        val options=TrialPresetOptions(60,15)
        assertEquals(60,options.durationSeconds)
        assertEquals(15,options.colorFps)
        assertEquals(current.zone,preset.zone)
        assertEquals(line,preset.finishLine)
        assertEquals(CrossingMode.VALID_DIRECTION,preset.crossingMode)
    }

    @Test fun presetSelectsLongestDurationThatFitsSpaceAndRecorderLimit() {
        val sixty=ReplayRecordingEstimate.calculate(60,15,colorFps=15,includeColor=true).totalBytes+32L*1024*1024
        assertEquals(60,TrialPresetPolicy.longestSustainableDuration(sixty,15))
        assertEquals(30,TrialPresetPolicy.longestSustainableDuration(130L*1024*1024,15))
        assertEquals(0,TrialPresetPolicy.longestSustainableDuration(1L,15))
        assertEquals(120,TrialPresetPolicy.longestSustainableDuration(Long.MAX_VALUE,15))
    }

    @Test fun cumulativeColorDeadlinesDoNotResetToLateFrameTime() {
        val interval=66_666_667L;val sampler=CumulativeColorSampler(interval)
        assertTrue(sampler.sample(0).eligible)
        assertFalse(sampler.sample(33_333_333L).eligible)
        val second=sampler.sample(66_666_666L)
        assertFalse(second.eligible)
        val third=sampler.sample(99_999_999L)
        assertTrue(third.eligible)
        assertEquals(133_333_334L,third.nextDeadlineNs)
        assertFalse(sampler.sample(133_333_333L).eligible)
        assertTrue(sampler.sample(133_333_334L).eligible)
    }

    @Test fun cumulativeSamplerReportsMissedDeadlinesWithoutDuplicatingSamples() {
        val sampler=CumulativeColorSampler(100L)
        assertTrue(sampler.sample(0).eligible)
        val late=sampler.sample(350)
        assertTrue(late.eligible)
        assertEquals(2L,late.skippedDeadlines)
        assertEquals(400L,late.nextDeadlineNs)
        assertFalse(sampler.sample(399).eligible)
    }

    @Test fun completeArchiveRequiresSessionCameraReplayAndColorIndex() {
        val missing=CompleteSessionArchivePolicy.missingEntries(CompleteSessionArchivePolicy.requiredEntries,false)
        assertTrue(missing.isEmpty())
        val colorMissing=CompleteSessionArchivePolicy.missingEntries(CompleteSessionArchivePolicy.requiredEntries,true)
        assertTrue(colorMissing.contains("replay/frames_color_i420.bin"))
        assertTrue(colorMissing.contains("replay/color_index.jsonl"))
    }
}
