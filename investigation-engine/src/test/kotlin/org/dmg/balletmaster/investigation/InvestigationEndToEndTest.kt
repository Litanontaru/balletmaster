package org.dmg.balletmaster.investigation

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.encoder.JsonEncoder
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.OutputStreamAppender
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.dmg.balletmaster.BalletMaster
import org.dmg.balletmaster.StepId
import org.dmg.balletmaster.context.CallContextManager
import org.dmg.balletmaster.context.LeasePolicy
import org.dmg.balletmaster.context.TimeSource
import org.dmg.balletmaster.loki.LokiClientConfig
import org.dmg.balletmaster.loki.LokiLogParser
import org.dmg.balletmaster.loki.LokiOperationObservationSource
import org.dmg.balletmaster.loki.LokiQueryClient
import org.dmg.balletmaster.observation.Completeness
import org.dmg.balletmaster.observation.OperationQuery
import org.dmg.balletmaster.store.InMemoryStore
import org.dmg.balletmaster.store.Store
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.URI
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Full pipeline verification:
 * core (BalletMaster on INFO) -> Logback JsonEncoder -> mock Loki -> LokiOperationObservationSource -> OperationInvestigator.
 */
class InvestigationEndToEndTest {

    enum class Steps : StepId {
        RESERVE_FUNDS,
        CAPTURE_PAYMENT
    }

    private lateinit var server: HttpServer
    private var port: Int = 0
    private var handler: (HttpExchange) -> Unit = {}

    private lateinit var loggerContext: LoggerContext
    private lateinit var sdkLogger: Logger
    private lateinit var logOutput: ByteArrayOutputStream
    private lateinit var appender: OutputStreamAppender<ILoggingEvent>
    private var previousLevel: Level? = null

    @BeforeEach
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        port = server.address.port
        server.createContext("/loki/api/v1/query_range") { ex -> handler(ex) }
        server.start()

        loggerContext = LoggerFactory.getILoggerFactory() as LoggerContext
        sdkLogger = loggerContext.getLogger("org.dmg.balletmaster")
        previousLevel = sdkLogger.level
        sdkLogger.level = Level.INFO

        val encoder = JsonEncoder().apply {
            context = loggerContext
            start()
        }
        logOutput = ByteArrayOutputStream()
        appender = OutputStreamAppender<ILoggingEvent>().apply {
            context = loggerContext
            this.encoder = encoder
            setOutputStream(logOutput)
            start()
        }
        sdkLogger.addAppender(appender)
    }

    @AfterEach
    fun tearDown() {
        sdkLogger.detachAppender(appender)
        appender.stop()
        sdkLogger.level = previousLevel
        server.stop(0)
    }

    private fun serveLines(lines: List<String>) {
        val baseTsNs = 1731880000000000000L
        val payload = mapOf(
            "status" to "success",
            "data" to mapOf(
                "resultType" to "streams",
                "result" to listOf(
                    mapOf(
                        "stream" to mapOf("app" to "payments", "environment" to "prod"),
                        "values" to lines.mapIndexed { idx, line ->
                            listOf((baseTsNs + idx * 1_000_000L).toString(), line)
                        }
                    )
                )
            )
        )
        val json = LokiLogParser.mapper.writeValueAsString(payload)
        handler = { ex ->
            val bytes = json.toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.set("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
    }

    private fun createInvestigator(): OperationInvestigator {
        val client = LokiQueryClient(LokiClientConfig(baseUrl = URI.create("http://127.0.0.1:$port")))
        return OperationInvestigator(LokiOperationObservationSource(client))
    }

    @Test
    fun endToEndDiagnosesStoreErrorFromRealCoreLogs() {
        val delegate = InMemoryStore()
        val failingStore = object : Store by delegate {
            override fun setFields(key: String, fields: Map<String, String>): Result<Boolean> =
                if (key.endsWith(":output")) Result.failure(RuntimeException("redis connection reset"))
                else delegate.setFields(key, fields)
        }
        val ccm = CallContextManager()
        val bm = BalletMaster(failingStore, ccm)

        ccm.store("payFlow", "pay-err-1", isReplay = false, attempt = 0)
        try {
            val res = bm.start()
                .step(Steps.RESERVE_FUNDS)
                .map { _, _ -> "reserved" }
                .checkPoint()
                .execute()
            assertTrue(res.isError)
        } finally {
            ccm.clear()
        }

        appender.stop()
        val lines = logOutput.toString(StandardCharsets.UTF_8).lines().map { it.trim() }.filter { it.isNotBlank() }
        serveLines(lines)

        val now = Instant.now()
        val report = createInvestigator().investigate(
            OperationQuery(
                app = "payments",
                environment = "prod",
                operationId = "pay-err-1",
                start = now.minusSeconds(60),
                end = now
            )
        )

        assertEquals("loki", report.provider)
        assertEquals(Completeness.COMPLETE, report.completeness)
        assertEquals(InvestigationStatus.INFRASTRUCTURE_ERROR, report.summaryStatus)
        assertEquals(FindingType.STORE_INFRASTRUCTURE_ERROR, report.findings.single().type)
        assertEquals(FindingSeverity.CRITICAL, report.findings.single().severity)
        assertTrue(report.findings.single().summary.contains("set_output"))
    }

    @Test
    fun endToEndDiagnosesLeaseRaceAndContentionFromRealCoreLogs() {
        val store = InMemoryStore()
        val ccm = CallContextManager()
        val nowMillis = AtomicLong(10_000L)
        val nowNanos = AtomicLong(1_000_000_000L)
        val timeSource = object : TimeSource {
            override fun currentTimeMillis(): Long = nowMillis.get()
            override fun nanoTime(): Long = nowNanos.get()
        }
        val bm = BalletMaster(store, ccm, timeSource = timeSource)

        val w1Entered = CountDownLatch(1)
        val w1Release = CountDownLatch(1)
        val w2Entered = CountDownLatch(1)
        val w2Release = CountDownLatch(1)

        val w1 = Thread {
            try {
                ccm.store("payFlow", "pay-race-1", isReplay = false, attempt = 0)
                bm.start().step(Steps.CAPTURE_PAYMENT).lease(LeasePolicy.MIN_LEASE).map { _, _ ->
                    w1Entered.countDown()
                    assertTrue(w1Release.await(5, TimeUnit.SECONDS))
                    "w1"
                }.checkPoint().execute()
            } finally {
                ccm.clear()
            }
        }
        w1.start()
        assertTrue(w1Entered.await(5, TimeUnit.SECONDS))
        nowMillis.addAndGet(LeasePolicy.MIN_LEASE + 1L)
        nowNanos.addAndGet((LeasePolicy.MIN_LEASE + 1L) * 1_000_000L)

        val w2 = Thread {
            try {
                ccm.store("payFlow", "pay-race-1", isReplay = false, attempt = 0)
                bm.start().step(Steps.CAPTURE_PAYMENT).lease(5_000L).map { _, _ ->
                    w2Entered.countDown()
                    assertTrue(w2Release.await(5, TimeUnit.SECONDS))
                    "w2"
                }.checkPoint().execute()
            } finally {
                ccm.clear()
            }
        }
        w2.start()
        assertTrue(w2Entered.await(5, TimeUnit.SECONDS))

        w1Release.countDown()
        w1.join(5000)

        val probeNanos = AtomicLong(nowNanos.get())
        val w3Bm = BalletMaster(
            store,
            ccm,
            timeSource = object : TimeSource {
                override fun currentTimeMillis(): Long = nowMillis.get()
                override fun nanoTime(): Long = probeNanos.getAndAdd(500_000_000L)
            }
        )
        try {
            ccm.store("payFlow", "pay-race-1", isReplay = false, attempt = 0)
            val blocked = w3Bm.start().step(Steps.CAPTURE_PAYMENT).lease(LeasePolicy.MIN_LEASE).map { _, _ -> "w3" }.execute()
            assertTrue(blocked.isState)
        } finally {
            ccm.clear()
            w2Release.countDown()
            w2.join(5000)
        }

        appender.stop()
        val lines = logOutput.toString(StandardCharsets.UTF_8).lines().map { it.trim() }.filter { it.isNotBlank() }
        serveLines(lines)

        val now = Instant.now()
        val report = createInvestigator().investigate(
            OperationQuery(
                app = "payments",
                environment = "prod",
                operationId = "pay-race-1",
                start = now.minusSeconds(60),
                end = now
            )
        )

        assertEquals(InvestigationStatus.MIXED_ANOMALIES, report.summaryStatus)
        val leaseFinding = report.findings.first { it.type == FindingType.LEASE_EXPIRY_RACE }
        assertEquals(FindingKind.CORRELATED_HYPOTHESIS, leaseFinding.kind)
        assertEquals(Confidence.MEDIUM, leaseFinding.confidence)
        assertTrue(leaseFinding.correlationComplete)
        assertEquals("CAPTURE_PAYMENT", leaseFinding.step)
        assertEquals(0, leaseFinding.attempt)
        assertEquals("", leaseFinding.suffix)
        assertTrue(report.findings.any { it.type == FindingType.CHECKPOINT_STALE })
        assertTrue(report.findings.any { it.type == FindingType.LOCK_CONTENTION_BLOCKED })
    }

    @Test
    fun endToEndDiagnosesStaleCheckpointWithoutCompetitorFromRealCoreLogs() {
        val store = InMemoryStore()
        val ccm = CallContextManager()
        val nowMillis = AtomicLong(10_000L)
        val nowNanos = AtomicLong(5_000_000_000L)
        val timeSource = object : TimeSource {
            override fun currentTimeMillis(): Long = nowMillis.get()
            override fun nanoTime(): Long = nowNanos.get()
        }
        val bm = BalletMaster(store, ccm, timeSource = timeSource)

        ccm.store("payFlow", "pay-stale-1", isReplay = false, attempt = 0)
        try {
            val res = bm.start()
                .step(Steps.RESERVE_FUNDS)
                .lease(LeasePolicy.MIN_LEASE)
                .map { _, _ ->
                    nowMillis.addAndGet(LeasePolicy.MIN_LEASE + 80L)
                    nowNanos.addAndGet((LeasePolicy.MIN_LEASE + 80L) * 1_000_000L)
                    "late-result"
                }
                .checkPoint()
                .execute()
            assertTrue(res.isState)
        } finally {
            ccm.clear()
        }

        appender.stop()
        val lines = logOutput.toString(StandardCharsets.UTF_8).lines().map { it.trim() }.filter { it.isNotBlank() }
        serveLines(lines)

        val now = Instant.now()
        val report = createInvestigator().investigate(
            OperationQuery(
                app = "payments",
                environment = "prod",
                operationId = "pay-stale-1",
                start = now.minusSeconds(60),
                end = now
            )
        )

        assertEquals(InvestigationStatus.LEASE_DEADLINE_EXCEEDED, report.summaryStatus)
        val staleFinding = report.findings.single()
        assertEquals(FindingType.CHECKPOINT_STALE, staleFinding.type)
        assertEquals(FindingKind.CORRELATED_HYPOTHESIS, staleFinding.kind)
        assertEquals(Confidence.HIGH, staleFinding.confidence)
        assertEquals("RESERVE_FUNDS", staleFinding.step)
        assertTrue(
            staleFinding.evidence.any {
                it.event == "step.checkpoint_stale" &&
                    it.attributes["leaseUntil"].toString() == "11000" &&
                    it.attributes["deadlineNanos"].toString() == "6000000000" &&
                    it.attributes["checkedAtNanos"].toString() == "6080000000"
            }
        )
        assertTrue(staleFinding.evidence.any { it.event == "chain.stopped" && it.attributes["status"] == "STALE" })
    }

    @Test
    fun endToEndDiagnosesPostGateLeaseOverrunFromRealCoreLogs() {
        val delegate = InMemoryStore()
        val nowMillis = AtomicLong(10_000L)
        val nowNanos = AtomicLong(5_000_000_000L)
        val timeSource = object : TimeSource {
            override fun currentTimeMillis(): Long = nowMillis.get()
            override fun nanoTime(): Long = nowNanos.get()
        }
        val slowOutputStore = object : Store by delegate {
            override fun setFields(key: String, fields: Map<String, String>): Result<Boolean> {
                if (key.endsWith(":output")) {
                    nowMillis.addAndGet(55L)
                    nowNanos.addAndGet(55_000_000L)
                }
                return delegate.setFields(key, fields)
            }
        }
        val ccm = CallContextManager()
        val bm = BalletMaster(slowOutputStore, ccm, timeSource = timeSource)

        ccm.store("payFlow", "pay-overrun-1", isReplay = false, attempt = 0)
        try {
            val res = bm.start()
                .step(Steps.CAPTURE_PAYMENT)
                .lease(LeasePolicy.MIN_LEASE)
                .map { _, _ ->
                    nowMillis.addAndGet(LeasePolicy.MIN_LEASE - 10L)
                    nowNanos.addAndGet((LeasePolicy.MIN_LEASE - 10L) * 1_000_000L)
                    "captured"
                }
                .checkPoint()
                .execute()
            assertTrue(res.isSuccess)
        } finally {
            ccm.clear()
        }

        appender.stop()
        val lines = logOutput.toString(StandardCharsets.UTF_8).lines().map { it.trim() }.filter { it.isNotBlank() }
        serveLines(lines)

        val now = Instant.now()
        val report = createInvestigator().investigate(
            OperationQuery(
                app = "payments",
                environment = "prod",
                operationId = "pay-overrun-1",
                start = now.minusSeconds(60),
                end = now
            )
        )

        assertEquals(InvestigationStatus.LEASE_DEADLINE_EXCEEDED, report.summaryStatus)
        val overrunFinding = report.findings.single()
        assertEquals(FindingType.LEASE_OVERRUN, overrunFinding.type)
        assertEquals(FindingKind.OBSERVED_SIGNAL, overrunFinding.kind)
        assertEquals(Confidence.HIGH, overrunFinding.confidence)
        assertEquals("CAPTURE_PAYMENT", overrunFinding.step)
        assertEquals("11000", overrunFinding.evidence.single().attributes["leaseUntil"].toString())
        assertEquals("6000000000", overrunFinding.evidence.single().attributes["deadlineNanos"].toString())
        assertEquals("6045000000", overrunFinding.evidence.single().attributes["checkedAtNanos"].toString())
    }
}
