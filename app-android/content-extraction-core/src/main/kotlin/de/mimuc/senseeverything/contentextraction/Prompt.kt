package de.mimuc.senseeverything.contentextraction

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.security.MessageDigest

/*
 * Prompts, JSON schemas, and hint rendering for content extraction.
 *
 * The v1 strings are verbatim ports of ba-auswertung prompt.py (D / rows / v1, frozen 2026-11-18)
 * so existing device parity tests stay byte-identical.
 *
 * The v2 profiles add speed levers for on-device throughput:
 * - V2_SPARSE: keeps v1 rules/hints, makes non-essential output fields optional (omitting
 *   null/false/empty cuts decode tokens ~55–65%, backfilled by normalizeItem()).
 * - V2_COMPACT: tightens rules, format, and glossary/anchors (~50–65% fewer prefill tokens) +
 *   sparse output schema.
 */

const val RULES_VERSION = "v1"

/**
 * Removes UTF-16 surrogates (supplementary Unicode code points > U+FFFF, mostly emojis such as
 * 🫶, 🔥, 😂) before passing a prompt to LiteRT-LM 0.20.0's JNI layer.
 *
 * LiteRT-LM 0.20.0's native `nativeSendMessageAsync` reads the serialized message via JNI
 * `GetStringUTFChars()` (Modified UTF-8 / CESU-8) and hands it directly to `nlohmann::json::parse`
 * without exception handling, causing an immediate native `SIGABRT` on any supplementary code point.
 * All BMP characters (ASCII, German umlauts, punctuation, „“ … ·) pass through unchanged.
 */
fun sanitizeForLiteRtJni(text: String): String {
    if (text.none { it.isSurrogate() }) return text
    val out = StringBuilder(text.length)
    for (ch in text) {
        if (!ch.isSurrogate()) out.append(ch)
    }
    return out.toString()
}

enum class PromptStyle(val id: String) {
    V1("v1"),
    V2_SPARSE("v2-sparse"),
    V2_COMPACT("v2-compact")
}

data class ExtractionProfile(
    val style: PromptStyle = PromptStyle.V1,
    val sparseOutput: Boolean = style != PromptStyle.V1,
    val includeChrome: Boolean = true,
    val compactHints: Boolean = style == PromptStyle.V2_COMPACT,
    val includeHintExample: Boolean = true,
    val wholeScreen: Boolean = false,
    val dropAdditionalMetadata: Boolean = false
) {
    val responseSchemaJson: String
        get() = when {
            sparseOutput -> SPARSE_RESPONSE_SCHEMA_JSON
            dropAdditionalMetadata -> STRICT_NOMETA_RESPONSE_SCHEMA_JSON
            else -> STRICT_RESPONSE_SCHEMA_JSON
        }

    val label: String
        get() = buildList {
            add(style.id)
            if (!sparseOutput && style != PromptStyle.V1) add("full")
            if (wholeScreen) add("whole")
            if (dropAdditionalMetadata) add("nometa")
            if (!includeChrome) add("nochrome")
            if (compactHints && style != PromptStyle.V2_COMPACT) add("compacthints")
            if (!includeHintExample) add("noex")
        }.joinToString("_")
}

/** RULES_V1 formatted with the app package (the template's {{ }} are already single braces). */
fun rulesV1(app: String): String = """You extract social media content items from one Android screen of the app $app.

Output: JSON {"items": [...]} with one object per content item, top to bottom. If there is no content, output {"items": []}.

Rules:
1. One post is one item. Its header, media, buttons, caption and date belong to the same item.
2. Navigation bars, tabs, toolbars, search fields and your own story button are not items.
3. username is the account handle: no spaces, usually lowercase, may contain "." and "_". A name with spaces or capital letters is display_name.
4. caption is the text the author wrote. Remove the leading username. If it ends with "…", "... mehr" or "more", remove that and set caption_truncated true.
5. A description of an image or video (for example "Photo 1 of 3 by …") is never the caption.
6. Counts are integers. Expand abbreviations: "12,5 Tsd." = 12500, "1,2 Mio." = 1200000, "1.032" = 1032. A number right after an icon (like, comment, share, save) is that icon's count. Prefer an exact number from a description over an abbreviated one.
7. is_advertisement is true if the item shows "Anzeige", "Gesponsert", "Sponsored", "Bezahlte Werbepartnerschaft" or a call-to-action button such as "Mehr dazu", "Registrieren", "Jetzt kaufen".
8. post_date is copied as written, e.g. "Vor 2 Tagen" or "16. September".
9. incomplete is true if the item is cut off at the screen edge.
10. content_type: post = photo or carousel; video = video in a feed; reel = full-screen short video; story; story_tray_profile = an account avatar in the story row; profile = a profile header; suggested_profile = a suggested account card; comment; chat_message; other.
11. Use null for anything not shown. Put other useful facts (repost count, location, audio, hashtags) into additional_metadata.
"""

fun rulesV2Sparse(app: String): String =
    rulesV1(app).replace(
        "11. Use null for anything not shown. Put other useful facts (repost count, location, audio, hashtags) into additional_metadata.",
        "11. Omit any field that is null, false, or empty. Put other useful facts (repost count, location, audio, hashtags) into additional_metadata."
    )

/** Compact v2 rules (~55% fewer tokens than v1) keeping all semantic rules intact. */
fun rulesV2Compact(app: String, sparseOutput: Boolean = true): String {
    val nullRule = if (sparseOutput) {
        "Omit any field that is null, false, or empty."
    } else {
        "Use null for anything not shown."
    }
    return """Extract social media content items from one Android screen of $app as JSON {"items": [...]} (top to bottom; [] if none).
$nullRule
Rules:
- One post (header, media, buttons, caption, date) = one item. Ignore nav bars, tabs, toolbars, search, and own story button.
- username: handle (no spaces, lowercase, may have . or _). display_name: name with spaces/capitals.
- caption: author text without leading username; if ending with "…"/"... mehr"/"more", strip it and set caption_truncated: true. Image/video descriptions ("Photo 1 of 3 by …") are never caption.
- Counts are integers ("12,5 Tsd."=12500, "1,2 Mio."=1200000, "1.032"=1032); prefer exact counts from descriptions over abbreviated ones.
- is_advertisement: true for "Anzeige", "Gesponsert", "Sponsored", "Bezahlte Werbepartnerschaft", or CTA ("Mehr dazu", "Registrieren", "Jetzt kaufen").
- post_date: copy verbatim (e.g. "Vor 2 Tagen"). incomplete: true if clipped at screen edge.
- content_type: post|video|reel|story|story_tray_profile|profile|suggested_profile|comment|chat_message|other.
- Extra facts (repost_count, location, audio, hashtags) go into additional_metadata.
"""
}

const val FORMAT_LINES = """Input format:
- Each numbered line is one element on screen. Plain text is visible text. "desc:" is an accessibility description of the element. "media:" is the description of a large image or video.
- " · " separates elements shown side by side on the same line.
- SCREEN CHROME lists navigation and toolbars. Never extract items from it.
- CONTENT holds the content. "--- segment" lines separate parts that probably belong to different items.
- [clipped top] / [clipped bottom] mark content cut off by the screen edge.
"""

const val FORMAT_SEGMENT_V1 = """The CONTENT below is ONE segment of the screen. It usually holds one item or a part of one; output an empty list if it holds no content.
"""

const val FORMAT_V2_COMPACT = """Format: numbered lines (" · " = same visual row, "desc:" = a11y label, [clipped top/bottom] = cut off). Ignore SCREEN CHROME. CONTENT shows one segment (usually one item, or [] if no content).
"""

/** RESPONSE_SCHEMA as the harness sends it (json.dumps), for parity tests. */
const val RESPONSE_SCHEMA_JSON = """{"type": "object", "properties": {"items": {"type": "array", "items": {"type": "object", "properties": {"content_type": {"type": "string", "enum": ["post", "video", "reel", "story", "story_tray_profile", "profile", "suggested_profile", "comment", "chat_message", "other"]}, "username": {"type": ["string", "null"]}, "display_name": {"type": ["string", "null"]}, "caption": {"type": ["string", "null"]}, "caption_truncated": {"type": "boolean"}, "is_advertisement": {"type": "boolean"}, "like_count": {"type": ["integer", "null"]}, "comment_count": {"type": ["integer", "null"]}, "share_count": {"type": ["integer", "null"]}, "bookmark_count": {"type": ["integer", "null"]}, "post_date": {"type": ["string", "null"]}, "incomplete": {"type": "boolean"}, "additional_metadata": {"type": "object"}}, "required": ["content_type", "username", "display_name", "caption", "caption_truncated", "is_advertisement", "like_count", "comment_count", "share_count", "bookmark_count", "post_date", "incomplete", "additional_metadata"]}}}, "required": ["items"]}"""

/**
 * Same schema as [RESPONSE_SCHEMA_JSON] plus `"additionalProperties": false` on the root and item
 * objects (leaving `additional_metadata` open). Without it, LiteRT-LM's LLGuidance grammar allows
 * a comma after `"items": [...]`, after which `}` is forbidden and greedy decoding can lock into
 * an infinite `\n    ` whitespace loop.
 */
const val STRICT_RESPONSE_SCHEMA_JSON = """{"type": "object", "properties": {"items": {"type": "array", "items": {"type": "object", "properties": {"content_type": {"type": "string", "enum": ["post", "video", "reel", "story", "story_tray_profile", "profile", "suggested_profile", "comment", "chat_message", "other"]}, "username": {"type": ["string", "null"]}, "display_name": {"type": ["string", "null"]}, "caption": {"type": ["string", "null"]}, "caption_truncated": {"type": "boolean"}, "is_advertisement": {"type": "boolean"}, "like_count": {"type": ["integer", "null"]}, "comment_count": {"type": ["integer", "null"]}, "share_count": {"type": ["integer", "null"]}, "bookmark_count": {"type": ["integer", "null"]}, "post_date": {"type": ["string", "null"]}, "incomplete": {"type": "boolean"}, "additional_metadata": {"type": "object"}}, "required": ["content_type", "username", "display_name", "caption", "caption_truncated", "is_advertisement", "like_count", "comment_count", "share_count", "bookmark_count", "post_date", "incomplete", "additional_metadata"], "additionalProperties": false}}}, "required": ["items"], "additionalProperties": false}"""

/** Same as [STRICT_RESPONSE_SCHEMA_JSON] without the open `additional_metadata` object (12 required fields). */
const val STRICT_NOMETA_RESPONSE_SCHEMA_JSON = """{"type": "object", "properties": {"items": {"type": "array", "items": {"type": "object", "properties": {"content_type": {"type": "string", "enum": ["post", "video", "reel", "story", "story_tray_profile", "profile", "suggested_profile", "comment", "chat_message", "other"]}, "username": {"type": ["string", "null"]}, "display_name": {"type": ["string", "null"]}, "caption": {"type": ["string", "null"]}, "caption_truncated": {"type": "boolean"}, "is_advertisement": {"type": "boolean"}, "like_count": {"type": ["integer", "null"]}, "comment_count": {"type": ["integer", "null"]}, "share_count": {"type": ["integer", "null"]}, "bookmark_count": {"type": ["integer", "null"]}, "post_date": {"type": ["string", "null"]}, "incomplete": {"type": "boolean"}}, "required": ["content_type", "username", "display_name", "caption", "caption_truncated", "is_advertisement", "like_count", "comment_count", "share_count", "bookmark_count", "post_date", "incomplete"], "additionalProperties": false}}}, "required": ["items"], "additionalProperties": false}"""

/**
 * Sparse v2 schema: only `content_type` is required on each item; all other fields are optional
 * and non-null when present. Cuts typical 1-item decode from ~126 tokens to ~40–55 tokens;
 * [normalizeItem] restores canonical defaults afterwards.
 */
const val SPARSE_RESPONSE_SCHEMA_JSON = """{"type": "object", "properties": {"items": {"type": "array", "items": {"type": "object", "properties": {"content_type": {"type": "string", "enum": ["post", "video", "reel", "story", "story_tray_profile", "profile", "suggested_profile", "comment", "chat_message", "other"]}, "username": {"type": "string"}, "display_name": {"type": "string"}, "caption": {"type": "string"}, "caption_truncated": {"type": "boolean"}, "is_advertisement": {"type": "boolean"}, "like_count": {"type": "integer"}, "comment_count": {"type": "integer"}, "share_count": {"type": "integer"}, "bookmark_count": {"type": "integer"}, "post_date": {"type": "string"}, "incomplete": {"type": "boolean"}, "additional_metadata": {"type": "object"}}, "required": ["content_type"], "additionalProperties": false}}}, "required": ["items"], "additionalProperties": false}"""

/** The static prefix shared across every call for an app (rules + format + optional hint block). */
fun buildPromptPrefix(
    app: String,
    hintText: String?,
    style: PromptStyle = PromptStyle.V1,
    sparseOutput: Boolean = style != PromptStyle.V1,
    wholeScreen: Boolean = false
): String {
    val parts = when (style) {
        PromptStyle.V1 -> if (wholeScreen) {
            mutableListOf(rulesV1(app), FORMAT_LINES)
        } else {
            mutableListOf(rulesV1(app), FORMAT_LINES, FORMAT_SEGMENT_V1)
        }
        PromptStyle.V2_SPARSE -> mutableListOf(rulesV2Sparse(app), FORMAT_LINES, FORMAT_SEGMENT_V1)
        PromptStyle.V2_COMPACT -> mutableListOf(rulesV2Compact(app, sparseOutput = sparseOutput), FORMAT_V2_COMPACT)
    }
    if (!hintText.isNullOrEmpty()) parts.add(hintText)
    return parts.joinToString("\n")
}

/** build_prompt("D", app, body, hints_text, "v1"): the single user message for one call. */
fun buildPrompt(
    app: String,
    body: String,
    hintText: String?,
    style: PromptStyle = PromptStyle.V1
): String = "${buildPromptPrefix(app, hintText, style)}\n=== Screen ===\n$body"

/**
 * The harness's prompt template hash (run.py): sha256 of the prompt without its screen part, first
 * 12 hex digits. Equal hashes mean the same rules, format text and hint block; the frozen
 * configuration has 77ef662cfb1d (Instagram) and e0c612c224ad (TikTok).
 */
fun templateHash(prompt: String, body: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(prompt.replace(body, "").toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }.take(12)
}

/**
 * Renders a `hints/<package>.json` document (same JSON format as ba-auswertung) into either the
 * verbatim v1 hint block or a compact v2 hint block (with optional sparse worked example).
 */
fun renderHintJson(
    hintJsonText: String,
    p: Params = Params(),
    compact: Boolean = false,
    includeExample: Boolean = true,
    sparseExampleOutput: Boolean = false,
    externalExampleInput: String? = null
): String? {
    val doc = Json.parseToJsonElement(hintJsonText).jsonObject
    val glossary = doc["glossary"]?.jsonObject
    val anchors = doc["anchors"]?.jsonArray
    val example = doc["example"]?.jsonObject
    val lines = mutableListOf<String>()

    if (glossary != null && glossary.isNotEmpty()) {
        lines.add(if (compact) "App cues:" else "App-specific notes:")
        for ((k, v) in glossary) {
            val valText = v.jsonPrimitive.content
            if (compact) {
                lines.add("- $k => $valText")
            } else {
                lines.add("- \"$k\" -> $valText")
            }
        }
    }
    if (anchors != null && anchors.isNotEmpty()) {
        for (a in anchors) {
            lines.add("- ${a.jsonPrimitive.content}")
        }
    }
    if (includeExample && example != null) {
        val exInput = externalExampleInput ?: example["entries"]?.jsonArray?.let { arr ->
            val entries = arr.map { row ->
                val tuple = row.jsonArray
                Entry(
                    text = tuple[0].jsonPrimitive.contentOrNull,
                    desc = tuple[1].jsonPrimitive.contentOrNull,
                    x = tuple[2].jsonPrimitive.double,
                    y = tuple[3].jsonPrimitive.double,
                    w = tuple[4].jsonPrimitive.double,
                    h = tuple[5].jsonPrimitive.double
                )
            }
            val seg = Segment(
                entries = entries,
                clippedTop = example["clipped_top"]?.jsonPrimitive?.boolean ?: false,
                clippedBottom = example["clipped_bottom"]?.jsonPrimitive?.boolean ?: false,
                rowIds = emptyList()
            )
            serialize(Screen(SegmentationMode.ANCHOR, emptyList(), listOf(seg), -1, false, null, null, emptyList()), p)
        }
        val exOutputObj = example["output"]?.jsonObject
        if (exInput != null && exOutputObj != null) {
            val outObj = if (sparseExampleOutput) sparsifyExampleOutput(exOutputObj) else exOutputObj
            lines.add("")
            lines.add("Example input:")
            lines.add(exInput)
            lines.add("Example output:")
            lines.add(outObj.toString())
        }
    }
    return if (lines.isEmpty()) null else lines.joinToString("\n") + "\n"
}

private fun sparsifyExampleOutput(output: JsonObject): JsonObject {
    val items = output["items"]?.jsonArray ?: return output
    val sparseItems = JsonArray(items.map { el ->
        val obj = el.jsonObject
        JsonObject(obj.filter { (k, v) ->
            when {
                k == "content_type" -> true
                v is JsonNull -> false
                v is JsonPrimitive && v.booleanOrNull == false -> false
                v is JsonObject && v.isEmpty() -> false
                else -> true
            }
        })
    })
    return JsonObject(mapOf("items" to sparseItems))
}

/** One model call: a segment of the screen (with chrome) inside the full prompt. */
class PlannedCall(
    val segmentIndex: Int,
    /** the serialized screen part, as the harness's `body` */
    val body: String,
    val prompt: String,
    /** shared per-app prefix for KV-cache reuse (rules + format + hint block) */
    val prefix: String = "",
    /** per-segment suffix ("=== Screen ===\n<body>") */
    val userMessage: String = "=== Screen ===\n$body",
    /** lossless exact deduplication key (app, template hash, normalized segment lines, clip flags) */
    val dedupeKey: String = ""
) {
    val templateHash: String get() = templateHash(prompt, body)
}

class ScreenPlan(val screen: Screen, val calls: List<PlannedCall>)

/**
 * run.py's calls_for("D") + build_prompt: one call per segment, chrome included in each (unless
 * [profile.includeChrome] is false). A screen without content makes no call, the answer is known
 * to be no items.
 */
fun planCalls(
    root: Node,
    app: String,
    hintText: String?,
    p: Params = Params(),
    profile: ExtractionProfile = ExtractionProfile()
): ScreenPlan {
    val screen = buildScreen(root, p)
    val prefix = buildPromptPrefix(app, hintText, profile.style, profile.sparseOutput, profile.wholeScreen)
    val calls = if (profile.wholeScreen) {
        if (screen.segments.isEmpty()) {
            emptyList()
        } else {
            val body = serialize(screen, p, segmentIndices = null, includeChrome = profile.includeChrome)
            val userMessage = "=== Screen ===\n$body"
            val prompt = "$prefix\n$userMessage"
            val hash = templateHash(prompt, body)
            val dedupeKey = "$app|$hash|whole|$body"
            listOf(PlannedCall(0, body, prompt, prefix, userMessage, dedupeKey))
        }
    } else {
        screen.segments.indices.map { i ->
            val body = serialize(screen, p, setOf(i), includeChrome = profile.includeChrome)
            val userMessage = "=== Screen ===\n$body"
            val prompt = "$prefix\n$userMessage"
            val hash = templateHash(prompt, body)
            val dedupeKey = "$app|$hash|${segmentDedupeSignature(screen.segments[i], p)}"
            PlannedCall(i, body, prompt, prefix, userMessage, dedupeKey)
        }
    }
    return ScreenPlan(screen, calls)
}
