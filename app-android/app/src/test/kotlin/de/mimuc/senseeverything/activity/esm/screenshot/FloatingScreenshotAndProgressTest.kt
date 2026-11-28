package de.mimuc.senseeverything.activity.esm.screenshot

import de.mimuc.senseeverything.activity.esm.restoredStep
import de.mimuc.senseeverything.api.model.RadioGroupValue
import de.mimuc.senseeverything.api.model.ema.FullQuestionnaire
import de.mimuc.senseeverything.api.model.ema.fullQuestionnaireJson
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class FloatingScreenshotAndProgressTest {

    private fun ref(id: String) = ScreenshotReference(id, "com.example.app", 1_000L, File("$id.jpg"))

    @Test
    fun mergeRateableRatingsPrefillsMissingAndPreservesSaved() {
        val rateable = listOf(ref("a"), ref("b"), ref("c"))
        val savedA = mapOf(1 to RadioGroupValue(1, "q1", 2))

        // First open: nothing saved yet -> all rateable entries prefilled empty
        val initial = mergeRateableRatings(rateable, emptyMap())
        assertEquals(setOf("a", "b", "c"), initial.keys)
        assertTrue(initial.values.all { it.isEmpty() })

        // Reopen with partial progress -> saved rating preserved, remaining still empty
        val reopened = mergeRateableRatings(rateable, mapOf("a" to savedA))
        assertEquals(savedA, reopened["a"])
        assertEquals(emptyMap<Int, Any>(), reopened["b"])
        assertEquals(emptyMap<Int, Any>(), reopened["c"])
        assertEquals(1, nextUnratedIndex(rateable, reopened, from = 0))
    }

    @Test
    fun restoredStepRestoresValidOpenedPageAndFallsBackOtherwise() {
        val questionnaire = fullQuestionnaireJson.decodeFromString<FullQuestionnaire>(
            """
            {
              "questionnaire": {
                "name": "Rating",
                "id": 1,
                "version": 1,
                "studyId": 1,
                "enabled": true,
                "rules": null
              },
              "elements": [
                { "type": "text_view", "id": 1, "questionnaireId": 1, "name": "t1", "step": 1, "position": 1, "displayGroup": 0, "configuration": { "text": "Step 1" } },
                { "type": "text_view", "id": 2, "questionnaireId": 1, "name": "t2", "step": 2, "position": 1, "displayGroup": 0, "configuration": { "text": "Step 2" } },
                { "type": "text_view", "id": 3, "questionnaireId": 1, "name": "t3", "step": 3, "position": 1, "displayGroup": 0, "configuration": { "text": "Step 3" } }
              ],
              "triggers": []
            }
            """.trimIndent()
        )

        assertEquals(1, restoredStep(questionnaire, null))
        assertEquals(1, restoredStep(questionnaire, -1))
        assertEquals(1, restoredStep(questionnaire, 0))
        assertEquals(2, restoredStep(questionnaire, 2))
        assertEquals(3, restoredStep(questionnaire, 3))
        assertEquals(1, restoredStep(questionnaire, 99))
    }

    @Test
    fun floatingScreenshotStaysHiddenBeforeScrollingPastImage() {
        val viewportTop = 200f
        val imageHeight = 1000f
        val sectionBottom = 2500f

        // Fully visible inside viewport
        assertFalse(shouldShowFloatingScreenshot(false, 250f, imageHeight, sectionBottom, viewportTop))
        // Still below viewport (not reached yet)
        assertFalse(shouldShowFloatingScreenshot(false, 1200f, imageHeight, sectionBottom, viewportTop))
        // Half scrolled off top (50% still visible)
        assertFalse(shouldShowFloatingScreenshot(false, -300f, imageHeight, sectionBottom, viewportTop))
    }

    @Test
    fun floatingScreenshotAppearsOnceScrolledPastWithHysteresis() {
        val viewportTop = 200f
        val imageHeight = 1000f
        val sectionBottom = 2500f

        // 15% visible (< 20% show threshold) -> shows
        assertTrue(shouldShowFloatingScreenshot(false, -650f, imageHeight, sectionBottom, viewportTop))
        // Completely off top -> shows
        assertTrue(shouldShowFloatingScreenshot(false, -900f, imageHeight, sectionBottom, viewportTop))

        // Scrolling back up into hysteresis band (28% visible): stays visible if already visible, stays hidden if not
        assertTrue(shouldShowFloatingScreenshot(true, -520f, imageHeight, sectionBottom, viewportTop))
        assertFalse(shouldShowFloatingScreenshot(false, -520f, imageHeight, sectionBottom, viewportTop))

        // Scrolled back up past hide threshold (40% visible) -> hides
        assertFalse(shouldShowFloatingScreenshot(true, -400f, imageHeight, sectionBottom, viewportTop))
    }

    @Test
    fun floatingScreenshotHidesWhenRatingSectionLeavesViewportOrUnmeasured() {
        assertFalse(shouldShowFloatingScreenshot(true, -900f, 1000f, sectionBottom = 150f, viewportTop = 200f))
        assertFalse(shouldShowFloatingScreenshot(false, -900f, 0f, sectionBottom = 2500f, viewportTop = 200f))
    }

    @Test
    fun miniatureSizePreservesAspectRatioWithinBounds() {
        // Portrait 9:18 (ratio 0.5) constrained by max height 148dp -> 74x148
        val (pw, ph) = miniatureSizeDp(720, 1440, maxWidthDp = 104f, maxHeightDp = 148f)
        assertEquals(74f, pw, 0.01f)
        assertEquals(148f, ph, 0.01f)

        // Landscape 16:9 constrained by max width 104dp -> 104x58.5
        val (lw, lh) = miniatureSizeDp(1600, 900, maxWidthDp = 104f, maxHeightDp = 148f)
        assertEquals(104f, lw, 0.01f)
        assertEquals(58.5f, lh, 0.01f)
    }

    @Test
    fun snapToEdgeSnapsToNearestHorizontalSide() {
        assertEquals(0f, snapToEdgeX(currentX = 50f, cardWidth = 80f, containerWidth = 400f), 0.01f)
        assertEquals(320f, snapToEdgeX(currentX = 200f, cardWidth = 80f, containerWidth = 400f), 0.01f)
    }

    @Test
    fun originSlideOffsetPointsFromDockedCornerBackToTopCenter() {
        // Docked top-right (x = 780, y = 0) in 1000x1600 container with 220x440 card:
        // center-top source is x = 390, y = -110 -> dx = -390 (left toward center), dy = -110 (up)
        val (dxRight, dyRight) = originSlideOffset(
            dockedX = 780f,
            dockedY = 0f,
            cardWidth = 220f,
            cardHeight = 440f,
            containerWidth = 1000f,
            containerHeight = 1600f
        )
        assertEquals(-390f, dxRight, 0.01f)
        assertEquals(-110f, dyRight, 0.01f)

        // Docked top-left (x = 0, y = 0) -> dx = +390 (right toward center)
        val (dxLeft, dyLeft) = originSlideOffset(
            dockedX = 0f,
            dockedY = 0f,
            cardWidth = 220f,
            cardHeight = 440f,
            containerWidth = 1000f,
            containerHeight = 1600f
        )
        assertEquals(390f, dxLeft, 0.01f)
        assertEquals(-110f, dyLeft, 0.01f)

        // Docked near bottom -> vertical travel is clamped to 45% of container height
        val (_, dyBottom) = originSlideOffset(
            dockedX = 780f,
            dockedY = 1100f,
            cardWidth = 220f,
            cardHeight = 440f,
            containerWidth = 1000f,
            containerHeight = 1600f
        )
        assertEquals(-720f, dyBottom, 0.01f)
    }
}
