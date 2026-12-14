package org.dmg.balletmaster.store

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Reusable Store Contract v0.2 conformance suite.
 * Every [Store] implementation (e.g., [InMemoryStore], future RedisStore) must pass all tests here.
 */
abstract class StoreContractTest {
    protected abstract fun createStore(): Store

    private fun uniqueKey(suffix: String): String = "{contract:${UUID.randomUUID()}:0}:$suffix"

    // --- Plain String KV ---

    @Test
    fun stringGetSetAndDeleteLifecycle() {
        val store = createStore()
        val key = uniqueKey("str")

        assertFalse(store.exists(key).getOrThrow())
        assertNull(store.get(key).getOrThrow())

        assertTrue(store.set(key, "hello").getOrThrow())
        assertTrue(store.exists(key).getOrThrow())
        assertEquals("hello", store.get(key).getOrThrow())

        assertTrue(store.set(key, "updated").getOrThrow())
        assertEquals("updated", store.get(key).getOrThrow())

        assertTrue(store.set(key, null).getOrThrow())
        assertFalse(store.exists(key).getOrThrow())
        assertNull(store.get(key).getOrThrow())
    }

    @Test
    fun stringCompareAndSetSemantics() {
        val store = createStore()
        val key = uniqueKey("cas-str")

        // Absent -> absent check
        assertTrue(store.compareAndSet(key, null, null).getOrThrow())
        assertFalse(store.exists(key).getOrThrow())

        // Insert when absent
        assertTrue(store.compareAndSet(key, null, "v1").getOrThrow())
        assertEquals("v1", store.get(key).getOrThrow())

        // Fails when expecting absent or wrong value
        assertFalse(store.compareAndSet(key, null, "v2").getOrThrow())
        assertFalse(store.compareAndSet(key, "wrong", "v2").getOrThrow())
        assertEquals("v1", store.get(key).getOrThrow())

        // Update on exact match
        assertTrue(store.compareAndSet(key, "v1", "v2").getOrThrow())
        assertEquals("v2", store.get(key).getOrThrow())

        // Delete on exact match
        assertFalse(store.compareAndSet(key, "v1", null).getOrThrow())
        assertTrue(store.compareAndSet(key, "v2", null).getOrThrow())
        assertFalse(store.exists(key).getOrThrow())
    }

    // --- Long Lease Operations ---

    @Test
    fun longSetIfAbsentAndCompareAndSetSemantics() {
        val store = createStore()
        val key = uniqueKey("lease:timeout")

        assertNull(store.getLong(key).getOrThrow())
        assertFalse(store.compareAndSet(key, 1000L, null).getOrThrow())

        assertTrue(store.setIfAbsent(key, 2000L).getOrThrow())
        assertTrue(store.exists(key).getOrThrow())
        assertEquals(2000L, store.getLong(key).getOrThrow())

        // Second setIfAbsent must fail
        assertFalse(store.setIfAbsent(key, 3000L).getOrThrow())
        assertEquals(2000L, store.getLong(key).getOrThrow())

        // Stale unlock must fail
        assertFalse(store.compareAndSet(key, 1999L, null).getOrThrow())
        assertEquals(2000L, store.getLong(key).getOrThrow())

        // Update with matching expected
        assertTrue(store.compareAndSet(key, 2000L, 2500L).getOrThrow())
        assertEquals(2500L, store.getLong(key).getOrThrow())

        // Exact unlock deletes key
        assertTrue(store.compareAndSet(key, 2500L, null).getOrThrow())
        assertFalse(store.exists(key).getOrThrow())
        assertNull(store.getLong(key).getOrThrow())
    }

    @Test
    fun longSetIfLessThanBoundarySemantics() {
        val store = createStore()
        val key = uniqueKey("steal:timeout")

        // Absent key cannot be stolen
        assertFalse(store.setIfLessThan(key, 5000L, 6000L).getOrThrow())
        assertFalse(store.exists(key).getOrThrow())

        assertTrue(store.setIfAbsent(key, 5000L).getOrThrow())

        // Active lease (current > threshold) and exact boundary (current == threshold) must fail
        assertFalse(store.setIfLessThan(key, 4999L, 7000L).getOrThrow())
        assertFalse(store.setIfLessThan(key, 5000L, 7000L).getOrThrow())
        assertEquals(5000L, store.getLong(key).getOrThrow())

        // Expired lease (current < threshold) succeeds
        assertTrue(store.setIfLessThan(key, 5001L, 7000L).getOrThrow())
        assertEquals(7000L, store.getLong(key).getOrThrow())
    }

    @Test
    fun longBoundaryValuesArePreservedWithoutOverflow() {
        val store = createStore()
        val key = uniqueKey("boundaries:timeout")

        assertTrue(store.setIfAbsent(key, Long.MIN_VALUE).getOrThrow())
        assertEquals(Long.MIN_VALUE, store.getLong(key).getOrThrow())

        assertTrue(store.setIfLessThan(key, Long.MIN_VALUE + 1L, Long.MAX_VALUE - 1L).getOrThrow())
        assertEquals(Long.MAX_VALUE - 1L, store.getLong(key).getOrThrow())

        assertTrue(store.setIfLessThan(key, Long.MAX_VALUE, Long.MAX_VALUE).getOrThrow())
        assertEquals(Long.MAX_VALUE, store.getLong(key).getOrThrow())

        assertTrue(store.compareAndSet(key, Long.MAX_VALUE, null).getOrThrow())
        assertNull(store.getLong(key).getOrThrow())
    }

    // --- Structured Field Records ---

    @Test
    fun fieldsReplaceDeleteAndMultiKeyGetField() {
        val store = createStore()
        val hashTag = "{fields:${UUID.randomUUID()}:0}"
        val keyA = "$hashTag::STEP_A:output"
        val keyB = "$hashTag::STEP_B:output"
        val keyC = "$hashTag::STEP_C:output"

        assertNull(store.getFields(keyA).getOrThrow())
        assertEquals(emptyMap<String, String?>(), store.getField(emptyList(), "status").getOrThrow())

        assertTrue(store.setFields(keyA, mapOf("status" to "SUCCESS", "payload" to "\"ok\"", "extra" to "1")).getOrThrow())
        assertTrue(store.exists(keyA).getOrThrow())
        assertEquals(
            mapOf("status" to "SUCCESS", "payload" to "\"ok\"", "extra" to "1"),
            store.getFields(keyA).getOrThrow()
        )

        // setFields replaces entire record (no lingering "extra")
        assertTrue(store.setFields(keyA, mapOf("status" to "SUCCESS", "payload" to "\"v2\"")).getOrThrow())
        assertEquals(
            mapOf("status" to "SUCCESS", "payload" to "\"v2\""),
            store.getFields(keyA).getOrThrow()
        )

        assertTrue(store.setFields(keyB, mapOf("status" to "FAILURE", "payload" to "{}")).getOrThrow())

        // Atomic multi-key status read across present, failed, and missing keys
        val statuses = store.getField(listOf(keyA, keyB, keyC), "status").getOrThrow()
        assertEquals(
            mapOf(
                keyA to "SUCCESS",
                keyB to "FAILURE",
                keyC to null
            ),
            statuses
        )

        // Missing field on existing record returns null for that key
        val missingFields = store.getField(listOf(keyA, keyC), "nonexistent").getOrThrow()
        assertEquals(mapOf(keyA to null, keyC to null), missingFields)

        // Empty map deletes key
        assertTrue(store.setFields(keyA, emptyMap()).getOrThrow())
        assertFalse(store.exists(keyA).getOrThrow())
        assertNull(store.getFields(keyA).getOrThrow())
    }

    // --- Concurrency & Atomicity ---

    @Test
    fun concurrentSetIfAbsentHasExactlyOneWinner() {
        val store = createStore()
        val key = uniqueKey("race-acquire:timeout")
        val threads = 16
        val start = CountDownLatch(1)
        val winners = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(threads)

        try {
            val futures = (1..threads).map { idx ->
                pool.submit {
                    start.await(5, TimeUnit.SECONDS)
                    if (store.setIfAbsent(key, 10_000L + idx).getOrThrow()) {
                        winners.incrementAndGet()
                    }
                }
            }
            start.countDown()
            futures.forEach { it.get(5, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        assertEquals(1, winners.get(), "Exactly one worker must win concurrent setIfAbsent")
    }

    @Test
    fun concurrentSetIfLessThanHasExactlyOneWinner() {
        val store = createStore()
        val key = uniqueKey("race-steal:timeout")
        assertTrue(store.setIfAbsent(key, 1000L).getOrThrow())

        val threads = 16
        val start = CountDownLatch(1)
        val winners = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(threads)

        try {
            val futures = (1..threads).map { idx ->
                pool.submit {
                    start.await(5, TimeUnit.SECONDS)
                    if (store.setIfLessThan(key, 2000L, 5000L + idx).getOrThrow()) {
                        winners.incrementAndGet()
                    }
                }
            }
            start.countDown()
            futures.forEach { it.get(5, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        assertEquals(1, winners.get(), "Exactly one worker must win concurrent lease takeover")
    }

    @Test
    fun concurrentStringCompareAndSetHasNoLostUpdates() {
        val store = createStore()
        val key = uniqueKey("race-cas")
        val threads = 8
        val incrementsPerThread = 25
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)

        try {
            val futures = (1..threads).map {
                pool.submit {
                    start.await(5, TimeUnit.SECONDS)
                    repeat(incrementsPerThread) {
                        while (true) {
                            val current = store.get(key).getOrThrow()
                            val next = ((current?.toInt() ?: 0) + 1).toString()
                            if (store.compareAndSet(key, current, next).getOrThrow()) break
                        }
                    }
                }
            }
            start.countDown()
            futures.forEach { it.get(10, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        assertEquals((threads * incrementsPerThread).toString(), store.get(key).getOrThrow())
    }

    @Test
    fun concurrentGetFieldObservesLinearizableMultiKeySnapshot() {
        val store = createStore()
        val iterations = 200
        val tornReads = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(2)

        try {
            repeat(iterations) { iter ->
                val hashTag = "{snap:${UUID.randomUUID()}:$iter}"
                val key1 = "$hashTag::STEP_1:output"
                val key2 = "$hashTag::STEP_2:output"
                val start = CountDownLatch(1)

                val writer = pool.submit {
                    start.await(5, TimeUnit.SECONDS)
                    // Strictly writes key1 before key2; (key1=null, key2=DONE) is impossible in an atomic snapshot
                    store.setFields(key1, mapOf("status" to "DONE", "payload" to "\"1\"")).getOrThrow()
                    store.setFields(key2, mapOf("status" to "DONE", "payload" to "\"2\"")).getOrThrow()
                }
                val reader = pool.submit {
                    start.await(5, TimeUnit.SECONDS)
                    repeat(5) {
                        val snapshot = store.getField(listOf(key1, key2), "status").getOrThrow()
                        if (snapshot[key1] == null && snapshot[key2] == "DONE") {
                            tornReads.incrementAndGet()
                        }
                    }
                }
                start.countDown()
                writer.get(5, TimeUnit.SECONDS)
                reader.get(5, TimeUnit.SECONDS)
            }
        } finally {
            pool.shutdownNow()
        }

        assertEquals(0, tornReads.get(), "getField must never observe a torn multi-key snapshot (key1=null, key2=DONE)")
    }
}
