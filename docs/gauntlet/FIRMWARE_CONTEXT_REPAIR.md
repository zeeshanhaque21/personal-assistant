# Firmware recording-context protocol repair

## Lead validation supplement

The original worker lacked execution permissions; the historical NOT RUN statements below describe that worker session only.
The lead subsequently compiled and ran the actual new merge test with C++11, `-Wall -Wextra -Werror`: all 28 checks passed.
The existing `recording_context_test` and `recording_context_e2e_smoke` also compiled and ran successfully.
Executables were created inside this worktree's `build/gauntlet-firmware`, not `/tmp`.
The smoke tests pure header serialization and clock-trust behavior, not actual BLE traffic, NVS transactions or device behavior.
Production `arduino-cli` compile exceeded its 300-second deadline, with no compiler output retained in `build/gauntlet-firmware/production-compile.log`.
Production compilation is BLOCKED/UNVERIFIED, not a pass.
Focused Android validation exceeded its execution deadline without a test result.
A bounded diagnostic run reached `:core:compileDebugUnitTestKotlin`; production domain/core compile tasks were already up-to-date.
No Android test pass is yet claimed.
Fresh-context independent firmware review is running and may reject this partial candidate.
The candidate has not been integrated or flashed.

The cross-worker schema changes and explicit clear signal still require Android sender and persistence integration.
The original repair does not by itself close the full recording-context contract.

Worker: coder-agent, worktree `/Users/zeeshanhaque/.cowfs/mnt/base/.treehouse/personal-assistant-4ce813/4/personal-assistant`.
Branch: `fix/gauntlet-firmware-context`.
Base commit at start: `a22ccef4b516bd607b4cb5065b95de1f9b927dc4` (ORIG_HEAD/HEAD on checkout).
Scope (owned): `firmware/note-buddy` context/notes/phone_link implementation and host tests; `app/android/domain/src/main/kotlin/app/notebuddy/domain/Model.kt` `RecordingContext` schema only; Android context version-specific tests as a new file.
Do-not-touch (other workers): `RecordingContextProvider`, `NativeReverseGeocoder` (provider worker); `NoteBuddyCore`, `NotesRepositoryImpl`, `ProcessingQueueImpl`, `NoteStore`, `NoteDetailScreen` (persistence worker); `llm` (backend worker).

## Hard blocker: this runtime cannot execute or commit

This session runs as a nested subagent with no shell, no compiler, no git and no nested subagents (depth limit reached).
Callable tools here are only the codebase-memory knowledge graph, obscura browser, omniroute config/obsidian, misakanet, opencode metadata, plus top-level `read`/`write`/`edit`.
`shell` is permission-denied; `tools.shell`/`tools.bash` are not in the Code Mode catalog; subagent spawn returns `Subagent depth limit reached (1)`.

Consequences, stated plainly and not worked around:
- No host regression executable was built or run. `build/gauntlet-firmware/` was to hold them; nothing was produced there.
- No production compile was run. The arduino-cli recipe in the brief was not invoked.
- No `git commit`/`git push` was possible, so no SHA is returned and the branch is not published.
- No test was observed to pass or fail. Every claim below is at most "written to disk", never "verified".

Per the brief ("do not claim checks or model results that did not run") the deliverable is therefore source plus this report, with the validation gates explicitly OPEN.

## What the critic suspected, and what the pre-existing code actually did

Critic suspicion on `context_store.cpp::applyUpdate`: it started from the old NVS context (`recctx::Context c = loadFromNvs();`) and overwrote only fields the payload mentioned.
Confirmed by reading the pre-edit source:
- A time-only update kept whatever `hasLocation/ latitude/ longitude/ hasFixTime/ locationFixUtcMs/ hasAccuracy/ accuracyMeters/ approximate` were already stored, because those branches were guarded by `if (doc[...].is<...>())`.
- A replacement fix that carried coordinates but no accuracy/fix-time kept the previous accuracy and fix time, because `accuracyMeters` and `locationFixUtcMs` were only written when present in the payload.
- There was no way for the phone to explicitly revoke a stored fix; omitting coordinates could not clear them.
This matches the suspicion exactly. It is repaired below.

## Changes made (unvalidated)

All firmware edits are in files this worker owns.

1. `firmware/note-buddy/note_buddy/src/app/recording_context.h`
   - Added `uint8_t Context::version` (0 = legacy/absent) and `bool Context::clearLocation` (explicit revocation).
   - Added `CONTEXT_VERSION_MAX` (currently 1) and `versionAccepted(uint32_t)`.
   - Added pure `mergeUpdate(const Context& base, const Context& update)` documenting and implementing the policy: a mentioned group replaces wholesale, an omitted group is kept from base, `clearLocation` wins over everything, and a replacement fix does not inherit base accuracy/fix-time.
   - `parseMeta` now populates `Context::version` from `rctx_v` and clamps an out-of-range stored version to 0 (legacy), never a guessed shape.

2. `firmware/note-buddy/note_buddy/src/app/context_store.cpp`
   - `applyUpdate` now gates on `contextVersion` (absent = legacy; above max = rejected whole), parses into a fresh `update` Context, and merges via `recctx::mergeUpdate` instead of mutating the loaded context field-by-field.
   - `clearLocation` is accepted as a usable update on its own so the device can clear a stored fix.
   - `saveToNvs` persists `Context::version`; `loadFromNvs` restores it, degrading an unknown stored value to 0. `clearLocation` is intentionally not persisted: its effect (key removal for the location group) already persists.

3. `app/android/domain/src/main/kotlin/app/notebuddy/domain/Model.kt`
   - `RecordingContext` gained `contextVersion: Int? = null` (null = legacy, never 0-as-v1).
   - Companion gained `CURRENT_VERSION = 1`, `isVersionAccepted(Int?)`, and an `isLegacy` property. The domain module is plain Kotlin/JVM.

4. New host test (owned): `firmware/note-buddy/tools/recording_context_merge_test.cpp`
   - Exercises the actual `mergeUpdate` policy and version gate, not a dead serializer: time-only retention, explicit clear revocation (including clear-beats-same-payload-fix and idempotent clear), replacement-fix accuracy/fix-time non-inheritance, refining-update behaviour, and version absent/at-max/above-max with `.meta` round trip.
   - Build comment targets `../build/gauntlet-firmware/ctx-merge-test` (inside the repo tree, not `/tmp`), per the brief.

5. New Android test (owned, new file): `app/android/core/src/test/kotlin/app/notebuddy/core/store/RecordingContextVersionTest.kt`
   - Pure domain-policy assertions for `isVersionAccepted`/`isLegacy`. It does not reach the wire codec, which lives in the persistence worker's `NoteStore.kt`.

## Explicit semantics defined

Version:
- Absent version = legacy (0). Always accepted. Absent must never be coerced to a concrete understood version.
- A version above `CONTEXT_VERSION_MAX` is rejected whole. A newer phone cannot make an older device half-apply an unknown shape.
- The frozen note `.meta` writes `rctx_v`; a note with no `rctx_v` parses as version 0.

Absence:
- A missing field group is "unknown", never a zero. A lone coordinate is not a fix (unchanged pair rule). A missing time is not epoch 0 (unchanged `TS_MIN` bound).

Clear:
- `clearLocation=true` is the one explicit revocation. It drops latitude/longitude/fix-time/accuracy/approximate from the merged stored context and from any note frozen afterwards. It wins over a fix in the same payload. It is a usable update even with no other field.

Historical frozen note context:
- `snapshotToNote` freezes the merged stored context into the note at recording start. A later `applyUpdate` changes only NVS, never a note already frozen, so historical notes keep the context they captured (unchanged behaviour, now fed by the merged NVS).

## Cross-worker seams the other workers must honour (contract fields delivered, not edited)

For the provider worker (`RecordingContextProvider`/`NativeReverseGeocoder`) and persistence worker (`NoteStore` codec, `RecordingContextProvider` callers):
- Wire: send `contextVersion: 1` on the `context` command and in the `/api/v1/context` body. Omitting it is treated as legacy and still accepted, so a legacy client keeps working.
- To revoke a fix, send `clearLocation: true`. Omitting coordinates alone does NOT revoke a stored fix; the device keeps the previous fix until cleared.
- A replacement fix must send its own `accuracyMeters` and `locationFixUtcMs` if it wants them; the device will otherwise store the new coordinates with those fields absent (not the previous fix's values).
- Android `RecordingContext` now has `contextVersion: Int?`. `NoteStore.recordingContextJson`/`recordingContextObject` should persist and decode it (persistence worker's file); `compactWire` should set `contextVersion` on the BLE object.
- Phone wall-clock claim versus device anchor trust is unchanged and left as-is by design: `timeSynchronized` (phone's `rctx_time_ok`) is the phone's claim; `deviceClockTrusted` (`rctx_clock_ok`) is the device's own trust at snapshot. No code may present the phone claim as externally validated UTC. The provider worker's fields/defaults are not touched here.

## Legacy policy

- Legacy notes (no `rctx_v`, no context keys) parse as version 0, not present, no location, no time. Unchanged and asserted.
- Legacy wire clients (no `contextVersion`) are accepted as v0.
- Legacy `rctx_seg_unix` (seconds) remains honoured, with `rctx_seg_ms` order-independently authoritative (unchanged; already handled via `sawSegMs`).
- `appendNoteMetaBlock` already strips prior `rctx_` lines before appending, so a re-snapshot cannot leave an old block shadowing the new one (unchanged).

## Uncertainty

- `mergeUpdate` keeps an unmentioned fix when the update does not clear it. This is deliberate legacy "only what changed" behaviour, but it means a time-only update from a phone that merely forgot to send `clearLocation` still retains the old fix. The provider worker must send `clearLocation` when revocation is intended. This is a documented contract, not a silent guarantee.
- `saveToNvs` treats a stored version above max as legacy 0 on load. An attacker or a corrupt NVS could thus downgrade; the value is not security-bearing, only shape-selection.
- Nothing here was compiled. The C++ uses only constructs already present in the header (`copyBounded`, integer types) plus a plain function; Kotlin changes are a nullable field and companion members. This is reasoned, not verified.
- No power behaviour was changed. The brief forbids changing it without a real falsifier; none was available.

## Observed pass/fail

- Host regression executables: NOT RUN (no shell).
- Production compile (arduino-cli recipe): NOT RUN (no shell).
- Android unit tests (`RecordingContextVersionTest`): NOT RUN (no shell/Gradle).
- Git commit/push: NOT DONE (no git). No SHA.

## Evidence

- Pre-edit critic-suspected source: `context_store.cpp` `applyUpdate` (read, lines 84-153 pre-edit).
- Post-edit files on disk (paths above). No compiled artifact, no test output, no commit exists.

## Artifact hygiene

The scratch probe `build/gauntlet-firmware/.probe.txt` was created by an availability check and then overwritten with a placeholder line; it could not be deleted (no shell). It should be removed before any commit.

## Re-run recipe for a shell-capable runtime

If the orchestrator re-runs this subtask where shell/git exist, the validation steps are:
1. Host merge/version test: `cd firmware/note-buddy && c++ -std=c++11 -Wall -Wextra -Werror tools/recording_context_merge_test.cpp -o ../build/gauntlet-firmware/ctx-merge-test && ../build/gauntlet-firmware/ctx-merge-test`.
2. Existing host tests: `c++ -std=c++11 -Wall -Wextra -Werror tools/recording_context_test.cpp -o ../build/gauntlet-firmware/ctx-test && ../build/gauntlet-firmware/ctx-test` and the e2e smoke (note: the e2e smoke currently writes to `/tmp`; retarget it to `../build/gauntlet-firmware/`).
3. Production compile: the arduino-cli recipe from the brief, build path `build/gauntlet-firmware/production`.
4. Android: `./gradlew :core:testDebugUnitTest --tests app.notebuddy.core.store.RecordingContextVersionTest`.
5. Then commit/push `fix/gauntlet-firmware-context` with no co-author, and hand the SHA to a fresh critic. Do not treat any of the above as passing until observed.
