#include "segmenter.h"

#include <string.h>

namespace {
constexpr int kFrameMs = 100;
int framesOf(long ms) {
  int n = (int)(ms / kFrameMs);
  return n < 0 ? 0 : n;
}
}  // namespace

void Segmenter::reset() {
  preRollFrames_ = framesOf(cfg_.preRollMs);
  keepFrames_ = framesOf(cfg_.pauseKeepMs);
  splitFrames_ = framesOf(cfg_.splitMs);
  if (preRollFrames_ > kMaxPreRoll) preRollFrames_ = kMaxPreRoll;

  ringLen_ = 0;
  ringHead_ = 0;
  above_ = 0;
  silence_ = 0;
  open_ = false;
  pendingOpen_ = false;
  written_ = 0;
  dropped_ = 0;
  closed_ = 0;
}

void Segmenter::pushRing(int level) {
  ring_[ringHead_] = level;
  ringHead_ = (ringHead_ + 1) % kMaxPreRoll;
  if (ringLen_ < kMaxPreRoll) ringLen_++;
}

/**
 * The levels of the frames preceding the detected onset, staged when a note
 * opened. The caller writes them before the current frame so the note starts at
 * the first word rather than a fifth of a second late.
 */
int Segmenter::preRoll(int* out, int max) const {
  const int n = pendingPreLen_ < max ? pendingPreLen_ : max;
  for (int i = 0; i < n; i++) out[i] = pendingPre_[i];
  return n;
}
void Segmenter::stagePreRoll() {
  pendingPreLen_ = 0;
  if (preRollFrames_ <= 0 || ringLen_ <= 0) return;
  const int start = (ringHead_ - ringLen_ + kMaxPreRoll * 2) % kMaxPreRoll;
  const int n = preRollFrames_ < ringLen_ ? preRollFrames_ : ringLen_;
  const int from = ringLen_ - n;
  for (int i = 0; i < n; i++) pendingPre_[pendingPreLen_++] = ring_[(start + from + i) % kMaxPreRoll];
}
Segmenter::Event Segmenter::push(int level, bool& keep) {
  const bool loud = level >= cfg_.speechLevel;
  above_ = loud ? above_ + 1 : 0;
  keep = false;

  if (loud) {
    silence_ = 0;
    if (!open_ && above_ >= cfg_.debounceFrames) {
      open_ = true;
      pendingOpen_ = true;
      // The debounce frames are already behind us and are part of the onset.
      // Stage the frames before them for the caller to write.
      stagePreRoll();
      written_ += pendingPreLen_;
    }
    keep = open_;
  } else {
    silence_++;
    if (open_ && silence_ <= keepFrames_) keep = true;
  }

  // Every offered frame goes into the rolling window, kept or not: the
  // pre-roll comes from the silence immediately before an onset, so a window
  // that only recorded kept frames would be empty exactly when it is needed.
  pushRing(level);
  if (keep) written_++; else dropped_++;

  if (open_ && splitFrames_ > 0 && silence_ >= splitFrames_) {
    open_ = false;
    closed_++;
    return EV_SEGMENT_LAST;
  }

  if (pendingOpen_) {
    pendingOpen_ = false;
    return EV_SEGMENT_OPEN;
  }
  return EV_NONE;
}
