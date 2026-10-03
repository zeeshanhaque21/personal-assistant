#include "Arduino.h"
#include "../../config.h"
#include "../../globals.h"
#include "context_store.h"
#include "notes.h"
#include "rtc.h"
#include <Preferences.h>
#include <ArduinoJson.h>

// Every NVS key here is under the shared "notebuddy" namespace.  The context
// block is versioned (rcv) so a future shape can migrate without guessing.
namespace {
Preferences prefs;
bool inited = false;

// Rebuild a Context from NVS.  Absence is preserved: a key that is not present
// reads back as "no field", never as a zero.  The presence booleans are the
// source of truth, so an old fix is identifiable as an old fix.
recctx::Context loadFromNvs() {
  recctx::Context c;
  if (!prefs.isKey("rcv")) return c;          // nothing stored yet
  c.present = true;
  // Stored shape version.  Absent/oversize degrades to 0 (legacy) rather than a
  // guessed version, so an unknown future value never looks understood.
  uint8_t stored = prefs.getUChar("rcv", 0);
  c.version = (stored <= recctx::CONTEXT_VERSION_MAX) ? stored : 0;
  if (prefs.isKey("rctime"))  { c.hasTime = true; c.startedAtUtcMs = (uint64_t)prefs.getULong64("rctime", 0); }
  if (prefs.isKey("rcsync"))  { c.hasContextSync = true; c.contextSyncedAtUtcMs = (uint64_t)prefs.getULong64("rcsync", 0); }
  if (prefs.isKey("rctz")) {
    String tz = prefs.getString("rctz", "");
    if (tz.length()) { c.hasTz = true; recctx::copyBounded(c.timezoneId, sizeof(c.timezoneId), tz.c_str(), recctx::MAX_TZ_LEN); }
  }
  if (prefs.isKey("rctzoff")) { c.hasTzOffset = true; c.timezoneOffsetMinutes = (int32_t)prefs.getInt("rctzoff", 0); }
  if (prefs.isKey("rclat"))   {
    c.latitude = prefs.getDouble("rclat", 0.0);
    c.longitude = prefs.getDouble("rclon", 0.0);
    // A stored coordinate is only a location when it is still in range, so a
    // corrupted NVS entry degrades to "no location" instead of a bogus fix.
    c.hasLocation = recctx::latOk(c.latitude) && recctx::lonOk(c.longitude);
  }
  if (prefs.isKey("rcfix"))   { c.hasFixTime = true; c.locationFixUtcMs = (uint64_t)prefs.getULong64("rcfix", 0); }
  if (prefs.isKey("rcacc"))   { c.hasAccuracy = true; c.accuracyMeters = prefs.getFloat("rcacc", 0.0f); }
  c.approximate = prefs.getBool("rcapprox", false);
  c.timeSynchronized = prefs.getBool("rctok", false);
  return c;
}

void saveToNvs(const recctx::Context& c) {
  // Persist the shape version this context was understood as, so a reader can
  // distinguish a legacy (v0) stored context from a v1 one without guessing
  // from which keys happen to be present.
  prefs.putUChar("rcv", c.version ? c.version : recctx::CONTEXT_VERSION);
  // Only write keys for present fields; erase the others so a later update that
  // drops a field (for example location revoked) does not leave a stale value.
  if (c.hasTime) prefs.putULong64("rctime", c.startedAtUtcMs); else prefs.remove("rctime");
  if (c.hasContextSync) prefs.putULong64("rcsync", c.contextSyncedAtUtcMs); else prefs.remove("rcsync");
  if (c.hasTz) prefs.putString("rctz", c.timezoneId); else prefs.remove("rctz");
  if (c.hasTzOffset) prefs.putInt("rctzoff", c.timezoneOffsetMinutes); else prefs.remove("rctzoff");
  if (c.hasLocation) {
    prefs.putDouble("rclat", c.latitude);
    prefs.putDouble("rclon", c.longitude);
  } else { prefs.remove("rclat"); prefs.remove("rclon"); }
  if (c.hasFixTime) prefs.putULong64("rcfix", c.locationFixUtcMs); else prefs.remove("rcfix");
  if (c.hasAccuracy) prefs.putFloat("rcacc", c.accuracyMeters); else prefs.remove("rcacc");
  prefs.putBool("rcapprox", c.approximate);
  prefs.putBool("rctok", c.timeSynchronized);
}
}  // namespace

namespace ctxstore {

static void ensureInit() {
  if (inited) return;
  prefs.begin(NVS_NAMESPACE, false);
  inited = true;
}

recctx::Context current() {
  ensureInit();
  return loadFromNvs();
}

bool hasContext() {
  ensureInit();
  return recctx::usable(loadFromNvs());
}

// Parse one phone context update.  Every field is optional; validation rejects
// out-of-range and non-finite values individually so one bad coordinate does
// not discard an otherwise usable time update.
//
// The update is parsed into its OWN Context and merged via recctx::mergeUpdate,
// never applied field-by-field onto the stored one.  Two hazards that caused:
//   * a time-only update retained whatever coordinates were stored before,
//     including ones the phone had explicitly revoked;
//   * a replacement fix inherited the previous fix's accuracy and fix time.
// mergeUpdate makes a mentioned group replace wholesale, an omitted group stay,
// and `clearLocation` an explicit revocation that wins over both.
bool applyUpdate(const String& jsonBody) {
  ensureInit();
  JsonDocument doc;
  if (deserializeJson(doc, jsonBody)) return false;

  // Wire version gate: absent = legacy (v0).  A version above what we know is
  // rejected whole rather than partially applied, so a newer phone cannot make
  // this device silently drop fields it does not understand.
  uint32_t wireVersion = doc["contextVersion"] | 0u;
  if (!recctx::versionAccepted(wireVersion)) return false;

  recctx::Context update;   // the delta described by THIS payload
  update.present = true;
  update.version = (uint8_t)wireVersion;
  bool any = false;

  // Bounded timestamps. ArduinoJson stores 64-bit ints; ms values exceed 2^31.
  if (doc["startedAtUtcMs"].is<uint64_t>()) {
    uint64_t v = doc["startedAtUtcMs"].as<uint64_t>();
    if (recctx::tsInRange(v)) { update.hasTime = true; update.startedAtUtcMs = v; any = true; }
  }
  if (doc["contextSyncedAtUtcMs"].is<uint64_t>()) {
    uint64_t v = doc["contextSyncedAtUtcMs"].as<uint64_t>();
    if (recctx::tsInRange(v)) { update.hasContextSync = true; update.contextSyncedAtUtcMs = v; any = true; }
  }
  if (doc["timezoneId"].is<const char*>()) {
    if (recctx::copyBounded(update.timezoneId, sizeof(update.timezoneId), doc["timezoneId"].as<const char*>(), recctx::MAX_TZ_LEN)) {
      update.hasTz = true; any = true;
    }
  }
  if (doc["timezoneOffsetMinutes"].is<int32_t>()) {
    int32_t v = doc["timezoneOffsetMinutes"].as<int32_t>();
    if (v >= -recctx::MAX_TZ_OFFSET_MIN && v <= recctx::MAX_TZ_OFFSET_MIN) {
      update.hasTzOffset = true; update.timezoneOffsetMinutes = v; any = true;
    }
  }

  // Location is only accepted as a pair, both finite and in range.  A fix is a
  // group: position, fix time, accuracy and approximate travel together.
  bool hasLat = doc["latitude"].is<double>();
  bool hasLon = doc["longitude"].is<double>();
  if (hasLat && hasLon) {
    double lat = doc["latitude"].as<double>();
    double lon = doc["longitude"].as<double>();
    if (recctx::latOk(lat) && recctx::lonOk(lon)) {
      update.hasLocation = true; update.latitude = lat; update.longitude = lon; any = true;
      update.approximate = doc["approximate"].is<bool>() ? doc["approximate"].as<bool>() : false;
    }
  }
  if (doc["locationFixUtcMs"].is<uint64_t>()) {
    uint64_t v = doc["locationFixUtcMs"].as<uint64_t>();
    // A fix time is only meaningful alongside a fix; a stale-but-known fix is
    // kept with its time rather than dropped.
    if (recctx::tsInRange(v)) { update.hasFixTime = true; update.locationFixUtcMs = v; any = true; }
  }
  if (doc["accuracyMeters"].is<float>()) {
    float v = doc["accuracyMeters"].as<float>();
    if (recctx::finiteF(v) && v >= 0.0f && v <= recctx::MAX_ACCURACY_M) { update.hasAccuracy = true; update.accuracyMeters = v; any = true; }
  }
  if (doc["timeSynchronized"].is<bool>()) { update.timeSynchronized = doc["timeSynchronized"].as<bool>(); any = true; }
  // Explicit revocation of the stored fix.  This alone is a usable update: it
  // must be accepted so the device can clear a previously-stored location even
  // when the phone sends nothing else.
  if (doc["clearLocation"].is<bool>() && doc["clearLocation"].as<bool>()) { update.clearLocation = true; any = true; }

  if (!any) return false;
  recctx::Context c = recctx::mergeUpdate(loadFromNvs(), update);
  if (!recctx::usable(c)) return false;
  saveToNvs(c);

  // Keep the device clock aligned with the phone anchor when it looks sane, so
  // new notes get real timestamps even when NTP was never reachable.
  if (c.hasTime && !timeReady) {
    time_t now = (time_t)(c.startedAtUtcMs / 1000ULL);
    if (now > 1700000000) {
      timeval tv; tv.tv_sec = now; tv.tv_usec = 0;
      settimeofday(&tv, nullptr);
      rtcSyncChipFromSystem();
      timeReady = true;
    }
  }
  return true;
}

uint32_t lastSyncUnix() {
  ensureInit();
  recctx::Context c = loadFromNvs();
  if (!c.hasContextSync) return 0;
  uint64_t sec = c.contextSyncedAtUtcMs / 1000ULL;
  if (sec < 1700000000ULL || sec > 4102444800ULL) return 0;
  return (uint32_t)sec;
}

void snapshotToNote(int num, uint32_t startUnix, bool clockTrusted) {
  ensureInit();
  recctx::Context c = loadFromNvs();
  if (!recctx::usable(c)) return;

  // Encode the device's own clock trust at snapshot time.  This is distinct
  // from the phone's `timeSynchronized` flag: only an anchored device clock
  // makes a precise recording-start UTC believable.  A flat-RTC cold boot sets
  // this false, so the reader never sees a manufactured precise timestamp.
  c.deviceClockTrusted = clockTrusted;

  // The segment's real start, captured independently of the location gather.
  // When the clock is trusted this is a precise UTC instant; otherwise the
  // start is left absent rather than guessed from the last sync time.
  if (clockTrusted && startUnix > 1700000000UL) {
    c.hasSegmentStart = true;
    c.segmentStartUtcMs = (uint64_t)startUnix * 1000ULL;
  } else {
    c.hasSegmentStart = false;
  }

  // Drop the context-gather time from the frozen snapshot when the device clock
  // was not trusted: it is a phone-gather instant, not this note's start, and
  // serving it as `startedAtUtcMs` is the C6 failure.  Keep it only when it is
  // an honest "context gathered at" alongside a trusted start.
  if (!clockTrusted) c.hasTime = false;

  char block[1024];
  memset(block, 0, sizeof(block));
  recctx::serializeMeta(c, block, sizeof(block));
  if (!block[0]) return;
  appendNoteMetaBlock(num, block);
}

}  // namespace ctxstore
