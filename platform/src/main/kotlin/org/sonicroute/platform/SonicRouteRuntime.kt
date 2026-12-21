package org.sonicroute.platform

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.sonicroute.core.AutoConnectPolicy
import org.sonicroute.core.Backend
import org.sonicroute.core.BackendStatus
import org.sonicroute.core.BackendPreference
import org.sonicroute.core.Capability
import org.sonicroute.core.CapabilityEntry
import org.sonicroute.core.CapabilityStatus
import org.sonicroute.core.CaptureTargetSelection
import org.sonicroute.core.ConnectionLifecycleMachine
import org.sonicroute.core.AppCatalogEntry
import org.sonicroute.core.ConnectionLifecycleSnapshot
import org.sonicroute.core.ConnectionShortcut
import org.sonicroute.core.ConnectionAction
import org.sonicroute.core.NotificationPeer
import org.sonicroute.core.NotificationShare
import org.sonicroute.core.SrapPcmInput
import org.sonicroute.core.connectionShortcuts
import org.sonicroute.core.FeasibilityReport
import org.sonicroute.core.JsonBool
import org.sonicroute.core.JsonObject
import org.sonicroute.core.validMirrorText
import org.sonicroute.core.LanStopReason
import org.sonicroute.core.LocalVolumeRule
import org.sonicroute.core.LocalCopyVolumeChange
import org.sonicroute.core.MediaPlayerSnapshot
import org.sonicroute.core.OutputEvent
import org.sonicroute.core.ProtocolError
import org.sonicroute.core.OperationResult
import org.sonicroute.core.OwnedPlaybackState
import org.sonicroute.core.PendingPairingRequest
import org.sonicroute.core.PermissionSnapshot
import org.sonicroute.core.StrictJson
import org.sonicroute.core.SystemVolumeSnapshot
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CopyOnWriteArraySet

data class SonicRouteRuntimeSnapshot(
    val permissions: PermissionSnapshot,
    val audio: LocalAudioState,
    val lan: LanServerState,
    val lifecycle: ConnectionLifecycleSnapshot,
    val foregroundServiceRunning: Boolean,
    val feasibilityReport: FeasibilityReport?,
    val probeInProgress: Boolean,
    val volumeRules: List<LocalVolumeRule>,
    val media: LocalMediaState,
    val publishedMediaEnabled: Boolean,
    val playbackSharing: SharedPlaybackState?,
    val screenSharing: SharedScreenState?,
    val reusableProjectionPeer: String? = null,
    val nativeAppRoute: NativeAppRoutingState,
    val nativeRouteRules: NativeRouteRuleState,
    val preferredBackend: Backend = Backend.STANDARD,
    val sharingRequests: List<LocalSharingRequest> = emptyList(),
    val reviewingSharingRequest: String? = null,
    val bootStartEnabled: Boolean = false,
    val autoConnectLanEnabled: Boolean = false,
    val projectionKeepAliveMode: ProjectionKeepAliveMode = ProjectionKeepAliveMode.SESSION,
    val sharingAlertEnabled: Boolean = true,
    val remoteInput: RemoteInputStatus = RemoteInputStatus()
) {
    val sharingRequest: LocalSharingRequest? get() = sharingRequests.firstOrNull()
}

/**
 * Process-scoped coordinator cleanly separating 4 independent lifecycles:
 * 1. UI lifecycle (MainActivity attach/detach)
 * 2. Network & Foreground Service lifecycle (explicit user start/stop, LAN Wi-Fi recovery)
 * 3. Privileged Backend lifecycle (Shizuku/Direct Root observation & safe degradation)
 * 4. Audio/Media Session lifecycle (power-gated observers, owned-track playback)
 *
 * Holds zero Activity references, zero wake locks, and zero idle polling timers.
 */
class SonicRouteRuntime private constructor(context: Context) {

    private val appContext = context.applicationContext
    @Volatile private var initialized = false
    private val compatibilitySettings = appContext.getSharedPreferences("compatibility", Context.MODE_PRIVATE)
    init {
        compatibilityEvents.setEnabled(compatibilitySettings.getBoolean("report_enabled", false))
    }

    var compatibilityReportingEnabled: Boolean
        get() = compatibilityEvents.enabled
        set(value) {
            if (value == compatibilityEvents.enabled) return
            compatibilityEvents.setEnabled(value)
            compatibilitySettings.edit().putBoolean("report_enabled", value).apply()
        }

    private val main = Handler(Looper.getMainLooper())
    private val stateFile = File(appContext.filesDir, "lan_runtime_state.json")
    private val listeners = CopyOnWriteArraySet<(SonicRouteRuntimeSnapshot) -> Unit>()
    private val windowObservers = CopyOnWriteArraySet<(SonicRouteRuntimeSnapshot) -> Unit>()
    internal var standaloneWindow = false
        private set
    internal val needsForegroundService get() = standaloneWindow || lifecycleMachine.snapshot().shouldRunForegroundService
    private val finishRecreation = Runnable { if (listeners.isEmpty()) finishUiDetach() }
    private val releaseAuthorization = Runnable { if (listeners.isEmpty()) reconcileResources() }
    private val initialWords = AppAppearance.forStrings(appContext)
    private var localeTags = initialWords.resources.configuration.locales.toLanguageTags()

    private val lifecycleMachine = ConnectionLifecycleMachine(
        persistedWasActiveBeforeKill = consumePersistedActiveFlag()
    )

    private val backendPreference = appContext.getSharedPreferences("sound_access", Context.MODE_PRIVATE).let { prefs ->
        BackendPreference(prefs.getString("mode", null), prefs.getBoolean("recheck_direct", false)) { mode, recheck ->
            prefs.edit().putString("mode", mode.wireId).putBoolean("recheck_direct", recheck).apply()
        }
    }
    private var permissionSession: PermissionSession? = null
    @Volatile private var lastPermissionSnapshot: PermissionSnapshot = PermissionSession.initialStandardSnapshot()
    private var lastLocalCapabilities: Map<Capability, CapabilityEntry> = emptyMap()
    private var lastKnownGeneration: Long = -1L

    private var lastAudioState: LocalAudioState = LocalAudioState()
    private var lastLanState: LanServerState = LanServerState()
    private var lastFeasibilityReport: FeasibilityReport? = null
    private var probeInProgress: Boolean = false
    @Volatile private var fgsRunning: Boolean = false
    private var fgsStartPending = false
    private var lastFgsMediaFlag: Boolean = false
    private var lastFgsLanFlag = false
    private var localRouteTicket: String? = null
    var localCopyControlTicket: String? = null
        private set
    private var localRoutePhase: String? = null
    private var localCopyPercent: Int? = null
    private var localMuteAction: LocalCopyVolumeChange? = null
    private var reconciling: Boolean = false
    private val sharingPrompts = LocalSharingRequests(
        main = main,
        onState = ::onSharingRequestStateChanged
    ) {
        refreshNotificationIfRunning()
        publish()
    }
    private var audioPageVisible = true
    private var floatingAudioOwner: Any? = null
    private val floatingAudioVisible get() = floatingAudioOwner != null
    private var diagnosticsVisible = false
    private val appPickerOwners = mutableSetOf<Any>()
    private val sharingSettings = appContext.getSharedPreferences("media_sharing", Context.MODE_PRIVATE)
    private val startupSettings = appContext.getSharedPreferences(STARTUP_PREFS_NAME, Context.MODE_PRIVATE)
    var projectionKeepAliveMode: ProjectionKeepAliveMode =
        ProjectionKeepAliveMode.fromPref(sharingSettings.getString(KEY_PROJECTION_KEEP_ALIVE, null))
        private set
    var sharingAlertEnabled: Boolean = sharingSettings.getBoolean(KEY_SHARING_ALERT, true)
        private set
    var remoteInputEnabled: Boolean = sharingSettings.getBoolean(KEY_REMOTE_INPUT, false)
        private set
    var bootStartEnabled: Boolean = startupSettings.getBoolean(KEY_BOOT_START, false)
        private set
    var autoConnectLanEnabled: Boolean = startupSettings.getBoolean(KEY_AUTO_CONNECT_LAN, false)
        private set
    private var manualLanStopInSession: Boolean = false
    private val keyguard = appContext.getSystemService(android.app.KeyguardManager::class.java)
    private var sharingWindow: java.lang.ref.WeakReference<android.view.View>? = null
    private val projectionSession: SharedProjectionSession = SharedProjectionSession(
        context = appContext,
        onStopped = ::onProjectionStopped,
        onContentResized = ::onProjectionContentResized,
        onStateChanged = ::onProjectionStateChanged
    ).apply { setKeepAliveMode(projectionKeepAliveMode) }
    private val sharedCapture = SharedPlaybackCapture(
        context = appContext,
        projectionSession = projectionSession,
        volumeChanged = ::publish,
        onTargetsChanged = ::onCaptureTargetsChanged,
        onSilencedChanged = ::onCaptureSilencedChanged,
        changed = ::onProjectionStateChanged
    )
    private val sharedScreen: SharedScreenProjection = SharedScreenProjection(
        context = appContext,
        projectionSession = projectionSession,
        onGeometryChanged = ::onScreenGeometryChanged,
        changed = ::onProjectionStateChanged
    )
    private val remoteInputController: RemoteInputController = RemoteInputController(
        context = appContext,
        sharedScreen = sharedScreen,
        permissionSnapshot = { lastPermissionSnapshot },
        preferredBackend = { backendPreference.mode },
        onStateChanged = ::onRemoteInputControllerChanged,
        onNotifySessionState = { sid, streamId, state, engine, reason ->
            lanController.onRemoteInputStateChanged(sid, streamId, state, engine, reason)
        },
        onPromptRequested = { peer ->
            val peerName = lastLanState.connectedPeers.firstOrNull { it.fingerprintSha256 == peer }?.displayName
                ?: peer.take(12)
            SonicRouteConnectionService.showRemoteInputPromptNotification(appContext, peerName)
        },
        initialEnabled = remoteInputEnabled
    )
    private val nativeAppRouting = NativeAppRouting(appContext, ::onNativeAppRoutingChanged) { generation, reading ->
        permissionSession?.directRootLost(generation, reading)
    }
    private val nativeRouteRules = NativeAppRoutingRules(appContext, nativeAppRouting, { lastPermissionSnapshot }, ::onNativeRulesChanged)
    var publishedMediaEnabled: Boolean = sharingSettings.getBoolean("paired_computers", false)
        private set
    private val mediaSessions: LocalMediaSessions = LocalMediaSessions(appContext, ::onMediaChanged)
    private val audioController: LocalAudioController = LocalAudioController(
        context = appContext,
        speakerLabel = initialWords.getString(R.string.local_audio_speaker),
        currentLabel = initialWords.getString(R.string.local_audio_follow),
        onStateChanged = ::onAudioStateChanged,
        onLocalCapabilitiesObserved = ::onLocalCapabilitiesObserved,
        onOutputKindsObserved = { kinds -> automation.onOutputs(kinds); nativeRouteRules.outputsChanged() }
    )

    private val automation = LocalVolumeAutomation(appContext, audioController::applyRuleVolume, ::onRulesChanged)

    val appUpdates: AppUpdateController = AppUpdateController(::resolveAppVersion)

    private val lanController: LanServerController = LanServerController(
        context = appContext,
        appVersion = resolveAppVersion(),
        permissionSnapshotProvider = { lastPermissionSnapshot },
        audioController = audioController,
        onStateChanged = ::onLanStateChanged,
        onLanAvailabilityChanged = ::onLanAvailabilityChanged,
        onActiveSessionCountChanged = ::onActiveSessionCountChanged,
        onRemoteAudioActiveChanged = ::onRemoteAudioActiveChanged,
        onSessionLimitsChanged = { permissionSession?.sessionLimitsChanged() },
        readSharedMedia = ::readSharedMedia,
        readSharedMediaPackageState = ::readSharedMediaPackageState,
        onSessionEnded = projectionSession::endSession,
        sharedCapture = sharedCapture,
        sharedScreen = sharedScreen,
        mirrorClipboard = ::exchangeMirrorText,
        requestLocalSharing = ::requestLocalSharing,
        cancelLocalSharing = sharingPrompts::withdraw,
        cancelLocalSharingByKind = ::cancelLocalSharingByKind,
        controlSharedMedia = ::controlSharedMedia,
        openRemoteInputSession = { session, peer, displayStreamId, inputStreamId ->
            remoteInputController.openSession(session, peer, displayStreamId, inputStreamId)
        },
        promptRemoteInputUser = { _, peer ->
            remoteInputController.promptUser(peer)
        }
    )

    private var feasibilityRunner: PrivilegedFeasibilityRunner? = null

    init {
        lastLanState = lanController.currentState()
        if (bootStartEnabled) syncBootReceiverComponent(true)
        lanController.initIdentityAsync()
        audioController.setAutomationMonitoring(automation.active)
        initialized = true
    }

    fun isForegroundServiceRunning(): Boolean = fgsRunning
    fun isForegroundServiceStarting(): Boolean = fgsStartPending

    private var notificationAttention: Any? = null
    private var notificationAttentionId: String? = null
    internal fun notificationContentShortcut(snap: SonicRouteRuntimeSnapshot): ConnectionShortcut {
        val pc = notificationPcShortcut(snap)
        return if (pc.request == null && snap.lifecycle.localRouteActive) ConnectionShortcut(ConnectionAction.OPEN_AUDIO, request = localRouteTicket)
            else pc
    }

    private fun notificationPcShortcut(snap: SonicRouteRuntimeSnapshot): ConnectionShortcut {
        val pending = snap.sharingRequest ?: snap.lan.pendingPairing ?: snap.lan.approvedNearbyPairing ?: snap.lan.aliasBinding
        if (notificationAttention != pending) {
            notificationAttention = pending
            notificationAttentionId = pending?.let { java.util.UUID.randomUUID().toString() }
        }
        return ConnectionShortcut(ConnectionAction.OPEN_PC, request = notificationAttentionId)
    }

    internal fun notificationShortcuts(snap: SonicRouteRuntimeSnapshot): List<ConnectionShortcut> {
        val localActions = buildList {
            val ticket = localRouteTicket ?: return@buildList
            if (!snap.lifecycle.localRouteActive || snap.nativeAppRoute.phase == "restoring") return@buildList
            localCopyControlTicket?.let { copyTicket ->
                nativeAppRouting.copyMuteChange()?.let { add(ConnectionShortcut(ConnectionAction.LOCAL_COPY_GAIN, request = copyTicket, localGain = it)) }
                add(ConnectionShortcut(ConnectionAction.LOCAL_COPY_DECREASE, request = copyTicket))
                add(ConnectionShortcut(ConnectionAction.LOCAL_COPY_INCREASE, request = copyTicket))
            }
            add(ConnectionShortcut(ConnectionAction.STOP_LOCAL_ROUTE, request = ticket))
        }
        if (!snap.lifecycle.lanEnabled) return localActions
        val peers = snap.lan.connectedPeers.map { it.fingerprintSha256 }.distinct()
        val online = peers.mapNotNull { pin -> captureSessionForPeer(pin)?.let { NotificationPeer(pin, it) } }
        val screen = snap.screenSharing?.let { sharing ->
            val target = online.find { it.fingerprint == sharing.peer && sharedScreen.granted(it.session, it.fingerprint) }
            val grant = sharedScreen.capability().limits["grant"]
            if (target != null && grant != null) NotificationShare(target, grant) else null
        }
        val playback = snap.playbackSharing?.let { sharing ->
            online.find { it.fingerprint == sharing.peer && sharedCapture.belongsTo(sharing.grantId, it.session) }
                ?.let { NotificationShare(it, sharing.grantId.toString()) }
        }
        val play = snap.permissions.entry(Capability.PLAY_AUDIO)
        val lanActions = buildList {
            if (snap.remoteInput.active) {
                add(ConnectionShortcut(ConnectionAction.STOP_REMOTE_INPUT, request = snap.remoteInput.activePeer))
            }
            addAll(connectionShortcuts(online, peers.size > 1, snap.lan.pcListening,
                play.status == CapabilityStatus.AVAILABLE && play.limits["pcm"] == SrapPcmInput.FORMAT,
                screen, playback, snap.sharingRequest != null || snap.lan.pendingPairing != null ||
                    snap.lan.aliasBinding != null || snap.lan.approvedNearbyPairing != null,
                reusableProjection = projectionSession.isActive,
                idleProjection = projectionSession.isActive && screen == null && playback == null).map {
                if (it.action == ConnectionAction.OPEN_PC) notificationPcShortcut(snap) else it
            })
        }.take(3)
        if (localActions.isEmpty()) return lanActions
        val pending = snap.sharingRequest != null || snap.lan.pendingPairing != null || snap.lan.approvedNearbyPairing != null || snap.lan.aliasBinding != null
        val pc = if (pending) listOf(notificationPcShortcut(snap)) + lanActions.filter { it.action != ConnectionAction.OPEN_PC }
            else lanActions.sortedByDescending { it.runsInService }
        // The two big-content volume buttons occupy their own row, outside Android's three standard actions.
        return localActions + pc.take(3 - localActions.count { !it.isCopyVolumeStep })
    }

    internal fun stopLocalRouteFromNotification(ticket: String?) {
        if (ticket == null || ticket != localRouteTicket || !lifecycleMachine.snapshot().localRouteActive) return
        nativeRouteRules.disarm(false)
        nativeAppRouting.restore()
    }

    internal fun setCopyGainFromNotification(shortcut: ConnectionShortcut) {
        if (shortcut.request == null || shortcut.request != localCopyControlTicket) return
        if (shortcut.isCopyVolumeStep) {
            nativeAppRouting.stepCopyGain(shortcut.action == ConnectionAction.LOCAL_COPY_INCREASE)
            return
        }
        val change = shortcut.localGain ?: return
        if (shortcut.action != ConnectionAction.LOCAL_COPY_GAIN || change != nativeAppRouting.copyMuteChange()) return
        nativeAppRouting.setCopyGain(nativeAppRouting.state.packageName, change.toPercent)
    }

    val localRouteAppLabel get() = nativeAppRouting.activeAppLabel

    fun captureSessionForPeer(peer: String): String? = lanController.uniqueSessionForPeer(peer)
    fun requestPcAudio(session: String, peer: String) = lanController.requestPcAudio(session, peer)
    fun stopPcAudio(session: String, request: String) = lanController.stopPcAudio(session, request)
    fun hasReusableProjection(session: String, peer: String): Boolean =
        lanController.uniqueSessionForPeer(peer) == session && lanController.hasTrustedSession(session) &&
            projectionSession.isOwnedBy(session, peer)
    fun canReuseScreenProjection(session: String, peer: String): Boolean =
        hasReusableProjection(session, peer) && projectionSession.canReuseScreen()
    fun hasRecordAudioPermission(): Boolean = sharedCapture.hasRecordAudioPermission()
    fun captureSource(app: String, uid: Int) = sharedCapture.source(app, uid)
    fun sharePlayback(
        targets: CaptureTargetSelection?,
        peer: String,
        session: String,
        resultCode: Int,
        data: android.content.Intent
    ): Boolean =
        lanController.uniqueSessionForPeer(peer) == session && lanController.hasTrustedSession(session) &&
            sharedCapture.begin(targets, peer, session, resultCode, data)
    fun reusePlayback(session: String, peer: String, targets: CaptureTargetSelection? = null): Boolean =
        hasReusableProjection(session, peer) && sharedCapture.reuseForPeer(session, peer, targets)
    fun updatePlaybackTargets(targets: CaptureTargetSelection): Boolean {
        val lease = projectionSession.currentLease() ?: return false
        if (lastLanState.connectedPeers.none { it.fingerprintSha256 == lease.peer } || keyguard.isDeviceLocked ||
            !lanController.hasTrustedSession(lease.session) || lanController.uniqueSessionForPeer(lease.peer) != lease.session) {
            return false
        }
        return sharedCapture.applyTargets(lease.session, lease.peer, targets) is OperationResult.Done
    }
    fun stopSharingPlayback() = sharedCapture.stop()
    fun setPlaybackSharingVolume(id: Long, percent: Int): Boolean =
        (floatingAudioVisible || lifecycleMachine.snapshot().uiAttached) && sharedCapture.setVolume(id, percent)
    fun shareScreen(session: String, peer: String, result: Int, data: android.content.Intent, width: Int, height: Int, dpi: Int): Boolean =
        lanController.uniqueSessionForPeer(peer) == session && lanController.hasTrustedSession(session) &&
            sharedScreen.begin(session, peer, result, data, width, height, dpi)
    fun reuseScreen(session: String, peer: String, width: Int, height: Int, dpi: Int): Boolean =
        canReuseScreenProjection(session, peer) && sharedScreen.reuseForPeer(session, peer, width, height, dpi)
    fun stopSharingScreen() = sharedScreen.stop()

    var mirrorClipboardEnabled: Boolean
        get() = sharedScreen.clipboardEnabled
        set(value) { sharedScreen.clipboardEnabled = value && hasFocusedAppWindow() }

    private fun exchangeMirrorText(text: String?): OperationResult<JsonObject> {
        if (!hasFocusedAppWindow()) return OperationResult.Failure(ProtocolError.PERMISSION_REQUIRED)
        val manager = appContext.getSystemService(android.content.ClipboardManager::class.java)
        return try {
            if (text != null) {
                manager.setPrimaryClip(android.content.ClipData.newPlainText("SonicRoute", text))
                OperationResult.Done(StrictJson.obj("written" to JsonBool(true)))
            } else {
                val clip = manager.primaryClip
                val plain = clip?.takeIf { it.itemCount == 1 && it.description.hasMimeType("text/plain") &&
                    it.description.extras?.getBoolean("android.content.extra.IS_SENSITIVE") != true }
                    ?.getItemAt(0)?.takeIf { it.uri == null && it.intent == null && it.htmlText == null }?.text?.toString()
                if (plain == null || !validMirrorText(plain)) OperationResult.Failure(ProtocolError.TARGET_UNAVAILABLE)
                else OperationResult.Done(StrictJson.obj("text" to StrictJson.str(plain)))
            }
        } catch (_: RuntimeException) { OperationResult.Failure(ProtocolError.IO_FAILURE) }
    }
    fun stopAllSharing() = projectionSession.stop()

    private fun onProjectionStopped(projectionId: Long) {
        sharedScreen.onProjectionStopped(projectionId)
        sharedCapture.onProjectionStopped(projectionId)
    }

    private fun onProjectionContentResized(projectionId: Long, width: Int, height: Int) {
        sharedScreen.onContentResized(projectionId, width, height)
    }

    private fun onProjectionStateChanged() {
        if (!initialized || Looper.myLooper() != Looper.getMainLooper()) {
            main.post(::onProjectionStateChanged)
            return
        }
        remoteInputController.onMirrorGrantChanged(sharedScreen.capability().limits["grant"])
        onLocalCapabilitiesObserved(lastLocalCapabilities)
        refreshNotificationIfRunning()
        publish()
    }

    private fun onRemoteInputControllerChanged() {
        if (!initialized || Looper.myLooper() != Looper.getMainLooper()) {
            main.post(::onRemoteInputControllerChanged)
            return
        }
        onLocalCapabilitiesObserved(lastLocalCapabilities)
        refreshNotificationIfRunning()
        publish()
    }

    private fun onScreenGeometryChanged(session: String, geometry: DisplayGeometry) {
        remoteInputController.onDisplayGeometryChanged(geometry)
        lanController.onDisplayGeometryChanged(session, geometry)
    }

    fun setRemoteInputEnabled(enabled: Boolean) {
        if (remoteInputEnabled == enabled) return
        remoteInputEnabled = enabled
        sharingSettings.edit().putBoolean(KEY_REMOTE_INPUT, enabled).apply()
        reconcileResources()
        if (enabled && backendPreference.mode != Backend.STANDARD && hasFocusedAppWindow()) {
            permissionSession?.enterForeground()
        }
        remoteInputController.setEnabledByUser(enabled)
        if (enabled) SonicRouteConnectionService.cancelRemoteInputPromptNotification(appContext)
    }

    fun stopRemoteInputByUser() {
        remoteInputController.stopActiveControlByUser()
    }

    fun isAccessibilityInputEnabled(): Boolean = RemoteControlAccessibilityService.isEnabledInSettings(appContext)

    private fun onCaptureTargetsChanged(session: String, selection: CaptureTargetSelection) {
        lanController.onCaptureTargetsChanged(session, selection)
    }

    private fun onCaptureSilencedChanged(session: String, silenced: Boolean) {
        lanController.onCaptureSilencedChanged(session, silenced)
    }

    private fun onSharingRequestStateChanged(session: String, kind: String, state: String, reason: String?) {
        lanController.onSharingRequestStateChanged(session, kind, state, reason)
    }

    private fun cancelLocalSharingByKind(session: String, peer: String, kind: String): OperationResult<Boolean> {
        if (captureSessionForPeer(peer) != session) return OperationResult.Failure(ProtocolError.STALE_SESSION)
        return OperationResult.Done(sharingPrompts.cancelFromPeer(session, kind))
    }

    fun setProjectionKeepAliveMode(mode: ProjectionKeepAliveMode) {
        if (projectionKeepAliveMode == mode) return
        projectionKeepAliveMode = mode
        sharingSettings.edit().putString(KEY_PROJECTION_KEEP_ALIVE, mode.prefValue).apply()
        projectionSession.setKeepAliveMode(mode)
        refreshNotificationIfRunning()
        publish()
    }

    fun setSharingAlertEnabled(enabled: Boolean) {
        if (sharingAlertEnabled == enabled) return
        sharingAlertEnabled = enabled
        sharingSettings.edit().putBoolean(KEY_SHARING_ALERT, enabled).apply()
        refreshNotificationIfRunning()
        publish()
    }

    fun sharingTargetLabel(request: LocalSharingRequest): String? {
        val targets = request.targets ?: return null
        if (targets.deviceMedia || targets.appKeys.isEmpty()) return null
        val catalog = lastAudioState.appCatalog.entries
        val firstPkg = targets.appKeys.first()
        val firstLabel = catalog.firstOrNull { it.packageName == firstPkg }?.label?.takeIf { it.isNotBlank() }
            ?: runCatching {
                val pm = appContext.packageManager
                val info = pm.getApplicationInfo(firstPkg, 0)
                pm.getApplicationLabel(info)?.toString()?.takeIf { it.isNotBlank() }
            }.getOrNull()
            ?: firstPkg
        return if (targets.appKeys.size == 1) firstLabel else "$firstLabel +${targets.appKeys.size - 1}"
    }

    private fun requestLocalSharing(
        session: String,
        peer: String,
        kind: String,
        requestId: String,
        targets: CaptureTargetSelection? = null
    ): OperationResult<AutoCloseable> {
        val sender = lastLanState.connectedPeers.firstOrNull { it.fingerprintSha256 == peer }
            ?: return OperationResult.Failure(ProtocolError.STALE_SESSION)
        if (captureSessionForPeer(peer) != session) return OperationResult.Failure(ProtocolError.STALE_SESSION)
        if (projectionSession.isOwnedBy(session, peer)) {
            when (kind) {
                "screen" -> {
                    if (sharedScreen.isStreaming) return OperationResult.Failure(ProtocolError.BUSY)
                    if (projectionSession.canReuseScreen()) {
                        val (w, h, dpi) = defaultDisplayGeometry(appContext)
                        if (sharedScreen.reuseForPeer(session, peer, w, h, dpi)) {
                            return OperationResult.Done(AutoCloseable {})
                        }
                    }
                }
                "audio" -> {
                    if (sharedCapture.hasRecordAudioPermission()) {
                        val effectiveTargets = targets ?: CaptureTargetSelection.DEVICE_MEDIA
                        if (sharedCapture.isRecording) {
                            if (targets == null) return OperationResult.Failure(ProtocolError.BUSY)
                            return when (val switched = sharedCapture.applyTargets(session, peer, effectiveTargets)) {
                                is OperationResult.Done -> OperationResult.Done(AutoCloseable {})
                                is OperationResult.Failure -> switched
                                is OperationResult.Pending -> OperationResult.Failure(ProtocolError.BUSY)
                            }
                        }
                        if (sharedCapture.reuseForPeer(session, peer, effectiveTargets)) {
                            return OperationResult.Done(AutoCloseable {})
                        }
                        if (!effectiveTargets.deviceMedia) {
                            return OperationResult.Failure(ProtocolError.TARGET_UNAVAILABLE, "playback_capture_target_unavailable")
                        }
                    }
                }
            }
        } else if (projectionSession.isActive) {
            return OperationResult.Failure(ProtocolError.BUSY)
        }
        return sharingPrompts.offer(session, peer, kind, sender.displayName, requestId, targets)
    }

    fun takeSharingRequest(request: LocalSharingRequest): Boolean {
        if (!hasFocusedAppWindow() ||
            (projectionSession.isActive && !projectionSession.isOwnedBy(request.session, request.peer)) ||
            (request.kind == "screen" && sharedScreen.isStreaming) ||
            (request.kind == "audio" && sharedCapture.isRecording) ||
            lastLanState.pendingPairing != null || lastLanState.approvedNearbyPairing != null || lastLanState.aliasBinding != null ||
            captureSessionForPeer(request.peer) != request.session || !lanController.hasTrustedSession(request.session)) return false
        return sharingPrompts.claim(request)
    }

    /** Same tapjacking and state checks as takeSharingRequest, scoped to a focused consent host window. */
    fun takeSharingRequestFromWindow(request: LocalSharingRequest, view: android.view.View): Boolean {
        val focused = view.isAttachedToWindow && view.hasWindowFocus() && view.isShown &&
            view.windowVisibility == android.view.View.VISIBLE &&
            keyguard?.let { !it.isDeviceLocked && !it.isKeyguardLocked } == true
        if (!focused ||
            (projectionSession.isActive && !projectionSession.isOwnedBy(request.session, request.peer)) ||
            (request.kind == "screen" && sharedScreen.isStreaming) ||
            (request.kind == "audio" && sharedCapture.isRecording) ||
            lastLanState.pendingPairing != null || lastLanState.approvedNearbyPairing != null || lastLanState.aliasBinding != null ||
            captureSessionForPeer(request.peer) != request.session || !lanController.hasTrustedSession(request.session)) return false
        return sharingPrompts.claim(request)
    }

    fun dismissSharingRequest(request: LocalSharingRequest) {
        if (!keyguard.isDeviceLocked && !keyguard.isKeyguardLocked) sharingPrompts.dismiss(request)
    }

    internal fun dismissSharingRequestById(localId: String?) {
        if (localId == null) return
        if (!keyguard.isDeviceLocked && !keyguard.isKeyguardLocked) sharingPrompts.dismissById(localId)
    }

    /** An Android permission UI can outlive the request that opened it, even on the same PC session. */
    fun canCompleteSharingReview(id: String, session: String, peer: String, kind: String): Boolean =
        !keyguard.isDeviceLocked && !keyguard.isKeyguardLocked && captureSessionForPeer(peer) == session &&
            lanController.hasTrustedSession(session) && sharingPrompts.isReviewing(id, session, peer, kind)

    fun finishSharingReview(id: String?, granted: Boolean = false) {
        if (id != null) sharingPrompts.finish(id, granted)
    }

    fun expireSharingRequests() = sharingPrompts.expireDue()

    internal fun onProjectionServiceStopped(owner: Any) {
        if (owner === projectionSession) projectionSession.stop()
    }

    fun currentSnapshot(): SonicRouteRuntimeSnapshot = SonicRouteRuntimeSnapshot(
        permissions = lastPermissionSnapshot,
        audio = lastAudioState,
        lan = lastLanState,
        lifecycle = lifecycleMachine.snapshot(),
        foregroundServiceRunning = fgsRunning,
        feasibilityReport = lastFeasibilityReport,
        probeInProgress = probeInProgress,
        volumeRules = automation.snapshot,
        media = mediaSessions.state,
        publishedMediaEnabled = publishedMediaEnabled,
        playbackSharing = sharedCapture.state,
        screenSharing = sharedScreen.state,
        reusableProjectionPeer = projectionSession.activePeer,
        nativeAppRoute = nativeAppRouting.state,
        nativeRouteRules = nativeRouteRules.state,
        preferredBackend = backendPreference.mode,
        sharingRequests = sharingPrompts.snapshot,
        reviewingSharingRequest = sharingPrompts.reviewing,
        bootStartEnabled = bootStartEnabled,
        autoConnectLanEnabled = autoConnectLanEnabled,
        projectionKeepAliveMode = projectionKeepAliveMode,
        sharingAlertEnabled = sharingAlertEnabled,
        remoteInput = remoteInputController.status()
    )

    // --- 1. UI Lifecycle ---

    /** Observing a window does not grant foreground Activity privileges or open the app catalog. */
    fun observeFloatingWindow(observer: (SonicRouteRuntimeSnapshot) -> Unit): AutoCloseable {
        windowObservers += observer
        return AutoCloseable { windowObservers -= observer }
    }

    fun setStandaloneWindow(wanted: Boolean) {
        if (standaloneWindow == wanted) return
        standaloneWindow = wanted
        if (fgsRunning && needsForegroundService) {
            // Refresh the start mode too if the user enabled standalone controls during a LAN session.
            SonicRouteConnectionService.updateWindowLifetime(appContext)
        }
        reconcileResources()
    }

    internal fun restoreStandaloneWindow() {
        standaloneWindow = (appContext as? FloatingWindowHost)?.wantsStandaloneWindow() == true
    }

    fun attachUi(listener: (SonicRouteRuntimeSnapshot) -> Unit) {
        main.removeCallbacks(finishRecreation)
        expireSharingRequests()
        listeners += listener
        lifecycleMachine.onUiAttached()
        reconcileResources()
        maybeAutoStartLan()
        lanController.refreshHotspot()
        listener(currentSnapshot())
    }

    fun detachUi(listener: (SonicRouteRuntimeSnapshot) -> Unit, changingConfiguration: Boolean = false) {
        listeners -= listener
        if (listeners.isNotEmpty()) return
        nativeAppRouting.cancelRead()
        main.removeCallbacks(finishRecreation)
        if (changingConfiguration) {
            main.postDelayed(finishRecreation, 5000)
        } else finishUiDetach()
    }

    private fun finishUiDetach() {
        if (!hasUnlockedQuickAudio()) permissionSession?.leaveForeground()

        // Leaving Activity: cancel UI-only feasibility probes, close any unconfirmed pairing window,
        // and stop local-UI-only test playback, while keeping an enabled PC LAN connection alive!
        probeInProgress = false
        feasibilityRunner?.close()
        feasibilityRunner = null
        appUpdates.cancelInFlight()

        lifecycleMachine.onUiDetached()
        appPickerOwners.clear()
        sharingWindow = null
        lanController.closePairingWindow()
        lanController.cancelAliasBinding()
        mediaSessions.cancelCommands(shared = false)
        audioController.saveLocalPreferences()
        audioController.stopLocalTestTone()
        reconcileResources()
    }

    fun setSharingWindowFocused(value: Boolean, view: android.view.View) {
        if (!value) {
            if (sharingWindow?.get() === view) sharingWindow = null
            return
        }
        if (listeners.isEmpty() || !view.isAttachedToWindow || !view.hasWindowFocus()) return
        sharingWindow = java.lang.ref.WeakReference(view)
        permissionSession?.enterForeground()
    }

    private fun hasFocusedAppWindow(): Boolean = sharingWindow?.get()?.let {
        it.isAttachedToWindow && it.hasWindowFocus() && it.isShown && it.windowVisibility == android.view.View.VISIBLE &&
            keyguard?.let { !it.isDeviceLocked && !it.isKeyguardLocked } == true
    } == true

    fun refreshForeground() {
        permissionSession?.refresh()
        audioController.refreshAll()
        mediaSessions.refresh()
    }

    private fun hasUnlockedQuickAudio(): Boolean =
        floatingAudioVisible && keyguard?.let { !it.isDeviceLocked && !it.isKeyguardLocked } == true

    private fun canUseQuickAudioControls(): Boolean =
        audioPageVisible && lifecycleMachine.snapshot().uiAttached || hasUnlockedQuickAudio()

    private var devicesPageVisible = false
    fun setFloatingAudioVisible(owner: Any, visible: Boolean) {
        if (!visible && floatingAudioOwner !== owner) return
        val wasVisible = floatingAudioVisible
        floatingAudioOwner = if (visible) owner else null
        if (wasVisible == visible) return
        if (!visible && !(audioPageVisible && lifecycleMachine.snapshot().uiAttached)) {
            nativeAppRouting.cancelRead()
        }
        reconcileResources()
        if (visible) {
            if (hasUnlockedQuickAudio()) permissionSession?.enterForeground()
        } else if (!hasFocusedAppWindow()) {
            permissionSession?.leaveForeground()
        }
    }

    fun setVisibleAudioPage(audio: Boolean, diagnostics: Boolean, devices: Boolean = false) {
        if (audioPageVisible == audio && diagnosticsVisible == diagnostics && devicesPageVisible == devices) return
        if (devicesPageVisible && !devices) {
            audioController.saveLocalPreferences()
            audioController.stopLocalTestTone()
        }
        if (audioPageVisible && !audio) {
            nativeAppRouting.cancelRead()
            mediaSessions.cancelCommands(shared = false)
        }
        audioPageVisible = audio
        devicesPageVisible = devices
        diagnosticsVisible = diagnostics
        reconcileResources()
        if (diagnostics) audioController.retryCatalogIfFailed()
    }

    fun setAppPickerOpen(owner: Any, open: Boolean) {
        val changed = if (open && lifecycleMachine.snapshot().uiAttached) appPickerOwners.add(owner) else appPickerOwners.remove(owner)
        if (!changed) return
        reconcileResources()
        if (open) audioController.retryCatalogIfFailed()
    }

    fun retryAppCatalogIfFailed() {
        if (lifecycleMachine.snapshot().uiAttached) audioController.retryCatalogIfFailed()
    }

    fun setPublishedMediaEnabled(enabled: Boolean) {
        if (publishedMediaEnabled == enabled || !lifecycleMachine.snapshot().uiAttached) return
        publishedMediaEnabled = enabled
        sharingSettings.edit().putBoolean("paired_computers", enabled).apply()
        if (!enabled) {
            mediaSessions.cancelCommands(shared = true)
            mediaSessions.cancelCommands(shared = false)
        }
        reconcileResources()
        mediaSessions.refresh()
        onMediaChanged()
    }

    fun readSharedMedia(): OperationResult<List<MediaPlayerSnapshot>> {
        if (!publishedMediaEnabled || lifecycleMachine.snapshot().activeSessionCount == 0) {
            return OperationResult.Failure(ProtocolError.PERMISSION_REQUIRED, "media_sharing_disabled")
        }
        return mediaSessions.read()
    }

    private fun readSharedMediaPackageState(packageName: String): OperationResult<Boolean> {
        if (!publishedMediaEnabled || lifecycleMachine.snapshot().activeSessionCount == 0) {
            return OperationResult.Failure(ProtocolError.PERMISSION_REQUIRED, "media_sharing_disabled")
        }
        return mediaSessions.readPackageState(packageName)
    }

    fun controlSharedMedia(sessionKey: String, action: String, positionMs: Long?,
                           completed: (OperationResult<MediaPlayerSnapshot>) -> Unit): AutoCloseable {
        if (!publishedMediaEnabled || lifecycleMachine.snapshot().activeSessionCount == 0) {
            completed(OperationResult.Failure(ProtocolError.PERMISSION_REQUIRED, "media_sharing_disabled"))
            return AutoCloseable {}
        }
        return mediaSessions.control(sessionKey, action, positionMs, shared = true, completed)
    }

    fun controlLocalMedia(key: String, action: String, completed: (OperationResult<MediaPlayerSnapshot>) -> Unit): AutoCloseable {
        if (!publishedMediaEnabled || !audioPageVisible || !lifecycleMachine.snapshot().uiAttached) {
            completed(OperationResult.Failure(ProtocolError.CANCELED))
            return AutoCloseable {}
        }
        return mediaSessions.control(key, action, null, shared = false, completed)
    }

    private fun mediaCapability(): CapabilityEntry {
        val media = mediaSessions.state
        val reason = when {
            !publishedMediaEnabled -> "local_media_sharing_disabled"
            !media.accessGranted -> "notification_listener_permission"
            media.unavailable -> "media_sessions_unavailable"
            else -> null
        }
        val status = when (reason) {
            null -> CapabilityStatus.AVAILABLE
            "media_sessions_unavailable" -> CapabilityStatus.UNAVAILABLE
            else -> CapabilityStatus.NEEDS_AUTHORIZATION
        }
        return CapabilityEntry(status, reason = reason, scope = "active_media", limits = mapOf("packageState" to "1"))
    }

    private fun onMediaChanged() {
        onLocalCapabilitiesObserved(lastLocalCapabilities)
        if (publishedMediaEnabled && lifecycleMachine.snapshot().activeSessionCount > 0) lanController.onMediaSessionsChanged()
        publish()
    }

    // --- 2. Network & Foreground Service Lifecycle ---

    fun setBootStartEnabled(enabled: Boolean) {
        if (bootStartEnabled == enabled) return
        bootStartEnabled = enabled
        startupSettings.edit().putBoolean(KEY_BOOT_START, enabled).apply()
        syncBootReceiverComponent(enabled)
        publish()
    }

    fun setAutoConnectLanEnabled(enabled: Boolean) {
        if (autoConnectLanEnabled == enabled) return
        autoConnectLanEnabled = enabled
        startupSettings.edit().putBoolean(KEY_AUTO_CONNECT_LAN, enabled).apply()
        if (enabled) {
            manualLanStopInSession = false
            maybeAutoStartLan()
        }
        publish()
    }

    internal fun onBootOrUpdateCompleted() {
        if (!bootStartEnabled) return
        syncBootReceiverComponent(true)
        val wantsWindow = (appContext as? FloatingWindowHost)?.wantsStandaloneWindow() == true
        val hasPeers = lastLanState.trustedPeers.isNotEmpty()
        if (!AutoConnectPolicy.shouldStartOnBoot(bootStartEnabled, autoConnectLanEnabled, hasPeers, wantsWindow)) return
        if (wantsWindow) standaloneWindow = true
        if (AutoConnectPolicy.shouldAutoStartLan(
                autoConnectEnabled = autoConnectLanEnabled,
                lanEnabled = lifecycleMachine.snapshot().lanEnabled,
                hasTrustedPeers = hasPeers,
                manuallyStoppedInSession = manualLanStopInSession
            )
        ) {
            startLanByUser(openPairing = false)
        } else if (wantsWindow) {
            reconcileResources()
            publish()
        }
    }

    private fun maybeAutoStartLan() {
        if (!AutoConnectPolicy.shouldAutoStartLan(
                autoConnectEnabled = autoConnectLanEnabled,
                lanEnabled = lifecycleMachine.snapshot().lanEnabled,
                hasTrustedPeers = lastLanState.trustedPeers.isNotEmpty(),
                manuallyStoppedInSession = manualLanStopInSession
            )
        ) return
        startLanByUser(openPairing = false)
    }

    private fun syncBootReceiverComponent(enabled: Boolean) {
        runCatching {
            val state = if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            appContext.packageManager.setComponentEnabledSetting(
                ComponentName(appContext, SonicRouteBootReceiver::class.java),
                state,
                PackageManager.DONT_KILL_APP
            )
        }
    }

    fun startLanByUser(openPairing: Boolean) {
        manualLanStopInSession = false
        val lanUp = lanController.probeLanAvailableNow()
        lifecycleMachine.onUserStartLan(openPairing = openPairing, currentLanAvailable = lanUp)
        writePersistedActiveFlag(active = true, reason = "user_started")

        if (!ensureForegroundService()) return
        lanController.enableLan(openPairing = openPairing && lifecycleMachine.snapshot().uiAttached)
        reconcileResources()
        publish()
    }

    fun openPairingWindow() {
        val snap = lifecycleMachine.snapshot()
        if (!snap.uiAttached) return
        if (!snap.lanEnabled) {
            startLanByUser(openPairing = true)
            return
        }
        lifecycleMachine.onUserOpenPairing()
        lanController.openPairingWindow()
        refreshNotificationIfRunning()
        publish()
    }

    fun closePairingWindow() {
        lifecycleMachine.onUserClosePairing()
        lanController.closePairingWindow()
        refreshNotificationIfRunning()
        publish()
    }

    fun retryReceiver() = lanController.retryReceiver()

    fun disconnectPeerSession(fingerprint: String, session: String) {
        if (!keyguard.isDeviceLocked && !keyguard.isKeyguardLocked) lanController.disconnectPeerSession(fingerprint, session)
    }

    private fun canDecideTrust(approve: Boolean) = if (approve) hasFocusedAppWindow()
        else !keyguard.isKeyguardLocked && !keyguard.isDeviceLocked

    fun decidePendingPairing(approve: Boolean) {
        if (canDecideTrust(approve)) lanController.decidePendingPairing(approve)
    }

    fun decidePendingPairing(expected: PendingPairingRequest, approve: Boolean): Boolean =
        canDecideTrust(approve) && lanController.decidePendingPairing(expected, approve)

    fun cancelApprovedNearby(expected: PendingPairingRequest): Boolean =
        canDecideTrust(false) && lanController.cancelApprovedNearby(expected)

    fun decideAliasBinding(confirmationId: String, approve: Boolean) {
        if (canDecideTrust(approve)) lanController.decideAliasBinding(confirmationId, approve)
    }

    fun revokePeer(fingerprintSha256: String) {
        lanController.revokePeer(fingerprintSha256)
    }

    fun stopLanByUser() {
        manualLanStopInSession = true
        stopLan(null)
    }

    internal fun stopLanAfterForegroundDenial(reason: String) = stopLan(reason)

    private fun stopLan(failure: String?) {
        sharingPrompts.clear()
        projectionSession.stop()
        writePersistedActiveFlag(active = false, reason = failure ?: "user_stopped")
        lifecycleMachine.onUserStopLan(if (failure == null) LanStopReason.USER_STOPPED else LanStopReason.FGS_START_DENIED)
        lanController.disableLanCompletely(errorDetail = failure)
        reconcileResources()
        publish()
    }

    internal fun onForegroundServiceActive(active: Boolean) {
        if (!active && fgsStartPending) return
        if (!active && fgsRunning && needsForegroundService) {
            onForegroundServiceFailed("fgs_stopped")
            return
        }
        fgsStartPending = false
        fgsRunning = active
        val lc = lifecycleMachine.snapshot()
        lastFgsLanFlag = active && lc.lanEnabled
        lastFgsMediaFlag = active && lc.shouldIncludeMediaPlaybackFgsType
        publish()
    }

    internal fun onCanceledForegroundStartDelivered() { fgsStartPending = false }

    internal fun onForegroundServiceFailed(reason: String) {
        fgsStartPending = false
        fgsRunning = false
        val hadWindow = standaloneWindow
        standaloneWindow = false
        if (hadWindow && reason != "fgs_stopped") (appContext as? FloatingWindowHost)?.onFloatingWindowDenied()
        val previous = lifecycleMachine.snapshot()
        lifecycleMachine.onFgsStartFailed()
        if (previous.localRouteActive) onLocalForegroundDenied()
        if (previous.lanEnabled) {
            writePersistedActiveFlag(active = false, reason = reason)
            lanController.disableLanCompletely(errorDetail = reason)
        }
        reconcileResources()
        publish()
    }

    internal fun onLocalForegroundDenied() = nativeAppRouting.foregroundPlaybackUnavailable(nativeRouteRules.active)

    private fun ensureForegroundService(): Boolean {
        if (fgsRunning || fgsStartPending) return true
        fgsStartPending = true
        val lc = lifecycleMachine.snapshot()
        if (SonicRouteConnectionService.startOrUpdate(appContext, lc.localRouteActive,
                standaloneWindow && !lc.shouldRunForegroundService)) return true
        onForegroundServiceFailed("fgs_start_blocked")
        return false
    }

    // --- 3. Privileged Backend Lifecycle ---

    fun selectBackend(backend: Backend) {
        if (listeners.isEmpty() || !hasFocusedAppWindow()) return
        permissionSession?.select(backend)
    }

    fun runFeasibilityProbe() {
        val snap = lastPermissionSnapshot
        if (feasibilityRunner == null) {
            feasibilityRunner = PrivilegedFeasibilityRunner(appContext) { report, capUpdates ->
                probeInProgress = false
                val current = permissionSession?.currentSnapshot() ?: lastPermissionSnapshot
                if (current.generation == report.generation) {
                    lastFeasibilityReport = report
                    permissionSession?.updateCapabilities(report.generation, capUpdates)
                    publish()
                }
            }
        }
        probeInProgress = true
        publish()
        feasibilityRunner?.runProbe(
            snap,
            audioController.currentState(),
            audioController.activeSelfAudioSessionId()
        )
    }

    // --- 4. Audio & Device Commands ---

    fun nativeAppOutputs(): List<NativeAppOutput> =
        if (canUseQuickAudioControls()) nativeAppRouting.physicalOutputs() else emptyList()

    fun readNativeAppOutput(app: AppCatalogEntry): Boolean {
        if (!audioPageVisible || !lifecycleMachine.snapshot().uiAttached || nativeAppRouting.state.active) return false
        val catalogApp = lastAudioState.appCatalog.entries.singleOrNull {
            !it.isSelf && it.packageName == app.packageName && it.uid == app.uid
        } ?: run { nativeAppRouting.cancelRead(); return false }
        nativeAppRouting.readOutput(catalogApp, lastPermissionSnapshot)
        return true
    }

    fun cancelNativeAppOutputRead() = nativeAppRouting.cancelRead()

    // The home panel resolves individual signed pins. Opening it does not require enumerating the launcher.
    fun readPinnedAppOutput(pin: HomeQuickAppPin, app: AppCatalogEntry): Boolean {
        if (!canUsePin(pin, app) || nativeAppRouting.state.active) return false
        nativeAppRouting.readOutput(app, lastPermissionSnapshot, pin.signer)
        return true
    }

    fun routePinnedApp(pin: HomeQuickAppPin, app: AppCatalogEntry, output: NativeAppOutput, copy: Boolean): Boolean {
        if (!canUsePin(pin, app) || nativeAppRouting.state.active) return false
        nativeRouteRules.disarm(false)
        if (copy) nativeAppRouting.playCopy(app, output, lastPermissionSnapshot, pin.signer)
        else nativeAppRouting.apply(app, output, lastPermissionSnapshot, pin.signer)
        return true
    }

    fun routePinnedAppCopy(pin: HomeQuickAppPin, app: AppCatalogEntry, outputs: List<NativeAppOutput>): Boolean {
        val unique = outputs.distinctBy { it.id }
        if (unique.isEmpty() || !canUsePin(pin, app) || nativeAppRouting.state.active) return false
        nativeRouteRules.disarm(false)
        nativeAppRouting.playCopy(app, unique, lastPermissionSnapshot, pin.signer)
        return true
    }

    private fun canUsePin(pin: HomeQuickAppPin, app: AppCatalogEntry) =
        canUseQuickAudioControls() && !app.isSelf && pin.packageName == app.packageName

    fun setLocalCopyGain(packageName: String, percent: Int): Boolean =
        (floatingAudioVisible || audioPageVisible && lifecycleMachine.snapshot().uiAttached) &&
            nativeAppRouting.setCopyGain(packageName, percent)

    fun changeLocalCopyMute(packageName: String, targetId: Int, expectedPercent: Int): Boolean {
        val change = nativeAppRouting.copyMuteChange() ?: return false
        if (nativeAppRouting.state.packageName != packageName || nativeAppRouting.state.targetId != targetId ||
            change.from.percent != expectedPercent) return false
        return setLocalCopyGain(packageName, change.toPercent)
    }

    fun routeLocalApp(packageName: String, selectedUid: Int, output: NativeAppOutput) =
        startLocalAppOutput(packageName, selectedUid, output, localCopy = false)

    fun copyLocalAppAudio(packageName: String, selectedUid: Int, output: NativeAppOutput) =
        startLocalAppOutput(packageName, selectedUid, output, localCopy = true)

    private fun startLocalAppOutput(packageName: String, selectedUid: Int, output: NativeAppOutput, localCopy: Boolean): Boolean {
        if (!audioPageVisible || !lifecycleMachine.snapshot().uiAttached || nativeAppRouting.state.active) return false
        val app = lastAudioState.appCatalog.entries.singleOrNull {
            !it.isSelf && it.packageName == packageName && it.uid == selectedUid
        } ?: return false
        nativeRouteRules.disarm(false)
        if (localCopy) nativeAppRouting.playCopy(app, output, lastPermissionSnapshot)
        else nativeAppRouting.apply(app, output, lastPermissionSnapshot)
        return true
    }

    fun restoreLocalAppRoute() {
        if (canUseQuickAudioControls()) {
            nativeRouteRules.disarm(false)
            nativeAppRouting.restore()
        }
    }

    fun saveNativeRouteRule(pkg: String, uid: Int, output: NativeAppOutput, label: String): Boolean {
        if (!audioPageVisible || !lifecycleMachine.snapshot().uiAttached) return false
        val app = lastAudioState.appCatalog.entries.singleOrNull { !it.isSelf && it.packageName == pkg && it.uid == uid } ?: return false
        return nativeRouteRules.save(app, output, label)
    }

    fun useNativeRouteRule(pkg: String): Boolean {
        if (!audioPageVisible || !lifecycleMachine.snapshot().uiAttached) return false
        if (nativeRouteRules.state.armed == pkg) { nativeRouteRules.disarm(true); return true }
        return nativeRouteRules.arm(pkg)
    }

    fun removeNativeRouteRule(pkg: String) {
        if (audioPageVisible && lifecycleMachine.snapshot().uiAttached) nativeRouteRules.remove(pkg)
    }

    private fun onNativeAppRoutingChanged() {
        val phase = nativeAppRouting.state.phase
        val previous = localRoutePhase
        // The explicit output buttons disarm saved preferences before starting a job. Request
        // foreground execution while the user can still switch to the player to start its audio.
        val manualStart = (phase == "applying" || phase == "copying") && !nativeRouteRules.active &&
            canUseQuickAudioControls()
        val active = lastPermissionSnapshot.active != Backend.STANDARD &&
            (manualStart || phase == "verified" || phase == "copy_verified" || previous != null && nativeAppRouting.state.active)
        localRoutePhase = phase.takeIf { active }
        val previousMute = localMuteAction
        localMuteAction = if (active) nativeAppRouting.copyMuteChange() else null
        val route = nativeAppRouting.state
        val copyConfirmed = active && route.copyTargetsVerified && route.copyGainPercent != null
        val previousPercent = localCopyPercent
        localCopyPercent = route.copyGainPercent.takeIf { copyConfirmed }
        if (copyConfirmed && localCopyControlTicket == null) localCopyControlTicket = java.util.UUID.randomUUID().toString()
        if (!copyConfirmed) localCopyControlTicket = null
        if (active && localRouteTicket == null) localRouteTicket = java.util.UUID.randomUUID().toString()
        if (!active) localRouteTicket = null
        if (lifecycleMachine.snapshot().localRouteActive != active) lifecycleMachine.onLocalRouteChanged(active)
        nativeRouteRules.routeChanged()
        reconcileResources()
        if (previous != localRoutePhase) refreshNotificationIfRunning()
        else if (previousMute != localMuteAction || previousPercent != localCopyPercent) SonicRouteConnectionService.refreshCopyGainIfRunning()
        publish()
    }

    private fun onNativeRulesChanged() {
        audioController.setAutomationMonitoring(automation.active || nativeRouteRules.active)
        reconcileResources()
        publish()
    }

    fun selectOutputTarget(targetKey: String) = audioController.selectLocalOutput(targetKey)

    fun toggleLocalTestTone() {
        val state = audioController.currentState().localPlayback.state
        if (state == OwnedPlaybackState.PLAYING || state == OwnedPlaybackState.STARTING) {
            audioController.stopLocalTestTone()
        } else {
            audioController.startLocalTestTone()
        }
    }

    fun toggleOwnedTrackMute() {
        audioController.setLocalTrackMuted(!audioController.currentState().localPlayback.trackMuted)
    }

    fun setOwnedTrackGainPercent(percent: Int) = audioController.setLocalTrackGain(percent)
    fun saveLocalPlaybackSettings() = audioController.saveLocalPreferences()
    fun setOwnedFocusEnabled(enabled: Boolean) = audioController.setOwnedFocusEnabled(enabled)

    fun saveVolumeRule(rule: LocalVolumeRule) = automation.save(rule)
    fun removeVolumeRule(event: OutputEvent) = automation.remove(event)

    private fun onRulesChanged() {
        audioController.setAutomationMonitoring(automation.active || nativeRouteRules.active)
        publish()
    }

    fun compatibilityReport(): String {
        val snapshot = currentSnapshot()
        return buildString {
            appendLine("SonicRoute Android compatibility v1")
            appendLine("api=${android.os.Build.VERSION.SDK_INT}")
            appendLine("backend=${snapshot.permissions.active.wireId}")
            for (backend in Backend.entries)
                appendLine("${backend.wireId}=${snapshot.permissions.backends[backend]?.status ?: BackendStatus.UNCHECKED}")
            for (capability in Capability.entries)
                appendLine("${capability.wireId}=${snapshot.permissions.entry(capability).status.wireId}")
            appendLine("lan=${snapshot.lifecycle.phase.name}")
            compatibilityEvents.appendTo(this)
        }
    }

    fun setSystemMediaVolumePercent(percent: Int): OperationResult<SystemVolumeSnapshot> =
        audioController.setSystemMediaVolumePercent(percent)

    fun setSystemMediaMuted(muted: Boolean): OperationResult<SystemVolumeSnapshot> =
        audioController.setSystemMediaMuted(muted)

    fun buildBluetoothSettingsIntent() = audioController.buildBluetoothSettingsIntent()

    // --- Internal Reconciliation & Callbacks ---

    private fun reconcileResources() {
        if (reconciling) return
        reconciling = true
        try {
            val lc = lifecycleMachine.snapshot()

            // A selected output and an armed preference each need backend revocation events.
            if (lc.shouldHoldPermissionListeners || floatingAudioVisible && backendPreference.mode != Backend.STANDARD ||
                (remoteInputEnabled && lc.activeSessionCount > 0 && backendPreference.mode != Backend.STANDARD) ||
                nativeAppRouting.state.active || nativeRouteRules.active ||
                permissionSession?.awaitingAuthorization == true) {
                ensurePermissionSessionStarted()
            } else {
                teardownPermissionSession()
            }

            // Audio / volume / Bluetooth observers: active ONLY while UI is visible OR a trusted PC is connected.
            audioController.setObserversActive(
                lc.activeSessionCount > 0 || lc.uiAttached && (audioPageVisible || devicesPageVisible || diagnosticsVisible),
                floatingAudioVisible
            )
            audioController.setCatalogNeeded(org.sonicroute.core.LocalAppCatalog.isNeeded(
                lc.activeSessionCount, lc.uiAttached, appPickerOwners.isNotEmpty(), diagnosticsVisible))
            mediaSessions.setNeeded(publishedMediaEnabled && (lc.uiAttached && audioPageVisible || lc.activeSessionCount > 0))
        } finally {
            reconciling = false
        }
        // Android can reject promotion synchronously. Reconcile a retired route's observers then, too.
        val current = lifecycleMachine.snapshot()
        if (!current.shouldRunForegroundService && !standaloneWindow) {
            // A dispatched start must reach startForeground before Android allows this service to stop.
            if (fgsRunning) {
                fgsRunning = false
                SonicRouteConnectionService.stop(appContext)
            }
        } else if (!fgsRunning) {
            ensureForegroundService()
        } else if (current.lanEnabled != lastFgsLanFlag || current.shouldIncludeMediaPlaybackFgsType != lastFgsMediaFlag) {
            lastFgsLanFlag = current.lanEnabled
            lastFgsMediaFlag = current.shouldIncludeMediaPlaybackFgsType
            SonicRouteConnectionService.updateForegroundTypeIfRunning(appContext)
        }
    }

    private fun ensurePermissionSessionStarted() {
        if (permissionSession != null) return
        val session = PermissionSession(
            backendPreference,
            ::hasFocusedAppWindow,
            ::onPermissionsChanged,
            canRestoreSaved = { hasFocusedAppWindow() || hasUnlockedQuickAudio() }
        )
        permissionSession = session
        lastKnownGeneration = -1L
        session.start()
    }

    private fun teardownPermissionSession() {
        val existing = permissionSession ?: return
        permissionSession = null
        existing.close()
        lastPermissionSnapshot = PermissionSession.initialStandardSnapshot()
        lastKnownGeneration = -1L
        lastFeasibilityReport = null
        probeInProgress = false
    }

    private fun onPermissionsChanged(snapshot: PermissionSnapshot) {
        val genChanged = snapshot.generation != lastKnownGeneration
        val playbackChanged = lastPermissionSnapshot.entry(Capability.PLAY_AUDIO) != snapshot.entry(Capability.PLAY_AUDIO)
        lastPermissionSnapshot = snapshot
        if (playbackChanged && lastLanState.connectedPeers.isNotEmpty()) refreshNotificationIfRunning()
        nativeRouteRules.backendChanged(snapshot)
        nativeAppRouting.backendChanged(snapshot)
        if (genChanged) {
            lastKnownGeneration = snapshot.generation
            // MediaProjection and local sharing prompts are standard Android APIs bound to the
            // trusted peer session, independent of Shizuku/DirectRoot backend generation transitions.
            probeInProgress = false
            feasibilityRunner?.cancelActive()
            lastFeasibilityReport = null
            if (lastLocalCapabilities.isNotEmpty() &&
                permissionSession?.updateCapabilities(snapshot.generation, lastLocalCapabilities) == true
            ) {
                return
            }
        }
        val desiredInputCap = remoteInputController.capability(sharedScreen.state?.peer)
        if (snapshot.entry(Capability.REMOTE_INPUT) != desiredInputCap) {
            onLocalCapabilitiesObserved(lastLocalCapabilities)
            return
        }
        if (lastPermissionSnapshot !== snapshot) return
        lanController.onPermissionSnapshotChanged(snapshot)
        publish()
        if (listeners.isEmpty() && !lifecycleMachine.snapshot().shouldHoldPermissionListeners &&
            !(remoteInputEnabled && lifecycleMachine.snapshot().activeSessionCount > 0 && backendPreference.mode != Backend.STANDARD) &&
            !nativeAppRouting.state.active && !nativeRouteRules.active && permissionSession?.awaitingAuthorization == false) {
            main.removeCallbacks(releaseAuthorization)
            main.post(releaseAuthorization)
        }
    }

    private fun onLocalCapabilitiesObserved(updates: Map<Capability, CapabilityEntry>) {
        lastLocalCapabilities = updates + (Capability.CAPTURE_APP to sharedCapture.capability(false)) +
            (Capability.CAPTURE_DEVICE to sharedCapture.capability(true)) +
            (Capability.PROMPT_SHARING to CapabilityEntry(CapabilityStatus.AVAILABLE, scope = "local_confirmation",
                limits = mapOf("targets" to "1", "status" to "1", "cancel" to "1"))) +
            (Capability.MIRROR_DISPLAY to sharedScreen.capability()) +
            (Capability.REMOTE_INPUT to remoteInputController.capability(sharedScreen.state?.peer)) +
            (Capability.MEDIA_CONTROL to mediaCapability())
        val current = permissionSession?.currentSnapshot() ?: return
        permissionSession?.updateCapabilities(current.generation, lastLocalCapabilities)
    }

    private fun onAudioStateChanged(state: LocalAudioState) {
        val remotePlaybackFailed = state.playback.state == OwnedPlaybackState.ERROR &&
            lastAudioState.playback.state != OwnedPlaybackState.ERROR
        lastAudioState = state
        val playing = state.localPlayback.state == OwnedPlaybackState.PLAYING ||
            state.localPlayback.state == OwnedPlaybackState.STARTING
        val lc = lifecycleMachine.snapshot()
        if (lc.uiAttached && lc.localUiAudioActive != playing) {
            lifecycleMachine.onLocalUiAudioActiveChanged(playing)
            reconcileResources()
        }
        if (remotePlaybackFailed) lanController.onRemotePlaybackFailed()
        publish()
    }

    private fun onLanStateChanged(state: LanServerState) {
        val previous = lastLanState
        lastLanState = state
        sharingPrompts.retainSessions { lanController.uniqueSessionForPeer(it.peer) == it.session }
        projectionSession.checkPeers(state.connectedPeers)
        projectionSession.checkSession(lanController::hasTrustedSession)
        if (state.activeInvite != null && !lifecycleMachine.snapshot().pairingOpen) lifecycleMachine.onUserOpenPairing()
        else if (state.activeInvite == null && lifecycleMachine.snapshot().pairingOpen) lifecycleMachine.onUserClosePairing()
        if (previous.listening != state.listening || previous.waitingForLan != state.waitingForLan ||
            previous.connectedPeers != state.connectedPeers || previous.pcListening != state.pcListening ||
            previous.pendingPairing != state.pendingPairing || previous.approvedNearbyPairing != state.approvedNearbyPairing ||
            previous.aliasBinding != state.aliasBinding || (previous.activeInvite == null) != (state.activeInvite == null)) {
            refreshNotificationIfRunning()
        }
        publish()
    }

    private fun onLanAvailabilityChanged(available: Boolean) {
        lifecycleMachine.onLanAvailabilityChanged(available)
        reconcileResources()
        refreshNotificationIfRunning()
        publish()
    }

    private fun onActiveSessionCountChanged(count: Int) {
        lifecycleMachine.onActiveSessionsChanged(count)
        if (count == 0) mediaSessions.cancelCommands(shared = true)
        reconcileResources()
        refreshNotificationIfRunning()
        publish()
    }

    private fun onRemoteAudioActiveChanged(active: Boolean): Boolean {
        lifecycleMachine.onRemoteAudioActiveChanged(active)
        reconcileResources()
        refreshNotificationIfRunning()
        publish()
        // Promotion can synchronously drop mediaPlayback or tear down LAN entirely.
        val current = lifecycleMachine.snapshot()
        return !active || (fgsRunning && current.lanEnabled && current.remoteAudioActive &&
            SonicRouteConnectionService.hasMediaPlaybackType())
    }

    private fun refreshNotificationIfRunning() {
        if (fgsRunning && lifecycleMachine.snapshot().shouldRunForegroundService) {
            SonicRouteConnectionService.updateIfRunning(appContext)
        }
    }

    private fun publish() {
        if (listeners.isEmpty() && windowObservers.isEmpty()) return
        val snap = currentSnapshot()
        for (listener in listeners) {
            listener(snap)
        }
        for (observer in windowObservers) observer(snap)
    }

    private fun consumePersistedActiveFlag(): Boolean {
        val wasActive = runCatching {
            if (!stateFile.isFile) return@runCatching false
            val root = StrictJson.parseUtf8(stateFile.readBytes()) as? JsonObject ?: return@runCatching false
            (root["active"] as? JsonBool)?.value == true
        }.getOrDefault(false)
        if (wasActive) {
            writePersistedActiveFlag(active = false, reason = "process_reclaimed")
        }
        return wasActive
    }

    private fun writePersistedActiveFlag(active: Boolean, reason: String) {
        runCatching {
            stateFile.parentFile?.mkdirs()
            val payload = StrictJson.encodeUtf8(
                StrictJson.obj(
                    "active" to StrictJson.bool(active),
                    "reason" to StrictJson.str(reason)
                )
            )
            val tmp = File(stateFile.parentFile, stateFile.name + ".tmp")
            FileOutputStream(tmp).use { fos ->
                fos.write(payload)
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            if (!tmp.renameTo(stateFile)) {
                stateFile.writeBytes(payload)
                tmp.delete()
            }
        }
    }

    fun appVersionName(): String = resolveAppVersion()

    private fun resolveAppVersion(): String = runCatching {
        if (Build.VERSION.SDK_INT >= 33) {
            appContext.packageManager.getPackageInfo(
                appContext.packageName,
                PackageManager.PackageInfoFlags.of(0)
            ).versionName
        } else {
            @Suppress("DEPRECATION")
            appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName
        }
    }.getOrNull() ?: "0.1.0"

    fun refreshAppearance() {
        val words = AppAppearance.forStrings(appContext)
        val tags = words.resources.configuration.locales.toLanguageTags()
        if (localeTags == tags) return
        localeTags = tags
        audioController.updateOutputLabels(words.getString(R.string.local_audio_speaker), words.getString(R.string.local_audio_follow))
        SonicRouteConnectionService.refreshLanguageIfRunning(appContext)
    }

    companion object {
        internal const val STARTUP_PREFS_NAME = "startup_settings"
        internal const val KEY_BOOT_START = "boot_start"
        internal const val KEY_AUTO_CONNECT_LAN = "auto_connect_lan"
        internal const val KEY_PROJECTION_KEEP_ALIVE = "projection_keep_alive"
        internal const val KEY_SHARING_ALERT = "sharing_request_alert"
        internal const val KEY_REMOTE_INPUT = "remote_input_enabled"

        @Volatile private var instance: SonicRouteRuntime? = null

        fun getInstance(context: Context): SonicRouteRuntime {
            return instance ?: synchronized(this) {
                instance ?: SonicRouteRuntime(context.applicationContext).also { instance = it }
            }
        }
    }
}
