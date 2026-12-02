package de.mimuc.senseeverything.contentextraction

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Unicode whitespace, word-boundary substring deduplication, and postprocess semantics. */
class PythonSemanticsTest {
    private val p = Params()

    @Test
    fun cleanUsesUnicodeWhitespace() {
        assertEquals("a b c", clean("\u00a0 a\u00a0\u00a0b\u2007c\u001c\n"))
        assertEquals("\u200b", clean("\u200b"))
        assertNull(clean(" \t "))
        assertNull(clean(null))
    }

    @Test
    fun dedupeLengthCountsCodePoints() {
        assertFalse(contained("😀😀", listOf("x 😀😀 y"), p))
        assertFalse(contained("ab", listOf("ab"), p))
    }

    @Test
    fun dedupeWordBoundariesFollowUnicodeWordChars() {
        assertFalse(contained("abc", listOf("𝐀abc"), p))
        assertTrue(contained("abc", listOf("😀abc"), p))
        assertFalse(contained("Mehr", listOf("Mehr²"), p))
        assertTrue(contained("Mehr", listOf("Mehr."), p))
        assertTrue(contained("abc", listOf("xabc abc"), p))
        assertFalse(contained("abc", listOf("xabcx"), p))
    }

    @Test
    fun postprocessDropsItemsWithoutContent() {
        fun item(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject
        val filler = item("""{"content_type": "other", "username": null, "caption": null, "additional_metadata": {}}""")
        val zeroLikes = item("""{"content_type": "post", "username": null, "like_count": 0}""")
        val emptyCaption = item("""{"content_type": "post", "caption": ""}""")
        assertEquals(listOf(zeroLikes), postprocess(listOf(filler, zeroLikes, emptyCaption)))
    }
}
