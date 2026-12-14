package org.dmg.balletmaster.context

import org.dmg.balletmaster.StepExecutionException
import org.dmg.balletmaster.StepId
import org.dmg.balletmaster.Try
import org.dmg.balletmaster.context.TechStatus.BLOCKED
import org.dmg.balletmaster.context.TechStatus.NO_CALL
import org.dmg.balletmaster.logging.ExecutionLog
import org.dmg.balletmaster.store.JacksonPayloadCodec
import org.dmg.balletmaster.store.PayloadCodec
import org.dmg.balletmaster.store.Store
import org.dmg.balletmaster.util.and
import kotlin.reflect.KType

internal class StoreAccessException(override val cause: Throwable) : RuntimeException(cause)

class ContextImpl internal constructor(
    internal val state: ExecutionState,
    private val log: ExecutionLog,
    private val storage: StepStorage,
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
        lockWaitPolicy: LockWaitPolicy = LockWaitPolicy.DEFAULT,
        payloadCodec: PayloadCodec = JacksonPayloadCodec()
    ) : this(store, ExecutionState(callProvider), off, onSetSuffix, timeSource, lockWaitPolicy, payloadCodec)

    private constructor(
        store: Store,
        state: ExecutionState,
        off: () -> Unit,
        onSetSuffix: (Any) -> Unit,
        timeSource: TimeSource,
        lockWaitPolicy: LockWaitPolicy,
        payloadCodec: PayloadCodec
    ) : this(store, state, ExecutionLog(state), off, onSetSuffix, timeSource, lockWaitPolicy, payloadCodec)

    private constructor(
        store: Store,
        state: ExecutionState,
        log: ExecutionLog,
        off: () -> Unit,
        onSetSuffix: (Any) -> Unit,
        timeSource: TimeSource,
        lockWaitPolicy: LockWaitPolicy,
        payloadCodec: PayloadCodec
    ) : this(
        state,
        log,
        StepStorage(store, state, log, payloadCodec),
        StepLock(store, state, log, timeSource, lockWaitPolicy),
        off,
        onSetSuffix,
        timeSource
    )

    override val operationSuffix: Any get() = state.operationSuffix

    override fun isDone(stepIds: Collection<StepId>): Boolean = storage.isDone(stepIds)

    override fun setStep(stepId: StepId) {
        state.beginStep(stepId)
    }

    override fun setLease(lease: Long) {
        state.leaseMs = LeasePolicy.validateLease(lease, timeSource.currentTimeMillis())
    }

    override fun setSuffix(suffix: Any) {
        onSetSuffix(suffix)
    }

    override fun setInput(value: Any): Result<Boolean> = storage.saveInput(value)

    override fun idempotencyGate(): Result<Boolean> = storage.checkIdempotency()

    override fun setOutput(value: Try<Any>): Result<Boolean> = storage.saveOutput(value)

    override fun nanoTime(): Long = timeSource.nanoTime()

    override fun leaseDeadlineNanos(): Long = checkNotNull(state.activeDeadlineNanos) { "No active lease deadline outside step execution" }

    override fun <R : Any> originalOutput(resultType: KType): Result<Try<R>?> = storage.loadOriginalOutput(resultType)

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
                val lockKey = storage.lockKey()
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
}
