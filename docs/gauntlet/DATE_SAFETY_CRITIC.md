# Date safety independent critic

## Provenance and verdict

Preserved from the critic's returned report after its write was denied.
The critic freshly compiled ActionSuggester.kt, ActionRunnerImpl.kt and EventWhen.kt against the built dependencies and ran JVM probes with different device default zones.
The reviewed date candidate is `d9b9ca7`.
The critic did not execute Gradle or use the device.
Its scratch probes were outside the project and are not durable repository evidence; future reproductions must be project-local.

Verdict: FAIL.
The original already-correct and explicit-date travel falsifier is fixed, but three additional temporal correctness defects remain.
Lead Gradle suite success does not override these independently reproduced cases.

## Blocking findings

### D1: supported model time shapes bypass grounding

Space-separated, minute-only and date-only shapes accepted elsewhere are not all accepted by the grounding parser.
Unparsed calls remain unstamped and can represent different instants after travel.
The uncertain warning does not make the timestamp safe.
Required proof covers those input shapes through grounding and execution in Los Angeles, UTC and Tokyo.

### D2: lenient and partial parsing silently changes dates

February 31 rolls into March, 25:61 rolls into the next day, and trailing garbage is ignored.
Compact offsets and fractional-second offset forms can be consumed only partially, losing their explicit offset.
Normalized invalid values can then lose their uncertainty warning.
Use one strict parser that consumes the entire input, tries supported offset forms before offsetless forms and returns failure rather than rolling invalid fields.

### D3: shifted overnight events invert their span

Grounding a wrong-day event with a 23:00 start and next-day 01:00 end places both on the same grounded day.
The resulting end is 22 hours before the start.
Move the end by the same calendar-day delta as the begin, preserving its own relative date, and test shifted and unchanged overnight events.

## Additional safety and clarity findings

DST nonexistent times are silently rolled and ambiguous wall times silently select an occurrence without a warning.
EventWhen formats in the device zone despite a comment claiming the recording-local clock is preserved.
Past-reminder failure text suggests editing even though that card has no editing surface.
The critic confirms past reminders are refused before scheduling, but malformed values currently fall back to scheduling an hour later.
The repair brief requires refusing explicit invalid reminder values rather than inventing their instant; any existing blank-value default must remain explicit and tested.

## Independently passing checks

Already-correct and explicit T-form dates receive recording-zone offsets and resolve to the same instant across travel.
Valid colon-offset and Z values preserve their instant.
Same-day event duration survives the tested grounding shift.
The past-reminder decision seam refuses past dates.
Review-date warning matching does not trigger on a mid-line quoted phrase.

## Acceptance limits

The critic did not verify physical warning rendering or actual AlarmManager firing.
The lead separately executed the app warning-helper unit tests through the actual app module.
The date builder has resumed against the exact reproduced parsing and overnight cases.
No repair candidate has been deployed based on this report.
