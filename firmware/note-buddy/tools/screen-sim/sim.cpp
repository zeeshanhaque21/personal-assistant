// Renders every on-device screen to out/<name>.pbm using the real draw.cpp / ui.cpp / battery.cpp.
// Fake data stands in for the SD card, battery ADC, RTC and phone link.
#include "Arduino.h"
#include "SD_MMC.h"
#include "globals.h"
#include "config.h"
#include "src/app/battery.h"
#include "src/app/config_store.h"
#include "src/app/draw.h"
#include "src/app/notes.h"
#include "src/app/phone_link.h"
#include "src/app/rtc.h"
#include "src/app/ui.h"
#include "src/app/record.h"

#include <functional>
#include <string>
#include <cassert>

static epaper_driver_display panel;
epaper_driver_display* display = &panel;
SimBoard board;

std::vector<NoteEntry> noteIndex;
AppState state = STATE_IDLE;
int listCursor = 0, tagCursor = 0, menuCursor = 0, settingsCursor = 0, eraseAllCursor = 0;
int activeFilter = -1, lastRecNum = 0;
uint32_t tickerLastMs = 0;
int tickerOffset = 0, tickerCursor = -1;
int detailScrollPage = 0, detailTotalLines = 0;
char tags[20][32];
int tagCount = 0;

static uint32_t simBatteryMv = 1950;  // divided rail: 3.9 V battery
// Virtual clock. Frozen at 0 originally; screens that throttle on millis()
// (the charge-status badge samples once a second) now advance it by hand so a
// fresh value is sampled at the top of each screen.
static uint32_t simClockMs = 0;
uint32_t millis() { return simClockMs; }
uint32_t analogReadMilliVolts(int) { return simBatteryMv; }
SerialStub Serial;

SDMMCFS SD_MMC;
File SDMMCFS::open(const char*) {
  return File("Call with Rahim about the Q3 budget. He wants the draft by Friday and asked whether we can move "
              "the vendor review to next week. Follow up with Sara on the venue deposit.");
}

static const char* kTicker[] = {
  "26 Sep 09:49  -  Hello, hello, hello Sophie",
  "26 Sep 09:12  -  Call with Rahim about the Q3 budget",
  "25 Sep 18:30  -  Groceries: eggs, rice, lentils",
};
String noteTickerText(int idx) { return kTicker[idx % 3]; }
void drawTickerText(int x, int y, int maxW, const String& rawText, bool, uint8_t color) {
  drawStrFit(x, y, maxW, rawText.c_str(), 1, color);
}
int filteredCount() { return (int)noteIndex.size(); }
int noteAtFilteredIndex(int visIdx) { return visIdx < (int)noteIndex.size() ? visIdx : -1; }

String rtcUtcIso() { return "2026-09-26T10:30:00Z"; }

namespace cfg {
bool idleTouchRecord() { return true; }
uint8_t minRecSecs() { return 2; }
bool stayAwake() { return true; }
}  // namespace cfg

AlwaysOnStats g_aoStats;
bool alwaysOnRunning() { return g_aoStats.running; }

namespace phonelink {
static LinkState simLink{true, false, false, "", "NoteBuddy-EEC8", 1, 0};
LinkState getState() { return simLink; }
String statusLine() { return "paired, asleep"; }
}  // namespace phonelink

static void savePbm(const std::string& name) {
  std::string path = "out/" + name + ".pbm";
  FILE* f = fopen(path.c_str(), "wb");
  fprintf(f, "P4\n200 200\n");
  const uint8_t* b = display->getBuffer();
  for (int i = 0; i < 200 * 200 / 8; i++) fputc(~b[i] & 0xff, f);  // PBM: 1 = black; panel buffer: 1 = white
  fclose(f);
}

int main(int argc, char** argv) {
  // Exercise real drawing lifecycle against the simulated rail before images.
  showAlwaysOnStatus();
  simClockMs += 5000;
  idleDisplaySleep();
  assert(!board.panelOn);
  showAlwaysOnStatus();
  assert(board.panelOn);
  const char* tagNames[] = {"Work", "Personal", "Ideas", "Private", "Shopping"};
  for (int i = 0; i < 5; i++) strcpy(tags[i], tagNames[i]);
  tagCount = 5;
  for (int i = 0; i < 5; i++) noteIndex.push_back({16 - i, "", i != 3});
  strcpy(noteIndex[0].tag, "Private");
  strcpy(noteIndex[1].tag, "Work");
  strcpy(noteIndex[2].tag, "Shopping");

  std::vector<std::pair<std::string, std::function<void()>>> screens = {
    {"01-idle", [] { showIdle(); }},
    // A pack on USB rests at ~4.20 V under CC/CV, which is the case the old
    // >4.30 V heuristic missed.  Plugging USB in, not the rail voltage, is what
    // should light the bolt.
    {"02-idle-charging", [] { Serial.plugged = true; simBatteryMv = 2100; showIdle(); Serial.plugged = false; simBatteryMv = 1950; }},
    {"03-battery-low", [] { showBatteryLow(8); }},
    {"04-recording", [] { simClockMs += 60000; showRecording(); }},
    {"05-recording-loud", [] { simClockMs += 60000; for (int i = 0; i < 8; i++) { simClockMs += 200; showRecordingLive(1000, 120); } }},
    {"05b-recording-charging", [] { Serial.plugged = true; simBatteryMv = 2100; simClockMs += 60000; for (int i = 0; i < 8; i++) { simClockMs += 200; showRecordingLive(1000, 120); } Serial.plugged = false; simBatteryMv = 1950; }},
    {"06-saved", [] { showSaved(16); }},
    {"07-tag-select", [] { showTagSelect(1); }},
    {"08-menu-notes", [] { showMenu(0); }},
    {"09-menu-tags", [] { showMenu(1); }},
    {"10-menu-sync", [] { showMenu(2); }},
    {"11-menu-settings", [] { showMenu(3); }},
    {"12-menu-usb", [] { showMenu(4); }},
    {"13-menu-cat", [] { showMenu(5); }},
    {"14-tag-browser", [] { showTagBrowser(0); }},
    {"15-note-list", [] { showNoteList(0); }},
    {"16-note-list-empty", [] { auto keep = noteIndex; noteIndex.clear(); showNoteList(0); noteIndex = keep; }},
    {"17-note-detail", [] { showNoteDetail(0); }},
    {"18-note-detail-unsynced", [] { showNoteDetail(3); }},
    {"19-playback", [] { showNoteDetail(0); showPlaybackOverlay(); }},
    {"20-delete-confirm", [] { showDeleteConfirm(16); }},
    {"21-vault-sync", [] { showObsidianSync(3, 8); }},
    {"22-syncing", [] { showTranscribing(2, 5); }},
    {"22b-syncing-too-long", [] { showTranscribing(2, 5, 1); }},
    {"23-wifi-connecting", [] { showWifiConnecting(2, 5); }},
    {"24-done", [] { showDone(); }},
    {"25-error", [] { showError("no wifi"); }},
    {"26-ota-progress", [] { showOtaProgress(42, "flashing"); }},
    {"27-ota-failed", [] { showOtaFailed("bad image"); }},
    {"28-sleep", [] { showUltraSleepScreen(); }},
    {"29-transfer-connecting", [] { showTransferConnecting(); }},
    {"30-transfer-mode", [] { showTransferMode("192.168.68.122"); }},
    {"31-settings", [] { showSettings(0); }},
    {"32-phone", [] { showPhoneMenu(0); }},
    {"33-device-info", [] { showDeviceInfo(); }},
    {"34-reset-menu", [] { showResetMenu(0); }},
    {"35-reset-wifi", [] { showResetWifiConfirm(); }},
    {"36-factory-reset", [] { showResetConfirm(); }},
    {"37-reset-done", [] { showResetDone(); }},
    {"38-erase-all", [] { showDeleteAllConfirm(16, 0); }},
    {"39-erase-done", [] { showDeleteAllDone(false); }},
    {"40-usb", [] { showUsbMsc(); }},
    {"41-pet", [] { showTamagotchi(); }},
    {"31b-settings-stayawake", [] { showSettings(6); }},
    {"42-alwayson-start", [] { showAlwaysOnConfirm(false); }},
    {"43-alwayson-end", [] { g_aoStats.notes = 7; showAlwaysOnConfirm(true); }},
    {"44-power-awake", [] { showPowerSweep(1, "awake 240 MHz", "audio on / BLE off", 60); }},
    {"45-power-speech", [] { showPowerSweep(4, "always-on speech", "speak continuously", 60); }},
    {"46-power-sleep", [] { showPowerSweep(7, "deep sleep", "auto wake at end", 60); }},
    {"47-power-done", [] { showPowerSweep(0, "sweep complete", "USB restored", 0); }},
    {"48-power-ble", [] { showPowerSweep(6, "BLE advertising", "audio off / no phone", 60); }},
    {"49-notes-waiting", [] { showNotesWaiting(3, 600, true); }},
    {"50-sync-exhausted", [] { showNotesWaiting(3, 0, true); }},
    {"51-sync-offer", [] { showNotesWaiting(3, 0, false); }},
    {"52-alwayson-listening", [] { showAlwaysOnStatus(); }},
  };
  size_t rendered = 0;
  for (auto& s : screens) {
    if (argc > 1 && argv[1][0] && s.first != argv[1]) continue;
    display->EPD_Clear();
    s.second();
    savePbm(s.first);
    ++rendered;
  }
  printf("%zu screens\n", rendered);
  return 0;
}
