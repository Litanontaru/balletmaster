package org.dmg.balletmaster.context

/**
 * Controls how long a contending worker waits for an occupied step lock
 * before returning [TechStatus.BLOCKED].
 */
sealed interface LockWaitPolicy {
    fun resolveWaitTimeoutMs(leaseMs: Long): Long

    /** Performs a single acquire attempt without sleeping or polling. */
    data object FailFast : LockWaitPolicy {
        override fun resolveWaitTimeoutMs(leaseMs: Long): Long = 0L
    }

    /** Waits at most `min(leaseMs, maxWaitMs)` milliseconds. */
    data class Bounded(val maxWaitMs: Long) : LockWaitPolicy {
        init {
            require(maxWaitMs in 0L..LeasePolicy.MAX_LEASE) {
                "maxWaitMs must be between 0 and ${LeasePolicy.MAX_LEASE} ms, got $maxWaitMs"
            }
        }

        override fun resolveWaitTimeoutMs(leaseMs: Long): Long = minOf(leaseMs, maxWaitMs)
    }

    /** Waits up to the full step lease duration. */
    data object UpToLease : LockWaitPolicy {
        override fun resolveWaitTimeoutMs(leaseMs: Long): Long = leaseMs
    }

    companion object {
        const val DEFAULT_MAX_WAIT_MS: Long = 1_000L
        val DEFAULT: LockWaitPolicy = Bounded(DEFAULT_MAX_WAIT_MS)
    }
}
