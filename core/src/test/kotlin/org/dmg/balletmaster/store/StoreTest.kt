package org.dmg.balletmaster.store

import org.dmg.balletmaster.BalletMaster
import org.dmg.balletmaster.StepId
import org.dmg.balletmaster.Try
import org.dmg.balletmaster.context.CallContextManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

class StoreTest {
    enum class StepIds : StepId {
        NOTIFY_STEP
    }

    @Test
    fun workflowStepReturningUnitCheckpointsAndReplaysWithoutCrash() {
        val store = InMemoryStore()
        val callContextManager = CallContextManager {}
        val balletMaster = BalletMaster(store, callContextManager)
        val stepExecutionCount = AtomicInteger(0)

        // Attempt 0: execute a side-effect step returning Unit
        callContextManager.store("op", "200", isReplay = false, attempt = 0)

        val resultAttempt0 = balletMaster
            .start()
            .step(StepIds.NOTIFY_STEP)
            .input("event-payload")
            .map { _, _ ->
                stepExecutionCount.incrementAndGet()
                Unit
            }
            .checkPoint()
            .execute()

        assertTrue(resultAttempt0.isSuccess)
        assertEquals(Try.success(Unit), resultAttempt0)
        assertEquals(1, stepExecutionCount.get())

        // Verify Unit output is stored under structured hash-tagged checkpoint key
        val storedOutput = store.getFields("{op:200:0}::NOTIFY_STEP:output").getOrThrow()
        assertEquals(mapOf("status" to "SUCCESS", "payload" to "{}"), storedOutput)

        // Attempt 1: Replay the workflow
        callContextManager.store("op", "200", isReplay = true, attempt = 0)

        val resultAttempt1 = balletMaster
            .start()
            .step(StepIds.NOTIFY_STEP)
            .input("event-payload")
            .map { _, _ ->
                stepExecutionCount.incrementAndGet()
                Unit
            }
            .checkPoint()
            .execute()

        callContextManager.clear()

        assertTrue(resultAttempt1.isSuccess)
        assertEquals(Try.success(Unit), resultAttempt1)
        assertEquals(1, stepExecutionCount.get())
    }

    @Test
    fun keyEscapingPreventsDelimiterAndHashTagCollisions() {
        val escapedA = escapeKeySegment("a:b")
        val escapedB = escapeKeySegment("a%3Ab")
        assertNotEquals(escapedA, escapedB)
        assertEquals("a%3Ab", escapedA)
        assertEquals("a%253Ab", escapedB)
        assertEquals("%7Btag%7D", escapeKeySegment("{tag}"))

        // Operations whose segments would collide without escaping remain isolated in Store
        val store = InMemoryStore()
        val ccm = CallContextManager()
        val bm = BalletMaster(store, ccm)

        ccm.store("a:b", "c", isReplay = false, attempt = 0)
        try {
            assertEquals(
                Try.success("first"),
                bm.start().step(StepIds.NOTIFY_STEP).map { _, _ -> "first" }.checkPoint().execute()
            )
        } finally {
            ccm.clear()
        }

        ccm.store("a", "b:c", isReplay = false, attempt = 0)
        try {
            assertEquals(
                Try.success("second"),
                bm.start().step(StepIds.NOTIFY_STEP).map { _, _ -> "second" }.checkPoint().execute()
            )
        } finally {
            ccm.clear()
        }

        assertEquals(
            mapOf("status" to "SUCCESS", "payload" to "\"first\""),
            store.getFields("{a%3Ab:c:0}::NOTIFY_STEP:output").getOrThrow()
        )
        assertEquals(
            mapOf("status" to "SUCCESS", "payload" to "\"second\""),
            store.getFields("{a:b%3Ac:0}::NOTIFY_STEP:output").getOrThrow()
        )
    }
}
