// -----------------------------------------------------------------------------
//  Copyright (c) NoMercy Entertainment
//
//  Licensed under the Apache License, Version 2.0. See LICENSE for details.
//
//  SPDX-License-Identifier: Apache-2.0
// -----------------------------------------------------------------------------

package tv.nomercy.player.core.ports

import tv.nomercy.player.core.dsp.AnalysisWindow
import tv.nomercy.player.core.dsp.BiquadCoefficients
import tv.nomercy.player.core.dsp.BiquadPeaking
import tv.nomercy.player.core.dsp.BiquadState
import tv.nomercy.player.core.dsp.EqBand
import tv.nomercy.player.core.dsp.EqBands
import tv.nomercy.player.core.dsp.SpectrumAnalyzer
import tv.nomercy.player.core.dsp.SpectrumHistory
import tv.nomercy.player.core.events.Subscription
import tv.nomercy.player.core.plugins.audio.VisualizationFrame

// The equaliser and spectrum for any engine that hands over raw PCM.
//
// commonMain rather than per platform, because the arithmetic is the same
// everywhere and the only thing that differs is who calls it: libVLC's amem
// callback on the desktop, a processing tap on Apple. Android is the exception
// and has its own — Media3 wants an AudioProcessor with its own buffer
// lifecycle, and forcing that shape onto this one would make both worse.
//
// Deliberately the same arithmetic as Android's, not libVLC's own equaliser.
// libVLC has one built in, and it would have been fewer lines — but its bands
// are fixed at frequencies that are not the ten this project uses, so a preset
// chosen on the web would land on different frequencies here and sound like a
// different preset. A viewer moving between their desktop and their phone would
// hear the same title differently with the same settings.
//
// So it is core's biquad, which is measured against known tones in commonTest
// and again through Media3's sink on Android. The only unproven part on this
// platform is the plumbing that hands it samples, which is what the gate here
// exercises.
//
// Interleaved float is what libVLC's amem output gives, and what this takes.
// Nothing here knows about libVLC — a class that reached for it could not be
// tested without installing it, and the arithmetic is the part worth testing.
public class PcmEqualiser(
    private val sampleRate: Int,
    private val channels: Int,
    // Shared with whatever is drawing, so `SpectrumPlugin.smoothingTimeConstant`
    // reaches the analysis without a new method on the port. A host that does
    // not care hands over nothing and gets the web's default.
    private val history: SpectrumHistory,
) : AudioDspGraph {

    public constructor(sampleRate: Int, channels: Int) : this(sampleRate, channels, SpectrumHistory())

    // Per channel, per band. Sharing history across channels mixes left into
    // right, which is heard as the stereo image collapsing rather than as a
    // filter that is obviously wrong.
    private var states: Array<Array<BiquadState>> =
        Array(channels) { Array(EqBands.DEFAULT.size) { BiquadState() } }

    private var bands: List<EqBand> = EqBands.DEFAULT

    private var coefficients: List<BiquadCoefficients> = tune(EqBands.DEFAULT)

    private var preGain: Double = 1.0

    private var enabled: Boolean = true

    // Samples accumulate here until a frame is due. The rate a visualiser is
    // handed frames at is the hop's business rather than the window's, so a
    // picture can move at display rate over an analysis long enough to resolve
    // the bass — see AnalysisWindow for why those are not the same number.
    private val window: AnalysisWindow = AnalysisWindow().also { it.tune(sampleRate) }

    private var analyzer: SpectrumAnalyzer = SpectrumAnalyzer(window.size())

    private var frameTap: ((VisualizationFrame) -> Unit)? = null

    private var elapsedSeconds: Double = 0.0

    // In place, because this runs on libVLC's audio thread for every buffer and
    // allocating a new array per callback would put the garbage collector in
    // the audio path.
    public fun process(samples: FloatArray, frames: Int) {
        for (frame in 0 until frames) {
            accumulate(shapeFrame(samples, frame) / channels)
        }
    }

    // One frame across every channel, returning their sum so the caller can
    // average it into the spectrum window without walking the buffer twice.
    private fun shapeFrame(samples: FloatArray, frame: Int): Double {
        var sum = 0.0
        for (channel in 0 until channels) {
            val index: Int = frame * channels + channel
            val raw: Double = samples[index].toDouble()
            val shaped: Double = if (enabled) filter(raw, channel) else raw
            sum += shaped
            // Clamped, because libVLC's buffer is float and a boosted band
            // genuinely exceeds one. Passing that on hands the sound card a
            // sample it cannot represent, which is the loudest noise the
            // hardware can make.
            samples[index] = shaped.coerceIn(-1.0, 1.0).toFloat()
        }
        return sum
    }

    private fun filter(sample: Double, channel: Int): Double {
        var value: Double = sample
        for (band in coefficients.indices) {
            value = states[channel][band].step(coefficients[band], value)
        }
        return value * preGain
    }

    // Mono, because a spectrum is a picture of the music rather than of one
    // speaker, and two transforms cost twice as much to show the same thing.
    private fun accumulate(sample: Double) {
        // Every sample goes into the window; only every hop comes back out as a
        // frame. The rate the picture updates is therefore the hop's business
        // rather than the transform's, which is what keeps a 22.05kHz podcast
        // from drawing at half the rate of a 44.1kHz album.
        val windowed: DoubleArray = window.push(sample) ?: return

        val tap: ((VisualizationFrame) -> Unit)? = frameTap ?: return
        val deltaMs: Double = window.hopSamples() * MILLIS_PER_SECOND / sampleRate
        elapsedSeconds += deltaMs / MILLIS_PER_SECOND

        // The window buffer is owned by the window, so this allocates nothing on
        // the audio thread — the transform copies what it needs out of it.
        tap?.invoke(analyzer.analyze(windowed, sampleRate, deltaMs, elapsedSeconds, history))
    }

    // A seek makes the next buffer discontinuous with the last, and a filter
    // carrying history across that rings — an audible click at every seek.
    public fun reset() {
        states = Array(channels) { Array(bands.size) { BiquadState() } }
        window.reset()
        elapsedSeconds = 0.0
        history.reset()
    }

    override fun fftSize(): Int = window.size()

    override fun fftSize(samples: Int) {
        window.size(samples)
        // The tables and workspaces the transform preallocates match the window
        // it is fed, so retuning the window retunes the analyzer with it.
        analyzer = SpectrumAnalyzer(window.size())
    }

    private fun tune(bands: List<EqBand>): List<BiquadCoefficients> = bands.map { band ->
        BiquadPeaking.coefficients(
            frequencyHz = band.frequency.toDouble(),
            gainDb = band.gainDb,
            bandwidth = band.bandwidth,
            sampleRate = sampleRate,
        )
    }

    override fun setEqBands(bands: List<EqBand>) {
        this.bands = bands
        coefficients = tune(bands)
        states = Array(channels) { Array(bands.size) { BiquadState() } }
    }

    // Recomputed in place, leaving the history alone. Rebuilding on every drag
    // frame restarts each filter mid-signal, which crackles all the way along.
    override fun bandGain(frequencyHz: Int, gainDb: Double) {
        val index: Int = bands.indexOfFirst { it.frequency == frequencyHz }
        if (index < 0) return

        val band: EqBand = bands[index].copy(gainDb = gainDb)
        bands = bands.toMutableList().also { it[index] = band }
        coefficients = coefficients.toMutableList().also {
            it[index] = BiquadPeaking.coefficients(
                frequencyHz = band.frequency.toDouble(),
                gainDb = gainDb,
                bandwidth = band.bandwidth,
                sampleRate = sampleRate,
            )
        }
    }

    override fun preGain(linear: Double) {
        preGain = linear
    }

    override fun installFrameTap(onFrame: (VisualizationFrame) -> Unit): Subscription {
        frameTap = onFrame
        return Subscription { if (frameTap === onFrame) frameTap = null }
    }

    override fun removeFrameTap() {
        frameTap = null
    }

    override fun eqEnabled(enabled: Boolean) {
        this.enabled = enabled
    }
}

private const val MILLIS_PER_SECOND = 1_000.0
