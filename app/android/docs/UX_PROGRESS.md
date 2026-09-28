# UX progress (`:app`)

Owner: UX agent.
Updated as screens land; the newest entry is at the bottom of each section.

## Built and compiling (demoDebug and liveDebug)

- Theme: Manrope (bundled, OFL), custom Material 3 scheme, dark and light tokens, glass recipe, slow aurora backdrop, reduce-motion support.
- Glass: real backdrop blur via Haze 2.0 (`haze` + `haze-blur`) on the top bars, floating tab bar, sheets, snackbar and the player; frosted cards without blur.
- Navigation: small saveable back stack, `SharedTransitionLayout` container transform from note card to note detail, tab bar with Home as base.
- Onboarding: welcome, permissions with rationale, pair (scan, connect, passkey guidance, bonding, success, failure), Wi-Fi, model download with "continue in background", done.
- Home: glass header with device status (link, battery, charging, pending, recording), processing banner, models-needed banner, search, status and tag filters, day groups, status chips, pull to sync plus an accessible Sync button, empty and no-match states.
- Note detail: editable title, speaker pills with rename, tags add and remove, status card for queued, transcribing, failed and on-device notes, speaker-colored transcript turns, word highlight that follows playback, tap a word to seek, follow-along scrolling, glass player with a speaker-colored waveform computed from the WAV, 10 s skips and speed, share Markdown, reprocess, delete with "also delete on device".
- Device: hero card, battery and storage tiles, Wi-Fi, firmware, last seen, sync now, change Wi-Fi sheet, forget sheet, unpaired state.
- Settings: processing switches, models with download, cancel and delete, About with licenses and attributions.
- Live flavor: if `NoteBuddyCore.create` throws, an "engine is not ready" screen with details and Try again replaces the app instead of crashing.
- Demo backend (`app/src/demo`): 12 scripted notes over 7 days, 1 to 3 speakers, word timings, one failed note, one mid-transcription note that advances, transfers, simulated pairing with passkey step, Wi-Fi provisioning, device ticks (battery, periodic recording that adds notes), model downloads. (GitHub sync UI and fakes removed 2026-09-26; notes stay local, see issue #6.)
- Debug deep links for QA (debug builds only): `--es route home|device|settings|about|pair|note:demo-06`, `--ei onboarding <0-5>`, `--es stage empty|full|unpaired|paired|ready|models-missing`.

## Verified on the Pixel 7 Pro

- Onboarding welcome, permissions (real system dialogs), pair scan list, Home, note detail: rendered and inspected.
- Backdrop blur confirmed rendering (a 4 dp test radius showed list content refracted under the header and tab bar), then tuned to 18 dp and 24 dp.

## Verified on the Galaxy Note 10+ (final device)

- Full dark and light pass for 9 screens, saved to `docs/screenshots/<screen>-<dark|light>.png`; Pixel reference shots in `docs/screenshots/pixel/`.
- Fixes from review: waveform dynamics, player docked flush with the gesture inset, stronger bar tints for contrast, onboarding debug step, 200% font clipping on Home (fixed in code, not re-verified: the phone locked during the retake).
- DESIGN.md (tokens, glass recipe, contrast table, components, screens, device differences, gaps) and CONTRACT_REQUESTS.md are written.

## Orchestrator review round (done)

- Day grouping: not a logic bug (demo data regenerated at process start across midnight); grouping extracted to `Format.groupByDay`, 6 JVM tests in `app/src/test/.../DayGroupingTest.kt`, "Today" refreshes at midnight and on resume.
- Tab bar bottom fade, filter row "All" chip plus check mark plus edge fade, progress shows "80%" beside the stage label.
- 200% pass done (home, note, welcome); four clipping issues fixed.
- TalkBack: accessibility-tree audit with fixes (see DESIGN.md); a live by-ear walkthrough could not be scripted and is still open for a person.
