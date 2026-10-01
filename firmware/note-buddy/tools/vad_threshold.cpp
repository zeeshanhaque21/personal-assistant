// Choose the VAD threshold using the two populations we actually have.
//
// The pooled histogram hides everything: note_032 is 21 minutes of a room with
// nobody in it, the other 29 are people talking. Mixing them gives a smooth
// continuum with no obvious gap. Separated, there is a usable one.
//
// A per-frame peak is a weak feature on its own — consonants and inter-word
// pauses dip well below speech while room tone sits fairly high. So this
// measures what the firmware will actually do: a frame only counts as speech
// once the level has been above the threshold for DEBOUNCE consecutive frames.
//
//   c++ -std=c++17 -O2 -o /tmp/vadthr tools/vad_threshold.cpp
//   /tmp/vadthr <room_tone.wav> <speech1.wav> [speech2.wav ...]
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

static const int FRAME_MS = 100;
static const int DEBOUNCE = 3;          // 300 ms of sustained level to open a run

static int toLevel(int peak) {
  long l = (long)peak * 152L * 3L / 32767L;
  return (int)(l > 152 ? 152 : l);
}

static std::vector<int> levels(const char* path) {
  FILE* f = fopen(path, "rb");
  if (!f) return {};
  uint8_t hdr[12];
  if (fread(hdr, 1, 12, f) != 12) { fclose(f); return {}; }
  std::vector<int> out;
  int channels = 1, bits = 16, sr = 16000;
  uint8_t chunk[64];
  while (fread(chunk, 1, 8, f) == 8) {
    uint32_t sz = (uint32_t)chunk[4] | ((uint32_t)chunk[5] << 8) |
                  ((uint32_t)chunk[6] << 16) | ((uint32_t)chunk[7] << 24);
    if (!memcmp(chunk, "fmt ", 4)) {
      std::vector<uint8_t> b(sz < 64 ? sz : 64);
      if (fread(b.data(), 1, b.size(), f) != b.size()) break;
      channels = b[2] | (b[3] << 8);
      sr = b[4] | (b[5] << 8) | (b[6] << 16) | (b[7] << 24);
      bits = b[14] | (b[15] << 8);
    } else if (!memcmp(chunk, "data", 4)) {
      if (bits != 16) break;
      std::vector<int16_t> s(sz / 2);
      size_t got = fread(s.data(), 1, sz, f);
      s.resize(got / 2);
      fclose(f);
      if (channels == 2) {
        std::vector<int16_t> m(s.size() / 2);
        for (size_t i = 0; i < m.size(); i++) m[i] = s[i * 2];
        s.swap(m);
      }
      const size_t per = (size_t)(sr * FRAME_MS / 1000);
      for (size_t i = 0; i + per <= s.size(); i += per) {
        int peak = 0;
        for (size_t j = 0; j < per; j++) { int a = abs(s[i + j]); if (a > peak) peak = a; }
        out.push_back(toLevel(peak));
      }
      return out;
    } else if (fseek(f, (long)sz + (sz & 1), SEEK_CUR)) break;
  }
  fclose(f);
  return out;
}

// Fraction of frames that survive the debounce, i.e. belong to a run of at
// least DEBOUNCE consecutive frames at or above thr.
static double kept(const std::vector<int>& lv, int thr) {
  if (lv.empty()) return 0;
  std::vector<char> run(lv.size(), 0);
  int n = 0;
  for (size_t i = 0; i + DEBOUNCE <= lv.size(); i++) {
    bool ok = true;
    for (int k = 0; k < DEBOUNCE; k++) if (lv[i + k] < thr) { ok = false; break; }
    if (ok) for (int k = 0; k < DEBOUNCE; k++) run[i + k] = 1;
  }
  for (char c : run) n += c;
  return (double)n / lv.size();
}

// Longest run of kept frames, in seconds — the longest false "speech" stretch.
static double longestRun(const std::vector<int>& lv, int thr) {
  if (lv.empty()) return 0;
  int best = 0, cur = 0;
  for (size_t i = 0; i < lv.size(); i++) {
    bool ok = true;
    if (i + DEBOUNCE > lv.size()) break;
    for (int k = 0; k < DEBOUNCE; k++) if (lv[i + k] < thr) { ok = false; break; }
    if (ok) { cur = DEBOUNCE; best = std::max(best, cur); } else { cur = 0; }
  }
  return best * FRAME_MS / 1000.0;
}

int main(int argc, char** argv) {
  if (argc < 3) { printf("usage: %s <room.wav> <speech.wav>...\n", argv[0]); return 2; }
  std::vector<int> room = levels(argv[1]);
  std::vector<int> speech;
  for (int a = 2; a < argc; a++) {
    std::vector<int> l = levels(argv[a]);
    speech.insert(speech.end(), l.begin(), l.end());
  }
  if (room.empty() || speech.empty()) { printf("could not read inputs\n"); return 1; }

  printf("room tone : %zu frames (%.0f s)\n", room.size(), room.size() * FRAME_MS / 1000.0);
  printf("speech    : %zu frames (%.0f s)\n\n", speech.size(), speech.size() * FRAME_MS / 1000.0);
  printf("After a %d-frame (%d ms) debounce:\n", DEBOUNCE, DEBOUNCE * FRAME_MS);
  printf("  thr   room kept%   longest false run   speech kept%\n");
  for (int thr = 30; thr <= 90; thr += 6) {
    printf("  %3d   %8.2f%%   %15.1f s   %10.2f%%\n",
           thr, 100.0 * kept(room, thr), longestRun(room, thr), 100.0 * kept(speech, thr));
  }
  printf("\nPick the lowest thr whose room-tone figure is small and whose longest\n"
         "false run is short: a long false run in a 5-minute splitter becomes a\n"
         "spurious note boundary.\n");
  return 0;
}
