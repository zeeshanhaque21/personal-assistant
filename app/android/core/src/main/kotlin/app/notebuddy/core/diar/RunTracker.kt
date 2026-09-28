/*
 * Incremental speaker-run extraction for a diarization stream that cannot retain its steps.
 *
 * [Diarizer.runsFromSteps] needs every frame's probability at once (a `numFrames x 8` array per step, i.e.
 * O(duration)); this keeps O(#runs) state instead, which is what lets a multi-hour run produce speaker runs at
 * all. Same rule as the reference: a speaker is active where `sigmoid(logit) > [THRESHOLD]`, and two active runs
 * of one speaker merge when the gap between them is at most [MERGE_GAP_S]. The reference decides that by looking
 * ahead `mergeFrames` from the last active frame; here the equivalent decision is made the moment a frame is
 * `mergeFrames + 1` past the last active frame. Emitted in `runsFromSteps` order (speaker, then start frame).
 *
 * Moved out of the debug probe so production and the probe share one implementation; the probe cross-checks it
 * against `runsFromSteps` on the same steps (`extractorAgrees`).
 */
package app.notebuddy.core.diar

class RunTracker(
  private val threshold: Float = THRESHOLD,
  private val mergeGapS: Double = MERGE_GAP_S,
) {
  private val speakers = Nemotron3Diarizer.NUM_SPEAKERS
  private val mergeFrames = (mergeGapS * MelFrontend.SAMPLE_RATE / MelFrontend.HOP).toInt()
  private val start = IntArray(speakers) { -1 }
  private val lastActive = IntArray(speakers) { -1 }
  private val runs = mutableListOf<SpeakerRun>()

  /** Last frame index fed, exclusive; the stream's frame count so far. */
  var frames = 0
    private set

  fun feed(step: Step) {
    for (f in 0 until step.numFrames) {
      val frame = step.firstFrame + f
      val at = f * speakers
      for (sp in 0 until speakers) {
        // The gap test comes first and applies whether or not this frame is active: `runsFromSteps` decides at
        // the first inactive frame, looking ahead `mergeFrames`, so an active frame at
        // `lastActive + mergeFrames + 1` starts a NEW run instead of extending the old one.
        if (start[sp] >= 0 && frame - lastActive[sp] > mergeFrames) close(sp)
        if (SpeakerCache.sigmoid(step.logits[at + sp]) > threshold) {
          if (start[sp] < 0) start[sp] = frame
          lastActive[sp] = frame
        }
      }
      frames = maxOf(frames, frame + 1)
    }
  }

  private fun close(sp: Int) {
    runs += SpeakerRun(sp, start[sp], lastActive[sp] + 1)
    start[sp] = -1
    lastActive[sp] = -1
  }

  /** Closes the trailing run of every speaker, then returns the runs in `runsFromSteps` order. */
  fun finish(): List<SpeakerRun> {
    for (sp in 0 until speakers) if (start[sp] >= 0) close(sp)
    return runs.sortedWith(compareBy({ it.speaker }, { it.startFrame }))
  }

  companion object {
    /** Must match `Diarizer`'s private defaults; the probe cross-checks this via `extractorAgrees`. */
    const val THRESHOLD = 0.5f
    const val MERGE_GAP_S = 0.3
  }
}
