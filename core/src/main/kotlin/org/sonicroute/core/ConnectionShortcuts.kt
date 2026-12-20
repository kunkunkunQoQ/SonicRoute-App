package org.sonicroute.core

import java.util.UUID

enum class ConnectionAction { LISTEN, STOP_LISTEN, SCREEN, STOP_SCREEN, PHONE_AUDIO, STOP_PHONE_AUDIO, OPEN_PC, STOP_LAN, OPEN_AUDIO, STOP_LOCAL_ROUTE, LOCAL_COPY_GAIN, LOCAL_COPY_DECREASE, LOCAL_COPY_INCREASE, REJECT_SHARING, REVOKE_PROJECTION, STOP_REMOTE_INPUT }

data class NotificationPeer(val fingerprint: String, val session: String)
data class NotificationShare(val target: NotificationPeer, val grant: String)
data class ConnectionShortcut(val action: ConnectionAction, val targets: List<NotificationPeer> = emptyList(),
    val request: String? = null, val choosePeer: Boolean = false, val replaces: NotificationShare? = null,
    val localGain: LocalCopyVolumeChange? = null) {
    val isCopyVolumeStep get() = action == ConnectionAction.LOCAL_COPY_DECREASE || action == ConnectionAction.LOCAL_COPY_INCREASE
    val runsInService get() = when (action) {
        ConnectionAction.STOP_LISTEN, ConnectionAction.STOP_SCREEN, ConnectionAction.STOP_PHONE_AUDIO,
        ConnectionAction.STOP_LAN, ConnectionAction.STOP_LOCAL_ROUTE, ConnectionAction.LOCAL_COPY_GAIN,
        ConnectionAction.LOCAL_COPY_DECREASE, ConnectionAction.LOCAL_COPY_INCREASE,
        ConnectionAction.REJECT_SHARING, ConnectionAction.REVOKE_PROJECTION,
        ConnectionAction.STOP_REMOTE_INPUT -> true
        else -> false
    }
}

/** Each action states one direction. Replaying a start never interprets it as a stop. */
fun connectionShortcuts(connected: List<NotificationPeer>, multiplePeers: Boolean, listening: PcListeningState,
    pcmAvailable: Boolean, screen: NotificationShare?, playback: NotificationShare?, awaitingConsent: Boolean,
    reusableProjection: Boolean = false, idleProjection: Boolean = false): List<ConnectionShortcut> {
    val peers = connected.sortedBy { it.fingerprint }
    if (peers.isEmpty()) return listOf(ConnectionShortcut(ConnectionAction.OPEN_PC), ConnectionShortcut(ConnectionAction.STOP_LAN))
    val actions = mutableListOf<ConnectionShortcut>()
    val selection = listening.selection
    if (selection?.request != null) {
        val source = NotificationPeer(selection.source.peer, selection.source.session)
        if (source in peers) actions += ConnectionShortcut(ConnectionAction.STOP_LISTEN, listOf(source), selection.request)
    } else if (pcmAvailable) {
        val offers = listening.sources.filter { it.offer == PcAudioOffer.AVAILABLE || it.offer == PcAudioOffer.NEEDS_AUTHORIZATION }
        val targets = peers.filter { target -> offers.any { it.peer == target.fingerprint && it.session == target.session } }
        if (targets.isNotEmpty()) actions += ConnectionShortcut(ConnectionAction.LISTEN, targets, choosePeer = multiplePeers)
    }
    if (playback != null) actions += ConnectionShortcut(ConnectionAction.STOP_PHONE_AUDIO, listOf(playback.target), playback.grant)
    else if (!awaitingConsent) {
        val screenReplace = screen?.takeUnless { reusableProjection && peers.singleOrNull() == it.target }
        actions += ConnectionShortcut(ConnectionAction.PHONE_AUDIO, peers, choosePeer = multiplePeers, replaces = screenReplace)
    }
    if (screen != null) actions += ConnectionShortcut(ConnectionAction.STOP_SCREEN, listOf(screen.target), screen.grant)
    else if (!awaitingConsent) {
        val playbackReplace = playback?.takeUnless { reusableProjection && peers.singleOrNull() == it.target }
        actions += ConnectionShortcut(ConnectionAction.SCREEN, peers, choosePeer = multiplePeers, replaces = playbackReplace)
    }
    if (awaitingConsent && actions.size < 3) actions += ConnectionShortcut(ConnectionAction.OPEN_PC)
    if (idleProjection && !awaitingConsent && screen == null && playback == null) {
        val revoke = ConnectionShortcut(ConnectionAction.REVOKE_PROJECTION)
        if (actions.size < 3) actions += revoke
        else actions[actions.lastIndex] = revoke
    }
    return actions
}

/** Opaque IDs are the only data placed into each immutable PendingIntent. A volume key may repeat on its verified copy. */
class ConnectionActionTickets {
    private val tickets = mutableMapOf<ConnectionShortcut, String>()

    @Synchronized fun publish(actions: List<ConnectionShortcut>): Map<ConnectionShortcut, String> {
        tickets.keys.retainAll(actions.toSet())
        for (action in actions) tickets.getOrPut(action) { UUID.randomUUID().toString() }
        return tickets.toMap()
    }

    @Synchronized fun take(id: String, current: List<ConnectionShortcut>, service: Boolean, foregroundUnlocked: Boolean): ConnectionShortcut? {
        val action = tickets.entries.firstOrNull { it.value == id }?.key ?: return null
        if (action.runsInService != service || !service && !foregroundUnlocked || action !in current) return null
        if (!action.isCopyVolumeStep) tickets.remove(action)
        return action
    }
}
