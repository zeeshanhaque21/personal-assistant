package app.amarnote.demo

import app.amarnote.domain.NoteStatus
import app.amarnote.domain.Speaker
import app.amarnote.domain.SpeakerSegment
import app.amarnote.domain.Transcript
import app.amarnote.domain.Word

/** How a demo note's GitHub sync starts out. */
internal enum class DemoSync { OFF, PENDING, SYNCED, FAILED }

internal data class Script(
    val uid: String,
    val daysAgo: Int,
    val hour: Int,
    val minute: Int,
    val status: NoteStatus,
    val turns: List<Pair<Int, String>>,
    val title: String? = null,
    val tags: List<String> = emptyList(),
    val speakerNames: List<String>? = null,
    val sync: DemoSync = DemoSync.OFF,
    val error: String? = null,
    /** Starting fraction for the note that is mid-transcription at launch. */
    val startFraction: Float = 0f,
)

internal val DemoScripts = listOf(
    Script(
        "demo-01", 0, 10, 40, NoteStatus.TRANSCRIBING, tags = listOf("work"), startFraction = 0.32f,
        turns = listOf(
            0 to "Okay, quick sync before the design review. The pairing flow is basically done, the passkey step works on the Pixel and on the older Samsung.",
            1 to "Nice. Did you fix the thing where it would drop the connection right after bonding?",
            0 to "Yes, that was the MTU request racing the bond. I moved it after the encryption change and it has been stable all morning.",
            1 to "Great. Then the only open item is the Wi-Fi copy. Let's keep it short and say two point four gigahertz only.",
            0 to "Agreed. I'll update the strings and send a build this afternoon.",
        ),
    ),
    Script(
        "demo-02", 0, 10, 58, NoteStatus.QUEUED,
        turns = listOf(0 to "Reminder for later. Order the replacement e-paper panels, the ones with partial refresh, and check whether the new batch fits the current enclosure without shims."),
    ),
    Script(
        "demo-03", 0, 11, 20, NoteStatus.TRANSFERRING, tags = listOf("family"),
        turns = listOf(0 to "Idea for the weekend. Take the kids to the botanical garden in the morning, then lunch at that Lebanese place near the station. Book a table, it gets busy after noon."),
    ),
    Script(
        "demo-04", 0, 11, 34, NoteStatus.ON_DEVICE,
        turns = listOf(0 to "Note to self. The battery estimate on the device is optimistic by about ten percent. Log the voltage under load tomorrow and fit a better curve."),
    ),
    Script(
        "demo-05", 0, 7, 45, NoteStatus.READY, title = "Morning pages", tags = listOf("journal", "ideas"), sync = DemoSync.SYNCED,
        turns = listOf(
            0 to "Slept well for once. Three things for today. Finish the transcript view so the words follow the audio. Call the accountant about the quarterly filing. And go for a proper run, not just a walk. I keep thinking the device should show the first line of the last note on its sleep screen. That would make it feel alive.",
        ),
    ),
    Script(
        "demo-06", 1, 14, 5, NoteStatus.READY, title = "Design review: pairing flow", tags = listOf("work", "design"),
        speakerNames = listOf("Zee", "Priya", "Marcus"), sync = DemoSync.PENDING,
        turns = listOf(
            0 to "Let's start with the pairing screen. The code shows on the device and Android asks for it, so our screen should only explain what is happening.",
            1 to "I like that. Can we show a picture of the device with the code area highlighted? People will look at the phone, not the device.",
            2 to "And we need a clear failure state. If the code does not match, Android just says pairing failed, which is not helpful.",
            0 to "Good point. We'll say the code may not have matched or it went out of range, and offer try again.",
            1 to "One more thing. The success screen should say it reconnects automatically. That is the part people worry about.",
            2 to "Makes sense. I can mock the failure and success states by Thursday.",
        ),
    ),
    Script(
        "demo-07", 2, 9, 10, NoteStatus.FAILED,
        error = "Speaker labeling ran out of GPU memory. Close other apps and try again.",
        turns = listOf(
            0 to "Podcast idea. Interview three people who build tiny hardware products and ask each one what they would never do again. Working title, lessons from the bench.",
            1 to "I would listen to that. Ask them about certification costs, nobody talks about those.",
        ),
    ),
    Script(
        "demo-08", 3, 20, 15, NoteStatus.READY, tags = listOf("family"), speakerNames = listOf("Me", "Dad"),
        sync = DemoSync.FAILED,
        turns = listOf(
            1 to "The tomatoes are finally turning red, but the basil got eaten by something again.",
            0 to "Probably slugs. Try crushed eggshells around the base, or a copper strip.",
            1 to "Your mother says it's the neighbor's rabbit.",
            0 to "Then you need a little fence. I'll bring the mesh on Sunday and we can put it up together.",
            1 to "Bring the kids too. The strawberries are ready.",
        ),
    ),
    Script(
        "demo-09", 4, 12, 30, NoteStatus.READY, title = "Idea: e-paper sleep screen", tags = listOf("ideas", "amar-note"), sync = DemoSync.SYNCED,
        turns = listOf(
            0 to "What if the sleep screen showed the time of the last recording and how many notes are waiting? Partial refresh once a minute is cheap. It would answer the question, did it actually save, without waking the whole thing up. Keep the font big and the layout calm.",
        ),
    ),
    Script(
        "demo-10", 5, 16, 45, NoteStatus.READY, title = "Interview notes: Sam, backend", tags = listOf("work", "hiring"),
        speakerNames = listOf("Me", "Sam"), sync = DemoSync.SYNCED,
        turns = listOf(
            0 to "Tell me about a system you designed that you are proud of.",
            1 to "We rebuilt the ingestion pipeline for sensor data. The old one lost messages under load, so we moved to an append-only log with idempotent consumers.",
            0 to "How did you know it worked?",
            1 to "We replayed a week of production traffic at five times speed and compared counts end to end. Zero drops, and latency stayed under two hundred milliseconds.",
            0 to "Strong answer. Clear about the trade-offs, and he measured the result.",
        ),
    ),
    Script(
        "demo-11", 6, 8, 5, NoteStatus.READY, tags = listOf("health"), sync = DemoSync.SYNCED,
        turns = listOf(
            0 to "Run notes. Five kilometers in twenty eight minutes, felt easy until the hill. Left knee was fine this time. Next week, intervals on Tuesday and a longer slow run on Saturday. Drink water before, not during.",
        ),
    ),
    Script(
        "demo-12", 6, 21, 40, NoteStatus.READY, tags = listOf("reading"), sync = DemoSync.SYNCED,
        turns = listOf(
            0 to "Quote from the book tonight. We are all just walking each other home. I want to remember that one. Also look up the author's other essays, someone mentioned a collection about attention.",
        ),
    ),
)

/** Notes the demo device "records" while the app is open. */
internal val LiveScripts = listOf(
    listOf(0 to "Parking level three, row F, near the elevators. Do not forget this time."),
    listOf(0 to "Ask Priya whether the enclosure supplier can do a matte finish on the next run, and what it adds per unit."),
    listOf(0 to "Book the dentist for the kids before school starts. Mornings are better, afternoons are always delayed."),
)

internal data class Timed(val transcript: Transcript, val durationMs: Long)

/**
 * Deterministic word timings: each word lasts about 150 ms plus 52 ms per letter, with short gaps,
 * a longer pause at punctuation and between speakers. The synthesized audio uses the same timings,
 * so the waveform, the highlight and the text line up.
 */
internal fun timeScript(turns: List<Pair<Int, String>>, speakerNames: List<String>?): Timed {
    val words = mutableListOf<Word>()
    val segments = mutableListOf<SpeakerSegment>()
    var t = 450L
    turns.forEachIndexed { turnIndex, (speaker, text) ->
        if (turnIndex > 0) t += 650
        val start = t
        val tokens = text.split(" ").filter { it.isNotBlank() }
        tokens.forEachIndexed { i, token ->
            val letters = token.count { it.isLetterOrDigit() }
            val jitter = ((token.hashCode() and 0x7fffffff) % 60) - 30
            val dur = 150L + 52L * letters + jitter
            words += Word(token, t, t + dur, speaker)
            t += dur
            if (i != tokens.lastIndex) {
                t += when (token.last()) {
                    '.', '?', '!' -> 420
                    ',', ';', ':' -> 220
                    else -> 70
                }
            }
        }
        segments += SpeakerSegment(speaker, start, t, text)
    }
    val ids = turns.map { it.first }.distinct().sorted()
    val speakers = ids.map { id -> Speaker(id, speakerNames?.getOrNull(id) ?: "Speaker ${id + 1}") }
    val durationMs = t + 700
    val transcript = Transcript(
        text = turns.joinToString(" ") { it.second },
        words = words,
        segments = segments,
        speakers = speakers,
        asrModel = "Parakeet TDT 0.6B v3 (int8)",
        diarizationModel = "Nemotron-3-Diarization (FP16)",
        processingMs = (durationMs * 0.17).toLong(),
    )
    return Timed(transcript, durationMs)
}
