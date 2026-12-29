package com.nutomic.syncthingandroid.service

import kotlinx.serialization.Serializable

/** All times are elapsed milliseconds within one boot. The owner serializes calls on main. */
internal class SmartPolicy(
    settings: SmartPreferences,
    private val clock: () -> Long,
    private val jitter: () -> Long = { kotlin.random.Random.nextLong(15_001L) },
) {
    companion object {
        const val STABLE = 7_000L
        const val MAX_BATCH = 60_000L
        const val MIN_RESTART = 30_000L
        const val WINDOW = 900_000L
        const val BUDGET = 3
        const val START_TIMEOUT = 180_000L
        const val STALL = 900_000L
        const val BUSY_STALL = 3_600_000L
        const val BUSY_SAMPLE = 45_000L
        const val WAIT_SAMPLE = 30_000L
        const val EXPENSIVE = 45_000L
        const val MAX_RETRY = 3_600_000L
        const val BATTERY_MARGIN = 3
        const val SETTLE_MS = 1_500L
        const val MISSED_EVENT_MS = 9_000L
        const val MAX_RECHECKS = 3
        const val MAX_TARGETS = 256
        private val RETRIES = longArrayOf(300_000L, 900_000L, 1_800_000L, MAX_RETRY)
    }

    enum class Phase { BLOCKED, SLEEP, BATCH, STARTING, RUNNING, VERIFY, STOPPING, BACKOFF }
    enum class Result { SUCCESS, PARTIAL, OFFLINE, BLOCKED, FAILED, CANCELLED }
    @Serializable
    data class Retry(val failures: Int, val at: Long)
    data class Saved(
        val pending: Boolean = true,
        val checked: Long = -1,
        val retry: Long = 0,
        val failures: Int = 0,
        val starts: List<Long> = emptyList(),
        val partial: Boolean = false,
        val changed: Boolean = false,
        val targets: Map<String, Retry> = emptyMap(),
    )
    var phase = Phase.SLEEP
        private set
    var lastResult: Result? = null
        private set
    var generation = 0L
        private set
    var requested = false
        private set
    var once = false
        private set
    var pending = true
        private set
    var checked = -1L
        private set
    var retry = 0L
        private set
    private var failures = 0
    private var partial = false
    private val retries = linkedMapOf<String, Retry>()
    private var unresolved = emptySet<String>()
    private var opportunity = Long.MAX_VALUE
    private var rechecks = 0
    private var missed = Long.MAX_VALUE
    private var lastEarly = -1L
    private val starts = ArrayDeque<Long>()
    private var first = -1L
    private var last = -1L
    private var stableAt = -1L
    private var selectedWifi: Boolean? = null
    private var improved = false
    private var expensive = false
    private var progress = -1L
    private var progressAt = 0L
    private var readyAt = 0L
    private var revision = -1L
    private var candidate: Result? = null
    private var candidateSince = -1L
    private var low = false
    var nextProbe = Long.MAX_VALUE
        private set
    var settings: SmartPreferences = settings
        set(value) {
            if (field == value) return
            field = value
            candidate?.let { nextProbe = deadline(it) }
        }
    // Early samples never stand in for the final, absolute deadline.
    val wakeAt get() = minOf(nextProbe, opportunity, if (candidate == Result.OFFLINE) missed else Long.MAX_VALUE)
    val confirming get() = candidate == Result.SUCCESS || candidate == Result.PARTIAL

    fun peerHint(): Boolean {
        if (!requested || phase == Phase.STARTING || rechecks >= MAX_RECHECKS || opportunity != Long.MAX_VALUE)
            return false
        opportunity = maxOf(clock() + SETTLE_MS, lastEarly + 3_000L)
        return true
    }

    fun beginProbe() {
        val now = clock()
        if (opportunity <= now || (candidate == Result.OFFLINE && missed <= now)) {
            rechecks++
            lastEarly = now
            missed = Long.MAX_VALUE
            opportunity = Long.MAX_VALUE
        }
    }

    val verifying get() = candidate != null && nextProbe <= clock()
    val hold: Long get() = maxOf(settings.idleMs, when {
        expensive || starts.size >= 3 -> 300_000L
        starts.size >= 2 -> 180_000L
        else -> 0L
    })

    fun restore(saved: Saved) {
        val now = clock()
        pending = saved.pending
        checked = saved.checked.takeIf { it in 0..now } ?: -1L
        retry = saved.retry.coerceIn(0L, now + MAX_RETRY)
        failures = saved.failures.coerceIn(0, RETRIES.size)
        partial = saved.partial
        first = if (saved.changed) now else -1
        last = first
        retries.clear()
        saved.targets.entries.take(MAX_TARGETS).forEach { (key, value) ->
            retries[key] = Retry(value.failures.coerceIn(0, RETRIES.size), value.at.coerceIn(0, now + MAX_RETRY))
        }
        starts.clear()
        starts.addAll(saved.starts.filter { it in 0..now && now - it < WINDOW }.sorted().takeLast(BUDGET))
    }

    fun save() = Saved(pending || requested, checked, retry, failures, starts.toList(),
        partial, first >= 0 || partial && requested, retries.toMap())

    fun scopeChanged() {
        retries.clear()
        failures = 0
        retry = 0
        partial = false
    }

    fun battery(level: Int, scale: Int, charging: Boolean): Boolean {
        val valid = scale > 0 && level in 0..scale
        val threshold = (settings.minBattery + if (low) BATTERY_MARGIN else 0).coerceAtMost(100)
        low = !valid || level * 100L < threshold * scale.toLong()
        return !low || (charging && settings.allowCharging)
    }

    fun change() {
        val now = clock()
        generation++
        if (first < 0 && !requested) first = now
        pending = true
        last = now
        invalidate()
    }

    fun invalidate(activityOnly: Boolean = false) {
        // Reconnecting without any progress must not restart a failure deadline forever.
        // The final observation must still agree. New work/progress always resets the candidate.
        if (activityOnly && (candidate == Result.FAILED || candidate == Result.OFFLINE)) return
        if (candidate != null) nextProbe = minOf(nextProbe, clock() + WAIT_SAMPLE)
        candidate = null
        if (phase == Phase.VERIFY) phase = Phase.RUNNING
    }

    fun resample() {
        invalidate()
        nextProbe = clock() + WAIT_SAMPLE
    }

    fun manual() {
        if (once) return
        once = true
        change()
    }

    fun environment(allowed: Boolean, wifiCheck: Boolean) {
        if (!allowed) {
            improved = true
            selectedWifi = false
            stableAt = -1
            return
        }
        val joined = wifiCheck && selectedWifi == false
        selectedWifi = wifiCheck
        if (stableAt < 0 || joined) {
            stableAt = clock() + STABLE
            if (joined) {
                improved = true
                pending = true
                first = -1
            }
        }
    }

    /** Earliest legal automatic start. A pending remote check never waits for a quiet writer. */
    fun due(): Long {
        val now = clock()
        while (starts.isNotEmpty() && now - starts.first() >= WINDOW) starts.removeFirst()
        if (stableAt < 0) {
            phase = Phase.BLOCKED
            return Long.MAX_VALUE
        }
        if (once) return now
        if (improved && now >= stableAt) {
            retry = 0
            improved = false
        }
        val periodic = if (checked < 0) 0 else checked + settings.intervalMs
        val local = when {
            !pending -> Long.MAX_VALUE
            first < 0 -> 0
            else -> minOf(first + MAX_BATCH, last + settings.debounceMs)
        }
        val budget = if (starts.size >= BUDGET) starts.first() + WINDOW else 0
        // A partial result left at least one healthy share. Don't make a new photo
        // or its periodic check wait for an unrelated laptop. Global failures still gate all work.
        val gate = maxOf(if (partial) 0 else retry, budget, starts.lastOrNull()?.plus(MIN_RESTART) ?: 0L)
        phase = when {
            gate > now || partial && first < 0 && retry > now -> Phase.BACKOFF
            pending || periodic <= now -> Phase.BATCH
            else -> Phase.SLEEP
        }
        val dueWork = if (partial) minOf(if (first < 0) Long.MAX_VALUE else local, periodic, retry)
            else minOf(local, periodic)
        val next = maxOf(stableAt, gate, dueWork)
        return if (improved && now < stableAt) minOf(stableAt, next) else next
    }

    fun start(cold: Boolean) {
        val now = clock()
        improved = false
        if (cold && !once) starts.addLast(now)
        unresolved = emptySet()
        opportunity = Long.MAX_VALUE
        missed = Long.MAX_VALUE
        phase = Phase.STARTING
        requested = true
        pending = true
        expensive = false
        first = -1
        nextProbe = now + START_TIMEOUT
        invalidate()
    }

    fun ready(startCost: Long) {
        phase = Phase.RUNNING
        expensive = startCost >= EXPENSIVE
        readyAt = clock()
        progressAt = readyAt
        rechecks = 0
        lastEarly = -1
        missed = readyAt + MISSED_EVENT_MS
        progress = -1
        revision = -1
        invalidate()
        nextProbe = readyAt
    }

    /** A candidate is only committed by a second, fresh probe after the deadline. */
    fun observe(e: SmartEvidence, bridgeBusy: Boolean = false, failed: Boolean = false): Result? {
        val now = clock()
        unresolved = e.unresolved
        if (e.progress != progress) {
            // A stream of index updates is progress, not a new probe budget.
            if (e.progress > 0) progressAt = now
            progress = e.progress
            invalidate()
        }
        if (revision != e.revision) {
            revision = e.revision
            invalidate(activityOnly = true)
        }
        val state = e.state
        val active = state == SmartEvidence.State.ACTIVE || bridgeBusy
        if (active && now - readyAt >= EXPENSIVE) expensive = true
        val result = when {
            active -> if (now - progressAt >= BUSY_STALL) Result.FAILED else null
            state == SmartEvidence.State.COMPLETE -> if (failed) Result.PARTIAL else Result.SUCCESS
            state == SmartEvidence.State.PARTIAL -> Result.PARTIAL
            state == SmartEvidence.State.OFFLINE -> Result.OFFLINE
            state == SmartEvidence.State.EMPTY -> Result.BLOCKED
            state == SmartEvidence.State.FAILED -> Result.FAILED
            now - progressAt >= STALL -> Result.FAILED
            else -> null
        }
        if (result == null) {
            invalidate()
            nextProbe = now + if (active) BUSY_SAMPLE else WAIT_SAMPLE
            return null
        }
        if (result == Result.SUCCESS || result == Result.PARTIAL) {
            opportunity = Long.MAX_VALUE
            missed = Long.MAX_VALUE
        }
        if (candidate == result && now >= nextProbe && now > candidateSince) return result
        if (candidate != result) {
            candidate = result
            candidateSince = now
        }
        phase = Phase.VERIFY
        nextProbe = deadline(result)
        return null
    }

    private fun deadline(result: Result) = when (result) {
        Result.SUCCESS, Result.PARTIAL -> candidateSince + hold
        Result.OFFLINE -> maxOf(progressAt + settings.offlineMs, candidateSince + 1_000)
        Result.FAILED, Result.BLOCKED -> candidateSince + WAIT_SAMPLE
        else -> error("unexpected result")
    }

    fun finish(result: Result) {
        val now = clock()
        lastResult = result
        requested = false
        phase = Phase.STOPPING
        pending = result != Result.SUCCESS
        if (result == Result.SUCCESS || result == Result.PARTIAL) checked = now
        partial = result == Result.PARTIAL
        if (result == Result.SUCCESS) {
            retries.clear()
            failures = 0
            retry = 0
        } else if ((partial || result == Result.OFFLINE) && unresolved.isNotEmpty()) {
            // Refresh only failures actually due this session. Early work on a healthy
            // peer cannot push a sleeping peer's deadline out over and over.
            retries.keys.retainAll(unresolved)
            for (key in unresolved.take(MAX_TARGETS)) {
                if (key !in retries && retries.size >= MAX_TARGETS) continue
                val previous = retries[key]
                if (previous != null && previous.at > now) continue
                val attempt = (previous?.failures ?: 0).coerceAtMost(RETRIES.lastIndex)
                retries[key] = Retry(attempt + 1, now + minOf(MAX_RETRY, RETRIES[attempt] + jitter()))
            }
            failures = retries.values.maxOf { it.failures }
            retry = retries.values.minOf { it.at }
        } else if (result != Result.CANCELLED && result != Result.BLOCKED) {
            val interval = RETRIES[failures.coerceAtMost(RETRIES.lastIndex)]
            failures = (failures + 1).coerceAtMost(RETRIES.size)
            val delay = minOf(MAX_RETRY, interval + jitter())
            // A failed member of a mixed set cannot starve a healthy periodic check.
            retry = now + if (result == Result.PARTIAL) minOf(settings.intervalMs, delay) else delay
        }
        opportunity = Long.MAX_VALUE
        missed = Long.MAX_VALUE
        once = false
        first = -1
        invalidate()
        nextProbe = Long.MAX_VALUE
    }
}
