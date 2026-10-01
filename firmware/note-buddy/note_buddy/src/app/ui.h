#pragma once

void showPowerSweep(int step, const char* title, const char* detail, unsigned seconds);
#include <Arduino.h>

// 48 px status icons, centred on (cx, cy). Other icons are bitmaps drawn with drawIcon() inside ui.cpp.
void iconCheck(int cx, int cy);
void iconError(int cx, int cy);
void iconSync(int cx, int cy);
void iconWifi(int cx, int cy);

// Layout helpers
void drawHeader(const char* title, const char* rightInfo = nullptr);
void drawHints(const char* recLabel, const char* pwrLabel);
void drawBadge(int cx, int cy, const char* text, bool filled);
void drawPageDots(int cur, int total);
void drawChevronRight(int x, int cy, uint8_t c);
void drawTinyHint(const char* left, const char* right);
void drawKicker(const char* txt, int y);
void drawSoftFrame();
void drawProductWordmark(int cx, int y, uint8_t color);
void drawModernPill(int x, int y, int w, int h, const char* label, bool active);
void drawDotSelector(int cur, int total, int y);
void drawNoteCard(int y, int idx, bool active);
void drawListMenuCard(int y, const char* title, const char* meta, bool active);

// Screens
void showIdle();
void showBatteryLow(int pct);
void showRecording();
void showRecordingLive(uint32_t elapsedMs, int level);
void showAlwaysOnConfirm(bool ending);
void showAlwaysOnStatus();
void showSaved(int num);
void showTagSelect(int cursor);
void showMenu(int cursor);
void showTagBrowser(int cursor);
void showNoteList(int cursor);
void showNoteDetail(int cursor);
void showDeleteConfirm(int noteNum);
void showTranscribing(int done, int total, int skipped = 0);
void showWifiConnecting(int attempt, int maxA);
void showDone();
void showError(const char* msg);
void showUltraSleepScreen();
void showNotesWaiting(unsigned pending, unsigned retrySeconds, bool sleeping);
void showPlaybackOverlay();
void showTransferConnecting();
void showTransferMode(const char* ip);
void showOtaProgress(int pct, const char* stage);   // OTA flash progress screen
void showOtaFailed(const char* msg);                // OTA failure — waits for button in caller
void showSettings(int cursor);
void showPhoneMenu(int cursor);
void showDeviceInfo();
void showResetMenu(int cursor);
void showResetWifiConfirm();
void showResetConfirm();
void showResetDone();
void showDeleteAllConfirm(int count, int cursor);
void showDeleteAllDone(bool alsoVault);
void showObsidianSync(int done, int total);
void showUsbMsc();        // full-screen USB storage takeover
void showTamagotchi();    // Tamagotchi pet screen (stub until pet module is ready)

void redrawCurrentScreen();   // repaint the current state's screen
void serviceDisplay();        // run each loop: paints pending redraws when panel is free
