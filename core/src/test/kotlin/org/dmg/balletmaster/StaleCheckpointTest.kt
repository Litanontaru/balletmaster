package org.dmg.balletmaster

import org.dmg.balletmaster.context.CallContextManager
import org.dmg.balletmaster.context.LeasePolicy
import org.dmg.balletmaster.context.TechStatus
import org.dmg.balletmaster.context.TestTimeSource
import org.dmg.balletmaster.store.InMemoryStore
import org.dmg.balletmaster.store.Store
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

class StaleCheckpointTest {

    enum class Steps : StepId {
        STEP_A,
        STEP_B,
        STEP_C
    }

    @Test
    fun checkpointSucceedsStrictlyBeforeDeadlineAndRejectsAtExactDeadline() {
        val store = InMemoryStore()
        val callContextManager = CallContextManager()
        val timeSource = TestTimeSource(initialMillis = 10_000L, initialNanos = 5_000_000_000L)
        val balletMaster = BalletMaster(store, callContextManager, timeSource = timeSource)

        // Case 1: 1 nanosecond before deadline -> accepted and persisted
        callContextManager.store("staleBoundaryOp", "before", isReplay = false, attempt = 0)
        val beforeResult = try {
            balletMaster.start()
                .step(Steps.STEP_A)
                .lease(LeasePolicy.MIN_LEASE)
                .map { _, _ ->
                    timeSource.advanceNanos(LeasePolicy.MIN_LEASE * 1_000_000L - 1L)
                    "saved-in-time"
                }
                .checkPoint()
                .execute()
        } finally {
            callContextManager.clear()
        }

        assertEquals(Try.success("saved-in-time"), beforeResult)
        assertEquals(
            mapOf("status" to "SUCCESS", "payload" to "\"saved-in-time\""),
            store.getFields("{staleBoundaryOp:before:0}::STEP_A:output").getOrThrow()
        )

        // Case 2: exact deadlineNanos -> refused as STALE without writing output
        timeSource.setWallMillis(20_000L)
        timeSource.setMonoNanos(10_000_000_000L)
        val outputWriteCalls = AtomicInteger(0)
        val trackingStore = object : Store by store {
            override fun setFields(key: String, fields: Map<String, String>): Result<Boolean> {
                if (key.endsWith(":output")) outputWriteCalls.incrementAndGet()
                return store.setFields(key, fields)
            }
        }
        val trackingBalletMaster = BalletMaster(trackingStore, callContextManager, timeSource = timeSource)

        callContextManager.store("staleBoundaryOp", "exact", isReplay = false, attempt = 0)
        val exactResult = try {
            trackingBalletMaster.start()
                .step(Steps.STEP_A)
                .lease(LeasePolicy.MIN_LEASE)
                .map { _, _ ->
                    timeSource.advanceMillis(LeasePolicy.MIN_LEASE)
                    "expired-at-deadline"
                }
                .checkPoint()
                .execute()
        } finally {
            callContextManager.clear()
        }

        assertEquals(Try.state<String>(TechStatus.STALE), exactResult)
        assertEquals(0, outputWriteCalls.get(), "Expired checkpoint must not attempt Store output write")
        assertNull(store.getFields("{staleBoundaryOp:exact:0}::STEP_A:output").getOrThrow())
        assertNull(store.getLong("{staleBoundaryOp:exact:0}::STEP_A:timeout").getOrThrow())
    }

    @Test
    fun staleWithoutCompetitorStopsChainAndAllowsReplayFromLastCheckpoint() {
        val store = InMemoryStore()
        val callContextManager = CallContextManager()
        val timeSource = TestTimeSource(initialMillis = 10_000L)
        val balletMaster = BalletMaster(store, callContextManager, timeSource = timeSource)

        val stepACount = AtomicInteger(0)
        val stepBCount = AtomicInteger(0)
        val stepCCount = AtomicInteger(0)

        callContextManager.store("staleChainOp", "op-1", isReplay = false, attempt = 0)
        val firstRun = try {
            balletMaster.start()
                .step(Steps.STEP_A)
                .lease(LeasePolicy.MIN_LEASE)
                .map { _, _ ->
                    stepACount.incrementAndGet()
                    "A-ok"
                }
                .checkPoint()
                .step(Steps.STEP_B)
                .lease(LeasePolicy.MIN_LEASE)
                .map { _, input ->
                    stepBCount.incrementAndGet()
                    // Advance past STEP_B's deadline without any competing worker
                    timeSource.advanceMillis(LeasePolicy.MIN_LEASE + 250L)
                    "$input->B-slow"
                }
                .checkPoint()
                .step(Steps.STEP_C)
                .map { _, input ->
                    stepCCount.incrementAndGet()
                    "$input->C-ok"
                }
                .checkPoint()
                .execute()
        } finally {
            callContextManager.clear()
        }

        assertEquals(Try.state<String>(TechStatus.STALE), firstRun)
        assertEquals(1, stepACount.get())
        assertEquals(1, stepBCount.get())
        assertEquals(0, stepCCount.get(), "Subsequent steps must not run after STALE")
        assertEquals(
            mapOf("status" to "SUCCESS", "payload" to "\"A-ok\""),
            store.getFields("{staleChainOp:op-1:0}::STEP_A:output").getOrThrow()
        )
        assertNull(store.getFields("{staleChainOp:op-1:0}::STEP_B:output").getOrThrow())
        assertNull(store.getFields("{staleChainOp:op-1:0}::STEP_C:output").getOrThrow())

        // Replay (attempt = 1) restores STEP_A from checkpoint and executes STEP_B and STEP_C fresh
        callContextManager.store("staleChainOp", "op-1", isReplay = true, attempt = 0)
        val replayRun = try {
            balletMaster.start()
                .step(Steps.STEP_A)
                .lease(LeasePolicy.MIN_LEASE)
                .map { _, _ ->
                    stepACount.incrementAndGet()
                    "A-should-not-rerun"
                }
                .checkPoint()
                .step(Steps.STEP_B)
                .lease(LeasePolicy.MIN_LEASE)
                .map { _, input ->
                    stepBCount.incrementAndGet()
                    "$input->B-recovered"
                }
                .checkPoint()
                .step(Steps.STEP_C)
                .map { _, input ->
                    stepCCount.incrementAndGet()
                    "$input->C-ok"
                }
                .checkPoint()
                .execute()
        } finally {
            callContextManager.clear()
        }

        assertEquals(Try.success("A-ok->B-recovered->C-ok"), replayRun)
        assertEquals(1, stepACount.get(), "STEP_A must be replayed from attempt 0 checkpoint")
        assertEquals(2, stepBCount.get(), "STEP_B must re-execute because attempt 0 did not checkpoint it")
        assertEquals(1, stepCCount.get())
    }

    @Test
    fun staleTakesPrecedenceOverFailureAtCheckpointWithoutPersistingFailure() {
        val store = InMemoryStore()
        val callContextManager = CallContextManager()
        val timeSource = TestTimeSource(initialMillis = 10_000L)
        val balletMaster = BalletMaster(store, callContextManager, timeSource = timeSource)

        val attempts = AtomicInteger(0)

        callContextManager.store("staleFailOp", "f-1", isReplay = false, attempt = 0)
        val firstRun = try {
            balletMaster.start()
                .step(Steps.STEP_A)
                .lease(LeasePolicy.MIN_LEASE)
                .map { _, _ ->
                    attempts.incrementAndGet()
                    timeSource.advanceMillis(LeasePolicy.MIN_LEASE + 50L)
                    throw IllegalStateException("downstream timeout")
                }
                .checkPoint()
                .execute()
        } finally {
            callContextManager.clear()
        }

        assertEquals(Try.state<String>(TechStatus.STALE), firstRun)
        assertNull(
            store.getFields("{staleFailOp:f-1:0}::STEP_A:output").getOrThrow(),
            "Failure suppressed by STALE must not be persisted into output"
        )

        // Replay retries STEP_A instead of replaying a cached Failure
        callContextManager.store("staleFailOp", "f-1", isReplay = true, attempt = 0)
        val replayRun = try {
            balletMaster.start()
                .step(Steps.STEP_A)
                .lease(LeasePolicy.MIN_LEASE)
                .map { _, _ ->
                    attempts.incrementAndGet()
                    "recovered-ok"
                }
                .checkPoint()
                .execute()
        } finally {
            callContextManager.clear()
        }

        assertEquals(Try.success("recovered-ok"), replayRun)
        assertEquals(2, attempts.get())
    }

    @Test
    fun skipAndErrorBypassStaleCheckAtCheckpoint() {
        val delegate = InMemoryStore()
        val callContextManager = CallContextManager()
        val timeSource = TestTimeSource(initialMillis = 10_000L)

        // 1. Gate SKIP remains SKIP even if monotonic time jumped past deadline before checkpoint
        val balletMaster = BalletMaster(delegate, callContextManager, timeSource = timeSource)
        callContextManager.store("staleBypassOp", "gate-skip", isReplay = false, attempt = 0)
        val gateSkip = try {
            balletMaster.start()
                .step(Steps.STEP_A)
                .lease(LeasePolicy.MIN_LEASE)
                .gate { _, _ ->
                    timeSource.advanceMillis(LeasePolicy.MIN_LEASE + 100L)
                    false
                }
                .map { _, _ -> "never" }
                .checkPoint()
                .execute()
        } finally {
            callContextManager.clear()
        }
        assertEquals(Try.state<String>(TechStatus.SKIP), gateSkip)

        // 2. Idempotent SKIP remains SKIP even if idempotencyGate Store call exceeded deadline
        delegate.setFields(
            "{staleBypassOp:idem-skip:0}::STEP_A:output",
            mapOf("status" to "SUCCESS", "payload" to "\"already-done\"")
        )
        val slowGateStore = object : Store by delegate {
            override fun exists(key: String): Result<Boolean> {
                if (key.endsWith(":output")) {
                    timeSource.advanceMillis(LeasePolicy.MIN_LEASE + 100L)
                }
                return delegate.exists(key)
            }
        }
        callContextManager.store("staleBypassOp", "idem-skip", isReplay = false, attempt = 0)
        val idemSkip = try {
            BalletMaster(slowGateStore, callContextManager, timeSource = timeSource)
                .start()
                .step(Steps.STEP_A)
                .lease(LeasePolicy.MIN_LEASE)
                .map { _, _ -> "never" }
                .checkPoint()
                .execute()
        } finally {
            callContextManager.clear()
        }
        assertEquals(Try.state<String>(TechStatus.SKIP), idemSkip)

        // 3. Try.Error remains Error even if monotonic time jumped past deadline before checkpoint
        val failingInputStore = object : Store by delegate {
            override fun set(key: String, value: String?): Result<Boolean> {
                if (key.endsWith(":input")) {
                    timeSource.advanceMillis(LeasePolicy.MIN_LEASE + 100L)
                    return Result.failure(RuntimeException("store input failure"))
                }
                return delegate.set(key, value)
            }
        }
        callContextManager.store("staleBypassOp", "err-bypass", isReplay = false, attempt = 0)
        val errorResult = try {
            BalletMaster(failingInputStore, callContextManager, timeSource = timeSource)
                .start()
                .step(Steps.STEP_A)
                .lease(LeasePolicy.MIN_LEASE)
                .input("payload")
                .map { _, _ -> "never" }
                .checkPoint()
                .execute()
        } finally {
            callContextManager.clear()
        }
        assertTrue(errorResult.isError)
    }

    @Test
    fun unlockStoreErrorTakesPrecedenceOverStaleWithoutWritingOutput() {
        val delegate = InMemoryStore()
        val timeSource = TestTimeSource(initialMillis = 10_000L)
        val unlockFailure = RuntimeException("redis unlock timeout")
        val failingUnlockStore = object : Store by delegate {
            override fun compareAndSet(key: String, expected: Long, newValue: Long?): Result<Boolean> {
                if (key.endsWith(":timeout") && newValue == null) {
                    return Result.failure(unlockFailure)
                }
                return delegate.compareAndSet(key, expected, newValue)
            }
        }

        val callContextManager = CallContextManager()
        val balletMaster = BalletMaster(failingUnlockStore, callContextManager, timeSource = timeSource)

        callContextManager.store("staleUnlockErrOp", "u-1", isReplay = false, attempt = 0)
        val result = try {
            balletMaster.start()
                .step(Steps.STEP_A)
                .lease(LeasePolicy.MIN_LEASE)
                .map { _, _ ->
                    timeSource.advanceMillis(LeasePolicy.MIN_LEASE + 50L)
                    "computed"
                }
                .checkPoint()
                .execute()
        } finally {
            callContextManager.clear()
        }

        assertTrue(result.isError)
        assertNull(delegate.getFields("{staleUnlockErrOp:u-1:0}::STEP_A:output").getOrThrow())
    }

    @Test
    fun stepWithoutCheckpointDoesNotProduceStaleAndContinuesChain() {
        val store = InMemoryStore()
        val callContextManager = CallContextManager()
        val timeSource = TestTimeSource(initialMillis = 10_000L)
        val balletMaster = BalletMaster(store, callContextManager, timeSource = timeSource)

        callContextManager.store("noCheckpointOp", "nc-1", isReplay = false, attempt = 0)
        val result = try {
            balletMaster.start()
                .step(Steps.STEP_A)
                .lease(LeasePolicy.MIN_LEASE)
                .map { _, _ ->
                    timeSource.advanceMillis(LeasePolicy.MIN_LEASE + 300L)
                    "A-without-checkpoint"
                }
                .step(Steps.STEP_B)
                .lease(LeasePolicy.MIN_LEASE)
                .map { _, input -> "$input->B-done" }
                .checkPoint()
                .execute()
        } finally {
            callContextManager.clear()
        }

        assertEquals(Try.success("A-without-checkpoint->B-done"), result)
    }

    @Test
    fun postGateOverrunDuringSetOutputDoesNotTurnCommittedCheckpointIntoStale() {
        val delegate = InMemoryStore()
        val timeSource = TestTimeSource(initialMillis = 10_000L)
        val slowOutputStore = object : Store by delegate {
            override fun setFields(key: String, fields: Map<String, String>): Result<Boolean> {
                if (key.endsWith(":output")) {
                    // Gate already passed before deadline; deadline expires during the Store write
                    timeSource.advanceMillis(50L)
                }
                return delegate.setFields(key, fields)
            }
        }
        val callContextManager = CallContextManager()
        val balletMaster = BalletMaster(slowOutputStore, callContextManager, timeSource = timeSource)

        callContextManager.store("postGateOp", "pg-1", isReplay = false, attempt = 0)
        val result = try {
            balletMaster.start()
                .step(Steps.STEP_A)
                .lease(LeasePolicy.MIN_LEASE)
                .map { _, _ ->
                    timeSource.advanceMillis(LeasePolicy.MIN_LEASE - 10L)
                    "committed-result"
                }
                .checkPoint()
                .step(Steps.STEP_B)
                .map { _, input -> "$input->B-ok" }
                .checkPoint()
                .execute()
        } finally {
            callContextManager.clear()
        }

        assertEquals(Try.success("committed-result->B-ok"), result)
        assertEquals(
            mapOf("status" to "SUCCESS", "payload" to "\"committed-result\""),
            delegate.getFields("{postGateOp:pg-1:0}::STEP_A:output").getOrThrow()
        )
    }

    @Test
    fun localStaleGateIsImmuneToWallClockNtpJumpsBackwardAndForward() {
        val store = InMemoryStore()
        val callContextManager = CallContextManager()
        val timeSource = TestTimeSource(initialMillis = 50_000L, initialNanos = 10_000_000_000L)
        val balletMaster = BalletMaster(store, callContextManager, timeSource = timeSource)

        // 1. Wall clock jumps BACKWARD by 5s (NTP step back), while monotonic time exceeds lease -> MUST still be STALE
        callContextManager.store("ntpOp", "back-1", isReplay = false, attempt = 0)
        val backwardResult = try {
            balletMaster.start()
                .step(Steps.STEP_A)
                .lease(LeasePolicy.MIN_LEASE)
                .map { _, _ ->
                    timeSource.shiftWallMillis(-5_000L)
                    timeSource.advanceNanos((LeasePolicy.MIN_LEASE + 10L) * 1_000_000L)
                    "expired-despite-wall-rollback"
                }
                .checkPoint()
                .execute()
        } finally {
            callContextManager.clear()
        }
        assertEquals(Try.state<String>(TechStatus.STALE), backwardResult)
        assertNull(store.getFields("{ntpOp:back-1:0}::STEP_A:output").getOrThrow())

        // 2. Wall clock jumps FORWARD by 5s (NTP step forward), while monotonic time is well within lease -> MUST succeed
        callContextManager.store("ntpOp", "fwd-1", isReplay = false, attempt = 0)
        val forwardResult = try {
            balletMaster.start()
                .step(Steps.STEP_A)
                .lease(LeasePolicy.MIN_LEASE)
                .map { _, _ ->
                    timeSource.shiftWallMillis(5_000L)
                    timeSource.advanceNanos(100_000_000L) // only 100ms elapsed monotonically
                    "valid-despite-wall-jump"
                }
                .checkPoint()
                .execute()
        } finally {
            callContextManager.clear()
        }
        assertEquals(Try.success("valid-despite-wall-jump"), forwardResult)
        assertEquals(
            mapOf("status" to "SUCCESS", "payload" to "\"valid-despite-wall-jump\""),
            store.getFields("{ntpOp:fwd-1:0}::STEP_A:output").getOrThrow()
        )
    }

    @Test
    fun monotonicDeadlineHandlesNanoTimeWraparoundAcrossLongMaxValue() {
        val store = InMemoryStore()
        val callContextManager = CallContextManager()
        val startNanos = Long.MAX_VALUE - 500_000_000L // wraps to negative after +500ms
        val timeSource = TestTimeSource(initialMillis = 10_000L, initialNanos = startNanos)
        val balletMaster = BalletMaster(store, callContextManager, timeSource = timeSource)

        // 1. Advance 900ms (crosses Long.MAX_VALUE -> negative, still 100ms before wrapped deadline) -> succeeds
        callContextManager.store("wrapOp", "before-wrap", isReplay = false, attempt = 0)
        val beforeWrap = try {
            balletMaster.start()
                .step(Steps.STEP_A)
                .lease(LeasePolicy.MIN_LEASE)
                .map { _, _ ->
                    timeSource.advanceMillis(900L)
                    assertTrue(timeSource.nanoTime() < 0L, "Expected nanoTime to wrap negative")
                    "ok-after-wrap"
                }
                .checkPoint()
                .execute()
        } finally {
            callContextManager.clear()
        }
        assertEquals(Try.success("ok-after-wrap"), beforeWrap)

        // 2. Reset near Long.MAX_VALUE and advance 1000ms (hits wrapped deadline) -> STALE
        timeSource.setMonoNanos(startNanos)
        callContextManager.store("wrapOp", "at-wrap", isReplay = false, attempt = 0)
        val atWrap = try {
            balletMaster.start()
                .step(Steps.STEP_A)
                .lease(LeasePolicy.MIN_LEASE)
                .map { _, _ ->
                    timeSource.advanceMillis(LeasePolicy.MIN_LEASE)
                    assertTrue(timeSource.nanoTime() < 0L, "Expected nanoTime to wrap negative")
                    "stale-after-wrap"
                }
                .checkPoint()
                .execute()
        } finally {
            callContextManager.clear()
        }
        assertEquals(Try.state<String>(TechStatus.STALE), atWrap)
    }
}
