package it.granvolpe.nativecameraspike

/** External COCO category ID; tensor-specific indices stay inside detector adapters. */
object PersonDetectionConstants {
    const val PERSON_COCO_CATEGORY_ID = 1
}

data class AiPersonDetection(
    val bounds: NormalizedZone,
    val confidence: Float,
    val classId: Int,
    val trackId: Long = 0,
    val predicted: Boolean = false,
    val state: AiTrackState = AiTrackState.TENTATIVE,
    val trajectory: List<NormalizedPoint> = emptyList(),
    val velocityX: Float = 0f,
    val velocityY: Float = 0f,
    val sourceReference: NormalizedPoint? = null,
    val stableReference: NormalizedPoint? = null,
    val referenceAnomaly: String? = null,
)
