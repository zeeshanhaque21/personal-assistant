#pragma once
// Pure WAV header helpers — no Arduino/ESP-IDF dependencies so the repair
// logic can be compiled and tested on the host (see tools/wav_header_test.cpp).
#include <stdint.h>
#include <stdbool.h>
#include <string.h>
#include "../../config.h"

// Cloud STT (Whisper) refuses uploads over 25 MB, so a note longer than
// WHISPER_MAX_BYTES can never be transcribed from the device: it must be sent
// to the phone instead. Callers skip such notes rather than retrying them.
static inline bool wavTooLongForUpload(unsigned long fileSize) {
  return fileSize > (unsigned long)WHISPER_MAX_BYTES;
}

// Canonical 44-byte PCM header the recorder writes: 16 kHz mono s16le.
static inline void wavBuildHeader(uint8_t h[44], uint32_t sampleRate, uint32_t dataBytes) {
  uint32_t riffSz   = dataBytes + 36;
  uint32_t byteRate = sampleRate * 2;
  uint32_t fmtLen   = 16;          // 4-byte field: must be its own uint32_t
  uint16_t audioFmt = 1, channels = 1, blockAlign = 2, bits = 16;

  memcpy(h +  0, "RIFF", 4);      memcpy(h +  4, &riffSz, 4);
  memcpy(h +  8, "WAVE", 4);      memcpy(h + 12, "fmt ", 4);
  memcpy(h + 16, &fmtLen, 4);     memcpy(h + 20, &audioFmt, 2);
  memcpy(h + 22, &channels, 2);   memcpy(h + 24, &sampleRate, 4);
  memcpy(h + 28, &byteRate, 4);   memcpy(h + 32, &blockAlign, 2);
  memcpy(h + 34, &bits, 2);       memcpy(h + 36, "data", 4);
  memcpy(h + 40, &dataBytes, 4);
}

// Work out the header a WAV of `fileSize` bytes should carry, given the first
// 44 bytes currently on disk.  `out` always receives the header the file should
// have; the return value is true only when that differs from `onDisk`, i.e. a
// power cut left stale RIFF/data sizes (or no header at all) and the caller
// must write `out` back.
//
// Only our own canonical layout is touched, and even then only the two size
// fields, so a foreign WAV (different sample rate, extra chunks) is never
// rewritten.  Files too short to hold a header are left alone.
static inline bool wavHeaderFix(const uint8_t onDisk[44], uint32_t fileSize, uint8_t out[44]) {
  memcpy(out, onDisk, 44);
  if (fileSize < 44) return false;

  uint32_t dataBytes = fileSize - 44;

  bool blank = true;
  for (int i = 0; i < 44; i++) if (onDisk[i]) { blank = false; break; }
  if (blank) {                       // header never reached the card: write ours
    wavBuildHeader(out, 16000, dataBytes);   // config.h SAMPLE_RATE
    return true;
  }

  // Only our own canonical layout is repaired: every header byte except the two
  // size fields must match what the recorder writes, so a foreign WAV (other
  // sample rate/channels, extra chunks after data) is never touched.
  uint8_t canon[44];
  wavBuildHeader(canon, 16000, 0);   // config.h SAMPLE_RATE
  for (int i = 0; i < 44; i++) {
    if (i >= 4 && i < 8) continue;     // RIFF size: the field under repair
    if (i >= 40 && i < 44) continue;   // data size: the field under repair
    if (onDisk[i] != canon[i]) return false;
  }

  uint32_t riffSz  = dataBytes + 36;
  bool     changed = false;
  if (memcmp(onDisk + 4, &riffSz, 4))     { memcpy(out + 4, &riffSz, 4);      changed = true; }
  if (memcmp(onDisk + 40, &dataBytes, 4)) { memcpy(out + 40, &dataBytes, 4);  changed = true; }
  return changed;
}
