package org.dmg.balletmaster

import org.dmg.balletmaster.context.CallContextManager
import org.dmg.balletmaster.context.LeasePolicy
import org.dmg.balletmaster.context.TechStatus
import org.dmg.balletmaster.context.TestTimeSource
import org.dmg.balletmaster.context.TimeSource
import org.dmg.balletmaster.store.InMemoryStore
import org.dmg.balletmaster.store.Store
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class LeaseTest {

    enum class Steps : StepId {
        STEP_A,
        STEP_B
    }

    private class CountingStore(private val delegate: Store = InMemoryStore()) : Store {
        val calls = AtomicInteger(0)

        override fun get(key: String): Result<String?> = calls.incrementAndGet().let { delegate.get(key) }
        override fun set(key: String, value: String?): Result<Boolean> = calls.incrementAndGet().let { delegate.set(key, value) }
        override fun exists(key: String): Result<Boolean> = calls.incrementAndGet().let { delegate.exists(key) }
        override fun compareAndSet(key: String, expected: String?, newValue: String?): Result<Boolean> =
            calls.incrementAndGet().let { delegate.compareAndSet(key, expected, newValue) }
        override fun getLong(key: String): Result<Long?> = calls.incrementAndGet().let { delegate.getLong(key) }
        override fun setIfAbsent(key: String, value: Long): Result<Boolean> = calls.incrementAndGet().let { delegate.setIfAbsent(key, value) }
        override fun setIfLessThan(key: String, threshold: Long, newValue: Long): Result<Boolean> =
            calls.incrementAndGet().let { delegate.setIfLessThan(key, threshold, newValue) }
        override fun compareAndSet(key: String, expected: Long, newValue: Long?): Result<Boolean> =
            calls.incrementAndGet().let { delegate.compareAndSet(key, expected, newValue) }
        override fun setFields(key: String, fields: Map<String, String>): Result<Boolean> =
            calls.incrementAndGet().let { delegate.setFields(key, fields) }
        override fun getFields(key: String): Result<Map<String, String>?> = calls.incrementAndGet().let { delegate.getFields(key) }
        override fun getField(keys: Collection<String>, field: String): Result<Map<String, String?>> =
            calls.incrementAndGet().let { delegate.getField(keys, field) }

        fun totalCalls(): Int = calls.get()
    }

    @Test
    fun stepLeaseAppliesPerStepWithoutLeakingToNextStep() {
        val callContextManager = CallContextManager()
        val store = InMemoryStore()
        val timeSource = TestTimeSource(initialMillis = 10_000L)
        val balletMaster = BalletMaster(store, callContextManager, timeSource = timeSource)

        callContextManager.store("leaseOp", "1", false, 0)

        var stepALeaseUntil = 0L
        var stepBLeaseUntil = 0L

        val result = balletMaster
            .start()
            .step(Steps.STEP_A)
            .lease(5_000L)
            .map { _, _ ->
                stepALeaseUntil = store.getLong("{leaseOp:1:0}::STEP_A:timeout").getOrThrow()!!
                "A-done"
            }
            .checkPoint()
            .step(Steps.STEP_B)
            .map { _, input ->
                stepBLeaseUntil = store.getLong("{leaseOp:1:0}::STEP_B:timeout").getOrThrow()!!
                "$input->B-done"
            }
            .checkPoint()
            .execute()

        callContextManager.clear()

        assertTrue(result.isSuccess)
        assertEquals(Try.success("A-done->B-done"), result)
        assertEquals(10_000L + 5_000L, stepALeaseUntil)
        assertEquals(10_000L + LeasePolicy.DEFAULT_LEASE, stepBLeaseUntil)
    }

    @Test
    fun overriddenLeaseOnStepADoesNotLeakIntoStepBContention() {
        val callContextManager = CallContextManager()
        val store = InMemoryStore()
        val timeSource = TestTimeSource(initialMillis = 10_000L)
        val balletMaster = BalletMaster(store, callContextManager, timeSource = timeSource)

        val stepBEntered = CountDownLatch(1)
        val releaseStepB = CountDownLatch(1)
        val stepBExecutions = AtomicInteger(0)
        val worker1Result = AtomicReference<Try<String>>()

        val worker1 = Thread {
            try {
                callContextManager.store("leaseOp", "2", isReplay = false, attempt = 0)
                val result = balletMaster
                    .start()
                    .step(Steps.STEP_A)
                    .lease(5_000L)
                    .map { _, _ -> "A-done" }
                    .checkPoint()
                    .step(Steps.STEP_B)
                    .map { _, input ->
                        stepBExecutions.incrementAndGet()
                        stepBEntered.countDown()
                        assertTrue(releaseStepB.await(5, TimeUnit.SECONDS))
                        "$input->B-done"
                    }
                    .checkPoint()
                    .execute()
                worker1Result.set(result)
            } finally {
                callContextManager.clear()
            }
        }
        worker1.start()

        assertTrue(stepBEntered.await(5, TimeUnit.SECONDS))

        // STEP_B must use DEFAULT_LEASE (1000ms -> 11_000L), NOT STEP_A's 5000ms (15_000L).
        // Advancing past 11_000L (still well below 15_000L) allows worker2 to take over STEP_B.
        timeSource.advanceMillis(LeasePolicy.DEFAULT_LEASE + 1L)

        callContextManager.store("leaseOp", "2", isReplay = false, attempt = 0)
        val worker2Result = try {
            balletMaster
                .start()
                .step(Steps.STEP_B)
                .lease(LeasePolicy.MIN_LEASE)
                .map { _, _ ->
                    stepBExecutions.incrementAndGet()
                    "B-taken-over"
                }
                .execute()
        } finally {
            callContextManager.clear()
        }

        assertEquals(Try.success("B-taken-over"), worker2Result)
        assertEquals(2, stepBExecutions.get())

        releaseStepB.countDown()
        worker1.join(5000)

        assertEquals(Try.state<String>(TechStatus.STALE), worker1Result.get())
        assertNull(store.getFields("{leaseOp:2:0}::STEP_B:output").getOrThrow())
    }

    @Test
    fun activeLeaseBlocksConcurrentWorkerUntilDeadlineExpires() {
        val callContextManager = CallContextManager()
        val store = InMemoryStore()
        val timeSource = TestTimeSource(initialMillis = 10_000L)
        val balletMaster = BalletMaster(store, callContextManager, timeSource = timeSource)

        val stepBEntered = CountDownLatch(1)
        val releaseStepB = CountDownLatch(1)
        val stepBExecutions = AtomicInteger(0)
        val worker1Result = AtomicReference<Try<String>>()

        val worker1 = Thread {
            try {
                callContextManager.store("leaseOp", "2b", isReplay = false, attempt = 0)
                val result = balletMaster
                    .start()
                    .step(Steps.STEP_A)
                    .lease(LeasePolicy.MIN_LEASE)
                    .map { _, _ -> "A-done" }
                    .checkPoint()
                    .step(Steps.STEP_B)
                    .lease(5_000L)
                    .map { _, input ->
                        stepBExecutions.incrementAndGet()
                        stepBEntered.countDown()
                        assertTrue(releaseStepB.await(5, TimeUnit.SECONDS))
                        "$input->B-done"
                    }
                    .checkPoint()
                    .execute()
                worker1Result.set(result)
            } finally {
                callContextManager.clear()
            }
        }
        worker1.start()

        assertTrue(stepBEntered.await(5, TimeUnit.SECONDS))

        // Worker 2 probes STEP_B while Worker 1's 5000ms lease (until 15_000L) is still active.
        val probeNanos = AtomicLong(timeSource.nanoTime())
        val probeBalletMaster = BalletMaster(
            store,
            callContextManager,
            timeSource = object : TimeSource {
                override fun currentTimeMillis(): Long = 11_001L
                override fun nanoTime(): Long = probeNanos.getAndAdd(500_000_000L)
            }
        )

        callContextManager.store("leaseOp", "2b", isReplay = false, attempt = 0)
        val worker2Result = try {
            probeBalletMaster
                .start()
                .step(Steps.STEP_B)
                .lease(LeasePolicy.MIN_LEASE)
                .map { _, _ ->
                    stepBExecutions.incrementAndGet()
                    "B-stolen"
                }
                .execute()
        } finally {
            callContextManager.clear()
        }

        assertEquals(Try.state<String>(TechStatus.BLOCKED), worker2Result)
        assertEquals(1, stepBExecutions.get())

        releaseStepB.countDown()
        worker1.join(5000)

        assertEquals(Try.success("A-done->B-done"), worker1Result.get())
    }

    @Test
    fun expiredLeaseAllowsTakeoverWhenThatStepStalls() {
        val callContextManager = CallContextManager()
        val store = InMemoryStore()
        val timeSource = TestTimeSource(initialMillis = 10_000L)
        val balletMaster = BalletMaster(store, callContextManager, timeSource = timeSource)

        val stepAEntered = CountDownLatch(1)
        val releaseWorker1 = CountDownLatch(1)
        val executions = AtomicInteger(0)
        val worker1Result = AtomicReference<Try<String>>()

        val worker1 = Thread {
            try {
                callContextManager.store("leaseOp", "3", isReplay = false, attempt = 0)
                val result = balletMaster
                    .start()
                    .step(Steps.STEP_A)
                    .lease(LeasePolicy.MIN_LEASE)
                    .map { _, _ ->
                        executions.incrementAndGet()
                        stepAEntered.countDown()
                        assertTrue(releaseWorker1.await(5, TimeUnit.SECONDS))
                        "from-worker1"
                    }
                    .checkPoint()
                    .execute()
                worker1Result.set(result)
            } finally {
                callContextManager.clear()
            }
        }
        worker1.start()

        assertTrue(stepAEntered.await(5, TimeUnit.SECONDS))
        timeSource.advanceMillis(LeasePolicy.MIN_LEASE + 1L)

        callContextManager.store("leaseOp", "3", isReplay = false, attempt = 0)
        val worker2Result = try {
            balletMaster
                .start()
                .step(Steps.STEP_A)
                .lease(2_000L)
                .map { _, _ ->
                    executions.incrementAndGet()
                    "from-worker2"
                }
                .execute()
        } finally {
            callContextManager.clear()
        }

        assertEquals(Try.success("from-worker2"), worker2Result)
        assertEquals(2, executions.get())

        releaseWorker1.countDown()
        worker1.join(5000)
        assertEquals(Try.state<String>(TechStatus.STALE), worker1Result.get())
        assertNull(store.getFields("{leaseOp:3:0}::STEP_A:output").getOrThrow())
    }

    @Test
    fun minLeaseAndDefaultLeaseAreAccepted() {
        val callContextManager = CallContextManager()
        val store = InMemoryStore()
        val timeSource = TestTimeSource(initialMillis = 20_000L)
        val balletMaster = BalletMaster(store, callContextManager, timeSource = timeSource)

        callContextManager.store("leaseOp", "valid-boundaries", false, 0)
        try {
            var observedMinLeaseUntil = 0L
            var observedDefaultLeaseUntil = 0L

            val result = balletMaster
                .start()
                .step(Steps.STEP_A)
                .lease(LeasePolicy.MIN_LEASE)
                .map { _, _ ->
                    observedMinLeaseUntil = store.getLong("{leaseOp:valid-boundaries:0}::STEP_A:timeout").getOrThrow()!!
                    "min-ok"
                }
                .checkPoint()
                .step(Steps.STEP_B)
                .lease(LeasePolicy.DEFAULT_LEASE)
                .map { _, input ->
                    observedDefaultLeaseUntil = store.getLong("{leaseOp:valid-boundaries:0}::STEP_B:timeout").getOrThrow()!!
                    "$input->default-ok"
                }
                .execute()

            assertEquals(Try.success("min-ok->default-ok"), result)
            assertEquals(20_000L + LeasePolicy.MIN_LEASE, observedMinLeaseUntil)
            assertEquals(20_000L + LeasePolicy.DEFAULT_LEASE, observedDefaultLeaseUntil)
        } finally {
            callContextManager.clear()
        }
    }

    @Test
    fun leaseBelowMinIsRejectedBeforeStoreAccess() {
        val store = CountingStore()
        val callContextManager = CallContextManager()
        val balletMaster = BalletMaster(store, callContextManager)

        val invalidLeases = listOf(
            Long.MIN_VALUE,
            -10L,
            0L,
            1L,
            500L,
            LeasePolicy.MIN_LEASE - 1L
        )

        for (invalidLease in invalidLeases) {
            val ex = assertThrows(IllegalArgumentException::class.java) {
                balletMaster.start().step(Steps.STEP_A).lease(invalidLease)
            }
            assertTrue(
                ex.message!!.contains(LeasePolicy.MIN_LEASE.toString()),
                "Exception message should mention MIN_LEASE (${LeasePolicy.MIN_LEASE}), got: ${ex.message}"
            )
        }

        assertEquals(0, store.totalCalls(), "No Store operations must be executed for invalid lease")
    }

    @Test
    fun tooLargeLeaseIsRejectedWithoutOverflowBeforeStoreAccess() {
        val store = CountingStore()
        val callContextManager = CallContextManager()
        val balletMaster = BalletMaster(store, callContextManager)

        assertThrows(IllegalArgumentException::class.java) {
            balletMaster.start().step(Steps.STEP_A).lease(LeasePolicy.MAX_LEASE + 1L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            balletMaster.start().step(Steps.STEP_A).lease(Long.MAX_VALUE)
        }
        assertThrows(IllegalArgumentException::class.java) {
            balletMaster.start().step(Steps.STEP_A).lease(Long.MAX_VALUE - 100L)
        }

        // Also verify overflow when wall clock is near Long.MAX_VALUE with a valid MIN_LEASE
        val nearMaxTimeSource = TestTimeSource(initialMillis = Long.MAX_VALUE - 500L)
        val nearMaxBalletMaster = BalletMaster(store, callContextManager, timeSource = nearMaxTimeSource)

        callContextManager.store("leaseOp", "overflow-1", false, 0)
        try {
            assertThrows(IllegalArgumentException::class.java) {
                nearMaxBalletMaster
                    .start()
                    .step(Steps.STEP_A)
                    .lease(LeasePolicy.MIN_LEASE)
                    .map { _, _ -> "never" }
                    .execute()
            }
            assertThrows(IllegalArgumentException::class.java) {
                nearMaxBalletMaster
                    .start()
                    .step(Steps.STEP_A)
                    .map { _, _ -> "never" }
                    .execute()
            }
        } finally {
            callContextManager.clear()
        }

        assertEquals(0, store.totalCalls(), "No Store operations must be executed when leaseUntil would overflow")

        // Verify MAX_LEASE succeeds for both wall-clock leaseUntil and monotonic deadlineNanos
        val computedUntil = LeasePolicy.computeLeaseUntil(now = 10_000L, lease = LeasePolicy.MAX_LEASE)
        assertEquals(10_000L + LeasePolicy.MAX_LEASE, computedUntil)
        val computedDeadlineNanos = LeasePolicy.computeDeadlineNanos(startNanos = 1_000L, lease = LeasePolicy.MAX_LEASE)
        assertTrue(computedDeadlineNanos - 1_000L > 0L)

        // Exact Long.MAX_VALUE boundary (un-expirable lock) is also rejected
        assertThrows(IllegalArgumentException::class.java) {
            LeasePolicy.computeLeaseUntil(now = Long.MAX_VALUE - LeasePolicy.MIN_LEASE, lease = LeasePolicy.MIN_LEASE)
        }
    }
}
