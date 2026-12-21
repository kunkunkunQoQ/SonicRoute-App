package org.sonicroute.core

import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

fun sanitizeWireLabel(raw: String?, maxChars: Int): String? {
    if (raw == null || maxChars <= 0) return null
    return buildString(minOf(raw.length, maxChars)) {
        var index = 0
        var spacePending = false
        while (index < raw.length && length < maxChars) {
            val cp = raw.codePointAt(index)
            index += Character.charCount(cp)
            if (Character.isISOControl(cp) || Character.isWhitespace(cp) || Character.isSpaceChar(cp) || cp in 0xd800..0xdfff) {
                spacePending = isNotEmpty()
                continue
            }
            if (length + (if (spacePending) 1 else 0) + Character.charCount(cp) > maxChars) break
            if (spacePending) append(' ')
            spacePending = false
            appendCodePoint(cp)
        }
    }.ifEmpty { null }
}

data class TrustedPeer(
    val fingerprintSha256: String,
    val displayName: String,
    val publicKeyDerB64: String,
    val pairedAtMs: Long,
    val lastConnectedAtMs: Long = pairedAtMs
)

interface TrustedPeerRegistry {
    fun findByFingerprint(fingerprintSha256: String): TrustedPeer?
    fun listPeers(): List<TrustedPeer>
    fun savePeer(peer: TrustedPeer)
    fun removePeer(fingerprintSha256: String, expectedPairedAtMs: Long? = null): Boolean
    fun touchLastConnected(fingerprintSha256: String, nowMs: Long)
}

class InMemoryTrustedPeerRegistry : TrustedPeerRegistry {
    private val peers = LinkedHashMap<String, TrustedPeer>()

    @Synchronized
    override fun findByFingerprint(fingerprintSha256: String): TrustedPeer? =
        peers[fingerprintSha256.uppercase(Locale.ROOT)]

    @Synchronized
    override fun listPeers(): List<TrustedPeer> = peers.values.toList()

    @Synchronized
    override fun savePeer(peer: TrustedPeer) {
        val norm = peer.copy(fingerprintSha256 = peer.fingerprintSha256.uppercase(Locale.ROOT))
        peers[norm.fingerprintSha256] = norm
    }

    @Synchronized
    override fun removePeer(fingerprintSha256: String, expectedPairedAtMs: Long?): Boolean {
        val peer = findByFingerprint(fingerprintSha256) ?: return false
        if (expectedPairedAtMs != null && peer.pairedAtMs != expectedPairedAtMs) return false
        return peers.remove(peer.fingerprintSha256) != null
    }

    @Synchronized
    override fun touchLastConnected(fingerprintSha256: String, nowMs: Long) {
        val key = fingerprintSha256.uppercase(Locale.ROOT)
        peers[key]?.let { peers[key] = it.copy(lastConnectedAtMs = nowMs) }
    }
}

data class PendingPairingRequest(
    val inviteIdB64: String,
    val peerFingerprintSha256: String,
    val displayName: String,
    val publicKeyDerB64: String,
    val verificationCode: String? = null
)

/**
 * Manages the time-bounded (120 s) one-time pairing window, max 5 failed attempts,
 * local user confirmation gate, and confirmed-receipt recovery without invite reuse.
 */
class PairingWindowController(
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val onStateChanged: () -> Unit = {}
) {
    private val lock = Any()
    private var activeInvite: SrapPairingInvite? = null
    private var failedAttempts = 0
    private var pendingApproval: PendingApprovalSlot? = null
    private var lastConfirmedReceipt: ConfirmedReceipt? = null

    private data class ConfirmedReceipt(
        val inviteIdB64: String,
        val peerFingerprintSha256: String,
        val secretBytes: ByteArray,
        val challengeBytes: ByteArray,
        val signatureHex: String,
        val expiresAtMs: Long
    )

    private class PendingApprovalSlot(
        val request: PendingPairingRequest,
        val latch: CountDownLatch = CountDownLatch(1),
        @Volatile var approved: Boolean? = null,
        val onDecision: (() -> Unit)? = null
    )

    fun openWindow(
        androidFingerprintSha256: String,
        hostHint: String?,
        portHint: Int,
        ttlMs: Long = DEFAULT_WINDOW_TTL_MS
    ): SrapPairingInvite {
        val invite = SrapPairingInvite.create(
            androidFingerprintSha256 = androidFingerprintSha256,
            hostHint = hostHint,
            portHint = portHint,
            nowMs = clockMs(),
            ttlMs = ttlMs
        )
        val canceled = synchronized(lock) {
            val notify = cancelPendingLocked()
            activeInvite = invite
            failedAttempts = 0
            lastConfirmedReceipt = null
            notify
        }
        canceled?.invoke()
        onStateChanged()
        return invite
    }

    fun clearReceiptForPeer(fingerprintSha256: String) {
        val upper = fingerprintSha256.uppercase(Locale.ROOT)
        synchronized(lock) {
            if (lastConfirmedReceipt?.peerFingerprintSha256 == upper) {
                lastConfirmedReceipt = null
            }
        }
    }

    fun closeWindow() {
        val canceled = synchronized(lock) {
            val notify = cancelPendingLocked()
            activeInvite = null
            failedAttempts = 0
            lastConfirmedReceipt = null
            notify
        }
        canceled?.invoke()
        onStateChanged()
    }

    fun currentInvite(): SrapPairingInvite? {
        val canceled = synchronized(lock) {
            val inv = activeInvite ?: return null
            if (clockMs() < inv.expiresAtMs) return inv
            activeInvite = null
            cancelPendingLocked()
        }
        canceled?.invoke()
        return null
    }

    fun isWindowOpen(): Boolean = currentInvite() != null

    fun hasActiveReceiptRecovery(): Boolean = synchronized(lock) {
        val r = lastConfirmedReceipt ?: return false
        clockMs() < r.expiresAtMs
    }

    fun currentPendingRequest(): PendingPairingRequest? = synchronized(lock) {
        pendingApproval?.takeIf { it.approved == null && liveRequestLocked(it.request) }?.request
    }

    fun currentApprovedNearbyRequest(): PendingPairingRequest? = synchronized(lock) {
        pendingApproval?.takeIf { it.approved == true && it.request.verificationCode != null &&
            liveRequestLocked(it.request) }?.request
    }

    fun cancelApprovedNearby(expected: PendingPairingRequest): Boolean {
        val notify = synchronized(lock) {
            if (currentApprovedNearbyRequest() !== expected) return false
            cancelPendingLocked()
        }
        notify?.invoke()
        onStateChanged()
        return true
    }

    fun decidePending(approve: Boolean): Boolean {
        val request = currentPendingRequest() ?: return false
        return request.verificationCode == null && decidePending(request, approve)
    }

    fun decidePending(expected: PendingPairingRequest, approve: Boolean): Boolean {
        val notify = synchronized(lock) {
            val slot = pendingApproval ?: return false
            if (slot.request !== expected || slot.approved != null || !liveRequestLocked(expected)) return false
            slot.approved = approve
            slot.latch.countDown()
            if (!approve && slot.onDecision != null) pendingApproval = null
            slot.onDecision
        }
        notify?.invoke()
        onStateChanged()
        return true
    }

    private fun liveRequestLocked(request: PendingPairingRequest): Boolean {
        val invite = activeInvite ?: return false
        return invite.inviteIdB64 == request.inviteIdB64 && clockMs() < invite.expiresAtMs
    }

    internal fun reserveNearbyChallenge(window: SrapPairingInvite): ByteArray? = synchronized(lock) {
        if (activeInvite !== window || clockMs() >= window.expiresAtMs ||
            failedAttempts >= MAX_FAILED_ATTEMPTS || pendingApproval != null) return null
        failedAttempts++
        SrapCrypto.randomBytes(32)
    }

    internal fun reserveNearbyConfirmation(request: PendingPairingRequest, onDecision: () -> Unit): Boolean {
        synchronized(lock) {
            if (request.verificationCode == null || !liveRequestLocked(request) || pendingApproval != null) return false
            pendingApproval = PendingApprovalSlot(request, onDecision = onDecision)
        }
        onStateChanged()
        return true
    }

    internal fun nearbyApproved(request: PendingPairingRequest): Boolean = synchronized(lock) {
        pendingApproval?.let { it.request === request && it.approved == true && liveRequestLocked(request) } == true
    }

    internal fun releasePending(request: PendingPairingRequest) {
        synchronized(lock) {
            if (pendingApproval?.request !== request) return
            cancelPendingLocked()
        }
        onStateChanged()
    }

    internal fun finishNearby(request: PendingPairingRequest, save: () -> Unit): Boolean {
        synchronized(lock) {
            if (request.verificationCode == null || !nearbyApproved(request)) return false
            save()
            pendingApproval = null
            activeInvite = null
            failedAttempts = 0
            lastConfirmedReceipt = null
        }
        onStateChanged()
        return true
    }

    internal fun issueChallengeForBegin(inviteIdBytes: ByteArray): ByteArray? {
        val now = clockMs()
        synchronized(lock) {
            val inv = activeInvite
            if (inv != null && now < inv.expiresAtMs && failedAttempts < MAX_FAILED_ATTEMPTS &&
                SrapCrypto.constantTimeEquals(inv.inviteId, inviteIdBytes)) {
                return SrapCrypto.randomBytes(32)
            }
            // Receipt recovery returns the original challenge so the identical already-verified
            // pair.prove request can recover a lost done ACK without re-consuming an invite.
            val receipt = lastConfirmedReceipt
            if (receipt != null && now < receipt.expiresAtMs &&
                receipt.inviteIdB64 == SrapCrypto.base64UrlEncodeNoPad(inviteIdBytes)
            ) {
                return receipt.challengeBytes.copyOf()
            }
            return null
        }
    }

    internal fun checkReceiptRecovery(
        inviteIdB64: String,
        peerFingerprintSha256: String,
        secretBytes: ByteArray,
        signatureDer: ByteArray
    ): Boolean {
        val now = clockMs()
        val sigHex = SrapCrypto.toHexUpper(signatureDer)
        synchronized(lock) {
            val r = lastConfirmedReceipt ?: return false
            return now < r.expiresAtMs &&
                r.inviteIdB64 == inviteIdB64 &&
                r.peerFingerprintSha256 == peerFingerprintSha256 &&
                SrapCrypto.constantTimeEquals(r.secretBytes, secretBytes) &&
                r.signatureHex == sigHex
        }
    }

    internal fun recordFailureAndCheckBurned(window: SrapPairingInvite?): Boolean {
        val canceled = synchronized(lock) {
            if (window == null || activeInvite !== window) return false
            if (failedAttempts >= MAX_FAILED_ATTEMPTS) return true
            failedAttempts++
            if (failedAttempts < MAX_FAILED_ATTEMPTS) return false
            activeInvite = null
            cancelPendingLocked()
        }
        canceled?.invoke()
        onStateChanged()
        return true
    }

    internal fun awaitLocalConfirmation(
        request: PendingPairingRequest,
        timeoutMs: Long,
        onPendingCreated: () -> Boolean
    ): Boolean? {
        val slot = PendingApprovalSlot(request)
        synchronized(lock) {
            val inv = activeInvite ?: return false
            if (inv.inviteIdB64 != request.inviteIdB64 || clockMs() >= inv.expiresAtMs || pendingApproval != null) return null
            pendingApproval = slot
        }
        onStateChanged()
        if (!onPendingCreated()) {
            releasePending(request)
            return false
        }
        val waitMs = timeoutMs.coerceIn(1_000L, DEFAULT_WINDOW_TTL_MS)
        val signaled = runCatching { slot.latch.await(waitMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        synchronized(lock) {
            if (pendingApproval === slot && (!signaled || slot.approved != true)) pendingApproval = null
        }
        onStateChanged()
        return if (!signaled) null else slot.approved
    }

    internal fun saveConfirmedAndBurnInvite(
        request: PendingPairingRequest,
        secretBytes: ByteArray,
        challengeBytes: ByteArray,
        signatureDer: ByteArray,
        save: () -> Unit
    ): Boolean {
        val now = clockMs()
        synchronized(lock) {
            val slot = pendingApproval ?: return false
            if (slot.request !== request || slot.approved != true || request.verificationCode != null ||
                !liveRequestLocked(request)) return false
            save()
            activeInvite = null
            failedAttempts = 0
            pendingApproval = null
            lastConfirmedReceipt = ConfirmedReceipt(
                inviteIdB64 = request.inviteIdB64,
                peerFingerprintSha256 = request.peerFingerprintSha256,
                secretBytes = secretBytes.copyOf(),
                challengeBytes = challengeBytes.copyOf(),
                signatureHex = SrapCrypto.toHexUpper(signatureDer),
                expiresAtMs = now + RECEIPT_RECOVERY_TTL_MS
            )
        }
        onStateChanged()
        return true
    }

    private fun cancelPendingLocked(): (() -> Unit)? {
        val slot = pendingApproval ?: return null
        slot.approved = false
        slot.latch.countDown()
        pendingApproval = null
        return slot.onDecision
    }

    companion object {
        const val DEFAULT_WINDOW_TTL_MS = 120_000L
        const val RECEIPT_RECOVERY_TTL_MS = 30_000L
        const val MAX_FAILED_ATTEMPTS = 5
    }
}

/**
 * Bridge connecting authenticated SRAP requests to Android local controllers (or JVM test fixtures).
 * Every write returns actual platform readback; route changes confirm asynchronously via onRouted.
 */
interface SrapOperationBridge : SrapMediaBridge, SrapCaptureBridge, SrapDisplayBridge {
    fun requestSharing(session: String, peer: String, revision: Long, kind: String, requestId: String): OperationResult<Unit> =
        OperationResult.Failure(ProtocolError.NOT_IMPLEMENTED)
    fun requestSharing(
        session: String,
        peer: String,
        revision: Long,
        kind: String,
        requestId: String,
        targets: CaptureTargetSelection?
    ): OperationResult<Unit> = requestSharing(session, peer, revision, kind, requestId)
    fun cancelSharingRequest(session: String, requestId: String) = Unit
    fun cancelSharing(session: String, peer: String, kind: String): OperationResult<Boolean> =
        OperationResult.Failure(ProtocolError.NOT_IMPLEMENTED)
    fun currentPermissionSnapshot(): PermissionSnapshot
    fun listAudioOutputs(): List<AudioOutputSink>
    fun listAppCatalog(): AppCatalogSnapshot?
    fun lookupAppCatalogEntry(packageName: String): AppCatalogEntry? = null
    fun appIconPng(entry: AppCatalogEntry): ByteArray? = null
    fun readSystemMediaVolume(): SystemVolumeSnapshot
    fun writeSystemMediaVolume(sessionId: String, expectedRevision: Long, percent: Int): OperationResult<SystemVolumeSnapshot>
    fun writeSystemMediaVolumeIndex(sessionId: String, expectedRevision: Long, index: Int): OperationResult<SystemVolumeSnapshot> =
        OperationResult.Failure(ProtocolError.NOT_IMPLEMENTED)
    fun startOwnedPlayback(sessionId: String, expectedRevision: Long, streamId: Long, targetKey: String): OperationResult<OwnedPlaybackSnapshot>
    fun startNetworkPlayback(sessionId: String, expectedRevision: Long, streamId: Long, targetKey: String,
        pcm: SrapPcmInput): OperationResult<OwnedPlaybackSnapshot> = OperationResult.Failure(ProtocolError.UNSUPPORTED)
    fun stopOwnedPlayback(sessionId: String, streamId: Long): Boolean
    fun readOwnedTrackVolume(sessionId: String, streamId: Long): OperationResult<Pair<Int, Boolean>>
    fun writeOwnedTrackVolume(
        sessionId: String,
        expectedRevision: Long,
        streamId: Long,
        gainPercent: Int?,
        muted: Boolean?
    ): OperationResult<Pair<Int, Boolean>>
    fun requestOwnedTrackRoute(
        sessionId: String,
        expectedRevision: Long,
        streamId: Long,
        requestId: String,
        targetKey: String,
        onRouted: (RoutedDeviceReadback) -> Unit
    ): OperationResult<Unit>
    fun cleanupSessionResources(sessionId: String)
}

/**
 * Single SRAP v1.0 server-side connection state machine.
 * Enforces framing, hello negotiation, mutual-TLS admission, time-bounded pairing,
 * capability revision & lease re-verification, strict 3-scope volume separation,
 * pending->audio.routed confirmation, idempotency within same session, and revocation cleanup.
 */
internal class SrapServerConnection(
    private val input: InputStream,
    private val output: OutputStream,
    private val closeTransport: () -> Unit,
    private val androidSpkiSha256Bytes: ByteArray,
    private val peerCertSpkiSha256Upper: String?,
    private val appVersion: String,
    private val peers: TrustedPeerRegistry,
    private val pairingWindow: PairingWindowController,
    private val bridge: SrapOperationBridge,
    private val eventExecutor: java.util.concurrent.Executor,
    private val receiverActive: () -> Boolean,
    private val onPeerForgotten: (String) -> Unit,
    private val aliases: SrapAliasBinding? = null,
    private val onEnding: () -> Unit = {},
    private val onPairingOnly: (Long) -> Unit = {},
    private val onAuthenticated: (sessionId: String, peer: TrustedPeer) -> Unit = { _, _ -> },
    private val onClosed: (sessionId: String?, peerFp: String?) -> Unit = { _, _ -> },
    private val pcListening: PcAudioListening? = null,
    private val registerMediaTicket: ((MediaAttachTicket) -> Unit)? = null,
    private val revokeMediaTickets: ((sessionId: String, streamId: Long) -> Unit)? = null,
    private val consumeMediaTicket: ((token: String, peerFingerprint: String) -> MediaAttachTicket?)? = null,
    private val onMediaAttached: () -> Unit = {}
) : Closeable {

    private enum class Phase { AWAITING_HELLO, PAIRING_ONLY, AUTHENTICATED, CLOSED }

    private val sendLock = Any()
    private val writeDeadline = SrapWriteDeadline(closeTransport)
    private val stateLock = Any()
    private val capabilityGate = Any()
    private val notices = SrapPeerNotices(eventExecutor, ::pushCapabilities, ::sendMediaChanged, ::close)
    private val mediaRequests = SrapMediaRequests(bridge)
    private val capture = SrapCapture(bridge, eventExecutor, ::allocateEvenStream, {
        receiverActive() && sessionId != null && hasCurrentTrust()
    }, ::sendData) { id, error -> sendEvent(sessionId, "stream.canceled",
        mapOf("streamId" to StrictJson.num(id), "error" to StrictJson.str(error.wireId))) }
    private val display = SrapDisplay(
        bridge = bridge,
        current = { receiverActive() && synchronized(stateLock) { phase == Phase.AUTHENTICATED } && hasCurrentTrust() },
        allocate = ::allocateEvenStream,
        send = ::sendData,
        sendFrameEvent = { streamId, seq, size, ptsUs, config, key ->
            sendEvent(
                session = sessionId,
                name = "display.frame",
                extra = mapOf(
                    "streamId" to StrictJson.num(streamId),
                    "seq" to StrictJson.num(seq),
                    "size" to StrictJson.num(size),
                    "ptsUs" to StrictJson.num(ptsUs),
                    "config" to StrictJson.bool(config),
                    "key" to StrictJson.bool(key)
                )
            )
        },
        onStopped = { stoppedDisplayId, notifyClient ->
            remoteInput.onDisplayStopped(stoppedDisplayId)
            if (notifyClient) {
                sendEvent(
                    session = sessionId,
                    name = "stream.canceled",
                    extra = mapOf(
                        "streamId" to StrictJson.num(stoppedDisplayId),
                        "error" to StrictJson.str(ProtocolError.PERMISSION_LOST.wireId)
                    )
                )
            }
        },
        registerMediaTicket = registerMediaTicket,
        revokeMediaTickets = revokeMediaTickets
    )
    private val remoteInput: SrapRemoteInput = SrapRemoteInput(
        bridge = bridge,
        current = { receiverActive() && synchronized(stateLock) { phase == Phase.AUTHENTICATED } && hasCurrentTrust() },
        activeDisplayStreamId = { display.activeStreamId() },
        isStreamIdReserved = { id -> synchronized(stateLock) { ownedStreamLeases.containsKey(id) || pcmInputs.containsKey(id) } },
        onRevoked = { inputId, reason ->
            sendEvent(
                session = sessionId,
                name = "display.input.state",
                extra = mapOf(
                    "streamId" to StrictJson.num(inputId),
                    "state" to StrictJson.str("revoked"),
                    "reason" to StrictJson.str(reason)
                )
            )
        }
    )
    private var eventSeq = 0L
    private var phase = Phase.AWAITING_HELLO
    private var negotiatedMinor = 0
    @Volatile var sessionId: String? = null
        private set
    @Volatile var peerFingerprint: String? = peerCertSpkiSha256Upper
        private set
    @Volatile private var trustedPeer: TrustedPeer? = null
    fun hasCurrentTrust(): Boolean = trustedPeer?.let {
        peers.findByFingerprint(it.fingerprintSha256)?.pairedAtMs == it.pairedAtMs
    } == true

    private var activeChallengeInviteId: ByteArray? = null
    private var activeChallengeBytes: ByteArray? = null
    private var pairingAdmissionInvite: SrapPairingInvite? = null
    private var nearby: SrapNearbyPairing? = null
    private val ownedStreamLeases = LinkedHashMap<Long, OperationLease>()
    private val pcmInputs = HashMap<Long, SrapPcmInput>()
    private val pcAudioStreams = HashMap<Long, String>()
    private val stoppingPcAudio = HashSet<Long>()
    private val remainingPcAudioCredits = LinkedHashMap<Long, Int>()
    private var lastEvenStream = 0L

    private fun allocateEvenStream(): Long = synchronized(stateLock) {
        check(phase == Phase.AUTHENTICATED && lastEvenStream < 0xfffffffeL)
        lastEvenStream += 2
        lastEvenStream
    }

    private fun sendData(id: Long, bytes: ByteArray): Boolean = synchronized(sendLock) {
        if (!receiverActive() || !hasCurrentTrust() ||
            synchronized(stateLock) { phase != Phase.AUTHENTICATED }) return@synchronized false
        writeDeadline.write { SrapCodec.writeFrame(output, SrapFrame(SrapFrameType.DATA, id, bytes)) }
    }
    private val pendingRequests = HashSet<String>()
    private data class Receipt(val params: JsonObject, val result: JsonObject)
    private val idempotencyCache = LinkedHashMap<String, Receipt>()
    private var lastIdempotencyGeneration = -1L
    private var lastSentCapabilityRevision = -1L
    fun run() {
        try {
            while (true) {
                synchronized(stateLock) {
                    if (phase == Phase.CLOSED) return
                }
                val frame = try {
                    SrapCodec.readFrame(input)
                } catch (_: EOFException) {
                    return
                } catch (_: IOException) {
                    return
                } catch (e: SrapProtocolException) {
                    sendSessionError(ProtocolError.INVALID_ARGUMENT, e.message)
                    return
                } ?: return

                if (!receiverActive() || !handleFrame(frame)) return
            }
        } finally {
            close()
        }
    }

    fun queueCapabilities(snapshot: PermissionSnapshot) {
        if (sessionId != null) notices.capabilitiesChanged(snapshot)
    }

    fun mediaChanged() {
        if (sessionId != null && mediaRequests.isWatching()) notices.mediaChanged()
    }

    private fun sendMediaChanged() {
        val sid = sessionId ?: return
        if (mediaRequests.isWatching()) sendEvent(sid, "media.changed")
    }

    fun notifyCaptureTargetsChanged(selection: CaptureTargetSelection) {
        val sid = sessionId ?: return
        val live = synchronized(stateLock) { phase == Phase.AUTHENTICATED }
        if (!live || !receiverActive() || !hasCurrentTrust()) return
        sendEvent(
            sid,
            "audio.capture.targets.changed",
            mapOf(
                "mode" to StrictJson.str(if (selection.deviceMedia) CaptureTargetSelection.MODE_DEVICE else CaptureTargetSelection.MODE_APPS),
                "appKeys" to StrictJson.arr(selection.appKeys.map(StrictJson::str))
            )
        )
    }

    fun notifySharingRequestState(kind: String, state: String, reason: String? = null) {
        val sid = sessionId ?: return
        val live = synchronized(stateLock) { phase == Phase.AUTHENTICATED }
        if (!live || !receiverActive() || !hasCurrentTrust()) return
        val fields = linkedMapOf<String, JsonValue>(
            "kind" to StrictJson.str(kind),
            "state" to StrictJson.str(state)
        )
        if (!reason.isNullOrBlank()) fields["reason"] = StrictJson.str(reason)
        sendEvent(sid, "sharing.request.state", fields)
    }

    fun notifyCaptureSilenced(silenced: Boolean) {
        val sid = sessionId ?: return
        val live = synchronized(stateLock) { phase == Phase.AUTHENTICATED }
        if (!live || !receiverActive() || !hasCurrentTrust()) return
        sendEvent(sid, "audio.capture.silenced", mapOf("silenced" to StrictJson.bool(silenced)))
    }

    fun notifyRemoteInputState(streamId: Long, state: String, engine: String?, reason: String? = null) {
        val sid = sessionId ?: return
        val live = synchronized(stateLock) { phase == Phase.AUTHENTICATED }
        if (!live || !receiverActive() || !hasCurrentTrust()) return
        val extra = linkedMapOf<String, JsonValue>(
            "streamId" to StrictJson.num(streamId),
            "state" to StrictJson.str(state)
        )
        if (!engine.isNullOrBlank()) extra["engine"] = StrictJson.str(engine)
        if (!reason.isNullOrBlank()) extra["reason"] = StrictJson.str(reason)
        sendEvent(sid, "display.input.state", extra)
    }

    fun notifyDisplayGeometry(displayWidth: Int, displayHeight: Int, rotation: Int) {
        val sid = sessionId ?: return
        val live = synchronized(stateLock) { phase == Phase.AUTHENTICATED }
        if (!live || !receiverActive() || !hasCurrentTrust()) return
        val streamId = display.activeStreamId() ?: return
        sendEvent(
            sid,
            "display.geometry",
            mapOf(
                "streamId" to StrictJson.num(streamId),
                "displayWidth" to StrictJson.num(displayWidth),
                "displayHeight" to StrictJson.num(displayHeight),
                "rotation" to StrictJson.num(rotation)
            )
        )
    }

    fun pushCapabilities(snapshot: PermissionSnapshot) { synchronized(capabilityGate) { publishCapabilities(snapshot) } }

    private fun publishCapabilities(snapshot: PermissionSnapshot) {
        val sid: String
        val cancelledStreams = ArrayList<Long>()
        synchronized(stateLock) {
            if (phase != Phase.AUTHENTICATED) return
            sid = sessionId ?: return
            if (snapshot.capabilityRevision <= lastSentCapabilityRevision) return
            lastSentCapabilityRevision = snapshot.capabilityRevision
            idempotencyCache.clear()
            lastIdempotencyGeneration = snapshot.generation
            val it = ownedStreamLeases.entries.iterator()
            while (it.hasNext()) {
                val (streamId, lease) = it.next()
                if (!lease.isValidFor(snapshot, requireExactCapabilityRevision = false)) {
                    cancelledStreams += streamId
                    pcmInputs.remove(streamId)?.close()
                    it.remove()
                }
            }
        }
        val play = snapshot.entry(Capability.PLAY_AUDIO)
        if (play.status != CapabilityStatus.AVAILABLE || play.limits["pcm"] != SrapPcmInput.FORMAT) {
            pcListening?.grant(sid, peerFingerprint.orEmpty())?.let {
                pcListening.end(sid, it, PcListenPhase.FAILED)
            }
        }
        capture.revalidate()
        display.revalidate()
        remoteInput.revalidate(snapshot)
        mediaRequests.update(snapshot)
        aliases?.revalidate(sid)
        for (streamId in cancelledStreams) {
            endPcAudioStream(sid, streamId, PcListenPhase.FAILED)
            bridge.stopOwnedPlayback(sid, streamId)
        }
        sendControl(SrapControlEnvelope(type = "capabilities", session = sid, body = capabilitiesBody(snapshot)))
        for (streamId in cancelledStreams) {
            sendEvent(
                session = sid,
                name = "stream.canceled",
                extra = mapOf(
                    "streamId" to StrictJson.num(streamId),
                    "error" to StrictJson.str(ProtocolError.PERMISSION_LOST.wireId),
                    "reason" to StrictJson.str("lease_invalidated")
                )
            )
        }
    }

    fun endSession(error: ProtocolError, reason: String) {
        sessionId?.let { aliases?.cancel(it, reason = error) }
        try {
            if (sessionId != null) {
                onEnding()
                sendSessionError(error, reason, session = sessionId)
            }
        } finally { close() }
    }

    private fun handleFrame(frame: SrapFrame): Boolean {
        val currentPhase = synchronized(stateLock) { phase }
        if (frame.type == SrapFrameType.DATA) {
            if (currentPhase != Phase.AUTHENTICATED) {
                sendSessionError(ProtocolError.NOT_PAIRED, "data_before_auth")
                return false
            }
            val current = bridge.currentPermissionSnapshot()
            val authorized = hasCurrentTrust()
            val handledInput = if (authorized) remoteInput.handleData(frame.streamId, frame.payload, current) else null
            if (handledInput != null) {
                if (!handledInput) {
                    sendSessionError(ProtocolError.INVALID_ARGUMENT, "invalid_input_frame", session = sessionId)
                    return false
                }
                return true
            }
            val accepted = synchronized(stateLock) {
                val remaining = remainingPcAudioCredits[frame.streamId]
                if (authorized && phase == Phase.AUTHENTICATED && remaining != null && remaining > 0) {
                    if (remaining == 1) remainingPcAudioCredits.remove(frame.streamId)
                    else remainingPcAudioCredits[frame.streamId] = remaining - 1
                    return true
                }
                authorized && phase == Phase.AUTHENTICATED &&
                    ownedStreamLeases[frame.streamId]?.isValidFor(current, requireExactCapabilityRevision = false) == true &&
                    pcmInputs[frame.streamId]?.receive(frame.payload) == true
            }
            if (!accepted) {
                sendSessionError(ProtocolError.INVALID_ARGUMENT, "invalid_data_stream", session = sessionId)
                return false
            }
            return true
        }

        val env = try {
            SrapCodec.parseControl(frame)
        } catch (e: SrapProtocolException) {
            sendSessionError(ProtocolError.INVALID_ARGUMENT, e.message, session = sessionId)
            return false
        }

        return when (currentPhase) {
            Phase.AWAITING_HELLO -> handleHello(env)
            Phase.PAIRING_ONLY -> handlePairingMessage(env)
            Phase.AUTHENTICATED -> handleAuthenticatedMessage(env)
            Phase.CLOSED -> false
        }
    }

    private fun handleMediaAttach(env: SrapControlEnvelope): Boolean {
        val peerFp = peerCertSpkiSha256Upper
        val consumer = consumeMediaTicket
        if (peerFp == null || consumer == null) {
            sendSessionError(ProtocolError.NOT_PAIRED, "media_attach_unauthenticated")
            return false
        }
        val token = try {
            val proto = SrapCodec.requiredText(env.body, "protocol")
            val major = SrapCodec.requiredLong(env.body, "major")
            val tok = SrapCodec.requiredText(env.body, "token")
            if (proto != SrapCodec.PROTOCOL_NAME || major != SrapCodec.MAJOR.toLong() || tok.length != 64 ||
                !tok.all { it in '0'..'9' || it in 'a'..'f' }
            ) {
                sendSessionError(ProtocolError.INVALID_ARGUMENT, "invalid_media_attach")
                return false
            }
            tok
        } catch (_: SrapProtocolException) {
            sendSessionError(ProtocolError.INVALID_ARGUMENT, "invalid_media_attach")
            return false
        }
        val ticket = consumer(token, peerFp)
        if (ticket == null) {
            sendControl(
                SrapControlEnvelope(
                    type = "media.attached",
                    id = env.id,
                    body = errorResponseBody(ProtocolError.STALE_SESSION, "invalid_media_token")
                )
            )
            return false
        }
        try {
            onMediaAttached()
        } catch (_: IOException) {
            return false
        }
        val acked = sendControl(
            SrapControlEnvelope(
                type = "media.attached",
                id = env.id,
                body = StrictJson.obj(
                    "status" to StrictJson.str("done"),
                    "streamId" to StrictJson.num(ticket.streamId)
                )
            )
        )
        if (!acked) return false
        ticket.runStream(output, closeTransport)
        return false
    }

    private fun handleHello(env: SrapControlEnvelope): Boolean {
        if (env.type == "media.attach" && env.session == null) {
            return handleMediaAttach(env)
        }
        if (env.type != "hello" || env.session != null) {
            sendSessionError(ProtocolError.INVALID_ARGUMENT, "expected_hello_first")
            return false
        }
        val peerHello = try {
            SrapCodec.parseHello(env.body)
        } catch (e: SrapProtocolException) {
            sendSessionError(ProtocolError.INVALID_ARGUMENT, e.message)
            return false
        }
        val minor = SrapCodec.negotiateMinor(peerHello)
        if (minor == null) {
            sendEvent(
                session = null,
                name = "session.error",
                extra = mapOf("error" to StrictJson.str(ProtocolError.VERSION_MISMATCH.wireId))
            )
            return false
        }
        negotiatedMinor = minor
        val hello = SrapControlEnvelope(type = "hello", id = env.id, body = SrapCodec.encodeHello(appVersion = appVersion))
        if (!sendControl(hello)) return false

        val peer = peerCertSpkiSha256Upper?.let { peers.findByFingerprint(it) }
        if (peer != null) {
            val sid = SrapCrypto.randomSessionId()
            synchronized(capabilityGate) {
                synchronized(stateLock) {
                    if (phase == Phase.CLOSED) return false
                    phase = Phase.AUTHENTICATED
                    sessionId = sid
                    trustedPeer = peer
                    peerFingerprint = peer.fingerprintSha256
                }
                onAuthenticated(sid, peer)
                synchronized(stateLock) { if (phase == Phase.CLOSED) return false }
                val snapshot = bridge.currentPermissionSnapshot()
                synchronized(stateLock) {
                    lastIdempotencyGeneration = snapshot.generation
                    lastSentCapabilityRevision = snapshot.capabilityRevision
                }
                if (!sendControl(SrapControlEnvelope(type = "capabilities", session = sid, body = capabilitiesBody(snapshot)))) return false
            }
            runCatching { peers.touchLastConnected(peer.fingerprintSha256, System.currentTimeMillis()) }
            return true
        }

        val admissionInvite = pairingWindow.currentInvite()
        if (admissionInvite != null || pairingWindow.hasActiveReceiptRecovery()) {
            synchronized(stateLock) {
                if (phase == Phase.CLOSED) return false
                phase = Phase.PAIRING_ONLY
                pairingAdmissionInvite = admissionInvite
            }
            val remaining = admissionInvite?.let { it.expiresAtMs - System.currentTimeMillis() }
                ?: PairingWindowController.RECEIPT_RECOVERY_TTL_MS
            onPairingOnly(remaining.coerceIn(1L, PairingWindowController.DEFAULT_WINDOW_TTL_MS))
            return true
        }

        sendSessionError(ProtocolError.NOT_PAIRED, "pairing_window_closed")
        return false
    }

    private fun handlePairingMessage(env: SrapControlEnvelope): Boolean {
        if (env.session != null) {
            sendSessionError(ProtocolError.INVALID_ARGUMENT, "unexpected_session_during_pairing")
            return false
        }
        val reqId = env.id ?: run {
            sendSessionError(ProtocolError.INVALID_ARGUMENT, "missing_pairing_request_id")
            return false
        }
        nearby?.let { return it.receive(env.type, reqId, env.body) }
        if (env.type.startsWith("pair.nearby.")) {
            val invite = pairingAdmissionInvite
            if (env.type != "pair.nearby.begin" || activeChallengeInviteId != null || invite == null ||
                peerCertSpkiSha256Upper != null) {
                sendPairError(reqId, ProtocolError.NOT_PAIRED, "nearby_pairing_unavailable")
                return false
            }
            val exchange = synchronized(stateLock) {
                if (phase != Phase.PAIRING_ONLY) return false
                SrapNearbyPairing(pairingWindow, invite, androidSpkiSha256Bytes, negotiatedMinor, peers,
                    eventExecutor, receiverActive, ::sendControl, ::sendPairError, closeTransport).also { nearby = it }
            }
            return exchange.receive(env.type, reqId, env.body)
        }
        return when (env.type) {
            "pair.begin" -> handlePairBegin(reqId, env.body)
            "pair.prove" -> handlePairProve(reqId, env.body)
            else -> {
                sendSessionError(ProtocolError.NOT_PAIRED, "disallowed_message_during_pairing:${env.type}")
                false
            }
        }
    }

    private fun handlePairBegin(reqId: String, body: JsonObject): Boolean {
        if (activeChallengeInviteId != null) {
            sendPairError(reqId, ProtocolError.INVALID_ARGUMENT, "pair_begin_already_used")
            return false
        }
        val inviteIdB64 = try {
            SrapCodec.requiredText(body, "inviteId", 64)
        } catch (e: SrapProtocolException) {
            sendPairError(reqId, ProtocolError.INVALID_ARGUMENT, e.message)
            return false
        }
        val inviteIdBytes = try {
            SrapCrypto.base64UrlDecodeNoPad(inviteIdB64)
        } catch (e: SrapProtocolException) {
            sendPairError(reqId, ProtocolError.INVALID_ARGUMENT, e.message)
            return false
        }
        if (inviteIdBytes.size != 16) {
            sendPairError(reqId, ProtocolError.INVALID_ARGUMENT, "invalid_invite_id_size")
            return false
        }
        val challenge = pairingWindow.issueChallengeForBegin(inviteIdBytes)
        if (challenge == null) {
            pairingWindow.recordFailureAndCheckBurned(pairingAdmissionInvite)
            sendPairError(reqId, ProtocolError.NOT_PAIRED, "invite_expired_or_unknown")
            return false
        }
        activeChallengeInviteId = inviteIdBytes
        activeChallengeBytes = challenge
        sendControl(
            SrapControlEnvelope(
                type = "pair.challenge",
                id = reqId,
                body = StrictJson.obj(
                    "inviteId" to StrictJson.str(inviteIdB64),
                    "challenge" to StrictJson.str(SrapCrypto.base64UrlEncodeNoPad(challenge))
                )
            )
        )
        return true
    }

    private fun handlePairProve(reqId: String, body: JsonObject): Boolean {
        val expectedInviteId = activeChallengeInviteId
        val challenge = activeChallengeBytes
        if (expectedInviteId == null || challenge == null) {
            sendPairError(reqId, ProtocolError.INVALID_ARGUMENT, "missing_pair_begin")
            return false
        }
        activeChallengeInviteId = null
        activeChallengeBytes = null

        val inviteIdB64: String
        val secretB64: String
        val pubKeyB64: String
        val sigB64: String
        val displayName: String
        try {
            inviteIdB64 = SrapCodec.requiredText(body, "inviteId", 64)
            secretB64 = SrapCodec.requiredText(body, "secret", 128)
            pubKeyB64 = SrapCodec.requiredText(body, "publicKey", 512)
            sigB64 = SrapCodec.requiredText(body, "signature", 512)
            displayName = SrapCodec.requiredText(body, "displayName", 64).trim()
            if (displayName.isEmpty()) throw SrapProtocolException("Empty displayName")
        } catch (e: SrapProtocolException) {
            pairingWindow.recordFailureAndCheckBurned(pairingAdmissionInvite)
            sendPairError(reqId, ProtocolError.INVALID_ARGUMENT, e.message)
            return false
        }

        val inviteIdBytes: ByteArray
        val secretBytes: ByteArray
        val pubKeyDer: ByteArray
        val sigDer: ByteArray
        try {
            inviteIdBytes = SrapCrypto.base64UrlDecodeNoPad(inviteIdB64)
            secretBytes = SrapCrypto.base64UrlDecodeNoPad(secretB64)
            pubKeyDer = SrapCrypto.base64UrlDecodeNoPad(pubKeyB64)
            sigDer = SrapCrypto.base64UrlDecodeNoPad(sigB64)
            SrapCrypto.parseEcP256Spki(pubKeyDer)
        } catch (e: SrapProtocolException) {
            pairingWindow.recordFailureAndCheckBurned(pairingAdmissionInvite)
            sendPairError(reqId, ProtocolError.INVALID_ARGUMENT, e.message)
            return false
        }

        if (!SrapCrypto.constantTimeEquals(inviteIdBytes, expectedInviteId)) {
            pairingWindow.recordFailureAndCheckBurned(pairingAdmissionInvite)
            sendPairError(reqId, ProtocolError.INVALID_ARGUMENT, "invite_id_mismatch")
            return false
        }

        val windowsSpkiSha256 = SrapCrypto.sha256(pubKeyDer)
        val windowsFpUpper = SrapCrypto.toHexUpper(windowsSpkiSha256)

        // If the client presented a TLS certificate, its SPKI must match pair.prove.publicKey.
        if (peerCertSpkiSha256Upper != null && peerCertSpkiSha256Upper != windowsFpUpper) {
            pairingWindow.recordFailureAndCheckBurned(pairingAdmissionInvite)
            sendPairError(reqId, ProtocolError.IDENTITY_CONFLICT, "tls_cert_key_mismatch")
            return false
        }

        // Receipt recovery path: allow recovering lost ACK without re-consuming an invite.
        if (pairingWindow.checkReceiptRecovery(inviteIdB64, windowsFpUpper, secretBytes, sigDer)) {
            sendControl(
                SrapControlEnvelope(
                    type = "pair.result",
                    id = reqId,
                    body = StrictJson.obj("status" to StrictJson.str("done"))
                )
            )
            return false
        }

        val activeInvite = pairingWindow.currentInvite()
        if (activeInvite == null || !SrapCrypto.constantTimeEquals(activeInvite.inviteId, inviteIdBytes)) {
            pairingWindow.recordFailureAndCheckBurned(pairingAdmissionInvite)
            sendPairError(reqId, ProtocolError.TIMEOUT, "invite_expired")
            return false
        }

        if (!SrapCrypto.constantTimeEquals(activeInvite.secret, secretBytes)) {
            val burned = pairingWindow.recordFailureAndCheckBurned(pairingAdmissionInvite)
            sendPairError(
                reqId,
                ProtocolError.PERMISSION_REQUIRED,
                if (burned) "invite_locked_max_attempts" else "invalid_secret"
            )
            return false
        }

        val transcript = SrapCrypto.buildPairingTranscript(
            inviteId = inviteIdBytes,
            challenge = challenge,
            androidSpkiSha256 = androidSpkiSha256Bytes,
            windowsSpkiSha256 = windowsSpkiSha256,
            major = SrapCodec.MAJOR,
            minor = negotiatedMinor
        )
        if (!SrapCrypto.verifyEcdsaP256Sha256(pubKeyDer, transcript, sigDer)) {
            val burned = pairingWindow.recordFailureAndCheckBurned(pairingAdmissionInvite)
            sendPairError(
                reqId,
                ProtocolError.PERMISSION_REQUIRED,
                if (burned) "invite_locked_max_attempts" else "invalid_signature"
            )
            return false
        }

        // Wait for explicit local Android confirmation before persisting trust.
        val pendingReq = PendingPairingRequest(
            inviteIdB64 = inviteIdB64,
            peerFingerprintSha256 = windowsFpUpper,
            displayName = displayName,
            publicKeyDerB64 = pubKeyB64
        )
        val remainingMs = (activeInvite.expiresAtMs - System.currentTimeMillis()).coerceAtLeast(1_000L)
        val decision = pairingWindow.awaitLocalConfirmation(pendingReq, remainingMs) {
            sendControl(
                SrapControlEnvelope(
                    type = "pair.result",
                    id = reqId,
                    body = StrictJson.obj("status" to StrictJson.str("pending"))
                )
            )
        }
        when (decision) {
            true -> {
                val now = System.currentTimeMillis()
                val confirmed = try {
                    pairingWindow.saveConfirmedAndBurnInvite(pendingReq, secretBytes, challenge, sigDer) {
                        peers.savePeer(TrustedPeer(
                        fingerprintSha256 = windowsFpUpper,
                        displayName = displayName,
                        publicKeyDerB64 = pubKeyB64,
                        pairedAtMs = now,
                        lastConnectedAtMs = now
                        ))
                    }
                } catch (_: Exception) {
                    sendPairError(reqId, ProtocolError.IO_FAILURE, "trust_store_write_failed")
                    return false
                } finally {
                    pairingWindow.releasePending(pendingReq)
                }
                if (!confirmed) {
                    sendPairError(reqId, ProtocolError.CANCELED, "pairing_window_closed")
                    return false
                }
                sendControl(
                    SrapControlEnvelope(
                        type = "pair.result",
                        id = reqId,
                        body = StrictJson.obj("status" to StrictJson.str("done"))
                    )
                )
            }
            false -> sendPairError(reqId, ProtocolError.CANCELED, "user_rejected_pairing")
            null -> sendPairError(reqId, ProtocolError.TIMEOUT, "confirmation_timeout_or_busy")
        }
        // Operational sessions always establish over Mutual TLS after pairing completes.
        return false
    }

    private fun handleAuthenticatedMessage(env: SrapControlEnvelope): Boolean {
        val sid = sessionId
        if (sid == null || env.session != sid) {
            sendSessionError(ProtocolError.STALE_SESSION, "session_mismatch", session = sid)
            return false
        }
        // Re-verify peer has not been revoked.
        if (!hasCurrentTrust()) {
            sendSessionError(ProtocolError.PERMISSION_LOST, "peer_revoked", session = sid)
            return false
        }

        return when (env.type) {
            "request" -> {
                val reqId = env.id
                if (reqId == null) {
                    sendSessionError(ProtocolError.INVALID_ARGUMENT, "missing_request_id", session = sid)
                    return false
                }
                dispatchRequest(sid, reqId, env.body)
                true
            }
            "cancel" -> {
                handleCancel(sid, env.id, env.body)
                true
            }
            else -> {
                sendSessionError(ProtocolError.INVALID_ARGUMENT, "unexpected_message_type:${env.type}", session = sid)
                false
            }
        }
    }

    private fun dispatchRequest(sid: String, reqId: String, body: JsonObject) {
        val op: String
        val expectedCapRev: Long
        val params: JsonObject
        val idempotencyKey: String?
        try {
            op = SrapCodec.requiredText(body, "op")
            expectedCapRev = SrapCodec.requiredLong(body, "capabilityRevision")
            if (expectedCapRev < 0L) throw SrapProtocolException("Negative capabilityRevision")
            params = SrapCodec.requiredObject(body, "params")
            idempotencyKey = SrapCodec.optionalText(body, "idempotencyKey")
        } catch (e: SrapProtocolException) {
            sendResponseError(sid, reqId, ProtocolError.INVALID_ARGUMENT, e.message)
            return
        }

        val snapshot = bridge.currentPermissionSnapshot()
        if (op != "display.credit" && op != "display.input.close" && expectedCapRev != snapshot.capabilityRevision) {
            pushCapabilities(snapshot)
            sendResponseError(sid, reqId, ProtocolError.STALE_SESSION, "capability_revision_mismatch")
            return
        }
        if (idempotencyKey != null && (idempotencyKey.length !in 1..128 || idempotencyKey.any { it.code !in 33..126 })) {
            sendResponseError(sid, reqId, ProtocolError.INVALID_ARGUMENT, "invalid_idempotency_key")
            return
        }
        if (op == Capability.FORGET_SELF.wireId) {
            val peer = trustedPeer ?: return
            val lease = snapshot.acquireLease(Capability.FORGET_SELF, "current_peer", expectedCapRev)
            when {
                params.fields.isNotEmpty() || idempotencyKey != null ->
                    sendResponseError(sid, reqId, ProtocolError.INVALID_ARGUMENT)
                lease is OperationResult.Failure -> sendResponseError(sid, reqId, lease.error)
                else -> {
                    val removed = try { peers.removePeer(peer.fingerprintSha256, peer.pairedAtMs) } catch (_: Exception) {
                        sendResponseError(sid, reqId, ProtocolError.IO_FAILURE, "trust_store_write_failed")
                        return
                    }
                    if (!removed) { sendResponseError(sid, reqId, ProtocolError.STALE_SESSION); return }
                    try {
                        pairingWindow.clearReceiptForPeer(peer.fingerprintSha256)
                        sendControl(SrapControlEnvelope("response", doneResponseBody(StrictJson.obj(
                            "forgotten" to StrictJson.bool(true))), id = reqId, session = sid))
                    } finally {
                        try { onPeerForgotten(peer.fingerprintSha256) } finally { close() }
                    }
                }
            }
            return
        }
        if (op == "display.start" || op == "display.next" || op == "display.credit" || op == "display.sync" ||
            op == "display.recover" || op == "display.timing" || op == "display.preset" || op == "display.clipboard") {
            if (idempotencyKey != null) { sendResponseError(sid, reqId, ProtocolError.INVALID_ARGUMENT); return }
            fun reply(result: OperationResult<JsonObject>) {
                val body = when (result) {
                    is OperationResult.Done -> doneResponseBody(result.value)
                    is OperationResult.Failure -> failureToBody(result)
                    is OperationResult.Pending -> errorResponseBody(ProtocolError.IO_FAILURE)
                }
                sendControl(SrapControlEnvelope("response", body, id = reqId, session = sid))
            }
            try {
                when (op) {
                    "display.next" -> display.next(reqId, params, ::reply)
                    "display.credit" -> reply(display.credit(params))
                    "display.sync" -> reply(display.sync(params))
                    "display.recover", "display.timing", "display.preset", "display.clipboard" ->
                        reply(display.control(op, params, expectedCapRev, capture::timing))
                    else -> reply(display.open(sid, peerFingerprint.orEmpty(), expectedCapRev, params, reqId))
                }
            } catch (_: SrapProtocolException) { sendResponseError(sid, reqId, ProtocolError.INVALID_ARGUMENT) }
            return
        }
        if (op == "display.input.open" || op == "display.input.close" || op == "display.input.prompt") {
            if (idempotencyKey != null) { sendResponseError(sid, reqId, ProtocolError.INVALID_ARGUMENT); return }
            val result: OperationResult<JsonObject> = try {
                when (op) {
                    "display.input.open" -> remoteInput.open(sid, peerFingerprint.orEmpty(), expectedCapRev, params)
                    "display.input.close" -> {
                        if (params.fields.size != 1) OperationResult.Failure(ProtocolError.INVALID_ARGUMENT)
                        else {
                            val inputId = SrapCodec.requiredLong(params, "inputStreamId")
                            OperationResult.Done(
                                StrictJson.obj(
                                    "inputStreamId" to StrictJson.num(inputId),
                                    "stopped" to StrictJson.bool(remoteInput.stop(inputId))
                                )
                            )
                        }
                    }
                    else -> {
                        if (params.fields.isNotEmpty()) OperationResult.Failure(ProtocolError.INVALID_ARGUMENT)
                        else when (val promptRes = bridge.promptRemoteInput(sid, peerFingerprint.orEmpty(), expectedCapRev)) {
                            is OperationResult.Done -> OperationResult.Done(StrictJson.obj("state" to StrictJson.str(promptRes.value)))
                            is OperationResult.Failure -> promptRes
                            is OperationResult.Pending -> OperationResult.Failure(ProtocolError.IO_FAILURE)
                        }
                    }
                }
            } catch (_: SrapProtocolException) { OperationResult.Failure(ProtocolError.INVALID_ARGUMENT) }
            val body = when (result) {
                is OperationResult.Done -> doneResponseBody(result.value)
                is OperationResult.Failure -> failureToBody(result)
                is OperationResult.Pending -> errorResponseBody(ProtocolError.IO_FAILURE)
            }
            sendControl(SrapControlEnvelope("response", body, id = reqId, session = sid))
            return
        }
        if (op == "alias.bind.begin") {
            if (idempotencyKey != null) {
                sendResponseError(sid, reqId, ProtocolError.INVALID_ARGUMENT, "alias_replay_not_supported")
                return
            }
            beginAlias(sid, reqId, params, snapshot, expectedCapRev)
            return
        }
        if (op == "media.get" || op == "media.control" || op == "media.unwatch") {
            if (idempotencyKey != null) {
                sendResponseError(sid, reqId, ProtocolError.INVALID_ARGUMENT, "media_replay_not_supported")
                return
            }
            try {
                mediaRequests.execute(sid, reqId, op, expectedCapRev, params) { result ->
                    val response = when (result) {
                        is OperationResult.Done -> doneResponseBody(result.value)
                        is OperationResult.Failure -> failureToBody(result)
                        is OperationResult.Pending -> pendingResponseBody()
                    }
                    sendControl(SrapControlEnvelope(type = "response", id = reqId, session = sid, body = response))
                }
            } catch (_: SrapProtocolException) {
                sendResponseError(sid, reqId, ProtocolError.INVALID_ARGUMENT)
            }
            return
        }
        val receiptKey = if (idempotencyKey != null && (op == "volume.set" || op == "audio.play.start" || op == "stream.stop"))
            "$op:$idempotencyKey" else null
        if (receiptKey != null) {
            val cached = synchronized(stateLock) {
                if (lastIdempotencyGeneration == snapshot.generation && lastSentCapabilityRevision == expectedCapRev)
                    idempotencyCache[receiptKey] else null
            }
            if (cached != null) {
                if (cached.params != params) sendResponseError(sid, reqId, ProtocolError.INVALID_ARGUMENT, "idempotency_key_conflict")
                else if (op == "audio.play.start" && synchronized(stateLock) {
                    (params["streamId"] as? JsonNumber)?.toLongExactOrNull() !in ownedStreamLeases.keys
                }) sendResponseError(sid, reqId, ProtocolError.STALE_SESSION, "stream_retired")
                else sendControl(SrapControlEnvelope(type = "response", id = reqId, session = sid, body = cached.result))
                return
            }
        }

        val responseBody: JsonObject? = when (op) {
            "sharing.request" -> {
                val kind = (params["kind"] as? JsonString)?.value
                val lease = snapshot.acquireLease(Capability.PROMPT_SHARING, "local_confirmation", expectedCapRev)
                val targetAllowed = snapshot.entry(Capability.PROMPT_SHARING).limits["targets"] == "1"
                val hasExtraKeys = params.fields.size > 1
                val parsedTargets: CaptureTargetSelection?
                val invalidTarget: ProtocolError?
                if (!hasExtraKeys) {
                    parsedTargets = null
                    invalidTarget = null
                } else if (kind != "audio" || params.has("uid") ||
                    params.fields.keys.any { it !in setOf("kind", "mode", "appKeys") } ||
                    !params.has("mode")
                ) {
                    parsedTargets = null
                    invalidTarget = ProtocolError.INVALID_ARGUMENT
                } else if (!targetAllowed) {
                    parsedTargets = null
                    invalidTarget = ProtocolError.UNSUPPORTED
                } else {
                    val mode = (params["mode"] as? JsonString)?.value
                    when (mode) {
                        CaptureTargetSelection.MODE_DEVICE -> {
                            val keys = if (params.has("appKeys")) CaptureTargetSelection.parseAppKeys(params["appKeys"], allowEmpty = true) else emptyList()
                            if (keys != null && keys.isEmpty()) {
                                parsedTargets = CaptureTargetSelection.DEVICE_MEDIA
                                invalidTarget = null
                            } else {
                                parsedTargets = null
                                invalidTarget = ProtocolError.INVALID_ARGUMENT
                            }
                        }
                        CaptureTargetSelection.MODE_APPS -> {
                            val keys = CaptureTargetSelection.parseAppKeys(params["appKeys"], allowEmpty = false)
                            if (keys != null) {
                                parsedTargets = CaptureTargetSelection.apps(keys)
                                invalidTarget = null
                            } else {
                                parsedTargets = null
                                invalidTarget = ProtocolError.INVALID_ARGUMENT
                            }
                        }
                        else -> {
                            parsedTargets = null
                            invalidTarget = ProtocolError.INVALID_ARGUMENT
                        }
                    }
                }
                when {
                    kind == null || kind !in setOf("screen", "audio") || idempotencyKey != null ->
                        errorResponseBody(ProtocolError.INVALID_ARGUMENT)
                    invalidTarget != null -> errorResponseBody(invalidTarget)
                    lease is OperationResult.Failure -> failureToBody(lease)
                    else -> when (val result = bridge.requestSharing(sid, peerFingerprint.orEmpty(), expectedCapRev, kind, reqId, parsedTargets)) {
                        is OperationResult.Done -> doneResponseBody(StrictJson.obj("kind" to StrictJson.str(kind),
                            "state" to StrictJson.str("awaiting_local_consent")))
                        is OperationResult.Failure -> failureToBody(result)
                        is OperationResult.Pending -> errorResponseBody(ProtocolError.IO_FAILURE)
                    }
                }
            }
            "sharing.cancel" -> {
                val kind = (params["kind"] as? JsonString)?.value
                val lease = snapshot.acquireLease(Capability.PROMPT_SHARING, "local_confirmation", expectedCapRev)
                val cancelAllowed = snapshot.entry(Capability.PROMPT_SHARING).limits["cancel"] == "1"
                when {
                    kind == null || kind !in setOf("screen", "audio") || params.fields.size != 1 || idempotencyKey != null ->
                        errorResponseBody(ProtocolError.INVALID_ARGUMENT)
                    !cancelAllowed -> errorResponseBody(ProtocolError.UNSUPPORTED)
                    lease is OperationResult.Failure -> failureToBody(lease)
                    else -> when (val result = bridge.cancelSharing(sid, peerFingerprint.orEmpty(), kind)) {
                        is OperationResult.Done -> doneResponseBody(StrictJson.obj(
                            "kind" to StrictJson.str(kind),
                            "canceled" to StrictJson.bool(result.value)
                        ))
                        is OperationResult.Failure -> failureToBody(result)
                        is OperationResult.Pending -> errorResponseBody(ProtocolError.IO_FAILURE)
                    }
                }
            }
            "audio.listen.offer", "audio.listen.request", "audio.listen.status" -> handlePcAudioState(sid, snapshot, expectedCapRev,
                op, params, idempotencyKey)
            "audio.devices.list" -> handleAudioDevicesList(snapshot, expectedCapRev)
            "catalog.list" -> handleCatalogList(snapshot, expectedCapRev)
            "catalog.icon" -> handleCatalogIcon(snapshot, expectedCapRev, params)
            "volume.get" -> handleVolumeGet(sid, snapshot, expectedCapRev, params)
            "volume.set" -> handleVolumeSet(sid, snapshot, expectedCapRev, params)
            "audio.play.start" -> handleAudioPlayStart(sid, snapshot, expectedCapRev, params)
            "stream.stop" -> handleStreamStop(sid, snapshot, expectedCapRev, params)
            "audio.route.set" -> {
                handleAudioRouteSet(sid, reqId, snapshot, expectedCapRev, params)
                null // Sends its own pending/error response
            }
            "audio.capture.start", "audio.capture.credit", "audio.capture.targets.get", "audio.capture.targets.set" -> try {
                if (idempotencyKey != null) errorResponseBody(ProtocolError.INVALID_ARGUMENT, "capture_replay_not_supported")
                else {
                    val captureResult = when (op) {
                        "audio.capture.credit" -> capture.credit(params)
                        "audio.capture.targets.get" -> capture.readTargets(sid, peerFingerprint.orEmpty(), expectedCapRev, params)
                        "audio.capture.targets.set" -> capture.updateTargets(sid, peerFingerprint.orEmpty(), expectedCapRev, params)
                        else -> capture.open(sid, peerFingerprint.orEmpty(), expectedCapRev, params)
                    }
                    when (captureResult) {
                        is OperationResult.Done -> doneResponseBody(captureResult.value)
                        is OperationResult.Failure -> failureToBody(captureResult)
                        is OperationResult.Pending -> errorResponseBody(ProtocolError.IO_FAILURE)
                    }
                }
            } catch (_: SrapProtocolException) { errorResponseBody(ProtocolError.INVALID_ARGUMENT) }
            "display.control" ->
                errorResponseBody(ProtocolError.UNSUPPORTED, "no_uid_scoped_input_display")
            else ->
                errorResponseBody(ProtocolError.INVALID_ARGUMENT, "unsupported_operation")
        }

        if (responseBody != null) {
            if (receiptKey != null && (responseBody["status"] as? JsonString)?.value == "done") {
                synchronized(stateLock) {
                    if (lastIdempotencyGeneration == snapshot.generation && lastSentCapabilityRevision == expectedCapRev) {
                        if (idempotencyCache.size >= 64) {
                            idempotencyCache.remove(idempotencyCache.keys.first())
                        }
                        idempotencyCache[receiptKey] = Receipt(params, responseBody)
                    }
                }
            }
            val envelope = SrapControlEnvelope(type = "response", id = reqId, session = sid, body = responseBody)
            if (op == "catalog.list" && SrapCodec.encodeControl(envelope).payload.size > SrapCodec.MAX_PAYLOAD) {
                // v1 has no pagination; don't report a truncated catalog as a complete result.
                sendResponseError(sid, reqId, ProtocolError.IO_FAILURE, "catalog_exceeds_frame_limit")
            } else {
                sendControl(envelope)
            }
        }
    }

    private fun beginAlias(sid: String, reqId: String, params: JsonObject, snapshot: PermissionSnapshot, expectedRev: Long) {
        val controller = aliases
        val peer = trustedPeer
        if (controller == null || peer == null) {
            sendResponseError(sid, reqId, ProtocolError.NOT_IMPLEMENTED)
            return
        }
        val result = snapshot.acquireLease(Capability.ADB_ALIAS, "paired_profile", expectedRev)
        if (result !is OperationResult.Done) {
            sendResponseError(sid, reqId, (result as OperationResult.Failure).error)
            return
        }
        val lease = result.value
        fun checkAccess(): ProtocolError? {
            val live = synchronized(stateLock) { phase == Phase.AUTHENTICATED && sessionId == sid }
            if (!live || !receiverActive()) return ProtocolError.STALE_SESSION
            if (!hasCurrentTrust()) return ProtocolError.PERMISSION_LOST
            val current = bridge.currentPermissionSnapshot()
            if (current.entry(Capability.ADB_ALIAS).status != CapabilityStatus.AVAILABLE) return ProtocolError.PERMISSION_LOST
            return if (lease.isValidFor(current)) null else ProtocolError.STALE_SESSION
        }
        val parent = SrapAliasBinding.Parent(sid, reqId, negotiatedMinor, peer, ::checkAccess,
            respond = { response ->
                val body = when (response) {
                    is OperationResult.Done -> doneResponseBody(response.value)
                    is OperationResult.Failure -> failureToBody(response)
                    is OperationResult.Pending -> errorResponseBody(ProtocolError.IO_FAILURE)
                }
                sendControl(SrapControlEnvelope("response", body, id = reqId, session = sid))
            },
            sendProof = { fields ->
                synchronized(sendLock) {
                    checkAccess() == null && sendEvent(sid, "alias.bind.proof", fields)
                }
            })
        controller.begin(parent, params)?.let { sendResponseError(sid, reqId, it) }
    }

    private fun capabilitiesBody(snapshot: PermissionSnapshot): JsonObject {
        var entries = snapshot.capabilityEntries
        val play = snapshot.entry(Capability.PLAY_AUDIO)
        if (pcListening != null && play.status == CapabilityStatus.AVAILABLE && play.limits["pcm"] == SrapPcmInput.FORMAT) {
            val limits = play.limits + ("pcListenInitiate" to "1")
            val token = pcListening.grant(sessionId.orEmpty(), peerFingerprint.orEmpty())
            entries = entries + (Capability.PLAY_AUDIO to play.copy(limits = if (token == null) limits else limits + ("pcListenRequest" to token)))
        }
        if (aliases == null && snapshot.entry(Capability.ADB_ALIAS).status == CapabilityStatus.AVAILABLE) {
            entries = entries + (Capability.ADB_ALIAS to CapabilityEntry(CapabilityStatus.NOT_IMPLEMENTED))
        }
        if (!bridge.grantsCapture(sessionId.orEmpty(), peerFingerprint.orEmpty())) {
            for (cap in listOf(Capability.CAPTURE_APP, Capability.CAPTURE_DEVICE)) {
                if (snapshot.entry(cap).status == CapabilityStatus.AVAILABLE)
                    entries = entries + (cap to CapabilityEntry(CapabilityStatus.NEEDS_AUTHORIZATION, reason = "local_playback_capture_consent"))
            }
        }
        if (snapshot.entry(Capability.MIRROR_DISPLAY).status == CapabilityStatus.AVAILABLE &&
            !bridge.grantsDisplay(sessionId.orEmpty(), peerFingerprint.orEmpty())) {
            entries = entries + (Capability.MIRROR_DISPLAY to CapabilityEntry(CapabilityStatus.NEEDS_AUTHORIZATION,
                reason = "local_screen_consent", scope = "one_projection"))
        }
        return SrapCodec.encodeCapabilitiesBody(snapshot.copy(capabilityEntries = entries))
    }

    private fun handleAudioDevicesList(snapshot: PermissionSnapshot, expectedRev: Long): JsonObject {
        val lease = snapshot.acquireLease(Capability.AUDIO_DEVICES, "local_outputs", expectedRev)
        if (lease is OperationResult.Failure) return failureToBody(lease)
        val sinks = bridge.listAudioOutputs().map { s ->
            StrictJson.obj(
                "key" to StrictJson.str(s.key),
                "kind" to StrictJson.str(s.kind.wireId),
                "id" to StrictJson.num(s.androidDeviceId),
                "type" to StrictJson.num(s.androidDeviceType),
                "name" to StrictJson.str(s.name),
                "address" to s.address?.let { StrictJson.str(it) },
                "isDefault" to StrictJson.bool(s.isDefault),
                "isFallbackProfile" to StrictJson.bool(s.isFallbackProfile)
            )
        }
        return doneResponseBody(StrictJson.obj("outputs" to StrictJson.arr(sinks)))
    }

    private fun handleCatalogList(snapshot: PermissionSnapshot, expectedRev: Long): JsonObject {
        val capScope = snapshot.entry(Capability.APP_CATALOG).scope ?: "launcher_intents"
        val lease = snapshot.acquireLease(Capability.APP_CATALOG, capScope, expectedRev)
        if (lease is OperationResult.Failure) return failureToBody(lease)
        val catalog = bridge.listAppCatalog() ?: return errorResponseBody(ProtocolError.BUSY, "catalog_loading")
        val apps = catalog.entries.map { e ->
            // External clients address apps by stable appKey (package name), never raw UID.
            StrictJson.obj(
                "appKey" to StrictJson.str(e.packageName),
                "label" to StrictJson.str(sanitizeWireLabel(e.label, 256) ?: e.packageName),
                "isSelf" to StrictJson.bool(e.isSelf)
            )
        }
        return doneResponseBody(
            StrictJson.obj(
                "visibilityScope" to StrictJson.str(catalog.visibilityScope),
                "iconFormat" to StrictJson.str("png48-v1"),
                "apps" to StrictJson.arr(apps)
            )
        )
    }

    private fun handleCatalogIcon(snapshot: PermissionSnapshot, expectedRev: Long, params: JsonObject): JsonObject {
        val scope = snapshot.entry(Capability.APP_CATALOG).scope ?: "launcher_intents"
        val lease = snapshot.acquireLease(Capability.APP_CATALOG, scope, expectedRev)
        if (lease is OperationResult.Failure) return failureToBody(lease)
        val pkg = (params["appKey"] as? JsonString)?.value?.takeIf { it.length in 1..255 && params.fields.size == 1 }
            ?: return errorResponseBody(ProtocolError.INVALID_ARGUMENT)
        val catalog = bridge.listAppCatalog()
        val app = catalog?.entries?.firstOrNull { it.packageName == pkg }
            ?: bridge.lookupAppCatalogEntry(pkg)
            ?: return if (catalog == null) errorResponseBody(ProtocolError.BUSY, "catalog_loading")
                else errorResponseBody(ProtocolError.TARGET_UNAVAILABLE)
        val png = bridge.appIconPng(app)?.takeIf { it.size in 24..16384 } ?: return errorResponseBody(ProtocolError.TARGET_UNAVAILABLE)
        val safeLabel = sanitizeWireLabel(app.label, 256) ?: pkg
        return doneResponseBody(StrictJson.obj(
            "appKey" to StrictJson.str(pkg),
            "label" to StrictJson.str(safeLabel),
            "format" to StrictJson.str("png48-v1"),
            "png" to StrictJson.str(SrapCrypto.base64UrlEncodeNoPad(png))
        ))
    }

    private fun handleVolumeGet(
        sid: String,
        snapshot: PermissionSnapshot,
        expectedRev: Long,
        params: JsonObject
    ): JsonObject {
        val scope = try {
            SrapCodec.requiredText(params, "scope")
        } catch (e: SrapProtocolException) {
            return errorResponseBody(ProtocolError.INVALID_ARGUMENT, e.message)
        }
        return when (scope) {
            "system_media" -> {
                val lease = snapshot.acquireLease(Capability.PHONE_VOLUME, "system_media", expectedRev)
                if (lease is OperationResult.Failure) return failureToBody(lease)
                val v = bridge.readSystemMediaVolume()
                doneResponseBody(volumeSystemJson(v))
            }
            "owned_track" -> {
                val lease = snapshot.acquireLease(Capability.PLAY_AUDIO, "owned_track", expectedRev)
                if (lease is OperationResult.Failure) return failureToBody(lease)
                val streamId = try {
                    SrapCodec.requiredLong(params, "streamId")
                } catch (e: SrapProtocolException) {
                    return errorResponseBody(ProtocolError.INVALID_ARGUMENT, e.message)
                }
                if (streamId <= 0L) return errorResponseBody(ProtocolError.INVALID_ARGUMENT, "invalid_stream_id")
                when (val r = bridge.readOwnedTrackVolume(sid, streamId)) {
                    is OperationResult.Done -> doneResponseBody(
                        StrictJson.obj(
                            "scope" to StrictJson.str("owned_track"),
                            "streamId" to StrictJson.num(streamId),
                            "trackGainPercent" to StrictJson.num(r.value.first),
                            "trackMuted" to StrictJson.bool(r.value.second)
                        )
                    )
                    is OperationResult.Failure -> failureToBody(r)
                    is OperationResult.Pending -> pendingResponseBody()
                }
            }
            "other_app" -> {
                if (params.has("uid")) {
                    return errorResponseBody(ProtocolError.INVALID_ARGUMENT, "external_uid_forbidden")
                }
                val appKey = try {
                    SrapCodec.requiredText(params, "appKey")
                } catch (e: SrapProtocolException) {
                    return errorResponseBody(ProtocolError.INVALID_ARGUMENT, e.message)
                }
                val lease = snapshot.acquireLease(Capability.VOLUME_OTHER_APPS, "other_app:$appKey", expectedRev)
                if (lease is OperationResult.Failure) return failureToBody(lease)
                errorResponseBody(ProtocolError.NOT_IMPLEMENTED, "stage4_other_app_volume_pending")
            }
            else -> errorResponseBody(ProtocolError.INVALID_ARGUMENT, "unknown_volume_scope")
        }
    }

    private fun handleVolumeSet(
        sid: String,
        snapshot: PermissionSnapshot,
        expectedRev: Long,
        params: JsonObject
    ): JsonObject {
        val scope = try {
            SrapCodec.requiredText(params, "scope")
        } catch (e: SrapProtocolException) {
            return errorResponseBody(ProtocolError.INVALID_ARGUMENT, e.message)
        }
        return when (scope) {
            "system_media" -> {
                val lease = snapshot.acquireLease(Capability.PHONE_VOLUME, "system_media", expectedRev)
                if (lease is OperationResult.Failure) return failureToBody(lease)
                val indexed = params.has("streamIndex")
                if (indexed == params.has("percent") || params.fields.size != 2)
                    return errorResponseBody(ProtocolError.INVALID_ARGUMENT, "one_volume_value_required")
                if (indexed && snapshot.entry(Capability.PHONE_VOLUME).limits["indexWrite"] != "1")
                    return errorResponseBody(ProtocolError.UNSUPPORTED, "index_write_unavailable")
                val value = try {
                    SrapCodec.requiredInt(params, if (indexed) "streamIndex" else "percent")
                } catch (e: SrapProtocolException) {
                    return errorResponseBody(ProtocolError.INVALID_ARGUMENT, e.message)
                }
                if (!indexed && value !in 0..100) return errorResponseBody(ProtocolError.INVALID_ARGUMENT, "percent_out_of_range")
                when (val r = if (indexed) bridge.writeSystemMediaVolumeIndex(sid, expectedRev, value)
                    else bridge.writeSystemMediaVolume(sid, expectedRev, value)) {
                    is OperationResult.Done -> doneResponseBody(volumeSystemJson(r.value))
                    is OperationResult.Failure -> failureToBody(r)
                    is OperationResult.Pending -> pendingResponseBody()
                }
            }
            "owned_track" -> {
                val lease = snapshot.acquireLease(Capability.PLAY_AUDIO, "owned_track", expectedRev)
                if (lease is OperationResult.Failure) return failureToBody(lease)
                val streamId: Long
                val gain: Int?
                val muted: Boolean?
                try {
                    streamId = SrapCodec.requiredLong(params, "streamId")
                    gain = if (params.has("trackGainPercent")) SrapCodec.requiredInt(params, "trackGainPercent") else null
                    muted = SrapCodec.optionalBool(params, "trackMuted")
                } catch (e: SrapProtocolException) {
                    return errorResponseBody(ProtocolError.INVALID_ARGUMENT, e.message)
                }
                if (streamId <= 0L || (gain == null && muted == null) || (gain != null && gain !in 0..100)) {
                    return errorResponseBody(ProtocolError.INVALID_ARGUMENT, "invalid_owned_track_volume_params")
                }
                when (val r = bridge.writeOwnedTrackVolume(sid, expectedRev, streamId, gain, muted)) {
                    is OperationResult.Done -> doneResponseBody(
                        StrictJson.obj(
                            "scope" to StrictJson.str("owned_track"),
                            "streamId" to StrictJson.num(streamId),
                            "trackGainPercent" to StrictJson.num(r.value.first),
                            "trackMuted" to StrictJson.bool(r.value.second)
                        )
                    )
                    is OperationResult.Failure -> failureToBody(r)
                    is OperationResult.Pending -> pendingResponseBody()
                }
            }
            "other_app" -> {
                if (params.has("uid")) {
                    return errorResponseBody(ProtocolError.INVALID_ARGUMENT, "external_uid_forbidden")
                }
                val appKey: String
                val percent: Int
                try {
                    appKey = SrapCodec.requiredText(params, "appKey")
                    percent = SrapCodec.requiredInt(params, "percent")
                } catch (e: SrapProtocolException) {
                    return errorResponseBody(ProtocolError.INVALID_ARGUMENT, e.message)
                }
                if (percent !in 0..100) return errorResponseBody(ProtocolError.INVALID_ARGUMENT, "percent_out_of_range")
                val lease = snapshot.acquireLease(Capability.VOLUME_OTHER_APPS, "other_app:$appKey", expectedRev)
                if (lease is OperationResult.Failure) return failureToBody(lease)
                errorResponseBody(ProtocolError.NOT_IMPLEMENTED, "stage4_other_app_volume_pending")
            }
            else -> errorResponseBody(ProtocolError.INVALID_ARGUMENT, "unknown_volume_scope")
        }
    }

    private fun handlePcAudioState(sid: String, snapshot: PermissionSnapshot, revision: Long, op: String,
                                   params: JsonObject, idempotencyKey: String?): JsonObject {
        val lease = snapshot.acquireLease(Capability.PLAY_AUDIO, "owned_track", revision)
        if (lease is OperationResult.Failure) return failureToBody(lease)
        val listener = pcListening ?: return errorResponseBody(ProtocolError.UNSUPPORTED)
        if (idempotencyKey != null) return errorResponseBody(ProtocolError.INVALID_ARGUMENT)
        if (op == "audio.listen.request") {
            val token = (params["request"] as? JsonString)?.value
            if (params.fields.size != 1 || token == null || !token.matches(Regex("[0-9a-f]{32}")))
                return errorResponseBody(ProtocolError.INVALID_ARGUMENT)
            if (snapshot.entry(Capability.PLAY_AUDIO).limits["pcm"] != SrapPcmInput.FORMAT)
                return errorResponseBody(ProtocolError.UNSUPPORTED)
            return if (listener.request(sid, peerFingerprint.orEmpty(), token))
                doneResponseBody(StrictJson.obj("request" to StrictJson.str(token), "state" to StrictJson.str("requested")))
            else errorResponseBody(ProtocolError.BUSY)
        }
        val state = (params["state"] as? JsonString)?.value
        val accepted = if (op == "audio.listen.offer") {
            if (params.fields.keys != setOf("state")) return errorResponseBody(ProtocolError.INVALID_ARGUMENT)
            val offer = when (state) {
                "available" -> PcAudioOffer.AVAILABLE
                "needs_authorization" -> PcAudioOffer.NEEDS_AUTHORIZATION
                "unsupported" -> PcAudioOffer.UNSUPPORTED
                else -> return errorResponseBody(ProtocolError.INVALID_ARGUMENT)
            }
            listener.offer(sid, peerFingerprint.orEmpty(), offer)
        } else {
            if (params.fields.keys != setOf("state", "request")) return errorResponseBody(ProtocolError.INVALID_ARGUMENT)
            val token = (params["request"] as? JsonString)?.value ?: return errorResponseBody(ProtocolError.INVALID_ARGUMENT)
            val phase = when (state) {
                "declined" -> PcListenPhase.DECLINED
                "failed" -> PcListenPhase.FAILED
                "stopped" -> PcListenPhase.STOPPED
                else -> return errorResponseBody(ProtocolError.INVALID_ARGUMENT)
            }
            listener.end(sid, token, phase)
        }
        return if (accepted) doneResponseBody(StrictJson.obj()) else errorResponseBody(ProtocolError.STALE_SESSION)
    }

    private fun handleAudioPlayStart(
        sid: String,
        snapshot: PermissionSnapshot,
        expectedRev: Long,
        params: JsonObject
    ): JsonObject {
        val leaseRes = snapshot.acquireLease(Capability.PLAY_AUDIO, "owned_track", expectedRev)
        if (leaseRes is OperationResult.Failure) return failureToBody(leaseRes)
        val lease = (leaseRes as OperationResult.Done).value
        val streamId: Long
        val targetKey: String
        val encoding: String?
        val listenRequest: String?
        try {
            streamId = SrapCodec.requiredLong(params, "streamId")
            targetKey = SrapCodec.optionalText(params, "targetKey") ?: AudioOutputSink.KEY_CURRENT
            encoding = SrapCodec.optionalText(params, "encoding")
            listenRequest = SrapCodec.optionalText(params, "listenRequest")
            if (params.has("listenRequest") && listenRequest == null) throw SrapProtocolException("invalid_listen_request")
        } catch (e: SrapProtocolException) {
            return errorResponseBody(ProtocolError.INVALID_ARGUMENT, e.message)
        }
        // Per docs/protocol.md, Windows allocates odd stream IDs (1, 3, 5...).
        if (streamId <= 0L || streamId > 0xFFFFFFFFL || (streamId % 2L) == 0L) {
            return errorResponseBody(ProtocolError.INVALID_ARGUMENT, "client_stream_id_must_be_odd")
        }
        if (encoding != null && (encoding != SrapPcmInput.FORMAT || lease.authorizedLimits["pcm"] != encoding)) {
            return errorResponseBody(ProtocolError.UNSUPPORTED, "pcm_format_not_negotiated")
        }
        if (synchronized(stateLock) { streamId in ownedStreamLeases || streamId in stoppingPcAudio }) {
            return errorResponseBody(ProtocolError.BUSY, "stream_id_in_use")
        }
        if (listenRequest != null && targetKey != AudioOutputSink.KEY_CURRENT) {
            return errorResponseBody(ProtocolError.INVALID_ARGUMENT, "listen_uses_current_output")
        }
        if (listenRequest != null && (encoding != SrapPcmInput.FORMAT ||
            pcListening?.bind(sid, peerFingerprint.orEmpty(), listenRequest, streamId) != true)) {
            return errorResponseBody(ProtocolError.STALE_SESSION, "invalid_listen_request")
        }
        val pcm = encoding?.let { SrapPcmInput(eventExecutor, { next ->
            sendEvent(sid, "audio.credit", mapOf("streamId" to StrictJson.num(streamId), "nextSeq" to StrictJson.num(next)))
        }, listenRequest?.let { token -> { pcListening?.written(sid, token, streamId); Unit } }) }
        val start = if (pcm == null) bridge.startOwnedPlayback(sid, expectedRev, streamId, targetKey)
            else bridge.startNetworkPlayback(sid, expectedRev, streamId, targetKey, pcm)
        return when (val r = start) {
            is OperationResult.Done -> {
                val admitted = synchronized(stateLock) {
                    if (phase != Phase.AUTHENTICATED || !lease.isValidFor(bridge.currentPermissionSnapshot(), false) ||
                        (listenRequest != null && pcListening?.owns(sid, listenRequest, streamId) != true)) false
                    else {
                        ownedStreamLeases[streamId] = lease
                        remainingPcAudioCredits.remove(streamId)
                        if (pcm != null) pcmInputs[streamId] = pcm
                        if (listenRequest != null) pcAudioStreams[streamId] = listenRequest
                        true
                    }
                }
                if (!admitted) {
                    listenRequest?.let { pcListening?.end(sid, it, PcListenPhase.FAILED) }
                    pcm?.close()
                    bridge.stopOwnedPlayback(sid, streamId)
                    return errorResponseBody(ProtocolError.STALE_SESSION, "playback_lease_changed")
                }
                doneResponseBody(
                    StrictJson.obj(
                        "streamId" to StrictJson.num(streamId),
                        "encoding" to encoding?.let(StrictJson::str),
                        "credit" to pcm?.let { StrictJson.num(SrapPcmInput.WINDOW) },
                        "targetKey" to StrictJson.str(r.value.targetKey),
                        "trackGainPercent" to StrictJson.num(r.value.trackGainPercent),
                        "trackMuted" to StrictJson.bool(r.value.trackMuted)
                    )
                )
            }
            is OperationResult.Failure -> {
                pcm?.close()
                listenRequest?.let { pcListening?.end(sid, it, PcListenPhase.FAILED) }
                failureToBody(r)
            }
            is OperationResult.Pending -> {
                if (listenRequest != null) {
                    pcm?.close()
                    pcListening?.end(sid, listenRequest, PcListenPhase.FAILED)
                    errorResponseBody(ProtocolError.IO_FAILURE, "playback_start_incomplete")
                } else pendingResponseBody()
            }
        }
    }

    private fun handleStreamStop(
        sid: String,
        snapshot: PermissionSnapshot,
        expectedRev: Long,
        params: JsonObject
    ): JsonObject {
        if (expectedRev != snapshot.capabilityRevision) {
            return errorResponseBody(ProtocolError.STALE_SESSION, "capability_revision_mismatch", retryable = true)
        }
        val streamId = try {
            SrapCodec.requiredLong(params, "streamId")
        } catch (e: SrapProtocolException) {
            return errorResponseBody(ProtocolError.INVALID_ARGUMENT, e.message)
        }
        synchronized(stateLock) { ownedStreamLeases.remove(streamId); pcmInputs.remove(streamId)?.close() }
        endPcAudioStream(sid, streamId, PcListenPhase.STOPPED)
        val stopped = remoteInput.stop(streamId) || display.stop(streamId) || capture.stop(streamId) || bridge.stopOwnedPlayback(sid, streamId)
        return doneResponseBody(
            StrictJson.obj(
                "streamId" to StrictJson.num(streamId),
                "stopped" to StrictJson.bool(stopped)
            )
        )
    }

    private fun handleAudioRouteSet(
        sid: String,
        reqId: String,
        snapshot: PermissionSnapshot,
        expectedRev: Long,
        params: JsonObject
    ) {
        val scope: String
        val targetKey: String
        try {
            scope = SrapCodec.optionalText(params, "scope") ?: "owned_track"
            targetKey = SrapCodec.requiredText(params, "targetKey")
        } catch (e: SrapProtocolException) {
            sendResponseError(sid, reqId, ProtocolError.INVALID_ARGUMENT, e.message)
            return
        }

        if (scope == "other_app") {
            if (params.has("uid")) {
                sendResponseError(sid, reqId, ProtocolError.INVALID_ARGUMENT, "external_uid_forbidden")
                return
            }
            val appKey = try {
                SrapCodec.requiredText(params, "appKey")
            } catch (e: SrapProtocolException) {
                sendResponseError(sid, reqId, ProtocolError.INVALID_ARGUMENT, e.message)
                return
            }
            val leaseRes = snapshot.acquireLease(Capability.ROUTE_OTHER_APPS, "other_app:$appKey", expectedRev)
            if (leaseRes is OperationResult.Failure) {
                sendControl(SrapControlEnvelope(type = "response", id = reqId, session = sid, body = failureToBody(leaseRes)))
                return
            }
            sendResponseError(sid, reqId, ProtocolError.NOT_IMPLEMENTED, "stage4_other_app_route_pending")
            return
        }

        if (scope != "owned_track") {
            sendResponseError(sid, reqId, ProtocolError.INVALID_ARGUMENT, "unknown_route_scope")
            return
        }

        val streamId = try {
            SrapCodec.requiredLong(params, "streamId")
        } catch (e: SrapProtocolException) {
            sendResponseError(sid, reqId, ProtocolError.INVALID_ARGUMENT, e.message)
            return
        }
        val leaseRes = snapshot.acquireLease(Capability.ROUTE_PLAYBACK, "owned_track", expectedRev)
        if (leaseRes is OperationResult.Failure) {
            sendControl(SrapControlEnvelope(type = "response", id = reqId, session = sid, body = failureToBody(leaseRes)))
            return
        }
        val lease = (leaseRes as OperationResult.Done).value
        synchronized(stateLock) { pendingRequests += reqId }

        val orderLock = Any()
        var pendingSent = false
        var deferredReadback: RoutedDeviceReadback? = null

        fun emitRouted(readback: RoutedDeviceReadback) {
            val stillPending = synchronized(stateLock) {
                phase == Phase.AUTHENTICATED && sessionId == sid && pendingRequests.remove(reqId)
            }
            if (!stillPending) return
            val currentSnap = bridge.currentPermissionSnapshot()
            val leaseValid = lease.isValidFor(currentSnap, requireExactCapabilityRevision = false)
            if (!leaseValid) {
                sendEvent(
                    session = sid,
                    name = "audio.routed",
                    extra = mapOf(
                        "requestId" to StrictJson.str(reqId),
                        "targetKey" to StrictJson.str(targetKey),
                        "actualKey" to StrictJson.str(""),
                        "verified" to StrictJson.bool(false),
                        "error" to StrictJson.str(ProtocolError.PERMISSION_LOST.wireId),
                        "reason" to StrictJson.str("lease_invalidated")
                    )
                )
                return
            }
            sendEvent(
                session = sid,
                name = "audio.routed",
                extra = mapOf(
                    "requestId" to StrictJson.str(reqId),
                    "targetKey" to StrictJson.str(readback.targetKey),
                    "actualKey" to StrictJson.str(readback.actualSink?.key ?: ""),
                    "verified" to StrictJson.bool(readback.verified),
                    "reason" to StrictJson.str(readback.reason)
                )
            )
        }

        val accepted = bridge.requestOwnedTrackRoute(sid, expectedRev, streamId, reqId, targetKey) { readback ->
            val emitNow = synchronized(orderLock) {
                if (pendingSent) {
                    true
                } else {
                    deferredReadback = readback
                    false
                }
            }
            if (emitNow) emitRouted(readback)
        }

        when (accepted) {
            is OperationResult.Pending, is OperationResult.Done -> {
                sendControl(SrapControlEnvelope(type = "response", id = reqId, session = sid, body = pendingResponseBody()))
                val buffered = synchronized(orderLock) {
                    pendingSent = true
                    val r = deferredReadback
                    deferredReadback = null
                    r
                }
                if (buffered != null) emitRouted(buffered)
            }
            is OperationResult.Failure -> {
                synchronized(stateLock) { pendingRequests.remove(reqId) }
                sendControl(SrapControlEnvelope(type = "response", id = reqId, session = sid, body = failureToBody(accepted)))
            }
        }
    }

    private fun handleCancel(sid: String, reqId: String?, body: JsonObject) {
        val cancelReqId = runCatching { SrapCodec.optionalText(body, "requestId") }.getOrNull()
        val cancelStreamId = if (body.has("streamId")) runCatching { SrapCodec.requiredLong(body, "streamId") }.getOrNull() else null
        if (cancelReqId != null) {
            bridge.cancelSharingRequest(sid, cancelReqId)
            display.cancelRequest(cancelReqId)
            mediaRequests.cancel(cancelReqId)
            aliases?.cancel(sid, cancelReqId)
            synchronized(stateLock) { pendingRequests.remove(cancelReqId) }
        }
        if (cancelStreamId != null) {
            remoteInput.stop(cancelStreamId)
            display.stop(cancelStreamId)
            capture.stop(cancelStreamId)
            synchronized(stateLock) { ownedStreamLeases.remove(cancelStreamId); pcmInputs.remove(cancelStreamId)?.close() }
            endPcAudioStream(sid, cancelStreamId, PcListenPhase.STOPPED)
            bridge.stopOwnedPlayback(sid, cancelStreamId)
        }
        if (reqId != null) {
            sendControl(
                SrapControlEnvelope(
                    type = "response",
                    id = reqId,
                    session = sid,
                    body = doneResponseBody(StrictJson.obj("canceled" to StrictJson.bool(true)))
                )
            )
        }
    }

    fun playbackFailed(sid: String, streamId: Long) {
        synchronized(stateLock) {
            if (sessionId != sid || ownedStreamLeases.remove(streamId) == null) return
            pcmInputs.remove(streamId)?.close()
        }
        endPcAudioStream(sid, streamId, PcListenPhase.FAILED)
        sendEvent(sid, "stream.canceled", mapOf("streamId" to StrictJson.num(streamId),
            "error" to StrictJson.str(ProtocolError.TARGET_UNAVAILABLE.wireId)))
    }

    private fun endPcAudioStream(sid: String, streamId: Long, phase: PcListenPhase) {
        val token = synchronized(stateLock) { pcAudioStreams.remove(streamId) } ?: return
        pcListening?.end(sid, token, phase)
    }

    fun stopPcAudio(sid: String, token: String, streamId: Long) {
        synchronized(stateLock) {
            if (phase != Phase.AUTHENTICATED || sessionId != sid || pcAudioStreams[streamId] != token) return
            pcAudioStreams.remove(streamId)
            ownedStreamLeases.remove(streamId)
            pcmInputs.remove(streamId)?.close()
            stoppingPcAudio.add(streamId)
            // Frames sent against the last granted credit may still be in the TLS stream.
            // Retain at most one credit window per retired ID, and bound IDs for the session.
            if (remainingPcAudioCredits.size >= 8) remainingPcAudioCredits.remove(remainingPcAudioCredits.keys.first())
            remainingPcAudioCredits[streamId] = SrapPcmInput.WINDOW
        }
        try {
            eventExecutor.execute {
                try {
                    bridge.stopOwnedPlayback(sid, streamId)
                    sendEvent(sid, "stream.canceled", mapOf("streamId" to StrictJson.num(streamId),
                        "error" to StrictJson.str(ProtocolError.CANCELED.wireId)))
                } finally {
                    synchronized(stateLock) { stoppingPcAudio.remove(streamId) }
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            synchronized(stateLock) { stoppingPcAudio.remove(streamId) }
        }
    }

    private fun volumeSystemJson(v: SystemVolumeSnapshot): JsonObject = StrictJson.obj(
        "scope" to StrictJson.str("system_media"),
        "streamIndex" to StrictJson.num(v.streamIndex),
        "minIndex" to StrictJson.num(v.minIndex),
        "maxIndex" to StrictJson.num(v.maxIndex),
        "percent" to StrictJson.num(v.percent),
        "isFixedVolume" to StrictJson.bool(v.isFixedVolume),
        "isMuted" to v.isMuted?.let(StrictJson::bool),
        "dndRestricted" to StrictJson.bool(v.dndRestricted)
    )

    private fun doneResponseBody(result: JsonObject): JsonObject = StrictJson.obj(
        "status" to StrictJson.str("done"),
        "result" to result
    )

    private fun pendingResponseBody(): JsonObject = StrictJson.obj(
        "status" to StrictJson.str("pending")
    )

    private fun errorResponseBody(
        error: ProtocolError,
        reason: String? = null,
        retryable: Boolean = false
    ): JsonObject = StrictJson.obj(
        "status" to StrictJson.str("error"),
        "error" to StrictJson.str(error.wireId),
        "reason" to reason?.takeIf { it.isNotEmpty() }?.take(128)?.let { StrictJson.str(it) },
        "retryable" to if (retryable) StrictJson.bool(true) else null
    )

    private fun failureToBody(f: OperationResult.Failure): JsonObject =
        errorResponseBody(f.error, f.reasonCode, f.retryable)

    private fun sendResponseError(
        sid: String,
        reqId: String,
        error: ProtocolError,
        reason: String? = null
    ) {
        sendControl(
            SrapControlEnvelope(
                type = "response",
                id = reqId,
                session = sid,
                body = errorResponseBody(error, reason)
            )
        )
    }

    private fun sendPairError(reqId: String, error: ProtocolError, reason: String?) {
        sendControl(
            SrapControlEnvelope(
                type = "pair.result",
                id = reqId,
                body = errorResponseBody(error, reason)
            )
        )
    }

    private fun sendSessionError(error: ProtocolError, reason: String? = null, session: String? = null) {
        val extra = LinkedHashMap<String, JsonValue>()
        extra["error"] = StrictJson.str(error.wireId)
        reason?.takeIf { it.isNotEmpty() }?.let { extra["reason"] = StrictJson.str(it.take(128)) }
        sendEvent(session = session, name = "session.error", extra = extra)
    }

    private fun sendEvent(session: String?, name: String, extra: Map<String, JsonValue> = emptyMap()): Boolean {
        val fields = LinkedHashMap<String, JsonValue>(1 + extra.size)
        fields["name"] = StrictJson.str(name)
        fields.putAll(extra)
        return synchronized(sendLock) { sendControl(
            SrapControlEnvelope(
                type = "event",
                session = session,
                seq = eventSeq++,
                body = JsonObject(fields)
            )
        ) }
    }

    private fun sendControl(envelope: SrapControlEnvelope): Boolean =
        synchronized(sendLock) {
            runCatching { writeDeadline.write { SrapCodec.writeFrame(output, SrapCodec.encodeControl(envelope)) } }.getOrDefault(false)
        }

    override fun close() {
        val sid: String?
        val fp: String?
        synchronized(stateLock) {
            if (phase == Phase.CLOSED) return
            phase = Phase.CLOSED
            sid = sessionId
            fp = peerFingerprint
            ownedStreamLeases.clear()
            pcmInputs.values.forEach(SrapPcmInput::close)
            pcmInputs.clear()
            pcAudioStreams.clear()
            remainingPcAudioCredits.clear()
            stoppingPcAudio.clear()
            pendingRequests.clear()
            idempotencyCache.clear()
        }
        notices.close()
        writeDeadline.close()
        runCatching { closeTransport() }
        nearby?.close()
        capture.close()
        remoteInput.close()
        display.close()
        mediaRequests.close()
        if (sid != null) {
            aliases?.cancel(sid, reason = ProtocolError.STALE_SESSION)
            runCatching { bridge.cleanupSessionResources(sid) }
        }
        onClosed(sid, fp)
    }
}
