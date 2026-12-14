package org.dmg.balletmaster

interface Context {
    fun isDone(stepId: StepId): Boolean = isDone(listOf(stepId))
    fun isDone(first: StepId, second: StepId, vararg rest: StepId): Boolean = isDone(listOf(first, second, *rest))
    fun isDone(stepIds: Collection<StepId>): Boolean

    val operationSuffix: Any
    val suffix: Any get() = operationSuffix
}
