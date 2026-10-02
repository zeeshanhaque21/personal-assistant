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
  assert(contains(wire, "\"startedAtUtcMs\":1790400000000"));
  assert(contains(wire, "\"timezoneId\":\"America/Los_Angeles\""));
  assert(contains(wire, "\"timezoneOffsetMinutes\":-420"));
  assert(contains(wire, "\"latitude\":34.052235"));
  assert(contains(wire, "\"longitude\":-118.243683"));
  assert(contains(wire, "\"approximate\":true"));
  assert(contains(wire, "\"locationFixUtcMs\":1790399700000"));
  assert(contains(wire, "\"accuracyMeters\":12.5"));
  assert(contains(wire, "\"timeSynchronized\":true"));
  assert(!contains(wire, ",}"));   // no dangling comma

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

  // A lone coordinate is not a fix: the pair rule holds on parse.
  const char* loneLat = "rctx_v=1\nrctx_lat=34.0\n";
  Context lone{};
  parseMeta(loneLat, strlen(loneLat), lone);
  assert(!lone.hasLocation);

  // An out-of-range stored coordinate degrades to "no location", never a fix.
  const char* badLat = "rctx_v=1\nrctx_lat=95.0\nrctx_lon=10.0\n";
  Context bad{};
  parseMeta(badLat, strlen(badLat), bad);
  assert(!bad.hasLocation);

  // Zero coordinates parse as a real (0,0) fix, distinct from absence.
  const char* zeroMeta = "rctx_v=1\nrctx_lat=0\nrctx_lon=0\nrctx_approx=0\n";
  Context z{};
  assert(parseMeta(zeroMeta, strlen(zeroMeta), z));
  assert(z.hasLocation && z.latitude == 0.0 && z.longitude == 0.0 && !z.approximate);
  char zw[128]; serializeWireObject(z, zw, sizeof(zw));
  assert(contains(zw, "\"latitude\":0"));
  assert(contains(zw, "\"longitude\":0"));

  // Hostile .meta values never produce invalid JSON: a quote/backslash in the
  // tz field is dropped rather than emitted.
  const char* evil = "rctx_v=1\nrctx_tz=bad\"inject\nrctx_lat=1.0\nrctx_lon=2.0\n";
  Context ev{};
  parseMeta(evil, strlen(evil), ev);
  char ew[256]; serializeWireObject(ev, ew, sizeof(ew));
  assert(!contains(ew, "inject"));
  assert(contains(ew, "\"latitude\":1"));

  puts("PASS: recording context validation, absence/stale/zero, serialization, parse round-trip");
}
