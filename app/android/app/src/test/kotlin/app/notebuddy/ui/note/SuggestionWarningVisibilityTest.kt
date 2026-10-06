package app.notebuddy.ui.note

import app.notebuddy.domain.ActionState
import app.notebuddy.domain.ActionTier
import app.notebuddy.domain.ActionType
import app.notebuddy.domain.SuggestedAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * F3: the date-review flag the suggester wrote into `evidence` must be surfaced on the card. The card renders
 * `warning(action)`, so this proves the extraction that feeds the visible row - a pure function, no Compose.
 */
class SuggestionWarningVisibilityTest {
    private fun action(evidence: String?) = SuggestedAction(
        "a", ActionType.REMINDER,
        mapOf("begin_time" to "2026-09-21T10:00:00-07:00"), ActionTier.CONFIRM, ActionState.PENDING, evidence,
    )

    @Test fun pastDateWarningIsSurfaced() {
        val warning = warning(action("Review date: Proposed date is in the past"))
        assertEquals("Proposed date is in the past", warning)
    }

    @Test fun uncertaintyWarningIsSurfaced() {
        val warning = warning(action("Review date: Recording time, timezone or proposed date is uncertain"))
        assertEquals("Recording time, timezone or proposed date is uncertain", warning)
    }

    /** The transcript sentence is not a date warning and must not be rendered as one. */
    @Test fun transcriptEvidenceAloneIsNotAWarning() {
        assertNull(warning(action("Meet at the pier at ten")))
        assertNull(warning(action(null)))
    }

    /** A warning among other evidence lines is still found. */
    @Test fun warningIsFoundAlongsideOtherEvidence() {
        val warning = warning(action("Meet at the pier\nReview date: Proposed date is in the past\nmore text"))
        assertEquals("Proposed date is in the past", warning)
    }
}
