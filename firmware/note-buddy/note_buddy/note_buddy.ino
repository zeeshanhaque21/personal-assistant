#include "Arduino.h"
#include "SD_MMC.h"
#include "WiFi.h"
#include "HTTPClient.h"
#include "WiFiClientSecure.h"
#include <WebServer.h>
#include <vector>
#include <stdlib.h>   // abort() for the COREDUMP_SELF_TEST panic trigger
#include "driver/i2c_master.h"
#include "esp_heap_caps.h"

extern "C" {
#include "config.h"
#include "src/i2c_bsp/i2c_bsp.h"
#include "src/audio/audio_bsp.h"
}

#include "src/power/board_power_bsp.h"
#include "src/display/epaper_driver_bsp.h"
#include "logo_bitmap.h"
#include "secrets.h"
#include "sounds.h"

#include <Adafruit_GFX.h>
#include <pgmspace.h>
#include <Fonts/FreeSans9pt7b.h>
#include <Fonts/FreeSansBold9pt7b.h>
#include <Fonts/FreeSans12pt7b.h>
#include <Fonts/FreeSansBold12pt7b.h>
#include <Fonts/FreeSansBold18pt7b.h>
#include <math.h>
#include <time.h>
#include <sys/time.h>

#include "types.h"
#include "globals.h"
#include "src/app/draw.h"
#include "src/app/battery.h"
#include "src/app/rtc.h"
#include "src/app/notes.h"
#include "src/app/ui.h"
#include "src/app/buttons.h"
#include "src/app/network.h"
#include "src/app/sleep.h"
#include "src/app/record.h"
#include "src/app/device_mode.h"
#include "src/app/config_store.h"
#include "src/app/obsidian.h"
#include "src/app/usb_msc.h"
#include "src/app/touch.h"
#include "src/app/pet.h"
#include "src/app/phone_link.h"
#include "src/app/power_sweep.h"

// All pin, timing, path and threshold constants live in config.h.

// ─── Content arrays ───────────────────────────────────────────────────────────────────────────────────
const char* DEFAULT_TAGS[]    = { "Note", "Work", "Idea", "Buy", "Private" };
const char* MENU_ITEMS[]      = { "Notes", "Tags", "Sync", "Settings", "USB Drive", "Tamagotchi" };
// Rows: Sounds | Transfer | Device | Idle Rec | Min Rec | Reset
const char* SETTINGS_ITEMS[]  = { "Sounds", "Transfer", "Device", "Phone", "idle rec", "min rec", "Stay awake", "Reset" };

// ─── Global variable definitions ──────────────────────────────────────────────────────────────────────
board_power_bsp_t      board(EPD_PWR_PIN, Audio_PWR_PIN, VBAT_PWR_PIN);
epaper_driver_display* display = nullptr;

std::vector<NoteEntry> noteIndex;

AppState state          = STATE_IDLE;
int      listCursor     = 0;
int      tagCursor      = 2;
int      menuCursor     = 0;
int      settingsCursor = 0;
int      phoneMenuCursor = 0;
int      eraseAllCursor = 0;
int      resetMenuCursor = 0;
int      activeFilter   = -1;
int      lastRecNum     = -1;

uint32_t lastActivityMs      = 0;
bool     wokeFromUltraSleep  = false;
bool     wakeToMenuRequested = false;
bool     wakeToRecRequested  = false;

uint32_t tickerLastMs = 0;
int      tickerOffset = 0;
int      tickerCursor = -1;

WebServer transferServer(80);
bool      transferServerActive = false;
String    transferUrl          = "";
DNSServer dnsServer;
bool      captivePortalActive  = false;

bool timeReady    = false;
bool audioPlaying = false;
bool stopPlayback = false;

int detailScrollPage = 0;
int detailTotalLines = 0;

uint32_t lastBatCheckMs    = 0;
bool     batLowWarned      = false;
bool     batWarnActive     = false;
uint32_t batWarnShowUntilMs = 0;

char tags[20][32];
int  tagCount = 0;

// ─── Power latch ──────────────────────────────────────────────────────────────────────────────────
void keepBatteryPowerOn() {
  pinMode(PWR_HOLD_PIN, OUTPUT);
  digitalWrite(PWR_HOLD_PIN, HIGH);
}

// ─── Flow functions ────────────────────────────────────────────────────────────────────────────────────
void startRecordFlow() {
  if (alwaysOnRunning()) {
    state = STATE_ALWAYS_ON_CONFIRM;
    showAlwaysOnConfirm(true);
    return;
  }
  state = STATE_RECORDING;
  showRecording();

  noteBuddySoundSetEnabled(false);
  g_stopRecording = false;
  bool recOk = record();
  noteBuddySoundSetEnabled(true);

  if (!recOk) {
    // Name the cause. "REC FAIL" told someone whose card was full nothing
    // they could act on.
    if (g_lastRecTooShort) {
      showError("TOO SHORT");
    } else if (g_lastRecError == REC_ERR_CARD_FULL || g_lastRecError == REC_ERR_NO_ROOM) {
      showError("SD FULL");
    } else if (g_lastRecError == REC_ERR_CARD_IO) {
      showError("SD ERROR");
    } else {
      showError("REC FAIL");
    }
    delay(1600);
    state = STATE_IDLE;
    showIdle();
    return;
  }

  soundSaved();

  state = STATE_SAVED;
  showSaved(lastRecNum);
  // Let the phone know a fresh note is waiting: advertise for 5 minutes and
  // notify Status.  Non-blocking.
  phonelink::notifyNoteSaved();
  // No tag screen.  record() already indexed the note, so leaving this screen
  // can no longer orphan it — which is exactly what a long press used to do.
  delay(900);
  return;
}

bool setDeviceMode(DeviceMode mode) {
  if (state == STATE_RECORDING || transferServerActive || state == STATE_USB_MSC ||
      state == STATE_TAMAGOTCHI || state == STATE_RESET_MENU ||
      state == STATE_RESET_CONFIRM || state == STATE_RESET_WIFI_CONFIRM ||
      state == STATE_DELETE_ALL_CONFIRM) return false;
  const bool on = mode == DeviceMode::AlwaysOn;
  const bool previous = cfg::alwaysOnMode();
  const bool wasRunning = alwaysOnRunning();
  static bool previousSounds = true;
  if (on && !wasRunning) previousSounds = noteBuddySoundIsEnabled();
  if (on && !alwaysOnBegin()) return false;
  if (!on && alwaysOnRunning() && !alwaysOnFinish()) return false;
  if (!cfg::setAlwaysOnMode(on)) {
    if (previous) alwaysOnBegin();
    else alwaysOnFinish();
    return false;
  }
  if (on) noteBuddySoundSetEnabled(false);
  else if (previous || wasRunning) noteBuddySoundSetEnabled(previousSounds);
  if (!on && g_aoStats.notes) phonelink::notifyNoteSaved();
  state = STATE_IDLE;
  resetActivity();
  showIdle();
  return true;
}

// Start the engine and immediately return control to UI/BLE/HTTP servicing.
void serviceTransferControls() {
  if (!alwaysOnRunning()) return;
  const ButtonEvent rec = pollButton(BTN_REC, false);
  const ButtonEvent pwr = pollButton(BTN_PWR, true);
  if (state == STATE_ALWAYS_ON_CONFIRM) {
    if (rec == EV_SINGLE) {
      if (!setDeviceMode(DeviceMode::Standby)) showError("MODE ERROR");
    } else if (pwr == EV_SINGLE) {
      state = STATE_IDLE;
      showIdle();
    }
  } else if (rec == EV_SINGLE || rec == EV_LONG) {
    state = STATE_ALWAYS_ON_CONFIRM;
    showAlwaysOnConfirm(true);
  }
}

void startAlwaysOnFlow() {
  if (!setDeviceMode(DeviceMode::AlwaysOn)) showError("CAPTURE ERROR");
}

void startSyncFlow() {
  if (alwaysOnRunning()) { phonelink::requestSync(); showAlwaysOnStatus(); return; }
  if (!cfg::hasWifi()) {
    showError("NO WIFI CFG");
    delay(1800);
    showIdle();
    return;
  }

  const int MAX_TRIES = 20;
  showWifiConnecting(0, MAX_TRIES);

  WiFi.mode(WIFI_STA);
  WiFi.persistent(false);
  WiFi.setAutoReconnect(true);
  String ssid = cfg::wifiSsid(), pass = cfg::wifiPass();
  WiFi.begin(ssid.c_str(), pass.c_str());
  int tries = 0;
  while (WiFi.status() != WL_CONNECTED && tries < MAX_TRIES) {
    delay(500); tries++;
    showWifiConnecting(tries, MAX_TRIES);
  }

  if (WiFi.status() == WL_CONNECTED) {
    syncTimeFromNTP(6000);
    transcribeAll();
    loadIndex();
    obsidianSyncAll();
    WiFi.disconnect(true);
    showDone();
    soundSuccess();
    delay(1600);
  } else {
    showError("NO WIFI");
    delay(1800);
  }

  if (wakeToMenuRequested) {
    menuCursor = 0;
    state = STATE_MENU;
    showMenu(menuCursor);
  } else {
    showIdle();
  }
}

void startTransferMode() {
  if (alwaysOnRunning()) { showError("USE PHONE SYNC"); return; }
  state = STATE_TRANSFER;
  showTransferConnecting();

  if (!cfg::hasWifi()) {
    WiFi.persistent(false);
    WiFi.mode(WIFI_AP);
    bool apOk = WiFi.softAP(SETUP_SSID);
    delay(200);
    IPAddress apIP = WiFi.softAPIP();
    Serial.printf("[Transfer] SoftAP '%s' start=%d ip=%s\n",
                  SETUP_SSID, apOk, apIP.toString().c_str());

    dnsServer.setErrorReplyCode(DNSReplyCode::NoError);
    dnsServer.start(53, "*", apIP);
    captivePortalActive = true;

    setupTransferServer();
    transferServer.begin();
    transferServerActive = true;
    transferUrl = apIP.toString();
    Serial.println("[Transfer] HTTP server started on :80");
    showTransferMode(transferUrl.c_str());
    return;
  }

  WiFi.mode(WIFI_STA);
  WiFi.persistent(false);
  WiFi.setAutoReconnect(true);
  String ssid = cfg::wifiSsid(), pass = cfg::wifiPass();
  WiFi.begin(ssid.c_str(), pass.c_str());

  const int MAX_TRIES = 24;
  int tries = 0;
  while (WiFi.status() != WL_CONNECTED && tries < MAX_TRIES) {
    delay(500); tries++;
  }

  if (WiFi.status() != WL_CONNECTED) {
    showError("NO WIFI");
    delay(1600);
    state = STATE_SETTINGS;
    showSettings(settingsCursor);
    return;
  }

  syncTimeFromNTP(8000);
  setupTransferServer();
  transferServer.begin();
  transferServerActive = true;

  IPAddress ip = WiFi.localIP();
  transferUrl = ip.toString();
  showTransferMode(transferUrl.c_str());
}

// ─── OTA rollback ────────────────────────────────────────────────────────────────────────────────
// The OTA'd image must prove itself before the bootloader stops treating it as
// pending.  Returning true keeps Arduino from auto-validating on boot; the
// image calls esp_ota_mark_app_valid_cancel_rollback() itself (see
// phonelink::loopSelfTest) only after display, SD and BLE are up and the loop
// has run 30 s.  A crash or reset before that reverts to the previous slot.
//
// MUST be extern "C": the weak default in cores/esp32/esp32-hal-misc.c is a C
// symbol, so a C++-linkage definition here would not override it (the default
// returns false, which makes Arduino mark the app valid on first boot).
extern "C" bool verifyRollbackLater() { return true; }

// ─── Setup ──────────────────────────────────────────────────────────────────────────────────────
void setup() {

  keepBatteryPowerOn();

  const bool sweepReturned = powerSweepBoot();

  Serial.begin(115200);
  delay(300);

  cfg::begin();
  sleepBoot(sweepReturned);

  pinMode(BTN_REC, INPUT_PULLUP);
  pinMode(BTN_PWR, INPUT_PULLUP);

  board.VBAT_POWER_ON();
  board.POWEER_EPD_ON();
  board.POWEER_Audio_ON();
  delay(200);

  custom_lcd_spi_t dispCfg = {};
  dispCfg.cs       = EPD_CS_PIN;
  dispCfg.dc       = EPD_DC_PIN;
  dispCfg.rst      = EPD_RST_PIN;
  dispCfg.busy     = EPD_BUSY_PIN;
  dispCfg.mosi     = EPD_MOSI_PIN;
  dispCfg.scl      = EPD_SCK_PIN;
  dispCfg.spi_host = EPD_SPI_NUM;
  dispCfg.buffer_len = (200*200)/8;

  display = new epaper_driver_display(200, 200, dispCfg);
  display->EPD_Init();
  display->EPD_Clear();
  display->EPD_DisplayPartBaseImage();
  display->EPD_Init_Partial();

  usb_msc_check_boot_flag();

  Serial.println("\n=== Note Buddy " FIRMWARE_VERSION " ===");

  wokeFromUltraSleep  = (esp_sleep_get_wakeup_cause() == ESP_SLEEP_WAKEUP_EXT1);
  delay(50);

  const uint64_t wakeButtons = esp_sleep_get_ext1_wakeup_status();
  wakeToMenuRequested = (!sweepReturned && wokeFromUltraSleep && (wakeButtons & (1ULL << BTN_PWR)));
  wakeToRecRequested  = (!sweepReturned && wokeFromUltraSleep && (wakeButtons & (1ULL << BTN_REC)));

  resetActivity();

  i2c_master_Init();
  delay(50);

  // The PCF85063 keeps time on the LiPo; load it so note timestamps are right
  // from the first recording. If it was never set, phonelink::begin() fetches NTP.
#ifdef TEST_CLEAR_RTC
  // Test build only: set the oscillator-stop flag so the chip reads as never set.
  { uint8_t sec = 0x80; rtcWriteRegs(PCF85063_REG_SECONDS, &sec, 1); }
#endif
  if (!rtcSyncSystemFromChip()) Serial.println("[time] RTC not set");

  // Init touch after I2C bus is up
  touchInit();

  audio_bsp_init();
  audio_play_init();

  SD_MMC.setPins(SD_CLK, SD_CMD, SD_D0);
  if (!SD_MMC.begin("/sdcard", true)) {
    showError("SD ERR");
    while (true) delay(1000);
  }
  if (!SD_MMC.exists(NOTES_DIR)) SD_MMC.mkdir(NOTES_DIR);
  loadTags();
  loadIndex();
  Serial.printf("[SD] %d notes\n", (int)noteIndex.size());
  int repaired = repairWavHeaders();
  if (repaired) Serial.printf("[SD] repaired %d wav header(s)\n", repaired);

  phonelink::begin();

  if (powerSweepShowResult()) {
    state = STATE_SAVED; // any button returns to idle without starting a take
  } else if (cfg::alwaysOnMode()) {
    startAlwaysOnFlow();
  } else if (syncOfferOnWake()) {
    wakeToMenuRequested = wakeToRecRequested = false;
    state = STATE_SYNC_CONFIRM;
    showNotesWaiting(phonelink::getState().pending, 0, false);
    ignoreHeldButtons();
  } else if (wakeToMenuRequested) {
    menuCursor = 0;
    state = STATE_MENU;
    showMenu(menuCursor);
  } else if (wakeToRecRequested) {
    startRecordFlow();
  } else {
    showIdle();
  }

#if defined(PHONE_LINK_INSECURE_TEST) && defined(OTA_TEST_BAD_IMAGE)
  // Test build only: emulate a bad OTA image.  Display, SD and BLE are up, but
  // abort before the 30 s self-test can pass, so the pending-verify bootloader
  // must roll back to the previous slot.
  Serial.println("[ota-test] bad image: aborting in 5 s to force rollback");
  delay(5000);
  Serial.println("[ota-test] aborting now");
  abort();
#endif
}

// ─── Serial provisioning ────────────────────────────────────────────────────────────────────────────────
#ifdef PHONE_LINK_INSECURE_TEST
static void synthTestNote();   // defined below; test builds only
#endif
void handleSerialConfig() {
  static String line;
  static String pendingSsid;
  while (Serial.available()) {
    char c = Serial.read();
    if (c != '\n' && c != '\r') {
      line += c;
      if (line.length() > 256) line = "";
      continue;
    }
    line.trim();
    if (line.length() == 0) { line = ""; continue; }

    if (line.startsWith("SSID=")) {
      pendingSsid = line.substring(5);
      Serial.printf("[cfg] ssid buffered ('%s'); now send PASS=<password>\n", pendingSsid.c_str());
    } else if (line.startsWith("PASS=")) {
      if (pendingSsid.length() > 0) {
        cfg::setWifi(pendingSsid, line.substring(5));
        Serial.printf("[cfg] wifi saved for ssid '%s'\n", pendingSsid.c_str());
        pendingSsid = "";
      } else {
        Serial.println("[cfg] send SSID=<network> first");
      }
    } else if (line.startsWith("KEY=")) {
      cfg::setOpenAiKey(line.substring(4));
      Serial.println("[cfg] openai key saved");
    } else if (line.startsWith("GHTOKEN=")) {
      cfg::setGithubToken(line.substring(8));
      Serial.println("[cfg] github token saved");
    } else if (line.startsWith("GHREPO=")) {
      bool ok = cfg::setGithubRepo(line.substring(7));
      Serial.printf("[cfg] github repo %s\n", ok ? "saved" : "rejected (need owner/name)");
    } else if (line.startsWith("GHBRANCH=")) {
      cfg::setGithubBranch(line.substring(9));
      Serial.println("[cfg] github branch saved");
    } else if (line.startsWith("GHDIR=")) {
      cfg::setGithubDir(line.substring(6));
      Serial.println("[cfg] github dir saved");
    } else if (line == "GHON")  { cfg::setGithubEnabled(true);  Serial.println("[cfg] github sync ON");
    } else if (line == "GHOFF") { cfg::setGithubEnabled(false); Serial.println("[cfg] github sync OFF");
    } else if (line == "SHOW") {
      Serial.printf("[cfg] wifi=%s  openai_key=%s\n",
        cfg::hasWifi() ? cfg::wifiSsid().c_str() : "(none)",
        cfg::hasOpenAiKey() ? "set" : "(none)");
      Serial.printf("[cfg] github=%s branch=%s dir=%s token=%s enabled=%d ai=%d ready=%d\n",
        cfg::githubRepo().length() ? cfg::githubRepo().c_str() : "(none)",
        cfg::githubBranch().c_str(), cfg::githubDir().c_str(),
        cfg::githubToken().length() ? "set" : "(none)",
        cfg::githubEnabled(), cfg::githubAiEnrich(), cfg::hasGithub());
      // Device-side state, so "is it charging" and "will it stay reachable"
      // can be answered over serial without guessing from the hardware.
      BatteryStatus bs = readBatteryStatus();
      Serial.printf("[cfg] battery=%d%% charging=%d plug=%d stayawake=%d idlerec=%d minrec=%u\n",
        bs.percent, (int)bs.charging, (int)Serial.isPlugged(),
        (int)cfg::stayAwake(), (int)cfg::idleTouchRecord(),
        (unsigned)cfg::minRecSecs());
    } else if (line == "RESET") {
      cfg::factoryReset();
      Serial.println("[cfg] factory reset done");
    } else if (line == "POWERRESULT") {
      powerSweepPrintResult();
    } else if (line == "POWERSWEEP") {
      line = "";
      runPowerSweep();
      return;
    } else if (line.startsWith("POWERSWEEP=")) {
      const String seconds = line.substring(11);
      bool valid = seconds.length() > 0 && seconds.length() <= 3;
      for (unsigned i = 0; i < seconds.length(); ++i)
        if (seconds[i] < '0' || seconds[i] > '9') valid = false;
      line = "";
      if (valid) runPowerSweep(seconds.toInt());
      else Serial.println("[power] use POWERSWEEP=10..300");
      return;
    } else if (line == "OFF") {
      // Power-measurement helper: drop the VBAT latch exactly like a long
      // PWR press. Only useful on USB (VSYS keeps the MCU alive to print
      // this and take the latch low); on battery alone this cuts power
      // immediately and the ack below never goes out.
      Serial.println("[cfg] powering off (latch drop)");
      Serial.flush();
      delay(100);
      board.VBAT_POWER_OFF();
    } else if (line.startsWith("CPU=")) {
      // Power-measurement helper: switch CPU/APB clock at runtime so the
      // always-on floor can be compared at 240 vs 80 MHz without a reflash.
      // setCpuFrequencyMhz() only accepts the SoC's valid steps; an invalid
      // value is a silent no-op in the core, so report back what actually
      // took rather than assuming the request worked.
      uint32_t mhz = (uint32_t)line.substring(4).toInt();
      bool ok = setCpuFrequencyMhz(mhz);
      Serial.printf("[cfg] setCpuFrequencyMhz(%u) -> %s, now %u MHz\n",
        (unsigned)mhz, ok ? "ok" : "rejected", (unsigned)getCpuFrequencyMhz());
    } else if (line == "EPDOFF") {
      // Power-measurement helper: gate the e-paper rail exactly as sleep
      // does. The panel holds its last image with no power, so this is
      // visually silent - only the meter should move.
      board.POWEER_EPD_OFF();
      Serial.println("[cfg] EPD rail off");
    } else if (line == "EPDON") {
      board.POWEER_EPD_ON();
      Serial.println("[cfg] EPD rail on");
    } else if (line.startsWith("STAYAWAKE=")) {
      // Power-measurement helper: flip the same NVS flag the Settings menu
      // toggles, so the deep-sleep-vs-awake sweep doesn't need a button trip.
      bool on = line.substring(10).toInt() != 0;
      cfg::setStayAwake(on);
      Serial.printf("[cfg] stayAwake=%d\n", (int)cfg::stayAwake());
#ifdef PHONE_LINK_INSECURE_TEST
    } else if (line == "testnote") {
      synthTestNote();
    } else if (line == "PAIR") {
      uint32_t pk = phonelink::enterPairingMode();
      Serial.printf("[phone] pairing mode passkey=%06u\n", (unsigned)pk);
#endif
#ifdef COREDUMP_SELF_TEST
    } else if (line == "CRASHTEST") {
      // Test builds only: prove the coredump partition actually receives a dump.
      // Guarded by COREDUMP_SELF_TEST so this never exists in shipped firmware.
      Serial.println("[cfg] CRASHTEST: panicking on purpose");
      delay(200);
      abort();
#endif
    } else {
#ifdef PHONE_LINK_INSECURE_TEST
      Serial.println("[cfg] cmds: SSID= PASS= KEY= GHREPO= GHBRANCH= GHDIR= GHTOKEN= GHON GHOFF SHOW RESET OFF CPU= EPDOFF EPDON STAYAWAKE= testnote PAIR");
#else
      Serial.println("[cfg] cmds: SSID= PASS= KEY= GHREPO= GHBRANCH= GHDIR= GHTOKEN= GHON GHOFF SHOW RESET OFF CPU= EPDOFF EPDON STAYAWAKE=");
#endif
    }
    line = "";
  }
}

// ─── Test-note synthesis (PHONE_LINK_INSECURE_TEST only) ──────────────────────────────────────
// Creates a 10 s 440 Hz mono s16 16 kHz WAV as a normal note through the real
// save path (same filename, meta and index writes the recorder uses), so the
// phone-link list/download/ack/delete flow can be tested with no button press.
#ifdef PHONE_LINK_INSECURE_TEST
static void synthTestNote() {
  // Claimed, like every other note: deriving it from the index meant a test
  // note could take the number of a note that was written but never indexed,
  // and the two would clobber each other.
  uint32_t seed = 1;
  for (int i = 0; i < (int)noteIndex.size(); i++) {
    if ((uint32_t)noteIndex[i].num >= seed) seed = (uint32_t)noteIndex[i].num + 1;
  }
  int num = cfg::claimNoteNumber(seed);
  char path[64];
  snprintf(path, sizeof(path), "%s/note_%03d.wav", NOTES_DIR, num);

  File f = SD_MMC.open(path, FILE_WRITE);
  if (!f) { Serial.println("[testnote] open failed"); return; }

  const uint32_t sr        = SAMPLE_RATE;
  const uint32_t seconds   = 10;
  const uint32_t samples   = sr * seconds;
  const uint32_t dataBytes = samples * 2;

  uint8_t hdr[44];
  uint32_t byteRate = sr * 1 * 2;
  uint32_t chunkSize = 36 + dataBytes;
  memcpy(hdr, "RIFF", 4);  memcpy(hdr + 4, &chunkSize, 4);
  memcpy(hdr + 8, "WAVEfmt ", 8);
  uint32_t sub1 = 16; uint16_t pcm = 1, ch = 1, bps = 16;
  memcpy(hdr + 16, &sub1, 4);
  memcpy(hdr + 20, &pcm, 2); memcpy(hdr + 22, &ch, 2);
  memcpy(hdr + 24, &sr, 4);  memcpy(hdr + 28, &byteRate, 4);
  uint16_t blockAlign = 2; memcpy(hdr + 32, &blockAlign, 2); memcpy(hdr + 34, &bps, 2);
  memcpy(hdr + 36, "data", 4); memcpy(hdr + 40, &dataBytes, 4);
  f.write(hdr, 44);

  int16_t buf[512];
  uint32_t written = 0;
  while (written < samples) {
    uint32_t n = (samples - written > 512) ? 512 : (samples - written);
    for (uint32_t i = 0; i < n; i++) {
      double t = (double)(written + i) / (double)sr;
      buf[i] = (int16_t)(sin(2.0 * M_PI * 440.0 * t) * 12000.0);
    }
    f.write((uint8_t*)buf, n * 2);
    written += n;
  }
  f.close();

  writeNoteMeta(num, DEFAULT_TAGS[0]);
  addToIndex(num, DEFAULT_TAGS[0], false);
  lastRecNum = num;
  phonelink::notifyNoteSaved();
  Serial.printf("[testnote] wrote %s (%u bytes, 10s 440Hz)\n",
                path, (unsigned)(44 + dataBytes));
}
#endif  // PHONE_LINK_INSECURE_TEST

// ─── Min-rec cycle helper ────────────────────────────────────────────────────────────────────────────
// Cycles: off(0) -> 1s -> 2s -> 3s -> 5s -> off
static void cycleMinRecSecs() {
  const uint8_t steps[] = { 0, 1, 2, 3, 5 };
  const int n = sizeof(steps) / sizeof(steps[0]);
  uint8_t cur = cfg::minRecSecs();
  int idx = 0;
  for (int i = 0; i < n; i++) { if (steps[i] == cur) { idx = i; break; } }
  cfg::setMinRecSecs(steps[(idx + 1) % n]);
}

// ─── Touch dispatch helper ──────────────────────────────────────────────────────────────────────────────
static bool handleTouch() {
  if (state == STATE_RECORDING || state == STATE_USB_MSC) return false;

  uint16_t tx, ty;
  if (!touchPoll(&tx, &ty)) return false;

  resetActivity();

  if (state == STATE_IDLE) {
    if (cfg::idleTouchRecord()) {
      startRecordFlow();
      return true;
    }
    return false;
  }

  if (state == STATE_MENU) {
    if (touchHitTest(tx, ty, 8,   30, 90, 50)) {
      soundSelect();
      activeFilter = -1; listCursor = 0;
      state = STATE_NOTE_LIST;
      showNoteList(listCursor);
      return true;
    }
    if (touchHitTest(tx, ty, 102, 30, 90, 50)) {
      soundSelect();
      tagCursor = 0;
      state = STATE_TAG_BROWSER;
      showTagBrowser(tagCursor);
      return true;
    }
    if (touchHitTest(tx, ty, 8,   86, 88, 48)) {
      soundSelect();
      startSyncFlow();
      return true;
    }
    if (touchHitTest(tx, ty, 104, 86, 88, 48)) {
      soundSelect();
      settingsCursor = 0;
      state = STATE_SETTINGS;
      showSettings(settingsCursor);
      return true;
    }
    if (touchHitTest(tx, ty, 8,   138, 88, 48)) {
      soundSelect();
      enterMscMode();
      return true;
    }
    if (touchHitTest(tx, ty, 104, 138, 88, 48)) {
      if (alwaysOnRunning()) { showError("USE STANDBY"); return true; }
      soundSelect();
      state = STATE_TAMAGOTCHI;
      petEnter();
      return true;
    }
    return false;
  }

  if (state == STATE_SETTINGS) {
    // Match the eight rows rendered by showSettings(), including stay-awake.
    for (int i = 0; i < SETTINGS_COUNT; i++) {
      if (touchHitTest(tx, ty, 16, 32 + i * 21, 168, 18)) {
        soundSelect();
        settingsCursor = i;
        if (i == 0) {
          noteBuddySoundSetEnabled(!noteBuddySoundIsEnabled());
          showSettings(settingsCursor);
        } else if (i == 1) {
          startTransferMode();
        } else if (i == 2) {
          state = STATE_DEVICE_INFO;
          showDeviceInfo();
        } else if (i == 3) {
          phoneMenuCursor = 0;
          state = STATE_PHONE_MENU;
          showPhoneMenu(phoneMenuCursor);
        } else if (i == 4) {
          cfg::setIdleTouchRecord(!cfg::idleTouchRecord());
          showSettings(settingsCursor);
        } else if (i == 5) {
          cycleMinRecSecs();
          showSettings(settingsCursor);
        } else if (i == 6) {
          cfg::setStayAwake(!cfg::stayAwake());
          showSettings(settingsCursor);
        } else {
          if (alwaysOnRunning()) { showError("USE STANDBY"); return true; }
          resetMenuCursor = 0;
          state = STATE_RESET_MENU;
          showResetMenu(resetMenuCursor);
        }
        return true;
      }
    }
    if (ty >= 192) {
      soundBack();
      state = STATE_MENU;
      showMenu(menuCursor);
      return true;
    }
    return false;
  }

  if (state == STATE_TAG_SELECT) {
    if (tagCount > 0) {
      const int x = 36, w = 128, h = 21, gap = 7, y0 = 40;
      for (int i = 0; i < tagCount; i++) {
        int y = y0 + i * (h + gap);
        if (touchHitTest(tx, ty, x, y, w, h)) {
          soundSelect();
          tagCursor = i;
          saveTag(lastRecNum, tags[constrain(tagCursor, 0, tagCount - 1)]);
          phonelink::notifyNoteSaved();
          enterUltraSleep();
          return true;
        }
      }
    }
    return false;
  }

  if (state == STATE_TAG_BROWSER) {
    if (touchHitTest(tx, ty, 28, 56, 144, 54)) {
      soundSelect();
      activeFilter = tagCursor; listCursor = 0;
      state = STATE_NOTE_LIST;
      showNoteList(listCursor);
      return true;
    }
    if (ty >= 180) {
      soundBack();
      state = STATE_MENU;
      showMenu(menuCursor);
      return true;
    }
    if (tagCount > 0) {
      soundNext();
      tagCursor = (tagCursor + 1) % tagCount;
      requestRedraw();
      return true;
    }
    return false;
  }

  if (state == STATE_NOTE_LIST) {
    int count = filteredCount();
    if (ty >= 180) {
      soundBack();
      state = STATE_MENU;
      showMenu(menuCursor);
      return true;
    }
    if (count > 0) {
      const int pageSize = 3;
      int pageStart = (listCursor / pageSize) * pageSize;
      const int y0 = 43, step = 47;
      for (int row = 0; row < pageSize; row++) {
        int vis = pageStart + row;
        if (vis >= count) break;
        if (touchHitTest(tx, ty, 16, y0 + row * step, 168, 39)) {
          soundSelect();
          listCursor = vis;
          detailScrollPage = 0;
          state = STATE_NOTE_DETAIL;
          showNoteDetail(listCursor);
          return true;
        }
      }
    }
    return false;
  }

  if (state == STATE_NOTE_DETAIL) {
    if (ty >= 180) {
      soundBack();
      detailScrollPage = 0;
      state = STATE_NOTE_LIST;
      showNoteList(listCursor);
      return true;
    }
    if (ty < 140) {
      int idx = noteAtFilteredIndex(listCursor);
      if (idx >= 0) {
        char wavPath[64];
        snprintf(wavPath, sizeof(wavPath), "%s/note_%03d.wav", NOTES_DIR, noteIndex[idx].num);
        showPlaybackOverlay();
        playWavFile(wavPath);
        showNoteDetail(listCursor);
      }
      return true;
    }
    {
      soundNext();
      const int linesPerPage = 7;
      int totalPages = (detailTotalLines + linesPerPage - 1) / linesPerPage;
      if (detailScrollPage + 1 < totalPages) {
        detailScrollPage++;
      } else {
        detailScrollPage = 0;
        int count = filteredCount();
        if (count > 0) listCursor = (listCursor + 1) % count;
      }
      requestRedraw();
      return true;
    }
  }

  if (state == STATE_DELETE_CONFIRM) {
    if (tx < 100) {
      int idx = noteAtFilteredIndex(listCursor);
      if (idx >= 0) { deleteNote(noteIndex[idx].num); soundDelete(); }
      detailScrollPage = 0;
      listCursor = constrain(listCursor, 0, max(filteredCount() - 1, 0));
      state = STATE_NOTE_LIST;
      showNoteList(listCursor);
    } else {
      soundBack();
      state = STATE_NOTE_DETAIL;
      showNoteDetail(listCursor);
    }
    return true;
  }

  // ── RESET MENU: 5 pills
  // Layout (from ui.cpp showResetMenu):
  //   pillW=82, pillH=34, gap=8
  //   col0x=10, col1x=100
  //   row0y=38, row1y=80
  //   factoryW=160, factoryX=20, factoryY=122
  if (state == STATE_RESET_MENU) {
    const int pillW = 82, pillH = 34, gap = 8;
    const int col0x = 10, col1x = 100;
    const int row0y = 38, row1y = 80;
    const int factoryW = 160, factoryX = 20;
    const int factoryY = 122;

    // Pill 0: Reset WiFi
    if (touchHitTest(tx, ty, col0x, row0y, pillW, pillH)) {
      soundSelect(); resetMenuCursor = 0;
      state = STATE_RESET_WIFI_CONFIRM; showResetWifiConfirm();
      return true;
    }
    // Pill 1: Clear Keys
    if (touchHitTest(tx, ty, col1x, row0y, pillW, pillH)) {
      soundSelect(); resetMenuCursor = 1;
      cfg::resetKeys(); soundDelete();
      showResetDone(); delay(1400); ESP.restart();
      return true;
    }
    // Pill 2: Erase Notes
    if (touchHitTest(tx, ty, col0x, row1y, pillW, pillH)) {
      soundSelect(); resetMenuCursor = 2;
      eraseAllCursor = 0;
      state = STATE_DELETE_ALL_CONFIRM; showDeleteAllConfirm((int)noteIndex.size(), eraseAllCursor);
      return true;
    }
    // Pill 3: Erase Notes + Vault
    if (touchHitTest(tx, ty, col1x, row1y, pillW, pillH)) {
      soundSelect(); resetMenuCursor = 3;
      eraseAllCursor = 1;
      state = STATE_DELETE_ALL_CONFIRM; showDeleteAllConfirm((int)noteIndex.size(), eraseAllCursor);
      return true;
    }
    // Pill 4: Factory Reset
    if (touchHitTest(tx, ty, factoryX, factoryY, factoryW, pillH)) {
      soundSelect(); resetMenuCursor = 4;
      state = STATE_RESET_CONFIRM; showResetConfirm();
      return true;
    }
    if (ty >= 180) {
      soundBack();
      state = STATE_SETTINGS; showSettings(settingsCursor);
      return true;
    }
    return false;
  }

  // ── RESET WIFI CONFIRM: left half = confirm, right half = cancel
  if (state == STATE_RESET_WIFI_CONFIRM) {
    if (tx < 100) {
      cfg::resetWifi(); soundDelete();
      showResetDone(); delay(1400); ESP.restart();
    } else {
      soundBack();
      state = STATE_RESET_MENU;
      showResetMenu(resetMenuCursor);
    }
    return true;
  }

  if (state == STATE_RESET_CONFIRM) {
    if (tx < 100) {
      cfg::factoryReset();
      soundDelete();
      showResetDone();
      delay(1400);
      ESP.restart();
    } else {
      soundBack();
      state = STATE_RESET_MENU;
      showResetMenu(resetMenuCursor);
    }
    return true;
  }

  if (state == STATE_DELETE_ALL_CONFIRM) {
    if (ty >= 180) {
      soundBack();
      state = STATE_RESET_MENU;
      showResetMenu(resetMenuCursor);
      return true;
    }
    if (touchHitTest(tx, ty, 20, 76, 160, 28)) {
      eraseAllCursor = 0;
      showDeleteAllConfirm((int)noteIndex.size(), eraseAllCursor);
      return true;
    }
    if (touchHitTest(tx, ty, 20, 110, 160, 28)) {
      eraseAllCursor = 1;
      showDeleteAllConfirm((int)noteIndex.size(), eraseAllCursor);
      return true;
    }
    if (touchHitTest(tx, ty, 20, 76 + eraseAllCursor * 34, 160, 28)) {
      bool alsoVault = (eraseAllCursor == 1);
      deleteAllNotes(alsoVault);
      activeFilter = -1; listCursor = 0;
      soundDelete();
      showDeleteAllDone(alsoVault);
      delay(1300);
      menuCursor = 0;
      state = STATE_MENU;
      showMenu(menuCursor);
      return true;
    }
    return false;
  }

  if (state == STATE_TRANSFER) {
    soundBack();
    stopTransferMode();
    state = STATE_SETTINGS;
    showSettings(settingsCursor);
    return true;
  }

  if (state == STATE_PHONE_MENU) {
    // Rows: 0 Pair (36-66), 1 Unpair (150-178), 2 Done (178-198)
    if (touchHitTest(tx, ty, 16, 36, 168, 30)) {
      soundSelect();
      phonelink::enterPairingMode();
      showPhoneMenu(phoneMenuCursor);
      return true;
    }
    if (touchHitTest(tx, ty, 16, 150, 168, 28)) {
      soundDelete();
      phonelink::unpair();
      showPhoneMenu(phoneMenuCursor);
      return true;
    }
    if (ty >= 178) {
      soundBack();
      state = STATE_SETTINGS;
      showSettings(settingsCursor);
      return true;
    }
    return false;
  }

  if (state == STATE_DEVICE_INFO) {
    soundBack();
    state = STATE_SETTINGS;
    showSettings(settingsCursor);
    return true;
  }

  if (state == STATE_TAMAGOTCHI) {
    if (ty < 22) {
      petTouchBack();
      return true;
    }
    if (ty >= PET_BAR_Y) {
      int zone = (int)(tx / 50);
      if (zone > 3) zone = 3;
      petTouchAction(zone);
      return true;
    }
    return false;
  }

  return false;
}

// ─── Main loop ────────────────────────────────────────────────────────────────────────────────────
void loop() {
  if (alwaysOnRunning()) delay(10); // yield between drain/control ticks, never pause the I2S producer
  // All SD writes and metadata updates stay on this owner. The I2S producer
  // continues through UI work; HTTP streaming also services this consumer.
  const uint32_t drainStarted = millis();
  while (alwaysOnPoll() && millis() - drainStarted < 8) {}
  static uint32_t completed = 0;
  if (g_aoStats.notes > completed) phonelink::notifyNoteSaved();
  completed = g_aoStats.notes;
  if (alwaysOnRunning() && g_lastRecError != REC_ERR_NONE) {
    alwaysOnFinish();
    state = STATE_IDLE;
    showError("CAPTURE ERROR");
  }
  handleSerialConfig();
#ifdef COREDUMP_SELF_TEST
  // Test builds only: panic on a timer so the coredump path can be proved
  // without depending on a serial command landing at exactly the right moment
  // (opening the CDC port resets the chip, so that is a race).  Test-only.
  {
    static uint32_t crashAtMs = 0;
    if (crashAtMs == 0) crashAtMs = millis() + COREDUMP_SELF_TEST_MS;
    if ((int32_t)(millis() - crashAtMs) >= 0) {
      Serial.println("[crashtest] abort() on purpose");
      delay(300);
      abort();
    }
  }
#endif
  serviceDisplay();
  if (alwaysOnRunning()) idleDisplaySleep();
  phonelink::loop();
  phonelink::loopSelfTest();   // OTA rollback: mark valid after the boot self-test

  // STATE_TAMAGOTCHI is dispatched first so petLoop() gets its own
  // pollButton() calls before the shared ones below consume the events.
  if (state == STATE_TAMAGOTCHI) {
    if (!handleTouch()) petLoop();
    return;
  }

  if (handleTouch()) return;

  if (transferServerActive) {
    transferServer.handleClient();
    if (captivePortalActive) dnsServer.processNextRequest();
  }

  // ── Auto-sleep check ──────────────────────────────────────────────────────────────────────
  checkAutoSleep();

  ButtonEvent recEv = pollButton(BTN_REC, false);
  ButtonEvent pwrEv = pollButton(BTN_PWR, true);

  if (state == STATE_SYNC_CONFIRM) {
    if (recEv == EV_SINGLE || pwrEv == EV_SINGLE) {
      if (recEv == EV_SINGLE) phonelink::requestSync();
      state = STATE_IDLE;
      resetActivity();
      showIdle();
    }
    return;
  }

  if (state == STATE_IDLE) {
    if (recEv == EV_SINGLE) startRecordFlow();
    // Long-press opens always-on. A long press rather than a menu tile because
    // the 2x3 grid has no room for a seventh, and because starting always-on
    // is a commitment worth not making by accident.
    if (recEv == EV_LONG) {
      state = alwaysOnRunning() ? STATE_ALWAYS_ON_CONFIRM : STATE_ALWAYS_ON_START;
      showAlwaysOnConfirm(alwaysOnRunning());
    }
    if (pwrEv == EV_SINGLE) {
      menuCursor = 0;
      state = STATE_MENU;
      showMenu(menuCursor);
    }
    checkBatteryWarning();
    return;
  }
  if (state == STATE_ALWAYS_ON_START) {
    if (recEv == EV_SINGLE) startAlwaysOnFlow();
    if (pwrEv == EV_SINGLE) { state = STATE_IDLE; showIdle(); }
    return;
  }

  if (state == STATE_RECORDING) {
    if (recEv == EV_SINGLE || recEv == EV_LONG) g_stopRecording = true;
    return;
  }

  // Asking does not stop capture. Only a confirmed standby transition drains
  // the producer and closes/indexes the final note.
  if (state == STATE_ALWAYS_ON_CONFIRM) {
    if (recEv == EV_SINGLE || pwrEv == EV_SINGLE) {
      if (recEv == EV_SINGLE) {
        if (!setDeviceMode(DeviceMode::Standby)) showError("MODE ERROR");
        Serial.printf("[AO] ended after %us, %u notes\n",
                      (unsigned)g_aoStats.seconds, (unsigned)g_aoStats.notes);
      } else {
        state = STATE_IDLE;
        showIdle();
      }
    }
    return;
  }

  if (state == STATE_SAVED) {
    // The note is already indexed and on the card, so any button simply leaves.
    // Nothing here can lose a recording, which is the point — this screen used
    // to be the only place a note was added to the index, so leaving it the
    // "wrong" way orphaned a finished take.
    if (recEv == EV_SINGLE || pwrEv == EV_SINGLE ||
        recEv == EV_LONG  || pwrEv == EV_LONG) {
      state = STATE_IDLE;
      showIdle();
    }
    return;
  }

  if (state == STATE_TAG_SELECT) {
    // Reachable only from the note list / detail views, where changing a tag on
    // an existing note is still a deliberate act.
    if (pwrEv == EV_SINGLE) {
      tagCursor = (tagCursor + 1) % max(tagCount, 1);
      showTagSelect(tagCursor);
    }
    if (recEv == EV_SINGLE) {
      saveTag(lastRecNum, tags[constrain(tagCursor, 0, tagCount - 1)]);
      phonelink::notifyNoteSaved();
      enterUltraSleep();
    }
    if (recEv == EV_LONG) enterUltraSleep();
    return;
  }

  if (state == STATE_MENU) {
    if (pwrEv == EV_SINGLE) {
      menuCursor = (menuCursor + 1) % MENU_COUNT;
      showMenu(menuCursor);
    }
    if (recEv == EV_LONG) enterUltraSleep();
    if (recEv == EV_SINGLE) {
      switch (menuCursor) {
        case 0: activeFilter = -1; listCursor = 0; state = STATE_NOTE_LIST; showNoteList(listCursor); break;
        case 1: tagCursor = 0; state = STATE_TAG_BROWSER; showTagBrowser(tagCursor); break;
        case 2: startSyncFlow(); break;
        case 3: settingsCursor = 0; state = STATE_SETTINGS; showSettings(settingsCursor); break;
        case 4: enterMscMode(); break;
        case 5:
          if (alwaysOnRunning()) { showError("USE STANDBY"); break; }
          state = STATE_TAMAGOTCHI; petEnter(); break;
      }
    }
    return;
  }

  if (state == STATE_SETTINGS) {
    if (pwrEv == EV_SINGLE) {
      settingsCursor = (settingsCursor + 1) % SETTINGS_COUNT;
      showSettings(settingsCursor);
    }
    if (recEv == EV_LONG) {
      state = STATE_MENU; showMenu(menuCursor);
    }
    if (recEv == EV_SINGLE) {
      if (settingsCursor == 0) {
        noteBuddySoundSetEnabled(!noteBuddySoundIsEnabled());
        showSettings(settingsCursor);
      } else if (settingsCursor == 1) {
        startTransferMode();
      } else if (settingsCursor == 2) {
        state = STATE_DEVICE_INFO; showDeviceInfo();
      } else if (settingsCursor == 3) {
        phoneMenuCursor = 0; state = STATE_PHONE_MENU; showPhoneMenu(phoneMenuCursor);
      } else if (settingsCursor == 4) {
        cfg::setIdleTouchRecord(!cfg::idleTouchRecord());
        showSettings(settingsCursor);
      } else if (settingsCursor == 5) {
        cycleMinRecSecs();
        showSettings(settingsCursor);
      } else if (settingsCursor == 6) {
        cfg::setStayAwake(!cfg::stayAwake());
        Serial.printf("[cfg] stayAwake=%d\n", (int)cfg::stayAwake());
        showSettings(settingsCursor);
      } else {
        // row 7: reset
        if (alwaysOnRunning()) { showError("USE STANDBY"); return; }
        resetMenuCursor = 0;
        state = STATE_RESET_MENU;
        showResetMenu(resetMenuCursor);
      }
    }
    return;
  }

  if (state == STATE_PHONE_MENU) {
    if (pwrEv == EV_SINGLE) {
      phoneMenuCursor = (phoneMenuCursor + 1) % 3;
      showPhoneMenu(phoneMenuCursor);
    }
    if (recEv == EV_LONG || pwrEv == EV_LONG) {
      state = STATE_SETTINGS; showSettings(settingsCursor);
    }
    if (recEv == EV_SINGLE) {
      if (phoneMenuCursor == 0) {
        phonelink::enterPairingMode();
        showPhoneMenu(phoneMenuCursor);
      } else if (phoneMenuCursor == 1) {
        phonelink::unpair();
        showPhoneMenu(phoneMenuCursor);
      } else {
        state = STATE_SETTINGS; showSettings(settingsCursor);
      }
    }
    return;
  }

  if (state == STATE_TAG_BROWSER) {
    if (pwrEv == EV_SINGLE) {
      tagCursor = (tagCursor + 1) % max(tagCount, 1);
      showTagBrowser(tagCursor);
    }
    if (recEv == EV_LONG || pwrEv == EV_LONG) {
      state = STATE_MENU; showMenu(menuCursor);
    }
    if (recEv == EV_SINGLE) {
      activeFilter = tagCursor; listCursor = 0;
      state = STATE_NOTE_LIST; showNoteList(listCursor);
    }
    return;
  }

  if (state == STATE_NOTE_LIST) {
    if (pwrEv == EV_SINGLE) {
      int count = filteredCount();
      if (count > 0) listCursor = (listCursor + 1) % count;
      showNoteList(listCursor);
    }
    if (recEv == EV_LONG || pwrEv == EV_LONG) {
      state = STATE_MENU; showMenu(menuCursor);
    }
    if (recEv == EV_SINGLE) {
      detailScrollPage = 0;
      state = STATE_NOTE_DETAIL; showNoteDetail(listCursor);
    }
    return;
  }

  if (state == STATE_NOTE_DETAIL) {
    if (recEv == EV_SINGLE) {
      int idx = noteAtFilteredIndex(listCursor);
      if (idx >= 0) {
        char wavPath[64];
        snprintf(wavPath, sizeof(wavPath), "%s/note_%03d.wav", NOTES_DIR, noteIndex[idx].num);
        showPlaybackOverlay();
        playWavFile(wavPath);
        showNoteDetail(listCursor);
      }
    }
    if (pwrEv == EV_LONG) {
      state = STATE_DELETE_CONFIRM;
      int idx = noteAtFilteredIndex(listCursor);
      if (idx >= 0) showDeleteConfirm(noteIndex[idx].num);
    }
    if (pwrEv == EV_SINGLE) {
      const int linesPerPage = 7;
      int totalPages = (detailTotalLines + linesPerPage - 1) / linesPerPage;
      if (detailScrollPage + 1 < totalPages) {
        detailScrollPage++;
        showNoteDetail(listCursor);
      } else {
        detailScrollPage = 0;
        state = STATE_NOTE_LIST; showNoteList(listCursor);
      }
    }
    if (recEv == EV_LONG) {
      state = STATE_NOTE_LIST; showNoteList(listCursor);
    }
    return;
  }

  if (state == STATE_DELETE_CONFIRM) {
    if (recEv == EV_SINGLE) {
      int idx = noteAtFilteredIndex(listCursor);
      if (idx >= 0) { deleteNote(noteIndex[idx].num); soundDelete(); }
      detailScrollPage = 0;
      listCursor = constrain(listCursor, 0, max(filteredCount() - 1, 0));
      state = STATE_NOTE_LIST; showNoteList(listCursor);
    }
    if (pwrEv == EV_SINGLE) {
      state = STATE_NOTE_DETAIL; showNoteDetail(listCursor);
    }
    return;
  }

  // ── Reset menu: pwr=cycle cursor, pwr-long=back, rec=select, rec-long=back
  if (state == STATE_RESET_MENU) {
    if (pwrEv == EV_SINGLE) {
      resetMenuCursor = (resetMenuCursor + 1) % 5;
      showResetMenu(resetMenuCursor);
    }
    if (pwrEv == EV_LONG) {
      state = STATE_SETTINGS; showSettings(settingsCursor);
    }
    if (recEv == EV_SINGLE) {
      switch (resetMenuCursor) {
        case 0:  // Reset WiFi
          state = STATE_RESET_WIFI_CONFIRM;
          showResetWifiConfirm();
          break;
        case 1:  // Clear Keys
          cfg::resetKeys(); soundDelete();
          showResetDone(); delay(1400); ESP.restart();
          break;
        case 2:  // Erase Notes
          eraseAllCursor = 0;
          state = STATE_DELETE_ALL_CONFIRM;
          showDeleteAllConfirm((int)noteIndex.size(), eraseAllCursor);
          break;
        case 3:  // Erase Notes + Vault
          eraseAllCursor = 1;
          state = STATE_DELETE_ALL_CONFIRM;
          showDeleteAllConfirm((int)noteIndex.size(), eraseAllCursor);
          break;
        case 4:  // Factory Reset
          state = STATE_RESET_CONFIRM;
          showResetConfirm();
          break;
      }
    }
    if (recEv == EV_LONG) {
      state = STATE_SETTINGS; showSettings(settingsCursor);
    }
    return;
  }

  if (state == STATE_RESET_WIFI_CONFIRM) {
    if (recEv == EV_SINGLE) {
      cfg::resetWifi(); soundDelete();
      showResetDone(); delay(1400); ESP.restart();
    }
    if (pwrEv == EV_SINGLE) {
      state = STATE_RESET_MENU; showResetMenu(resetMenuCursor);
    }
    return;
  }

  if (state == STATE_RESET_CONFIRM) {
    if (recEv == EV_SINGLE) {
      cfg::factoryReset(); soundDelete();
      showResetDone(); delay(1400);
      ESP.restart();
    }
    if (pwrEv == EV_SINGLE) {
      state = STATE_RESET_MENU; showResetMenu(resetMenuCursor);
    }
    return;
  }

  if (state == STATE_DEVICE_INFO) {
    if (recEv == EV_SINGLE || pwrEv == EV_SINGLE) {
      state = STATE_SETTINGS; showSettings(settingsCursor);
    }
    return;
  }

  if (state == STATE_DELETE_ALL_CONFIRM) {
    if (pwrEv == EV_SINGLE) {
      eraseAllCursor = (eraseAllCursor + 1) % 2;
      showDeleteAllConfirm((int)noteIndex.size(), eraseAllCursor);
    }
    if (recEv == EV_LONG) {
      state = STATE_RESET_MENU; showResetMenu(resetMenuCursor);
    }
    if (recEv == EV_SINGLE) {
      bool alsoVault = (eraseAllCursor == 1);
      deleteAllNotes(alsoVault);
      activeFilter = -1; listCursor = 0;
      soundDelete();
      showDeleteAllDone(alsoVault); delay(1300);
      menuCursor = 0;
      state = STATE_MENU; showMenu(menuCursor);
    }
    return;
  }
}
