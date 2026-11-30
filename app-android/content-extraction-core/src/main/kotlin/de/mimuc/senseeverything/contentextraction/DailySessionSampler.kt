package de.mimuc.senseeverything.contentextraction

import kotlinx.serialization.Serializable
import java.security.MessageDigest
import kotlin.math.roundToInt

/*
 * Per-app daily session-level sampling for on-device content extraction.
 *
 * Heavy smartphone users can generate thousands of UI tree snapshots per day, exceeding what an
 * overnight charging window can process. Rather than sampling individual snapshots (which breaks
 * Tier 1 / Tier 2w deduplication by dropping unclipped supersets) or taking only the first N
 * snapshots of the day (which biases toward morning usage), we partition each completed local day
 * per app into its natural 2-minute sessions, deterministically shuffle sessions across the day,
 * and select whole sessions until the per-app daily snapshot target is met.
 */

data class DailySamplingPolicy(
    val sampleRate: Double = 1.0,
    val minSnapshotsPerAppPerDay: Int? = null,
    val maxSnapshotsPerAppPerDay: Int? = null
)

data class DailySnapshotRef(
    val rowId: Int,
    val snapshotId: String,
    val appPackage: String,
    val timestamp: Long
)

@Serializable
data class SelectedSession(
    val appPackage: String,
    val rowIds: List<Int>,
    val snapshotCount: Int
)

@Serializable
data class AppDailySamplingStats(
    val appPackage: String,
    val snapshotsTotal: Int,
    val targetSnapshots: Int,
    val snapshotsSelected: Int,
    val snapshotsSkipped: Int,
    val sessionsTotal: Int,
    val sessionsSelected: Int
)

@Serializable
data class DailySamplingPlan(
    val date: String,
    val configHash: String,
    val sessions: List<SelectedSession>,
    val selectedSnapshotIds: Set<String>,
    val skippedRowIds: List<Int>,
    val appStats: List<AppDailySamplingStats>
)

/**
 * Daily snapshot target for one `(app, localDate)` given [dayTotal] snapshots of that app:
 * `min(dayTotal, min(maxPerDay ?: ∞, max(minPerDay ?: 0, round(dayTotal * sampleRate))))`.
 */
fun dailySnapshotTarget(dayTotal: Int, policy: DailySamplingPolicy): Int {
    if (dayTotal <= 0) return 0
    val byRate = (dayTotal * policy.sampleRate.coerceIn(0.0, 1.0)).roundToInt()
    val floored = maxOf(byRate, policy.minSnapshotsPerAppPerDay ?: 0)
    val capped = if (policy.maxSnapshotsPerAppPerDay != null) {
        minOf(floored, policy.maxSnapshotsPerAppPerDay)
    } else {
        floored
    }
    return capped.coerceIn(0, dayTotal)
}

private fun sha256Hex(input: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }
}

/** Stable config hash so a persisted daily plan is invalidated if sampling settings or apps change. */
fun dailySamplingConfigHash(configuredPackages: Set<String>, policy: DailySamplingPolicy): String =
    sha256Hex(
        listOf(
            configuredPackages.sorted().joinToString(","),
            policy.sampleRate.toString(),
            policy.minSnapshotsPerAppPerDay?.toString() ?: "null",
            policy.maxSnapshotsPerAppPerDay?.toString() ?: "null"
        ).joinToString("|")
    ).take(16)

private data class RawSession(
    val appPackage: String,
    val snapshots: List<DailySnapshotRef>,
    val rowIds: List<Int>,
    val firstTimestamp: Long,
    val sortKey: String
)

private fun partitionAppSessions(
    date: String,
    appPackage: String,
    snapshots: List<DailySnapshotRef>,
    sessionGapMs: Long,
    maxSessionRows: Int
): List<RawSession> {
    if (snapshots.isEmpty()) return emptyList()
    val ordered = snapshots.sortedWith(
        compareBy<DailySnapshotRef> { it.timestamp }
            .thenBy { it.rowId }
            .thenBy { it.snapshotId }
    )
    val groups = mutableListOf<MutableList<DailySnapshotRef>>()
    var currentRowIds = LinkedHashSet<Int>()
    for (snap in ordered) {
        val cur = groups.lastOrNull()
        val gapExceeded = cur != null && snap.timestamp - cur.last().timestamp > sessionGapMs
        val rowsExceeded = cur != null &&
                snap.rowId !in currentRowIds &&
                currentRowIds.size >= maxSessionRows
        if (cur == null || gapExceeded || rowsExceeded) {
            groups += mutableListOf(snap)
            currentRowIds = linkedSetOf(snap.rowId)
        } else {
            cur += snap
            currentRowIds += snap.rowId
        }
    }
    return groups.map { group ->
        val rowIds = group.map { it.rowId }.distinct()
        val first = group.first()
        RawSession(
            appPackage = appPackage,
            snapshots = group,
            rowIds = rowIds,
            firstTimestamp = first.timestamp,
            sortKey = sha256Hex("$date|$appPackage|${first.snapshotId}")
        )
    }
}

/**
 * Plans which whole 2-minute sessions to extract for [date] across all [configuredPackages].
 *
 * - Every row in [allDayRowIds] ends up in either [DailySamplingPlan.skippedRowIds] (if it has no
 *   selected snapshots, including non-configured apps and over-quota sessions) or in exactly one
 *   [SelectedSession.rowIds] entry.
 * - When an app's target is `< dayTotal`, its sessions are ordered deterministically by SHA-256 so
 *   morning/afternoon/evening usage is evenly represented; whole sessions are selected until
 *   `selectedSnapshots >= target`.
 * - When every app keeps 100% of its day (`target >= dayTotal`), sessions execute chronologically.
 *   When any app is downsampled, selected sessions are ordered by their deterministic shuffle key
 *   so partial overnight progress is balanced across apps and times of day.
 */
fun planDailySessions(
    date: String,
    allDayRowIds: List<Int>,
    configuredSnapshots: List<DailySnapshotRef>,
    configuredPackages: Set<String>,
    policy: DailySamplingPolicy,
    sessionGapMs: Long = 120_000L,
    maxSessionRows: Int = 16
): DailySamplingPlan {
    val configHash = dailySamplingConfigHash(configuredPackages, policy)
    val rowOrder = allDayRowIds.withIndex().associate { (idx, id) -> id to idx }
    val byApp = configuredSnapshots
        .filter { it.appPackage in configuredPackages }
        .groupBy { it.appPackage }

    val chosenRaw = mutableListOf<RawSession>()
    val selectedSnapshots = LinkedHashSet<String>()
    val appStats = mutableListOf<AppDailySamplingStats>()
    var anyDownsampled = false

    for (app in byApp.keys.sorted()) {
        val snaps = byApp.getValue(app)
        val sessions = partitionAppSessions(date, app, snaps, sessionGapMs, maxSessionRows)
        val target = dailySnapshotTarget(snaps.size, policy)
        val downsampled = target < snaps.size
        if (downsampled) anyDownsampled = true

        val candidateOrder = if (downsampled) {
            sessions.sortedBy { it.sortKey }
        } else {
            sessions
        }

        var count = 0
        var chosenCount = 0
        for (session in candidateOrder) {
            if (target <= 0 || count >= target) break
            chosenRaw += session
            session.snapshots.forEach { selectedSnapshots += it.snapshotId }
            count += session.snapshots.size
            chosenCount++
        }
        appStats += AppDailySamplingStats(
            appPackage = app,
            snapshotsTotal = snaps.size,
            targetSnapshots = target,
            snapshotsSelected = count,
            snapshotsSkipped = snaps.size - count,
            sessionsTotal = sessions.size,
            sessionsSelected = chosenCount
        )
    }

    val orderedChosen = if (anyDownsampled) {
        chosenRaw.sortedBy { it.sortKey }
    } else {
        chosenRaw.sortedWith(compareBy<RawSession> { it.firstTimestamp }.thenBy { it.rowIds.first() })
    }

    // Assign each selected row to at most one session (handles 4-snapshot batches crossing app switches)
    val assignedRows = HashSet<Int>()
    val finalSessions = mutableListOf<SelectedSession>()
    for (session in orderedChosen) {
        val ownedRows = session.rowIds
            .filter { assignedRows.add(it) }
            .sortedBy { rowOrder[it] ?: Int.MAX_VALUE }
        if (ownedRows.isNotEmpty()) {
            finalSessions += SelectedSession(
                appPackage = session.appPackage,
                rowIds = ownedRows,
                snapshotCount = session.snapshots.size
            )
        }
    }

    val skippedRows = allDayRowIds.filter { it !in assignedRows }
    return DailySamplingPlan(
        date = date,
        configHash = configHash,
        sessions = finalSessions,
        selectedSnapshotIds = selectedSnapshots,
        skippedRowIds = skippedRows,
        appStats = appStats
    )
}
