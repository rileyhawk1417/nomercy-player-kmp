// -----------------------------------------------------------------------------
//  Copyright (c) NoMercy Entertainment
//
//  Licensed under the Apache License, Version 2.0. See LICENSE for details.
//
//  SPDX-License-Identifier: Apache-2.0
// -----------------------------------------------------------------------------

package tv.nomercy.player.core.dsp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The rate a visualiser is handed frames, which is the difference between a
// picture that moves and one that steps five times a second.
class AnalysisWindowTest {

    // Pushes `samples` samples and keeps a copy of every frame that came back, so
    // a test can look at what the window actually held.
    private fun frames(window: AnalysisWindow, sampleRate: Int, samples: Int): List<DoubleArray> {
        window.tune(sampleRate)
        val seen: MutableList<DoubleArray> = mutableListOf()
        repeat(samples) { index ->
            window.push(index.toDouble())?.let { seen += it.copyOf() }
        }
        return seen
    }

    @Test
    fun aSecondOfAudioIsSixtyFramesWhateverTheSampleRate() {
        // The defect this exists for: a frame used to be taken only once a full
        // 4096-sample window had arrived, which is 5.4 frames a second on a
        // 22.05kHz podcast and 10.8 on a 44.1kHz album. A visualiser drawn from
        // that steps, and the smoothing constant — a per frame blend — turns
        // into half a second of lag on top. Measured live before the fix: 27
        // frames per 5.0 seconds, 5.38fps.
        val rates: List<Int> = listOf(22_050, 44_100, 48_000, 96_000)

        for (rate in rates) {
            val count: Int = frames(AnalysisWindow(), rate, rate).size
            assertTrue(count in 55..62, "at ${rate}Hz a second gave $count frames")
        }
    }

    @Test
    fun theHopIsTheGapBetweenFramesRatherThanTheWindowLength() {
        // What a frame reports as `deltaMs` has to be the gap: a smoothing
        // constant and a beat detector both integrate it as elapsed time, and
        // reporting the window instead would claim a second passed in a fifth of
        // one.
        val window = AnalysisWindow()
        window.tune(48_000)

        assertEquals(800, window.hopSamples())
        assertTrue(window.hopSamples() < window.size(), "no overlap at ${window.size()}/${window.hopSamples()}")
    }

    @Test
    fun aFrameIsTheLastWindowOfSamplesInOrder() {
        // The ring hides where the oldest sample is. A frame read straight out of
        // it would start mid-signal, which is a waveform style drawing a
        // discontinuity that is not in the music.
        val window = AnalysisWindow(size = 256)
        val seen: List<DoubleArray> = frames(window, 48_000, 256)

        val first: DoubleArray = assertNotNull(seen.firstOrNull(), "no frame")
        assertEquals(256, first.size)
        for (index in first.indices) {
            assertEquals(index.toDouble(), first[index], "sample $index of the window")
        }
    }

    @Test
    fun consecutiveFramesOverlapByTheWindowLessTheHop() {
        // Resolution from the window, rate from the hop. Overlap is what buys
        // both at once, and the shift proves the ring is unwrapped rather than
        // reset — a frame that restarted at the write head would read as a
        // waveform jumping backwards once a frame.
        val window = AnalysisWindow(size = 2_048)
        window.tune(48_000)
        val hop: Int = window.hopSamples()
        val seen: List<DoubleArray> = frames(window, 48_000, window.size() + hop)

        val first: DoubleArray = assertNotNull(seen.getOrNull(0), "no first frame")
        val second: DoubleArray = assertNotNull(seen.getOrNull(1), "no second frame")
        for (index in 0 until window.size() - hop) {
            assertEquals(first[index + hop], second[index], "sample $index of the overlap")
        }
    }

    @Test
    fun aSizeOutsideTheTransformsRangeIsClampedRatherThanRefused() {
        // Asking for more resolution than the transform can do should still draw
        // something, matching how every other control in the audio path treats an
        // out-of-range value.
        val window = AnalysisWindow()

        window.size(1_000)
        assertEquals(1_024, window.size())

        window.size(99_999)
        assertEquals(4_096, window.size())

        window.size(1)
        assertEquals(256, window.size())
    }

    @Test
    fun theWindowSizeIsTheOneTheTransformIsGiven() {
        val window = AnalysisWindow()

        window.size(1_024)

        val frame: DoubleArray = assertNotNull(frames(window, 48_000, 1_024).lastOrNull(), "no frame")
        assertEquals(1_024, frame.size)
    }

    @Test
    fun aHopIsNeverLongerThanTheWindow() {
        // A 256-sample window at 48kHz cannot hop 800 samples — it would leave
        // gaps, and a visualiser missing 70% of the music is worse than one
        // drawing at 187fps.
        val window = AnalysisWindow(size = 256)
        window.tune(48_000)

        assertEquals(256, window.hopSamples())
    }

    @Test
    fun noFrameIsDueBeforeTheHopElapses() {
        val window = AnalysisWindow()
        window.tune(48_000)

        repeat(799) { assertNull(window.push(0.0), "a frame at sample $it of 800") }
        assertNotNull(window.push(0.0), "no frame on the 800th sample")
    }

    @Test
    fun aResetDropsTheAudioThatWasInFlight() {
        // A seek makes the next samples discontinuous with the last. Carrying the
        // old window across it draws the previous track over the first frames of
        // the next one — visible as a visualiser that keeps moving through
        // silence at the start of every track.
        val carried = AnalysisWindow(size = 256)
        val reset = AnalysisWindow(size = 256)
        carried.tune(48_000)
        reset.tune(48_000)

        // Not yet a full window, so these samples are still in flight.
        repeat(200) {
            carried.push(1.0)
            reset.push(1.0)
        }
        reset.reset()

        // Enough silence to complete a window from either state.
        var carriedFrame: DoubleArray? = null
        var resetFrame: DoubleArray? = null
        repeat(256) {
            carriedFrame = carried.push(0.0) ?: carriedFrame
            resetFrame = reset.push(0.0) ?: resetFrame
        }

        val kept: DoubleArray = assertNotNull(carriedFrame, "the window that was not reset produced no frame")
        val dropped: DoubleArray = assertNotNull(resetFrame, "the reset window produced no frame")
        assertTrue(kept.any { it == 1.0 }, "the carried window lost its audio")
        assertTrue(dropped.none { it == 1.0 }, "the reset window kept the old audio")
    }
}
