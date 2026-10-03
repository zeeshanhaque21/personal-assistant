#include "Arduino.h"
#include "../../config.h"
#include "../../globals.h"
#include "context_store.h"
#include "context_update_parse.h"
#include "context_blob.h"
#include "context_persistence.h"
#include "notes.h"
#include "rtc.h"
#include <Preferences.h>
#include <ArduinoJson.h>

// The real NVS adapter.  All store LOGIC (blob write, verified readback, legacy
// purge, state classification) lives in context_persistence.h behind the INvs
// seam, so it is the exact shipped code the host fault-injection test drives.  It
// lives under the shared "notebuddy" namespace.
//
// The canonical store is ONE blob under BLOB_KEY written with a single
// Preferences::putBytes, which NVS commits atomically: there is no window where
// a new latitude sits beside an old longitude.  The OLD per-field keys
// (rcv, rclat, ...) are read ONLY when the canonical blob is absent, so an
// already-flashed device keeps its context until the next update writes the
// canonical blob; after that the per-field keys are dead and removed.
namespace {

class PreferencesNvs : public recctx::INvs {
 public:
  // begin() returns false when the namespace cannot be opened; the caller sees
  // this through ready() and never treats an unopened store as an empty one.
  bool beginOk() override { return prefs.begin(NVS_NAMESPACE, false); }

  bool isKey(const char* key) override { return prefs.isKey(key); }
  bool remove(const char* key) override { return prefs.remove(key); }

  size_t putBytes(const char* key, const void* v, size_t n) override {
    return prefs.putBytes(key, v, n);
  }
  size_t getBytes(const char* key, void* buf, size_t maxLen) override {
    return prefs.getBytes(key, buf, maxLen);
  }
  size_t getBytesLength(const char* key) override { return prefs.getBytesLength(key); }

  uint8_t  getUChar(const char* key, uint8_t d) override { return prefs.getUChar(key, d); }
  uint64_t getULong64(const char* key, uint64_t d) override { return prefs.getULong64(key, d); }
  int32_t  getInt(const char* key, int32_t d) override { return prefs.getInt(key, d); }
  double   getDouble(const char* key, double d) override { return prefs.getDouble(key, d); }
  float    getFloat(const char* key, float d) override { return prefs.getFloat(key, d); }
  bool     getBool(const char* key, bool d) override { return prefs.getBool(key, d); }

  bool getStr(const char* key, char* dst, size_t cap) override {
    if (!dst || cap == 0) return false;
    dst[0] = 0;
    if (!prefs.isKey(key)) return false;
    String s = prefs.getString(key, "");
    if (s.length() == 0 || s.length() + 1 > cap) return false;
    memcpy(dst, s.c_str(), s.length());
    dst[s.length()] = 0;
    return true;
  }

 private:
  Preferences prefs;
};

PreferencesNvs g_nvs;   // the one adapter instance, shared by the whole store
bool inited = false;

recctx::Context loadFromNvs(recctx::StoreState* state = nullptr) {
  return recctx::loadFromNvs(g_nvs, state);
}
bool saveToNvs(const recctx::Context& c) { return recctx::saveToNvs(g_nvs, c); }

}  // namespace

namespace ctxstore {

// The store state enum lives with the persistence seam; alias it here so the
// public functions read naturally without a recctx:: prefix on every use.
using recctx::StoreState;

static void ensureInit() {
  if (inited) return;
  // begin() returns false when the namespace cannot be opened; leave `inited`
  // false so a later attempt retries, and let the callers see failures.
  inited = g_nvs.beginOk();
}

bool ready() {
  ensureInit();
  return inited;
}

recctx::Context current() {
  ensureInit();
  if (!inited) return recctx::Context();
  return loadFromNvs();
}

bool hasContext() {
  ensureInit();
  if (!inited) return false;
  StoreState st = StoreState::Absent;
  recctx::Context c = loadFromNvs(&st);
  if (st == StoreState::Ok || st == StoreState::Legacy) return recctx::usable(c);
  return false;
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
  if (!inited) return false;
  JsonDocument doc;
  if (deserializeJson(doc, jsonBody)) return false;

  // The parse is delegated to the pure seam in context_update_parse.h so the
  // EXACT runtime decisions - the strict typed version gate, strict booleans,
  // presence flags and per-field bounds - are what the host test exercises.
  // The previous round tested a copy and missed H1/H2/H5.
  recctx::ParsedUpdate parsed;
  if (!recctx::parseContextUpdate(doc, parsed)) return false;   // malformed whole: reject
  if (!parsed.hasAnyField) return false;                        // nothing usable in the payload
  const recctx::Context& update = parsed.update;

  // Refuse to merge onto a store we cannot read safely:
  //   ProtectedFuture - merging would half-read it and restamp it as v1,
  //     destroying a store written by newer firmware: never touch it;
  //   DamagedKnown - a corrupt known-version blob; a valid new update is
  //     allowed to overwrite it (bounded recovery), so it is not refused here.
  StoreState st = StoreState::Absent;
  recctx::Context base = loadFromNvs(&st);
  // A protected future store is never written: a valid new update is refused
  // whole.  A damaged known-version blob IS writable (bounded recovery).
  if (!recctx::mayWrite(st)) return false;

  recctx::Context c = recctx::mergeUpdate(base, update);

  // H1: persist on an explicit clear even when the merge left no field, so a
  // revoked fix is actually erased from NVS.  The old `usable(c)` gate dropped
  // exactly that write and left the revoked coordinates live.
  if (!recctx::shouldPersist(c, update)) return false;

  // The write is CHECKED: saveToNvs only returns true after the blob reads back
  // byte-for-byte and the legacy keys are confirmed removed.  A failed or
  // half-finished write must NOT be reported as an applied update, or the phone
  // (and the HTTP endpoint) would ACK context that is not durable.
  if (!saveToNvs(c)) return false;

  // Keep the device clock aligned with the phone anchor when it looks sane, so
  // new notes get real timestamps even when NTP was never reachable.
  const uint64_t freshAnchor = recctx::clockAnchorFromUpdate(update);
  if (freshAnchor != 0 && !timeReady) {
    time_t now = (time_t)(freshAnchor / 1000ULL);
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
  if (!inited) return 0;
  StoreState st = StoreState::Absent;
  recctx::Context c = loadFromNvs(&st);
  if (st != StoreState::Ok && st != StoreState::Legacy) return 0;
  if (!c.hasContextSync) return 0;
  uint64_t sec = c.contextSyncedAtUtcMs / 1000ULL;
  if (sec < 1700000000ULL || sec > 4102444800ULL) return 0;
  return (uint32_t)sec;
}

void snapshotToNote(int num, uint32_t startUnix, bool clockTrusted) {
  ensureInit();
  if (!inited) return;
  StoreState st = StoreState::Absent;
  recctx::Context c = loadFromNvs(&st);
  // Only a good canonical blob or the legacy per-field store may be frozen into
  // a note.  A protected future store or a damaged known-version store must not
  // be read as if understood, and must not be rewritten: leave it untouched.
  if (st != StoreState::Ok && st != StoreState::Legacy) return;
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
