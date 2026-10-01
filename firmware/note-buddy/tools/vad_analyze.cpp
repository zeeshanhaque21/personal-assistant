// Measure speech/silence separation from real recordings, so the always-on VAD
// threshold comes from data instead of a guess.
//
// Mirrors the firmware's own frame maths: the recorder computes recPeak as the
// max |sample| over a 100 ms window and maps it to a 0..152 level, so the
// analysis here uses the same 100 ms frames and the same mapping.
//
// Build:  c++ -std=c++17 -O2 -o /tmp/vad tools/vad_analyze.cpp
// Usage:  /tmp/vad note_001.wav [note_002.wav ...]
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

static const int FRAME_MS = 100;      // matches REC_UI_INTERVAL_MS in firmware
static const int SR = 16000;

// The firmware's level mapping, from record.cpp:
//   lvl = (int)(recPeak * 152L * 3L / 32767L), clamped to 152
static int toLevel(int peak) {
  long l = (long)peak * 152L * 3L / 32767L;
  if (l > 152) l = 152;
  return (int)l;
}

struct Wav {
  std::vector<int16_t> samples;
  int sampleRate = SR;
};

static bool readWav(const char* path, Wav& out) {
  FILE* f = fopen(path, "rb");
  if (!f) return false;
  uint8_t hdr[12];
  if (fread(hdr, 1, 12, f) != 12) { fclose(f); return false; }
  if (memcmp(hdr, "RIFF", 4) != 0 || memcmp(hdr + 8, "WAVE", 4) != 0) { fclose(f); return false; }

  int channels = 1, bits = 16;
  bool gotFmt = false;
  uint8_t chunk[64];
  while (fread(chunk, 1, 8, f) == 8) {
    uint32_t sz = (uint32_t)chunk[4] | ((uint32_t)chunk[5] << 8) |
                  ((uint32_t)chunk[6] << 16) | ((uint32_t)chunk[7] << 24);
    if (memcmp(chunk, "fmt ", 4) == 0) {
      std::vector<uint8_t> fmt(sz);
      if (fread(fmt.data(), 1, sz, f) != sz) break;
      channels = fmt[2] | (fmt[3] << 8);
      out.sampleRate = fmt[4] | (fmt[5] << 8) | (fmt[6] << 16) | (fmt[7] << 24);
      bits = fmt[14] | (fmt[15] << 8);
      gotFmt = true;
    } else if (memcmp(chunk, "data", 4) == 0) {
      if (!gotFmt || bits != 16) break;
      out.samples.resize(sz / 2);
      size_t got = fread(out.samples.data(), 1, sz, f);
      out.samples.resize(got / 2);
      fclose(f);
      if (channels == 2) {   // downmix to mono
        std::vector<int16_t> m(out.samples.size() / 2);
        for (size_t i = 0; i < m.size(); i++) m[i] = out.samples[i * 2];
        out.samples.swap(m);
      }
      return true;
    } else {
      if (fseek(f, (long)sz + (sz & 1), SEEK_CUR) != 0) break;
    }
  }
  fclose(f);
  return false;
}

// Per-100ms-frame peak, in the firmware's 0..152 level units.
static std::vector<int> frameLevels(const Wav& w) {
  const size_t per = (size_t)(w.sampleRate * FRAME_MS / 1000);
  std::vector<int> levels;
  for (size_t i = 0; i + per <= w.samples.size(); i += per) {
    int peak = 0;
    for (size_t j = 0; j < per; j++) {
      int a = abs(w.samples[i + j]);
      if (a > peak) peak = a;
    }
    levels.push_back(toLevel(peak));
  }
  return levels;
}

int main(int argc, char** argv) {
  if (argc < 2) {
    printf("usage: %s <file.wav> [file.wav ...]\n", argv[0]);
    return 2;
  }

  std::vector<int> all;
  double totalSec = 0;
  int fileCount = 0, failed = 0;

  for (int a = 1; a < argc; a++) {
    Wav w;
    if (!readWav(argv[a], w) || w.samples.empty()) { failed++; continue; }
    std::vector<int> lv = frameLevels(w);
    all.insert(all.end(), lv.begin(), lv.end());
    totalSec += (double)w.samples.size() / w.sampleRate;
    fileCount++;
  }
  if (all.empty()) { printf("no usable WAVs\n"); return 1; }

  printf("Analysed %d file(s), %d unparseable, %.1f s of audio, %zu frames\n\n",
         fileCount, failed, totalSec, all.size());

  std::vector<int> sorted = all;
  std::sort(sorted.begin(), sorted.end());

  auto pct = [&](double p) { return sorted[(size_t)(p * (sorted.size() - 1) + 0.5)]; };
  printf("Frame level distribution (0..152, 100 ms frames)\n");
  printf("  min=%d  p1=%d  p5=%d  p10=%d  p25=%d  p50=%d  p75=%d  p90=%d  p95=%d  p99=%d  max=%d\n\n",
         sorted.front(), pct(0.01), pct(0.05), pct(0.10), pct(0.25), pct(0.50),
         pct(0.75), pct(0.90), pct(0.95), pct(0.99), sorted.back());

  // Histogram, to see whether speech and room noise are actually separable.
  printf("Histogram (16 buckets of ~10 levels)\n");
  for (int b = 0; b < 16; b++) {
    int lo = b * 10, hi = lo + 9;
    int n = 0;
    for (int v : all) if (v >= lo && v <= hi) n++;
    double pctv = 100.0 * n / all.size();
    int bars = (int)(pctv / 2.0);
    printf("  %3d-%3d %6.2f%% %.*s\n", lo, hi, pctv, bars, "");
  }

  // What a candidate threshold would do.
  //
  // Two readings of "trim silence longer than 5 s", because they cost very
  // different amounts of storage:
  //   capped  - keep up to 5 s of each pause, drop only the excess
  //   dropped - remove any pause over 5 s entirely
  // The gap between the two columns is what that choice is worth.
  struct Sweep { int thr; double speech, capped, dropped; };
  std::vector<Sweep> rows;
  for (int thr = 2; thr <= 40; thr += 4) {
    size_t speech = 0, capped = 0, dropped = 0;
    for (size_t i = 0; i < all.size(); ) {
      if (all[i] >= thr) { speech++; capped++; dropped++; i++; continue; }
      size_t j = i;
      while (j < all.size() && all[j] < thr) j++;
      size_t runFrames = j - i;
      size_t runMs = runFrames * FRAME_MS;
      if (runMs <= (size_t)5000) { capped += runFrames; dropped += runFrames; }
      else { capped += (size_t)5000 / FRAME_MS; }   // dropped stays 0 for the run
      i = j;
    }
    double n = (double)all.size();
    rows.push_back({thr, 100.0 * speech / n, 100.0 * capped / n, 100.0 * dropped / n});
  }

  printf("\nThreshold sweep\n");
  printf("  thr   speech%%   keep<=5s   drop>5s    cost of 'drop entirely'\n");
  for (const auto& r : rows) {
    printf("  %3d   %6.2f%%   %7.2f%%   %7.2f%%   %+6.1f pts\n",
           r.thr, r.speech, r.capped, r.dropped, r.capped - r.dropped);
  }
  printf("\n'Speech %%' is the fraction of frames above the threshold. Pick the\n"
         "lowest value that still classifies real speech as speech.\n");
  return 0;
}
