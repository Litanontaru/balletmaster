package org.dmg.balletmaster

import org.dmg.balletmaster.context.CallContextManager
import org.dmg.balletmaster.store.InMemoryStore
import org.dmg.balletmaster.store.Store
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test

class StoreErrorTest {

    enum class Steps : StepId {
        STEP_A,
        STEP_B
    }

    private class FailingStore(
        private val delegate: Store = InMemoryStore(),
        private val failSet: (String, String?) -> Throwable? = { _, _ -> null },
        private val failExists: (String) -> Throwable? = { null },
        private val failSetIfAbsent: (String, Long) -> Throwable? = { _, _ -> null },
        private val failCompareAndSetLong: (String, Long, Long?) -> Throwable? = { _, _, _ -> null },
        private val failSetFields: (String, Map<String, String>) -> Throwable? = { _, _ -> null },
        private val failGetFields: (String) -> Throwable? = { null },
        private val failGetField: (Collection<String>, String) -> Throwable? = { _, _ -> null }
    ) : Store by delegate {
        override fun set(key: String, value: String?): Result<Boolean> =
            failSet(key, value)?.let(Result.Companion::failure) ?: delegate.set(key, value)

        override fun exists(key: String): Result<Boolean> =
            failExists(key)?.let(Result.Companion::failure) ?: delegate.exists(key)

        override fun setIfAbsent(key: String, value: Long): Result<Boolean> =
            failSetIfAbsent(key, value)?.let(Result.Companion::failure) ?: delegate.setIfAbsent(key, value)

        override fun compareAndSet(key: String, expected: Long, newValue: Long?): Result<Boolean> =
            failCompareAndSetLong(key, expected, newValue)?.let(Result.Companion::failure)
                ?: delegate.compareAndSet(key, expected, newValue)

        override fun setFields(key: String, fields: Map<String, String>): Result<Boolean> =
            failSetFields(key, fields)?.let(Result.Companion::failure) ?: delegate.setFields(key, fields)

        override fun getFields(key: String): Result<Map<String, String>?> =
            failGetFields(key)?.let(Result.Companion::failure) ?: delegate.getFields(key)

        override fun getField(keys: Collection<String>, field: String): Result<Map<String, String?>> =
            failGetField(keys, field)?.let(Result.Companion::failure) ?: delegate.getField(keys, field)
    }

    @Test
    fun storeFailureOnLockAcquireReturnsErrorImmediately() {
        val storeError = RuntimeException("redis connection refused")
        val store = FailingStore(
            failSetIfAbsent = { key, _ -> if (key.endsWith(":timeout")) storeError else null }
        )
        val callContextManager = CallContextManager()
        val balletMaster = BalletMaster(store, callContextManager)

        callContextManager.store("op", "1", isReplay = false, attempt = 0)

        val result = balletMaster
            .start()
            .step(Steps.STEP_A)
            .input("A")
            .map { _, _ -> fail<String>("STEP_A must not execute when lock acquisition fails") }
            .checkPoint()
            .step(Steps.STEP_B)
            .map { _, _ -> fail<String>("STEP_B must not execute after STEP_A Error") }
            .checkPoint()
            .execute()

        callContextManager.clear()

        assertTrue(result.isError)
        assertFalse(result.isFailure)
        assertFalse(result.isState)
        assertEquals(Try.error<String>(storeError), result)
    }

    @Test
    fun storeFailureOnSetInputReturnsErrorAndSkipsCheckpointAndNextStep() {
        val storeError = RuntimeException("input write failed")
        val backingStore = InMemoryStore()
        val store = FailingStore(
            delegate = backingStore,
            failSet = { key, _ -> if (key.endsWith(":input")) storeError else null }
        )
        val callContextManager = CallContextManager()
        val balletMaster = BalletMaster(store, callContextManager)

        callContextManager.store("op", "2", isReplay = false, attempt = 0)

        val result = balletMaster
            .start()
            .step(Steps.STEP_A)
            .input("A")
            .map { _, _ -> fail<String>("map must not execute after setInput Error") }
            .checkPoint()
            .step(Steps.STEP_B)
            .map { _, _ -> fail<String>("STEP_B must not execute after STEP_A Error") }
            .checkPoint()
            .execute()

        callContextManager.clear()

        assertTrue(result.isError)
        assertEquals(Try.error<String>(storeError), result)
        assertNull(backingStore.getFields("{op:2:0}::STEP_A:output").getOrThrow())
        assertNull(backingStore.getFields("{op:2:0}::STEP_B:output").getOrThrow())
    }

    @Test
    fun storeFailureOnIdempotencyGateReturnsError() {
        val storeError = RuntimeException("idempotency gate failed")
        val store = FailingStore(
            failExists = { key -> if (key.endsWith(":output")) storeError else null }
        )
        val callContextManager = CallContextManager()
        val balletMaster = BalletMaster(store, callContextManager)

        callContextManager.store("op", "3", isReplay = false, attempt = 0)

        val result = balletMaster
            .start()
            .step(Steps.STEP_A)
            .input("A")
            .map { _, _ -> fail<String>("map must not execute when idempotencyGate fails") }
            .checkPoint()
            .execute()

        callContextManager.clear()

        assertTrue(result.isError)
        assertEquals(Try.error<String>(storeError), result)
    }

    @Test
    fun storeFailureOnCheckPointReturnsError() {
        val storeError = RuntimeException("checkpoint write failed")
        val store = FailingStore(
            failSetFields = { key, _ -> if (key.endsWith(":output")) storeError else null }
        )
        val callContextManager = CallContextManager()
        val balletMaster = BalletMaster(store, callContextManager)

        callContextManager.store("op", "4", isReplay = false, attempt = 0)

        val result = balletMaster
            .start()
            .step(Steps.STEP_A)
            .input("A")
            .map { _, v -> "$v-done" }
            .checkPoint()
            .step(Steps.STEP_B)
            .map { _, _ -> fail<String>("STEP_B must not execute after checkPoint Error") }
            .checkPoint()
            .execute()

        callContextManager.clear()

        assertTrue(result.isError)
        assertFalse(result.isFailure)
        assertEquals(Try.error<String>(storeError), result)
    }

    @Test
    fun storeFailureOnOriginalOutputDuringReplayReturnsErrorAndKeepsReplay() {
        val storeError = RuntimeException("replay read failed")
        val store = FailingStore(
            failGetFields = { key -> if (key == "{op:5:0}::STEP_A:output") storeError else null }
        )
        val callContextManager = CallContextManager()
        val balletMaster = BalletMaster(store, callContextManager)

        callContextManager.store("op", "5", isReplay = true, attempt = 0)

        val result = balletMaster
            .start()
            .step(Steps.STEP_A)
            .input("A")
            .map { _, _ -> fail<String>("live lambda must not run when replay lookup fails") }
            .checkPoint()
            .execute()

        assertTrue(result.isError)
        assertEquals(Try.error<String>(storeError), result)
        assertTrue(callContextManager.get()?.isReplay == true)

        callContextManager.clear()
    }

    @Test
    fun storeFailureOnTimeoutUnlockReturnsError() {
        val storeError = RuntimeException("unlock failed")
        val store = FailingStore(
            failCompareAndSetLong = { key, _, newValue ->
                if (key.endsWith(":timeout") && newValue == null) storeError else null
            }
        )
        val callContextManager = CallContextManager()
        val balletMaster = BalletMaster(store, callContextManager)

        callContextManager.store("op", "6", isReplay = false, attempt = 0)

        val result = balletMaster
            .start()
            .step(Steps.STEP_A)
            .input("A")
            .map { _, v -> "$v-done" }
            .checkPoint()
            .execute()

        callContextManager.clear()

        assertTrue(result.isError)
        assertEquals(Try.error<String>(storeError), result)
    }

    @Test
    fun storeFailureOnIsDoneInsideGateReturnsErrorInsteadOfSkip() {
        val storeError = RuntimeException("isDone read failed")
        val store = FailingStore(
            failGetField = { keys, _ -> if (keys.any { it.endsWith("STEP_A:output") }) storeError else null }
        )
        val callContextManager = CallContextManager()
        val balletMaster = BalletMaster(store, callContextManager)

        callContextManager.store("op", "7", isReplay = false, attempt = 0)

        val result = balletMaster
            .start()
            .step(Steps.STEP_B)
            .gate { ctx, _ -> ctx.isDone(Steps.STEP_A) }
            .map { _, _ -> fail<String>("STEP_B must not execute when isDone read fails") }
            .checkPoint()
            .execute()

        callContextManager.clear()

        assertTrue(result.isError)
        assertFalse(result.isState)
        assertFalse(result.isFailure)
        assertEquals(Try.error<String>(storeError), result)
    }
}
