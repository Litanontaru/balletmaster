package org.dmg.balletmaster.context

import java.lang.System.currentTimeMillis

/**
 * Centralized lease duration boundaries and timestamp calculation safeguards.
 */
object LeasePolicy {
    /**
     * Operational lower bound for step lease duration (in milliseconds).
     *
     * Rejects sub-second lease durations where clock skew, GC pauses, thread scheduling,
     * and Store round-trip latency become comparable to the lease itself.
     * This is an operational safeguard, not a mathematical guarantee against long pauses.
     */
    const val MIN_LEASE: Long = 1_000L

    /**
     * Default step lease duration (in milliseconds) applied when a step does not override lease.
     */
    const val DEFAULT_LEASE: Long = MIN_LEASE

    internal fun validateLease(lease: Long, now: Long = currentTimeMillis()): Long {
        require(lease >= MIN_LEASE) {
            "Lease must be at least $MIN_LEASE ms, got $lease"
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
}
