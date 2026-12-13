// -----------------------------------------------------------------------------
//  Copyright (c) NoMercy Entertainment
//
//  Licensed under the Apache License, Version 2.0. See LICENSE for details.
//
//  SPDX-License-Identifier: Apache-2.0
// -----------------------------------------------------------------------------

package tv.nomercy.player.core.ports

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import tv.nomercy.player.core.controllers.ComposedPlayer

// Who owns the player, take two.
//
// For as long as this library has had a service at all, the honest answer to
// "who owns the player" was "whoever got there first" — an app-side singleton
// (Hush's PlayerBox, the TV host's equivalent) constructed the player and its
// session the first time a UI surface touched it, and the service merely read
// what that construction had published. That order breaks in exactly one
// place, and it is the place that matters: Android can (and on aggressive OEM
// builds, does) restart a stopped foreground service WITHOUT the activity —
// a cold process that contains a service, no UI, and no player, because the
// object that builds the player was an object graph the UI owned. The service
// comes up, finds no session published, reconciles "stopped", and the app is
// a shell: notification gone, controls gone, nothing to reconnect to.
//
// So the service now constructs too. A consuming app installs a factory —
// the same static-seam shape [MediaNotificationBranding] uses, for the same
// reason: [NoMercyPlaybackService] is a manifest-registered singleton Android
// builds with no constructor the app ever calls, so nothing can be threaded
// to it — and [NoMercyPlaybackService.onCreate] runs it if no host exists
// yet. Whoever needs the player first (UI composition, or a background
// service restart) builds it; the other side adopts the same instance. The
// app's factory body is the app's old singleton-initializer, moved verbatim:
// backend, plugins, branding, anything else process-lifetime the app used to
// do in its holder object.
//
// The scope inside a [PlayerHost] is the host's real lifecycle now — the
// "never cancelled" wart this seam retires. The service BUILDS or ADOPTS; it
// never destroys. Cancelling the scope in onDestroy would reintroduce the
// exact fragility this migration removes: MediaLibraryServices stop and
// start again within one process (an empty session reconcile stops the
// service; a later reconnect rebuilds it), and a cancelled scope under a
// still-registered player turns that ordinary cycle into a zombie —
// confirmed live: with destroy-on-stop, a service stop + reconnect crashed
// the process on plugin re-registration against the by-id player singleton.
// Process death remains the teardown, as it was before this seam; the
// difference is that a background restart now HAS a player to come back to.
public fun interface PlayerHostFactory {
    public fun createPlayerHost(): PlayerHost
}

public class PlayerHost(
    // The player this host owns. Typed as [ComposedPlayer] — the widest type
    // this module knows — because core cannot see the app-facing player types
    // built on top of it; a consumer that built an NMMusicPlayer casts back.
    public val player: ComposedPlayer,
    // The scope the host's own work (plugins, session upkeep, app-side
    // collectors) lives in. Process-lifecycle: the service adopts or builds
    // the host but never tears it down — see this file's header.
    public val scope: CoroutineScope,
    // Teardown hook, run by nobody today. Kept because "the host cannot be
    // released" is a claim best not baked into the type.
    public val dispose: () -> Unit = {},
)

@Volatile
private var installedPlayerHostFactory: PlayerHostFactory? = null

@Volatile
private var ensuredHost: PlayerHost? = null

// Set by the side that BUILT the current host. The service reads it in
// onDestroy to know whether the scope it is looking at is its to cancel —
// a UI-built host outlives the service exactly as the old singleton did.
@Volatile
private var serviceBuilt: Boolean = false

private val hostLock = Any()

public fun PlatformEnvironment.installPlayerHostFactory(factory: PlayerHostFactory) {
    installedPlayerHostFactory = factory
}

// Build-or-adopt, whoever asks first. Idempotent by construction: two racing
// callers (UI composition on main, service.onCreate on main too, but service
// restart races an app cold-start) get the same host out of the lock.
public fun PlatformEnvironment.ensurePlayerHost(): PlayerHost {
    ensuredHost?.let { return it }
    synchronized(hostLock) {
        ensuredHost?.let { return it }
        val factory = installedPlayerHostFactory
            ?: error(
                "No PlayerHostFactory installed. Call installPlayerHostFactory() from " +
                    "Application.onCreate — the service cannot build a player without it.",
            )
        return factory.createPlayerHost().also { ensuredHost = it }
    }
}

// Service-side adoption. Returns true when THIS call built the host.
// Internal: only the service in this module may claim ownership.
internal fun PlatformEnvironment.adoptPlayerHost(): Boolean {
    synchronized(hostLock) {
        if (ensuredHost != null) return false
        ensurePlayerHost()
        serviceBuilt = true
        return true
    }
}
