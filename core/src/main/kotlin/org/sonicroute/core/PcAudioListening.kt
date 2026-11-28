package org.sonicroute.core

import java.util.Timer
import java.util.TimerTask

enum class PcAudioOffer { UNKNOWN, AVAILABLE, NEEDS_AUTHORIZATION, UNSUPPORTED }
enum class PcListenPhase { WAITING, PLAYING, STOPPED, DECLINED, FAILED, NO_AUDIO, APPROVAL_TIMED_OUT }
data class PcAudioSource(val session: String, val peer: String, val offer: PcAudioOffer)
data class PcAudioSelection(val source: PcAudioSource, val phase: PcListenPhase, val request: String? = null)
data class PcListeningState(val sources: List<PcAudioSource> = emptyList(), val selection: PcAudioSelection? = null)

/** One local intention, bound to one authenticated peer/session and at most one of its PCM streams. */
internal class PcAudioListening(
    private val changed: (grantChanged: Boolean) -> Unit,
    private val stopTrack: (session: String, request: String, stream: Long) -> Unit,
    private val schedule: (Long, () -> Unit) -> AutoCloseable = { delay, run ->
        val timer = Timer("SonicRoute-PC-audio-start", true)
        timer.schedule(object : TimerTask() { override fun run() = run.invoke() }, delay)
        AutoCloseable { timer.cancel() }
    }
) {
    private val sources = linkedMapOf<String, PcAudioSource>()
    private var selection: PcAudioSelection? = null
    private var stream: Long? = null
    private var timeout: AutoCloseable? = null
    private val pcRequests = mutableMapOf<String, MutableSet<String>>()
    private var requestedByComputer = false

    @Synchronized fun snapshot() = PcListeningState(sources.values.toList(), selection)

    fun connected(sid: String, peer: String) {
        synchronized(this) { sources[sid] = PcAudioSource(sid, peer, PcAudioOffer.UNKNOWN) }
        changed(false)
    }

    fun offer(sid: String, peer: String, next: PcAudioOffer): Boolean {
        val invalidate = synchronized(this) {
            val old = sources[sid] ?: return false
            if (old.peer != peer) return false
            if (old.offer == next) return true
            val updated = old.copy(offer = next)
            sources[sid] = updated
            if (selection?.source?.session == sid) {
                selection = selection?.copy(source = updated)
                if (old.offer == PcAudioOffer.NEEDS_AUTHORIZATION && next == PcAudioOffer.AVAILABLE)
                    selection?.request?.let { armTimeout(updated, it) }
            }
            selection?.takeIf { it.source.session == sid && (next == PcAudioOffer.UNSUPPORTED ||
                old.offer == PcAudioOffer.AVAILABLE && next != PcAudioOffer.AVAILABLE) }?.request
        }
        if (invalidate == null || !end(sid, invalidate, PcListenPhase.DECLINED)) changed(false)
        return true
    }

    fun request(sid: String, peer: String, computerToken: String? = null): Boolean {
        synchronized(this) {
            val source = sources[sid] ?: return false
            if (source.peer != peer || source.offer !in setOf(PcAudioOffer.AVAILABLE, PcAudioOffer.NEEDS_AUTHORIZATION) ||
                (computerToken != null && !computerToken.matches(Regex("[0-9a-f]{32}")))) return false
            if (selection?.request != null) return computerToken != null && requestedByComputer && grant(sid, peer) == computerToken
            if (computerToken != null) {
                val used = pcRequests.getOrPut(sid) { mutableSetOf() }
                if (used.size >= 256 || !used.add(computerToken)) return false
            }
            requestedByComputer = computerToken != null
            val token = computerToken ?: SrapCrypto.randomSessionId()
            selection = PcAudioSelection(source, PcListenPhase.WAITING, token)
            armTimeout(source, token)
        }
        changed(true)
        return true
    }

    private fun armTimeout(source: PcAudioSource, token: String) {
        timeout?.close()
        val needsApproval = !requestedByComputer && source.offer == PcAudioOffer.NEEDS_AUTHORIZATION
        timeout = schedule(if (needsApproval) 120_000L else 30_000L) {
            end(source.session, token, if (needsApproval) PcListenPhase.APPROVAL_TIMED_OUT else PcListenPhase.NO_AUDIO)
        }
    }

    @Synchronized fun grant(sid: String, peer: String): String? =
        selection?.takeIf { it.source.session == sid && it.source.peer == peer }?.request

    @Synchronized fun bind(sid: String, peer: String, token: String, streamId: Long): Boolean {
        if (grant(sid, peer) != token || (!requestedByComputer && sources[sid]?.offer != PcAudioOffer.AVAILABLE) || stream != null) return false
        stream = streamId
        return true
    }

    @Synchronized fun owns(sid: String, token: String, streamId: Long): Boolean =
        selection?.let { it.source.session == sid && it.request == token &&
            (requestedByComputer || it.source.offer == PcAudioOffer.AVAILABLE) } == true && stream == streamId

    fun written(sid: String, token: String, streamId: Long) {
        synchronized(this) {
            if (!owns(sid, token, streamId) || selection?.phase != PcListenPhase.WAITING) return
            selection = selection?.copy(phase = PcListenPhase.PLAYING)
            timeout?.close()
            timeout = null
        }
        changed(false)
    }

    fun end(sid: String, token: String, phase: PcListenPhase): Boolean {
        val bound = synchronized(this) {
            val old = selection ?: return false
            if (old.source.session != sid || old.request != token) return false
            if (phase == PcListenPhase.NO_AUDIO && old.phase != PcListenPhase.WAITING) return false
            if (phase == PcListenPhase.APPROVAL_TIMED_OUT && old.source.offer != PcAudioOffer.NEEDS_AUTHORIZATION) return false
            selection = old.copy(phase = phase, request = null)
            requestedByComputer = false
            timeout?.close()
            timeout = null
            stream.also { stream = null }
        }
        if (bound != null) stopTrack(sid, token, bound)
        changed(true)
        return true
    }

    fun disconnected(sid: String) {
        val changedGrant = synchronized(this) {
            if (sources.remove(sid) == null) return
            pcRequests.remove(sid)
            if (selection?.source?.session != sid) false else {
                val hadGrant = selection?.request != null
                selection = null
                requestedByComputer = false
                stream = null
                timeout?.close()
                timeout = null
                hadGrant
            }
        }
        changed(changedGrant)
    }

    fun close() {
        val old: PcAudioSelection?
        val bound: Long?
        synchronized(this) {
            if (sources.isEmpty() && selection == null) return
            old = selection
            bound = stream
            sources.clear()
            pcRequests.clear()
            selection = null
            requestedByComputer = false
            stream = null
            timeout?.close()
            timeout = null
        }
        if (old?.request != null && bound != null) stopTrack(old.source.session, old.request, bound)
        changed(old?.request != null)
    }
}
