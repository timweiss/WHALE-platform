package de.mimuc.senseeverything.contentextraction

import kotlin.math.abs

/*
 * Pruned structured whole-screen XML serializer (v2-xml).
 *
 * Keeps container boundaries, compact node role tags (<box>, <list>, <btn>, <text>, <img>, <media>,
 * <input>), inline horizontal rows (action bars, nav bars, headers), and edge-clipping attributes
 * while pruning empty subtrees, dropping desc==text / ancestor-duplicated spans, and collapsing
 * bare single-child wrapper containers.
 */

private class PrunedNode(
    val tag: String,
    val text: String?,
    val desc: String?,
    val clipped: String?,
    val y: Double,
    val bottom: Double,
    val children: List<PrunedNode>
)

private val COLLAPSIBLE_TYPES = setOf("CONTAINER", "SCROLL", "UNKNOWN")

private fun touchesTop(n: Node, main: Node, p: Params): Boolean = n.y <= main.y + p.edgeEps
private fun touchesBottom(n: Node, main: Node, p: Params): Boolean = n.bottom >= main.bottom - p.edgeEps

private fun compactTag(node: Node, text: String?, desc: String?, p: Params): String = when {
    node.type == "LIST" -> "list"
    node.type == "BUTTON" -> "btn"
    node.type == "TEXT" -> "text"
    node.type == "IMAGE" -> "img"
    node.type == "INPUT" -> "input"
    text == null && desc != null && node.area >= p.mediaMinArea -> "media"
    else -> "box"
}

private fun escapeXmlText(s: String): String {
    if (!s.any { it == '&' || it == '<' || it == '>' }) return s
    val sb = StringBuilder(s.length + 8)
    for (c in s) {
        when (c) {
            '&' -> sb.append("&amp;")
            '<' -> sb.append("&lt;")
            '>' -> sb.append("&gt;")
            else -> sb.append(c)
        }
    }
    return sb.toString()
}

private fun escapeXmlAttr(s: String): String {
    if (!s.any { it == '&' || it == '<' || it == '>' || it == '"' }) return s
    val sb = StringBuilder(s.length + 8)
    for (c in s) {
        when (c) {
            '&' -> sb.append("&amp;")
            '<' -> sb.append("&lt;")
            '>' -> sb.append("&gt;")
            '"' -> sb.append("&quot;")
            else -> sb.append(c)
        }
    }
    return sb.toString()
}

private fun pruneSubtree(
    node: Node,
    p: Params,
    skip: Set<Int> = emptySet(),
    ancText: List<String> = emptyList(),
    ancAny: List<String> = emptyList(),
    clippedAttr: String? = null
): PrunedNode? {
    if (node.id in skip) return null
    val (text, desc) = nodeLabel(node, ancText, ancAny, p)
    val rawText = clean(node.text)
    val rawDesc = clean(node.desc)
    val childAncText = if (rawText != null) ancText + rawText else ancText
    val childAncAny = ancAny + listOfNotNull(rawText, rawDesc)

    val ordered = sortedReadingOverlap(node.children, p.sameLineOverlap)
    val kids = ordered.mapNotNull { pruneSubtree(it, p, skip, childAncText, childAncAny) }

    if (text == null && desc == null) {
        if (kids.isEmpty()) return null
        if (kids.size == 1 && node.type in COLLAPSIBLE_TYPES) {
            val child = kids[0]
            return if (clippedAttr != null && child.clipped == null) {
                PrunedNode(child.tag, child.text, child.desc, clippedAttr, child.y, child.bottom, child.children)
            } else {
                child
            }
        }
    }
    return PrunedNode(
        tag = compactTag(node, text, desc, p),
        text = text,
        desc = desc,
        clipped = clippedAttr,
        y = node.y,
        bottom = node.bottom,
        children = kids
    )
}

private fun formatInlineLeaf(node: PrunedNode): String {
    val head = buildString {
        append(node.tag)
        if (node.clipped != null) append(" clipped=\"").append(node.clipped).append('"')
        if (node.desc != null) append(" desc=\"").append(escapeXmlAttr(node.desc)).append('"')
    }
    return if (node.text != null) "<$head>${escapeXmlText(node.text)}</${node.tag}>" else "<$head/>"
}

private fun canInlineRow(node: PrunedNode, sameLineOverlap: Double): Boolean {
    if (node.text != null || node.desc != null || node.children.size < 2 || node.tag == "list") return false
    fun isShallow(n: PrunedNode, depthLeft: Int): Boolean =
        n.children.isEmpty() || (depthLeft > 0 && n.text == null && n.desc == null && n.children.all { isShallow(it, depthLeft - 1) })
    if (!node.children.all { isShallow(it, 1) }) return false
    val first = node.children.first()
    val firstH = first.bottom - first.y
    return node.children.drop(1).all { c ->
        val h = c.bottom - c.y
        val minH = minOf(firstH, h)
        val overlap = minOf(first.bottom, c.bottom) - maxOf(first.y, c.y)
        if (minH <= 0.0) abs(c.y - first.y) <= 0.01 else overlap >= sameLineOverlap * minH
    }
}

private fun renderInline(node: PrunedNode): String {
    if (node.children.isEmpty()) return formatInlineLeaf(node)
    val head = buildString {
        append(node.tag)
        if (node.clipped != null) append(" clipped=\"").append(node.clipped).append('"')
        if (node.desc != null) append(" desc=\"").append(escapeXmlAttr(node.desc)).append('"')
    }
    return "<$head>${node.children.joinToString(" ") { renderInline(it) }}</${node.tag}>"
}

private fun renderPruned(node: PrunedNode, depth: Int, out: MutableList<String>, sameLineOverlap: Double) {
    val pad = " ".repeat(depth)
    if (node.children.isEmpty()) {
        out.add("$pad${formatInlineLeaf(node)}")
        return
    }
    if (canInlineRow(node, sameLineOverlap)) {
        val inlined = renderInline(node)
        if (inlined.length <= 280) {
            out.add("$pad$inlined")
            return
        }
    }
    val head = buildString {
        append(node.tag)
        if (node.clipped != null) append(" clipped=\"").append(node.clipped).append('"')
        if (node.desc != null) append(" desc=\"").append(escapeXmlAttr(node.desc)).append('"')
    }
    out.add("$pad<$head>")
    if (node.text != null) {
        out.add("$pad ${escapeXmlText(node.text)}")
    }
    for (kid in node.children) {
        renderPruned(kid, depth + 1, out, sameLineOverlap)
    }
    out.add("$pad</${node.tag}>")
}

private fun rowClipAttr(row: Node, main: Node, p: Params): String? {
    // Only mark edge clipping on scrollable LIST rows that are partial (< 85% viewport height),
    // avoiding false positives on full-screen Reel/Story pager pages.
    if (main.type != "LIST" || row.h >= 0.85) return null
    val top = touchesTop(row, main, p)
    val bot = touchesBottom(row, main, p)
    return when {
        top && bot -> "top,bottom"
        top -> "top"
        bot -> "bottom"
        else -> null
    }
}

/**
 * Renders the whole screen as compact, pruned inline-row XML split into `<chrome>` and `<content>`.
 * Returns `null` when `<content>` has no labelled nodes (so empty screens make 0 model calls).
 */
fun serializeStructuredMarkup(
    root: Node,
    p: Params = Params(),
    includeChrome: Boolean = true
): String? {
    var main = findMainContainer(root, p)
    val mainFallback = p.emptyMainFallback && main !== root && !hasLabel(main) && hasLabel(root)
    if (mainFallback) main = root

    val rows = contentRows(main, p)
    val contentChildren = if (rows.isNotEmpty()) {
        rows.mapNotNull { row -> pruneSubtree(row, p, clippedAttr = rowClipAttr(row, main, p)) }
    } else {
        listOfNotNull(pruneSubtree(main, p))
    }
    if (contentChildren.isEmpty()) return null

    val out = mutableListOf<String>()
    if (includeChrome && main !== root) {
        val chromeTree = pruneSubtree(root, p, skip = setOf(main.id))
        if (chromeTree != null) {
            out.add("<chrome>")
            renderPruned(chromeTree, 1, out, p.sameLineOverlap)
            out.add("</chrome>")
        }
    }
    out.add("<content>")
    for (child in contentChildren) {
        renderPruned(child, 1, out, p.sameLineOverlap)
    }
    out.add("</content>")
    return out.joinToString("\n")
}
