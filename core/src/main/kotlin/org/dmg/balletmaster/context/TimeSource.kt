package org.dmg.balletmaster.context

/**
 * Provides both wall-clock time (for distributed Store timestamps) and monotonic time
 * (for local deadline, overrun, and lock-wait measurements).
 */
interface TimeSource {
    fun currentTimeMillis(): Long
    fun nanoTime(): Long
}

object SystemTimeSource : TimeSource {
    override fun currentTimeMillis(): Long = System.currentTimeMillis()
    override fun nanoTime(): Long = System.nanoTime()
}
