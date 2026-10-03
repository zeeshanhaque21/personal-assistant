# Review-learning candidate - independent critic review (V2)

Reviewing..., what would you devs do if I didn't check up on you?

- Candidate under review: `d1c8b8b` (fix `75fc222`, draft PR #19).
- Reviewer: fresh independent critic, separate harness, real compiled artefacts.
- Worktree: `.../personal-assistant-4ce813/13/personal-assistant`, branch `docs/review-learning-gauntlet-v2`.
- Verdict: **FAIL** (one real, independently reproduced, high-impact defect left unfixed in the candidate's own claimed scope).

## How this was verified (real, not by inspection)

- Independent Kotlin harness compiled against the **real** `core` bytecode
  (`core/build/intermediates/runtime_library_classes_jar/debug/bundleLibRuntimeToJarDebug/classes.jar`,
  confirmed by `HARNESS_CM_CLASS=` in the run log), wired into `:core` test compilation via a Gradle
  init script, executed with the real 123-entry test classpath.
- Harness source: `build/gauntlet/harness-src/gauntlet/Harness.kt`.
- Runner: `build/gauntlet/run-harness.init.gradle`, task `:core:runGauntletHarness`.
- Raw log: `build/gauntlet/logs/harness-v2.log`.
- Also re-ran the project's own suites: `:core:testDebugUnitTest` and `:app:testLiveDebugUnitTest`
  (BUILD SUCCESSFUL; CORE 27 files / 175 tests / 0 failures / 2 skipped, APP 2 files / 12 tests / 0 failures),
  and `:app:assembleLiveDebug` produced `app-live-debug.apk`.
- Result: **33 PASS, 4 FAIL**. Every failure is in one function the fix did not touch.

## BLOCKER 1 (HIGH, FAIL): `readSnapshot()` still bricks the entire memory on a malformed snapshot root

The fix made row *content* tolerant (`optString`/`optJSONArray`/`optJSONObject` in `entries`, `hints`,
`apply`, `edit`, `forget`, `removeSource`) but left the **root loader** strict.

File `app/android/core/src/main/kotlin/app/notebuddy/core/llm/CorrectionMemory.kt:198-203`:

```kotlin
private suspend fun readSnapshot(): MutableList<JSONObject> {
    if (!snapshotFile.exists()) return mutableListOf()
    val root = JSONObject(readText(snapshotFile))
    require(root.getInt("version") == 1) { "Unsupported correction memory format" }
    val entries = root.getJSONArray("entries")
    return MutableList(entries.length()) { entries.getJSONObject(it) }
}
```

`load()` calls this first (line 158), so any throw here defeats every tolerant read path added by the fix.

Independently reproduced against the compiled class (log lines `CASE|F1...`, `CASE|F1b...`, `CASE|F2...`, `CASE|F3...`):

| Case | Input snapshot root | Expected | Observed |
| --- | --- | --- | --- |
| F1 | `{"version":1,"entries":["not-an-object",{"id":"x","original":"aa","replacement":"bb"}]}` | no throw | `THREW org.json.JSONException` (line 203 `entries.getJSONObject(it)`) |
| F1b | same file, call `hints()` instead of `entries()` | no throw | `THREW org.json.JSONException` |
| F2 | `{"version":"abc","entries":[]}` | no throw | `THREW org.json.JSONException` (line 201 `root.getInt("version")`) |
| F3 | `{"version":1}` | no throw | `THREW org.json.JSONException` (line 202 `root.getJSONArray("entries")`) |

Impact:

- One non-object element in `entries` (a single corrupted row) makes `entries()`, `hints()`, `learn()`,
  `edit()`, `forget()` and `removeSource()` all throw. A **perfectly valid neighbour row is lost too** -
  F1's second entry `aa -> bb` is never returned. That is whole-memory loss from one bad byte.
- This directly contradicts the fix commit's own claim that a malformed store "could throw, ... or brick the
  whole memory read". The fix closed the row-level half and left the root-level half open.
- `CorrectionMemory` is constructed at `NoteBuddyCore.kt:123` as `CorrectionMemory(File(app.filesDir, "learned-corrections"))`.
  `writeTextAtomic` writes the snapshot via tmp + fsync + rename, so the app's own writes are normally
  well-formed. The exposure is therefore a damaged/legacy/tampered/partially-restored `correction-memory.json`
  (device transfer, cloud restore, external edit, a future format change) - exactly the "written by another
  build" class the fix explicitly set out to tolerate at row level. The asymmetry (row tolerant, root fatal)
  is the defect: `apply()` already wraps journal records in `runCatching` and skips bad ones, but the sibling
  snapshot read is the one place that aborts the entire load.

Minimal recommended fix (proved to tolerate the same inputs - harness F4a/F4b/F4c all PASS):

```kotlin
private suspend fun readSnapshot(): MutableList<JSONObject> {
    if (!snapshotFile.exists()) return mutableListOf()
    val root = runCatching { JSONObject(readText(snapshotFile)) }.getOrNull() ?: return mutableListOf()
    if (root.optInt("version", 1) != 1) return mutableListOf() // unsupported format: start empty, never crash
    val entries = root.optJSONArray("entries") ?: return mutableListOf()
    return MutableList(entries.length()) { i ->
        entries.optJSONObject(i) ?: JSONObject() // a non-object element becomes a skipped (blank) row
    }
}
```

Proof that `optInt("version", default)` / `optJSONArray` / `optJSONObject` do not throw where the current
calls do: F4a `optInt` on `{"version":"abc"}` returns the default (`-1` test value); F4b `optJSONArray` on
`{"version":1}` returns `null`; F4c `optJSONObject(0)` on `["not-an-object"]` returns `null`. With the fix
above, F1/F1b/F2/F3 all become `no-throw` and F1's valid neighbour `aa -> bb` stays reachable.

Note on `require`: line 201 uses `require(...)` for a genuinely unsupported version. That is acceptable as a
guard, but it must not be the thing that turns a *type* anomaly into a hard crash of every read path; use
`optInt` for the read and keep an explicit, non-throwing empty-state decision.

## What PASSES (verified, real evidence)

All of the fix's stated scope holds under independent reproduction:

- Far offset (`A1-A4`), negative/reversed/oversized/mismatch ranges (`B1`), row isolation with mixed
  valid+invalid corrections (`D1`): malformed anchors are skipped; valid neighbours still learn; the leak
  primitive from the prior review (BLOCKER 1) is gone - nothing is created for a rejected change and a cold
  reload sees only the valid entry.
- Zero-length insertion from the editor (`C1-C3`, `C2_zero_length_count=1`, `C3b_approve_result=ok`):
  editor-derived zero-length `MANUAL` insertions no longer throw in `learn`, and `approve` still succeeds.
  Zero-length manual insertion semantics are **not** broken.
- Damaged rows across every read path (`E1-E8`): `entries`, `hints`, `edit`, `forget`, `removeSource` all
  tolerate missing/blank/wrong-typed keys; valid rows (`alpha`, `DELTA`, `EPSILON`) are preserved and stay
  reachable; no damaged row is cast to a usable string.
- `reviewFrom` decode filtering (`G1-G3`): damaged corrections dropped, valid kept, `approved` and raw text
  preserved.
- End-to-end Finish review -> learn -> cold reload (`H1-H6`): approve does not throw, only the valid
  correction is learned (`them`), the cold note keeps `approved=true` and the corrected wording
  (`We need them report.`), and the cold memory holds only the valid entry. `learn` is unwrapped while the
  refresh is `runCatching` (`NotesRepositoryImpl.kt`), matching the handoff.
- Unicode anchors (`I1`): `na\u00efve -> naive` learns; offsets are on the raw string, contract respected.
- Malformed evidence arrays (`J1-J3`): `evidence:"not-an-array"`, `[{"source":7,...}]`, `[null,"x"]` all
  tolerated across `entries`/`hints`/`removeSource`.
- Prior bulk-learning exclusion and idempotency: covered by the existing `CorrectionMemoryTest`
  (BULK_ACCEPTED excluded) which still passes.

## PENDING (not judged here - no software evidence possible)

- Physical notification delivery, on-device rendering, and word-level timing of the review UI.
- Behaviour of a real cloud restore / device transfer that actually delivers a damaged snapshot to the
  device. The F-block reproduces the code path; it does not reproduce a specific transfer mechanism.

## Verdict

**FAIL.** The candidate correctly and verifiably fixes the two prior blockers at row level and breaks nothing
observed, but it leaves `readSnapshot()` (CorrectionMemory.kt:198-203) strict, so a single malformed snapshot
root still bricks every correction-memory read and silently loses valid vocabulary. Given the project's stated
priority on robustness and long-term maintainability, an incomplete durability claim of the fix's own scope is
a blocker, not a nit. Apply the minimal fix above; F1/F1b/F2/F3 will flip to PASS and no currently-passing
case regresses.
