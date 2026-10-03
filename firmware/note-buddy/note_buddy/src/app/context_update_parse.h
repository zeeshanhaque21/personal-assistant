#pragma once
#include <ArduinoJson.h>
#include "recording_context.h"

// Pure parse seam for one phone context-update JSON body.
//
// This lives in its own header, with the only external dependency being
// ArduinoJson itself, so the ACTUAL applyUpdate parsing (typed field gates,
// strict version and clearLocation handling) compiles and runs under a host
// test against the same ArduinoJson 7.1 header the firmware uses.  The .cpp
// keeps NVS/Preferences; this file keeps the decisions that must be falsified.
//
// Why a seam: the earlier round tested fake helpers and missed two real bugs.
//   H1: a clear-only update on a base holding only a location merged to an
//       empty context, and the old gate `usable(merged)` then refused to
//       persist, so a revoked fix was never actually cleared in NVS.
//   H2: `doc["contextVersion"] | 0u` coerced a negative/string/float/bool or an
//       overflowing value to a legacy 0 and accepted it.  A wire value that is
//       PRESENT but not a clean uint32 in range must be rejected, not silently
//       treated as legacy.
namespace recctx {

// True when a JSON member holds a number of ANY numeric storage (integer or
// float).  ArduinoJson's is<float>()/is<double>() are TRUE only for float
// storage, so a phone sending `latitude:34` (an integer literal) would be
// mistaken for absent.  This accepts both storages; .as<double>() then converts.
inline bool isNumeric(const JsonVariantConst& v) {
  return v.is<double>() || v.is<float>() || v.is<int64_t>() || v.is<uint64_t>() ||
         v.is<int32_t>() || v.is<uint32_t>() || v.is<int16_t>() || v.is<uint16_t>();
}

// Outcome of the version gate for a payload.
enum class VersionGate {
  Absent,   // no contextVersion key: legacy, accepted
  Ok,       // present and a clean uint32 <= CONTEXT_VERSION_MAX
  Reject,   // present but not a clean uint32, or above CONTEXT_VERSION_MAX
};

inline VersionGate versionGate(const JsonDocument& doc) {
  // Absent key = legacy: the payload predates versioning.  containsKey is used
  // rather than isNull so an EXPLICIT `"contextVersion": null` is distinguished
  // from an absent key: null is a present value of the wrong type, not legacy.
  if (!doc.containsKey("contextVersion")) return VersionGate::Absent;
  // A version must be a clean, non-negative integer within the known maximum.
  // is<uint32_t>() is false for null, a string, float, bool or a negative
  // integer, so none of those can masquerade as legacy 0.  An integer above the
  // max, or one that cannot be represented as uint32_t, is rejected whole.
  if (!doc["contextVersion"].is<uint32_t>()) return VersionGate::Reject;
  uint32_t v = doc["contextVersion"].as<uint32_t>();
  return (v <= (uint32_t)CONTEXT_VERSION_MAX) ? VersionGate::Ok : VersionGate::Reject;
}

// Result of parsing one payload into a Context delta.
struct ParsedUpdate {
  bool hasAnyField = false;   // at least one field was accepted
  Context update;             // the delta described by the payload
};

// Parse a payload into [out].  Returns false when the payload is malformed in a
// way the caller must reject whole (bad version, non-bool clearLocation) before
// any merge is attempted.  Field-level validation still accepts what it can, so
// one out-of-range coordinate does not discard a usable time update.
inline bool parseContextUpdate(const JsonDocument& doc, ParsedUpdate& out) {
  out = ParsedUpdate();
  VersionGate g = versionGate(doc);
  if (g == VersionGate::Reject) return false;

  Context& update = out.update;
  update.present = true;
  update.version = (g == VersionGate::Ok) ? (uint8_t)doc["contextVersion"].as<uint32_t>() : 0;
  bool any = false;

  if (doc["startedAtUtcMs"].is<uint64_t>()) {
    uint64_t v = doc["startedAtUtcMs"].as<uint64_t>();
    if (tsInRange(v)) { update.hasTime = true; update.startedAtUtcMs = v; any = true; }
  }
  if (doc["contextSyncedAtUtcMs"].is<uint64_t>()) {
    uint64_t v = doc["contextSyncedAtUtcMs"].as<uint64_t>();
    if (tsInRange(v)) { update.hasContextSync = true; update.contextSyncedAtUtcMs = v; any = true; }
  }
  if (doc["timezoneId"].is<const char*>()) {
    const char* tz = doc["timezoneId"].as<const char*>();
    // A tz id is a bounded IANA-safe token.  An invalid one (control chars,
    // injection attempt, over-long) is malformed and rejected WHOLE, so it can
    // never reach the note .meta or the served HTTP object.
    if (!tzTokenValid(tz, strlen(tz))) return false;
    if (!copyBounded(update.timezoneId, sizeof(update.timezoneId), tz, MAX_TZ_LEN)) return false;
    update.hasTz = true; any = true;
  }
  if (doc["timezoneOffsetMinutes"].is<int32_t>()) {
    int32_t v = doc["timezoneOffsetMinutes"].as<int32_t>();
    if (v >= -MAX_TZ_OFFSET_MIN && v <= MAX_TZ_OFFSET_MIN) {
      update.hasTzOffset = true; update.timezoneOffsetMinutes = v; any = true;
    }
  }

  // Location is only accepted as a pair, both finite and in range.  A numeric
  // field is accepted from integer OR float storage (see isNumeric) so a phone
  // sending `latitude:34` is not mistaken for absent.
  bool hasLat = isNumeric(doc["latitude"]);
  bool hasLon = isNumeric(doc["longitude"]);
  if (hasLat && hasLon) {
    double lat = doc["latitude"].as<double>();
    double lon = doc["longitude"].as<double>();
    if (latOk(lat) && lonOk(lon)) {
      update.hasLocation = true; update.latitude = lat; update.longitude = lon; any = true;
    }
  }
  // H5: `approximate` is an independent flag, NOT part of the coordinate pair.
  // It must parse even when the payload carries no coordinates (a phone may
  // refine its uncertainty alone), so it is handled outside the lat/lon block.
  // A present non-bool approximate is malformed and rejected whole, matching
  // the strict policy for clearLocation/timeSynchronized.
  if (doc.containsKey("approximate")) {
    if (!doc["approximate"].is<bool>()) return false;
    update.hasApproximate = true;
    update.approximate = doc["approximate"].as<bool>();
    any = true;
  }
  if (doc["locationFixUtcMs"].is<uint64_t>()) {
    uint64_t v = doc["locationFixUtcMs"].as<uint64_t>();
    if (tsInRange(v)) { update.hasFixTime = true; update.locationFixUtcMs = v; any = true; }
  }
  if (isNumeric(doc["accuracyMeters"])) {
    double vd = doc["accuracyMeters"].as<double>();
    float v = (float)vd;
    if (finiteF(v) && v >= 0.0f && v <= MAX_ACCURACY_M) { update.hasAccuracy = true; update.accuracyMeters = v; any = true; }
  }
  // timeSynchronized / clearLocation are strict booleans.  Presence is decided
  // by containsKey, NOT isNull, so an EXPLICIT null is a present value of the
  // wrong type and is rejected whole, while an ABSENT key is simply omitted.
  // A present non-bool is likewise rejected whole rather than coerced.
  if (doc.containsKey("timeSynchronized")) {
    if (!doc["timeSynchronized"].is<bool>()) return false;
    update.hasTimeSync = true;
    update.timeSynchronized = doc["timeSynchronized"].as<bool>();
    any = true;
  }
  if (doc.containsKey("clearLocation")) {
    if (!doc["clearLocation"].is<bool>()) return false;
    if (doc["clearLocation"].as<bool>()) update.clearLocation = true;
    any = true;
  }

  out.hasAnyField = any;
  return true;
}

// H1: whether a parsed, merged context must be written to NVS.
//
// The old gate refused to write an empty context, which silently defeated a
// clear-only update whose merge emptied the store.  Persist whenever the
// payload carried a usable field OR explicitly cleared the location: a clear is
// a real, must-not-be-dropped write even when the result has no field left.
inline bool shouldPersist(const Context& merged, const Context& update) {
  if (update.clearLocation) return true;
  return usable(merged);
}

// The NVS atomicity guard lives with the store: the canonical blob in
// context_blob.h carries its own CRC32 over the exact bytes, so a torn write is
// rejected whole.  The per-field digest that used to live here is gone with the
// per-field layout it protected.

}  // namespace recctx
