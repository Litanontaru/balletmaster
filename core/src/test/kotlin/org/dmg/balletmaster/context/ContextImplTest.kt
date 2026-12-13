package org.dmg.balletmaster.context

import org.dmg.balletmaster.StepId
import org.dmg.balletmaster.Try
import org.dmg.balletmaster.context.TechStatus.BLOCKED
import org.dmg.balletmaster.store.InMemoryStore
import org.dmg.balletmaster.store.Store
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class ContextImplTest {

    enum class Steps : StepId {
        STEP_A
    }

    private fun createContext(
        store: Store,
        call: CallContext,
        leaseMs: Long,
        timeSource: TimeSource = SystemTimeSource
    ) = ContextImpl(store = store, callProvider = { call }, off = {}, timeSource = timeSource).apply {
        setStep(Steps.STEP_A)
        setLease(leaseMs)
    }

    @Test
    fun staleOwnerDoesNotUnlockLockAcquiredByNewOwner() {
        val store = InMemoryStore()
        val call = CallContext("lockOp", "1", isReplay = false, attempt = 0)
        val lockKey = "lockOp:1:0::STEP_A:timeout"
        val timeSource = TestTimeSource(initialMillis = 10_000L)

        val staleContext = createContext(store, call, LeasePolicy.MIN_LEASE, timeSource = timeSource)
        val newContext = createContext(store, call, 5_000L, timeSource = timeSource)

        val staleEntered = CountDownLatch(1)
        val releaseStale = CountDownLatch(1)
        val newAcquired = CountDownLatch(1)
        val releaseNew = CountDownLatch(1)

        val staleResult = AtomicReference<Try<String>>()
        val newResult = AtomicReference<Try<String>>()

        val staleThread = Thread {
            staleResult.set(staleContext.execute {
                staleEntered.countDown()
                assertTrue(releaseStale.await(5, TimeUnit.SECONDS))
                Try.success("stale-done")
            })
        }
        staleThread.start()

        assertTrue(staleEntered.await(5, TimeUnit.SECONDS))
        val staleLease = store.get<Long>(lockKey).getOrThrow()
        assertNotNull(staleLease)
        assertEquals(10_000L + LeasePolicy.MIN_LEASE, staleLease)

        // Advance clock strictly past stale owner's lease expiration
        timeSource.advanceMillis(LeasePolicy.MIN_LEASE + 1L)

        val newThread = Thread {
            newResult.set(newContext.execute {
                newAcquired.countDown()
                assertTrue(releaseNew.await(5, TimeUnit.SECONDS))
                Try.success("new-done")
            })
        }
        newThread.start()

        assertTrue(newAcquired.await(5, TimeUnit.SECONDS))
        val newLease = store.get<Long>(lockKey).getOrThrow()
        assertNotNull(newLease)
        assertTrue(newLease!! > staleLease!!)

        // Let the stale thread finish and attempt unlock(staleLease) while newThread still holds the lock
        releaseStale.countDown()
        staleThread.join(5000)
        assertTrue(staleResult.get().isSuccess)

        // The new owner's lock must remain intact in Store and continue blocking other workers
        assertEquals(newLease, store.get<Long>(lockKey).getOrThrow())

        val probeMillis = AtomicLong(timeSource.currentTimeMillis())
        val probeNanos = AtomicLong(timeSource.nanoTime())
        val probeTimeSource = object : TimeSource {
            override fun currentTimeMillis(): Long = probeMillis.get()
            override fun nanoTime(): Long = probeNanos.getAndAdd(500_000_000L)
        }
        val probingContext = createContext(
            store,
            call,
            LeasePolicy.MIN_LEASE,
            timeSource = probeTimeSource
        )
        val probeResult = probingContext.execute { Try.success("should-not-run") }
        assertEquals(Try.state<String>(BLOCKED), probeResult)

        // Only when the new owner finishes should its lock be released
        releaseNew.countDown()
        newThread.join(5000)
        assertTrue(newResult.get().isSuccess)
        assertNull(store.get<Long>(lockKey).getOrThrow())
    }

    @Test
    fun releasesLeaseEvenWhenActionThrowsError() {
        val store = InMemoryStore()
        val call = CallContext("errOp", "1", isReplay = false, attempt = 0)
        val lockKey = "errOp:1:0::STEP_A:timeout"

        val context = createContext(store, call, 5_000L)

        val thrown = assertThrows(AssertionError::class.java) {
            context.execute<String> {
                throw AssertionError("fatal step error")
            }
        }
        assertEquals("fatal step error", thrown.message)
        assertNull(store.get<Long>(lockKey).getOrThrow())

        val nextContext = createContext(store, call, 5_000L)
        assertEquals(Try.success("ok"), nextContext.execute { Try.success("ok") })
    }

    @Test
    fun setLeaseAndLeaseUntilCalculationRejectInvalidAndOverflowingValuesBeforeStoreAccess() {
        val storeCalls = AtomicInteger(0)
        val spyStore = object : Store {
            override fun <T : Any> get(key: String): Result<T?> {
                storeCalls.incrementAndGet()
                return Result.success(null)
            }

            override fun set(key: String, valueChange: Pair<Any?, Any?>): Result<Boolean> {
                storeCalls.incrementAndGet()
                return Result.success(true)
            }

            override fun set(key: String, value: Any?): Result<Boolean> {
                storeCalls.incrementAndGet()
                return Result.success(true)
            }

            override fun inc(key: String): Result<Boolean> {
                storeCalls.incrementAndGet()
                return Result.success(true)
            }
        }
        val call = CallContext("validateOp", "1", isReplay = false, attempt = 0)
        val timeSource = TestTimeSource(initialMillis = 10_000L)
        val context = ContextImpl(store = spyStore, callProvider = { call }, off = {}, timeSource = timeSource).apply {
            setStep(Steps.STEP_A)
        }

        // Reject values below MIN_LEASE
        assertThrows(IllegalArgumentException::class.java) { context.setLease(0L) }
        assertThrows(IllegalArgumentException::class.java) { context.setLease(-1L) }
        assertThrows(IllegalArgumentException::class.java) { context.setLease(LeasePolicy.MIN_LEASE - 1L) }

        // Reject values above MAX_LEASE and overflowing values at setLease time
        assertThrows(IllegalArgumentException::class.java) { context.setLease(LeasePolicy.MAX_LEASE + 1L) }
        assertThrows(IllegalArgumentException::class.java) { context.setLease(Long.MAX_VALUE) }
        assertThrows(IllegalArgumentException::class.java) { context.setLease(Long.MAX_VALUE - timeSource.currentTimeMillis()) }

        // Accept valid MIN_LEASE when clock still has room, then advance wall clock to trigger overflow on execute()
        timeSource.setWallMillis(Long.MAX_VALUE - 2_000L)
        context.setLease(LeasePolicy.MIN_LEASE)
        timeSource.setWallMillis(Long.MAX_VALUE - 500L)

        assertThrows(IllegalArgumentException::class.java) {
            context.execute { Try.success("should-not-run") }
        }
        assertEquals(0, storeCalls.get(), "No Store operations must happen when lease validation or leaseUntil fails")
    }

    @Test
    fun tryLockWaitLoopUsesMonotonicTimeAndDoesNotHangOnBackwardWallClockJump() {
        val store = InMemoryStore()
        val call = CallContext("waitMonoOp", "1", isReplay = false, attempt = 0)
        val lockKey = "waitMonoOp:1:0::STEP_A:timeout"
        store.set(lockKey, 100_000L)

        val wallMillis = AtomicLong(10_000L)
        val monoNanos = AtomicLong(5_000_000_000L)
        val backwardWallSource = object : TimeSource {
            override fun currentTimeMillis(): Long = wallMillis.addAndGet(-10_000L).coerceAtLeast(0L)
            override fun nanoTime(): Long = monoNanos.getAndAdd(600_000_000L)
        }

        val ctx = createContext(store, call, LeasePolicy.MIN_LEASE, timeSource = backwardWallSource)
        val result = ctx.execute { Try.success("should-block") }
        assertEquals(Try.state<String>(BLOCKED), result)
    }
}
