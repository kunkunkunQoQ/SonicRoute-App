package org.sonicroute.platform

import org.sonicroute.core.CompatibilityEventLog

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PatternMatcher
import moe.shizuku.server.IShizukuService
import org.sonicroute.core.AppCatalogEntry
import org.sonicroute.core.Backend
import org.sonicroute.core.BackendReading
import org.sonicroute.core.BackendStatus
import org.sonicroute.core.LocalCopyGain
import org.sonicroute.core.LocalCopyGainRequests
import org.sonicroute.core.NativeAppRoutingPipe
import org.sonicroute.core.PermissionSnapshot
import rikka.shizuku.Shizuku

data class NativeAppOutput(val id: Int, val type: Int, val address: String, val name: String)

data class NativeAppRoutingState(
    val phase: String = "idle",
    val reason: String = "",
    val packageName: String = "",
    val targetId: Int = 0,
    val originalDeviceIds: List<Int> = emptyList(),
    val actualDeviceIds: List<Int> = emptyList(),
    val isLocalCopy: Boolean = false,
    val copyGainPercent: Int? = null,
    val copyGainPending: Boolean = false,
    val targetIds: List<Int> = if (targetId > 0) listOf(targetId) else emptyList()
) {
    val active: Boolean get() = phase in setOf("applying", "copying", "waiting_playback", "verified", "copy_verified", "restoring")
    val copyTargetsVerified: Boolean get() = isLocalCopy && phase == "copy_verified" &&
        targetIds.isNotEmpty() && actualDeviceIds.isNotEmpty() && actualDeviceIds.toSet() == targetIds.toSet()
}

/** One local user's selection owns one non-daemon Shizuku service and its render policy. */
internal class NativeAppRouting(private val context: Context, private val changed: () -> Unit,
                               private val rootAccessLost: (Long, BackendReading) -> Unit) {
    private var deniedBackend: Pair<Backend, Long>? = null
    private val main = Handler(Looper.getMainLooper())
    private var binding: Binding? = null
    var state = NativeAppRoutingState()
        private set

    fun physicalOutputs(): List<NativeAppOutput> = runCatching {
        val audio = context.getSystemService(AudioManager::class.java)
        audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter(NativeAppRoutingService::physical).map {
            NativeAppOutput(it.id, it.type, it.address.orEmpty(), it.productName?.toString().orEmpty())
        }
    }.getOrDefault(emptyList())

    fun apply(app: AppCatalogEntry, output: NativeAppOutput, snapshot: PermissionSnapshot, savedSigner: String? = null) {
        start(app, listOf(output), snapshot, savedSigner)
    }

    fun playCopy(app: AppCatalogEntry, output: NativeAppOutput, snapshot: PermissionSnapshot, savedSigner: String? = null) {
        start(app, listOf(output), snapshot, savedSigner, localCopy = true)
    }

    fun playCopy(app: AppCatalogEntry, outputs: List<NativeAppOutput>, snapshot: PermissionSnapshot, savedSigner: String? = null) {
        val unique = outputs.distinctBy { it.id }
        if (unique.isEmpty()) return
        start(app, unique, snapshot, savedSigner, localCopy = true)
    }

    fun readOutput(app: AppCatalogEntry, snapshot: PermissionSnapshot, savedSigner: String? = null) {
        if (binding?.let { it.outputs.isEmpty() && it.app.packageName == app.packageName && it.app.uid == app.uid &&
                (savedSigner == null || it.signer == savedSigner) } == true) return
        start(app, emptyList(), snapshot, savedSigner)
    }

    fun cancelRead() {
        val current = binding
        if (current != null) {
            if (current.outputs.isEmpty()) finish(current, "idle", "", NativeAppRoutingState())
        } else if (state.targetId == 0 && state.phase != "idle") update(NativeAppRoutingState())
    }

    private fun start(app: AppCatalogEntry, outputs: List<NativeAppOutput>, snapshot: PermissionSnapshot, savedSigner: String?, localCopy: Boolean = false) {
        cancelRead()
        if (binding != null) return
        val primary = outputs.firstOrNull()
        val ids = outputs.map { it.id }
        val phase = when { primary == null -> "reading"; localCopy -> "copying"; else -> "applying" }
        val candidate = NativeAppRoutingState(phase, "", app.packageName, primary?.id ?: 0, isLocalCopy = localCopy, targetIds = ids)
        if (!ready(snapshot)) { update(candidate.copy(phase = "error", reason = "routing_permission_required")); return }
        val available = physicalOutputs()
        if (outputs.isNotEmpty() && (outputs.size > NativeAppRoutingPipe.MAX_COPY_TARGETS || outputs.any { it !in available })) {
            update(candidate.copy(phase = "error", reason = "target_disconnected")); return
        }
        val signer = runCatching { NativeAppRoutingIdentity.packageSigner(context, app.packageName) }.getOrNull()
        if (signer == null || savedSigner != null && signer != savedSigner) {
            update(candidate.copy(phase = "error", reason = "ambiguous_app_identity")); return
        }
        val operation = when {
            primary == null -> NativeAppRoutingPipe.OBSERVE
            localCopy && outputs.size > 1 -> NativeAppRoutingPipe.COPY_MULTI
            localCopy -> NativeAppRoutingPipe.COPY
            else -> NativeAppRoutingPipe.APPLY
        }
        val next = Binding(app, signer, outputs, snapshot.active, snapshot.generation, operation)
        binding = next
        update(candidate)
        if (binding !== next) return
        main.postDelayed(next.timeout, 10000L)
        try {
            if (primary != null) next.watchPackage()
            if (snapshot.active == Backend.DIRECT_ROOT) {
                next.direct = NativeDirectAppRouting(context, app, signer, outputs, operation, next.observer, {
                    main.post { if (binding === next) next.connected = true }
                }, { reading ->
                    if (binding === next) {
                        finish(next, "released", "direct_authorization_unconfirmed")
                        rootAccessLost(next.generation, reading)
                    }
                }) {
                    main.post { finish(next, "released", "backend_closed") }
                }.also { it.start() }
            } else Shizuku.bindUserService(next.args, next)
        } catch (_: Exception) { finish(next, "error", "backend_unavailable") }
    }

    fun backendChanged(s: PermissionSnapshot) {
        if (deniedBackend != null && (deniedBackend != (s.active to s.generation) || s.backends[s.active]?.status != BackendStatus.READY)) {
            deniedBackend = null
            if (state.reason == "platform_routing_permission_denied") update(NativeAppRoutingState())
        }
        val b = binding ?: return
        if (s.active != b.backend || s.generation != b.generation || s.backends[s.active]?.status != BackendStatus.READY) {
            finish(b, "released", "backend_closed")
        }
    }

    fun restore() {
        val b = binding ?: return
        if (b.outputs.isEmpty()) { cancelRead(); return }
        if (state.phase == "restoring") return
        val api = b.api
        if (api == null && b.direct == null) { finish(b, "released", "operation_canceled"); return }
        main.removeCallbacks(b.timeout)
        main.postDelayed(b.timeout, 5000L)
        b.clearGain(keepLatest = false)
        update(state.copy(phase = "restoring", reason = "", copyGainPercent = null, copyGainPending = false))
        try {
            val direct = b.direct
            if (direct != null) direct.restore() else api?.restoreRoute(b.observer)
        } catch (_: Exception) { finish(b, "released", "backend_closed") }
    }

    internal val activeAppLabel get() = binding?.app?.label

    internal fun foregroundPlaybackUnavailable(savedPreference: Boolean) {
        binding?.takeIf { it.outputs.isNotEmpty() }?.let {
            finish(it, "error", if (savedPreference) "local_rule_foreground_denied" else "local_playback_foreground_denied")
        }
    }

    internal fun copyMuteChange() = binding?.gains?.muteChange()?.takeIf {
        state.copyTargetsVerified && !state.copyGainPending && state.copyGainPercent == it.from.percent
    }

    internal fun stepCopyGain(increase: Boolean): Boolean {
        val percent = binding?.gains?.stepTarget(increase) ?: return false
        return setCopyGain(state.packageName, percent)
    }

    /** Returns whether the command was accepted. Only the target track's playback-head reply changes the displayed gain. */
    fun setCopyGain(packageName: String, percent: Int): Boolean {
        val b = binding ?: return false
        val primary = b.primaryOutput ?: return false
        if (percent !in 0..100 || !NativeAppRoutingPipe.isCopyOperation(b.operation) || !b.connected || b.app.packageName != packageName ||
            !state.copyTargetsVerified || state.copyGainPercent == null) return false
        if (!b.gains.awaitingReply && b.backend != Backend.DIRECT_ROOT && !shizukuGranted(b.backend)) {
            finish(b, "released", "routing_permission_required")
            return false
        }
        val gain = b.gains.request(percent) ?: return true
        return try {
            val direct = b.direct
            if (direct != null) check(direct.setCopyGain(gain))
            else requireNotNull(b.api).setCopyGain(packageName, primary.id, gain.requestId, gain.percent, b.observer)
            main.postDelayed(b.gainTimeout, 4000)
            if (!state.copyGainPending) update(state.copy(copyGainPending = true))
            true
        } catch (_: Exception) { finish(b, "released", "backend_closed"); false }
    }

    private fun ready(s: PermissionSnapshot): Boolean {
        if (s.backends[s.active]?.status != BackendStatus.READY) return false
        return if (s.active == Backend.DIRECT_ROOT) s.backends[Backend.DIRECT_ROOT]?.uid == 0 else shizukuGranted(s.active)
    }

    private fun shizukuGranted(backend: Backend): Boolean {
        val expected = when (backend) { Backend.SHIZUKU_SHELL -> 2000; Backend.SHIZUKU_ROOT -> 0; else -> return false }
        return runCatching {
            val service = Shizuku.getBinder() ?: return@runCatching false
            service.isBinderAlive && Shizuku.getUid() == expected && IShizukuService.Stub.asInterface(service).checkSelfPermission() &&
                Shizuku.getBinder() === service
        }.getOrDefault(false)
    }

    private inner class Binding(val app: AppCatalogEntry, val signer: String, val outputs: List<NativeAppOutput>, val backend: Backend, val generation: Long, val operation: Int)
        : ServiceConnection, IBinder.DeathRecipient {
        val primaryOutput: NativeAppOutput? get() = outputs.firstOrNull()
        val expectedIds: Set<Int> = outputs.mapTo(HashSet()) { it.id }
        var packageReceiver: BroadcastReceiver? = null
            private set

        fun watchPackage() {
            // Standalone Shizuku and su processes may have no application thread registered with Android.
            val filter = IntentFilter(Intent.ACTION_PACKAGE_REMOVED).apply {
                addAction(Intent.ACTION_PACKAGE_REPLACED)
                addDataScheme("package")
                addDataSchemeSpecificPart(app.packageName, PatternMatcher.PATTERN_LITERAL)
            }
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.data?.schemeSpecificPart == app.packageName) finish(this@Binding, "released", "app_removed")
                }
            }
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, null, main, Context.RECEIVER_NOT_EXPORTED)
            else context.registerReceiver(receiver, filter, null, main)
            packageReceiver = receiver
        }

        val args by lazy(LazyThreadSafetyMode.NONE) {
            Shizuku.UserServiceArgs(ComponentName(context.packageName, NativeAppRoutingService::class.java.name))
                .daemon(false).apply {
                    if (outputs.isEmpty()) tag("read-" + java.util.UUID.randomUUID()).processNameSuffix("app_route_read")
                    else processNameSuffix("app_route")
                }.debuggable(false).version(5)
        }
        var api: INativeAppRouting? = null
        var direct: NativeDirectAppRouting? = null
        var connected = false
        val gains = LocalCopyGainRequests()
        val gainTimeout = Runnable {
            if (gains.awaitingReply) finish(this, "error", "copy_output_unverified")
        }
        fun clearGain(keepLatest: Boolean) {
            main.removeCallbacks(gainTimeout)
            gains.clearPending(keepLatest)
        }

        private fun confirmGain(target: Int, requestId: Long, percent: Int) {
            if (binding !== this || state.phase != "copy_verified") return
            if (!NativeAppRoutingPipe.isCopyOperation(operation) || primaryOutput?.id != target || !state.copyTargetsVerified ||
                percent !in 0..100 || requestId < 0) {
                finish(this, "error", "backend_invalid_result")
                return
            }
            val accepted = try { gains.confirm(LocalCopyGain(requestId, percent)) } catch (_: IllegalArgumentException) {
                finish(this, "error", "backend_invalid_result")
                return
            }
            if (!accepted) return
            if (backend != Backend.DIRECT_ROOT && !shizukuGranted(backend)) { finish(this, "released", "routing_permission_required"); return }
            main.removeCallbacks(gainTimeout)
            val next = gains.takeQueued()
            val confirmed = state.copy(copyGainPercent = percent, copyGainPending = next != null)
            if (state != confirmed) update(confirmed)
            if (next != null && binding === this) setCopyGain(app.packageName, next)
        }

        val timeout = Runnable { finish(this, "error", when {
            state.phase == "restoring" -> "release_readback_unavailable"
            !connected -> "backend_connection_timed_out"
            outputs.isEmpty() -> "device_readback_unavailable"
            NativeAppRoutingPipe.isCopyOperation(operation) -> "copy_output_unverified"
            else -> "target_readback_failed"
        }) }
        val observer = object : INativeAppRouteObserver.Stub() {
            override fun copyGainApplied(targetDeviceId: Int, requestId: Long, percent: Int) {
                main.post { confirmGain(targetDeviceId, requestId, percent) }
            }
            override fun routeState(phase: String, reason: String, originalDeviceIds: IntArray, actualDeviceIds: IntArray) { main.post {
                if (binding !== this@Binding) return@post
                if (!NativeAppRoutingPipe.acceptsResult(operation, phase)) {
                    finish(this@Binding, "error", "backend_invalid_result")
                    return@post
                }
                if (phase == "error" && reason == "platform_routing_permission_denied") deniedBackend = backend to generation
                if (phase == "copy_verified" && (reason != "local_copy_verified" || expectedIds.isEmpty() ||
                    actualDeviceIds.toSet() != expectedIds || originalDeviceIds.isEmpty() ||
                    originalDeviceIds.any { it <= 0 || it in expectedIds })) {
                    finish(this@Binding, "error", "copy_output_unverified")
                    return@post
                }
                val readback = state.copy(phase = phase, reason = reason, originalDeviceIds = originalDeviceIds.toList(),
                    actualDeviceIds = actualDeviceIds.toList(), copyGainPercent = null, copyGainPending = false)
                when (phase) {
                    "waiting_playback" -> if (outputs.isNotEmpty() && (state.phase == "applying" || state.phase == "copying" ||
                        NativeAppRoutingPipe.isCopyOperation(operation) && state.phase == "copy_verified")) {
                        main.removeCallbacks(timeout)
                        clearGain(keepLatest = true)
                        main.postDelayed(timeout, NativeAppRoutingPipe.PLAYBACK_WAIT_MS + 5000)
                        update(readback.copy(actualDeviceIds = emptyList()))
                    }
                    "verified", "copy_verified" -> if (state.phase == "applying" || state.phase == "copying" || state.phase == "waiting_playback") {
                        if (backend != Backend.DIRECT_ROOT && !shizukuGranted(backend)) {
                            finish(this@Binding, "released", "routing_permission_required")
                            return@post
                        }
                        main.removeCallbacks(timeout)
                        update(readback)
                    }
                    "observed" -> if (outputs.isEmpty()) {
                        if (backend == Backend.DIRECT_ROOT || shizukuGranted(backend)) finish(this@Binding, phase, reason, readback)
                        else finish(this@Binding, "released", "routing_permission_required")
                    }
                    "restored", "released", "error" -> finish(this@Binding, phase, reason, readback)
                }
            } }
        }
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) { main.post {
            if (binding !== this || api != null) return@post
            if (service == null || !service.pingBinder()) { finish(this, "error", "backend_unavailable"); return@post }
            if (!shizukuGranted(backend)) { finish(this, "released", "routing_permission_required"); return@post }
            try {
                val bound = INativeAppRouting.Stub.asInterface(service)
                api = bound
                connected = true
                service.linkToDeath(this, 0)
                val primary = primaryOutput
                if (primary == null) bound.readOutput(app.packageName, app.uid, signer, observer)
                else if (operation == NativeAppRoutingPipe.COPY_MULTI) {
                    bound.applyCopyRoutes(
                        app.packageName, app.uid, signer,
                        outputs.map { it.id }.toIntArray(),
                        outputs.map { it.type }.toIntArray(),
                        outputs.map { it.address }.toTypedArray(),
                        observer
                    )
                } else if (operation == NativeAppRoutingPipe.COPY) {
                    bound.applyCopyRoute(app.packageName, app.uid, signer, primary.id, primary.type, primary.address, observer)
                } else {
                    bound.applyRoute(app.packageName, app.uid, signer, primary.id, primary.type, primary.address, observer)
                }
            } catch (_: Exception) { finish(this, "error", "backend_unavailable") }
        } }
        override fun binderDied() { main.post { finish(this, "released", "backend_closed") } }
        override fun onServiceDisconnected(name: ComponentName?) = binderDied()
        override fun onBindingDied(name: ComponentName?) = binderDied()
        override fun onNullBinding(name: ComponentName?) { main.post { finish(this, "error", "backend_unavailable") } }
    }

    private fun finish(b: Binding, phase: String, reason: String,
                       result: NativeAppRoutingState = state.copy(phase = phase, reason = reason, actualDeviceIds = emptyList())) {
        if (binding !== b) return
        binding = null
        main.removeCallbacks(b.timeout)
        b.clearGain(keepLatest = false)
        b.packageReceiver?.let { runCatching { context.unregisterReceiver(it) } }
        // The app may lose contact with Shizuku while its private user service is still reachable.
        // Release only this observer's operation over that service's own binder as well.
        if (b.outputs.isNotEmpty()) runCatching { b.api?.restoreRoute(b.observer) }
        runCatching { b.api?.asBinder()?.unlinkToDeath(b, 0) }
        if (b.backend == Backend.DIRECT_ROOT) b.direct?.close()
        else runCatching { Shizuku.unbindUserService(b.args, b, true) }
        b.direct = null
        b.api = null
        update(result.copy(copyGainPercent = null, copyGainPending = false))
    }

    private fun update(next: NativeAppRoutingState) {
        if (compatibilityEvents.enabled && next.phase != state.phase) {
            val result = when (next.phase) {
                "verified", "copy_verified" -> CompatibilityEventLog.Result.STARTED
                "error" -> if (next.reason == "platform_routing_permission_denied") CompatibilityEventLog.Result.DENIED
                    else CompatibilityEventLog.Result.UNAVAILABLE
                "released" -> CompatibilityEventLog.Result.STOPPED
                else -> null
            }
            if (result != null) compatibilityEvents.record(CompatibilityEventLog.Feature.ROUTE, result)
        }
        state = next
        changed()
    }
}
