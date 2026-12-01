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
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import org.sonicroute.platform.LauncherCatalogState
import org.sonicroute.platform.SharedPlaybackState
import org.sonicroute.platform.SonicRouteRuntime
import org.sonicroute.platform.SonicRouteRuntimeSnapshot

internal class PlaybackSharingPage(private val page: Activity, private val runtime: SonicRouteRuntime, saved: Bundle?,
                                  private val peerNames: PairedComputerNames) {
    private val button = page.findViewById<Button>(R.id.capture_playback)
    private val status = page.findViewById<TextView>(R.id.capture_playback_status)
    private val volume = CaptureSendVolumeControl(page.findViewById(R.id.capture_volume_row), runtime)
    private var peer = saved?.getString("capturePeer")
    private var session = saved?.getString("captureSession")
    private var reviewId = saved?.getString("captureReview")
    private var picker: AlertDialog? = null
    private var dialogGrant: Long? = null

    init {
        button.setOnClickListener {
            val snap = runtime.currentSnapshot()
            when {
                snap.playbackSharing?.needsAudioScope == true && canChoose(snap) -> showScope(snap, snap.playbackSharing!!)
                snap.playbackSharing != null -> runtime.stopSharingPlayback()
                session == null && snap.screenSharing == null ->
                    picker = chooseProjectionPeer(page, runtime, snap, peerNames, R.string.capture_peer, R.string.capture_description,
                        { pin, sid -> request(pin, sid) })
            }
        }
    }

    fun render(snap: SonicRouteRuntimeSnapshot) {
        val sharing = snap.playbackSharing
        volume.render(sharing)
        if (dialogGrant != null && dialogGrant != sharing?.grantId) dismissPicker()
        val detail = sharing?.let {
            val target = peerNames.label(snap.lan, sharing.peer)
            val app = it.app?.let { name -> snap.audio.appCatalog.entries.find { entry -> entry.packageName == name }?.label ?: name }
            when {
                it.needsAudioScope -> page.getString(
                    if (!canChoose(snap)) R.string.app_catalog_loading
                    else if (Build.VERSION.SDK_INT < 34) R.string.capture_scope_choose
                    else R.string.capture_scope_needed
                )
                !it.ready -> page.getString(R.string.capture_resolving)
                it.recording && it.silenced -> page.getString(R.string.capture_silenced, app ?: page.getString(R.string.capture_device))
                it.recording -> page.getString(R.string.capture_active, app ?: page.getString(R.string.capture_device), target)
                else -> page.getString(R.string.capture_waiting, app ?: page.getString(R.string.capture_device), target)
            }
        }
        renderSharingAction(button, status, snap.lan.connectedPeers.isNotEmpty() && snap.screenSharing == null, detail,
            R.string.capture_title, R.string.capture_stop, R.drawable.ic_music)
        if (sharing?.needsAudioScope == true && canChoose(snap)) {
            button.setText(R.string.capture_scope_action)
            if (page.hasWindowFocus() && picker == null) showScope(snap, sharing)
        } else button.setText(if (sharing == null) R.string.capture_title else R.string.capture_stop)
    }

    fun request(pin: String, sid: String, review: String? = null) {
        if (session != null) return
        dismissPicker()
        reviewId = review
        if (!currentTarget(pin, sid)) { clear(); show(R.string.capture_expired); return }
        peer = pin
        session = sid
        if (page.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) project()
        else page.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), RECORD)
    }

    private fun project() {
        val pin = peer
        val sid = session
        if (pin == null || sid == null || !currentTarget(pin, sid)) { clear(); show(R.string.capture_expired); return }
        runCatching {
            val manager = page.getSystemService(MediaProjectionManager::class.java)
            val intent = if (Build.VERSION.SDK_INT >= 34)
                manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForUserChoice())
            else manager.createScreenCaptureIntent()
            page.startActivityForResult(intent, PROJECT)
        }.onFailure { clear(); show(R.string.capture_refused) }
    }

    private fun canChoose(snap: SonicRouteRuntimeSnapshot) =
        snap.audio.catalogState == LauncherCatalogState.READY || snap.audio.catalogState == LauncherCatalogState.FAILED

    // Standard Android returns a projection token without the selected task's UID.
    // An explicit local audio choice is required before any track or SRAP grant exists.
    private fun showScope(snap: SonicRouteRuntimeSnapshot, state: SharedPlaybackState) {
        if (picker != null || !state.needsAudioScope) return
        fun cancelScope() {
            if (runtime.currentSnapshot().playbackSharing?.grantId == state.grantId) runtime.stopSharingPlayback()
        }
        val choices = snap.audio.appCatalog.entries.filter { !it.isSelf && it.uid % 100000 >= 10000 }
        val recent = snap.media.players.sortedByDescending { it.playing }.map { it.packageName }.distinct()
            .mapNotNull { pkg -> choices.find { it.packageName == pkg } }.take(3)
        val body = android.widget.LinearLayout(page).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            val pad = resources.getDimensionPixelSize(R.dimen.screen_padding)
            setPadding(pad, pad / 2, pad, 0)
            addView(TextView(context, null, 0, R.style.SonicRoute_Body).apply {
                setText(if (Build.VERSION.SDK_INT < 34) R.string.capture_scope_choose else R.string.capture_scope_needed)
            })
        }
        val icons = if (recent.isEmpty()) null else InstalledAppIcons(page)
        fun row(label: String, app: org.sonicroute.core.AppCatalogEntry? = null, click: () -> Unit) {
            body.addView(page.rowButton().apply {
                text = label
                if (app != null) icons?.bind(this, app)
                setOnClickListener { click() }
            })
        }
        fun choose(app: org.sonicroute.core.AppCatalogEntry?) {
            val target = app?.let { runtime.captureSource(it.packageName, it.uid) }
            if (app != null && target == null || !runtime.choosePlaybackScope(state.grantId, target)) {
                show(R.string.capture_refused)
                cancelScope()
            }
            dismissPicker()
        }
        for (app in recent) row(page.getString(R.string.capture_one_app, app.label), app) { choose(app) }
        if (snap.audio.catalogState == LauncherCatalogState.FAILED) row(page.getString(R.string.capture_retry_apps)) {
            dismissPicker()
            runtime.retryAppCatalogIfFailed()
        }
        if (choices.isNotEmpty()) row(page.getString(R.string.capture_other_app)) {
            dismissPicker()
            lateinit var apps: InstalledAppPicker
            apps = InstalledAppPicker(page, R.string.capture_other_app, choices, selected = ::choose, canceled = ::cancelScope, dismissed = {
                if (picker === apps.dialog) { picker = null; dialogGrant = null }
            })
            dialogGrant = state.grantId
            picker = apps.dialog
            apps.show()
        }
        row(page.getString(R.string.capture_device_action)) { choose(null) }
        val dialog = AlertDialog.Builder(page).setTitle(R.string.capture_scope_action).setView(body)
            .setNegativeButton(android.R.string.cancel) { dialog, _ -> dialog.cancel() }.create()
        bindFallback(dialog, state.grantId, icons)
    }

    private fun bindFallback(dialog: AlertDialog, id: Long, icons: InstalledAppIcons?) {
        dialogGrant = id
        picker = dialog
        dialog.setOnCancelListener { if (runtime.currentSnapshot().playbackSharing?.grantId == id) runtime.stopSharingPlayback() }
        dialog.setOnDismissListener {
            icons?.close()
            if (picker === dialog) { picker = null; dialogGrant = null }
        }
        dialog.show()
    }

    fun dismissPicker() {
        val old = picker
        picker = null
        dialogGrant = null
        old?.dismiss()
    }

    fun permissionResult(code: Int, granted: Boolean) {
        if (code == RECORD) { if (granted) project() else { clear(); show(R.string.capture_permission) } }
    }

    fun activityResult(code: Int, result: Int, data: Intent?) {
        if (code != PROJECT) return
        val pin = peer
        val sid = session
        try {
            if (result == Activity.RESULT_OK && data != null &&
                (pin == null || sid == null || !currentTarget(pin, sid) || !runtime.sharePlayback(null, pin, sid, result, data))) {
                show(R.string.capture_refused)
            }
        } finally { clear() }
    }

    fun save(bundle: Bundle) {
        bundle.putString("capturePeer", peer)
        bundle.putString("captureSession", session)
        bundle.putString("captureReview", reviewId)
    }
    val pending get() = session != null
    private fun currentTarget(pin: String, sid: String) = runtime.captureSessionForPeer(pin) == sid &&
        reviewId?.let { runtime.canCompleteSharingReview(it, sid, pin, "audio") } != false
    private fun clear() {
        val finished = reviewId
        peer = null; session = null; reviewId = null
        runtime.finishSharingReview(finished)
    }
    private fun show(id: Int) { Toast.makeText(page, id, Toast.LENGTH_LONG).show() }
    private companion object { const val RECORD = 1401; const val PROJECT = 1402 }
}
