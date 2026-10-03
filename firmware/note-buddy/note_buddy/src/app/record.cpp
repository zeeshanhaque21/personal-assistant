#include "Arduino.h"
#include "../../config.h"
#include "../../globals.h"
#include "../../types.h"
#include "record.h"
#include "context_store.h"
#include "wav_header.h"
#include "segmenter.h"
#include "SD_MMC.h"
#include "esp_vfs_fat.h"
#include "esp_heap_caps.h"
#include "notes.h"
#include "ui.h"
#include "../../sounds.h"
#include "config_store.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "freertos/ringbuf.h"
#include <string.h>
#include <atomic>

extern "C" {
#include "../../src/audio/audio_bsp.h"
}

// Flag set by the main loop (STATE_RECORDING + EV_SINGLE) to stop recording.
// The producer task and the consumer drain loop both observe this.
volatile bool g_stopRecording = false;

// Set true when record() discards a note for being under the min-rec threshold.
// Cleared at the start of every record() call so stale state never lingers.
bool g_lastRecTooShort = false;
RecError g_lastRecError = REC_ERR_NONE;

// Free bytes on the card, or UINT64_MAX when it cannot be determined.  The core
// FS class exposes no free-space API, so this goes to the VFS layer directly.
// Walking the FAT gets slower with every note on the card, so this is called
// once per recording rather than per frame.
static uint64_t sdFreeBytes() {
  uint64_t total = 0, freeb = 0;
  if (esp_vfs_fat_info("/sdcard", &total, &freeb) != ESP_OK) return UINT64_MAX;
  return freeb;
}

// Note Buddy: audio capture (producer) and SD-write (consumer) run on separate
// cores connected by a PSRAM ring buffer. The producer keeps draining the I2S
// DMA at line rate so a slow SD write only grows the ring instead of dropping samples.
struct RecCtx {
  RingbufHandle_t   ring;
  std::atomic<bool> running{false};
  std::atomic<bool> finished{false};
  std::atomic<bool> ready{false};
  std::atomic<bool> failed{false};
  std::atomic<uint32_t> dropped{0};
  std::atomic<uint32_t> writeFails{0};
};

static void recProducerTask(void* arg) {
  RecCtx* ctx = (RecCtx*)arg;
  int16_t* sbuf = (int16_t*)heap_caps_malloc(REC_BUF,   MALLOC_CAP_8BIT);
  int16_t* mbuf = (int16_t*)heap_caps_malloc(REC_BUF/2, MALLOC_CAP_8BIT);
  const int monoSamples = REC_BUF / 4;
  ctx->failed = !sbuf || !mbuf;
  ctx->ready = true;

  if (sbuf && mbuf) {
    while (ctx->running) {
      audio_playback_read((void*)sbuf, REC_BUF);
      for (int i = 0; i < monoSamples; i++) mbuf[i] = sbuf[i * 2];
      // A full ring means the drain stalled longer than REC_SEND_TIMEOUT_MS.
      // Count it rather than drop it silently — a take with gaps in it should
      // say so on the serial log, not look like a clean recording.
      if (xRingbufferSend(ctx->ring, mbuf, monoSamples * 2,
                          pdMS_TO_TICKS(REC_SEND_TIMEOUT_MS)) != pdTRUE) {
        ctx->dropped++;
      }
    }
  }

  if (sbuf) heap_caps_free(sbuf);
  if (mbuf) heap_caps_free(mbuf);
  ctx->finished = true;
  vTaskDelete(NULL);
}

// Rewrite the 44-byte WAV header with the sample count recorded so far, then
// resume appending at the end of the data.  Called at start, every
// REC_HDR_EVERY_MS while recording, and once at the end, so a power cut loses
// at most that much header staleness (boot repair fixes the rest from the file
// size anyway).
static bool writeHeader(File& f, uint32_t dataBytes) {
  uint8_t h[44];
  wavBuildHeader(h, SAMPLE_RATE, dataBytes);
  if (!f.seek(0)) return false;
  const bool written = f.write(h, 44) == 44;
  f.flush();
  return f.seek(44 + dataBytes) && written;
}

bool record() {
  g_lastRecTooShort = false;   // clear stale state from any previous call
  g_lastRecError    = REC_ERR_NONE;

  // Refuse up front rather than starting a take that cannot finish.  A note
  // needs a 44-byte header plus room to grow, and the error has to name the
  // cause — a full card and a card that fell off the bus are not the same
  // thing to the person holding it.
  const uint64_t freeb = sdFreeBytes();
  if (freeb != UINT64_MAX && freeb < REC_MIN_FREE_BYTES) {
    g_lastRecError = REC_ERR_NO_ROOM;
    Serial.printf("[Rec] refused: %llu bytes free, need %llu\n",
                  (unsigned long long)freeb, (unsigned long long)REC_MIN_FREE_BYTES);
    return false;
  }

  // Claimed and committed before the file is opened.  A number is spent even
  // if the take is abandoned, which is the point: deriving it from the index
  // meant a note that was written but never indexed handed its number back and
  // the next recording overwrote it.
  uint32_t seed = 1;
  for (int i = 0; i < (int)noteIndex.size(); i++) {
    if ((uint32_t)noteIndex[i].num >= seed) seed = (uint32_t)noteIndex[i].num + 1;
  }
  int num = cfg::claimNoteNumber(seed);
  char path[64]; snprintf(path, sizeof(path), "%s/note_%03d.wav", NOTES_DIR, num);
  Serial.printf("[Rec] %s\n", path);

  File f = SD_MMC.open(path, FILE_WRITE);
  if (!f) return false;

  writeHeader(f, 0);

  // Freeze the phone-supplied context at segment START, not at finalize or
  // sync time.  Uses this segment's own start clock when it is trustworthy.
  {
    time_t nowSec = time(nullptr);
    const bool clockTrusted = timeReady && nowSec > 1700000000;
    uint32_t startUnix = clockTrusted ? (uint32_t)nowSec : 0;
    ctxstore::snapshotToNote(num, startUnix, clockTrusted);
  }

  RecCtx ctx;
  ctx.ring = xRingbufferCreateWithCaps(REC_RING_LEN, RINGBUF_TYPE_BYTEBUF, MALLOC_CAP_SPIRAM);
  if (!ctx.ring) { f.close(); return false; }
  ctx.running    = true;
  ctx.finished   = false;
  ctx.dropped    = 0;
  ctx.writeFails = 0;

  TaskHandle_t producer = NULL;
  // Stack 6144 bytes: producer itself is lean (loop + ring send), but
  // audio_playback_read() on the S3 can have a deeper internal frame on
  // some ESP-IDF versions.  6 KB costs nothing on 8 MB PSRAM.
  if (xTaskCreatePinnedToCore(recProducerTask, "recprod", 6144, &ctx, 6, &producer, 0) != pdPASS) {
    vRingbufferDeleteWithCaps(ctx.ring);
    f.close();
    return false;
  }

  uint32_t totalMono = 0, t0 = millis();
  int      recPeak = 0;
  const uint32_t MIN_REC_MS = 1000;
  bool     btnWasDown  = false;
  uint32_t btnDownAt   = 0;

  // Set when the card stops accepting data, so the take ends as a failure
  // instead of finishing as a short file that looks fine.
  bool cardFailed = false;

  auto drain = [&](TickType_t wait) -> bool {
    size_t got = 0;
    void* item = xRingbufferReceive(ctx.ring, &got, wait);
    if (!item) return false;
    int16_t* sp = (int16_t*)item;
    int ns = got / 2;
    for (int i = 0; i < ns; i++) { int a = abs(sp[i]); if (a > recPeak) recPeak = a; }
    size_t written = f.write((uint8_t*)item, got);
    vRingbufferReturnItem(ctx.ring, item);
    // A short write means the card is full, locked, or falling off the bus.
    // Retrying cannot help, so count it and let the loop wind the take up.
    // Ask the VFS which it was, so the UI can say "SD FULL" rather than a
    // blanket failure — the fix for those is completely different.
    if (written != got) {
      ctx.writeFails++;
      cardFailed = true;
      if (g_lastRecError == REC_ERR_NONE) {
        g_lastRecError = (sdFreeBytes() < 64ULL * 1024ULL) ? REC_ERR_CARD_FULL
                                                          : REC_ERR_CARD_IO;
      }
    }
    totalMono += written;
    return true;
  };

  uint32_t lastUi = 0, lastHdr = 0;
  while (!g_stopRecording && !cardFailed && (millis() - t0 < MAX_REC_MS)) {
    drain(pdMS_TO_TICKS(40));

    uint32_t now = millis();

    // Periodic header refresh: a crash loses at most REC_HDR_EVERY_MS of sizes.
    if (now - lastHdr >= REC_HDR_EVERY_MS) {
      lastHdr = now;
      writeHeader(f, totalMono);
    }

    bool btnDown = (digitalRead(BTN_REC) == LOW);
    if (btnDown && !btnWasDown) {
      btnDownAt  = now;
      btnWasDown = true;
    } else if (!btnDown && btnWasDown) {
      uint32_t held = now - btnDownAt;
      if (held < BTN_LONG_MS && (now - t0) >= MIN_REC_MS) {
        g_stopRecording = true;
      }
      btnWasDown = false;
    }

    if (now - lastUi >= 100) {
      lastUi = now;
      int lvl = (int)((long)recPeak * 152L * 3L / 32767L);
      if (lvl > 152) lvl = 152;
      showRecordingLive(now - t0, lvl);
      recPeak = 0;
    }
  }

  ctx.running = false;
  while (!ctx.finished) drain(pdMS_TO_TICKS(50));
  while (drain(0)) {}

  vRingbufferDeleteWithCaps(ctx.ring);

  // A take that lost chunks to a stalled drain, or that hit a card which
  // stopped accepting writes, is not a clean recording.  Say so on the log —
  // on hardware there is no other way to tell a silent gap from a quiet room.
  if (ctx.dropped || ctx.writeFails) {
    Serial.printf("[Rec] IMPAIRED: %lu chunks dropped (ring full), %lu short SD writes\n",
                  (unsigned long)ctx.dropped, (unsigned long)ctx.writeFails);
  }

  // ── Min-rec threshold ────────────────────────────────────────────────────
  // When minRecSecs() == 0 the feature is off — keep every recording.
  // When > 0, discard recordings shorter than that many seconds.
  // The file is already on disk so we close, remove, flag, and return false.
  uint8_t minSecs = cfg::minRecSecs();
  if (minSecs > 0) {
    const uint32_t minBytes = (uint32_t)minSecs * SAMPLE_RATE * 2;
    if (totalMono < minBytes) {
      f.close();
      SD_MMC.remove(path);
      g_lastRecTooShort = true;
      Serial.printf("[Rec] discarded (min-rec %us): %lu bytes < %lu min\n",
                    (unsigned)minSecs,
                    (unsigned long)totalMono,
                    (unsigned long)minBytes);
      return false;
    }
  }

  // The header still has to be rewritten even on the failure path: the file is
  // on the card, and repairWavHeaders() would otherwise have to guess its
  // length from the file size at next boot.
  writeHeader(f, totalMono);
  f.close();

  lastRecNum = num;

  // The note becomes visible HERE, when the audio is on the card — not when
  // someone later picks a tag for it.  It used to be added to index.csv only by
  // saveTag() at the tag screen, so leaving that screen any other way (long
  // press, reset) left a full recording orphaned on the SD card: invisible in
  // the list, unreachable by the phone, and its number handed to the next take.
  // The tag is optional metadata that the phone can fill in later.
  indexNewNote(num);
  Serial.printf("[Rec] done: %lu bytes (indexed as note_%03d)\n",
                (unsigned long)totalMono, num);

  // A card that stopped accepting writes leaves a truncated WAV behind.  It
  // stays indexed — the take has a hole in it but it is a real recording — and
  // record() reports failure so the UI does not claim it saved cleanly.
  if (cardFailed) return false;
  return totalMono > 1000;
}

// ---------------------------------------------------------------------------
// Always-on capture
// ---------------------------------------------------------------------------
//
// The decision — which frames to keep and where a note ends — lives entirely in
// Segmenter, which is pure and host-tested. This is the plumbing around it.
//
// The frame grid is the load-bearing detail. The ring hands back 4 KB chunks
// (128 ms), which is not a multiple of the 100 ms VAD frame, so samples are
// accumulated and the decision is taken on frame boundaries. Dropped frames are
// never written: on a typical day most of the wall clock is silence, and
// writing that is what drains the battery.

static const int AO_FRAME_SAMPLES = SAMPLE_RATE / 10;   // 1600 = 100 ms
static const int AO_FRAME_BYTES   = AO_FRAME_SAMPLES * 2;
static const int AO_PRE_ROLL      = 4;                  // 400 ms of audio

static int16_t s_aoFrame[AO_FRAME_SAMPLES];
static int16_t s_aoOut[AO_FRAME_SAMPLES];
static int16_t s_aoPre[AO_PRE_ROLL][AO_FRAME_SAMPLES];
static int     s_aoPreFill = 0;

// Live state, so the exit path can close an open note from anywhere.
static File            s_aoFile;
static volatile bool   s_aoOpen = false;
static volatile int    s_aoLastNum = 0;
static volatile uint32_t s_aoBytes = 0;
static volatile bool   s_aoStop = false;
static RecError        s_aoError = REC_ERR_NONE;
AlwaysOnStats g_aoStats;
static RecCtx s_aoCtx{};
static Segmenter s_aoSegmenter;
static int s_aoFrameFill = 0, s_aoPeak = 0;
static uint32_t s_aoStartMs = 0, s_aoPreviousClock = 240;

static void aoCloseNote() {
  if (!s_aoOpen) return;
  s_aoOpen = false;
  if (!writeHeader(s_aoFile, s_aoBytes)) s_aoError = REC_ERR_CARD_IO;
  s_aoFile.close();
  if (s_aoBytes > 1000) {
    indexNewNote(s_aoLastNum);
    lastRecNum = s_aoLastNum;
    Serial.printf("[AO] note_%03d closed: %lu bytes\n", s_aoLastNum, (unsigned long)s_aoBytes);
    g_aoStats.notes++;
  } else {
    char junk[64];
    snprintf(junk, sizeof(junk), "%s/note_%03d.wav", NOTES_DIR, s_aoLastNum);
    SD_MMC.remove(junk);
    Serial.printf("[AO] note_%03d discarded: %lu bytes\n", s_aoLastNum, (unsigned long)s_aoBytes);
  }
  g_aoStats.recording = 0;
  s_aoBytes = 0;
}

static bool aoOpenNote() {
  uint32_t seed = 1;
  for (int i = 0; i < (int)noteIndex.size(); i++) {
    if ((uint32_t)noteIndex[i].num >= seed) seed = (uint32_t)noteIndex[i].num + 1;
  }
  const int num = cfg::claimNoteNumber(seed);
  char path[64];
  snprintf(path, sizeof(path), "%s/note_%03d.wav", NOTES_DIR, num);
  s_aoFile = SD_MMC.open(path, FILE_WRITE);
  if (!s_aoFile) {
    s_aoError = (sdFreeBytes() < 64ULL * 1024ULL) ? REC_ERR_CARD_FULL : REC_ERR_CARD_IO;
    return false;
  }
  s_aoLastNum = num;
  s_aoBytes = 0;
  if (!writeHeader(s_aoFile, 0)) {
    s_aoFile.close();
    s_aoError = REC_ERR_CARD_IO;
    return false;
  }
  // Snapshot context at the actual captured segment's start, not at the later
  // file-finalization event, for always-on segments too.
  {
    time_t nowSec = time(nullptr);
    const bool clockTrusted = timeReady && nowSec > 1700000000;
    uint32_t startUnix = clockTrusted ? (uint32_t)nowSec : 0;
    ctxstore::snapshotToNote(num, startUnix, clockTrusted);
  }
  s_aoOpen = true;
  g_aoStats.recording = 1;
  Serial.printf("[AO] note_%03d open\n", num);
  return true;
}

void alwaysOnRequestStop() { s_aoStop = true; }
bool alwaysOnRunning()     { return g_aoStats.running; }
bool alwaysOnRecording()   { return g_aoStats.recording; }

bool alwaysOnBegin() {
  if (alwaysOnRunning()) return true;
  s_aoPreviousClock = getCpuFrequencyMhz();
  setCpuFrequencyMhz(80);
  g_lastRecError = REC_ERR_NONE;
  s_aoError = REC_ERR_NONE;
  s_aoPreFill = 0;
  s_aoStop = false;
  memset((void*)&g_aoStats, 0, sizeof(g_aoStats));
  g_aoStats.running = 1;

  RecCtx& ctx = s_aoCtx;
  ctx.ring = xRingbufferCreateWithCaps(REC_RING_LEN, RINGBUF_TYPE_BYTEBUF, MALLOC_CAP_SPIRAM);
  if (!ctx.ring) {
    g_aoStats.running = 0;
    setCpuFrequencyMhz(s_aoPreviousClock);
    return false;
  }
  ctx.running = true; ctx.finished = false; ctx.dropped = 0; ctx.writeFails = 0;
  ctx.ready = false;
  ctx.failed = false;
  ctx.ready = ctx.failed = false;

  TaskHandle_t producer = NULL;
  if (xTaskCreatePinnedToCore(recProducerTask, "recprod", 6144, &ctx, 6, &producer, 0) != pdPASS) {
    vRingbufferDeleteWithCaps(ctx.ring);
    ctx.ring = nullptr;
    g_aoStats.running = 0;
    setCpuFrequencyMhz(s_aoPreviousClock);
    return false;
  }
  s_aoSegmenter.reset();
  while (!ctx.ready) vTaskDelay(pdMS_TO_TICKS(1));
  if (ctx.failed) {
    s_aoError = REC_ERR_CARD_IO;
    alwaysOnFinish();
    return false;
  }
  s_aoFrameFill = s_aoPeak = 0;
  s_aoStartMs = millis();
  return true;
}

bool alwaysOnPoll() {
  if (!alwaysOnRunning() || s_aoError != REC_ERR_NONE) return false;
  RecCtx& ctx = s_aoCtx;
  Segmenter& seg = s_aoSegmenter;
  int& frameFill = s_aoFrameFill;
  int& peak = s_aoPeak;
    size_t got = 0;
    void* item = xRingbufferReceiveUpTo(ctx.ring, &got, 0, AO_FRAME_BYTES);
    if (!item) return false;
    const int16_t* sp = (const int16_t*)item;
    const int ns = got / 2;
    int used = 0;
    while (used < ns) {
      const int take = min(AO_FRAME_SAMPLES - frameFill, ns - used);
      memcpy(&s_aoFrame[frameFill], sp + used, take * 2);
      for (int i = 0; i < take; i++) { int a = abs(sp[used + i]); if (a > peak) peak = a; }
      frameFill += take;
      used += take;
      if (frameFill < AO_FRAME_SAMPLES) continue;

      for (int i = 0; i < AO_FRAME_SAMPLES; i++) s_aoOut[i] = s_aoFrame[i];
      int level = (int)((long)peak * 152L * 3L / 32767L);
      if (level > 152) level = 152;
      g_aoStats.level = level;

      bool keep = false;
      Segmenter::Event ev = seg.push(level, keep);

      if (ev == Segmenter::EV_SEGMENT_OPEN) {
        if (!aoOpenNote()) break;
        for (int i = 0; i < s_aoPreFill; i++) {
          size_t written = s_aoFile.write((uint8_t*)s_aoPre[i], AO_FRAME_BYTES);
          s_aoBytes += written;
          if (written != (size_t)AO_FRAME_BYTES) {
            s_aoError = REC_ERR_CARD_IO;
            break;
          }
        }
        s_aoPreFill = 0;
      } else if (ev == Segmenter::EV_SEGMENT_LAST) {
        aoCloseNote();
      }

      if (keep && s_aoOpen && s_aoError == REC_ERR_NONE) {
        size_t written = s_aoFile.write((uint8_t*)s_aoOut, AO_FRAME_BYTES);
        s_aoBytes += written;
        if (written != (size_t)AO_FRAME_BYTES) {
          s_aoError = (sdFreeBytes() < 64ULL * 1024ULL) ? REC_ERR_CARD_FULL : REC_ERR_CARD_IO;
        }
      }

      if (s_aoPreFill == AO_PRE_ROLL)
        memmove(s_aoPre[0], s_aoPre[1], (AO_PRE_ROLL - 1) * sizeof(s_aoPre[0]));
      memcpy(s_aoPre[s_aoPreFill < AO_PRE_ROLL ? s_aoPreFill : AO_PRE_ROLL - 1],
             s_aoOut, sizeof(s_aoOut));
      if (s_aoPreFill < AO_PRE_ROLL) s_aoPreFill++;

      frameFill = 0;
      peak = 0;
      g_aoStats.keptBytes = s_aoBytes;
    }
    vRingbufferReturnItem(ctx.ring, item);
    g_aoStats.droppedFrames = ctx.dropped;
    g_lastRecError = s_aoError;

    g_aoStats.seconds = (millis() - s_aoStartMs) / 1000;
    return true;
}

bool alwaysOnFinish() {
  if (!alwaysOnRunning()) return g_lastRecError == REC_ERR_NONE;
  RecCtx& ctx = s_aoCtx;
  ctx.running = false;
  while (!ctx.finished) vTaskDelay(pdMS_TO_TICKS(5));
  while (alwaysOnPoll()) {}
  if (s_aoOpen && s_aoFrameFill && s_aoError == REC_ERR_NONE) {
    size_t bytes = s_aoFrameFill * sizeof(int16_t);
    size_t written = s_aoFile.write((uint8_t*)s_aoFrame, bytes);
    s_aoBytes += written;
    if (written != bytes) s_aoError = REC_ERR_CARD_IO;
  }
  vRingbufferDeleteWithCaps(ctx.ring);
  ctx.ring = nullptr;
  aoCloseNote();
  g_aoStats.running = 0;
  g_lastRecError = s_aoError;
  setCpuFrequencyMhz(s_aoPreviousClock);
  Serial.printf("[AO] stopped: %us %u notes %u drops err=%d\n", (unsigned)g_aoStats.seconds,
                (unsigned)g_aoStats.notes, (unsigned)ctx.dropped, (int)s_aoError);
  return s_aoError == REC_ERR_NONE;
}

// Blocking wrapper retained solely for the existing opt-in diagnostic sweep.
bool recordAlways(uint32_t maxDurationMs) {
  if (!alwaysOnBegin()) return false;
  while (!s_aoStop && s_aoError == REC_ERR_NONE &&
         (!maxDurationMs || millis() - s_aoStartMs < maxDurationMs)) {
    if (digitalRead(BTN_REC) == LOW || digitalRead(BTN_PWR) == LOW) break;
    alwaysOnPoll();
    delay(1);
  }
  return alwaysOnFinish();
}

// Boot repair: a power cut mid-recording leaves the RIFF/data sizes stale (or
// the header never written at all).  Walk /notes and rewrite the header of any
// WAV whose declared sizes disagree with the actual file length.  Cheap: one
// 44-byte read per note, a write only for the broken ones.
int repairWavHeaders() {
  int fixed = 0;
  File dir = SD_MMC.open(NOTES_DIR);
  if (!dir || !dir.isDirectory()) return 0;

  for (File e = dir.openNextFile(); e; e = dir.openNextFile()) {
    String name = e.name();
    e.close();
    int slash = name.lastIndexOf('/');
    String base = slash >= 0 ? name.substring(slash + 1) : name;
    if (!base.endsWith(".wav")) continue;
    String path = slash >= 0 ? name : String(NOTES_DIR) + "/" + base;

    File f = SD_MMC.open(path.c_str(), "r+");
    if (!f) continue;
    uint32_t size = (uint32_t)f.size();
    uint8_t onDisk[44], hdr[44];
    if (size >= 44 && f.read(onDisk, 44) == 44 && wavHeaderFix(onDisk, size, hdr)) {
      f.seek(0);
      if (f.write(hdr, 44) == 44) {
        f.flush();
        fixed++;
        Serial.printf("[Rec] header repaired: %s (%lu bytes)\n",
                      path.c_str(), (unsigned long)size);
      }
    }
    f.close();
  }
  dir.close();
  return fixed;
}

// Walk RIFF sub-chunks to find the real PCM data offset.
// Falls back to 44 if the file doesn't look like a valid RIFF WAV.
static uint32_t wavDataOffset(File& f) {
  uint8_t id[4]; uint32_t sz;
  f.seek(0);
  if (f.read(id, 4) != 4 || memcmp(id, "RIFF", 4) != 0) return 44;
  f.read((uint8_t*)&sz, 4);
  if (f.read(id, 4) != 4 || memcmp(id, "WAVE", 4) != 0) return 44;
  while (f.available() >= 8) {
    if (f.read(id, 4) != 4) break;
    if (f.read((uint8_t*)&sz, 4) != 4) break;
    if (memcmp(id, "data", 4) == 0) return (uint32_t)f.position();
    uint32_t skip = (sz + 1) & ~1u;
    if (!f.seek(f.position() + skip)) break;
  }
  return 44;
}

bool playWavFile(const char* path) {
  if (alwaysOnRunning()) { showError("USE STANDBY"); return false; }
  File f = SD_MMC.open(path);
  if (!f) return false;
  if (f.size() <= 44) { f.close(); return false; }

  uint32_t dataOffset = wavDataOffset(f);
  f.seek(dataOffset);

  const int monoBytes = 1024;
  uint8_t* monoBuf   = (uint8_t*)heap_caps_malloc(monoBytes,     MALLOC_CAP_8BIT);
  int16_t* stereoBuf = (int16_t*)heap_caps_malloc(monoBytes * 2, MALLOC_CAP_8BIT);

  if (!monoBuf || !stereoBuf) {
    if (monoBuf)   heap_caps_free(monoBuf);
    if (stereoBuf) heap_caps_free(stereoBuf);
    f.close();
    return false;
  }

  audioPlaying = true;
  stopPlayback = false;

  noteBuddySoundSetEnabled(false);

  // Re-open the codec path after recording. The I2S DMA clock can be in a
  // degraded state after record() exits. audio_play_init() re-opens both
  // handles (idempotent) and restores sample-rate/channel config.
  audio_play_init();
  delay(20);
  audio_playback_set_vol(85);

  while (f.available() && !stopPlayback) {
    int readBytes = f.read(monoBuf, monoBytes);
    if (readBytes <= 0) break;
    if (readBytes & 1) readBytes--;

    int samples = readBytes / 2;
    int16_t* mono = (int16_t*)monoBuf;
    for (int i = 0; i < samples; i++) {
      int16_t s = mono[i];
      stereoBuf[i * 2 + 0] = s;
      stereoBuf[i * 2 + 1] = s;
    }
    audio_playback_write((void*)stereoBuf, (uint32_t)(samples * 2 * sizeof(int16_t)));

    if (digitalRead(BTN_REC) == LOW) {
      delay(20);
      if (digitalRead(BTN_REC) == LOW) {
        while (digitalRead(BTN_REC) == LOW) delay(5);
        stopPlayback = true;
      }
    }
  }

  audio_playback_set_vol(0);

  // noteBuddySoundSetEnabled(true) only flips the flag, does NOT restore the volume
  // register. Explicitly set vol so UI sounds work immediately after playback.
  noteBuddySoundSetEnabled(true);
  if (noteBuddySoundIsEnabled()) audio_playback_set_vol(75);

  heap_caps_free(monoBuf);
  heap_caps_free(stereoBuf);
  f.close();

  audioPlaying = false;
  stopPlayback = false;
  return true;
}
