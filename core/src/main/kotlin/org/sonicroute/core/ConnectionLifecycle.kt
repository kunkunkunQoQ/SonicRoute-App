package org.sonicroute.core

/** Only the same physical listener address can survive a connectivity-service network replacement. */
data class LanListenerAddress(val ipv4: String, val interfaceName: String?, val hotspotPrefix: Int = 0) {
    fun canKeepSocket(next: LanListenerAddress?) = !interfaceName.isNullOrBlank() && this == next

    fun handover(next: LanListenerAddress?, blocked: Boolean, waitAllowed: Boolean): LanHandover = when {
        blocked -> LanHandover.REBIND
        next == null && waitAllowed -> LanHandover.WAIT
        canKeepSocket(next) -> LanHandover.KEEP
        else -> LanHandover.REBIND
    }
}
enum class LanHandover { WAIT, KEEP, REBIND }

enum class LanServicePhase {
    OFF,
    WAITING_FOR_LAN,
    LISTENING_IDLE,
    LISTENING_PAIRING,
    CONNECTED
}

enum class LanStopReason {
    NONE,
    USER_STOPPED,
    PROCESS_RECLAIMED,
    FGS_START_DENIED
}

/**
 * Pure snapshot separating UI, Network Service, Permission Backend, and Audio Session lifecycles.
 * Every background resource decision is derived deterministically from this snapshot.
 */
data class ConnectionLifecycleSnapshot(
    val uiAttached: Boolean = false,
    val lanEnabled: Boolean = false,
    val lanAvailable: Boolean = false,
    val pairingOpen: Boolean = false,
    val activeSessionCount: Int = 0,
    val remoteAudioActive: Boolean = false,
    val localUiAudioActive: Boolean = false,
    val lastStopReason: LanStopReason = LanStopReason.NONE,
    val localRouteActive: Boolean = false
) {
    val phase: LanServicePhase
        get() = when {
            !lanEnabled -> LanServicePhase.OFF
            !lanAvailable -> LanServicePhase.WAITING_FOR_LAN
            activeSessionCount > 0 -> LanServicePhase.CONNECTED
            pairingOpen -> LanServicePhase.LISTENING_PAIRING
            else -> LanServicePhase.LISTENING_IDLE
        }

    val shouldRunForegroundService: Boolean get() = lanEnabled || localRouteActive

    /** An explicit output reserves playback during setup and releases it with the audio operation. */
    val shouldIncludeMediaPlaybackFgsType: Boolean get() = localRouteActive || lanEnabled && (remoteAudioActive || localUiAudioActive)

    /** Socket listener and NSD operate ONLY when LAN (Wi-Fi/Ethernet/local hotspot) is available; never on cellular alone. */
    val shouldBindLanServer: Boolean get() = lanEnabled && lanAvailable
    val shouldAdvertiseNsd: Boolean get() = lanEnabled && lanAvailable

    /** Power optimization: detach audio/volume/Bluetooth observers when UI is hidden AND no PC is connected. */
    val shouldHoldAudioObservers: Boolean get() = uiAttached || activeSessionCount > 0

    val shouldHoldPermissionListeners: Boolean get() = uiAttached || lanEnabled || localRouteActive

    /** Unauthenticated pairing is strictly foreground-UI gated. */
    val canOpenPairing: Boolean get() = uiAttached && lanEnabled && lanAvailable
}

/**
 * Thread-safe state machine governing UI, Network/FGS, Permission, and Audio lifecycles.
 */
class ConnectionLifecycleMachine(persistedWasActiveBeforeKill: Boolean = false) {
    private val lock = Any()
    private var state = ConnectionLifecycleSnapshot(
        uiAttached = false,
        lanEnabled = false,
        lanAvailable = false,
        pairingOpen = false,
        activeSessionCount = 0,
        remoteAudioActive = false,
        localUiAudioActive = false,
        lastStopReason = if (persistedWasActiveBeforeKill) {
            LanStopReason.PROCESS_RECLAIMED
        } else {
            LanStopReason.NONE
        }
    )

    fun snapshot(): ConnectionLifecycleSnapshot = synchronized(lock) { state }

    fun onUiAttached(): ConnectionLifecycleSnapshot = update {
        copy(uiAttached = true)
    }

    /**
     * Leaving the Activity (HOME, app switch, screen lock) MUST close any unconfirmed pairing window
     * and stop UI-only local test audio, while preserving an explicitly enabled PC LAN connection
     * and active remote sessions.
     */
    fun onUiDetached(): ConnectionLifecycleSnapshot = update {
        copy(
            uiAttached = false,
            pairingOpen = false,
            localUiAudioActive = false
        )
    }

    fun onUserStartLan(openPairing: Boolean, currentLanAvailable: Boolean): ConnectionLifecycleSnapshot = update {
        val allowPairing = openPairing && uiAttached && currentLanAvailable
        copy(
            lanEnabled = true,
            lanAvailable = currentLanAvailable,
            pairingOpen = allowPairing,
            lastStopReason = LanStopReason.NONE
        )
    }

    fun onUserOpenPairing(): ConnectionLifecycleSnapshot = update {
        if (!uiAttached || !lanEnabled || !lanAvailable) this
        else copy(pairingOpen = true)
    }

    fun onUserClosePairing(): ConnectionLifecycleSnapshot = update {
        if (!pairingOpen) this else copy(pairingOpen = false)
    }

    /** Stopping PC access releases its sessions independently of local playback. */
    fun onUserStopLan(reason: LanStopReason = LanStopReason.USER_STOPPED): ConnectionLifecycleSnapshot = update {
        copy(
            lanEnabled = false,
            pairingOpen = false,
            activeSessionCount = 0,
            remoteAudioActive = false,
            lastStopReason = reason
        )
    }

    fun onFgsStartFailed(): ConnectionLifecycleSnapshot = update {
        copy(
            lanEnabled = false,
            pairingOpen = false,
            activeSessionCount = 0,
            remoteAudioActive = false,
            localRouteActive = false,
            lastStopReason = if (lanEnabled) LanStopReason.FGS_START_DENIED else lastStopReason
        )
    }

    /**
     * Leaving Wi-Fi (e.g. moving to cellular) tears down LAN sockets/NSD/sessions cleanly without
     * disabling user intent (`lanEnabled` stays true in WAITING_FOR_LAN). Returning to Wi-Fi restores
     * listening automatically for trusted peers without re-opening pairing.
     */
    fun onLanAvailabilityChanged(available: Boolean): ConnectionLifecycleSnapshot = update {
        if (lanAvailable == available) return@update this
        if (!available) {
            copy(
                lanAvailable = false,
                pairingOpen = false,
                activeSessionCount = 0,
                remoteAudioActive = false
            )
        } else {
            copy(lanAvailable = true)
        }
    }

    fun onActiveSessionsChanged(count: Int): ConnectionLifecycleSnapshot = update {
        val safe = count.coerceAtLeast(0)
        copy(
            activeSessionCount = safe,
            remoteAudioActive = if (safe == 0) false else remoteAudioActive
        )
    }

    fun onRemoteAudioActiveChanged(active: Boolean): ConnectionLifecycleSnapshot = update {
        copy(remoteAudioActive = active && activeSessionCount > 0)
    }

    fun onLocalUiAudioActiveChanged(active: Boolean): ConnectionLifecycleSnapshot = update {
        copy(localUiAudioActive = active && uiAttached)
    }

    fun onLocalRouteChanged(active: Boolean): ConnectionLifecycleSnapshot = update { copy(localRouteActive = active) }

    private inline fun update(block: ConnectionLifecycleSnapshot.() -> ConnectionLifecycleSnapshot): ConnectionLifecycleSnapshot {
        return synchronized(lock) {
            state = state.block()
            state
        }
    }
}

/**
 * Pure policy deciding when to automatically start the PC LAN receiver or boot services.
 * Auto-start never opens unauthenticated pairing and never runs without a trusted peer.
 */
object AutoConnectPolicy {
    fun shouldAutoStartLan(
        autoConnectEnabled: Boolean,
        lanEnabled: Boolean,
        hasTrustedPeers: Boolean,
        manuallyStoppedInSession: Boolean
    ): Boolean = autoConnectEnabled && !lanEnabled && hasTrustedPeers && !manuallyStoppedInSession

    fun shouldStartOnBoot(
        bootStartEnabled: Boolean,
        autoConnectEnabled: Boolean,
        hasTrustedPeers: Boolean,
        wantsStandaloneWindow: Boolean
    ): Boolean = bootStartEnabled && (wantsStandaloneWindow || (autoConnectEnabled && hasTrustedPeers))
}
