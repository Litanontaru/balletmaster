package org.dmg.balletmaster.context

import org.dmg.balletmaster.Try
import org.dmg.balletmaster.context.TechStatus.STALE
import org.dmg.balletmaster.logging.ExecutionLog
import org.dmg.balletmaster.logging.stateStatusOrNull
import org.dmg.balletmaster.store.Store

internal data class AcquiredLease(
    val leaseUntil: Long,
    val deadlineNanos: Long
)

/**
 * Manages distributed time-based step lock acquisition, contention backoff,
 * CAS release, and post-execution lease overrun diagnostics.
 */
internal class StepLock(
    private val store: Store,
    private val state: ExecutionState,
    private val log: ExecutionLog,
    private val timeSource: TimeSource,
    private val waitPolicy: LockWaitPolicy
) {
    fun acquire(lockKey: String): Result<AcquiredLease?> {
        log.lockWaitStarted()
        LeasePolicy.validateLease(state.leaseMs, timeSource.currentTimeMillis())
        val waitTimeoutMs = waitPolicy.resolveWaitTimeoutMs(state.leaseMs)
        val waitDeadlineNanos = LeasePolicy.computeWaitDeadlineNanos(timeSource.nanoTime(), waitTimeoutMs)
        var interrupted = false
        var sleepMs = INITIAL_POLL_INTERVAL_MS

        while (true) {
            log.lockAttempt()
            tryAcquireOnce(lockKey)?.let { return it }

            val remainingNanos = waitDeadlineNanos - timeSource.nanoTime()
            if (remainingNanos <= 0L) break

            log.lockContentionWait()
            val remainingMs = (remainingNanos + 999_999L) / 1_000_000L
            val nextSleepMs = minOf(sleepMs, remainingMs)
            sleepMs = minOf(sleepMs * 2L, MAX_POLL_INTERVAL_MS)

            try {
                Thread.sleep(nextSleepMs)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                interrupted = true
                log.lockWaitInterrupted(e)
                break
            }
        }

        log.lockBlocked(waitTimeoutMs, interrupted)
        return Result.success(null)
    }

    fun release(lockKey: String, expectedLeaseUntil: Long): Result<Boolean> = try {
        log.storeFailure(store.compareAndSet(lockKey, expectedLeaseUntil, null), "lock_unlock", lockKey)
            .onSuccess { released -> log.lockUnlockOutcome(expectedLeaseUntil, released) }
    } catch (e: Exception) {
        Result.failure(e)
    }

    fun checkOverrun(acquired: AcquiredLease, stepResult: Try<*>, unlockResult: Result<Boolean>) {
        if (stepResult.stateStatusOrNull() == STALE) return
        val checkedAtNanos = timeSource.nanoTime()
        if (checkedAtNanos - acquired.deadlineNanos >= 0L) {
            log.lockLeaseOverrun(
                acquired.leaseUntil,
                acquired.deadlineNanos,
                checkedAtNanos,
                stepResult,
                unlockResult.getOrNull()
            )
        }
    }

    private fun tryAcquireOnce(lockKey: String): Result<AcquiredLease?>? {
        val nowMillis = timeSource.currentTimeMillis()
        val nowNanos = timeSource.nanoTime()
        val leaseUntil = LeasePolicy.computeLeaseUntil(nowMillis, state.leaseMs)
        val acquired = AcquiredLease(leaseUntil, LeasePolicy.computeDeadlineNanos(nowNanos, state.leaseMs))
        return tryLockStep(store.setIfAbsent(lockKey, leaseUntil), lockKey, acquired, "lock_acquire") {
            log.lockAcquired(leaseUntil)
        } ?: tryLockStep(store.setIfLessThan(lockKey, nowMillis, leaseUntil), lockKey, acquired, "lock_steal") {
            log.lockStolenExpired(leaseUntil)
        }
    }

    private inline fun tryLockStep(
        attemptResult: Result<Boolean>,
        lockKey: String,
        acquired: AcquiredLease,
        storeOp: String,
        onAcquired: () -> Unit
    ): Result<AcquiredLease?>? =
        log.storeFailure(attemptResult, storeOp, lockKey)
            .fold(
                onSuccess = {
                    if (it) {
                        onAcquired()
                        Result.success(acquired)
                    } else {
                        null
                    }
                },
                onFailure = Result.Companion::failure
            )

    private companion object {
        const val INITIAL_POLL_INTERVAL_MS = 10L
        const val MAX_POLL_INTERVAL_MS = 200L
    }
}
