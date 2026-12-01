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
        startDestination(destination)
    }

    private fun startDestination(destination: String) {
        val kind = destination.substringBefore(':')
        val key = destination.substringAfter(':', "")
        val snap = runtime.currentSnapshot()
        if ((kind != "audio" && kind != "screen") || key.isEmpty() ||
            snap.screenSharing != null || snap.playbackSharing != null || floatingPendingCount(snap) > 0) {
            finishSilently()
            return
        }
        val target = snap.lan.connectedPeers.singleOrNull { runtime.captureSessionForPeer(it.fingerprintSha256) == key }
        if (target == null) {
            Toast.makeText(this, R.string.pc_listen_changed, Toast.LENGTH_SHORT).show()
            finishSilently()
            return
        }
        mode = kind
        peer = target.fingerprintSha256
        session = key
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            launchProjection()
        } else {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_RECORD)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_RECORD) return
        val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
        when (mode) {
            "audio" -> if (granted) launchProjection() else {
                Toast.makeText(this, R.string.capture_permission, Toast.LENGTH_LONG).show()
                finishSilently()
            }
            "screen" -> {
                if (!granted) Toast.makeText(this, R.string.capture_permission, Toast.LENGTH_LONG).show()
                launchProjection()
            }
            else -> finishSilently()
        }
    }

    private fun launchProjection() {
        val pin = peer
        val sid = session
        if (pin == null || sid == null || runtime.captureSessionForPeer(pin) != sid) {
            Toast.makeText(this, if (mode == "screen") R.string.screen_failed else R.string.capture_expired, Toast.LENGTH_LONG).show()
            finishSilently()
            return
        }
        runCatching {
            startActivityForResult(createProjectionConsentIntent(), REQ_PROJECT)
        }.onFailure {
            Toast.makeText(this, if (mode == "screen") R.string.screen_failed else R.string.capture_refused, Toast.LENGTH_LONG).show()
            finishSilently()
        }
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
                if (pin == null || sid == null || runtime.captureSessionForPeer(pin) != sid ||
                    !runtime.shareScreen(sid, pin, resultCode, data, w, h, resources.displayMetrics.densityDpi)) {
                    Toast.makeText(this, R.string.screen_failed, Toast.LENGTH_LONG).show()
                }
            }
            "audio" -> {
                if (pin == null || sid == null || runtime.captureSessionForPeer(pin) != sid ||
                    !runtime.sharePlayback(null, pin, sid, resultCode, data)) {
                    Toast.makeText(this, R.string.capture_refused, Toast.LENGTH_LONG).show()
                } else {
                    floatingHost.notifyFloatingAudioShareStarted()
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
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) {
            floatingHost.setConsentInProgress(FloatingConsentActivity::class.java, false)
        }
        super.onDestroy()
    }

    private fun finishSilently() {
        if (isFinishing) return
        floatingHost.setConsentInProgress(FloatingConsentActivity::class.java, false)
        finish()
        suppressTransitions()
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
    }
}
