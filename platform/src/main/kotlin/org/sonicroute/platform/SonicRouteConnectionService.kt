package org.sonicroute.platform

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.RemoteViews
import org.sonicroute.core.LanServicePhase
import org.sonicroute.core.ConnectionAction
import org.sonicroute.core.ConnectionActionTickets
import org.sonicroute.core.ConnectionShortcut
import org.sonicroute.core.PcListenPhase

/** One user-visible service shared by PC access, local audio output and optional floating controls. */
class SonicRouteConnectionService : Service() {
    private var projectionOwner: Any? = null
    private var foregroundType = 0
    private val shortcutTickets = ConnectionActionTickets()
    private val rejectTickets = mutableMapOf<String, String>()
    private var lastAlertSignature: String? = null
    private val main = Handler(Looper.getMainLooper())
    private val postCopyGain = Runnable { if (activeInstance === this) updateIfRunning(this) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        activeInstance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val runtime = SonicRouteRuntime.getInstance(this)
        if (intent == null) runtime.restoreStandaloneWindow()
        when (intent?.action) {
            ACTION_REJECT_SHARING -> {
                val token = intent.data?.schemeSpecificPart
                val localId = if (token != null) synchronized(rejectTickets) { rejectTickets.remove(token) } else null
                if (localId != null) runtime.dismissSharingRequestById(localId)
                return if (runtime.standaloneWindow && runtime.isForegroundServiceRunning()) START_STICKY else START_NOT_STICKY
            }
            ACTION_SHORTCUT -> {
                val action = takeShortcut(this, intent, service = true)
                when (action?.action) {
                    ConnectionAction.STOP_LAN -> runtime.stopLanByUser()
                    ConnectionAction.STOP_LOCAL_ROUTE -> runtime.stopLocalRouteFromNotification(action.request)
                    ConnectionAction.LOCAL_COPY_GAIN, ConnectionAction.LOCAL_COPY_DECREASE,
                    ConnectionAction.LOCAL_COPY_INCREASE -> runtime.setCopyGainFromNotification(action)
                    ConnectionAction.STOP_LISTEN -> runtime.stopPcAudio(action.targets.single().session, action.request!!)
                    ConnectionAction.STOP_SCREEN -> runtime.stopSharingScreen()
                    ConnectionAction.STOP_PHONE_AUDIO -> runtime.stopSharingPlayback()
                    ConnectionAction.REVOKE_PROJECTION -> runtime.stopAllSharing()
                    ConnectionAction.REJECT_SHARING -> runtime.dismissSharingRequestById(action.request)
                    ConnectionAction.STOP_REMOTE_INPUT -> runtime.stopRemoteInputByUser()
                    else -> if (!runtime.isForegroundServiceRunning() && !runtime.isForegroundServiceStarting()) stopSelf(startId)
                }
                return if (runtime.standaloneWindow && runtime.isForegroundServiceRunning()) START_STICKY else START_NOT_STICKY
            }
            else -> {
                val snap = runtime.currentSnapshot()
                if (!runtime.needsForegroundService) {
                    if (intent?.action == ACTION_START_OR_UPDATE) {
                        val type = when {
                            intent.getBooleanExtra(EXTRA_STANDALONE_WINDOW, false) -> standaloneType()
                            intent.getBooleanExtra(EXTRA_LOCAL_PLAYBACK, false) -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                            else -> ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                        }
                        val stopped = Notification.Builder(this, CHANNEL_ID).setSmallIcon(R.drawable.brand_mark)
                            .setContentTitle(AppAppearance.forStrings(this).getText(R.string.connection_stopped)).setOnlyAlertOnce(true).build()
                        // Android still requires promotion when the user cancels before this callback is delivered.
                        runCatching { startForeground(NOTIFICATION_ID, stopped, type) }
                        runtime.onCanceledForegroundStartDelivered()
                    }
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                if (applyForegroundTypeUpdate(snap)) {
                    runtime.onForegroundServiceActive(true)
                    (application as? FloatingWindowHost)?.onWindowServiceReady(this)
                } else stopSelf(startId)
                return if (runtime.standaloneWindow) START_STICKY else START_NOT_STICKY
            }
        }
    }

    override fun onDestroy() {
        main.removeCallbacks(postCopyGain)
        cancelSharingRequestNotification(this)
        cancelRemoteInputPromptNotification(this)
        (application as? FloatingWindowHost)?.onWindowServiceDestroyed(this)
        if (activeInstance === this) {
            activeInstance = null
            val runtime = SonicRouteRuntime.getInstance(this)
            projectionOwner?.let(runtime::onProjectionServiceStopped)
            projectionOwner = null
            runtime.onForegroundServiceActive(false)
        }
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        (application as? FloatingWindowHost)?.onWindowTaskRemoved()
        super.onTaskRemoved(rootIntent)
    }

    internal fun applyForegroundTypeUpdate(snap: SonicRouteRuntimeSnapshot): Boolean {
        val lc = snap.lifecycle
        val runtime = SonicRouteRuntime.getInstance(this)
        if (!runtime.needsForegroundService) return false
        val notification = buildStatusNotification(this, snap)
        val desired = computeFgsType(snap)
        fun promote(type: Int): Boolean {
            return try {
                startForeground(NOTIFICATION_ID, notification, type)
                foregroundType = type
                true
            } catch (_: RuntimeException) { false }
        }
        if (promote(desired)) {
            syncSharingRequestNotification(this, snap)
            return true
        }
        // Keep an existing, independently requested activity if Android rejects the additional type.
        val media = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        if (lc.lanEnabled && lc.localRouteActive && foregroundType == media && promote(media)) {
            runtime.stopLanAfterForegroundDenial("fgs_type_denied")
            return true
        }
        val standalone = standaloneType()
        if (lc.lanEnabled && runtime.standaloneWindow && !lc.localRouteActive && foregroundType == standalone && promote(standalone)) {
            runtime.stopLanAfterForegroundDenial("fgs_type_denied")
            return true
        }
        if (lc.localRouteActive && !lc.lanEnabled && runtime.standaloneWindow && foregroundType == standalone && promote(standalone)) {
            runtime.onLocalForegroundDenied()
            return true
        }
        if (lc.lanEnabled && desired and media != 0 && promote(desired and media.inv())) {
            if (lc.localRouteActive) runtime.onLocalForegroundDenied()
            return true
        }
        runtime.onForegroundServiceFailed("fgs_type_denied")
        stopSelf()
        return false
    }

    private fun computeFgsType(snap: SonicRouteRuntimeSnapshot): Int {
        if (!snap.lifecycle.shouldRunForegroundService) return standaloneType()
        var type = if (snap.lifecycle.lanEnabled) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
        if (projectionOwner != null) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (snap.lifecycle.shouldIncludeMediaPlaybackFgsType) {
            type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        }
        return type
    }

    private fun ensureChannel() {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val words = AppAppearance.forStrings(this)
        val existing = mgr.getNotificationChannel(CHANNEL_ID)
        val name = words.getString(R.string.connection_channel)
        val summary = words.getString(R.string.connection_channel_summary)
        if (existing?.name != name || existing.description != summary) {
            val channel = existing ?: NotificationChannel(CHANNEL_ID, name, NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
            channel.name = name
            channel.description = summary
            mgr.createNotificationChannel(channel)
        }
        val existingReq = mgr.getNotificationChannel(SHARING_REQUEST_CHANNEL_ID)
        val reqName = words.getString(R.string.sharing_request_channel)
        val reqSummary = words.getString(R.string.sharing_request_channel_summary)
        if (existingReq?.name != reqName || existingReq.description != reqSummary) {
            val reqChannel = existingReq ?: NotificationChannel(
                SHARING_REQUEST_CHANNEL_ID,
                reqName,
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                setShowBadge(false)
                enableVibration(true)
            }
            reqChannel.name = reqName
            reqChannel.description = reqSummary
            mgr.createNotificationChannel(reqChannel)
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        SonicRouteRuntime.getInstance(this).refreshAppearance()
    }

    companion object {
        const val CHANNEL_ID = "sonicroute_lan_connection"
        const val SHARING_REQUEST_CHANNEL_ID = "sonicroute_sharing_requests"
        const val NOTIFICATION_ID = 2001
        const val SHARING_REQUEST_NOTIFICATION_ID = 2002
        const val INPUT_PROMPT_NOTIFICATION_ID = 2003
        const val ACTION_START_OR_UPDATE = "org.sonicroute.platform.action.START_OR_UPDATE"
        private const val EXTRA_LOCAL_PLAYBACK = "local_playback"
        private const val EXTRA_STANDALONE_WINDOW = "standalone_window"
        private const val ACTION_WINDOW_CHANGED = "org.sonicroute.platform.action.WINDOW_CHANGED"
        private const val ACTION_SHORTCUT = "org.sonicroute.platform.action.CONNECTION_SHORTCUT"
        private const val ACTION_REJECT_SHARING = "org.sonicroute.platform.action.REJECT_SHARING"
        private const val TICKET_SCHEME = "sonicroute-notification"
        @Volatile private var activeInstance: SonicRouteConnectionService? = null

        /** Read on the service looper. Desired lifecycle flags may differ after a promotion fallback. */
        internal fun hasMediaPlaybackType(): Boolean {
            val service = activeInstance ?: return false
            return service.foregroundType and ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK != 0
        }

        private fun standaloneType() = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0

        internal fun updateWindowLifetime(context: Context) {
            val service = activeInstance ?: return
            // A subsequent start delivers the new sticky/non-sticky result, even for an already running service.
            runCatching { context.startService(Intent(context, SonicRouteConnectionService::class.java).setAction(ACTION_WINDOW_CHANGED)) }
                .onFailure { updateForegroundTypeIfRunning(service) }
        }

        fun isShortcut(intent: Intent?) = intent?.action == ACTION_SHORTCUT && intent.data?.scheme == TICKET_SCHEME

        fun isCurrentShortcut(context: Context, action: ConnectionShortcut): Boolean {
            val runtime = SonicRouteRuntime.getInstance(context)
            val snapshot = runtime.currentSnapshot()
            return activeInstance != null && runtime.isForegroundServiceRunning() &&
                (action == runtime.notificationContentShortcut(snapshot) || action in runtime.notificationShortcuts(snapshot))
        }

        fun takeShortcut(context: Context, intent: Intent?, service: Boolean = false): ConnectionShortcut? {
            if (!isShortcut(intent)) return null
            val token = intent?.data?.schemeSpecificPart ?: return null
            val owner = activeInstance ?: return null
            val runtime = SonicRouteRuntime.getInstance(context)
            if (!runtime.isForegroundServiceRunning()) return null
            val snapshot = runtime.currentSnapshot()
            val actions = runtime.notificationShortcuts(snapshot) + runtime.notificationContentShortcut(snapshot)
            val keyguard = context.getSystemService(android.app.KeyguardManager::class.java)
            val unlocked = (context as? android.app.Activity)?.hasWindowFocus() == true && !keyguard.isKeyguardLocked && !keyguard.isDeviceLocked
            val action = owner.shortcutTickets.take(token, actions, service, unlocked) ?: return null
            if (!action.isCopyVolumeStep && action.localGain == null) updateIfRunning(context)
            return action
        }

        fun promoteProjection(owner: Any): Boolean {
            check(android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
            val service = activeInstance ?: return false
            if (service.projectionOwner != null) return false
            val snap = SonicRouteRuntime.getInstance(service).currentSnapshot()
            if (!snap.lifecycle.shouldRunForegroundService || snap.lan.connectedPeers.isEmpty()) return false
            service.projectionOwner = owner
            return try {
                val type = service.computeFgsType(snap)
                service.startForeground(NOTIFICATION_ID, buildStatusNotification(service, snap), type)
                service.foregroundType = type
                true
            } catch (_: RuntimeException) { service.projectionOwner = null; false }
        }

        fun endProjection(owner: Any) {
            check(android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
            val service = activeInstance ?: return
            if (service.projectionOwner !== owner) return
            service.projectionOwner = null
            service.applyForegroundTypeUpdate(SonicRouteRuntime.getInstance(service).currentSnapshot())
        }

        fun startOrUpdate(context: Context, localPlayback: Boolean, standalone: Boolean = false): Boolean {
            val intent = Intent(context.applicationContext, SonicRouteConnectionService::class.java)
                .setAction(ACTION_START_OR_UPDATE)
                .putExtra(EXTRA_LOCAL_PLAYBACK, localPlayback)
                .putExtra(EXTRA_STANDALONE_WINDOW, standalone)
            return runCatching {
                context.applicationContext.startForegroundService(intent)
                true
            }.getOrDefault(false)
        }

        fun updateForegroundTypeIfRunning(context: Context) {
            val runtime = SonicRouteRuntime.getInstance(context)
            if (!runtime.isForegroundServiceRunning()) return
            val svc = activeInstance
            if (svc != null) {
                svc.applyForegroundTypeUpdate(runtime.currentSnapshot())
            } else {
                updateIfRunning(context)
            }
        }

        fun updateIfRunning(context: Context) {
            val runtime = SonicRouteRuntime.getInstance(context)
            if (!runtime.isForegroundServiceRunning()) return
            activeInstance?.let { it.main.removeCallbacks(it.postCopyGain) }
            val mgr = context.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            runCatching {
                val snap = runtime.currentSnapshot()
                mgr.notify(NOTIFICATION_ID, buildStatusNotification(context.applicationContext, snap))
                syncSharingRequestNotification(context.applicationContext, snap)
            }
        }

        fun showRemoteInputPromptNotification(context: Context, peerName: String) {
            val mgr = context.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val words = AppAppearance.forStrings(context)
            val openIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)?.apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("sonicroute_open_tab", "pc")
                putExtra("sonicroute_focus_remote_input", true)
            } ?: return
            val openPi = PendingIntent.getActivity(
                context,
                215,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val builder = Notification.Builder(context, SHARING_REQUEST_CHANNEL_ID)
                .setSmallIcon(R.drawable.brand_mark)
                .setContentTitle(words.getString(R.string.notification_input_prompt_title, peerName))
                .setContentText(words.getString(R.string.notification_input_prompt_body))
                .setStyle(Notification.BigTextStyle().bigText(words.getString(R.string.notification_input_prompt_body)))
                .setCategory(Notification.CATEGORY_STATUS)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setAutoCancel(true)
                .setTimeoutAfter(30_000L)
                .setContentIntent(openPi)
                .addAction(Notification.Action.Builder(null, words.getString(R.string.notification_open_remote_input), openPi).build())
            runCatching { mgr.notify(INPUT_PROMPT_NOTIFICATION_ID, builder.build()) }
        }

        fun cancelRemoteInputPromptNotification(context: Context) {
            val mgr = context.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            runCatching { mgr.cancel(INPUT_PROMPT_NOTIFICATION_ID) }
        }

        private fun cancelSharingRequestNotification(context: Context) {
            val svc = activeInstance
            if (svc != null) {
                svc.lastAlertSignature = null
                synchronized(svc.rejectTickets) { svc.rejectTickets.clear() }
            }
            val mgr = context.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            runCatching { mgr.cancel(SHARING_REQUEST_NOTIFICATION_ID) }
        }

        private fun syncSharingRequestNotification(context: Context, snap: SonicRouteRuntimeSnapshot) {
            val svc = activeInstance ?: return
            val mgr = context.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val pending = snap.sharingRequests.firstOrNull { it.localId != snap.reviewingSharingRequest }
            if (pending == null || !snap.sharingAlertEnabled || !snap.lifecycle.lanEnabled) {
                if (svc.lastAlertSignature != null) cancelSharingRequestNotification(context)
                return
            }
            val runtime = SonicRouteRuntime.getInstance(context)
            val targetLabel = runtime.sharingTargetLabel(pending)
            val sig = "${pending.localId}|${pending.kind}|${targetLabel.orEmpty()}"
            if (svc.lastAlertSignature == sig) return
            svc.lastAlertSignature = sig
            val words = AppAppearance.forStrings(context)
            val title = when {
                pending.kind == "screen" -> words.getString(R.string.notification_request_screen_title, pending.name)
                targetLabel != null -> words.getString(R.string.notification_request_app_audio_title, pending.name, targetLabel)
                else -> words.getString(R.string.notification_request_audio_title, pending.name)
            }
            val body = words.getString(R.string.notification_request_tap_hint)
            val allowIntent = (context.applicationContext as? FloatingWindowHost)?.createSharingConsentIntent(context, pending.localId)
                ?: context.packageManager.getLaunchIntentForPackage(context.packageName)?.apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
            val allowPi = allowIntent?.let {
                PendingIntent.getActivity(
                    context,
                    112,
                    it,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            }
            val rejectToken = java.util.UUID.randomUUID().toString()
            synchronized(svc.rejectTickets) {
                svc.rejectTickets.clear()
                svc.rejectTickets[rejectToken] = pending.localId
            }
            val rejectIntent = Intent(context, SonicRouteConnectionService::class.java)
                .setAction(ACTION_REJECT_SHARING)
                .setData(Uri.fromParts(TICKET_SCHEME, rejectToken, null))
            val rejectPi = PendingIntent.getService(
                context,
                113,
                rejectIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val builder = Notification.Builder(context, SHARING_REQUEST_CHANNEL_ID)
                .setSmallIcon(R.drawable.brand_mark)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(Notification.BigTextStyle().bigText(body))
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setAutoCancel(false)
                .setCategory(Notification.CATEGORY_REMINDER)
                .setTimeoutAfter(60_000L)
            if (allowPi != null) {
                builder.setContentIntent(allowPi)
                val allowAction = Notification.Action.Builder(null, words.getString(R.string.notification_allow_sharing), allowPi)
                if (Build.VERSION.SDK_INT >= 31) allowAction.setAuthenticationRequired(true)
                builder.addAction(allowAction.build())
            }
            builder.addAction(Notification.Action.Builder(null, words.getString(R.string.notification_reject_sharing), rejectPi).build())
            runCatching { mgr.notify(SHARING_REQUEST_NOTIFICATION_ID, builder.build()) }
        }

        internal fun refreshCopyGainIfRunning() {
            val service = activeInstance ?: return
            // Bursts of taps and hardware acknowledgments share one SystemUI update, including the final value.
            if (!service.main.hasCallbacks(service.postCopyGain)) service.main.postDelayed(service.postCopyGain, 250)
        }

        fun refreshLanguageIfRunning(context: Context) {
            val service = activeInstance ?: return
            service.ensureChannel()
            updateIfRunning(context)
        }

        fun stop(context: Context) {
            val intent = Intent(context.applicationContext, SonicRouteConnectionService::class.java)
            runCatching { context.applicationContext.stopService(intent) }
        }

        internal fun buildStatusNotification(context: Context, snap: SonicRouteRuntimeSnapshot): Notification {
            val lan = snap.lan
            val lc = snap.lifecycle
            val words = AppAppearance.forStrings(context)
            val runtime = SonicRouteRuntime.getInstance(context)
            if (!lc.shouldRunForegroundService && runtime.standaloneWindow) {
                (context.applicationContext as? FloatingWindowHost)?.let { host ->
                    activeInstance?.let { return host.standaloneWindowNotification(it) }
                }
            }
            val title = words.getString(if (lc.lanEnabled) R.string.connection_title else R.string.notification_local_title)
            val requests = buildList {
                for (request in snap.sharingRequests) {
                    val targetLabel = runtime.sharingTargetLabel(request)
                    val label = when {
                        request.kind == "screen" -> words.getString(R.string.connection_request_screen, request.name)
                        targetLabel != null -> words.getString(R.string.connection_request_app_audio, request.name, targetLabel)
                        else -> words.getString(R.string.connection_request_audio, request.name)
                    }
                    add(if (request.localId == snap.reviewingSharingRequest) label + "\n" + words.getString(R.string.notification_android_confirmation)
                        else label)
                }
                lan.pendingPairing?.let { add(words.getString(R.string.notification_pair_review, it.displayName)) }
                lan.approvedNearbyPairing?.let { add(words.getString(R.string.notification_pair_waiting, it.displayName)) }
                lan.aliasBinding?.let { add(words.getString(R.string.notification_verify_connection)) }
            }
            val connectionText = if (requests.isNotEmpty()) requests.joinToString("\n") else when (lc.phase) {
                LanServicePhase.CONNECTED -> words.getString(R.string.connection_connected, lan.connectedPeers.joinToString(", ") { it.displayName })
                LanServicePhase.WAITING_FOR_LAN -> words.getString(R.string.connection_waiting, lan.trustedPeers.size)
                LanServicePhase.LISTENING_PAIRING -> words.getString(R.string.connection_pairing, "${lan.localIp ?: "LAN"}:${lan.port}")
                LanServicePhase.LISTENING_IDLE -> words.getString(R.string.connection_listening, "${lan.localIp ?: "LAN"}:${lan.port}")
                LanServicePhase.OFF -> words.getString(R.string.connection_stopped)
            }

            fun name(pin: String) = lan.connectedPeers.firstOrNull { it.fingerprintSha256 == pin }?.displayName ?: pin.take(12)
            val activity = buildList {
                if (lc.localRouteActive) {
                    val route = snap.nativeAppRoute
                    val app = runtime.localRouteAppLabel?.takeIf { it.isNotBlank() } ?: route.packageName
                    val targetIds = route.targetIds.ifEmpty { listOfNotNull(route.targetId.takeIf { it > 0 }) }
                    val output = targetIds.mapNotNull { id ->
                        snap.audio.outputs.firstOrNull { it.androidDeviceId == id }?.name
                    }.distinct().joinToString(" · ")
                    val description = when {
                        route.phase == "applying" || route.phase == "copying" -> R.string.notification_local_preparing
                        route.phase == "waiting_playback" -> R.string.notification_local_waiting
                        route.phase == "restoring" -> R.string.notification_local_restoring
                        route.isLocalCopy -> R.string.notification_local_copy
                        else -> R.string.notification_local_playing
                    }
                    val detail = words.getString(description, app, output.ifBlank { words.getString(R.string.notification_local_selected_output) })
                    add(detail)
                }
                lan.pcListening.selection?.takeIf { it.request != null }?.let {
                    add(words.getString(if (it.phase == PcListenPhase.PLAYING) R.string.notification_pc_playing
                        else R.string.notification_pc_waiting, name(it.source.peer)))
                }
                if (snap.remoteInput.active) {
                    val peerLabel = name(snap.remoteInput.activePeer!!)
                    add(words.getString(
                        if (snap.remoteInput.pausedForLock) R.string.notification_remote_input_paused
                        else R.string.notification_remote_input_active,
                        peerLabel
                    ))
                }
                snap.screenSharing?.let { add(words.getString(if (it.connected) R.string.notification_screen_sending
                    else R.string.notification_screen_waiting, name(it.peer))) }
                snap.playbackSharing?.let { add(words.getString(if (it.recording) R.string.notification_audio_sending
                    else R.string.notification_audio_waiting, name(it.peer))) }
                if (snap.reusableProjectionPeer != null && snap.screenSharing == null && snap.playbackSharing == null) {
                    add(words.getString(R.string.notification_projection_standby))
                }
            }
            val text = (if (requests.isNotEmpty()) listOf(connectionText) + activity else activity)
                .takeIf { it.isNotEmpty() }?.joinToString(" · ") ?: connectionText
            val actions = runtime.notificationShortcuts(snap)
            val copyGain = snap.nativeAppRoute.copyGainPercent?.takeIf { actions.any { it.isCopyVolumeStep } }
            val open = runtime.notificationContentShortcut(snap)
            val tickets = activeInstance?.shortcutTickets?.publish(actions + open).orEmpty()
            fun pending(action: ConnectionShortcut): PendingIntent? {
                val id = tickets[action] ?: return null
                val intent = if (action.runsInService) Intent(context, SonicRouteConnectionService::class.java)
                    else context.packageManager.getLaunchIntentForPackage(context.packageName)?.apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    } ?: return null
                intent.action = ACTION_SHORTCUT
                intent.data = Uri.fromParts(TICKET_SCHEME, id, null)
                return if (action.runsInService) PendingIntent.getService(context, 110, intent, PendingIntent.FLAG_IMMUTABLE)
                    else PendingIntent.getActivity(context, 111, intent, PendingIntent.FLAG_IMMUTABLE)
            }
            return Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.brand_mark)
                .setContentTitle(title)
                .setContentText(if (copyGain == null) text else words.getString(R.string.notification_local_gain_value, text, copyGain))
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .apply {
                    if (copyGain == null) setStyle(Notification.BigTextStyle().bigText(text)) else {
                        val volume = RemoteViews(context.packageName, R.layout.notification_copy_volume)
                        volume.setTextViewText(R.id.notification_copy_status, text)
                        volume.setTextViewText(R.id.notification_copy_level, words.getString(R.string.notification_copy_level, copyGain))
                        for (step in actions.filter { it.isCopyVolumeStep }) {
                            val increase = step.action == ConnectionAction.LOCAL_COPY_INCREASE
                            val button = if (increase) R.id.notification_copy_increase else R.id.notification_copy_decrease
                            volume.setContentDescription(button, words.getString(if (increase) R.string.notification_copy_increase else R.string.notification_copy_decrease))
                            volume.setOnClickPendingIntent(button, pending(step))
                        }
                        setStyle(Notification.DecoratedCustomViewStyle())
                        setCustomBigContentView(volume)
                    }
                    if (lc.localRouteActive && Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                    pending(open)?.let(::setContentIntent)
                    for (action in actions) {
                        val labelId = when (action.action) {
                            ConnectionAction.LOCAL_COPY_DECREASE, ConnectionAction.LOCAL_COPY_INCREASE -> continue
                            ConnectionAction.LISTEN -> R.string.notification_pc_start
                            ConnectionAction.STOP_LISTEN -> R.string.notification_pc_stop
                            ConnectionAction.SCREEN -> R.string.notification_screen_start
                            ConnectionAction.STOP_SCREEN -> R.string.notification_screen_stop
                            ConnectionAction.PHONE_AUDIO -> R.string.notification_audio_start
                            ConnectionAction.STOP_PHONE_AUDIO -> R.string.notification_audio_stop
                            ConnectionAction.OPEN_PC -> if (snap.sharingRequest != null || lan.pendingPairing != null ||
                                lan.aliasBinding != null || lan.approvedNearbyPairing != null) R.string.notification_continue else R.string.notification_open_pc
                            ConnectionAction.STOP_LAN -> R.string.connection_stop
                            ConnectionAction.STOP_LOCAL_ROUTE -> when {
                                snap.nativeAppRoute.isLocalCopy -> R.string.notification_local_copy_stop
                                snap.nativeAppRoute.phase == "verified" -> R.string.notification_local_restore_output
                                else -> R.string.notification_local_cancel_output
                            }
                            ConnectionAction.LOCAL_COPY_GAIN -> if (action.localGain?.toPercent == 0)
                                R.string.notification_local_copy_mute else R.string.notification_local_copy_unmute
                            ConnectionAction.OPEN_AUDIO -> R.string.notification_local_title
                            ConnectionAction.REVOKE_PROJECTION -> R.string.notification_revoke_projection
                            ConnectionAction.REJECT_SHARING -> R.string.notification_reject_sharing
                            ConnectionAction.STOP_REMOTE_INPUT -> R.string.notification_stop_remote_input
                        }
                        val label = if (labelId == R.string.notification_local_copy_unmute)
                            words.getString(labelId, action.localGain!!.toPercent) else words.getString(labelId)
                        val pi = pending(action) ?: continue
                        val item = Notification.Action.Builder(null, label, pi)
                        if (Build.VERSION.SDK_INT >= 31 && !action.runsInService) item.setAuthenticationRequired(true)
                        addAction(item.build())
                    }
                }
                .build()
        }
    }
}
