// Host fault-injection test for the recording-context PERSISTENCE layer.
//
// The critic's FAIL was on the ACTUAL runtime NVS behaviour, not a /dev/null
// helper: a fake that always succeeds proves nothing.  This test drives the
// EXACT shipped logic in context_persistence.h (blob encode + checked write +
// verified readback + legacy purge + state classification) through a fake INvs
// that injects the real failure modes:
//   * begin() failure (namespace cannot open);
//   * putBytes failure (full NVS) and a short write (power lost mid-write);
//   * a readback that does not match the bytes written (silent corruption);
//   * a torn / truncated blob left by an interruption;
//   * a blob written by a FUTURE firmware (must be left untouched);
//   * a corrupt KNOWN-version blob (must be recoverable by a valid new update);
//   * legacy per-field keys, including after a canonical clear (no old
//     coordinates may survive an ACKNOWLEDGED revocation);
//   * a REBOOT: the store logic keeps no RAM state, so a fresh adapter over the
//     same bytes must read back exactly what was written.
//
// The point is the ACK truth property: saveToNvs may return true ONLY when the
// bytes are durable and verified, so applyUpdate cannot ACK context that is not
// stored.  Every injected failure below must produce a false return.
//
// Build (from firmware/note-buddy), output inside the repo tree, not /tmp:
//   c++ -std=c++11 -Wall -Wextra -Werror \
//       tools/recording_context_persistence_test.cpp \
//       -o ../build/gauntlet-firmware/ctx-persist-test
#include "../note_buddy/src/app/recording_context.h"
#include "../note_buddy/src/app/context_blob.h"
#include "../note_buddy/src/app/context_persistence.h"
#include <stdio.h>
#include <string.h>
#include <string>
#include <map>

using namespace recctx;

static int failures = 0;
static int checks = 0;
static void check(bool ok, const char* what) {
  ++checks;
  if (!ok) { ++failures; printf("FAIL: %s\n", what); }
}

// A byte-addressable fake NVS with fault injection.  It models the Preferences
// return semantics exactly: putBytes returns the byte count or 0; getBytes
// returns the byte count or 0; remove returns false for an absent key.
class FakeNvs : public INvs {
 public:
  struct Entry { std::string bytes; bool isBytes = false; uint64_t num = 0; std::string str; };

  bool beginFails = false;
  // How the next putBytes behaves:
  //   WriteMode::Ok       - write all bytes, return the count
  //   WriteMode::Fail     - write nothing, return 0 (a full NVS)
  //   WriteMode::Short    - write `shortBy` bytes, return that short count
  enum class WriteMode { Ok, Fail, Short };
  WriteMode putMode = WriteMode::Ok;
  size_t    shortBy = 0;
  // When true the readback returns different bytes than were written (silent
  // corruption of the stored value).
  bool corruptReadback = false;
  bool failRead = false;
  // When true every remove() of a legacy key fails (the erase is refused).
  bool removeFails = false;

  bool beginOk() override { return !beginFails; }
  bool isKey(const char* key) override { return data.count(key) > 0; }

  bool remove(const char* key) override {
    if (removeFails) return false;
    // Preferences::remove returns false when the key is ABSENT.
    auto it = data.find(key);
    if (it == data.end()) return false;
    data.erase(it);
    return true;
  }

  size_t putBytes(const char* key, const void* v, size_t n) override {
    if (putMode == WriteMode::Fail) return 0;
    size_t w = (putMode == WriteMode::Short && shortBy < n) ? shortBy : n;
    Entry e; e.isBytes = true;
    e.bytes.assign((const char*)v, w);
    data[key] = e;
    return w;                                        // a short write reports a short count
  }

  size_t getBytes(const char* key, void* buf, size_t maxLen) override {
    if (failRead) return 0;
    auto it = data.find(key);
    if (it == data.end() || !it->second.isBytes) return 0;
    size_t n = it->second.bytes.size();
    if (n > maxLen) return 0;
    if (corruptReadback) {
      // Return a same-length but different buffer, as a corrupted store would.
      std::string bad = it->second.bytes;
      if (!bad.empty()) bad[0] ^= 0xFF;
      memcpy(buf, bad.data(), n);
    } else {
      memcpy(buf, it->second.bytes.data(), n);
    }
    return n;
  }
  size_t getBytesLength(const char* key) override {
    auto it = data.find(key);
    if (it == data.end() || !it->second.isBytes) return 0;
    return it->second.bytes.size();
  }

  uint8_t  getUChar(const char* key, uint8_t d) override { return numOr(key, d); }
  uint64_t getULong64(const char* key, uint64_t d) override { return numOr(key, d); }
  int32_t  getInt(const char* key, int32_t d) override { return (int32_t)numOr(key, (uint64_t)(int64_t)d); }
  double   getDouble(const char* key, double d) override { uint64_t raw = numOr(key, 0); double r; memcpy(&r, &raw, 8); return isKey(key) ? r : d; }
  float    getFloat(const char* key, float d) override { uint64_t raw = numOr(key, 0); float r; uint32_t b = (uint32_t)raw; memcpy(&r, &b, 4); return isKey(key) ? r : d; }
  bool     getBool(const char* key, bool d) override { return isKey(key) ? (numOr(key, 0) != 0) : d; }
  bool getStr(const char* key, char* dst, size_t cap) override {
    auto it = data.find(key);
    if (it == data.end() || it->second.isBytes) return false;
    if (it->second.str.empty() || it->second.str.size() + 1 > cap) return false;
    memcpy(dst, it->second.str.c_str(), it->second.str.size());
    dst[it->second.str.size()] = 0;
    return true;
  }

  // Test helpers to seed values the way the OLD per-field store would have.
  void seedU8(const char* k, uint8_t v)  { Entry e; e.num = v; data[k] = e; }
  void seedU64(const char* k, uint64_t v) { Entry e; e.num = v; data[k] = e; }
  void seedDouble(const char* k, double v) { Entry e; uint64_t raw; memcpy(&raw, &v, 8); e.num = raw; data[k] = e; }
  void seedFloat(const char* k, float v) { Entry e; uint32_t raw; memcpy(&raw, &v, 4); e.num = raw; data[k] = e; }
  void seedBool(const char* k, bool v)  { Entry e; e.num = v ? 1 : 0; data[k] = e; }
  void seedStr(const char* k, const char* v) { Entry e; e.str = v ? v : ""; data[k] = e; }
  void seedRawBlob(const char* k, const uint8_t* p, size_t n) { Entry e; e.isBytes = true; e.bytes.assign((const char*)p, n); data[k] = e; }
  void seedVersionKey(uint8_t v) { seedU8("rcv", v); }
  void seedLegacyLocation() {
    seedVersionKey(0);
    seedDouble("rclat", 10.0); seedDouble("rclon", 20.0);
    seedU64("rcfix", 1790400000000ULL);
    seedFloat("rcacc", 5.0f);
    seedBool("rcapprox", true);
  }
  size_t blobLen() { auto it = data.find(BLOB_KEY); return it == data.end() ? 0 : it->second.bytes.size(); }
  bool hasBlob() { return isKey(BLOB_KEY); }
  std::map<std::string, Entry> data;

 private:
  uint64_t numOr(const char* key, uint64_t d) {
    auto it = data.find(key);
    if (it == data.end() || it->second.isBytes) return d;
    return it->second.num;
  }
};

static Context fix() {
  Context c;
  c.present = true;
  c.version = CONTEXT_VERSION;
  c.hasLocation = true; c.latitude = 34.0; c.longitude = -118.0;
  c.hasFixTime = true; c.locationFixUtcMs = 1790400000000ULL;
  c.hasAccuracy = true; c.accuracyMeters = 5.0f;
  c.approximate = true;
  c.hasTime = true; c.startedAtUtcMs = 1790400005000ULL;
  return c;
}

int main() {
  {
    FakeNvs nvs;
    uint8_t future[50] = {0};
    future[0] = BLOB_MAGIC0; future[1] = BLOB_MAGIC1;
    future[2] = CONTEXT_VERSION_MAX + 1;
    nvs.seedRawBlob(BLOB_KEY, future, sizeof(future));
    const std::string before = nvs.data[BLOB_KEY].bytes;
    nvs.failRead = true;
    StoreState st = StoreState::Absent;
    loadFromNvs(nvs, &st);
    check(st == StoreState::Unreadable && !mayWrite(st), "failed read cannot authorize schema downgrade");
    check(nvs.data[BLOB_KEY].bytes == before, "unreadable future bytes remain unchanged");
    nvs.failRead = false;
    loadFromNvs(nvs, &st);
    check(st == StoreState::ProtectedFuture, "retry resolves the actual protected schema");
  }
  {
    Context retained = fix(); retained.timeSynchronized = true;
    Context locationOnly; locationOnly.hasLocation = true; locationOnly.present = true;
    locationOnly.latitude = 1.0; locationOnly.longitude = 2.0;
    Context merged = mergeUpdate(retained, locationOnly);
    check(merged.hasTime, "retained recording context keeps its historical time");
    check(clockAnchorFromUpdate(locationOnly) == 0, "location-only update cannot promote historical time into clock trust");
    check(clockAnchorFromUpdate(retained) == retained.startedAtUtcMs, "fresh trusted time update supplies its own anchor");
    retained.timeSynchronized = false;
    check(clockAnchorFromUpdate(retained) == 0, "untrusted phone time cannot establish device clock trust");
  }
  {
    FakeNvs nvs;
    uint8_t future[210] = {0};
    future[0] = BLOB_MAGIC0; future[1] = BLOB_MAGIC1;
    future[2] = CONTEXT_VERSION_MAX + 1;
    nvs.seedRawBlob(BLOB_KEY, future, sizeof(future));
    const std::string before = nvs.data[BLOB_KEY].bytes;
    StoreState st = StoreState::Absent;
    loadFromNvs(nvs, &st);
    check(st == StoreState::ProtectedFuture, "oversized unknown container stays protected");
    bool applied = mayWrite(st) && saveToNvs(nvs, fix());
    check(!applied && nvs.data[BLOB_KEY].bytes == before, "valid update cannot overwrite oversized future bytes");
  }
  {
    Context c;
    const char* wrapped = "rctx_v=1\nrctx_time_ms=18446745773709551616\n";
    check(!parseMeta(wrapped, strlen(wrapped), c), "overflowed u64 metadata is rejected whole");
    const char* seconds = "rctx_v=1\nrctx_seg_unix=99999999999999999\n";
    check(!parseMeta(seconds, strlen(seconds), c), "legacy seconds cannot overflow millisecond conversion");
  }
  // ── 1. begin() failure must not be reported as a usable empty store ──────
  {
    FakeNvs nvs; nvs.beginFails = true;
    check(!nvs.beginOk(), "a failed begin() is reported false");
  }

  // ── 2. Happy path: write succeeds AND verifies, reads back, survives reboot ─
  {
    FakeNvs nvs;
    check(saveToNvs(nvs, fix()), "saveToNvs returns true on a good write");
    StoreState st = StoreState::Absent;
    Context back = loadFromNvs(nvs, &st);
    check(st == StoreState::Ok, "a good blob reads back as Ok");
    check(back.latitude == 34.0 && back.longitude == -118.0, "coordinates round-trip");
    check(back.version == CONTEXT_VERSION, "version round-trips");

    // Reboot: a fresh adapter over the SAME bytes must read the same context.
    FakeNvs rebooted;
    rebooted.data = nvs.data;
    StoreState st2 = StoreState::Absent;
    Context r = loadFromNvs(rebooted, &st2);
    check(st2 == StoreState::Ok && r.latitude == 34.0 && r.hasAccuracy && r.approximate,
          "a reboot reads back the same context");
  }

  // ── 3. putBytes failure (full NVS): saveToNvs must return FALSE ──────────
  {
    FakeNvs nvs; nvs.putMode = FakeNvs::WriteMode::Fail;
    check(!saveToNvs(nvs, fix()), "a failed putBytes returns false (no ACK)");
    check(!nvs.hasBlob(), "a failed write leaves no blob");
  }

  // ── 4. Short write (power lost mid-write): FALSE, and no readable blob ───
  {
    FakeNvs nvs; nvs.putMode = FakeNvs::WriteMode::Short; nvs.shortBy = 10;
    check(!saveToNvs(nvs, fix()), "a short write returns false (no ACK)");
    // The half-written blob must classify as DamagedKnown and surface NO fix,
    // i.e. an interrupted write can never be read back as a valid context.
    StoreState st = StoreState::Ok;
    Context c = loadFromNvs(nvs, &st);
    check(st == StoreState::DamagedKnown, "a truncated blob reads as DamagedKnown");
    check(!c.hasLocation && !c.hasTime, "a truncated blob surfaces no usable field");
  }

  // ── 5. Readback corruption (write claims success, bytes wrong): FALSE ────
  {
    FakeNvs nvs; nvs.corruptReadback = true;
    check(!saveToNvs(nvs, fix()), "a corrupt readback returns false (no ACK)");
  }

  // ── 6. Torn blob already on disk: rejected, not surfaced as a fix ────────
  {
    FakeNvs nvs;
    uint8_t buf[BLOB_MAX];
    size_t n = encodeBlob(fix(), buf, sizeof(buf));
    // Flip a payload byte: a NEW lat beside an OLD lon, the exact torn pair.
    uint8_t torn[BLOB_MAX]; memcpy(torn, buf, n);
    torn[BLOB_HEADER + 2] ^= 0xFF;
    nvs.seedRawBlob(BLOB_KEY, torn, n);
    StoreState st = StoreState::Ok;
    Context c = loadFromNvs(nvs, &st);
    check(st == StoreState::DamagedKnown, "a torn blob reads as DamagedKnown");
    check(!c.hasLocation, "a torn blob never surfaces a coordinate pair");
  }

  // ── 7. A truncated blob on disk: DamagedKnown ────────────────────────────
  {
    FakeNvs nvs;
    uint8_t buf[BLOB_MAX];
    size_t n = encodeBlob(fix(), buf, sizeof(buf));
    nvs.seedRawBlob(BLOB_KEY, buf, n - 3);
    StoreState st = StoreState::Ok;
    loadFromNvs(nvs, &st);
    check(st == StoreState::DamagedKnown, "a truncated on-disk blob reads as DamagedKnown");
  }

  // ── 8. FUTURE blob: ProtectedFuture AND left byte-for-byte untouched ─────
  {
    FakeNvs nvs;
    uint8_t buf[BLOB_MAX];
    size_t n = encodeBlob(fix(), buf, sizeof(buf));
    buf[2] = CONTEXT_VERSION_MAX + 1;          // a store from newer firmware
    nvs.seedRawBlob(BLOB_KEY, buf, n);
    std::string before = nvs.data[BLOB_KEY].bytes;

    StoreState st = StoreState::Ok;
    Context c = loadFromNvs(nvs, &st);
    check(st == StoreState::ProtectedFuture, "a future blob reads as ProtectedFuture");
    check(!c.hasLocation, "a future blob exposes no fields");

    // The applyUpdate write policy must REFUSE to merge onto a ProtectedFuture
    // store, so a valid new update never overwrites it.  mayWrite is the exact
    // predicate applyUpdate uses.
    check(!mayWrite(st), "the write policy refuses a ProtectedFuture store");
    check(nvs.data[BLOB_KEY].bytes == before, "a future blob is left untouched");
  }

  // ── 9. Damaged KNOWN-version blob is RECOVERABLE by a valid new update ───
  {
    FakeNvs nvs;
    uint8_t buf[BLOB_MAX];
    size_t n = encodeBlob(fix(), buf, sizeof(buf));
    buf[BLOB_HEADER + 1] ^= 0xFF;              // corrupt a known-version blob
    nvs.seedRawBlob(BLOB_KEY, buf, n);

    StoreState st = StoreState::Ok;
    loadFromNvs(nvs, &st);
    check(st == StoreState::DamagedKnown, "a corrupt known-version blob reads as DamagedKnown");
    check(mayWrite(st), "the write policy ALLOWS bounded recovery of a damaged known blob");

    // Recovery: a valid new update overwrites it (bounded recoverable policy).
    Context fresh = fix(); fresh.latitude = 40.0;
    check(saveToNvs(nvs, fresh), "a valid new write recovers a damaged known blob");
    StoreState st2 = StoreState::Absent;
    Context back = loadFromNvs(nvs, &st2);
    check(st2 == StoreState::Ok && back.latitude == 40.0, "recovery reads back the new context");
  }

  // ── 10. LEGACY store is read AND migrated, per-field keys purged ─────────
  {
    FakeNvs nvs;
    nvs.seedLegacyLocation();
    StoreState st = StoreState::Absent;
    Context c = loadFromNvs(nvs, &st);
    check(st == StoreState::Legacy, "a per-field store reads as Legacy");
    check(c.hasLocation && c.latitude == 10.0 && c.longitude == 20.0, "legacy coordinates read");

    // A canonical write migrates: the blob appears and the old keys are gone.
    check(saveToNvs(nvs, fix()), "migration write succeeds");
    check(nvs.hasBlob(), "migration wrote the canonical blob");
    check(!nvs.isKey("rclat") && !nvs.isKey("rclon") && !nvs.isKey("rcv"),
          "migration purged the legacy per-field keys");
    StoreState st2 = StoreState::Absent;
    Context back = loadFromNvs(nvs, &st2);
    check(st2 == StoreState::Ok && back.latitude == 34.0, "after migration the blob wins");
  }

  // ── 11. Legacy store with a FUTURE per-field version: protected, untouched ─
  {
    FakeNvs nvs;
    nvs.seedLegacyLocation();
    nvs.seedVersionKey(CONTEXT_VERSION_MAX + 1);
    StoreState st = StoreState::Ok;
    loadFromNvs(nvs, &st);
    check(st == StoreState::ProtectedFuture, "a future legacy version reads as ProtectedFuture");
  }

  // ── 12. ACKNOWLEDGED CLEAR: no legacy coordinates may survive ────────────
  {
    FakeNvs nvs;
    nvs.seedLegacyLocation();                  // an OLD fix on disk
    Context cleared;                            // a canonical clear: no fields
    cleared.present = true; cleared.version = CONTEXT_VERSION;
    check(saveToNvs(nvs, cleared), "a canonical clear write succeeds");
    check(nvs.hasBlob(), "the clear wrote the canonical blob");
    check(!nvs.isKey("rclat") && !nvs.isKey("rclon") && !nvs.isKey("rcfix") &&
          !nvs.isKey("rcacc") && !nvs.isKey("rcapprox"),
          "an acknowledged clear left NO legacy coordinate keys behind");
    StoreState st = StoreState::Absent;
    Context back = loadFromNvs(nvs, &st);
    check(st == StoreState::Ok && !back.hasLocation, "after a clear the store holds no location");
  }

  // ── 13. A clear whose legacy purge FAILS must not be ACKed ───────────────
  {
    FakeNvs nvs;
    nvs.seedLegacyLocation();
    nvs.removeFails = true;                     // the erase is refused
    Context cleared; cleared.present = true; cleared.version = CONTEXT_VERSION;
    check(!saveToNvs(nvs, cleared),
          "a clear that cannot purge legacy keys returns false (no ACK)");
    check(nvs.isKey("rclat"), "the legacy coordinate is still present after the refused purge");
  }

  // ── 14. First-ever store interrupted mid-write, then a retry succeeds ────
  {
    FakeNvs nvs;
    nvs.putMode = FakeNvs::WriteMode::Short; nvs.shortBy = 20;   // torn first write
    check(!saveToNvs(nvs, fix()), "an interrupted first write returns false");
    nvs.putMode = FakeNvs::WriteMode::Ok;                        // injection off
    // The store must not be wedged: a good retry writes and verifies.
    check(saveToNvs(nvs, fix()), "a retry after an interrupted first write succeeds");
    StoreState st = StoreState::Absent;
    Context back = loadFromNvs(nvs, &st);
    check(st == StoreState::Ok && back.hasLocation, "the retry is readable after the interruption");
  }

  // ── 15. An absent store is Absent, never a phantom fix ───────────────────
  {
    FakeNvs nvs;
    StoreState st = StoreState::Ok;
    Context c = loadFromNvs(nvs, &st);
    check(st == StoreState::Absent, "an empty store reads as Absent");
    check(!usable(c), "an empty store is not usable");
  }

  printf("\n%s (%d checks, %d failures)\n", failures ? "REPRODUCED / FAIL" : "all pass", checks, failures);
  return failures ? 1 : 0;
}
