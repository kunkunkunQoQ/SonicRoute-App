package org.sonicroute.platform

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import org.sonicroute.core.*

data class RemoteInputStatus(
    val enabledByUser: Boolean = false,
    val accessibilityReady: Boolean = false,
    val privilegedBackendReady: Boolean = false,
    val privilegedVerifying: Boolean = false,
    val privilegedDeniedReason: String? = null,
    val activePeer: String? = null,
    val activeEngine: RemoteInputEngineKind? = null,
    val pausedForLock: Boolean = false,
    val userStoppedForGrant: Boolean = false
) {
    val active: Boolean get() = activePeer != null && activeEngine != null
}

/**
 * Coordinates dual-engine remote input (Privileged Shizuku/DirectRoot -> AccessibilityService fallback),
 * lock-screen auto-pause, stuck-pointer watchdog (only active while fingers/keys are down),
 * rotation geometry synchronization, and local safety revocation.
 */
internal class RemoteInputController(
    private val context: Context,
    private val sharedScreen: SharedScreenProjection,
    private val permissionSnapshot: () -> PermissionSnapshot,
    private val preferredBackend: () -> Backend = { Backend.STANDARD },
    private val onStateChanged: () -> Unit,
    private val onNotifySessionState: (session: String, streamId: Long, state: String, engine: String?, reason: String?) -> Unit,
    private val onPromptRequested: (peer: String) -> Unit,
    initialEnabled: Boolean = false
) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private var enabledByUser = initialEnabled
    private var privilegedDeniedGeneration = -1L
    private var privilegedDeniedReason: String? = null
    private var userStoppedGrant: String? = null
    private var lastPromptAtMs = 0L

    private class ActiveSession(
        val sessionId: String,
        val peer: String,
        val displayStreamId: Long,
        val inputStreamId: Long,
        val stateMachine: RemoteInputStateMachine,
        @Volatile var engine: RemoteInputEngine,
        var privilegedBridge: PrivilegedInputBridge?,
        @Volatile var geometry: DisplayGeometry,
        @Volatile var pausedForLock: Boolean = false,
        @Volatile var closed: Boolean = false
    )

    private var active: ActiveSession? = null
    private var screenReceiverRegistered = false
    private var watchdogArmed = false
    @Volatile private var closed = false

    private val accessibilityListener: () -> Unit = {
        main.post {
            if (!closed) {
                val cur = synchronized(lock) { active }
                if (cur != null && cur.engine.kind == RemoteInputEngineKind.ACCESSIBILITY && !RemoteControlAccessibilityService.isConnected()) {
                    revokeActive("a11y_disconnected")
                }
                onStateChanged()
            }
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val cur = synchronized(lock) { active } ?: return
            when (action) {
                Intent.ACTION_SCREEN_OFF -> {
                    val engine = cur.engine
                    if (!cur.pausedForLock) {
                        cur.pausedForLock = true
                        drainAndRelease(cur)
                        onNotifySessionState(cur.sessionId, cur.inputStreamId, "paused", engine.kind.wireId, "screen_locked")
                        onStateChanged()
                    }
                }
                Intent.ACTION_USER_PRESENT -> {
                    if (cur.pausedForLock) {
                        cur.pausedForLock = false
                        onNotifySessionState(cur.sessionId, cur.inputStreamId, "active", cur.engine.kind.wireId, null)
                        onStateChanged()
                    }
                }
            }
        }
    }

    private val watchdogTick = object : Runnable {
        override fun run() {
            val cur = synchronized(lock) {
                watchdogArmed = false
                active
            } ?: return
            if (cur.closed) return
            val expired = cur.stateMachine.collectExpired(SystemClock.elapsedRealtime())
            if (!expired.isEmpty) {
                for (p in expired.pointers) cur.engine.releasePointer(p.pointerId, p.normX, p.normY, cur.geometry)
                for (k in expired.keys) cur.engine.releaseKey(k.keyCode, k.metaState)
            }
            if (cur.stateMachine.hasActiveInputs && !cur.closed) {
                armWatchdogLocked()
            }
        }
    }

    init {
        RemoteControlAccessibilityService.addAvailabilityListener(accessibilityListener)
    }

    fun setEnabledByUser(enabled: Boolean) {
        val changed = synchronized(lock) {
            if (enabledByUser == enabled) false
            else {
                enabledByUser = enabled
                if (enabled) {
                    userStoppedGrant = null
                    privilegedDeniedGeneration = -1L
                    privilegedDeniedReason = null
                }
                true
            }
        }
        if (!changed) return
        if (!enabled) revokeActive("user_disabled")
        onStateChanged()
    }

    fun isEnabledByUser(): Boolean = synchronized(lock) { enabledByUser }

    fun onMirrorGrantChanged(newGrant: String?) {
        val cur = synchronized(lock) {
            if (userStoppedGrant != null && userStoppedGrant != newGrant) {
                userStoppedGrant = null
            }
            if (newGrant != null && privilegedDeniedReason != "miui_security_input_disabled") {
                privilegedDeniedGeneration = -1L
                privilegedDeniedReason = null
            }
            active
        }
        if (cur != null && newGrant == null) {
            revokeActive("mirror_stopped")
        }
    }

    fun onDisplayGeometryChanged(geometry: DisplayGeometry) {
        val cur = synchronized(lock) { active } ?: return
        synchronized(cur) {
            if (cur.closed || cur.geometry == geometry) return
            // Cancel with the old coordinates before accepting input in the new orientation.
            drainAndRelease(cur)
            cur.geometry = geometry
        }
    }

    fun stopActiveControlByUser() {
        val screenGrant = sharedScreen.capability().limits["grant"]
        synchronized(lock) {
            if (screenGrant != null) userStoppedGrant = screenGrant
        }
        revokeActive("user_stopped")
        onStateChanged()
    }

    fun status(): RemoteInputStatus {
        val perm = permissionSnapshot()
        val preferred = preferredBackend()
        val a11yReady = RemoteControlAccessibilityService.isConnected()
        val privReady = isPrivilegedBackendEligible(perm)
        val privVerifying = preferred != Backend.STANDARD && !privReady &&
            perm.backends[preferred]?.status in setOf(BackendStatus.VERIFYING, BackendStatus.UNCHECKED)
        return synchronized(lock) {
            val screenGrant = sharedScreen.capability().limits["grant"]
            RemoteInputStatus(
                enabledByUser = enabledByUser,
                accessibilityReady = a11yReady,
                privilegedBackendReady = privReady && privilegedDeniedGeneration != perm.generation,
                privilegedVerifying = privVerifying,
                privilegedDeniedReason = if (privilegedDeniedGeneration == perm.generation) privilegedDeniedReason else null,
                activePeer = active?.peer,
                activeEngine = active?.engine?.kind,
                pausedForLock = active?.pausedForLock == true,
                userStoppedForGrant = screenGrant != null && userStoppedGrant == screenGrant
            )
        }
    }

    fun capability(peer: String?): CapabilityEntry {
        val perm = permissionSnapshot()
        val a11yReady = RemoteControlAccessibilityService.isConnected()
        val privAvailable = isPrivilegedBackendEligible(perm) && synchronized(lock) { privilegedDeniedGeneration != perm.generation }
        val screenCap = sharedScreen.capability()
        val screenGrant = screenCap.limits["grant"]
        val enabled = synchronized(lock) { enabledByUser }
        val stoppedThisGrant = synchronized(lock) { screenGrant != null && userStoppedGrant == screenGrant }
        val privDenied = synchronized(lock) { if (privilegedDeniedGeneration == perm.generation) privilegedDeniedReason else null }

        if (!enabled) {
            return CapabilityEntry(
                status = CapabilityStatus.NEEDS_AUTHORIZATION,
                reason = "input_disabled_by_user",
                scope = "mirror_display",
                limits = mapOf(
                    "a11y" to if (a11yReady) "1" else "0",
                    "privileged" to if (privAvailable) "1" else "0",
                    "guide" to "1"
                )
            )
        }
        if (!a11yReady && !privAvailable) {
            return CapabilityEntry(
                status = CapabilityStatus.NEEDS_AUTHORIZATION,
                reason = privDenied ?: "input_permission_required",
                scope = "mirror_display",
                limits = mapOf("a11y" to "0", "privileged" to "0", "guide" to "1")
            )
        }
        if (screenCap.status != CapabilityStatus.AVAILABLE || screenGrant == null || (peer != null && sharedScreen.state?.peer != null && sharedScreen.state?.peer != peer)) {
            return CapabilityEntry(
                status = CapabilityStatus.UNAVAILABLE,
                reason = "mirror_not_active",
                scope = "mirror_display"
            )
        }
        if (stoppedThisGrant) {
            return CapabilityEntry(
                status = CapabilityStatus.UNAVAILABLE,
                reason = "user_stopped",
                scope = "mirror_display"
            )
        }
        val engine = if (privAvailable) RemoteInputEngineKind.PRIVILEGED else RemoteInputEngineKind.ACCESSIBILITY
        val isPriv = engine == RemoteInputEngineKind.PRIVILEGED
        return CapabilityEntry(
            status = CapabilityStatus.AVAILABLE,
            reason = "ready",
            scope = "mirror_display",
            limits = mapOf(
                "engine" to engine.wireId,
                "grant" to screenGrant,
                "proto" to RemoteInputProtocol.PROTOCOL_ID,
                "protos" to "${RemoteInputProtocol.PROTOCOL_ID_V2},${RemoteInputProtocol.PROTOCOL_ID}",
                "hover" to if (isPriv) "1" else "0",
                "touch" to "1",
                "multitouch" to if (isPriv) "1" else "0",
                "scroll" to "1",
                "keys" to if (isPriv) "full" else "nav",
                "text" to "1",
                "wake" to if (isPriv) "1" else "0"
            )
        )
    }

    fun openSession(
        session: String,
        peer: String,
        displayStreamId: Long,
        inputStreamId: Long
    ): OperationResult<Pair<RemoteInputSessionInfo, RemoteInputSink>> {
        val perm = permissionSnapshot()
        if (!synchronized(lock) { enabledByUser }) {
            return OperationResult.Failure(ProtocolError.PERMISSION_REQUIRED, "input_disabled_by_user")
        }
        if (!sharedScreen.granted(session, peer)) {
            return OperationResult.Failure(ProtocolError.PERMISSION_REQUIRED, "mirror_not_active")
        }
        val screenGrant = sharedScreen.capability().limits["grant"]
        if (screenGrant != null && synchronized(lock) { userStoppedGrant == screenGrant }) {
            return OperationResult.Failure(ProtocolError.PERMISSION_REQUIRED, "user_stopped")
        }

        // Prefer Privileged engine if eligible & not previously denied for this generation; fallback to Accessibility
        var bridge: PrivilegedInputBridge? = null
        var chosenEngine: RemoteInputEngine? = null
        var degradedReason: String? = null

        val tryPrivileged = isPrivilegedBackendEligible(perm) && synchronized(lock) { privilegedDeniedGeneration != perm.generation }
        if (tryPrivileged) {
            val candidate = PrivilegedInputBridge(context, perm.active) { reason ->
                handlePrivilegedRuntimeLoss(perm.generation, reason)
            }
            val err = candidate.connectAndProbe()
            if (err == null) {
                bridge = candidate
                chosenEngine = candidate
            } else {
                candidate.close()
                synchronized(lock) {
                    privilegedDeniedGeneration = perm.generation
                    privilegedDeniedReason = err
                }
                degradedReason = err
                compatibilityEvents.record(CompatibilityEventLog.Feature.SCREEN, CompatibilityEventLog.Result.DENIED)
            }
        }

        if (chosenEngine == null) {
            val a11y = RemoteControlAccessibilityService.active()
            if (a11y != null && a11y.isReady) {
                chosenEngine = a11y
            } else {
                onStateChanged()
                return OperationResult.Failure(
                    ProtocolError.PERMISSION_REQUIRED,
                    degradedReason ?: "input_permission_required"
                )
            }
        }

        val geometry = readDefaultDisplayGeometry(context)
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        val initiallyLocked = keyguard?.isDeviceLocked == true ||
            context.getSystemService(PowerManager::class.java)?.isInteractive == false
        val sm = RemoteInputStateMachine()
        val sessionObj = ActiveSession(
            sessionId = session,
            peer = peer,
            displayStreamId = displayStreamId,
            inputStreamId = inputStreamId,
            stateMachine = sm,
            engine = chosenEngine,
            privilegedBridge = bridge,
            geometry = geometry,
            pausedForLock = initiallyLocked
        )

        val previous: ActiveSession?
        synchronized(lock) {
            if (closed) {
                bridge?.close()
                return OperationResult.Failure(ProtocolError.STALE_SESSION)
            }
            previous = active
            active = sessionObj
        }
        previous?.let(::closeSessionObject)
        registerScreenReceiver()
        onStateChanged()

        if (degradedReason != null) {
            main.post {
                onNotifySessionState(session, inputStreamId, "degraded", chosenEngine.kind.wireId, degradedReason)
            }
        }
        if (sessionObj.pausedForLock) {
            main.post {
                if (!sessionObj.closed && sessionObj.pausedForLock)
                    onNotifySessionState(session, inputStreamId, "paused", chosenEngine.kind.wireId, "screen_locked")
            }
        }

        val info = RemoteInputSessionInfo(
            engine = chosenEngine.kind.wireId,
            displayWidth = geometry.width,
            displayHeight = geometry.height,
            rotation = geometry.rotationDegrees,
            maxPointers = chosenEngine.maxPointers,
            keysMode = chosenEngine.keysMode
        )

        val sink = object : RemoteInputSink {
            override fun onCommand(command: RemoteInputProtocol.Command): Boolean =
                handleIncomingCommand(sessionObj, command)

            override fun close() {
                val removed = synchronized(lock) {
                    if (active === sessionObj) {
                        active = null
                        true
                    } else false
                }
                closeSessionObject(sessionObj)
                if (removed) {
                    unregisterScreenReceiver()
                    onStateChanged()
                }
            }
        }
        return OperationResult.Done(info to sink)
    }

    fun promptUser(peer: String): OperationResult<String> {
        val st = status()
        if (st.enabledByUser && (st.accessibilityReady || st.privilegedBackendReady)) {
            return OperationResult.Done("already_ready")
        }
        val now = SystemClock.elapsedRealtime()
        val allowed = synchronized(lock) {
            if (now - lastPromptAtMs < 4000L) false
            else {
                lastPromptAtMs = now
                true
            }
        }
        if (!allowed) return OperationResult.Failure(ProtocolError.BUSY, "prompt_rate_limited", retryable = true)
        main.post { onPromptRequested(peer) }
        return OperationResult.Done("prompted")
    }

    private fun handleIncomingCommand(sessionObj: ActiveSession, command: RemoteInputProtocol.Command): Boolean = synchronized(sessionObj) {
        if (sessionObj.closed) return false
        val now = SystemClock.elapsedRealtime()
        if (command is RemoteInputProtocol.Command.PointerReset) {
            drainAndRelease(sessionObj)
            return true
        }
        if (sessionObj.pausedForLock) {
            // Allow wake key when privileged engine supports waking screen
            val isWake = command is RemoteInputProtocol.Command.NavAction && command.navCode == RemoteInputProtocol.NAV_WAKE_SCREEN
            if (isWake && sessionObj.engine.supportsWake) {
                sessionObj.engine.dispatch(command, sessionObj.geometry)
            }
            return true
        }
        if (!sessionObj.stateMachine.accept(command, now)) {
            // Out-of-order / rate-capped MOVE does not tear down the TLS session; drop gracefully.
            return true
        }
        if (sessionObj.stateMachine.hasActiveInputs) {
            synchronized(lock) { armWatchdogLocked() }
        }
        val dispatched = sessionObj.engine.dispatch(command, sessionObj.geometry)
        if (!dispatched && sessionObj.engine.kind == RemoteInputEngineKind.PRIVILEGED) {
            handlePrivilegedRuntimeLoss(permissionSnapshot().generation, "miui_input_denied")
        }
        return true
    }

    private fun handlePrivilegedRuntimeLoss(generation: Long, reason: String) {
        val cur = synchronized(lock) {
            privilegedDeniedGeneration = generation
            privilegedDeniedReason = reason
            active
        } ?: run {
            onStateChanged()
            return
        }
        if (cur.engine.kind != RemoteInputEngineKind.PRIVILEGED || cur.closed) return
        val oldBridge = cur.privilegedBridge
        cur.privilegedBridge = null
        runCatching { oldBridge?.close() }
        cur.stateMachine.drainAll()

        val fallback = RemoteControlAccessibilityService.active()
        if (fallback != null && fallback.isReady) {
            cur.engine = fallback
            onNotifySessionState(cur.sessionId, cur.inputStreamId, "degraded", fallback.kind.wireId, reason)
            onStateChanged()
        } else {
            revokeActive(reason)
            onStateChanged()
        }
    }

    private fun revokeActive(reason: String) {
        val prev = synchronized(lock) { active.also { active = null } } ?: return
        closeSessionObject(prev)
        unregisterScreenReceiver()
        onNotifySessionState(prev.sessionId, prev.inputStreamId, "revoked", prev.engine.kind.wireId, reason)
    }

    private fun drainAndRelease(sessionObj: ActiveSession) = synchronized(sessionObj) {
        val batch = sessionObj.stateMachine.drainAll()
        if (!batch.isEmpty) {
            for (p in batch.pointers) sessionObj.engine.releasePointer(p.pointerId, p.normX, p.normY, sessionObj.geometry)
            for (k in batch.keys) sessionObj.engine.releaseKey(k.keyCode, k.metaState)
        }
        sessionObj.engine.resetAll()
    }

    private fun closeSessionObject(sessionObj: ActiveSession) {
        synchronized(sessionObj) {
            if (sessionObj.closed) return
            sessionObj.closed = true
            drainAndRelease(sessionObj)
        }
        val bridge = sessionObj.privilegedBridge
        sessionObj.privilegedBridge = null
        runCatching { bridge?.close() }
    }

    private fun armWatchdogLocked() {
        if (!watchdogArmed && !closed) {
            watchdogArmed = true
            main.postDelayed(watchdogTick, 250L)
        }
    }

    private fun registerScreenReceiver() {
        main.post {
            if (closed || screenReceiverRegistered || synchronized(lock) { active == null }) return@post
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= 33) {
                    context.registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    @Suppress("DEPRECATION")
                    context.registerReceiver(screenReceiver, filter)
                }
                screenReceiverRegistered = true
            }
        }
    }

    private fun unregisterScreenReceiver() {
        main.post {
            if (!screenReceiverRegistered || synchronized(lock) { active != null }) return@post
            screenReceiverRegistered = false
            runCatching { context.unregisterReceiver(screenReceiver) }
        }
    }

    private fun isPrivilegedBackendEligible(perm: PermissionSnapshot): Boolean =
        perm.active != Backend.STANDARD && perm.backends[perm.active]?.status == BackendStatus.READY

    override fun close() {
        if (closed) return
        closed = true
        RemoteControlAccessibilityService.removeAvailabilityListener(accessibilityListener)
        main.removeCallbacks(watchdogTick)
        val prev = synchronized(lock) { active.also { active = null } }
        prev?.let(::closeSessionObject)
        unregisterScreenReceiver()
    }
}
