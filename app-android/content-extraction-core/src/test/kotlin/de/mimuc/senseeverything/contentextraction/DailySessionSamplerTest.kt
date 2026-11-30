package de.mimuc.senseeverything.contentextraction

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DailySessionSamplerTest {

    @Test
    fun dailySnapshotTargetAppliesRateFloorAndCeiling() {
        val policy = DailySamplingPolicy(sampleRate = 0.10, minSnapshotsPerAppPerDay = 100, maxSnapshotsPerAppPerDay = 400)
        assertEquals(0, dailySnapshotTarget(0, policy))
        assertEquals(60, dailySnapshotTarget(60, policy))      // below floor -> take all
        assertEquals(100, dailySnapshotTarget(150, policy))    // 10% = 15 < floor -> floor 100
        assertEquals(200, dailySnapshotTarget(2000, policy))   // 10% = 200 inside [100, 400]
        assertEquals(400, dailySnapshotTarget(6000, policy))   // 10% = 600 > ceiling -> cap 400

        // Uncapped max(100, 10%)
        val noCap = DailySamplingPolicy(sampleRate = 0.10, minSnapshotsPerAppPerDay = 100, maxSnapshotsPerAppPerDay = null)
        assertEquals(600, dailySnapshotTarget(6000, noCap))

        // Ceiling-only cap with 100% rate
        val capOnly = DailySamplingPolicy(sampleRate = 1.0, minSnapshotsPerAppPerDay = null, maxSnapshotsPerAppPerDay = 250)
        assertEquals(180, dailySnapshotTarget(180, capOnly))
        assertEquals(250, dailySnapshotTarget(900, capOnly))
    }

    @Test
    fun selectsWholeSessionsWithoutMorningBiasAndSplitsNonSelectedRows() {
        val ig = "com.instagram.android"
        // 20 separate 2-minute-gapped sessions across the day, 10 snapshots (5 rows) each = 200 snapshots
        val allRows = mutableListOf<Int>()
        val snaps = mutableListOf<DailySnapshotRef>()
        var rowId = 1
        for (sess in 0 until 20) {
            val baseTs = 1_700_000_000_000L + sess * 600_000L // 10 min apart
            for (r in 0 until 5) {
                val id = rowId++
                allRows += id
                snaps += DailySnapshotRef(id, "ig-s$sess-r$r-a", ig, baseTs + r * 2_000L)
                snaps += DailySnapshotRef(id, "ig-s$sess-r$r-b", ig, baseTs + r * 2_000L + 1_000L)
            }
        }
        // Plus 3 non-LLM rows that have no configured snapshots
        val nonLlmRows = listOf(1001, 1002, 1003)
        allRows += nonLlmRows

        val policy = DailySamplingPolicy(sampleRate = 0.10, minSnapshotsPerAppPerDay = 60, maxSnapshotsPerAppPerDay = 100)
        val plan = planDailySessions("2026-11-30", allRows, snaps, setOf(ig), policy)

        // Target is 60 snapshots = 6 whole sessions = 30 rows
        val stat = plan.appStats.single()
        assertEquals(200, stat.snapshotsTotal)
        assertEquals(60, stat.targetSnapshots)
        assertEquals(60, stat.snapshotsSelected)
        assertEquals(140, stat.snapshotsSkipped)
        assertEquals(20, stat.sessionsTotal)
        assertEquals(6, stat.sessionsSelected)
        assertEquals(6, plan.sessions.size)
        assertTrue(plan.sessions.all { it.rowIds.size == 5 && it.snapshotCount == 10 })

        // Partition invariant: selected rows + skipped rows == allRows with no overlap
        val selectedRows = plan.sessions.flatMap { it.rowIds }
        assertEquals(selectedRows.size, selectedRows.toSet().size)
        assertEquals(allRows.toSet(), (selectedRows + plan.skippedRowIds).toSet())
        assertTrue(nonLlmRows.all { it in plan.skippedRowIds })

        // Selected sessions are NOT just the first 6 morning sessions (rows 1..30)
        assertNotEquals((1..30).toSet(), selectedRows.toSet())

        // Deterministic across repeated calls
        val plan2 = planDailySessions("2026-11-30", allRows, snaps, setOf(ig), policy)
        assertEquals(plan, plan2)
    }

    @Test
    fun splitsMarathonSessionAtMaxSessionRowsAndHandlesMixedAppBoundaryRow() {
        val ig = "com.instagram.android"
        val tt = "com.zhiliaoapp.musically"
        // 20 consecutive rows (1s apart) of IG -> must split into 16 + 4 row sub-sessions
        val allRows = (1..20).toList()
        val snaps = allRows.map { r ->
            DailySnapshotRef(r, "ig-$r", ig, 1_700_000_000_000L + r * 1_000L)
        } + listOf(
            // Row 5 also has a TikTok snapshot (mixed-app batch)
            DailySnapshotRef(5, "tt-5", tt, 1_700_000_000_000L + 5_500L)
        )

        val plan = planDailySessions(
            date = "2026-11-30",
            allDayRowIds = allRows,
            configuredSnapshots = snaps,
            configuredPackages = setOf(ig, tt),
            policy = DailySamplingPolicy(sampleRate = 1.0)
        )

        // Row 5 must appear in exactly ONE session, while BOTH ig-5 and tt-5 are in selectedSnapshotIds
        val allAssigned = plan.sessions.flatMap { it.rowIds }
        assertEquals(allAssigned.size, allAssigned.toSet().size)
        assertEquals(allRows.toSet(), allAssigned.toSet())
        assertTrue(plan.skippedRowIds.isEmpty())
        assertTrue("ig-5" in plan.selectedSnapshotIds)
        assertTrue("tt-5" in plan.selectedSnapshotIds)
        assertTrue(plan.sessions.all { it.rowIds.size <= 16 })
    }
}
