// Host tests for the always-on segmenter.
//
// The whole of the behaviour is a function of the level sequence, so this drives
// it with synthetic audio shaped like the real thing: room tone from note_032
// (p50 27) and speech from the real corpus (p50 39, p75 92).
//
// Build: c++ -std=c++17 -O1 -I note_buddy/src/app -o build/segmenter_test note_buddy/src/app/segmenter.cpp tools/segmenter_test.cpp
#include <cstdio>
#include <vector>

#include "segmenter.h"

struct Run {
  int frames;
  int level;
};

// Feed a level sequence, returning the frames the segmenter said to keep.
static std::vector<int> feed(const std::vector<int>& levels, int* opens, int* closes) {
  Segmenter::Config cfg;                 // defaults: 54 / 3 / 5 s / 5 min / 200 ms
  Segmenter seg(cfg);
  std::vector<int> kept;
  *opens = *closes = 0;
  for (int lvl : levels) {
    bool keep = false;
    Segmenter::Event ev = seg.push(lvl, keep);
    if (ev == Segmenter::EV_SEGMENT_OPEN) (*opens)++;
    if (ev == Segmenter::EV_SEGMENT_LAST) (*closes)++;
    if (keep) kept.push_back(lvl);
  }
  return kept;
}

static std::vector<int> seq(std::initializer_list<Run> runs) {
  std::vector<int> v;
  for (const Run& r : runs) for (int i = 0; i < r.frames; i++) v.push_back(r.level);
  return v;
}

static int fails = 0;
static void check(const char* name, bool ok, const char* detail = "") {
  printf("%-58s %s%s\n", name, ok ? "PASS" : "FAIL", ok ? "" : detail);
  if (!ok) fails++;
}

int main() {
  // ── 1. Room tone alone writes nothing ──────────────────────────────────────
  {
    auto lv = seq({{3000, 27}});          // 5 min of p50 room tone
    int o, c;
    auto kept = feed(lv, &o, &c);
    check("5 min of room tone writes nothing", kept.empty());
    check("5 min of room tone opens no segment", o == 0);
    check("5 min of room tone closes no segment", c == 0);
  }

  // ── 2. Loud noise does not open a note ────────────────────────────────────
  {
    // One 200 ms burst: over threshold, but never for the 300 ms debounce.
    auto lv = seq({{50, 27}, {2, 120}, {50, 27}});
    int o, c;
    auto kept = feed(lv, &o, &c);
    check("a 200 ms burst does not open a note", o == 0 && kept.empty());
  }

  // ── 3. Speech opens a note, with a pre-roll staged for the caller ──────────
  {
    Segmenter seg;
    auto lv = seq({{50, 27}, {20, 120}});   // 5 s room tone, then 2 s speech
    int opens = 0, closes = 0, kept = 0, staged = 0;
    for (int lvl : lv) {
      bool keep = false;
      Segmenter::Event ev = seg.push(lvl, keep);
      if (ev == Segmenter::EV_SEGMENT_OPEN) {
        opens++;
        int pre[4];
        staged = seg.preRoll(pre, 4);      // what the caller would write first
      }
      if (ev == Segmenter::EV_SEGMENT_LAST) closes++;
      if (keep) kept++;
    }
    check("sustained speech opens exactly one note", opens == 1);
    check("nothing is closed", closes == 0);
    check("2 pre-roll frames are staged for the caller", staged == 2);
    check("written = kept + pre-roll", seg.framesWritten() == kept + staged);
  }

  // ── 4. A pause inside a note is dropped, note stays open ──────────────────
  {
    // 2 s speech, 3 s pause, 2 s speech. The default keeps 200 ms of trailing
    // silence, so the gap is dropped but the note continues: a pause is not a
    // reason to start a new note, only 5 minutes of silence is.
    auto lv = seq({{20, 120}, {30, 27}, {20, 120}});
    int o, c;
    auto kept = feed(lv, &o, &c);
    check("a 3 s pause does not split the note", c == 0);
    check("a 3 s pause is not written", kept.size() >= 40 && kept.size() <= 46);
    check("it is still a single note", o == 1);
  }

  // ── 5. The knob really does select between the two readings ──────────────
  {
    // Same audio, pauseKeepMs raised to 5000: now 5 s of the pause is kept.
    Segmenter::Config cfg;
    cfg.pauseKeepMs = 5000;
    Segmenter seg(cfg);
    auto lv = seq({{20, 120}, {200, 27}, {20, 120}});
    int kept = 0;
    for (int lvl : lv) { bool k = false; seg.push(lvl, k); if (k) kept++; }
    // 40 speech + 50 kept silence frames
    check("pauseKeepMs=5000 keeps 5 s of the pause", kept >= 85 && kept <= 95);
  }

  // ── 6. A 20 s pause is dropped by the default ────────────────────────────
  {
    auto lv = seq({{20, 120}, {200, 27}, {20, 120}});
    int o, c;
    auto kept = feed(lv, &o, &c);
    check("a 20 s pause does not close the note", c == 0);
    check("a 20 s pause is not written", kept.size() >= 40 && kept.size() <= 46);
    check("a 20 s pause still yields one note", o == 1);
  }

  // ── 6. Five minutes of silence closes the note ────────────────────────────
  {
    // 5 s speech, 5 min of silence, 5 s speech again -> two notes.
    auto lv = seq({{50, 120}, {3000, 27}, {50, 120}});
    int o, c;
    auto kept = feed(lv, &o, &c);
    check("5 min of silence closes the note", c == 1);
    check("speech after the split opens a new note", o == 2);
  }

  // ── 7. Silence does not create an empty trailing note ─────────────────────
  {
    auto lv = seq({{50, 120}, {3000, 27}});   // speech then 5 min of silence
    int o, c;
    feed(lv, &o, &c);
    check("a split with no following speech still makes exactly one note", o == 1);
  }

  // ── 8. Counters ───────────────────────────────────────────────────────────
  {
    Segmenter seg;
    int keptFrames = 0, staged = 0;
    auto lv = seq({{100, 120}, {400, 27}, {100, 120}});
    for (int lvl : lv) {
      bool keep = false;
      if (seg.push(lvl, keep) == Segmenter::EV_SEGMENT_OPEN) {
        int pre[4];
        staged = seg.preRoll(pre, 4);
      }
      if (keep) keptFrames++;
    }
    // The caller writes the staged pre-roll plus every frame it was told to
    // keep, and that must equal what the segmenter believes it wrote.
    check("written = frames kept + pre-roll staged",
          seg.framesWritten() == keptFrames + staged);
    // written + dropped EXCEEDS the input count, and that is correct: a
    // pre-roll frame is declined when first offered and written later, so it is
    // counted once each way. What must hold is that no frame is lost.
    check("written + dropped covers every frame offered",
          seg.framesWritten() + seg.framesDropped() >= (int64_t)lv.size());
  }

  printf("\n%s\n", fails ? "FAILURES" : "all checks passed");
  return fails ? 1 : 0;
}
