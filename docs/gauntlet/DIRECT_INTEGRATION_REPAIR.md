# Direct integration repair

## Executed Android integration

The lead integrated provider candidate `6fa8776` directly with the approved memory/date/persistence tree.
Three tracked production-codec tests failed before repair: explicit clear-only updates were lost, legacy versions were restamped and untrusted-clock flags were omitted from compact transport.
The lead added domain clear/version fields and wired both through stored and compact representations.
Compact transport includes explicit clock belief and removes optional accuracy before sacrificing the entire update to the ATT envelope guard.
Native unavailable, definite-empty and filled geocoder results now reach the production backfill boundary distinctly.
A tracked native/provider/backfill test verifies all three outcomes, including locality-only approximate labels.
Action state updates now derive from the current note under the repository lock.
Queue learning retracts a source if deletion landed during learning.
The backfill coordinator clears running state atomically with its rerun decision.

Actual full Gradle execution passes 495 core tests with zero failures/errors and two skips, plus 33 app tests with zero failures/errors/skips and demo compilation.
Independent combined review is pending.
Provider and firmware reviewers are read-only; no builder worker is delegated further implementation.

## Remaining direct work

Firmware host spike and suites pass, but independent review reproduces oversized future-blob overwrite and stale-time clock promotion.
The lead is implementing those repairs and metadata overflow checks directly.
Production Arduino compilation has not completed successfully; the attempted foreground run hit its deadline.
Enrichment cancellation and combined device acceptance remain open.

## Latest combined candidate

Firmware candidate `848bf90` is integrated in `8e5177d` with permission-safe timestamp ordering.
The lead reproduced both long-gap ordering and unauthorized-cache callback failures before repairing them.
Independent review then identified static handshake, read-classification and backfill follow-ups.
The handshake now gates legacy `set_time` on the same explicit phone-clock belief used by recording context.
Old acquisition timestamps no longer count as evidence against today's automatic phone clock.
Failed canonical reads are classified unreadable and never authorize an overwrite; the next update retries the read.
Backfill rotates a bounded cursor past definitive-empty results, and a sweep failure no longer drops an already-pending trigger.
Tracked regressions cover a 26-note empty-result queue, failure during a pending trigger and retry of an unreadable future-schema blob.

Remote requests are linked to the queue coroutine through a per-request child cancellation guard.
A real local HTTP server test observes the streaming socket closing after parent cancellation and verifies cancellation propagation.
Cancellation is not swallowed as a correction failure or an AUTO-backend fallback.
Remote response bodies are bounded to 1 MiB, error bodies are not read and provider-controlled exception text is not persisted.
JSON replies require a successful finish reason; test fixtures now supply the actual provider completion marker instead of assuming an absent marker means success.

Fresh forced Gradle execution passes 508 core tests with zero failures/errors and two skips, 33 app tests with zero failures/errors/skips, demo compilation and the live-debug APK build.
All five integrated firmware host binaries compile under C++11 with warnings treated as errors and pass; persistence passes 52/52 checks.
The first combined production Arduino build succeeded with a 1,831,058-byte sketch and 100,040 bytes of globals.
The latest production build includes the unreadable-state repair and also succeeds: 1,831,074 bytes of sketch and 100,040 bytes of globals.
No device deployment, physical acceptance or merge is claimed.
The independent reviewer has not yet revalidated these latest follow-ups or enrichment cancellation.
At the deployment preflight, both `adb devices -l` and `adb mdns services` returned no phone entries.
Device acceptance is blocked until the Pixel is reachable again.

## Self-check, not independent approval

Accuracy 4/5: fresh 508/33 Android tests and firmware compilation pass, but hardware behavior is not established.
Completeness 2/5: implementation repairs are pushed, but independent final review and physical acceptance remain open.
Clarity 4/5: current results are separated from historical checkpoints; older PR evidence still needs final pruning.
Actionability 3/5: a combined APK and firmware exist, but the Pixel must reconnect before the real-note gate.
Conciseness 4/5: evidence is centralized here rather than spawning another repair-report series.
Overall 3.4/5; prioritize independent verdict, then one real note through Ready, then remaining physical gates.
The user would reasonably reject any claim that this is merge-ready today.

## Queue cancellation follow-up

Independent combined review reproduced cancellation being swallowed by the outer queue catch after the remote request was stopped.
A tracked `resuggest` regression reproduced the failure before the lead repaired it.
The queue now retains READY-state recovery and rethrows cancellation before the settled-review refresh path.
Enrichment registration and active progress are cleared under NonCancellable even when the real parent Job is cancelled.
Two tracked tests verify exception propagation, transcript/audio preservation, READY-state recovery, no refresh retry and terminal-state cleanup.
The reviewer's unchanged real HTTP and queue runner now exits zero for both checks.
Fresh forced full validation passes 510 core tests with two skips, 33 app tests, demo compilation and live APK assembly, with zero failures/errors.
Firmware source is unchanged from the successful production build.
Independent confirmation of this narrow follow-up passes: 10 tracked tests and the unchanged HTTP/queue critics pass against `12c6be4`.
Physical acceptance remains blocked on phone connectivity; no whole-product approval is granted.
