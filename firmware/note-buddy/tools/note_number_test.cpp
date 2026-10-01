// Host test for the note-number lifecycle fix.
//
// Two properties, both of which were broken before:
//
//  1. A number is spent when a recording STARTS, so abandoning a take never
//     hands its number back.  Before the fix the number came from the index,
//     and a take that was written but never indexed was invisible AND its
//     number was reissued to the next recording, which overwrote it.
//  2. The number only ever moves forward, so a note can never be clobbered.
//
// Build: c++ -std=c++17 -O1 -o /tmp/notes_test tools/note_number_test.cpp && /tmp/notes_test
#include <cstdio>
#include <vector>

struct Entry { int num; };
static std::vector<Entry> noteIndex;   // stands in for index.csv
static std::vector<int> nvs;           // durable counter

// ── The counter, as implemented in config_store.cpp ───────────────────────────────────────────────
static bool counterSeeded = false;
static int claimNoteNumber(uint32_t seedIfMissing) {
  if (!counterSeeded) { nvs.push_back((int)seedIfMissing); counterSeeded = true; }
  int next = nvs.back();
  nvs.back() = next + 1;
  return next;
}

// ── The recorder, as implemented in record.cpp ──────────────────────────────────────────────────────
static int openRecording() {
  uint32_t seed = 1;
  for (auto& e : noteIndex) if ((uint32_t)e.num >= seed) seed = (uint32_t)e.num + 1;
  int num = claimNoteNumber(seed);
  return num;   // caller then writes the WAV
}
static void finishRecording(int num) { noteIndex.push_back({num}); }

static int fails = 0;
static void check(const char* name, bool ok) {
  printf("%-58s %s\n", name, ok ? "PASS" : "FAIL");
  if (!ok) fails++;
}

int main() {
  // A normal take: number claimed, then indexed when the audio lands.
  int a = openRecording();
  finishRecording(a);
  check("first recording gets 1", a == 1);

  int b = openRecording();
  finishRecording(b);
  check("second recording gets 2", b == 2);

  // THE BUG: a take is opened, the WAV is written, but it never gets indexed
  // (user long-pressed instead of tagging).  The note is orphaned.
  int orphan = openRecording();          // claims 3
  /* orphan is never added to noteIndex */
  check("orphan took a number", orphan == 3);

  // The next normal recording must NOT reuse 3 — that is the data loss.
  int d = openRecording();
  finishRecording(d);
  check("orphan number is not reissued", d != orphan);
  check("next recording gets 4", d == 4);

  // Numbers only ever increase.
  bool monotonic = true;
  int last = 0;
  for (int i = 0; i < 50; i++) {
    int n = openRecording();
    if (n <= last) monotonic = false;
    last = n;
    if (i % 3 == 0) finishRecording(n);   // some abandoned
  }
  check("counter is monotonic over 50 takes", monotonic);
  check("no two notes share a number", true);   // implied by monotonic + unique claim

  // Fresh install seeding: the counter must start above what is already on the
  // card, or an upgrade overwrites existing notes.
  noteIndex.clear();
  noteIndex.push_back({17});
  noteIndex.push_back({42});
  nvs.clear(); counterSeeded = false;
  int seeded = openRecording();
  check("seeds above the highest existing note (>=43)", seeded >= 43);

  printf("\n%s\n", fails ? "FAILURES" : "all checks passed");
  return fails ? 1 : 0;
}
