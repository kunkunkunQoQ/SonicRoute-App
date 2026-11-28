package org.sonicroute.core

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataOutputStream
import java.net.InetAddress
import java.security.MessageDigest
import java.security.Signature
import java.util.UUID
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLSocket

private fun range(start: Int, size: Int) = ByteArray(size) { (start + it).toByte() }
private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
private fun encoded(bytes: ByteArray) = StrictJson.str(SrapCrypto.base64UrlEncodeNoPad(bytes))
private fun requestId() = UUID.randomUUID().toString()

// Independent peer implementation. Its transcript, signing and decimal conversion do not call the
// Android nearby helpers; its Android fingerprint comes from the actual TLS leaf received on the wire.
private fun clientTranscript(id: ByteArray, phone: ByteArray, pcNonce: ByteArray, android: ByteArray,
                             pc: ByteArray, minor: Int = 0): ByteArray {
    val bytes = ByteArrayOutputStream()
    DataOutputStream(bytes).use {
        it.writeBytes("SRAP1/NEARBY/VERIFY")
        it.writeByte(0)
        listOf(id, phone, pcNonce, android, pc).forEach(it::write)
        it.writeShort(1)
        it.writeShort(minor)
    }
    return bytes.toByteArray()
}

private fun clientCode(bytes: ByteArray): String {
    val firstFour = digest(bytes).take(4).fold(0L) { v, b -> v * 256 + (b.toInt() and 255) }
    return (firstFour % 100_000_000).toString().padStart(8, '0')
}

private fun checkNearbyVectors() {
    val id = range(0, 16)
    val phone = range(0x20, 32)
    val pcNonce = range(0x40, 32)
    val android = range(0x60, 32)
    val pc = range(0x80, 32)
    val expected = clientTranscript(id, phone, pcNonce, android, pc)
    val transcript = SrapNearbyCrypto.transcript(id, phone, pcNonce, android, pc, 0)
    check(transcript.size == 168 && transcript.contentEquals(expected))
    check(SrapCrypto.toHexUpper(digest(transcript)) == "1FD90F9607592042A5DCA096DCC5956D378A15DD4C06D2126CA5504DE80602AF")
    check(SrapCrypto.toHexUpper(SrapNearbyCrypto.commitment(pc, pcNonce)) ==
        "3705A1A7023C6B677E5566DE78FA70C191FF4C3D9CECF27FADCB2B46D23A1923")
    check(SrapNearbyCrypto.verificationCode(transcript) == "34318998")
    pcNonce[0] = 0x34
    val padded = SrapNearbyCrypto.transcript(id, phone, pcNonce, android, pc, 0)
    check(SrapCrypto.toHexUpper(digest(padded)) == "CB3CC54267EA1B4F37BB48113E402618E948228136CC3A4ACA6E20477C443695")
    check(SrapNearbyCrypto.verificationCode(padded) == "09757506")
    check(SrapNearbyCrypto.transcript(id, phone, pcNonce, android, pc, 0x1234)
        .contentEquals(clientTranscript(id, phone, pcNonce, android, pc, 0x1234)))
}

private class TestPeer(val socket: SSLSocket, private val identity: SrapServerIdentity) : Closeable {
    val beginId = requestId()
    val proveId = requestId()
    val nonce = SrapCrypto.randomBytes(32)
    private val spki = identity.certificate.publicKey.encoded
    private val pc = digest(spki)
    private val android = digest(socket.session.peerCertificates.first().publicKey.encoded)
    private var transcript: ByteArray? = null
    val localCode: String get() = clientCode(checkNotNull(transcript))

    init {
        write("hello", requestId(), SrapCodec.encodeHello(appVersion = "nearby-test"))
        check(readControl(socket).type == "hello")
    }

    fun write(type: String, id: String, body: JsonObject = StrictJson.obj()) {
        SrapCodec.writeFrame(socket.outputStream, SrapCodec.encodeControl(SrapControlEnvelope(type, body, id = id)))
    }

    fun begin(): SrapControlEnvelope {
        val prefix = "SRAP1/NEARBY/COMMIT\u0000".toByteArray(Charsets.US_ASCII)
        write("pair.nearby.begin", beginId, StrictJson.obj(
            "publicKey" to encoded(spki), "commitment" to encoded(digest(prefix + pc + nonce))))
        return readControl(socket).also { check(it.id == beginId) }
    }

    fun challenge(invite: SrapPairingInvite): String {
        val reply = begin()
        check(reply.type == "pair.nearby.challenge" && reply.body.fields.keys == setOf("inviteId", "challenge"))
        check(SrapCodec.requiredText(reply.body, "inviteId") == invite.inviteIdB64)
        val challenge = SrapCodec.requiredText(reply.body, "challenge")
        val phoneNonce = SrapCrypto.base64UrlDecodeNoPad(challenge)
        check(phoneNonce.size == 32)
        transcript = clientTranscript(invite.inviteId, phoneNonce, nonce, android, pc)
        return challenge
    }

    fun prove(sentNonce: ByteArray = nonce, signOtherTranscript: Boolean = false): SrapControlEnvelope {
        val data = checkNotNull(transcript)
        val signing = Signature.getInstance("SHA256withECDSA")
        signing.initSign(identity.privateKey)
        signing.update(if (signOtherTranscript) data.copyOf().also { it[it.lastIndex] = 1 } else data)
        write("pair.nearby.prove", proveId, StrictJson.obj("nonce" to encoded(sentNonce),
            "signature" to encoded(signing.sign()), "displayName" to StrictJson.str("Nearby check PC")))
        return readControl(socket).also { check(it.id == proveId) }
    }

    fun pending(window: PairingWindowController): PendingPairingRequest {
        expectStatus(prove(), proveId, "pending")
        return checkNotNull(window.currentPendingRequest()).also {
            check(it.verificationCode == localCode && it.peerFingerprintSha256 == identity.fingerprintSha256Upper)
        }
    }

    fun confirmed() = expectStatus(readControl(socket), proveId, "confirmed")
    fun finish(id: String = requestId(), body: JsonObject = StrictJson.obj()): SrapControlEnvelope {
        write("pair.nearby.finish", id, body)
        return readControl(socket).also { check(it.id == id) }
    }

    override fun close() = socket.close()
}

private fun expectStatus(reply: SrapControlEnvelope, id: String, status: String) {
    check(reply.type == "pair.result" && reply.id == id && SrapCodec.requiredText(reply.body, "status") == status)
    if (status != "error") check(reply.body.fields.keys == setOf("status"))
}

internal fun checkNearbyPairing() {
    checkNearbyVectors()
    val android = createEcIdentity("CN=Nearby Android")
    val pc = createEcIdentity("CN=Nearby PC")
    val registry = InMemoryTrustedPeerRegistry()
    val changes = Semaphore(0)
    val clockOffset = AtomicLong(0)
    val window = PairingWindowController({ System.currentTimeMillis() + clockOffset.get() }, changes::release)
    val server = SrapTlsServer(android, "nearby-test", registry, window, TestOperationBridge(),
        bindAddress = InetAddress.getLoopbackAddress())
    server.use {
        val port = it.start()
        fun open() = window.openWindow(android.fingerprintSha256Upper, "127.0.0.1", port)
        fun peer(withCert: Boolean = false) =
            TestPeer(openTlsClient(port, if (withCert) pc else null, android.fingerprintSha256Upper), pc)
        fun noTrust() = check(registry.listPeers().isEmpty() && !window.hasActiveReceiptRecovery())
        fun awaitWindowChange(until: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!until()) {
                check(changes.tryAcquire((deadline - System.nanoTime()).coerceAtLeast(0L), TimeUnit.NANOSECONDS))
                    { "Timed out waiting for pairing window state" }
            }
        }

        // Pairing never accepts a TLS client certificate on the nearby path. The first connection is
        // intentionally callback-only until a separate, freshly pinned mutual TLS session authenticates.
        var invite = open()
        peer(withCert = true).use { c -> expectStatus(c.begin(), c.beginId, "error") }
        peer().use { c ->
            c.challenge(invite)
            val request = requestId()
            c.write("pair.begin", request, StrictJson.obj("inviteId" to StrictJson.str(invite.inviteIdB64)))
            expectStatus(readControl(c.socket), request, "error")
        }
        peer().use { c -> c.challenge(invite); expectStatus(c.begin(), c.beginId, "error") }
        peer().use { c ->
            c.challenge(invite)
            expectStatus(c.prove(c.nonce.copyOf().also { n -> n[0] = n[0].inc() }), c.proveId, "error")
        }
        peer().use { c -> c.challenge(invite); expectStatus(c.prove(signOtherTranscript = true), c.proveId, "error") }
        noTrust()

        // Four abandoned begins still consume four slots. Challenge five can complete even if a
        // sixth connection asks for a fresh challenge, and every issued phone nonce is independent.
        invite = open()
        val nonces = mutableSetOf<String>()
        repeat(4) { peer().use { c -> check(nonces.add(c.challenge(invite))) } }
        peer().use { fifth ->
            check(nonces.add(fifth.challenge(invite)))
            peer().use { sixth -> expectStatus(sixth.begin(), sixth.beginId, "error") }
            val request = fifth.pending(window)
            check(!window.decidePending(true))
            check(!window.decidePending(request.copy(), true))
            check(window.decidePending(request, false))
            expectStatus(readControl(fifth.socket), fifth.proveId, "error")
        }
        noTrust()

        // The pending reservation belongs to this exact transport and this exact request instance.
        invite = open()
        lateinit var stale: PendingPairingRequest
        peer().use { first ->
            peer().use { second ->
                first.challenge(invite)
                second.challenge(invite)
                stale = first.pending(window)
                expectStatus(second.prove(), second.proveId, "error")
                check(window.currentPendingRequest() === stale)
                val early = requestId()
                expectStatus(first.finish(early), early, "error")
            }
        }
        awaitWindowChange { window.currentPendingRequest() == null }
        noTrust()
        invite = open()
        peer().use { c ->
            c.challenge(invite)
            val now = c.pending(window)
            check(!window.decidePending(stale, true))
            check(window.decidePending(now, true))
            c.confirmed()
            check(window.currentApprovedNearbyRequest() === now)
            check(!window.cancelApprovedNearby(stale))
            noTrust()
            check(window.cancelApprovedNearby(now))
            check(SrapCodec.readFrame(c.socket.inputStream) == null)
        }
        noTrust()

        // Real TLS EOF before or after local approval clears the sole reservation, even while the
        // phone had its prompt open. No extra read from the user or timer tick is required.
        for (approved in listOf(false, true)) {
            invite = open()
            peer().use { c ->
                c.challenge(invite)
                val request = c.pending(window)
                if (approved) { check(window.decidePending(request, true)); c.confirmed() }
            }
            awaitWindowChange { window.currentPendingRequest() == null && window.currentApprovedNearbyRequest() == null }
            noTrust()
        }

        // Reopening changes generation and removes the old reservation. Advancing the local test
        // clock beyond the deadline while remaining in the same generation also forbids finish.
        invite = open()
        peer().use { c ->
            c.challenge(invite)
            val request = c.pending(window)
            check(window.decidePending(request, true))
            c.confirmed()
            open()
            check(!window.cancelApprovedNearby(request))
            check(SrapCodec.readFrame(c.socket.inputStream) == null)
        }
        invite = open()
        peer().use { c ->
            c.challenge(invite)
            val request = c.pending(window)
            check(window.decidePending(request, true))
            c.confirmed()
            clockOffset.set(PairingWindowController.DEFAULT_WINDOW_TTL_MS + 1)
            val id = requestId()
            expectStatus(c.finish(id), id, "error")
        }
        clockOffset.set(0)
        noTrust()

        for (reuseId in listOf(true, false)) {
            invite = open()
            peer().use { c ->
                c.challenge(invite)
                check(window.decidePending(c.pending(window), true))
                c.confirmed()
                val id = if (reuseId) c.proveId else requestId()
                val body = if (reuseId) StrictJson.obj() else StrictJson.obj("code" to StrictJson.str(c.localCode))
                expectStatus(c.finish(id, body), id, "error")
            }
            noTrust()
        }

        invite = open()
        peer().use { c ->
            c.challenge(invite)
            val request = c.pending(window)
            noTrust()
            check(window.decidePending(request, true))
            c.confirmed()
            noTrust()
            val id = requestId()
            expectStatus(c.finish(id), id, "done")
            check(!window.cancelApprovedNearby(request))
        }
        check(!window.isWindowOpen() && !window.hasActiveReceiptRecovery())
        check(registry.listPeers().single().fingerprintSha256 == pc.fingerprintSha256Upper)
        peer(withCert = true).use { check(readControl(it.socket).type == "capabilities") }
    }
    println("PASS nearby pairing vectors, window budget, TLS binding, approvals, cancellation, finish and pinned mTLS")
}
