package it.granvolpe.nativecameraspike

import java.util.ArrayDeque

enum class AcquisitionHealthState { STOPPED, WARMING, GREEN, YELLOW, RED, STALLED }

data class AcquisitionHealthTransition(
    val elapsedSinceStartNs: Long,
    val state: AcquisitionHealthState,
    val measuredFps: Double,
)

data class AcquisitionHealthSnapshot(
    val active: Boolean,
    val state: AcquisitionHealthState,
    val targetFps: Int,
    val measuredFps: Double,
    val minimumFps: Double,
    val lastCallbackAgeNs: Long?,
    val degradedDurationNs: Long,
    val stallCount: Int,
    val eventsDuringDegraded: Long,
    val transitions: List<AcquisitionHealthTransition>,
)

/** Monotonic, windowed acquisition watchdog. It never requests a camera rebind. */
class AcquisitionHealthMonitor(
    private val warmupNs: Long = 2_000_000_000L,
    private val windowNs: Long = 3_000_000_000L,
    private val degradedHoldNs: Long = 3_000_000_000L,
    private val recoveryHoldNs: Long = 2_000_000_000L,
    private val stallNs: Long = 1_000_000_000L,
) {
    private val callbacks = ArrayDeque<Long>()
    private val transitions = ArrayList<AcquisitionHealthTransition>()
    private var startedNs = 0L
    private var lastCallbackNs = 0L
    private var targetFps = 30
    private var active = false
    private var state = AcquisitionHealthState.STOPPED
    private var candidate = AcquisitionHealthState.WARMING
    private var candidateSinceNs = 0L
    private var measuredFps = 0.0
    private var minimumFps = Double.POSITIVE_INFINITY
    private var degradedSinceNs = 0L
    private var degradedTotalNs = 0L
    private var stallCount = 0
    private var eventsDuringDegraded = 0L

    @Synchronized
    fun start(nowNs: Long, targetFps: Int = 30) {
        require(nowNs >= 0 && targetFps > 0)
        callbacks.clear()
        transitions.clear()
        startedNs = nowNs
        lastCallbackNs = 0L
        this.targetFps = targetFps
        active = true
        state = AcquisitionHealthState.WARMING
        candidate = AcquisitionHealthState.WARMING
        candidateSinceNs = nowNs
        measuredFps = 0.0
        minimumFps = Double.POSITIVE_INFINITY
        degradedSinceNs = 0L
        degradedTotalNs = 0L
        stallCount = 0
        eventsDuringDegraded = 0L
    }

    @Synchronized
    fun onCallback(nowNs: Long): AcquisitionHealthSnapshot {
        if (!active) return snapshot(nowNs)
        if (nowNs >= startedNs && (lastCallbackNs == 0L || nowNs >= lastCallbackNs)) {
            callbacks.addLast(nowNs)
            lastCallbackNs = nowNs
            while (callbacks.size > 512) callbacks.removeFirst()
        }
        return poll(nowNs)
    }

    @Synchronized
    fun poll(nowNs: Long): AcquisitionHealthSnapshot {
        if (!active) return snapshot(nowNs)
        if (nowNs - startedNs < warmupNs) return snapshot(nowNs)
        if (lastCallbackNs == 0L || nowNs - lastCallbackNs >= stallNs) {
            measuredFps = 0.0
            minimumFps = 0.0
            transition(AcquisitionHealthState.STALLED, nowNs)
            return snapshot(nowNs)
        }

        // Warm-up gates state transitions, but the rolling rate must include
        // the real elapsed interval since acquisition started. Anchoring the
        // denominator at start + warm-up made the first post-warm-up samples
        // divide by a near-zero interval and report a false low FPS minimum.
        val windowStart = maxOf(startedNs, nowNs - windowNs)
        while (callbacks.size > 1 && callbacks.elementAt(1) < windowStart) callbacks.removeFirst()
        val seconds = ((nowNs - windowStart).coerceAtLeast(1L)).toDouble() / 1e9
        measuredFps = callbacks.count { it >= windowStart }.toDouble() / seconds
        minimumFps = minOf(minimumFps, measuredFps)
        val desired = when {
            measuredFps < 15.0 -> AcquisitionHealthState.RED
            measuredFps < 24.0 -> AcquisitionHealthState.YELLOW
            else -> AcquisitionHealthState.GREEN
        }
        if (desired != candidate) {
            candidate = desired
            candidateSinceNs = nowNs
        }
        val hold = when {
            state == AcquisitionHealthState.WARMING -> degradedHoldNs
            state == AcquisitionHealthState.STALLED -> recoveryHoldNs
            desired.ordinal > state.ordinal -> degradedHoldNs
            else -> recoveryHoldNs
        }
        if (desired != state && nowNs - candidateSinceNs >= hold) transition(desired, nowNs)
        return snapshot(nowNs)
    }

    @Synchronized
    fun noteCrossing(nowNs: Long) {
        if (!active) return
        poll(nowNs)
        if (state == AcquisitionHealthState.YELLOW || state == AcquisitionHealthState.RED || state == AcquisitionHealthState.STALLED) {
            eventsDuringDegraded++
        }
    }

    @Synchronized
    fun stop(nowNs: Long): AcquisitionHealthSnapshot {
        if (active) {
            active = false
            transition(AcquisitionHealthState.STOPPED, nowNs)
        }
        return snapshot(nowNs)
    }

    @Synchronized
    fun snapshot(nowNs: Long): AcquisitionHealthSnapshot {
        val degradedNow = if (active && isDegraded(state) && degradedSinceNs > 0L) (nowNs - degradedSinceNs).coerceAtLeast(0L) else 0L
        return AcquisitionHealthSnapshot(
            active, state, targetFps, measuredFps,
            if (minimumFps.isFinite()) minimumFps else 0.0,
            if (lastCallbackNs > 0L) (nowNs - lastCallbackNs).coerceAtLeast(0L) else null,
            degradedTotalNs + degradedNow, stallCount, eventsDuringDegraded, transitions.toList(),
        )
    }

    private fun transition(next: AcquisitionHealthState, nowNs: Long) {
        if (next == state) return
        if (isDegraded(state) && degradedSinceNs > 0L) {
            degradedTotalNs += (nowNs - degradedSinceNs).coerceAtLeast(0L)
            degradedSinceNs = 0L
        }
        if (next == AcquisitionHealthState.STALLED) stallCount++
        if (isDegraded(next)) degradedSinceNs = nowNs
        state = next
        transitions += AcquisitionHealthTransition((nowNs - startedNs).coerceAtLeast(0L), next, measuredFps)
    }

    private fun isDegraded(value: AcquisitionHealthState) =
        value == AcquisitionHealthState.YELLOW || value == AcquisitionHealthState.RED || value == AcquisitionHealthState.STALLED
}
