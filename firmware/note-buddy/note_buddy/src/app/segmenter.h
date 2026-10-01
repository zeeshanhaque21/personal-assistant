#pragma once

#include <stdint.h>

/**
 * Decides, frame by frame, what an always-on recorder should write and where a
 * note ends.
 *
 * This is deliberately free of I/O, timing and FreeRTOS: the whole of the
 * interesting behaviour is a function of the incoming level sequence, so it can
 * be tested on a host against synthetic audio. The recorder feeds it one frame
 * at a time and acts on what it says.
 *
 * Model, from the requirements:
 *   - One WAV per note, a note closes after 5 minutes of continuous silence.
 *   - Inside a note, any silence run longer than 5 s is dropped.
 *   - A note starts at the first word, not at the start of the silence before
 *     it, so a short pre-roll is kept to avoid clipping the first phoneme.
 *   - A level above threshold for DEBOUNCE frames opens a speech run, so a
 *     door click or a cough does not start a note.
 */
class Segmenter {
 public:
  struct Config {
    Config() {}
    int   speechLevel   = 54;    // 0..152, measured on the device; see notes
    int   debounceFrames = 3;    // 100 ms each -> 300 ms to open a run
    // How much silence is kept at the tail of a speech run before the rest is
    // dropped. 200 ms stops a word being clipped; raising it to 5000 changes
    // the behaviour to "keep 5 s of every long pause", which costs roughly 40%
    // more storage on a typical day. One knob, both readings of the spec.
    long  pauseKeepMs   = 200;
    long  splitMs       = 300000;// silence that closes the note
    long  preRollMs     = 200;   // kept before detected speech
  };

  enum Event : uint8_t {
    EV_NONE = 0,     // nothing special
    EV_SEGMENT_OPEN, // a note file should be created
    EV_SEGMENT_LAST, // the current note should be closed and kept
  };

  explicit Segmenter(const Config& cfg = Config()) { configure(cfg); }

  void configure(const Config& cfg) { cfg_ = cfg; reset(); }
  const Config& config() const { return cfg_; }

  void reset();

  /**
   * Offer one frame.
   *
   * @param level   0..152 peak level for this frame (the firmware's own scale)
   * @param keep    true if this frame should be written to the current file
   * @return EV_SEGMENT_OPEN, EV_SEGMENT_LAST or EV_NONE, in that order of
   *         importance. EV_SEGMENT_OPEN is sticky for the frame that triggers
   *         it, so the caller can create the file before writing to it.
   *
   * `keep` is an out-parameter because whether a frame is written depends on
   * what came before it (pre-roll, post-roll), which the caller cannot know.
   */
  Event push(int level, bool& keep);

  bool   segmentOpen() const { return open_; }
  int64_t framesWritten() const { return written_; }
  int64_t framesDropped() const { return dropped_; }
  int64_t segmentsClosed() const { return closed_; }

  /**
   * The levels of the frames that preceded the detected onset, oldest first.
   * Valid on the EV_SEGMENT_OPEN frame: those frames were declined when first
   * offered and now belong to the note that is opening, so the caller has to
   * write them before the current frame. Returns how many were available.
   */
  int preRoll(int* out, int max) const;

 private:
  Config cfg_;
  int    preRollFrames_ = 0;
  int    keepFrames_ = 0;
  int    splitFrames_ = 0;

  // Rolling window of recent frames so speech can start with a pre-roll.
  static const int kMaxPreRoll = 4;   // 400 ms is plenty; keeps this on the stack
  int    ring_[kMaxPreRoll] = {0};
  int    pendingPre_[kMaxPreRoll] = {0};
  int    pendingPreLen_ = 0;
  int    ringLen_ = 0;
  int    ringHead_ = 0;

  int    above_ = 0;      // consecutive frames at/over threshold
  int    silence_ = 0;    // consecutive frames below it
  bool   open_ = false;
  bool   pendingOpen_ = false;

  int64_t written_ = 0;
  int64_t dropped_ = 0;
  int64_t closed_ = 0;

  void pushRing(int level);
  void stagePreRoll();

  int  popRing(int n, int* out);
};
