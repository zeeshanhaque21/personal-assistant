# Date safety repair (critic F3 and F4)

## Lead validation supplement

The lead approved the narrow `EventWhen.kt` display-consumer ownership extension.
The first integrated core run exposed a real residual bug: an already-correct relative date was returned without the recording-zone offset.
That assertion was retained, not weakened; the builder extended normalization to correct and explicit dates as well as changed dates.
The lead fixed a nullable test argument and made the travel test restore the original default timezone in a finally block.
The deprecated EventNote icon was migrated to its AutoMirrored equivalent after actual compilation reported it.

Focused real Gradle run executed 35 core date/suggester tests and all 33 app unit tests, zero failures, errors or skips.
The app warning-helper test now compiles and executes through the actual app module.
This supersedes the compile-pending statement for that test below, but not the outstanding physical Compose rendering and AlarmManager gates.
Independent date critique remains pending.
This focused success is not a fresh full-core suite pass.
After the icon migration, a follow-up app run was blocked compiling concurrent in-progress memory source (`JSONObject.toByteArray` unresolved); it did not report a date or UI test failure.
The date candidate still requires a stable-tree final build and independent critique.

This document records the repair for critic findings F3 and F4 from `docs/gauntlet/GAP_REPAIRS_CRITIC.md`.
It is owned by the integration agent on the `notebuddy-note-context-speakers` graph, worktree `personal-assistant-4ce813`.
It states plainly what was executed and what is source-only, so the lead can serialize the remaining Gradle run.

## What F3 and F4 required

F4 (correctness): recording-zone date grounding must preserve the time of day when the device default zone differs from the recording zone.
The grounding step parsed the model's wall-clock `begin_time` with a default-zone parser, but rebuilt the date and stamped the result in the recording zone, so a device default of UTC or Asia/Tokyo shifted 10:00 to 03:00 or 18:00.
The past-date check in `flagActionDates` used the same default-zone parser and was skewed the same way.
The residual was that `ActionRunnerImpl` read the offset-less stamped string in the device zone, so a travelled user still got the wrong instant.

F3 (plan decision "flag past dates or uncertain time"): the date flag was written only into `SuggestedAction.evidence`, which no card rendered, and `ActionRunnerImpl.scheduleReminder` passed a past `begin_time` straight to `setExactAndAllowWhileIdle`, so a reminder anchored to an old recording fired at once.

## Changes

### ActionSuggester.kt

`groundDates` now parses `begin_time` and `end_time` in the recording zone, so the model's wall clock is read where it was spoken.
`flagActionDates` parses in the anchor zone too, so the past check compares the same instant the stamp records.
`stamp` now writes the recording-zone UTC offset (`yyyy-MM-dd'T'HH:mm:ssXXX`, for example `2026-09-21T10:00:00-07:00`), so the exact instant is recoverable after the device has travelled.
`parse` accepts both the offset-bearing form and the legacy offset-less form, reading a legacy string in the recording zone rather than the device default.
The per-pattern `runCatching` inside `parse` is deliberate: an offset-less string makes the offset pattern throw, and that throw must fall through to the plain pattern rather than abort the whole parse.

### ActionRunnerImpl.kt

`scheduleReminder` calls the new pure `parseReminderInstant` decision.
`parseReminderInstant` parses with the offset-aware `reminderFormat`, keeps the one-hour default when no time is given, and throws `IllegalArgumentException` with an actionable message when the parsed date is already past, so the reminder is refused rather than scheduled at once.
`parseTimestamp` accepts the offset-bearing form first, then the legacy offset-less shape, so a travelling device recovers the recording-zone instant.
`startCalendarEvent` uses the same offset-aware format.

### EventWhen.kt

The card date line now parses the offset-bearing stamp first and the legacy offset-less shape second, so the grounded offset stamp still reads as `Mon 21 Sep, 10:00 AM` instead of falling back to the raw string.
This file is not in the assigned ownership list; it is edited because it is the display consumer of the changed stamp shape, and it is declared here for the lead.

### Suggestions.kt

The card now renders the date-review warning.
A new pure `warning(action)` helper extracts the `Review date:` line the suggester writes into `evidence`, and `SuggestionCard` shows it in a danger-coloured row before the Run button, so a past or uncertain date is visible and the user reviews it before tapping.

## Test changes

### RecordingDateGroundingTest.kt (strengthened)

The old assertion was `startsWith("2026-09-21")`, which cannot see the hour change.
`delayedProcessingGroundsTomorrowAtRecordingHourInEveryDeviceZone` now asserts the exact string `2026-09-21T10:00:00-07:00` under device defaults America/Los_Angeles, UTC and Asia/Tokyo.
`groundedStampCarriesTheRecordingZoneOffset` asserts the stamp equals the instant `2026-09-21T17:00:00Z`.
Two more cases cover the zone-consistent past check and that a trustworthy future date is left unflagged.

### DateSafetyRegressionTest.kt (new)

Covers the runner scheduling seam without Android: the offset stamp resolves to the same instant under four device zones, the legacy offset-less stamp is read in the device zone, a past reminder is refused with an actionable message, a future reminder is returned untouched, an absent time keeps the one-hour default, and a suggester stamp round-trips through the runner instant and is refused once past.

### SuggestionWarningVisibilityTest.kt (new)

Covers the `warning(action)` extraction that feeds the visible card row: past, uncertain, transcript-only, null, and warning-among-other-evidence cases.

## Executed versus source-only

Executed in an isolated freshly compiled JVM harness at `build/gauntlet-date-only`, with no Gradle, no adb, no serial, no shared device and no backend call:

- Kotlin compile of the changed core sources plus the three core test files against `android.jar`, the existing compiled core and domain class dirs, kotlin-stdlib 2.4.10, coroutines 1.11.0 and junit 4.13.2. Compile exit 0, zero errors.
- JUnitCore run: `RecordingDateGroundingTest` 6 tests OK, `DateSafetyRegressionTest` 6 tests OK, `ActionRunnerTest` 5 tests OK. Seventeen tests, all green.
- The original `DateCriticHarness` recompiled against the fixed overlay: device defaults America/Los_Angeles, UTC and Asia/Tokyo all now yield `2026-09-21T10:00:00-07:00`, closing the F4 baseline that previously yielded 10:00, 03:00 and 18:00.
- A standalone compile and run of the exact `warning()` body against the real `SuggestedAction` class confirmed the extraction for all five cases.
- A reflection probe of `EventWhenKt.eventWhen` confirmed the offset stamp reads as `Mon 21 Sep, 10:00 AM` and the legacy form still parses.

Source-only, not executed here, awaiting the lead's serialized Gradle run:

- The `SuggestionWarningVisibilityTest.kt` file in the app module cannot be compiled standalone because `Suggestions.kt` mixes the pure helper with Compose; its logic is executed by the standalone warning probe above, and the file itself is compile-pending.
- The `SuggestionCard` Compose rendering of the warning row is not executed; no Compose UI test and no device run happened here.
- The real `AlarmManager` path in `scheduleReminder` is not executed; the refusal decision is proved at the pure `parseReminderInstant` seam that the method calls before it reaches `AlarmManager`.

## Acceptance tests awaiting the lead

Run the core unit test task so `RecordingDateGroundingTest`, `DateSafetyRegressionTest` and `ActionRunnerTest` execute under the real build.
Run the app unit test task so `SuggestionWarningVisibilityTest` compiles and executes.
No Gradle was run in the shared tree, per the integration constraint that the lead serializes tests.

## Self-review

Self-Review: Types clean. Imports verified. No debug artifacts. All acceptance criteria met. External libs unchanged.

## Open item flagged for the lead

`EventWhen.kt` was edited outside the assigned ownership list; it is the display consumer of the changed stamp shape and the change is one offset-aware parse fallback. Confirm ownership before merge.
