package org.sonicroute.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.TextAppearanceSpan
import android.view.View
import android.view.ViewStub
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import org.sonicroute.core.LanServicePhase
import org.sonicroute.core.LanStopReason
import org.sonicroute.core.TrustedPeer
import org.sonicroute.platform.LanServerState
import org.sonicroute.platform.LocalSharingRequest
import org.sonicroute.platform.ProjectionKeepAliveMode
import org.sonicroute.platform.RemoteInputEngineKind
import org.sonicroute.platform.SonicRouteRuntime
import org.sonicroute.platform.SonicRouteRuntimeSnapshot

internal fun Context.computerConnectionSummary(snap: SonicRouteRuntimeSnapshot, online: List<TrustedPeer>,
                                              names: PairedComputerNames): String {
    val state = snap.lan
    val summary = when {
        !snap.lifecycle.lanEnabled -> getString(when (snap.lifecycle.lastStopReason) {
            LanStopReason.PROCESS_RECLAIMED -> R.string.pc_interrupted
            LanStopReason.FGS_START_DENIED -> R.string.pc_failed
            LanStopReason.USER_STOPPED -> R.string.pc_closed
            LanStopReason.NONE -> if (state.trustedPeers.isEmpty()) R.string.pc_no_paired_computer else R.string.pc_off
        })
        state.activeInvite != null && state.pendingPairing == null && state.approvedNearbyPairing == null &&
            state.aliasBinding == null -> getString(R.string.pc_pairing)
        online.size == 1 -> getString(R.string.pc_connected_to, names.label(state, online.single().fingerprintSha256))
        online.isNotEmpty() -> getString(R.string.pc_online, online.size)
        snap.lifecycle.phase == LanServicePhase.WAITING_FOR_LAN -> getString(R.string.pc_wait_wifi)
        !state.listening -> getString(R.string.pc_starting)
        state.trustedPeers.isEmpty() -> getString(R.string.pc_no_paired_computer)
        else -> getString(R.string.pc_ready)
    }
    val normal = if (state.hotspot && state.listening) getString(R.string.pc_hotspot, summary) else summary
    val error = state.lastError ?: return normal
    if (snap.lifecycle.lastStopReason == LanStopReason.FGS_START_DENIED) return normal
    val issue = getString(when {
        error.startsWith("nsd_") -> R.string.pc_error_discovery
        error == "trust_store_write_failed" -> R.string.pc_error_trust
        error == "network_callback_unavailable" -> R.string.pc_error_network
        else -> R.string.pc_error_receiver
    })
    return if (snap.lifecycle.lanEnabled && !state.listening) issue else getString(R.string.pc_state_err, normal, issue)
}

internal class ComputerPage(
    private val activity: Activity,
    private val runtime: SonicRouteRuntime,
    saved: Bundle?,
    private val peerNames: PairedComputerNames,
    private val requestNotification: () -> Unit,
    reviewSharing: (LocalSharingRequest) -> Unit
) {
    private val preferences = PageDisclosure(activity, R.id.pc_preferences_toggle, R.id.pc_preferences,
        saved?.getBoolean("computerPreferences") == true) {
        renderPreferences(runtime.currentSnapshot())
    }
    private val management = PageDisclosure(activity, R.id.pc_details_toggle, R.id.pc_management,
        saved?.let { it.getBoolean("computerManagement", it.getBoolean("connectionDetails")) } == true) {
        renderManagement(runtime.currentSnapshot())
    }
    private val diagnostics = PageDisclosure(activity, R.id.pc_diagnostics_toggle, R.id.pc_details,
        saved?.getBoolean("connectionDetails") == true) { renderDiagnostics(runtime.currentSnapshot()) }
    private val peerList = activity.findViewById<LinearLayout>(R.id.lan_peers_container)
    private var displayedPeers: List<TrustedPeer>? = null
    private var displayedOnline = emptySet<String>()
    private var consentView: ComputerConsentView? = null
    private val sharingRequests = ComputerSharingRequests(activity, runtime, peerNames, reviewSharing)

    init {
        activity.findViewById<LinearLayout>(R.id.pc_sharing_requests).addView(sharingRequests.view)
        button(R.id.btn_lan_pair).setOnClickListener { pair() }
        button(R.id.pc_pair_new).setOnClickListener { pair() }
        button(R.id.pc_receiver_option).setOnClickListener { toggleReceiver() }
        activity.findViewById<Switch>(R.id.pc_auto_connect).setOnCheckedChangeListener { _, enabled ->
            if (runtime.autoConnectLanEnabled != enabled) {
                if (enabled && runtime.currentSnapshot().lan.trustedPeers.isNotEmpty()) requestNotification()
                runtime.setAutoConnectLanEnabled(enabled)
            }
        }
        activity.findViewById<Switch>(R.id.pc_sharing_alert).setOnCheckedChangeListener { _, enabled ->
            if (runtime.sharingAlertEnabled != enabled) {
                if (enabled) requestNotification()
                runtime.setSharingAlertEnabled(enabled)
            }
        }
        button(R.id.pc_projection_keep_alive).setOnClickListener { chooseProjectionKeepAlive() }
        button(R.id.pc_revoke_projection).setOnClickListener { runtime.stopAllSharing() }
        activity.findViewById<Switch>(R.id.pc_mirror_clipboard).setOnClickListener {
            val toggle = it as Switch
            runtime.mirrorClipboardEnabled = toggle.isChecked
            toggle.isChecked = runtime.mirrorClipboardEnabled
        }
        activity.findViewById<Switch>(R.id.pc_remote_input).setOnCheckedChangeListener { _, enabled ->
            if (runtime.remoteInputEnabled != enabled) {
                runtime.setRemoteInputEnabled(enabled)
                val st = runtime.currentSnapshot().remoteInput
                if (enabled && !st.accessibilityReady && !st.privilegedBackendReady && !st.privilegedVerifying) {
                    showRemoteInputSetupDialog()
                }
            }
        }
        button(R.id.pc_remote_input_setup).setOnClickListener { showRemoteInputSetupDialog() }
        button(R.id.pc_remote_input_stop).setOnClickListener { runtime.stopRemoteInputByUser() }
        button(R.id.pc_remote_input_setup_live).setOnClickListener { showRemoteInputSetupDialog() }
        button(R.id.pc_remote_input_stop_live).setOnClickListener { runtime.stopRemoteInputByUser() }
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
        out.putBoolean("computerPreferences", preferences.expanded)
        out.putBoolean("computerManagement", management.expanded)
        out.putBoolean("connectionDetails", diagnostics.expanded)
    }

    fun showManagement() {
        management.show(true)
        renderManagement(runtime.currentSnapshot())
    }

    fun render(snap: SonicRouteRuntimeSnapshot) {
        val state = snap.lan
        val pending = state.pendingPairing != null || state.approvedNearbyPairing != null || state.aliasBinding != null
        if (pending && consentView == null) {
            val view = activity.findViewById<ViewStub>(R.id.pc_consent_stub).inflate()
            consentView = ComputerConsentView(view, runtime)
        }
        consentView?.render(snap)
        sharingRequests.render(snap)
        activity.findViewById<Switch>(R.id.pc_mirror_clipboard).apply {
            visibility = if (snap.screenSharing?.connected == true) View.VISIBLE else View.GONE
            isChecked = runtime.mirrorClipboardEnabled
        }
        val online = state.connectedPeers.distinctBy { it.fingerprintSha256 }
        show(R.id.pc_sharing_actions, online.isNotEmpty() || snap.screenSharing != null || snap.playbackSharing != null || snap.reusableProjectionPeer != null)
        show(R.id.pc_projection_standby_row, snap.reusableProjectionPeer != null && snap.screenSharing == null && snap.playbackSharing == null)
        renderSummary(snap, online, pending)

        val peerCount = state.trustedPeers.size
        val managementLabel = if (peerCount == 0) activity.getString(R.string.pc_connection_options)
            else activity.resources.getQuantityString(R.plurals.pc_manage_pairing, peerCount, peerCount)
        setText(R.id.pc_details_toggle, managementLabel)
        if (management.expanded) renderManagement(snap)
    }

    private fun renderSummary(snap: SonicRouteRuntimeSnapshot, online: List<TrustedPeer>, pending: Boolean) {
        val state = snap.lan
        val enabled = snap.lifecycle.lanEnabled
        val hasPeers = state.trustedPeers.isNotEmpty()
        val invite = !pending && state.activeInvite != null
        val idle = !pending && !invite && online.isEmpty()
        val receiverProblem = enabled && !state.listening && state.lastError != null
        val waitingForNetwork = snap.lifecycle.phase == LanServicePhase.WAITING_FOR_LAN
        val pairAction = idle && !hasPeers && (!enabled || state.listening)
        val wifiAction = idle && waitingForNetwork && !receiverProblem
        val reconnectHelp = idle && state.listening && hasPeers

        show(R.id.lan_status, !pending)
        setText(R.id.lan_status, activity.computerConnectionSummary(snap, online, peerNames))
        show(R.id.pc_pairing_help, invite || pairAction)
        if (invite) {
            val name = state.nsdServiceName?.takeIf { state.nsdRegistered && it.isNotBlank() }
            val help = if (name == null) activity.getString(R.string.pc_discovery_help)
                else activity.getString(R.string.pc_discovery_named, name)
            setText(R.id.pc_pairing_help, help + "\n" + state.localIp + ":" + state.port)
        } else if (pairAction) setText(R.id.pc_pairing_help, activity.getString(R.string.pc_unpaired))
        show(R.id.pc_close_pairing, invite)
        setText(R.id.pc_receiver_option, activity.getString(if (enabled) R.string.action_lan_stop else R.string.action_lan_start))
        show(R.id.btn_lan_pair, pairAction)
        show(R.id.pc_wifi_settings, wifiAction)
        show(R.id.pc_reconnect_help, reconnectHelp)
        renderPreferencesHeader(snap)
        renderRemoteInput(snap)
        if (preferences.expanded) renderPreferences(snap)
    }

    private fun renderPreferencesHeader(snap: SonicRouteRuntimeSnapshot) {
        val parts = ArrayList<String>(3)
        parts += activity.getString(
            if (snap.remoteInput.enabledByUser) R.string.pc_preferences_control_on
            else R.string.pc_preferences_control_off
        )
        parts += activity.getString(keepAliveModeLabel(snap.projectionKeepAliveMode))
        if (snap.autoConnectLanEnabled) parts += activity.getString(R.string.pc_preferences_auto_on)
        val summary = parts.joinToString(" · ")
        val label = SpannableStringBuilder(activity.getString(R.string.pc_preferences_title))
            .append('\n')
            .append(summary, TextAppearanceSpan(activity, R.style.SonicRoute_RowDetail), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        activity.findViewById<TextView>(R.id.pc_preferences_toggle).apply {
            if (!TextUtils.equals(text, label)) text = label
        }
    }

    private fun renderPreferences(snap: SonicRouteRuntimeSnapshot) {
        activity.findViewById<Switch>(R.id.pc_auto_connect).let { sw ->
            if (sw.isChecked != snap.autoConnectLanEnabled) sw.isChecked = snap.autoConnectLanEnabled
        }
        activity.findViewById<Switch>(R.id.pc_sharing_alert).let { sw ->
            if (sw.isChecked != snap.sharingAlertEnabled) sw.isChecked = snap.sharingAlertEnabled
        }
        val modeLabel = activity.getString(keepAliveModeLabel(snap.projectionKeepAliveMode))
        setText(R.id.pc_projection_keep_alive, activity.getString(R.string.pc_projection_keep_alive_value, modeLabel))
        renderRemoteInput(snap)
    }

    private fun renderRemoteInput(snap: SonicRouteRuntimeSnapshot) {
        val ri = snap.remoteInput
        activity.findViewById<Switch>(R.id.pc_remote_input).let { sw ->
            if (sw.isChecked != ri.enabledByUser) sw.isChecked = ri.enabledByUser
        }
        val statusText = when {
            !ri.enabledByUser -> activity.getString(R.string.pc_remote_input_hint)
            ri.active && ri.pausedForLock -> activity.getString(R.string.pc_remote_input_paused)
            ri.active -> {
                val peerLabel = peerNames.label(snap.lan, ri.activePeer!!)
                val engineRes = if (ri.activeEngine == RemoteInputEngineKind.PRIVILEGED)
                    R.string.pc_remote_input_engine_privileged else R.string.pc_remote_input_engine_a11y
                activity.getString(R.string.pc_remote_input_active_fmt, peerLabel, activity.getString(engineRes))
            }
            ri.privilegedBackendReady -> activity.getString(R.string.pc_remote_input_ready_privileged)
            ri.privilegedVerifying -> activity.getString(R.string.pc_remote_input_ready_privileged)
            ri.accessibilityReady && ri.privilegedDeniedReason == "miui_security_input_disabled" ->
                activity.getString(R.string.pc_remote_input_miui_fallback)
            ri.accessibilityReady -> activity.getString(R.string.pc_remote_input_ready_a11y)
            ri.privilegedDeniedReason == "miui_security_input_disabled" ->
                activity.getString(R.string.pc_remote_input_miui_needed)
            else -> activity.getString(R.string.pc_remote_input_setup_needed)
        }
        setText(R.id.pc_remote_input_status, statusText)
        val needSetupBtn = ri.enabledByUser && !ri.accessibilityReady && !ri.privilegedBackendReady && !ri.privilegedVerifying
        val showStopBtn = ri.active
        show(R.id.pc_remote_input_setup, needSetupBtn)
        show(R.id.pc_remote_input_stop, showStopBtn)
        show(R.id.pc_remote_input_actions, needSetupBtn || showStopBtn)

        val showLiveBar = showStopBtn || needSetupBtn
        show(R.id.pc_remote_input_live_bar, showLiveBar)
        if (showLiveBar) {
            setText(R.id.pc_remote_input_live_status, statusText)
            show(R.id.pc_remote_input_setup_live, needSetupBtn)
            show(R.id.pc_remote_input_stop_live, showStopBtn)
        }
    }

    private fun showRemoteInputSetupDialog() {
        val messageRes = if (Build.VERSION.SDK_INT >= 33) {
            R.string.pc_remote_input_guide_api33
        } else {
            R.string.pc_remote_input_guide_legacy
        }
        val builder = AlertDialog.Builder(activity)
            .setTitle(R.string.pc_remote_input_setup_title)
            .setMessage(messageRes)
            .setPositiveButton(R.string.pc_remote_input_open_a11y) { _, _ ->
                runCatching { activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }.onFailure {
                    Toast.makeText(activity, R.string.settings_unavailable, Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
        if (Build.VERSION.SDK_INT >= 33) {
            builder.setNeutralButton(R.string.pc_remote_input_open_app_info) { _, _ ->
                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", activity.packageName, null)
                }
                runCatching { activity.startActivity(intent) }.onFailure {
                    Toast.makeText(activity, R.string.settings_unavailable, Toast.LENGTH_SHORT).show()
                }
            }
        }
        builder.show()
    }

    private fun keepAliveModeLabel(mode: ProjectionKeepAliveMode): Int = when (mode) {
        ProjectionKeepAliveMode.ONE_MINUTE -> R.string.pc_projection_keep_alive_1m
        ProjectionKeepAliveMode.FIFTEEN_MINUTES -> R.string.pc_projection_keep_alive_15m
        ProjectionKeepAliveMode.SESSION -> R.string.pc_projection_keep_alive_session
    }

    private fun chooseProjectionKeepAlive() {
        val modes = arrayOf(
            ProjectionKeepAliveMode.SESSION,
            ProjectionKeepAliveMode.FIFTEEN_MINUTES,
            ProjectionKeepAliveMode.ONE_MINUTE
        )
        val labels = modes.map { activity.getString(keepAliveModeLabel(it)) }.toTypedArray()
        val current = modes.indexOf(runtime.projectionKeepAliveMode).coerceAtLeast(0)
        AlertDialog.Builder(activity)
            .setTitle(R.string.pc_projection_keep_alive)
            .setSingleChoiceItems(labels, current) { dialog, which ->
                runtime.setProjectionKeepAliveMode(modes[which])
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun pair() {
        val snap = runtime.currentSnapshot()
        if (snap.lan.activeInvite != null || snap.lan.pendingPairing != null) return
        requestNotification()
        runtime.openPairingWindow()
    }

    private fun toggleReceiver() {
        if (runtime.currentSnapshot().lifecycle.lanEnabled) runtime.stopLanByUser()
        else startReceiver()
    }

    fun startReceiver() {
        if (!runtime.currentSnapshot().lifecycle.lanEnabled) {
            requestNotification()
            runtime.startLanByUser(openPairing = false)
        }
    }

    private fun renderManagement(snap: SonicRouteRuntimeSnapshot) {
        val state = snap.lan
        val enabled = snap.lifecycle.lanEnabled
        show(R.id.pc_pair_new, state.trustedPeers.isNotEmpty() && state.activeInvite == null && state.pendingPairing == null &&
            (!enabled || state.listening))
        renderPeers(state)
        if (diagnostics.expanded) renderDiagnostics(snap)
    }

    private fun renderDiagnostics(snap: SonicRouteRuntimeSnapshot) {
        val state = snap.lan
        val none = activity.getString(R.string.none_label)
        val endpoint = state.localIp?.takeIf { state.port > 0 }?.let { "$it:${state.port}" } ?: none
        val discovery = state.nsdServiceName?.takeIf { state.nsdRegistered } ?: activity.getString(R.string.lan_nsd_off)
        setText(R.id.pc_details, activity.getString(R.string.pc_details_value, state.androidFingerprintSha256.ifEmpty { none },
            endpoint, discovery, activity.getString(if (snap.lifecycle.lanEnabled && snap.foregroundServiceRunning)
                R.string.lan_fgs_active else R.string.lan_fgs_off)))
    }

    private fun renderPeers(state: LanServerState) {
        val peers = state.trustedPeers
        val online = state.connectedPeers.mapTo(mutableSetOf()) { it.fingerprintSha256 }
        if (displayedPeers == peers && displayedOnline == online) return
        displayedPeers = peers
        displayedOnline = online
        peerList.removeAllViews()
        for (peer in peers.sortedByDescending { it.fingerprintSha256 in online }) {
            val name = peerNames.label(state, peer.fingerprintSha256)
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
        val session = runtime.captureSessionForPeer(peer.fingerprintSha256)
        val builder = AlertDialog.Builder(activity).setTitle(name)
            .setMessage(activity.getString(R.string.pc_peer_detail, status, peer.fingerprintSha256))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.action_revoke_peer) { _, _ ->
                AlertDialog.Builder(activity).setMessage(activity.getString(R.string.revoke_confirmation, name))
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.action_revoke_peer) { _, _ -> runtime.revokePeer(peer.fingerprintSha256) }.show()
            }
        if (session != null) builder.setNeutralButton(R.string.floating_end_session) { _, _ ->
            runtime.disconnectPeerSession(peer.fingerprintSha256, session)
        }
        builder.show()
    }

    private fun button(id: Int) = activity.findViewById<Button>(id)

    private fun show(id: Int, visible: Boolean) {
        activity.findViewById<View>(id).visibility = if (visible) View.VISIBLE else View.GONE
    }

    private fun setText(id: Int, value: String) {
        activity.findViewById<TextView>(id).apply { if (!TextUtils.equals(text, value)) text = value }
    }
}
