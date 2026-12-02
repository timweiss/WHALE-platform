package de.mimuc.senseeverything.contentextraction

import kotlin.math.abs

/*
 * App-agnostic accessibility-tree preprocessing: Unicode-aware whitespace cleaning,
 * word-boundary substring deduplication, main-container selection, and overlap-based reading order.
 */

internal fun isPythonWhitespace(c: Char): Boolean = when (c.code) {
    in 0x09..0x0d, in 0x1c..0x20, 0x85, 0xa0, 0x1680, in 0x2000..0x200a,
    0x2028, 0x2029, 0x202f, 0x205f, 0x3000 -> true
    else -> false
}

internal fun isPythonWordChar(codePoint: Int): Boolean {
    if (codePoint == '_'.code) return true
    return when (Character.getType(codePoint).toByte()) {
        Character.UPPERCASE_LETTER, Character.LOWERCASE_LETTER, Character.TITLECASE_LETTER,
        Character.MODIFIER_LETTER, Character.OTHER_LETTER,
        Character.DECIMAL_DIGIT_NUMBER, Character.LETTER_NUMBER, Character.OTHER_NUMBER -> true
        else -> false
    }
}

/** Collapses all Unicode whitespace (incl. NBSP) to single spaces and trims; null if empty. */
fun clean(s: String?): String? {
    if (s == null) return null
    val out = StringBuilder(s.length)
    var pendingSpace = false
    for (c in s) {
        if (isPythonWhitespace(c)) {
            pendingSpace = true
        } else {
            if (pendingSpace && out.isNotEmpty()) out.append(' ')
            pendingSpace = false
            out.append(c)
        }
    }
    return if (out.isEmpty()) null else out.toString()
}

fun iterNodes(node: Node): Sequence<Node> = sequence {
    val stack = ArrayDeque<Node>()
    stack.addLast(node)
    while (stack.isNotEmpty()) {
        val n = stack.removeLast()
        yield(n)
        stack.addAll(n.children)
    }
}

internal fun pyCompare(a: Double, b: Double): Int = if (a < b) -1 else if (a > b) 1 else 0

/**
 * Overlap-based reading order: groups sibling nodes whose vertical spans overlap by at least
 * [sameLineOverlap] of the smaller height into visual rows, then orders rows top-to-bottom and
 * items left-to-right within each row.
 */
fun sortedReadingOverlap(nodes: List<Node>, sameLineOverlap: Double = 0.5): List<Node> {
    if (nodes.size <= 1) return nodes
    val byTop = nodes.sortedWith { a, b -> pyCompare(a.y, b.y).takeIf { it != 0 } ?: pyCompare(a.x, b.x) }
    val bands = mutableListOf<MutableList<Node>>()
    val bandY = mutableListOf<Double>()
    val bandBottom = mutableListOf<Double>()

    for (n in byTop) {
        var placed = false
        for (i in bands.indices) {
            val top = bandY[i]
            val bot = bandBottom[i]
            val minH = minOf(bot - top, n.h)
            val overlap = minOf(bot, n.bottom) - maxOf(top, n.y)
            val sameRow = if (minH <= 0.0) abs(n.y - top) <= 0.005 else overlap >= sameLineOverlap * minH
            if (sameRow) {
                bands[i].add(n)
                bandY[i] = minOf(top, n.y)
                bandBottom[i] = maxOf(bot, n.bottom)
                placed = true
                break
            }
        }
        if (!placed) {
            bands.add(mutableListOf(n))
            bandY.add(n.y)
            bandBottom.add(n.bottom)
        }
    }
    return bands.flatMap { band ->
        band.sortedWith { a, b -> pyCompare(a.x, b.x).takeIf { it != 0 } ?: pyCompare(a.y, b.y) }
    }
}

private fun firstMaxBy(nodes: List<Node>, key: (Node) -> Double): Node {
    var best = nodes.first()
    var bestKey = key(best)
    for (n in nodes.drop(1)) {
        val k = key(n)
        if (k > bestKey) {
            best = n
            bestKey = k
        }
    }
    return best
}

/**
 * Largest scrollable, then repeatedly the largest nested scrollable covering >= nestRatio of it.
 * Without any scrollable, the whole screen is content.
 */
fun findMainContainer(root: Node, p: Params): Node {
    val scrollables = iterNodes(root).filter { it.scrollable }.toList()
    if (scrollables.isEmpty()) return root
    var main = firstMaxBy(scrollables) { it.area }
    while (true) {
        val current = main
        val nested = iterNodes(current)
            .filter { it !== current && it.scrollable && it.area >= p.nestRatio * current.area }
            .toList()
        if (nested.isEmpty()) return current
        main = firstMaxBy(nested) { it.area }
    }
}

/** Direct children of [main] in overlap reading order, unwrapping a single-child SCROLL wrapper. */
fun contentRows(main: Node, p: Params): List<Node> {
    var rows: List<Node> = main.children
    if (p.unwrapScroll && main.type == "SCROLL" && rows.size == 1) {
        rows = rows[0].children
    }
    return sortedReadingOverlap(rows, p.sameLineOverlap)
}

internal fun contained(s: String, haystacks: List<String>, p: Params): Boolean {
    if (s.codePointCount(0, s.length) < p.minDedupeLen) return false
    return haystacks.any { h ->
        var i = h.indexOf(s)
        var found = false
        while (i >= 0 && !found) {
            val end = i + s.length
            val freeBefore = i == 0 || !isPythonWordChar(h.codePointBefore(i))
            val freeAfter = end == h.length || !isPythonWordChar(h.codePointAt(end))
            found = freeBefore && freeAfter
            i = h.indexOf(s, i + 1)
        }
        found
    }
}

/** Cleaned (text, desc); drops desc == text and ancestor-contained duplicates. */
fun nodeLabel(n: Node, ancText: List<String>, ancAny: List<String>, p: Params): Pair<String?, String?> {
    var text = clean(n.text)
    var desc = clean(n.desc)
    if (desc == text) desc = null
    if (p.substringDedupe) {
        if (text != null && contained(text, ancText, p)) text = null
        if (desc != null && contained(desc, ancAny, p)) desc = null
    }
    return text to desc
}

fun hasLabel(node: Node): Boolean = iterNodes(node).any { clean(it.text) != null || clean(it.desc) != null }
