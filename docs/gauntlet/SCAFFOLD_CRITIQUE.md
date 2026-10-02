# Scaffold critique: c2bf524 vs approved plan (PR #16)

Critic: separate from builders. Read-only. No code changes made.
Subject: immutable scaffold commit `c2bf524` ("feat: scaffold reviewed corrections and local voice identity").
HEAD at review: `554c0ba` (adds only `docs/gauntlet/PROGRESS.md`; no source change vs c2bf524).
References: `docs/NOTE_CONTEXT_AND_SPEAKERS_FULL_PLAN.md`; baseline `95b2dfa`.
Gates: `docs/gauntlet/ACCEPTANCE_GATES.md`.

Method: indexed repo via codebase-memory-mcp; read scaffold files; ran one representative unit suite to ground the review.
Build command (no installs, no device, isolated CPU):
`JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home ANDROID_HOME=$HOME/Library/Android/sdk ./gradlew :core:testDebugUnitTest --console=plain --max-workers=1 --tests app.notebuddy.core.store.NoteCodecTest`

---

## Severity summary

| # | Severity | Finding | Location | Gate |
| --- | --- | --- | --- | --- |
| C1 | Critical (blocker) | Scaffold does not compile: unresolved `app.notebuddy` on `Context` | `NoteBuddyCore.kt:119` | E1 |
| C2 | Critical (blocker) | Scaffold does not compile: smart cast to `TranscriptReview` impossible (cross-module property) | `CorrectionMemory.kt:29` | E1 |
| C3 | High | Review/learning runtime path unwired; editor + memory have zero call sites | `TranscriptReviewEditor.kt`, `CorrectionMemory.kt` | A1-A8 |
| C4 | High | All review methods are domain default stubs that throw | `Services.kt:34-37` | A1-A4, A8 |
| C5 | High | No speaker forget-person or note-deletion example removal exists at all | `SpeakerLibrary.kt`, `Services.kt:41` | D7 |
| C6 | Medium | Identity "independence" keyed only by `source` string; no proof of distinct recordings at runtime | `SpeakerLibrary.kt` `confirm`/`match` | D2 |
| C7 | Medium | `CorrectionMemory.edit` default wiring absent; `learnedCorrections` returns empty; forgetting/editing unreachable | `Services.kt:38-40` | A8 |
| C8 | Low | `voiceEmbedding` persisted into note JSON; export path (future) must strip it | `NoteStore.kt` NoteCodec | B5/D8 |
| C9 | Info | `NoteCodec` reads new speaker fields with safe defaults; in-place update likely survives, but unproven physically | `NoteStore.kt` | E3 |

---

## C1 - Critical: scaffold does not compile (E1)

Evidence (actual build output):

```
e: .../core/src/main/kotlin/app/notebuddy/core/NoteBuddyCore.kt:119:34 Unresolved reference 'notebuddy' on receiver of type 'Context'.
> Task :core:compileDebugKotlin FAILED
BUILD FAILED in 2s
```

Source at `NoteBuddyCore.kt:119`:

```kotlin
val speakerLibrary = app.notebuddy.core.speaker.SpeakerLibrary(File(files, "speaker-library.json"))
```

Cause: line-added code is `app.notebuddy.core.speaker.SpeakerLibrary(...)` where `app` is the local `Context` parameter (from `build(app: Context)`), so `app.notebuddy` parses as a property access on `Context`. The file already imports from `app.notebuddy.core.*`, so the fully-qualified prefix is both wrong and unnecessary.

Violated gate: E1 (build/unit/lint pass). Also blocks every other track from being evaluated.

Minimal fix recipe (for the correct builder):
- In `NoteBuddyCore.kt:119`, replace `app.notebuddy.core.speaker.SpeakerLibrary(...)` with `SpeakerLibrary(...)` and add `import app.notebuddy.core.speaker.SpeakerLibrary` (pattern consistent with the other imports at lines 4-16). Then rebuild.

---

## C2 - Critical: scaffold does not compile (E1)

Evidence (actual build output):

```
e: .../core/src/main/kotlin/app/notebuddy/core/llm/CorrectionMemory.kt:29:24 Smart cast to 'TranscriptReview' is impossible, because 'review' is a public API property declared in different module.
```

Source at `CorrectionMemory.kt:27-29`:

```kotlin
val transcript = note.transcript ?: return@withLock
if (transcript.review?.approved != true) return@withLock
val rows = load().toMutableList()
for (change in transcript.review.corrections) {   // line 29
```

Cause: `note.transcript.review` is a `var`/open property on a class in the `domain` module. The null check on `transcript.review?.approved` does not let Kotlin smart-cast `transcript.review` on the following line across a module boundary.

Violated gate: E1.

Minimal fix recipe (for the correct builder):
- Capture once: `val review = transcript.review ?: return@withLock` then `if (!review.approved) return@withLock`, and iterate `review.corrections`. This also removes the double property read.

---

## C3 - High: review/learning runtime path unwired (A1-A8)

Evidence (grep of `app/android/core/src/main` and `app/android/app/src` for `TranscriptReviewEditor|CorrectionMemory|propose(|reviewCorrection|acceptAllCorrections|editTranscriptTurn`):

```
CorrectionMemory.kt:17:internal class CorrectionMemory(private val file: File) {
TranscriptReviewEditor.kt:10:internal object TranscriptReviewEditor {
TranscriptReviewEditor.kt:11:    fun propose(transcript: Transcript): Transcript {
```

Only the declarations match. There is no call site in the queue, core wiring, repository or UI.
- `TranscriptReviewEditor.propose` is never called, so no note ever gets a `TranscriptReview`.
- `CorrectionMemory` is never constructed in `NoteBuddyCore.kt` (only `SpeakerLibrary` is).
- The ProcessingQueue at `ProcessingQueueImpl.kt` (~line 248) wires speaker extraction/matching but not correction review.

Violated gates: A1-A8 (per-change review, manual edit, completion, bulk labeling, learning path). Affects E7, E8.

Minimal fix recipe (for the correct builder):
- In the enrichment stage, after corrected text is produced, call `TranscriptReviewEditor.propose(transcript)` and persist the returned transcript.
- Construct `CorrectionMemory(File(files, "correction-memory.json"))` in `NoteBuddyCore.build` and pass it into the repository/queue it needs.
- Wire `NotesRepository.reviewCorrection/acceptAllCorrections/editTranscriptTurn/finishTranscriptReview` to call the editor and persist via `mutate`/`upsert`.
- Call `CorrectionMemory.learn(note, source)` only after `finishTranscriptReview` succeeds.

---

## C4 - High: review methods are throwing stubs (A1-A4, A8)

Evidence (`domain/.../Services.kt:34-40`):

```kotlin
suspend fun reviewCorrection(uid: String, correctionId: String, accept: Boolean): Result<Unit> = Result.failure(UnsupportedOperationException())
suspend fun acceptAllCorrections(uid: String): Result<Unit> = Result.failure(UnsupportedOperationException())
suspend fun editTranscriptTurn(uid: String, segment: Int, text: String): Result<Unit> = Result.failure(UnsupportedOperationException())
suspend fun finishTranscriptReview(uid: String): Result<Unit> = Result.failure(UnsupportedOperationException())
suspend fun learnedCorrections(): List<LearnedCorrection> = emptyList()
suspend fun forgetCorrection(id: String): Result<Unit> = Result.failure(UnsupportedOperationException())
suspend fun editLearnedCorrection(id: String, replacement: String): Result<Unit> = Result.failure(UnsupportedOperationException())
```

`NotesRepositoryImpl` overrides only `knownSpeakers` and `identifySpeaker`. Every review/learning method remains the throwing default.

Violated gates: A1-A4, A8. This is expected for a scaffold, but it must be called out: the UI cannot review anything and the Learned corrections screen has no data.

Minimal fix recipe: override each method in `NotesRepositoryImpl` (delegate to `TranscriptReviewEditor` / `CorrectionMemory`), persist with the existing `mutate`/`upsert` seam, and add the UI. Do not enable these until C1/C2 build is green.

---

## C5 - High: no forget-person / deletion example removal (D7)

Evidence:
- `SpeakerLibrary.kt` (full read) exposes only `people()`, `match()`, `confirm()`, private `load()`/`save()`. There is no `forgetPerson`, no `removeSource`, no per-source removal.
- `Services.kt:41`: `suspend fun forgetPerson(id: String): Result<Unit> = Result.failure(UnsupportedOperationException())` (unimplemented).
- No call site in the repository or core invokes any speaker-library removal on note deletion.

Never implemented anywhere: "Remove a deleted note's voice examples while retaining the person's name and other recordings' examples" and "Provide a separate Forget person control".

Violated gates: D7. Also D1 (lifecycle of confirmed examples).

Minimal fix recipe:
- Add `SpeakerLibrary.forgetPerson(personId)` and `SpeakerLibrary.removeSource(source)` (mirror `CorrectionMemory.removeSource`), each under the existing `mutex`, persisting via `save`.
- Override `forgetPerson` in `NotesRepositoryImpl` to call it.
- Add a note-deletion hook that maps the note to its `originKey(origin):uid` source string and calls `removeSource`.

---

## C6 - Medium: enrollment independence unproven (D2)

Evidence (`SpeakerLibrary.confirm` and `match`):

```kotlin
// confirm: one recording contributes at most one example per person
val examples = if (example == null) person.examples else
    (person.examples.filterNot { it.source == source } + example)
```

```kotlin
// match: two independent, confirmed recordings needed
if (scores.size < 2) null else person to scores[1]
```

The "independent" requirement is satisfied by two examples whose `source` strings differ. `source` is built at the repository as `"${NoteCodec.originKey(note.origin)}:${note.uid}"` (`NotesRepositoryImpl.kt:97-101`), so distinct uids give distinct sources. But the code does not prove the two sources are genuinely separate acoustic recordings of the same person rather than, e.g., the same physical session split under two uids. This is a design-level gap, not a bug.

Violated gate: D2 (and underpins D3/D4). Note also `scores[1]` is the second-highest example score for that person (a within-person separation heuristic), which is reasonable but not documented as such.

Minimal fix recipe: keep as-is for scaffold, but require the builder to add a physical test: confirm person P on two genuinely separate recordings, confirm a third person does not match P's profile; record evidence. Do not treat this as PROVEN until then.

---

## C7 - Medium: learned-correction lifecycle unreachable (A8)

Evidence:
- `Services.kt:38` `learnedCorrections()` returns `emptyList()` (not overridden).
- `forgetCorrection` / `editLearnedCorrection` throw (`Services.kt:39-40`).
- `CorrectionMemory.entries()`, `forget()`, `edit()`, `removeSource()` all exist but none are called anywhere.

Consequence: the plan's "Learned corrections screen for inspecting, editing and forgetting entries" has no backing data and no wire.

Violated gate: A8.

Minimal fix recipe: override the three repository methods to delegate to `CorrectionMemory`, and construct `CorrectionMemory` in core.

---

## C8 - Low: voiceprint stored in note JSON (B5/D8)

Evidence (`NoteStore.kt` NoteCodec diff):
```kotlin
put("voiceEmbedding", JSONArray(s.voiceEmbedding))
```

The plan requires exports to never include voiceprints. Storing the embedding in the note JSON is fine for local use, but the future combined-share/export path must explicitly omit `voiceEmbedding` (and any library file) rather than serializing the note verbatim.

Violated gates: B5, D8 (preventive; no exporter exists yet).

Minimal fix recipe: when the sharing builder adds export serialization, build the transcript document from an explicit field allowlist, never `note.toString()`/JSON of the whole note; add a unit test asserting no `voiceEmbedding` bytes appear in any export artifact.

---

## C9 - Info: in-place update compatibility is plausible but unproven (E3)

Evidence (`NoteStore.kt` NoteCodec decode):
```kotlin
personId = s.optStringOrNull("personId"),
identity = runCatching { SpeakerIdentity.valueOf(s.optString("identity")) }.getOrDefault(SpeakerIdentity.UNKNOWN),
embeddingModel = s.optStringOrNull("embeddingModel"),
voiceEmbedding = s.optJSONArray("voiceEmbedding")?.let { ... }.orEmpty(),
```

New fields decode with safe defaults; an old note missing them yields `UNKNOWN`, null and empty. This is the correct conservative shape. But it is not proof: E3 requires an in-place update over `95b2dfa` with existing audio/notes still readable.

Minimal fix recipe: physical in-place install and read-back of an existing note; capture evidence. No code change expected unless a real note fails.

---

## What the scaffold gets right (for the record, not praise)

- `CorrectionMemory.learn` correctly filters to `ACCEPTED`/`MANUAL` and requires `review.approved == true` (`CorrectionMemory.kt:26-30`), matching the plan's learning rules at code level.
- `TranscriptReviewEditor` rebuilds readable text from immutable `rawText` anchors, preserving the original (`rebuild`), matching "keep original ASR separate".
- `differences` bounds LCS work (>250k token-pairs collapses to one whole-turn change) - a real guard against quadratic blowup.
- `SpeakerLibrary.match` enforces an absolute threshold and a runner-up margin, and defaults to UNKNOWN; `confirm` dedups one example per source.
- `NoteCodec` decodes new fields with safe defaults.
All of these are code-level only and remain PENDING at gate level until wired and physically exercised.

---

## Biggest demonstrated gap per track

- Track A (review/learning): the runtime path is entirely unwired and the scaffold does not compile (C1/C2). Biggest gap = no executable, persisted review flow.
- Track B (sharing): no implementation exists at all. Biggest gap = nothing to test.
- Track C (context): no implementation exists at all. Biggest gap = nothing to test.
- Track D (speakers): extraction/matching code exists, but no forget-person or deletion lifecycle (C5) and no calibrated physical evidence. Biggest gap = identity lifecycle + empirical validation.
- Track E (regression/physical): E1 FAIL - the candidate does not build. Biggest gap = buildability.

---

## Instructions to the lead

1. Block every track on C1/C2: the scaffold as committed does not build; the responsible builder must fix and prove a green `:core:testDebugUnitTest` (and ideally a full `check`) before any candidate is handed to a critic.
2. Track A builder must wire the editor + memory end to end (C3/C4/C7) and prove A1-A8 with a rerunnable test plus a real-recording review.
3. Track D builder must add forget-person and note-deletion example removal (C5) and produce physical two-recording identity evidence (C6/D9).
4. Track B/C builders: nothing to critique yet; send completed candidates to a fresh critic with the exact gates above.
5. No gate is PROVEN PASS until a runnable artifact plus observed output exists. Synthetic vectors never satisfy identity or correction-quality gates.
