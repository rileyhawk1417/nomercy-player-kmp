// -----------------------------------------------------------------------------
//  Copyright (c) NoMercy Entertainment
//
//  Licensed under the Apache License, Version 2.0. See LICENSE for details.
//
//  SPDX-License-Identifier: Apache-2.0
// -----------------------------------------------------------------------------

package tv.nomercy.player.core.plugins.audio

import tv.nomercy.player.core.ports.FocusLossKind
import kotlin.test.Test
import kotlin.test.assertEquals

class AudioFocusArbiterTest {

    @Test
    fun transientLossPausesAndGainResumesIt() {
        val arbiter = AudioFocusArbiter()

        assertEquals(FocusAction.Pause, arbiter.onFocusLost(FocusLossKind.TRANSIENT))
        assertEquals(FocusAction.Resume, arbiter.onFocusGained())
    }

    @Test
    fun duckCapableTransientLossDucksAndNeverPauses() {
        val arbiter = AudioFocusArbiter()

        val action: FocusAction = arbiter.onFocusLost(FocusLossKind.TRANSIENT_CAN_DUCK)

        assertEquals(FocusAction.SetDuckGain(0.2f), action)
        assertEquals(false, arbiter.isPausedByArbiter)
    }

    @Test
    fun gainAfterADuckUnducksRatherThanResuming() {
        val arbiter = AudioFocusArbiter()

        arbiter.onFocusLost(FocusLossKind.TRANSIENT_CAN_DUCK)

        assertEquals(FocusAction.SetDuckGain(1.0f), arbiter.onFocusGained())
    }

    @Test
    fun permanentLossPauses() {
        val arbiter = AudioFocusArbiter()

        assertEquals(FocusAction.Pause, arbiter.onFocusLost(FocusLossKind.PERMANENT))
    }

    @Test
    fun becomingNoisyPauses() {
        val arbiter = AudioFocusArbiter()

        assertEquals(FocusAction.Pause, arbiter.onBecomingNoisy())
        assertEquals(true, arbiter.isPausedByArbiter)
    }

    // The rule this class got wrong until a real call proved it: an unplug is
    // not a transient interruption. Riding it out on the grant means the track
    // comes back through the loudspeaker the moment the call that was in
    // progress ends.
    @Test
    fun anUnplugIsNeverUndoneByALaterGrant() {
        val arbiter = AudioFocusArbiter()

        assertEquals(FocusAction.Pause, arbiter.onBecomingNoisy())

        assertEquals(FocusAction.SetDuckGain(1.0f), arbiter.onFocusGained())
        assertEquals(false, arbiter.isPausedByArbiter)
    }

    @Test
    fun aCallEndingAfterAnUnplugMidCallDoesNotResume() {
        val arbiter = AudioFocusArbiter()

        // Playing, the call takes the speaker, then the earphones come out
        // while the viewer is still on it.
        assertEquals(FocusAction.Pause, arbiter.onFocusLost(FocusLossKind.TRANSIENT))
        assertEquals(FocusAction.Pause, arbiter.onBecomingNoisy())

        assertEquals(FocusAction.SetDuckGain(1.0f), arbiter.onFocusGained())
    }

    @Test
    fun aCallArrivingAfterAnUnplugDoesNotResumeWhenItEnds() {
        val arbiter = AudioFocusArbiter()

        // The other order, equally real: the unplug pauses, the call arrives
        // over the silence, and its loss must not re-arm the resume either.
        assertEquals(FocusAction.Pause, arbiter.onBecomingNoisy())
        assertEquals(FocusAction.None, arbiter.onFocusLost(FocusLossKind.TRANSIENT))

        assertEquals(FocusAction.SetDuckGain(1.0f), arbiter.onFocusGained())
    }

    @Test
    fun anUnplugDoesNotDuckATrackThatIsAlreadySilent() {
        val arbiter = AudioFocusArbiter()

        arbiter.onBecomingNoisy()

        assertEquals(FocusAction.None, arbiter.onFocusLost(FocusLossKind.TRANSIENT_CAN_DUCK))
    }

    @Test
    fun aViewerPlayAfterAnUnplugReArmsTheInterruptionRule() {
        val arbiter = AudioFocusArbiter()

        arbiter.onBecomingNoisy()
        arbiter.onFocusGained()
        // The viewer pressed play, on whatever is plugged in now.
        arbiter.onUserResumed()

        assertEquals(FocusAction.Pause, arbiter.onFocusLost(FocusLossKind.TRANSIENT))
        assertEquals(FocusAction.Resume, arbiter.onFocusGained())
    }

    @Test
    fun anUnplugWhileTheUserHadPausedDoesNotResumeTheirSilence() {
        val arbiter = AudioFocusArbiter()

        arbiter.onUserPaused()

        assertEquals(FocusAction.None, arbiter.onBecomingNoisy())
        assertEquals(FocusAction.None, arbiter.onFocusLost(FocusLossKind.TRANSIENT))
        assertEquals(FocusAction.None, arbiter.onFocusGained())
    }

    @Test
    fun aUserPauseIsNeverResumedByAGrant() {
        val arbiter = AudioFocusArbiter()

        arbiter.onFocusLost(FocusLossKind.TRANSIENT)
        arbiter.onUserPaused()

        assertEquals(FocusAction.None, arbiter.onFocusGained())
    }

    @Test
    fun aUserPauseIsNeverResumedByBecomingNoisyRecovering() {
        val arbiter = AudioFocusArbiter()

        arbiter.onUserPaused()

        assertEquals(FocusAction.None, arbiter.onBecomingNoisy())
        assertEquals(FocusAction.None, arbiter.onFocusGained())
    }

    @Test
    fun aLossArrivingAfterAUserPauseDoesNothing() {
        val arbiter = AudioFocusArbiter()

        arbiter.onUserPaused()

        assertEquals(FocusAction.None, arbiter.onFocusLost(FocusLossKind.TRANSIENT))
        assertEquals(FocusAction.None, arbiter.onFocusLost(FocusLossKind.TRANSIENT_CAN_DUCK))
        assertEquals(FocusAction.None, arbiter.onFocusLost(FocusLossKind.PERMANENT))
    }

    @Test
    fun resumingPlaybackAfterAUserPauseClearsTheFlagForTheNextRealLoss() {
        val arbiter = AudioFocusArbiter()

        arbiter.onUserPaused()
        arbiter.onUserResumed()

        assertEquals(FocusAction.Pause, arbiter.onFocusLost(FocusLossKind.TRANSIENT))
        assertEquals(FocusAction.Resume, arbiter.onFocusGained())
    }

    @Test
    fun aGrantWithNothingPausedOrDuckedUnducksRatherThanResuming() {
        val arbiter = AudioFocusArbiter()

        assertEquals(FocusAction.SetDuckGain(1.0f), arbiter.onFocusGained())
        assertEquals(false, arbiter.isPausedByArbiter)
    }

    @Test
    fun aCustomDuckGainIsUsedRatherThanTheDefault() {
        val arbiter = AudioFocusArbiter(duckGain = 0.5f)

        assertEquals(FocusAction.SetDuckGain(0.5f), arbiter.onFocusLost(FocusLossKind.TRANSIENT_CAN_DUCK))
    }
}
