package org.dmg.balletmaster.state

import org.dmg.balletmaster.StepId
import org.dmg.balletmaster.context.StepStorage
import org.dmg.balletmaster.logging.StateLog
import org.dmg.balletmaster.logging.logStoreError
import org.dmg.balletmaster.store.Store
import org.dmg.balletmaster.util.plus

/**
 * Supervisor component responsible for inspecting, observing, and resolving
 * the current business state of a process instance based on stored execution facts
 * and versioned StateConfig rules.
 */
class ProcessSupervisor(
    private val store: Store,
    private val repository: StateConfigRepository = StoreStateConfigRepository(store)
) {
    /**
     * Resolves the current state of a process instance using a single atomic status snapshot
     * across all steps referenced by the active [StateConfig].
     *
     * @param operationName logical operation name (e.g., "order-flow")
     * @param operationId unique process instance identifier (e.g., "ord-123")
     * @param versionPrefix version mask / prefix (e.g., "1." for latest 1.x, or "" for latest overall)
     * @param stepClass class of the StepId type
     * @param stateClass class of the STATE type
     * @param attempt attempt number (default 0)
     * @param suffix execution suffix / milestone scope (default empty string)
     * @return [Result.success] with the resolved [STATE], or [Result.failure] if config not found or storage error occurs.
     */
    fun <S : StepId, STATE : Any> resolveState(
        operationName: String,
        operationId: String,
        versionPrefix: String = "",
        stepClass: Class<S>,
        stateClass: Class<STATE>,
        attempt: Int = 0,
        suffix: Any = ""
    ): Result<STATE> =
        repository.getLatest(operationName, versionPrefix, stepClass, stateClass) + { config ->
            config?.let { resolveWithConfig(operationName, operationId, versionPrefix, attempt, suffix, it) }
                ?: run {
                    StateLog.configNotFound(operationName, versionPrefix)
                    Result.failure(NoSuchElementException("StateConfig not found for operation='$operationName' with versionPrefix='$versionPrefix'"))
                }
        }

    private fun <S : StepId, STATE : Any> resolveWithConfig(
        operationName: String,
        operationId: String,
        versionPrefix: String,
        attempt: Int,
        suffix: Any,
        config: StateConfig<S, STATE>
    ): Result<STATE> {
        val steps = config.allReferencedSteps
        if (steps.isEmpty()) {
            return Result.success(config.defaultState).also {
                StateLog.resolved(operationName, operationId, attempt, suffix, config.version, versionPrefix, config.defaultState)
            }
        }

        val stepToKey = steps.associateWith { stepId ->
            StepStorage.outputKey(operationName, operationId, attempt, suffix, stepId)
        }
        val keysLabel = stepToKey.values.joinToString(",")
        return store.getField(stepToKey.values, StepStorage.STATUS_FIELD)
            .logStoreError(operationName, operationId, attempt, suffix, steps.singleOrNull(), "supervisor_step_check", keysLabel)
            .map { statuses ->
                config.evaluate { stepId ->
                    statuses[stepToKey.getValue(stepId)] == StepStorage.STATUS_SUCCESS
                }
            }
            .onSuccess { state ->
                StateLog.resolved(operationName, operationId, attempt, suffix, config.version, versionPrefix, state)
            }
    }
}

inline fun <reified S : StepId, reified STATE : Any> ProcessSupervisor.resolveState(
    operationName: String,
    operationId: String,
    versionPrefix: String = "",
    attempt: Int = 0,
    suffix: Any = ""
): Result<STATE> = resolveState(
    operationName = operationName,
    operationId = operationId,
    versionPrefix = versionPrefix,
    stepClass = S::class.java,
    stateClass = STATE::class.java,
    attempt = attempt,
    suffix = suffix
)
