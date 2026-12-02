package de.mimuc.senseeverything.contentextraction

import de.mimuc.senseeverything.api.model.ContentExtractionConfig
import de.mimuc.senseeverything.db.models.LogData
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId

/** A held-back UI tree row. */
class StoredRow(val id: Int, val data: String, val timestamp: Long = 0L)

/** What the runner needs from the database; Room in the app, a fake in tests. */
interface ExtractionStore {
    /** oldest UITree row without [FLAG_EXTRACTION_HANDLED], or null */
    fun nextUnhandledRow(): StoredRow?

    /** Up to [limit] oldest unhandled UITree rows in chronological order. */
    fun nextUnhandledRows(limit: Int): List<StoredRow> = listOfNotNull(nextUnhandledRow())

    /** All unhandled UITree rows with `timestamp in [startMs, endMs)` in chronological order. */
    fun unhandledRowsInRange(startMs: Long, endMs: Long): List<StoredRow> =
        nextUnhandledRows(Int.MAX_VALUE).filter { it.timestamp in startMs until endMs }

    /** Unhandled UITree rows matching [rowIds] in chronological order. */
    fun unhandledRowsByIds(rowIds: List<Int>): List<StoredRow> {
        val wanted = rowIds.toSet()
        return nextUnhandledRows(Int.MAX_VALUE).filter { it.id in wanted }
    }

    /** Adds the readings and flags the row, in one transaction. */
    fun saveHandled(rowId: Int, readings: List<LogData>)

    /** Flags rows with [FLAG_EXTRACTION_HANDLED] without emitting readings (non-LLM / over-quota). */
    fun flagRows(rowIds: List<Int>) {
        rowIds.forEach { saveHandled(it, emptyList()) }
    }

    /** Flags every unhandled UITree row; returns how many. */
    fun flagAllUnhandled(): Int

    /** Remaining unhandled UITree rows for progress logging, or -1 if unavailable. */
    fun countUnhandled(): Int = -1
}

/**
 * Persisted daily session-sampling plan on disk. Keeps the selected sessions and their shuffled
 * execution order identical across WorkManager ~10-minute stops, restarts, and OOM/native crashes.
 */
class DailyPlanStore(private val file: File) {
    fun read(): DailySamplingPlan? = runCatching { Json.decodeFromString<DailySamplingPlan>(file.readText()) }.getOrNull()

    fun write(plan: DailySamplingPlan) {
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.writeText(Json.encodeToString(plan))
        tmp.renameTo(file)
    }

    fun clear() {
        file.delete()
    }
}

/**
 * What a run is doing, on disk. A native crash or OOM kill skips every `finally`, so a marker left
 * behind means the process died in that phase; the next run counts it as an attempt.
 */
class RunState(private val file: File) {
    @Serializable
    data class Marker(val phase: String, val rowId: Int? = null, val attempts: Int)

    fun read(): Marker? = runCatching { Json.decodeFromString<Marker>(file.readText()) }.getOrNull()

    fun write(marker: Marker) {
        val tmp = File(file.path + ".tmp")
        tmp.writeText(Json.encodeToString(marker))
        tmp.renameTo(file)
    }

    fun clear() {
        file.delete()
    }
}

class RunSummary {
    var outcome = OUTCOME_NOTHING_TO_DO
    var backend: String? = null
    var gpuError: String? = null
    var engineInitMs: Long? = null
    val engineErrors = mutableListOf<String>()
    var rowsHandled = 0
    var rowsFlaggedWithoutExtraction = 0
    var rowsCrashed = 0
    var rowsUndecodable = 0
    var snapshotsSeen = 0
    var snapshotsOfConfiguredApps = 0
    var snapshotsExtracted = 0
    var snapshotsSkippedByQuota = 0
    var calls = 0
    var callErrors = 0
    var callsDeduplicated = 0
    var callsContained = 0
    var callsPrefixCached = 0
    var prefixCacheError: String? = null
}

/** Progress emitted after each snapshot call (engine or deduplicated), for live logcat monitoring. */
data class CallProgress(
    val rowId: Int,
    val snapshotId: String,
    val appPackage: String,
    val segmentIndex: Int,
    val segmentCount: Int,
    val deduplicated: Boolean,
    val prefixCached: Boolean,
    val wallMs: Long,
    val prefillTokens: Int?,
    val decodeTokens: Int?,
    val itemCount: Int,
    val error: String?,
    val rawOutputPreview: String? = null,
    val containedInSnapshotId: String? = null,
    val containedInSegment: Int? = null
)

/** Progress emitted after each handled row (for live logcat monitoring). */
data class RowProgress(
    val rowId: Int,
    val rowsHandled: Int,
    val remainingRows: Int,
    val snapshotsSeen: Int,
    val snapshotsExtracted: Int,
    val calls: Int,
    val callsDeduplicated: Int,
    val callsContained: Int = 0,
    val callErrors: Int,
    val wallMs: Long
)

const val OUTCOME_NOTHING_TO_DO = "nothing_to_do"
const val OUTCOME_DONE = "done"
const val OUTCOME_STOPPED = "stopped"
const val OUTCOME_ENGINE_FAILED = "engine_failed"
const val OUTCOME_MODEL_UNAVAILABLE = "model_unavailable"

/** After these outcomes no unhandled row is left (until new UI trees arrive). */
fun leavesNoBacklog(outcome: String) = outcome != OUTCOME_STOPPED

/**
 * When scheduled runs may extract: at night (local time), so phones in use are never slowed down;
 * Android's idle and charging constraints come on top. Manual runs ignore it.
 */
object ExtractionWindow {
    val START: LocalTime = LocalTime.MIDNIGHT
    val END: LocalTime = LocalTime.of(6, 0)

    fun contains(time: LocalTime): Boolean = !time.isBefore(START) && time.isBefore(END)
}

/**
 * Extracts held-back UI tree rows, oldest day first, until none is left or [run]'s shouldContinue
 * turns false. Each sampled snapshot makes 0 calls (empty screen) or 1 whole-screen pruned-XML
 * call, with lossless exact whole-screen deduplication across the run. Each row is flagged with its
 * readings atomically as soon as all its snapshots are resolved, so a stopped run never loses
 * completed rows. See docs/content-extraction.md.
 */
class ExtractionRunner(
    private val config: ContentExtractionConfig,
    private val store: ExtractionStore,
    private val state: RunState,
    private val openEngine: () -> EngineOpening,
    private val runId: String,
    private val now: () -> Long = System::currentTimeMillis,
    private val zoneId: ZoneId = ZoneId.systemDefault(),
    private val allowToday: Boolean = true,
    private val dailyPlanStore: DailyPlanStore? = null,
    private val onEngineOpened: (backend: String, initMs: Long, gpuError: String?) -> Unit = { _, _, _ -> },
    private val onDayPlanned: (DailySamplingPlan) -> Unit = {},
    private val onCallFinished: (CallProgress) -> Unit = {},
    private val onRowHandled: (RowProgress) -> Unit = {}
) {
    companion object {
        /** a phase (engine start or a row) the process died in this often is not tried again */
        const val MAX_ATTEMPTS = 2
        const val PHASE_ENGINE = "engine_start"
        const val PHASE_ROW = "row"
        private const val WATCH_INTERVAL_MS = 250L
        /** bounded LRU cap for lossless exact whole-screen deduplication across rows in one run */
        private const val MAX_DEDUPE_CACHE_ENTRIES = 2_000
        /** session bounds for daily session sampling */
        const val MAX_SESSION_ROWS = 16
        const val SESSION_GAP_MS = 120_000L
    }

    private class CachedScreen(
        val sourceSnapshotId: String,
        val cleanedItems: List<JsonObject>
    )

    private val hints = config.packages.associate { it.packageName to it.hint }

    private fun newScreenCache() = object : LinkedHashMap<String, CachedScreen>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedScreen>?): Boolean =
            size > MAX_DEDUPE_CACHE_ENTRIES
    }

    fun run(shouldContinue: () -> Boolean): RunSummary {
        val summary = RunSummary()
        val policy = DailySamplingPolicy(
            sampleRate = config.sampleRate,
            minSnapshotsPerAppPerDay = config.minSnapshotsPerAppPerDay,
            maxSnapshotsPerAppPerDay = config.maxSnapshotsPerAppPerDay
        )
        val configHash = dailySamplingConfigHash(hints.keys, policy)
        val today = Instant.ofEpochMilli(now()).atZone(zoneId).toLocalDate()
        val previous = state.read()
        var crashedRow = previous?.takeIf { it.phase == PHASE_ROW }

        var engine: ExtractionEngine? = null
        var watcher: Thread? = null
        var anyWorkDone = false

        fun ensureEngine(): ExtractionEngine? {
            engine?.let { return it }
            val engineAttempt = if (previous?.phase == PHASE_ENGINE) previous.attempts + 1 else 1
            if (engineAttempt > MAX_ATTEMPTS) {
                summary.engineErrors += "the process died while starting the engine $MAX_ATTEMPTS times"
                engineFailed(summary)
                return null
            }
            state.write(RunState.Marker(PHASE_ENGINE, attempts = engineAttempt))
            val opened = when (val opening = openEngine()) {
                is EngineOpening.Failed -> {
                    summary.engineErrors += opening.errors
                    engineFailed(summary)
                    return null
                }
                is EngineOpening.Opened -> {
                    summary.backend = opening.engine.backend
                    summary.gpuError = opening.gpuError
                    summary.engineInitMs = opening.initMs
                    onEngineOpened(opening.engine.backend, opening.initMs, opening.gpuError)
                    opening.engine
                }
            }
            engine = opened
            watcher = Thread {
                try {
                    while (shouldContinue()) Thread.sleep(WATCH_INTERVAL_MS)
                    opened.cancel()
                } catch (_: InterruptedException) {
                }
            }.apply { isDaemon = true; start() }
            return opened
        }

        val screenCache = newScreenCache()
        val params = Params()
        try {
            while (true) {
                if (!shouldContinue()) {
                    summary.outcome = OUTCOME_STOPPED
                    break
                }

                val decodedCache = HashMap<Int, List<BatchSnapshot>>()
                val persisted = dailyPlanStore?.read()?.takeIf { it.configHash == configHash }
                val activePlan: DailySamplingPlan = if (persisted != null && hasPendingRows(persisted)) {
                    persisted
                } else {
                    if (persisted != null) dailyPlanStore.clear()
                    val oldest = store.nextUnhandledRow()
                    if (oldest == null) {
                        summary.outcome = if (anyWorkDone) OUTCOME_DONE else OUTCOME_NOTHING_TO_DO
                        break
                    }
                    val day = Instant.ofEpochMilli(oldest.timestamp).atZone(zoneId).toLocalDate()
                    if (!allowToday && !day.isBefore(today)) {
                        summary.outcome = if (anyWorkDone) OUTCOME_DONE else OUTCOME_NOTHING_TO_DO
                        break
                    }
                    val dayStartMs = day.atStartOfDay(zoneId).toInstant().toEpochMilli()
                    val dayEndMs = day.plusDays(1).atStartOfDay(zoneId).toInstant().toEpochMilli()
                    val dayRows = store.unhandledRowsInRange(dayStartMs, dayEndMs)
                    if (dayRows.isEmpty()) {
                        summary.outcome = if (anyWorkDone) OUTCOME_DONE else OUTCOME_NOTHING_TO_DO
                        break
                    }

                    val decodableRowIds = mutableListOf<Int>()
                    val configuredRefs = mutableListOf<DailySnapshotRef>()
                    for (row in dayRows) {
                        val snaps = try {
                            decodeUiTreeBatch(row.data)
                        } catch (_: Exception) {
                            summary.rowsUndecodable++
                            store.saveHandled(row.id, emptyList())
                            anyWorkDone = true
                            continue
                        }
                        decodedCache[row.id] = snaps
                        decodableRowIds += row.id
                        for (snap in snaps) {
                            if (snap.appPackage in hints) {
                                configuredRefs += DailySnapshotRef(row.id, snap.snapshotId, snap.appPackage, snap.timestamp)
                            }
                        }
                    }

                    val plan = planDailySessions(
                        date = day.toString(),
                        allDayRowIds = decodableRowIds,
                        configuredSnapshots = configuredRefs,
                        configuredPackages = hints.keys,
                        policy = policy,
                        sessionGapMs = SESSION_GAP_MS,
                        maxSessionRows = MAX_SESSION_ROWS
                    )
                    onDayPlanned(plan)
                    if (plan.sessions.isNotEmpty()) {
                        dailyPlanStore?.write(plan)
                    }
                    if (plan.skippedRowIds.isNotEmpty()) {
                        for (rowId in plan.skippedRowIds) {
                            val snaps = decodedCache[rowId].orEmpty()
                            val configured = snaps.count { it.appPackage in hints }
                            summary.snapshotsSeen += snaps.size
                            summary.snapshotsOfConfiguredApps += configured
                            summary.snapshotsSkippedByQuota += configured
                            summary.rowsHandled++
                        }
                        store.flagRows(plan.skippedRowIds)
                        anyWorkDone = true
                    }
                    if (plan.sessions.isEmpty()) {
                        dailyPlanStore?.clear()
                        continue
                    }
                    plan
                }

                var stopped = false
                for (session in activePlan.sessions) {
                    if (!shouldContinue()) {
                        summary.outcome = OUTCOME_STOPPED
                        stopped = true
                        break
                    }
                    val remainingRows = store.unhandledRowsByIds(session.rowIds)
                    for (row in remainingRows) {
                        if (!shouldContinue()) {
                            summary.outcome = OUTCOME_STOPPED
                            stopped = true
                            break
                        }
                        val attempt = if (crashedRow?.rowId == row.id) crashedRow.attempts + 1 else 1
                        if (crashedRow?.rowId == row.id) crashedRow = null

                        val snaps = decodedCache[row.id] ?: try {
                            decodeUiTreeBatch(row.data)
                        } catch (_: Exception) {
                            summary.rowsUndecodable++
                            store.saveHandled(row.id, emptyList())
                            anyWorkDone = true
                            continue
                        }
                        val selected = snaps.filter { it.appPackage in hints }
                        val sampled = selected.filter { it.snapshotId in activePlan.selectedSnapshotIds }
                        val skippedInRow = selected.size - sampled.size

                        if (attempt > MAX_ATTEMPTS) {
                            summary.snapshotsSeen += snaps.size
                            summary.snapshotsOfConfiguredApps += selected.size
                            summary.snapshotsSkippedByQuota += skippedInRow
                            summary.rowsCrashed++
                            store.saveHandled(row.id, sampled.map { crashedReading(it) })
                            anyWorkDone = true
                            continue
                        }
                        if (sampled.isEmpty()) {
                            summary.snapshotsSeen += snaps.size
                            summary.snapshotsOfConfiguredApps += selected.size
                            summary.snapshotsSkippedByQuota += skippedInRow
                            store.saveHandled(row.id, emptyList())
                            summary.rowsHandled++
                            anyWorkDone = true
                            continue
                        }

                        val activeEngine = ensureEngine() ?: return summary
                        anyWorkDone = true
                        if (!processRow(row, attempt, snaps.size, selected.size, skippedInRow, sampled, params, activeEngine, summary, screenCache, shouldContinue)) {
                            summary.outcome = OUTCOME_STOPPED
                            stopped = true
                            break
                        }
                    }
                    if (stopped) break
                }
                if (stopped) break
                dailyPlanStore?.clear()
            }
        } finally {
            engine?.let {
                summary.prefixCacheError = it.prefixCacheError
                watcher?.interrupt()
                it.close()
                state.clear()
            }
        }
        return summary
    }

    private fun processRow(
        row: StoredRow,
        attempt: Int,
        snapshotsSeen: Int,
        snapshotsOfConfiguredApps: Int,
        snapshotsSkippedByQuota: Int,
        sampled: List<BatchSnapshot>,
        params: Params,
        engine: ExtractionEngine,
        summary: RunSummary,
        screenCache: MutableMap<String, CachedScreen>,
        shouldContinue: () -> Boolean
    ): Boolean {
        val rowStart = System.nanoTime()
        val callsBefore = summary.calls
        val dedupedBefore = summary.callsDeduplicated
        val errorsBefore = summary.callErrors
        summary.snapshotsSeen += snapshotsSeen
        summary.snapshotsOfConfiguredApps += snapshotsOfConfiguredApps
        summary.snapshotsSkippedByQuota += snapshotsSkippedByQuota

        val readings = mutableListOf<LogData>()
        for (snap in sampled) {
            if (!shouldContinue()) return false
            val snapStart = System.nanoTime()
            val planned = planCall(toTree(rawNodesFromJson(snap.nodes)), snap.appPackage, hints[snap.appPackage], params)
            val calls = mutableListOf<ExtractionCallRecord>()
            val items = mutableListOf<JsonObject>()

            if (planned != null) {
                val cached = screenCache[planned.dedupeKey]
                if (cached != null) {
                    summary.callsDeduplicated++
                    calls += ExtractionCallRecord(
                        segment = 0,
                        templateHash = planned.templateHash,
                        prompt = "",
                        rawOutput = null,
                        error = null,
                        wallMs = 0,
                        prefillTokens = null,
                        decodeTokens = null,
                        prefillTokensPerSecond = null,
                        decodeTokensPerSecond = null,
                        timeToFirstTokenSeconds = null,
                        deduplicatedFromSnapshotId = cached.sourceSnapshotId,
                        deduplicatedFromSegment = 0,
                        prefixCached = null
                    )
                    items += cached.cleanedItems
                    onCallFinished(
                        CallProgress(
                            rowId = row.id,
                            snapshotId = snap.snapshotId,
                            appPackage = snap.appPackage,
                            segmentIndex = 0,
                            segmentCount = 1,
                            deduplicated = true,
                            prefixCached = false,
                            wallMs = 0,
                            prefillTokens = null,
                            decodeTokens = null,
                            itemCount = cached.cleanedItems.size,
                            error = null
                        )
                    )
                } else {
                    state.write(RunState.Marker(PHASE_ROW, row.id, attempt))
                    val result = engine.generate(planned.prefix, planned.userMessage)
                    summary.calls++
                    if (result.prefixCached) summary.callsPrefixCached++
                    val (parsed, parseError) = parseItems(result.rawOutput)
                    val cleaned = parsed.map { cleanupItem(normalizeItem(JsonObject(it + ("_segment" to JsonPrimitive(0))))) }
                    val error = result.error ?: parseError
                    if (error != null) {
                        summary.callErrors++
                    } else {
                        screenCache[planned.dedupeKey] = CachedScreen(snap.snapshotId, cleaned)
                    }
                    calls += ExtractionCallRecord(
                        segment = 0,
                        templateHash = planned.templateHash,
                        prompt = planned.prompt,
                        rawOutput = result.rawOutput,
                        error = error,
                        wallMs = result.wallMs,
                        prefillTokens = result.prefillTokens,
                        decodeTokens = result.decodeTokens,
                        prefillTokensPerSecond = result.prefillTokensPerSecond,
                        decodeTokensPerSecond = result.decodeTokensPerSecond,
                        timeToFirstTokenSeconds = result.timeToFirstTokenSeconds,
                        prefixCached = result.prefixCached
                    )
                    items += cleaned
                    onCallFinished(
                        CallProgress(
                            rowId = row.id,
                            snapshotId = snap.snapshotId,
                            appPackage = snap.appPackage,
                            segmentIndex = 0,
                            segmentCount = 1,
                            deduplicated = false,
                            prefixCached = result.prefixCached,
                            wallMs = result.wallMs,
                            prefillTokens = result.prefillTokens,
                            decodeTokens = result.decodeTokens,
                            itemCount = cleaned.size,
                            error = error,
                            rawOutputPreview = if (error != null) {
                                result.rawOutput?.take(200)?.replace("\n", "\\n")?.replace("\r", "\\r")
                            } else {
                                null
                            }
                        )
                    )
                }
            }

            if (!shouldContinue()) return false
            val kept = postprocess(items)
            readings += reading(
                ContentExtractionReading(
                    runId = runId,
                    snapshotId = snap.snapshotId,
                    snapshotTimestamp = snap.timestamp,
                    appPackage = snap.appPackage,
                    outcome = "extracted",
                    modelSha256 = config.model.sha256,
                    runtime = LiteRtExtractionEngine.RUNTIME,
                    backend = engine.backend,
                    rulesVersion = RULES_VERSION,
                    segmentationMode = SEGMENTATION_MODE_XML,
                    calls = calls,
                    items = kept,
                    droppedItems = items.size - kept.size,
                    wallMs = (System.nanoTime() - snapStart) / 1_000_000
                )
            )
            summary.snapshotsExtracted++
        }
        if (!shouldContinue()) return false
        store.saveHandled(row.id, readings)
        summary.rowsHandled++
        onRowHandled(
            RowProgress(
                rowId = row.id,
                rowsHandled = summary.rowsHandled,
                remainingRows = store.countUnhandled(),
                snapshotsSeen = snapshotsSeen,
                snapshotsExtracted = readings.size,
                calls = summary.calls - callsBefore,
                callsDeduplicated = summary.callsDeduplicated - dedupedBefore,
                callsContained = 0,
                callErrors = summary.callErrors - errorsBefore,
                wallMs = (System.nanoTime() - rowStart) / 1_000_000
            )
        )
        return true
    }

    private fun hasPendingRows(plan: DailySamplingPlan): Boolean {
        val allIds = plan.sessions.flatMap { it.rowIds }
        return allIds.isNotEmpty() && store.unhandledRowsByIds(allIds).isNotEmpty()
    }

    /**
     * The model can't be had (its download failed too often): every waiting row uploads without
     * results, like when the engine can't start.
     */
    fun flagWithoutModel(reason: String): RunSummary {
        val summary = RunSummary()
        if (store.nextUnhandledRow() == null) return summary
        summary.outcome = OUTCOME_MODEL_UNAVAILABLE
        summary.engineErrors += reason
        summary.rowsFlaggedWithoutExtraction = store.flagAllUnhandled()
        dailyPlanStore?.clear()
        return summary
    }

    private fun engineFailed(summary: RunSummary): RunSummary {
        summary.outcome = OUTCOME_ENGINE_FAILED
        summary.rowsFlaggedWithoutExtraction = store.flagAllUnhandled()
        dailyPlanStore?.clear()
        state.clear()
        return summary
    }

    private fun crashedReading(snapshot: BatchSnapshot) = reading(
        ContentExtractionReading(
            runId = runId,
            snapshotId = snapshot.snapshotId,
            snapshotTimestamp = snapshot.timestamp,
            appPackage = snapshot.appPackage,
            outcome = "crashed",
            modelSha256 = config.model.sha256,
            runtime = LiteRtExtractionEngine.RUNTIME,
            backend = null,
            rulesVersion = RULES_VERSION,
            segmentationMode = null,
            calls = emptyList(),
            items = emptyList(),
            droppedItems = 0,
            wallMs = 0
        )
    )

    private fun reading(r: ContentExtractionReading) =
        LogData(now(), SENSOR_CONTENT_EXTRACTION, Json.encodeToString(r))
}

/** The items of a raw model answer `{"items": [...]}`, or an error describing why there are none. */
internal fun parseItems(raw: String?): Pair<List<JsonObject>, String?> {
    if (raw == null) return emptyList<JsonObject>() to null
    return try {
        val items = Json.parseToJsonElement(raw).jsonObject["items"] as? JsonArray
            ?: return emptyList<JsonObject>() to "no items array in the answer"
        items.filterIsInstance<JsonObject>() to null
    } catch (e: Exception) {
        emptyList<JsonObject>() to "unparseable answer: ${e.javaClass.simpleName}: ${e.message}"
    }
}
