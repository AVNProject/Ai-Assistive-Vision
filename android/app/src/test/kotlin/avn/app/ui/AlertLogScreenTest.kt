package avn.app.ui

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onChildren
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import avn.app.data.AlertLogEntity
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** WS03-06: 50 seeded entries render, the filter works, and every row reads as one sentence. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AlertLogScreenTest {
    @get:Rule val compose = createComposeRule()

    private val zone = ZoneOffset.UTC
    private val reasons = listOf("cooldown", "duplicate", "below_threshold", "queue_overflow")

    /** 50 rows, newest first like the DAO: even ids spoken (25), odd ids suppressed (25). */
    private val rows = (50 downTo 1).map { i ->
        val spoken = i % 2 == 0
        AlertLogEntity(
            id = i.toLong(),
            timestamp = 1_765_000_000_000 + i * 60_000L,
            eventId = "evt_$i",
            source = "camera",
            type = "person_close",
            label = "person",
            level = "warning",
            decision = if (spoken) "spoken" else "suppressed",
            reason = if (spoken) null else reasons[i % reasons.size],
            side = listOf("left", "center", "right")[i % 3],
            band = listOf("near", "medium", "far")[i % 3],
            risk = 40 + i
        )
    }

    private fun show() = compose.setContent { AlertLogContent(rows, onExport = {}, zone = zone) }

    private fun scrollTo(row: AlertLogEntity) =
        compose.onNodeWithTag("alert_list").performScrollToNode(hasContentDescription(alertSummary(row, zone)))

    @Test
    fun allFiftyEntriesRenderNewestFirst() {
        show()
        compose.onNodeWithTag("alert_count").assertTextEquals("50 entries")
        // Scrolling reaches every row; the last one is the oldest.
        rows.forEach { scrollTo(it) }
        compose.onNodeWithContentDescription(alertSummary(rows.last(), zone)).assertIsDisplayed()
    }

    @Test
    fun filterChipsShowOnlyTheChosenDecision() {
        show()
        compose.onNodeWithContentDescription("Show suppressed alerts").performClick()
        compose.onNodeWithTag("alert_count").assertTextEquals("25 entries")
        rows.filter { it.decision == "suppressed" }.forEach { scrollTo(it) }
        val spokenSentence = alertSummary(rows.first { it.decision == "spoken" }, zone)
        compose.onAllNodes(hasContentDescription(spokenSentence)).assertCountEquals(0)

        compose.onNodeWithContentDescription("Show spoken alerts").performClick()
        compose.onNodeWithTag("alert_count").assertTextEquals("25 entries")
        compose.onNodeWithContentDescription("Show all alerts").performClick()
        compose.onNodeWithTag("alert_count").assertTextEquals("50 entries")
    }

    @Test
    fun eachRowIsOneTalkBackSentence() {
        show()
        val suppressed = rows.first { it.decision == "suppressed" }
        val sentence = alertSummary(suppressed, zone)
        assertEquals(
            "Suppressed: person, ${suppressed.side}, ${suppressed.band}, warning, " +
                "reason ${suppressed.reason!!.replace('_', ' ')}, 06:35",
            sentence
        )
        scrollTo(suppressed)
        // clearAndSetSemantics: the row is one node, its texts and chips are not read separately.
        compose.onNodeWithContentDescription(sentence).onChildren().assertCountEquals(0)
    }

    @Test
    fun everyControlHasAContentDescription() {
        show()
        AlertFilter.entries.forEach {
            compose.onNode(
                hasContentDescription("Show ${it.title.lowercase()} alerts", substring = true)
            ).assertIsDisplayed()
        }
        compose.onNodeWithContentDescription("Export the alert log as a CSV file").assertIsDisplayed()
    }
}
