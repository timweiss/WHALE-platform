package de.mimuc.senseeverything.contentextraction

/*
 * Tier 2w: bounded session-window strict subset containment deduplication.
 *
 * Within a contiguous same-app scroll session (e.g. snapshots separated by <= 2 minutes), a post
 * scrolling into or out of view produces clipped fragment segments whose lines are a 100% strict
 * subset of the fuller unclipped segment captured moments earlier or later. Choosing the largest /
 * least-clipped view as canonical avoids extracting redundant fragments while preserving the full
 * extraction for every item.
 */

private val VIDEO_TIMER_REGEX = Regex("\\b\\d+:\\d{2}\\b")

/**
 * Normalized set of formatted `rows` lines for Tier 2w containment checks: strips global line
 * numbers and normalizes `MM:SS` video elapsed timers (e.g. `0:04` -> `<T>`).
 */
fun segmentNormalizedLines(seg: Segment, p: Params): Set<String> {
    val out = LinkedHashSet<String>()
    for (line in groupLines(seg.entries, p)) {
        val raw = line.joinToString(" · ") { formatEntry(it) }
        out.add(VIDEO_TIMER_REGEX.replace(raw, "<T>"))
    }
    return out
}

/** One planned segment participating in a session-window containment pass. */
data class SegmentCandidate(
    val id: Int,
    val appPackage: String,
    val templateHash: String,
    val dedupeKey: String,
    val timestamp: Long,
    val clipCount: Int,
    val normalizedLines: Set<String>
)

/**
 * Plans Tier 2w strict-subset containment within a single session window.
 *
 * Returns a map `subsetCandidateId -> canonicalCandidateId` for every candidate whose non-empty
 * [SegmentCandidate.normalizedLines] is a 100% subset of a larger / less-clipped / earlier
 * canonical segment in the same `(appPackage, templateHash)` group with a DIFFERENT [dedupeKey]
 * (identical [dedupeKey] pairs are left for lossless Tier 1 exact deduplication).
 */
fun planSessionContainment(candidates: List<SegmentCandidate>): Map<Int, Int> {
    if (candidates.size <= 1) return emptyMap()
    val containedBy = LinkedHashMap<Int, Int>()
    val byGroup = candidates.groupBy { it.appPackage to it.templateHash }
    for ((_, group) in byGroup) {
        if (group.size <= 1) continue
        // Least-clipped first (so a 2-edge-clipped multi-item splice never swallows a cleaner
        // 0/1-clipped segment), then largest line set, then chronological / stable id order.
        val ordered = group.sortedWith(
            compareBy<SegmentCandidate> { it.clipCount }
                .thenByDescending { it.normalizedLines.size }
                .thenBy { it.timestamp }
                .thenBy { it.id }
        )
        val canonicals = mutableListOf<SegmentCandidate>()
        val canonicalExactKeys = HashSet<String>()
        for (cand in ordered) {
            if (cand.normalizedLines.isEmpty()) continue
            // Exact Tier 1 duplicates of an already-chosen canonical are handled losslessly by Tier 1.
            if (cand.dedupeKey.isNotEmpty() && cand.dedupeKey in canonicalExactKeys) continue
            val sup = canonicals.firstOrNull { prev ->
                prev.dedupeKey != cand.dedupeKey &&
                        prev.clipCount <= cand.clipCount &&
                        cand.normalizedLines.size <= prev.normalizedLines.size &&
                        cand.normalizedLines.all { it in prev.normalizedLines }
            }
            if (sup != null) {
                containedBy[cand.id] = sup.id
            } else {
                canonicals += cand
                if (cand.dedupeKey.isNotEmpty()) canonicalExactKeys += cand.dedupeKey
            }
        }
    }
    return containedBy
}
