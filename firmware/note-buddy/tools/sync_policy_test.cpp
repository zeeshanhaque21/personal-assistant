#include "../note_buddy/src/app/sync_policy.h"
#include "../note_buddy/src/app/device_mode.h"
#include <assert.h>
#include <stdio.h>

int main() {
  using namespace syncpolicy;
  State s{};
  assert(!valid(s) && retrySeconds(s) == 0 && !offerSync(s));
  reconcile(s, 0);
  assert(valid(s) && retrySeconds(s) == 0);
  reconcile(s, 3);
  assert(retrySeconds(s) == 300);
  const uint32_t waits[] = {300, 600, 1200, 2400, 0};
  for (uint8_t i = 0; i < MAX_FAILURES; ++i) {
    failed(s);
    assert(s.failures == i + 1 && retrySeconds(s) == waits[i]);
    // Scanning SD or rebooting from deep sleep must not erase retry history.
    reconcile(s, 3);
    assert(s.failures == i + 1);
  }
  assert(offerSync(s));
  failed(s);
  assert(s.failures == MAX_FAILURES && retrySeconds(s) == 0);
  success(s, 2); // One durable acknowledgement, two notes still waiting.
  assert(s.failures == 0 && s.pending == 2 && retrySeconds(s) == 300);
  failed(s);
  success(s, 0);
  assert(s.failures == 0 && !offerSync(s) && retrySeconds(s) == 0);
  failed(s);
  assert(s.failures == 0);
  s = {MAGIC, 2, 255};
  assert(!valid(s) && retrySeconds(s) == 0);
  reconcile(s, 2);
  assert(s.failures == 0 && s.pending == 2);
  assert(!windowEnded(DISCOVERY_MS - 1, 2, false, false));
  assert(windowEnded(DISCOVERY_MS, 2, false, false));
  assert(!windowEnded(DISCOVERY_MS, 2, true, false));
  assert(!windowEnded(DISCOVERY_MS, 2, false, true));
  assert(!windowEnded(SESSION_LIMIT_MS - 1, 2, true, true));
  assert(windowEnded(SESSION_LIMIT_MS, 2, true, true));
  assert(windowEnded(0, 0, true, true));
  // Elapsed unsigned subtraction remains correct across millis() wrap.
  const uint32_t start = UINT32_MAX - 100;
  assert(windowEnded(uint32_t(start + DISCOVERY_MS) - start, 2, false, false));
  assert(!sessionExpired(start + SESSION_LIMIT_MS - 1, start));
  assert(sessionExpired(start + SESSION_LIMIT_MS, start));
  assert(!sessionExpired(start + SESSION_LIMIT_MS + 100, start + SESSION_LIMIT_MS));
  DeviceMode mode = DeviceMode::Standby;
  assert(parseDeviceMode("always_on", mode) && mode == DeviceMode::AlwaysOn);
  assert(!parseDeviceMode("alwayson", mode) && mode == DeviceMode::AlwaysOn);
  assert(!parseDeviceMode(nullptr, mode));
  assert(parseDeviceMode("standby", mode) && mode == DeviceMode::Standby);
  assert(!strcmp(deviceModeName(mode), "standby"));
  puts("PASS: pending, partial ACK, backoff, ceiling, reset, bounded/wrapped windows");
}
