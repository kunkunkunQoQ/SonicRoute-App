package org.sonicroute.core

import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

internal object SrapNearbyCrypto {
    private val commitPrefix = "SRAP1/NEARBY/COMMIT\u0000".toByteArray(Charsets.US_ASCII)
    private val verifyPrefix = "SRAP1/NEARBY/VERIFY\u0000".toByteArray(Charsets.US_ASCII)

    fun commitment(pcFingerprint: ByteArray, pcNonce: ByteArray): ByteArray {
        require(pcFingerprint.size == 32 && pcNonce.size == 32)
        return SrapCrypto.sha256(commitPrefix + pcFingerprint + pcNonce)
    }

    fun transcript(inviteId: ByteArray, phoneNonce: ByteArray, pcNonce: ByteArray,
                   androidFingerprint: ByteArray, pcFingerprint: ByteArray, minor: Int): ByteArray {
        require(inviteId.size == 16 && phoneNonce.size == 32 && pcNonce.size == 32)
        require(androidFingerprint.size == 32 && pcFingerprint.size == 32 && minor in 0..65535)
        return ByteBuffer.allocate(verifyPrefix.size + 16 + 32 * 4 + 4)
            .put(verifyPrefix).put(inviteId).put(phoneNonce).put(pcNonce)
            .put(androidFingerprint).put(pcFingerprint).putShort(SrapCodec.MAJOR.toShort())
            .putShort(minor.toShort()).array()
    }

    fun verificationCode(transcript: ByteArray): String {
        val unsigned = ByteBuffer.wrap(SrapCrypto.sha256(transcript)).int.toLong() and 0xffffffffL
        return (unsigned % 100_000_000L).toString().padStart(8, '0')
    }
}

/** One admission-window generation and one certificate-free TLS connection. */
internal class SrapNearbyPairing(
    private val window: PairingWindowController,
    private val invite: SrapPairingInvite,
    private val androidFingerprint: ByteArray,
    private val minor: Int,
    private val peers: TrustedPeerRegistry,
    private val executor: Executor,
    private val active: () -> Boolean,
    private val send: (SrapControlEnvelope) -> Boolean,
    private val sendError: (String, ProtocolError, String?) -> Unit,
    private val closeTransport: () -> Unit
) {
    private class Challenge(val id: String, val publicKey: ByteArray, val fingerprint: ByteArray,
                            val commitment: ByteArray, val phoneNonce: ByteArray)

    private var challenge: Challenge? = null
    private var pending: PendingPairingRequest? = null
    private var proofId: String? = null
    private var confirmedSent = false
    private var closed = false

    @Synchronized
    fun receive(type: String, id: String, body: JsonObject): Boolean {
        if (closed || !active()) return false
        return try {
            when {
                type == "pair.nearby.begin" && challenge == null -> begin(id, body)
                type == "pair.nearby.prove" && challenge != null && pending == null -> prove(id, body)
                type == "pair.nearby.finish" && confirmedSent -> finish(id, body)
                else -> fail(id, ProtocolError.INVALID_ARGUMENT, "unexpected_nearby_step")
            }
        } catch (_: SrapProtocolException) {
            fail(id, ProtocolError.INVALID_ARGUMENT, "invalid_nearby_body")
        } catch (_: GeneralSecurityException) {
            fail(id, ProtocolError.INVALID_ARGUMENT, "invalid_nearby_public_key")
        }
    }

    private fun begin(id: String, body: JsonObject): Boolean {
        if (body.fields.keys != setOf("publicKey", "commitment")) throw SrapProtocolException("nearby_begin_fields")
        val spki = bytes(body, "publicKey", 352)
        val commitment = bytes(body, "commitment", 43)
        if (commitment.size != 32 || !SrapCrypto.parseEcP256Spki(spki).encoded.contentEquals(spki))
            throw SrapProtocolException("nearby_begin_key_or_commitment")
        val phoneNonce = window.reserveNearbyChallenge(invite)
            ?: return fail(id, ProtocolError.NOT_PAIRED, "nearby_pairing_unavailable")
        challenge = Challenge(id, spki, SrapCrypto.sha256(spki), commitment, phoneNonce)
        return send(SrapControlEnvelope("pair.nearby.challenge", StrictJson.obj(
            "inviteId" to StrictJson.str(invite.inviteIdB64),
            "challenge" to StrictJson.str(SrapCrypto.base64UrlEncodeNoPad(phoneNonce))
        ), id = id))
    }

    private fun prove(id: String, body: JsonObject): Boolean {
        val ch = checkNotNull(challenge)
        if (id == ch.id || body.fields.keys != setOf("nonce", "signature", "displayName"))
            throw SrapProtocolException("nearby_prove_fields")
        if (window.currentInvite() !== invite) return fail(id, ProtocolError.CANCELED, "pairing_window_closed")
        val nonce = bytes(body, "nonce", 43)
        val signature = bytes(body, "signature", 172)
        val displayName = SrapCodec.requiredText(body, "displayName", 64).trim()
        if (nonce.size != 32 || displayName.isEmpty() || displayName.any { it.isISOControl() })
            throw SrapProtocolException("nearby_prove_arguments")
        if (!SrapCrypto.constantTimeEquals(ch.commitment, SrapNearbyCrypto.commitment(ch.fingerprint, nonce)))
            return fail(id, ProtocolError.PERMISSION_REQUIRED, "invalid_nearby_proof")
        val transcript = SrapNearbyCrypto.transcript(invite.inviteId, ch.phoneNonce, nonce,
            androidFingerprint, ch.fingerprint, minor)
        if (!SrapCrypto.verifyEcdsaP256Sha256(ch.publicKey, transcript, signature))
            return fail(id, ProtocolError.PERMISSION_REQUIRED, "invalid_nearby_proof")

        val request = PendingPairingRequest(invite.inviteIdB64, SrapCrypto.toHexUpper(ch.fingerprint),
            displayName, SrapCrypto.base64UrlEncodeNoPad(ch.publicKey), SrapNearbyCrypto.verificationCode(transcript))
        pending = request
        proofId = id
        if (!window.reserveNearbyConfirmation(request, ::scheduleDecision))
            return fail(id, ProtocolError.CANCELED, "confirmation_unavailable")
        return status(id, "pending")
    }

    private fun scheduleDecision() {
        try {
            executor.execute(::publishDecision)
        } catch (_: RejectedExecutionException) {
            closeTransport()
        }
    }

    private fun publishDecision() {
        val keepOpen = synchronized(this) {
            if (closed) return
            val request = pending ?: return
            val id = proofId ?: return
            if (active() && window.nearbyApproved(request)) {
                if (!confirmedSent) confirmedSent = status(id, "confirmed")
                confirmedSent
            } else {
                if (!confirmedSent) fail(id, ProtocolError.CANCELED, "pairing_canceled")
                false
            }
        }
        if (!keepOpen) closeTransport()
    }

    private fun finish(id: String, body: JsonObject): Boolean {
        if (body.fields.isNotEmpty() || id == proofId || id == challenge?.id)
            throw SrapProtocolException("nearby_finish_fields")
        val request = checkNotNull(pending)
        val saved = try {
            window.finishNearby(request) {
                peers.savePeer(TrustedPeer(request.peerFingerprintSha256, request.displayName,
                    request.publicKeyDerB64, System.currentTimeMillis()))
            }
        } catch (_: Exception) {
            return fail(id, ProtocolError.IO_FAILURE, "trust_store_write_failed")
        }
        if (!saved) return fail(id, ProtocolError.CANCELED, "pairing_window_closed")
        status(id, "done")
        return false
    }

    private fun bytes(body: JsonObject, name: String, max: Int): ByteArray =
        SrapCrypto.base64UrlDecodeNoPad(SrapCodec.requiredText(body, name, max))

    private fun status(id: String, value: String): Boolean =
        send(SrapControlEnvelope("pair.result", StrictJson.obj("status" to StrictJson.str(value)), id = id))

    private fun fail(id: String, error: ProtocolError, reason: String): Boolean {
        sendError(id, error, reason)
        return false
    }

    @Synchronized
    fun close() {
        closed = true
        pending?.let(window::releasePending)
        pending = null
        challenge = null
    }
}
