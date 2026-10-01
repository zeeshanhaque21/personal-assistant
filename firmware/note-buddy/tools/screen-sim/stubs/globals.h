// Host copy of note_buddy/globals.h minus the ESP32-only servers and board power handles.
#pragma once
#include <vector>
#include "types.h"
#include "src/display/epaper_driver_bsp.h"

extern std::vector<NoteEntry> noteIndex;

extern AppState  state;
extern int       listCursor;
extern int       tagCursor;
extern int       menuCursor;
extern int       settingsCursor;
extern int       eraseAllCursor;
extern int       activeFilter;
extern int       lastRecNum;

extern uint32_t  tickerLastMs;
extern int       tickerOffset;
extern int       tickerCursor;

extern int       detailScrollPage;
extern int       detailTotalLines;

extern char      tags[20][32];
extern int       tagCount;

extern epaper_driver_display* display;

struct SimBoard {
  bool panelOn = true;
  void POWEER_EPD_ON() { panelOn = true; }
  void POWEER_EPD_OFF() { panelOn = false; }
};
extern SimBoard board;
