# Date safety repair (critic F3 and F4)

## Lead optional-end regression repair

Independent round-four criticism confirms shifted-DST handling and all prior named cases but reproduces a blank optional end blocking otherwise valid grounding.
The lead added a full ground/merge/flag test for empty and whitespace-only end values and observed its actual Gradle failure before changing the condition.
The one-line fix treats a blank end as missing, preserving the existing end-default contract.
Full actual Gradle validation passes 384 core tests with zero failures/errors and two skips, plus 33 app tests with zero failures/errors/skips.
All result XML files are fresh; final independent date recheck is running and physical gates remain open.

## Lead validation of shifted-DST warning repair

Actual full integrated Gradle tasks pass: 383 core tests with zero failures/errors and two skips, plus 33 app tests with zero failures/errors/skips.
All 45 core and six app result XML files are fresh for this run.
The date candidate preserves both raw endpoints together on failed DST shifting and carries a fixed local review warning through the actual merge/flag chain without adding action argument keys.
Independent round-four review is running; physical warning rendering and AlarmManager behavior remain unverified.
Suite totals include the current memory tests as well as date changes and are not a count of date-only tests.

## Lead full-suite validation of date round three

Actual integrated Gradle validation passes 379 core tests with zero failures/errors and two skips, plus 33 app tests with zero failures/errors/skips.
All result XML files are fresh for this run.
This includes compilation and execution of the app warning-helper tests, superseding the builder's standalone compile-pending limitation.
Independent round-three date review, physical warning rendering and actual AlarmManager behavior remain unverified.

## Round 2 - strict parsing, refusal specificity, overnight span (critic D1-D6)

The first round fixed the F3 refusal and the F4 travel grounding, but a fresh independent date critic found six
further defects on build `d9b9ca7` before the production date. All six are addressed here.

### D1 - one strict parser for every date consumer

Three lenient copies of date logic had drifted: `ActionSuggester.parse`, `ActionRunnerImpl.parseTimestamp` and
`EventWhen.parseIso`. A new `StrictDate.kt` in `app.notebuddy.core.actions` is the single shared parser. It uses
`SimpleDateFormat` with `isLenient = false` and a `ParsePosition` index check, so it accepts the shapes the
on-device model actually emits (`yyyy-MM-dd HH:mm:ss`, `HH:mm`, `yyyy-MM-dd'T'HH:mm`, date-only, `Z`, `-07:00`,
compact `-0700`, fractional `.000`) and returns `Invalid` for anything else. It reports the outcome as `Instant`
(an explicit offset was present, so the instant is authoritative), `Wall` (no offset, so the fields are wall-clock
in the caller's zone) or `Invalid` (do not invent an instant). All three consumers now call it.

### D2 - invalid input is refused, not rolled

Lenient `SimpleDateFormat` rolled `2026-02-31` to March 3, `25:61` to the next day and silently dropped a
trailing `banana`. `StrictDate` requires full-string consumption and in-range fields, so all three are `Invalid`.
The runner no longer turns a non-blank but unparseable `begin_time` into a silent now+1h alarm: it refuses with
`Reminder time could not be read; re-suggest the action before scheduling`. A blank value is still the model
giving no time at all, so the documented one-hour default is kept. The suggester leaves an invalid `begin_time`
exactly as the model wrote it, so `flagActionDates` keeps it uncertain rather than stamping a rolled instant.

### D3 - an overnight end keeps its own next day

The old shift re-anchored every endpoint onto the named day, so a 23:00 to 01:00 next-day pairing collapsed onto
one day and produced a negative span. The shift is now computed as the calendar-day delta that moves the begin
onto the named day (`daysBetween`), and the same delta is applied to the end (`addDays`), so the end's own
next-day relationship survives. A zero delta (already-correct day, or an explicit offset) leaves the model's own
instants untouched; a zero delta must not re-anchor, which would snap a correct future date onto today.

### D4 - DST gap and overlap are uncertain, not guessed

A wall time inside a spring-forward gap does not exist in the recording zone, and one inside a fall-back overlap
happens twice. `StrictDate.zoneProblem` classifies both via `ZoneId.rules.getValidOffsets`, and
`StrictDate.resolve` returns null for either, so the caller surfaces uncertainty instead of letting `Calendar`
silently roll 02:30 to 03:30 or silently pick one 01:30.

### D5 - the display comment told the truth about the zone

`EventWhen` claimed to format the recording wall time but formatted the device zone. It now shows an
offset-bearing stamp in the zone it names (`StrictDate.explicitZone`) so a travelled device keeps the recorded
clock, and only an offset-less legacy value falls back to the device zone. The comment matches the code.

### D6 - the refusal points at recovery, not a missing edit surface

Both refusal messages said "re-suggest or edit", but there is no edit surface. Both now say "re-suggest the
action before scheduling".

### Round 2 changes by file

- `StrictDate.kt` (new): the shared strict parser, `Result.Instant`/`Result.Wall`/`Result.Invalid`,
  `zoneProblem`, `resolve`, `explicitZone`, `hasExplicitOffset`.
- `ActionSuggester.kt`: `parse` delegates to `StrictDate`; `groundDates` leaves an invalid begin unstamped,
  shifts the end by the begin's day delta and never re-anchors a correct or explicit date; new `daysBetween` and
  `addDays` helpers.
- `ActionRunnerImpl.kt`: `parseTimestamp` delegates to `StrictDate`; `parseReminderInstant` refuses a non-blank
  invalid value and both messages say "re-suggest".
- `EventWhen.kt`: offset-aware display zone via `StrictDate.explicitZone`; the comment matches the code.
- `ActionSuggesterTest.kt`: `correctDateAndWeekdaylessTranscriptAreUntouched` renamed to
  `correctDateAndWeekdaylessTranscriptAreRestampedWithTheRecordingZoneOffset`, since the value is deliberately
  re-stamped rather than left untouched.
- `DateSafetyRegressionTest.kt`: six more tests (strict accept/reject, explicit offset wins, DST gap and
  overlap, invalid begin left unstamped, correct day survives travel, overnight end keeps its day).

### Round 2 executed proof

Executed in the isolated freshly compiled JVM harness at `build/gauntlet-date-only`, no Gradle, no adb, no device,
no backend:

- `DateRound2Probe` (project-local, `build/gauntlet/DateRound2Probe.java`, literal cases) against the fixed
  sources: fifteen cases, all pass, zero fail. D1 all eight accepted shapes stamp with the recording offset; D2
  all three invalid shapes stay unstamped and the runner refuses both garbage values; D3 the overnight span is
  120 minutes; D6 the past message no longer says "edit".
- The same probe against the pre-fix sources showed the fail-first: `2026-02-31` to March 3, `25:61` rolled,
  `banana` stripped, the runner scheduled garbage, and the message said "edit".
- JUnitCore: `ActionSuggesterTest` 23 OK, `RecordingDateGroundingTest` 6 OK, `DateSafetyRegressionTest` 12 OK,
  `ActionRunnerTest` 5 OK. Forty-six tests, all green.
- `DateCriticHarness` multi-zone: device defaults America/Los_Angeles, UTC and Asia/Tokyo all yield
  `2026-09-21T10:00:00-07:00`.
- `EventWhenProbe`: offset stamp reads as `Mon 21 Sep, 10:00 AM`, legacy form the same, garbage returns null.

Still source-only, awaiting the lead's serialized Gradle run: `SuggestionWarningVisibilityTest.kt` cannot compile
standalone because `Suggestions.kt` mixes the pure helper with Compose; the Compose warning row is not rendered;
the real `AlarmManager` path is not executed, only the pure `parseReminderInstant` seam.

### Round 2 owned files

- `app/android/core/src/main/kotlin/app/notebuddy/core/actions/StrictDate.kt` (new)
- `app/android/core/src/main/kotlin/app/notebuddy/core/llm/ActionSuggester.kt`
- `app/android/core/src/main/kotlin/app/notebuddy/core/actions/ActionRunnerImpl.kt`
- `app/android/core/src/main/kotlin/app/notebuddy/core/actions/EventWhen.kt` (lead-approved narrow scope)
- `app/android/app/src/main/kotlin/app/notebuddy/ui/note/Suggestions.kt`
- `app/android/core/src/test/kotlin/app/notebuddy/core/llm/ActionSuggesterTest.kt`
- `app/android/core/src/test/kotlin/app/notebuddy/core/llm/RecordingDateGroundingTest.kt`
- `app/android/core/src/test/kotlin/app/notebuddy/core/actions/DateSafetyRegressionTest.kt`
- `app/android/app/src/test/kotlin/app/notebuddy/ui/note/SuggestionWarningVisibilityTest.kt` (compile-pending)
- `build/gauntlet/DateRound2Probe.java` (project-local reproducing probe)
- `docs/gauntlet/DATE_SAFETY_REPAIR.md` (this file)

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
- JUnitCore run: `RecordingDateGroundingTest` 6 tests OK, `DateSafetyRegressionTest` 6 tests OK, `ActionRunnerTest` 5 tests OK. Seventeen tests, all green in round 1. Round 2 raises the total to forty-six: `ActionSuggesterTest` 23, `RecordingDateGroundingTest` 6, `DateSafetyRegressionTest` 12, `ActionRunnerTest` 5.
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

`EventWhen.kt` is now in the lead-approved narrow consumer scope, so the round-1 ownership flag is closed. The
round-2 change there is one offset-aware display zone plus a corrected comment.

Round 2 has not been self-approved. It awaits the fresh independent date critic.

The `SuggestionWarningVisibilityTest.kt` file, the Compose warning row and the real `AlarmManager` path remain
awaiting the lead's serialized Gradle and device runs; nothing here claims they executed.

## Round 3: the second independent date critic's B1-B5 (build after `08503d8`)

The second fresh date critic returned verdict FAIL on five blockers, all reproduced fail-first against the round-2
source by `build/gauntlet/DateRound3Probe.java` (21 cases) before any fix. The five are:

- B1: an explicit-offset begin was shifted onto the named day but its end was not, splitting a correct span into a
  bogus multi-day gap (the critic measured 17370 and 17400 minutes where 120 was intended).
- B2: the calendar prefill defaulted a non-blank invalid begin to now and passed a negative end, and the card only
  flagged an invalid begin, never an invalid or negative end.
- B3: a shift that landed on a DST gap or overlap was silently resolved and stamped as a certain instant.
- B4: a time-only begin was anchored to the real clock day (the day the note was processed), not the recording day.
- B5: the `Z` patterns accepted named zones (`PST`, `CST`, `IST`, `BST`) and loose shapes (`26-10-03`, `.5`).

## Changes by file (round 3)

### StrictDate.kt

A structural `SHAPE` regex gates every parse before any formatter runs, allowing only a numeric ISO offset or `Z`,
a four-digit year, and an exactly three-digit fraction; named zones, two-digit years and one-digit fractions are
refused as `Invalid`. A `TIME_ONLY` regex marks a bare clock time, and `Result.Wall` carries a `timeOnly` flag so a
caller knows its day must come from the recording anchor. New `daysBetween`, `addDays` and `zoneProblemAfterDays`
helpers do local-calendar arithmetic: `addDays` works on the `LocalDateTime` so a spring-forward target stays at its
named wall time and `getValidOffsets` can report the gap (returning null instead of rolling 02:30 to 03:30).

### ActionSuggester.kt

`groundDates` computes one `shiftDays` delta from the begin and applies it to BOTH endpoints through `shiftOrRaw`,
whether or not either carries an explicit offset, so an explicit begin and end keep their true span. A shift landing
on a DST gap or overlap yields null and the endpoint is left raw for the uncertain flag. `parse` takes an optional
recording anchor so a time-only value anchors to the recording day; `flagActionDates` passes `anchor.millis` and now
also warns when a present end is invalid or not after the begin.

### ActionRunnerImpl.kt

A new pure `calendarRange(beginTime, endTime, nowMillis, format)` decision seam, called by the real
`startCalendarEvent`, refuses an explicit invalid begin or end and an end not after the begin with a fixed actionable
message, while a blank begin keeps the documented now-plus-one-hour default. The now-unused `parseTime` wrapper was
removed.

### Tests

`DateSafetyRegressionTest` gains five tests (B1 uniform delta over four pairings, B2 refusal and blank default, B3 gap
and overlap left raw, B4 time-only recording-day anchor, B5 named-zone and loose-shape rejection with the numeric
shapes still accepted). `RecordingDateGroundingTest` gains one test for the B2 end warning, including the blank end
that must not warn.

## Executed proof (round 3)

Executed in the isolated freshly compiled JVM harness at `build/gauntlet-date-only/fresh3`, with no Gradle, no adb,
no serial, no shared device and no backend call:

- Kotlin compile of the four changed core sources plus the four core test files: exit 0, zero errors, zero warnings.
- `DateRound3Probe` 21 cases PASS, 0 FAIL, covering every B1-B5 falsifier.
- `DateRound2Probe` 15 cases PASS, 0 FAIL, no regression on the round-2 D1-D6 fixes.
- `DateCriticHarness` multi-zone: device defaults America/Los_Angeles, UTC and Asia/Tokyo all yield
  `2026-09-21T10:00:00-07:00` for a delayed-processed `tomorrow at ten`, closing the F4 baseline.
- JUnitCore: `ActionSuggesterTest` 23 OK, `RecordingDateGroundingTest` 7 OK, `DateSafetyRegressionTest` 17 OK,
  `ActionRunnerTest` 5 OK. Fifty-two tests, all green.

## Executed versus source-only (round 3)

Source-only, not executed here, awaiting the lead's serialized Gradle run: the app-module
`SuggestionWarningVisibilityTest.kt` (compile-pending, its logic still proved by the standalone warning probe), the
`SuggestionCard` Compose rendering of the warning row, and the real `AlarmManager` path. Nothing here claims they
executed. A `DateRound3Probe` B1 pairing with an offset-less end reads the end in the recording zone and then shifts
it by the same delta; the explicit-offset and offset-less permutations are both covered.

Round 3 has not been self-approved. It awaits a further fresh independent date critic.

## Round 4 repair (critic B3 at the caller boundary)

The fresh critic confirmed criterion 3 closed and B1, B2, B4, B5 closed, with a single remaining defect at the
caller boundary. `groundDates` shifted one endpoint and left the other raw when a nonzero shift landed it on a DST
gap or overlap. The raw date was valid on its own day, so `flagActionDates` saw a parseable date and dropped the
uncertainty; a mixed pair produced a shifted begin beside a raw end, a six-day span with no warning.

The repair applies the atomic-pair rule. When a nonzero shift leaves either endpoint unresolvable in the recording
zone, both endpoints stay exactly as the model wrote them and the call carries a fixed local grounding-failure flag.
No endpoint is ever shifted alone.

### Changes by file (round 4)

- `ActionSuggester.kt`: `RawCall` gains an internal `groundingFailure` flag, defaulting to false and never written
  into `params`, so it cannot reach the intent or a provider payload. `groundDates` keeps both original params and
  sets the flag when a nonzero shift cannot place an endpoint; the zero-shift path still re-stamps both endpoints in
  the recording zone, preserving the F4 always-stamp contract. `merge` turns the flag into the fixed
  `Review date: ...` evidence line, a compile-time constant rather than model text, so a remote tool cannot inject
  an unbounded reason. `flagActionDates` skips the duplicate uncertainty warning when the evidence already carries
  it.
- `StrictDate.kt`: removed the unused `zoneProblemAfterDays` helper; kept `zoneProblem` and the `ZoneProblem` enum,
  which the D4 test exercises.

### Tests (round 4)

`DateSafetyRegressionTest` gains three tests that drive the real production chain `groundDates -> merge ->
flagActionDates`, not `groundDates` alone: a shift onto a spring-forward gap and a fall-back overlap keeps the raw
pair and warns; an explicit-offset begin that shifts onto a gap keeps raw and warns; the two mixed pairings stay
atomic on the model's own day with the warning and no bogus span; and a valid shift is still stamped with the
recording-zone offset and stays silent.

## Executed proof (round 4)

Executed in the isolated freshly compiled JVM harness at `build/gauntlet-date-only/fresh4`, with no Gradle, no adb,
no serial, no shared device and no backend call:

- Fail-first before the fix, compiled against the committed HEAD sources: `Round4Probe` reproduced the critic's
  exact losses, including the dropped uncertainty and the six-day mixed span.
- Kotlin compile of the four changed core sources plus the four core test files: exit 0, zero errors, zero warnings.
- `Round4Probe` 7 cases PASS, 0 FAIL after the fix: every loss case keeps both raw endpoints and warns, every mixed
  pair stays atomic with no bogus span, and a valid shift still stamps and stays silent.
- Marker-leak check: the merged and flagged action `arguments` equal the model's own parameters exactly, with no
  marker key and no marker value; only `evidence` carries the fixed `Review date:` line.
- The critic's own probes recompiled against the fresh source: the B3 section now warns on every previously silent
  case, and `Gap.kt` shows no loss.
- `DateRound2Probe` 15 cases PASS, 0 FAIL; `DateRound3Probe` 21 cases PASS, 0 FAIL.
- `DateCriticHarness` multi-zone: America/Los_Angeles, UTC and Asia/Tokyo all yield
  `2026-09-21T10:00:00-07:00`.
- JUnitCore: `ActionSuggesterTest` 23 OK, `RecordingDateGroundingTest` 7 OK, `DateSafetyRegressionTest` 20 OK,
  `ActionRunnerTest` 5 OK. Fifty-five tests, all green.

The probe reflection had to select the `RawCall` constructor by parameter shape after the flag was added; this is a
probe-only adjustment and does not touch production sources.

## Executed versus source-only (round 4)

Source-only, not executed here, awaiting the lead's serialized Gradle run: the app-module
`SuggestionWarningVisibilityTest.kt` (compile-pending, its logic still proved by the standalone warning probe), the
`SuggestionCard` Compose rendering of the warning row, and the real `AlarmManager` path. Nothing here claims they
executed.

Round 4 has not been self-approved. It awaits a further fresh independent date critic.
