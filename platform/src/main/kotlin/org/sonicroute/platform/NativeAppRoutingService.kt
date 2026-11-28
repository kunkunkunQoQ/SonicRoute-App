package org.sonicroute.platform

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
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
import org.sonicroute.core.NativeAppRouteEvidence
import org.sonicroute.core.NativeAppRoutingPipe
import org.sonicroute.core.NativeFlingerTrack
import org.sonicroute.core.NativePolicyTrack
import org.sonicroute.core.NativePlaybackContinuity
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/** User-started Shizuku service for one physical render policy. The real process identity must have MODIFY_AUDIO_ROUTING. */
class NativeAppRoutingService(private val context: Context?) : INativeAppRouting.Stub() {
    constructor() : this(null)
    private val thread = HandlerThread("SonicRoute-app-route").apply { start() }
    private val handler = Handler(thread.looper)
    internal val callbackLooper: Looper get() = thread.looper
    internal fun expireDirectLease() { finish("released", "direct_lease_expired") }
    private var route: Route? = null
    private class Denied(val reason: String) : Exception()
    private class Route(val pkg: String, val uid: Int, val target: AudioDeviceInfo, val audio: AudioManager,
        val observer: INativeAppRouteObserver, val evidence: NativeAppRouteEvidence?, originalSessions: Set<Int>,
        val nativeSessions: Set<Int>, var rules: Map<Int, Set<Int>>) {
        var unregister: (() -> Unit)? = null
        var verified = false
        var restoring = false
        var waiting = false
        var adapted = false
        val continuity = NativePlaybackContinuity(evidence?.original?.keys.orEmpty(), originalSessions)
        var lastPlayers: Map<Int, Pair<Int, Set<Int>>>? = null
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
        notify(r.observer, "waiting_playback", "resume_selected_app", r.original)
    }
    private val death = IBinder.DeathRecipient { handler.post { finish("released", "owner_closed") } }
    private val playback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) = checkRoute()
    }
    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) { checkRoute(sampleNative = true) }
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) { checkRoute(sampleNative = true) }
    }
    private val packages = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.data?.schemeSpecificPart == route?.pkg) finish("released", "app_removed")
        }
    }

    override fun applyRoute(packageName: String, expectedAppUid: Int, expectedSigner: String, targetDeviceId: Int, expectedType: Int,
                            expectedAddress: String, observer: INativeAppRouteObserver) {
        applyOwned(Binder.getCallingUid(), packageName, expectedAppUid, expectedSigner, targetDeviceId, expectedType, expectedAddress, observer)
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
                notify(observer, "error", (e as? Denied)?.reason ?: "device_readback_unavailable")
            }
        }
    }

    private fun routingAccess(caller: Int, pkg: String, uid: Int, signer: String): Pair<Context, AudioManager> {
        val ctx = context ?: throw Denied("backend_context_unavailable")
        if (Process.myUid() !in setOf(0, 2000) ||
            ctx.checkPermission("android.permission.MODIFY_AUDIO_ROUTING", Process.myPid(), Process.myUid()) != PackageManager.PERMISSION_GRANTED
        ) throw Denied("routing_permission_required")
        val pm = ctx.packageManager
        if (pm.getApplicationInfo(pkg, 0).uid != uid || uid == caller || UserHandle.getUserHandleForUid(uid) != UserHandle.getUserHandleForUid(caller) ||
            uid % 100000 !in Process.FIRST_APPLICATION_UID..Process.LAST_APPLICATION_UID ||
            pm.getPackagesForUid(uid)?.singleOrNull() != pkg || NativeAppRoutingIdentity.packageSigner(ctx, pkg) != signer
        ) throw Denied("ambiguous_app_identity")
        return ctx to (ctx.getSystemService(AudioManager::class.java) ?: throw Denied("audio_service_unavailable"))
    }

    private fun physicalTracks(players: List<Player>, ports: List<AudioDeviceInfo>): Map<Int, Set<Int>> {
        if (players.isEmpty()) throw Denied("no_active_media")
        val physicalIds = ports.map { it.id }.toSet()
        if (players.any { it.outputs.isEmpty() || !physicalIds.containsAll(it.outputs) }) throw Denied("device_readback_unavailable")
        return players.associate { it.id to it.outputs }
    }

    internal fun applyOwned(caller: Int, packageName: String, expectedAppUid: Int, expectedSigner: String, targetDeviceId: Int, expectedType: Int,
                            expectedAddress: String, observer: INativeAppRouteObserver) {
        if (!owner(caller)) { notify(observer, "error", "unverified_caller"); return }
        handler.post {
            if (route != null) { notify(observer, "error", "route_busy"); return@post }
            try {
                val uid = expectedAppUid
                val (ctx, audio) = routingAccess(caller, packageName, uid, expectedSigner)
                val ports = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter(::physical)
                val target = target(ports, expectedType, expectedAddress, targetDeviceId) ?: throw Denied("target_disconnected")
                val players = tracks(audio, uid, verifyNativeUsage = true)
                val live = players.filterNot { it.mixerInactive }
                val before = if (live.isEmpty()) emptyMap() else physicalTracks(live, ports)
                val evidence = before.takeIf { it.isNotEmpty() }?.let { NativeAppRouteEvidence(it, target.id) }
                if (evidence?.isOnTarget(before) == true) { notify(observer, "released", "already_on_output", before, before); return@post }
                val rules = renderRules(players)
                val current = Route(packageName, uid, target, audio, observer, evidence,
                    players.map { it.session }.filter { it > 0 }.toSet(), players.filter { it.nativeOutput || it.mixerInactive }.map { it.session }.toSet(), rules)
                route = current
                observer.asBinder().linkToDeath(death, 0)
                audio.registerAudioPlaybackCallback(playback, handler)
                audio.registerAudioDeviceCallback(devices, handler)
                val filter = IntentFilter(Intent.ACTION_PACKAGE_REMOVED).apply { addDataScheme("package") }
                if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(packages, filter, null, handler, Context.RECEIVER_NOT_EXPORTED)
                else ctx.registerReceiver(packages, filter, null, handler)
                current.unregister = registerPhysicalRender(ctx, audio, uid, target, rules)
                if (live.isEmpty()) markWaiting(current)
                // Video apps may suspend their native track underneath a still-started Java player
                // while the user is in our picker. Give their next foreground playback the same mix.
                handler.postDelayed(waitForPlayback, 2500)
                handler.postDelayed(resumeCheck, 8000)
                handler.postDelayed(timeout, NativeAppRoutingPipe.PLAYBACK_WAIT_MS)
                checkRoute()
            } catch (e: Exception) {
                val reason = (e as? Denied)?.reason ?: "platform_route_unavailable"
                if (route == null) notify(observer, "error", reason) else finish("error", reason)
            }
        }
    }

    override fun restoreRoute(observer: INativeAppRouteObserver) {
        restoreOwned(Binder.getCallingUid(), observer)
    }

    internal fun restoreOwned(caller: Int, observer: INativeAppRouteObserver) {
        if (!owner(caller)) return
        handler.post {
            val current = route ?: return@post
            if (current.observer.asBinder() != observer.asBinder() || current.restoring) return@post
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

    private fun checkRoute(deadline: Boolean = false, sampleNative: Boolean = false) {
        val r = route ?: return
        try {
            if (context?.packageManager?.getPackagesForUid(r.uid)?.singleOrNull() != r.pkg) { finish("released", "app_removed"); return }
            val ports = r.audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter(::physical)
            if (target(ports, r.target.type, r.target.address.orEmpty(), r.target.id) == null) {
                finish("released", "target_disconnected"); return
            }
            val framework = tracks(r.audio, r.uid, frameworkOnly = true).associate { it.id to (it.session to it.outputs) }
            if (!deadline && !sampleNative && framework == r.lastPlayers) return
            r.lastPlayers = framework
            val live = tracks(r.audio, r.uid, verifyNativeUsage = true, requireNative = r.nativeSessions).filterNot { it.mixerInactive }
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
                    r.unregister = registerPhysicalRender(context ?: throw Denied("backend_context_unavailable"), r.audio, r.uid, r.target, rules)
                    r.rules = rules
                }
                deadline && live.isEmpty() -> finish("released", "no_active_media", now)
                r.verified || deadline -> finish("error", "target_readback_failed", now)
                else -> Unit
            }
        } catch (_: Exception) { finish("error", "device_readback_unavailable") }
    }

    private fun finish(phase: String, reason: String, now: Map<Int, Set<Int>> = emptyMap()) {
        val r = route ?: return
        route = null
        handler.removeCallbacks(timeout)
        handler.removeCallbacks(waitForPlayback)
        handler.removeCallbacks(resumeCheck)
        val release = runCatching { r.unregister?.invoke() }
        runCatching { r.audio.unregisterAudioPlaybackCallback(playback) }
        runCatching { r.audio.unregisterAudioDeviceCallback(devices) }
        runCatching { context?.unregisterReceiver(packages) }
        runCatching { r.observer.asBinder().unlinkToDeath(death, 0) }
        notify(r.observer, if (release.isFailure) "error" else phase, if (release.isFailure) "policy_release_failed" else reason,
            r.original, now)
    }

    private data class Player(val id: Int, val session: Int, val usage: Int, val legacy: Boolean, val outputs: Set<Int>,
                              val nativeOutput: Boolean = false, val mixerInactive: Boolean = false)

    private fun tracks(audio: AudioManager, uid: Int, verifyNativeUsage: Boolean = false,
                       requireNative: Set<Int> = emptySet(), frameworkOnly: Boolean = false): List<Player> {
        val cls = AudioPlaybackConfiguration::class.java
        val getUid = cls.getMethod("getClientUid")
        val getState = cls.getMethod("getPlayerState")
        val getId = cls.getMethod("getPlayerInterfaceId")
        val getSession = cls.getMethod("getSessionId")
        val outputs = runCatching { cls.getMethod("getAudioDeviceInfos") }.getOrNull()
        val single = if (outputs == null) runCatching { cls.getMethod("getAudioDeviceInfo") }.getOrNull() else null
        val active = cls.getField("PLAYER_STATE_STARTED").getInt(null)
        val candidates = buildList {
            for (config in audio.activePlaybackConfigurations) {
                if (getUid.invoke(config) != uid || getState.invoke(config) != active) continue
                val usage = config.audioAttributes.usage
                val session = getSession.invoke(config) as Int
                if (usage != AudioAttributes.USAGE_MEDIA && (usage != AudioAttributes.USAGE_UNKNOWN || session <= 0)) continue
                val id = getId.invoke(config) as Int
                if (id <= 0) throw Denied("device_readback_unavailable")
                val ids = runCatching {
                    if (outputs != null) (outputs.invoke(config) as List<*>).filterIsInstance<AudioDeviceInfo>().map { it.id }.toSet()
                    else listOfNotNull(single?.invoke(config) as? AudioDeviceInfo).map { it.id }.toSet()
                }.getOrDefault(emptySet())
                add(Player(id, session, usage, usage == AudioAttributes.USAGE_UNKNOWN, ids) to config.audioAttributes)
            }
        }
        if (frameworkOnly) return candidates.map { it.first }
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
            if (rows.any { it.streamType != AudioManager.STREAM_MUSIC || it.usage !in 0..1 } ||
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

    private fun renderRules(players: List<Player>): Map<Int, Set<Int>> = players.groupBy { it.usage }.mapValues { (usage, matching) ->
        if (usage == AudioAttributes.USAGE_UNKNOWN) matching.map { it.session }.toSet() else emptySet()
    }.ifEmpty { mapOf(AudioAttributes.USAGE_MEDIA to emptySet()) }

    private fun ruleCovers(rules: Map<Int, Set<Int>>, player: Player): Boolean =
        rules[player.usage]?.let { it.isEmpty() || player.session in it } == true

    private fun registerPhysicalRender(ctx: Context, audio: AudioManager, uid: Int, device: AudioDeviceInfo, criteria: Map<Int, Set<Int>>): () -> Unit {
        val ruleType = Class.forName("android.media.audiopolicy.AudioMixingRule")
        val mixType = Class.forName("android.media.audiopolicy.AudioMix")
        val policyType = Class.forName("android.media.audiopolicy.AudioPolicy")
        val pb = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder").getConstructor(Context::class.java).newInstance(ctx)
        pb.javaClass.getMethod("setLooper", Looper::class.java).invoke(pb, thread.looper)
        val renderFormat = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(48000).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()
        for ((usage, sessions) in criteria) {
            val rules = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder").getConstructor().newInstance()
            val add = rules.javaClass.getMethod("addMixRule", Int::class.javaPrimitiveType, Any::class.java)
            add.invoke(rules, ruleType.getField("RULE_MATCH_UID").getInt(null), uid)
            add.invoke(rules, ruleType.getField("RULE_MATCH_ATTRIBUTE_USAGE").getInt(null), AudioAttributes.Builder().setUsage(usage).build())
            if (usage == AudioAttributes.USAGE_UNKNOWN) {
                val sessionRule = ruleType.getField("RULE_MATCH_AUDIO_SESSION_ID").getInt(null)
                sessions.forEach { add.invoke(rules, sessionRule, it) }
            }
            val builder = Class.forName("android.media.audiopolicy.AudioMix\$Builder").getConstructor(ruleType)
                .newInstance(rules.javaClass.getMethod("build").invoke(rules))
            builder.javaClass.getMethod("setRouteFlags", Int::class.javaPrimitiveType).invoke(builder, mixType.getField("ROUTE_FLAG_RENDER").getInt(null))
            builder.javaClass.getMethod("setDevice", AudioDeviceInfo::class.java).invoke(builder, device)
            builder.javaClass.getMethod("setFormat", AudioFormat::class.java).invoke(builder, renderFormat)
            pb.javaClass.getMethod("addMix", mixType).invoke(pb, builder.javaClass.getMethod("build").invoke(builder))
        }
        val policy = pb.javaClass.getMethod("build").invoke(pb)
        val unregister = AudioManager::class.java.getMethod("unregisterAudioPolicy", policyType)
        val register = AudioManager::class.java.getMethod("registerAudioPolicy", policyType)
        val result = try { register.invoke(audio, policy) } catch (failure: Exception) {
            // A binder reply can be lost after registration. Release this single policy object.
            runCatching { unregister.invoke(audio, policy) }
            throw failure
        }
        if (result != 0) throw Denied("policy_registration_refused")
        return { unregister.invoke(audio, policy); Unit }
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
                           original: Map<Int, Set<Int>> = emptyMap(), actual: Map<Int, Set<Int>> = emptyMap()) {
            runCatching { observer.routeState(phase, reason, original.values.flatten().distinct().sorted().toIntArray(),
                actual.values.flatten().distinct().sorted().toIntArray()) }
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
