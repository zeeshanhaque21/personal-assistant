// Host test for the recording-screen level meter step machine.
//
// The whole point of the change is that the panel is only driven when the
// picture would actually differ.  Count repaints over a realistic level
// sequence and assert the suppression is real, rather than trusting that the
// code "looks right".
//
// Build:  c++ -std=c++17 -O1 -o /tmp/meter_test tools/meter_step_test.cpp && /tmp/meter_test
#include <cstdio>
#include <vector>

// Mirrors ui.cpp exactly.
static const int METER_STEPS = 6;
static const int METER_HYST  = 6;
static const int METER_R_MIN = 26, METER_R_MAX = 68;
static int meterStep = 0;
static int meterDrawnStep = -1;

static int meterStepFor(int level) {
  const int span = 152 / METER_STEPS;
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

static int arcRadius(int step) {
  return METER_R_MIN + (step * (METER_R_MAX - METER_R_MIN)) / (METER_STEPS - 1);
}

// Drive the sequence and count how often the panel would be refreshed.
static int countRepaints(const std::vector<int>& levels) {
  meterStep = 0; meterDrawnStep = -1;
  int repaints = 0;
  for (int lvl : levels) {
    int step = meterStepFor(lvl);
    if (step == meterDrawnStep) continue;   // nothing differs -> no transition
    meterDrawnStep = step;
    repaints++;
  }
  return repaints;
}

static int fails = 0;
static void check(const char* name, bool ok, const char* detail) {
  printf("%-46s %s%s%s\n", name, ok ? "PASS" : "FAIL", ok ? "" : "  ", ok ? "" : detail);
  if (!ok) fails++;
}

int main() {
  // 1. Radius mapping spans the intended range across METER_STEPS positions.
  check("arc radius at step 0 == METER_R_MIN",
        arcRadius(0) == METER_R_MIN, "");
  check("arc radius at top step == METER_R_MAX",
        arcRadius(METER_STEPS - 1) == METER_R_MAX, "");
  check("arc radius strictly increases with step",
        arcRadius(0) < arcRadius(1) && arcRadius(1) < arcRadius(2) &&
        arcRadius(2) < arcRadius(3) && arcRadius(3) < arcRadius(4) &&
        arcRadius(4) < arcRadius(5), "");
  for (int s = 0; s < METER_STEPS; s++) {
    int r = arcRadius(s);
    if (r < 26 || r > 68) { check("all radii within 26..68", false, "out of range"); break; }
  }

  // 2. Dead room: a constant level must cost exactly one repaint, forever.
  std::vector<int> silent(1000, 0);
  check("1000 silent ticks -> 1 repaint", countRepaints(silent) == 1, "");

  // 3. A level parked exactly on a step boundary must not chatter.  span=25,
  //    so 25 is the boundary between step 0 and step 1.
  std::vector<int> onBoundary;
  for (int i = 0; i < 1000; i++) onBoundary.push_back((i % 2) ? 26 : 25);
  int b = countRepaints(onBoundary);
  check("level oscillating across a boundary stays quiet", b <= 2,
        "chattered every tick");

  // 4. Real speech: the level genuinely swings, so it must actually move.
  std::vector<int> speech;
  for (int i = 0; i < 200; i++) speech.push_back((i * 7) % 153);
  int s = countRepaints(speech);
  check("a swinging level does repaint", s > 1, "meter went dead");

  // 5. The old behaviour repainted on every single tick, so the new count must
  //    be strictly better even under continuous motion.
  printf("\n  speech-like sequence: %d repaints / %zu ticks (%.1f%%)\n",
         s, speech.size(), 100.0 * s / speech.size());
  check("repaints are a strict subset of ticks", s < (int)speech.size(), "");

  printf("\n%s\n", fails ? "FAILURES" : "all checks passed");
  return fails ? 1 : 0;
}
