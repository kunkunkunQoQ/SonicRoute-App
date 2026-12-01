package org.sonicroute.app

import android.content.Context
import android.os.Build
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.sonicroute.core.LanServicePhase
import org.sonicroute.core.LanStopReason
import org.sonicroute.core.PcAudioOffer
import org.sonicroute.platform.LanServerState
import org.sonicroute.platform.SonicRouteRuntime
import org.sonicroute.platform.SonicRouteRuntimeSnapshot

internal class FloatingComputerPanel(private val context: Context, private val runtime: SonicRouteRuntime,
                                    private val open: (String) -> Unit) {
    private val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    val view: View get() = column
    private val names = PairedComputerNames(context)
    private val trust = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private var consents: ComputerConsentView? = null
    private val sharing = ComputerSharingRequests(context, runtime, names) { open("sharing:${it.localId}") }
    private val status = label()
    private val receiver = ActionStrip(context)
    private val peers = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val detail = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private var selectedPeer: String? = null
    private var peersExpanded = false
    private var previous: LanServerState? = null
    private var phase: LanServicePhase? = null
    private var stop: LanStopReason? = null
    private var enabled = false
    private var canPlay = false
    private var canShare = false

    init {
        column.addView(trust)
        column.addView(sharing.view)
        column.addView(status)
        column.addView(receiver)
        column.addView(peers)
        column.addView(detail)
        column.addView(context.rowButton().apply {
            setText(R.string.floating_manage_computers)
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_pc, 0, R.drawable.ic_next, 0)
            setOnClickListener { open("computer") }
        })
    }

    fun render(snap: SonicRouteRuntimeSnapshot) {
        val lan = snap.lan
        if (consents == null && (lan.pendingPairing != null || lan.approvedNearbyPairing != null || lan.aliasBinding != null)) {
            val card = LayoutInflater.from(context).inflate(R.layout.route_pc_consents, trust, false)
            trust.addView(card)
            consents = ComputerConsentView(card, runtime) { open("computer") }
        }
        consents?.render(snap)
        sharing.render(snap)
        val pcm = canPlayPcAudio(snap)
        val share = snap.screenSharing == null && snap.playbackSharing == null && floatingPendingCount(snap) == 0
        if (previous === lan && phase == snap.lifecycle.phase && stop == snap.lifecycle.lastStopReason &&
            enabled == snap.lifecycle.lanEnabled && canPlay == pcm && canShare == share) return
        previous = lan
        phase = snap.lifecycle.phase
        stop = snap.lifecycle.lastStopReason
        enabled = snap.lifecycle.lanEnabled
        canPlay = pcm
        canShare = share
        val online = lan.connectedPeers.distinctBy { it.fingerprintSha256 }
        status.text = context.computerConnectionSummary(snap, online, names)
        receiver.removeAllViews()
        receiver.addView(action(if (enabled) R.string.action_lan_stop else R.string.action_lan_start) {
            if (enabled) {
                if (runtime.currentSnapshot().lifecycle.lanEnabled) runtime.stopLanByUser()
            } else open("receiver")
        })
        if (enabled && online.isEmpty() && lan.trustedPeers.isNotEmpty() && (lan.listening || lan.lastError != null)) {
            receiver.addView(retryButton())
        }
        renderTargets(snap)
    }

    private fun renderTargets(snap: SonicRouteRuntimeSnapshot) {
        val lan = snap.lan
        val trusted = lan.trustedPeers
        selectedPeer = selectedPeer?.takeIf { pin -> trusted.any { it.fingerprintSha256 == pin } }
            ?: trusted.singleOrNull()?.fingerprintSha256
        val online = lan.connectedPeers.mapTo(mutableSetOf()) { it.fingerprintSha256 }
        peers.removeAllViews()
        detail.removeAllViews()
        if (trusted.isEmpty()) return
        if (trusted.size > 1) {
            peers.addView(context.rowButton().apply {
                text = selectedPeer?.let { names.label(lan, it) } ?: context.getString(R.string.floating_choose_computer)
                setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_pc, 0,
                    if (peersExpanded) R.drawable.ic_down else R.drawable.ic_next, 0)
                setOnClickListener { peersExpanded = !peersExpanded; renderTargets(runtime.currentSnapshot()) }
            })
            if (peersExpanded) {
                for (peer in trusted.sortedByDescending { it.fingerprintSha256 in online }) {
                    val pin = peer.fingerprintSha256
                    peers.addView(context.rowButton().apply {
                        val state = context.getString(if (pin in online) R.string.lan_peer_online else R.string.lan_peer_offline)
                        text = context.getString(R.string.floating_computer_state, names.label(lan, pin), state)
                        isSelected = pin == selectedPeer
                        if (isSelected) setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_check, 0)
                        setOnClickListener {
                            selectedPeer = pin
                            peersExpanded = false
                            renderTargets(runtime.currentSnapshot())
                        }
                    })
                }
                return
            }
        }
        val pin = selectedPeer ?: return
        if (pin !in online) {
            val name = names.label(lan, pin)
            detail.addView(label().apply {
                text = context.getString(R.string.floating_computer_state, name, context.getString(R.string.lan_peer_offline))
            })
            if (enabled) {
                detail.addView(label().apply { setText(R.string.pc_reconnect_instructions) })
                if (online.isNotEmpty() && lan.listening) detail.addView(retryButton())
            }
            return
        }
        detail.addView(label().apply { setText(R.string.floating_app_lan) })
        val sid = runtime.captureSessionForPeer(pin)
        if (sid == null) {
            detail.addView(label().apply { setText(R.string.pc_listen_multiple) })
            return
        }
        val selection = lan.pcListening.selection
        val scoped = selection?.takeIf { it.source.peer == pin && it.source.session == sid }
        if (scoped != null) detail.addView(label().apply { text = context.pcListeningDetail(scoped, names.label(lan, pin)) })
        detail.addView(ActionStrip(context).apply {
            val token = scoped?.request
            val source = availablePcAudioSources(lan.pcListening.sources).firstOrNull { it.peer == pin && it.session == sid }
            if (token != null) addView(action(R.string.pc_listen_stop) {
                if (!runtime.stopPcAudio(sid, token)) changed()
            })
            else if (canPlay && selection?.request == null && source != null) {
                addView(action(R.string.pc_listen_action) { if (!runtime.requestPcAudio(sid, pin)) changed() })
                if (source.offer == PcAudioOffer.NEEDS_AUTHORIZATION) {
                    detail.addView(label().apply { setText(R.string.pc_listen_permission) })
                }
            }
            if (canShare) {
                addView(action(R.string.capture_title) { open("audio:$sid") })
                addView(action(if (Build.VERSION.SDK_INT >= 34) R.string.share_screen else R.string.screen_full_action) {
                    open("screen:$sid")
                })
            }
            addView(action(R.string.floating_end_session) { runtime.disconnectPeerSession(pin, sid) })
        })
    }

    private fun changed() { Toast.makeText(context, R.string.pc_listen_changed, Toast.LENGTH_SHORT).show() }

    private fun retryButton() = action(R.string.floating_retry_connection) {
        runtime.retryReceiver()
        Toast.makeText(context, R.string.pc_reconnect_instructions, Toast.LENGTH_LONG).show()
    }

    private fun action(id: Int, click: () -> Unit): Button = context.rowButton(R.style.SonicRoute_ActionButton).apply {
        setText(id)
        filterTouchesWhenObscured = true
        setOnClickListener { click() }
    }

    private fun label() = TextView(context, null, 0, R.style.SonicRoute_Body)

    fun close() {
        column.removeAllViews()
    }
}
