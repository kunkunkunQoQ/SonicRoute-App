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
import android.os.UserHandle
import org.sonicroute.core.LegacyPolicyPlayback
import org.sonicroute.core.LocalCopyGain
import org.sonicroute.core.NativeAppRouteEvidence
import org.sonicroute.core.NativeAppRoutingPipe
import org.sonicroute.core.NativeFlingerTrack
import org.sonicroute.core.NativePolicyTrack
import org.sonicroute.core.NativePlaybackContinuity
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/** A local user owns one physical render or playback copy, under the backend's actual routing permission. */
class NativeAppRoutingService(private val context: Context?) : INativeAppRouting.Stub() {
    constructor() : this(null)
    private val thread = HandlerThread("SonicRoute-app-route").apply { start() }
    private val handler = Handler(thread.looper)
    internal val callbackLooper: Looper get() = thread.looper
    internal fun expireDirectLease() { finish("released", "direct_lease_expired") }
    private var route: Route? = null
    private class Route(val pkg: String, val uid: Int, val target: AudioDeviceInfo, val audio: AudioManager,
        val observer: INativeAppRouteObserver, var evidence: NativeAppRouteEvidence?, originalSessions: Set<Int>,
        val nativeSessions: Set<Int>, var rules: Map<Int, Set<Int>>, val copy: Boolean, val caller: Int, val signer: String) {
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
        val continuity = NativePlaybackContinuity(evidence?.original?.keys.orEmpty(), originalSessions)
        var lastPlayers: Map<Int, Player>? = null
        val original get() = evidence?.original.orEmpty()
    }
    private val timeout = Runnable { checkRoute(deadline = true) }
    private val waitForPlayback = Runnable {
        checkRoute(sampleNative = true)
        route?.takeUnless { it.verified || it.restoring || it.waiting }?.let(::markWaiting)
    }
    private val resumeCheck = Runnable { checkRoute(sampleNative = true) }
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

    override fun readOutput(packageName: String, expectedAppUid: Int, expectedSigner: String, observer: INativeAppRouteObserver) {
        readOwned(Binder.getCallingUid(), packageName, expectedAppUid, expectedSigner, observer)
    }

    internal fun readOwned(caller: Int, packageName: String, expectedAppUid: Int, expectedSigner: String, observer: INativeAppRouteObserver) {
        if (!owner(caller)) { notify(observer, "error", "unverified_caller"); return }
        handler.post {
            try {
                val (_, audio) = routingAccess(caller, packageName, expectedAppUid, expectedSigner)
                val ports = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter(::physical)
                val actual = physicalTracks(tracks(audio, expectedAppUid, verifyNativeUsage = true).filterNot { it.mixerInactive }, ports)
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
        startRoute(caller, packageName, expectedAppUid, expectedSigner, targetDeviceId, expectedType, expectedAddress, observer, copy = false)
    }

    internal fun applyCopyOwned(caller: Int, packageName: String, expectedAppUid: Int, expectedSigner: String, targetDeviceId: Int, expectedType: Int,
                                expectedAddress: String, observer: INativeAppRouteObserver) {
        startRoute(caller, packageName, expectedAppUid, expectedSigner, targetDeviceId, expectedType, expectedAddress, observer, copy = true)
    }

    private fun startRoute(caller: Int, packageName: String, expectedAppUid: Int, expectedSigner: String, targetDeviceId: Int, expectedType: Int,
                           expectedAddress: String, observer: INativeAppRouteObserver, copy: Boolean) {
        if (!owner(caller)) { notify(observer, "error", "unverified_caller"); return }
        handler.post {
            if (route != null) { notify(observer, "error", "route_busy"); return@post }
            try {
                val uid = expectedAppUid
                val (ctx, audio) = routingAccess(caller, packageName, uid, expectedSigner)
                val ports = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter(::physical)
                val target = target(ports, expectedType, expectedAddress, targetDeviceId) ?: throw AppRouteDenied("target_disconnected")
                val players = tracks(audio, uid, verifyNativeUsage = true)
                val live = players.filterNot { it.mixerInactive }
                val before = when {
                    live.isEmpty() -> emptyMap()
                    copy -> knownPhysicalTracks(live, ports)
                    else -> physicalTracks(live, ports)
                }
                val evidence = before.takeIf { it.isNotEmpty() }?.let { NativeAppRouteEvidence(it, target.id) }
                if (!copy && evidence?.isOnTarget(before) == true) { notify(observer, "released", "already_on_output", before, before); return@post }
                if (copy && live.any { it.captureAllowed && target.id in before[it.id].orEmpty() }) {
                    notify(observer, "released", "copy_same_output", before)
                    return@post
                }
                val rules = renderRules(players)
                val current = Route(packageName, uid, target, audio, observer, evidence,
                    players.map { it.session }.filter { it > 0 }.toSet(), players.filter { it.nativeOutput || it.mixerInactive }.map { it.session }.toSet(),
                    rules, copy, caller, expectedSigner)
                route = current
                val death = IBinder.DeathRecipient { handler.post { if (route === current) finish("released", "owner_closed") } }
                current.ownerDeath = death
                observer.asBinder().linkToDeath(death, 0)
                audio.registerAudioPlaybackCallback(playback, handler)
                audio.registerAudioDeviceCallback(devices, handler)
                if (Build.VERSION.SDK_INT < 31) current.unregisterPatches = observeLegacyPatches(current)
                if (!copy) current.unregister = registerPhysicalRender(ctx, audio, uid, target, rules)
                if (copy || live.isEmpty()) markWaiting(current)
                // Video apps may suspend their native track underneath a still-started Java player
                // while the user is in our picker. Give their next foreground playback the same mix.
                handler.postDelayed(waitForPlayback, 2500)
                handler.postDelayed(resumeCheck, 8000)
                handler.postDelayed(timeout, NativeAppRoutingPipe.PLAYBACK_WAIT_MS)
                if (copy) checkCopy(current, live, ports, deadline = false) else checkRoute()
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
        // AudioMix retains type and address. Two live ports with that pair cannot be selected independently.
        return ports.singleOrNull {
            it.type == type && it.address.orEmpty() == address
        }?.takeIf { it.id == id }
    }

    private fun observeLegacyPatches(r: Route): () -> Unit {
        // Android 10/11 playback configs have no device field. Moving an existing player
        // between already-connected ports changes the system patch without adding/removing a device.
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
        try {
            if (context?.packageManager?.getPackagesForUid(r.uid)?.singleOrNull() != r.pkg) { finish("released", "app_removed"); return }
            val ports = r.audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter(::physical)
            if (target(ports, r.target.type, r.target.address.orEmpty(), r.target.id) == null) {
                finish("released", "target_disconnected"); return
            }
            if (r.copy && r.audio.mode != AudioManager.MODE_NORMAL) { finish("released", "copy_audio_interrupted"); return }
            val framework = tracks(r.audio, r.uid, frameworkOnly = true).associateBy { it.id }
            if (!deadline && !sampleNative && framework == r.lastPlayers && framework.values.none { it.session <= 0 }) return
            r.lastPlayers = framework
            val live = tracks(r.audio, r.uid, verifyNativeUsage = true, requireNative = r.nativeSessions).filterNot { it.mixerInactive }
            if (r.copy) { checkCopy(r, live, ports, deadline); return }
            val now = live.associate { it.id to it.outputs }
            val onTarget = now.isNotEmpty() && now.values.all { it == setOf(r.target.id) }
            val samePlayback = r.continuity.matches(live.associate { it.id to (it.session to it.nativeOutput) })
            when {
                r.restoring && r.evidence?.isRestored(now) == true -> finish("restored", "original_output_verified", now)
                r.restoring && (deadline || r.evidence == null) -> finish("released", "policy_released_readback_changed", now)
                r.restoring -> Unit
                onTarget && samePlayback -> if (!r.verified) {
                    handler.removeCallbacks(timeout)
                    handler.removeCallbacks(waitForPlayback)
                    handler.removeCallbacks(resumeCheck)
                    r.verified = true
                    r.continuity.verified(now.keys)
                    notify(r.observer, "verified", "physical_output_verified", r.original, now)
                } else Unit
                r.verified && live.isEmpty() -> finish("released", "playback_ended")
                !r.verified && !deadline && !r.adapted && live.any { it.nativeOutput && !ruleCovers(r.rules, it) } -> {
                    // The first real track can use a legacy native usage different from the
                    // provisional MEDIA rule. Replace it once with those observed UID/media rules.
                    val rules = renderRules(live)
                    r.adapted = true
                    r.unregister?.invoke()
                    r.unregister = null
                    r.unregister = registerPhysicalRender(context ?: throw AppRouteDenied("backend_context_unavailable"), r.audio, r.uid, r.target, rules)
                    r.rules = rules
                }
                deadline && live.isEmpty() -> finish("released", "no_active_media", now)
                r.verified || deadline -> finish("error", "target_readback_failed", now)
                else -> Unit
            }
        } catch (e: Exception) { finish("error", (e as? AppRouteDenied)?.reason ?: "device_readback_unavailable") }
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
        if (now.values.any { r.target.id in it }) { finish("released", "copy_same_output"); return }
        val bySession = allowed.groupBy { it.session }.mapValues { (_, players) -> players.flatMap { it.outputs }.toSet() }
        if (r.copySessionOutputs.isEmpty()) {
            r.evidence = NativeAppRouteEvidence(now, r.target.id)
        } else {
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
            forward = LocalAppAudioForwarder(handler, r.audio, r.target, r.gain, { source, gain ->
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
        val copyOutput = forward.refreshOutput(sourceReadBack = true)
        if (route !== r) return
        if (!r.verified && forward.consumedSignal && copyOutput != null) {
            routingAccess(r.caller, r.pkg, r.uid, r.signer)
            handler.removeCallbacks(timeout)
            handler.removeCallbacks(waitForPlayback)
            handler.removeCallbacks(resumeCheck)
            r.verified = true
            r.copyPlayed = true
            // These are copy-output IDs. The source's physical route has separate evidence.
            notify(r.observer, "copy_verified", "local_copy_verified", r.original, copyOutput = copyOutput)
            forward.appliedGain?.takeIf { it == r.gain }?.let { notifyGain(r, it) }
        } else if (deadline) {
            finish("error", when {
                !forward.receivedFrames -> "copy_stream_failed"
                copyOutput == null || forward.sawSignal -> "copy_output_unverified"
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
        notify(r.observer, if (releaseFailed) "error" else phase, if (releaseFailed) "policy_release_failed" else reason, r.original, now)
    }

    private data class Player(val id: Int, val session: Int, val usage: Int, val legacy: Boolean, val outputs: Set<Int>, val captureAllowed: Boolean,
                              val nativeOutput: Boolean = false, val mixerInactive: Boolean = false)

    private fun tracks(audio: AudioManager, uid: Int, verifyNativeUsage: Boolean = false,
                       requireNative: Set<Int> = emptySet(), frameworkOnly: Boolean = false): List<Player> {
        val cls = AudioPlaybackConfiguration::class.java
        val getUid = cls.getMethod("getClientUid")
        val getState = cls.getMethod("getPlayerState")
        val getId = cls.getMethod("getPlayerInterfaceId")
        val getSession = try { cls.getMethod("getSessionId") } catch (_: NoSuchMethodException) { null }
        val outputs = runCatching { cls.getMethod("getAudioDeviceInfos") }.getOrNull()
        val single = if (outputs == null) runCatching { cls.getMethod("getAudioDeviceInfo") }.getOrNull() else null
        val active = cls.getField("PLAYER_STATE_STARTED").getInt(null)
        val candidates = buildList {
            for (config in audio.activePlaybackConfigurations) {
                if (getUid.invoke(config) != uid || getState.invoke(config) != active) continue
                val usage = config.audioAttributes.usage
                val session = getSession?.invoke(config) as? Int ?: 0
                if (!mediaUsage(usage) || usage == AudioAttributes.USAGE_UNKNOWN && session <= 0 && getSession != null) continue
                val id = getId.invoke(config) as Int
                if (id <= 0) throw AppRouteDenied("device_readback_unavailable")
                val ids = runCatching {
                    if (outputs != null) (outputs.invoke(config) as List<*>).filterIsInstance<AudioDeviceInfo>().map { it.id }.toSet()
                    else listOfNotNull(single?.invoke(config) as? AudioDeviceInfo).map { it.id }.toSet()
                }.getOrDefault(emptySet())
                add(Player(id, session, usage, usage == AudioAttributes.USAGE_UNKNOWN, ids,
                    config.audioAttributes.allowedCapturePolicy == AudioAttributes.ALLOW_CAPTURE_BY_ALL) to config.audioAttributes)
            }
        }
        if (frameworkOnly) return candidates.map { it.first }
        if (getSession == null && candidates.isNotEmpty()) {
            // AOSP 10/11 exposes player/UID but neither session nor device in the Java callback.
            // Only join a unique started player to one active UID/music client. Output descriptor
            // type AND address must resolve to an enumerated physical port.
            val (player, _) = candidates.singleOrNull() ?: throw AppRouteDenied("device_readback_unavailable")
            val rows = readDump("media.audio_policy") { LegacyPolicyPlayback.read(it, uid, includeInactive = true) }
            val live = rows.values.filter { it.active }
            if (live.isEmpty() && rows.isNotEmpty()) {
                return listOf(player.copy(session = rows.values.singleOrNull()?.session ?: 0, mixerInactive = true))
            }
            val row = live.singleOrNull() ?: throw AppRouteDenied("device_readback_unavailable")
            if (!player.legacy && row.usage != AudioAttributes.USAGE_UNKNOWN && row.usage != player.usage)
                throw AppRouteDenied("device_readback_unavailable")
            val livePorts = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter(::physical)
            val toType = AudioDeviceInfo::class.java.getMethod("convertInternalDeviceToDeviceType", Int::class.javaPrimitiveType)
            val ids = row.devices.map { device ->
                val type = toType.invoke(null, device.type) as Int
                livePorts.singleOrNull { it.type == type && it.address == device.address }?.id
            }
            if (ids.isEmpty() || ids.any { it == null }) throw AppRouteDenied("device_readback_unavailable")
            return listOf(player.copy(session = row.session, usage = row.usage, nativeOutput = true,
                outputs = ids.filterNotNull().toSet(), captureAllowed = player.captureAllowed && row.captureAllowed))
        }
        val need = candidates.map { it.first }.filter { it.outputs.isEmpty() || verifyNativeUsage || it.session in requireNative }
            .map { it.session }.filter { it > 0 }.toSet()
        val flinger = if (need.isEmpty()) emptyMap() else readDump("media.audio_flinger") {
            NativeFlingerTrack.read(it, uid, need, includeInactive = true)
        }
        val policy by lazy(LazyThreadSafetyMode.NONE) {
            readDump("media.audio_policy") { NativePolicyTrack.read(it, uid, need) }
        }
        val ports = if (flinger.isEmpty()) emptyList() else audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter(::physical)
        return candidates.mapNotNull { (player, attributes) ->
            val reported = flinger[player.session].orEmpty()
            val rows = reported.filter { it.active }
            if (rows.any { it.streamType != AudioManager.STREAM_MUSIC || !mediaUsage(it.usage) } ||
                (player.legacy && rows.isEmpty() && !legacyMusic(attributes))) return@mapNotNull null
            // AudioPolicy evaluates the native attributes. A framework MEDIA player may use a
            // legacy MUSIC track underneath, and a legacy framework player can render as MEDIA.
            val actualUsage = if (rows.isEmpty()) player.usage else rows.map { it.usage }.distinct().singleOrNull() ?: return@mapNotNull null
            if (actualUsage == AudioAttributes.USAGE_UNKNOWN && player.session <= 0) return@mapNotNull null
            val nativeNames = rows.flatMap { it.physicalOutputs }.toSet()
            val matchedIds = nativeNames.map { type ->
                val code = flingerType(type)
                ports.singleOrNull { it.type == code }?.id
            }
            val nativeIds = if (matchedIds.isNotEmpty() && null !in matchedIds) matchedIds.filterNotNull().toSet() else emptySet()
            val disagreement = nativeIds.isNotEmpty() && player.outputs.isNotEmpty() && player.outputs != nativeIds
            val corroborated = disagreement && rows.all { policy[player.session to it.port] == it.physicalOutputs }
            val actual = NativeFlingerTrack.confirmOutputs(player.outputs, nativeIds, player.session in requireNative || rows.isNotEmpty(), corroborated)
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

    private fun renderRules(players: List<Player>): Map<Int, Set<Int>> = players
        .filter { it.usage != AudioAttributes.USAGE_UNKNOWN || it.session > 0 }.groupBy { it.usage }.mapValues { (usage, matching) ->
        if (usage == AudioAttributes.USAGE_UNKNOWN) matching.map { it.session }.toSet() else emptySet()
    }.ifEmpty { mapOf(AudioAttributes.USAGE_MEDIA to emptySet(), AudioAttributes.USAGE_GAME to emptySet()) }

    private fun ruleCovers(rules: Map<Int, Set<Int>>, player: Player): Boolean =
        rules[player.usage]?.let { it.isEmpty() || player.session in it } == true

    private fun registerPhysicalRender(ctx: Context, audio: AudioManager, uid: Int, device: AudioDeviceInfo,
                                       criteria: Map<Int, Set<Int>>): () -> Unit =
        LocalAppAudioPolicy.render(ctx, audio, thread.looper, uid, device, criteria)::close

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
                           original: Map<Int, Set<Int>> = emptyMap(), actual: Map<Int, Set<Int>> = emptyMap(), copyOutput: AudioDeviceInfo? = null) {
            runCatching { observer.routeState(phase, reason, original.values.flatten().distinct().sorted().toIntArray(),
                copyOutput?.let { intArrayOf(it.id) } ?: actual.values.flatten().distinct().sorted().toIntArray()) }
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
