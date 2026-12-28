package it.granvolpe.nativecameraspike

enum class ArrivalCue { CONFIRMED, REVIEW, REVERSE, PERSON_ONLY }
fun interface ArrivalCueSink { fun play(doubleBeep:Boolean, volumePercent:Int) }

/** Deduplicates by logical crossing event ID, independently of frames and playback latency. */
class ArrivalCueRouter(private val sink:ArrivalCueSink) {
    @Volatile var enabled:Boolean=true
    @Volatile var doubleBeepEnabled:Boolean=true
    @Volatile var volumePercent:Int=70
    private val emitted=HashSet<Long>()
    @Synchronized fun emit(eventId:Long,cue:ArrivalCue):Boolean {
        if(!enabled || cue==ArrivalCue.REVERSE || cue==ArrivalCue.PERSON_ONLY) return false
        if(!emitted.add(eventId)) return false
        sink.play(cue==ArrivalCue.REVIEW && doubleBeepEnabled,volumePercent.coerceIn(0,100))
        return true
    }
    @Synchronized fun reset(){emitted.clear()}
}
