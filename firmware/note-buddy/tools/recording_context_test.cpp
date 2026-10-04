// Host test for the phone-supplied recording context: validation, absence vs
// stale vs zero, and .meta serialization. Pure header, no Arduino.
#include "../note_buddy/src/app/recording_context.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>
#include <math.h>

using namespace recctx;

static bool contains(const char* hay, const char* needle) {
  return strstr(hay, needle) != nullptr;
}

static int countOccurrences(const char* hay, const char* needle) {
  int n = 0;
  size_t len = strlen(needle);
  if (len == 0) return 0;
  for (const char* p = hay; (p = strstr(p, needle)) != nullptr; p += len) ++n;
  return n;
}

int main() {
  // Absence is not zero: an empty context emits nothing and is not usable.
  Context empty{};
  assert(!usable(empty));
  char buf[1024];
  memset(buf, 0, sizeof(buf));
  serializeMeta(empty, buf, sizeof(buf));
  assert(buf[0] == 0);

  // A full, valid context serializes every present field.
  Context c{};
  c.present = true;
  c.version = CONTEXT_VERSION;   // H3: the meta writer emits the context's own version.
  c.hasTime = true; c.startedAtUtcMs = 1790400000000ULL;
  c.hasContextSync = true; c.contextSyncedAtUtcMs = 1790400100000ULL;
  c.hasTz = true; copyBounded(c.timezoneId, sizeof(c.timezoneId), "America/Los_Angeles", MAX_TZ_LEN);
  c.hasTzOffset = true; c.timezoneOffsetMinutes = -420;
  c.hasLocation = true; c.latitude = 34.052235; c.longitude = -118.243683;
  c.hasFixTime = true; c.locationFixUtcMs = 1790399700000ULL;
  c.hasAccuracy = true; c.accuracyMeters = 12.5f;
  c.approximate = true; c.timeSynchronized = true;
  assert(usable(c));
  memset(buf, 0, sizeof(buf));
  serializeMeta(c, buf, sizeof(buf));
  assert(contains(buf, "rctx_v=1"));
  assert(contains(buf, "rctx_time_ms=1790400000000"));
  assert(contains(buf, "rctx_sync_ms=1790400100000"));
  assert(contains(buf, "rctx_tz=America/Los_Angeles"));
  assert(contains(buf, "rctx_tz_off_min=-420"));
  assert(contains(buf, "rctx_lat=34.052235"));
  assert(contains(buf, "rctx_lon=-118.243683"));
  assert(contains(buf, "rctx_approx=1"));
  assert(contains(buf, "rctx_fix_ms=1790399700000"));
  assert(contains(buf, "rctx_acc_m=12.5"));
  assert(contains(buf, "rctx_time_ok=1"));

  // Range/finiteness validation.
  assert(latOk(0.0) && latOk(90.0) && latOk(-90.0));
  assert(!latOk(90.1) && !latOk(-90.1));
  assert(!latOk(NAN) && !latOk(INFINITY));
  assert(lonOk(0.0) && lonOk(180.0) && lonOk(-180.0));
  assert(!lonOk(180.5) && !lonOk(-180.5));
  assert(tsInRange(1790400000000ULL));
  assert(!tsInRange(0ULL));                 // epoch zero is absence, not a time
  assert(!tsInRange(4102444801000ULL));     // beyond 2100
  assert(!tsInRange(1000000ULL));           // 1970, implausible phone clock
  assert(finiteF(12.5f) && !finiteF(NAN) && !finiteF(INFINITY));

  // Approximate is distinct and always labelled.
  Context approx{};
  approx.present = true; approx.hasLocation = true;
  approx.latitude = 1.0; approx.longitude = 2.0; approx.approximate = true;
  memset(buf, 0, sizeof(buf));
  serializeMeta(approx, buf, sizeof(buf));
  assert(contains(buf, "rctx_approx=1"));
  assert(!contains(buf, "rctx_time_ms"));   // absent time is not written as 0

  // Stale fix: kept, identified as stale by age, never rewritten to now.
  Context fix{};
  fix.present = true; fix.hasLocation = true; fix.hasFixTime = true;
  fix.locationFixUtcMs = 1790399700000ULL;
  assert(!fixIsStale(fix, fix.locationFixUtcMs + 60ULL * 1000ULL));
  assert(fixIsStale(fix, fix.locationFixUtcMs + STALE_FIX_MS));
  assert(!fixIsStale(fix, fix.locationFixUtcMs));   // now <= fix -> not stale
  Context noFixTime = fix; noFixTime.hasFixTime = false;
  assert(!fixIsStale(noFixTime, fix.locationFixUtcMs + STALE_FIX_MS));

  // Bounded string copy: over-long address/tz is trimmed, never overflows.
  char small[8];
  assert(copyBounded(small, sizeof(small), "abcdefghij", 40));
  assert(strlen(small) == 7);
  assert(!copyBounded(small, sizeof(small), nullptr, 40));
  assert(!copyBounded(small, sizeof(small), "", 40));

  // Zero coordinate is a real coordinate and must survive as 0, not be dropped.
  Context zero{};
  zero.present = true; zero.hasLocation = true; zero.latitude = 0.0; zero.longitude = 0.0;
  memset(buf, 0, sizeof(buf));
  serializeMeta(zero, buf, sizeof(buf));
  assert(contains(buf, "rctx_lat=0"));
  assert(contains(buf, "rctx_lon=0"));
  assert(!contains(buf, "rctx_approx=1"));  // zero coords are not auto-approximate

  // Negative zero and tiny values format cleanly.
  assert(!strcmp(StringD(-0.5).cstr(), "-0.5"));
  assert(!strcmp(StringD(0.0).cstr(), "0"));
  assert(!strcmp(StringD(1000000.0).cstr(), "1000000"));

  // ── .meta -> Context round trip (what GET /api/v1/notes serves) ──────────
  // A note's captured block parses back to an equivalent context, so the phone
  // can persist it without a second round trip.
  char wire[640];
  serializeWireObject(c, wire, sizeof(wire));
  assert(wire[0] == '{' && wire[strlen(wire) - 1] == '}');
  // `startedAtUtcMs` is the segment's own start and is only present when the
  // device clock was trusted; `c` here has no segment start, so it is absent.
  assert(!contains(wire, "\"startedAtUtcMs\""));
  assert(contains(wire, "\"contextSyncedAtUtcMs\":1790400100000"));
  assert(contains(wire, "\"timezoneId\":\"America/Los_Angeles\""));
  assert(contains(wire, "\"timezoneOffsetMinutes\":-420"));
  assert(contains(wire, "\"latitude\":34.052235"));
  assert(contains(wire, "\"longitude\":-118.243683"));
  assert(contains(wire, "\"approximate\":true"));
  assert(contains(wire, "\"locationFixUtcMs\":1790399700000"));
  assert(contains(wire, "\"accuracyMeters\":12.5"));
  assert(contains(wire, "\"timeSynchronized\":true"));
  assert(!contains(wire, ",}"));   // no dangling comma

  // With a trusted device clock the segment start is exposed and is distinct
  // from the context-gather time.
  Context seg = c;
  seg.deviceClockTrusted = true; seg.hasSegmentStart = true;
  seg.segmentStartUtcMs = 1790399555000ULL;
  char segWire[640]; serializeWireObject(seg, segWire, sizeof(segWire));
  assert(contains(segWire, "\"startedAtUtcMs\":1790399555000"));
  assert(!contains(segWire, "\"startedAtUtcMs\":1790400000000"));  // not the gather time

  Context back{};
  char cMeta[1024];
  memset(cMeta, 0, sizeof(cMeta));
  serializeMeta(c, cMeta, sizeof(cMeta));
  assert(parseMeta(cMeta, strlen(cMeta), back));   // cMeta holds c's meta
  assert(back.hasTime && back.startedAtUtcMs == c.startedAtUtcMs);
  assert(back.hasContextSync && back.contextSyncedAtUtcMs == c.contextSyncedAtUtcMs);
  assert(back.hasTz && !strcmp(back.timezoneId, c.timezoneId));
  assert(back.hasTzOffset && back.timezoneOffsetMinutes == -420);
  assert(back.hasLocation && fabs(back.latitude - c.latitude) < 1e-9 &&
         fabs(back.longitude - c.longitude) < 1e-9);
  assert(back.hasFixTime && back.locationFixUtcMs == c.locationFixUtcMs);
  assert(back.hasAccuracy && fabsf(back.accuracyMeters - c.accuracyMeters) < 0.001f);
  assert(back.approximate && back.timeSynchronized);

  // A legacy note with no rctx_ keys parses as absent, and the wire object is
  // empty (the firmware then omits the context member entirely).
  const char* legacy = "created=1790000000\ntag=work\ntransferred=1\n";
  Context none{};
  assert(!parseMeta(legacy, strlen(legacy), none));
  assert(!none.present && !none.hasLocation && !none.hasTime);
  char emptyWire[8]; emptyWire[0] = 'x';
  serializeWireObject(none, emptyWire, sizeof(emptyWire));
  assert(emptyWire[0] == 0);

  // A lone coordinate is not a fix, and under the STRICT whole-block rule a
  // half-populated coordinate pair rejects the entire block rather than being
  // silently served as a location-less block.
  const char* loneLat = "rctx_v=1\nrctx_lat=34.0\n";
  Context lone{};
  assert(!parseMeta(loneLat, strlen(loneLat), lone));
  assert(!lone.hasLocation);

  // An out-of-range stored coordinate is malformed under the strict whole-block
  // rule: the block is rejected, never served with the bad field dropped.
  const char* badLat = "rctx_v=1\nrctx_lat=95.0\nrctx_lon=10.0\n";
  Context bad{};
  assert(!parseMeta(badLat, strlen(badLat), bad));
  assert(!bad.hasLocation);

  // Zero coordinates parse as a real (0,0) fix, distinct from absence.
  const char* zeroMeta = "rctx_v=1\nrctx_lat=0\nrctx_lon=0\nrctx_approx=0\n";
  Context z{};
  assert(parseMeta(zeroMeta, strlen(zeroMeta), z));
  assert(z.hasLocation && z.latitude == 0.0 && z.longitude == 0.0 && !z.approximate);
  char zw[128]; serializeWireObject(z, zw, sizeof(zw));
  assert(contains(zw, "\"latitude\":0"));
  assert(contains(zw, "\"longitude\":0"));

  // A hostile .meta value is rejected at PARSE, so no invalid JSON and no
  // injected key can ever be produced: a quote/backslash in the tz field is an
  // invalid IANA token and the whole block is refused.
  const char* evil = "rctx_v=1\nrctx_tz=bad\"inject\nrctx_lat=1.0\nrctx_lon=2.0\n";
  Context ev{};
  assert(!parseMeta(evil, strlen(evil), ev));
  char ew[256]; serializeWireObject(ev, ew, sizeof(ew));
  assert(!contains(ew, "inject"));
  // A rejected block serves NO context at all, so there is no location either.
  assert(ew[0] == 0);

  // ── Strict token parse: a malformed number is ABSENT, never a forged 0 ────
  // inf/nan/garbage/trailing-garbage/empty all fail the whole-token rule, so
  // the coordinate stays absent instead of becoming a bogus (0,lon) fix.
  struct { const char* meta; bool wantLocation; const char* label; } strictCases[] = {
    {"rctx_v=1\nrctx_lat=inf\nrctx_lon=10\n",     false, "lat=inf"},
    {"rctx_v=1\nrctx_lat=nan\nrctx_lon=10\n",     false, "lat=nan"},
    {"rctx_v=1\nrctx_lat=abc\nrctx_lon=10\n",     false, "lat=abc"},
    {"rctx_v=1\nrctx_lat=\nrctx_lon=10\n",        false, "lat empty"},
    {"rctx_v=1\nrctx_lat=1.2.3\nrctx_lon=10\n",   false, "lat with two dots"},
    {"rctx_v=1\nrctx_lat=12x\nrctx_lon=10\n",     false, "lat trailing garbage"},
    {"rctx_v=1\nrctx_lat=-\nrctx_lon=10\n",       false, "lat lone sign"},
    {"rctx_v=1\nrctx_lat=.5\nrctx_lon=10\n",      true,  "lat leading-dot decimal accepted"},
    {"rctx_v=1\nrctx_lat=1e1\nrctx_lon=10\n",     false, "lat exponent form rejected"},
    {"rctx_v=1\nrctx_lat=1.5\nrctx_lon=10\n",     true,  "lat valid decimal accepted"},
    {"rctx_v=1\nrctx_lat=-1.5\nrctx_lon=10\n",    true,  "lat valid negative accepted"},
  };
  for (auto& b : strictCases) {
    Context bc{};
    parseMeta(b.meta, strlen(b.meta), bc);
    if (bc.hasLocation != b.wantLocation) {
      printf("FAIL strict parse: %s -> hasLocation=%d want=%d\n", b.label, bc.hasLocation, b.wantLocation);
      assert(false);
    }
  }

  // Accuracy: an exponent or out-of-range figure must NOT be truncated to a
  // fake value; a negative or absurd accuracy is absent, not a precision claim.
  {
    const char* m1 = "rctx_v=1\nrctx_acc_m=1e9\n";
    Context a1{}; parseMeta(m1, strlen(m1), a1);
    assert(!a1.hasAccuracy);   // never silently 1.0
    const char* m2 = "rctx_v=1\nrctx_acc_m=-3\n";
    Context a2{}; parseMeta(m2, strlen(m2), a2);
    assert(!a2.hasAccuracy);   // negative accuracy is not a measurement
    const char* m3 = "rctx_v=1\nrctx_acc_m=2000000\n";
    Context a3{}; parseMeta(m3, strlen(m3), a3);
    assert(!a3.hasAccuracy);   // beyond MAX_ACCURACY_M is rejected
    const char* m5 = "rctx_v=1\nrctx_acc_m=inf\n";
    Context a5{}; parseMeta(m5, strlen(m5), a5);
    assert(!a5.hasAccuracy);   // non-finite accuracy is not a measurement
    const char* m4 = "rctx_v=1\nrctx_acc_m=12.5\n";
    Context a4{}; parseMeta(m4, strlen(m4), a4);
    assert(a4.hasAccuracy && fabsf(a4.accuracyMeters - 12.5f) < 0.001f);
  }

  // A malformed timestamp is absent, not epoch zero and not a partial parse.
  {
    const char* m1 = "rctx_v=1\nrctx_time_ms=abc\n";
    Context t1{}; parseMeta(m1, strlen(m1), t1);
    assert(!t1.hasTime);
    const char* m2 = "rctx_v=1\nrctx_time_ms=1790400000000x\n";
    Context t2{}; parseMeta(m2, strlen(m2), t2);
    assert(!t2.hasTime);       // trailing garbage rejected whole-token
    const char* m3 = "rctx_v=1\nrctx_time_ms=1790400000000\n";
    Context t3{}; parseMeta(m3, strlen(m3), t3);
    assert(t3.hasTime && t3.startedAtUtcMs == 1790400000000ULL);
  }

  // ── Device clock trust and the real segment start (cold-boot honesty) ─────
  // A stored phone time does not by itself make the recording start precise.
  // Without device clock trust the wire omits startedAtUtcMs; the cached
  // location is still served (age unknown, never claimed current).
  {
    Context u{};
    u.present = true; u.hasTime = true; u.startedAtUtcMs = 1790400000000ULL;
    u.hasLocation = true; u.latitude = 1.0; u.longitude = 2.0;
    u.deviceClockTrusted = false; u.hasSegmentStart = false;
    char uw[512]; serializeWireObject(u, uw, sizeof(uw));
    assert(!contains(uw, "\"startedAtUtcMs\""));
    assert(contains(uw, "\"latitude\":1"));   // cached location retained

    // Trusted: the segment's own start is exposed, distinct from gather time.
    Context tr = u;
    tr.deviceClockTrusted = true; tr.hasSegmentStart = true;
    tr.segmentStartUtcMs = 1790399555000ULL;
    char tw[512]; serializeWireObject(tr, tw, sizeof(tw));
    assert(contains(tw, "\"startedAtUtcMs\":1790399555000"));
    assert(!contains(tw, "\"startedAtUtcMs\":1790400000000"));
  }

  // Trust flag and segment start survive a .meta round trip.
  {
    Context s{};
    s.present = true; s.hasLocation = true; s.latitude = 3.0; s.longitude = 4.0;
    s.deviceClockTrusted = true; s.hasSegmentStart = true;
    s.segmentStartUtcMs = 1790399000000ULL;
    char m[512]; memset(m, 0, sizeof(m));
    serializeMeta(s, m, sizeof(m));
    assert(contains(m, "rctx_clock_ok=1"));
    assert(contains(m, "rctx_seg_ms=1790399000000"));
    Context backS{};
    assert(parseMeta(m, strlen(m), backS));
    assert(backS.deviceClockTrusted);
    assert(backS.hasSegmentStart && backS.segmentStartUtcMs == 1790399000000ULL);
  }

  // ── Compact wire form must fit one BLE single write (<= 240 bytes) ────────
  {
    Context full{};
    full.present = true;
    full.hasContextSync = true; full.contextSyncedAtUtcMs = 1790400100000ULL;
    full.hasTz = true; copyBounded(full.timezoneId, sizeof(full.timezoneId), "America/Argentina/ComodRivadavia", MAX_TZ_LEN);
    full.hasTzOffset = true; full.timezoneOffsetMinutes = -420;
    full.hasLocation = true; full.latitude = 34.052235; full.longitude = -118.243683;
    full.hasFixTime = true; full.locationFixUtcMs = 1790399700000ULL;
    full.hasAccuracy = true; full.accuracyMeters = 12.5f;
    full.approximate = true;
    char cw[512]; serializeWireCompactObject(full, cw, sizeof(cw));
    assert(cw[0] == '{' && cw[strlen(cw) - 1] == '}');
    assert(strlen(cw) <= 240);
    assert(contains(cw, "\"latitude\":34.0522"));
    assert(contains(cw, "\"longitude\":-118.2437"));
    assert(contains(cw, "\"contextSyncedAtUtcMs\":1790400100000"));
  }

  // ── Legacy vs new segment key precedence is ORDER-INDEPENDENT ─────────────
  {
    // Both keys present, legacy first: the ms form must still win.
    const char* legacyFirst =
      "rctx_v=1\nrctx_sync_ms=1790400100000\nrctx_seg_unix=1790399000\nrctx_seg_ms=1790400111000\n";
    Context c1{};
    assert(parseMeta(legacyFirst, strlen(legacyFirst), c1));
    assert(c1.hasSegmentStart);
    assert(c1.segmentStartUtcMs == 1790400111000ULL);

    // Both present, ms first: still the ms form.
    const char* msFirst =
      "rctx_v=1\nrctx_sync_ms=1790400100000\nrctx_seg_ms=1790400111000\nrctx_seg_unix=1790399000\n";
    Context c2{};
    assert(parseMeta(msFirst, strlen(msFirst), c2));
    assert(c2.segmentStartUtcMs == 1790400111000ULL);

    // Only the legacy key: it is still honoured for old notes.
    const char* legacyOnly = "rctx_v=1\nrctx_sync_ms=1790400100000\nrctx_seg_unix=1790399000\n";
    Context c3{};
    assert(parseMeta(legacyOnly, strlen(legacyOnly), c3));
    assert(c3.hasSegmentStart && c3.segmentStartUtcMs == 1790399000000ULL);
  }

  // ── Re-serializing a snapshot never duplicates the segment key ────────────
  {
    Context s{};
    s.present = true; s.deviceClockTrusted = true; s.hasSegmentStart = true;
    s.segmentStartUtcMs = 1790400111000ULL;
    s.hasContextSync = true; s.contextSyncedAtUtcMs = 1790400100000ULL;
    char a[512]; memset(a, 0, sizeof(a));
    serializeMeta(s, a, sizeof(a));
    int first = countOccurrences(a, "rctx_seg_ms=");
    assert(first == 1);
    assert(countOccurrences(a, "rctx_seg_unix=") == 0);
  }

  puts("PASS: recording context validation, absence/stale/zero, serialization, parse round-trip");
}
