package com.nutomic.syncthingandroid.service

import com.nutomic.syncthingandroid.service.SmartEvidence.State
import com.nutomic.syncthingandroid.service.SmartPolicy.Phase
import com.nutomic.syncthingandroid.service.SmartPolicy.Result
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A virtual clock, one replaceable deadline and a fake core. No Android timers or sleeps. */
class SmartPolicyTest {
    private class Rig {
        var time = 0L
        val policy = SmartPolicy(SmartPreferences(enabled = true), { time }, { 0L })
        val starts = mutableListOf<Long>()
        val stops = mutableListOf<Result>()
        val writes = mutableListOf<SmartPolicy.Saved>()
        var held = false

        init {
            policy.environment(allowed = true, wifiCheck = true)
        }

        fun persist() {
            val entry = policy.save()
            if (entry != writes.lastOrNull()) writes += entry
        }

        fun tick() {
            if (policy.requested || policy.due() > time) return
            check(!held)
            held = true
            starts += time
            policy.start(cold = true)
            persist()
        }

        fun launch(cost: Long = 0) {
            time = maxOf(time, policy.due())
            tick()
            check(held)
            time += cost
            policy.ready(cost)
        }

        fun probe(state: State, progress: Long = 0, revision: Long = 0) {
            check(held)
            val final = policy.verifying
            val result = policy.observe(SmartEvidence(state, revision, progress)) ?: return
            check(final)
            stops += result
            policy.finish(result)
            held = false
            persist()
        }

        fun cycle(state: State = State.COMPLETE) {
            launch()
            probe(state)
            time = policy.nextProbe
            probe(state)
            check(!held)
        }
    }

    @Test
    fun thousandEventsAndTileClicksShareOneCoreUntilNewIdleDeadline() = with(Rig()) {
        policy.restore(SmartPolicy.Saved(pending = false, checked = 0))
        repeat(1000) {
            time += 10
            policy.change()
            policy.environment(true, true)
            persist()
            tick()
        }
        assertTrue(starts.isEmpty())
        assertEquals(1, writes.size)
        assertEquals(25_000L, policy.due())
        repeat(12) {
            policy.manual()
            tick()
        }
        assertEquals(1001L, policy.generation)
        assertEquals(1, starts.size)
        policy.ready(0)
        probe(State.COMPLETE)
        val staleStop = policy.nextProbe
        time = staleStop - 1000
        policy.change()
        assertEquals(Phase.RUNNING, policy.phase)
        time = staleStop
        assertFalse(policy.verifying)
        probe(State.COMPLETE)
        assertTrue(stops.isEmpty())
        time += 60_000
        probe(State.COMPLETE)
        assertEquals(listOf(Result.SUCCESS), stops)
        assertEquals(1, starts.size)
        assertFalse(held || policy.pending || policy.once)
    }

    @Test
    fun continuousWriterCannotDelayFirstStartOrOverdueRemoteCheck() = with(Rig()) {
        policy.restore(SmartPolicy.Saved(pending = false, checked = 0))
        for (second in 0..100) {
            time = second * 1000L
            policy.change()
            tick()
        }
        assertEquals(listOf(60_000L), starts)
        assertEquals(Phase.STARTING, policy.phase)
        assertEquals(240_000L, policy.nextProbe)
        time = policy.nextProbe
        policy.finish(Result.FAILED)
        assertTrue(policy.pending)
        assertEquals(0L, policy.checked)
        assertEquals(time + 300_000L, policy.due())
        val restored = Rig()
        restored.policy.restore(SmartPolicy.Saved(pending = false, checked = 0))
        restored.time = 1_799_999L
        restored.policy.change()
        assertEquals(1_800_000L, restored.policy.due())
    }

    @Test
    fun budgetExtendsHoldAndManualBypassDoesNotReplenishAutomaticStarts() = with(Rig()) {
        val holds = mutableListOf<Long>()
        repeat(3) {
            cycle()
            holds += time - starts.last()
            policy.change()
        }
        assertEquals(listOf(60_000L, 180_000L, 300_000L), holds)
        val budgetAt = starts.first() + SmartPolicy.WINDOW
        assertEquals(budgetAt, policy.due())
        val budget = policy.save().starts
        policy.manual()
        cycle()
        assertEquals(budget, policy.save().starts)
        policy.change()
        assertEquals(budgetAt, policy.due())
        cycle()
        assertEquals(budgetAt, starts.last())
        assertFalse(policy.pending)
        time += SmartPolicy.WINDOW
        policy.change()
        cycle()
        assertEquals(60_000L, time - starts.last())
    }

    @Test
    fun restoredCheckAndSelectedNetworkAreMergedWithoutRepeatedRetryReset() = with(Rig()) {
        policy.restore(SmartPolicy.Saved(pending = false, checked = 0))
        policy.environment(false, false)
        assertEquals(Long.MAX_VALUE, policy.due())
        time = 80_000
        policy.environment(true, true)
        repeat(6) {
            time += 1000
            policy.environment(true, true)
            tick()
        }
        assertTrue(starts.isEmpty())
        cycle(State.OFFLINE)
        assertEquals(listOf(87_000L), starts)
        assertEquals(207_000L, time)
        assertTrue(policy.pending)
        repeat(50) {
            policy.environment(true, true)
            assertEquals(507_000L, policy.due())
        }
        policy.environment(false, false)
        policy.environment(true, true)
        cycle()
        assertEquals(listOf(87_000L, 214_000L), starts)
        assertFalse(policy.pending)
        repeat(50) {
            policy.environment(true, true)
            tick()
        }
        assertEquals(time + 1_800_000, policy.due())
        assertEquals(2, starts.size)
    }

    @Test
    fun batteryUsesScaleHysteresisAndChargingOverride() = with(Rig().policy) {
        assertTrue(battery(40, 200, false))
        assertFalse(battery(39, 200, false))
        assertFalse(battery(45, 200, false))
        assertTrue(battery(39, 200, true))
        assertFalse(battery(40, 200, false))
        assertTrue(battery(46, 200, false))
        assertFalse(battery(-1, 100, false))
        assertFalse(battery(1, 0, false))
        settings = settings.copy(minBattery = 99, allowCharging = false)
        assertFalse(battery(98, 100, true))
        assertTrue(battery(Int.MAX_VALUE, Int.MAX_VALUE, false))
        assertFalse(battery(101, 100, false))
    }

    @Test
    fun offlineStartsAtReadinessAndSettingsChangesAdjustCandidateBeforeFinalProbe() = with(Rig()) {
        launch(cost = 15_000L)
        val ready = time
        time += 29_000L
        probe(State.OFFLINE)
        assertEquals(ready + 120_000L, policy.nextProbe)
        time = policy.nextProbe
        policy.settings = policy.settings.copy(offlineMs = 180_000L)
        probe(State.OFFLINE)
        assertTrue(stops.isEmpty())
        assertEquals(ready + 180_000L, policy.nextProbe)
        probe(State.COMPLETE)
        time = policy.nextProbe
        policy.settings = policy.settings.copy(idleMs = 120_000L)
        probe(State.COMPLETE)
        assertTrue(stops.isEmpty())
        time += 60_000
        probe(State.COMPLETE)
        assertEquals(listOf(Result.SUCCESS), stops)
    }

    @Test
    fun slowTransfersAndLongScansWaitForProgressThenVerifyStalls() = with(Rig()) {
        launch(cost = SmartPolicy.EXPENSIVE)
        repeat(180) { sample ->
            probe(State.ACTIVE, sample.toLong())
            time = policy.nextProbe
        }
        assertTrue(time > 2 * SmartPolicy.BUSY_STALL)
        assertTrue(stops.isEmpty())
        assertEquals(300_000L, policy.hold)
        time += SmartPolicy.BUSY_STALL
        probe(State.ACTIVE, 179)
        assertTrue(stops.isEmpty())
        time = policy.nextProbe
        probe(State.ACTIVE, 180)
        assertTrue(stops.isEmpty())
        time += SmartPolicy.BUSY_STALL
        probe(State.ACTIVE, 180)
        time = policy.nextProbe
        probe(State.ACTIVE, 180)
        assertEquals(listOf(Result.FAILED), stops)
        assertTrue(policy.pending)
    }

    @Test
    fun reconnectsWithoutProgressCannotExtendStallForever() = with(Rig()) {
        launch()
        probe(State.WAITING)
        time += SmartPolicy.STALL
        probe(State.WAITING, revision = 1)
        repeat(8) { policy.invalidate(activityOnly = true) }
        time = policy.nextProbe
        probe(State.WAITING, revision = 9)
        assertEquals(listOf(Result.FAILED), stops)
        assertTrue(policy.pending)
        assertEquals(-1L, policy.checked)
    }

    @Test
    fun failedBridgeNeverTurnsACompleteRestResponseIntoSuccess() = with(Rig()) {
        launch()
        val complete = SmartEvidence(State.COMPLETE)
        assertNull(policy.observe(complete, bridgeBusy = true))
        assertEquals(Phase.RUNNING, policy.phase)
        time = policy.nextProbe
        assertNull(policy.observe(complete, failed = true))
        time = policy.nextProbe
        assertEquals(Result.PARTIAL, policy.observe(complete, failed = true))
        policy.finish(Result.PARTIAL)
        assertTrue(policy.pending)
        assertEquals(time, policy.checked)
    }

    @Test
    fun recoveryKeepsPendingButDiscardsProcessStateAndInvalidTimestamps() = with(Rig()) {
        launch()
        policy.manual()
        val restored = Rig().policy
        restored.restore(policy.save())
        assertTrue(restored.pending)
        assertFalse(restored.once || restored.requested || restored.verifying)
        assertEquals(Long.MAX_VALUE, restored.nextProbe)
        restored.restore(SmartPolicy.Saved(true, Long.MAX_VALUE, Long.MAX_VALUE, Int.MAX_VALUE,
            listOf(-1L, Long.MAX_VALUE)))
        assertTrue(restored.save().starts.isEmpty())
        assertEquals(-1L, restored.checked)
        assertEquals(SmartPolicy.MAX_RETRY, restored.due())
    }

    @Test
    fun simulatedDayUsesOneDeadlineAndReleasesEverySession() = with(Rig()) {
        // Twenty-four hours on the injected clock. The peer is unreachable for three hours.
        val hour = 3_600_000L
        val day = 24 * hour
        val expectedRetries = listOf(5L, 15L, 30L, 60L, 60L)
        val retries = mutableListOf<Long>()
        var previous = -1L
        while (policy.due() < day) {
            val due = policy.due()
            assertTrue(due > previous)
            previous = due
            val offline = due in (3 * hour) until (6 * hour)
            cycle(if (offline) State.OFFLINE else State.COMPLETE)
            if (offline) {
                retries += (policy.due() - time) / 60_000L
                assertTrue(policy.pending)
            } else {
                assertEquals(time + 1_800_000L, policy.due())
            }
            assertFalse(held)
            assertEquals(Long.MAX_VALUE, policy.nextProbe)
        }
        time = day
        assertEquals(expectedRetries, retries)
        assertEquals(starts.size, stops.size)
        assertEquals(46, starts.size)
        for (start in starts) {
            assertTrue(starts.count { it >= start && it < start + SmartPolicy.WINDOW } <= SmartPolicy.BUDGET)
        }
        assertEquals(Result.SUCCESS, stops.last())
        assertFalse(policy.pending || policy.requested || held)
    }

    @Test fun newWorkAfterThreePartialRoundsIsNotBlockedBySleepingLaptop() = with(Rig()) {
        repeat(3) { cycle(State.PARTIAL) }
        assertEquals(time + 1_800_000L, policy.due())
        val before = policy.save()
        policy.restore(before)
        policy.change()
        assertEquals(time + 15_000L, policy.due())
        assertEquals(before.failures, policy.save().failures)
        assertEquals(before.retry, policy.save().retry)
    }


    @Test fun controlledHandshakeHasAnIndependentDeadlineAndFallback() = with(Rig()) {
        launch()
        val t0 = time
        probe(State.OFFLINE)
        assertEquals(t0 + 9_000L, policy.wakeAt)
        time += 3_000
        assertTrue(policy.peerHint())
        repeat(100) { assertFalse(policy.peerHint()) }
        time = policy.wakeAt
        assertEquals(t0 + 4_500L, time)
        assertFalse(policy.verifying)
        policy.beginProbe()
        probe(State.COMPLETE, revision = 1L)
        time = policy.wakeAt
        assertEquals(t0 + 64_500L, time)
        policy.beginProbe()
        probe(State.COMPLETE, revision = 1L)
        assertEquals(listOf(Result.SUCCESS), stops)
    }

    @Test fun spuriousReconnectsExhaustOnlyThreeEarlyProbesAndKeepOfflineDeadline() = with(Rig()) {
        launch()
        val t0 = time
        probe(State.OFFLINE)
        var reads = 1
        repeat(1200) {
            time += 100
            policy.invalidate(activityOnly = true)
            policy.peerHint()
            if (policy.wakeAt <= time) {
                reads++
                policy.beginProbe()
                probe(State.OFFLINE, revision = reads.toLong())
            }
        }
        assertEquals(5, reads)
        assertEquals(t0 + 120_000L, time)
        assertEquals(listOf(Result.OFFLINE), stops)
        assertEquals(time + 300_000L, policy.due())
    }

    @Test fun mixedFailuresSurviveRecreationAndHealthyStartsWithoutMovingTheDeadline() = with(Rig()) {
        val offline = SmartEvidence(State.PARTIAL, unresolved = setOf("shared-laptop", "work-laptop"))
        repeat(3) {
            launch()
            policy.observe(offline)
            time = policy.wakeAt
            assertEquals(Result.PARTIAL, policy.observe(offline))
            policy.finish(Result.PARTIAL)
            held = false
        }
        val old = policy.save()
        assertEquals(time + 1_800_000L, old.retry)
        assertEquals(2, old.targets.size)
        val restored = SmartPolicy(SmartPreferences(enabled = true), { time }, { 0L })
        restored.restore(old)
        restored.environment(true, true)
        repeat(1000) { restored.change() }
        assertEquals(time + 15_000, restored.due())
        time = restored.due()
        restored.start(true)
        restored.ready(0)
        restored.observe(offline)
        time = restored.wakeAt
        assertEquals(Result.PARTIAL, restored.observe(offline))
        restored.finish(Result.PARTIAL)
        assertEquals(old.targets, restored.save().targets)
        assertEquals(old.retry, restored.due())
        time = restored.due()
        restored.start(true)
        restored.ready(0)
        restored.observe(SmartEvidence(State.COMPLETE))
        time = restored.wakeAt
        assertEquals(Result.SUCCESS, restored.observe(SmartEvidence(State.COMPLETE)))
        restored.finish(Result.SUCCESS)
        assertFalse(restored.pending)
        assertTrue(restored.save().targets.isEmpty())
    }


    @Test fun handshakeBeforeFirstReadAndDuringReadSurvivesAnInconclusiveResponse() = with(Rig()) {
        launch()
        val start = time
        assertTrue(policy.peerHint())
        policy.beginProbe()
        assertFalse(policy.peerHint())
        probe(State.ACTIVE, revision = 1)
        assertTrue(policy.wakeAt in (start + 1)..(start + 5_000))
        time = policy.wakeAt
        policy.beginProbe()
        assertTrue(policy.peerHint())
        probe(State.OFFLINE, revision = 2)
        val due = time
        time = policy.wakeAt
        assertTrue(time in (due + 1)..(due + 5_000))
        policy.beginProbe()
        probe(State.COMPLETE, revision = 3)
        assertEquals(time + 60_000, policy.wakeAt)
    }


    @Test fun busyDayWithRecreationBatchesMissedChecksAndOfflineRetries() = with(Rig()) {
        val hour = 3_600_000L
        var writesSeen = 0
        var acknowledged = 0
        var opened = 0
        var probes = 0
        var readyAt = -1L
        var recovered = false
        // One fake main loop. Include a busy hour, a short burst with a lost
        // process, a three-hour outage, an unobserved remote update and recovery.
        for (second in 0 until 86_400) {
            time = second * 1000L
            val offline = time in 4 * hour until 7 * hour
            if (second in 3_600..7_199 || second in 14_400..14_450 || second in 25_200..25_205) {
                writesSeen++
                policy.change()
                persist()
            }
            if (second == 25_205) {
                // A healthy connection becomes available once. Repeated callbacks
                // during the same connection cannot grant a fresh budget.
                policy.environment(false, false)
            } else policy.environment(true, true)
            if (!held && !recovered && second >= 4_500 && policy.save().starts.isNotEmpty()) {
                val saved = policy.save()
                val deadline = policy.due()
                policy.restore(saved)
                assertEquals(deadline, policy.due())
                recovered = true
            }
            if (!held) {
                tick()
                if (held) {
                    opened++
                    readyAt = time
                    policy.ready(0)
                }
            }
            if (!held) continue
            if (time == readyAt + 3000L && !offline) policy.peerHint()
            if (time >= policy.wakeAt) {
                probes++
                policy.beginProbe()
                val available = !offline && time - readyAt >= 3000L
                probe(if (available) State.COMPLETE else State.OFFLINE,
                    revision = if (available) 1 else 0)
                if (!held && stops.last() == Result.SUCCESS) acknowledged = writesSeen
            }
        }
        assertTrue(recovered)
        assertTrue(stops.contains(Result.OFFLINE))
        assertEquals(starts.size, opened)
        assertEquals(starts.size, stops.size)
        assertTrue(starts.any { it in 8 * hour until 9 * hour })
        assertEquals(writesSeen, acknowledged)
        assertTrue(writes.size < writesSeen / 4)
        assertTrue(probes in opened * 2..opened * 6)
        assertTrue(starts.windowed(4).all { it.last() - it.first() >= SmartPolicy.WINDOW })
        assertFalse(held || policy.requested || policy.pending)
    }


    @Test fun advancingIndexDoesNotReplenishTheEarlyProbeBudget() = with(Rig()) {
        launch()
        val start = time
        probe(State.OFFLINE)
        var reads = 0
        for (tick in 1L..600L) {
            time = start + tick * 1000L
            if (tick % 3 == 0L) {
                policy.invalidate(activityOnly = true)
                policy.peerHint()
            }
            if (policy.wakeAt <= time) {
                reads++
                policy.beginProbe()
                probe(State.ACTIVE, progress = tick / 3, revision = tick)
            }
        }
        assertTrue("unbounded probe count $reads",
            reads in 1..(SmartPolicy.MAX_RECHECKS + 600_000L / SmartPolicy.BUSY_SAMPLE))
        assertTrue(stops.isEmpty())
    }

}
