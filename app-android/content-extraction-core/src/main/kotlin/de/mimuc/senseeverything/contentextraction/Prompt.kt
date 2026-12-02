package de.mimuc.senseeverything.contentextraction

import java.security.MessageDigest

/*
 * Prompt, strict JSON schema, and single-call planner for on-device content extraction (v2-xml).
 *
 * Uses pruned inline-row whole-screen XML (0 calls for empty screens, 1 call otherwise) and
 * optionally appends a per-package hint block supplied via StudyConfig (`ContentExtractionPackage.hint`).
 */

const val RULES_VERSION = "v2-xml"
const val SEGMENTATION_MODE_XML = "xml"

/**
 * Removes UTF-16 surrogates (supplementary Unicode code points > U+FFFF, mostly emojis such as
 * 🫶, 🔥, 😂) before passing a prompt to LiteRT-LM 0.20.0's JNI layer.
 *
 * LiteRT-LM 0.20.0's native `nativeSendMessageAsync` reads the serialized message via JNI
 * `GetStringUTFChars()` (Modified UTF-8 / CESU-8) and hands it directly to `nlohmann::json::parse`
 * without exception handling, causing an immediate native `SIGABRT` on any supplementary code point.
 */
fun sanitizeForLiteRtJni(text: String): String {
    if (text.none { it.isSurrogate() }) return text
    val out = StringBuilder(text.length)
    for (ch in text) {
        if (!ch.isSurrogate()) out.append(ch)
    }
    return out.toString()
}

fun rulesV2Xml(app: String): String = """Extract every visible social media content item from one Android screen of $app as JSON {"items": [...]}, top to bottom (or {"items": []} if no content items are visible). Every item must have at least one non-null name, text, count, or date; never output empty all-null items.
Use null for missing top-level fields. Leave additional_metadata as {} unless an extra fact is explicitly shown on screen — never put null values inside additional_metadata.
Rules:
- One post/video/reel/story/comment/chat_message/story_tray_profile/suggested_profile/profile = one item. A post's header, media, action bar, caption, and date belong to the same item.
- Never extract: navigation bars, tabs, toolbars, search/input fields, account settings, emoji rows, own story creation button ("In Story posten"/"Your story"), share sheets, DM inbox chat lists (only extract chat_message inside an open conversation), or liker mentions ("X gefällt dieses Reel", "Gefällt X und weiteren").
- content_type: post (photo/carousel/community post) | video (video in a feed) | reel (full-screen short video or YouTube Short) | story (opened story) | story_tray_profile (one avatar in a horizontal story row at top of feed) | profile (profile header) | suggested_profile (suggested account card) | comment | chat_message (message in an open chat) | other (content cards such as notifications, mixes, or promos; never UI chrome).
- username: account handle without leading "@" (no spaces, usually lowercase, may contain . or _). Never invent underscores from a display name.
- display_name: human, channel, or brand name whenever shown on screen (e.g. from "Name folgen", "Foto von Name", or channel/author title). Never put audio/music tracks (e.g. "Artist · Song") or locations in display_name — put audio/location in additional_metadata.
- caption: author's post/comment text or video title. Strip leading username and trailing "…", "… mehr", or "more" (setting caption_truncated: true). Accessibility summaries ("Foto 1 von 5 von …", "Reel von …", "X hat am … gepostet", "Story von X, 0 von 27") are NEVER the caption.
- Counts (like_count, comment_count, share_count, bookmark_count) are exact integers ("12,5 Tsd."=12500, "1,2 Mio."=1200000, "1.032"=1032). A number right next to an icon (like, comment, share, save) in an action bar is that icon's count; prefer exact numbers from desc="..." over abbreviated ones.
- is_advertisement: true for "Anzeige", "Gesponsert", "Sponsored", "Bezahlte Werbepartnerschaft", or ad CTAs ("Mehr dazu", "Registrieren", "Jetzt kaufen").
- post_date: copy verbatim (e.g. "Vor 2 Tagen", "16. November"). incomplete: true if cut off at screen edge (clipped="top"/"bottom") or missing header/caption/footer.
- additional_metadata: only include extra facts explicitly visible (e.g. repost_count, audio, location, media_count, views, duration); leave {} if none.
"""

const val FORMAT_XML = """Format: pruned XML of one Android screen.
- <chrome> holds navigation/toolbars; never extract items from <chrome>.
- <content> holds visible screen content. Sibling blocks inside <content> or <list> are separate UI rows/cards/pages.
- Tags: <box>/<list> = containers, <btn> = button, <text> = visible text, <img> = icon/avatar, <media> = large photo/video. Plain text is visible text; desc="..." is an accessibility description; clipped="top"/"bottom" marks a row cut off at the screen edge.
"""

/**
 * Strict JSON schema with `"additionalProperties": false` on root and item objects (leaving
 * `additional_metadata` open). Prevents LiteRT-LM's LLGuidance grammar from allowing trailing
 * commas after `"items": [...]` that can trigger infinite whitespace loops.
 */
const val STRICT_RESPONSE_SCHEMA_JSON = """{"type": "object", "properties": {"items": {"type": "array", "items": {"type": "object", "properties": {"content_type": {"type": "string", "enum": ["post", "video", "reel", "story", "story_tray_profile", "profile", "suggested_profile", "comment", "chat_message", "other"]}, "username": {"type": ["string", "null"]}, "display_name": {"type": ["string", "null"]}, "caption": {"type": ["string", "null"]}, "caption_truncated": {"type": "boolean"}, "is_advertisement": {"type": "boolean"}, "like_count": {"type": ["integer", "null"]}, "comment_count": {"type": ["integer", "null"]}, "share_count": {"type": ["integer", "null"]}, "bookmark_count": {"type": ["integer", "null"]}, "post_date": {"type": ["string", "null"]}, "incomplete": {"type": "boolean"}, "additional_metadata": {"type": "object"}}, "required": ["content_type", "username", "display_name", "caption", "caption_truncated", "is_advertisement", "like_count", "comment_count", "share_count", "bookmark_count", "post_date", "incomplete", "additional_metadata"], "additionalProperties": false}}}, "required": ["items"], "additionalProperties": false}"""

/** Static prompt prefix shared across calls for an app (rules + format + optional per-package hint). */
fun buildPromptPrefix(app: String, hintText: String? = null): String {
    val parts = mutableListOf(rulesV2Xml(app), FORMAT_XML)
    val trimmedHint = hintText?.trim()
    if (!trimmedHint.isNullOrEmpty()) parts.add("$trimmedHint\n")
    return parts.joinToString("\n")
}

/** First 12 hex digits of SHA-256 of the static prompt prefix (excluding the screen body). */
fun templateHash(prompt: String, body: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(prompt.replace(body, "").toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }.take(12)
}

/** Planned single whole-screen model call. */
class PlannedCall(
    val body: String,
    val prompt: String,
    val prefix: String,
    val userMessage: String,
    val templateHash: String,
    val dedupeKey: String
)

/**
 * Plans the single whole-screen XML call for [root], or returns `null` when the screen has no
 * labelled content (known to have zero items, no model call needed).
 */
fun planCall(
    root: Node,
    app: String,
    hintText: String? = null,
    p: Params = Params()
): PlannedCall? {
    val body = serializeStructuredMarkup(root, p) ?: return null
    val prefix = buildPromptPrefix(app, hintText)
    val userMessage = "=== Screen ===\n$body"
    val prompt = "$prefix\n$userMessage"
    val hash = templateHash(prompt, body)
    val dedupeKey = "$app|$hash|xml|$body"
    return PlannedCall(body, prompt, prefix, userMessage, hash, dedupeKey)
}
