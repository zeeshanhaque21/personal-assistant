#include "Arduino.h"
#include "../../config.h"
#include "../../globals.h"
#include "../../sounds.h"
#include "power_sweep.h"
#include "draw.h"
#include "ui.h"
#include "record.h"
#include "network.h"
#include "phone_link.h"
#include "SD_MMC.h"
#include "esp_sleep.h"
#include "esp_system.h"
#include "esp_ota_ops.h"
#include "esp_private/periph_ctrl.h"
#include "hal/usb_serial_jtag_ll.h"

namespace {
constexpr uint32_t MAGIC = 0x50575231;
constexpr uint32_t ALL_STEPS = 0x7f;
struct SweepReport {
  uint32_t magic, seconds, completed, error;
  uint32_t aoSeconds[2], aoNotes[2], aoDropped[2];
};
RTC_NOINIT_ATTR SweepReport saved;
SweepReport last = {};
bool resultPending = false;

void screen(int step, const char* title, const char* detail) {
  board.POWEER_EPD_ON();
  delay(50);
  display->EPD_Init();
  showPowerSweep(step, title, detail, saved.seconds);
  display->EPD_Sleep();
  board.POWEER_EPD_OFF();
  clearDisplayDirty();
}

bool waitStep() {
  const uint32_t start = millis();
  while (millis() - start < saved.seconds * 1000UL) {
    if (digitalRead(BTN_REC) == LOW || digitalRead(BTN_PWR) == LOW) return false;
    delay(20);
  }
  return true;
}

void finishEarly(uint32_t error) {
  saved.error = error;
  // Reboot restores USB, clocks, audio, BLE and display without changing NVS.
  ESP.restart();
}

void idleStep(int step, const char* title, const char* detail) {
  screen(step, title, detail);
  if (!waitStep()) finishEarly(1);
  saved.completed |= 1UL << (step - 1);
}

void captureStep(int step, const char* title, const char* detail) {
  screen(step, title, detail);
  state = STATE_RECORDING;
  const bool ok = recordAlways(saved.seconds * 1000UL);
  const int slot = step - 3;
  saved.aoSeconds[slot] = g_aoStats.seconds;
  saved.aoNotes[slot] = g_aoStats.notes;
  saved.aoDropped[slot] = g_aoStats.droppedFrames;
  state = STATE_IDLE;
  // No audio, early button exit, task failure or dropped frames is NOT a pass.
  if (!ok || g_aoStats.seconds + 1 < saved.seconds || g_aoStats.droppedFrames)
    finishEarly(2);
  saved.completed |= 1UL << (step - 1);
}
}

bool powerSweepBoot() {
  if (saved.magic != MAGIC || saved.seconds < 10 || saved.seconds > 300) return false;
  if (esp_reset_reason() == ESP_RST_DEEPSLEEP) {
    gpio_deep_sleep_hold_dis();
    gpio_hold_dis(EPD_PWR_PIN);
    gpio_hold_dis(Audio_PWR_PIN);
    gpio_hold_dis(VBAT_PWR_PIN);
    if (esp_sleep_get_wakeup_cause() == ESP_SLEEP_WAKEUP_TIMER)
      saved.completed |= 1UL << 6;
    else saved.error = 1;
  } else if (!saved.error) {
    saved.error = 3;  // reset/crash before the final timer wake
  }
  last = saved;
  saved.magic = 0;   // a later ordinary wake must never rerun the sweep
  resultPending = true;
  return true;
}

void powerSweepPrintResult() {
  if (last.magic != MAGIC) {
    Serial.println("[power] no report since this boot");
    return;
  }
  Serial.printf("[power] %s: %lus/step mask=0x%02lx error=%lu reset=%d wake=%d\n",
      last.completed == ALL_STEPS && !last.error ? "PASS" : "INCOMPLETE",
      (unsigned long)last.seconds, (unsigned long)last.completed,
      (unsigned long)last.error, (int)esp_reset_reason(), (int)esp_sleep_get_wakeup_cause());
  for (int i = 0; i < 2; ++i)
    Serial.printf("[power] AO %s: seconds=%lu notes=%lu dropped=%lu\n",
        i == 0 ? "silence" : "speech", (unsigned long)last.aoSeconds[i],
        (unsigned long)last.aoNotes[i], (unsigned long)last.aoDropped[i]);
}

bool powerSweepShowResult() {
  if (!resultPending) return false;
  resultPending = false;
  powerSweepPrintResult();
  const bool passed = last.completed == ALL_STEPS && !last.error;
  showPowerSweep(0, passed ? "sweep complete" : "sweep stopped",
      passed ? "USB restored" : "see POWERRESULT", 0);
  return true;
}

void runPowerSweep(uint32_t stepSeconds) {
  if (stepSeconds < 10 || stepSeconds > 300 || state == STATE_RECORDING ||
      audioPlaying || transferServerActive || captivePortalActive) {
    Serial.println("[power] need idle device and 10..300 seconds/step");
    return;
  }
  esp_ota_img_states_t otaState;
  if (esp_ota_get_state_partition(esp_ota_get_running_partition(), &otaState) == ESP_OK &&
      otaState == ESP_OTA_IMG_PENDING_VERIFY) {
    Serial.println("[power] wait for the 30s OTA self-test before starting");
    return;
  }
  Serial.printf("[power] starting 7 steps, %lus each; USB off until timer wake.\n",
                (unsigned long)stepSeconds);
  Serial.flush();
  delay(150);
  saved = {};
  saved.seconds = stepSeconds;
  saved.magic = MAGIC;
  stopTransferMode();
  phonelink::suspend();
  noteBuddySoundSetEnabled(false);
  while (displayBusy()) delay(1);

  // Serial.end() alone only tears down the driver. Disconnect PHY pads AND
  // gate the USB-Serial/JTAG peripheral clock; no USB host can keep us awake.
  Serial.end();
  USB_SERIAL_JTAG.conf0.dp_pullup = 0;
  usb_serial_jtag_ll_phy_enable_pad(false);
  periph_module_disable(PERIPH_USB_MODULE);

  if (!setCpuFrequencyMhz(240)) finishEarly(4);
  idleStep(1, "awake 240 MHz", "audio on / BLE off");
  if (!setCpuFrequencyMhz(80)) finishEarly(4);
  idleStep(2, "awake 80 MHz", "audio on / BLE off");
  captureStep(3, "always-on quiet", "stay silent");
  captureStep(4, "always-on speech", "speak continuously");
  board.POWEER_Audio_OFF();
  idleStep(5, "audio rail off", "80 MHz / BLE off");

  // BLE goes last: compare it with the preceding audio-off baseline, then let
  // deep sleep shut down the controller. Repeated NimBLE deinit/reinit/deinit
  // panicked in the real 60s sweep's second teardown (host timer event, PC=0).
  phonelink::enterPairingMode();
  if (!phonelink::isAdvertising()) finishEarly(5);
  idleStep(6, "BLE advertising", "audio off / no phone");
  if (phonelink::getState().connected) finishEarly(5);

  screen(7, "deep sleep", "auto wake at end");
  SD_MMC.end();
  // Hold switched rails off and the battery latch on through real deep sleep.
  // This diagnostic deliberately bypasses the normal USB/phone/stay-awake gate.
  board.VBAT_POWER_ON();
  ESP_ERROR_CHECK(gpio_hold_en(EPD_PWR_PIN));
  ESP_ERROR_CHECK(gpio_hold_en(Audio_PWR_PIN));
  ESP_ERROR_CHECK(gpio_hold_en(VBAT_PWR_PIN));
  gpio_deep_sleep_hold_en();
  ESP_ERROR_CHECK(esp_sleep_disable_wakeup_source(ESP_SLEEP_WAKEUP_ALL));
  ESP_ERROR_CHECK(esp_sleep_enable_timer_wakeup((uint64_t)stepSeconds * 1000000ULL));
  ESP_ERROR_CHECK(esp_sleep_enable_ext1_wakeup((1ULL << BTN_REC) | (1ULL << BTN_PWR),
                                             ESP_EXT1_WAKEUP_ANY_LOW));
  esp_deep_sleep_start();
}
