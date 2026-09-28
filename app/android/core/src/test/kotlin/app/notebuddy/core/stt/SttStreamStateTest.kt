package app.notebuddy.core.stt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The progress fraction drives "Transcribing 42/180 min", so it has to be the audio position the decode loop has
 * reached and nothing else. An earlier version blended the VAD pass into it and read 0.5 the moment decoding began,
 * which reported half an hour done on a 77-minute note that had decoded nothing.
 */
class SttStreamStateTest {

    @Test
    fun progressIsTheDecodedPositionOverTheWholeFile() {
        val s = SttStreamState().apply {
            totalFrames = 4_690_000
            vadDone = true
            offset = 1_172_500
        }

        assertEquals(0.25f, s.progress()!!, 1e-6f)
    }

    @Test
    fun progressIsUnknownUntilTheVadPassIsDone() {
        val s = SttStreamState().apply { totalFrames = 4_690_000; offset = 0 }

        assertNull(s.progress())
    }

    @Test
    fun progressStaysInRangeWhenTheLoopRunsPastTheEnd() {
        val s = SttStreamState().apply {
            totalFrames = 4_690_000
            vadDone = true
            offset = 4_690_000
        }

        assertEquals(1f, s.progress()!!, 1e-6f)
    }
}
