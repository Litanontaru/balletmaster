package org.dmg.balletmaster.context

import org.dmg.balletmaster.StepId

/**
 * Shared mutable execution data for a single chain/step lifecycle.
 */
internal class ExecutionState(
    private val callProvider: () -> CallContext?
) {
    val call: CallContext? get() = callProvider()

    var stepId: StepId = DefaultStep
    var stepSuffix: Any = ""
    var leaseMs: Long = LeasePolicy.DEFAULT_LEASE
    var activeLeaseUntil: Long? = null
    var activeDeadlineNanos: Long? = null

    var chainStartNanos: Long? = null
    var stepStartNanos: Long? = null
    var lockWaitStartNanos: Long? = null
    var lockAttempts: Int = 0

    val operationSuffix: Any get() = call?.operationSuffix ?: ""
    val isReplay: Boolean get() = call?.isReplay ?: false

    fun beginStep(nextStepId: StepId) {
        stepId = nextStepId
        stepSuffix = operationSuffix
        leaseMs = LeasePolicy.DEFAULT_LEASE
        stepStartNanos = null
        lockWaitStartNanos = null
        lockAttempts = 0
    }

    fun beginLease(leaseUntil: Long, deadlineNanos: Long) {
        activeLeaseUntil = leaseUntil
        activeDeadlineNanos = deadlineNanos
    }

    fun endLease() {
        activeLeaseUntil = null
        activeDeadlineNanos = null
    }
}
