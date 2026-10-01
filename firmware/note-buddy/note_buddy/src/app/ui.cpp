#include "Arduino.h"
#include "../../config.h"
#include "../../globals.h"
#include "../../types.h"
#include "ui.h"
#include "draw.h"
#include "notes.h"
#include "record.h"
#include "battery.h"
#include "rtc.h"
#include "../../logo_bitmap.h"
#include "icon_bitmaps.h"
#include "../../sounds.h"
#include "config_store.h"
#include "phone_link.h"
#include "SD_MMC.h"

#define W   200
#define H   200

// ─── Icons ─────────────────────────────────────────────────────────────────────────────────────
// Bitmaps from tools/icons/gen_icons.py: Lucide line icons rendered pixel-exact for the 1-bit panel, one stroke
// weight per size (24 px menu icons 2 px, 48 px status icons 3 px, 64 px icons 4 px).
static void drawIcon(const IconBitmap& ic, int cx, int cy, uint8_t col) {
  drawBitmap1BPP(cx - ic.w / 2, cy - ic.h / 2, ic.bits, ic.w, ic.h, col);
}

void iconCheck(int cx, int cy) { drawIcon(ICON_CHECK_48, cx, cy, BLACK); }
void iconError(int cx, int cy) { drawIcon(ICON_ERROR_48, cx, cy, BLACK); }
void iconSync(int cx, int cy)  { drawIcon(ICON_SYNC_48, cx, cy, BLACK); }
void iconWifi(int cx, int cy)  { drawIcon(ICON_WIFI_48, cx, cy, BLACK); }

// ─── Layout helpers ─────────────────────────────────────────────────────────────────────────────────
void drawHeader(const char* title, const char* rightInfo) {
  fillRect(0, 0, W, 28, BLACK);
  drawStrC(W/2, 10, title, 1, WHITE);
  if (rightInfo) {
    int rw = textW(rightInfo, 1);
    drawStr(W - 8 - rw, 10, rightInfo, 1, WHITE);
  }
}

void drawHints(const char* recLabel, const char* pwrLabel) {
  hline(0, 179, W, BLACK);
  fillRect(0, 180, W, 20, WHITE);
  drawStr(8, 186, recLabel, 1, BLACK);
  int rw = textW(pwrLabel, 1);
  drawStr(W - 8 - rw, 186, pwrLabel, 1, BLACK);
}

void drawBadge(int cx, int cy, const char* text, bool filled) {
  char up[32]; uppercaseCopy(up, text, sizeof(up));
  int tw = textW(up, 1);
  int bw = tw + 20, bh = 20;
  int bx = cx - bw/2, by = cy - bh/2;
  if (filled) {
    fillRoundRect(bx, by, bw, bh, 9, BLACK);
    drawStrC(cx, by + 6, up, 1, WHITE);
  } else {
    strokeRoundRect(bx, by, bw, bh, 9, 2, BLACK);
    drawStrC(cx, by + 6, up, 1, BLACK);
  }
}

void drawPageDots(int cur, int total) {
  if (total <= 1) return;
  int n = min(total, 7);
  int gap = 16;
  int startX = W/2 - ((n-1)*gap)/2;
  for (int i = 0; i < n; i++) {
    int x = startX + i*gap, y = 168;
    if (i == cur % n) fillCircle(x, y, 5, BLACK);
    else              strokeCircle(x, y, 4, 1, BLACK);
  }
}

void drawChevronRight(int x, int cy, uint8_t c) {
  thickLine(x,   cy-8, x+8, cy,   2, c);
  thickLine(x+8, cy,   x,   cy+8, 2, c);
}

void drawTinyHint(const char* left, const char* right) {
  (void)left; (void)right;
}

// Screen title with a rule under it. Content starts at TITLE_BOTTOM + 4 or lower.
static const int TITLE_BOTTOM = 29;
static void drawTitle(const char* title) {
  drawStr(16, 9, title, 1, BLACK);
  hline(16, TITLE_BOTTOM, W-32, BLACK);
}

void drawKicker(const char* txt, int y) {
  char up[40]; uppercaseCopy(up, txt, sizeof(up));
  drawStrC(W/2, y, up, 1, BLACK);
}

void drawSoftFrame() {
  strokeRoundRect(12, 12, W-24, H-24, 10, 1, BLACK);
}

void drawProductWordmark(int cx, int y, uint8_t color) {
  drawStrC(cx, y, "note buddy", 2, color);
}

void drawModernPill(int x, int y, int w, int h, const char* label, bool active) {
  if (active) {
    fillRoundRect(x, y, w, h, h/2, BLACK);
    drawStrInBox(x, y, w, h, label, 1, WHITE);
  } else {
    strokeRoundRect(x, y, w, h, h/2, 1, BLACK);
    drawStrInBox(x, y, w, h, label, 1, BLACK);
  }
}

void drawDotSelector(int cur, int total, int y) {
  int gap = 17, startX = W/2 - ((total-1)*gap)/2;
  for (int i=0; i<total; i++) {
    int x = startX + i*gap;
    if (i == cur) fillCircle(x, y, 4, BLACK);
    else          strokeCircle(x, y, 4, 1, BLACK);
  }
}

void drawNoteCard(int y, int idx, bool active) {
  const int x = 16, w = 168, h = 39;
  if (active) fillRoundRect(x, y, w, h, 8, BLACK);
  else        strokeRoundRect(x, y, w, h, 8, 1, BLACK);
  uint8_t col = active ? WHITE : BLACK;

  char n[8]; snprintf(n, sizeof(n), "#%03d", noteIndex[idx].num);
  String tagLabel = normalizeForDisplay(String(noteIndex[idx].tag));
  drawStr(x + 10, y + 5, n, 1, col);
  drawStrFit(x + 66, y + 5, 88, tagLabel.c_str(), 1, col);
  String ticker = noteTickerText(idx);
  drawTickerText(x + 10, y + 22, 145, ticker, active, col);
}

void drawListMenuCard(int y, const char* title, const char* meta, bool active) {
  const int x = 16, w = 168, h = 32;
  if (active) fillRoundRect(x, y, w, h, 8, BLACK);
  else        strokeRoundRect(x, y, w, h, 8, 1, BLACK);
  uint8_t col = active ? WHITE : BLACK;
  drawStrFit(x + 10, y + 8, meta ? 92 : 140, title, 1, col);
  if (meta && strlen(meta) > 0) {
    int mw = min(textW(meta, 1), 56);
    drawStrFit(x + w - 10 - mw, y + 8, 56, meta, 1, col);
  }
}

// ─── Screens ─────────────────────────────────────────────────────────────────────────────────────
static void drawBolt(int x, int y) {
  fillTriangle(x+7, y,    x+1, y+9,  x+6, y+9,  BLACK);
  fillTriangle(x+5, y+8,  x+10, y+8, x+3, y+18, BLACK);
}

static void drawBatteryIcon(int x, int y, int bw, int bh, int pct, uint8_t color) {
  strokeRect(x, y, bw, bh, 1, color);
  int nubH = max(2, bh / 3);
  int nubY = y + (bh - nubH) / 2;
  fillRect(x + bw, nubY, 2, nubH, color);
  if (pct > 0) {
    int fillW = ((bw - 4) * constrain(pct, 0, 100)) / 100;
    if (fillW > 0) fillRect(x + 2, y + 2, fillW, bh - 4, color);
  }
}

// ─── Charge status for screens with no battery row ─────────────────────────────
// The idle screen draws its own bolt + battery + percentage, but the recording
// screen has no battery row at all, so a long take gives no sign that the pack
// is flat or that the USB cable is charging.  It gets a compact corner badge.
//
// Sampled once a second rather than per frame: readBatteryStatus() averages 16
// ADC reads with a 2 ms delay each, so ~32 ms of blocking.  At the 10 Hz the
// recording screen repaints that would stall the SD drain loop for a third of
// every second and eat into the ring buffer's headroom.
static BatteryStatus chargeStatus = { -1, false };
static uint32_t     chargeSampledMs = 0;
static uint32_t     chargeGen = 0;   // bumped when the badge would look different

static void chargeStatusTick() {
  uint32_t now = millis();
  if (now - chargeSampledMs < 1000) return;
  chargeSampledMs = now;
  BatteryStatus s = readBatteryStatus();
  if (s.percent != chargeStatus.percent || s.charging != chargeStatus.charging) {
    chargeStatus = s;
    chargeGen++;
  }
}

// Top-left corner. The mic and its level arcs are centred at y=90 and reach
// at most r=68, so everything above y=20 is clear of them.
static void drawChargeStatus(int x, int y, uint8_t color) {
  chargeStatusTick();
  if (chargeStatus.percent < 0) return;   // ADC not ready / no battery fitted
  if (chargeStatus.charging) { drawBolt(x, y); x += 14; }
  drawBatteryIcon(x, y + 4, 18, 10, chargeStatus.percent, color);
}

void showIdle() {
  if (alwaysOnRunning()) { showAlwaysOnStatus(); return; }
  clearWhite();
  int  batt     = readBatteryPercent();
  bool charging = isBatteryCharging();
  drawBatteryRing(batt);
  drawIcon(ICON_BUDDY, 100, 60, BLACK);
  drawProductWordmark(100, 92, BLACK);

  char b[8];
  if (batt < 0) snprintf(b, sizeof(b), "--");
  else          snprintf(b, sizeof(b), "%d%%", batt);

  // Battery row: bolt, battery and percentage share one vertical centre line.
  const int rowCy = 146;
  const int iconW = 18;
  const int iconH = 10;
  const int iconTotalW = iconW + 2;
  const int gap   = 5;
  int tw      = textW(b, 1);
  int boltW   = charging ? 14 : 0;
  int totalW  = boltW + iconTotalW + gap + tw;
  int startX  = 100 - totalW / 2;

  int cx = startX;
  if (charging) { drawBolt(cx, rowCy - 9); cx += boltW; }
  drawBatteryIcon(cx, rowCy - iconH / 2, iconW, iconH, batt, BLACK);
  cx += iconTotalW + gap;
  int mnX, mnY, mxX, mxY;
  textBoundsFont(b, 1, &mnX, &mnY, &mxX, &mxY);
  drawStr(cx, rowCy - (mxY - mnY + 1) / 2, b, 1, BLACK);

  refresh();
}

void showBatteryLow(int pct) {
  fillRect(0, 0, W, H, BLACK);
  drawIcon(ICON_BATTERY_LOW_64, 100, 84, WHITE);
  char buf[8]; snprintf(buf, sizeof(buf), "%d%%", pct);
  drawStrC(100, 132, buf,       2, WHITE);
  drawStrC(100, 164, "battery low", 1, WHITE);
  refresh();
}

// ─── Recording screen: animated microphone with sound arcs ───────────────────────────────────────────
// The level meter is quantised rather than eased.  E-paper is bistable — the
// image holds with no power at all and the whole cost of a repaint is paid in
// the transition, ~0.3 s driving the panel.  The old code eased a float radius
// on every call, so the picture differed on every tick even when the level was
// unchanged, and the panel refreshed continuously.  A quantised step means
// silence costs nothing and speech repaints only on a real level change.
static const int METER_STEPS = 6;   // coarse on purpose; finer repaints more often
static const int METER_HYST  = 6;   // level units; ~1/4 of a step
static const int METER_R_MIN = 26, METER_R_MAX = 68;
static int      meterStep      = 0;   // step the meter currently wants
static int      meterDrawnStep = -1;  // step actually on the panel
static uint32_t chargeDrawnGen = 0;

// Returns the step the meter should show, updating meterStep.  The deadband is
// what makes this worthwhile: a level sitting on a boundary would otherwise
// flip back and forth on noise and repaint every tick, which is exactly the
// behaviour this exists to remove.
static int meterStepFor(int level) {
  const int span = 152 / METER_STEPS;          // level units per step
  int s = span ? level / span : 0;
  if (s > METER_STEPS - 1) s = METER_STEPS - 1;
  if (s < 0) s = 0;
  if (s == meterStep) return s;
  if (s > meterStep) {
    if (level < (meterStep + 1) * span + METER_HYST) return meterStep;
  } else {
    if (level > meterStep * span - METER_HYST) return meterStep;
  }
  meterStep = s;
  return s;
}

// Arcs closer than this would touch the 64 px mic (its cradle is 37 px wide).
static const int MIC_CLEAR_R = 32;

static void drawSoundArcs(int cx, int micCy, int arcR) {
  if (arcR < MIC_CLEAR_R) return;
  strokeCircle(cx, micCy, arcR,      3, BLACK);
  int inner = arcR - 12;
  if (inner >= MIC_CLEAR_R) strokeCircle(cx, micCy, inner, 3, BLACK);
  int maskH = arcR / 2 + 2;
  fillRect(cx - arcR - 4, micCy - arcR - 4, 2*(arcR+4), maskH + 4, WHITE);
  fillRect(cx - arcR - 4, micCy + arcR - maskH + 2, 2*(arcR+4), maskH + 6, WHITE);
}

// Returns the step it drew.  Drawing into the framebuffer is just RAM writes
// and is cheap; driving the panel is what costs, and the caller decides
// whether to do that.
static int drawRecordingScreen(int level) {
  int step = meterStepFor(level);
  int arcR = METER_R_MIN +
             (step * (METER_R_MAX - METER_R_MIN)) / (METER_STEPS - 1);
  clearWhite();
  int cx    = W / 2;
  int micCy = 90;
  drawSoundArcs(cx, micCy, arcR);
  drawIcon(ICON_MIC_64, cx, micCy, BLACK);
  drawChargeStatus(6, 6, BLACK);
  return step;
}

void showRecording() {
  meterStep      = 0;
  meterDrawnStep = -1;      // force the first live repaint through
  drawRecordingScreen(0);
  refresh();
}

void showRecordingLive(uint32_t elapsedMs, int level) {
  (void)elapsedMs;
  if (displayBusy()) return;
  chargeStatusTick();
  uint32_t gen  = chargeGen;
  int      step = drawRecordingScreen(level);

  // Nothing on the panel would differ, so don't pay for a transition.
  if (step == meterDrawnStep && gen == chargeDrawnGen) return;
  meterDrawnStep  = step;
  chargeDrawnGen = gen;

  // Partial only, no full-refresh promotion: a full pass on this screen is a
  // visible whole-panel flash and a ~2 s stall in the SD drain loop, and the
  // take already started from a clean panel.
  refreshPartialOnly();
}

// ─── Always-on confirm ───────────────────────────────────────────────────────────────────────
// Shown both to start always-on and to end it. In the "ending" case capture has
// already stopped and the open note is already closed and indexed, so answering
// "no" costs a restart and never a take.
void showAlwaysOnConfirm(bool ending) {
  clearWhite();
  drawTitle("always on");
  fillRoundRect(20, 70, 160, 68, 10, BLACK);
  drawStrInBox(28, 78, 144, 20, ending ? "end always on?" : "start always on?", 1, WHITE);
  // Two short lines rather than one long one: at scale 1 a combined
  // "REC yes / PWR no" runs past the panel edge and gets clipped.
  drawStrInBox(28, 104, 144, 18, "REC  yes", 1, WHITE);
  drawStrInBox(28, 122, 144, 18, "PWR  no", 1, WHITE);
  if (ending) {
    drawStrC(100, 154, "notes kept", 1, BLACK);
    char b[12];
    snprintf(b, sizeof(b), "%u", (unsigned)g_aoStats.notes);
    drawStrC(100, 174, b, 2, BLACK);
  } else {
    drawStrC(100, 156, "records only speech", 1, BLACK);
    drawStrC(100, 176, "uses more battery", 1, BLACK);
  }
  refresh();
}

void showAlwaysOnStatus() {
  clearWhite();
  drawTitle("always on");
  drawStrC(100, 76, "listening", 2, BLACK);
  drawStrC(100, 112, "speech saved to SD", 1, BLACK);
  drawStrC(100, 160, "REC  change mode", 1, BLACK);
  drawStrC(100, 182, "PWR  menu", 1, BLACK);
  refresh();
}

void showSaved(int num) {
  clearWhite();
  iconCheck(100, 64);
  drawStrC(100, 100, "saved", 1, BLACK);
  char b[8]; snprintf(b, sizeof(b), "#%03d", num);
  drawStrC(100, 122, b, 2, BLACK);
  refresh();
}

void showTagSelect(int cursor) {
  clearWhite();
  if (tagCount <= 0) {
    drawKicker("no tags", 34);
    drawStrC(100, 100, "open portal", 1, BLACK);
    refresh();
    return;
  }
  drawKicker("choose tag", 17);
  const int x = 36, w = 128, h = 21, gap = 7;
  int y0 = 40;
  cursor = constrain(cursor, 0, max(tagCount - 1, 0));
  for (int i=0; i<tagCount; i++) {
    int y = y0 + i*(h+gap);
    drawModernPill(x, y, w, h, tags[i], i == cursor);
  }
  refresh();
}

// ─── Menu layout ─────────────────────────────────────────────────────────────────────────────────
void showMenu(int cursor) {
  clearWhite();
  drawTitle("menu");

  // 2 x 3 grid: 88 x 50 tiles, 8 px outer margin, 8 px column and 5 px row gaps. Menu index = tile order.
  const int tileW = 88, tileH = 50, tileR = 10;
  const int colX[2] = { 8, 104 };
  const int rowY[3] = { 34, 89, 144 };
  struct { const IconBitmap* icon; const char* label; } tiles[MENU_COUNT] = {
    { &ICON_NOTES_24,    "Notes"    },
    { &ICON_TAG_24,      "Tags"     },
    { &ICON_SYNC_24,     "Sync"     },
    { &ICON_SETTINGS_24, "Settings" },
    { &ICON_DRIVE_24,    "USB"      },
    { &ICON_CAT_24,      "Pixi Cat" },
  };

  for (int i = 0; i < MENU_COUNT; i++) {
    int x = colX[i % 2], y = rowY[i / 2];
    bool active = (cursor == i);
    if (active) fillRoundRect(x, y, tileW, tileH, tileR, BLACK);
    else        strokeRoundRect(x, y, tileW, tileH, tileR, 1, BLACK);
    uint8_t col = active ? WHITE : BLACK;
    drawIcon(*tiles[i].icon, x + tileW / 2, y + 16, col);
    drawStrInBox(x + 2, y + 30, tileW - 4, 14, tiles[i].label, 1, col);
  }

  refresh();
}

void showTagBrowser(int cursor) {
  clearWhite();
  if (tagCount <= 0) {
    drawKicker("tags", 16);
    drawStrC(100, 100, "no tags", 1, BLACK);
    refresh();
    return;
  }
  drawKicker("tags", 16);
  fillRoundRect(28, 56, 144, 54, 17, BLACK);
  cursor = constrain(cursor, 0, max(tagCount - 1, 0));
  drawStrInBox(28, 56, 144, 54, tags[cursor], 2, WHITE);
  int cnt = 0;
  for (int i=0; i<(int)noteIndex.size(); i++)
    if (strcmp(noteIndex[i].tag, tags[cursor])==0) cnt++;
  char cb[20]; snprintf(cb, sizeof(cb), cnt == 1 ? "%d note" : "%d notes", cnt);
  drawStrC(100, 130, cb, 1, BLACK);
  refresh();
}

void showNoteList(int cursor) {
  if (tickerCursor != cursor) {
    tickerCursor = cursor;
    tickerOffset = 0;
    tickerLastMs = millis();
  }
  clearWhite();
  int count = filteredCount();
  char cb[16]; snprintf(cb, sizeof(cb), "%d notes", count);
  drawStr(16, 14, "notes", 1, BLACK);
  int cw = textW(cb, 1);
  drawStr(W-16-cw, 14, cb, 1, BLACK);
  if (count <= 0) {
    drawIcon(ICON_NOTES_48, 100, 84, BLACK);
    drawStrC(100, 120, "no notes yet", 1, BLACK);
    refresh();
    return;
  }
  const int pageSize = 3;
  int pageStart = (cursor / pageSize) * pageSize;
  int activeRow = cursor - pageStart;
  const int y0 = 43, step = 47;
  int shown = min(pageSize, count - pageStart);
  for (int row=0; row<shown; row++) {
    int vis = pageStart + row;
    int idx = noteAtFilteredIndex(vis);
    if (idx >= 0) drawNoteCard(y0 + row*step, idx, row == activeRow);
  }
  refresh();
}

void showNoteDetail(int cursor) {
  clearWhite();
  int idx = noteAtFilteredIndex(cursor);
  if (idx < 0) {
    drawStrC(100, 96, "not found", 1, BLACK);
    refresh();
    return;
  }
  char n[8]; snprintf(n, sizeof(n), "#%03d", noteIndex[idx].num);
  drawStr(16, 14, n, 1, BLACK);
  String tagLabel = normalizeForDisplay(String(noteIndex[idx].tag));
  int tw = textW(tagLabel.c_str(), 1);
  drawStrFit(W-16-min(tw, 82), 14, 82, tagLabel.c_str(), 1, BLACK);
  hline(16, 32, W-32, BLACK);

  if (noteIndex[idx].hasText) {
    char txtPath[64];
    snprintf(txtPath, sizeof(txtPath), "%s/note_%03d.txt", NOTES_DIR, noteIndex[idx].num);
    File f = SD_MMC.open(txtPath);
    char text[2048] = {0};
    if (f) { f.read((uint8_t*)text, 2047); f.close(); }
    String bodyText = normalizeForDisplay(String(text));
    const int linesPerPage = 7;
    int skip = detailScrollPage * linesPerPage;
    detailTotalLines = drawWrappedText(18, 48, 164, 18, linesPerPage, bodyText, BLACK, skip);
    int totalPages = (detailTotalLines + linesPerPage - 1) / linesPerPage;
    if (totalPages > 1) {
      char pageLabel[12];
      snprintf(pageLabel, sizeof(pageLabel), "%d/%d", detailScrollPage + 1, totalPages);
      int lw = textW(pageLabel, 1);
      drawStr(W - 8 - lw, 186, pageLabel, 1, BLACK);
      hline(0, 179, W, BLACK);
    }
  } else {
    drawIcon(ICON_WAITING_48, 100, 88, BLACK);
    drawStrC(100, 124, "not synced", 1, BLACK);
  }
  refresh();
}

void showDeleteConfirm(int noteNum) {
  clearWhite();
  fillRect(0, 0, W, 28, BLACK);
  drawStrC(W/2, 10, "DELETE", 1, WHITE);
  char label[16]; snprintf(label, sizeof(label), "#%03d", noteNum);
  drawStrC(W/2, 52, label, 2, BLACK);
  drawStrC(W/2, 88, "Delete this note?", 1, BLACK);
  drawStrC(W/2, 108, "WAV + TXT + meta", 1, BLACK);
  hline(0, 179, W, BLACK);
  fillRect(0, 180, W, 20, WHITE);
  drawStr(8, 186, "confirm", 1, BLACK);
  int rw = textW("cancel", 1);
  drawStr(W - 8 - rw, 186, "cancel", 1, BLACK);
  refresh();
}

void showObsidianSync(int done, int total) {
  clearWhite();
  drawKicker("vault", 20);
  drawIcon(ICON_VAULT_48, 100, 72, BLACK);
  int barW = 144, barH = 10, barX = 28, barY = 116;
  strokeRoundRect(barX, barY, barW, barH, 5, 1, BLACK);
  if (total > 0) {
    int fill = (done * (barW - 4)) / max(total, 1);
    if (fill > 0) fillRoundRect(barX+2, barY+2, fill, barH-4, 3, BLACK);
    char b[20]; snprintf(b, sizeof(b), "%d / %d", done, total);
    drawStrC(100, 142, b, 1, BLACK);
  } else {
    drawStrC(100, 142, "please wait", 1, BLACK);
  }
  refresh();
}

void showTranscribing(int done, int total, int skipped) {
  clearWhite();
  drawKicker("syncing", 20);
  iconSync(100, 72);
  int barW = 144, barH = 10, barX = 28, barY = 116;
  strokeRoundRect(barX, barY, barW, barH, 5, 1, BLACK);
  if (total > 0) {
    int fill = (done * (barW - 4)) / max(total, 1);
    if (fill > 0) fillRoundRect(barX+2, barY+2, fill, barH-4, 3, BLACK);
    char b[20]; snprintf(b, sizeof(b), "%d / %d", done, total);
    drawStrC(100, 142, b, 1, BLACK);
  } else {
    drawStrC(100, 142, "please wait", 1, BLACK);
  }
  if (skipped > 0) {
    // Notes past the cloud STT upload limit are left for the phone.
    char s[24]; snprintf(s, sizeof(s), "%d too long - phone", skipped);
    drawStrC(100, 160, s, 1, BLACK);
  }
  refresh();
}

void showWifiConnecting(int attempt, int maxA) {
  clearWhite();
  drawKicker("wifi", 20);
  iconWifi(100, 76);
  int barW = 130, barH = 10, barX = 35, barY = 120;
  strokeRoundRect(barX, barY, barW, barH, 5, 1, BLACK);
  int fill = (attempt * (barW - 4)) / max(maxA, 1);
  if (fill > 0) fillRoundRect(barX+2, barY+2, fill, barH-4, 3, BLACK);
  char b[20]; snprintf(b, sizeof(b), "%d / %d", attempt, maxA);
  drawStrC(100, 142, b, 1, BLACK);
  refresh();
}

void showDone() {
  clearWhite();
  iconCheck(100, 80);
  drawStrC(100, 118, "all done", 1, BLACK);
  refresh();
}

void showError(const char* msg) {
  clearWhite();
  iconError(100, 80);
  if (msg && strlen(msg) > 0) drawStrC(100, 118, msg, 1, BLACK);
  else drawStrC(100, 118, "error", 1, BLACK);
  refresh();
}

void showOtaFailed(const char* msg) {
  clearWhite();
  drawKicker("update", 18);
  iconError(100, 76);
  if (msg && strlen(msg) > 0) drawStrC(100, 118, msg, 1, BLACK);
  else drawStrC(100, 118, "flash failed", 1, BLACK);
  hline(0, 179, W, BLACK);
  fillRect(0, 180, W, 20, WHITE);
  const char* hint = "restarting...";
  drawStrC(100, 186, hint, 1, BLACK);
  refresh();
}

void showNotesWaiting(unsigned pending, unsigned retrySeconds, bool sleeping) {
  clearWhite();
  drawHeader("notes waiting", nullptr);
  char info[40];
  snprintf(info, sizeof(info), "%u unsent", pending);
  drawStrC(100, 50, info, 2, BLACK);
  if (sleeping) {
    if (retrySeconds) snprintf(info, sizeof(info), "retry in %u min", retrySeconds / 60);
    else snprintf(info, sizeof(info), "button wake only");
    drawStrC(100, 96, info, 1, BLACK);
    drawStrC(100, 139, "recordings are safe", 1, BLACK);
    drawStrC(100, 177, "press a button to wake", 1, BLACK);
  } else {
    drawStrC(100, 96, "sync with phone?", 1, BLACK);
    drawStrC(100, 144, "REC: sync", 1, BLACK);
    drawStrC(100, 176, "PWR: skip", 1, BLACK);
  }
  forceFullRefresh();
}

void showUltraSleepScreen() {
  clearWhite();
  #ifdef LOGO_WIDTH
    drawBitmap1BPP((W - LOGO_WIDTH) / 2, (H - LOGO_HEIGHT) / 2,
                   logo_bitmap, LOGO_WIDTH, LOGO_HEIGHT, BLACK);
  #else
    drawProductWordmark(100, 70, BLACK);
  #endif
  forceFullRefresh();
}

void showPlaybackOverlay() {
  fillRoundRect(75, 145, 50, 34, 11, BLACK);
  fillTriangle(95, 154, 95, 170, 110, 162, WHITE);
  refresh();
}

void showTransferConnecting() {
  clearWhite();
  drawKicker("transfer", 18);
  iconWifi(100, 80);
  drawStrC(100, 118, "connecting", 1, BLACK);
  refresh();
}

void showTransferMode(const char* ip) {
  clearWhite();
  drawKicker("transfer", 16);
  fillRoundRect(14, 48, 172, 58, 16, BLACK);
  drawStrInBox(14, 50, 172, 24, "note buddy portal", 1, WHITE);
  drawStrInBox(14, 76, 172, 24, "active", 1, WHITE);
  drawStrC(100, 124, "open browser", 1, BLACK);
  drawStrC(100, 146, ip, 1, BLACK);
  drawStrC(100, 169, "hold rec to exit", 1, BLACK);
  refresh();
}

// ─── OTA progress screen ──────────────────────────────────────────────────────────────────────────
// pct   : 0-100
// stage : short label shown below the bar, e.g. "downloading" or "flashing"
// Uses forceFullRefresh() on the first call (pct==0) and refresh() on updates
// so the e-paper driver picks the right mode automatically.
void showOtaProgress(int pct, const char* stage) {
  clearWhite();
  drawKicker("update", 18);
  int cx = 100;
  drawIcon(ICON_DOWNLOAD_48, cx, 64, BLACK);
  // Progress bar
  int barW = 144, barH = 12, barX = 28, barY = 100;
  strokeRoundRect(barX, barY, barW, barH, 6, 1, BLACK);
  int p = constrain(pct, 0, 100);
  if (p > 0) {
    int fill = ((barW - 4) * p) / 100;
    if (fill > 0) fillRoundRect(barX + 2, barY + 2, fill, barH - 4, 4, BLACK);
  }
  // Percentage label
  char buf[8]; snprintf(buf, sizeof(buf), "%d%%", p);
  drawStrC(cx, barY + barH + 12, buf, 1, BLACK);
  // Stage label (e.g. "downloading" / "flashing" / "rebooting")
  if (stage && strlen(stage) > 0) drawStrC(cx, barY + barH + 34, stage, 1, BLACK);
  refresh();
}

// ─── Settings screen ──────────────────────────────────────────────────────────────────────
void showSettings(int cursor) {
  clearWhite();
  drawTitle("settings");

  // Eight rows have to fit under the title in 200 px: y0 + 7*step + boxH <= 200.
  // At the old 23/20 the eighth row started at 195 and ran off the bottom.
  const int y0 = 32, step = 21, boxH = 18, textDy = 4;

  for (int row = 0; row < SETTINGS_COUNT; row++) {
    bool active = (row == cursor);
    int y = y0 + row * step;
    if (active) fillRoundRect(16, y, 168, boxH, 6, BLACK);
    else        strokeRoundRect(16, y, 168, boxH, 6, 1, BLACK);
    uint8_t col = active ? WHITE : BLACK;

    switch (row) {
      case 0:
        drawStr(28, y + textDy, "sounds", 1, col);
        drawStr(W - 70, y + textDy, noteBuddySoundIsEnabled() ? "on" : "off", 1, col);
        break;
      case 1:
        drawStr(28, y + textDy, "transfer", 1, col);
        break;
      case 2:
        drawStr(28, y + textDy, "device", 1, col);
        break;
      case 3:
        drawStr(28, y + textDy, "phone", 1, col);
        break;
      case 4:
        drawStr(28, y + textDy, "idle rec", 1, col);
        drawStr(W - 70, y + textDy, cfg::idleTouchRecord() ? "on" : "off", 1, col);
        break;
      case 5: {
        drawStr(28, y + textDy, "min rec", 1, col);
        uint8_t mr = cfg::minRecSecs();
        char mrBuf[8];
        if (mr == 0) snprintf(mrBuf, sizeof(mrBuf), "off");
        else         snprintf(mrBuf, sizeof(mrBuf), "%ds", (int)mr);
        drawStr(W - 70, y + textDy, mrBuf, 1, col);
        break;
      }
      case 6:
        drawStr(28, y + textDy, "stay awake", 1, col);
        drawStr(W - 70, y + textDy, cfg::stayAwake() ? "on" : "off", 1, col);
        break;
      case 7:
        drawStr(28, y + textDy, "reset", 1, col);
        break;
      default:
        break;
    }
  }
  refresh();
}

// ─── Phone link sub-screen ──────────────────────────────────────────────────
// Rows: 0 Pair/Unpair action, 1 pair status line (shows the passkey while
// pairing).  The cursor only moves between the pair rows plus a Done row.
void showPhoneMenu(int cursor) {
  clearWhite();
  drawTitle("phone");

  phonelink::LinkState ls = phonelink::getState();

  // Row 0: Pair (or pairing status while active)
  bool a0 = (cursor == 0);
  int  y0 = 36;
  if (a0) fillRoundRect(16, y0, 168, 30, 6, BLACK);
  else    strokeRoundRect(16, y0, 168, 30, 6, 1, BLACK);
  uint8_t c0 = a0 ? WHITE : BLACK;
  drawStrInBox(16, y0, 168, 30, ls.bonded ? "Re-pair" : "Pair", 1, c0);

  // Status line
  drawStr(18, 74, "status", 1, BLACK);
  drawStrFit(18, 92, 164, phonelink::statusLine().c_str(), 1, BLACK);

  // Pairing passkey (large) while pairing
  if (ls.passkey) {
    char pk[16]; snprintf(pk, sizeof(pk), "passkey %06u", (unsigned)ls.passkey);
    drawStr(18, 112, "enter on phone", 1, BLACK);
    drawStrFit(18, 128, 164, pk, 1, BLACK);
  } else {
    char b[40];
    snprintf(b, sizeof(b), "%d pending", ls.pending);
    drawStr(18, 112, b, 1, BLACK);
  }

  // Row 1: Unpair
  bool a1 = (cursor == 1);
  int y1 = 146;
  if (a1) fillRoundRect(16, y1, 168, 22, 6, BLACK);
  else    strokeRoundRect(16, y1, 168, 22, 6, 1, BLACK);
  uint8_t c1 = a1 ? WHITE : BLACK;
  drawStrInBox(16, y1, 168, 22, "Unpair", 1, c1);

  // Row 2: Done
  bool a2 = (cursor == 2);
  int y2 = 172;
  if (a2) fillRoundRect(16, y2, 168, 22, 6, BLACK);
  else    strokeRoundRect(16, y2, 168, 22, 6, 1, BLACK);
  uint8_t c2 = a2 ? WHITE : BLACK;
  drawStrInBox(16, y2, 168, 22, "Done", 1, c2);

  refresh();
}

void showDeviceInfo() {
  clearWhite();
  drawTitle("device");
  drawStr(18, 50, "firmware", 1, BLACK);
  drawStrFit(18, 68, 160, FIRMWARE_VERSION, 1, BLACK);
  drawStr(18, 94, "board", 1, BLACK);
  drawStrFit(18, 112, 160, "ESP32-S3 e-paper", 1, BLACK);
  char b[24]; snprintf(b, sizeof(b), "%d notes", (int)noteIndex.size());
  drawStr(18, 138, b, 1, BLACK);
  drawStr(18, 160, noteBuddySoundIsEnabled() ? "sounds on" : "sounds off", 1, BLACK);
  drawStr(18, 178, rtcUtcIso().length() ? "rtc set" : "rtc not set", 1, BLACK);
  refresh();
}

// ─── Reset sub-screen: 5 modern pills ────────────────────────────────────────────────────────
//
// Pills (cursor 0–4):
//   0 Rst WiFi    1 Clr Keys
//   2 Notes       3 +Vault
//        4 Factory Reset
//
// When cursor==3 (+Vault), Notes is also highlighted to show the
// operation covers Notes AND the Vault together.
//
void showResetMenu(int cursor) {
  clearWhite();
  drawTitle("reset");

  const int pillW = 82, pillH = 34, gap = 8;
  const int col0x = 10,  col1x = col0x + pillW + gap;
  const int row0y = 38,  row1y = row0y + pillH + gap;
  const int cancelW = 160, cancelX = (W - cancelW) / 2;
  const int cancelY = row1y + pillH + gap;

  // Row 0: Rst WiFi | Clr Keys
  drawModernPill(col0x, row0y, pillW, pillH, "Rst WiFi",  cursor == 0);
  drawModernPill(col1x, row0y, pillW, pillH, "Clr Keys",  cursor == 1);
  // Row 1: Notes | +Vault
  // Notes also highlights when +Vault is selected, making it clear
  // that cursor==3 erases both notes AND the vault.
  drawModernPill(col0x, row1y, pillW, pillH, "Notes",  cursor == 2 || cursor == 3);
  drawModernPill(col1x, row1y, pillW, pillH, "+Vault", cursor == 3);
  // Row 2 (centred, wide): Factory Reset
  drawModernPill(cancelX, cancelY, cancelW, pillH, "Factory Reset", cursor == 4);

  hline(0, 179, W, BLACK);
  fillRect(0, 180, W, 20, WHITE);
  drawStr(8, 186, "rec=select", 1, BLACK);
  const char* r = "pwr=back";
  drawStr(W - 8 - textW(r, 1), 186, r, 1, BLACK);
  refresh();
}

void showResetWifiConfirm() {
  clearWhite();
  drawKicker("reset wifi", 18);
  drawStrC(100, 64,  "clear wifi only?", 1, BLACK);
  drawStrC(100, 86,  "notes & keys kept", 1, BLACK);
  drawStrC(100, 108, "re-enter portal on boot", 1, BLACK);
  hline(20, 132, W - 40, BLACK);
  drawStrC(100, 152, "rec = reset", 1, BLACK);
  drawStrC(100, 172, "pwr = cancel", 1, BLACK);
  refresh();
}

void showResetConfirm() {
  clearWhite();
  drawKicker("factory reset", 18);
  drawStrC(100, 60,  "wipe wifi + all keys?", 1, BLACK);
  drawStrC(100, 82,  "notes are kept", 1, BLACK);
  hline(20, 106, W - 40, BLACK);
  drawStrC(100, 130, "rec = erase", 1, BLACK);
  drawStrC(100, 152, "pwr = cancel", 1, BLACK);
  refresh();
}

void showResetDone() {
  clearWhite();
  iconCheck(100, 72);
  drawStrC(100, 110, "reset done", 1, BLACK);
  drawStrC(100, 132, "restarting", 1, BLACK);
  forceFullRefresh();
}

void showDeleteAllConfirm(int count, int cursor) {
  clearWhite();
  fillRect(0, 0, W, 26, BLACK);
  drawStrC(W/2, 9, "ERASE NOTES", 1, WHITE);
  char label[20]; snprintf(label, sizeof(label), "%d notes", count);
  drawStrC(W/2, 40, label, 2, BLACK);

  const char* opts[2] = { "Erase Notes", "Erase Notes + Vault" };
  const int y0 = 76, step = 34, boxH = 28;
  for (int i = 0; i < 2; i++) {
    bool active = (i == cursor);
    int y = y0 + i * step;
    if (active) fillRoundRect(12, y, 176, boxH, 8, BLACK);
    else        strokeRoundRect(12, y, 176, boxH, 8, 1, BLACK);
    drawStrC(W/2, y + 8, opts[i], 1, active ? WHITE : BLACK);
  }

  hline(0, 179, W, BLACK);
  fillRect(0, 180, W, 20, WHITE);
  drawStr(8, 186, "select", 1, BLACK);
  const char* r = "hold=cancel";
  drawStr(W - 8 - textW(r, 1), 186, r, 1, BLACK);
  refresh();
}

void showDeleteAllDone(bool alsoVault) {
  clearWhite();
  iconCheck(100, 72);
  drawStrC(100, 110, "all erased", 1, BLACK);
  if (alsoVault) drawStrC(100, 132, "github on sync", 1, BLACK);
  forceFullRefresh();
}

void showUsbMsc() {
  clearWhite();
  drawHeader("USB Storage", nullptr);
  drawIcon(ICON_DRIVE_48, 100, 76, BLACK);
  drawStrC(100, 114, "Connected", 1, BLACK);
  drawStrC(100, 138, "safely eject before", 1, BLACK);
  drawStrC(100, 155, "exiting", 1, BLACK);
  hline(0, 179, W, BLACK);
  fillRect(0, 180, W, 20, WHITE);
  drawStr(8, 186, "hold rec to exit", 1, BLACK);
  refresh();
}

void showTamagotchi() {
  clearWhite();
  drawTitle("pixi cat");
  drawIcon(ICON_CAT_48, 100, 84, BLACK);
  drawStrC(100, 120, "coming soon", 1, BLACK);
  refresh();
}

void redrawCurrentScreen() {
  switch (state) {
    case STATE_MENU:        showMenu(menuCursor);         break;
    case STATE_SETTINGS:    showSettings(settingsCursor); break;
    case STATE_NOTE_LIST:   showNoteList(listCursor);     break;
    case STATE_TAG_BROWSER: showTagBrowser(tagCursor);    break;
    case STATE_TAG_SELECT:  showTagSelect(tagCursor);     break;
    case STATE_NOTE_DETAIL: showNoteDetail(listCursor);   break;
    case STATE_USB_MSC:     showUsbMsc();                 break;
    case STATE_TAMAGOTCHI:  showTamagotchi();             break;
    default: break;
  }
}

void showPowerSweep(int step, const char* title, const char* detail, unsigned seconds) {
  clearWhite();
  drawHeader("power sweep", nullptr);
  char info[32];
  if (step) snprintf(info, sizeof(info), "step %d / 7", step);
  else snprintf(info, sizeof(info), "return to idle: REC");
  drawStrC(100, 42, info, 1, BLACK);
  drawStrC(100, 72, title, 1, BLACK);
  drawStrC(100, 101, detail, 1, BLACK);
  if (step) {
    snprintf(info, sizeof(info), "%u seconds", seconds);
    drawStrC(100, 132, info, 1, BLACK);
    drawStrC(100, 158, "USB + EPD off", 1, BLACK);
    drawStrC(100, 181, "read meter after 5s", 1, BLACK);
  }
  forceFullRefresh();
}

void serviceDisplay() {
  if (!displayDirty()) return;
  if (displayBusy()) return;
  clearDisplayDirty();
  beginBufferDraw();
  redrawCurrentScreen();
  endBufferDraw();
  refreshAsyncFromBuffer();
}
