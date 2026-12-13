package org.dmg.balletmaster

import org.dmg.balletmaster.context.CallContextManager
import org.dmg.balletmaster.context.LeasePolicy
import org.dmg.balletmaster.context.TechStatus
import org.dmg.balletmaster.store.InMemoryStore
import org.dmg.balletmaster.store.Store
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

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
        val now = AtomicLong(10_000L)
        val balletMaster = BalletMaster(store, callContextManager, clock = now::get)

        // Case 1: now == deadline - 1 -> accepted and persisted
        callContextManager.store("staleBoundaryOp", "before", isReplay = false, attempt = 0)
        val beforeResult = try {
            balletMaster.start()
                .step(Steps.STEP_A)
                .lease(LeasePolicy.MIN_LEASE)
                .map { _, _ ->
                    now.set(10_000L + LeasePolicy.MIN_LEASE - 1L)
                    "saved-in-time"
                }
                .checkPoint()
                .execute()
        } finally {
            callContextManager.clear()
        }

        assertEquals(Try.success("saved-in-time"), beforeResult)
        assertEquals(
            Try.success("saved-in-time"),
            store.get<Try<String>>("staleBoundaryOp:before:0::STEP_A:output").getOrThrow()
        )

        // Case 2: now == deadline -> refused as STALE without writing output
        now.set(20_000L)
        val outputWriteCalls = AtomicInteger(0)
        val trackingStore = object : Store by store {
            override fun set(key: String, value: Any?): Result<Boolean> {
                if (key.endsWith(":output")) outputWriteCalls.incrementAndGet()
                return store.set(key, value)
            }
        }
        val trackingBalletMaster = BalletMaster(trackingStore, callContextManager, clock = now::get)

        callContextManager.store("staleBoundaryOp", "exact", isReplay = false, attempt = 0)
        val exactResult = try {
            trackingBalletMaster.start()
                .step(Steps.STEP_A)
                .lease(LeasePolicy.MIN_LEASE)
                .map { _, _ ->
                    now.set(20_000L + LeasePolicy.MIN_LEASE)
                    "expired-at-deadline"
                }
                .checkPoint()
                .execute()
        } finally {
            callContextManager.clear()
        }

        assertEquals(Try.state<String>(TechStatus.STALE), exactResult)
        assertEquals(0, outputWriteCalls.get(), "Expired checkpoint must not attempt Store output write")
        assertNull(store.get<Try<String>>("staleBoundaryOp:exact:0::STEP_A:output").getOrThrow())
        assertNull(store.get<Long>("staleBoundaryOp:exact:0::STEP_A:timeout").getOrThrow())
    }

    @Test
    fun staleWithoutCompetitorStopsChainAndAllowsReplayFromLastCheckpoint() {
        val store = InMemoryStore()
        val callContextManager = CallContextManager()
        val now = AtomicLong(10_000L)
        val balletMaster = BalletMaster(store, callContextManager, clock = now::get)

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
                    now.addAndGet(LeasePolicy.MIN_LEASE + 250L)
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
            Try.success("A-ok"),
            store.get<Try<String>>("staleChainOp:op-1:0::STEP_A:output").getOrThrow()
        )
        assertNull(store.get<Try<String>>("staleChainOp:op-1:0::STEP_B:output").getOrThrow())
        assertNull(store.get<Try<String>>("staleChainOp:op-1:0::STEP_C:output").getOrThrow())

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
        val now = AtomicLong(10_000L)
        val balletMaster = BalletMaster(store, callContextManager, clock = now::get)

        val attempts = AtomicInteger(0)

        callContextManager.store("staleFailOp", "f-1", isReplay = false, attempt = 0)
        val firstRun = try {
            balletMaster.start()
                .step(Steps.STEP_A)
                .lease(LeasePolicy.MIN_LEASE)
                .map { _, _ ->
                    attempts.incrementAndGet()
                    now.addAndGet(LeasePolicy.MIN_LEASE + 50L)
                    throw IllegalStateException("downstream timeout")
                }
                .checkPoint()
                .execute()
        } finally {
            callContextManager.clear()
        }

        assertEquals(Try.state<String>(TechStatus.STALE), firstRun)
        assertNull(
            store.get<Try<*>>("staleFailOp:f-1:0::STEP_A:output").getOrThrow(),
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
        val now = AtomicLong(10_000L)

        // 1. Gate SKIP remains SKIP even if clock jumped past deadline before checkpoint
        val balletMaster = BalletMaster(delegate, callContextManager, clock = now::get)
        callContextManager.store("staleBypassOp", "gate-skip", isReplay = false, attempt = 0)
        val gateSkip = try {
            balletMaster.start()
                .step(Steps.STEP_A)
                .lease(LeasePolicy.MIN_LEASE)
                .gate { _, _ ->
                    now.addAndGet(LeasePolicy.MIN_LEASE + 100L)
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
        delegate.set("staleBypassOp:idem-skip:0::STEP_A:output", Try.success("already-done"))
        now.set(20_000L)
        val slowGateStore = object : Store by delegate {
            override fun set(key: String, valueChange: Pair<Any?, Any?>): Result<Boolean> {
                if (key.endsWith(":output") && valueChange == (null to null)) {
                    now.addAndGet(LeasePolicy.MIN_LEASE + 100L)
                }
                return delegate.set(key, valueChange)
            }
        }
        callContextManager.store("staleBypassOp", "idem-skip", isReplay = false, attempt = 0)
        val idemSkip = try {
            BalletMaster(slowGateStore, callContextManager, clock = now::get)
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

        // 3. Try.Error remains Error even if clock jumped past deadline before checkpoint
        now.set(30_000L)
        val failingInputStore = object : Store by delegate {
            override fun set(key: String, value: Any?): Result<Boolean> {
                if (key.endsWith(":input")) {
                    now.addAndGet(LeasePolicy.MIN_LEASE + 100L)
                    return Result.failure(RuntimeException("store input failure"))
                }
                return delegate.set(key, value)
            }
        }
        callContextManager.store("staleBypassOp", "err-bypass", isReplay = false, attempt = 0)
        val errorResult = try {
            BalletMaster(failingInputStore, callContextManager, clock = now::get)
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
        val now = AtomicLong(10_000L)
        val unlockFailure = RuntimeException("redis unlock timeout")
        val failingUnlockStore = object : Store by delegate {
            override fun set(key: String, valueChange: Pair<Any?, Any?>): Result<Boolean> {
                if (key.endsWith(":timeout") && valueChange.second == null) {
                    return Result.failure(unlockFailure)
                }
                return delegate.set(key, valueChange)
            }
        }

        val callContextManager = CallContextManager()
        val balletMaster = BalletMaster(failingUnlockStore, callContextManager, clock = now::get)

        callContextManager.store("staleUnlockErrOp", "u-1", isReplay = false, attempt = 0)
        val result = try {
            balletMaster.start()
                .step(Steps.STEP_A)
                .lease(LeasePolicy.MIN_LEASE)
                .map { _, _ ->
                    now.addAndGet(LeasePolicy.MIN_LEASE + 50L)
                    "computed"
                }
                .checkPoint()
                .execute()
        } finally {
            callContextManager.clear()
        }

        assertTrue(result.isError)
        assertNull(delegate.get<Try<*>>("staleUnlockErrOp:u-1:0::STEP_A:output").getOrThrow())
    }

    @Test
    fun stepWithoutCheckpointDoesNotProduceStaleAndContinuesChain() {
        val store = InMemoryStore()
        val callContextManager = CallContextManager()
        val now = AtomicLong(10_000L)
        val balletMaster = BalletMaster(store, callContextManager, clock = now::get)

        callContextManager.store("noCheckpointOp", "nc-1", isReplay = false, attempt = 0)
        val result = try {
            balletMaster.start()
                .step(Steps.STEP_A)
                .lease(LeasePolicy.MIN_LEASE)
                .map { _, _ ->
                    now.addAndGet(LeasePolicy.MIN_LEASE + 300L)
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
        val now = AtomicLong(10_000L)
        val slowOutputStore = object : Store by delegate {
            override fun set(key: String, value: Any?): Result<Boolean> {
                if (key.endsWith(":output")) {
                    // Gate already passed before deadline; deadline expires during the Store write
                    now.set(10_000L + LeasePolicy.MIN_LEASE + 40L)
                }
                return delegate.set(key, value)
            }
        }
        val callContextManager = CallContextManager()
        val balletMaster = BalletMaster(slowOutputStore, callContextManager, clock = now::get)

        callContextManager.store("postGateOp", "pg-1", isReplay = false, attempt = 0)
        val result = try {
            balletMaster.start()
                .step(Steps.STEP_A)
                .lease(LeasePolicy.MIN_LEASE)
                .map { _, _ ->
                    now.set(10_000L + LeasePolicy.MIN_LEASE - 10L)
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
            Try.success("committed-result"),
            delegate.get<Try<String>>("postGateOp:pg-1:0::STEP_A:output").getOrThrow()
        )
    }
}
