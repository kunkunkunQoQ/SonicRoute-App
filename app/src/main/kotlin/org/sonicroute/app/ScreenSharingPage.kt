package org.sonicroute.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.sonicroute.platform.SonicRouteRuntime
import org.sonicroute.platform.SonicRouteRuntimeSnapshot
import org.sonicroute.core.NotificationPeer

internal fun chooseProjectionPeer(page: Activity, runtime: SonicRouteRuntime, snap: SonicRouteRuntimeSnapshot, names: PairedComputerNames,
    title: Int, guide: Int, selected: (String, String) -> Unit, allowed: List<NotificationPeer>? = null,
    alwaysChoose: Boolean = false): AlertDialog? {
    val peers = snap.lan.connectedPeers.distinctBy { it.fingerprintSha256 }.filter { peer ->
        allowed == null || allowed.any { it.fingerprint == peer.fingerprintSha256 && runtime.captureSessionForPeer(it.fingerprint) == it.session }
    }
    if (peers.isEmpty()) return null
    peers.singleOrNull()?.takeUnless { alwaysChoose }?.let {
        val pin = it.fingerprintSha256
        val sid = runtime.captureSessionForPeer(pin)
        if (sid == null) Toast.makeText(page, R.string.capture_expired, Toast.LENGTH_LONG).show() else selected(pin, sid)
        return null
    }
    val dialog = AlertDialog.Builder(page).setTitle(title).setNegativeButton(android.R.string.cancel, null).create()
    val body = LinearLayout(dialog.context).apply {
        orientation = LinearLayout.VERTICAL
        val pad = resources.getDimensionPixelSize(R.dimen.screen_padding)
        setPadding(pad, pad / 2, pad, 0)
    }
    body.addView(TextView(dialog.context, null, 0, R.style.SonicRoute_Body).apply { setText(guide) })
    for (peer in peers) {
        val pin = peer.fingerprintSha256
        val session = runtime.captureSessionForPeer(pin)
        body.addView(dialog.context.rowButton().apply {
            text = names.label(snap.lan, pin)
            tag = pin
            setOnClickListener {
                dialog.dismiss()
                if (session != null && runtime.captureSessionForPeer(pin) == session) selected(pin, session)
                else Toast.makeText(page, R.string.capture_expired, Toast.LENGTH_LONG).show()
            }
        })
    }
    dialog.setView(ScrollView(dialog.context).apply { addView(body) })
    dialog.show()
    return dialog
}

internal fun renderSharingAction(button: Button, status: TextView, available: Boolean, detail: String?,
    startLabel: Int, stopLabel: Int, icon: Int) {
    val active = detail != null
    button.visibility = if (available || active) View.VISIBLE else View.GONE
    if (button.isActivated != active) {
        button.isActivated = active
        button.setText(if (active) stopLabel else startLabel)
        button.setCompoundDrawablesRelativeWithIntrinsicBounds(if (active) R.drawable.ic_clear else icon, 0,
            if (active) 0 else R.drawable.ic_next, 0)
    }
    status.visibility = if (active) View.VISIBLE else View.GONE
    if (active && status.text != detail) status.text = detail
}

internal class ScreenSharingPage(private val page: Activity, private val runtime: SonicRouteRuntime, saved: Bundle?,
                                private val peerNames: PairedComputerNames) {
    private var peer = saved?.getString("screenPeer")
    private var session = saved?.getString("screenSession")
    private var reviewId = saved?.getString("screenReview")
    private var picker: AlertDialog? = null
    private val button = page.findViewById<Button>(R.id.share_screen)
    private val status = page.findViewById<TextView>(R.id.share_screen_status)
    private val startLabel = if (Build.VERSION.SDK_INT >= 34) R.string.share_screen else R.string.screen_full_action

    init {
        button.setText(startLabel)
        button.setOnClickListener {
            val current = runtime.currentSnapshot()
            if (current.screenSharing != null) {
                runtime.stopSharingScreen()
                return@setOnClickListener
            }
            if (session != null || current.playbackSharing != null) return@setOnClickListener
            val guide = if (Build.VERSION.SDK_INT >= 34) R.string.screen_guide else R.string.screen_full_guide
            picker = chooseProjectionPeer(page, runtime, current, peerNames, R.string.screen_peer, guide, { pin, sid -> requestProjection(pin, sid) })
        }
    }

    val pending get() = session != null
    fun requestProjection(pin: String, sid: String, review: String? = null) {
        if (pending) return
        picker = null
        reviewId = review
        if (!currentTarget(pin, sid)) { clear(); failed(); return }
        peer = pin
        session = sid
        if (page.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) launchProjection()
        else page.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), RECORD)
    }

    fun permissionResult(code: Int, granted: Boolean) {
        if (code != RECORD) return
        if (!granted) Toast.makeText(page, R.string.capture_permission, Toast.LENGTH_LONG).show()
        launchProjection()
    }

    private fun launchProjection() {
        val pin = peer
        val sid = session
        if (pin == null || sid == null || !currentTarget(pin, sid)) {
            clear()
            failed()
            return
        }
        runCatching {
            val manager = page.getSystemService(MediaProjectionManager::class.java)
            val intent = if (Build.VERSION.SDK_INT >= 34)
                manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForUserChoice())
            else manager.createScreenCaptureIntent()
            page.startActivityForResult(intent, PROJECT)
        }.onFailure { clear(); failed() }
    }

    fun render(snap: SonicRouteRuntimeSnapshot) {
        val sharing = snap.screenSharing
        val detail = sharing?.let {
            val target = peerNames.label(snap.lan, sharing.peer)
            val content = page.getString(if (sharing.fullDisplayOnly) R.string.screen_scope_full else R.string.screen_scope_selection)
            page.getString(if (sharing.connected) R.string.screen_sending else R.string.screen_waiting, target, content)
        }
        renderSharingAction(button, status, snap.lan.connectedPeers.isNotEmpty() && snap.playbackSharing == null, detail,
            startLabel, R.string.screen_stop, R.drawable.ic_screen)
    }

    fun dismissPicker() { picker?.dismiss(); picker = null }

    @Suppress("DEPRECATION")
    fun activityResult(code: Int, result: Int, data: Intent?) {
        if (code != PROJECT) return
        val pin = peer
        val sid = session
        try {
            if (result != Activity.RESULT_OK || data == null) return
            val (w, h) = if (Build.VERSION.SDK_INT >= 30) page.windowManager.maximumWindowMetrics.bounds.let { it.width() to it.height() }
                else DisplayMetrics().apply { page.windowManager.defaultDisplay.getRealMetrics(this) }.let { it.widthPixels to it.heightPixels }
            if (pin == null || sid == null || !currentTarget(pin, sid) ||
                !runtime.shareScreen(sid, pin, result, data, w, h, page.resources.displayMetrics.densityDpi)) failed()
        } finally { clear() }
    }

    fun save(bundle: Bundle) {
        bundle.putString("screenPeer", peer)
        bundle.putString("screenSession", session)
        bundle.putString("screenReview", reviewId)
    }
    private fun currentTarget(pin: String, sid: String) = runtime.captureSessionForPeer(pin) == sid &&
        reviewId?.let { runtime.canCompleteSharingReview(it, sid, pin, "screen") } != false
    private fun clear() {
        val finished = reviewId
        peer = null; session = null; reviewId = null
        runtime.finishSharingReview(finished)
    }
    private fun failed() { Toast.makeText(page, R.string.screen_failed, Toast.LENGTH_LONG).show() }
    private companion object { const val PROJECT = 1403; const val RECORD = 1405 }
}
