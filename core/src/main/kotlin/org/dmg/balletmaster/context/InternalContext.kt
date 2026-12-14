package org.dmg.balletmaster.context

import org.dmg.balletmaster.Context
import org.dmg.balletmaster.StepId
import org.dmg.balletmaster.Try
import kotlin.reflect.KType

interface InternalContext : Context {
    fun setStep(stepId: StepId)
    fun setLease(lease: Long)
    fun setInput(value: Any): Result<Boolean>
    fun idempotencyGate(): Result<Boolean>
    fun setOutput(value: Try<Any>): Result<Boolean>
    fun setSuffix(suffix: Any)
    fun nanoTime(): Long
    fun leaseDeadlineNanos(): Long

    // REPLAY

    fun <R : Any> originalOutput(resultType: KType): Result<Try<R>?>
    fun isReplay(): Boolean
    fun setPlay()

    // MAIN
    fun <R : Any> execute(action: () -> Try<R>): Try<R>
}
