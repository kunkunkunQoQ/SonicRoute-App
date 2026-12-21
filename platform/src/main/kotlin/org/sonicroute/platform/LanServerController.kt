package org.sonicroute.platform

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import org.sonicroute.core.AppCatalogSnapshot
import org.sonicroute.core.LanListenerAddress
import org.sonicroute.core.LanHandover
import org.sonicroute.core.AudioOutputSink
import org.sonicroute.core.AudioSinkNormalizer
import org.sonicroute.core.CaptureTargetSelection
import org.sonicroute.core.DisplayOpenOptions
import org.sonicroute.core.RemoteInputSessionInfo
import org.sonicroute.core.RemoteInputSink
import org.sonicroute.core.OperationResult
import org.sonicroute.core.PairingWindowController
import org.sonicroute.core.PendingPairingRequest
import org.sonicroute.core.PermissionSnapshot
import org.sonicroute.core.MediaPlayerSnapshot
import org.sonicroute.core.SrapPcmInput
import org.sonicroute.core.PcListeningState
import org.sonicroute.core.ProtocolError
import org.sonicroute.core.RoutedDeviceReadback
import org.sonicroute.core.SrapCodec
import org.sonicroute.core.SrapAliasPrompt
import org.sonicroute.core.SrapCrypto
import org.sonicroute.core.SrapOperationBridge
import org.sonicroute.core.ScreenFrames
import org.sonicroute.core.JsonObject
import org.sonicroute.core.SrapPairingInvite
import org.sonicroute.core.SrapServerIdentity
import org.sonicroute.core.SrapTlsServer
import org.sonicroute.core.SystemVolumeSnapshot
import org.sonicroute.core.TrustedPeer
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.Executors

data class LanServerState(
    val enabled: Boolean = false,
    val listening: Boolean = false,
    val waitingForLan: Boolean = false,
    val port: Int = 0,
    val localIp: String? = null,
    val hotspot: Boolean = false,
    val androidFingerprintSha256: String = "",
    val nsdServiceName: String? = null,
    val nsdRegistered: Boolean = false,
    val activeInvite: SrapPairingInvite? = null,
    val pendingPairing: PendingPairingRequest? = null,
    val aliasBinding: SrapAliasPrompt? = null,
    val trustedPeers: List<TrustedPeer> = emptyList(),
    val connectedPeers: List<TrustedPeer> = emptyList(),
    val lastError: String? = null,
    val approvedNearbyPairing: PendingPairingRequest? = null,
    val pcListening: PcListeningState = PcListeningState()
)

/**
 * Owns Android SRAP v1.0 TLS listener, ephemeral NSD (_sonicroute._tcp), Wi-Fi/Ethernet-scoped
 * NetworkCallback recovery, 120 s pairing window, Android Keystore identity, and trusted peer store.
 *
 * Key power & network guarantees:
 * - Default OFF until explicitly enabled by user.
 * - Uses a dedicated WIFI|ETHERNET NetworkRequest so leaving Wi-Fi onto cellular cleanly tears down
 *   LAN sockets & NSD (WAITING_FOR_LAN, never listening on cellular) and returning to Wi-Fi automatically
 *   re-binds TLS + re-advertises NSD for trusted mTLS reconnection without re-pairing.
 * - Zero wake locks, zero periodic polling, all socket writes run off the main looper.
 */
class LanServerController(
    context: Context,
    private val appVersion: String,
    private val permissionSnapshotProvider: () -> PermissionSnapshot,
    private val audioController: LocalAudioController,
    private val onStateChanged: (LanServerState) -> Unit,
    private val onLanAvailabilityChanged: (Boolean) -> Unit = {},
    private val onActiveSessionCountChanged: (Int) -> Unit = {},
    private val onRemoteAudioActiveChanged: (Boolean) -> Boolean = { true },
    private val readSharedMedia: () -> OperationResult<List<MediaPlayerSnapshot>> =
        { OperationResult.Failure(ProtocolError.NOT_IMPLEMENTED) },
    private val readSharedMediaPackageState: (String) -> OperationResult<Boolean> =
        { OperationResult.Failure(ProtocolError.NOT_IMPLEMENTED) },
    private val onSessionEnded: (String) -> Unit = {},
    private val sharedCapture: SharedPlaybackCapture? = null,
    private val sharedScreen: SharedScreenProjection? = null,
    private val mirrorClipboard: (String?) -> OperationResult<JsonObject> = { OperationResult.Failure(ProtocolError.UNSUPPORTED) },
    private val requestLocalSharing: (String, String, String, String, CaptureTargetSelection?) -> OperationResult<AutoCloseable> = { _, _, _, _, _ ->
        OperationResult.Failure(ProtocolError.NOT_IMPLEMENTED) },
    private val cancelLocalSharing: (String, String) -> Unit = { _, _ -> },
    private val cancelLocalSharingByKind: (String, String, String) -> OperationResult<Boolean> = { _, _, _ ->
        OperationResult.Failure(ProtocolError.NOT_IMPLEMENTED) },
    private val onSessionLimitsChanged: () -> Unit = {},
    private val controlSharedMedia: (String, String, Long?, (OperationResult<MediaPlayerSnapshot>) -> Unit) -> AutoCloseable =
        { _, _, _, done -> done(OperationResult.Failure(ProtocolError.NOT_IMPLEMENTED)); AutoCloseable {} },
    private val openRemoteInputSession: (String, String, Long, Long) -> OperationResult<Pair<RemoteInputSessionInfo, RemoteInputSink>> =
        { _, _, _, _ -> OperationResult.Failure(ProtocolError.UNSUPPORTED) },
    private val promptRemoteInputUser: (String, String) -> OperationResult<String> =
        { _, _ -> OperationResult.Failure(ProtocolError.UNSUPPORTED) }
) : AutoCloseable {

    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val connectivityManager = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SonicRoute-lan-ctrl").apply { isDaemon = true }
    }

    private val peerStore = FileTrustedPeerStore(appContext)
    private val listenerPreferences by lazy { appContext.getSharedPreferences("srap_listener", Context.MODE_PRIVATE) }
    private var pairingWindow = PairingWindowController()

    @Volatile private var identity: SrapServerIdentity? = null
    @Volatile private var tlsServer: SrapTlsServer? = null
    private var nsdListener: NsdManager.RegistrationListener? = null
    private var nsdInstanceToken: String? = null
    private var nsdRegistered = false
    private var nsdServiceName: String? = null
    private var lanCallback: ConnectivityManager.NetworkCallback? = null
    private var defaultCallback: ConnectivityManager.NetworkCallback? = null
    private var bindingNetwork: Network? = null
    private var bindingIp: String? = null
    @Volatile private var bindingGeneration = 0L
    private var bindRetry: Runnable? = null
    private var nsdRetry: Runnable? = null
    private var pairingRequestExpiresAt = 0L
    private var advertisedEndpoint: Triple<Network?, Int, Boolean>? = null
    private var lastManualDiscovery = -4_000L
    // null is the downstream hotspot, which Android does not expose as a Network.
    private val activeLanNetworks = LinkedHashMap<Network?, LanListenerAddress?>()
    private var hotspotMonitor: HotspotMonitor? = null
    private var responder: HotspotResponder? = null

    fun refreshHotspot() = hotspotMonitor?.refresh()
    private fun allowed(network: Network?) = if (network != null) networkAllowed[network] == true
        else activeLanNetworks[null]?.hotspotPrefix?.let { it > 0 } == true
    /** Absent until Android reports the caller's blocked status for this network. */
    private val networkAllowed = mutableMapOf<Network, Boolean>()
    private var listeningAddress: LanListenerAddress? = null
    private var handoverPending = false
    private val finishHandover = Runnable {
        reconcileLan(allowHandover = false)
    }

    private var state = LanServerState(trustedPeers = peerStore.listPeers())
    @Volatile private var closed = false
    private var enabled = false

    private var streamOwnerSessionId: String? = null
    private var streamOwnerStreamId: Long = 0L
    private var pendingRouteId: String? = null
    private val mediaChangeQueued = java.util.concurrent.atomic.AtomicBoolean(false)

    private val pairingExpiryRunnable = Runnable {
        if (!closed) {
            pairingWindow.closeWindow()
            updateNsdAdvertisement()
            publish()
        }
    }


    private val operationBridge = object : SrapOperationBridge {
        override fun requestSharing(session: String, peer: String, revision: Long, kind: String, requestId: String): OperationResult<Unit> =
            requestSharing(session, peer, revision, kind, requestId, null)
        override fun requestSharing(
            session: String,
            peer: String,
            revision: Long,
            kind: String,
            requestId: String,
            targets: CaptureTargetSelection?
        ): OperationResult<Unit> =
            when (val admission = openAudioResource(session, revision) { requestLocalSharing(session, peer, kind, requestId, targets) }) {
                is OperationResult.Done -> OperationResult.Done(Unit)
                is OperationResult.Pending -> admission
                is OperationResult.Failure -> admission
            }
        override fun cancelSharingRequest(session: String, requestId: String) {
            main.post { cancelLocalSharing(session, requestId) }
        }
        override fun cancelSharing(session: String, peer: String, kind: String): OperationResult<Boolean> =
            onAudioThread<OperationResult<Boolean>>(audioTimeout()) {
                when {
                    closed || !enabled -> OperationResult.Failure(ProtocolError.STALE_SESSION, "listener_inactive")
                    tlsServer?.hasTrustedSession(session) != true -> OperationResult.Failure(ProtocolError.STALE_SESSION, "session_not_current")
                    else -> cancelLocalSharingByKind(session, peer, kind)
                }
            }
        override fun grantsDisplay(session: String, peer: String) = sharedScreen?.granted(session, peer) == true
        override fun clipboard(session: String, peer: String, revision: Long, frames: ScreenFrames, text: String?) =
            runAudioCommand(session, revision) {
                if (sharedScreen?.allowsClipboard(frames) == true && grantsDisplay(session, peer)) mirrorClipboard(text)
                else OperationResult.Failure(ProtocolError.PERMISSION_REQUIRED)
            }
        override fun openDisplay(session: String, peer: String, revision: Long) =
            openDisplay(session, peer, revision, DisplayOpenOptions())
        override fun openDisplay(session: String, peer: String, revision: Long, options: DisplayOpenOptions) =
            openAudioResource(session, revision, timeoutSeconds = 5L) {
                sharedScreen?.open(session, peer, options) ?: OperationResult.Failure(ProtocolError.NOT_IMPLEMENTED)
            }
        override fun openRemoteInput(
            session: String,
            peer: String,
            revision: Long,
            displayStreamId: Long,
            inputStreamId: Long
        ): OperationResult<Pair<RemoteInputSessionInfo, RemoteInputSink>> {
            if (closed || !enabled || tlsServer?.hasTrustedSession(session) != true) {
                return OperationResult.Failure(ProtocolError.STALE_SESSION)
            }
            if (permissionSnapshotProvider().capabilityRevision != revision) {
                return OperationResult.Failure(ProtocolError.STALE_SESSION, "capability_revision_mismatch", retryable = true)
            }
            return openRemoteInputSession(session, peer, displayStreamId, inputStreamId)
        }
        override fun promptRemoteInput(session: String, peer: String, revision: Long): OperationResult<String> {
            if (closed || !enabled || tlsServer?.hasTrustedSession(session) != true) {
                return OperationResult.Failure(ProtocolError.STALE_SESSION)
            }
            return promptRemoteInputUser(session, peer)
        }
        override fun grantsCapture(session: String, peer: String) = sharedCapture?.granted(session, peer) == true
        override fun openCapture(session: String, revision: Long, peer: String, app: String) =
            openAudioResource(session, revision) {
                sharedCapture?.open(session, peer, CaptureTargetSelection.apps(listOf(app)))
                    ?: OperationResult.Failure(ProtocolError.NOT_IMPLEMENTED)
            }
        override fun openDeviceCapture(session: String, revision: Long, peer: String) =
            openAudioResource(session, revision) {
                sharedCapture?.open(session, peer, CaptureTargetSelection.DEVICE_MEDIA)
                    ?: OperationResult.Failure(ProtocolError.NOT_IMPLEMENTED)
            }
        override fun openAppsCapture(session: String, revision: Long, peer: String, appKeys: List<String>) =
            openAudioResource(session, revision) {
                sharedCapture?.open(session, peer, CaptureTargetSelection.apps(appKeys))
                    ?: OperationResult.Failure(ProtocolError.NOT_IMPLEMENTED)
            }
        override fun readCaptureTargets(session: String, peer: String): OperationResult<CaptureTargetSelection> =
            onAudioThread<OperationResult<CaptureTargetSelection>>(audioTimeout()) {
                when {
                    closed || !enabled -> OperationResult.Failure(ProtocolError.STALE_SESSION, "listener_inactive")
                    tlsServer?.hasTrustedSession(session) != true -> OperationResult.Failure(ProtocolError.STALE_SESSION, "session_not_current")
                    else -> sharedCapture?.readTargets(session, peer) ?: OperationResult.Failure(ProtocolError.NOT_IMPLEMENTED)
                }
            }
        override fun updateCaptureTargets(
            session: String,
            revision: Long,
            peer: String,
            mode: String,
            action: String,
            appKeys: List<String>
        ): OperationResult<CaptureTargetSelection> =
            runAudioCommand(session, revision) {
                sharedCapture?.updateTargets(session, peer, mode, action, appKeys)
                    ?: OperationResult.Failure(ProtocolError.NOT_IMPLEMENTED)
            }
        override fun readMedia(sessionId: String, revision: Long) =
            runAudioCommand(sessionId, revision, readSharedMedia)

        override fun readMediaPackageState(sessionId: String, revision: Long, packageName: String) =
            runAudioCommand(sessionId, revision) { readSharedMediaPackageState(packageName) }

        override fun controlMedia(sessionId: String, revision: Long, key: String, action: String, position: Long?,
            completed: (OperationResult<MediaPlayerSnapshot>) -> Unit): OperationResult<AutoCloseable> =
            runAudioCommand(sessionId, revision) {
                val command = controlSharedMedia(key, action, position) { result ->
                    if (!closed) worker.execute { completed(result) }
                }
                OperationResult.Done(AutoCloseable { main.post { command.close() } })
            }

        override fun currentPermissionSnapshot(): PermissionSnapshot = permissionSnapshotProvider()
        override fun listAudioOutputs(): List<AudioOutputSink> = audioController.currentState().outputs
        override fun listAppCatalog(): AppCatalogSnapshot? = audioController.currentState().let {
            if (it.catalogState == LauncherCatalogState.READY) it.appCatalog else null
        }
        override fun lookupAppCatalogEntry(packageName: String): org.sonicroute.core.AppCatalogEntry? =
            audioController.currentState().appCatalog.entries.firstOrNull { it.packageName == packageName }
                ?: resolvePackageAppEntry(appContext.packageManager, appContext.packageName, packageName)
        override fun appIconPng(entry: org.sonicroute.core.AppCatalogEntry): ByteArray? =
            catalogIconPng(appContext.packageManager, entry)
        override fun readSystemMediaVolume(): SystemVolumeSnapshot = audioController.currentState().volume
        override fun writeSystemMediaVolume(sessionId: String, expectedRevision: Long, percent: Int) =
            runAudioCommand(sessionId, expectedRevision) {
                audioController.setSystemMediaVolumePercent(percent)
            }
        override fun writeSystemMediaVolumeIndex(sessionId: String, expectedRevision: Long, index: Int) =
            runAudioCommand(sessionId, expectedRevision) { audioController.setSystemMediaVolumeIndex(index) }

        override fun startOwnedPlayback(sessionId: String, expectedRevision: Long, streamId: Long, targetKey: String) =
            startPlayback(sessionId, expectedRevision, streamId, targetKey, null)

        override fun startNetworkPlayback(sessionId: String, expectedRevision: Long, streamId: Long,
            targetKey: String, pcm: SrapPcmInput) = startPlayback(sessionId, expectedRevision, streamId, targetKey, pcm)

        private fun startPlayback(sessionId: String, expectedRevision: Long, streamId: Long, targetKey: String, pcm: SrapPcmInput?) =
            runAudioCommand(sessionId, expectedRevision, { result ->
                if (result is OperationResult.Done && ownsStream(sessionId, streamId)) releasePlayback(sessionId)
            }) {
                if (!isOutputAvailable(targetKey)) return@runAudioCommand outputUnavailable()
                if (streamOwnerSessionId != null) {
                    return@runAudioCommand OperationResult.Failure(ProtocolError.BUSY, "owned_track_in_use")
                }
                streamOwnerSessionId = sessionId
                streamOwnerStreamId = streamId
                if (!onRemoteAudioActiveChanged(true) || !ownsStream(sessionId, streamId)) {
                    if (ownsStream(sessionId, streamId)) releasePlayback(sessionId)
                    return@runAudioCommand OperationResult.Failure(ProtocolError.PERMISSION_LOST, "playback_foreground_unavailable")
                }
                if (pcm == null) audioController.startTestTone(targetKey)
                else audioController.startNetworkPcm(targetKey, pcm)
                val playback = audioController.currentState().playback
                val error = playback.error
                if (error != null) {
                    releasePlayback(sessionId)
                    return@runAudioCommand OperationResult.Failure(error, "playback_start_failed")
                }
                OperationResult.Done(playback)
            }

        override fun stopOwnedPlayback(sessionId: String, streamId: Long): Boolean =
            // The protocol has already retired this stream. Even if the reply times out,
            // the queued cleanup must still run before a subsequently queued playback start.
            onAudioThread(false, mustRun = true) {
                if (ownsStream(sessionId, streamId)) releasePlayback(sessionId) else false
            }

        override fun readOwnedTrackVolume(sessionId: String, streamId: Long): OperationResult<Pair<Int, Boolean>> =
            onAudioThread<OperationResult<Pair<Int, Boolean>>>(audioTimeout()) {
                if (!ownsStream(sessionId, streamId)) return@onAudioThread notOwned()
                val playback = audioController.currentState().playback
                OperationResult.Done(playback.trackGainPercent to playback.trackMuted)
            }

        override fun writeOwnedTrackVolume(
            sessionId: String, expectedRevision: Long, streamId: Long, gainPercent: Int?, muted: Boolean?
        ) = runAudioCommand(sessionId, expectedRevision) {
            if (!ownsStream(sessionId, streamId)) return@runAudioCommand notOwned()
            if (gainPercent != null) audioController.setOwnedTrackGainPercent(gainPercent)
            if (muted != null) audioController.setOwnedTrackMuted(muted)
            val playback = audioController.currentState().playback
            OperationResult.Done(playback.trackGainPercent to playback.trackMuted)
        }

        override fun requestOwnedTrackRoute(
            sessionId: String, expectedRevision: Long, streamId: Long, requestId: String, targetKey: String,
            onRouted: (RoutedDeviceReadback) -> Unit
        ): OperationResult<Unit> = runAudioCommand(sessionId, expectedRevision) {
            if (!ownsStream(sessionId, streamId)) return@runAudioCommand notOwned()
            if (!isOutputAvailable(targetKey)) return@runAudioCommand outputUnavailable()
            if (pendingRouteId != null) {
                return@runAudioCommand OperationResult.Failure(ProtocolError.BUSY, "route_change_in_progress")
            }
            pendingRouteId = requestId
            audioController.requestOwnedRouteWithReadback(targetKey) { readback ->
                if (ownsStream(sessionId, streamId) && pendingRouteId == requestId) {
                    pendingRouteId = null
                    worker.execute { if (!closed) onRouted(readback) }
                }
            }
            OperationResult.Pending()
        }

        override fun cleanupSessionResources(sessionId: String) {
            main.post { releasePlayback(sessionId); onSessionEnded(sessionId) }
        }
    }

    private fun ownsStream(sessionId: String, streamId: Long) =
        streamOwnerSessionId == sessionId && streamOwnerStreamId == streamId

    private fun releasePlayback(sessionId: String): Boolean {
        if (streamOwnerSessionId != sessionId) return false
        streamOwnerSessionId = null
        streamOwnerStreamId = 0L
        pendingRouteId = null
        audioController.stopTestTone()
        onRemoteAudioActiveChanged(false)
        return true
    }

    private fun isOutputAvailable(target: String) = target.equals(AudioOutputSink.KEY_CURRENT, true) ||
        AudioSinkNormalizer.findSink(audioController.currentState().outputs, target) != null

    private fun outputUnavailable() = OperationResult.Failure(ProtocolError.TARGET_UNAVAILABLE, "target_not_connected")
    private fun notOwned() = OperationResult.Failure(ProtocolError.TARGET_UNAVAILABLE, "stream_not_owned")
    private fun audioTimeout() = OperationResult.Failure(ProtocolError.TIMEOUT, "audio_command_timeout")

    private fun <T> runAudioCommand(sessionId: String, revision: Long, action: () -> OperationResult<T>): OperationResult<T> =
        runAudioCommand(sessionId, revision, {}, action = action)

    private fun <T : AutoCloseable> openAudioResource(sessionId: String, revision: Long,
        timeoutSeconds: Long = 3L,
        action: () -> OperationResult<T>): OperationResult<T> =
        runAudioCommand(sessionId, revision, { result ->
            if (result is OperationResult.Done) runCatching { result.value.close() }
        }, timeoutSeconds = timeoutSeconds, action = action)

    private fun <T> runAudioCommand(sessionId: String, revision: Long, onAbandoned: (OperationResult<T>) -> Unit,
        timeoutSeconds: Long = 3L,
        action: () -> OperationResult<T>): OperationResult<T> =
        onAudioThread<OperationResult<T>>(audioTimeout(), onAbandoned, timeoutSeconds = timeoutSeconds) {
            when {
                closed || !enabled -> OperationResult.Failure(ProtocolError.STALE_SESSION, "listener_inactive")
                tlsServer?.hasTrustedSession(sessionId) != true -> OperationResult.Failure(ProtocolError.STALE_SESSION, "session_not_current")
                permissionSnapshotProvider().capabilityRevision != revision ->
                    OperationResult.Failure(ProtocolError.STALE_SESSION, "capability_revision_mismatch")
                else -> action()
            }
        }

    // All ownership changes, Android writes, readbacks and UI notifications share one looper.
    private fun <T> onAudioThread(timeout: T, onAbandoned: (T) -> Unit = {},
        mustRun: Boolean = false, timeoutSeconds: Long = 3L, action: () -> T): T {
        if (Looper.myLooper() == main.looper) return action()
        val completion = java.util.concurrent.CompletableFuture<T>()
        val task = Runnable {
            if (!mustRun && completion.isCancelled) return@Runnable
            val result = try {
                action()
            } catch (failure: Throwable) {
                completion.completeExceptionally(failure)
                return@Runnable
            }
            // Timeout and completion race for ownership. The looper releases any late resource.
            if (!completion.complete(result)) onAbandoned(result)
        }
        if (!main.post(task)) return timeout
        fun abandon(): T = if (completion.cancel(false)) timeout else completion.getNow(timeout)
        return try {
            completion.get(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS)
        } catch (_: java.util.concurrent.TimeoutException) {
            abandon()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            abandon()
        } finally {
            if (!mustRun) main.removeCallbacks(task)
        }
    }

    fun initIdentityAsync() {
        worker.execute {
            if (closed) return@execute
            try {
                releaseRetiredFolderAccess(appContext)
            } catch (_: RuntimeException) {
                // A provider can disappear mid-upgrade. Retry on the next process start.
            }
            val id = runCatching { AndroidKeystoreIdentity.getOrCreate() }.getOrNull()
            main.post {
                if (!closed && id != null) {
                    identity = id
                    state = state.copy(
                        androidFingerprintSha256 = id.fingerprintSha256Upper,
                        trustedPeers = peerStore.listPeers()
                    )
                    publish()
                }
            }
        }
    }

    fun currentState(): LanServerState = state

    fun uniqueSessionForPeer(fingerprint: String) = tlsServer?.uniqueSessionForPeer(fingerprint)

    fun disconnectPeerSession(fingerprint: String, session: String) {
        val server = tlsServer ?: return
        if (!closed && server.uniqueSessionForPeer(fingerprint) == session)
            worker.execute { if (!closed && tlsServer === server) server.disconnectPeerSession(fingerprint, session) }
    }

    fun requestPcAudio(session: String, peer: String) = tlsServer?.requestPcAudio(session, peer) == true
    fun stopPcAudio(session: String, request: String) = tlsServer?.stopPcAudio(session, request) == true
    fun hasTrustedSession(sessionId: String) = tlsServer?.hasTrustedSession(sessionId) == true

    @Suppress("DEPRECATION") // One snapshot on explicit receiver startup. Callbacks own subsequent changes.
    private fun currentLan(): Pair<Network, LanListenerAddress>? {
        val cm = connectivityManager ?: return null
        val networks = listOfNotNull(cm.activeNetwork) + cm.allNetworks
        for (network in networks.distinct()) {
            val caps = cm.getNetworkCapabilities(network) ?: continue
            if (networkAllowed[network] == false || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
                !(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) continue
            val address = listenerAddress(cm.getLinkProperties(network)) ?: continue
            return network to address
        }
        return null
    }

    fun probeLanAvailableNow(): Boolean = bindingIp != null || currentLan() != null

    fun enableLan(openPairing: Boolean) {
        if (closed) return
        if (enabled) {
            if (openPairing) openPairingWindow()
            return
        }
        enabled = true
        state = state.copy(enabled = true, waitingForLan = true, lastError = null)
        if (!registerLanNetworkCallbackIfNeeded()) {
            state = state.copy(lastError = "network_callback_unavailable")
            onLanAvailabilityChanged(false)
        }
        // A downstream hotspot has no Network handle and uses its own callback.
        hotspotMonitor = HotspotMonitor(appContext, main, worker) { address ->
            if (address == null) activeLanNetworks.remove(null) else activeLanNetworks[null] = address
            reconcileLan()
        }.also { it.start() }
        if (openPairing) openPairingWindow()
        publish()
    }

    fun openPairingWindow() {
        if (closed || !enabled) return
        refreshHotspot()
        pairingRequestExpiresAt = android.os.SystemClock.elapsedRealtime() + 10_000L
        if (handoverPending || bindingIp == null || !allowed(bindingNetwork)) return
        if (tlsServer != null) publishListeningEndpoint()
        else if (state.lastError != null) {
            val network = bindingNetwork
            val ip = bindingIp ?: return
            bindServerAsync(network, ip)
        }
    }

    /** An explicit reconnect repeats discovery on the same receiver. Connected sessions keep their sockets. */
    fun retryReceiver() {
        if (!enabled || closed || handoverPending) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastManualDiscovery < 4_000L) return
        lastManualDiscovery = now
        refreshHotspot()
        if (lanCallback == null) {
            val registered = registerLanNetworkCallbackIfNeeded()
            state = state.copy(lastError = if (registered) null else "network_callback_unavailable")
            publish()
            return
        }
        val network = bindingNetwork
        if (!allowed(network)) return
        if (tlsServer != null) {
            advertisedEndpoint = null
            updateNsdAdvertisement()
        } else if (state.lastError == "lan_bind_failed") bindingIp?.let { bindServerAsync(network, it) }
    }

    fun closePairingWindow() {
        pairingRequestExpiresAt = 0
        main.removeCallbacks(pairingExpiryRunnable)
        val wasOpen = pairingWindow.isWindowOpen() || pairingWindow.currentPendingRequest() != null
        pairingWindow.closeWindow()
        if (wasOpen || state.activeInvite != null || state.pendingPairing != null || state.approvedNearbyPairing != null) {
            state = state.copy(activeInvite = null, pendingPairing = null, approvedNearbyPairing = null)
            updateNsdAdvertisement()
            publish()
        }
    }

    fun decidePendingPairing(approve: Boolean) {
        pairingWindow.decidePending(approve)
    }

    fun decidePendingPairing(expected: PendingPairingRequest, approve: Boolean): Boolean =
        pairingWindow.decidePending(expected, approve)

    fun cancelApprovedNearby(expected: PendingPairingRequest): Boolean = pairingWindow.cancelApprovedNearby(expected)

    fun decideAliasBinding(confirmationId: String, approve: Boolean) {
        tlsServer?.decideAliasBinding(confirmationId, approve)
    }

    fun cancelAliasBinding() {
        tlsServer?.cancelAliasBinding()
    }

    fun revokePeer(fingerprintSha256: String) {
        if (closed) return
        worker.execute {
            val result = runCatching {
                if (peerStore.removePeer(fingerprintSha256)) {
                    pairingWindow.clearReceiptForPeer(fingerprintSha256)
                    tlsServer?.onPeerRemoved(fingerprintSha256)
                }
            }
            main.post {
                if (closed) return@post
                val active = tlsServer?.activeAuthenticatedPeers().orEmpty()
                state = state.copy(trustedPeers = peerStore.listPeers(), connectedPeers = active,
                    lastError = if (result.isFailure) "trust_store_write_failed" else null)
                onActiveSessionCountChanged(active.size)
                publish()
            }
        }
    }

    fun onPermissionSnapshotChanged(snapshot: PermissionSnapshot) {
        if (!closed) {
            val srv = tlsServer ?: return
            worker.execute {
                if (!closed) runCatching { srv.broadcastCapabilities(snapshot) }
            }
        }
    }

    fun onMediaSessionsChanged() {
        val server = tlsServer ?: return
        if (closed || !mediaChangeQueued.compareAndSet(false, true)) return
        worker.execute {
            mediaChangeQueued.set(false)
            if (!closed && server === tlsServer) server.notifyMediaChanged()
        }
    }

    fun onCaptureTargetsChanged(sessionId: String, selection: CaptureTargetSelection) {
        val server = tlsServer ?: return
        if (closed) return
        worker.execute {
            if (!closed && server === tlsServer) {
                runCatching { server.notifyCaptureTargetsChanged(sessionId, selection) }
            }
        }
    }

    fun onSharingRequestStateChanged(sessionId: String, kind: String, state: String, reason: String? = null) {
        val server = tlsServer ?: return
        if (closed) return
        worker.execute {
            if (!closed && server === tlsServer) {
                runCatching { server.notifySharingRequestState(sessionId, kind, state, reason) }
            }
        }
    }

    fun onCaptureSilencedChanged(sessionId: String, silenced: Boolean) {
        val server = tlsServer ?: return
        if (closed) return
        worker.execute {
            if (!closed && server === tlsServer) {
                runCatching { server.notifyCaptureSilenced(sessionId, silenced) }
            }
        }
    }

    fun onRemoteInputStateChanged(sessionId: String, streamId: Long, state: String, engine: String?, reason: String? = null) {
        val server = tlsServer ?: return
        if (closed) return
        worker.execute {
            if (!closed && server === tlsServer) {
                runCatching { server.notifyRemoteInputState(sessionId, streamId, state, engine, reason) }
            }
        }
    }

    fun onDisplayGeometryChanged(sessionId: String, geometry: DisplayGeometry) {
        val server = tlsServer ?: return
        if (closed) return
        worker.execute {
            if (!closed && server === tlsServer) {
                runCatching { server.notifyDisplayGeometry(sessionId, geometry.width, geometry.height, geometry.rotationDegrees) }
            }
        }
    }

    fun onRemotePlaybackFailed() {
        val session = streamOwnerSessionId ?: return
        val stream = streamOwnerStreamId
        val server = tlsServer
        main.post {
            if (ownsStream(session, stream) && audioController.currentState().playback.error != null) {
                releasePlayback(session)
                if (!closed && server != null) worker.execute { server.playbackFailed(session, stream) }
            }
        }
    }

    fun disableLanCompletely(errorDetail: String? = null) {
        enabled = false
        main.removeCallbacks(pairingExpiryRunnable)
        pairingWindow.closeWindow()
        hotspotMonitor?.close()
        hotspotMonitor = null
        unregisterLanNetworkCallback()
        activeLanNetworks.clear()
        networkAllowed.clear()
        teardownSocketAndNsdAsync()
        state = state.copy(
            enabled = false,
            listening = false,
            waitingForLan = false,
            port = 0,
            localIp = null, hotspot = false,
            nsdRegistered = false,
            nsdServiceName = null,
            activeInvite = null,
            pendingPairing = null,
            approvedNearbyPairing = null,
            connectedPeers = emptyList(),
            lastError = errorDetail
        )
        onActiveSessionCountChanged(0)
        onRemoteAudioActiveChanged(false)
        publish()
    }

    private fun bindServerAsync(network: Network?, localIp: String, attempt: Int = 0) {
        bindRetry?.let(main::removeCallbacks)
        bindRetry = null
        state = state.copy(lastError = null)
        val generation = ++bindingGeneration
        val window = PairingWindowController(onStateChanged = {
            main.post { if (generation == bindingGeneration) onPairingStateUpdated() }
        })
        pairingWindow = window
        bindingNetwork = network
        bindingIp = localIp
        listeningAddress = activeLanNetworks[network]
        val hotspotPrefix = listeningAddress?.hotspotPrefix ?: 0
        worker.execute {
            if (generation != bindingGeneration) return@execute
            try {
                val id = identity ?: AndroidKeystoreIdentity.getOrCreate().also { identity = it }
                val preferredPort = (listenerPreferences.all["port"] as? Int)?.takeIf { it in 1024..65535 } ?: 0
                val created = SrapTlsServer(
                    identity = id,
                    appVersion = appVersion,
                    peers = peerStore,
                    pairingWindow = window,
                    bridge = operationBridge,
                    elapsedMs = android.os.SystemClock::elapsedRealtime,
                    onAliasChanged = { main.post { if (generation == bindingGeneration) publish() } },
                    onPcListeningChanged = { grantChanged ->
                        main.post {
                            if (!closed && generation == bindingGeneration) {
                                if (grantChanged) onSessionLimitsChanged()
                                publish()
                            }
                        }
                    },
                    bindAddress = InetAddress.getByName(localIp),
                    requestedPort = preferredPort,
                    hotspotPrefix = hotspotPrefix,
                    onActiveSessionsChanged = { _ ->
                        main.post {
                            if (!closed && generation == bindingGeneration) {
                                tlsServer?.let {
                                    reconcileConnectedPeers(it)
                                    if (state.connectedPeers.isEmpty() && !networkIsHotspot() && allowed(null)) reconcileLan()
                                    publish()
                                }
                            }
                        }
                    }
                )
                val actualPort = created.start(fallbackIfPortInUse = true)
                main.post {
                    if (generation != bindingGeneration || closed) {
                        // This instance was never installed. Its sockets still need closing.
                        closeDetachedServer(created)
                    } else {
                        tlsServer = created
                        // An existing peer can reconnect to the persisted port before installation.
                        reconcileConnectedPeers(created)
                        if (actualPort != preferredPort) listenerPreferences.edit().putInt("port", actualPort).apply()
                        publishListeningEndpoint()
                    }
                }
            } catch (_: Exception) {
                main.post {
                    if (generation == bindingGeneration) {
                        state = state.copy(listening = false, lastError = "lan_bind_failed")
                        RETRY_DELAYS_MS.getOrNull(attempt)?.let { delay ->
                            bindRetry = Runnable {
                                if (enabled && !closed && generation == bindingGeneration && tlsServer == null) {
                                    bindServerAsync(network, localIp, attempt + 1)
                                }
                            }.also { main.postDelayed(it, delay) }
                        }
                        publish()
                    }
                }
            }
        }
    }

    private fun reconcileConnectedPeers(server: SrapTlsServer) {
        val connected = server.activeAuthenticatedPeers()
        state = state.copy(connectedPeers = connected, trustedPeers = peerStore.listPeers())
        onActiveSessionCountChanged(connected.size)
    }

    private fun publishListeningEndpoint() {
        val server = tlsServer ?: return
        val ip = bindingIp ?: return
        val id = identity ?: return
        val mayOpenPairing = pairingRequestExpiresAt > android.os.SystemClock.elapsedRealtime() &&
            !handoverPending && allowed(bindingNetwork)
        pairingRequestExpiresAt = 0
        if (mayOpenPairing) {
            pairingWindow.openWindow(id.fingerprintSha256Upper, ip, server.localPort,
                ttlMs = PairingWindowController.DEFAULT_WINDOW_TTL_MS)
            main.removeCallbacks(pairingExpiryRunnable)
            main.postDelayed(pairingExpiryRunnable, PairingWindowController.DEFAULT_WINDOW_TTL_MS)
        }
        state = state.copy(enabled = true, listening = true, waitingForLan = false, port = server.localPort,
            localIp = ip, hotspot = networkIsHotspot(), androidFingerprintSha256 = id.fingerprintSha256Upper, lastError = null)
        onPairingStateUpdated()
    }

    private fun closeDetachedServer(server: SrapTlsServer) {
        server.retire()
        if (worker.isShutdown) { server.close(); return }
        val reason = if (enabled) "lan_changed" else "server_stopping"
        worker.execute {
            try { server.disconnectAllSessions(reason) }
            finally { server.close() }
        }
    }

    private fun teardownSocketAndNsdAsync() {
        ++bindingGeneration
        main.removeCallbacks(finishHandover)
        handoverPending = false
        bindRetry?.let(main::removeCallbacks)
        bindRetry = null
        responder?.close()
        responder = null
        bindingIp = null
        bindingNetwork = null
        listeningAddress = null
        pairingRequestExpiresAt = 0
        unregisterNsd()
        nsdInstanceToken = null
        val srv = tlsServer
        tlsServer = null
        if (srv != null) closeDetachedServer(srv)
        streamOwnerSessionId?.let(::releasePlayback)
    }

    private fun onPairingStateUpdated() {
        if (closed) return
        val currentInvite = pairingWindow.currentInvite()
        if (currentInvite == null) {
            main.removeCallbacks(pairingExpiryRunnable)
        }
        val pending = pairingWindow.currentPendingRequest()
        state = state.copy(
            activeInvite = currentInvite,
            pendingPairing = pending,
            approvedNearbyPairing = if (pending == null) pairingWindow.currentApprovedNearbyRequest() else null,
            trustedPeers = peerStore.listPeers()
        )
        updateNsdAdvertisement()
        publish()
    }

    private fun reconcileLan(allowHandover: Boolean = true) {
        if (closed || !enabled) return
        val eligible = activeLanNetworks.entries.filter { allowed(it.key) && it.value != null }
        val chosen = eligible.firstOrNull { it.key == null && state.connectedPeers.isEmpty() &&
            state.pendingPairing == null && state.approvedNearbyPairing == null }
            ?: eligible.firstOrNull { it.key == bindingNetwork }
            ?: eligible.firstOrNull { listeningAddress?.canKeepSocket(it.value) == true } ?: eligible.firstOrNull()
        val handover = if (tlsServer == null) null else
            listeningAddress?.handover(chosen?.value, networkIsHotspot() || networkAllowed[bindingNetwork] == false, allowHandover)
        if (handover == LanHandover.WAIT) {
            if (!handoverPending) {
                closePairingWindow()
                handoverPending = true
                main.postDelayed(finishHandover, 750)
            }
            return
        }
        val requestedDuringHandover = if (handoverPending) pairingRequestExpiresAt else 0L
        if (handoverPending) { main.removeCallbacks(finishHandover); handoverPending = false }
        if (chosen?.key == bindingNetwork && chosen?.value == listeningAddress) {
            if (chosen != null && requestedDuringHandover != 0L) publishListeningEndpoint()
            return
        }
        if (chosen != null && handover == LanHandover.KEEP) {
            bindingNetwork = chosen.key
            closePairingWindow()
            pairingRequestExpiresAt = requestedDuringHandover
            if (requestedDuringHandover != 0L) publishListeningEndpoint() else updateNsdAdvertisement()
            return
        }
        val initialRequestDeadline = when {
            // Keep an explicit request made while no usable listener was available.
            pairingRequestExpiresAt != 0L -> pairingRequestExpiresAt
            chosen?.key == null && chosen != null && state.activeInvite != null && state.pendingPairing == null ->
                android.os.SystemClock.elapsedRealtime() + 10_000L
            else -> 0L
        }
        closePairingWindow()
        teardownSocketAndNsdAsync()
        pairingRequestExpiresAt = initialRequestDeadline
        state = state.copy(listening = false, waitingForLan = chosen == null, port = 0, localIp = null, hotspot = false,
            nsdRegistered = false, nsdServiceName = null, activeInvite = null, pendingPairing = null, approvedNearbyPairing = null,
            connectedPeers = emptyList())
        onActiveSessionCountChanged(0)
        onRemoteAudioActiveChanged(false)
        onLanAvailabilityChanged(chosen != null)
        publish()
        if (chosen != null) {
            bindServerAsync(chosen.key, requireNotNull(chosen.value).ipv4)
        }
    }

    private fun registerLanNetworkCallbackIfNeeded(): Boolean {
        if (lanCallback != null) return true
        val cm = connectivityManager ?: return false
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                if (lanCallback !== this) return
                activeLanNetworks[network] = listenerAddress(linkProperties)
                if (linkProperties.interfaceName == activeLanNetworks[null]?.interfaceName) activeLanNetworks.remove(null)
                refreshHotspot()
                reconcileLan()
            }
            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                if (lanCallback !== this) return
                val allowed = !blocked
                if (networkAllowed.put(network, allowed) != allowed) reconcileLan()
            }
            override fun onLost(network: Network) {
                if (lanCallback !== this) return
                activeLanNetworks.remove(network)
                refreshHotspot()
                networkAllowed.remove(network)
                reconcileLan()
            }
        }
        return runCatching {
            cm.registerNetworkCallback(request, callback, main)
            lanCallback = callback
            val routes = object : ConnectivityManager.NetworkCallback() {
                private var last = cm.activeNetwork

                override fun onAvailable(network: Network) {
                    if (defaultCallback !== this || network == last) return
                    last = network
                    refreshHotspot()
                    if (!handoverPending && tlsServer != null && allowed(bindingNetwork)) {
                        advertisedEndpoint = null
                        updateNsdAdvertisement()
                    }
                }
                override fun onLost(network: Network) {
                    if (defaultCallback === this && last == network) last = null
                }
            }
            runCatching { cm.registerDefaultNetworkCallback(routes, main) }.onSuccess { defaultCallback = routes }
            true
        }.getOrDefault(false)
    }

    private fun unregisterLanNetworkCallback() {
        defaultCallback?.let { runCatching { connectivityManager?.unregisterNetworkCallback(it) } }
        defaultCallback = null
        val callback = lanCallback ?: return
        lanCallback = null
        runCatching { connectivityManager?.unregisterNetworkCallback(callback) }
    }

    private fun networkIsHotspot() = (listeningAddress?.hotspotPrefix ?: 0) > 0

    private fun updateNsdAdvertisement(attempt: Int = 0) {
        val port = tlsServer?.localPort ?: 0
        if (!enabled || !state.listening || state.waitingForLan || port !in 1..65535) {
            unregisterNsd()
            return
        }
        if (networkIsHotspot()) {
            // Never announce on the default upstream network when the AP has no Network handle.
            val token = nsdInstanceToken ?: SrapCrypto.toHexLower(SrapCrypto.randomBytes(8)).also { nsdInstanceToken = it }
            val pairing = pairingWindow.isWindowOpen()
            responder?.takeUnless { it.closed }?.let { it.open = pairing } ?: run {
                responder = HotspotResponder(requireNotNull(listeningAddress), token, port, pairing)
            }
            return
        }
        val mgr = nsdManager ?: return
        val endpoint = Triple(bindingNetwork, port, pairingWindow.isWindowOpen())
        if (nsdListener != null && advertisedEndpoint == endpoint) return
        unregisterNsd()
        if (state.nsdRegistered) {
            state = state.copy(nsdRegistered = false, nsdServiceName = null)
            publish()
        }
        advertisedEndpoint = endpoint

        // Strictly minimal ephemeral NSD advertisement: ONLY major version, ephemeral token, and pair flag.
        val token = nsdInstanceToken ?: SrapCrypto.toHexLower(SrapCrypto.randomBytes(8)).also { nsdInstanceToken = it }
        val svcName = "sr-${token.take(8)}"
        val info = NsdServiceInfo().apply {
            serviceName = svcName
            serviceType = NSD_SERVICE_TYPE
            setPort(port)
            if (android.os.Build.VERSION.SDK_INT >= 33) network = bindingNetwork
            setAttribute("v", SrapCodec.MAJOR.toString())
            setAttribute("inst", token)
            setAttribute("pair", if (pairingWindow.isWindowOpen()) "1" else "0")
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo?) {
                main.post {
                    if (!closed && nsdListener === this) {
                        nsdRegistered = true
                        nsdServiceName = serviceInfo?.serviceName ?: svcName
                        state = state.copy(nsdRegistered = true, nsdServiceName = nsdServiceName,
                            lastError = state.lastError?.takeUnless { it.startsWith("nsd_") })
                        publish()
                    }
                }
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {
                main.post {
                    if (!closed && nsdListener === this) {
                        registrationFailed("nsd_reg_failed:$errorCode", attempt)
                    }
                }
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo?) = Unit
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) = Unit
        }
        nsdListener = listener
        runCatching { mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }.onFailure {
            registrationFailed("nsd_registration_failed", attempt)
        }
    }

    private fun registrationFailed(reason: String, attempt: Int) {
        nsdListener = null
        advertisedEndpoint = null
        nsdRegistered = false
        nsdServiceName = null
        state = state.copy(nsdRegistered = false, nsdServiceName = null, lastError = reason)
        val generation = bindingGeneration
        RETRY_DELAYS_MS.getOrNull(attempt)?.let { delay ->
            nsdRetry = Runnable {
                if (enabled && !closed && generation == bindingGeneration && nsdListener == null)
                    updateNsdAdvertisement(attempt + 1)
            }.also { main.postDelayed(it, delay) }
        }
        publish()
    }

    private fun unregisterNsd() {
        nsdRetry?.let(main::removeCallbacks)
        nsdRetry = null
        advertisedEndpoint = null
        val listener = nsdListener ?: return
        nsdListener = null
        nsdRegistered = false
        nsdServiceName = null
        runCatching { nsdManager?.unregisterService(listener) }
    }

    private fun listenerAddress(lp: LinkProperties?): LanListenerAddress? {
        if (lp == null) return null
        for (la in lp.linkAddresses) {
            val addr = la.address
            if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                return addr.hostAddress?.let { LanListenerAddress(it, lp.interfaceName) }
            }
        }
        return null
    }


    private fun publish() {
        if (!closed) {
            state = state.copy(aliasBinding = tlsServer?.aliasPrompt(),
                pcListening = tlsServer?.pcListeningState() ?: PcListeningState())
            onStateChanged(state)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        disableLanCompletely()
        worker.shutdown()
    }

    private companion object {
        const val NSD_SERVICE_TYPE = "_sonicroute._tcp."
        val RETRY_DELAYS_MS = longArrayOf(1_000, 3_000, 9_000)
    }
}
