// -----------------------------------------------------------------------------
//  Copyright (c) NoMercy Entertainment
//
//  Licensed under the Apache License, Version 2.0. See LICENSE for details.
//
//  SPDX-License-Identifier: Apache-2.0
// -----------------------------------------------------------------------------

package tv.nomercy.player.core.dsp

// The samples one analysis frame is drawn from, and how often a frame is taken.
//
// Two numbers, and conflating them was a defect rather than a simplification.
// Both analysers used to take a frame only once a full window had arrived, which
// ties the rate the picture updates to the length of the analysis: 4096 samples
// is 93ms of 44.1kHz audio and 186ms of a 22.05kHz podcast, so the tap delivered
// eleven frames a second at best and five at worst. A visualiser drawn from that
// steps rather than moves, and it lags the sound by the length of the window on
// top — which is what "the visualiser feels like it is buffering" describes.
//
// The web has never worked that way. `AnalyserNode` answers on demand, once per
// render frame, and its smoothing constant is specified as a *per frame* blend.
// Applying 0.8 to frames arriving five times a second gives a time constant near
// half a second; the same 0.8 at 60fps gives 80ms, which is what the reference
// look was tuned against. So the blend, not the transform, is what made this
// sluggish, and no amount of drawing smoother can recover a target that only
// changes five times a second.
//
// Hence a ring of the last `size` samples and a frame every `hop` samples. Frames
// overlap when the hop is shorter than the window: that costs one copy per frame
// — into a buffer owned here, so the audio thread allocates nothing — and buys
// resolution and rate independently. The window stays a power of two because the
// transform requires it; the hop does not, because nothing constrains it and a
// hop of exactly one sixtieth of a second is what makes the frame rate
// independent of the sample rate a track happens to use.
public class AnalysisWindow(
    // Resolution, and with it latency: a frame describes the last
    // `size`/sampleRate seconds of audio. 2048 at 44.1kHz is 46ms, which is
    // short enough that bars move with the beat rather than after it.
    size: Int = DEFAULT_ANALYSIS_SIZE,
    // Matches a display, and is the rate the smoothing constant is written
    // against. A host drawing at 30fps gets two frames a draw and interpolates,
    // which still looks continuous; a host getting five frames a second does not.
    private val framesPerSecond: Int = DEFAULT_FRAMES_PER_SECOND,
) {

    private var windowSize: Int = nearestSize(size)

    private var ring: DoubleArray = DoubleArray(windowSize)

    private var ordered: DoubleArray = DoubleArray(windowSize)

    // Where the next sample lands. The ring is written at full speed and only
    // read when a frame is due, so filling it costs one store per sample.
    private var write: Int = 0

    private var hop: Int = windowSize

    private var sinceFrame: Int = 0

    public fun size(): Int = windowSize

    // Clamped to the sizes the transform can do rather than refused, matching how
    // every other control in the audio path treats an out-of-range value: a
    // visualiser asking for more resolution than the engine offers should still
    // draw something.
    public fun size(samples: Int) {
        val next: Int = nearestSize(samples)
        if (next == windowSize) return

        windowSize = next
        ring = DoubleArray(next)
        ordered = DoubleArray(next)
        write = 0
        sinceFrame = 0
        hop = hop.coerceAtMost(windowSize)
    }

    // Called once the sample rate is known, because the hop in samples is derived
    // from it and a rate of zero would put a frame every sample.
    public fun tune(sampleRate: Int) {
        val rate: Int = if (sampleRate > 0) sampleRate else DEFAULT_SAMPLE_RATE
        hop = (rate / framesPerSecond).coerceIn(1, windowSize)
    }

    // What one frame covers, for the `deltaMs` a frame reports: the gap between
    // frames rather than the length of the window, so a smoothing constant and a
    // beat detector both integrate real time.
    public fun hopSamples(): Int = hop

    // A seek or a stopped engine. The old samples would draw the previous track
    // over the first frames of the next one.
    public fun reset() {
        write = 0
        sinceFrame = 0
        ring.fill(0.0)
        ordered.fill(0.0)
    }

    // Adds one mono sample and returns the window in chronological order when a
    // frame is due. Null on the samples in between, which is almost all of them.
    public fun push(sample: Double): DoubleArray? {
        ring[write] = sample
        write = if (write + 1 == windowSize) 0 else write + 1
        sinceFrame++
        if (sinceFrame < hop) return null

        sinceFrame = 0
        return inOrder()
    }

    // The ring unwrapped into the buffer the transform reads. Reused rather than
    // allocated: at sixty frames a second a fresh window is a megabyte a second of
    // garbage created on the audio thread, and the collector that reclaims it is
    // what a listener hears as a dropout.
    private fun inOrder(): DoubleArray {
        ring.copyInto(ordered, 0, write, windowSize)
        if (write > 0) ring.copyInto(ordered, windowSize - write, 0, write)
        return ordered
    }
}

// The transform's own sizes, the same list the spectrum plugin accepts. Top
// level so the sizes read as named values rather than literals — a transform
// that cannot run over 3 sizes is the bug, not the list.
private val ALLOWED_SIZES: List<Int> = listOf(256, 512, 1_024, 2_048, 4_096)

private fun nearestSize(samples: Int): Int =
    ALLOWED_SIZES.minByOrNull { size -> kotlin.math.abs(size - samples) } ?: ALLOWED_SIZES.first()

public const val DEFAULT_ANALYSIS_SIZE: Int = 2_048

private const val DEFAULT_FRAMES_PER_SECOND: Int = 60

// Only reached by a window asked for a frame rate before anything was configured.
private const val DEFAULT_SAMPLE_RATE: Int = 44_100
