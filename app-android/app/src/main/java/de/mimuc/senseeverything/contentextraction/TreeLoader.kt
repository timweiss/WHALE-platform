package de.mimuc.senseeverything.contentextraction

import org.json.JSONArray
import org.json.JSONObject

/* Android / org.json bridge to TreeLoaderCore in :content-extraction-core. */

private fun JSONObject.optStringOrNull(key: String): String? = if (isNull(key)) null else getString(key)

/**
 * Reads the node list of a snapshot in the uploaded batch JSON (or a harness export) via org.json.
 * Bounds are parsed from their decimal text into Double, matching the harness exactly.
 */
fun rawNodesFromJson(nodes: JSONArray): List<RawNode> = (0 until nodes.length()).map { i ->
    val o = nodes.getJSONObject(i)
    RawNode(
        id = o.getInt("id"),
        parentId = if (o.isNull("parentId")) null else o.getInt("parentId"),
        type = o.optStringOrNull("type"),
        text = o.optStringOrNull("text"),
        contentDescription = o.optStringOrNull("contentDescription"),
        relativeX = o.getDouble("relativeX"),
        relativeY = o.getDouble("relativeY"),
        relativeWidth = o.getDouble("relativeWidth"),
        relativeHeight = o.getDouble("relativeHeight"),
        scrollable = o.optBoolean("scrollable", false)
    )
}
