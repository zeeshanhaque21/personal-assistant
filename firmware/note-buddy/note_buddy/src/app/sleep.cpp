#include "Arduino.h"
#include "../../config.h"
#include "../../globals.h"
#include "../../types.h"
#include "sleep.h"
#include "ui.h"
#include "battery.h"
#include "config_store.h"
#include "record.h"
#include "draw.h"
#include "network.h"
#include "phone_link.h"
#include "sync_policy.h"
#include "SD_MMC.h"
#include "esp_sleep.h"
#include "esp_system.h"
#include "esp_ota_ops.h"
#include "../../sounds.h"
#include "WiFi.h"

extern "C" {
#include "../../src/audio/audio_bsp.h"
}

namespace {
RTC_DATA_ATTR syncpolicy::State syncState{};
bool offerOnWake = false;

bool otaNeedsVerification() {
  esp_ota_img_states_t status;
  const esp_partition_t* p = esp_ota_get_running_partition();
  return p && esp_ota_get_state_partition(p, &status) == ESP_OK &&
         status == ESP_OTA_IMG_PENDING_VERIFY;
}

void armSleep(uint32_t seconds) {
  board.POWEER_Audio_OFF();
  board.POWEER_EPD_OFF();
  board.VBAT_POWER_ON();
  ESP_ERROR_CHECK(gpio_hold_en(EPD_PWR_PIN));
  ESP_ERROR_CHECK(gpio_hold_en(Audio_PWR_PIN));
  ESP_ERROR_CHECK(gpio_hold_en(VBAT_PWR_PIN));
  gpio_deep_sleep_hold_en();
  ESP_ERROR_CHECK(esp_sleep_disable_wakeup_source(ESP_SLEEP_WAKEUP_ALL));
  ESP_ERROR_CHECK(esp_sleep_enable_ext1_wakeup(
      (1ULL << BTN_REC) | (1ULL << BTN_PWR), ESP_EXT1_WAKEUP_ANY_LOW));
  if (seconds)
    ESP_ERROR_CHECK(esp_sleep_enable_timer_wakeup((uint64_t)seconds * 1000000ULL));
  Serial.flush();
  esp_deep_sleep_start();
}
}

void sleepBoot(bool sweepReturned) {
  if (esp_reset_reason() != ESP_RST_DEEPSLEEP) {
    syncState = {};
    return;
  }
  gpio_deep_sleep_hold_dis();
  gpio_hold_dis(EPD_PWR_PIN);
  gpio_hold_dis(Audio_PWR_PIN);
  gpio_hold_dis(VBAT_PWR_PIN);
  if (sweepReturned || !syncpolicy::valid(syncState)) return;
  offerOnWake = esp_sleep_get_wakeup_cause() == ESP_SLEEP_WAKEUP_EXT1 &&
                syncpolicy::offerSync(syncState);
  if (esp_sleep_get_wakeup_cause() == ESP_SLEEP_WAKEUP_TIMER &&
      (!syncState.pending || syncpolicy::offerSync(syncState)) &&
      !cfg::alwaysOnMode() && !cfg::stayAwake() && !isBatteryCharging() && !otaNeedsVerification()) {
    Serial.println("[sleep] empty/exhausted timer wake, skipping peripheral boot");
    armSleep(0);
  }
}

void syncReconcilePending(unsigned pending) { syncpolicy::reconcile(syncState, pending); }
void syncResetRetries(unsigned pending) { syncpolicy::success(syncState, pending); }
void syncAttemptFailed(unsigned pending) {
  syncpolicy::reconcile(syncState, pending);
  syncpolicy::failed(syncState);
}
bool syncOfferOnWake() { return offerOnWake && syncState.pending; }
unsigned syncFailureCount() { return syncState.failures; }
uint32_t syncRetrySeconds() { return syncpolicy::retrySeconds(syncState); }

void resetActivity() {
  lastActivityMs = millis();
}

void enterUltraSleep() {
  if (cfg::alwaysOnMode() || alwaysOnRunning()) {
    resetActivity();
    state = STATE_IDLE;
    showIdle();
    return;
  }
  // Settings -> "stay awake" outranks every other reason to sleep.  The guard
  // lives here rather than at the checkAutoSleep() call site because
  // enterUltraSleep() is also reached directly from the button handlers, and
  // those paths would otherwise deep-sleep the device with stay-awake on.
  if (cfg::stayAwake()) {
    Serial.println("[sleep] stay awake, sleep suppressed");
    resetActivity();
    return;
  }
  // Never deep-sleep while USB power is present.  Deep sleep cuts the
  // USB-Serial/JTAG PHY, so a board on USB power becomes unreachable over
  // serial and BLE while still apparently "plugged in".  isBatteryCharging()
  // covers the USB plug as well as a pack above its charge voltage, which is
  // what this check needs — a full pack settles below the charge threshold
  // while still on USB.
  // Pairing, an in-progress transfer and OTA verification also need a live CPU.
  bool usb = isBatteryCharging();
  if (usb || phonelink::holdAwake() || otaNeedsVerification()) {
    Serial.println(usb ? "[sleep] USB power present, sleep suppressed"
                       : "[sleep] waiting for the phone to fetch a new note");
    resetActivity();
    // Stand in for the wake-to-idle a real sleep would give. Staying on, say,
    // the tag screen let every later REC press save the same note again.
    if (state != STATE_IDLE) {
      state = STATE_IDLE;
      showIdle();
    }
    return;
  }
  // Re-initialise the panel in full-waveform mode before drawing the splash.
  // If we were in partial-refresh mode (any screen other than idle), the
  // full-waveform LUT is not active and forceFullRefresh() inside
  // showUltraSleepScreen() will not render the image correctly, leaving the
  // previous screen frozen on the display.  EPD_Init() reloads the full LUT
  // and makes the subsequent refresh reliable regardless of prior state.
  if (display) { wakeDisplay(); display->EPD_Init(); }

  auto link = phonelink::getState();
  syncReconcilePending(link.pending);
  uint32_t retry = link.bonded ? syncpolicy::retrySeconds(syncState) : 0;
  if (link.pending) showNotesWaiting(link.pending, retry, true);
  else showUltraSleepScreen();
  delay(120);

  stopTransferMode();

  WiFi.disconnect(true);
  WiFi.mode(WIFI_OFF);

  audio_playback_set_vol(0);
  noteBuddySoundSetEnabled(false);

  // Deep-sleep the panel controller (image is retained on e-paper), then cut the
  // display and audio power rails so they draw nothing during MCU deep sleep.
  if (display) display->EPD_Sleep();
  board.POWEER_Audio_OFF();
  board.POWEER_EPD_OFF();

  // Keep the battery power latch engaged so the RTC domain stays alive to wake
  // us on a button press.
  board.VBAT_POWER_ON();
  SD_MMC.end();
  Serial.printf("[sleep] pending=%u failures=%u retry=%lus\n",
                (unsigned)syncState.pending, (unsigned)syncState.failures,
                (unsigned long)retry);
  delay(50);
  // Do not deinit/reinit NimBLE: deep sleep resets its entire lifetime.
  armSleep(retry);
}

// ─── checkBatteryWarning ────────────────────────────────────────────────────
//
// Sampled every BAT_CHECK_INTERVAL_MS.  Shows a low-battery overlay for
// 4 seconds when the level first drops below BAT_LOW_THRESHOLD (%), then
// stays silent until it recovers above BAT_RECOVER_THRESHOLD (hysteresis).
//
// Must only be called from STATE_IDLE (overlay draw assumes idle screen is
// already showing behind it).
//
#define BAT_WARN_DURATION_MS  4000UL

void checkBatteryWarning() {
  uint32_t now = millis();

  // Dismiss an active overlay once its display window expires.
  if (batWarnActive && now >= batWarnShowUntilMs) {
    batWarnActive = false;
    showIdle();   // redraw clean idle screen
  }

  // Throttle ADC reads.
  if (now - lastBatCheckMs < BAT_CHECK_INTERVAL_MS) return;
  lastBatCheckMs = now;

  int pct = readBatteryPercent();
  if (pct < 0) return;   // ADC not ready / no battery

  if (!batLowWarned && pct <= BAT_LOW_THRESHOLD) {
    batLowWarned          = true;
    batWarnActive         = true;
    batWarnShowUntilMs    = now + BAT_WARN_DURATION_MS;
    showBatteryLow(pct);
  } else if (batLowWarned && pct >= BAT_RECOVER_THRESHOLD) {
    // Recovered — allow the warning to fire again next time it drops.
    batLowWarned = false;
  }
}

// ─── checkAutoSleep ─────────────────────────────────────────────────────────────
//
// Puts the device into ultra-sleep after ULTRA_SLEEP_MS of inactivity.
// Guards: active transfer server or active recording suppress sleep.
//
void checkAutoSleep() {
  if (cfg::alwaysOnMode() || alwaysOnRunning()) return;
#ifdef PHONE_LINK_INSECURE_TEST
  // Test build only: never auto-sleep.  Deep sleep cuts USB-Serial/JTAG, which
  // kills the link tests.  The battery-voltage charging heuristic is unreliable
  // once a full pack settles below 4.30 V, so do not gate on it here.
  return;
#endif
  if (transferServerActive) return;
  if (state == STATE_RECORDING) return;
  if (phonelink::syncReadyForSleep() && !cfg::stayAwake() && !isBatteryCharging()) {
    enterUltraSleep();
    return;
  }
  // "stay awake" is enforced inside enterUltraSleep(), which is also reachable
  // straight from the button handlers; checking it here too would just be a
  // second place to forget it.
  if (millis() - lastActivityMs >= ULTRA_SLEEP_MS) {
    enterUltraSleep();
  }
}
