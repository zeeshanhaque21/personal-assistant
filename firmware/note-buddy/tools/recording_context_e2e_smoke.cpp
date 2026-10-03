// Representative host end-to-end smoke for the recording-context wire. Replays the phone's JSON shapes
// through the same pure header the firmware compiles (recording_context.h): the BLE payload budget, the
// .meta strict parse, and the cold-boot clock-trust behaviour.
//
// Build (from firmware/note-buddy):
//   c++ -std=c++11 -Wall -Wextra -Werror tools/recording_context_e2e_smoke.cpp -o /tmp/ctx-e2e-smoke
#include "../note_buddy/src/app/recording_context.h"
#include <stdio.h>
#include <string.h>
#include <math.h>

using namespace recctx;

static int failures = 0;
static void check(bool ok, const char* what) {
  printf("%s %s\n", ok ? "  ok  " : " FAIL ", what);
  if (!ok) failures++;
}

int main() {
  printf("== B2: BLE payload budget ==\n");
  // The phone cannot write more than MTU-3 = 244 bytes in one ATT write; the
  // current client cap is 240. Measure what a real full-fix context needs.
  Context wireCtx;
  wireCtx.present = true;
  wireCtx.hasTime = true; wireCtx.startedAtUtcMs = 1790400000000ULL;
  wireCtx.hasContextSync = true; wireCtx.contextSyncedAtUtcMs = 1790400100000ULL;
  wireCtx.hasTz = true; copyBounded(wireCtx.timezoneId, sizeof(wireCtx.timezoneId), "America/Los_Angeles", MAX_TZ_LEN);
  wireCtx.hasTzOffset = true; wireCtx.timezoneOffsetMinutes = -420;
  wireCtx.hasLocation = true; wireCtx.latitude = 34.052235; wireCtx.longitude = -118.243683;
  wireCtx.hasFixTime = true; wireCtx.locationFixUtcMs = 1790399700000ULL;
  wireCtx.hasAccuracy = true; wireCtx.accuracyMeters = 12.5f;
  wireCtx.approximate = true; wireCtx.timeSynchronized = true;
  char wire[640]; serializeWireObject(wireCtx, wire, sizeof(wire));
  printf("  full wire object = %zu bytes\n", strlen(wire));
  // The COMPACT form is what the phone must send over one BLE write.
  char compact[640]; serializeWireCompactObject(wireCtx, compact, sizeof(compact));
  printf("  compact wire object = %zu bytes: %s\n", strlen(compact), compact);
  check(strlen(compact) > 0 && strlen(compact) <= 240,
        "B2 compact full-fix context fits the 240-byte single BLE write");
  // Worst case: a long IANA timezone id is the biggest single field.
  Context worst = wireCtx;
  copyBounded(worst.timezoneId, sizeof(worst.timezoneId), "America/Argentina/ComodRivadavia", MAX_TZ_LEN);
  char wc[640]; serializeWireCompactObject(worst, wc, sizeof(wc));
  printf("  compact worst tz = %zu bytes\n", strlen(wc));
  check(strlen(wc) <= 240, "B2 compact worst-case timezone fits 240");

  printf("== B3: .meta garbage parse ==\n");
  struct { const char* meta; bool wantLocation; const char* label; } bad[] = {
    {"rctx_v=1\nrctx_lat=inf\nrctx_lon=10\n", false, "lat=inf is not a fix"},
    {"rctx_v=1\nrctx_lat=nan\nrctx_lon=10\n", false, "lat=nan is not a fix"},
    {"rctx_v=1\nrctx_lat=abc\nrctx_lon=10\n", false, "lat=abc is not a fix"},
    {"rctx_v=1\nrctx_lat=\nrctx_lon=10\n",    false, "lat empty is not a fix"},
  };
  for (auto& b : bad) {
    Context c; bool ok = parseMeta(b.meta, strlen(b.meta), c);
    printf("  [%s] ok=%d hasLocation=%d lat=%.3f\n", b.label, ok, c.hasLocation, c.latitude);
    check(c.hasLocation == b.wantLocation, b.label);
  }
  // Exponent form: "1e9" must not silently become 1.0.
  {
    const char* m = "rctx_v=1\nrctx_acc_m=1e9\n";
    Context c; parseMeta(m, strlen(m), c);
    printf("  [acc=1e9] hasAccuracy=%d acc=%.3f\n", c.hasAccuracy, c.accuracyMeters);
    check(!(c.hasAccuracy && c.accuracyMeters == 1.0f),
          "B3 acc=1e9 is not truncated to 1.0");
  }

  printf("== B4: cold-boot precise time without trust ==\n");
  // A context stored on the phone does NOT by itself make the recording start
  // precise.  With the device clock untrusted (flat-RTC cold boot) the wire must
  // omit startedAtUtcMs rather than serve the phone-gather instant as the start.
  {
    Context c;
    c.present = true; c.hasTime = true; c.startedAtUtcMs = 1790400000000ULL;
    c.hasLocation = true; c.latitude = 1.0; c.longitude = 2.0;
    c.deviceClockTrusted = false; c.hasSegmentStart = false;
    char w[640]; serializeWireObject(c, w, sizeof(w));
    printf("  untrusted wire: %s\n", w);
    check(strstr(w, "startedAtUtcMs") == nullptr,
          "B4 untrusted clock omits precise startedAtUtcMs");
    check(strstr(w, "\"latitude\":1") != nullptr,
          "B4 untrusted clock keeps the cached location");

    // Trusted: the real segment start is exposed, distinct from the gather time.
    Context t = c;
    t.deviceClockTrusted = true; t.hasSegmentStart = true; t.segmentStartUtcMs = 1790399555000ULL;
    char tw[640]; serializeWireObject(t, tw, sizeof(tw));
    printf("  trusted wire: %s\n", tw);
    check(strstr(tw, "\"startedAtUtcMs\":1790399555000") != nullptr,
          "B4 trusted clock exposes the real segment start");
  }

  printf("\n%s (%d failures)\n", failures ? "REPRODUCED / FAIL" : "all pass", failures);
  return failures ? 1 : 0;
}
