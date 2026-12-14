package org.dmg.balletmaster.context

import org.dmg.balletmaster.ReplayedStepException
import org.dmg.balletmaster.StepExecutionException
import org.dmg.balletmaster.StepId
import org.dmg.balletmaster.Try
import org.dmg.balletmaster.logging.ExecutionLog
import org.dmg.balletmaster.store.PayloadCodec
import org.dmg.balletmaster.store.Store
import org.dmg.balletmaster.store.escapeKeySegment
import kotlin.reflect.KType
import kotlin.reflect.typeOf

/**
 * Encapsulates step Store key layout (with `{op:opId:attempt}` cluster hash tag)
 * and step data serialization/reads/writes.
 */
internal class StepStorage(
    private val store: Store,
    private val state: ExecutionState,
    private val log: ExecutionLog,
    private val codec: PayloadCodec
) {
    private data class FailurePayload(
        val stepId: String,
        val exceptionClass: String,
        val message: String?
    )

    fun lockKey(): String = stepKey(state.stepId) + "timeout"

    fun isDone(stepIds: Collection<StepId>): Boolean {
        if (stepIds.isEmpty()) return true
        val keys = stepIds.map { stepKey(it) + "output" }
        val keyLabel = keys.joinToString(",")
        return log.storeFailure(store.getField(keys, STATUS_FIELD), "is_done", keyLabel, stepIds.singleOrNull() ?: state.stepId)
            .fold(
                onSuccess = { statuses -> keys.all { statuses[it] == STATUS_SUCCESS } },
                onFailure = { throw StoreAccessException(it) }
            )
    }

    fun saveInput(value: Any): Result<Boolean> {
        val targetKey = stepKey(state.stepId) + "input"
        val result = runCatching { codec.encode(value) }.fold(
            onSuccess = { encoded -> store.set(targetKey, encoded) },
            onFailure = Result.Companion::failure
        )
        return log.storeFailure(result, "set_input", targetKey)
    }

    fun checkIdempotency(): Result<Boolean> {
        val targetKey = stepKey(state.stepId) + "output"
        return log.storeFailure(store.exists(targetKey).map { !it }, "idempotency_gate", targetKey)
    }

    fun saveOutput(value: Try<Any>): Result<Boolean> {
        val targetKey = stepKey(state.stepId) + "output"
        val result = runCatching { encodeOutputFields(value) }.fold(
            onSuccess = { fields -> store.setFields(targetKey, fields) },
            onFailure = Result.Companion::failure
        )
        return log.storeFailure(result, "set_output", targetKey)
    }

    fun <R : Any> loadOriginalOutput(resultType: KType): Result<Try<R>?> {
        val previousAttempt = state.call?.attempt?.takeIf { it > 0 }?.dec()
        val targetKey = stepKey(state.stepId, attempt = previousAttempt) + "output"
        val result = store.getFields(targetKey).mapCatching { fields ->
            fields?.let { decodeOutputFields<R>(it, resultType, targetKey) }
        }
        return log.storeFailure(result, "original_output", targetKey)
    }

    private fun encodeOutputFields(value: Try<Any>): Map<String, String> = value.fold(
        onFailure = { ex ->
            val failurePayload = toFailurePayload(ex)
            mapOf(
                STATUS_FIELD to STATUS_FAILURE,
                PAYLOAD_FIELD to codec.encode(failurePayload)
            )
        },
        onError = { error("Technical Try.Error must not be saved as step output") },
        onState = { error("Technical Try.State must not be saved as step output") },
        onSuccess = { payload ->
            mapOf(
                STATUS_FIELD to STATUS_SUCCESS,
                PAYLOAD_FIELD to codec.encode(payload)
            )
        }
    )

    private fun <R : Any> decodeOutputFields(
        fields: Map<String, String>,
        resultType: KType,
        targetKey: String
    ): Try<R> = when (val status = fields[STATUS_FIELD]) {
        STATUS_SUCCESS -> {
            val payload = fields[PAYLOAD_FIELD]
                ?: throw IllegalStateException("Missing '$PAYLOAD_FIELD' field in output record '$targetKey'")
            Try.success(codec.decode(payload, resultType))
        }
        STATUS_FAILURE -> {
            val payload = fields[PAYLOAD_FIELD]
                ?: throw IllegalStateException("Missing '$PAYLOAD_FIELD' field in output record '$targetKey'")
            val failure = codec.decode<FailurePayload>(payload, FAILURE_PAYLOAD_TYPE)
            val replayedCause = ReplayedStepException(failure.exceptionClass, failure.message)
            Try.failure(StepExecutionException(state.stepId, replayedCause))
        }
        else -> throw IllegalStateException("Unsupported output status '$status' in record '$targetKey'")
    }

    private fun toFailurePayload(ex: Throwable): FailurePayload {
        val stepEx = ex as? StepExecutionException
        val rootCause = stepEx?.cause ?: ex
        val stepIdLabel = (stepEx?.stepId ?: state.stepId).toString()
        return FailurePayload(
            stepId = stepIdLabel,
            exceptionClass = rootCause.javaClass.name,
            message = rootCause.message
        )
    }

    private fun stepKey(stepId: StepId, attempt: Int? = state.call?.attempt): String =
        stepPrefix(state.call?.operationName, state.call?.operationId, attempt, state.stepSuffix, stepId)

    companion object {
        const val STATUS_FIELD = "status"
        const val PAYLOAD_FIELD = "payload"
        const val STATUS_SUCCESS = "SUCCESS"
        const val STATUS_FAILURE = "FAILURE"

        private val FAILURE_PAYLOAD_TYPE: KType = typeOf<FailurePayload>()

        fun outputKey(
            operationName: Any?,
            operationId: Any?,
            attempt: Int?,
            suffix: Any,
            stepId: StepId
        ): String = stepPrefix(operationName, operationId, attempt, suffix, stepId) + "output"

        fun lockKey(
            operationName: Any?,
            operationId: Any?,
            attempt: Int?,
            suffix: Any,
            stepId: StepId
        ): String = stepPrefix(operationName, operationId, attempt, suffix, stepId) + "timeout"

        fun inputKey(
            operationName: Any?,
            operationId: Any?,
            attempt: Int?,
            suffix: Any,
            stepId: StepId
        ): String = stepPrefix(operationName, operationId, attempt, suffix, stepId) + "input"

        private fun stepPrefix(
            operationName: Any?,
            operationId: Any?,
            attempt: Int?,
            suffix: Any,
            stepId: StepId
        ): String {
            val op = escapeKeySegment(operationName)
            val id = escapeKeySegment(operationId)
            val att = escapeKeySegment(attempt)
            val sfx = escapeKeySegment(suffix)
            val step = escapeKeySegment(stepId)
            return "{$op:$id:$att}:$sfx:$step:"
        }
    }
}
