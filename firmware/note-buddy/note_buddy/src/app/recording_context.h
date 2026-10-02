#pragma once
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <math.h>

// Phone-supplied recording context (time + location), protocol v1 context
// extension.  Pure and host-testable: no Arduino dependency, so the validation
// and serialization rules run under tools/recording_context_test.cpp.
//
// Absence vs stale vs zero is load-bearing.  A missing coordinate is NOT (0,0)
// and a missing time is NOT epoch 0:
//   * each optional field has an explicit presence flag (hasX),
//   * an old fix is kept with its fix age, not replaced by a zero,
//   * an approximate fix is labelled approximate, never silently promoted.
//
// The device has no GPS.  The phone's cached fix is the phone's last known
// position, and the device must never present it as the current physical
// position of the device.
namespace recctx {

// Reject coordinates and timestamps outside physically / protocol plausible
// ranges, and every non-finite value, BEFORE storing anything.
constexpr double LAT_MIN = -90.0;
constexpr double LAT_MAX = 90.0;
constexpr double LON_MIN = -180.0;
constexpr double LON_MAX = 180.0;
// 26 Aug 1971 .. 1 Jan 2100.  Below this a phone clock is not believable.
constexpr uint64_t TS_MIN = 100000000ULL;    // seconds
constexpr uint64_t TS_MAX = 4102444800ULL;   // 2100-01-01 UTC
constexpr uint32_t MAX_TZ_LEN = 40;          // IANA id or POSIX string
constexpr int32_t  MAX_TZ_OFFSET_MIN = 16 * 60;
constexpr float    MAX_ACCURACY_M = 1000000.0f;
constexpr uint32_t MAX_ADDRESS_LEN = 160;

// Bumped whenever the stored/wire shape changes.  Absent version = 0 = legacy.
constexpr uint8_t CONTEXT_VERSION = 1;

struct Context {
  // Set when any field arrived over the wire.  Absence is distinct from zeros.
  bool     present = false;
  // Phone UTC time at the moment the update was sent, and when it synced.
  bool     hasTime = false;           // startedAtUtcMs supplied and in range
  uint64_t startedAtUtcMs = 0;        // phone's UTC clock (synchronization anchor)
  bool     hasContextSync = false;    // contextSyncedAtUtcMs supplied
  uint64_t contextSyncedAtUtcMs = 0;  // when the phone gathered this update
  bool     hasTz = false;
  char     timezoneId[MAX_TZ_LEN + 1] = {0};   // IANA id (best-effort) or empty
  bool     hasTzOffset = false;
  int32_t  timezoneOffsetMinutes = 0;          // UTC offset at the fix/sync time
  bool     hasLocation = false;       // lat+lon both present and in range
  double   latitude = 0.0;
  double   longitude = 0.0;
  bool     hasFixTime = false;
  uint64_t locationFixUtcMs = 0;      // when the fix was taken (may be older)
  bool     hasAccuracy = false;
  float    accuracyMeters = 0.0f;
  bool     approximate = false;       // Android supplied approximate location
  bool     timeSynchronized = false;  // phone believed its clock was set
};

inline bool finiteD(double v) { return v == v && v - v == 0.0 && fabs(v) <= 1e308; }
inline bool finiteF(float v)  { return v == v && v - v == 0.0f && fabsf(v) <= 1e38f; }

inline bool tsInRange(uint64_t ms) {
  uint64_t sec = ms / 1000ULL;
  return sec >= TS_MIN && sec <= TS_MAX;
}
inline bool latOk(double v) { return finiteD(v) && v >= LAT_MIN && v <= LAT_MAX; }
inline bool lonOk(double v) { return finiteD(v) && v >= LON_MIN && v <= LON_MAX; }

// Copy a source string into a fixed buffer, trimming to the max length and
// rejecting embedded NULs; returns false when the source is unusable.
inline bool copyBounded(char* dst, size_t cap, const char* src, size_t maxLen) {
  if (!dst || cap == 0) return false;
  dst[0] = 0;
  if (!src) return false;
  size_t n = 0;
  while (src[n] != 0) {
    if (n >= maxLen || n + 1 >= cap) break;
    dst[n] = src[n];
    ++n;
  }
  dst[n] = 0;
  return n > 0;
}

// Length-bounded variant for a value that lives inside a larger buffer (a
// .meta line is not NUL-terminated at its value).  Stops at [len] as well as at
// an embedded NUL, so it can never read past the value into the next key.
inline bool copyBoundedN(char* dst, size_t cap, const char* src, size_t len, size_t maxLen) {
  if (!dst || cap == 0) return false;
  dst[0] = 0;
  if (!src) return false;
  size_t lim = len < maxLen ? len : maxLen;
  size_t n = 0;
  while (n < lim && src[n] != 0 && n + 1 < cap) { dst[n] = src[n]; ++n; }
  dst[n] = 0;
  return n > 0;
}

// A context is worth storing only if it carries at least one usable field.
inline bool usable(const Context& c) {
  return c.present && (c.hasTime || c.hasLocation || c.hasTz || c.hasContextSync);
}

// True when the location is old enough that it must be labelled stale rather
// than presented as a current position.  [nowMs] is the device clock, which may
// itself be unsynchronized; the age is only meaningful when both are known.
constexpr uint64_t STALE_FIX_MS = 30ULL * 60ULL * 1000ULL;   // 30 min
inline bool fixIsStale(const Context& c, uint64_t nowMs) {
  if (!c.hasLocation || !c.hasFixTime) return false;
  if (nowMs <= c.locationFixUtcMs) return false;
  return (nowMs - c.locationFixUtcMs) >= STALE_FIX_MS;
}

// ── Fixed-point double formatting ───────────────────────────────────────────
// Without std::to_string / Arduino String, so the pure header stays host-safe.
// Keeps up to 7 decimal places (~1 cm) and trims trailing zeros.
struct StringD {
  char buf[32];
  explicit StringD(double v) {
    if (!finiteD(v)) v = 0.0;
    bool neg = v < 0;
    if (neg) v = -v;
    uint64_t ip = (uint64_t)v;
    double frac = v - (double)ip;
    char tmp[48];
    if (frac < 0.00000005) {
      snprintf(tmp, sizeof(tmp), "%s%llu", neg ? "-" : "", (unsigned long long)ip);
    } else {
      char fs[16];
      snprintf(fs, sizeof(fs), "%.7f", frac);
      const char* dot = strchr(fs, '.');
      const char* digs = dot ? dot + 1 : "0";
      size_t dl = strlen(digs);
      while (dl > 1 && digs[dl - 1] == '0') --dl;
      snprintf(tmp, sizeof(tmp), "%s%llu.%.*s", neg ? "-" : "", (unsigned long long)ip, (int)dl, digs);
    }
    size_t n = 0;
    while (tmp[n] && n + 1 < sizeof(buf)) { buf[n] = tmp[n]; ++n; }
    buf[n] = 0;
  }
  const char* cstr() const { return buf; }
};

// ── .meta serialization ─────────────────────────────────────────────────────
// Key=value lines, appended to the existing note .meta file.  Only present
// fields are written, so a note with no context has no context keys and legacy
// notes read back as absent, not as zeros.
inline void appendU64(char* out, size_t cap, const char* key, uint64_t v) {
  size_t n = strlen(out);
  if (n >= cap) return;
  snprintf(out + n, cap - n, "%s=%llu\n", key, (unsigned long long)v);
}
inline void appendI32(char* out, size_t cap, const char* key, int32_t v) {
  size_t n = strlen(out);
  if (n >= cap) return;
  snprintf(out + n, cap - n, "%s=%ld\n", key, (long)v);
}
inline void appendStr(char* out, size_t cap, const char* key, const char* v) {
  size_t n = strlen(out);
  if (n >= cap || !v || !v[0]) return;
  snprintf(out + n, cap - n, "%s=%s\n", key, v);
}

// Serialize only the fields that are present.  [out] must be zeroed by caller.
inline void serializeMeta(const Context& c, char* out, size_t cap) {
  if (!out || cap == 0) return;
  out[0] = 0;
  if (!usable(c)) return;
  appendI32(out, cap, "rctx_v", (int32_t)CONTEXT_VERSION);
  if (c.hasTime)       appendU64(out, cap, "rctx_time_ms", c.startedAtUtcMs);
  if (c.hasContextSync) appendU64(out, cap, "rctx_sync_ms", c.contextSyncedAtUtcMs);
  if (c.hasTz)         appendStr(out, cap, "rctx_tz", c.timezoneId);
  if (c.hasTzOffset)   appendI32(out, cap, "rctx_tz_off_min", c.timezoneOffsetMinutes);
  if (c.hasLocation) {
    appendStr(out, cap, "rctx_lat", StringD(c.latitude).cstr());
    appendStr(out, cap, "rctx_lon", StringD(c.longitude).cstr());
    appendStr(out, cap, "rctx_approx", c.approximate ? "1" : "0");
  }
  if (c.hasFixTime)    appendU64(out, cap, "rctx_fix_ms", c.locationFixUtcMs);
  if (c.hasAccuracy)   appendStr(out, cap, "rctx_acc_m", StringD((double)c.accuracyMeters).cstr());
  appendStr(out, cap, "rctx_time_ok", c.timeSynchronized ? "1" : "0");
}

// ── .meta parsing ───────────────────────────────────────────────────────────
// Reverse of serializeMeta, so GET /api/v1/notes can hand the phone the same
// context a note captured, without the device keeping a second copy in RAM.
// Only keys present in the file are set; absence stays absence.

// Split "key=value\n" lines in [text,len]; calls fn(key, klen, val, vlen).
template <typename Fn>
inline void forEachMetaLine(const char* text, size_t len, Fn fn) {
  if (!text) return;
  size_t i = 0;
  while (i < len) {
    size_t j = i;
    while (j < len && text[j] != '\n') ++j;
    size_t lineEnd = j;
    if (lineEnd > i && text[lineEnd - 1] == '\r') --lineEnd;
    const char* line = text + i;
    size_t ll = lineEnd - i;
    // Skip blank lines and comments (#), and lines with no '='.
    if (ll && line[0] != '#') {
      size_t eq = 0;
      while (eq < ll && line[eq] != '=') ++eq;
      if (eq < ll) fn(line, eq, line + eq + 1, ll - eq - 1);
    }
    i = (j < len) ? j + 1 : len;
  }
}

inline bool eqKey(const char* k, size_t klen, const char* want) {
  size_t n = strlen(want);
  return klen == n && memcmp(k, want, n) == 0;
}

inline uint64_t parseU64(const char* v, size_t n) {
  uint64_t r = 0;
  for (size_t i = 0; i < n; ++i) {
    if (v[i] < '0' || v[i] > '9') break;
    r = r * 10ULL + (uint64_t)(v[i] - '0');
  }
  return r;
}

inline double parseDouble(const char* v, size_t n) {
  // Bounded manual parse: sign, integer part, optional fraction.  The writer
  // only ever emits this shape, so no exponent/localized form is needed.
  size_t i = 0;
  bool neg = false;
  if (i < n && (v[i] == '-' || v[i] == '+')) { neg = (v[i] == '-'); ++i; }
  double ip = 0.0;
  while (i < n && v[i] >= '0' && v[i] <= '9') { ip = ip * 10.0 + (double)(v[i] - '0'); ++i; }
  double frac = 0.0, scale = 0.1;
  if (i < n && v[i] == '.') {
    ++i;
    while (i < n && v[i] >= '0' && v[i] <= '9') { frac += (double)(v[i] - '0') * scale; scale *= 0.1; ++i; }
  }
  double r = ip + frac;
  return neg ? -r : r;
}

inline int32_t parseInt32(const char* v, size_t n) {
  size_t i = 0;
  bool neg = false;
  if (i < n && (v[i] == '-' || v[i] == '+')) { neg = (v[i] == '-'); ++i; }
  int64_t r = 0;
  while (i < n && v[i] >= '0' && v[i] <= '9') { if (r < 100000000LL) r = r * 10 + (v[i] - '0'); ++i; }
  return (int32_t)(neg ? -r : r);
}

inline bool parseMeta(const char* text, size_t len, Context& c) {
  c = Context();
  bool sawVersion = false;
  bool sawLat = false, sawLon = false;
  forEachMetaLine(text, len, [&](const char* k, size_t klen, const char* v, size_t vlen) {
    if (eqKey(k, klen, "rctx_v")) { sawVersion = true; }
    else if (eqKey(k, klen, "rctx_time_ms")) {
      if (tsInRange(parseU64(v, vlen))) { c.hasTime = true; c.startedAtUtcMs = parseU64(v, vlen); }
    }
    else if (eqKey(k, klen, "rctx_sync_ms")) {
      if (tsInRange(parseU64(v, vlen))) { c.hasContextSync = true; c.contextSyncedAtUtcMs = parseU64(v, vlen); }
    }
    else if (eqKey(k, klen, "rctx_tz")) {
      if (copyBoundedN(c.timezoneId, sizeof(c.timezoneId), v, vlen, MAX_TZ_LEN)) c.hasTz = true;
    }
    else if (eqKey(k, klen, "rctx_tz_off_min")) {
      int32_t o = parseInt32(v, vlen);
      if (o >= -MAX_TZ_OFFSET_MIN && o <= MAX_TZ_OFFSET_MIN) { c.hasTzOffset = true; c.timezoneOffsetMinutes = o; }
    }
    else if (eqKey(k, klen, "rctx_lat")) { c.latitude = parseDouble(v, vlen); sawLat = true; }
    else if (eqKey(k, klen, "rctx_lon")) { c.longitude = parseDouble(v, vlen); sawLon = true; }
    else if (eqKey(k, klen, "rctx_approx")) { c.approximate = (v[0] == '1'); }
    else if (eqKey(k, klen, "rctx_fix_ms")) {
      if (tsInRange(parseU64(v, vlen))) { c.hasFixTime = true; c.locationFixUtcMs = parseU64(v, vlen); }
    }
    else if (eqKey(k, klen, "rctx_acc_m")) {
      double d = parseDouble(v, vlen);
      if (finiteD(d) && d >= 0.0 && d <= (double)MAX_ACCURACY_M) { c.hasAccuracy = true; c.accuracyMeters = (float)d; }
    }
    else if (eqKey(k, klen, "rctx_time_ok")) { c.timeSynchronized = (v[0] == '1'); }
  });
  // Coordinates are a pair: both keys present, both in range.  A missing key is
  // absence, not a (0,0) fix, so a legacy note never looks geolocated.
  c.hasLocation = sawLat && sawLon && latOk(c.latitude) && lonOk(c.longitude);
  c.present = sawVersion;
  return usable(c);
}

// ── Wire serialization ──────────────────────────────────────────────────────
// The nested JSON context object for GET /api/v1/notes.  Built here rather than
// via ArduinoJson so the exact same shape the phone sends is round-trippable
// and testable on the host.  Absent fields are omitted, never zeroed.
inline void appendJsonStr(char* out, size_t cap, const char* key, const char* v) {
  size_t n = strlen(out);
  if (n >= cap) return;
  // The values we emit (IANA ids) contain no quote/backslash; reject them
  // rather than emit invalid JSON from a corrupted .meta.
  for (const char* p = v; *p; ++p) if (*p == '"' || *p == '\\' || (unsigned char)*p < 0x20) return;
  snprintf(out + n, cap - n, "\"%s\":\"%s\",", key, v);
}
inline void appendJsonRaw(char* out, size_t cap, const char* key, const char* raw) {
  size_t n = strlen(out);
  if (n >= cap) return;
  snprintf(out + n, cap - n, "\"%s\":%s,", key, raw);
}

// Writes the object body (no outer braces) into [out]; returns offset written.
inline void serializeWire(const Context& c, char* out, size_t cap) {
  if (!out || cap == 0) return;
  out[0] = 0;
  if (!usable(c)) return;
  char num[32];
  if (c.hasTime) { snprintf(num, sizeof(num), "%llu", (unsigned long long)c.startedAtUtcMs); appendJsonRaw(out, cap, "startedAtUtcMs", num); }
  if (c.hasContextSync) { snprintf(num, sizeof(num), "%llu", (unsigned long long)c.contextSyncedAtUtcMs); appendJsonRaw(out, cap, "contextSyncedAtUtcMs", num); }
  if (c.hasTz) appendJsonStr(out, cap, "timezoneId", c.timezoneId);
  if (c.hasTzOffset) { snprintf(num, sizeof(num), "%ld", (long)c.timezoneOffsetMinutes); appendJsonRaw(out, cap, "timezoneOffsetMinutes", num); }
  if (c.hasLocation) {
    appendJsonRaw(out, cap, "latitude", StringD(c.latitude).cstr());
    appendJsonRaw(out, cap, "longitude", StringD(c.longitude).cstr());
    appendJsonRaw(out, cap, "approximate", c.approximate ? "true" : "false");
  }
  if (c.hasFixTime) { snprintf(num, sizeof(num), "%llu", (unsigned long long)c.locationFixUtcMs); appendJsonRaw(out, cap, "locationFixUtcMs", num); }
  if (c.hasAccuracy) appendJsonRaw(out, cap, "accuracyMeters", StringD((double)c.accuracyMeters).cstr());
  appendJsonRaw(out, cap, "timeSynchronized", c.timeSynchronized ? "true" : "false");
}

// Serialize the full nested object including braces.  Empty string when absent.
inline void serializeWireObject(const Context& c, char* out, size_t cap) {
  if (!out || cap == 0) return;
  out[0] = 0;
  if (!usable(c)) return;
  char body[512];
  serializeWire(c, body, sizeof(body));
  size_t n = strlen(body);
  if (n && body[n - 1] == ',') body[n - 1] = 0;   // drop the trailing comma
  snprintf(out, cap, "{%s}", body);
}

} // namespace recctx
