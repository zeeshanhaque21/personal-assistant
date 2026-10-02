# Full plan: transcript enrichment, recording context and global speakers

## 1. Intended result

Each recording should become a searchable, contextualized note with a corrected transcript, summary, content-based title, tags, proposed actions and consistently identified speakers.
Device recordings should carry their recording-start time and the best available phone-supplied location, including whether that location was stale or approximate.
The phone should resolve valid coordinates to a nearby address without presenting that address as a verified recording venue.
Unknown speakers should enter an identification workflow rather than being assigned an invented identity.
The user should be able to share a note to WhatsApp and other apps with both its audio and its full transcript.

## 2. Current state

- `21934 Vintage St 15.m4a` has completed processing on the Pixel using the currently installed app.
- Its saved result contains a nonempty transcript, 2,457 words, 41 segments, two speakers and a summary.
- The original M4A remains in the Pixel's Downloads folder.
- This work is tracked in issue #14 and draft PR #15, stacked on the existing two-mode implementation in PR #12.
- Work is isolated in the leased `feat/note-context-speaker-library` worktree.
- Existing uncommitted work in the primary checkout remains untouched.
- The initial enrichment slice is implemented, builds successfully and passes the Android core unit suite.
- Global speaker extraction, matching and enrollment plumbing is in progress and has not yet been built or validated.
- The new pipeline has not been installed on the Pixel or flashed to the device.
- Recording-context synchronization, reverse geocoding and the speaker-identification UI remain to be implemented.

The user approved the finalized design and requested implementation on 2026-10-02.

## Approved decisions

- Keep audio and voiceprints on this Pixel; use remote transcript processing only through an explicitly selected backend.
- Display original transcript portions struck through beside highlighted proposed replacements.
- Require explicit review completion, support individual acceptance/rejection and manual editing, and offer bulk acceptance.
- Generate provisional titles, tags, summaries and actions immediately; refresh them after the user finishes review.
- Mark metadata stale after later transcript edits, preserve manual metadata edits, and preserve completed/dismissed action states.
- Use a persistent Needs review badge and one completion notification, without interrupting recording or showing repeated modals.
- Prefer unknown speakers over wrong matches; train only from explicit user confirmations, never automatic matches.
- Keep the global speaker library local to this Pixel.
- Remove a deleted note's voice examples while retaining the person's name and other recordings' examples.
- Provide a separate Forget person control.
- Keep stale phone-supplied location with its fix time and accuracy; never block recording for a fresh fix.
- Start with foreground location and the last permitted cached fix in the background; background location is an explicit future opt-in.
- Ground action dates against recording time/timezone and flag past dates or uncertain time instead of shifting them to processing day.
- Share audio and a complete UTF-8 text document including all reader-facing metadata, speaker labels, proposed actions, time, coordinates and nearby address, with review status and location freshness.
- Allow unreviewed sharing only after an explicit warning and mark the export Unreviewed.
- Share clean current text by default; offer an optional original-and-corrections appendix.
- Keep Markdown export separate; use an explicit ZIP compatibility fallback if a receiving app rejects separate attachments.
- Exclude voiceprints, private library records, credentials and internal processing files from every export.
- Apply the new pipeline to new notes first; reprocessing existing notes is an explicit user operation.
- Deliver enrichment/review/correction memory, then sharing, then global speakers, then device context and geocoding.
- Learn wording from manual edits and individually accepted corrections after review completes; exclude bulk-accepted model changes.
- Keep shared vocabulary and context-sensitive patterns plus patterns scoped to confirmed speaker identities.
- Feed relevant correction-memory hints into future correction passes; never apply blanket homophone substitution rules.
- On note deletion, remove stored excerpts and source-specific correction evidence but retain approved vocabulary entries separately.
- Provide a Learned corrections screen for inspecting, editing and forgetting entries.

## 3. Processing order

1. Receive or record audio and persist the original file and recording metadata.
2. Transcribe audio with the configured speech-recognition model.
3. Diarize the recording and align words with local speaker turns and audio timestamps.
4. Persist the raw transcript before invoking the LLM.
5. Conservatively correct transcription spelling, punctuation and clear transcription mistakes.
6. Generate a summary, content-based title and tags from the corrected transcript.
7. Generate proposed actions from the corrected transcript, using recording context where available.
8. Extract voice embeddings from suitable, isolated speech for each local speaker.
9. Compare those embeddings with the global library of user-confirmed people.
10. Persist provisional matches and queue unidentified speakers for user confirmation.
11. Notify the user that processing is complete, with any remaining enrichment or identification issues.

Reverse geocoding can run independently once recording coordinates arrive.
It must not block transcription, audio transfer or acknowledgement.

## 4. LLM responsibilities and safeguards

### Transcript correction

Process bounded speaker-turn chunks so long recordings do not exceed the model's context limit.
Give each chunk a stable identifier and require the response to return the same identifiers exactly once.
Keep speaker ownership, turn ordering and audio timestamps unchanged.
Preserve the original ASR text and word-level timing separately from corrected readable text.
Use the original ASR again when retrying enrichment, rather than repeatedly rewriting an already corrected result.

The model must not invent facts, people, commitments or actions.
It should retain uncertain wording rather than confidently guessing what was said.
The first implementation protects numeric values and rejects malformed, duplicate, missing or obviously truncated corrections.
Those checks are safety heuristics, not proof that the correction is factually accurate.
Real-recording review is required before treating correction quality as validated.

The UI will show original portions struck through beside highlighted replacements, with per-change acceptance/rejection and manual editing.
It will also allow inspection of the original ASR and its word timing.
Corrected text will not receive fabricated word-level timestamps.
Finish review is a separate explicit action; opening a note or generating corrections does not approve it.
Metadata remains provisional until review completion, and subsequent transcript edits mark it stale until refreshed.

### Correction memory

Record manual edits and individually accepted corrections as candidate learning evidence, and commit them only after review completion.
Bulk-accepted model corrections do not train the memory initially.
Store approved wording, optional confused wording, language, confirmed-speaker scope and bounded contextual evidence separately from raw recordings.
Use relevant entries as hints for subsequent LLM correction requests, not as unconditional replacements or proof of what was spoken.
Keep names and jargon useful across notes while restricting speaker-specific patterns to confirmed identities.
Conflicting examples must remain contextual or unresolved rather than turning into a universal substitution rule.
Remove transcript excerpts and source-specific evidence on note deletion while retaining the approved vocabulary entry.
Allow users to inspect, edit and forget entries in a Learned corrections screen.

### Summary, title and tags

Summarize every transcript window and reduce those summaries across the whole recording.
Avoid generating metadata solely from the first several thousand characters of a long note.
Generate a short, specific title based on the recording's actual content.
Generate a small set of useful, deduplicated tags.
Keep generated metadata distinguishable from user edits so later processing does not overwrite a manually chosen title or erase manually added tags.
Protect existing legacy titles during migration unless the user explicitly requests regeneration.

### Actions

Reuse the existing action schema and confirmation UI.
Extract actions only after correction, while retaining links to the source note and supporting transcript evidence.
Ground relative dates against the recording's time and timezone when trustworthy metadata exists.
Flag uncertain dates or people instead of silently treating the current processing date as the recording date.
Never execute an action merely because the model proposed it.

### Failure handling

Validate model responses at the boundary and retry invalid responses within a bounded budget.
Retain original text when correction fails.
Keep a usable, durable transcript even if metadata generation or action extraction fails.
Expose a visible, retryable enrichment warning rather than silently presenting incomplete work as successful enrichment.
Keep the configured on-device and remote backend choices; do not introduce another model gateway.

## 5. Phone-to-device time and location synchronization

### Context update

Add a versioned recording-context update to the existing authenticated phone/device protocol.
Send phone time, timezone information and the latest permitted location after establishing a connection, before initiating recording-related control or transfer operations.
Refresh context during longer sessions without creating an always-on high-power location or radio loop.
Use the same context owner for BLE and any supported Wi-Fi control path so one path does not leave the device stale.

The update will include:

- Phone UTC time and the update's synchronization time.
- Timezone ID or offset needed to interpret local references.
- Latitude and longitude, when available.
- Location-fix time and horizontal accuracy.
- Whether Android supplied approximate location.
- A context version and explicit availability/validity fields.

Validate coordinate ranges, finite numeric values and timestamp bounds before accepting an update.
Use the existing application-owner command queue rather than mutating capture metadata from BLE callbacks.

### Offline and permission limits

The device has no independent GPS fix in this design; it carries the phone's last supplied location.
Android cannot guarantee a fresh GPS fix on every communication when permissions are denied, location services are off or background execution is restricted.
Synchronize time whenever communication permits, and synchronize location on a best-effort basis with freshness recorded explicitly.
Do not silently request background location access or mislabel a cached fix as the recording's current location.
If a phone/device session cannot obtain a new fix, retain the previous fix with its age or mark location unavailable.

### Device clock

Maintain a synchronized UTC anchor using the device's supported clock/RTC facilities and elapsed time.
Test how that anchor behaves across standby deep sleep, normal reboot and complete power loss.
If time is no longer trustworthy after a cold boot, preserve that uncertainty instead of manufacturing a precise recording timestamp.
Context synchronization must not interrupt continuous microphone capture or weaken standby power guards.

## 6. Recording-start metadata

Snapshot context when recording starts, not when recording ends or when the file is transferred.
Use the same snapshot semantics for manually triggered device recordings, automatically segmented always-on recordings and phone microphone recordings.
For automatically segmented recordings, associate context with the actual captured segment start rather than a later file-finalization event.

Persist the following alongside each recording:

- Recording-start UTC time and whether it is synchronized or uncertain.
- Recording timezone or UTC offset.
- Start coordinates, if available.
- Location-fix timestamp, accuracy and approximate-location flag.
- Context synchronization timestamp and metadata version.

Later context updates must not rewrite metadata on existing recordings.
An old location must remain identifiable as an old fix.
Metadata persistence must survive interrupted writes and restart without corrupting the audio or pending-note index.

## 7. Transfer and nearby-address inference

Extend the note-list and transfer metadata contract without changing the verified WAV and durable acknowledgement lifecycle.
Persist recording context on the phone before acknowledging receipt.
Keep legacy notes and older firmware compatible by treating absent fields as unknown, not zero coordinates or a guessed date.

Use Android's asynchronous reverse-geocoding facility first, which uses the available platform provider and avoids requiring a new Google Maps API key.
Verify its behavior on the Pixel before committing to it as the only implementation.
If that provider is insufficient, decide explicitly between a Google Maps API integration and an OpenStreetMap service with suitable caching, attribution and rate limits.
Do not add two providers or transmit coordinates to both by default.

Store the returned address separately from the original coordinates, including provider and lookup time.
Display it as a nearby or approximate address when location accuracy warrants that wording.
Cache lookups, bound retries and support offline completion later.
Do not infer location from recording filenames such as `21934 Vintage St 15` or replace measured coordinates with transcript guesses.

## 8. Global speaker identity

### Separate local diarization from global identity

`Speaker 1` and `Speaker 2` are local to a recording.
They must never serve as cross-recording person identifiers.
Introduce stable global person IDs and explicit speaker-identity states: unknown, provisional match, user-confirmed and unavailable.

Use a dedicated voice-embedding model, not the transcript LLM or diarization speaker numbers, to compare voices across recordings.
The current implementation direction reuses the already bundled Sherpa ONNX runtime with an optional CAMPPlus speaker-embedding model.
The downloaded model is pinned by size and a locally computed SHA256; upstream did not publish an asset digest.
Cross-recording tests on real recordings must establish whether this model is adequate for the user's voices and recording conditions.

### Enrollment

Only an explicit user confirmation enrolls a voice under a named person.
Allow choosing an existing person or creating a new person, even when two people have similar names.
Keep stable IDs independent of display names.
Keep multiple confirmed examples from different recordings, rather than relying on one possibly noisy sample.
Do not let repeated confirmation of the same recording count as independent evidence.
Automatic matches must never train the library themselves.

### Extraction and matching

Select bounded samples of sufficiently long, isolated speech for each local speaker.
Reject silent, overlapping, too-short and otherwise unusable samples.
Never mix two speakers' audio to create one enrollment template.
Normalize and validate embeddings and compare only compatible model versions and vector dimensions.

Require both an absolute similarity gate and separation from the next plausible person.
The initial implementation requires support from two independent, user-confirmed recordings before automatically assigning a name.
Initial thresholds are conservative starting values, not calibrated probabilities or validated identification accuracy.
Calibrate them against known-same-person, known-different-person and ambiguous examples before enabling production automatic labeling.
If confidence is insufficient, retain an unknown speaker and ask the user.

### Identification prompt

After the pipeline finishes, expose an actionable notification and a note-level prompt for speakers needing identification.
For each speaker, provide a short playable excerpt and these options:

- Assign an existing person from the global library.
- Enter a name and explicitly remember this voice across recordings.
- Leave the speaker unknown for now.
- Correct a proposed match without merging people automatically.

Handle several unknown speakers as a pending identification list, not an endless stack of modal dialogs.
Keep recording, transfer and transcript access available while names are pending.
If voice extraction is unavailable, allow a useful per-note label but explain that cross-recording recognition has not been established.
Renaming a global person updates references to that person, not unrelated local speaker numbers.

## 9. Persistence, privacy and user control

Keep original audio, raw ASR, corrections, recording context and identity provenance distinguishable in storage.
Extend the existing version-tolerant note codec and preserve compatibility with old notes.
Persist the speaker library atomically in app-private storage.
Provide controls to rename a person, remove their stored voice examples and clear the speaker library.
Explain that deleting a note and deleting a global voice profile are different operations.

Extract voice embeddings on the phone and do not send the voice library to the transcript LLM or geocoder.
Respect existing LLM backend settings for transcript processing and make remote data transmission clear in the UI.
Only send coordinates to the selected geocoding provider when address lookup is enabled.
Location permission denial must not block recording or processing.

### Sharing audio and transcript

Add a **Share note** action that opens Android's system share sheet rather than building a WhatsApp-specific integration.
Keep the existing Markdown-only export as a separate option.
The combined share must contain the note's playable audio and a complete UTF-8 transcript attachment, not merely a title, summary or truncated message.
Use the corrected transcript by default, with speaker names and turn timestamps when available.
Include the title and useful readable text in the share message where the receiving app supports it.
Do not send voice embeddings, private speaker-library records, model credentials or internal processing files.
Include recording time, coordinates, location freshness/accuracy and nearby address in the default combined export, as explicitly requested by the user.
Include title, tags, summary, proposed actions, speaker labels and turn timestamps as well.
Warn before sharing an unreviewed note and label its transcript Unreviewed.
Export clean current text by default, with an optional original-and-corrections appendix.

Create immutable export files off the UI thread and expose them using Android FileProvider content URIs with temporary read grants.
Use the appropriate multi-attachment sharing intent and MIME types.
Never expose app-private filesystem paths or broadly exported providers.
Check available space before copying large audio and retain exports long enough for the receiving app to read them.
Clean up old export files without deleting a share that is still being delivered.

Test the real WhatsApp receiving flow with an actual processed note containing both attachments.
If WhatsApp cannot accept the mixed audio/transcript attachment intent, provide a clearly labeled compatibility option such as a ZIP containing both files rather than silently sharing only one.
Test another available receiving app as well.
If transcription is still pending, explain that a full combined share is not ready and offer audio-only sharing explicitly, never disguise it as audio-plus-transcript.

## 10. Rollout sequence

### Phase A: enrichment

Complete response validation, raw/corrected persistence, title/tag ownership and the correction/original UI.
Test malformed replies, long transcripts, changed numbers, missing fields, remote failure, retries and legacy-note loading.
Run one representative real recording end to end on the Pixel before processing a batch of existing notes.
Do not automatically rewrite the existing library of recordings during deployment.

### Phase B: combined sharing

Implement Share note using FileProvider and the Android share sheet.
Validate a representative short recording with a full transcript end to end in WhatsApp before testing long recordings.
Verify that both attachments arrive, the audio plays and the complete transcript document is readable.
Test Unicode, speaker labels, timestamps, metadata, unreviewed warnings and the optional correction appendix.
Test permission grants, cancellation, unavailable audio, pending transcription, insufficient storage and export cleanup.
Keep Markdown-only and audio-only options distinct from the combined share.

### Phase C: speaker library

Complete voice-model download, extraction, persistent profiles, enrollment and the identification UI.
Test a named person across separate recordings and test a different person against that profile.
Test silence, short speech, overlap, model unavailability, ambiguous matches, duplicate names and user corrections.
Keep automatic labels provisional until calibration and physical acceptance pass.

### Phase D: recording context

Implement the versioned phone/device context exchange and recording-start snapshots.
Add Android location permission handling and cache freshness tracking.
Update firmware metadata, note-list responses and Android transfer persistence together.
Validate one real device recording through synchronization, transfer and durable receipt before endurance tests.

### Phase E: nearby addresses and integrated acceptance

Implement reverse geocoding, provenance, caching, retries and the metadata UI.
Exercise the full path from recording-start context through transcript enrichment and global speaker identification.
Verify operation when offline, with location denied, with stale context and with a VPN active during hotspot transfer.
Then run standby/deep-sleep and capture-under-transfer regression checks.

## 11. Release gates

- Android live/demo builds, unit tests and lint pass.
- Firmware production build and host tests pass.
- Existing audio and notes remain readable after an in-place app update.
- Raw ASR and audio timestamps survive correction and restart.
- Generated titles/tags/summaries/actions reflect the whole recording and preserve user edits.
- A real second recording can reuse a confirmed person's identity without conflating another speaker.
- Ambiguous or unusable voices prompt the user instead of forcing a name.
- Recording-start time/location round-trip through firmware storage and Android receipt.
- Unknown or stale context remains visibly unknown or stale.
- Reverse geocoding failure does not block audio processing or cause data loss.
- A real note shared to WhatsApp contains both playable audio and its complete readable transcript.
- Sharing includes the requested reader-facing location metadata but never exposes speaker voiceprints or credentials.
- Individually accepted and manual corrections inform later notes without unreviewed or bulk-accepted changes entering the learning store.
- Continuous capture and low-power standby behavior remain intact.

Keep PR #15 draft until these gates have evidence.
Do not replace the installed app during active processing without checking persisted state and obtaining permission if progress could be lost.

## 12. Scope boundary

The agreed design does not require transmitting the speaker library remotely, acquiring GPS hardware or replacing the existing diarizer.
Platform reverse geocoding is the first implementation, subject to physical validation on the Pixel.
The pipeline does not automatically execute proposed actions or retroactively rewrite all existing notes.
