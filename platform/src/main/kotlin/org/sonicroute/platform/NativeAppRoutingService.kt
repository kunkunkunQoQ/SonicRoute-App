package org.sonicroute.platform

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.os.UserHandle
import org.sonicroute.core.DirectPlaybackLease
import org.sonicroute.core.LegacyPolicyPlayback
import org.sonicroute.core.LocalCopyGain
import org.sonicroute.core.NativeAppRouteEvidence
import org.sonicroute.core.NativeAppRoutingPipe
import org.sonicroute.core.NativeAudioSession
import org.sonicroute.core.NativeBluetoothPort
import org.sonicroute.core.NativeFlingerTrack
import org.sonicroute.core.NativeMediaMixRule
import org.sonicroute.core.NativePolicyTrack
import org.sonicroute.core.NativePlaybackContinuity
import org.sonicroute.core.NativeRouteIsolation
import org.sonicroute.core.OtherMediaPlayer
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/** A local user owns one physical render or playback copy, under the backend's actual routing permission. */
class NativeAppRoutingService internal constructor(private val context: Context?, private val directLease: DirectPlaybackLease?) : INativeAppRouting.Stub() {
    constructor(context: Context?) : this(context, null)
    constructor() : this(null)
    private val thread = HandlerThread("SonicRoute-app-route").apply { start() }
    private val handler = Handler(thread.looper)
    internal val callbackLooper: Looper get() = thread.looper
    /** Read only from the service looper, for the authenticated helper's own operation. */
    internal fun canContinueDirectPlayback() = route?.let { !it.restoring && it.verified } == true
    internal fun expireDirectLease() { finish("released", "direct_lease_expired") }
    private fun releaseIfExpired(): Boolean {
        if (directLease?.expired(SystemClock.elapsedRealtime()) != true) return false
        expireDirectLease()
        return true
    }
    private var route: Route? = null
    private class Route(val pkg: String, val uid: Int, val targets: List<AudioDeviceInfo>, val addresses: List<String>, val audio: AudioManager,
        val observer: INativeAppRouteObserver, val copy: Boolean, val caller: Int, val signer: String) {
        val target: AudioDeviceInfo get() = targets.first()
        val address: String get() = addresses.first()
        var evidence: NativeAppRouteEvidence? = null
        var isolation: NativeRouteIsolation? = null
        var continuity: NativePlaybackContinuity? = null
        var nativeSessions = emptySet<NativeAudioSession>()
        var rule: NativeMediaMixRule? = null
        var unregister: (() -> Unit)? = null
        var unregisterPatches: (() -> Unit)? = null
        var ownerDeath: IBinder.DeathRecipient? = null
        var forwarder: LocalAppAudioForwarder? = null
        var gain = LocalCopyGain()
        var copyPlayed = false
        var copySessionOutputs = emptyMap<Int, Set<Int>>()
        var verified = false
        var restoring = false
        var waiting = false
        var adapted = false
        var readbackDue = 0L
        var lastPlayers: Map<Int, Player>? = null
        val original get() = evidence?.original.orEmpty()
    }
    private val timeout = Runnable { checkRoute(deadline = true) }
    private val waitForPlayback = Runnable { checkRoute(sampleNative = true) }
    private val resumeCheck = Runnable { checkRoute(sampleNative = true) }
    private val retryReadback = Runnable { checkRoute(sampleNative = true) }
    private fun markWaiting(r: Route) {
        r.waiting = true
        notify(r.observer, "waiting_playback", if (r.copy) "waiting_copy_audio" else "resume_selected_app", r.original)
    }
    private val playback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) = checkRoute()
    }
    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            if (addedDevices.orEmpty().any(::physical)) checkRoute(sampleNative = true)
        }
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            if (removedDevices.orEmpty().any(::physical)) checkRoute(sampleNative = true)
        }
    }

    override fun applyRoute(packageName: String, expectedAppUid: Int, expectedSigner: String, targetDeviceId: Int, expectedType: Int,
                            expectedAddress: String, observer: INativeAppRouteObserver) {
        applyOwned(Binder.getCallingUid(), packageName, expectedAppUid, expectedSigner, targetDeviceId, expectedType, expectedAddress, observer)
    }

    override fun applyCopyRoute(packageName: String, expectedAppUid: Int, expectedSigner: String, targetDeviceId: Int, expectedType: Int,
                                expectedAddress: String, observer: INativeAppRouteObserver) {
        applyCopyOwned(Binder.getCallingUid(), packageName, expectedAppUid, expectedSigner, targetDeviceId, expectedType, expectedAddress, observer)
    }

    override fun applyCopyRoutes(packageName: String, expectedAppUid: Int, expectedSigner: String, targetDeviceIds: IntArray, expectedTypes: IntArray,
                                 expectedAddresses: Array<out String>, observer: INativeAppRouteObserver) {
        val count = targetDeviceIds.size
        if (count == 0 || count > NativeAppRoutingPipe.MAX_COPY_TARGETS || expectedTypes.size != count || expectedAddresses.size != count) {
            notify(observer, "error", "target_disconnected")
            return
        }
        val specs = List(count) { i -> NativeAppOutput(targetDeviceIds[i], expectedTypes[i], expectedAddresses[i], "") }
        applyCopyMultiOwned(Binder.getCallingUid(), packageName, expectedAppUid, expectedSigner, specs, observer)
    }

    override fun readOutput(packageName: String, expectedAppUid: Int, expectedSigner: String, observer: INativeAppRouteObserver) {
        readOwned(Binder.getCallingUid(), packageName, expectedAppUid, expectedSigner, observer)
    }

    internal fun readOwned(caller: Int, packageName: String, expectedAppUid: Int, expectedSigner: String, observer: INativeAppRouteObserver) {
        if (!owner(caller)) { notify(observer, "error", "unverified_caller"); return }
        handler.post {
            try {
                val (_, audio) = routingAccess(caller, packageName, expectedAppUid, expectedSigner)
                val ports = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter(::physical)
                val actual = physicalTracks(tracks(ports, candidates(audio, expectedAppUid), expectedAppUid).filterNot { it.mixerInactive }, ports)
                notify(observer, "observed", "current_output_verified", actual = actual)
            } catch (e: Exception) {
                notify(observer, "error", (e as? AppRouteDenied)?.reason ?: "device_readback_unavailable")
            }
        }
    }

    private fun routingAccess(caller: Int, pkg: String, uid: Int, signer: String): Pair<Context, AudioManager> {
        val ctx = context ?: throw AppRouteDenied("backend_context_unavailable")
        if (Process.myUid() !in setOf(0, 2000)) throw AppRouteDenied("routing_permission_required")
        if (ctx.checkPermission("android.permission.MODIFY_AUDIO_ROUTING", Process.myPid(), Process.myUid()) != PackageManager.PERMISSION_GRANTED)
            throw AppRouteDenied("platform_routing_permission_denied")
        val pm = ctx.packageManager
        if (pm.getApplicationInfo(pkg, 0).uid != uid || uid == caller || UserHandle.getUserHandleForUid(uid) != UserHandle.getUserHandleForUid(caller) ||
            uid % 100000 !in Process.FIRST_APPLICATION_UID..Process.LAST_APPLICATION_UID ||
            pm.getPackagesForUid(uid)?.singleOrNull() != pkg || NativeAppRoutingIdentity.packageSigner(ctx, pkg) != signer
        ) throw AppRouteDenied("ambiguous_app_identity")
        return ctx to (ctx.getSystemService(AudioManager::class.java) ?: throw AppRouteDenied("audio_service_unavailable"))
    }

    private fun physicalTracks(players: List<Player>, ports: List<AudioDeviceInfo>): Map<Int, Set<Int>> {
        if (players.isEmpty()) throw AppRouteDenied("no_active_media")
        val physicalIds = ports.map { it.id }.toSet()
        if (players.any { it.outputs.isEmpty() || !physicalIds.containsAll(it.outputs) }) throw AppRouteDenied("device_readback_unavailable")
        return players.associate { it.id to it.outputs }
    }

    internal fun applyOwned(caller: Int, packageName: String, expectedAppUid: Int, expectedSigner: String, targetDeviceId: Int, expectedType: Int,
                            expectedAddress: String, observer: INativeAppRouteObserver) {
        startRoute(caller, packageName, expectedAppUid, expectedSigner,
            listOf(NativeAppOutput(targetDeviceId, expectedType, expectedAddress, "")), observer, copy = false)
    }

    internal fun applyCopyOwned(caller: Int, packageName: String, expectedAppUid: Int, expectedSigner: String, targetDeviceId: Int, expectedType: Int,
                                expectedAddress: String, observer: INativeAppRouteObserver) {
        startRoute(caller, packageName, expectedAppUid, expectedSigner,
            listOf(NativeAppOutput(targetDeviceId, expectedType, expectedAddress, "")), observer, copy = true)
    }

    internal fun applyCopyMultiOwned(caller: Int, packageName: String, expectedAppUid: Int, expectedSigner: String,
                                     requestedTargets: List<NativeAppOutput>, observer: INativeAppRouteObserver) {
        startRoute(caller, packageName, expectedAppUid, expectedSigner, requestedTargets, observer, copy = true)
    }

    private fun startRoute(caller: Int, packageName: String, expectedAppUid: Int, expectedSigner: String,
                           requestedTargets: List<NativeAppOutput>, observer: INativeAppRouteObserver, copy: Boolean) {
        if (!owner(caller)) { notify(observer, "error", "unverified_caller"); return }
        handler.post {
            if (route != null) { notify(observer, "error", "route_busy"); return@post }
            try {
                if (requestedTargets.isEmpty() || requestedTargets.size > NativeAppRoutingPipe.MAX_COPY_TARGETS ||
                    requestedTargets.map { it.id }.distinct().size != requestedTargets.size) {
                    throw AppRouteDenied("target_disconnected")
                }
                val uid = expectedAppUid
                val (_, audio) = routingAccess(caller, packageName, uid, expectedSigner)
                val ports = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter(::physical)
                val resolvedTargets = requestedTargets.map { spec ->
                    target(ports, spec.type, spec.address, spec.id) ?: throw AppRouteDenied("target_disconnected")
                }
                val resolvedAddresses = requestedTargets.map { it.address }
                val current = Route(packageName, uid, resolvedTargets, resolvedAddresses, audio, observer, copy, caller, expectedSigner)
                route = current
                val death = IBinder.DeathRecipient { handler.post { if (route === current) finish("released", "owner_closed") } }
                current.ownerDeath = death
                observer.asBinder().linkToDeath(death, 0)
                audio.registerAudioPlaybackCallback(playback, handler)
                audio.registerAudioDeviceCallback(devices, handler)
                if (!copy || Build.VERSION.SDK_INT < 31) current.unregisterPatches = observePatches(current)
                if (copy) markWaiting(current)
                handler.postDelayed(waitForPlayback, 2500)
                handler.postDelayed(resumeCheck, 8000)
                handler.postDelayed(timeout, NativeAppRoutingPipe.PLAYBACK_WAIT_MS)
                checkRoute()
            } catch (e: Exception) {
                val reason = (e as? AppRouteDenied)?.reason ?: if (copy) "capture_policy_unavailable" else "platform_route_unavailable"
                if (route == null) notify(observer, "error", reason) else finish("error", reason)
            }
        }
    }

    override fun restoreRoute(observer: INativeAppRouteObserver) {
        restoreOwned(Binder.getCallingUid(), observer)
    }

    override fun setCopyGain(packageName: String, targetDeviceId: Int, requestId: Long, percent: Int, observer: INativeAppRouteObserver) {
        if (requestId <= 0 || percent !in 0..100) return
        setCopyGainOwned(Binder.getCallingUid(), packageName, targetDeviceId, LocalCopyGain(requestId, percent), observer)
    }

    internal fun setCopyGainOwned(caller: Int, pkg: String, targetId: Int, gain: LocalCopyGain, observer: INativeAppRouteObserver) {
        if (!owner(caller)) return
        handler.post {
            val r = route ?: return@post
            if (releaseIfExpired()) return@post
            val forward = r.forwarder ?: return@post
            if (!r.copy || !r.verified || r.restoring || r.pkg != pkg || r.caller != caller || r.target.id != targetId ||
                r.observer.asBinder() != observer.asBinder() || gain.requestId <= r.gain.requestId) return@post
            try {
                routingAccess(caller, r.pkg, r.uid, r.signer)
                if (forward.refreshOutput() == null) return@post
                r.gain = gain
                forward.requestedGain = gain
            } catch (e: Exception) { finish("error", (e as? AppRouteDenied)?.reason ?: "copy_output_unverified") }
        }
    }

    internal fun restoreOwned(caller: Int, observer: INativeAppRouteObserver) {
        if (!owner(caller)) return
        handler.post {
            val current = route ?: return@post
            if (current.observer.asBinder() != observer.asBinder() || current.restoring) return@post
            if (current.copy && current.copyPlayed) { finish("released", "local_copy_stopped"); return@post }
            if (!current.verified) { finish("released", "operation_canceled"); return@post }
            current.restoring = true
            try {
                current.unregister?.invoke()
                current.unregister = null
                handler.removeCallbacks(timeout)
                handler.postDelayed(timeout, 2500)
                checkRoute(sampleNative = true)
            } catch (_: Exception) { finish("error", "policy_release_failed") }
        }
    }

    private fun owner(caller: Int) = runCatching {
        val pm = context?.packageManager ?: return@runCatching false
        pm.getPackageUid(NativeAppRoutingPipe.OWNER, 0) == caller && pm.getPackagesForUid(caller)?.singleOrNull() == NativeAppRoutingPipe.OWNER
    }.getOrDefault(false)

    private fun target(ports: List<AudioDeviceInfo>, type: Int, address: String, id: Int): AudioDeviceInfo? {
        // A selected anonymized address must resolve unambiguously in the privileged port list.
        return ports.singleOrNull {
            it.type == type && (if (bluetooth(type)) NativeBluetoothPort.matches(address, it.address) else address == it.address)
        }?.takeIf { it.id == id }
    }

    private fun bluetooth(type: Int) = type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
        type == AudioDeviceInfo.TYPE_BLE_SPEAKER || type == AudioDeviceInfo.TYPE_HEARING_AID

    private fun observePatches(r: Route): () -> Unit {
        // A change of physical patch can move a shared output thread without changing any Java
        // player's state or adding a device. Listen only for the lifetime of this operation.
        val listener = Class.forName("android.media.AudioManager\$OnAudioPortUpdateListener")
        val pending = AtomicBoolean()
        val check = Runnable { pending.set(false); if (route === r) checkRoute(sampleNative = true) }
        val proxy = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(listener)) { self, method, args ->
            when (method.name) {
                "hashCode" -> System.identityHashCode(self)
                "equals" -> self === args?.firstOrNull()
                "toString" -> "SonicRoute audio patch listener"
                "onAudioPatchListUpdate" -> { if (pending.compareAndSet(false, true)) handler.post(check); null }
                "onServiceDied" -> { handler.post { if (route === r) finish("released", "backend_closed") }; null }
                else -> null
            }
        }
        val manager = AudioManager::class.java
        val unregister = manager.getMethod("unregisterAudioPortUpdateListener", listener)
        manager.getMethod("registerAudioPortUpdateListener", listener).invoke(r.audio, proxy)
        return { unregister.invoke(r.audio, proxy); handler.removeCallbacks(check) }
    }

    private fun checkRoute(deadline: Boolean = false, sampleNative: Boolean = false) {
        val r = route ?: return
        if (releaseIfExpired()) return
        try {
            if (context?.packageManager?.getPackagesForUid(r.uid)?.singleOrNull() != r.pkg) { finish("released", "app_removed"); return }
            val ports = r.audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter(::physical)
            for (index in r.targets.indices) {
                val expectedTarget = r.targets[index]
                val expectedAddress = r.addresses[index]
                val endpoint = target(ports, expectedTarget.type, expectedAddress, expectedTarget.id)
                if (endpoint == null || bluetooth(expectedTarget.type) && !NativeBluetoothPort.matches(expectedTarget.address, endpoint.address)) {
                    finish("released", "target_disconnected"); return
                }
            }
            if (r.copy && r.audio.mode != AudioManager.MODE_NORMAL) { finish("released", "copy_audio_interrupted"); return }
            val candidates = candidates(r.audio, if (r.copy) r.uid else null)
            val framework = candidates.associate { it.first.id to it.first }
            if (!deadline && !sampleNative && framework == r.lastPlayers) return
            r.lastPlayers = framework
            if (!r.copy && r.rule == null && framework.values.none { it.uid == r.uid }) {
                waitForMedia(r, deadline)
                return
            }
            val all = tracks(ports, candidates, r.uid, r.nativeSessions).filterNot { it.mixerInactive }
            val live = all.filter { it.uid == r.uid }
            if (r.copy) {
                if (r.evidence == null) r.nativeSessions = live.filter { it.nativeOutput }.map { it.key }.toSet()
                checkCopy(r, live, ports, deadline)
                return
            }
            val currentSessions = framework.values.map { it.key }.toSet()
            r.nativeSessions = r.nativeSessions.intersect(currentSessions) + all.filter { it.nativeOutput }.map { it.key }
            val ids = ports.map { it.id }.toSet()
            val others = all.filter { it.uid != r.uid }.map {
                OtherMediaPlayer(it.uid, it.id, it.session, it.outputs.takeIf(ids::containsAll).orEmpty())
            }
            if (r.rule == null) {
                if (live.isEmpty()) waitForMedia(r, deadline) else beginRender(r, live, others, ports)
                return
            }
            if (!r.restoring) checkNotNull(r.isolation).check(others)?.let { throw AppRouteDenied(it) }
            val now = live.associate { it.id to it.outputs }
            val onTarget = now.isNotEmpty() && now.values.all { it == setOf(r.target.id) }
            val samePlayback = r.continuity?.matches(live.associate { it.id to (it.session to it.nativeOutput) }) == true
            val covered = live.all { r.rule?.covers(it.usage, it.session) == true }
            if (r.verified && !r.restoring && now.values.any { it.isEmpty() }) throw AppRouteDenied("device_readback_unavailable")
            clearReadbackRetry(r)
            when {
                r.restoring && r.evidence?.isRestored(now) == true -> finish("restored", "original_output_verified", now)
                r.restoring && (deadline || r.evidence == null) -> finish("released", "policy_released_readback_changed", now)
                r.restoring -> Unit
                onTarget && samePlayback && covered -> if (!r.verified) {
                    handler.removeCallbacks(timeout)
                    handler.removeCallbacks(waitForPlayback)
                    handler.removeCallbacks(resumeCheck)
                    r.verified = true
                    r.continuity?.verified(now.keys)
                    notify(r.observer, "verified", "physical_output_verified", r.original, now)
                } else Unit
                r.verified && live.isEmpty() -> finish("released", "playback_ended")
                !r.verified && !deadline && !r.adapted && !covered && live.any { it.nativeOutput } -> {
                    r.adapted = true
                    r.unregister?.invoke()
                    r.unregister = null
                    installRender(r, live)
                }
                deadline && live.isEmpty() -> finish("released", "no_active_media", now)
                r.verified || deadline -> finish("error", "target_readback_failed")
                else -> Unit
            }
        } catch (e: Exception) {
            val reason = (e as? AppRouteDenied)?.reason ?: "device_readback_unavailable"
            // A STARTED or patch callback can precede the new mixer's first physical device.
            // Give that event one bounded readback before releasing an otherwise healthy route.
            if (!r.copy && !deadline && reason in setOf("other_output_unverified", "device_readback_unavailable")) {
                val now = SystemClock.uptimeMillis()
                if (r.readbackDue == 0L) {
                    r.readbackDue = now + 650
                    handler.postAtTime(retryReadback, r.readbackDue)
                }
                if (now < r.readbackDue) return
            }
            finish("error", reason)
        }
    }

    private fun clearReadbackRetry(r: Route) {
        if (r.readbackDue == 0L) return
        r.readbackDue = 0L
        handler.removeCallbacks(retryReadback)
    }

    private fun waitForMedia(r: Route, deadline: Boolean) {
        clearReadbackRetry(r)
        if (deadline) finish("released", "no_active_media") else if (!r.waiting) markWaiting(r)
    }

    private fun beginRender(r: Route, live: List<Player>, others: List<OtherMediaPlayer>, ports: List<AudioDeviceInfo>) {
        val before = physicalTracks(live, ports)
        val evidence = NativeAppRouteEvidence(before, r.target.id)
        r.evidence = evidence
        if (evidence.isOnTarget(before)) { finish("released", "already_on_output", before); return }
        if (others.any { it.outputs.isEmpty() }) throw AppRouteDenied("other_output_unverified")
        val defaults = if (Build.VERSION.SDK_INT >= 33) runCatching {
            val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
            r.audio.getAudioDevicesForAttributes(attrs).map { it.id }.toSet().takeIf { ids -> ports.map { it.id }.containsAll(ids) }.orEmpty()
        }.getOrDefault(emptySet()) else emptySet()
        r.isolation = NativeRouteIsolation(others, r.target.id, defaults)
        r.continuity = NativePlaybackContinuity(before.keys, live.map { it.session }.filter { it > 0 }.toSet())
        clearReadbackRetry(r)
        installRender(r, live)
    }

    private fun knownPhysicalTracks(players: List<Player>, ports: List<AudioDeviceInfo>): Map<Int, Set<Int>> {
        val ids = ports.map { it.id }.toSet()
        return players.filter { it.outputs.isNotEmpty() && ids.containsAll(it.outputs) }.associate { it.id to it.outputs }
    }

    private fun checkCopy(r: Route, live: List<Player>, ports: List<AudioDeviceInfo>, deadline: Boolean) {
        if (live.isEmpty()) {
            suspendCopy(r)
            if (deadline) finish("released", if (r.copyPlayed) "playback_ended" else "no_active_media")
            return
        }
        val allowed = live.filter { it.captureAllowed }
        if (allowed.isEmpty()) { finish("error", "source_capture_blocked"); return }
        val now = knownPhysicalTracks(allowed, ports)
        if (allowed.any { it.session <= 0 } || now.size != allowed.size) {
            suspendCopy(r)
            if (deadline) finish("error", "device_readback_unavailable")
            return
        }
        if (r.copySessionOutputs.isEmpty()) {
            r.evidence = NativeAppRouteEvidence(now, r.target.id)
        }
        val targetIdSet = r.targets.mapTo(HashSet()) { it.id }
        if (now.values.any { ids -> ids.any { it in targetIdSet } }) { finish("released", "copy_same_output"); return }
        val bySession = allowed.groupBy { it.session }.mapValues { (_, players) -> players.flatMap { it.outputs }.toSet() }
        if (r.copySessionOutputs.isNotEmpty()) {
            val originalPorts = r.original.values.flatten().toSet()
            if (bySession.any { (session, ids) -> !originalPorts.containsAll(ids) || r.copySessionOutputs[session]?.let { it != ids } == true }) {
                finish("released", "copy_source_changed"); return
            }
        }
        r.copySessionOutputs = bySession
        val previous = r.forwarder
        // The regular UID/media mix covers overlapping tracks. When the last attested session
        // goes away, start a fresh PCM proof. A legacy mix also needs rebuilding for new sessions.
        if (previous != null && (allowed.any { !previous.covers(it.usage, it.session) } ||
                allowed.none { previous.hasSourceSession(it.session) })) suspendCopy(r)
        var forward = r.forwarder
        if (forward == null) {
            if (deadline) { finish("error", "copy_output_unverified"); return }
            val (ctx, _) = routingAccess(r.caller, r.pkg, r.uid, r.signer)
            forward = LocalAppAudioForwarder(handler, r.audio, r.targets, r.gain, { source, gain ->
                if (route === r && r.forwarder === source && r.verified && r.gain == gain && source.refreshOutput() != null)
                    notifyGain(r, gain)
            }, { source ->
                if (route === r && r.forwarder === source) checkRoute(sampleNative = true)
            }, { source, reason ->
                if (route === r && r.forwarder === source) finish("error", reason)
            })
            r.forwarder = forward
            forward.start(ctx, r.uid, allowed.map { it.usage }.toSet(), allowed.map { it.session }.toSet())
            return
        }
        val copyOutputs = forward.refreshOutput(sourceReadBack = true)
        if (route !== r) return
        if (!r.verified && forward.consumedSignal && copyOutputs != null) {
            routingAccess(r.caller, r.pkg, r.uid, r.signer)
            handler.removeCallbacks(timeout)
            handler.removeCallbacks(waitForPlayback)
            handler.removeCallbacks(resumeCheck)
            r.verified = true
            r.copyPlayed = true
            // These are copy-output IDs. The source's physical route has separate evidence.
            notify(r.observer, "copy_verified", "local_copy_verified", r.original, copyOutputs = copyOutputs)
            forward.appliedGain?.takeIf { it == r.gain }?.let { notifyGain(r, it) }
        } else if (deadline) {
            finish("error", when {
                !forward.receivedFrames -> "copy_stream_failed"
                copyOutputs == null || forward.sawSignal -> "copy_output_unverified"
                else -> "capture_silent"
            })
        }
    }

    private fun suspendCopy(r: Route) {
        val previous = r.forwarder ?: return
        previous.close()
        r.forwarder = null
        if (r.verified) {
            r.verified = false
            markWaiting(r)
            handler.postDelayed(waitForPlayback, 2500)
            handler.postDelayed(resumeCheck, 8000)
            handler.postDelayed(timeout, NativeAppRoutingPipe.PLAYBACK_WAIT_MS)
        }
    }

    private fun notifyGain(route: Route, gain: LocalCopyGain) {
        runCatching { route.observer.copyGainApplied(route.target.id, gain.requestId, gain.percent) }
    }

    private fun finish(phase: String, reason: String, now: Map<Int, Set<Int>> = emptyMap()) {
        val r = route ?: return
        route = null
        clearReadbackRetry(r)
        handler.removeCallbacks(timeout)
        handler.removeCallbacks(waitForPlayback)
        handler.removeCallbacks(resumeCheck)
        val copyRelease = runCatching { r.forwarder?.close() }
        val release = runCatching { r.unregister?.invoke() }
        runCatching { r.unregisterPatches?.invoke() }
        runCatching { r.audio.unregisterAudioPlaybackCallback(playback) }
        runCatching { r.audio.unregisterAudioDeviceCallback(devices) }
        runCatching { r.ownerDeath?.let { r.observer.asBinder().unlinkToDeath(it, 0) } }
        val releaseFailed = release.isFailure || copyRelease.isFailure
        notify(r.observer, if (releaseFailed) "error" else phase, if (releaseFailed) "policy_release_failed" else reason,
            r.original, if (releaseFailed || phase == "error") emptyMap() else now)
    }

    private data class Player(val uid: Int, val id: Int, val session: Int, val usage: Int, val legacy: Boolean, val outputs: Set<Int>,
                              val captureAllowed: Boolean, val nativeOutput: Boolean = false, val mixerInactive: Boolean = false) {
        val key get() = NativeAudioSession(uid, session)
    }

    private val getSession by lazy { runCatching { AudioPlaybackConfiguration::class.java.getMethod("getSessionId") }.getOrNull() }

    private fun candidates(audio: AudioManager, selectedUid: Int?): List<Pair<Player, AudioAttributes>> {
        val cls = AudioPlaybackConfiguration::class.java
        val getUid = cls.getMethod("getClientUid")
        val getState = cls.getMethod("getPlayerState")
        val getId = cls.getMethod("getPlayerInterfaceId")
        val outputs = runCatching { cls.getMethod("getAudioDeviceInfos") }.getOrNull()
        val single = if (outputs == null) runCatching { cls.getMethod("getAudioDeviceInfo") }.getOrNull() else null
        val active = cls.getField("PLAYER_STATE_STARTED").getInt(null)
        return buildList {
            for (config in audio.activePlaybackConfigurations) {
                val uid = getUid.invoke(config) as Int
                if (selectedUid != null && uid != selectedUid || getState.invoke(config) != active) continue
                val usage = config.audioAttributes.usage
                val session = getSession?.invoke(config) as? Int ?: 0
                if (!mediaUsage(usage) || usage == AudioAttributes.USAGE_UNKNOWN && session <= 0 && getSession != null) continue
                val id = getId.invoke(config) as Int
                if (id <= 0) throw AppRouteDenied("device_readback_unavailable")
                val ids = runCatching {
                    if (outputs != null) (outputs.invoke(config) as List<*>).filterIsInstance<AudioDeviceInfo>().map { it.id }.toSet()
                    else listOfNotNull(single?.invoke(config) as? AudioDeviceInfo).map { it.id }.toSet()
                }.getOrDefault(emptySet())
                add(Player(uid, id, session, usage, usage == AudioAttributes.USAGE_UNKNOWN, ids,
                    config.audioAttributes.allowedCapturePolicy == AudioAttributes.ALLOW_CAPTURE_BY_ALL) to config.audioAttributes)
            }
        }
    }

    private fun tracks(ports: List<AudioDeviceInfo>, candidates: List<Pair<Player, AudioAttributes>>, selectedUid: Int,
                       requireNative: Set<NativeAudioSession> = emptySet()): List<Player> {
        if (getSession == null && candidates.isNotEmpty()) {
            // AOSP 10/11 exposes player/UID but neither session nor device in the Java callback.
            // Only join a unique started player to one active UID/music client. Output descriptor
            // type AND address must resolve to an enumerated physical port.
            val byUid = candidates.groupBy { it.first.uid }
            val policy = readDump("media.audio_policy") { LegacyPolicyPlayback.read(it, byUid.keys, includeInactive = true) }
            val toType = AudioDeviceInfo::class.java.getMethod("convertInternalDeviceToDeviceType", Int::class.javaPrimitiveType)
            return byUid.map { (uid, configs) ->
                val denied = if (uid == selectedUid) "device_readback_unavailable" else "other_output_unverified"
                val (player, _) = configs.singleOrNull() ?: throw AppRouteDenied(denied)
                val rows = policy[uid].orEmpty().values
                val live = rows.filter { it.active }
                if (live.isEmpty() && rows.isNotEmpty()) {
                    return@map player.copy(session = rows.singleOrNull()?.session ?: 0, mixerInactive = true)
                }
                val row = live.singleOrNull() ?: throw AppRouteDenied(denied)
                if (!player.legacy && row.usage != AudioAttributes.USAGE_UNKNOWN && row.usage != player.usage) throw AppRouteDenied(denied)
                val ids = row.devices.map { device ->
                    val type = toType.invoke(null, device.type) as Int
                    ports.singleOrNull {
                        it.type == type && (if (bluetooth(type)) NativeBluetoothPort.matches(it.address, device.address)
                            else it.address == device.address) && LocalAppAudioPolicy.nativeDeviceType(it) == device.type
                    }?.id
                }
                if (ids.isEmpty() || ids.any { it == null }) throw AppRouteDenied(denied)
                player.copy(session = row.session, usage = row.usage, nativeOutput = true,
                    outputs = ids.filterNotNull().toSet(), captureAllowed = player.captureAllowed && row.captureAllowed)
            }
        }
        val need = candidates.map { it.first.key }.filter { it.session > 0 }.toSet()
        val flinger = if (need.isEmpty()) emptyMap() else readDump("media.audio_flinger") {
            NativeFlingerTrack.read(it, need, includeInactive = true)
        }
        val policy by lazy(LazyThreadSafetyMode.NONE) {
            readDump("media.audio_policy") { NativePolicyTrack.read(it, need) }
        }
        return candidates.mapNotNull { (player, attributes) ->
            val reported = flinger[player.key].orEmpty()
            val rows = reported.filter { it.active }
            val media = rows.filter { it.streamType == AudioManager.STREAM_MUSIC && mediaUsage(it.usage) }
            if (rows.isNotEmpty() && media.isEmpty() || player.legacy && rows.isEmpty() && !legacyMusic(attributes)) return@mapNotNull null
            // A mixed/ambiguous session is still present. Keep it unconfirmed so the other
            // players in the UID cannot turn that incomplete sample into a success.
            if (media.size != rows.size) return@mapNotNull player.copy(outputs = emptySet())
            // AudioPolicy evaluates the native attributes. A framework MEDIA player may use a
            // legacy MUSIC track underneath, and a legacy framework player can render as MEDIA.
            val actualUsage = if (rows.isEmpty()) player.usage else rows.map { it.usage }.distinct().singleOrNull()
                ?: return@mapNotNull player.copy(outputs = emptySet())
            if (actualUsage == AudioAttributes.USAGE_UNKNOWN && player.session <= 0) return@mapNotNull null
            val nativeNames = rows.flatMap { it.physicalOutputs }.toSet()
            val matchedIds = nativeNames.map { type ->
                val code = flingerType(type)
                val matching = ports.filter { it.type == code }
                matching.singleOrNull()?.id ?: if (matching.size > 1 && code == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) {
                    val nativeType = Class.forName("android.media.AudioSystem").getField(type.removePrefix("AUDIO_")).getInt(null)
                    matching.singleOrNull { LocalAppAudioPolicy.nativeDeviceType(it) == nativeType }?.id
                } else null
            }
            val nativeIds = if (matchedIds.isNotEmpty() && null !in matchedIds) matchedIds.filterNotNull().toSet() else emptySet()
            val disagreement = nativeIds.isNotEmpty() && player.outputs.isNotEmpty() && player.outputs != nativeIds
            val corroborated = disagreement && rows.all { policy[player.key to it.port] == it.physicalOutputs }
            val actual = NativeFlingerTrack.confirmOutputs(player.outputs, nativeIds, player.key in requireNative || rows.isNotEmpty(), corroborated)
            player.copy(usage = actualUsage, outputs = actual, nativeOutput = nativeIds.isNotEmpty() && actual == nativeIds,
                mixerInactive = reported.isNotEmpty() && rows.isEmpty())
        }
    }

    private fun <K,V> readDump(service: String, parse: (java.io.Reader) -> Map<K,V>): Map<K,V> {
        if (context?.checkPermission("android.permission.DUMP", Process.myPid(), Process.myUid()) != PackageManager.PERMISSION_GRANTED) return emptyMap()
        return runCatching {
            val child = ProcessBuilder("/system/bin/dumpsys", "-t", "1", service).redirectError(File("/dev/null")).start()
            try {
                child.outputStream.close()
                val result = child.inputStream.reader().use(parse)
                if (child.waitFor(1, TimeUnit.SECONDS) && child.exitValue() == 0) result else emptyMap()
            } finally { child.destroyForcibly() }
        }.getOrDefault(emptyMap())
    }

    private fun flingerType(name: String) = when (name) {
        "AUDIO_DEVICE_OUT_EARPIECE" -> AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
        "AUDIO_DEVICE_OUT_SPEAKER" -> AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        "AUDIO_DEVICE_OUT_WIRED_HEADPHONE" -> AudioDeviceInfo.TYPE_WIRED_HEADPHONES
        "AUDIO_DEVICE_OUT_WIRED_HEADSET" -> AudioDeviceInfo.TYPE_WIRED_HEADSET
        "AUDIO_DEVICE_OUT_BLUETOOTH_A2DP", "AUDIO_DEVICE_OUT_BLUETOOTH_A2DP_HEADPHONES", "AUDIO_DEVICE_OUT_BLUETOOTH_A2DP_SPEAKER" -> AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        "AUDIO_DEVICE_OUT_BLE_HEADSET" -> AudioDeviceInfo.TYPE_BLE_HEADSET
        "AUDIO_DEVICE_OUT_BLE_SPEAKER" -> AudioDeviceInfo.TYPE_BLE_SPEAKER
        "AUDIO_DEVICE_OUT_USB_HEADSET" -> AudioDeviceInfo.TYPE_USB_HEADSET
        "AUDIO_DEVICE_OUT_USB_DEVICE" -> AudioDeviceInfo.TYPE_USB_DEVICE
        "AUDIO_DEVICE_OUT_USB_ACCESSORY" -> AudioDeviceInfo.TYPE_USB_ACCESSORY
        "AUDIO_DEVICE_OUT_HDMI", "AUDIO_DEVICE_OUT_AUX_DIGITAL" -> AudioDeviceInfo.TYPE_HDMI
        "AUDIO_DEVICE_OUT_HDMI_ARC" -> AudioDeviceInfo.TYPE_HDMI_ARC
        "AUDIO_DEVICE_OUT_HEARING_AID" -> AudioDeviceInfo.TYPE_HEARING_AID
        else -> AudioDeviceInfo.TYPE_UNKNOWN
    }

    private fun legacyMusic(attributes: AudioAttributes): Boolean = runCatching {
        AudioAttributes::class.java.getMethod("toLegacyStreamType", AudioAttributes::class.java).invoke(null, attributes) == AudioManager.STREAM_MUSIC
    }.getOrDefault(false)

    private fun mediaUsage(usage: Int) = usage == AudioAttributes.USAGE_MEDIA || usage == AudioAttributes.USAGE_GAME ||
        usage == AudioAttributes.USAGE_UNKNOWN

    private fun installRender(r: Route, live: List<Player>) {
        val (ctx, _) = routingAccess(r.caller, r.pkg, r.uid, r.signer)
        val rule = NativeMediaMixRule.forPlayback(live.map { it.usage to it.session }) ?: throw AppRouteDenied("media_session_rule_unavailable")
        val address = if (bluetooth(r.target.type)) {
            NativeBluetoothPort.address(r.address, r.target.address) ?: throw AppRouteDenied("bluetooth_address_unavailable")
        } else r.target.address
        r.unregister = try {
            LocalAppAudioPolicy.render(ctx, r.audio, thread.looper, r.uid, r.target, address, rule)::close
        } catch (e: AppRouteDenied) { throw e }
        catch (e: Exception) { throw AppRouteDenied("platform_route_unavailable", e) }
        r.rule = rule
        r.lastPlayers = null
        // AudioPolicyManager reselects outputs for existing tracks. Allow a bounded settling
        // interval even when the first playback arrives near the waiting deadline.
        handler.removeCallbacks(waitForPlayback)
        handler.removeCallbacks(resumeCheck)
        handler.removeCallbacks(timeout)
        handler.postDelayed(resumeCheck, 300)
        handler.postDelayed(waitForPlayback, 1500)
        handler.postDelayed(timeout, 4000)
    }

    internal fun shutdown(after: () -> Unit) {
        handler.post { try { finish("released", "backend_closed") } finally { thread.quitSafely(); after() } }
    }

    override fun destroy() {
        val caller = Binder.getCallingUid()
        if (caller != 0 && caller != 2000 && !owner(caller)) return
        shutdown { exitProcess(0) }
    }

    companion object {
        private fun notify(observer: INativeAppRouteObserver, phase: String, reason: String,
                           original: Map<Int, Set<Int>> = emptyMap(), actual: Map<Int, Set<Int>> = emptyMap(), copyOutputs: List<AudioDeviceInfo>? = null) {
            runCatching { observer.routeState(phase, reason, original.values.flatten().distinct().sorted().toIntArray(),
                copyOutputs?.map { it.id }?.distinct()?.sorted()?.toIntArray() ?: actual.values.flatten().distinct().sorted().toIntArray()) }
        }
        fun physical(device: AudioDeviceInfo): Boolean = device.isSink && when (device.type) {
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_ACCESSORY, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC,
            AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_HEARING_AID -> true
            else -> false
        }
    }
}
