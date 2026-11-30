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

    /** Up to [limit] oldest unhandled UITree rows in chronological order (for session-window dedupe). */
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

/** Progress emitted after each segment call (engine, deduplicated, or contained), for live logcat monitoring. */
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
 * Extracts held-back UI tree rows, oldest first, until none is left or [run]'s shouldContinue turns
 * false. Applies Tier 1 lossless exact segment deduplication across the run and Tier 2w strict
 * subset containment within bounded 2-minute session windows (up to [MAX_SESSION_ROWS] rows).
 * Each row is flagged with its readings atomically as soon as all its snapshots are resolved, so a
 * stopped run never loses completed rows. See docs/content-extraction.md.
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
        /** bounded LRU cap for lossless exact segment deduplication across rows in one run */
        private const val MAX_DEDUPE_CACHE_ENTRIES = 2_000
        /** Tier 2w session-window bounds: look ahead up to 16 rows (~64 snapshots) within 2 minutes */
        const val MAX_SESSION_ROWS = 16
        const val SESSION_GAP_MS = 120_000L
    }

    private class CachedSegment(
        val sourceSnapshotId: String,
        val sourceSegmentIndex: Int,
        val parsedItems: List<JsonObject>
    )

    private class PlannedSegmentEntry(
        val id: Int,
        val rowId: Int,
        val rowAttempt: Int,
        val snapshot: BatchSnapshot,
        val call: PlannedCall,
        val segmentCount: Int,
        val normalizedLines: Set<String>,
        val clipCount: Int
    )

    private class PlannedSnapshot(
        val snapshot: BatchSnapshot,
        val plan: ScreenPlan,
        val entries: List<PlannedSegmentEntry>
    )

    private class PlannedRow(
        val row: StoredRow,
        val attempt: Int,
        val snapshotsSeen: Int,
        val snapshotsOfConfiguredApps: Int,
        val snapshotsSkippedByQuota: Int,
        val snapshots: List<PlannedSnapshot>
    )

    private class ResolvedSegment(
        val record: ExtractionCallRecord,
        val parsedItems: List<JsonObject>,
        val succeeded: Boolean
    )

    private val hints = config.packages.associate { it.packageName to it.hint }

    private fun newSegmentCache() = object : LinkedHashMap<String, CachedSegment>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedSegment>?): Boolean =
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
            // ends a running call when the work is stopped, so the run can finish before Android kills it
            watcher = Thread {
                try {
                    while (shouldContinue()) Thread.sleep(WATCH_INTERVAL_MS)
                    opened.cancel()
                } catch (_: InterruptedException) {
                }
            }.apply { isDaemon = true; start() }
            return opened
        }

        val segmentCache = newSegmentCache()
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
                    if (remainingRows.isEmpty()) continue

                    val plannedWindow = mutableListOf<PlannedRow>()
                    val p = Params()
                    var nextSegId = 0
                    for (row in remainingRows) {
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

                        val plannedSnaps = sampled.map { snap ->
                            val plan = planCalls(toTree(rawNodesFromJson(snap.nodes)), snap.appPackage, hints[snap.appPackage], p)
                            val entries = plan.calls.map { call ->
                                val seg = plan.screen.segments[call.segmentIndex]
                                PlannedSegmentEntry(
                                    id = nextSegId++,
                                    rowId = row.id,
                                    rowAttempt = attempt,
                                    snapshot = snap,
                                    call = call,
                                    segmentCount = plan.calls.size,
                                    normalizedLines = segmentNormalizedLines(seg, p),
                                    clipCount = (if (seg.clippedTop) 1 else 0) + (if (seg.clippedBottom) 1 else 0)
                                )
                            }
                            PlannedSnapshot(snap, plan, entries)
                        }
                        plannedWindow += PlannedRow(
                            row = row,
                            attempt = attempt,
                            snapshotsSeen = snaps.size,
                            snapshotsOfConfiguredApps = selected.size,
                            snapshotsSkippedByQuota = skippedInRow,
                            snapshots = plannedSnaps
                        )
                    }

                    if (plannedWindow.isEmpty()) continue
                    val activeEngine = ensureEngine() ?: return summary
                    anyWorkDone = true
                    if (!handleSessionWindow(plannedWindow, activeEngine, summary, segmentCache, shouldContinue)) {
                        summary.outcome = OUTCOME_STOPPED
                        stopped = true
                        break
                    }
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

    /** false when the run was stopped before the window finished; completed rows are already saved */
    private fun handleSessionWindow(
        window: List<PlannedRow>,
        engine: ExtractionEngine,
        summary: RunSummary,
        segmentCache: MutableMap<String, CachedSegment>,
        shouldContinue: () -> Boolean
    ): Boolean {
        val allEntries = window.flatMap { pr -> pr.snapshots.flatMap { it.entries } }
        val entryById = allEntries.associateBy { it.id }
        val candidates = allEntries.map { e ->
            SegmentCandidate(
                id = e.id,
                appPackage = e.snapshot.appPackage,
                templateHash = e.call.templateHash,
                dedupeKey = e.call.dedupeKey,
                timestamp = e.snapshot.timestamp,
                clipCount = e.clipCount,
                normalizedLines = e.normalizedLines
            )
        }
        val containedBy = planSessionContainment(candidates)
        val resolvedById = HashMap<Int, ResolvedSegment>()
        val forwardResolved = HashMap<Int, ResolvedSegment>()

        for (plannedRow in window) {
            if (!shouldContinue()) return false
            val rowStart = System.nanoTime()
            val callsBefore = summary.calls
            val dedupedBefore = summary.callsDeduplicated
            val containedBefore = summary.callsContained
            val errorsBefore = summary.callErrors
            summary.snapshotsSeen += plannedRow.snapshotsSeen
            summary.snapshotsOfConfiguredApps += plannedRow.snapshotsOfConfiguredApps
            summary.snapshotsSkippedByQuota += plannedRow.snapshotsSkippedByQuota

            val readings = mutableListOf<LogData>()
            for (plannedSnap in plannedRow.snapshots) {
                if (!shouldContinue()) return false
                val snapStart = System.nanoTime()
                val items = mutableListOf<JsonObject>()
                val calls = mutableListOf<ExtractionCallRecord>()
                for (entry in plannedSnap.entries) {
                    if (!shouldContinue()) return false
                    val existing = forwardResolved.remove(entry.id)
                    if (existing != null) {
                        existing.parsedItems.forEach {
                            items += JsonObject(it + ("_segment" to JsonPrimitive(entry.call.segmentIndex)))
                        }
                        calls += existing.record
                        continue
                    }

                    // Tier 1 exact lossless hit takes precedence over Tier 2w containment
                    val exactCached = if (entry.call.dedupeKey.isNotEmpty()) segmentCache[entry.call.dedupeKey] else null
                    if (exactCached != null) {
                        val res = recordTier1Hit(entry, exactCached, summary)
                        resolvedById[entry.id] = res
                        res.parsedItems.forEach {
                            items += JsonObject(it + ("_segment" to JsonPrimitive(entry.call.segmentIndex)))
                        }
                        calls += res.record
                        continue
                    }

                    // Tier 2w strict subset containment within the 2-minute session window
                    val supId = containedBy[entry.id]
                    if (supId != null) {
                        val supEntry = entryById.getValue(supId)
                        val supRes = resolvedById[supId] ?: executeSegment(supEntry, engine, summary, segmentCache).also {
                            resolvedById[supId] = it
                            forwardResolved[supId] = it
                        }
                        if (!shouldContinue()) return false
                        if (supRes.succeeded && postprocess(supRes.parsedItems).isNotEmpty()) {
                            summary.callsContained++
                            calls += ExtractionCallRecord(
                                segment = entry.call.segmentIndex,
                                templateHash = entry.call.templateHash,
                                prompt = "",
                                rawOutput = null,
                                error = null,
                                wallMs = 0,
                                prefillTokens = null,
                                decodeTokens = null,
                                prefillTokensPerSecond = null,
                                decodeTokensPerSecond = null,
                                timeToFirstTokenSeconds = null,
                                containedInSnapshotId = supEntry.snapshot.snapshotId,
                                containedInSegment = supEntry.call.segmentIndex,
                                prefixCached = null
                            )
                            onCallFinished(
                                CallProgress(
                                    rowId = entry.rowId,
                                    snapshotId = entry.snapshot.snapshotId,
                                    appPackage = entry.snapshot.appPackage,
                                    segmentIndex = entry.call.segmentIndex,
                                    segmentCount = entry.segmentCount,
                                    deduplicated = false,
                                    prefixCached = false,
                                    wallMs = 0,
                                    prefillTokens = null,
                                    decodeTokens = null,
                                    itemCount = 0,
                                    error = null,
                                    containedInSnapshotId = supEntry.snapshot.snapshotId,
                                    containedInSegment = supEntry.call.segmentIndex
                                )
                            )
                            continue
                        }
                    }

                    val res = executeSegment(entry, engine, summary, segmentCache)
                    resolvedById[entry.id] = res
                    res.parsedItems.forEach {
                        items += JsonObject(it + ("_segment" to JsonPrimitive(entry.call.segmentIndex)))
                    }
                    calls += res.record
                }
                val kept = postprocess(items)
                readings += reading(
                    ContentExtractionReading(
                        runId = runId,
                        snapshotId = plannedSnap.snapshot.snapshotId,
                        snapshotTimestamp = plannedSnap.snapshot.timestamp,
                        appPackage = plannedSnap.snapshot.appPackage,
                        outcome = "extracted",
                        modelSha256 = config.model.sha256,
                        runtime = LiteRtExtractionEngine.RUNTIME,
                        backend = engine.backend,
                        rulesVersion = RULES_VERSION,
                        segmentationMode = plannedSnap.plan.screen.mode.harnessName,
                        calls = calls,
                        items = kept,
                        droppedItems = items.size - kept.size,
                        wallMs = (System.nanoTime() - snapStart) / 1_000_000
                    )
                )
                summary.snapshotsExtracted++
            }
            if (!shouldContinue()) return false
            store.saveHandled(plannedRow.row.id, readings)
            summary.rowsHandled++
            onRowHandled(
                RowProgress(
                    rowId = plannedRow.row.id,
                    rowsHandled = summary.rowsHandled,
                    remainingRows = store.countUnhandled(),
                    snapshotsSeen = plannedRow.snapshotsSeen,
                    snapshotsExtracted = readings.size,
                    calls = summary.calls - callsBefore,
                    callsDeduplicated = summary.callsDeduplicated - dedupedBefore,
                    callsContained = summary.callsContained - containedBefore,
                    callErrors = summary.callErrors - errorsBefore,
                    wallMs = (System.nanoTime() - rowStart) / 1_000_000
                )
            )
        }
        return true
    }

    private fun recordTier1Hit(
        entry: PlannedSegmentEntry,
        cached: CachedSegment,
        summary: RunSummary
    ): ResolvedSegment {
        summary.callsDeduplicated++
        val record = ExtractionCallRecord(
            segment = entry.call.segmentIndex,
            templateHash = entry.call.templateHash,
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
            deduplicatedFromSegment = cached.sourceSegmentIndex,
            prefixCached = null
        )
        onCallFinished(
            CallProgress(
                rowId = entry.rowId,
                snapshotId = entry.snapshot.snapshotId,
                appPackage = entry.snapshot.appPackage,
                segmentIndex = entry.call.segmentIndex,
                segmentCount = entry.segmentCount,
                deduplicated = true,
                prefixCached = false,
                wallMs = 0,
                prefillTokens = null,
                decodeTokens = null,
                itemCount = cached.parsedItems.size,
                error = null
            )
        )
        return ResolvedSegment(record, cached.parsedItems, succeeded = true)
    }

    private fun executeSegment(
        entry: PlannedSegmentEntry,
        engine: ExtractionEngine,
        summary: RunSummary,
        segmentCache: MutableMap<String, CachedSegment>
    ): ResolvedSegment {
        val exactCached = if (entry.call.dedupeKey.isNotEmpty()) segmentCache[entry.call.dedupeKey] else null
        if (exactCached != null) return recordTier1Hit(entry, exactCached, summary)

        state.write(RunState.Marker(PHASE_ROW, entry.rowId, entry.rowAttempt))
        val result = if (entry.call.prefix.isNotEmpty()) {
            engine.generate(entry.call.prefix, entry.call.userMessage)
        } else {
            engine.generate(entry.call.prompt)
        }
        summary.calls++
        if (result.prefixCached) summary.callsPrefixCached++
        val (parsed, parseError) = parseItems(result.rawOutput)
        val error = result.error ?: parseError
        if (error != null) {
            summary.callErrors++
        } else if (entry.call.dedupeKey.isNotEmpty()) {
            segmentCache[entry.call.dedupeKey] = CachedSegment(entry.snapshot.snapshotId, entry.call.segmentIndex, parsed)
        }
        val record = ExtractionCallRecord(
            segment = entry.call.segmentIndex,
            templateHash = entry.call.templateHash,
            prompt = entry.call.prompt,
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
        onCallFinished(
            CallProgress(
                rowId = entry.rowId,
                snapshotId = entry.snapshot.snapshotId,
                appPackage = entry.snapshot.appPackage,
                segmentIndex = entry.call.segmentIndex,
                segmentCount = entry.segmentCount,
                deduplicated = false,
                prefixCached = result.prefixCached,
                wallMs = result.wallMs,
                prefillTokens = result.prefillTokens,
                decodeTokens = result.decodeTokens,
                itemCount = parsed.size,
                error = error,
                rawOutputPreview = if (error != null) {
                    result.rawOutput?.take(200)?.replace("\n", "\\n")?.replace("\r", "\\r")
                } else {
                    null
                }
            )
        )
        return ResolvedSegment(record, parsed, succeeded = error == null)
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
