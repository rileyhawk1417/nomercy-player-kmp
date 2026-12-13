// -----------------------------------------------------------------------------
//  Copyright (c) NoMercy Entertainment
//
//  Licensed under the Apache License, Version 2.0. See LICENSE for details.
//
//  SPDX-License-Identifier: Apache-2.0
// -----------------------------------------------------------------------------

package tv.nomercy.player.core.dsp

import tv.nomercy.player.core.plugins.audio.VisualizationFrame
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// The reducer a visualiser draws from, measured against signals whose answer is
// known.
//
// This is the only way to test this kind of code. A spectrum reducer with its
// bands off by one still returns a frame of the right shape full of plausible
// numbers, and it draws something that looks like a visualiser — just one that
// lights the wrong bar. Feeding it a pure tone and asking which band moved is
// what catches that.
class AudioSpectrumTest {

    private fun tone(hz: Double, samples: Int = FFT_SIZE): DoubleArray =
        DoubleArray(samples) { index -> sin(TAU * hz * index / SAMPLE_RATE) }

    @Test
    fun aBassToneLightsTheBassBandAndNotTheTreble() {
        val frame: VisualizationFrame = AudioSpectrum.analyse(tone(BASS_TONE), SAMPLE_RATE, FRAME_MS, 0.0, null)

        assertTrue(frame.bandEnergies.bass > 0.3, "bass barely moved: ${frame.bandEnergies.bass}")
        assertTrue(
            frame.bandEnergies.treble < frame.bandEnergies.bass * 0.2,
            "an 80Hz tone leaked into treble: ${frame.bandEnergies}",
        )
    }

    @Test
    fun aTrebleToneLightsTheTrebleBand() {
        val frame: VisualizationFrame = AudioSpectrum.analyse(tone(TREBLE_TONE), SAMPLE_RATE, FRAME_MS, 0.0, null)

        assertTrue(
            frame.bandEnergies.treble > frame.bandEnergies.bass,
            "a 10kHz tone did not dominate treble: ${frame.bandEnergies}",
        )
    }

    @Test
    fun thePeakFrequencyIsTheToneThatWasPlayed() {
        // Within one bin's width. Asking for exactness would be asking the
        // transform for resolution it does not have — a 4096-point window at
        // 48kHz resolves to about 12Hz, and the peak lands in one of them.
        val frame: VisualizationFrame = AudioSpectrum.analyse(tone(MID_TONE), SAMPLE_RATE, FRAME_MS, 0.0, null)

        assertTrue(
            abs(frame.peakHz - MID_TONE) < frame.binHz * 1.5,
            "a ${MID_TONE}Hz tone peaked at ${frame.peakHz}Hz, bin width ${frame.binHz}",
        )
    }

    @Test
    fun everyMagnitudeIsInsideTheRangeAVisualiserExpects() {
        // A bar chart bound to these draws off the top of its box otherwise,
        // and a negative one draws downwards. Normalisation is the reducer's
        // job precisely so no consumer has to guess the scale.
        val frame: VisualizationFrame = AudioSpectrum.analyse(tone(MID_TONE), SAMPLE_RATE, FRAME_MS, 0.0, null)

        assertTrue(frame.frequency.all { it in 0.0..1.0 }, "a magnitude escaped 0..1")
        assertTrue(frame.waveform.all { it in -1.0..1.0 }, "a sample escaped -1..1")
        assertTrue(frame.energy in 0.0..1.0, "energy was ${frame.energy}")
    }

    @Test
    fun silenceIsSilentRatherThanNoisy() {
        // A reducer that divides by its own maximum turns an all-zero buffer
        // into either NaN or a full-scale display. Both are what a viewer sees
        // between tracks.
        val frame: VisualizationFrame = AudioSpectrum.analyse(DoubleArray(FFT_SIZE), SAMPLE_RATE, FRAME_MS, 0.0, null)

        assertTrue(frame.frequency.all { it == 0.0 }, "silence produced a spectrum")
        assertEquals(0.0, frame.energy)
        assertEquals(0.0, frame.bandEnergies.bass)
    }

    @Test
    fun aFrameThatCouldNotBeMeasuredReadsAsSilenceRatherThanPoisoningTheNext() {
        // One diverged buffer is enough to fill a window with NaN, and a NaN bin
        // survives the blend: a fifth of the last frame carries into this one, so
        // a single bad buffer leaves every later frame NaN for the rest of the
        // track. Nothing downstream can draw that — coerceIn passes NaN through
        // and every bar fill is skipped — so the display sits at its floor while
        // frames arrive at full rate.
        val history = SpectrumHistory()
        val poisoned = DoubleArray(FFT_SIZE) { Double.NaN }
        val bad: VisualizationFrame = AudioSpectrum.analyse(poisoned, SAMPLE_RATE, FRAME_MS, 0.0, history)

        assertTrue(bad.frequency.all { it.isFinite() }, "a NaN window produced non-finite bins")
        assertTrue(bad.waveform.all { it.isFinite() }, "a NaN window produced a non-finite waveform")
        assertTrue(bad.energy.isFinite(), "a NaN window produced ${bad.energy} energy")

        // And the poisoning does not outlive the buffer: the next frame is the
        // tone that was actually playing.
        repeat(4) { AudioSpectrum.analyse(poisoned, SAMPLE_RATE, FRAME_MS, 0.0, history) }
        val recovered: VisualizationFrame = AudioSpectrum.analyse(tone(BASS_TONE), SAMPLE_RATE, FRAME_MS, 0.0, history)

        assertTrue(recovered.frequency.all { it.isFinite() }, "the history stayed poisoned")
        assertTrue(recovered.bandEnergies.bass > 0.2, "the display did not recover: ${recovered.bandEnergies}")
    }

    @Test
    fun peaksHoldAndThenDecayRatherThanSnapping() {
        // The peak line on a visualiser is the part a viewer reads as loudness
        // history. Without a hold it tracks the bar exactly and shows nothing;
        // without a decay it never comes down again.
        val history = SpectrumHistory()
        val loud: VisualizationFrame = AudioSpectrum.analyse(tone(MID_TONE), SAMPLE_RATE, FRAME_MS, 0.0, history)
        val quiet: VisualizationFrame =
            AudioSpectrum.analyse(DoubleArray(FFT_SIZE), SAMPLE_RATE, FRAME_MS, FRAME_SECONDS, history)

        assertTrue(
            quiet.peakBandEnergies.mid > 0.0,
            "the peak dropped to nothing the instant the sound stopped",
        )
        assertTrue(
            quiet.peakBandEnergies.mid < loud.peakBandEnergies.mid,
            "the peak never decays: held at ${quiet.peakBandEnergies.mid}",
        )
    }

    // The half a viewer notices without being able to name it. The web's
    // AnalyserNode blends each block into the last before it reports a number,
    // so a browser visualiser glides; a native one recomputing a raw transform
    // per frame jitters on noise between transients and reads as broken.
    @Test
    fun aSpectrumIsSteadiedAgainstTheFrameBeforeIt() {
        val history = SpectrumHistory()
        AudioSpectrum.analyse(tone(MID_TONE), SAMPLE_RATE, FRAME_MS, 0.0, history)

        val silence: VisualizationFrame =
            AudioSpectrum.analyse(DoubleArray(FFT_SIZE), SAMPLE_RATE, FRAME_MS, FRAME_SECONDS, history)

        // Without the carry the bins are exactly zero the instant the sound
        // stops, which on a display is every bar falling off the bottom between
        // one frame and the next.
        assertTrue(
            silence.bandEnergies.mid > 0.0,
            "the spectrum collapsed to nothing in one frame: ${silence.bandEnergies.mid}",
        )
    }

    @Test
    fun theSmoothingConstantSaysHowMuchOfTheLastFrameSurvives() {
        val none = SpectrumHistory(0.0)
        AudioSpectrum.analyse(tone(MID_TONE), SAMPLE_RATE, FRAME_MS, 0.0, none)

        val silence: VisualizationFrame =
            AudioSpectrum.analyse(DoubleArray(FFT_SIZE), SAMPLE_RATE, FRAME_MS, FRAME_SECONDS, none)

        // Zero is the raw transform, which is what a consumer asks for when it
        // wants the numbers rather than the picture.
        assertEquals(0.0, silence.bandEnergies.mid)
    }

    @Test
    fun aResetStopsThePreviousTrackBleedingIntoTheNext() {
        val history = SpectrumHistory()
        AudioSpectrum.analyse(tone(MID_TONE), SAMPLE_RATE, FRAME_MS, 0.0, history)

        history.reset()
        val afterSeek: VisualizationFrame =
            AudioSpectrum.analyse(DoubleArray(FFT_SIZE), SAMPLE_RATE, FRAME_MS, FRAME_SECONDS, history)

        assertEquals(0.0, afterSeek.bandEnergies.mid, "the old track kept moving through the silence after a seek")
    }

    @Test
    fun theFrameCarriesWhatItWasToldAboutTime() {
        val frame: VisualizationFrame = reference(tone(MID_TONE), 12.5, null)

        assertEquals(12.5, frame.time)
        assertEquals(FRAME_MS, frame.deltaMs)
        assertEquals(SAMPLE_RATE, frame.sampleRate)
        assertEquals(SAMPLE_RATE.toDouble() / FFT_SIZE, frame.binHz, absoluteTolerance = 0.001)
    }

    @Test
    fun halfTheBinsAreReturnedBecauseTheOtherHalfIsAMirror() {
        // A real signal's spectrum is symmetric. Returning the whole transform
        // draws the same bars twice, once backwards.
        val frame: VisualizationFrame = AudioSpectrum.analyse(tone(MID_TONE), SAMPLE_RATE, FRAME_MS, 0.0, null)

        assertEquals(FFT_SIZE / 2, frame.frequency.size)
    }

    @Test
    fun theReusableAnalyzerDrawsTheSameFramesAsTheReferenceAcrossSmoothing() {
        val referenceHistory = SpectrumHistory()
        val reused = SpectrumHistory()
        val analyzer = SpectrumAnalyzer(FFT_SIZE)

        for (round in 0 until PARITY_ROUNDS) {
            val pcm: DoubleArray = tone(PARITY_TONES[round % PARITY_TONES.size])
            val expected: VisualizationFrame = reference(pcm.copyOf(), 0.5, referenceHistory)
            val actual: VisualizationFrame = analyzer.analyze(pcm, SAMPLE_RATE, FRAME_MS, 0.5, reused)

            assertContentClose(expected.frequency, actual.frequency)
            assertContentClose(expected.waveform, actual.waveform)
            assertEquals(expected.bandEnergies.bass, actual.bandEnergies.bass, absoluteTolerance = PARITY_TOLERANCE)
            val peaks = expected.peakBandEnergies.mid to actual.peakBandEnergies.mid
            assertEquals(peaks.first, peaks.second, absoluteTolerance = PARITY_TOLERANCE)
            assertEquals(expected.peakHz, actual.peakHz, absoluteTolerance = PARITY_TOLERANCE)
        }
    }

    @Test
    fun theReusableAnalyzerHandsOutTheSameArraysEveryRingFrames() {
        val analyzer = SpectrumAnalyzer(FFT_SIZE)
        val pcm: DoubleArray = tone(MID_TONE)

        val frames = List(SpectrumAnalyzer.OUTPUT_RING * 2) { analyzer.analyze(pcm, SAMPLE_RATE, FRAME_MS, 0.0, null) }

        assertTrue(frames[0].frequency === frames[SpectrumAnalyzer.OUTPUT_RING].frequency)
        assertTrue(frames[0].frequency !== frames[1].frequency)
        assertTrue(frames[1].waveform === frames[SpectrumAnalyzer.OUTPUT_RING + 1].waveform)
    }

    private fun reference(pcm: DoubleArray, timeSeconds: Double, history: SpectrumHistory?): VisualizationFrame =
        AudioSpectrum.analyse(pcm, SAMPLE_RATE, FRAME_MS, timeSeconds, history)

    private fun assertContentClose(expected: DoubleArray, actual: DoubleArray) {
        assertEquals(expected.size, actual.size)
        for (index in expected.indices) {
            assertTrue(abs(expected[index] - actual[index]) < PARITY_TOLERANCE, "bin $index differs")
        }
    }
}

private const val PARITY_ROUNDS = 12
private const val PARITY_TOLERANCE = 1e-9
private val PARITY_TONES = doubleArrayOf(80.0, 1_000.0, 6_000.0)

private const val SAMPLE_RATE = 48_000
private const val FFT_SIZE = 4_096
private const val FRAME_MS = 16.0
private const val FRAME_SECONDS = 0.016
private const val BASS_TONE = 80.0
private const val MID_TONE = 1_000.0
private const val TREBLE_TONE = 10_000.0
private const val TAU = 2.0 * PI
