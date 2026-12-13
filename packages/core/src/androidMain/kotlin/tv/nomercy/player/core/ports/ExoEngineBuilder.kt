// -----------------------------------------------------------------------------
//  Copyright (c) NoMercy Entertainment
//
//  Licensed under the Apache License, Version 2.0. See LICENSE for details.
//
//  SPDX-License-Identifier: Apache-2.0
// -----------------------------------------------------------------------------

package tv.nomercy.player.core.ports

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Looper
import android.view.Display
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.TrackSelectionParameters.AudioOffloadPreferences
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import android.util.DisplayMetrics
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.exoplayer.upstream.DefaultAllocator
import okhttp3.OkHttpClient
import tv.nomercy.player.core.media.QualityDescriptor

// How the engine is actually configured, as opposed to merely constructed.
//
// ExoPlayer.Builder(context).build() compiles, runs, and plays a file, which is
// why this was the whole of it for a while. What a default engine does not do
// is survive a 40Mbit remux on a television with a 256MB heap, keep the audio
// bitstream intact on the way to an AVR, or hand HDR frames to a display
// pipeline that can show them. All of that is configuration, and none of it was
// carried across from the shipped app.
//
// Split out of the backend rather than inlined there because the backend is
// already the largest class in the module and this is a separate concern: one
// decides what the engine is, the other decides what to say about it.
// Everything is set on the builder, and nothing is set on the player
// afterwards. That is not a style preference: Media3 verifies the calling
// thread on every setter, and a backend can be constructed from anywhere — an
// instrumentation runner, a background scope, a DI graph. Configuring after
// build() threw "Player is accessed on the wrong thread" from thirteen device
// tests the first time this was written that way.
//
// The looper is named for the same reason. Left to itself the builder binds to
// whatever looper happens to be current, so an engine built off the main thread
// would answer a different thread than every callback arrives on.
// The panel, in pixels, both orientations folded into one square.
//
// viewportOrientationMayChange is true because a phone rotates, and a viewport
// measured in portrait would exclude a landscape-shaped rung the moment it is
// turned. Taking the larger edge for both is what Media3's own helper does.
private fun physicalDisplaySize(context: Context): Pair<Int, Int> {
    val metrics: DisplayMetrics = context.resources.displayMetrics
    val mode: Display.Mode? = context.getSystemService(DisplayManager::class.java)
        ?.getDisplay(Display.DEFAULT_DISPLAY)?.mode
    val edge: Int = panelEdgePx(
        uiWidth = metrics.widthPixels,
        uiHeight = metrics.heightPixels,
        panelWidth = mode?.physicalWidth ?: 0,
        panelHeight = mode?.physicalHeight ?: 0,
    )
    return edge to edge
}

// A 4K box draws its UI at 1080p, so the UI surface alone caps ABR at 1080p.
internal fun panelEdgePx(uiWidth: Int, uiHeight: Int, panelWidth: Int, panelHeight: Int): Int =
    maxOf(uiWidth, uiHeight, panelWidth, panelHeight)

private fun applySelectorParameters(
    selector: DefaultTrackSelector,
    displaySize: Pair<Int, Int>,
    renderers: AudioPassthroughRenderersFactory,
) {
    selector.parameters = selector.buildUponParameters()
        // A rung change that is not seamless is still better than a stall. On
        // TV hardware the seamless path is often unavailable and refusing to
        // adapt at all is what a viewer sees as buffering.
        .setAllowVideoNonSeamlessAdaptiveness(true)
        // Adapt to the panel, not to the decoder's ambitions. Without this a
        // 4K ladder is climbed on a 1080p television, spending bandwidth on
        // pixels that are thrown away before they are shown.
        //
        // The size is measured and passed, not asked for by name. Media3 1.9
        // deprecated the Context overload and the context-less one has no
        // display to read, so between them the viewport came out as
        // Integer.MAX_VALUE — no cap at all. That is not a cosmetic difference:
        // Sintel declares avc1.4D401E, Main at LEVEL 3.0, for all four rungs
        // including the two at 3840x1635, so capability filtering believes the
        // 4K rung is fine, and the phone's decoder dies on the first frame with
        // ERROR_CODE_DECODING_FAILED. The viewport is the only guard that
        // survives a manifest lying about its own level, and it was not on.
        .setViewportSize(displaySize.first, displaySize.second, true)
        // Never offer a stream this device cannot actually decode. Exceeding
        // capabilities turns a rung that would have been skipped into one that
        // starts and then fails partway through.
        .setExceedRendererCapabilitiesIfNecessary(false)
        .setExceedVideoConstraintsIfNecessary(false)
        .setAudioOffloadPreferences(offloadFor(renderers))
        .build()
}

internal fun buildEngine(
    context: Context,
    auth: AuthHeaders,
    selector: DefaultTrackSelector,
    // Given only by the audio backend. Video has no equaliser today, and
    // inserting a processor into a video sink to change nothing would cost a
    // pass over every sample for no reason.
    processor: BiquadEqAudioProcessor? = null,
    // Optional explicit budget. Null keeps the device-derived default. A host
    // that knows its sources better than the device heuristic does — a local
    // file player has no server outage to ride through and no bitrate ladder
    // to chase — hands one in; the engine is built once, so the budget is
    // chosen for the whole session, not per item.
    budgetOverride: BufferConfig? = null,
    // What the master playlist declared, handed back as it is read.
    //
    // The interceptor that reads it was written, tested and never added to the
    // client, so on Android the ladder narrowing, the bandwidth sanitiser and the
    // manifest's own VIDEO-RANGE all did nothing at all — and the dynamic range
    // was then read off Format.colorInfo, which Media3 leaves null for an HLS
    // variant until its decoder is configured. An HDR film was reported as SDR by
    // a player holding the playlist that said PQ.
    onVariants: (List<QualityDescriptor>) -> Unit = {},
): ExoEngine {
    val displaySize: Pair<Int, Int> = physicalDisplaySize(context)
    val budget: BufferConfig = budgetOverride ?: bufferConfigForDevice(context)
    val renderers: AudioPassthroughRenderersFactory = if (processor == null) {
        AudioPassthroughRenderersFactory.create(context, budget.isTvDevice)
    } else {
        EqualiserRenderersFactory(context, budget.isTvDevice, processor)
    }

    applySelectorParameters(selector, displaySize, renderers)
    val prefetcher = SeekPrefetcher(context, dataSourceFactory(context, auth, onVariants))

    val player: ExoPlayer = ExoPlayer.Builder(context)
        .setLooper(Looper.getMainLooper())
        .setRenderersFactory(renderers)
        .setTrackSelector(selector)
        .setMediaSourceFactory(
            DefaultMediaSourceFactory(
                prefetcher.playback,
                DefaultExtractorsFactory(),
            ).setLoadErrorHandlingPolicy(
                // processor is only ever given to the audio engine (this
                // function's own doc) — the one engine that never live-
                // transcodes, so it never has a "not written yet" 404 to wait
                // out. See PendingSegmentRetryPolicy's own doc for the bug
                // this closes.
                PendingSegmentRetryPolicy(allowPendingSegments = processor == null),
            ),
        )
        .setLoadControl(loadControlFor(budget))
        // Hold a network wakelock while playing. Without it a TV that dims its
        // screen can let the radio idle mid-stream, and the rebuffer that
        // follows looks like the server stopped sending.
        .setWakeMode(C.WAKE_MODE_NETWORK)
        // Prepare the next item only when it is nearly due. The alternative
        // holds two decoders open, which on a low-heap device is the difference
        // between a gapless transition and an OOM.
        .setUseLazyPreparation(true)
        .setVideoScalingMode(C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING)
        // handleAudioFocus is FALSE. P21's AudioFocusArbiter/AudioFocusPlugin
        // is what decides pause/duck/resume now, over the shared
        // AudioFocusPort (AndroidAudioFocusPort on Android) — the same
        // arbitration every platform uses, including the cross-player
        // ProcessPlaybackOwner rule ExoPlayer's own internal handling has no
        // way to know about (a video and a music player each requesting
        // focus independently, with neither aware the other exists). Media3
        // requesting focus itself would double-request behind the plugin's
        // back and could win a race the plugin's "never resume a user
        // pause" guarantee depends on. A consumer that has not yet added
        // AudioFocusPlugin gets no focus handling at all until it does —
        // true only for a KMP-adopting consumer; nomercy-app-kmp has not
        // adopted this engine on Android yet (P32.5), so nothing shipping
        // today is affected by this flip.
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build(),
            false,
        )
        .build()

    return ExoEngine(player = player, renderers = renderers, prefetcher = prefetcher)
}

// The renderers factory with the equaliser spliced into its sink.
//
// A subclass rather than a configuration, because Media3 builds its audio sink
// inside the renderers factory and the only way in is to override the method
// that makes it. Passthrough is left alone here: a device bitstreaming Atmos to
// a receiver is not decoding the audio at all, so there are no samples for an
// equaliser to filter and inserting one would silently defeat the passthrough
// this same factory exists to enable.
private class EqualiserRenderersFactory(
    context: Context,
    isTvForm: Boolean,
    private val processor: BiquadEqAudioProcessor,
) : AudioPassthroughRenderersFactory(context, isTvForm) {

    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean,
    ): AudioSink = StereoBitstreamDecodingSink(
        DefaultAudioSink.Builder(context)
            .setEnableFloatOutput(false)
            .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
            .setAudioProcessors(arrayOf(processor))
            .build(),
    )
}

// ENABLED, never REQUIRED.
//
// Offload is what tells Media3 to hand compressed frames to the audio HAL
// rather than decoding them first, which is the half of passthrough the sink
// cannot do on its own. REQUIRED would refuse any track the device cannot
// offload — and a device that advertises surround still cannot offload every
// stream, so the strict form turns a working soundtrack into silence.
private fun offloadFor(renderers: AudioPassthroughRenderersFactory): AudioOffloadPreferences =
    if (!renderers.deviceSupportsSurround) {
        AudioOffloadPreferences.DEFAULT
    } else {
        AudioOffloadPreferences.Builder()
            .setAudioOffloadMode(AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED)
            // Gapless needs the decoder's own trim information, which offload
            // skips. Requiring it here would disable offload on exactly the
            // formats worth offloading.
            .setIsGaplessSupportRequired(false)
            .build()
    }

// Media3 reads every manifest and segment through this, which is the only place
// an interceptor can sit. The stock data source has nowhere to put one, so
// without this seam the codec repair could not exist at all.
//
// OkHttp is the upstream, not the whole of it. An OkHttpDataSource can only
// fetch http and https. Handing Media3 one on its
// own took fifteen device tests down at once — every gate that plays a local
// file, because there is no such thing as an OkHttp request for
// /data/user/0/.../ladder.mp4. In a shipped build that is downloaded media and
// anything a viewer opened from their own storage, which is precisely the case
// least likely to be noticed by a developer testing against a server.
//
// DefaultDataSource handles file, asset, content and raw resources itself and
// only delegates to the upstream for network schemes, so the interceptor sits
// where it is needed and nothing else changes.
//
// The extractors are stock, and deliberately have no ASS subtitle parser wired
// into them. Both routes into one funnel a whole .ass body through
// ResponseBody.bytes(), so a karaoke track of ninety megabytes becomes a
// transient heap peak near a hundred and eighty — which OOMs a television with
// a 256MB heap and is not comfortable on a phone either. Sidecar ASS is drawn
// by the subtitle overlay, which streams it, and NoMercy serves HLS rather than
// MKV-embedded ASS, so nothing is lost by leaving the extractor path alone.
private fun dataSourceFactory(
    context: Context,
    auth: AuthHeaders,
    onVariants: (List<QualityDescriptor>) -> Unit,
): DataSource.Factory =
    DefaultDataSource.Factory(context, OkHttpDataSource.Factory(engineHttpClient(auth, onVariants)))

internal fun engineHttpClient(
    auth: AuthHeaders,
    onVariants: (List<QualityDescriptor>) -> Unit,
): OkHttpClient {
    return SharedHttpClient.derive {
        // A live-transcoded segment does not exist until the encoder writes
        // it, and the server holds the request open until it does. OkHttp's
        // 10s default gave up first: measured on an SM-A137F playing a
        // transcoded episode, which died on SocketTimeoutException about a
        // minute in while the encoder was still working.
        readTimeout(SEGMENT_READ_TIMEOUT_S, java.util.concurrent.TimeUnit.SECONDS)
        callTimeout(SEGMENT_CALL_TIMEOUT_S, java.util.concurrent.TimeUnit.SECONDS)
        // Auth first, so the repair below sees the response that the
        // authenticated request actually returned rather than a 401 body.
        addInterceptor(auth.asInterceptor())
        addInterceptor(CodecFixInterceptor())
        // No ceiling and no narrowing: the rung policy belongs to the backend,
        // which measures the surface. This is here to READ, which is the half
        // that was missing entirely.
        addInterceptor(
            BandwidthSanitizingInterceptor(
                ceiling = Long.MAX_VALUE,
                onVariants = onVariants,
            ),
        )
    }
}

// The allocator is primed to the whole budget up front.
//
// Media3 grows it on demand otherwise, and growing it during playback is the
// allocation that lands while a decoder is already holding memory — which on
// the devices this budget exists for is exactly when there is none left.
private fun loadControlFor(budget: BufferConfig): DefaultLoadControl {
    val allocator = DefaultAllocator(true, ALLOCATION_CHUNK_BYTES)
    allocator.setTargetBufferSize(budget.targetBufferBytes)

    return DefaultLoadControl.Builder()
        .setAllocator(allocator)
        .setBufferDurationsMs(
            budget.minBufferMs,
            budget.maxBufferMs,
            budget.bufferForPlaybackMs,
            budget.bufferForPlaybackAfterRebufferMs,
        )
        // Keep what has already played, so a seek backwards is instant rather
        // than a re-fetch of something the device still had a moment ago.
        .setBackBuffer(budget.backBufferMs, budget.retainBackBufferFromKeyframe)
        .setTargetBufferBytes(budget.targetBufferBytes)
        // Size over time, which overturns the opposite choice made here earlier.
        // Time first makes the byte target advisory, and ninety seconds of a fat
        // stream took 188MB of a television's 384MB heap and killed the app.
        .setPrioritizeTimeOverSizeThresholds(false)
        .build()
}

// Media3's own default. Named because the number appearing bare next to a
// budget measured in megabytes reads as if the two were related.
private const val ALLOCATION_CHUNK_BYTES = 64 * 1024

// Long enough for an encoder to produce a segment, short enough that a dead
// server still fails rather than hanging the player forever.
private const val SEGMENT_READ_TIMEOUT_S = 60L
private const val SEGMENT_CALL_TIMEOUT_S = 120L
