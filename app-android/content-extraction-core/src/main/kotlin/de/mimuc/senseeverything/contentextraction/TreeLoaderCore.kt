package de.mimuc.senseeverything.contentextraction

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/* Port of loader.py's to_tree: the skeleton node list (UITreeConsumer.buildSkeleton) as a tree. */

/** The fields of one skeleton node that the pipeline reads. */
class RawNode(
    val id: Int,
    val parentId: Int?,
    val type: String?,
    val text: String?,
    val contentDescription: String?,
    val relativeX: Double,
    val relativeY: Double,
    val relativeWidth: Double,
    val relativeHeight: Double,
    val scrollable: Boolean
)

private fun JsonObject.optStringOrNull(key: String): String? {
    val el = this[key] ?: return null
    val prim = el as? JsonPrimitive ?: return null
    return if (prim.isString) prim.content else prim.contentOrNull
}

/**
 * Reads the node list of a snapshot from a kotlinx.serialization [JsonArray] (used by the JVM
 * harness and shared core). Bounds are parsed from their decimal text into Double, matching the
 * Python harness exactly.
 */
fun rawNodesFromJsonArray(nodes: JsonArray): List<RawNode> = nodes.map { el ->
    val o = el.jsonObject
    RawNode(
        id = o.getValue("id").jsonPrimitive.int,
        parentId = o["parentId"]?.jsonPrimitive?.intOrNull,
        type = o.optStringOrNull("type"),
        text = o.optStringOrNull("text"),
        contentDescription = o.optStringOrNull("contentDescription"),
        relativeX = o.getValue("relativeX").jsonPrimitive.double,
        relativeY = o.getValue("relativeY").jsonPrimitive.double,
        relativeWidth = o.getValue("relativeWidth").jsonPrimitive.double,
        relativeHeight = o.getValue("relativeHeight").jsonPrimitive.double,
        scrollable = o["scrollable"]?.jsonPrimitive?.booleanOrNull ?: false
    )
}

/**
 * Ids are pre-order DFS (UITreeConsumer.buildSkeleton), so attaching in id order gives on-screen
 * child order. Nodes whose parent is missing (parentId -1 or null) become roots; several roots get
 * a synthetic full-screen parent with id -1.
 */
fun toTree(raw: List<RawNode>): Node {
    val nodes = raw.associate { r ->
        r.id to Node(
            id = r.id,
            type = r.type.takeUnless { it.isNullOrEmpty() } ?: "UNKNOWN",
            text = r.text,
            desc = r.contentDescription,
            x = r.relativeX,
            y = r.relativeY,
            w = r.relativeWidth,
            h = r.relativeHeight,
            scrollable = r.scrollable
        )
    }
    val roots = mutableListOf<Node>()
    for (r in raw.sortedBy { it.id }) {
        val parent = r.parentId?.let { nodes[it] }
        (parent?.children ?: roots).add(nodes.getValue(r.id))
    }
    if (roots.size == 1) return roots[0]
    return Node(id = -1, type = "CONTAINER", text = null, desc = null, x = 0.0, y = 0.0, w = 1.0, h = 1.0, children = roots)
}
