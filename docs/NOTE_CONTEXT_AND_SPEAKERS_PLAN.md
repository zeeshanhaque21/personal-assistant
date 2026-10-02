# Recording context, transcript enrichment and global speaker identity

## Scope

The LLM corrects transcription mistakes conservatively, summarizes the corrected transcript, creates a content-derived title and tags, and proposes actions.
Raw ASR text and timing remain available; corrections must not invent facts or change speaker/timestamp alignment.
Actions remain suggestions and retain existing confirmation requirements.

The phone sends current time and its latest permitted location to the device whenever they communicate.
The device snapshots recording-start time and location into each note, preserves them across reboot and sends them during transfer.
Missing, stale or approximate location stays explicitly marked instead of being presented as a current GPS fix.
The phone resolves coordinates into a nearby address without replacing the original coordinates or promising that a nearest address is exact.

After enrichment, the phone compares each diarized speaker's voice against a persistent global speaker library.
Confident, unambiguous matches reuse a stable person ID and name across recordings.
Unknown, ambiguous and low-quality voices prompt the user to choose an existing person or enter a name.
User confirmation, not transcript-name guesses, supplies enrollment labels.
Naming one speaker must not conflate all other local speaker IDs or silently merge two people.

The app also needs a combined sharing action for WhatsApp and other receiving apps.
It must share both playable audio and the full readable transcript, using Android's share sheet and temporary FileProvider read grants.
Validate WhatsApp's actual mixed-attachment behavior and provide an explicit compatibility option if necessary rather than silently omitting either file.
The complete plan is in `docs/NOTE_CONTEXT_AND_SPEAKERS_FULL_PLAN.md`.

## Acceptance gates

1. One real recording completes ASR, diarization, enrichment and speaker matching on the Pixel.
2. Corrected text, title, tags, summary and actions survive restart without discarding raw ASR.
3. Naming a speaker in one note supports identification in another note using voice embeddings.
4. Ambiguous, silent, too-short and overlapping examples do not force a match.
5. Time/location updates and recording-start snapshots round-trip through firmware storage and Android transfer.
6. Permission denial, absent location, stale fixes, offline geocoding and failed model output preserve recordings and expose recoverable status.
7. Existing notes and legacy firmware remain readable without fabricated metadata or speaker identities.

## Sequence

Inspect the existing enrichment, diarization, recording, BLE and metadata seams before choosing implementations.
Implement and validate the enrichment slice first, then device recording context and geocoding, then global speaker enrollment/matching and its confirmation UI.
Keep work isolated from existing uncommitted changes in the primary checkout.
Keep the PR draft until physical round-trip and cross-recording speaker acceptance pass.

## Import prerequisite

`21934 Vintage St 15.m4a` was copied to the Pixel, converted to the app's PCM format and processed by the installed live app.
The app persisted READY with a nonempty transcript, 2,457 words, 41 segments, two speakers and a summary.
This confirms the import prerequisite, not the new pipeline's acceptance gates.
