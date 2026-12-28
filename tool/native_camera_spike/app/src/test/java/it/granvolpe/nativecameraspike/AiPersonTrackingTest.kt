package it.granvolpe.nativecameraspike

import org.junit.Assert.assertEquals
import org.junit.Test

class AiPersonTrackingTest {
    @Test fun tflitePersonOutputIndexDiffersFromOneBasedCocoCategoryId() {
        assertEquals(0, AiPersonDetector.PERSON_OUTPUT_CLASS_INDEX)
        assertEquals(1, AiPersonDetector.PERSON_COCO_CATEGORY_ID)
    }

    @Test fun nearbyBoxesKeepTemporaryTrackIdAndNewPersonGetsNextId() {
        PersonTrackAssociator.reset()
        val first = PersonTrackAssociator.update(listOf(AiPersonDetection(NormalizedZone(.1f,.1f,.3f,.6f),.9f,1)), 1_000_000_000L)
        val moved = PersonTrackAssociator.update(listOf(AiPersonDetection(NormalizedZone(.11f,.1f,.31f,.6f),.88f,1)), 1_100_000_000L)
        val two = PersonTrackAssociator.update(listOf(
            AiPersonDetection(NormalizedZone(.12f,.1f,.32f,.6f),.91f,1),
            AiPersonDetection(NormalizedZone(.65f,.2f,.8f,.7f),.84f,1)), 1_200_000_000L)
        assertEquals(first.single().trackId, moved.single().trackId)
        assertEquals(first.single().trackId, two[0].trackId)
        assertEquals(2L, two[1].trackId)
        PersonTrackAssociator.reset()
    }

    @Test fun shortGapReassociatesButExpiredTrackGetsNewId() {
        PersonTrackAssociator.reset()
        val box = NormalizedZone(.2f,.2f,.4f,.7f)
        val id = PersonTrackAssociator.update(listOf(AiPersonDetection(box,.9f,1)), 1_000_000_000L).single().trackId
        assertEquals(id, PersonTrackAssociator.update(listOf(AiPersonDetection(box,.9f,1)), 1_600_000_000L).single().trackId)
        val newId = PersonTrackAssociator.update(listOf(AiPersonDetection(box,.9f,1)), 2_400_000_000L).single().trackId
        assertEquals(2L, newId)
        PersonTrackAssociator.reset()
    }
}
