package it.granvolpe.nativecameraspike

/** Scheduler choices exposed for controlled local A/B runs. */
enum class AiSchedulerMode(val label: String) {
    LEGACY_26("LEGACY 2.6"),
    ACCEPTED_ONLY("RATE GATE SU FRAME ACCETTATI"),
    LATEST_FRAME("LATEST FRAME · C")
}

data class AiAdmissionDecision(val accepted: Boolean, val reason: String, val nextLastAcceptedNs: Long)

/** Pure policy used by tests and the live admission gate. Time values must share one monotonic clock. */
object AiSchedulerPolicy {
    fun admit(mode: AiSchedulerMode, nowNs: Long, lastAcceptedNs: Long, intervalNs: Long,
              workerBusy: Boolean): AiAdmissionDecision {
        require(nowNs >= 0L && lastAcceptedNs >= 0L && intervalNs > 0L)
        if (nowNs - lastAcceptedNs < intervalNs)
            return AiAdmissionDecision(false, "rate", lastAcceptedNs)
        if (workerBusy) {
            return AiAdmissionDecision(false, "busy", if (mode == AiSchedulerMode.LEGACY_26) nowNs else lastAcceptedNs)
        }
        return AiAdmissionDecision(true, "accepted", nowNs)
    }
}

/** One owned pending frame at most; replacing it returns the old value for immediate release. */
class LatestFrameSlot<T> {
    private var pending: T? = null
    @Synchronized fun replace(value: T): T? { val old = pending; pending = value; return old }
    @Synchronized fun take(): T? { val value = pending; pending = null; return value }
    @Synchronized fun clear(): T? { val value = pending; pending = null; return value }
    @Synchronized fun hasPending(): Boolean = pending != null
}
