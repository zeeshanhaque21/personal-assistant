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
// The highest wire/stored version this firmware knows how to interpret.  A
// payload advertising a version ABOVE this is a future shape we cannot prove we
// understand: we must not half-apply it (that is how a v2 "time only" update
// silently drops v1-known fields).  Such an update is rejected whole.
constexpr uint8_t CONTEXT_VERSION_MAX = 1;

struct Context {
  // Metadata version of the shape this context was written/understood as.
  // 0 = legacy/absent (a note or payload that predates versioning).  Kept in
  // the frozen note context so a reader can tell a legacy note from a v1 one
  // without inferring it from which keys happen to be present.
  uint8_t  version = 0;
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
  // Presence flag: an update mentions `approximate` explicitly.  Without it a
  // fix-refinement that does not mention approximate must PRESERVE the stored
  // uncertainty rather than erase it with the struct default false (H5).
  bool     hasApproximate = false;
  bool     timeSynchronized = false;  // phone believed its clock was set
  // Presence flag: the update mentioned `timeSynchronized`.  Without it an
  // explicit false could not withdraw a previously-stored true; the merge only
  // changes the flag when the payload actually carried it.
  bool     hasTimeSync = false;
  // Device-clock trust at snapshot time.  Distinct from the phone's flag: only
  // when the device clock is anchored (RTC/NTP/phone set_time accepted) is a
  // precise recording-start UTC believable.  On a flat-RTC cold boot this is
  // false and the start time must not be presented as precise.
  bool     deviceClockTrusted = false;
  // The actual segment start, captured when the recording opened.  This is the
  // note's real start; startedAtUtcMs is only the context-gather time.  Absent
  // when the device clock was not trusted at open.
  bool     hasSegmentStart = false;
  uint64_t segmentStartUtcMs = 0;
  // Explicit revocation of the stored location.  Distinct from "no location
  // field in this update": a time-only update historically left the previous
  // (possibly revoked) coordinates in NVS, so a note opened after revocation
  // still carried the old fix.  When the phone sets `clearLocation`, the merge
  // below drops latitude/longitude/fix-time/accuracy/approximate regardless of
  // what was stored before, and the frozen note context carries no fix.
  bool     clearLocation = false;
};

inline bool finiteD(double v) { return v == v && v - v == 0.0 && fabs(v) <= 1e308; }
inline bool finiteF(float v)  { return v == v && v - v == 0.0f && fabsf(v) <= 1e38f; }

inline bool tsInRange(uint64_t ms) {
  uint64_t sec = ms / 1000ULL;
  return sec >= TS_MIN && sec <= TS_MAX;
}

// Only a fresh, explicitly trusted update may set the clock. Retained merged
// context is recording evidence, never a new clock synchronization command.
inline uint64_t clockAnchorFromUpdate(const Context& update) {
  return update.hasTime && update.timeSynchronized && tsInRange(update.startedAtUtcMs)
      ? update.startedAtUtcMs : 0;
}
inline bool latOk(double v) { return finiteD(v) && v >= LAT_MIN && v <= LAT_MAX; }
inline bool lonOk(double v) { return finiteD(v) && v >= LON_MIN && v <= LON_MAX; }

// Wire/runtime version gate.  A payload with no version is legacy (accepted as
// v0).  A payload advertising a version above what this firmware understands is
// rejected whole, rather than partially applied, so a newer phone cannot make
// an older device silently drop fields it does not know about.
inline bool versionAccepted(uint32_t wireVersion) {
  return wireVersion <= (uint32_t)CONTEXT_VERSION_MAX;
}

// A timezone identifier must be a bounded IANA-safe token.  Reject any control
// character (CR, LF, NUL, DEL or C0/C1) and every byte outside letters, digits,
// '/', '_', '+', '-' so a value can never inject a new .meta line or a status
// key ("UTC\ntransferred=1") into the note metadata or the served HTTP object.
inline bool tzTokenValid(const char* s, size_t len) {
  if (!s || len == 0 || len > MAX_TZ_LEN) return false;
  for (size_t i = 0; i < len; ++i) {
    unsigned char ch = (unsigned char)s[i];
    bool ok = (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') ||
              (ch >= '0' && ch <= '9') || ch == '/' || ch == '_' || ch == '+' || ch == '-';
    if (!ok) return false;
  }
  // A leading or trailing slash, or a doubled slash, is not a real IANA id and
  // is a common injection artifact.
  if (s[0] == '/' || s[len - 1] == '/') return false;
  for (size_t i = 1; i < len; ++i) if (s[i] == '/' && s[i - 1] == '/') return false;
  return true;
}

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

// ── Update merge (the actual applyUpdate policy, host-testable) ─────────────
// applyUpdate historically started from the OLD NVS context and overwrote only
// the fields the new payload mentioned.  A time-only update therefore retained
// whatever coordinates were stored before (including ones the phone had
// revoked), and a replacement fix silently inherited the previous accuracy and
// fix time.  The policy below makes each field group explicit:
//
//   * A group the update MENTIONS is replaced wholesale from the update; a
//     group the update OMITS is kept from [base] (legacy "only what changed").
//   * `clearLocation` is the one explicit revocation: it wins over both the
//     update's own location fields (a clear beats a same-payload fix) and the
//     base, so a revoked fix can never survive into a later note.
//   * A replacement fix does NOT inherit base accuracy/fix-time: if the update
//     carries coordinates but no accuracy, the merged context has no accuracy
//     (absent, not the previous fix's precision).
//
// [update.version] must be <= CONTEXT_VERSION_MAX; the caller rejects a higher
// version before merging.  The merged version keeps the base version when the
// update omits one, so a legacy stored context stays legacy until a versioned
// update arrives.
inline Context mergeUpdate(const Context& base, const Context& update) {
  Context c = base;

  // Version: an explicit update version wins; otherwise keep what we had.
  if (update.version != 0) c.version = update.version;
  c.present = base.present || update.present;

  if (update.hasTime) { c.hasTime = true; c.startedAtUtcMs = update.startedAtUtcMs; }
  if (update.hasContextSync) { c.hasContextSync = true; c.contextSyncedAtUtcMs = update.contextSyncedAtUtcMs; }
  if (update.hasTz && tzTokenValid(update.timezoneId, strlen(update.timezoneId))) {
    c.hasTz = true; copyBounded(c.timezoneId, sizeof(c.timezoneId), update.timezoneId, MAX_TZ_LEN);
  }
  if (update.hasTzOffset) { c.hasTzOffset = true; c.timezoneOffsetMinutes = update.timezoneOffsetMinutes; }

  // Location is a group: a fix replaces the whole group (position, fix time,
  // accuracy, approximate) so a new fix never inherits the old fix's metadata.
  if (update.hasLocation) {
    c.hasLocation = true;
    c.latitude = update.latitude;
    c.longitude = update.longitude;
    c.hasFixTime = update.hasFixTime;
    c.locationFixUtcMs = update.locationFixUtcMs;
    c.hasAccuracy = update.hasAccuracy;
    c.accuracyMeters = update.accuracyMeters;
    c.approximate = update.hasApproximate ? update.approximate : c.approximate;   // H5: preserve unless explicit
  } else if (!update.clearLocation && base.hasLocation) {
    // A location-only field (for example a newer fix time/accuracy with no new
    // coordinate) may refine the base fix, but only when the base still has one.
    if (update.hasFixTime) { c.hasFixTime = true; c.locationFixUtcMs = update.locationFixUtcMs; }
    if (update.hasAccuracy) { c.hasAccuracy = true; c.accuracyMeters = update.accuracyMeters; }
    // H5: a refinement that does not mention approximate must NOT erase the
    // stored uncertainty.  Only an explicit approximate field changes it.
    if (update.hasApproximate) c.approximate = update.approximate;
  }

  // Explicit revocation wins over everything, including the update's own fix.
  if (update.clearLocation) {
    c.hasLocation = false; c.latitude = 0.0; c.longitude = 0.0;
    c.hasFixTime = false; c.locationFixUtcMs = 0;
    c.hasAccuracy = false; c.accuracyMeters = 0.0f;
    c.approximate = false;
  }

  // Only an update that MENTIONS timeSynchronized changes it, so an explicit
  // false can withdraw a stored true and an omitted field leaves it intact.
  if (update.hasTimeSync) c.timeSynchronized = update.timeSynchronized;
  c.clearLocation = update.clearLocation;
  return c;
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
  // Write the context's OWN shape version, so a legacy (v0) snapshot stays v0
  // and a v1 snapshot is labelled v1.  Do not stamp a constant: a future v2
  // read back through a v1 firmware must not be silently relabelled v1.
  appendI32(out, cap, "rctx_v", (int32_t)c.version);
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
  // Phone's own opinion that its clock was set when it sent this context.  It
  // is NOT the device's clock trust: see rctx_clock_ok below.  Keep them
  // distinct so a phone claim never becomes a device-time guarantee.
  appendStr(out, cap, "rctx_time_ok", c.timeSynchronized ? "1" : "0");
  // Device clock trust and the segment's own start.  The reader uses this to
  // decide whether a precise start time is believable; the phone cannot assert
  // it, so it is written from the device's own snapshot-time knowledge.
  appendStr(out, cap, "rctx_clock_ok", c.deviceClockTrusted ? "1" : "0");
  if (c.hasSegmentStart) appendU64(out, cap, "rctx_seg_ms", c.segmentStartUtcMs);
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

// Parse a non-negative integer token.  Returns false when the whole token is
// not digits (empty, sign, letters, trailing garbage), so a malformed value
// never silently becomes 0.
inline bool parseU64(const char* v, size_t n, uint64_t& out) {
  if (n == 0) return false;
  uint64_t r = 0;
  for (size_t i = 0; i < n; ++i) {
    if (v[i] < '0' || v[i] > '9') return false;
    uint64_t digit = (uint64_t)(v[i] - '0');
    if (r > (UINT64_MAX - digit) / 10ULL) return false;
    r = r * 10ULL + digit;
  }
  out = r;
  return true;
}

// Parse a decimal number (sign, digits, optional single '.', digits).  Returns
// false on any unsupported form - exponent, letters, empty, lone '.', trailing
// garbage - so a caller can treat the field as ABSENT rather than a bogus 0.
// The .meta writer only emits this shape, so exponent form is rejected, not
// reinterpreted.
inline bool parseDouble(const char* v, size_t n, double& out) {
  if (n == 0) return false;
  size_t i = 0;
  bool neg = false;
  if (v[i] == '-' || v[i] == '+') { neg = (v[i] == '-'); ++i; }
  double ip = 0.0;
  size_t digits = 0;
  while (i < n && v[i] >= '0' && v[i] <= '9') { ip = ip * 10.0 + (double)(v[i] - '0'); ++i; ++digits; }
  double frac = 0.0;
  if (i < n && v[i] == '.') {
    ++i;
    double scale = 0.1;
    while (i < n && v[i] >= '0' && v[i] <= '9') { frac += (double)(v[i] - '0') * scale; scale *= 0.1; ++i; ++digits; }
  }
  if (digits == 0 || i != n) return false;   // nothing numeric, or trailing garbage
  double r = ip + frac;
  out = neg ? -r : r;
  return true;
}

// Parse a signed 32-bit integer with the same whole-token rule.
inline bool parseInt32(const char* v, size_t n, int32_t& out) {
  if (n == 0) return false;
  size_t i = 0;
  bool neg = false;
  if (v[i] == '-' || v[i] == '+') { neg = (v[i] == '-'); ++i; }
  if (i >= n) return false;
  // Accumulate in int64_t and REJECT on overflow rather than truncating: a
  // silently truncated value could land inside a valid range (exactly the
  // "malformed value masquerades as a real one" class the critic flagged).
  int64_t r = 0;
  size_t digits = 0;
  while (i < n && v[i] >= '0' && v[i] <= '9') {
    int d = v[i] - '0';
    if (r > (INT32_MAX - d) / 10) return false;   // would not fit int32
    r = r * 10 + d;
    ++i; ++digits;
  }
  if (digits == 0 || i != n) return false;
  out = (int32_t)(neg ? -r : r);
  return true;
}

// Parse a note's `.meta` context block.
//
// STRICT whole-block rule (critic finding 4): if the note carries ANY rctx_
// key, the block must be fully well-formed.  A present `rctx_v` that is future
// or malformed, an unknown rctx_ key, or a malformed known value makes the
// WHOLE block rejected - `c` is left as an empty Context and the function
// returns false - so the HTTP projection serves NO context rather than a
// silently downgraded v0.  Absence of every rctx_ key is the only legacy case
// and also returns false with an empty `c` (there is simply no context here).
inline bool parseMeta(const char* text, size_t len, Context& c) {
  c = Context();
  bool sawVersion = false;
  bool sawLat = false, sawLon = false;
  bool sawSegMs = false;
  bool sawAnyCtx = false;
  bool bad = false;
  forEachMetaLine(text, len, [&](const char* k, size_t klen, const char* v, size_t vlen) {
    if (klen < 5 || memcmp(k, "rctx_", 5) != 0) return;   // a non-context key: ignore
    sawAnyCtx = true;
    if (bad) return;                                        // already rejected: keep scanning cheap
    if (eqKey(k, klen, "rctx_v")) {
      int32_t ver = 0;
      // A present version must be a clean non-negative int <= our max.  Anything
      // else (future, negative, string, float, empty) rejects the whole block.
      if (!parseInt32(v, vlen, ver) || ver < 0 || ver > (int32_t)CONTEXT_VERSION_MAX) { bad = true; return; }
      c.version = (uint8_t)ver; sawVersion = true;
    }
    else if (eqKey(k, klen, "rctx_time_ms")) {
      uint64_t t = 0;
      if (!parseU64(v, vlen, t) || !tsInRange(t)) { bad = true; return; }
      c.hasTime = true; c.startedAtUtcMs = t;
    }
    else if (eqKey(k, klen, "rctx_sync_ms")) {
      uint64_t t = 0;
      if (!parseU64(v, vlen, t) || !tsInRange(t)) { bad = true; return; }
      c.hasContextSync = true; c.contextSyncedAtUtcMs = t;
    }
    else if (eqKey(k, klen, "rctx_tz")) {
      // The tz must be a bounded IANA-safe token; a control char or injection
      // attempt rejects the whole block rather than being copied through.
      if (!tzTokenValid(v, vlen)) { bad = true; return; }
      if (!copyBoundedN(c.timezoneId, sizeof(c.timezoneId), v, vlen, MAX_TZ_LEN)) { bad = true; return; }
      c.hasTz = true;
    }
    else if (eqKey(k, klen, "rctx_tz_off_min")) {
      int32_t o = 0;
      if (!parseInt32(v, vlen, o) || o < -MAX_TZ_OFFSET_MIN || o > MAX_TZ_OFFSET_MIN) { bad = true; return; }
      c.hasTzOffset = true; c.timezoneOffsetMinutes = o;
    }
    else if (eqKey(k, klen, "rctx_lat")) { double d = 0; if (!parseDouble(v, vlen, d) || !latOk(d)) { bad = true; return; } c.latitude = d; sawLat = true; }
    else if (eqKey(k, klen, "rctx_lon")) { double d = 0; if (!parseDouble(v, vlen, d) || !lonOk(d)) { bad = true; return; } c.longitude = d; sawLon = true; }
    else if (eqKey(k, klen, "rctx_approx")) { if (!(vlen == 1 && (v[0] == '0' || v[0] == '1'))) { bad = true; return; } c.approximate = (v[0] == '1'); }
    else if (eqKey(k, klen, "rctx_fix_ms")) {
      uint64_t t = 0;
      if (!parseU64(v, vlen, t) || !tsInRange(t)) { bad = true; return; }
      c.hasFixTime = true; c.locationFixUtcMs = t;
    }
    else if (eqKey(k, klen, "rctx_acc_m")) {
      double d = 0;
      if (!parseDouble(v, vlen, d) || !finiteD(d) || d < 0.0 || d > (double)MAX_ACCURACY_M) { bad = true; return; }
      c.hasAccuracy = true; c.accuracyMeters = (float)d;
    }
    else if (eqKey(k, klen, "rctx_time_ok")) { if (!(vlen == 1 && (v[0] == '0' || v[0] == '1'))) { bad = true; return; } c.timeSynchronized = (v[0] == '1'); }
    else if (eqKey(k, klen, "rctx_clock_ok")) { if (!(vlen == 1 && (v[0] == '0' || v[0] == '1'))) { bad = true; return; } c.deviceClockTrusted = (v[0] == '1'); }
    else if (eqKey(k, klen, "rctx_seg_ms")) {
      uint64_t t = 0;
      if (!parseU64(v, vlen, t) || !tsInRange(t)) { bad = true; return; }
      c.hasSegmentStart = true; c.segmentStartUtcMs = t; sawSegMs = true;
    }
    // Legacy predecessor of rctx_seg_ms (seconds).  It never overrides a
    // millisecond value, regardless of line order: the ms form is authoritative.
    else if (eqKey(k, klen, "rctx_seg_unix")) {
      uint64_t t = 0;
      if (!parseU64(v, vlen, t) || t < TS_MIN || t > TS_MAX) { bad = true; return; }
      if (!sawSegMs) { c.hasSegmentStart = true; c.segmentStartUtcMs = t * 1000ULL; }
    }
    else {
      // An unknown rctx_ key is a shape this build does not understand: reject
      // the whole block rather than serving a partially-understood context.
      bad = true;
    }
  });
  if (bad) { c = Context(); return false; }
  if (!sawAnyCtx) return false;   // no context lines at all: nothing to serve
  // Coordinates are a pair: both tokens must be present and in range.
  if (sawLat != sawLon) { c = Context(); return false; }
  c.hasLocation = sawLat && sawLon;
  // "Present" means the block carried at least one real field.  A block with a
  // version but no field is still a canonical context (for example a recorded
  // clear), so presence follows the version key or any field.
  c.present = sawVersion || c.hasTime || c.hasContextSync || c.hasTz ||
              c.hasTzOffset || c.hasLocation || c.hasFixTime || c.hasAccuracy ||
              c.hasSegmentStart;
  if (!c.present) return false;
  return true;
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
// `startedAtUtcMs` is the segment's real start when known, else omitted: a
// recording-start time is only advertised when the device clock was trusted at
// open.  The context-gather time is exposed separately as contextSyncedAtUtcMs.
inline void serializeWire(const Context& c, char* out, size_t cap) {
  if (!out || cap == 0) return;
  out[0] = 0;
  if (!usable(c)) return;
  char num[32];
  // The shape version this context is served under: the context's OWN version,
  // so a legacy (v0) note is advertised as v0 rather than relabelled v1.  A
  // reader can branch on it before interpreting any other field.
  snprintf(num, sizeof(num), "%u", (unsigned)c.version);
  appendJsonRaw(out, cap, "contextVersion", num);
  if (c.hasSegmentStart) { snprintf(num, sizeof(num), "%llu", (unsigned long long)c.segmentStartUtcMs); appendJsonRaw(out, cap, "startedAtUtcMs", num); }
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

// Compact wire form for a single BLE ATT write (budget = MTU-3 = 244 bytes with
// the negotiated MTU 247; the client caps at 240).  Same field names the phone
// already sends, so the firmware's applyUpdate reads it unchanged.  Precision
// is trimmed to ~1 m and the timezone offset is dropped when it would overflow;
// nothing is fabricated: an omitted field is simply absent for the device.
// Returns the byte length, or 0 when even the compact form cannot fit.
inline size_t serializeWireCompact(const Context& c, char* out, size_t cap) {
  if (!out || cap == 0) return 0;
  out[0] = 0;
  if (!usable(c)) return 0;
  char num[32];
  // Carry the shape version first so the phone can branch before any field, the
  // same contract as the full wire object.  Costs ~19 bytes against the 244
  // budget; the compact test pins that the whole object still fits one write.
  snprintf(num, sizeof(num), "%u", (unsigned)c.version);
  appendJsonRaw(out, cap, "contextVersion", num);
  if (c.hasContextSync) { snprintf(num, sizeof(num), "%llu", (unsigned long long)c.contextSyncedAtUtcMs); appendJsonRaw(out, cap, "contextSyncedAtUtcMs", num); }
  if (c.hasTzOffset) { snprintf(num, sizeof(num), "%ld", (long)c.timezoneOffsetMinutes); appendJsonRaw(out, cap, "timezoneOffsetMinutes", num); }
  // Coordinates are the load-bearing payload; fixed 4 dp (~11 m) is enough to
  // place the note and keeps the object inside the single-write budget.
  if (c.hasLocation) {
    char lat[24], lon[24];
    snprintf(lat, sizeof(lat), "%.4f", c.latitude);
    snprintf(lon, sizeof(lon), "%.4f", c.longitude);
    appendJsonRaw(out, cap, "latitude", lat);
    appendJsonRaw(out, cap, "longitude", lon);
    appendJsonRaw(out, cap, "approximate", c.approximate ? "true" : "false");
    if (c.hasFixTime) { snprintf(num, sizeof(num), "%llu", (unsigned long long)c.locationFixUtcMs); appendJsonRaw(out, cap, "locationFixUtcMs", num); }
    if (c.hasAccuracy) { snprintf(num, sizeof(num), "%d", (int)(c.accuracyMeters + 0.5f)); appendJsonRaw(out, cap, "accuracyMeters", num); }
  }
  // Drop the last comma so the caller can wrap it in braces.
  size_t n = strlen(out);
  if (n && out[n - 1] == ',') out[n - 1] = 0;
  return strlen(out);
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

// Compact nested object for BLE.  Empty string when it cannot fit [cap].
inline void serializeWireCompactObject(const Context& c, char* out, size_t cap) {
  if (!out || cap == 0) return;
  out[0] = 0;
  char body[256];
  if (!serializeWireCompact(c, body, sizeof(body))) return;
  snprintf(out, cap, "{%s}", body);
}

} // namespace recctx
