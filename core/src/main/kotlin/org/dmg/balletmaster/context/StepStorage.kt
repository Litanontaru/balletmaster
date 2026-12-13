package org.dmg.balletmaster.context

import org.dmg.balletmaster.StepId
import org.dmg.balletmaster.Try
import org.dmg.balletmaster.logging.ExecutionLog
import org.dmg.balletmaster.store.Store

/**
 * Encapsulates step Store key layout and step data reads/writes.
 */
internal class StepStorage(
    private val store: Store,
    private val state: ExecutionState,
    private val log: ExecutionLog
) {
    fun lockKey(): String = stepKey(state.stepId) + "timeout"

    fun isDone(stepId: StepId): Boolean =
        (stepKey(stepId) + "output").let { targetKey ->
            log.storeFailure(store.get<Try<*>>(targetKey), "is_done", targetKey, stepId)
                .fold(
                    onSuccess = { it?.isSuccess == true },
                    onFailure = { throw StoreAccessException(it) }
                )
        }

    fun saveInput(value: Any): Result<Boolean> =
        (stepKey(state.stepId) + "input").let { targetKey ->
            log.storeFailure(store.set(targetKey, value), "set_input", targetKey)
        }

    fun checkIdempotency(): Result<Boolean> =
        (stepKey(state.stepId) + "output").let { targetKey ->
            log.storeFailure(store.set(targetKey, null to null), "idempotency_gate", targetKey)
        }

    fun saveOutput(value: Try<Any>): Result<Boolean> =
        (stepKey(state.stepId) + "output").let { targetKey ->
            log.storeFailure(store.set(targetKey, value), "set_output", targetKey)
        }

    fun <R : Any> loadOriginalOutput(): Result<Try<R>?> {
        val previousAttempt = state.call?.attempt?.takeIf { it > 0 }?.dec()
        val targetKey = stepKey(state.stepId, attempt = previousAttempt) + "output"
        return log.storeFailure(store.get<Try<R>>(targetKey), "original_output", targetKey)
    }

    private fun stepKey(stepId: StepId, attempt: Int? = state.call?.attempt): String =
        stepPrefix(state.call?.operationName, state.call?.operationId, attempt, state.stepSuffix, stepId)

    companion object {
        fun outputKey(
            operationName: Any?,
            operationId: Any?,
            attempt: Int?,
            suffix: Any,
            stepId: StepId
        ): String = stepPrefix(operationName, operationId, attempt, suffix, stepId) + "output"

        private fun stepPrefix(
            operationName: Any?,
            operationId: Any?,
            attempt: Int?,
            suffix: Any,
            stepId: StepId
        ): String = "$operationName:$operationId:$attempt:$suffix:$stepId:"
    }
}
