package de.mimuc.senseeverything.contentextraction

import de.mimuc.senseeverything.api.model.ContentExtractionConfig
import de.mimuc.senseeverything.api.model.ContentExtractionModel
import de.mimuc.senseeverything.api.model.ContentExtractionPackage
import de.mimuc.senseeverything.db.models.LogData
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset
import java.util.Base64
import java.util.zip.GZIPOutputStream

class ExtractionRunnerTest {
    @TempDir
    lateinit var dir: File

    private val fixture = JSONObject(javaClass.getResource("/contentextraction/synthetic_feed.json")!!.readText())
    private val feedApp = fixture.getString("app_package")
    private val expectedCall = planCall(toTree(rawNodesFromJson(fixture.getJSONArray("nodes"))), feedApp, hintText = null)!!

    private val config = ContentExtractionConfig(
        model = ContentExtractionModel("ab".repeat(32), 1),
        packages = listOf(ContentExtractionPackage(feedApp, hint = null))
    )

    private class FakeStore(rows: List<StoredRow>) : ExtractionStore {
        val unhandled = rows.toMutableList()
        val saved = linkedMapOf<Int, List<LogData>>()
        var flaggedAll = 0

        override fun nextUnhandledRow() = unhandled.firstOrNull()
        override fun nextUnhandledRows(limit: Int) = unhandled.take(limit)
        override fun saveHandled(rowId: Int, readings: List<LogData>) {
            unhandled.removeIf { it.id == rowId }
            saved[rowId] = readings
        }
        override fun flagAllUnhandled(): Int = unhandled.size.also { flaggedAll += it; unhandled.clear() }
        override fun countUnhandled(): Int = unhandled.size
    }

    private class FakeEngine(
        override val prefixCacheError: String? = null,
        val answer: (Int) -> EngineCall
    ) : ExtractionEngine {
        override val backend = "cpu"
        val prompts = mutableListOf<String>()
        val prefixCalls = mutableListOf<Pair<String, String>>()
        var closed = false
        var cancelled = false
        override fun generate(prompt: String): EngineCall = answer(prompts.size).also { prompts += prompt }
        override fun generate(prefix: String, userMessage: String): EngineCall {
            prefixCalls += prefix to userMessage
            return generate("$prefix\n$userMessage")
        }
        override fun cancel() { cancelled = true }
        override fun close() { closed = true }
    }

    private val post = """{"items": [{"content_type": "post", "username": "anna.k", "display_name": "anna.k", "caption": "anna.k Schöner Tag… mehr"}, {"content_type": "other", "username": null}]}"""
    private fun ok(raw: String = post) = EngineCall(raw, null, wallMs = 5, prefillTokens = 900, decodeTokens = 40)

    /** A UITree row as UITreeSensor stores it: gzip + Base64 of the batch JSON. */
    private fun row(id: Int, vararg snapshots: Pair<String, String>): StoredRow {
        val batch = JSONObject().put("timestamp", 1).put("count", snapshots.size).put("snapshots", JSONArray(
            snapshots.map { (snapshotId, app) ->
                JSONObject().put("snapshotId", snapshotId).put("timestamp", 1_000).put("appPackage", app)
                    .put("framework", "VIEW").put("skeleton", JSONObject().put("signature", "s").put("nodes", fixture.getJSONArray("nodes")))
            }
        ))
        val gz = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(batch.toString().toByteArray()) } }
        return StoredRow(id, Base64.getEncoder().encodeToString(gz.toByteArray()))
    }

    private lateinit var state: RunState
    private var engineOpened = 0

    @BeforeEach
    fun setUp() {
        state = RunState(File(dir, "run-state.json"))
        engineOpened = 0
    }

    private fun runner(store: ExtractionStore, opening: () -> EngineOpening) =
        ExtractionRunner(config, store, state, { engineOpened++; opening() }, runId = "run-1", now = { 42 })

    private fun readingsOf(store: FakeStore, rowId: Int) =
        store.saved.getValue(rowId).map { Json.decodeFromString<ContentExtractionReading>(it.data!!) }

    @Test
    fun extractsWholeScreenXmlAppliesCleanupAndFlagsTheRow() {
        val store = FakeStore(listOf(row(1, "feed-1" to feedApp, "other-1" to "com.other")))
        val engine = FakeEngine { ok() }

        val summary = runner(store) { EngineOpening.Opened(engine, initMs = 7, gpuError = "gpu: no OpenCL") }.run { true }

        assertEquals(OUTCOME_DONE, summary.outcome)
        assertEquals(listOf(expectedCall.prompt), engine.prompts)
        val reading = readingsOf(store, 1).single()
        assertEquals("feed-1", reading.snapshotId)
        assertEquals("extracted", reading.outcome)
        assertEquals(RULES_VERSION, reading.rulesVersion)
        assertEquals(SEGMENTATION_MODE_XML, reading.segmentationMode)
        assertEquals("run-1", reading.runId)
        assertEquals(listOf(expectedCall.prompt), reading.calls.map { it.prompt })
        assertEquals(900, reading.calls.first().prefillTokens)
        // postprocessed + cleaned: filler "other" dropped; duplicate display_name nulled; caption cleaned
        assertEquals(1, reading.items.size)
        assertEquals(1, reading.droppedItems)
        val extracted = reading.items.single()
        assertEquals(JsonPrimitive("anna.k"), extracted["username"])
        assertEquals(JsonNull, extracted["display_name"])
        assertEquals(JsonPrimitive("Schöner Tag"), extracted["caption"])
        assertEquals(JsonPrimitive(true), extracted["caption_truncated"])
        assertEquals(JsonPrimitive(0), extracted["_segment"])
        assertEquals(42, store.saved.getValue(1).single().timestamp)
        assertEquals(SENSOR_CONTENT_EXTRACTION, store.saved.getValue(1).single().sensorName)
        assertEquals(2, summary.snapshotsSeen)
        assertEquals(1, summary.snapshotsOfConfiguredApps)
        assertEquals("gpu: no OpenCL", summary.gpuError)
        assertTrue(engine.closed)
        assertNull(state.read())
    }

    @Test
    fun recordsEngineErrorsAndUnusableAnswersAndStillHandlesTheRow() {
        val store = FakeStore(listOf(row(1, "feed-1" to feedApp, "feed-2" to feedApp, "feed-3" to feedApp)))
        val engine = FakeEngine { i ->
            when (i) {
                0 -> EngineCall(null, "LiteRtLmJniException: boom", wallMs = 1)
                1 -> ok("{\"items\": [") // cut off
                else -> ok()
            }
        }

        val summary = runner(store) { EngineOpening.Opened(engine, 1, null) }.run { true }

        val readings = readingsOf(store, 1)
        assertEquals("LiteRtLmJniException: boom", readings[0].calls.single().error)
        assertTrue(readings[1].calls.single().error!!.startsWith("unparseable answer"))
        assertEquals("{\"items\": [", readings[1].calls.single().rawOutput)
        assertNull(readings[2].calls.single().error)
        assertEquals(2, summary.callErrors)
        assertEquals(1, summary.rowsHandled)
    }

    @Test
    fun anEngineThatCannotStartLetsAllRowsUploadWithoutResults() {
        val store = FakeStore(listOf(row(1, "feed-1" to feedApp), row(2, "feed-2" to feedApp)))

        val summary = runner(store) { EngineOpening.Failed(listOf("gpu: x", "cpu: y")) }.run { true }

        assertEquals(OUTCOME_ENGINE_FAILED, summary.outcome)
        assertEquals(2, summary.rowsFlaggedWithoutExtraction)
        assertEquals(listOf("gpu: x", "cpu: y"), summary.engineErrors)
        assertTrue(store.saved.isEmpty())
        assertNull(state.read())
    }

    @Test
    fun anEngineStartThatKilledTheProcessTwiceIsNotTriedAgain() {
        state.write(RunState.Marker(ExtractionRunner.PHASE_ENGINE, attempts = 2))
        val store = FakeStore(listOf(row(1, "feed-1" to feedApp)))

        val summary = runner(store) { error("must not be opened") }.run { true }

        assertEquals(0, engineOpened)
        assertEquals(OUTCOME_ENGINE_FAILED, summary.outcome)
        assertEquals(1, summary.rowsFlaggedWithoutExtraction)
    }

    @Test
    fun aRowThatKilledTheProcessOnceIsTriedAgain() {
        state.write(RunState.Marker(ExtractionRunner.PHASE_ROW, rowId = 1, attempts = 1))
        val store = FakeStore(listOf(row(1, "feed-1" to feedApp)))
        val engine = FakeEngine { ok() }

        runner(store) { EngineOpening.Opened(engine, 1, null) }.run { true }

        assertEquals("extracted", readingsOf(store, 1).single().outcome)
    }

    @Test
    fun aRowThatKilledTheProcessTwiceIsSkippedAsCrashed() {
        state.write(RunState.Marker(ExtractionRunner.PHASE_ROW, rowId = 1, attempts = 2))
        val store = FakeStore(listOf(row(1, "feed-1" to feedApp, "other-1" to "com.other"), row(2, "feed-2" to feedApp)))
        val engine = FakeEngine { ok() }

        val summary = runner(store) { EngineOpening.Opened(engine, 1, null) }.run { true }

        assertEquals(listOf("crashed"), readingsOf(store, 1).map { it.outcome })
        assertEquals(listOf("extracted"), readingsOf(store, 2).map { it.outcome })
        assertEquals(listOf(expectedCall.prompt), engine.prompts)
        assertEquals(1, summary.rowsCrashed)
    }

    @Test
    fun aStoppedRunLeavesTheRowForTheNextOne() {
        val store = FakeStore(listOf(row(1, "feed-1" to feedApp, "feed-2" to feedApp)))
        var stop = false
        val engine = FakeEngine { ok().also { stop = true } }

        val summary = runner(store) { EngineOpening.Opened(engine, 1, null) }.run { !stop }

        assertEquals(OUTCOME_STOPPED, summary.outcome)
        assertEquals(1, engine.prompts.size)
        assertTrue(store.saved.isEmpty())
        assertEquals(1, store.unhandled.size)
        assertNull(state.read())
        assertTrue(engine.closed)
    }

    @Test
    fun withoutAModelAllRowsUploadWithoutResults() {
        val store = FakeStore(listOf(row(1, "feed-1" to feedApp), row(2, "feed-2" to feedApp)))

        val summary = runner(store) { error("must not be opened") }.flagWithoutModel("the model download failed 3 times")

        assertEquals(OUTCOME_MODEL_UNAVAILABLE, summary.outcome)
        assertEquals(2, summary.rowsFlaggedWithoutExtraction)
        assertEquals(listOf("the model download failed 3 times"), summary.engineErrors)
        assertTrue(leavesNoBacklog(summary.outcome))
        assertEquals(OUTCOME_NOTHING_TO_DO, runner(FakeStore(emptyList())) { error("") }.flagWithoutModel("x").outcome)
    }

    @Test
    fun onlyAStoppedRunLeavesABacklog() {
        assertFalse(leavesNoBacklog(OUTCOME_STOPPED))
        listOf(OUTCOME_DONE, OUTCOME_NOTHING_TO_DO, OUTCOME_ENGINE_FAILED, OUTCOME_MODEL_UNAVAILABLE)
            .forEach { assertTrue(leavesNoBacklog(it), it) }
    }

    @Test
    fun scheduledRunsOnlyAtNight() {
        assertTrue(ExtractionWindow.contains(LocalTime.MIDNIGHT))
        assertTrue(ExtractionWindow.contains(LocalTime.of(5, 59)))
        assertFalse(ExtractionWindow.contains(LocalTime.of(6, 0)))
        assertFalse(ExtractionWindow.contains(LocalTime.of(14, 0)))
        assertFalse(ExtractionWindow.contains(LocalTime.of(23, 59)))
    }

    @Test
    fun nothingToDoDoesNotStartTheEngine() {
        val summary = runner(FakeStore(emptyList())) { error("must not be opened") }.run { true }

        assertEquals(OUTCOME_NOTHING_TO_DO, summary.outcome)
        assertEquals(0, engineOpened)
        assertFalse(File(dir, "run-state.json").exists())
    }

    @Test
    fun deduplicatesIdenticalScreensAcrossRowsAndReportsRowProgress() {
        val store = FakeStore(listOf(row(1, "feed-1" to feedApp), row(2, "feed-2" to feedApp)))
        val engine = FakeEngine { ok().let { EngineCall(it.rawOutput, null, 5, 100, 40, prefixCached = true) } }
        val progress = mutableListOf<RowProgress>()
        val callProgress = mutableListOf<CallProgress>()

        val summary = ExtractionRunner(
            config, store, state, { EngineOpening.Opened(engine, 1, null) }, runId = "run-1",
            now = { 42 }, onCallFinished = { callProgress += it }, onRowHandled = { progress += it }
        ).run { true }

        assertEquals(OUTCOME_DONE, summary.outcome)
        assertEquals(1, summary.calls)
        assertEquals(1, summary.callsDeduplicated)
        assertEquals(1, summary.callsPrefixCached)
        assertEquals(1, engine.prompts.size)
        assertEquals(listOf(expectedCall.prompt), engine.prefixCalls.map { (p, u) -> "$p\n$u" })

        val r1 = readingsOf(store, 1).single()
        val r2 = readingsOf(store, 2).single()
        assertEquals(r1.items, r2.items)
        assertEquals(r1.droppedItems, r2.droppedItems)
        assertEquals(listOf(true), r1.calls.map { it.prefixCached })
        assertEquals(listOf("feed-1"), r2.calls.map { it.deduplicatedFromSnapshotId })
        assertEquals(listOf(0), r2.calls.map { it.deduplicatedFromSegment })
        assertTrue(r2.calls.all { it.prompt.isEmpty() && it.wallMs == 0L && it.prefixCached == null })

        assertEquals(2, progress.size)
        assertEquals(1, progress[0].calls)
        assertEquals(0, progress[0].callsDeduplicated)
        assertEquals(0, progress[1].calls)
        assertEquals(1, progress[1].callsDeduplicated)

        assertEquals(2, callProgress.size)
        assertEquals(listOf(false, true), callProgress.map { it.deduplicated })
        assertEquals(listOf(1, 2), callProgress.map { it.rowId })
        assertTrue(callProgress.all { it.segmentCount == 1 && it.itemCount == 2 && it.error == null })
    }

    @Test
    fun failedCallsAreNotCachedForLaterIdenticalScreens() {
        val store = FakeStore(listOf(row(1, "feed-1" to feedApp), row(2, "feed-2" to feedApp)))
        val engine = FakeEngine { i ->
            if (i == 0) EngineCall(null, "LiteRtLmJniException: transient", wallMs = 1) else ok()
        }

        val summary = runner(store) { EngineOpening.Opened(engine, 1, null) }.run { true }

        assertEquals(2, summary.calls)
        assertEquals(0, summary.callsDeduplicated)
        assertEquals(1, summary.callErrors)
        assertEquals(1, readingsOf(store, 2).single().items.size)
    }

    @Test
    fun runawayLoopDetectorTriggersOnlyOnExcessiveConsecutiveWhitespace() {
        val detector = RunawayLoopDetector(maxConsecutiveWhitespace = 20)
        assertFalse(detector.feed("{\n    \"items\": [\n        {\"username\": \"a\"}\n    ]\n}"))
        assertFalse(detector.feed("\n    ".repeat(3)))
        assertFalse(detector.feed("x"))
        assertFalse(detector.feed("\n    ".repeat(3)))
        assertTrue(detector.feed("\n    "))
    }

    @Test
    fun strictResponseSchemaDisallowsAdditionalPropertiesOnRootAndItem() {
        val root = JSONObject(STRICT_RESPONSE_SCHEMA_JSON)
        assertFalse(root.getBoolean("additionalProperties"))
        val item = root.getJSONObject("properties").getJSONObject("items").getJSONObject("items")
        assertFalse(item.getBoolean("additionalProperties"))
        val metadata = item.getJSONObject("properties").getJSONObject("additional_metadata")
        assertEquals("object", metadata.getString("type"))
        assertFalse(metadata.has("additionalProperties"))
    }

    @Test
    fun dailyPlanPersistsAcrossRestartsFlagsNonLlmImmediatelyAndDefersTodayOnScheduledRuns() {
        val utc = ZoneOffset.UTC
        val yesterday = LocalDate.of(2026, 11, 29)
        val today = LocalDate.of(2026, 11, 30)
        val yStart = yesterday.atStartOfDay(utc).toInstant().toEpochMilli()
        val tStart = today.atStartOfDay(utc).toInstant().toEpochMilli()

        fun timedRow(id: Int, ts: Long, vararg snaps: Pair<String, String>): StoredRow {
            val batch = JSONObject().put("timestamp", ts).put("count", snaps.size).put("snapshots", JSONArray(
                snaps.mapIndexed { idx, (sid, app) ->
                    JSONObject().put("snapshotId", sid).put("timestamp", ts + idx * 500L).put("appPackage", app)
                        .put("framework", "VIEW").put("skeleton", JSONObject().put("signature", "s").put("nodes", fixture.getJSONArray("nodes")))
                }
            ))
            val gz = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(batch.toString().toByteArray()) } }
            return StoredRow(id, Base64.getEncoder().encodeToString(gz.toByteArray()), timestamp = ts)
        }

        val nonLlmStore = FakeStore(listOf(timedRow(1, yStart + 10_000L, "other-1" to "com.other")))
        val planFile = File(dir, "daily-plan.json")
        val planStore = DailyPlanStore(planFile)
        val sNonLlm = ExtractionRunner(
            config = config,
            store = nonLlmStore,
            state = state,
            openEngine = { engineOpened++; error("engine must not be opened for non-LLM rows") },
            runId = "non-llm",
            now = { tStart + 3_600_000L },
            zoneId = utc,
            allowToday = false,
            dailyPlanStore = planStore
        ).run { true }
        assertEquals(OUTCOME_DONE, sNonLlm.outcome)
        assertEquals(0, engineOpened)
        assertEquals(1, sNonLlm.rowsHandled)
        assertTrue(nonLlmStore.unhandled.isEmpty())
        assertFalse(planFile.exists())

        val quotaCfg = ContentExtractionConfig(
            model = ContentExtractionModel("ab".repeat(32), 1),
            packages = listOf(ContentExtractionPackage(feedApp, hint = null)),
            sampleRate = 0.5,
            minSnapshotsPerAppPerDay = 2,
            maxSnapshotsPerAppPerDay = 3
        )
        val rows = (1..6).map { i ->
            timedRow(i, yStart + i * 600_000L, "y-$i" to feedApp)
        } + listOf(
            timedRow(7, yStart + 4_000_000L, "other-y" to "com.other"),
            timedRow(8, tStart + 60_000L, "today-1" to feedApp)
        )
        val store = FakeStore(rows)

        val processedOrder = mutableListOf<Int>()
        val plannedDays = mutableListOf<DailySamplingPlan>()
        val run1 = ExtractionRunner(
            config = quotaCfg,
            store = store,
            state = state,
            openEngine = { EngineOpening.Opened(FakeEngine { ok() }, 1, null) },
            runId = "run-1",
            now = { tStart + 3_600_000L },
            zoneId = utc,
            allowToday = false,
            dailyPlanStore = planStore,
            onDayPlanned = { plannedDays += it },
            onRowHandled = { processedOrder += it.rowId }
        ).run { processedOrder.isEmpty() }

        assertEquals(OUTCOME_STOPPED, run1.outcome)
        assertEquals(1, plannedDays.size)
        val firstPlan = plannedDays.single()
        assertEquals(3, firstPlan.sessions.size)
        assertEquals(4, firstPlan.skippedRowIds.size)
        assertEquals(3, run1.snapshotsSkippedByQuota)
        assertTrue(planFile.exists())
        assertEquals(3, store.unhandled.size)
        assertTrue(store.unhandled.any { it.id == 8 })

        val run2 = ExtractionRunner(
            config = quotaCfg,
            store = store,
            state = state,
            openEngine = { EngineOpening.Opened(FakeEngine { ok() }, 1, null) },
            runId = "run-2",
            now = { tStart + 4_500_000L },
            zoneId = utc,
            allowToday = false,
            dailyPlanStore = planStore,
            onDayPlanned = { plannedDays += it },
            onRowHandled = { processedOrder += it.rowId }
        ).run { true }

        assertEquals(OUTCOME_DONE, run2.outcome)
        assertEquals(1, plannedDays.size)
        assertEquals(firstPlan.sessions.flatMap { it.rowIds }, processedOrder)
        assertFalse(planFile.exists())
        assertEquals(listOf(8), store.unhandled.map { it.id })

        val run3 = ExtractionRunner(
            config = quotaCfg,
            store = store,
            state = state,
            openEngine = { EngineOpening.Opened(FakeEngine { ok() }, 1, null) },
            runId = "run-3",
            now = { tStart + 5_000_000L },
            zoneId = utc,
            allowToday = true,
            dailyPlanStore = planStore
        ).run { true }
        assertEquals(OUTCOME_DONE, run3.outcome)
        assertTrue(store.unhandled.isEmpty())
        assertEquals(1, readingsOf(store, 8).size)
    }
}
