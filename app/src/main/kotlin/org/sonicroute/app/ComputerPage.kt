package org.sonicroute.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.text.BidiFormatter
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.format.Formatter
import android.text.style.TextAppearanceSpan
import android.text.style.TtsSpan
import android.view.View
import android.view.ViewStub
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.sonicroute.core.LanServicePhase
import org.sonicroute.core.LanStopReason
import org.sonicroute.core.TrustedPeer
import org.sonicroute.platform.LanServerState
import org.sonicroute.platform.SonicRouteRuntime
import org.sonicroute.platform.SonicRouteRuntimeSnapshot
import java.util.Locale

internal class ComputerPage(
    private val activity: Activity,
    private val runtime: SonicRouteRuntime,
    saved: Bundle?,
    private val requestNotification: () -> Unit
) {
    private val management = PageDisclosure(activity, R.id.pc_details_toggle, R.id.pc_management,
        saved?.let { it.getBoolean("computerManagement", it.getBoolean("connectionDetails")) } == true) {
        renderManagement(runtime.currentSnapshot())
    }
    private val diagnostics = PageDisclosure(activity, R.id.pc_diagnostics_toggle, R.id.pc_details,
        saved?.getBoolean("connectionDetails") == true) { renderDiagnostics(runtime.currentSnapshot()) }
    private val peerList = activity.findViewById<LinearLayout>(R.id.lan_peers_container)
    private var displayedPeers: List<TrustedPeer>? = null
    private var displayedOnline = emptySet<String>()

    init {
        button(R.id.btn_lan_pair).setOnClickListener { pair() }
        button(R.id.pc_pair_new).setOnClickListener { pair() }
        button(R.id.btn_lan_toggle).setOnClickListener { toggleReceiver() }
        button(R.id.pc_receiver_option).setOnClickListener { toggleReceiver() }
        button(R.id.pc_close_pairing).setOnClickListener { runtime.closePairingWindow() }
        button(R.id.pc_wifi_settings).setOnClickListener {
            runCatching { activity.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }.onFailure {
                Toast.makeText(activity, R.string.settings_unavailable, Toast.LENGTH_SHORT).show()
            }
        }
        button(R.id.pc_reconnect_help).setOnClickListener {
            AlertDialog.Builder(activity).setTitle(R.string.pc_reconnect_steps)
                .setMessage(R.string.pc_reconnect_instructions)
                .setPositiveButton(android.R.string.ok, null).show()
        }
    }

    fun save(out: Bundle) {
        out.putBoolean("computerManagement", management.expanded)
        out.putBoolean("connectionDetails", diagnostics.expanded)
    }

    fun render(snap: SonicRouteRuntimeSnapshot) {
        val state = snap.lan
        val pending = state.pendingPairing != null || state.approvedNearbyPairing != null || state.aliasBinding != null || snap.files.offer != null
        renderConsent(snap, pending)
        val online = state.connectedPeers.distinctBy { it.fingerprintSha256 }
        show(R.id.pc_connection_summary, !pending)
        show(R.id.pc_sharing_actions, online.isNotEmpty() || snap.screenSharing != null || snap.playbackSharing != null)
        if (!pending) renderSummary(snap, online)

        val peerCount = state.trustedPeers.size
        val managementLabel = if (peerCount == 0) activity.getString(R.string.pc_connection_options)
            else activity.resources.getQuantityString(R.plurals.pc_manage_pairing, peerCount, peerCount)
        setText(R.id.pc_details_toggle, managementLabel)
        if (management.expanded) renderManagement(snap)
    }

    private fun renderSummary(snap: SonicRouteRuntimeSnapshot, online: List<TrustedPeer>) {
        val state = snap.lan
        val enabled = snap.lifecycle.lanEnabled
        val hasPeers = state.trustedPeers.isNotEmpty()
        val invite = state.activeInvite != null
        val idle = !invite && online.isEmpty()
        val receiverProblem = enabled && !state.listening && state.lastError != null
        val waitingForNetwork = snap.lifecycle.phase == LanServicePhase.WAITING_FOR_LAN
        val receiverAction = idle && ((!enabled && hasPeers) || receiverProblem)
        val pairAction = idle && !hasPeers && (!enabled || state.listening)
        val wifiAction = idle && waitingForNetwork && !receiverProblem
        val reconnectHelp = idle && state.listening && hasPeers

        val normal = when {
            !enabled -> activity.getString(when (snap.lifecycle.lastStopReason) {
                LanStopReason.PROCESS_RECLAIMED -> R.string.pc_interrupted
                LanStopReason.FGS_START_DENIED -> R.string.pc_failed
                LanStopReason.USER_STOPPED -> R.string.pc_closed
                LanStopReason.NONE -> if (hasPeers) R.string.pc_off else R.string.pc_unpaired
            })
            invite -> activity.getString(R.string.pc_pairing)
            online.size == 1 -> activity.getString(R.string.pc_connected_to, online.single().displayName)
            online.isNotEmpty() -> activity.getString(R.string.pc_online, online.size)
            waitingForNetwork -> activity.getString(R.string.pc_wait_wifi)
            !state.listening -> activity.getString(R.string.pc_starting)
            !hasPeers -> activity.getString(R.string.pc_unpaired)
            else -> activity.getString(R.string.pc_ready)
        }
        val issue = state.lastError?.let { error ->
            activity.getString(when {
                error.startsWith("nsd_") -> R.string.pc_error_discovery
                error == "trust_store_write_failed" -> R.string.pc_error_trust
                error == "network_callback_unavailable" -> R.string.pc_error_network
                else -> R.string.pc_error_receiver
            })
        }
        val status = when {
            issue == null || snap.lifecycle.lastStopReason == LanStopReason.FGS_START_DENIED -> normal
            receiverProblem -> issue
            else -> activity.getString(R.string.pc_state_err, normal, issue)
        }
        setText(R.id.lan_status, status)
        show(R.id.pc_pairing_help, invite)
        if (invite) {
            val name = state.nsdServiceName?.takeIf { state.nsdRegistered && it.isNotBlank() }
            setText(R.id.pc_pairing_help, if (name == null) activity.getString(R.string.pc_discovery_help)
                else activity.getString(R.string.pc_discovery_named, name))
        }
        show(R.id.pc_close_pairing, invite)
        setText(R.id.btn_lan_toggle, activity.getString(if (enabled) R.string.action_lan_stop else R.string.action_lan_start))
        show(R.id.btn_lan_toggle, receiverAction)
        show(R.id.btn_lan_pair, pairAction)
        show(R.id.pc_wifi_settings, wifiAction)
        show(R.id.pc_reconnect_help, reconnectHelp)
        show(R.id.pc_connection_actions, invite || pairAction || receiverAction || wifiAction || reconnectHelp)
    }

    private fun pair() {
        val snap = runtime.currentSnapshot()
        if (snap.lan.activeInvite != null || snap.lan.pendingPairing != null) return
        requestNotification()
        runtime.openPairingWindow()
    }

    private fun toggleReceiver() {
        if (runtime.currentSnapshot().lifecycle.lanEnabled) runtime.stopLanByUser()
        else {
            requestNotification()
            runtime.startLanByUser(openPairing = false)
        }
    }

    private fun renderConsent(snap: SonicRouteRuntimeSnapshot, needed: Boolean) {
        val current: View? = activity.findViewById(R.id.pc_consent)
        val consent = current ?: if (needed) activity.findViewById<ViewStub>(R.id.pc_consent_stub).inflate() else return
        val offer = snap.files.offer
        val approved = snap.lan.approvedNearbyPairing
        val request = snap.lan.pendingPairing ?: approved
        val alias = snap.lan.aliasBinding
        consent.findViewById<View>(R.id.file_offer_box).visibility = if (offer != null) View.VISIBLE else View.GONE
        if (offer != null) {
            setText(R.id.file_offer_text, activity.getString(R.string.incoming_file, offer.peer, offer.name,
                Formatter.formatFileSize(activity, offer.size), offer.folder, offer.fingerprint))
            button(R.id.file_offer_accept).setOnClickListener { runtime.decideFileOffer(offer.id, true) }
            button(R.id.file_offer_reject).setOnClickListener { runtime.decideFileOffer(offer.id, false) }
        }
        show(R.id.lan_pending_box, request != null)
        val codeView = activity.findViewById<TextView>(R.id.lan_verification_code)
        if (request != null) {
            val code = request.verificationCode
            val validCode = code != null && code.length == 8 && code.all { it in '0'..'9' }
            val name = BidiFormatter.getInstance().unicodeWrap(request.displayName.filterNot {
                it.isISOControl() || it in '\u2028'..'\u202e' || it in '\u2066'..'\u2069'
            }.trim().ifEmpty { activity.getString(R.string.nav_pc) })
            setText(R.id.lan_pending_text, when {
                approved === request -> activity.getString(R.string.pc_wait_for_peer_confirmation, name)
                code == null -> activity.getString(R.string.lan_pending_confirm, name, request.peerFingerprintSha256)
                validCode -> activity.getString(R.string.pc_compare_code, name)
                else -> activity.getString(R.string.pc_invalid_code, name)
            })
            codeView.visibility = if (validCode) View.VISIBLE else View.GONE
            if (validCode) {
                val grouped = code.take(4) + " " + code.takeLast(4)
                if (!TextUtils.equals(codeView.text, grouped)) {
                    codeView.text = SpannableStringBuilder(grouped).apply {
                        setSpan(TtsSpan.DigitsBuilder(code).build(), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                }
            } else if (codeView.text.isNotEmpty()) codeView.text = null
            button(R.id.btn_pair_confirm).apply {
                visibility = if (approved === request) View.GONE else View.VISIBLE
                isEnabled = code == null || validCode
                setText(if (code == null) R.string.action_pair_confirm else R.string.pc_codes_match)
                setOnClickListener { runtime.decidePendingPairing(request, true) }
            }
            button(R.id.btn_pair_reject).apply {
                if (approved === request) {
                    setText(android.R.string.cancel)
                    setOnClickListener { runtime.cancelApprovedNearby(request) }
                } else {
                    setText(R.string.action_pair_reject)
                    setOnClickListener { runtime.decidePendingPairing(request, false) }
                }
            }
        } else {
            if (codeView.text.isNotEmpty()) codeView.text = null
            button(R.id.btn_pair_confirm).setOnClickListener(null)
            button(R.id.btn_pair_reject).setOnClickListener(null)
        }
        show(R.id.alias_box, alias != null)
        if (alias != null) {
            setText(R.id.alias_prompt, activity.getString(if (alias.awaitingProof) R.string.alias_waiting else R.string.alias_confirm,
                alias.displayName, alias.peerFingerprintSha256))
            show(R.id.alias_allow, !alias.awaitingProof)
            button(R.id.alias_allow).setOnClickListener { runtime.decideAliasBinding(alias.confirmationId, true) }
            button(R.id.alias_reject).apply {
                setText(if (alias.awaitingProof) android.R.string.cancel else R.string.action_pair_reject)
                setOnClickListener { runtime.decideAliasBinding(alias.confirmationId, false) }
            }
        }
    }

    private fun renderManagement(snap: SonicRouteRuntimeSnapshot) {
        val state = snap.lan
        val enabled = snap.lifecycle.lanEnabled
        show(R.id.pc_pair_new, state.trustedPeers.isNotEmpty() && state.activeInvite == null && state.pendingPairing == null &&
            (!enabled || state.listening))
        val receiverAlreadyShown = activity.findViewById<View>(R.id.pc_connection_summary).visibility == View.VISIBLE &&
            button(R.id.btn_lan_toggle).visibility == View.VISIBLE
        show(R.id.pc_receiver_option, !receiverAlreadyShown)
        setText(R.id.pc_receiver_option, activity.getString(if (enabled) R.string.action_lan_stop else R.string.action_lan_start))
        renderPeers(state)
        if (diagnostics.expanded) renderDiagnostics(snap)
    }

    private fun renderDiagnostics(snap: SonicRouteRuntimeSnapshot) {
        val state = snap.lan
        val none = activity.getString(R.string.none_label)
        val endpoint = state.localIp?.takeIf { state.port > 0 }?.let { "$it:${state.port}" } ?: none
        val discovery = state.nsdServiceName?.takeIf { state.nsdRegistered } ?: activity.getString(R.string.lan_nsd_off)
        setText(R.id.pc_details, activity.getString(R.string.pc_details_value, state.androidFingerprintSha256.ifEmpty { none },
            endpoint, discovery, activity.getString(if (snap.foregroundServiceRunning) R.string.lan_fgs_active else R.string.lan_fgs_off)))
    }

    private fun renderPeers(state: LanServerState) {
        val peers = state.trustedPeers
        val online = state.connectedPeers.mapTo(mutableSetOf()) { it.fingerprintSha256 }
        if (displayedPeers == peers && displayedOnline == online) return
        displayedPeers = peers
        displayedOnline = online
        peerList.removeAllViews()
        val sameNames = peers.groupBy { it.displayName.trim().lowercase(Locale.ROOT) }
        for (peer in peers.sortedByDescending { it.fingerprintSha256 in online }) {
            val matches = sameNames.getValue(peer.displayName.trim().lowercase(Locale.ROOT))
            val name = if (matches.size == 1) peer.displayName else {
                val others = matches.filter { it !== peer }
                val length = others.maxOf { it.fingerprintSha256.commonPrefixWith(peer.fingerprintSha256, true).length + 1 }
                val shortKey = peer.fingerprintSha256.take(maxOf(8, length)).chunked(4).joinToString(" ")
                activity.getString(R.string.pc_named_device, peer.displayName, shortKey)
            }
            val status = activity.getString(if (peer.fingerprintSha256 in online) R.string.lan_peer_online else R.string.lan_peer_offline)
            peerList.addView(activity.rowButton().apply {
                text = SpannableStringBuilder(name).append('\n').append(status, TextAppearanceSpan(activity, R.style.SonicRoute_RowDetail),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_pc, 0, R.drawable.ic_next, 0)
                setOnClickListener { showPeer(peer, name, status) }
            })
        }
    }

    private fun showPeer(peer: TrustedPeer, name: String, status: String) {
        AlertDialog.Builder(activity).setTitle(name)
            .setMessage(activity.getString(R.string.pc_peer_detail, status, peer.fingerprintSha256))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.action_revoke_peer) { _, _ ->
                AlertDialog.Builder(activity).setMessage(activity.getString(R.string.revoke_confirmation, name))
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.action_revoke_peer) { _, _ -> runtime.revokePeer(peer.fingerprintSha256) }.show()
            }.show()
    }

    private fun button(id: Int) = activity.findViewById<Button>(id)

    private fun show(id: Int, visible: Boolean) {
        activity.findViewById<View>(id).visibility = if (visible) View.VISIBLE else View.GONE
    }

    private fun setText(id: Int, value: String) {
        activity.findViewById<TextView>(id).apply { if (!TextUtils.equals(text, value)) text = value }
    }
}
