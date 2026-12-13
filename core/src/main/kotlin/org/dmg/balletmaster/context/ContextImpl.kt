package org.dmg.balletmaster.context

import org.dmg.balletmaster.StepExecutionException
import org.dmg.balletmaster.StepId
import org.dmg.balletmaster.Try
import org.dmg.balletmaster.context.TechStatus.BLOCKED
import org.dmg.balletmaster.context.TechStatus.NO_CALL
import org.dmg.balletmaster.logging.ExecutionLog
import org.dmg.balletmaster.store.Store
import org.dmg.balletmaster.util.and

internal class StoreAccessException(override val cause: Throwable) : RuntimeException(cause)

class ContextImpl internal constructor(
    private val store: Store,
    internal val state: ExecutionState,
    private val log: ExecutionLog,
    private val lock: StepLock,
    private val off: () -> Unit,
    private val onSetSuffix: (Any) -> Unit,
    private val timeSource: TimeSource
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

    private constructor(
        store: Store,
        state: ExecutionState,
        log: ExecutionLog,
        off: () -> Unit,
        onSetSuffix: (Any) -> Unit,
        timeSource: TimeSource,
        lockWaitPolicy: LockWaitPolicy
    ) : this(store, state, log, StepLock(store, state, log, timeSource, lockWaitPolicy), off, onSetSuffix, timeSource)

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
            if (state.call == null) {
                log.noCall()
                Try.state(NO_CALL)
            } else {
                val lockKey = key + "timeout"
                lock.acquire(lockKey) and { acquired ->
                    if (acquired == null) {
                        Try.state(BLOCKED)
                    } else {
                        var unlockResult: Result<Boolean>
                        state.beginLease(acquired.leaseUntil, acquired.deadlineNanos)
                        val stepResult = try {
                            log.stepStarted()
                            runProtectedAction(action)
                        } finally {
                            unlockResult = lock.release(lockKey, acquired.leaseUntil)
                            state.endLease()
                        }
                        val finalResult = if (stepResult.isError) stepResult else unlockResult and stepResult
                        lock.checkOverrun(acquired, stepResult, unlockResult)
                        finalResult.also(log::stepCompleted)
                    }
                }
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

    private fun stepKey(stepId: StepId, attempt: Int? = state.call?.attempt) =
        "${state.call?.operationName}:${state.call?.operationId}:$attempt:${state.stepSuffix}:$stepId:"

    private fun <T> Result<T>.logStoreFailure(
        storeOp: String,
        targetKey: String,
        targetStepId: StepId = state.stepId
    ): Result<T> = log.storeFailure(this, storeOp, targetKey, targetStepId)
}
