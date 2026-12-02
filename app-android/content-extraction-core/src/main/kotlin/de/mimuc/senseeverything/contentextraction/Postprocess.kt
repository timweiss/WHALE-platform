package de.mimuc.senseeverything.contentextraction

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/*
 * Port of postprocess.py: code-side clean-up of the model's items. The raw model output is kept
 * untouched in the transcript; this runs on top of it.
 */

/** An item needs at least one of these to say anything about the content. */
val CONTENT_FIELDS = listOf(
    "username", "display_name", "caption", "like_count", "comment_count",
    "share_count", "bookmark_count", "post_date"
)

private val CANONICAL_DEFAULTS = linkedMapOf(
    "content_type" to JsonPrimitive("other"),
    "username" to JsonNull,
    "display_name" to JsonNull,
    "caption" to JsonNull,
    "caption_truncated" to JsonPrimitive(false),
    "is_advertisement" to JsonPrimitive(false),
    "like_count" to JsonNull,
    "comment_count" to JsonNull,
    "share_count" to JsonNull,
    "bookmark_count" to JsonNull,
    "post_date" to JsonNull,
    "incomplete" to JsonPrimitive(false),
    "additional_metadata" to JsonObject(emptyMap())
)

/**
 * Backfills optional fields omitted under sparse-output schemas so every downstream item has the
 * canonical 13 keys (preserving any extra keys such as `_segment`). Already-complete v1 items pass
 * through unchanged.
 */
fun normalizeItem(item: JsonObject): JsonObject {
    if (CANONICAL_DEFAULTS.keys.all { it in item }) return item
    val out = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>(CANONICAL_DEFAULTS.size + 2)
    for ((k, defaultVal) in CANONICAL_DEFAULTS) {
        out[k] = item[k] ?: defaultVal
    }
    for ((k, v) in item) {
        if (k !in out) out[k] = v
    }
    return JsonObject(out)
}

/** `item.get(k) not in (None, "")` for any content field: 0 and false count as content. */
fun hasContent(item: JsonObject): Boolean = CONTENT_FIELDS.any { k ->
    when (val v = item[k]) {
        null, JsonNull -> false
        is JsonPrimitive -> !(v.isString && v.content.isEmpty())
        else -> true
    }
}

/** Drop filler items (e.g. content_type "other" with every field null). */
fun postprocess(items: List<JsonObject>): List<JsonObject> = items.filter { hasContent(it) }

private val TRAILING_TRUNC_REGEX = Regex("""(\s*(?:…|\.\.\.)\s*)(?:(?:mehr|more|weniger)\s*)?$""", RegexOption.IGNORE_CASE)
private val TRAILING_MEHR_ONLY_REGEX = Regex("""\s+(?:mehr|more)\s*$""", RegexOption.IGNORE_CASE)

private val HOISTABLE_INT_FIELDS = setOf("like_count", "comment_count", "share_count", "bookmark_count")
private val HOISTABLE_STR_FIELDS = setOf("username", "display_name", "caption", "post_date")
private val HOISTABLE_BOOL_FIELDS = setOf("is_advertisement", "incomplete", "caption_truncated")

private fun normHandleKey(s: String): String =
    clean(s)?.trimStart('@')?.lowercase().orEmpty()

private fun isNullOrBlankEl(el: kotlinx.serialization.json.JsonElement?): Boolean = when (el) {
    null, JsonNull -> true
    is JsonPrimitive -> el.isString && el.content.isBlank()
    else -> false
}

/**
 * Deterministic field cleanup (Tier 1 & Tier 2 v2):
 * 1. Hoists any canonical top-level fields (`like_count`, `comment_count`, `share_count`,
 *    `bookmark_count`, `is_advertisement`, etc.) that the model misfiled inside
 *    `additional_metadata` (common under sparse schemas) when the top-level field is missing/null/false.
 * 2. Strips null values from `additional_metadata`.
 * 3. Strips leading `@` from `username` and nulls `display_name` when it duplicates `username`.
 * 4. Strips a leading `<username> ` prefix and trailing `…` / `… mehr` / `more` truncation markers
 *    from `caption` (setting `caption_truncated = true` when a truncation marker is stripped).
 */
fun cleanupItem(item: JsonObject): JsonObject {
    val out = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>(item.size)
    out.putAll(item)
    var changed = false

    // 1 & 2. Hoist misfiled canonical keys from additional_metadata and drop null metadata entries
    val metaObj = out["additional_metadata"] as? JsonObject
    if (metaObj != null && metaObj.isNotEmpty()) {
        val cleanedMeta = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>(metaObj.size)
        var metaChanged = false
        for ((k, v) in metaObj) {
            if (v is JsonNull) {
                metaChanged = true
                continue
            }
            if (k in HOISTABLE_INT_FIELDS && isNullOrBlankEl(out[k])) {
                val prim = v as? JsonPrimitive
                val asLong = prim?.content?.toLongOrNull()
                if (asLong != null) {
                    out[k] = JsonPrimitive(asLong)
                    metaChanged = true
                    changed = true
                    continue
                }
            } else if (k in HOISTABLE_STR_FIELDS && isNullOrBlankEl(out[k])) {
                val prim = v as? JsonPrimitive
                if (prim != null && prim.isString && prim.content.isNotBlank()) {
                    out[k] = prim
                    metaChanged = true
                    changed = true
                    continue
                }
            } else if (k in HOISTABLE_BOOL_FIELDS) {
                val curBool = (out[k] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: false
                val metaBool = (v as? JsonPrimitive)?.content?.toBooleanStrictOrNull()
                if (metaBool != null) {
                    if (!curBool && metaBool) {
                        out[k] = JsonPrimitive(true)
                        changed = true
                    }
                    metaChanged = true
                    continue
                }
            }
            cleanedMeta[k] = v
        }
        if (metaChanged) {
            out["additional_metadata"] = JsonObject(cleanedMeta)
            changed = true
        }
    }

    // 3. Clean username and deduplicate display_name == username
    val rawUser = (out["username"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    val rawDisp = (out["display_name"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    val cleanUser = rawUser?.let { clean(it)?.trimStart('@')?.ifEmpty { null } }
    if (rawUser != null && cleanUser != rawUser) {
        out["username"] = cleanUser?.let(::JsonPrimitive) ?: JsonNull
        changed = true
    }
    if (rawDisp != null && cleanUser != null && normHandleKey(rawDisp) == normHandleKey(cleanUser)) {
        out["display_name"] = JsonNull
        changed = true
    }

    // 4. Clean caption: strip leading "<username> " and trailing truncation markers
    val rawCap = (out["caption"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    if (rawCap != null) {
        var cap = rawCap.trim()
        if (cleanUser != null && cap.length > cleanUser.length + 1 &&
            cap.startsWith(cleanUser, ignoreCase = true) && cap[cleanUser.length].isWhitespace()
        ) {
            cap = cap.substring(cleanUser.length).trimStart()
        }
        var truncated = (out["caption_truncated"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: false
        val afterEllipsis = TRAILING_TRUNC_REGEX.replace(cap, "").trimEnd()
        if (afterEllipsis != cap) {
            cap = afterEllipsis
            truncated = true
        } else {
            val afterMehr = TRAILING_MEHR_ONLY_REGEX.replace(cap, "").trimEnd()
            if (afterMehr != cap) {
                cap = afterMehr
                truncated = true
            }
        }
        val newCapEl = if (cap.isEmpty()) JsonNull else JsonPrimitive(cap)
        if (newCapEl != out["caption"]) {
            out["caption"] = newCapEl
            changed = true
        }
        val curTrunc = (out["caption_truncated"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: false
        if (truncated && !curTrunc && newCapEl != JsonNull) {
            out["caption_truncated"] = JsonPrimitive(true)
            changed = true
        }
    }

    // 5. caption_truncated can never be true when caption is null/blank
    if (isNullOrBlankEl(out["caption"])) {
        val curTrunc = (out["caption_truncated"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: false
        if (curTrunc) {
            out["caption_truncated"] = JsonPrimitive(false)
            changed = true
        }
    }

    return if (changed) JsonObject(out) else item
}
