package it.granvolpe.nativecameraspike

data class TrialPresetOptions(val durationSeconds:Int=30,val colorFps:Int=15) {
    init { require(durationSeconds in setOf(30,60,120)); require(colorFps in setOf(10,15,30)) }
    fun estimate()=ReplayRecordingEstimate.calculate(durationSeconds,15,colorFps=colorFps,includeColor=true)
}

object TrialPresetPolicy {
    fun preserveOperatorGeometry(preset:MotionConfig,current:MotionConfig)=preset.copy(
        zone=current.zone,finishLine=current.finishLine,crossingMode=CrossingMode.VALID_DIRECTION,direction=MotionDirection.BOTH)

    fun longestSustainableDuration(freeBytes:Long,colorFps:Int,marginBytes:Long=32L*1024*1024):Int {
        require(colorFps in setOf(10,15,30)); require(freeBytes>=0)
        return listOf(120,60,30).firstOrNull { seconds ->
            val estimate=ReplayRecordingEstimate.calculate(seconds,15,colorFps=colorFps,includeColor=true)
            estimate.totalBytes<=REPLAY_RECORDER_MAX_BYTES && estimate.totalBytes+marginBytes<=freeBytes
        } ?: 0
    }
}

object CompleteSessionArchivePolicy {
    val requiredEntries=setOf("session.json","replay/manifest.json","replay/configuration.json","replay/frames_y.bin",
        "replay/frame_index.bin","replay/detections.jsonl","replay/tracking.jsonl","replay/crossings.jsonl")
    fun missingEntries(entries:Set<String>,includeColor:Boolean):Set<String> =
        (requiredEntries+(if(includeColor)setOf("replay/frames_color_i420.bin","replay/color_index.jsonl") else emptySet()))-entries
}

data class ColorSampleDecision(val eligible:Boolean,val skippedDeadlines:Long,val nextDeadlineNs:Long)

/** Monotonic cumulative-deadline sampling. One input frame can satisfy at most one deadline. */
class CumulativeColorSampler(private val intervalNs:Long) {
    init { require(intervalNs>0L) }
    private var nextDeadlineNs=Long.MIN_VALUE
    @Synchronized fun sample(nowNs:Long):ColorSampleDecision {
        require(nowNs>=0L)
        if(nextDeadlineNs==Long.MIN_VALUE) {
            nextDeadlineNs=nowNs+intervalNs
            return ColorSampleDecision(true,0,nextDeadlineNs)
        }
        if(nowNs<nextDeadlineNs) return ColorSampleDecision(false,0,nextDeadlineNs)
        val due=((nowNs-nextDeadlineNs)/intervalNs)+1L
        nextDeadlineNs+=due*intervalNs
        return ColorSampleDecision(true,due-1,nextDeadlineNs)
    }
    @Synchronized fun reset() { nextDeadlineNs=Long.MIN_VALUE }
}
