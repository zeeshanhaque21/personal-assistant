package app.notebuddy.ui.note

import app.notebuddy.domain.Speaker
import app.notebuddy.domain.SpeakerIdentity
import org.junit.Assert.*
import org.junit.Test

class VoiceEnrollmentFeedbackTest {
    @Test fun nameOnlyEnrollmentIsExplainedWithRetryAdvice() {
        for (identity in SpeakerIdentity.entries.filter { it != SpeakerIdentity.CONFIRMED }) {
            val feedback = voiceEnrollmentFeedback(true, Speaker(0, "Sam", identity = identity))!!
            assertTrue(feedback.contains("Voice not remembered"))
            assertTrue(feedback.contains("try again"))
        }
        assertNotNull(voiceEnrollmentFeedback(true, null))
    }

    @Test fun PlainNamingAndSuccessfulEnrollmentDoNotWarn() {
        assertNull(voiceEnrollmentFeedback(false, Speaker(0, "Sam")))
        assertNull(voiceEnrollmentFeedback(true, Speaker(0, "Sam", "p1", SpeakerIdentity.CONFIRMED)))
    }
}
