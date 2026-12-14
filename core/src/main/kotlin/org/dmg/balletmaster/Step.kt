package org.dmg.balletmaster

import org.dmg.balletmaster.context.InternalContext
import org.dmg.balletmaster.context.LeasePolicy
import org.dmg.balletmaster.context.StoreAccessException
import org.dmg.balletmaster.context.TechStatus.SKIP
import org.dmg.balletmaster.context.TechStatus.STALE
import org.dmg.balletmaster.logging.ExecutionLog
import org.dmg.balletmaster.util.and
import kotlin.reflect.KType
import kotlin.reflect.typeOf

class Step<T : Any> private constructor(
    private val context: InternalContext,
    private val log: ExecutionLog,
    private val chain: Chain,
) {
    internal constructor(context: InternalContext, log: ExecutionLog) : this(context, log, Chain())

    infix fun step(stepId: StepId): Step<T> = next {
        val hasPrev = steps.isNotEmpty()
        addStep(stepId)
        if (hasPrev) {
            simple<T, T> { _, input -> context.setInput(input) and { Try.success(input) } }
        }
    }

    /**
     * Sets the lease duration (in milliseconds) for the current step only;
     * subsequent steps use [LeasePolicy.DEFAULT_LEASE] unless configured explicitly.
     *
     * The value must be at least [LeasePolicy.MIN_LEASE] ms and must not overflow
     * `leaseUntil` timestamp calculation.
     */
    infix fun lease(lease: Long): Step<T> = next {
        LeasePolicy.validateLease(lease)
        steps.lastOrNull()?.lease = lease
    }

    infix fun <R : Any> input(value: R): Step<R> = nextSimple { _, _ ->
        context.setInput(value) and { Try.success(value) }
    }

    infix fun gate(gate: (Context, T) -> Boolean): Step<T> = nextSimple { stepId, input ->
        tryStep(stepId, "gate") {
            if (gate(context, input)) {
                Try.success(input)
            } else {
                log.skippedGate()
                Try.state(SKIP)
            }
        }
    }

    inline infix fun <reified R : Any> map(noinline next: (Context, T) -> R): Step<R> =
        map(typeOf<R>(), next)

    fun <R : Any> map(resultType: KType, next: (Context, T) -> R): Step<R> = nextSimple { stepId, input ->
        context.idempotencyGate() and { allowed ->
            when {
                !allowed -> {
                    log.skippedIdempotent()
                    Try.state(SKIP)
                }
                context.isReplay() -> replayOrExecute(stepId, input, resultType, next)
                else -> executeMap(stepId, input, next)
            }
        }
    }

    infix fun milestone(milestone: (Context, T) -> Any): Step<T> = nextSimple { stepId, input ->
        tryStep(stepId, "milestone") {
            val newSuffix = milestone(context, input).also(context::setSuffix)
            log.milestoneUpdated(newSuffix)
            Try.success(input)
        }
    }

    fun checkPoint(): Step<T> = nextComplex { _, output ->
        if (output.isState || output.isError) {
            log.checkpointBypassed(output)
            output
        } else {
            val deadlineNanos = context.leaseDeadlineNanos()
            val checkedAtNanos = context.nanoTime()
            if (checkedAtNanos - deadlineNanos >= 0L) {
                log.checkpointStale(output, checkedAtNanos)
                Try.state(STALE)
            } else {
                context.setOutput(output)
                    .onSuccess { saved -> log.checkpointResult(output, saved) } and output
            }
        }
    }

    fun execute(): Try<T> = log.withChainMdc {
        val totalSteps = chain.steps.size
        log.chainStarted(totalSteps) { chain.steps.joinToString(",") { it.stepId.toString() } }

        var result: Try<Any> = Try.success(Unit)
        for (index in chain.steps.indices) {
            val step = chain.steps[index]
            context.setStep(step.stepId)
            step.lease?.let(context::setLease)
            result = context.execute { step.actions.fold(result) { acc, action -> action(step.stepId, acc) } }
            if (!result.isSuccess) {
                log.chainStopped(index + 1, totalSteps, result)
                break
            }
        }

        if (result.isSuccess) {
            log.chainCompleted(totalSteps)
        }

        @Suppress("UNCHECKED_CAST")
        result as Try<T>
    }

    private fun <R : Any> next(block: Chain.() -> Unit): Step<R> = Step(context, log, chain.apply(block))

    private fun <R : Any> nextSimple(action: (StepId, T) -> Try<R>): Step<R> = next { simple(action) }

    private fun nextComplex(action: (StepId, Try<T>) -> Try<T>): Step<T> = next { complex(action) }

    private fun <R : Any> replayOrExecute(stepId: StepId, input: T, resultType: KType, next: (Context, T) -> R): Try<R> =
        context.originalOutput<R>(resultType) and { original ->
            if (original != null) {
                log.replayCacheHit(original)
                original
            } else {
                log.replayCacheMiss()
                executeMap(stepId, input, next)
            }
        }

    private fun <R : Any> executeMap(stepId: StepId, input: T, next: (Context, T) -> R): Try<R> {
        context.setPlay()
        return tryStep(stepId, "map") { Try.success(next(context, input)) }
    }

    private inline fun <R : Any> tryStep(stepId: StepId, phase: String, block: () -> Try<R>): Try<R> =
        try {
            block()
        } catch (e: Exception) {
            e.toStepResult(stepId, phase)
        }

    private fun Exception.toStepResult(stepId: StepId, phase: String): Try<Nothing> =
        if (this is StoreAccessException) {
            Try.error(cause)
        } else {
            val wrapped = this as? StepExecutionException ?: StepExecutionException(stepId, this)
            log.stepException(phase, this)
            Try.failure(wrapped)
        }

    private class Chain {
        val steps = ArrayList<StepEntry>()

        fun addStep(stepId: StepId) {
            steps += StepEntry(stepId)
        }

        fun <T : Any, R : Any> simple(action: (StepId, T) -> Try<R>) {
            steps.lastOrNull()?.actions?.add { stepId, input ->
                @Suppress("UNCHECKED_CAST")
                input.map { value -> action(stepId, value as T) }
            }
        }

        fun <R : Any> complex(action: (StepId, Try<R>) -> Try<R>) {
            @Suppress("UNCHECKED_CAST")
            steps.lastOrNull()?.actions?.add(action as ((StepId, Try<Any>) -> Try<Any>))
        }
    }

    private class StepEntry(
        val stepId: StepId,
        var lease: Long? = null
    ) {
        val actions = ArrayList<(StepId, Try<Any>) -> Try<Any>>()
    }
}
