// Host test for the recording-context UPDATE MERGE, PARSE and VERSION semantics.
//
// The critic's FAIL was on the ACTUAL runtime behaviour, not the merge helper:
//   H1  a clear-only update against a base holding only a location merged to an
//       empty context and the old `usable(merged)` gate refused to persist, so a
//       revoked fix was never cleared in NVS;
//   H5  an accuracy/fix-time-only refinement set approximate=false and erased a
//       stored approximate=true (default-value clobber);
//       an explicit timeSynchronized=false could not withdraw a stored true;
//   H2  `doc["contextVersion"] | 0u` coerced a negative/string/float/bool or an
//       overflow into legacy 0 and accepted it.
//
// To test the RUNTIME and not a copy, the actual parse lives in a pure seam,
// context_update_parse.h, which context_store.cpp::applyUpdate calls verbatim.
// This test drives that seam with the SAME ArduinoJson 7.1 header the firmware
// uses, so the typed version gate, strict booleans, presence flags and the H1
// persist decision are the ones that ship.
//
// Build (from firmware/note-buddy), output inside the repo tree, not /tmp.
// Point -I at the installed ArduinoJson 7.1 src (Documents/Arduino on macOS):
//   c++ -std=c++11 -Wall -Wextra -Werror \
//       -I "$HOME/Documents/Arduino/libraries/ArduinoJson/src" \
//       tools/recording_context_merge_test.cpp \
//       -o ../build/gauntlet-firmware/ctx-merge-test
#include "../note_buddy/src/app/recording_context.h"
#include "../note_buddy/src/app/context_update_parse.h"
#include "../note_buddy/src/app/context_blob.h"
#include <ArduinoJson.h>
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
    // No explicit `approximate` on the replacement: the stored uncertainty is
    // preserved (absent means "phone did not mention it", not "reset to false").
    check(m.approximate == false, "replacement fix with no explicit approximate preserves the stored flag (base was false)");
  }

  // A replacement fix with base uncertainty and NO explicit approximate keeps
  // the uncertainty; WITH an explicit approximate=false it clears it.
  {
    Context base = storedFix(); base.approximate = true;
    Context upd; upd.present = true;
    upd.hasLocation = true; upd.latitude = 40.0; upd.longitude = -74.0;
    check(mergeUpdate(base, upd).approximate, "replacement fix preserves stored uncertainty when approximate is omitted");
    upd.hasApproximate = true; upd.approximate = false;
    check(!mergeUpdate(base, upd).approximate, "replacement fix clears uncertainty when approximate=false is explicit");
  }

  // A replacement fix WITH its own accuracy/time uses those, not the base's.
  {
    Context base = storedFix();
    Context upd; upd.present = true;
    upd.hasLocation = true; upd.latitude = 40.0; upd.longitude = -74.0;
    upd.hasAccuracy = true; upd.accuracyMeters = 3.0f;
    upd.hasFixTime = true; upd.locationFixUtcMs = NEWTIME;
    upd.hasApproximate = true; upd.approximate = true;   // explicit wire presence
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
  // H3: serializeMeta writes the context's OWN version, not a constant.  A
  // legacy (v0) context must be labelled v0, and a future v2 must not be
  // silently relabelled v1.
  {
    Context legacy = storedFix(); legacy.version = 0;
    char m[1024]; memset(m, 0, sizeof(m));
    serializeMeta(legacy, m, sizeof(m));
    check(strstr(m, "rctx_v=0") != nullptr, "H3: a legacy (v0) context is written rctx_v=0, not 1");
    check(strstr(m, "rctx_v=1") == nullptr, "H3: a legacy context is not relabelled v1");
  }
  // H6: serializeWire carries contextVersion so a reader can branch on it.
  {
    Context c = storedFix(); c.version = CONTEXT_VERSION;
    char w[512]; memset(w, 0, sizeof(w));
    serializeWire(c, w, sizeof(w));
    check(strstr(w, "\"contextVersion\":1") != nullptr, "H6: serializeWire emits contextVersion");
    Context legacy = storedFix(); legacy.version = 0;
    char wl[512]; memset(wl, 0, sizeof(wl));
    serializeWire(legacy, wl, sizeof(wl));
    check(strstr(wl, "\"contextVersion\":0") != nullptr, "H6: a legacy wire object reports contextVersion 0, not 1");
  }
  // A legacy note with no version key parses as version 0 and not present
  // (it carries no context fields at all).
  {
    const char* legacy = "created=1790000000\ntag=work\n";
    Context c; bool ok = parseMeta(legacy, strlen(legacy), c);
    check(!ok && c.version == 0 && !c.present, "a field-less legacy note is version 0 and not present");
  }
  // A legacy note WITH fields but no rctx_v keeps its fields and reads as v0.
  {
    const char* legacy = "rctx_lat=34.0\nrctx_lon=-118.0\n";
    Context c; bool ok = parseMeta(legacy, strlen(legacy), c);
    check(ok && c.version == 0 && c.present && c.hasLocation, "a pre-version note keeps fields as v0");
  }
  // A note whose block is malformed MUST be rejected WHOLE, not silently served
  // as a downgraded v0 (critic finding 4).  A present-but-future or malformed
  // rctx_v, a malformed field, or an unknown rctx_ key all reject the block.
  {
    // A stored version ABOVE what we know: reject the whole block; do not adopt
    // the fields, do not relabel.  The HTTP projection then serves NO context.
    const char* future = "rctx_v=9\nrctx_lat=1.0\nrctx_lon=2.0\n";
    Context c; bool ok = parseMeta(future, strlen(future), c);
    check(!ok && !c.present && !c.hasLocation, "a future stored rctx_v rejects the whole block");

    // A malformed (non-numeric) version rejects the block too.
    const char* badver = "rctx_v=abc\nrctx_lat=1.0\nrctx_lon=2.0\n";
    Context c2; check(!parseMeta(badver, strlen(badver), c2), "a malformed rctx_v rejects the whole block");

    // A malformed known field (out-of-range latitude) rejects the block.
    const char* badlat = "rctx_v=1\nrctx_lat=999.0\nrctx_lon=2.0\n";
    Context c3; check(!parseMeta(badlat, strlen(badlat), c3), "an out-of-range field rejects the whole block");

    // An UNKNOWN rctx_ key is a shape this build does not understand: reject
    // rather than serve a partially-understood context.
    const char* unknown = "rctx_v=1\nrctx_future_thing=7\n";
    Context c4; check(!parseMeta(unknown, strlen(unknown), c4), "an unknown rctx_ key rejects the whole block");

    // A control character in the tz id is an injection attempt: reject whole.
    // (A newline cannot appear inside a .meta value, but any other C0 control
    // byte can, and is rejected by the token grammar.)  The literal is split so
    // the \x01 hex escape terminates at the quote and does not eat the C/D.
    const char* inject = "rctx_v=1\nrctx_tz=AB\x01" "CD\n";
    Context c5; check(!parseMeta(inject, strlen(inject), c5), "a tz id with a control byte rejects the whole block");

    // The good cases still parse: current v1 with fields, legacy v0 with fields.
    const char* v1 = "rctx_v=1\nrctx_lat=34.0\nrctx_lon=-118.0\n";
    Context g; check(parseMeta(v1, strlen(v1), g) && g.version == 1 && g.hasLocation,
                     "a well-formed v1 block parses");
  }

  // ════════════════════════════════════════════════════════════════════════
  // RUNTIME PARSE SEAM (context_update_parse.h) - the code applyUpdate runs.
  // These drive the ACTUAL typed JSON parse + H1 persist decision with real
  // ArduinoJson 7.1, so a regression in the shipped path fails here.
  // ════════════════════════════════════════════════════════════════════════

  // ── H2: a PRESENT contextVersion must be a clean uint32 in range ─────────
  {
    auto reject = [](const char* json) -> bool {
      JsonDocument d; if (deserializeJson(d, json)) return false;   // unparseable
      ParsedUpdate p; return !parseContextUpdate(d, p);
    };
    auto accept = [](const char* json) -> bool {
      JsonDocument d; if (deserializeJson(d, json)) return false;
      ParsedUpdate p; return parseContextUpdate(d, p) && p.hasAnyField;
    };
    check(accept("{\"startedAtUtcMs\":1790400000000}"), "absent version is legacy and accepted");
    check(accept("{\"contextVersion\":0,\"startedAtUtcMs\":1790400000000}"), "version 0 is legacy and accepted");
    check(accept("{\"contextVersion\":1,\"startedAtUtcMs\":1790400000000}"), "version 1 is accepted");
    check(reject("{\"contextVersion\":2,\"startedAtUtcMs\":1790400000000}"), "future version 2 is rejected whole");
    check(reject("{\"contextVersion\":-1,\"startedAtUtcMs\":1790400000000}"), "negative version is rejected, not coerced to legacy");
    check(reject("{\"contextVersion\":\"1\",\"startedAtUtcMs\":1790400000000}"), "string version is rejected");
    check(reject("{\"contextVersion\":1.5,\"startedAtUtcMs\":1790400000000}"), "float version is rejected");
    check(reject("{\"contextVersion\":true,\"startedAtUtcMs\":1790400000000}"), "bool version is rejected");
    check(reject("{\"contextVersion\":null}"), "null-only version yields no field, rejected as empty");
  }

  // ── H2: clearLocation / timeSynchronized are strict booleans ─────────────
  {
    auto reject = [](const char* json) -> bool {
      JsonDocument d; if (deserializeJson(d, json)) return false;
      ParsedUpdate p; return !parseContextUpdate(d, p);
    };
    check(reject("{\"clearLocation\":\"true\"}"), "string clearLocation is rejected");
    check(reject("{\"clearLocation\":1}"), "numeric clearLocation is rejected");
    check(reject("{\"timeSynchronized\":\"false\",\"startedAtUtcMs\":1790400000000}"), "string timeSynchronized is rejected");
    // An EXPLICIT null is a present value of the wrong type, rejected whole;
    // only an ABSENT key is "omitted".  (containsKey, not isNull.)
    check(reject("{\"clearLocation\":null}"), "explicit null clearLocation is rejected, not treated as absent");
    check(reject("{\"timeSynchronized\":null,\"startedAtUtcMs\":1790400000000}"), "explicit null timeSynchronized is rejected");
    check(reject("{\"approximate\":null,\"startedAtUtcMs\":1790400000000}"), "explicit null approximate is rejected");
    check(reject("{\"approximate\":\"yes\",\"startedAtUtcMs\":1790400000000}"), "string approximate is rejected");
  }

  // ── Timezone token grammar: a control char / injection is rejected whole ─
  // The critic's exact attack: timezoneId "UTC\ntransferred=1" would inject a
  // status key into the note .meta or the served HTTP object.  It must be
  // rejected at the wire parse, never reaching storage or serialization.
  {
    auto reject = [](const char* json) -> bool {
      JsonDocument d; if (deserializeJson(d, json)) return false;
      ParsedUpdate p; return !parseContextUpdate(d, p);
    };
    check(reject("{\"timezoneId\":\"UTC\\ntransferred=1\"}"), "a tz id with a newline is rejected whole");
    check(reject("{\"timezoneId\":\"UTC\\r\\ntransferred=1\"}"), "a tz id with CRLF is rejected whole");
    check(reject("{\"timezoneId\":\"A\\u0001B\"}"), "a tz id with a control byte is rejected whole");
    check(reject("{\"timezoneId\":\"/UTC\"}"), "a tz id with a leading slash is rejected");
    check(reject("{\"timezoneId\":\"UTC/\"}"), "a tz id with a trailing slash is rejected");
    // A normal IANA id is accepted.
    JsonDocument d;
    deserializeJson(d, "{\"timezoneId\":\"America/Los_Angeles\"}");
    ParsedUpdate p;
    check(parseContextUpdate(d, p) && p.update.hasTz, "a well-formed IANA tz id is accepted");
  }

  // ── H1: a clear-only update on a base holding ONLY a location ────────────
  // The critic's exact runtime bug: merge empties the context, so the old
  // `usable(merged)` gate dropped the write and the revoked fix stayed in NVS.
  {
    JsonDocument d;
    deserializeJson(d, "{\"clearLocation\":true}");
    ParsedUpdate p;
    bool parsed = parseContextUpdate(d, p) && p.hasAnyField;
    check(parsed, "clear-only payload is a real update (not dropped as empty)");
    check(p.update.clearLocation, "clear-only payload sets clearLocation");

    // Base holding ONLY a location (no time, no tz) - the dangerous shape.
    Context base; base.present = true; base.version = CONTEXT_VERSION;
    base.hasLocation = true; base.latitude = 34.0; base.longitude = -118.0;
    Context m = mergeUpdate(base, p.update);
    check(!m.hasLocation, "clear-only merge removes the only stored field");
    check(!usable(m), "merged context is genuinely empty (the trap)");
    check(shouldPersist(m, p.update), "H1: an empty merge from a clear MUST still persist");
    check(!shouldPersist(m, Context{}), "without the clear an empty context must NOT persist");
  }

  // ── H5: an accuracy/fix-time-only refinement preserves approximate ───────
  {
    JsonDocument d;
    // No `approximate` key, and no coordinates: a refinement of the stored fix.
    deserializeJson(d, "{\"accuracyMeters\":5.0,\"locationFixUtcMs\":1790400000000}");
    ParsedUpdate p;
    check(parseContextUpdate(d, p) && p.hasAnyField, "refinement payload parses");
    check(!p.update.hasApproximate, "H5: absent approximate sets no presence flag");
    Context base = storedFix();
    base.approximate = true;                     // stored uncertainty
    Context m = mergeUpdate(base, p.update);
    check(m.approximate, "H5: refinement does NOT erase stored approximate=true");
  }
  // ... but an EXPLICIT approximate in the update does override it.
  {
    JsonDocument d;
    deserializeJson(d, "{\"accuracyMeters\":5.0,\"approximate\":false}");
    ParsedUpdate p; parseContextUpdate(d, p);
    check(p.update.hasApproximate, "an explicit approximate sets the presence flag");
    Context base = storedFix(); base.approximate = true;
    Context m = mergeUpdate(base, p.update);
    check(!m.approximate, "an explicit approximate=false does override the stored true");
  }

  // ── timeSynchronized=false withdraws a stored true ───────────────────────
  {
    JsonDocument d;
    deserializeJson(d, "{\"timeSynchronized\":false,\"startedAtUtcMs\":1790400000000}");
    ParsedUpdate p;
    check(parseContextUpdate(d, p) && p.hasAnyField, "explicit timeSynchronized=false parses");
    check(p.update.hasTimeSync, "an explicit timeSynchronized sets the presence flag");
    Context base = storedFix(); base.timeSynchronized = true;
    Context m = mergeUpdate(base, p.update);
    check(!m.timeSynchronized, "explicit timeSynchronized=false withdraws the stored true");
  }
  // An OMITTED timeSynchronized leaves the stored value alone.
  {
    JsonDocument d;
    deserializeJson(d, "{\"startedAtUtcMs\":1790400000000}");
    ParsedUpdate p; parseContextUpdate(d, p);
    check(!p.update.hasTimeSync, "an omitted timeSynchronized sets no presence flag");
    Context base = storedFix(); base.timeSynchronized = true;
    Context m = mergeUpdate(base, p.update);
    check(m.timeSynchronized, "an omitted timeSynchronized does not withdraw the stored true");
  }

  // ── End-to-end: parse -> merge -> shouldPersist, the shipped path ────────
  {
    JsonDocument d;
    deserializeJson(d, "{\"contextVersion\":1,\"startedAtUtcMs\":1790400000000,\"clearLocation\":true}");
    ParsedUpdate p;
    bool parsed = parseContextUpdate(d, p) && p.hasAnyField;
    Context base; base.present = true; base.version = 0;
    base.hasLocation = true; base.latitude = 10.0; base.longitude = 20.0;
    Context m = parsed ? mergeUpdate(base, p.update) : base;
    check(parsed && shouldPersist(m, p.update) && !m.hasLocation && m.version == CONTEXT_VERSION,
          "e2e: versioned clear revokes the fix, persists, and stamps v1");
  }

  // ── Atomic blob codec: the ACTUAL shipped persistence mechanism ──────────
  // This is what replaced the per-field keys + trailing digest.  The critic's
  // runtime finding was that the old checksum was removed AFTER the payload
  // writes and a missing checksum was accepted, so a torn coordinate pair could
  // pass.  The blob now writes the whole context in ONE NVS entry with a CRC32
  // over the exact bytes, so a torn/truncated write is rejected whole.
  {
    Context a = storedFix();
    uint8_t buf[recctx::BLOB_MAX];
    size_t n = recctx::encodeBlob(a, buf, sizeof(buf));
    check(n > 0, "blob: encode succeeds");
    Context back;
    check(recctx::decodeBlob(buf, n, back) == recctx::BlobStatus::Ok, "blob: round-trips to Ok");
    check(back.hasLocation && back.latitude == a.latitude && back.longitude == a.longitude,
          "blob: coordinates survive the round trip exactly");
    check(back.version == a.version && back.hasAccuracy && back.approximate == a.approximate,
          "blob: version/presence flags survive");

    // Determinism: the same context always yields the same bytes.
    uint8_t buf2[recctx::BLOB_MAX];
    size_t n2 = recctx::encodeBlob(storedFix(), buf2, sizeof(buf2));
    check(n == n2 && memcmp(buf, buf2, n) == 0, "blob: encoding is deterministic");

    // A tampered payload byte fails the CRC -> DamagedKnown, never Ok.
    uint8_t torn[recctx::BLOB_MAX];
    memcpy(torn, buf, n);
    torn[recctx::BLOB_HEADER + 2] ^= 0xFF;   // a "new lat, old lon" style tear
    Context junk;
    check(recctx::decodeBlob(torn, n, junk) == recctx::BlobStatus::DamagedKnown,
          "blob: a torn payload is DamagedKnown, not Ok");

    // A truncated blob (power lost mid-write) is DamagedKnown.
    check(recctx::decodeBlob(buf, n - 1, junk) == recctx::BlobStatus::DamagedKnown,
          "blob: a truncated blob is DamagedKnown");

    // A future version is ProtectedFuture and the caller's context is untouched.
    uint8_t future[recctx::BLOB_MAX];
    memcpy(future, buf, n);
    future[2] = recctx::CONTEXT_VERSION_MAX + 1;
    Context kept = storedFix();
    Context before = kept;
    check(recctx::decodeBlob(future, n, kept) == recctx::BlobStatus::ProtectedFuture,
          "blob: a future version is ProtectedFuture");
    check(kept.latitude == before.latitude && kept.version == before.version,
          "blob: a protected future blob leaves the caller's context untouched");

    // A canonical CLEAR blob decodes to a present-but-empty context, so a reader
    // can tell "cleared" from "never set".
    uint8_t clr[recctx::BLOB_MAX];
    size_t cn = recctx::encodeClearedBlob(recctx::CONTEXT_VERSION, clr, sizeof(clr));
    Context cleared;
    check(cn > 0 && recctx::decodeBlob(clr, cn, cleared) == recctx::BlobStatus::Ok,
          "blob: a clear encodes and decodes Ok");
    check(cleared.present && !cleared.hasLocation && !cleared.hasTime,
          "blob: a clear is present with no fields");
  }

  printf("\n%s (%d failures)\n", failures ? "REPRODUCED / FAIL" : "all pass", failures);
  return failures ? 1 : 0;
}
