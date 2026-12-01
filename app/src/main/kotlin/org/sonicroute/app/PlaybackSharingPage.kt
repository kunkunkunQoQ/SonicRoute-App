package org.sonicroute.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import org.sonicroute.core.AppCatalogEntry
import org.sonicroute.platform.LauncherCatalogState
import org.sonicroute.platform.SharedPlaybackState
import org.sonicroute.platform.SonicRouteRuntime
import org.sonicroute.platform.SonicRouteRuntimeSnapshot

internal fun Activity.createProjectionConsentIntent(): Intent {
    val manager = getSystemService(MediaProjectionManager::class.java)
    return if (Build.VERSION.SDK_INT >= 34)
        manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForUserChoice())
    else manager.createScreenCaptureIntent()
}

@Suppress("DEPRECATION")
internal fun Activity.projectionDisplaySize(): Pair<Int, Int> =
    if (Build.VERSION.SDK_INT >= 30) windowManager.maximumWindowMetrics.bounds.let { it.width() to it.height() }
    else DisplayMetrics().apply { windowManager.defaultDisplay.getRealMetrics(this) }.let { it.widthPixels to it.heightPixels }

internal fun canChoosePlaybackScope(snap: SonicRouteRuntimeSnapshot) =
    snap.audio.catalogState == LauncherCatalogState.READY || snap.audio.catalogState == LauncherCatalogState.FAILED

internal fun playbackScopeChoices(snap: SonicRouteRuntimeSnapshot): List<AppCatalogEntry> =
    snap.audio.appCatalog.entries.filter { !it.isSelf && it.uid % 100000 >= 10000 }

internal fun playbackScopeRecentApps(snap: SonicRouteRuntimeSnapshot, choices: List<AppCatalogEntry>): List<AppCatalogEntry> =
    snap.media.players.sortedByDescending { it.playing }.map { it.packageName }.distinct()
        .mapNotNull { pkg -> choices.find { it.packageName == pkg } }.take(3)

internal fun Context.applyPlaybackScopeChoice(
    runtime: SonicRouteRuntime,
    grantId: Long,
    app: AppCatalogEntry?
): Boolean {
    val target = app?.let { runtime.captureSource(it.packageName, it.uid) }
    if (app != null && target == null || !runtime.choosePlaybackScope(grantId, target)) {
        Toast.makeText(this, R.string.capture_refused, Toast.LENGTH_LONG).show()
        if (runtime.currentSnapshot().playbackSharing?.grantId == grantId) runtime.stopSharingPlayback()
        return false
    }
    return true
}

/** Audio-scope chooser dialog used inside MainActivity (the floating ball embeds its own inline view). */
internal class PlaybackScopeDialog(
    private val activity: Activity,
    private val runtime: SonicRouteRuntime
) {
    private var picker: AlertDialog? = null
    private var dialogGrant: Long? = null

    val isShowing: Boolean get() = picker != null

    fun syncGrant(currentGrantId: Long?) {
        if (dialogGrant != null && dialogGrant != currentGrantId) dismiss()
    }

    // Standard Android returns a projection token without the selected task's UID.
    // An explicit local audio choice is required before any track or SRAP grant exists.
    fun show(snap: SonicRouteRuntimeSnapshot, state: SharedPlaybackState) {
        if (picker != null || !state.needsAudioScope) return
        fun cancelScope() {
            if (runtime.currentSnapshot().playbackSharing?.grantId == state.grantId) runtime.stopSharingPlayback()
        }
        val choices = playbackScopeChoices(snap)
        val recent = playbackScopeRecentApps(snap, choices)
        val body = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            val pad = resources.getDimensionPixelSize(R.dimen.screen_padding)
            setPadding(pad, pad / 2, pad, 0)
            addView(TextView(context, null, 0, R.style.SonicRoute_Body).apply {
                setText(if (Build.VERSION.SDK_INT < 34) R.string.capture_scope_choose else R.string.capture_scope_needed)
            })
        }
        val icons = if (recent.isEmpty()) null else InstalledAppIcons(activity)
        fun row(label: String, app: AppCatalogEntry? = null, click: () -> Unit) {
            body.addView(activity.rowButton().apply {
                text = label
                if (app != null) icons?.bind(this, app)
                setOnClickListener { click() }
            })
        }
        fun choose(app: AppCatalogEntry?) {
            activity.applyPlaybackScopeChoice(runtime, state.grantId, app)
            dismiss()
        }
        for (app in recent) row(activity.getString(R.string.capture_one_app, app.label), app) { choose(app) }
        if (snap.audio.catalogState == LauncherCatalogState.FAILED) row(activity.getString(R.string.capture_retry_apps)) {
            dismiss()
            runtime.retryAppCatalogIfFailed()
        }
        if (choices.isNotEmpty()) row(activity.getString(R.string.capture_other_app)) {
            dismiss()
            lateinit var apps: InstalledAppPicker
            apps = InstalledAppPicker(activity, R.string.capture_other_app, choices, selected = ::choose, canceled = ::cancelScope, dismissed = {
                if (picker === apps.dialog) { picker = null; dialogGrant = null }
            })
            dialogGrant = state.grantId
            picker = apps.dialog
            apps.show()
        }
        row(activity.getString(R.string.capture_device_action)) { choose(null) }
        val dialog = AlertDialog.Builder(activity).setTitle(R.string.capture_scope_action).setView(body)
            .setNegativeButton(android.R.string.cancel) { d, _ -> d.cancel() }.create()
        dialogGrant = state.grantId
        picker = dialog
        dialog.setOnCancelListener { cancelScope() }
        dialog.setOnDismissListener {
            icons?.close()
            if (picker === dialog) { picker = null; dialogGrant = null }
        }
        dialog.show()
    }

    fun dismiss() {
        val old = picker
        picker = null
        dialogGrant = null
        old?.dismiss()
    }
}

internal class PlaybackSharingPage(private val page: Activity, private val runtime: SonicRouteRuntime, saved: Bundle?,
                                  private val peerNames: PairedComputerNames) {
    private val button = page.findViewById<Button>(R.id.capture_playback)
    private val status = page.findViewById<TextView>(R.id.capture_playback_status)
    private val volume = CaptureSendVolumeControl(page.findViewById(R.id.capture_volume_row), runtime)
    private val scopeDialog = PlaybackScopeDialog(page, runtime)
    private val floatingHost get() = page.application as? SonicRouteApplication
    private var peer = saved?.getString("capturePeer")
    private var session = saved?.getString("captureSession")
    private var reviewId = saved?.getString("captureReview")
    private var peerPicker: AlertDialog? = null

    init {
        button.setOnClickListener {
            val snap = runtime.currentSnapshot()
            when {
                snap.playbackSharing?.needsAudioScope == true && canChoosePlaybackScope(snap) ->
                    scopeDialog.show(snap, snap.playbackSharing!!)
                snap.playbackSharing != null -> runtime.stopSharingPlayback()
                session == null && snap.screenSharing == null ->
                    peerPicker = chooseProjectionPeer(page, runtime, snap, peerNames, R.string.capture_peer, R.string.capture_description,
                        { pin, sid -> request(pin, sid) })
            }
        }
    }

    fun render(snap: SonicRouteRuntimeSnapshot) {
        val sharing = snap.playbackSharing
        volume.render(sharing)
        scopeDialog.syncGrant(sharing?.grantId)
        val detail = sharing?.let {
            val target = peerNames.label(snap.lan, sharing.peer)
            val app = it.app?.let { name -> snap.audio.appCatalog.entries.find { entry -> entry.packageName == name }?.label ?: name }
            when {
                it.needsAudioScope -> page.getString(
                    if (!canChoosePlaybackScope(snap)) R.string.app_catalog_loading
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
        if (sharing?.needsAudioScope == true && canChoosePlaybackScope(snap)) {
            button.setText(R.string.capture_scope_action)
            if (page.hasWindowFocus() && !scopeDialog.isShowing && floatingHost?.isHandlingInlineScope != true) {
                scopeDialog.show(snap, sharing)
            }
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
            page.startActivityForResult(page.createProjectionConsentIntent(), PROJECT)
        }.onFailure { clear(); show(R.string.capture_refused) }
    }

    fun dismissPicker() {
        val old = peerPicker
        peerPicker = null
        old?.dismiss()
        scopeDialog.dismiss()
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
