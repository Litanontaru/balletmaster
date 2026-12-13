package org.dmg.balletmaster.context

import java.util.concurrent.atomic.AtomicLong

internal class TestTimeSource(
    initialMillis: Long = 10_000L,
    initialNanos: Long = 1_000_000_000L
) : TimeSource {
    private val wallMillis = AtomicLong(initialMillis)
    private val monoNanos = AtomicLong(initialNanos)

    override fun currentTimeMillis(): Long = wallMillis.get()

    override fun nanoTime(): Long = monoNanos.get()

    fun advanceMillis(deltaMillis: Long) {
        wallMillis.addAndGet(deltaMillis)
        monoNanos.addAndGet(deltaMillis * 1_000_000L)
    }

    fun advanceNanos(deltaNanos: Long) {
        monoNanos.addAndGet(deltaNanos)
    }

    fun setWallMillis(millis: Long) {
        wallMillis.set(millis)
    }

    fun setMonoNanos(nanos: Long) {
        monoNanos.set(nanos)
    }

    fun shiftWallMillis(deltaMillis: Long) {
        wallMillis.addAndGet(deltaMillis)
    }
}
