package org.sonicroute.app

import android.Manifest
import android.app.Activity
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import org.sonicroute.core.AudioOutputKind
import org.sonicroute.core.Backend
import org.sonicroute.core.BackendStatus
import org.sonicroute.core.ConnectionAction
import org.sonicroute.core.ConnectionShortcut
import org.sonicroute.core.OperationResult
import org.sonicroute.core.OwnedFocusPhase
import org.sonicroute.core.OwnedPlaybackState
import org.sonicroute.core.PermissionSnapshot
import org.sonicroute.platform.LocalAudioState
import org.sonicroute.platform.AppAppearance
import org.sonicroute.platform.SonicRouteRuntime
import org.sonicroute.platform.SonicRouteRuntimeSnapshot
import org.sonicroute.platform.SonicRouteConnectionService

/**
 * Pure UI observer & command submitter. Leaving this Activity (HOME, app switch, screen lock)
 * detaches UI callbacks and closes any unconfirmed pairing window, while an explicitly enabled
 * PC LAN connection continues running inside SonicRouteConnectionService.
 */
class MainActivity : Activity() {
    override fun attachBaseContext(newBase: Context) {
        AppAppearance.migrateLanguage(newBase)
        super.attachBaseContext(newBase)
        AppAppearance.activityOverride(newBase)?.let(::applyOverrideConfiguration)
    }
    private lateinit var runtime: SonicRouteRuntime
    private var lastOutputSignature: String = ""
    private var updatingSystemSlider = false
    private var updatingTrackSlider = false
    private var notificationPermissionPrompted = false
    private lateinit var rulesPage: VolumeRulesPage
    private lateinit var mediaPage: MediaPlayersPage
    private lateinit var capturePage: PlaybackSharingPage
    private lateinit var pcListeningPage: PcAudioListeningPage
    private lateinit var screenPage: ScreenSharingPage
    private lateinit var appearancePage: AppearancePage
    private lateinit var nativeRouteDialog: NativeAppRouteDialog
    private var restoreRouteDialog: Bundle? = null
    private var stoppedRouteDialog: Bundle? = null
    private var clearPreviousInvite: (() -> Unit)? = null
    private lateinit var navigation: RadioGroup
    private var activePage = R.id.nav_audio
    private var offsets = Bundle()
    private lateinit var computerPage: ComputerPage
    private lateinit var settingsSections: SettingsSections
    private var syncingTab = false
    private var previewExpanded = false
    private var bluetoothExpanded = false
    private var backHandler: android.window.OnBackInvokedCallback? = null
    private var revealPermissions = false
    private var pendingOffsetPage: Int? = null
    private var lastConsent: Any? = null
    private var started = false
    private var notificationIntent: Intent? = null
    private var notificationPicker: android.app.AlertDialog? = null
    private var skippedNotificationRequest: org.sonicroute.platform.LocalSharingRequest? = null

    private val uiObserver: (SonicRouteRuntimeSnapshot) -> Unit = ::render

    private lateinit var backendButtons: Map<Backend, Button>
    private lateinit var activeBackend: TextView
    private lateinit var outputsContainer: LinearLayout
    private lateinit var bluetoothStatus: TextView
    private lateinit var btnBtPermission: Button
    private lateinit var btnBtSettings: Button
    private lateinit var btnRefreshAudio: Button
    private lateinit var btnPlayToggle: Button
    private lateinit var btnMuteTrack: Button
    private lateinit var routedReadback: TextView
    private lateinit var systemVolumeLabel: TextView
    private lateinit var systemVolumeSlider: SeekBar
    private lateinit var trackGainLabel: TextView
    private lateinit var trackGainSlider: SeekBar
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        notificationIntent = intent?.takeIf(SonicRouteConnectionService::isShortcut)
        runtime = SonicRouteRuntime.getInstance(this)
        setContentView(R.layout.activity_main)
        if (Build.VERSION.SDK_INT >= 35) {
            findViewById<ViewGroup>(R.id.page).setOnApplyWindowInsetsListener { page, insets ->
                val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                page.setPadding(safe.left, safe.top, safe.right, safe.bottom)
                insets
            }
        }

        activeBackend = findViewById(R.id.active_backend)
        outputsContainer = findViewById(R.id.outputs_container)
        bluetoothStatus = findViewById(R.id.bluetooth_status)
        btnBtPermission = findViewById(R.id.btn_bt_permission)
        btnBtSettings = findViewById(R.id.btn_bt_settings)
        btnRefreshAudio = findViewById(R.id.btn_refresh_audio)
        btnPlayToggle = findViewById(R.id.btn_play_toggle)
        btnMuteTrack = findViewById(R.id.btn_mute_track)
        routedReadback = findViewById(R.id.routed_readback)
        systemVolumeLabel = findViewById(R.id.system_volume_label)
        systemVolumeSlider = findViewById(R.id.system_volume_slider)
        trackGainLabel = findViewById(R.id.track_gain_label)
        trackGainSlider = findViewById(R.id.track_gain_slider)
        clearPreviousInvite = previousInvitationCleanup(applicationContext)
        computerPage = ComputerPage(this, runtime, savedInstanceState, ::maybeRequestNotificationPermission)
        settingsSections = SettingsSections(this, savedInstanceState)
        rulesPage = VolumeRulesPage(this, runtime)
        mediaPage = MediaPlayersPage(this, runtime)
        capturePage = PlaybackSharingPage(this, runtime, savedInstanceState)
        pcListeningPage = PcAudioListeningPage(this, runtime)
        screenPage = ScreenSharingPage(this, runtime, savedInstanceState)
        appearancePage = AppearancePage(this, runtime::refreshAppearance)
        runtime.refreshAppearance()
        nativeRouteDialog = NativeAppRouteDialog(this, runtime) {
            revealPermissions = true
            settingsSections.openPermissions()
            openPage(R.id.nav_settings)
        }
        restoreRouteDialog = savedInstanceState?.getBundle("routePicker")
        findViewById<Button>(R.id.native_app_route).setOnClickListener { nativeRouteDialog.show() }
        navigation = findViewById(R.id.navigation)
        offsets = savedInstanceState?.getBundle("pageOffsets") ?: Bundle()
        previewExpanded = savedInstanceState?.getBoolean("previewExpanded") == true
        bluetoothExpanded = savedInstanceState?.getBoolean("bluetoothExpanded") == true
        findViewById<View>(R.id.open_devices).setOnClickListener { openPage(R.id.open_devices) }
        findViewById<View>(R.id.open_rules).setOnClickListener { openPage(R.id.open_rules) }
        findViewById<View>(R.id.page_back).setOnClickListener { openPage(parentTab(activePage)) }
        findViewById<Button>(R.id.preview_options).setOnClickListener {
            previewExpanded = !previewExpanded
            setSectionExpanded(R.id.preview_options, R.id.preview_controls, previewExpanded)
        }
        findViewById<Button>(R.id.bluetooth_options).setOnClickListener {
            bluetoothExpanded = !bluetoothExpanded
            setSectionExpanded(R.id.bluetooth_options, R.id.bluetooth_controls, bluetoothExpanded)
        }
        setSectionExpanded(R.id.preview_options, R.id.preview_controls, previewExpanded)
        setSectionExpanded(R.id.bluetooth_options, R.id.bluetooth_controls, bluetoothExpanded)
        notificationPermissionPrompted = savedInstanceState?.getBoolean("notificationsRequested") ?: false
        navigation.setOnCheckedChangeListener { _, id -> if (!syncingTab) openPage(id) }
        for (tab in listOf(R.id.nav_audio, R.id.nav_pc, R.id.nav_settings)) {
            navigation.findViewById<View>(tab).setOnClickListener {
                if (tab != activePage) openPage(tab)
            }
        }
        val restored = when (savedInstanceState?.getString("destination")) {
            "devices" -> R.id.open_devices
            "rules" -> R.id.open_rules
            "computer" -> R.id.nav_pc
            "settings" -> R.id.nav_settings
            else -> R.id.nav_audio
        }
        openPage(restored)
        findViewById<Switch>(R.id.owned_audio_focus).setOnClickListener {
            runtime.setOwnedFocusEnabled((it as Switch).isChecked)
        }
        findViewById<Switch>(R.id.media_share).setOnClickListener {
            runtime.setPublishedMediaEnabled((it as Switch).isChecked)
        }
        findViewById<Button>(R.id.settings_media_access).setOnClickListener { mediaPage.openSettings() }

        backendButtons = mapOf(
            Backend.STANDARD to findViewById(R.id.backend_standard),
            Backend.SHIZUKU_SHELL to findViewById(R.id.backend_shizuku_shell),
            Backend.SHIZUKU_ROOT to findViewById(R.id.backend_shizuku_root),
            Backend.DIRECT_ROOT to findViewById(R.id.backend_direct_root)
        )
        backendButtons.forEach { (backend, button) ->
            button.setOnClickListener { runtime.selectBackend(backend) }
        }

        btnBtPermission.setOnClickListener {
            if (Build.VERSION.SDK_INT >= 31) {
                requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), REQ_BT_CONNECT)
            }
        }
        btnBtSettings.setOnClickListener {
            runCatching { startActivity(runtime.buildBluetoothSettingsIntent()) }.onFailure {
                Toast.makeText(this, R.string.settings_unavailable, Toast.LENGTH_SHORT).show()
            }
        }
        btnRefreshAudio.setOnClickListener { runtime.refreshForeground() }
        btnPlayToggle.setOnClickListener { runtime.toggleLocalTestTone() }
        btnMuteTrack.setOnClickListener { runtime.toggleOwnedTrackMute() }

        systemVolumeSlider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            private var dragging = false
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || updatingSystemSlider) return
                if (dragging) findViewById<TextView>(R.id.volume_percent).text = getString(R.string.volume_percent, progress)
                else changeVolume(progress)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) { dragging = true }
            override fun onStopTrackingTouch(seekBar: SeekBar) {
                dragging = false
                changeVolume(seekBar.progress)
            }
        })

        trackGainSlider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || updatingTrackSlider) return
                runtime.setOwnedTrackGainPercent(progress)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = runtime.saveLocalPlaybackSettings()
        })

    }

    override fun onStart() {
        super.onStart()
        started = true
        lastOutputSignature = ""
        runtime.attachUi(uiObserver)
        restoreRouteDialog?.let { if (activePage == R.id.nav_audio) nativeRouteDialog.show(it) }
        restoreRouteDialog = null
        stoppedRouteDialog = null
        runtime.setSharingWindowFocused(hasWindowFocus(), window.decorView)
    }

    override fun onResume() {
        super.onResume()
        appearancePage.render()
        runtime.refreshForeground()
        handleNotification()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        skippedNotificationRequest = null
        notificationIntent = intent.takeIf(SonicRouteConnectionService::isShortcut)
        handleNotification()
    }

    override fun onStop() {
        started = false
        notificationPicker?.dismiss()
        if (isChangingConfigurations) stoppedRouteDialog = nativeRouteDialog.saveState()
        nativeRouteDialog.dismiss()
        capturePage.dismissPicker()
        pcListeningPage.dismiss()
        screenPage.dismissPicker()
        runtime.setSharingWindowFocused(false)
        runtime.detachUi(uiObserver, isChangingConfigurations)
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        capturePage.save(outState)
        screenPage.save(outState)
        (nativeRouteDialog.saveState() ?: stoppedRouteDialog)?.let { outState.putBundle("routePicker", it) }
        outState.putString("destination", when (activePage) {
            R.id.open_devices -> "devices"
            R.id.open_rules -> "rules"
            R.id.nav_pc -> "computer"
            R.id.nav_settings -> "settings"
            else -> "audio"
        })
        if (pendingOffsetPage != activePage)
            offsets.putInt(activePage.toString(), findViewById<ScrollView>(R.id.content_scroll).scrollY)
        outState.putBundle("pageOffsets", offsets)
        computerPage.save(outState)
        settingsSections.save(outState)
        outState.putBoolean("previewExpanded", previewExpanded)
        outState.putBoolean("bluetoothExpanded", bluetoothExpanded)
        outState.putBoolean("notificationsRequested", notificationPermissionPrompted)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val keyguard = getSystemService(android.app.KeyguardManager::class.java)
        val grant = if (keyguard.isDeviceLocked || keyguard.isKeyguardLocked) RESULT_CANCELED else resultCode
        capturePage.activityResult(requestCode, grant, data)
        screenPage.activityResult(requestCode, grant, data)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            val cleanup = clearPreviousInvite
            clearPreviousInvite = null
            cleanup?.invoke()
        }
        if (::runtime.isInitialized) runtime.setSharingWindowFocused(started && hasFocus, window.decorView)
        if (hasFocus && started && ::capturePage.isInitialized) {
            handleNotification()
            val snapshot = runtime.currentSnapshot()
            snapshot.sharingRequest?.let { handleSharingRequest(snapshot) }
            if (activePage == R.id.nav_pc && snapshot.playbackSharing?.needsAudioScope == true) capturePage.render(snapshot)
        }
    }

    private fun changeVolume(value: Int) {
        if (runtime.setSystemMediaVolumePercent(value) is OperationResult.Failure) {
            renderAudio(runtime.currentSnapshot().audio)
            Toast.makeText(this, R.string.feedback_volume, Toast.LENGTH_SHORT).show()
        }
    }

    private fun restorePageOffset(id: Int) {
        val scroll = findViewById<ScrollView>(R.id.content_scroll)
        pendingOffsetPage = id
        scroll.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                scroll.viewTreeObserver.removeOnPreDrawListener(this)
                if (activePage == id && pendingOffsetPage == id) {
                    if (id == R.id.nav_settings && revealPermissions) {
                        val section = findViewById<View>(R.id.backend_options)
                        val bounds = Rect()
                        section.getDrawingRect(bounds)
                        scroll.offsetDescendantRectToMyCoords(section, bounds)
                        scroll.scrollTo(0, bounds.top)
                        revealPermissions = false
                    } else scroll.scrollTo(0, offsets.getInt(id.toString(), 0))
                    pendingOffsetPage = null
                }
                return true
            }
        })
        scroll.invalidate()
    }

    private fun parentTab(id: Int) = when (id) {
        R.id.open_devices -> R.id.nav_audio
        R.id.open_rules -> R.id.nav_settings
        else -> id
    }

    @Suppress("DEPRECATION")
    @Deprecated("Used by Android 12 and earlier")
    override fun onBackPressed() {
        if (activePage != parentTab(activePage)) openPage(parentTab(activePage)) else super.onBackPressed()
    }

    private fun bindPageBack(inDetail: Boolean) {
        if (Build.VERSION.SDK_INT < 33) return
        if (inDetail && backHandler == null) {
            val callback = android.window.OnBackInvokedCallback { openPage(parentTab(activePage)) }
            onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
            backHandler = callback
        } else if (!inDetail) {
            backHandler?.let(onBackInvokedDispatcher::unregisterOnBackInvokedCallback)
            backHandler = null
        }
    }

    override fun onDestroy() {
        bindPageBack(false)
        super.onDestroy()
    }

    private fun openPage(id: Int) {
        val pages = mapOf(R.id.nav_audio to R.id.panel_audio, R.id.open_devices to R.id.panel_devices, R.id.open_rules to R.id.panel_rules,
            R.id.nav_pc to R.id.panel_pc, R.id.nav_settings to R.id.panel_settings)
        if (id !in pages) return
        val tab = parentTab(id)
        if (navigation.checkedRadioButtonId != tab) {
            syncingTab = true
            try { navigation.check(tab) } finally { syncingTab = false }
        }
        val previous = activePage
        if (started && previous != id && pendingOffsetPage != previous)
            offsets.putInt(previous.toString(), findViewById<ScrollView>(R.id.content_scroll).scrollY)
        activePage = id
        val detail = tab != id
        findViewById<View>(R.id.page_back).visibility = if (detail) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.page_title).apply {
            setText(when (id) {
                R.id.open_devices -> R.string.device_page_title
                R.id.open_rules -> R.string.nav_rules
                R.id.nav_pc -> R.string.nav_pc
                R.id.nav_settings -> R.string.nav_settings
                else -> R.string.app_name
            })
            setCompoundDrawablesRelativeWithIntrinsicBounds(if (id == R.id.nav_audio) R.drawable.brand_header_icon else 0, 0, 0, 0)
        }
        bindPageBack(detail)
        if (previous == R.id.nav_audio && previous != id) nativeRouteDialog.dismiss()
        if (previous == R.id.nav_pc && previous != id) {
            capturePage.dismissPicker()
            pcListeningPage.dismiss()
            screenPage.dismissPicker()
            val lan = runtime.currentSnapshot().lan
            lan.aliasBinding?.let { runtime.decideAliasBinding(it.confirmationId, false) }
            if (lan.activeInvite != null) runtime.closePairingWindow()
        }
        for ((nav, panel) in pages) {
            val view = findViewById<View>(panel)
            view.animate().cancel()
            view.alpha = 1f
            view.visibility = if (id == nav) View.VISIBLE else View.GONE
            if (nav == id && previous != id && started && ValueAnimator.areAnimatorsEnabled()) {
                view.alpha = .82f
                view.animate().alpha(1f).setDuration(130).start()
            }
        }
        runtime.setVisibleAudioPage(id == R.id.nav_audio, diagnostics = false, devices = id == R.id.open_devices)
        if (started) render(runtime.currentSnapshot())
        restorePageOffset(id)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        capturePage.permissionResult(requestCode, grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED)
        if (requestCode == REQ_BT_CONNECT) {
            val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                bluetoothStatus.text = getString(R.string.bt_permission_denied)
            }
            runtime.refreshForeground()
        }
    }

    private fun maybeRequestNotificationPermission() {
        if (notificationPermissionPrompted) return
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionPrompted = true
            // Optional status notification permission; FGS still functions if denied.
            runCatching { requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_POST_NOTIF) }
        }
    }

    private fun render(snap: SonicRouteRuntimeSnapshot) {
        if (snap.sharingRequest != null && handleSharingRequest(snap)) return
        nativeRouteDialog.render(snap)
        val consent = snap.lan.aliasBinding?.confirmationId ?: snap.lan.pendingPairing ?: snap.lan.approvedNearbyPairing
        val newConsent = consent != null && consent != lastConsent
        lastConsent = consent
        if (started && newConsent) {
            offsets.putInt(R.id.nav_pc.toString(), 0)
            if (activePage != R.id.nav_pc) {
                navigation.check(R.id.nav_pc)
                return
            }
            restorePageOffset(R.id.nav_pc)
        }
        when (activePage) {
            R.id.nav_pc -> {
                computerPage.render(snap)
                capturePage.render(snap)
                pcListeningPage.render(snap)
                screenPage.render(snap)
            }
            R.id.nav_audio -> { renderAudio(snap.audio); mediaPage.render(snap.media) }
            R.id.open_devices -> renderAudio(snap.audio)
            R.id.open_rules -> rulesPage.render(snap.volumeRules)
            R.id.nav_settings -> {
                findViewById<Switch>(R.id.owned_audio_focus).isChecked = snap.audio.focusEnabled
                findViewById<TextView>(R.id.owned_focus_status).text = if (snap.audio.focusEnabled) {
                    getString(R.string.owned_focus_tracks, focusLabel(snap.audio.localPlayback.focus), focusLabel(snap.audio.playback.focus))
                } else getString(R.string.focus_mix_summary)
                findViewById<Switch>(R.id.media_share).isChecked = snap.publishedMediaEnabled
                findViewById<Button>(R.id.settings_media_access).apply {
                    visibility = if (snap.publishedMediaEnabled) View.VISIBLE else View.GONE
                    setText(if (snap.media.accessGranted && !snap.media.unavailable) R.string.manage_media_access else R.string.media_grant)
                }
                renderPermissions(snap.permissions)
            }
        }
    }

    private fun handleSharingRequest(snap: SonicRouteRuntimeSnapshot): Boolean {
        val request = snap.sharingRequest ?: return false
        if (!started || !hasWindowFocus() || notificationIntent != null || notificationPicker != null ||
            request === skippedNotificationRequest || screenPage.pending || capturePage.pending ||
            snap.lan.pendingPairing != null || snap.lan.aliasBinding != null ||
            snap.screenSharing != null || snap.playbackSharing != null || !runtime.takeSharingRequest(request)) return false
        if (activePage != R.id.nav_pc) openPage(R.id.nav_pc)
        Toast.makeText(this, getString(if (request.kind == "screen") R.string.screen_request_from else R.string.audio_request_from,
            request.name), Toast.LENGTH_LONG).show()
        if (request.kind == "screen") screenPage.requestProjection(request.peer, request.session)
        else capturePage.request(request.peer, request.session)
        return true
    }

    private fun handleNotification() {
        val incoming = notificationIntent ?: return
        val keyguard = getSystemService(android.app.KeyguardManager::class.java)
        if (!started || !hasWindowFocus() || keyguard.isKeyguardLocked || keyguard.isDeviceLocked) return
        notificationIntent = null
        val shortcut = SonicRouteConnectionService.takeShortcut(this, incoming)
        if (shortcut == null) {
            skippedNotificationRequest = runtime.currentSnapshot().sharingRequest
            return
        }
        skippedNotificationRequest = if (shortcut.action == ConnectionAction.OPEN_PC) null else runtime.currentSnapshot().sharingRequest
        if (activePage != R.id.nav_pc) openPage(R.id.nav_pc)
        if (shortcut.action == ConnectionAction.OPEN_PC) {
            handleSharingRequest(runtime.currentSnapshot())
            return
        }
        if (capturePage.pending || screenPage.pending) return
        notificationPicker?.dismiss()
        if (shortcut.replaces != null) {
            val prompt = if (shortcut.action == ConnectionAction.SCREEN) R.string.notification_switch_to_screen else R.string.notification_switch_to_audio
            val dialog = android.app.AlertDialog.Builder(this).setMessage(prompt)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.notification_switch) { _, _ ->
                    if (keyguard.isDeviceLocked || keyguard.isKeyguardLocked || !SonicRouteConnectionService.isCurrentShortcut(this, shortcut))
                        return@setPositiveButton
                    if (shortcut.action == ConnectionAction.SCREEN) runtime.stopSharingPlayback() else runtime.stopSharingScreen()
                    window.decorView.post { chooseNotificationPeer(shortcut.copy(replaces = null)) }
                }.create()
            notificationPicker = dialog
            dialog.setOnDismissListener { if (notificationPicker === dialog) notificationPicker = null }
            dialog.show()
        } else chooseNotificationPeer(shortcut)
    }

    private fun chooseNotificationPeer(shortcut: ConnectionShortcut) {
        val keyguard = getSystemService(android.app.KeyguardManager::class.java)
        if (!started || isFinishing || keyguard.isDeviceLocked || keyguard.isKeyguardLocked ||
            !SonicRouteConnectionService.isCurrentShortcut(this, shortcut)) return
        val snapshot = runtime.currentSnapshot()
        val (title, guide) = when (shortcut.action) {
            ConnectionAction.SCREEN -> R.string.screen_peer to if (Build.VERSION.SDK_INT >= 34) R.string.screen_guide else R.string.screen_full_guide
            ConnectionAction.PHONE_AUDIO -> R.string.capture_peer to R.string.capture_description
            ConnectionAction.LISTEN -> R.string.pc_listen_choose to R.string.notification_choose_computer
            else -> return
        }
        fun choose(pin: String, session: String) {
            if (!started || isFinishing || keyguard.isKeyguardLocked || keyguard.isDeviceLocked ||
                !SonicRouteConnectionService.isCurrentShortcut(this, shortcut) ||
                !shortcut.targets.any { it.fingerprint == pin && it.session == session }) return
            when (shortcut.action) {
                ConnectionAction.SCREEN -> screenPage.requestProjection(pin, session)
                ConnectionAction.PHONE_AUDIO -> capturePage.request(pin, session)
                ConnectionAction.LISTEN -> if (!runtime.requestPcAudio(session, pin))
                    Toast.makeText(this, R.string.pc_listen_changed, Toast.LENGTH_SHORT).show()
                else -> Unit
            }
        }
        notificationPicker = chooseProjectionPeer(this, runtime, snapshot, title, guide, ::choose, shortcut.targets, shortcut.choosePeer)
        notificationPicker?.setOnDismissListener { if (notificationPicker === it) notificationPicker = null }
    }

    private fun renderPermissions(snapshot: PermissionSnapshot) {
        activeBackend.text = getString(
            R.string.backend_current,
            backendName(snapshot.active)
        )
        backendButtons.forEach { (backend, button) ->
            val reading = snapshot.backends.getValue(backend)
            val status = getString(statusLabel(reading.status))
            val detail = reading.uid?.let { getString(R.string.status_with_uid, status, it) } ?: status
            val inUse = snapshot.active == backend
            button.text = getString(if (inUse) R.string.backend_active else R.string.backend_row, backendName(backend), detail)
            button.isActivated = inUse
            button.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, if (inUse) R.drawable.ic_check else 0, 0)
            button.isEnabled = when (reading.status) {
                BackendStatus.VERIFYING, BackendStatus.INCOMPATIBLE -> false
                BackendStatus.UNAVAILABLE, BackendStatus.LOST, BackendStatus.UNCHECKED ->
                    backend == Backend.DIRECT_ROOT
                else -> true
            }
        }

    }

    private fun focusLabel(phase: OwnedFocusPhase) = getString(when (phase) {
        OwnedFocusPhase.INACTIVE -> R.string.owned_focus_idle
        OwnedFocusPhase.MIXING -> R.string.owned_focus_mix
        OwnedFocusPhase.HELD -> R.string.owned_focus_held
        OwnedFocusPhase.PAUSED -> R.string.owned_focus_paused
        OwnedFocusPhase.LOST -> R.string.owned_focus_lost
        OwnedFocusPhase.DENIED -> R.string.owned_focus_denied
    })

    private fun renderAudio(state: LocalAudioState) {
        val actualNames = state.outputs.filter { it.isDefault && it.kind != AudioOutputKind.CURRENT }
            .joinToString(" · ") { it.name }
        if (activePage == R.id.nav_audio) {
            findViewById<TextView>(R.id.system_volume_output).text = if (actualNames.isEmpty()) getString(R.string.system_volume_title)
                else getString(R.string.volume_with_output, actualNames)
            val vol = state.volume
            systemVolumeLabel.text = when {
                vol.isFixedVolume -> getString(R.string.system_volume_fixed)
                vol.dndRestricted -> getString(R.string.system_volume_dnd, vol.percent)
                else -> null
            }
            systemVolumeLabel.visibility = if (systemVolumeLabel.text.isNullOrEmpty()) View.GONE else View.VISIBLE
            systemVolumeSlider.isEnabled = !vol.isFixedVolume
            if (!systemVolumeSlider.isPressed) {
                findViewById<TextView>(R.id.volume_percent).text = getString(R.string.volume_percent, vol.percent)
                updatingSystemSlider = true
                systemVolumeSlider.progress = vol.percent
                updatingSystemSlider = false
            }
            return
        }
        val signature = buildString {
            append(state.localPlayback.targetKey)
            append('|')
            for (o in state.outputs) {
                append(o.key).append(':').append(o.isDefault).append(':').append(o.name).append(';')
            }
        }
        if (signature != lastOutputSignature) {
            lastOutputSignature = signature
            outputsContainer.removeAllViews()
            for (sink in state.outputs) {
                val selected = sink.key.equals(state.localPlayback.targetKey, ignoreCase = true)
                val icon = when (sink.kind) {
                    AudioOutputKind.CURRENT -> R.drawable.ic_devices
                    AudioOutputKind.SPEAKER -> R.drawable.ic_speaker
                    AudioOutputKind.BLUETOOTH -> R.drawable.ic_bt
                    AudioOutputKind.WIRED, AudioOutputKind.USB -> R.drawable.ic_headphones
                    AudioOutputKind.OTHER -> R.drawable.ic_devices
                }
                val button = rowButton().apply {
                    isActivated = selected
                    isSelected = selected
                    setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, if (selected) R.drawable.ic_check else 0, 0)
                    text = if (sink.isFallbackProfile) "${sink.name} · SCO" else sink.name
                    setOnClickListener { runtime.selectOutputTarget(sink.key) }
                }
                outputsContainer.addView(button)
            }
        }

        findViewById<TextView>(R.id.device_actual_output).text = if (actualNames.isEmpty()) getString(R.string.device_unknown)
            else getString(R.string.device_actual, actualNames)
        val bt = state.bluetooth
        btnBtPermission.visibility = if (bt.connectPermissionRequired && !bt.connectPermissionGranted) {
            View.VISIBLE
        } else {
            View.GONE
        }
        bluetoothStatus.text = when {
            !bt.supported -> getString(R.string.bt_unsupported)
            !bt.connectPermissionGranted -> getString(R.string.bt_needs_permission)
            !bt.adapterEnabled -> getString(R.string.bt_disabled)
            else -> {
                val connected = (bt.connectedA2dpNames + bt.connectedLeAudioNames).distinct()
                val connText = if (connected.isEmpty()) getString(R.string.none_label) else connected.joinToString(", ")
                val bondedText = if (bt.bondedAudioNames.isEmpty()) {
                    getString(R.string.none_label)
                } else {
                    bt.bondedAudioNames.take(4).joinToString(", ")
                }
                getString(R.string.bt_status_ready, connText, bt.bondedAudioNames.size, bondedText)
            }
        }

        val pb = state.localPlayback
        val target = state.outputs.firstOrNull { it.key.equals(pb.targetKey, true) }
        val targetName = target?.name ?: getString(R.string.output_offline)
        val isPlaying = pb.state == OwnedPlaybackState.PLAYING || pb.state == OwnedPlaybackState.STARTING
        btnPlayToggle.setText(if (isPlaying) R.string.action_stop_tone else R.string.action_play_tone)
        btnPlayToggle.isEnabled = isPlaying || target != null
        findViewById<Button>(R.id.preview_options).setText(if (pb.trackMuted) R.string.preview_options_muted else R.string.preview_options_label)
        btnMuteTrack.setText(if (pb.trackMuted) R.string.action_unmute_track else R.string.action_mute_track)

        val readback = if (pb.focus == OwnedFocusPhase.PAUSED) focusLabel(pb.focus) else when (pb.state) {
            OwnedPlaybackState.IDLE -> when {
                pb.focus == OwnedFocusPhase.LOST || pb.focus == OwnedFocusPhase.DENIED -> focusLabel(pb.focus)
                target == null -> getString(R.string.output_offline)
                else -> null
            }
            OwnedPlaybackState.STARTING -> getString(R.string.routed_starting, targetName)
            OwnedPlaybackState.STOPPING -> getString(R.string.routed_stopping)
            OwnedPlaybackState.ERROR -> getString(
                R.string.routed_error,
                pb.error?.wireId ?: "error",
                pb.errorDetail ?: ""
            )
            OwnedPlaybackState.PLAYING -> {
                val rb = pb.readback
                if (rb == null) {
                    getString(R.string.routed_starting, targetName)
                } else {
                    val actualText = rb.actualSink?.name
                        ?: getString(R.string.none_label)
                    val verdict = if (rb.verified) getString(R.string.verdict_verified) else getString(R.string.verdict_mismatch)
                    getString(R.string.routed_playing, targetName, actualText, verdict)
                }
            }
        }
        routedReadback.text = readback
        routedReadback.visibility = if (readback == null) View.GONE else View.VISIBLE

        trackGainLabel.text = if (pb.trackMuted) {
            getString(R.string.track_gain_muted, pb.trackGainPercent)
        } else {
            getString(R.string.track_gain_label, pb.trackGainPercent)
        }
        updatingTrackSlider = true
        trackGainSlider.progress = pb.trackGainPercent
        updatingTrackSlider = false

    }

    private fun backendName(backend: Backend) = getString(
        when (backend) {
            Backend.STANDARD -> R.string.backend_standard
            Backend.SHIZUKU_SHELL -> R.string.backend_shizuku_shell
            Backend.SHIZUKU_ROOT -> R.string.backend_shizuku_root
            Backend.DIRECT_ROOT -> R.string.backend_direct_root
        }
    )

    private fun statusLabel(status: BackendStatus): Int = when (status) {
        BackendStatus.UNCHECKED -> R.string.state_unchecked
        BackendStatus.UNAVAILABLE -> R.string.state_unavailable
        BackendStatus.INCOMPATIBLE -> R.string.state_incompatible
        BackendStatus.NEEDS_AUTHORIZATION -> R.string.state_needs_auth
        BackendStatus.VERIFYING -> R.string.state_verifying
        BackendStatus.READY -> R.string.state_ready
        BackendStatus.DENIED -> R.string.state_denied
        BackendStatus.LOST -> R.string.state_lost
        BackendStatus.FAILED -> R.string.state_failed
        BackendStatus.TIMED_OUT -> R.string.state_timed_out
    }

    private companion object {
        const val REQ_BT_CONNECT = 1001
        const val REQ_POST_NOTIF = 1002
    }
}
