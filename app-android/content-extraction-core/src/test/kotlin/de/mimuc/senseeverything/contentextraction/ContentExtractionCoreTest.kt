package de.mimuc.senseeverything.contentextraction

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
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
                "_segment" to JsonPrimitive(0)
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
        assertEquals(JsonPrimitive(0), norm["_segment"])
    }

    @Test
    fun strictSchemaDisallowsAdditionalPropertiesOnRootAndItem() {
        val root = Json.parseToJsonElement(STRICT_RESPONSE_SCHEMA_JSON).jsonObject
        assertFalse(root.getValue("additionalProperties").jsonPrimitive.boolean)
        val item = root.getValue("properties").jsonObject.getValue("items").jsonObject.getValue("items").jsonObject
        assertFalse(item.getValue("additionalProperties").jsonPrimitive.boolean)
    }

    @Test
    fun buildPromptPrefixAppendsOptionalPackageHint() {
        val base = buildPromptPrefix("com.instagram.android", null)
        val withHint = buildPromptPrefix("com.instagram.android", "Custom note: Reels are short videos.")
        assertTrue(withHint.startsWith(base))
        assertTrue(withHint.contains("Custom note: Reels are short videos."))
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
    fun sortedReadingOverlapKeepsSlightlyMisalignedActionBarInLeftToRightOrder() {
        val like = Node(1, "BUTTON", null, "Gefällt mir", x = 0.03, y = 0.686, w = 0.06, h = 0.05)
        val count = Node(2, "BUTTON", "2.393", null, x = 0.10, y = 0.686, w = 0.12, h = 0.05)
        val save = Node(3, "BUTTON", null, "Speichern", x = 0.88, y = 0.684, w = 0.10, h = 0.05)
        val ordered = sortedReadingOverlap(listOf(save, count, like), sameLineOverlap = 0.5)
        assertEquals(listOf(1, 2, 3), ordered.map { it.id })
    }

    @Test
    fun cleanupItemHoistsMisfiledMetadataDeduplicatesDisplayNameAndCleansCaption() {
        val raw = normalizeItem(
            JsonObject(
                mapOf(
                    "content_type" to JsonPrimitive("post"),
                    "username" to JsonPrimitive("@ronensteinke"),
                    "display_name" to JsonPrimitive("ronensteinke"),
                    "caption" to JsonPrimitive("ronensteinke Hufeisen der Engstirnig… mehr"),
                    "additional_metadata" to JsonObject(
                        mapOf(
                            "like_count" to JsonPrimitive(224),
                            "comment_count" to JsonPrimitive(8),
                            "is_advertisement" to JsonPrimitive(true),
                            "audio" to JsonPrimitive("SQUID · printer"),
                            "location" to JsonNull
                        )
                    )
                )
            )
        )
        val cleaned = cleanupItem(raw)
        assertEquals(JsonPrimitive("ronensteinke"), cleaned["username"])
        assertEquals(JsonNull, cleaned["display_name"])
        assertEquals(JsonPrimitive("Hufeisen der Engstirnig"), cleaned["caption"])
        assertEquals(JsonPrimitive(true), cleaned["caption_truncated"])
        assertEquals(JsonPrimitive(224), cleaned["like_count"])
        assertEquals(JsonPrimitive(8), cleaned["comment_count"])
        assertEquals(JsonPrimitive(true), cleaned["is_advertisement"])
        assertEquals(mapOf("audio" to JsonPrimitive("SQUID · printer")), cleaned["additional_metadata"]!!.jsonObject)

        val nullCapTrunc = normalizeItem(
            JsonObject(
                mapOf(
                    "content_type" to JsonPrimitive("story_tray_profile"),
                    "username" to JsonPrimitive("yappersuper"),
                    "caption_truncated" to JsonPrimitive(true)
                )
            )
        )
        assertEquals(JsonPrimitive(false), cleanupItem(nullCapTrunc)["caption_truncated"])
    }

    @Test
    fun structuredMarkupPrunesWrappersInlinesActionBarsSeparatesChromeAndReturnsNullWhenEmpty() {
        val emptyRoot = Node(0, "CONTAINER", null, null, 0.0, 0.0, 1.0, 1.0)
        assertNull(planCall(emptyRoot, "com.instagram.android"))

        val root = Node(0, "CONTAINER", null, null, 0.0, 0.0, 1.0, 1.0)
        val list = Node(1, "LIST", null, null, 0.0, 0.0, 1.0, 0.9, scrollable = true)
        val nav = Node(2, "BUTTON", null, "Home", 0.0, 0.9, 0.2, 0.1)
        val topRow = Node(4, "CONTAINER", null, null, 0.0, 0.0, 1.0, 0.35)
        val wrapper = Node(5, "CONTAINER", null, null, 0.0, 0.0, 1.0, 0.35)
        val media = Node(6, "UNKNOWN", null, "Foto von Anna, Gefällt 10 Mal", 0.0, 0.0, 1.0, 0.35)
        wrapper.children.add(media)
        topRow.children.add(wrapper)

        val bar = Node(7, "CONTAINER", null, null, 0.0, 0.5, 1.0, 0.06)
        bar.children.addAll(
            listOf(
                Node(8, "BUTTON", null, "Gefällt mir", 0.03, 0.5, 0.06, 0.05),
                Node(9, "BUTTON", "224", null, 0.10, 0.5, 0.10, 0.05),
                Node(10, "BUTTON", null, "Kommentieren", 0.30, 0.5, 0.06, 0.05),
                Node(11, "BUTTON", "8", null, 0.37, 0.5, 0.05, 0.05)
            )
        )
        list.children.addAll(listOf(topRow, bar))
        root.children.addAll(listOf(list, nav))

        val planned = planCall(root, "com.instagram.android")
        assertNotNull(planned)
        assertTrue(planned!!.body.contains("<chrome>"))
        assertTrue(planned.body.contains("<btn desc=\"Home\"/>"))
        assertTrue(planned.body.contains("<media clipped=\"top\" desc=\"Foto von Anna, Gefällt 10 Mal\"/>"))
        assertTrue(planned.body.contains("<box><btn desc=\"Gefällt mir\"/> <btn>224</btn> <btn desc=\"Kommentieren\"/> <btn>8</btn></box>"))
    }
}
