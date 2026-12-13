package org.dmg.balletmaster.logging

import org.dmg.balletmaster.StepId
import org.dmg.balletmaster.Try
import org.dmg.balletmaster.context.ExecutionState
import org.dmg.balletmaster.context.TechStatus.BLOCKED
import org.dmg.balletmaster.context.TechStatus.NO_CALL
import org.dmg.balletmaster.context.TechStatus.SKIP
import org.dmg.balletmaster.context.TechStatus.STALE

internal inline fun <T> Result<T>.logStoreFailure(
    storeOp: String,
    targetKey: String,
    crossinline contextAttrs: LogAttrs.() -> Unit
): Result<T> = onFailure { ex ->
    BalletLoggers.store.errorEvent("store.error", ex) {
        contextAttrs()
        attr("storeOp", storeOp)
        attr("key", targetKey)
    }
}

internal fun <T> Result<T>.logStoreError(
    operationName: String,
    storeOp: String,
    targetKey: String
): Result<T> = logStoreFailure(storeOp, targetKey) {
    attr(BalletMdc.OPERATION, operationName)
}

internal fun <T> Result<T>.logStoreError(
    operationName: String,
    operationId: String,
    attempt: Int,
    suffix: Any,
    stepId: StepId,
    storeOp: String,
    targetKey: String
): Result<T> = logStoreFailure(storeOp, targetKey) {
    correlation(operationName, operationId, attempt, suffix, stepId)
}

internal object StateLog {
    fun configSaved(operationName: String, version: String, rulesCount: Int) {
        BalletLoggers.state.infoEvent("state.config_saved") {
            attr(BalletMdc.OPERATION, operationName)
            attr("version", version)
            attr("rulesCount", rulesCount)
        }
    }

    fun configNotFound(operationName: String, versionPrefix: String) {
        BalletLoggers.state.warnEvent("state.config_not_found") {
            attr(BalletMdc.OPERATION, operationName)
            attr("versionPrefix", versionPrefix)
        }
    }

    fun resolved(
        operationName: String,
        operationId: String,
        attempt: Int,
        suffix: Any,
        version: String,
        versionPrefix: String,
        state: Any
    ) {
        BalletLoggers.state.debugEvent("state.resolved") {
            correlation(operationName, operationId, attempt, suffix)
            attr("version", version)
            attr("versionPrefix", versionPrefix)
            attr("state", safeStateLabel(state))
        }
    }
}

/**
 * Execution-scoped SDK event logger reading correlation and lease metadata
 * directly from the shared [ExecutionState].
 */
internal class ExecutionLog(
    @PublishedApi internal val state: ExecutionState
) {
    // --- MDC helpers ---

    inline fun <T> withChainMdc(block: () -> T): T =
        BalletMdc.withChainContext(state.call, block)

    inline fun <T> withStepMdc(block: () -> T): T =
        BalletMdc.withStepContext(state.call, state.stepId, state.stepSuffix, block)

    fun updateReplayMdc(isReplay: Boolean) = BalletMdc.updateReplay(isReplay)

    // --- Timers ---

    fun startLockTimer(): Long? = BalletLoggers.lock.startWarnTimer()

    fun startStepTimer(): Long? = BalletLoggers.step.startDebugTimer()

    fun startChainTimer(): Long? = BalletLoggers.step.startInfoTimer()

    // --- Store events ---

    fun <T> storeFailure(
        result: Result<T>,
        storeOp: String,
        targetKey: String,
        targetStepId: StepId = state.stepId
    ): Result<T> = result.logStoreFailure(storeOp, targetKey) {
        correlation(state.call, targetStepId, state.stepSuffix)
    }

    // --- Lock events ---

    fun lockAcquired(leaseUntil: Long, startNanos: Long?, attempts: Int) =
        BalletLoggers.lock.traceEvent("lock.acquired") {
            lockAcquireAttrs(leaseUntil, startNanos, attempts)
        }

    fun lockStolenExpired(leaseUntil: Long, startNanos: Long?, attempts: Int) =
        BalletLoggers.lock.warnEvent("lock.stolen_expired") {
            lockAcquireAttrs(leaseUntil, startNanos, attempts)
        }

    fun lockContentionWait(attemptNo: Int, startNanos: Long?) {
        BalletLoggers.lock.traceEvent("lock.contention_wait") {
            stepCorrelation()
            attr("attemptNo", attemptNo)
            attr("elapsedMs", elapsedMillis(startNanos))
        }
    }

    fun lockWaitInterrupted(error: InterruptedException, attempts: Int, startNanos: Long?) {
        BalletLoggers.lock.warnEvent("lock.wait_interrupted", error) {
            stepCorrelation()
            attr("attempts", attempts)
            attr("waitMs", elapsedMillis(startNanos))
        }
    }

    fun lockBlocked(waitTimeoutMs: Long, startNanos: Long?, attempts: Int, interrupted: Boolean) {
        BalletLoggers.lock.infoEvent("lock.blocked") {
            stepCorrelation()
            attr("status", BLOCKED)
            attr("leaseMs", state.leaseMs)
            attr("waitTimeoutMs", waitTimeoutMs)
            attr("waitMs", elapsedMillis(startNanos))
            attr("attempts", attempts)
            attr("interrupted", interrupted)
        }
    }

    fun lockUnlockOutcome(expectedLeaseUntil: Long, released: Boolean) {
        if (released) {
            BalletLoggers.lock.traceEvent("lock.released") {
                stepCorrelation()
                attr("leaseUntil", expectedLeaseUntil)
            }
        } else {
            BalletLoggers.lock.warnEvent("lock.stale_unlock_skipped") {
                stepCorrelation()
                attr("expectedLeaseUntil", expectedLeaseUntil)
            }
        }
    }

    fun lockLeaseOverrun(
        leaseUntil: Long,
        deadlineNanos: Long,
        checkedAtNanos: Long,
        result: Try<*>,
        unlockReleased: Boolean?
    ) {
        BalletLoggers.lock.warnEvent("lock.lease_overrun") {
            stepCorrelation()
            attr("leaseMs", state.leaseMs)
            attr("leaseUntil", leaseUntil)
            attr("deadlineNanos", deadlineNanos)
            attr("checkedAtNanos", checkedAtNanos)
            attr("outcome", result.outcomeLabel())
            attr("unlockReleased", unlockReleased)
        }
    }

    // --- Step, replay & checkpoint events ---

    fun noCall() {
        BalletLoggers.step.warnEvent("step.no_call") {
            attr(BalletMdc.STEP, state.stepId)
            attr("status", NO_CALL)
        }
    }

    fun stepStarted() {
        BalletLoggers.step.debugEvent("step.started") {
            stepCorrelation()
            attr("leaseMs", state.leaseMs)
            attr(BalletMdc.REPLAY, state.isReplay)
        }
    }

    fun stepCompleted(result: Try<*>, startNanos: Long?) {
        BalletLoggers.step.debugEvent("step.completed") {
            stepCorrelation()
            attr("outcome", result.outcomeLabel())
            attr("status", result.stateStatusOrNull())
            attr("durationMs", elapsedMillis(startNanos))
        }
    }

    fun stepException(phase: String, error: Exception) =
        BalletLoggers.step.infoEvent("step.exception") {
            stepExceptionAttrs(phase, error)
        }

    fun unexpectedException(phase: String, error: Exception) =
        BalletLoggers.step.warnEvent("step.exception") {
            stepExceptionAttrs(phase, error)
        }

    fun skippedGate() = logSkipped("step.skipped_gate")

    fun skippedIdempotent() = logSkipped("step.skipped_idempotent")

    fun replayCacheHit(original: Try<*>) {
        BalletLoggers.replay.debugEvent("replay.cache_hit") {
            stepCorrelation()
            attr("outcome", original.outcomeLabel())
        }
    }

    fun replayCacheMiss() {
        BalletLoggers.replay.debugEvent("replay.cache_miss") {
            stepCorrelation()
        }
    }

    fun replaySwitchedToLive() {
        BalletLoggers.replay.infoEvent("replay.switched_to_live") {
            stepCorrelation()
        }
    }

    fun milestoneUpdated(newSuffix: Any) {
        BalletLoggers.step.debugEvent("step.milestone_updated") {
            stepCorrelation()
            attr("newSuffix", newSuffix)
        }
    }

    fun checkpointBypassed(output: Try<*>) {
        BalletLoggers.step.traceEvent("step.checkpoint_bypassed") {
            stepCorrelation()
            attr("outcome", output.outcomeLabel())
            attr("status", output.stateStatusOrNull())
        }
    }

    fun checkpointResult(output: Try<*>, saved: Boolean) {
        if (saved) {
            BalletLoggers.step.debugEvent("step.checkpoint_saved") { checkpointAttrs(output) }
        } else {
            BalletLoggers.step.warnEvent("step.checkpoint_not_saved") { checkpointAttrs(output) }
        }
    }

    fun checkpointStale(suppressedOutput: Try<*>, checkedAtNanos: Long) {
        BalletLoggers.step.warnEvent("step.checkpoint_stale") {
            stepCorrelation()
            attr("status", STALE)
            attr("suppressedOutcome", suppressedOutput.outcomeLabel())
            attr("leaseMs", state.leaseMs)
            attr("leaseUntil", state.activeLeaseUntil)
            attr("deadlineNanos", state.activeDeadlineNanos)
            attr("checkedAtNanos", checkedAtNanos)
        }
    }

    // --- Chain events ---

    inline fun chainStarted(totalSteps: Int, stepsSummary: () -> String) {
        if (totalSteps <= 0) return
        BalletLoggers.step.debugEvent("chain.started") {
            correlation(state.call)
            attr("stepsCount", totalSteps)
            attr("steps", stepsSummary())
        }
    }

    fun chainStopped(executedSteps: Int, totalSteps: Int, result: Try<*>, startNanos: Long?) {
        BalletMdc.applyContext(state.call, state.stepId, state.stepSuffix)
        val status = result.stateStatusOrNull()
        if (status == SKIP) {
            BalletLoggers.step.debugEvent("chain.stopped") {
                chainStoppedAttrs(executedSteps, totalSteps, result, status, startNanos)
            }
        } else {
            BalletLoggers.step.infoEvent("chain.stopped") {
                chainStoppedAttrs(executedSteps, totalSteps, result, status, startNanos)
            }
        }
    }

    fun chainCompleted(totalSteps: Int, startNanos: Long?) {
        if (totalSteps <= 0) return
        BalletMdc.applyContext(state.call, null, state.operationSuffix)
        BalletLoggers.step.debugEvent("chain.completed") {
            correlation(state.call)
            attr("stepsCount", totalSteps)
            attr("durationMs", elapsedMillis(startNanos))
        }
    }

    // --- Private attribute helpers ---

    private fun LogAttrs.stepCorrelation() =
        correlation(state.call, state.stepId, state.stepSuffix)

    private fun LogAttrs.lockAcquireAttrs(leaseUntil: Long, startNanos: Long?, attempts: Int) {
        stepCorrelation()
        attr("leaseMs", state.leaseMs)
        attr("leaseUntil", leaseUntil)
        attr("waitMs", elapsedMillis(startNanos))
        attr("attempts", attempts)
    }

    private fun LogAttrs.stepExceptionAttrs(phase: String, error: Exception) {
        stepCorrelation()
        attr("phase", phase)
        attr("exception", safeExceptionName(error))
    }

    private fun LogAttrs.checkpointAttrs(output: Try<*>) {
        stepCorrelation()
        attr("outcome", output.outcomeLabel())
    }

    private fun LogAttrs.chainStoppedAttrs(
        executedSteps: Int,
        totalSteps: Int,
        result: Try<*>,
        status: Any?,
        startNanos: Long?
    ) {
        stepCorrelation()
        attr("executedSteps", executedSteps)
        attr("totalSteps", totalSteps)
        attr("outcome", result.outcomeLabel())
        attr("status", status)
        attr("durationMs", elapsedMillis(startNanos))
    }

    private fun logSkipped(event: String) {
        BalletLoggers.step.debugEvent(event) {
            stepCorrelation()
            attr("status", SKIP)
        }
    }
}
