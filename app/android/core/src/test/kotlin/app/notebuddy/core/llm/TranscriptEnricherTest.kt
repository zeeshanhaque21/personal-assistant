package app.notebuddy.core.llm

import app.notebuddy.domain.Speaker
import app.notebuddy.domain.SpeakerSegment
import app.notebuddy.domain.Transcript
import app.notebuddy.domain.Word
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TranscriptEnricherTest {
    private fun transcript(text: String = "We need teh report by 15:00.") = Transcript(
        text = text,
        words = listOf(Word("teh", 100, 200, 0)),
        segments = listOf(SpeakerSegment(0, 0, 1000, text)),
        speakers = listOf(Speaker(0, "Speaker 1")),
        asrModel = "test", diarizationModel = "test", processingMs = 1,
    )

    private class Fake(private val transform: (LlmRequest) -> String) : LlmBackend {
        override val label = "test"
        val requests = mutableListOf<LlmRequest>()
        override fun complete(request: LlmRequest): LlmReply {
            requests += request
            return LlmReply(transform(request), emptyList(), label)
        }
    }

    private fun reply(request: LlmRequest): String {
        if (request.prompt.startsWith("[")) {
            val input = JSONArray(request.prompt)
            val corrections = JSONArray()
            for (i in 0 until input.length()) {
                val row = input.getJSONObject(i)
                corrections.put(JSONObject().put("id", row.getInt("id"))
                    .put("text", row.getString("text").replace("teh", "the")))
            }
            return JSONObject().put("corrections", corrections).put("summary", "Report due at 15:00").toString()
        }
        return """{"title":"Report deadline","tags":["work","Work","planning"],"summary":"Prepare the report by 15:00."}"""
    }

    @Test fun correctsReadableTextButPreservesOriginalAudioAlignment() {
        val original = transcript()
        val result = TranscriptEnricher.enrich(Fake(::reply), original)
        assertEquals("We need the report by 15:00.", result.transcript.text)
        assertEquals(original.text, result.transcript.rawText)
        assertEquals(original.segments[0].text, result.transcript.segments[0].rawText)
        assertEquals(original.words, result.transcript.words)
        assertEquals(original.segments[0].startMs, result.transcript.segments[0].startMs)
        assertEquals(original.segments[0].speakerId, result.transcript.segments[0].speakerId)
        assertEquals("Report deadline", result.title)
        assertEquals(listOf("work", "planning"), result.tags)
        assertNotNull(result.summary)
        assertTrue(result.warnings.isEmpty())
    }

    @Test fun rejectsChangedNumbersAndTruncatedCorrections() {
        assertFalse(TranscriptEnricher.safeCorrection("Meet at 15:00", "Meet at 16:00"))
        assertFalse(TranscriptEnricher.safeCorrection("Pay 120 dollars tomorrow", "Done"))
        assertFalse(TranscriptEnricher.safeCorrection("Call Sam", "Call Sam at 10"))
        assertTrue(TranscriptEnricher.safeCorrection("teh report", "the report"))
    }

    @Test fun invalidTurnsDoNotPartiallyRewriteTheTranscript() {
        val original = transcript()
        val llm = Fake { request ->
            if (request.prompt.startsWith("["))
                """{"corrections":[{"id":9,"text":"Unrelated text"}],"summary":"Report"}"""
            else reply(request)
        }
        val result = TranscriptEnricher.enrich(llm, original)
        assertEquals(original.text, result.transcript.text)
        assertTrue(result.warnings.any { it.contains("original text retained") })
    }

    @Test fun longTurnsAreBoundedAndEveryPartReachesTheDescriptor() {
        val original = transcript("teh report ".repeat(900))
        val llm = Fake(::reply)
        val result = TranscriptEnricher.enrich(llm, original)
        val corrections = llm.requests.filter { it.prompt.startsWith("[") }
        assertTrue(corrections.size > 1)
        val seen = corrections.flatMap { r ->
            val rows = JSONArray(r.prompt)
            (0 until rows.length()).map { rows.getJSONObject(it).getString("text") }
        }.joinToString("")
        assertEquals(original.text, seen)
        assertEquals(original.text.replace("teh", "the"), result.transcript.text)
        assertEquals(corrections.size, llm.requests.count { !it.prompt.startsWith("[") })
        assertTrue(corrections.all { it.prompt.length < 4500 })
    }

    @Test fun repeatingEnrichmentAlwaysStartsFromRawText() {
        val original = transcript()
        val once = TranscriptEnricher.enrich(Fake(::reply), original)
        val llm = Fake(::reply)
        val twice = TranscriptEnricher.enrich(llm, once.transcript)
        assertEquals(original.text, JSONArray(llm.requests[0].prompt).getJSONObject(0).getString("text"))
        assertEquals(once.transcript, twice.transcript)
    }

    @Test fun modelFailureRetainsTextAndDoesNotFabricateMetadata() {
        val original = transcript()
        val result = TranscriptEnricher.enrich(Fake { throw IllegalStateException("offline") }, original)
        assertEquals(original.text, result.transcript.text)
        assertNull(result.title)
        assertNull(result.summary)
        assertTrue(result.tags.isEmpty())
        assertTrue(result.warnings.isNotEmpty())
    }

    @Test fun approvedReviewRefreshDescribesCurrentTextWithoutRecorrection() {
        val proposed = TranscriptEnricher.enrich(Fake(::reply), transcript()).transcript
        val accepted = TranscriptReviewEditor.decide(proposed, proposed.review!!.corrections.single().id, true)
        val approved = TranscriptReviewEditor.approve(accepted)
        val llm = Fake(::reply)

        val result = TranscriptEnricher.enrich(llm, approved)

        assertEquals(approved, result.transcript)
        assertTrue(result.transcript.review!!.approved)
        assertTrue(llm.requests.none { it.prompt.startsWith("[") })
        assertEquals(approved.text, JSONObject(llm.requests.single().prompt).getString("next"))
        assertNotNull(result.summary)
    }

    @Test fun manualReviewDecisionsSurviveRefreshBeforeAndAfterFinishReview() {
        val original = transcript().let { t ->
            t.copy(segments = t.segments.map { it.copy(rawText = it.text) })
        }
        val manual = TranscriptReviewEditor.edit(original, 0, "We need the report by 15:00.")
        for (input in listOf(manual, TranscriptReviewEditor.approve(manual))) {
            val llm = Fake(::reply)
            val result = TranscriptEnricher.enrich(llm, input)

            assertEquals(input, result.transcript)
            assertEquals(app.notebuddy.domain.CorrectionDecision.MANUAL,
                result.transcript.review!!.corrections.single().decision)
            assertTrue(llm.requests.none { it.prompt.startsWith("[") })
            assertEquals(input.text, JSONObject(llm.requests.single().prompt).getString("next"))
        }
    }

    @Test fun rejectedAndBulkAcceptedDecisionsSurviveMetadataRefresh() {
        val proposed = TranscriptEnricher.enrich(Fake(::reply), transcript()).transcript
        val rejected = TranscriptReviewEditor.decide(proposed, proposed.review!!.corrections.single().id, false)
        val bulk = TranscriptReviewEditor.acceptAll(proposed)
        for (input in listOf(rejected, bulk)) {
            val llm = Fake(::reply)
            assertEquals(input, TranscriptEnricher.enrich(llm, input).transcript)
            assertTrue(llm.requests.none { it.prompt.startsWith("[") })
        }
    }

    @Test fun enrichmentProposesReviewInsteadOfSilentlyApplyingCorrections() {
        val result = TranscriptEnricher.enrich(Fake(::reply), transcript())
        val review = result.transcript.review
        assertNotNull("enrichment must surface a review", review)
        assertFalse("enrichment must not self-approve", review!!.approved)
        val change = review.corrections.single()
        assertEquals("teh", change.original)
        assertEquals("the", change.replacement)
        assertEquals(0, change.segment)
        assertEquals(app.notebuddy.domain.CorrectionDecision.PENDING, change.decision)
    }

    @Test fun approvedHintsReachTheCorrectionPromptAsGuidance() {
        val llm = Fake(::reply)
        val hints = """[{"heard":"teh","approved":"the"}]"""
        TranscriptEnricher.enrich(llm, transcript(), hints)
        val correctionPrompt = llm.requests.first { it.prompt.startsWith("[") }
        assertTrue("hints must be attached to the correction pass", correctionPrompt.system.contains("teh"))
        assertTrue("hints must be labelled as guidance, not rules", correctionPrompt.system.contains("hints only", ignoreCase = true))
    }

    @Test fun noHintsLeavesTheBaseCorrectionPromptUnchanged() {
        val llm = Fake(::reply)
        TranscriptEnricher.enrich(llm, transcript())
        val correctionPrompt = llm.requests.first { it.prompt.startsWith("[") }
        assertFalse(correctionPrompt.system.contains("Approved wordings"))
    }

    @Test fun emptyTranscriptNeverCallsModel() {
        val llm = Fake { fail("No request expected"); "" }
        TranscriptEnricher.enrich(llm, transcript(""))
        assertTrue(llm.requests.isEmpty())
    }
}
