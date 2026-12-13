package org.dmg.balletmaster.context

import java.lang.System.currentTimeMillis

/**
 * Centralized lease duration boundaries and timestamp calculation safeguards.
 */
object LeasePolicy {
    private const val NANOS_PER_MILLI: Long = 1_000_000L

    /**
     * Operational lower bound for step lease duration (in milliseconds).
     *
     * Rejects sub-second lease durations where clock skew, GC pauses, thread scheduling,
     * and Store round-trip latency become comparable to the lease itself.
     * This is an operational safeguard, not a mathematical guarantee against long pauses.
     */
    const val MIN_LEASE: Long = 1_000L

    /**
     * Upper bound for step lease duration (in milliseconds) ensuring safe conversion to
     * nanoseconds and wraparound-safe monotonic deadline comparisons.
     */
    const val MAX_LEASE: Long = Long.MAX_VALUE / (2L * NANOS_PER_MILLI)

    /**
     * Default step lease duration (in milliseconds) applied when a step does not override lease.
     */
    const val DEFAULT_LEASE: Long = MIN_LEASE

    internal fun validateLease(lease: Long, now: Long = currentTimeMillis()): Long {
        require(lease >= MIN_LEASE) {
            "Lease must be at least $MIN_LEASE ms, got $lease"
        }
        require(lease <= MAX_LEASE) {
            "Lease must be at most $MAX_LEASE ms, got $lease"
        }
        require(now >= 0L) {
            "Current timestamp must be non-negative, got $now"
        }
        require(lease < Long.MAX_VALUE - now) {
            "Lease $lease ms is too large and would overflow leaseUntil calculation at now=$now"
        }
        return lease
    }

    internal fun computeLeaseUntil(now: Long, lease: Long): Long {
        validateLease(lease, now)
        return now + lease
    }

    internal fun computeDeadlineNanos(startNanos: Long, lease: Long): Long {
        require(lease in MIN_LEASE..MAX_LEASE) {
            "Lease must be between $MIN_LEASE and $MAX_LEASE ms, got $lease"
        }
        return startNanos + lease * NANOS_PER_MILLI
    }

    internal fun computeWaitDeadlineNanos(startNanos: Long, waitTimeoutMs: Long): Long {
        require(waitTimeoutMs in 0L..MAX_LEASE) {
            "Lock wait timeout must be between 0 and $MAX_LEASE ms, got $waitTimeoutMs"
        }
        return startNanos + waitTimeoutMs * NANOS_PER_MILLI
    }
}
