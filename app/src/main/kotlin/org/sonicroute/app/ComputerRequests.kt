package org.sonicroute.app

import android.content.Context
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.TtsSpan
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import org.sonicroute.core.PendingPairingRequest
import org.sonicroute.core.SrapAliasPrompt
import org.sonicroute.platform.LocalSharingRequest
import org.sonicroute.platform.R as PlatformR
import org.sonicroute.platform.SonicRouteRuntime
import org.sonicroute.platform.SonicRouteRuntimeSnapshot

internal fun floatingPendingCount(snap: SonicRouteRuntimeSnapshot): Int =
    snap.sharingRequests.size + (if (snap.lan.pendingPairing != null || snap.lan.approvedNearbyPairing != null) 1 else 0) +
        (if (snap.lan.aliasBinding != null) 1 else 0)

internal fun floatingPendingKeys(snap: SonicRouteRuntimeSnapshot): Set<String> = buildSet {
    for (request in snap.sharingRequests) if (request.localId != snap.reviewingSharingRequest) add(request.localId)
    snap.lan.pendingPairing?.let { add("pair/${it.inviteIdB64}/${it.peerFingerprintSha256}") }
    snap.lan.aliasBinding?.takeUnless { it.awaitingProof }?.let { add("alias/${it.confirmationId}") }
}

/** The same confirmation card in both entry points. Trust creation always finishes in the activity. */
internal class ComputerConsentView(private val view: View, private val runtime: SonicRouteRuntime,
                                   private val openReview: (() -> Unit)? = null) {
    private val context get() = view.context
    private var pairing: PendingPairingRequest? = null
    private var approved = false
    private var alias: SrapAliasPrompt? = null

    init {
        show(R.id.lan_pending_box, false)
        show(R.id.alias_box, false)
    }

    fun render(snap: SonicRouteRuntimeSnapshot) {
        val active = snap.lan.pendingPairing ?: snap.lan.approvedNearbyPairing
        val waiting = active != null && snap.lan.approvedNearbyPairing === active
        if (pairing !== active || approved != waiting) {
            pairing = active
            approved = waiting
            bindPair(active, waiting)
        }
        if (alias != snap.lan.aliasBinding) {
            alias = snap.lan.aliasBinding
            bindAlias(snap.lan.aliasBinding)
        }
    }

    private fun bindPair(request: PendingPairingRequest?, waiting: Boolean) {
        show(R.id.lan_pending_box, request != null)
        val allow = view.findViewById<Button>(R.id.btn_pair_confirm)
        val refuse = view.findViewById<Button>(R.id.btn_pair_reject)
        val codeView = view.findViewById<TextView>(R.id.lan_verification_code)
        if (request == null) {
            codeView.text = null
            allow.setOnClickListener(null)
            refuse.setOnClickListener(null)
            return
        }
        val code = request.verificationCode
        val valid = code != null && code.length == 8 && code.all { it in '0'..'9' }
        val name = context.computerDisplayName(request.displayName)
        view.findViewById<TextView>(R.id.lan_pending_text).text = when {
            waiting -> context.getString(R.string.pc_wait_for_peer_confirmation, name)
            code == null -> context.getString(R.string.lan_pending_confirm, name, request.peerFingerprintSha256)
            valid -> context.getString(R.string.pc_compare_code, name)
            else -> context.getString(R.string.pc_invalid_code, name)
        }
        show(R.id.lan_verification_code, valid)
        codeView.text = if (valid && code != null) SpannableStringBuilder(code.take(4) + " " + code.takeLast(4)).apply {
            setSpan(TtsSpan.DigitsBuilder(code).build(), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        } else null
        show(R.id.btn_pair_confirm, !waiting)
        allow.isEnabled = code == null || valid
        allow.filterTouchesWhenObscured = true
        allow.setText(when {
            openReview != null -> PlatformR.string.notification_continue
            code == null -> R.string.action_pair_confirm
            else -> R.string.pc_codes_match
        })
        allow.setOnClickListener { if (openReview == null) runtime.decidePendingPairing(request, true) else openReview.invoke() }
        refuse.setText(if (waiting) android.R.string.cancel else R.string.action_pair_reject)
        refuse.filterTouchesWhenObscured = true
        refuse.setOnClickListener {
            if (waiting) runtime.cancelApprovedNearby(request) else runtime.decidePendingPairing(request, false)
        }
    }

    private fun bindAlias(prompt: SrapAliasPrompt?) {
        show(R.id.alias_box, prompt != null)
        val allow = view.findViewById<Button>(R.id.alias_allow)
        val refuse = view.findViewById<Button>(R.id.alias_reject)
        if (prompt == null) {
            allow.setOnClickListener(null)
            refuse.setOnClickListener(null)
            return
        }
        view.findViewById<TextView>(R.id.alias_prompt).text = context.getString(
            if (prompt.awaitingProof) R.string.alias_waiting else R.string.alias_confirm,
            context.computerDisplayName(prompt.displayName), prompt.peerFingerprintSha256)
        show(R.id.alias_allow, !prompt.awaitingProof)
        allow.setText(if (openReview == null) R.string.alias_allow else PlatformR.string.notification_continue)
        allow.filterTouchesWhenObscured = true
        allow.setOnClickListener {
            if (openReview == null) runtime.decideAliasBinding(prompt.confirmationId, true) else openReview.invoke()
        }
        refuse.setText(if (prompt.awaitingProof) android.R.string.cancel else R.string.action_pair_reject)
        refuse.filterTouchesWhenObscured = true
        refuse.setOnClickListener { runtime.decideAliasBinding(prompt.confirmationId, false) }
    }

    private fun show(id: Int, visible: Boolean) {
        view.findViewById<View>(id).visibility = if (visible) View.VISIBLE else View.GONE
    }
}

internal class ComputerSharingRequests(private val context: Context, private val runtime: SonicRouteRuntime,
                                      private val names: PairedComputerNames, private val review: (LocalSharingRequest) -> Unit) {
    val view = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private var requests: List<LocalSharingRequest>? = null
    private var reviewing: String? = null
    private var busySignature: String? = null
    private var lastLan: org.sonicroute.platform.LanServerState? = null

    fun render(snap: SonicRouteRuntimeSnapshot) {
        val incoming = snap.sharingRequests
        val globalBlocked = snap.lan.pendingPairing != null || snap.lan.approvedNearbyPairing != null ||
            snap.lan.aliasBinding != null || snap.reviewingSharingRequest != null
        val targetsSig = incoming.joinToString(";") { "${it.localId}:${runtime.sharingTargetLabel(it).orEmpty()}" }
        val sig = "$globalBlocked|${snap.reusableProjectionPeer}|${snap.screenSharing != null}|${snap.playbackSharing != null}|$targetsSig"
        if (incoming.isEmpty() && requests.isNullOrEmpty()) return
        if (incoming === requests && reviewing == snap.reviewingSharingRequest && busySignature == sig &&
            lastLan?.trustedPeers === snap.lan.trustedPeers && lastLan?.connectedPeers === snap.lan.connectedPeers) return
        requests = incoming
        reviewing = snap.reviewingSharingRequest
        busySignature = sig
        lastLan = snap.lan
        view.removeAllViews()
        for (request in incoming) {
            val current = reviewing == request.localId
            val blocked = globalBlocked ||
                (snap.reusableProjectionPeer != null && snap.reusableProjectionPeer != request.peer) ||
                (request.kind == "screen" && snap.screenSharing != null) ||
                (request.kind == "audio" && snap.playbackSharing != null)
            val peerName = names.label(snap.lan, request.peer)
            val targetLabel = runtime.sharingTargetLabel(request)
            val canReuseNow = snap.reusableProjectionPeer == request.peer &&
                (request.kind == "screen" || request.kind == "audio")
            view.addView(TextView(context, null, 0, R.style.SonicRoute_Body).apply {
                text = when {
                    request.kind == "screen" -> context.getString(R.string.screen_request_from, peerName)
                    targetLabel != null -> context.getString(R.string.audio_app_request_from, peerName, targetLabel)
                    else -> context.getString(R.string.audio_request_from, peerName)
                }
            })
            if (current) view.addView(TextView(context, null, 0, R.style.SonicRoute_RowDetail).apply {
                setText(PlatformR.string.notification_android_confirmation)
            })
            view.addView(ActionStrip(context).apply {
                if (!current) addView(context.rowButton(R.style.SonicRoute_ActionButton).apply {
                    setText(if (canReuseNow) R.string.sharing_start_now else PlatformR.string.notification_allow_sharing)
                    isEnabled = !blocked
                    filterTouchesWhenObscured = true
                    setOnClickListener { review(request) }
                })
                addView(context.rowButton(R.style.SonicRoute_ActionButton).apply {
                    setText(if (current) android.R.string.cancel else R.string.action_pair_reject)
                    filterTouchesWhenObscured = true
                    setOnClickListener { runtime.dismissSharingRequest(request) }
                })
            })
        }
    }
}
