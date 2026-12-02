package de.mimuc.senseeverything.contentextraction

/** One accessibility node. Bounds are screen-relative (0..1). */
class Node(
    val id: Int,
    /** CONTAINER, BUTTON, TEXT, IMAGE, LIST, SCROLL, INPUT, UNKNOWN, ... */
    val type: String,
    val text: String?,
    /** contentDescription */
    val desc: String?,
    val x: Double,
    val y: Double,
    val w: Double,
    val h: Double,
    val scrollable: Boolean = false,
    val children: MutableList<Node> = mutableListOf()
) {
    val bottom: Double get() = y + h
    val area: Double get() = w * h
}

/** Preprocessing and pruned-XML serialization parameters. */
data class Params(
    /** descend into a nested scrollable covering >= this share of the current one */
    val nestRatio: Double = 0.7,
    /** a SCROLL with one child: rows are that child's children */
    val unwrapScroll: Boolean = true,
    /** main container without any text, but text elsewhere: whole screen is content */
    val emptyMainFallback: Boolean = true,
    /** drop labels already contained in an ancestor's label */
    val substringDedupe: Boolean = true,
    /** shorter labels (in code points, e.g. counts like "3") are never substring-deduped */
    val minDedupeLen: Int = 3,
    /** tolerance for "touches the viewport edge" */
    val edgeEps: Double = 0.005,
    /** vertical overlap, as share of the smaller height, for sibling nodes to share one inline row */
    val sameLineOverlap: Double = 0.5,
    /** minimum screen-area share for a desc-only node to be tagged as `<media>` */
    val mediaMinArea: Double = 0.15
)
