package org.sonicroute.platform

import android.os.Handler
import android.os.SystemClock
import org.sonicroute.core.CaptureTargetSelection
import org.sonicroute.core.OperationResult
import org.sonicroute.core.ProtocolError
import java.util.UUID

class LocalSharingRequest internal constructor(
    val session: String, val peer: String, val kind: String, val name: String,
    val targets: CaptureTargetSelection? = null,
    val localId: String = UUID.randomUUID().toString()
)

/** Main-looper state shared by the activity, notification and overlay. No permission tokens are stored here. */
internal class LocalSharingRequests(
    private val main: Handler,
    private val onState: (session: String, kind: String, state: String, reason: String?) -> Unit = { _, _, _, _ -> },
    private val changed: () -> Unit
) {
    private class Entry(val request: LocalSharingRequest, val expires: Long) {
        val wireIds = mutableSetOf<String>()
    }
    private data class Receipt(val session: String, val id: String)
    private val entries = mutableListOf<Entry>()
    private val retired = linkedMapOf<Receipt, Long>()
    private val lastPrompts = mutableMapOf<Pair<String, String>, Long>()
    private val expire = Runnable { expireDue() }
    var snapshot: List<LocalSharingRequest> = emptyList()
        private set
    var reviewing: String? = null
        private set

    // The handle rolls back only this call's new wire ID if the worker lost its deadline.
    // A retry of an already admitted ID owns no rollback; it must not withdraw the original.
    fun offer(
        session: String,
        peer: String,
        kind: String,
        name: String,
        wireId: String,
        targets: CaptureTargetSelection? = null
    ): OperationResult<AutoCloseable> {
        val now = SystemClock.elapsedRealtime()
        expireDue()
        retired.entries.removeAll { now >= it.value }
        if (Receipt(session, wireId) in retired) return OperationResult.Failure(ProtocolError.CANCELED)
        val repeated = entries.find { it.request.session == session && wireId in it.wireIds }
        if (repeated != null) return if (repeated.request.kind == kind) OperationResult.Done(AutoCloseable {})
            else OperationResult.Failure(ProtocolError.INVALID_ARGUMENT)
        val equivalent = entries.find { it.request.session == session && it.request.kind == kind }
        if (equivalent != null) {
            if (equivalent.wireIds.size >= MAX_WIRE_IDS) return OperationResult.Failure(ProtocolError.BUSY)
            equivalent.wireIds += wireId
            if (targets != null && reviewing != equivalent.request.localId && equivalent.request.targets != targets) {
                val updatedRequest = LocalSharingRequest(session, peer, kind, name, targets, equivalent.request.localId)
                val idx = entries.indexOf(equivalent)
                if (idx >= 0) {
                    val replacement = Entry(updatedRequest, equivalent.expires).apply { wireIds.addAll(equivalent.wireIds) }
                    entries[idx] = replacement
                    updated()
                    return OperationResult.Done(AutoCloseable { withdraw(replacement, wireId) })
                }
            }
            return OperationResult.Done(AutoCloseable { withdraw(equivalent, wireId) })
        }
        lastPrompts.entries.removeAll { now - it.value >= 4_000L }
        val source = peer to kind
        if (entries.size >= MAX_PENDING || source in lastPrompts) return OperationResult.Failure(ProtocolError.BUSY)
        val entry = Entry(LocalSharingRequest(session, peer, kind, name, targets), now + DEADLINE_MS).apply { wireIds += wireId }
        entries += entry
        lastPrompts[source] = now
        updated()
        return OperationResult.Done(AutoCloseable { withdraw(entry, wireId) })
    }

    fun claim(request: LocalSharingRequest): Boolean {
        expireDue()
        if (reviewing != null || entries.none { it.request === request }) return false
        reviewing = request.localId
        onState(request.session, request.kind, "reviewing", null)
        changed()
        return true
    }

    fun cancelFromPeer(session: String, kind: String): Boolean {
        expireDue()
        val match = entries.firstOrNull {
            it.request.session == session && it.request.kind == kind && reviewing != it.request.localId
        } ?: return false
        removeIf { it === match }
        return true
    }

    fun withdraw(session: String, wireId: String) {
        val entry = entries.firstOrNull { it.request.session == session && wireId in it.wireIds } ?: return
        withdraw(entry, wireId)
    }

    private fun withdraw(entry: Entry, wireId: String) {
        if (entry !in entries || !entry.wireIds.remove(wireId)) return
        retired[Receipt(entry.request.session, wireId)] = SystemClock.elapsedRealtime() + DEADLINE_MS
        while (retired.size > MAX_RECEIPTS) retired.remove(retired.keys.first())
        if (entry.wireIds.isEmpty()) removeIf { it === entry }
    }

    fun dismiss(request: LocalSharingRequest) {
        val existed = entries.any { it.request === request }
        removeIf { it.request === request }
        if (existed) onState(request.session, request.kind, "rejected", "user_rejected")
    }

    fun dismissById(localId: String): Boolean {
        val target = entries.firstOrNull { it.request.localId == localId }?.request ?: return false
        dismiss(target)
        return true
    }

    fun finish(id: String, granted: Boolean = false) {
        val target = entries.firstOrNull { it.request.localId == id }?.request
        removeIf { it.request.localId == id }
        if (target != null) {
            onState(target.session, target.kind, if (granted) "granted" else "canceled", if (granted) null else "consent_canceled")
        }
    }

    fun isReviewing(id: String, session: String, peer: String, kind: String): Boolean {
        expireDue()
        return reviewing == id && entries.any {
            it.request.localId == id && it.request.session == session && it.request.peer == peer && it.request.kind == kind
        }
    }

    fun retainSessions(current: (LocalSharingRequest) -> Boolean) = removeIf { !current(it.request) }

    fun clear() = removeIf { true }

    fun expireDue() {
        if (entries.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        val expired = entries.filter { now >= it.expires }.map { it.request }
        if (expired.isEmpty()) return
        removeIf { now >= it.expires }
        for (req in expired) onState(req.session, req.kind, "expired", "timeout")
    }

    private fun removeIf(remove: (Entry) -> Boolean) {
        if (entries.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        val removed = entries.removeAll {
            if (!remove(it)) return@removeAll false
            if (reviewing == it.request.localId) reviewing = null
            for (id in it.wireIds) retired[Receipt(it.request.session, id)] = now + DEADLINE_MS
            true
        }
        if (!removed) return
        while (retired.size > MAX_RECEIPTS) retired.remove(retired.keys.first())
        updated()
    }

    private fun updated() {
        snapshot = entries.map { it.request }
        main.removeCallbacks(expire)
        // All requests have the same TTL and retain insertion order. Only the first deadline needs a wakeup.
        entries.firstOrNull()?.let { main.postDelayed(expire, (it.expires - SystemClock.elapsedRealtime()).coerceAtLeast(0L)) }
        changed()
    }

    private companion object {
        const val DEADLINE_MS = 60_000L
        const val MAX_PENDING = 8
        const val MAX_WIRE_IDS = 8
        const val MAX_RECEIPTS = 128
    }
}
