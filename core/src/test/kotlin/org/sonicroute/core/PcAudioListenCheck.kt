package org.sonicroute.core

import java.io.Closeable
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLSocket

private class ListenClient(private val socket: SSLSocket) : Closeable {
    lateinit var session: String
    lateinit var caps: SrapCapabilitiesMessage

    init {
        SrapCodec.writeFrame(socket.outputStream, SrapCodec.encodeControl(SrapControlEnvelope("hello", SrapCodec.encodeHello())))
        check(readControl(socket).type == "hello")
        nextCaps()
    }

    fun nextCaps() {
        while (true) {
            val reply = readControl(socket)
            if (reply.type == "capabilities") {
                session = checkNotNull(reply.session)
                caps = SrapCodec.parseCapabilitiesBody(reply.body)
                return
            }
            check(reply.type == "event") { "Expected capability update, received ${reply.type}" }
        }
    }

    val grant get() = caps.entries[Capability.PLAY_AUDIO]?.limits?.get("pcListenRequest")

    fun command(op: String, params: JsonObject, expected: String = "done"): JsonObject {
        val id = UUID.randomUUID().toString()
        SrapCodec.writeFrame(socket.outputStream, SrapCodec.encodeControl(SrapControlEnvelope("request", StrictJson.obj(
            "op" to StrictJson.str(op), "capabilityRevision" to StrictJson.num(caps.capabilityRevision), "params" to params
        ), id = id, session = session)))
        while (true) {
            val reply = readControl(socket)
            when (reply.type) {
                "event" -> Unit
                "capabilities" -> caps = SrapCodec.parseCapabilitiesBody(reply.body)
                "response" -> {
                    check(reply.id == id && SrapCodec.requiredText(reply.body, "status") == expected) { "Unexpected $op result ${reply.body}" }
                    return reply.body
                }
                else -> error("Unexpected response type")
            }
        }
    }

    fun offer(state: String) = command("audio.listen.offer", StrictJson.obj("state" to StrictJson.str(state)))
    fun report(token: String, state: String, expected: String = "done") = command("audio.listen.status",
        StrictJson.obj("request" to StrictJson.str(token), "state" to StrictJson.str(state)), expected)
    fun start(id: Long, token: String? = null, expected: String = "done") = command("audio.play.start",
        StrictJson.obj("streamId" to StrictJson.num(id), "listenRequest" to token?.let(StrictJson::str),
            "encoding" to token?.let { StrictJson.str(SrapPcmInput.FORMAT) }), expected)
    fun cancelStream(stream: Long) {
        val id = UUID.randomUUID().toString()
        SrapCodec.writeFrame(socket.outputStream, SrapCodec.encodeControl(SrapControlEnvelope(
            "cancel", StrictJson.obj("streamId" to StrictJson.num(stream)), id = id, session = session)))
        while (true) {
            val reply = readControl(socket)
            when (reply.type) {
                "event" -> Unit
                "capabilities" -> caps = SrapCodec.parseCapabilitiesBody(reply.body)
                "response" -> {
                    check(reply.id == id && SrapCodec.requiredText(reply.body, "status") == "done")
                    return
                }
                else -> error("Unexpected cancel response")
            }
        }
    }

    fun pcm(id: Long, seq: Int, value: Int) {
        val data = ByteBuffer.allocate(16).putInt(seq).putLong(seq.toLong()).putInt(value).array()
        SrapCodec.writeFrame(socket.outputStream, SrapFrame(SrapFrameType.DATA, id, data))
    }

    override fun close() = socket.close()
}

internal fun checkPcAudioListening(requestVector: BusinessVector) {
    var deadline: (() -> Unit)? = null
    var stopped: Triple<String, String, Long>? = null
    val local = PcAudioListening({}, { sid, token, stream -> stopped = Triple(sid, token, stream) }) { _, job ->
        deadline = job
        AutoCloseable {}
    }
    local.connected("one", "pin")
    check(local.offer("one", "pin", PcAudioOffer.AVAILABLE))
    check(local.request("one", "pin"))
    val quiet = checkNotNull(local.grant("one", "pin"))
    check(local.bind("one", "pin", quiet, 5))
    val oldDeadline = checkNotNull(deadline)
    oldDeadline()
    check(local.snapshot().selection?.phase == PcListenPhase.NO_AUDIO && stopped == Triple("one", quiet, 5L))
    check(local.request("one", "pin"))
    val live = checkNotNull(local.grant("one", "pin"))
    check(live != quiet && local.bind("one", "pin", live, 7))
    local.written("one", live, 7)
    oldDeadline()
    checkNotNull(deadline).invoke()
    check(local.snapshot().selection?.phase == PcListenPhase.PLAYING)
    check(local.offer("one", "pin", PcAudioOffer.NEEDS_AUTHORIZATION))
    check(local.snapshot().selection?.phase == PcListenPhase.DECLINED && stopped == Triple("one", live, 7L))
    local.disconnected("one")
    check(local.snapshot() == PcListeningState())
    local.connected("two", "other")
    check(local.offer("two", "other", PcAudioOffer.NEEDS_AUTHORIZATION))
    val requested = requestVector.params()
    val pcRequest = SrapCodec.requiredText(requested, "request")
    check(!local.request("two", "wrong", pcRequest) && local.request("two", "other", pcRequest))
    check(local.request("two", "other", pcRequest) && !local.request("two", "other", "02".repeat(16)))
    check(local.bind("two", "other", pcRequest, 3) && local.owns("two", pcRequest, 3))
    check(local.end("two", pcRequest, PcListenPhase.STOPPED) && !local.request("two", "other", pcRequest))
    check(local.request("two", "other") && !local.bind("two", "other", checkNotNull(local.grant("two", "other")), 5))
    local.close()

    val android = createEcIdentity("CN=Listen phone")
    val first = createEcIdentity("CN=Listen PC one")
    val second = createEcIdentity("CN=Listen PC two")
    val peers = InMemoryTrustedPeerRegistry()
    for (identity in listOf(first, second)) peers.savePeer(TrustedPeer(identity.fingerprintSha256Upper, "Test PC",
        SrapCrypto.base64UrlEncodeNoPad(identity.certificate.publicKey.encoded), 1))
    val default = TestOperationBridge()
    val original = default.currentPermissionSnapshot()
    val permission = AtomicReference(original.copy(capabilityEntries = original.capabilityEntries +
        (Capability.PLAY_AUDIO to original.entry(Capability.PLAY_AUDIO).copy(limits = mapOf("pcm" to SrapPcmInput.FORMAT)))))
    val inputs = ConcurrentHashMap<Pair<String, Long>, SrapPcmInput>()
    val bridge = object : SrapOperationBridge by default {
        override fun currentPermissionSnapshot(): PermissionSnapshot = permission.get()
        override fun startNetworkPlayback(sessionId: String, expectedRevision: Long, streamId: Long, targetKey: String,
                                          pcm: SrapPcmInput): OperationResult<OwnedPlaybackSnapshot> {
            inputs[sessionId to streamId] = pcm
            return default.startOwnedPlayback(sessionId, expectedRevision, streamId, targetKey)
        }
        override fun stopOwnedPlayback(sessionId: String, streamId: Long): Boolean {
            inputs.remove(sessionId to streamId)
            return default.stopOwnedPlayback(sessionId, streamId)
        }
    }
    lateinit var server: SrapTlsServer
    server = SrapTlsServer(android, "listen-check", peers, PairingWindowController(), bridge, InetAddress.getLoopbackAddress(),
        onPcListeningChanged = { grantChanged ->
            if (grantChanged) server.broadcastCapabilities(permission.updateAndGet { it.copy(capabilityRevision = it.capabilityRevision + 1) })
        })
    server.use {
        val port = it.start()
        fun connect(identity: SrapServerIdentity) = ListenClient(openTlsClient(port, identity, android.fingerprintSha256Upper))
        connect(first).use { a -> connect(second).use { b ->
            a.offer("needs_authorization")
            b.offer("available")
            b.start(1) // Existing independent PC-initiated owned track, maintained through cancellation.
            check(!server.requestPcAudio(b.session, first.fingerprintSha256Upper))
            check(server.requestPcAudio(a.session, first.fingerprintSha256Upper))
            a.nextCaps(); b.nextCaps()
            val token = checkNotNull(a.grant)
            check(token.matches(Regex("[a-f0-9]{32}")) && b.grant == null)
            b.start(3, token, "error")
            b.report(token, "stopped", "error")
            a.start(3, token, "error")
            a.offer("available")
            check(server.pcListeningState().selection?.request == token)
            a.start(3, token)
            a.start(5, token, "error")
            check(server.pcListeningState().selection?.phase == PcListenPhase.WAITING)
            val input = checkNotNull(inputs[a.session to 3L])
            fun readPcm(): ByteArray = checkNotNull(CompletableFuture.supplyAsync { input.take() }.get(4, TimeUnit.SECONDS))
            a.pcm(3, 0, 0)
            input.written(readPcm())
            check(server.pcListeningState().selection?.phase == PcListenPhase.WAITING)
            a.pcm(3, 1, 0x01020f31)
            val packet = readPcm()
            check(server.pcListeningState().selection?.phase == PcListenPhase.WAITING)
            input.written(packet)
            check(server.pcListeningState().selection?.phase == PcListenPhase.PLAYING)
            // Delayed notification from before this grant must not stop the current stream.
            server.broadcastCapabilities(original)
            server.broadcastCapabilities(permission.updateAndGet { it.copy(capabilityRevision = it.capabilityRevision + 1) })
            a.nextCaps(); b.nextCaps()
            check(a.grant == token && server.pcListeningState().selection?.phase == PcListenPhase.PLAYING)
            check(server.pcListeningState().selection?.request == token)
            check(server.stopPcAudio(a.session, token))
            a.pcm(3, 2, 1) // Already authorized in flight; it cannot end the mTLS connection.
            a.nextCaps(); b.nextCaps()
            check(a.grant == null && b.grant == null)
            a.start(7, token, "error")
            a.command("audio.devices.list", StrictJson.obj())
            check(default.activeStreams.containsKey("${b.session}:1"))
            b.command("stream.stop", StrictJson.obj("streamId" to StrictJson.num(1)))
            check(server.requestPcAudio(a.session, first.fingerprintSha256Upper))
            a.nextCaps(); b.nextCaps()
            val replacement = checkNotNull(a.grant)
            check(replacement != token && !server.stopPcAudio(a.session, token))
            a.start(7, replacement)
            val cancelInput = checkNotNull(inputs[a.session to 7L])
            a.pcm(7, 0, 1)
            cancelInput.written(checkNotNull(CompletableFuture.supplyAsync { cancelInput.take() }.get(4, TimeUnit.SECONDS)))
            check(server.pcListeningState().selection?.phase == PcListenPhase.PLAYING)
            a.cancelStream(7)
            check(server.pcListeningState().selection?.phase == PcListenPhase.STOPPED)
            check(server.pcListeningState().selection?.request == null && inputs[a.session to 7L] == null)
            check(server.requestPcAudio(a.session, first.fingerprintSha256Upper))
            while (a.caps.capabilityRevision < permission.get().capabilityRevision) a.nextCaps()
            a.report(checkNotNull(a.grant), "failed")
            check(server.pcListeningState().selection?.phase == PcListenPhase.FAILED)
            while (a.caps.capabilityRevision < permission.get().capabilityRevision) a.nextCaps()
            while (b.caps.capabilityRevision < permission.get().capabilityRevision) b.nextCaps()
            check(b.grant == null)
            a.offer("needs_authorization")
            check(a.caps.entries[Capability.PLAY_AUDIO]?.limits?.get("pcListenInitiate") == "1")
            val confirmed = a.command(SrapCodec.requiredText(requestVector.request().body, "op"), requested)
            check(confirmed["result"] == StrictJson.obj("request" to StrictJson.str(pcRequest), "state" to StrictJson.str("requested")))
            if (a.grant != pcRequest) a.nextCaps()
            while (b.caps.capabilityRevision < a.caps.capabilityRevision) b.nextCaps()
            check(a.grant == pcRequest && b.grant == null)
            b.start(9, pcRequest, "error")
            a.start(9, pcRequest)
            a.report(pcRequest, "stopped")
            while (a.caps.capabilityRevision < permission.get().capabilityRevision) a.nextCaps()
            a.command("audio.listen.request", requested, "error")
        } }
        connect(first).use { pc ->
            pc.offer("available")
            check(pc.grant == null && server.pcListeningState().selection == null)
            for (op in listOf("file.list", "file.offer", "file.open", "file.chunk", "file.finish",
                "clipboard.watch", "clipboard.get", "clipboard.set", "clipboard.unwatch")) {
                val rejected = pc.command(op, StrictJson.obj(), "error")
                check(SrapCodec.requiredText(rejected, "reason") == "unsupported_operation")
            }
            pc.command("audio.devices.list", StrictJson.obj())
            check(server.requestPcAudio(pc.session, first.fingerprintSha256Upper))
            pc.nextCaps()
            val request = checkNotNull(pc.grant)
            pc.start(1, request)
            val input = checkNotNull(inputs[pc.session to 1L])
            pc.pcm(1, 0, 0x10203040)
            val audio = checkNotNull(CompletableFuture.supplyAsync { input.take() }.get(4, TimeUnit.SECONDS))
            check(audio.size == SrapPcmInput.HEADER + 4 && ByteBuffer.wrap(audio).getInt(SrapPcmInput.HEADER) == 0x10203040)
            input.written(audio)
            check(server.pcListeningState().selection?.phase == PcListenPhase.PLAYING)
            check(server.stopPcAudio(pc.session, request))
            pc.nextCaps()
            check(pc.grant == null)
            connect(second).use { other ->
                check(pc.caps.entries[Capability.FORGET_SELF]?.status == CapabilityStatus.AVAILABLE)
                pc.command("trust.forgetSelf", StrictJson.obj("peer" to StrictJson.str(second.fingerprintSha256Upper)), "error")
                check(peers.findByFingerprint(first.fingerprintSha256Upper) != null)
                connect(first).use { overlapping ->
                    check(server.activeAuthenticatedPeers().size == 2)
                    check(server.uniqueSessionForPeer(first.fingerprintSha256Upper) == null)
                    val result = pc.command("trust.forgetSelf", StrictJson.obj())
                    check(result["result"] == StrictJson.obj("forgotten" to StrictJson.bool(true)))
                    check(!server.hasTrustedSession(overlapping.session))
                }
                check(peers.findByFingerprint(first.fingerprintSha256Upper) == null)
                other.command("audio.devices.list", StrictJson.obj())
                openTlsClient(port, first, android.fingerprintSha256Upper).use { rejected ->
                    SrapCodec.writeFrame(rejected.outputStream, SrapCodec.encodeControl(
                        SrapControlEnvelope("hello", SrapCodec.encodeHello())))
                    check(readControl(rejected).type == "hello")
                    check(SrapCodec.requiredText(readControl(rejected).body, "error") == "not_paired")
                }
            }
        }
    }
    check(server.pcListeningState() == PcListeningState())
    println("PASS paired PC audio on one phone action, per-session limits, independent PCM write, silence deadline, local stop, status and other-track isolation")
}
