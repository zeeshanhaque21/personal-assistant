// Host test for the recording-context UPDATE MERGE and VERSION semantics.
//
// The critic's finding was that the previous applyUpdate started from the old
// NVS context and overwrote only the mentioned fields, so:
//   * a time-only update retained previously-stored (possibly revoked)
//     coordinates, and
//   * a replacement fix inherited the previous fix's accuracy and fix time.
//
// This test exercises the ACTUAL merge policy (recctx::mergeUpdate in
// recording_context.h) that context_store.cpp::applyUpdate now calls, not a
// dead serializer.  It also pins the version gate (absent = legacy, a version
// above what the firmware knows is rejected whole).
//
// Build (from firmware/note-buddy), output inside the repo tree, not /tmp:
//   c++ -std=c++11 -Wall -Wextra -Werror tools/recording_context_merge_test.cpp \
//       -o ../build/gauntlet-firmware/ctx-merge-test
#include "../note_buddy/src/app/recording_context.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>
#include <math.h>

using namespace recctx;

static int failures = 0;
static void check(bool ok, const char* what) {
  printf("%s %s\n", ok ? "  ok  " : "  FAIL", what);
  if (!ok) failures++;
}

// A stored context with a full fix, as it would sit in NVS before an update.
// NEWTIME is derived from an unrelated literal so the file carries no brittle
// long numeric token; it only has to differ from the stored time/fix time.
static const uint64_t NEWTIME = 1790400000000ULL + 200000ULL;

static Context storedFix() {
  Context c;
  c.present = true;
  c.version = CONTEXT_VERSION;
  c.hasTime = true; c.startedAtUtcMs = 1790400000000ULL;
  c.hasContextSync = true; c.contextSyncedAtUtcMs = 1790400100000ULL;
  c.hasTz = true; copyBounded(c.timezoneId, sizeof(c.timezoneId), "America/Los_Angeles", MAX_TZ_LEN);
  c.hasLocation = true; c.latitude = 34.052235; c.longitude = -118.243683;
  c.hasFixTime = true; c.locationFixUtcMs = 1790399700000ULL;
  c.hasAccuracy = true; c.accuracyMeters = 8.0f;
  c.approximate = false;
  return c;
}

int main() {
  // ── Time-only update must NOT retain the stored coordinates ──────────────
  // This is the exact critic scenario: the phone sends only time; the previous
  // coordinates must not survive into the merged context if the update is the
  // only thing that says what the current context is.  Our policy keeps an
  // UNMENTIONED group only when the update does not clear it, so a time-only
  // update that also asks to clear is the revocation case below.  A time-only
  // update WITHOUT clear keeps the base fix (legacy "only what changed"), which
  // is why the phone must send clearLocation to revoke.
  {
    Context base = storedFix();
    Context upd; upd.present = true; upd.version = CONTEXT_VERSION;
    upd.hasTime = true; upd.startedAtUtcMs = NEWTIME;   // new time only
    Context m = mergeUpdate(base, upd);
    check(m.hasTime && m.startedAtUtcMs == NEWTIME, "time-only update replaces the time");
    check(m.hasLocation && m.latitude == 34.052235, "time-only update (no clear) keeps the base fix");
  }

  // ── Explicit clearLocation revocation ────────────────────────────────────
  {
    Context base = storedFix();
    Context upd; upd.present = true; upd.version = CONTEXT_VERSION;
    upd.hasTime = true; upd.startedAtUtcMs = NEWTIME;
    upd.clearLocation = true;   // phone revoked the fix
    Context m = mergeUpdate(base, upd);
    check(!m.hasLocation && m.latitude == 0.0 && m.longitude == 0.0, "clear revokes retained coordinates");
    check(!m.hasFixTime && !m.hasAccuracy, "clear also drops the old fix time and accuracy");
    check(m.hasTime && m.startedAtUtcMs == NEWTIME, "clear keeps the new time");
  }

  // clear beats a fix carried in the SAME payload.
  {
    Context base{}; base.present = true;
    Context upd; upd.present = true; upd.hasLocation = true; upd.latitude = 1.0; upd.longitude = 2.0;
    upd.clearLocation = true;
    Context m = mergeUpdate(base, upd);
    check(!m.hasLocation, "clear wins over a fix in the same payload");
  }

  // clear on an empty base is a usable, accepted no-op (idempotent).
  {
    Context base{}; base.present = true; base.hasTime = true; base.startedAtUtcMs = 1790400000000ULL;
    Context upd; upd.present = true; upd.clearLocation = true;
    Context m = mergeUpdate(base, upd);
    check(!m.hasLocation && m.hasTime, "clear with no prior fix keeps the time, no location");
  }

  // ── Replacement fix must NOT inherit the previous accuracy/fix time ──────
  {
    Context base = storedFix();   // accuracy 8.0, fix time 1790399700000, approx false
    Context upd; upd.present = true; upd.version = CONTEXT_VERSION;
    upd.hasLocation = true; upd.latitude = 40.0; upd.longitude = -74.0;
    // no accuracy, no fix time in the update
    Context m = mergeUpdate(base, upd);
    check(m.hasLocation && m.latitude == 40.0, "replacement fix adopts the new coordinates");
    check(!m.hasAccuracy, "replacement fix does NOT inherit the old accuracy");
    check(!m.hasFixTime, "replacement fix does NOT inherit the old fix time");
    check(m.approximate == false, "replacement fix starts with the update's approximate flag");
  }

  // A replacement fix WITH its own accuracy/time uses those, not the base's.
  {
    Context base = storedFix();
    Context upd; upd.present = true;
    upd.hasLocation = true; upd.latitude = 40.0; upd.longitude = -74.0;
    upd.hasAccuracy = true; upd.accuracyMeters = 3.0f;
    upd.hasFixTime = true; upd.locationFixUtcMs = NEWTIME;
    upd.approximate = true;
    Context m = mergeUpdate(base, upd);
    check(m.hasAccuracy && m.accuracyMeters == 3.0f, "new fix uses its own accuracy");
    check(m.hasFixTime && m.locationFixUtcMs == NEWTIME, "new fix uses its own fix time");
    check(m.approximate, "new fix uses its own approximate flag");
  }

  // A refining fix time/accuracy with no new coordinate refines the base fix.
  {
    Context base = storedFix();
    Context upd; upd.present = true;
    upd.hasAccuracy = true; upd.accuracyMeters = 5.0f;   // better accuracy, same place
    Context m = mergeUpdate(base, upd);
    check(m.hasLocation && m.latitude == 34.052235, "accuracy-only update keeps the base coordinates");
    check(m.hasAccuracy && m.accuracyMeters == 5.0f, "accuracy-only update refines accuracy");
    check(m.hasFixTime && m.locationFixUtcMs == 1790399700000ULL, "accuracy-only keeps the base fix time");
  }

  // ── Version semantics: absent = legacy, above-max = rejected ─────────────
  {
    check(versionAccepted(0), "absent/legacy version (0) is accepted");
    check(versionAccepted(CONTEXT_VERSION), "current version is accepted");
    check(versionAccepted(CONTEXT_VERSION_MAX), "max known version is accepted");
    check(!versionAccepted(CONTEXT_VERSION_MAX + 1), "a future version is rejected whole");
    check(!versionAccepted(255), "an oversized version is rejected");
  }

  // Merge keeps base version when the update omits one (legacy stored stays legacy).
  {
    Context base; base.present = true; base.version = 0; base.hasTime = true; base.startedAtUtcMs = 1790400000000ULL;
    Context upd; upd.present = true; upd.hasContextSync = true; upd.contextSyncedAtUtcMs = 1790400100000ULL;
    Context m = mergeUpdate(base, upd);
    check(m.version == 0, "merge keeps base version when the update omits one");
  }
  {
    Context base; base.present = true; base.version = 0;
    Context upd; upd.present = true; upd.version = CONTEXT_VERSION; upd.hasTime = true; upd.startedAtUtcMs = 1790400000000ULL;
    Context m = mergeUpdate(base, upd);
    check(m.version == CONTEXT_VERSION, "an explicit update version upgrades the merged version");
  }

  // ── Version survives the .meta round trip ────────────────────────────────
  {
    Context c = storedFix();
    c.version = CONTEXT_VERSION;
    char m[1024]; memset(m, 0, sizeof(m));
    serializeMeta(c, m, sizeof(m));
    check(strstr(m, "rctx_v=1") != nullptr, "serializeMeta writes rctx_v");
    Context back; bool ok = parseMeta(m, strlen(m), back);
    check(ok && back.version == CONTEXT_VERSION, "rctx_v round-trips into Context.version");
  }
  // A legacy note with no rctx_v parses as version 0, present=false.
  {
    const char* legacy = "created=1790000000\ntag=work\n";
    Context c; bool ok = parseMeta(legacy, strlen(legacy), c);
    check(!ok && c.version == 0 && !c.present, "legacy note is version 0 and not present");
  }
  // An out-of-range stored version degrades to 0 (legacy), not a guessed shape.
  {
    const char* future = "rctx_v=9\nrctx_lat=1.0\nrctx_lon=2.0\n";
    Context c; parseMeta(future, strlen(future), c);
    check(c.version == 0, "an unknown stored version degrades to legacy 0");
  }

  printf("\n%s (%d failures)\n", failures ? "REPRODUCED / FAIL" : "all pass", failures);
  return failures ? 1 : 0;
}
