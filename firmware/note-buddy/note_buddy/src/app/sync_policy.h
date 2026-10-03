#pragma once
#include <stdint.h>

// Plain RTC-retained state, independent of Arduino so the retry rules can be
// exercised on the host. SD metadata remains the source of truth on full boot.
namespace syncpolicy {
constexpr uint32_t MAGIC = 0x53594e31;
constexpr uint8_t MAX_FAILURES = 5;
constexpr uint32_t FIRST_RETRY_SECONDS = 300;
constexpr uint32_t DISCOVERY_MS = 30000;
constexpr uint32_t SESSION_LIMIT_MS = 180000;

struct State {
  uint32_t magic;
  uint32_t pending;
  uint8_t failures;
};

inline bool valid(const State& s) {
  return s.magic == MAGIC && s.failures <= MAX_FAILURES;
}
inline void reconcile(State& s, uint32_t pending) {
  if (!valid(s)) s = {MAGIC, 0, 0};
  s.pending = pending;
  if (!pending) s.failures = 0;
}
inline void success(State& s, uint32_t pending) {
  s = {MAGIC, pending, 0};
}
inline void failed(State& s) {
  if (s.pending && s.failures < MAX_FAILURES) ++s.failures;
}
inline uint32_t retrySeconds(const State& s) {
  if (!valid(s) || !s.pending || s.failures == MAX_FAILURES) return 0;
  return FIRST_RETRY_SECONDS << (s.failures ? s.failures - 1 : 0);
}
inline bool offerSync(const State& s) {
  return valid(s) && s.pending && s.failures == MAX_FAILURES;
}
inline bool windowEnded(uint32_t elapsed, uint32_t pending, bool connected, bool wifiBusy) {
  return !pending || elapsed >= SESSION_LIMIT_MS ||
         (elapsed >= DISCOVERY_MS && !connected && !wifiBusy);
}
// Active AP sessions expire on lack of authenticated progress, not file age.
inline bool sessionExpired(uint32_t now, uint32_t lastProgress) {
  return uint32_t(now - lastProgress) >= SESSION_LIMIT_MS;
}
} // namespace syncpolicy
