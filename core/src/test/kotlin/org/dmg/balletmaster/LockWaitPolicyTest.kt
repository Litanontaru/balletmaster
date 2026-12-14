package org.dmg.balletmaster

import org.dmg.balletmaster.context.CallContextManager
import org.dmg.balletmaster.context.LeasePolicy
import org.dmg.balletmaster.context.LockWaitPolicy
import org.dmg.balletmaster.context.TechStatus
import org.dmg.balletmaster.context.TestTimeSource
import org.dmg.balletmaster.context.TimeSource
import org.dmg.balletmaster.store.InMemoryStore
import org.dmg.balletmaster.store.Store
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class LockWaitPolicyTest {

    enum class Steps : StepId {
        STEP_A
    }

    @Test
    fun policyResolvesWaitTimeoutsAndValidatesBounds() {
        assertEquals(0L, LockWaitPolicy.FailFast.resolveWaitTimeoutMs(30_000L))
        assertEquals(500L, LockWaitPolicy.Bounded(500L).resolveWaitTimeoutMs(30_000L))
        assertEquals(1_000L, LockWaitPolicy.Bounded(5_000L).resolveWaitTimeoutMs(1_000L))
        assertEquals(0L, LockWaitPolicy.Bounded(0L).resolveWaitTimeoutMs(10_000L))
        assertEquals(30_000L, LockWaitPolicy.UpToLease.resolveWaitTimeoutMs(30_000L))
        assertEquals(LockWaitPolicy.Bounded(LockWaitPolicy.DEFAULT_MAX_WAIT_MS), LockWaitPolicy.DEFAULT)

        assertThrows(IllegalArgumentException::class.java) {
            LockWaitPolicy.Bounded(-1L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            LockWaitPolicy.Bounded(LeasePolicy.MAX_LEASE + 1L)
        }
    }

    @Test
    fun failFastMakesSingleAcquireAttemptWithoutSleepingAndBlocksImmediately() {
        val delegate = InMemoryStore()
        val lockSetCalls = AtomicInteger(0)
        val countingStore = object : Store by delegate {
            override fun setIfAbsent(key: String, value: Long): Result<Boolean> {
                if (key.endsWith(":timeout")) lockSetCalls.incrementAndGet()
                return delegate.setIfAbsent(key, value)
            }

            override fun setIfLessThan(key: String, threshold: Long, newValue: Long): Result<Boolean> {
                if (key.endsWith(":timeout")) lockSetCalls.incrementAndGet()
                return delegate.setIfLessThan(key, threshold, newValue)
            }
        }
        val callContextManager = CallContextManager()
        val timeSource = TestTimeSource(initialMillis = 10_000L)
        val balletMaster = BalletMaster(
            countingStore,
            callContextManager,
            timeSource = timeSource,
            lockWaitPolicy = LockWaitPolicy.FailFast
        )

        // Pre-occupy lock far into the future
        delegate.setIfAbsent("{ffOp:1:0}::STEP_A:timeout", 100_000L)

        callContextManager.store("ffOp", "1", isReplay = false, attempt = 0)
        val startRealNanos = System.nanoTime()
        val blockedResult = try {
            balletMaster.start()
                .step(Steps.STEP_A)
                .lease(30_000L)
                .map { _, _ -> "never" }
                .execute()
        } finally {
            callContextManager.clear()
        }
        val elapsedRealMs = (System.nanoTime() - startRealNanos) / 1_000_000L

        assertEquals(Try.state<String>(TechStatus.BLOCKED), blockedResult)
        // Exactly 1 attempt = 2 Store conditional sets (lock_acquire + lock_steal), zero retries/sleeps
        assertEquals(2, lockSetCalls.get())
        assertTrue(elapsedRealMs < 500L, "FailFast must return immediately without sleeping, took ${elapsedRealMs}ms")

        // When lock is free, FailFast executes normally
        callContextManager.store("ffOp", "2", isReplay = false, attempt = 0)
        val okResult = try {
            balletMaster.start()
                .step(Steps.STEP_A)
                .lease(30_000L)
                .map { _, _ -> "ok" }
                .checkPoint()
                .execute()
        } finally {
            callContextManager.clear()
        }
        assertEquals(Try.success("ok"), okResult)
    }

    @Test
    fun boundedPolicyDecouplesLongStepLeaseFromContentionWaitTimeout() {
        val delegate = InMemoryStore()
        delegate.setIfAbsent("{boundOp:1:0}::STEP_A:timeout", 100_000L)

        val lockSetCalls = AtomicInteger(0)
        val countingStore = object : Store by delegate {
            override fun setIfAbsent(key: String, value: Long): Result<Boolean> {
                if (key.endsWith(":timeout")) lockSetCalls.incrementAndGet()
                return delegate.setIfAbsent(key, value)
            }

            override fun setIfLessThan(key: String, threshold: Long, newValue: Long): Result<Boolean> {
                if (key.endsWith(":timeout")) lockSetCalls.incrementAndGet()
                return delegate.setIfLessThan(key, threshold, newValue)
            }
        }

        // Advance monotonic clock by 100ms on every nanoTime() read.
        // With Bounded(200L) and lease=30_000L, wait deadline expires well below 30_000L.
        val monoNanos = AtomicLong(1_000_000_000L)
        val timeSource = object : TimeSource {
            override fun currentTimeMillis(): Long = 10_000L
            override fun nanoTime(): Long = monoNanos.getAndAdd(100_000_000L)
        }
        val callContextManager = CallContextManager()
        val balletMaster = BalletMaster(
            countingStore,
            callContextManager,
            timeSource = timeSource,
            lockWaitPolicy = LockWaitPolicy.Bounded(200L)
        )

        callContextManager.store("boundOp", "1", isReplay = false, attempt = 0)
        val result = try {
            balletMaster.start()
                .step(Steps.STEP_A)
                .lease(30_000L)
                .map { _, _ -> "never" }
                .execute()
        } finally {
            callContextManager.clear()
        }

        assertEquals(Try.state<String>(TechStatus.BLOCKED), result)
        // Only 1 attempt needed because waitTimeout=200ms elapsed across 2 nanoTime reads (100ms + 100ms)
        assertEquals(2, lockSetCalls.get())
    }

    @Test
    fun upToLeasePolicyWaitsBeyondDefaultBoundAndAcquiresWhenLockReleased() {
        val delegate = InMemoryStore()
        delegate.setIfAbsent("{upToLeaseOp:1:0}::STEP_A:timeout", 100_000L)

        val monoNanos = AtomicLong(1_000_000_000L)
        val attemptsSeen = AtomicInteger(0)
        val releasingStore = object : Store by delegate {
            override fun setIfAbsent(key: String, value: Long): Result<Boolean> {
                if (key.endsWith(":timeout")) {
                    val attempt = attemptsSeen.incrementAndGet()
                    // Release lock after simulated elapsed time passes DEFAULT_MAX_WAIT_MS (1000ms) but stays < 3000ms lease
                    if (attempt == 4) {
                        delegate.set(key, null)
                    }
                }
                return delegate.setIfAbsent(key, value)
            }
        }
        // Each tryLock iteration makes 2 nanoTime() reads (tryAcquireOnce + remaining check) -> ~400ms per iteration.
        // At attempt 4 (~1600ms > 1000ms DEFAULT_MAX_WAIT_MS, < 3000ms lease), UpToLease is still waiting and acquires.
        val timeSource = object : TimeSource {
            override fun currentTimeMillis(): Long = 10_000L
            override fun nanoTime(): Long = monoNanos.getAndAdd(200_000_000L)
        }
        val callContextManager = CallContextManager()
        val balletMaster = BalletMaster(
            releasingStore,
            callContextManager,
            timeSource = timeSource,
            lockWaitPolicy = LockWaitPolicy.UpToLease
        )

        callContextManager.store("upToLeaseOp", "1", isReplay = false, attempt = 0)
        val result = try {
            balletMaster.start()
                .step(Steps.STEP_A)
                .lease(3_000L)
                .map { _, _ -> "acquired-after-wait" }
                .checkPoint()
                .execute()
        } finally {
            callContextManager.clear()
        }

        assertEquals(Try.success("acquired-after-wait"), result)
        assertEquals(4, attemptsSeen.get())
    }

    @Test
    fun tryLockUsesBoundedExponentialBackoffInsteadOfFixed10msPolling() {
        val delegate = InMemoryStore()
        delegate.setIfAbsent("{backoffOp:1:0}::STEP_A:timeout", Long.MAX_VALUE - 1L)

        val acquireAttempts = AtomicInteger(0)
        val countingStore = object : Store by delegate {
            override fun setIfAbsent(key: String, value: Long): Result<Boolean> {
                if (key.endsWith(":timeout")) {
                    acquireAttempts.incrementAndGet()
                }
                return delegate.setIfAbsent(key, value)
            }
        }
        val callContextManager = CallContextManager()
        // Real SystemTimeSource with a short 250ms bound:
        // Fixed 10ms polling would do ~25 attempts; exponential 10+20+40+80+100 does <= 7 attempts.
        val balletMaster = BalletMaster(
            countingStore,
            callContextManager,
            lockWaitPolicy = LockWaitPolicy.Bounded(250L)
        )

        callContextManager.store("backoffOp", "1", isReplay = false, attempt = 0)
        val result = try {
            balletMaster.start()
                .step(Steps.STEP_A)
                .lease(LeasePolicy.MIN_LEASE)
                .map { _, _ -> "never" }
                .execute()
        } finally {
            callContextManager.clear()
        }

        assertEquals(Try.state<String>(TechStatus.BLOCKED), result)
        assertTrue(
            acquireAttempts.get() in 2..10,
            "Expected bounded exponential backoff (2..10 attempts for 250ms), got ${acquireAttempts.get()}"
        )
    }
}
