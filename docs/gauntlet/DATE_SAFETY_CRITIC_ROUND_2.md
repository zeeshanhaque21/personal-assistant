# Date safety critic, round 2 (F3 and F4)

Independent recheck of the working tree on top of HEAD `21e37db`, with the uncommitted `StrictDate.kt` repair.
Reviewed: `StrictDate.kt` (new), `ActionSuggester.kt`, `ActionRunnerImpl.kt`, `EventWhen.kt`, `Suggestions.kt`, `DateSafetyRegressionTest.kt`, `ActionSuggesterTest.kt`.
No source, git, device or shared Gradle state was mutated.
No Compose, physical device or real `AlarmManager` result is claimed.

## Verdict: FAIL

Round 1 findings D1, D2, D5 and D6 are closed.
D3 and D4 are only partly closed.
Four finite blockers remain (B1 to B4) plus one strictness leak (B5).

## What was executed

Fresh compile from current source only into `build/gauntlet-date-critic-round2/out` (gitignored, project local).
Compiled files: `StrictDate.kt`, `ActionSuggester.kt`, `ActionRunnerImpl.kt`, `EventWhen.kt`, Kotlin 2.4.0 from the Gradle 9.7.1 `lib`.
The probe prints the code source of each class and all four load from `build/gauntlet-date-critic-round2/out/`, so no stale compiled class hides the new parser.
Source sha1 before and after the run are identical (`build/gauntlet-date-critic-round2/src.sha`).
The probe restores the default `TimeZone` in `finally`; output ends `default tz restored: true`.
Rerun:

```
B=build/gauntlet-date-critic-round2
source $B/cp.env
java -cp "$K" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -jvm-target 17 \
  -Xfriend-paths=$B/out -d $B/probeout -cp "$B/out:$CP" $B/probe/Round2Probe.kt
java -cp "$B/probeout:$B/out:$CP" Round2ProbeKt     # output saved in $B/run.txt
java -cp "$B/probeout2:$B/out:$CP" ExtraKt          # $B/probe2/Extra.kt
```

`K` is the Kotlin compiler jar list from the Gradle 9.7.1 `lib` directory.
`CP` is the built core and domain classes, `android.jar` (API 34) and the harness aar jars.
The JUnit suites were not run by this critic.

## Blockers

### B1: explicit-offset begin is shifted but its end is not (bogus multi-day span)

`ActionSuggester.kt:302` computes `shiftDays` and `:303` moves begin even when `explicitBegin` is true.
`ActionSuggester.kt:307` then refuses to shift the end when `explicitBegin || endExplicit`.
The comment at `:297` says an explicit offset "is never moved", which the code does not do.
Proof (`run.txt` D3), recording zone Los Angeles, transcript says "tomorrow":

```
begin 2026-10-03T10:00:00-07:00 end 2026-10-03T11:30:00-07:00 -> begin=2026-09-21T10:00:00-07:00 end=2026-10-03T11:30:00-07:00 span=17370min (want 90)
begin 2026-10-03T23:00:00-07:00 end 2026-10-04T01:00:00-07:00 -> begin=2026-09-21T23:00 end=2026-10-04T01:00 span=17400min (want 120)
begin wall, end explicit -> span=17400min ; begin explicit, end wall -> span=17400min
```

The offsetless overnight case is correct (span 120 shifted and unshifted) and multi-zone spans are 180 minutes in Los Angeles, Tokyo, UTC and Auckland.
Fix: drop the `explicit*` conditions at `:307` and apply the same `shiftDays` to the end, or skip the shift for both when begin is explicit.
Add a test with explicit begin and end and a wrong date asserting equal span.

### B2: invalid or negative end (and invalid begin) still reach the calendar prefill

`ActionRunnerImpl.kt:127` turns a non-blank unparseable begin into `System.currentTimeMillis()`.
`ActionRunnerImpl.kt:128` turns a non-blank unparseable end into begin plus one hour, and passes `end < begin` straight to `EXTRA_EVENT_END_TIME`.
`groundDates` leaves an invalid end raw (`ActionSuggester.kt:305`) and `flagActionDates` (`:202-216`) never inspects `end_time`, so no card warning exists.
Proof (`run.txt` D3):

```
end "11am"                         -> end_time=11am kept raw
end "2026-02-31T11:00:00"          -> end_time=2026-02-31T11:00:00 kept raw
end 09:00 before begin 10:00       -> span=-60min, flag=null
```

`startCalendarEvent` is private and needs a `Context`, so lines 127 to 128 are source evidence, not executed.
The one-hour default is only documented for a blank value; the reminder path already refuses a non-blank invalid value (`:335-347`), the calendar path does not.
Fix: in `startCalendarEvent` default only when blank, otherwise throw the same "re-suggest" `IllegalArgumentException`, and refuse `end <= begin`.
Also add an end warning in `flagActionDates` ("end time is invalid or before begin").

### B3: a begin shifted onto a DST gap or overlap is silently resolved and stamped certain

Own-day gap and overlap are handled: offsetless `2027-03-14T02:30:00` and `2026-11-01T01:30:00` stay raw, are flagged uncertain, and the runner returns null (`run.txt` D4).
The shift path bypasses that check because `addDays` (`ActionSuggester.kt:381-385`) uses lenient `Calendar.add`.
Proof, recording zone Los Angeles:

```
"Meet tomorrow" begin 2027-03-20T02:30:00 (tomorrow = 2027-03-14) -> 2027-03-14T03:30:00-07:00   (no flag)
"Meet tomorrow" begin 2026-11-07T01:30:00 (tomorrow = 2026-11-01) -> 2026-11-01T01:30:00-08:00   (guessed occurrence, no flag)
shifted end onto gap 2027-03-20T02:30:00                           -> 2027-03-14T03:30:00-07:00
```

Fix: after `addDays`, require `StrictDate.zoneProblem(...) == NONE` for offsetless sources; otherwise leave the call raw so the existing uncertain flag fires.
Note `StrictDate.zoneProblem` (`StrictDate.kt:135-150`) has no production caller, only tests.

### B4: a time-only begin is anchored to the real clock day, not the recording day

`StrictDate.kt:93-94` accepts `HH:mm`, and `ActionSuggester.parse` (`:404-409`) calls `resolve` without `onDateMillis` (`StrictDate.kt:158-163`), so the date is the processing day.
Proof (`run.txt` D8), recording on 2026-09-20, processed on 2026-10-03:

```
"see you at the cafe", begin "10:00" -> begin_time=2026-10-03T10:00:00-07:00, flag=null
```

The wrong day is stamped certain and unflagged.
With "tomorrow" it grounds correctly, only because the shift overrides the day.
Fix: pass the anchor `nowMillis` as `onDateMillis` in `groundDates` and `flagActionDates`, or treat a time-only begin as uncertain.

### B5: zone names leak through the `Z` patterns (strictness hole)

`StrictDate.kt:84,86` use the `Z` pattern, and `SimpleDateFormat` accepts general zone names there, including after a space.
Proof (`run.txt` D2 and `Extra.kt`), the probe `StrictDate.parse` results:

```
2026-10-03T10:00:00 PST  -> Instant 18:00Z   (stamped 11:00-07:00, flag=null)
2026-10-03T10:00:00CST   -> Instant 16:00Z   (US Central)
2026-10-03T10:00:00IST   -> Instant 08:00Z   (resolved as Israel, not India or Ireland)
2026-10-03T10:00:00BST   -> Instant 09:00Z
```

Abbreviations are ambiguous and JVM and Android resolve them differently, so this is an unflagged guessed instant.
`explicitZone` returns null for `...PST` (`run.txt` D5), so the card then renders in the device zone, a second inconsistency.
Fix: pre-validate with a regex such as `^\d{4}-\d{2}-\d{2}([T ]\d{2}:\d{2}(:\d{2}(\.\d{1,3})?)?)?(Z|[+-]\d{2}:?\d{2})?$` before the formatters.

## Low

A two-digit year is accepted: `26-10-03T10:00:00` parses as year 26 (`Extra.kt`); it is flagged past, not silent.
A one-digit fraction `.5` is read as 5 ms (`SimpleDateFormat` `SSS` semantics); the stamp truncates to seconds so the effect is under one second.
Arabic-Indic digits parse; harmless.

## Verified passing

D1: space, `HH:mm`, `T`-`HH:mm`, date-only and `.SSS` offsetless inputs are grounded and stamped with `-07:00`, with identical instants in Los Angeles, UTC and Tokyo device zones (`run.txt` D1).
Date-only lands at local midnight `2026-09-21T00:00:00-07:00`.
Wrong-date non-`T` inputs are corrected by "tomorrow" (D1b).
D2: `2026-02-31`, `T25:61`, `banana`, `+25:00`, `2026-13-01`, trailing `x` after an offset and `next tuesday` stay raw, parse `Invalid`, give `null` in the runner and flag "uncertain" (D2).
D2b: `+0700` gives 03:00Z, `.000-08:00` gives 18:00Z, `+0530` gives 04:30Z, `Z` gives 10:00Z, all identical in three device zones.
D4: own-day gap and overlap are refused or uncertain; an explicit offset in a gap or overlap is honoured as that instant.
D5: `eventWhen` shows the recorded zone clock in all three device zones for colon, compact, fraction and `Z` forms; invalid input returns null; an invalid end drops to begin only.
D6: blank and whitespace keep the one-hour default; past, `banana`, `next tuesday`, `2026-02-31` and trailing garbage are refused; messages say "re-suggest" and never "edit".
Past refusal and the warning helper are retained: `Suggestions.kt:299-306`, `SuggestionWarningVisibilityTest` (4 tests), no diff under `app/android/app`.
The only `AlarmManager` scheduling site is still `scheduleReminder` after `parseReminderInstant`; the real alarm call is not executed.

## Test gaps to add with the repairs

Explicit begin and end with a wrong date asserting equal span (B1).
Calendar prefill with invalid end, negative end and invalid begin asserting refusal (B2).
Shift onto DST gap and overlap days asserting the call stays raw and flagged (B3).
Time-only begin under delayed processing asserting the recording day or an uncertain flag (B4).
`PST`, `CST`, `IST` and `UTC` suffixes asserting `Invalid` (B5).
