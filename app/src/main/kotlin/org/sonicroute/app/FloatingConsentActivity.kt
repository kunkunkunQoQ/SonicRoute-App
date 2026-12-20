package org.sonicroute.app

import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import org.sonicroute.core.CaptureTargetSelection
import org.sonicroute.platform.AppAppearance
import org.sonicroute.platform.SonicRouteRuntime

/**
 * Translucent, recents-excluded host for system MediaProjection / RECORD_AUDIO dialogs triggered
 * from the floating ball. Finishes immediately after handing consent to SonicRouteRuntime so any
 * follow-up audio scope choice is presented inline inside the floating panel rather than on screen.
 */
class FloatingConsentActivity : Activity() {
    override fun attachBaseContext(newBase: Context) {
        AppAppearance.migrateLanguage(newBase)
        super.attachBaseContext(newBase)
        AppAppearance.activityOverride(newBase)?.let(::applyOverrideConfiguration)
    }

    private lateinit var runtime: SonicRouteRuntime
    private val floatingHost get() = application as SonicRouteApplication
    private var pendingDestination: String? = null
    private var flowStarted = false
    private var mode: String? = null
    private var peer: String? = null
    private var session: String? = null
    private var reviewId: String? = null
    private var pendingTargets: CaptureTargetSelection? = null
    private var waitingForWindowFocus = false
    private var completedGrant = false

    override fun onCreate(savedInstanceState: Bundle?) {
        applyAccentTheme()
        super.onCreate(savedInstanceState)
        suppressTransitions()
        runtime = SonicRouteRuntime.getInstance(this)

        if (savedInstanceState != null) {
            flowStarted = savedInstanceState.getBoolean(STATE_STARTED)
            pendingDestination = savedInstanceState.getString(STATE_PENDING)
            mode = savedInstanceState.getString(STATE_MODE)
            peer = savedInstanceState.getString(STATE_PEER)
            session = savedInstanceState.getString(STATE_SESSION)
            reviewId = savedInstanceState.getString(STATE_REVIEW)
            pendingTargets = restorePendingTargets(savedInstanceState)
            if (flowStarted) floatingHost.setConsentInProgress(FloatingConsentActivity::class.java, true)
            if (flowStarted && mode == null) finishSilently()
            return
        }

        val lock = getSystemService(KeyguardManager::class.java)
        val destination = floatingHost.takeConsentDestination(intent)
        if (destination == null || lock.isDeviceLocked || lock.isKeyguardLocked) {
            finishSilently()
            return
        }
        pendingDestination = destination
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (flowStarted) return
        val destination = floatingHost.takeConsentDestination(intent) ?: return
        pendingDestination = destination
    }

    override fun onResume() {
        super.onResume()
        if (flowStarted || isFinishing) return
        val destination = pendingDestination ?: run {
            finishSilently()
            return
        }
        val lock = getSystemService(KeyguardManager::class.java)
        if (lock.isDeviceLocked || lock.isKeyguardLocked) {
            finishSilently()
            return
        }
        pendingDestination = null
        flowStarted = true
        floatingHost.setConsentInProgress(FloatingConsentActivity::class.java, true)
        if (destination.startsWith("sharing:") && !window.decorView.hasWindowFocus()) {
            pendingDestination = destination
            waitingForWindowFocus = true
            return
        }
        startDestination(destination)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || !waitingForWindowFocus || isFinishing) return
        val destination = pendingDestination ?: return
        waitingForWindowFocus = false
        pendingDestination = null
        startDestination(destination)
    }

    private fun startDestination(destination: String) {
        val kind = destination.substringBefore(':')
        val key = destination.substringAfter(':', "")
        val snap = runtime.currentSnapshot()
        if (kind == "sharing") {
            val request = snap.sharingRequests.firstOrNull { it.localId == key }
            if (request == null || !runtime.takeSharingRequestFromWindow(request, window.decorView)) {
                Toast.makeText(this, R.string.pc_listen_changed, Toast.LENGTH_SHORT).show()
                finishSilently()
                return
            }
            reviewId = request.localId
            pendingTargets = request.targets
            mode = request.kind
            peer = request.peer
            session = request.session
            if (request.kind == "screen") {
                if (runtime.canReuseScreenProjection(request.session, request.peer)) {
                    val (w, h) = projectionDisplaySize()
                    if (runtime.reuseScreen(request.session, request.peer, w, h, resources.displayMetrics.densityDpi)) {
                        completedGrant = true
                    } else {
                        Toast.makeText(this, R.string.screen_failed, Toast.LENGTH_LONG).show()
                    }
                    finishSilently()
                    return
                }
                launchProjection()
                return
            }
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                activateAudioOrProject()
            } else {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_RECORD)
            }
            return
        }
        val target = snap.lan.connectedPeers.singleOrNull { runtime.captureSessionForPeer(it.fingerprintSha256) == key }
        if ((kind != "audio" && kind != "screen") || key.isEmpty() || floatingPendingCount(snap) > 0 ||
            (kind == "screen" && snap.screenSharing != null) ||
            (kind == "audio" && snap.playbackSharing != null)) {
            finishSilently()
            return
        }
        if (target == null) {
            Toast.makeText(this, R.string.pc_listen_changed, Toast.LENGTH_SHORT).show()
            finishSilently()
            return
        }
        if (snap.reusableProjectionPeer != null && snap.reusableProjectionPeer != target.fingerprintSha256) {
            finishSilently()
            return
        }
        mode = kind
        peer = target.fingerprintSha256
        session = key
        if (kind == "screen") {
            if (runtime.canReuseScreenProjection(key, target.fingerprintSha256)) {
                val (w, h) = projectionDisplaySize()
                if (!runtime.reuseScreen(key, target.fingerprintSha256, w, h, resources.displayMetrics.densityDpi)) {
                    Toast.makeText(this, R.string.screen_failed, Toast.LENGTH_LONG).show()
                }
                finishSilently()
                return
            }
            launchProjection()
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            activateAudioOrProject()
        } else {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_RECORD)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_RECORD) return
        val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
        when (mode) {
            "audio" -> if (granted) activateAudioOrProject() else {
                Toast.makeText(this, R.string.capture_permission, Toast.LENGTH_LONG).show()
                finishSilently()
            }
            else -> finishSilently()
        }
    }

    private fun activateAudioOrProject() {
        val pin = peer
        val sid = session
        if (pin == null || sid == null || !isTargetStillValid(pin, sid, "audio")) {
            Toast.makeText(this, R.string.capture_expired, Toast.LENGTH_LONG).show()
            finishSilently()
            return
        }
        if (runtime.hasReusableProjection(sid, pin)) {
            if (runtime.reusePlayback(sid, pin, pendingTargets)) {
                completedGrant = true
            } else {
                Toast.makeText(this, R.string.capture_refused, Toast.LENGTH_LONG).show()
            }
            finishSilently()
            return
        }
        launchProjection()
    }

    private fun launchProjection() {
        val pin = peer
        val sid = session
        val currentMode = mode
        if (pin == null || sid == null || currentMode == null || !isTargetStillValid(pin, sid, currentMode)) {
            Toast.makeText(this, if (currentMode == "screen") R.string.screen_failed else R.string.capture_expired, Toast.LENGTH_LONG).show()
            finishSilently()
            return
        }
        runCatching {
            startActivityForResult(createProjectionConsentIntent(), REQ_PROJECT)
        }.onFailure {
            Toast.makeText(this, if (currentMode == "screen") R.string.screen_failed else R.string.capture_refused, Toast.LENGTH_LONG).show()
            finishSilently()
        }
    }

    private fun isTargetStillValid(pin: String, sid: String, kind: String): Boolean {
        val id = reviewId
        return if (id != null) runtime.canCompleteSharingReview(id, sid, pin, kind)
        else runtime.captureSessionForPeer(pin) == sid
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PROJECT) return
        val pin = peer
        val sid = session
        if (resultCode != RESULT_OK || data == null) {
            finishSilently()
            return
        }
        when (mode) {
            "screen" -> {
                val (w, h) = projectionDisplaySize()
                if (pin != null && sid != null && isTargetStillValid(pin, sid, "screen") &&
                    runtime.shareScreen(sid, pin, resultCode, data, w, h, resources.displayMetrics.densityDpi)) {
                    completedGrant = true
                } else {
                    Toast.makeText(this, R.string.screen_failed, Toast.LENGTH_LONG).show()
                }
            }
            "audio" -> {
                if (pin != null && sid != null && isTargetStillValid(pin, sid, "audio") &&
                    runtime.sharePlayback(pendingTargets, pin, sid, resultCode, data)) {
                    completedGrant = true
                } else {
                    Toast.makeText(this, R.string.capture_refused, Toast.LENGTH_LONG).show()
                }
            }
        }
        finishSilently()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_STARTED, flowStarted)
        outState.putString(STATE_PENDING, pendingDestination)
        outState.putString(STATE_MODE, mode)
        outState.putString(STATE_PEER, peer)
        outState.putString(STATE_SESSION, session)
        outState.putString(STATE_REVIEW, reviewId)
        val targets = pendingTargets
        if (targets != null) {
            outState.putBoolean(STATE_TARGETS_DEVICE, targets.deviceMedia)
            outState.putStringArrayList(STATE_TARGETS_APPS, ArrayList(targets.appKeys))
        }
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) {
            runtime.finishSharingReview(reviewId, granted = completedGrant)
            reviewId = null
            floatingHost.setConsentInProgress(FloatingConsentActivity::class.java, false)
        }
        super.onDestroy()
    }

    private fun finishSilently() {
        if (isFinishing) return
        waitingForWindowFocus = false
        runtime.finishSharingReview(reviewId, granted = completedGrant)
        reviewId = null
        floatingHost.setConsentInProgress(FloatingConsentActivity::class.java, false)
        finish()
        suppressTransitions()
    }

    private fun restorePendingTargets(saved: Bundle): CaptureTargetSelection? {
        if (!saved.containsKey(STATE_TARGETS_DEVICE)) return null
        val device = saved.getBoolean(STATE_TARGETS_DEVICE, true)
        if (device) return CaptureTargetSelection.DEVICE_MEDIA
        val apps = saved.getStringArrayList(STATE_TARGETS_APPS)?.takeIf { it.isNotEmpty() } ?: return null
        return runCatching { CaptureTargetSelection.apps(apps) }.getOrNull()
    }

    @Suppress("DEPRECATION")
    private fun suppressTransitions() {
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            overridePendingTransition(0, 0)
        }
    }

    private companion object {
        const val REQ_RECORD = 1501
        const val REQ_PROJECT = 1502
        const val STATE_STARTED = "floatingConsentStarted"
        const val STATE_PENDING = "floatingConsentPending"
        const val STATE_MODE = "floatingConsentMode"
        const val STATE_PEER = "floatingConsentPeer"
        const val STATE_SESSION = "floatingConsentSession"
        const val STATE_REVIEW = "floatingConsentReview"
        const val STATE_TARGETS_DEVICE = "floatingConsentTargetsDevice"
        const val STATE_TARGETS_APPS = "floatingConsentTargetsApps"
    }
}
