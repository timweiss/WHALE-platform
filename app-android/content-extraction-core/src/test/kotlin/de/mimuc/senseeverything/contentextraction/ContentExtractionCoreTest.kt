package de.mimuc.senseeverything.contentextraction

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ContentExtractionCoreTest {

    @Test
    fun normalizeItemBackfillsMissingDefaultsAndPreservesExtraKeys() {
        val sparse = JsonObject(
            mapOf(
                "content_type" to JsonPrimitive("post"),
                "username" to JsonPrimitive("anna.k"),
                "like_count" to JsonPrimitive(42),
                "_segment" to JsonPrimitive(1)
            )
        )
        val norm = normalizeItem(sparse)
        assertEquals(JsonPrimitive("post"), norm["content_type"])
        assertEquals(JsonPrimitive("anna.k"), norm["username"])
        assertEquals(JsonNull, norm["display_name"])
        assertEquals(JsonNull, norm["caption"])
        assertEquals(JsonPrimitive(false), norm["caption_truncated"])
        assertEquals(JsonPrimitive(false), norm["is_advertisement"])
        assertEquals(JsonPrimitive(42), norm["like_count"])
        assertEquals(JsonNull, norm["comment_count"])
        assertEquals(JsonNull, norm["share_count"])
        assertEquals(JsonNull, norm["bookmark_count"])
        assertEquals(JsonNull, norm["post_date"])
        assertEquals(JsonPrimitive(false), norm["incomplete"])
        assertEquals(JsonObject(emptyMap()), norm["additional_metadata"])
        assertEquals(JsonPrimitive(1), norm["_segment"])
    }

    @Test
    fun sparseSchemaRequiresOnlyContentTypeAndDisallowsAdditionalProperties() {
        val root = Json.parseToJsonElement(SPARSE_RESPONSE_SCHEMA_JSON).jsonObject
        assertFalse(root.getValue("additionalProperties").jsonPrimitive.boolean)
        val item = root.getValue("properties").jsonObject.getValue("items").jsonObject.getValue("items").jsonObject
        assertFalse(item.getValue("additionalProperties").jsonPrimitive.boolean)
        assertEquals(listOf("content_type"), item.getValue("required").jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun v2CompactPromptIsSubstantiallyShorterThanV1() {
        val v1 = buildPromptPrefix("com.instagram.android", null, PromptStyle.V1)
        val v2 = buildPromptPrefix("com.instagram.android", null, PromptStyle.V2_COMPACT)
        assertTrue(v2.length < v1.length * 0.6, "expected v2 compact (${v2.length}) < 60% of v1 (${v1.length})")
    }

    @Test
    fun renderHintJsonSupportsSparseExampleAndNoExample() {
        val hintJson = """
            {
              "app": "com.instagram.android",
              "glossary": {"Gefällt mir": "like_count"},
              "anchors": ["Anchor A"],
              "example": {
                "entries": [["anna", null, 0.0, 0.1, 0.5, 0.05]],
                "clipped_top": false,
                "clipped_bottom": false,
                "output": {"items": [{
                  "content_type": "post", "username": "anna", "display_name": null,
                  "caption": null, "caption_truncated": false, "is_advertisement": false,
                  "like_count": 10, "comment_count": null, "share_count": null,
                  "bookmark_count": null, "post_date": null, "incomplete": false,
                  "additional_metadata": {}
                }]}
              }
            }
        """.trimIndent()

        val full = renderHintJson(hintJson, compact = false, includeExample = true, sparseExampleOutput = false)!!
        assertTrue(full.contains("\"display_name\":null"))
        val sparse = renderHintJson(hintJson, compact = true, includeExample = true, sparseExampleOutput = true)!!
        assertFalse(sparse.contains("display_name"))
        assertFalse(sparse.contains("is_advertisement"))
        assertTrue(sparse.contains("\"username\":\"anna\""))
        val noEx = renderHintJson(hintJson, compact = true, includeExample = false)!!
        assertFalse(noEx.contains("Example input:"))
    }

    @Test
    fun runawayLoopDetectorCatchesBothWhitespaceAndShortRepetitionCycles() {
        val ws = RunawayLoopDetector(maxConsecutiveWhitespace = 20)
        assertNull(ws.feedReason("{\"items\": []}"))
        assertNotNull(ws.feedReason("\n    ".repeat(4)))

        val rep = RunawayLoopDetector(minRepeatCount = 10, maxPeriodChars = 8)
        assertNull(rep.feedReason("{\"items\": [{\"username\": \"anna\"}]}"))
        assertNotNull(rep.feedReason("\", ".repeat(10)))
    }

    @Test
    fun sanitizeForLiteRtJniStripsSupplementaryEmojisAndKeepsBmpText() {
        assertEquals("Bergcafé „Hallo“ … ❄️", sanitizeForLiteRtJni("Bergcafé „Hallo“ … ❄️"))
        assertEquals("Wochenende ", sanitizeForLiteRtJni("Wochenende 🫶🏻🫵🏻"))
    }

    @Test
    fun planSessionContainmentPicksFullestUnclippedSegmentOverClippedSubsets() {
        val clippedIn = SegmentCandidate(
            id = 0, appPackage = "com.instagram.android", templateHash = "abc",
            dedupeKey = "k0", timestamp = 1_000, clipCount = 1,
            normalizedLines = setOf("anna.k", "Hello world")
        )
        val fullView = SegmentCandidate(
            id = 1, appPackage = "com.instagram.android", templateHash = "abc",
            dedupeKey = "k1", timestamp = 2_000, clipCount = 0,
            normalizedLines = setOf("anna.k", "Hello world", "Gefällt mir · 42", "Vor 1 Stunde")
        )
        val clippedOut = SegmentCandidate(
            id = 2, appPackage = "com.instagram.android", templateHash = "abc",
            dedupeKey = "k2", timestamp = 3_000, clipCount = 1,
            normalizedLines = setOf("Gefällt mir · 42", "Vor 1 Stunde")
        )
        val exactDupOfFull = SegmentCandidate(
            id = 3, appPackage = "com.instagram.android", templateHash = "abc",
            dedupeKey = "k1", timestamp = 4_000, clipCount = 0,
            normalizedLines = setOf("anna.k", "Hello world", "Gefällt mir · 42", "Vor 1 Stunde")
        )
        val otherPost = SegmentCandidate(
            id = 4, appPackage = "com.instagram.android", templateHash = "abc",
            dedupeKey = "k4", timestamp = 5_000, clipCount = 0,
            normalizedLines = setOf("bob", "Different post")
        )

        val contained = planSessionContainment(listOf(clippedIn, fullView, clippedOut, exactDupOfFull, otherPost))
        assertEquals(mapOf(0 to 1, 2 to 1), contained)
    }
}
