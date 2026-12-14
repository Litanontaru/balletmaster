package org.dmg.balletmaster

class StepExecutionException(
    val stepId: StepId,
    override val cause: Throwable
) : RuntimeException("Step '$stepId' failed with: ${cause.message}", cause) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is StepExecutionException && stepId == other.stepId && cause == other.cause)

    override fun hashCode(): Int = 31 * stepId.hashCode() + cause.hashCode()

    override fun toString(): String = "StepExecutionException(stepId=$stepId, cause=$cause)"
}

/**
 * Represents the root cause of a failed step replayed from persistent [org.dmg.balletmaster.store.Store]
 * without serializing arbitrary [Throwable] graphs.
 */
class ReplayedStepException(
    val exceptionClass: String,
    override val message: String?
) : RuntimeException(message) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is ReplayedStepException && exceptionClass == other.exceptionClass && message == other.message)

    override fun hashCode(): Int = 31 * exceptionClass.hashCode() + (message?.hashCode() ?: 0)

    override fun toString(): String = if (message != null) "$exceptionClass: $message" else exceptionClass
}
