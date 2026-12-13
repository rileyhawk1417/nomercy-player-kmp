// -----------------------------------------------------------------------------
//  Copyright (c) NoMercy Entertainment
//
//  Licensed under the Apache License, Version 2.0. See LICENSE for details.
//
//  SPDX-License-Identifier: Apache-2.0
// -----------------------------------------------------------------------------

package tv.nomercy.player.core.plugins.audio

import tv.nomercy.player.core.ports.FocusLossKind

// What to do about the speaker, decided without touching one.
//
// Pure so the six focus rules can be proven with no OS underneath them: an
// AudioManager callback or an AVAudioSession notification is one line calling
// in, and every branch after that line is arithmetic a commonTest can drive
// directly. The platform wiring — plugins/audio/AudioFocusPlugin.kt — is the
// one-line seam, not the rules.
public sealed interface FocusAction {

    // Nothing to do. The common answer: a duck that was already at this gain,
    // a loss that arrived while the user had already paused, a grant that
    // found nothing waiting to resume.
    public data object None : FocusAction

    public data object Pause : FocusAction

    // Only ever follows a [Pause] this arbiter itself issued for an
    // interruption that has now ended. See [AudioFocusArbiter.onFocusGained] —
    // never resuming a pause the user asked for, and never resuming one an
    // unplug caused, is the one rule every other rule here exists to protect.
    public data object Resume : FocusAction

    // 1.0 is full volume, so a caller can treat "duck" and "stop ducking" as
    // the same action rather than two — the same reason [ports.SystemTransport]
    // treats setNowPlaying(null) as a state rather than a null special case.
    public data class SetDuckGain(val gain: Float) : FocusAction
}

// The six rules from the plan, decided in one place so they cannot drift
// between Android's AudioManager, Apple's AVAudioSession and whatever a
// desktop turns out to need. Neither of those systems agrees on vocabulary —
// Android has three loss types, Apple has two plus a "should resume" hint —
// which is why the seam below speaks [FocusLossKind] rather than either
// platform's own enum.
//
// One instance per player, not one per process: two players in the same app
// each decide their own pause/resume independently, and only afterwards does
// [ProcessAudioFocusOwner] answer the question this cannot — whether two of
// them should both be trying to make sound at once.
public class AudioFocusArbiter(

    // How quiet "quiet" is during a duckable interruption — a turn-by-turn
    // direction over music, not a call over it. 0.2 is Android's own
    // AudioManager sample-code convention; there is no platform default to
    // defer to instead, because ducking is a policy Android's guide states as
    // a recommendation rather than a number the OS supplies.
    private val duckGain: Float = DEFAULT_DUCK_GAIN,
) {

    // Distinguishes a pause this arbiter caused from one it did not, which is
    // the entire mechanism behind "resume only if we paused for the loss" —
    // P21.15 and P21.19 are the same flag read from two directions.
    private var pausedByArbiter: Boolean = false

    // The other half of that distinction. A loss arriving after the user
    // already paused must not un-pause them when focus returns, and must not
    // duck a track that is not playing either.
    private var pausedByUser: Boolean = false

    // The route the viewer was listening on is gone — headphones pulled, a
    // Bluetooth headset switched off — so this pause is not a transient
    // interruption to ride out. A grant must not undo it: the viewer unplugged
    // to stop the sound in the room, and the same track arriving through the
    // loudspeaker a moment later is the loudspeaker they were avoiding.
    //
    // Lasts until the VIEWER plays again ([onUserResumed]), not until the next
    // grant, because the event that most often follows an unplug during a call
    // is the call ending: a single grant, arriving minutes later, with nothing
    // paused between the two.
    private var pausedByRoute: Boolean = false

    public val isPausedByArbiter: Boolean get() = pausedByArbiter

    // The transport told this arbiter the user asked to stop. Distinct from
    // [onFocusLost] telling it the OS did — the same STOPPED state, two
    // different reasons, and only one of them is this arbiter's business to
    // undo later.
    public fun onUserPaused() {
        pausedByUser = true
        pausedByArbiter = false
    }

    public fun onUserResumed() {
        pausedByUser = false
        // The one thing that clears a route pause: the viewer asked for sound
        // again, on whatever is plugged in now. Until then, no grant resumes.
        pausedByRoute = false
    }

    // The OS says something else needs the speaker.
    public fun onFocusLost(kind: FocusLossKind): FocusAction {
        if (pausedByUser) return FocusAction.None

        // Already silent after a route change: a loss has nothing to pause and
        // nothing to duck, and treating a call arriving on top of an unplug as
        // a fresh transient loss is exactly how the grant at the end of that
        // call came to resume playback through the loudspeaker.
        if (pausedByRoute) return FocusAction.None

        return when (kind) {
            // Duck rather than pause, and never flip pausedByArbiter — a
            // track that stays audible was never paused, so there is nothing
            // for a later grant to resume. P21.16.
            FocusLossKind.TRANSIENT_CAN_DUCK -> FocusAction.SetDuckGain(duckGain)

            // Both pause; only TRANSIENT sets the flag that makes the later
            // grant resume it. PERMANENT's caller is expected to abandon
            // focus right after this returns — see AudioFocusPlugin — which
            // means no grant is coming to read the flag regardless, but it is
            // set anyway so the two branches stay one rule instead of two
            // that happen to agree.
            FocusLossKind.TRANSIENT, FocusLossKind.PERMANENT -> {
                pausedByArbiter = true
                FocusAction.Pause
            }
        }
    }

    // The OS says the speaker is this app's again.
    public fun onFocusGained(): FocusAction {
        val wasPausedByArbiter: Boolean = pausedByArbiter
        pausedByArbiter = false

        return when {
            // The rule the whole class exists for: a user's own pause is
            // never this arbiter's to undo, however focus moves around it.
            pausedByUser -> FocusAction.None
            // Checked before the arbiter flag, which a call arriving after the
            // unplug will have set again. The undo of a duck is still owed —
            // this branch is reached for a route pause too, and a track that
            // was ducked before the unplug must not come back at 20%.
            pausedByRoute -> FocusAction.SetDuckGain(FULL_GAIN)
            wasPausedByArbiter -> FocusAction.Resume
            // Nothing was paused, which means the last loss (if any) was a
            // duck. Un-duck unconditionally rather than tracking whether one
            // is active — setting 1.0 gain on an unducked track is a no-op a
            // caller does not have to guard against.
            else -> FocusAction.SetDuckGain(FULL_GAIN)
        }
    }

    // A headphone or Bluetooth disconnect. Not a focus event on any platform —
    // Android delivers it as its own broadcast — and deliberately not the same
    // rule as a transient loss: that one pauses and resumes, this one pauses
    // and stays paused until the viewer says otherwise (P21.18).
    public fun onBecomingNoisy(): FocusAction {
        // Recorded before the user check, because the route is gone either
        // way: whatever the viewer did with the transport, the next grant must
        // not turn a silent phone into a loud one.
        pausedByRoute = true
        if (pausedByUser) return FocusAction.None
        pausedByArbiter = true
        return FocusAction.Pause
    }

    private companion object {
        const val DEFAULT_DUCK_GAIN = 0.2f
        const val FULL_GAIN = 1.0f
    }
}
