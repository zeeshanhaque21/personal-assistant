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
  prefs.putUChar("rcv", recctx::CONTEXT_VERSION);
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
bool applyUpdate(const String& jsonBody) {
  ensureInit();
  JsonDocument doc;
  if (deserializeJson(doc, jsonBody)) return false;

  recctx::Context c = loadFromNvs();   // start from what we have, then overwrite
  c.present = true;
  bool any = false;

  // Bounded timestamps. ArduinoJson stores 64-bit ints; ms values exceed 2^31.
  if (doc["startedAtUtcMs"].is<uint64_t>()) {
    uint64_t v = doc["startedAtUtcMs"].as<uint64_t>();
    if (recctx::tsInRange(v)) { c.hasTime = true; c.startedAtUtcMs = v; any = true; }
  }
  if (doc["contextSyncedAtUtcMs"].is<uint64_t>()) {
    uint64_t v = doc["contextSyncedAtUtcMs"].as<uint64_t>();
    if (recctx::tsInRange(v)) { c.hasContextSync = true; c.contextSyncedAtUtcMs = v; any = true; }
  }
  if (doc["timezoneId"].is<const char*>()) {
    if (recctx::copyBounded(c.timezoneId, sizeof(c.timezoneId), doc["timezoneId"].as<const char*>(), recctx::MAX_TZ_LEN)) {
      c.hasTz = true; any = true;
    }
  }
  if (doc["timezoneOffsetMinutes"].is<int32_t>()) {
    int32_t v = doc["timezoneOffsetMinutes"].as<int32_t>();
    if (v >= -recctx::MAX_TZ_OFFSET_MIN && v <= recctx::MAX_TZ_OFFSET_MIN) {
      c.hasTzOffset = true; c.timezoneOffsetMinutes = v; any = true;
    }
  }

  // Location is only accepted as a pair, both finite and in range.
  bool hasLat = doc["latitude"].is<double>();
  bool hasLon = doc["longitude"].is<double>();
  if (hasLat && hasLon) {
    double lat = doc["latitude"].as<double>();
    double lon = doc["longitude"].as<double>();
    if (recctx::latOk(lat) && recctx::lonOk(lon)) {
      c.hasLocation = true; c.latitude = lat; c.longitude = lon; any = true;
      if (doc["approximate"].is<bool>()) c.approximate = doc["approximate"].as<bool>();
      else c.approximate = false;
    }
  }
  if (doc["locationFixUtcMs"].is<uint64_t>()) {
    uint64_t v = doc["locationFixUtcMs"].as<uint64_t>();
    // A fix time is only meaningful alongside a fix; a stale-but-known fix is
    // kept with its time rather than dropped.
    if (recctx::tsInRange(v)) { c.hasFixTime = true; c.locationFixUtcMs = v; any = true; }
  }
  if (doc["accuracyMeters"].is<float>()) {
    float v = doc["accuracyMeters"].as<float>();
    if (recctx::finiteF(v) && v >= 0.0f && v <= recctx::MAX_ACCURACY_M) { c.hasAccuracy = true; c.accuracyMeters = v; any = true; }
  }
  if (doc["timeSynchronized"].is<bool>()) { c.timeSynchronized = doc["timeSynchronized"].as<bool>(); any = true; }

  if (!any || !recctx::usable(c)) return false;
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
