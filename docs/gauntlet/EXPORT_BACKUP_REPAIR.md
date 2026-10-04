# Export honesty and backup quarantine repair

Candidate addresses independent software critic findings F5 and F7 from issue #26.

## Reproduction and repair

Added actual `NoteShareExport.renderTranscript` regressions for a legacy note and coordinates without a known fix timestamp.
The first focused run executed 27 export tests, with exactly the two new regressions failing.
The renderer now emits `Recorded: unknown` separately from the note-created timestamp when recording start was not captured.
Persisted recording-start validity no longer depends on unrelated note creation time.
Coordinates with missing fix age explicitly state that freshness cannot be verified.

Added a parsed-policy regression requiring the private file root to be excluded from all three backup transports.
It failed against the original XML, which excluded only the canonical voice-library filename, not timestamped quarantine copies.
Both XML policies now exclude file-domain root `.` in addition to their explicit documented exclusions.
This deliberately prevents automatic migration of any file-domain data, including existing quarantines and future private-file names.
Preferences outside the file domain retain their previous policy.
No existing files were deleted or relocated.

## Executed proof

From `app/android`, with Java 17 and the existing Android SDK configured:

```sh
rtk proxy ./gradlew :core:testDebugUnitTest --tests '*CorrectionBackupPolicyTest' --tests '*NoteShareExportTest' --console=plain --max-workers=1
```

Final run: BUILD SUCCESSFUL.
JUnit XML: 27 export tests and two backup-policy tests, zero failures, errors or skips.
This establishes production-renderer behavior and parsed backup-policy intent only.
Actual Android backup transport and actual receiving-app playback remain unverified.
Independent critic approval is still required.
