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
