#pragma once
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include "recording_context.h"

// Atomic single-blob NVS codec for the recording context.
//
// The per-field NVS layout it replaces had two real faults the critic proved:
//   * every Preferences write/remove return value was ignored, so a failed or
//     half-finished write still let applyUpdate return true and the phone got an
//     ACK for context that was not durable;
//   * the checksum was removed AFTER the payload writes and a missing checksum
//     was accepted, so a power loss in that window left a mixed coordinate pair
//     that passed verification.
//
// This codec writes the WHOLE context as one NVS blob (a single putBytes, which
// NVS commits atomically) carrying its own version, an explicit byte layout, a
// length and a CRC32.  There is no padded struct and no endian or padding
// dependence: every field is written in a fixed order with a fixed width and
// little-endian byte order, so the bytes are identical on any build.
//
// Classification of what was read is explicit, so the caller never conflates the
// three very different situations:
//   Ok              a canonical blob we wrote and fully understand
//   NotPresent     no blob and no legacy per-field store: nothing to read
//   DamagedKnown   a blob claiming a version we SUPPORT but with a bad length,
//                  bad CRC or invalid field: corrupted, recoverable by a valid
//                  new update overwriting it
//   ProtectedFuture a blob claiming a version ABOVE ours: never touch it
namespace recctx {

// Blob container: magic(2) | version(1) | flags(1) | payloadLen(2 LE) | payload | crc32(4 LE)
constexpr uint8_t  BLOB_MAGIC0 = 'C';
constexpr uint8_t  BLOB_MAGIC1 = 'B';
// The single NVS key the canonical store lives under.  NVS keys are at most 15
// characters; this is well within that.
constexpr const char* BLOB_KEY = "rcblob";
// Container layout, in byte offsets:
//   0 magic0(1) | 1 magic1(1) | 2 version(1) | 3 flags(1) | 4 payloadLen(2 LE)
//   | 6 payload(payloadLen) | 6+payloadLen crc32(4 LE)
// The length field sits at offset 4, right after the 4-byte preamble; the
// payload begins at BLOB_HEADER (6).  These two offsets are distinct.
constexpr size_t   BLOB_LEN_OFF = 4;     // start of the u16 payloadLen field
constexpr size_t   BLOB_HEADER = 6;      // magic2 + version1 + flags1 + len2
constexpr size_t   BLOB_TRAILER = 4;     // crc32
// Hard cap: the payload is the fixed-width fields plus the tz id.  Bounding it
// prevents a corrupt length from steering a huge read.  Sized with slack so a
// later field does not silently overflow the buffer.
constexpr size_t   BLOB_MAX = 6 + 8 * 6 + (MAX_TZ_LEN + 1) + 32;

enum class BlobStatus {
  Ok,
  NotPresent,
  DamagedKnown,
  ProtectedFuture,
};

// CRC-32 (IEEE 802.3, reflected, poly 0xEDB88320).  Small and dependency-free;
// it only has to catch a torn or corrupted NVS entry, not resist an adversary.
inline uint32_t crc32(const uint8_t* p, size_t n) {
  uint32_t c = 0xFFFFFFFFu;
  for (size_t i = 0; i < n; ++i) {
    c ^= p[i];
    for (int k = 0; k < 8; ++k) c = (c >> 1) ^ (0xEDB88320u & (uint32_t)(-(int32_t)(c & 1u)));
  }
  return c ^ 0xFFFFFFFFu;
}

inline void putU8(uint8_t* b, size_t& o, uint8_t v) { b[o++] = v; }
inline void putU16(uint8_t* b, size_t& o, uint16_t v) { b[o++] = (uint8_t)(v & 0xFF); b[o++] = (uint8_t)(v >> 8); }
inline void putU32(uint8_t* b, size_t& o, uint32_t v) {
  for (int i = 0; i < 4; ++i) b[o++] = (uint8_t)((v >> (8 * i)) & 0xFF);
}
inline void putU64(uint8_t* b, size_t& o, uint64_t v) {
  for (int i = 0; i < 8; ++i) b[o++] = (uint8_t)((v >> (8 * i)) & 0xFF);
}
inline uint8_t  getU8(const uint8_t* b, size_t& o) { return b[o++]; }
inline uint16_t getU16(const uint8_t* b, size_t& o) { uint16_t v = (uint16_t)b[o] | ((uint16_t)b[o + 1] << 8); o += 2; return v; }
inline uint32_t getU32(const uint8_t* b, size_t& o) {
  uint32_t v = 0; for (int i = 0; i < 4; ++i) v |= ((uint32_t)b[o + i] << (8 * i)); o += 4; return v;
}
inline uint64_t getU64(const uint8_t* b, size_t& o) {
  uint64_t v = 0; for (int i = 0; i < 8; ++i) v |= ((uint64_t)b[o + i] << (8 * i)); o += 8; return v;
}

// A little-endian IEEE-754 double, encoded as its exact 8 bytes via a union of
// unsigned integers so no float formatting or endianness leaks into the bytes.
inline void putF64(uint8_t* b, size_t& o, double v) {
  uint64_t bits;
  memcpy(&bits, &v, 8);
  putU64(b, o, bits);
}
inline double getF64(const uint8_t* b, size_t& o) {
  uint64_t bits = getU64(b, o);
  double v; memcpy(&v, &bits, 8); return v;
}
inline void putF32(uint8_t* b, size_t& o, float v) {
  uint32_t bits;
  memcpy(&bits, &v, 4);
  putU32(b, o, bits);
}
inline float getF32(const uint8_t* b, size_t& o) {
  uint32_t bits = getU32(b, o);
  float v; memcpy(&v, &bits, 4); return v;
}

// Field presence bitmask in the payload preamble.  Fixed bits so an unknown
// future bit can be rejected rather than silently ignored.
enum : uint16_t {
  BF_TIME     = 1u << 0,
  BF_SYNC     = 1u << 1,
  BF_TZ       = 1u << 2,
  BF_TZOFF    = 1u << 3,
  BF_LOC      = 1u << 4,
  BF_FIXTIME  = 1u << 5,
  BF_ACC      = 1u << 6,
  BF_APPROX   = 1u << 7,
  BF_TIMESYNC = 1u << 8,
  BF_SEGSTART = 1u << 9,
  BF_CLOCKOK  = 1u << 10,
  BF_KNOWN_MASK = BF_TIME | BF_SYNC | BF_TZ | BF_TZOFF | BF_LOC | BF_FIXTIME |
                  BF_ACC | BF_APPROX | BF_TIMESYNC | BF_SEGSTART | BF_CLOCKOK,
};

// Encode [c] into [out] (cap bytes).  Returns the byte length, or 0 when it
// does not fit.  [out] must be at least BLOB_MAX.  Deterministic: the same
// context always yields the same bytes.
inline size_t encodeBlob(const Context& c, uint8_t* out, size_t cap) {
  if (!out || cap < BLOB_MAX) return 0;
  uint16_t flags = 0;
  if (c.hasTime)          flags |= BF_TIME;
  if (c.hasContextSync)   flags |= BF_SYNC;
  if (c.hasTz)            flags |= BF_TZ;
  if (c.hasTzOffset)      flags |= BF_TZOFF;
  if (c.hasLocation)      flags |= BF_LOC;
  if (c.hasFixTime)       flags |= BF_FIXTIME;
  if (c.hasAccuracy)      flags |= BF_ACC;
  if (c.approximate)      flags |= BF_APPROX;
  if (c.timeSynchronized) flags |= BF_TIMESYNC;
  if (c.hasSegmentStart)  flags |= BF_SEGSTART;
  if (c.deviceClockTrusted) flags |= BF_CLOCKOK;

  uint8_t payload[128];
  size_t o = 0;
  putU16(payload, o, flags);
  putU64(payload, o, c.startedAtUtcMs);
  putU64(payload, o, c.contextSyncedAtUtcMs);
  putU64(payload, o, c.locationFixUtcMs);
  putU32(payload, o, (uint32_t)c.timezoneOffsetMinutes);
  putF64(payload, o, c.latitude);
  putF64(payload, o, c.longitude);
  putF32(payload, o, c.accuracyMeters);
  putU64(payload, o, c.segmentStartUtcMs);
  putU8(payload, o, (uint8_t)(c.approximate ? 1 : 0));
  putU8(payload, o, (uint8_t)(c.timeSynchronized ? 1 : 0));
  // tz id as u8 length + bytes (no NUL stored).
  size_t tzLen = strlen(c.timezoneId);
  if (tzLen > MAX_TZ_LEN) tzLen = MAX_TZ_LEN;
  putU8(payload, o, (uint8_t)tzLen);
  for (size_t i = 0; i < tzLen; ++i) putU8(payload, o, (uint8_t)c.timezoneId[i]);

  size_t total = BLOB_HEADER + o + BLOB_TRAILER;
  if (total > cap) return 0;
  size_t w = 0;
  putU8(out, w, BLOB_MAGIC0);
  putU8(out, w, BLOB_MAGIC1);
  putU8(out, w, c.version);
  putU8(out, w, 0);                       // flags byte: reserved, must be 0
  putU16(out, w, (uint16_t)o);            // payload length
  memcpy(out + w, payload, o);
  w += o;
  putU32(out, w, crc32(out, BLOB_HEADER + o));
  return w;
}

// Classify and, when Ok, decode into [c].  Never reads past [len].  A blob
// claiming a version above ours is ProtectedFuture and [c] is left untouched.
inline BlobStatus decodeBlob(const uint8_t* b, size_t len, Context& c) {
  if (!b || len < BLOB_HEADER + BLOB_TRAILER) return BlobStatus::DamagedKnown;
  if (b[0] != BLOB_MAGIC0 || b[1] != BLOB_MAGIC1) return BlobStatus::DamagedKnown;
  uint8_t ver = b[2];
  if (ver > CONTEXT_VERSION_MAX) return BlobStatus::ProtectedFuture;
  if (b[3] != 0) return BlobStatus::DamagedKnown;   // reserved flag set: unknown shape
  // The payload length is at offset 4, NOT at BLOB_HEADER: the 4-byte preamble
  // is magic(2)+version(1)+flags(1), then the u16 length, then the payload at
  // offset 6.  Reading it at 6 landed on the first payload byte (the flags) and
  // rejected every healthy blob.
  size_t lenOff = BLOB_LEN_OFF;
  uint16_t plen = getU16(b, lenOff);
  if ((size_t)plen > BLOB_MAX || BLOB_HEADER + plen + BLOB_TRAILER != len) return BlobStatus::DamagedKnown;
  // getU32 takes a size_t& cursor, so it needs an lvalue.  A named local holds
  // the CRC trailer offset; the offset and boundaries are unchanged.
  size_t crcOff = (size_t)BLOB_HEADER + plen;
  uint32_t want = getU32(b, crcOff);
  if (want != crc32(b, BLOB_HEADER + plen)) return BlobStatus::DamagedKnown;

  // Decode the payload.
  Context d;
  d.present = true;
  d.version = ver;
  size_t o = 0;
  const uint8_t* p = b + BLOB_HEADER;
  uint16_t flags = getU16(p, o);
  if (flags & ~BF_KNOWN_MASK) return BlobStatus::DamagedKnown;   // unknown presence bit
  d.startedAtUtcMs = getU64(p, o);
  d.contextSyncedAtUtcMs = getU64(p, o);
  d.locationFixUtcMs = getU64(p, o);
  d.timezoneOffsetMinutes = (int32_t)getU32(p, o);
  d.latitude = getF64(p, o);
  d.longitude = getF64(p, o);
  d.accuracyMeters = getF32(p, o);
  d.segmentStartUtcMs = getU64(p, o);
  uint8_t approxB = getU8(p, o);
  uint8_t timeSyncB = getU8(p, o);
  uint8_t tzLen = getU8(p, o);
  if (tzLen > MAX_TZ_LEN || o + tzLen != plen) return BlobStatus::DamagedKnown;
  char tz[MAX_TZ_LEN + 1];
  for (size_t i = 0; i < tzLen; ++i) tz[i] = (char)getU8(p, o);
  tz[tzLen] = 0;

  // Presence bits drive the fields; values are validated so a well-formed CRC
  // over a nonsense value is still rejected rather than trusted.
  d.hasTime = (flags & BF_TIME) != 0;
  d.hasContextSync = (flags & BF_SYNC) != 0;
  d.hasTzOffset = (flags & BF_TZOFF) != 0;
  d.hasLocation = (flags & BF_LOC) != 0;
  d.hasFixTime = (flags & BF_FIXTIME) != 0;
  d.hasAccuracy = (flags & BF_ACC) != 0;
  d.approximate = (flags & BF_APPROX) != 0;
  d.timeSynchronized = (flags & BF_TIMESYNC) != 0;
  d.hasSegmentStart = (flags & BF_SEGSTART) != 0;
  d.deviceClockTrusted = (flags & BF_CLOCKOK) != 0;
  if (d.hasTime && !tsInRange(d.startedAtUtcMs)) return BlobStatus::DamagedKnown;
  if (d.hasContextSync && !tsInRange(d.contextSyncedAtUtcMs)) return BlobStatus::DamagedKnown;
  if (d.hasFixTime && !tsInRange(d.locationFixUtcMs)) return BlobStatus::DamagedKnown;
  if (d.hasSegmentStart && !tsInRange(d.segmentStartUtcMs)) return BlobStatus::DamagedKnown;
  if (d.hasLocation && !(latOk(d.latitude) && lonOk(d.longitude))) return BlobStatus::DamagedKnown;
  if (d.hasAccuracy && !(finiteF(d.accuracyMeters) && d.accuracyMeters >= 0.0f && d.accuracyMeters <= MAX_ACCURACY_M)) return BlobStatus::DamagedKnown;
  if (d.hasTzOffset && (d.timezoneOffsetMinutes < -MAX_TZ_OFFSET_MIN || d.timezoneOffsetMinutes > MAX_TZ_OFFSET_MIN)) return BlobStatus::DamagedKnown;
  if ((flags & BF_TZ) != 0) {
    if (!tzTokenValid(tz, tzLen)) return BlobStatus::DamagedKnown;
    copyBoundedN(d.timezoneId, sizeof(d.timezoneId), tz, tzLen, MAX_TZ_LEN);
    d.hasTz = true;
  }
  // A set presence flag whose boolean byte disagrees is a corrupt record.
  if ((approxB > 1) || (timeSyncB > 1)) return BlobStatus::DamagedKnown;
  if ((d.approximate && !approxB) || (!d.approximate && approxB)) return BlobStatus::DamagedKnown;
  if ((d.timeSynchronized && !timeSyncB) || (!d.timeSynchronized && timeSyncB)) return BlobStatus::DamagedKnown;

  c = d;
  return BlobStatus::Ok;
}

// Encode a canonical EMPTY context (a recorded clear).  It has no fields but is
// still a real, durable record, so a reader can tell "cleared" from "never set".
inline size_t encodeClearedBlob(uint8_t version, uint8_t* out, size_t cap) {
  Context e; e.present = true; e.version = version;
  return encodeBlob(e, out, cap);
}

}  // namespace recctx
