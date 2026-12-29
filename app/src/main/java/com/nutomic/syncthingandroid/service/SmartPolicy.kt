package com.nutomic.syncthingandroid.service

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
        private val RETRIES = longArrayOf(300_000L, 900_000L, 1_800_000L, MAX_RETRY)
    }

    enum class Phase { BLOCKED, SLEEP, BATCH, STARTING, RUNNING, VERIFY, STOPPING, BACKOFF }
    enum class Result { SUCCESS, PARTIAL, OFFLINE, BLOCKED, FAILED, CANCELLED }
    data class Saved(
        val pending: Boolean = true,
        val checked: Long = -1,
        val retry: Long = 0,
        val failures: Int = 0,
        val starts: List<Long> = emptyList(),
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
        starts.clear()
        starts.addAll(saved.starts.filter { it in 0..now && now - it < WINDOW }.sorted().takeLast(BUDGET))
    }

    fun save() = Saved(pending || requested, checked, retry, failures, starts.toList())

    fun battery(level: Int, scale: Int, charging: Boolean): Boolean {
        val valid = scale > 0 && level in 0..scale
        val threshold = (settings.minBattery + if (low) BATTERY_MARGIN else 0).coerceAtMost(100)
        low = !valid || level * 100L < threshold * scale.toLong()
        return !low || (charging && settings.allowCharging)
    }

    fun change() {
        val now = clock()
        generation++
        if (!pending && !requested) first = now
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
        val gate = maxOf(retry, budget, starts.lastOrNull()?.plus(MIN_RESTART) ?: 0L)
        phase = when {
            gate > now -> Phase.BACKOFF
            pending || periodic <= now -> Phase.BATCH
            else -> Phase.SLEEP
        }
        val next = maxOf(stableAt, gate, minOf(local, periodic))
        return if (improved && now < stableAt) minOf(stableAt, next) else next
    }

    fun start(cold: Boolean) {
        val now = clock()
        improved = false
        if (cold && !once) starts.addLast(now)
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
        progress = -1
        revision = -1
        invalidate()
        nextProbe = readyAt
    }

    /** A candidate is only committed by a second, fresh probe after the deadline. */
    fun observe(e: SmartEvidence, bridgeBusy: Boolean = false, failed: Boolean = false): Result? {
        val now = clock()
        if (e.progress != progress) {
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
        if (result == Result.SUCCESS) {
            failures = 0
            retry = 0
        } else if (result != Result.CANCELLED && result != Result.BLOCKED) {
            val interval = RETRIES[failures.coerceAtMost(RETRIES.lastIndex)]
            failures = (failures + 1).coerceAtMost(RETRIES.size)
            val delay = minOf(MAX_RETRY, interval + jitter())
            // A failed member of a mixed set cannot starve a healthy periodic check.
            retry = now + if (result == Result.PARTIAL) minOf(settings.intervalMs, delay) else delay
        }
        once = false
        first = -1
        invalidate()
        nextProbe = Long.MAX_VALUE
    }
}
