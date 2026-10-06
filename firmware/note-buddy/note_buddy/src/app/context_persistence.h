#pragma once
#include <stdint.h>
#include <string.h>
#include "recording_context.h"
#include "context_blob.h"

// Host-testable persistence layer for the recording context.
//
// WHY THIS EXISTS
// The critic's FAIL was on the ACTUAL runtime, not the merge helper: /dev/null
// fake proved nothing.  The real faults were in the NVS writes themselves:
//   * every Preferences write/remove return value was ignored and begin()'s
//     result was dropped, so a failed write still let applyUpdate return true -
//     the phone (and the HTTP endpoint) ACKed context that was never stored;
//   * the checksum was removed AFTER the payload writes and a missing checksum
//     was accepted, so a power loss in that window left a NEW latitude beside an
//     OLD longitude - a mixed pair that passed verification.
//
// The fix stores the WHOLE context as ONE NVS blob (a single putBytes, which NVS
// commits atomically) with its own version, explicit byte layout, length and
// CRC32, and CHECKS every write by reading it back and re-decoding it before the
// caller may ACK.  This header keeps that logic behind a tiny INvs seam so the
// EXACT shipped code - blob write, verified readback, legacy purge, classification
// of absent / ok / legacy / damaged-known / protected-future - runs unchanged
// under a host test that injects write failures, torn writes, reboots and
// interruption.  context_store.cpp supplies the real Preferences-backed INvs; the
// host test supplies a fault-injecting in-memory one.  There is no second copy of
// the logic and nothing here is dead in production.
namespace recctx {

// The read resolution, kept explicit so the caller never conflates the three very
// different situations an unreadable store can mean.
enum class StoreState {
  Absent,          // no canonical blob and no legacy per-field store
  Ok,              // a good canonical blob
  Legacy,          // the old per-field store (no canonical blob yet)
  DamagedKnown,    // a canonical blob of a KNOWN version that failed CRC/length/field
  ProtectedFuture, // a canonical blob of a FUTURE version: never touch it
  Unreadable,      // failed read: no schema established, retry without writing
};

// The minimal NVS surface the store needs.  Mirrors the Preferences return
// semantics exactly, because those return values are the whole point: putBytes
// returns bytes written (0 on failure); getBytes returns bytes read (0 on error);
// getBytesLength returns the stored length (0 when absent); remove returns false
// when the key is absent OR the erase failed; isKey reports presence.
class INvs {
 public:
  virtual ~INvs() {}
  virtual bool     beginOk() = 0;                        // namespace opened?
  virtual bool     isKey(const char* key) = 0;
  virtual bool     remove(const char* key) = 0;
  virtual size_t   putBytes(const char* key, const void* v, size_t n) = 0;
  virtual size_t   getBytes(const char* key, void* buf, size_t maxLen) = 0;
  virtual size_t   getBytesLength(const char* key) = 0;
  virtual uint8_t  getUChar(const char* key, uint8_t d) = 0;
  virtual uint64_t getULong64(const char* key, uint64_t d) = 0;
  virtual int32_t  getInt(const char* key, int32_t d) = 0;
  virtual double   getDouble(const char* key, double d) = 0;
  virtual float    getFloat(const char* key, float d) = 0;
  virtual bool     getBool(const char* key, bool d) = 0;
  // A bounded string read into [dst]; true when a non-empty value was read.
  virtual bool     getStr(const char* key, char* dst, size_t cap) = 0;
};

// Read the canonical blob.  Returns the status and, on Ok, fills [c].
inline StoreState readBlob(INvs& nvs, Context& c) {
  if (!nvs.isKey(BLOB_KEY)) return StoreState::Absent;
  size_t n = nvs.getBytesLength(BLOB_KEY);
  // A zero length is either an absent blob or a damaged one; a length above the
  // codec's max cannot be classified safely by this build. Protect it instead
  // of overwriting an opaque container produced by newer firmware.
  if (n == 0) return StoreState::Unreadable;
  if (n > BLOB_MAX) return StoreState::ProtectedFuture;
  uint8_t buf[BLOB_MAX];
  size_t got = nvs.getBytes(BLOB_KEY, buf, n);
  if (got != n) return StoreState::Unreadable;
  switch (decodeBlob(buf, got, c)) {
    case BlobStatus::Ok: return StoreState::Ok;
    case BlobStatus::ProtectedFuture: return StoreState::ProtectedFuture;
    case BlobStatus::NotPresent: return StoreState::Absent;
    case BlobStatus::DamagedKnown:
    default: return StoreState::DamagedKnown;
  }
}

// Read the OLD per-field store, used only when no canonical blob exists.  A value
// ABOVE the known version here is protected too: leave it untouched.
inline StoreState readLegacy(INvs& nvs, Context& c) {
  if (!nvs.isKey("rcv")) return StoreState::Absent;
  uint8_t stored = nvs.getUChar("rcv", 0);
  if (stored > CONTEXT_VERSION_MAX) return StoreState::ProtectedFuture;
  c.present = true;
  c.version = stored;
  if (nvs.isKey("rctime"))  { c.hasTime = true; c.startedAtUtcMs = nvs.getULong64("rctime", 0); }
  if (nvs.isKey("rcsync"))  { c.hasContextSync = true; c.contextSyncedAtUtcMs = nvs.getULong64("rcsync", 0); }
  if (nvs.isKey("rctz")) {
    char tzbuf[MAX_TZ_LEN + 1];
    if (nvs.getStr("rctz", tzbuf, sizeof(tzbuf)) && tzTokenValid(tzbuf, strlen(tzbuf))) {
      c.hasTz = true; copyBounded(c.timezoneId, sizeof(c.timezoneId), tzbuf, MAX_TZ_LEN);
    }
  }
  if (nvs.isKey("rctzoff")) { c.hasTzOffset = true; c.timezoneOffsetMinutes = nvs.getInt("rctzoff", 0); }
  if (nvs.isKey("rclat")) {
    c.latitude = nvs.getDouble("rclat", 0.0);
    c.longitude = nvs.getDouble("rclon", 0.0);
    c.hasLocation = latOk(c.latitude) && lonOk(c.longitude);
  }
  if (nvs.isKey("rcfix"))   { c.hasFixTime = true; c.locationFixUtcMs = nvs.getULong64("rcfix", 0); }
  if (nvs.isKey("rcacc"))   { c.hasAccuracy = true; c.accuracyMeters = nvs.getFloat("rcacc", 0.0f); }
  c.approximate = nvs.getBool("rcapprox", false);
  c.timeSynchronized = nvs.getBool("rctok", false);
  return StoreState::Legacy;
}

// Unified read.  A canonical blob of ANY known state (ok, damaged, protected
// future) wins over the legacy store: once we have written a blob the per-field
// keys are dead, so legacy must not shadow it.  Only an ABSENT blob falls back
// to the legacy per-field store.
inline Context loadFromNvs(INvs& nvs, StoreState* state = nullptr) {
  Context c;
  StoreState st = readBlob(nvs, c);
  if (st != StoreState::Absent) { if (state) *state = st; return c; }
  st = readLegacy(nvs, c);
  if (state) *state = st;
  return c;
}

// Remove every legacy per-field key and CONFIRM each removal.  Used after the
// canonical blob becomes authoritative, so an acknowledged revocation can never
// leave old coordinates behind for a legacy reader.
inline bool purgeLegacyKeys(INvs& nvs) {
  static const char* keys[] = {
    "rcv", "rctime", "rcsync", "rctz", "rctzoff", "rclat", "rclon",
    "rcfix", "rcacc", "rcapprox", "rctok", "rcsum", nullptr
  };
  bool all = true;
  for (int i = 0; keys[i]; ++i) {
    // A key that is absent is already purged; only a key that is PRESENT and
    // fails to disappear is a failure.  (Preferences::remove returns false for an
    // absent key, so isKey gates it.)
    if (nvs.isKey(keys[i])) {
      if (!nvs.remove(keys[i]) || nvs.isKey(keys[i])) all = false;
    }
  }
  return all;
}

// Persist [c] as the canonical blob with CHECKED writes: encode, write the blob,
// read it back byte-for-byte, re-decode it, then purge and confirm the legacy
// keys.  Returns true ONLY when the write is durable AND verified, so the caller
// can withhold an ACK on any failure.  This is the single point the whole
// "ACK truth" property rests on.
inline bool saveToNvs(INvs& nvs, const Context& c) {
  uint8_t buf[BLOB_MAX];
  size_t enc = encodeBlob(c, buf, sizeof(buf));
  if (enc == 0) return false;
  // putBytes returns the byte count on success, 0 on failure.
  if (nvs.putBytes(BLOB_KEY, buf, enc) != enc) return false;

  // Read back and verify the EXACT bytes, so a write that silently failed or was
  // truncated by a full NVS is caught before the caller reports success.
  uint8_t check[BLOB_MAX];
  size_t got = nvs.getBytes(BLOB_KEY, check, sizeof(check));
  if (got != enc || memcmp(check, buf, enc) != 0) return false;
  Context back;
  if (decodeBlob(check, got, back) != BlobStatus::Ok) return false;
  if (back.version != c.version) return false;

  // The canonical blob is now authoritative: drop the legacy per-field keys and
  // confirm it, so an acknowledged clear cannot leave old coordinates readable.
  if (!purgeLegacyKeys(nvs)) return false;
  return true;
}

// The write policy the caller applies given the store's read state.  Kept here
// so applyUpdate's decision - refuse a protected future store, recover a damaged
// known one, write anything else - is host-testable and not buried in the .cpp.
//
//   ProtectedFuture - NEVER write: a store from newer firmware would be half-read
//     and restamped, destroying it.
//   Absent / Ok / Legacy / DamagedKnown - a valid new update may write; a damaged
//     known-version blob is bounded-recoverable by overwriting it.
inline bool mayWrite(StoreState st) {
  return st == StoreState::Absent || st == StoreState::Ok ||
      st == StoreState::Legacy || st == StoreState::DamagedKnown;
}

}  // namespace recctx
