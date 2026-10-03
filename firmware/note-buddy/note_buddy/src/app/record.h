#pragma once
#include <stdbool.h>

extern volatile bool g_stopRecording;
extern bool g_lastRecTooShort;   // set true when a recording was discarded for being too short

// Why a recording did not complete cleanly, so the UI can say something
// specific instead of a blanket REC FAIL.
enum RecError {
  REC_ERR_NONE = 0,
  REC_ERR_CARD_FULL,      // no room left to write
  REC_ERR_CARD_IO,        // card stopped accepting writes for another reason
  REC_ERR_NO_ROOM,        // refused up front: not enough free space to start
};
extern RecError g_lastRecError;

bool record();

// ── Always-on capture ───────────────────────────────────────────────────────
struct AlwaysOnStats {
  volatile uint32_t running;      // capture loop is live
  volatile uint32_t recording;    // a note is open right now
  volatile uint32_t level;        // 0..152, for the meter
  volatile uint32_t notes;        // notes completed this session
  volatile uint32_t seconds;      // wall clock elapsed
  volatile uint32_t keptBytes;    // audio actually written
  volatile uint32_t droppedFrames;// ring overflows
};
extern AlwaysOnStats g_aoStats;
bool recordAlways(uint32_t maxDurationMs = 0); // 0 = until alwaysOnRequestStop()
// Main-loop-owned consumer. The existing I2S producer remains independent.
bool alwaysOnBegin();
bool alwaysOnPoll(); // one available ring item, never waits for input
bool alwaysOnFinish(); // stop producer, drain accepted audio, close/index note
void alwaysOnRequestStop();          // safe to call from anywhere
bool alwaysOnRunning();
bool alwaysOnRecording();
bool playWavFile(const char* path);
// Boot repair of stale WAV headers after a power cut; returns files fixed.
int  repairWavHeaders();
