package org.dmg.balletmaster.context

import org.dmg.balletmaster.StepExecutionException
import org.dmg.balletmaster.StepId
import org.dmg.balletmaster.Try
import org.dmg.balletmaster.context.TechStatus.BLOCKED
import org.dmg.balletmaster.context.TechStatus.NO_CALL
import org.dmg.balletmaster.context.TechStatus.STALE
import org.dmg.balletmaster.logging.ExecutionLog
import org.dmg.balletmaster.logging.stateStatusOrNull
import org.dmg.balletmaster.store.Store
import org.dmg.balletmaster.store.lessThen
import org.dmg.balletmaster.util.and

internal class StoreAccessException(override val cause: Throwable) : RuntimeException(cause)

class ContextImpl internal constructor(
    private val store: Store,
    internal val state: ExecutionState,
    private val log: ExecutionLog,
    private val off: () -> Unit,
    private val onSetSuffix: (Any) -> Unit,
    private val timeSource: TimeSource,
    private val lockWaitPolicy: LockWaitPolicy
) : InternalContext {
    constructor(
        store: Store,
        callProvider: () -> CallContext?,
        off: () -> Unit,
        onSetSuffix: (Any) -> Unit = {},
        timeSource: TimeSource = SystemTimeSource,
        lockWaitPolicy: LockWaitPolicy = LockWaitPolicy.DEFAULT
    ) : this(store, ExecutionState(callProvider), off, onSetSuffix, timeSource, lockWaitPolicy)

    private constructor(
        store: Store,
        state: ExecutionState,
        off: () -> Unit,
        onSetSuffix: (Any) -> Unit,
        timeSource: TimeSource,
        lockWaitPolicy: LockWaitPolicy
    ) : this(store, state, ExecutionLog(state), off, onSetSuffix, timeSource, lockWaitPolicy)

    private data class AcquiredLease(val leaseUntil: Long, val deadlineNanos: Long)

    private val key: String get() = stepKey(state.stepId)

    private val previousAttemptKey: String
        get() = stepKey(state.stepId, state.call?.attempt?.takeIf { it > 0 }?.dec())

    override val operationSuffix: Any get() = state.operationSuffix

    override fun isDone(stepId: StepId): Boolean =
        (stepKey(stepId) + "output").let { targetKey ->
            store.get<Try<*>>(targetKey)
                .logStoreFailure("is_done", targetKey, stepId)
                .fold(
                    onSuccess = { it?.isSuccess == true },
                    onFailure = { throw StoreAccessException(it) }
                )
        }

    override fun setStep(stepId: StepId) {
        state.beginStep(stepId)
    }

    override fun setLease(lease: Long) {
        state.leaseMs = LeasePolicy.validateLease(lease, timeSource.currentTimeMillis())
    }

    override fun setSuffix(suffix: Any) {
        onSetSuffix(suffix)
    }

    override fun setInput(value: Any): Result<Boolean> =
        (key + "input").let { store.set(it, value).logStoreFailure("set_input", it) }

    override fun idempotencyGate(): Result<Boolean> =
        (key + "output").let { store.set(it, null to null).logStoreFailure("idempotency_gate", it) }

    override fun setOutput(value: Try<Any>): Result<Boolean> =
        (key + "output").let { store.set(it, value).logStoreFailure("set_output", it) }

    override fun nanoTime(): Long = timeSource.nanoTime()

    override fun leaseDeadlineNanos(): Long =
        checkNotNull(state.activeDeadlineNanos) { "No active lease deadline outside step execution" }

    override fun <R : Any> originalOutput(): Result<Try<R>?> =
        (previousAttemptKey + "output").let { store.get<Try<R>>(it).logStoreFailure("original_output", it) }

    override fun isReplay() = state.isReplay

    override fun setPlay() {
        val wasReplay = isReplay()
        off()
        if (wasReplay && !isReplay()) {
            log.updateReplayMdc(false)
            log.replaySwitchedToLive()
        }
    }

    override fun <R : Any> execute(action: () -> Try<R>): Try<R> =
        log.withStepMdc {
            if (state.call == null) Try.state<R>(NO_CALL).also { log.noCall() }
            else tryLock() and { acquired ->
                if (acquired != null) executeWithLease(acquired, action) else Try.state(BLOCKED)
            }
        }

    private fun <R : Any> executeWithLease(acquired: AcquiredLease, action: () -> Try<R>): Try<R> {
        val startNanos = log.startStepTimer()
        var unlockResult: Result<Boolean>
        state.beginLease(acquired.leaseUntil, acquired.deadlineNanos)
        val stepResult = try {
            log.stepStarted()
            runProtectedAction(action)
        } finally {
            unlockResult = safeUnlock(acquired.leaseUntil)
            state.endLease()
        }
        val finalResult = if (stepResult.isError) stepResult else unlockResult and stepResult
        if (stepResult.stateStatusOrNull() != STALE) {
            val checkedAtNanos = timeSource.nanoTime()
            if (checkedAtNanos - acquired.deadlineNanos >= 0L) {
                log.lockLeaseOverrun(acquired.leaseUntil, acquired.deadlineNanos, checkedAtNanos, stepResult, unlockResult.getOrNull())
            }
        }
        return finalResult.also {
            log.stepCompleted(it, startNanos)
        }
    }

    private fun <R : Any> runProtectedAction(action: () -> Try<R>): Try<R> = try {
        action()
    } catch (e: StoreAccessException) {
        Try.error(e.cause)
    } catch (e: Exception) {
        val wrapped = e as? StepExecutionException ?: StepExecutionException(state.stepId, e)
        log.unexpectedException("execute", e)
        Try.failure(wrapped)
    }

    private fun safeUnlock(acquired: Long): Result<Boolean> = try {
        unlock(acquired)
    } catch (e: Exception) {
        Result.failure(e)
    }

    private fun tryLock(): Result<AcquiredLease?> {
        val lockKey = key + "timeout"
        val startNanos = log.startLockTimer()
        LeasePolicy.validateLease(state.leaseMs, timeSource.currentTimeMillis())
        val waitTimeoutMs = lockWaitPolicy.resolveWaitTimeoutMs(state.leaseMs)
        val waitDeadlineNanos = LeasePolicy.computeWaitDeadlineNanos(timeSource.nanoTime(), waitTimeoutMs)
        var attempts = 0
        var interrupted = false
        var sleepMs = INITIAL_POLL_INTERVAL_MS

        while (true) {
            attempts++
            tryAcquireOnce(lockKey, startNanos, attempts)?.let { return it }

            val remainingNanos = waitDeadlineNanos - timeSource.nanoTime()
            if (remainingNanos <= 0L) break

            log.lockContentionWait(attempts, startNanos)
            val remainingMs = (remainingNanos + 999_999L) / 1_000_000L
            val nextSleepMs = minOf(sleepMs, remainingMs)
            sleepMs = minOf(sleepMs * 2L, MAX_POLL_INTERVAL_MS)

            try {
                Thread.sleep(nextSleepMs)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                interrupted = true
                log.lockWaitInterrupted(e, attempts, startNanos)
                break
            }
        }

        log.lockBlocked(waitTimeoutMs, startNanos, attempts, interrupted)
        return Result.success(null)
    }

    private fun tryAcquireOnce(lockKey: String, startNanos: Long?, attempts: Int): Result<AcquiredLease?>? {
        val nowMillis = timeSource.currentTimeMillis()
        val nowNanos = timeSource.nanoTime()
        val leaseUntil = LeasePolicy.computeLeaseUntil(nowMillis, state.leaseMs)
        val acquired = AcquiredLease(leaseUntil, LeasePolicy.computeDeadlineNanos(nowNanos, state.leaseMs))
        return tryLockStep(lockKey, null, acquired, "lock_acquire") {
            log.lockAcquired(leaseUntil, startNanos, attempts)
        } ?: tryLockStep(lockKey, lessThen(nowMillis), acquired, "lock_steal") {
            log.lockStolenExpired(leaseUntil, startNanos, attempts)
        }
    }

    private inline fun tryLockStep(
        lockKey: String,
        expected: Any?,
        acquired: AcquiredLease,
        storeOp: String,
        onAcquired: () -> Unit
    ): Result<AcquiredLease?>? =
        store.set(lockKey, expected to acquired.leaseUntil)
            .logStoreFailure(storeOp, lockKey)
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

    private fun unlock(expected: Long): Result<Boolean> =
        (key + "timeout").let { lockKey ->
            store.set(lockKey, expected to null)
                .logStoreFailure("lock_unlock", lockKey)
                .onSuccess { released -> log.lockUnlockOutcome(expected, released) }
        }

    private fun stepKey(stepId: StepId, attempt: Int? = state.call?.attempt) =
        "${state.call?.operationName}:${state.call?.operationId}:$attempt:${state.stepSuffix}:$stepId:"

    private fun <T> Result<T>.logStoreFailure(
        storeOp: String,
        targetKey: String,
        targetStepId: StepId = state.stepId
    ): Result<T> = log.storeFailure(this, storeOp, targetKey, targetStepId)

    private companion object {
        const val INITIAL_POLL_INTERVAL_MS = 10L
        const val MAX_POLL_INTERVAL_MS = 200L
    }
}
