package org.sonicroute.core

import java.io.Closeable
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

data class CaptureTargetSelection(
    val deviceMedia: Boolean = true,
    val appKeys: List<String> = emptyList()
) {
    init {
        require(deviceMedia && appKeys.isEmpty() || !deviceMedia && appKeys.isNotEmpty() && appKeys.size <= MAX_APPS)
        for (pkg in appKeys) require(NativeAppRoutingPipe.validPackage(pkg))
    }

    fun toJson(streamId: Long? = null): JsonObject = StrictJson.obj(
        "mode" to StrictJson.str(if (deviceMedia) MODE_DEVICE else MODE_APPS),
        "appKeys" to StrictJson.arr(appKeys.map(StrictJson::str)),
        "streamId" to streamId?.let(StrictJson::num)
    )

    companion object {
        const val MODE_DEVICE = "device_media"
        const val MODE_APPS = "apps"
        const val ACTION_REPLACE = "replace"
        const val ACTION_ADD = "add"
        const val ACTION_REMOVE = "remove"
        const val DYNAMIC_TARGETS_LIMIT = "dynamic_multi_v1"
        const val MAX_APPS = 32

        val DEVICE_MEDIA = CaptureTargetSelection(deviceMedia = true)

        fun apps(packages: List<String>): CaptureTargetSelection =
            CaptureTargetSelection(deviceMedia = false, appKeys = packages.distinct())

        fun parseAppKeys(value: JsonValue?, allowEmpty: Boolean = false): List<String>? {
            val arr = value as? JsonArray ?: return null
            if ((!allowEmpty && arr.items.isEmpty()) || arr.items.size > MAX_APPS) return null
            val out = LinkedHashSet<String>(arr.items.size)
            for (item in arr.items) {
                val pkg = (item as? JsonString)?.value ?: return null
                if (!NativeAppRoutingPipe.validPackage(pkg)) return null
                out.add(pkg)
            }
            return out.toList()
        }
    }
}

interface PlaybackCapture : Closeable {
    val sendVolume: CaptureSendVolume? get() = null
    /** Stereo PCM16 little endian, complete stereo frames. Closing unblocks a pending read. */
    fun read(buffer: ByteArray, offset: Int, count: Int): Int
}

interface SrapCaptureBridge {
    fun grantsCapture(session: String, peer: String): Boolean = false
    fun openCapture(session: String, revision: Long, peer: String, app: String): OperationResult<PlaybackCapture> =
        OperationResult.Failure(ProtocolError.NOT_IMPLEMENTED)
    fun openDeviceCapture(session: String, revision: Long, peer: String): OperationResult<PlaybackCapture> =
        OperationResult.Failure(ProtocolError.NOT_IMPLEMENTED)
    fun openAppsCapture(session: String, revision: Long, peer: String, appKeys: List<String>): OperationResult<PlaybackCapture> =
        if (appKeys.size == 1) openCapture(session, revision, peer, appKeys.single())
        else OperationResult.Failure(ProtocolError.NOT_IMPLEMENTED)
    fun readCaptureTargets(session: String, peer: String): OperationResult<CaptureTargetSelection> =
        OperationResult.Failure(ProtocolError.NOT_IMPLEMENTED)
    fun updateCaptureTargets(
        session: String,
        revision: Long,
        peer: String,
        mode: String,
        action: String,
        appKeys: List<String>
    ): OperationResult<CaptureTargetSelection> =
        OperationResult.Failure(ProtocolError.NOT_IMPLEMENTED)
}

/** Single authenticated connection, with the selected app(s) and peer checked when opening, switching and writing. */
internal class SrapCapture(
    private val bridge: SrapOperationBridge, private val events: Executor, private val streamId: () -> Long,
    private val current: () -> Boolean, private val send: (Long, ByteArray) -> Boolean,
    private val ended: (Long, ProtocolError) -> Unit
) : Closeable {
    private class Active(val id: Long, val session: String, val peer: String, val lease: OperationLease, val input: PlaybackCapture) {
        var sent = 0L
        var acknowledged = 0L
        var position = 0L
        var lastReadUs = 0L
        var enabled = false
        var pumping = false
        var activity = System.nanoTime()
        var deadline: java.util.concurrent.ScheduledFuture<*>? = null
    }
    private val lock = Any()
    private var active: Active? = null
    private var closed = false

    fun open(session: String, peer: String, revision: Long, params: JsonObject): OperationResult<JsonObject> {
        if (params.fields.size != 3 ||
            SrapCodec.requiredText(params, "encoding") != SrapPcmInput.FORMAT ||
            params["keepPhoneAudio"] != JsonBool(true)
        ) {
            return OperationResult.Failure(ProtocolError.INVALID_ARGUMENT, "requires_nonexclusive_pcm")
        }
        val deviceMedia = params["scope"] == JsonString(CaptureTargetSelection.MODE_DEVICE)
        val hasSingleApp = params.has("appKey")
        val hasAppList = params.has("appKeys")
        val modeCount = (if (deviceMedia) 1 else 0) + (if (hasSingleApp) 1 else 0) + (if (hasAppList) 1 else 0)
        if (modeCount != 1) {
            return OperationResult.Failure(ProtocolError.INVALID_ARGUMENT, "requires_nonexclusive_pcm")
        }
        val singleApp = if (hasSingleApp) SrapCodec.requiredText(params, "appKey") else null
        if (singleApp != null && singleApp.length !in 3..255) {
            return OperationResult.Failure(ProtocolError.INVALID_ARGUMENT, "requires_nonexclusive_pcm")
        }
        val appKeys: List<String> = when {
            deviceMedia -> emptyList()
            singleApp != null -> listOf(singleApp)
            else -> CaptureTargetSelection.parseAppKeys(params["appKeys"])
                ?: return OperationResult.Failure(ProtocolError.INVALID_ARGUMENT, "invalid_app_keys")
        }
        if (!current() || !bridge.grantsCapture(session, peer)) return OperationResult.Failure(ProtocolError.PERMISSION_REQUIRED)
        val snapshot = bridge.currentPermissionSnapshot()
        val deviceCap = snapshot.entry(Capability.CAPTURE_DEVICE)
        val dynamicTargets = deviceCap.status == CapabilityStatus.AVAILABLE &&
            deviceCap.limits["targets"] == CaptureTargetSelection.DYNAMIC_TARGETS_LIMIT
        val appCapAvailable = snapshot.entry(Capability.CAPTURE_APP).status == CapabilityStatus.AVAILABLE
        val grant = when {
            deviceMedia -> snapshot.acquireLease(Capability.CAPTURE_DEVICE, CaptureTargetSelection.MODE_DEVICE, revision)
            hasSingleApp && appCapAvailable -> snapshot.acquireLease(Capability.CAPTURE_APP, "other_app:$singleApp", revision)
            dynamicTargets -> snapshot.acquireLease(Capability.CAPTURE_DEVICE, CaptureTargetSelection.MODE_DEVICE, revision)
            hasAppList -> {
                val base = snapshot.acquireLease(Capability.CAPTURE_DEVICE, CaptureTargetSelection.MODE_DEVICE, revision)
                if (base is OperationResult.Failure) base
                else OperationResult.Failure(ProtocolError.UNSUPPORTED, "dynamic_targets_unavailable")
            }
            else -> snapshot.acquireLease(Capability.CAPTURE_APP, "other_app:$singleApp", revision)
        }
        if (grant !is OperationResult.Done) return grant as OperationResult.Failure
        if (synchronized(lock) { closed || active != null }) return OperationResult.Failure(ProtocolError.BUSY)
        val source = when {
            deviceMedia -> bridge.openDeviceCapture(session, revision, peer)
            hasSingleApp && appCapAvailable -> bridge.openCapture(session, revision, peer, singleApp!!)
            else -> bridge.openAppsCapture(session, revision, peer, appKeys)
        }
        if (source !is OperationResult.Done) return source as? OperationResult.Failure ?: OperationResult.Failure(ProtocolError.IO_FAILURE)
        val capture = Active(streamId(), session, peer, grant.value, source.value)
        val accepted = synchronized(lock) {
            if (closed || active != null || !authorized(capture)) false
            else { active = capture; armTimeout(capture, TIMEOUT_MS); true }
        }
        if (!accepted) { source.value.close(); return OperationResult.Failure(ProtocolError.STALE_SESSION) }
        return OperationResult.Done(StrictJson.obj("streamId" to StrictJson.num(capture.id),
            "encoding" to StrictJson.str(SrapPcmInput.FORMAT), "credit" to StrictJson.num(SrapPcmInput.WINDOW)))
    }

    fun readTargets(session: String, peer: String, revision: Long, params: JsonObject): OperationResult<JsonObject> {
        if (params.fields.isNotEmpty()) return OperationResult.Failure(ProtocolError.INVALID_ARGUMENT)
        if (!current() || !bridge.grantsCapture(session, peer)) return OperationResult.Failure(ProtocolError.PERMISSION_REQUIRED)
        val snapshot = bridge.currentPermissionSnapshot()
        val deviceCap = snapshot.entry(Capability.CAPTURE_DEVICE)
        val lease = if (deviceCap.status == CapabilityStatus.AVAILABLE) {
            snapshot.acquireLease(Capability.CAPTURE_DEVICE, CaptureTargetSelection.MODE_DEVICE, revision)
        } else {
            val appScope = snapshot.entry(Capability.CAPTURE_APP).scope.orEmpty()
            snapshot.acquireLease(Capability.CAPTURE_APP, appScope, revision)
        }
        if (lease is OperationResult.Failure) return lease
        val currentTargets = bridge.readCaptureTargets(session, peer)
        if (currentTargets !is OperationResult.Done) {
            return currentTargets as? OperationResult.Failure ?: OperationResult.Failure(ProtocolError.IO_FAILURE)
        }
        val stream = synchronized(lock) { active?.takeIf { it.session == session && it.peer == peer }?.id }
        return OperationResult.Done(currentTargets.value.toJson(stream))
    }

    fun updateTargets(session: String, peer: String, revision: Long, params: JsonObject): OperationResult<JsonObject> {
        if (params.has("uid") || params.fields.keys.any { it !in setOf("mode", "action", "appKeys") }) {
            return OperationResult.Failure(ProtocolError.INVALID_ARGUMENT)
        }
        val mode = (params["mode"] as? JsonString)?.value
            ?: return OperationResult.Failure(ProtocolError.INVALID_ARGUMENT)
        val action = if (params.has("action")) {
            (params["action"] as? JsonString)?.value ?: return OperationResult.Failure(ProtocolError.INVALID_ARGUMENT)
        } else CaptureTargetSelection.ACTION_REPLACE
        if (action !in setOf(CaptureTargetSelection.ACTION_REPLACE, CaptureTargetSelection.ACTION_ADD, CaptureTargetSelection.ACTION_REMOVE)) {
            return OperationResult.Failure(ProtocolError.INVALID_ARGUMENT)
        }
        val appKeys: List<String> = when (mode) {
            CaptureTargetSelection.MODE_DEVICE -> {
                if (action != CaptureTargetSelection.ACTION_REPLACE) return OperationResult.Failure(ProtocolError.INVALID_ARGUMENT)
                val parsed = if (params.has("appKeys")) CaptureTargetSelection.parseAppKeys(params["appKeys"], allowEmpty = true) else emptyList()
                if (parsed == null || parsed.isNotEmpty()) return OperationResult.Failure(ProtocolError.INVALID_ARGUMENT)
                emptyList()
            }
            CaptureTargetSelection.MODE_APPS -> {
                CaptureTargetSelection.parseAppKeys(params["appKeys"], allowEmpty = false)
                    ?: return OperationResult.Failure(ProtocolError.INVALID_ARGUMENT)
            }
            else -> return OperationResult.Failure(ProtocolError.INVALID_ARGUMENT)
        }
        if (!current() || !bridge.grantsCapture(session, peer)) return OperationResult.Failure(ProtocolError.PERMISSION_REQUIRED)
        val snapshot = bridge.currentPermissionSnapshot()
        val lease = snapshot.acquireLease(Capability.CAPTURE_DEVICE, CaptureTargetSelection.MODE_DEVICE, revision)
        if (lease is OperationResult.Failure) return lease
        if (snapshot.entry(Capability.CAPTURE_DEVICE).limits["targets"] != CaptureTargetSelection.DYNAMIC_TARGETS_LIMIT) {
            return OperationResult.Failure(ProtocolError.UNSUPPORTED, "dynamic_targets_unavailable")
        }
        val updated = bridge.updateCaptureTargets(session, revision, peer, mode, action, appKeys)
        if (updated !is OperationResult.Done) {
            return updated as? OperationResult.Failure ?: OperationResult.Failure(ProtocolError.IO_FAILURE)
        }
        val stream = synchronized(lock) { active?.takeIf { it.session == session && it.peer == peer }?.id }
        return OperationResult.Done(updated.value.toJson(stream))
    }

    fun credit(params: JsonObject): OperationResult<JsonObject> {
        val id = SrapCodec.requiredLong(params, "streamId")
        val consumed = SrapCodec.requiredLong(params, "consumedPackets")
        if (params.fields.size != 2) return OperationResult.Failure(ProtocolError.INVALID_ARGUMENT)
        val start: Active? = synchronized(lock) {
            val a = active?.takeIf { it.id == id } ?: return OperationResult.Failure(ProtocolError.STALE_SESSION)
            if ((!a.enabled && consumed != 0L) || consumed !in a.acknowledged..a.sent)
                return OperationResult.Failure(ProtocolError.INVALID_ARGUMENT)
            if (!a.enabled || a.acknowledged < consumed) a.activity = System.nanoTime()
            a.acknowledged = consumed
            a.enabled = true
            if (a.pumping || a.sent - consumed >= SrapPcmInput.WINDOW) null else { a.pumping = true; a }
        }
        if (start != null) events.execute { pump(start) }
        return OperationResult.Done(StrictJson.obj("streamId" to StrictJson.num(id), "consumedPackets" to StrictJson.num(consumed)))
    }

    private fun authorized(a: Active) = current() && bridge.grantsCapture(a.session, a.peer) &&
        a.lease.isValidFor(bridge.currentPermissionSnapshot(), requireExactCapabilityRevision = false)

    fun timing(): LongArray? = synchronized(lock) {
        active?.takeIf { it.lastReadUs > 0 }?.let { longArrayOf(it.id, it.position, it.lastReadUs) }
    }

    private fun pump(a: Active) {
        try {
            while (true) {
                synchronized(lock) {
                    if (active !== a) return
                    if (a.sent - a.acknowledged >= SrapPcmInput.WINDOW) { a.pumping = false; return }
                }
                if (!authorized(a)) { stop(a.id, ProtocolError.PERMISSION_LOST); return }
                val buffer = ByteArray(SrapPcmInput.HEADER + 3840)
                val size = a.input.read(buffer, SrapPcmInput.HEADER, 3840)
                val readUs = System.nanoTime() / 1000
                if (size !in 4..3840 || size % 4 != 0) { stop(a.id, ProtocolError.IO_FAILURE); return }
                val volume = a.input.sendVolume
                val percent = volume?.applyTo(buffer, SrapPcmInput.HEADER, size)
                synchronized(lock) {
                    if (active !== a) return
                    ByteBuffer.wrap(buffer).putInt(a.sent.toInt()).putLong(a.position)
                    a.position += size / 4
                    a.lastReadUs = readUs
                    a.sent++
                }
                if (!authorized(a) || !send(a.id, if (size == 3840) buffer else buffer.copyOf(SrapPcmInput.HEADER + size))) {
                    stop(a.id, ProtocolError.PERMISSION_LOST); return
                }
                if (percent != null) volume.sent(percent)
            }
        } catch (_: Exception) { stop(a.id, ProtocolError.IO_FAILURE) }
    }

    private fun armTimeout(a: Active, after: Long) {
        a.deadline = timer.schedule({
            synchronized(lock) {
                if (active !== a) return@schedule
                val remaining = TIMEOUT_MS - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - a.activity)
                if (remaining > 0) { armTimeout(a, remaining); return@schedule }
            }
            stop(a.id, ProtocolError.TIMEOUT)
        }, after, TimeUnit.MILLISECONDS)
    }

    fun revalidate() {
        val a = synchronized(lock) { active } ?: return
        if (!authorized(a)) stop(a.id, ProtocolError.PERMISSION_LOST)
    }

    fun stop(id: Long, reason: ProtocolError? = null): Boolean {
        val a = synchronized(lock) {
            val a = active?.takeIf { it.id == id } ?: return false
            active = null
            a.deadline?.cancel(false)
            a
        }
        runCatching { a.input.close() }
        if (reason != null) ended(id, reason)
        return true
    }

    override fun close() {
        val id = synchronized(lock) { closed = true; active?.id } ?: return
        stop(id)
    }

    private companion object {
        const val TIMEOUT_MS = 8000L
        val timer = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "SRAP capture deadline").apply { isDaemon = true } }
            .apply { removeOnCancelPolicy = true; setKeepAliveTime(5, TimeUnit.SECONDS); allowCoreThreadTimeOut(true) }
    }
}
