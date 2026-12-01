package org.sonicroute.platform

import org.sonicroute.core.CompatibilityEventLog

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.UserHandle
import org.sonicroute.core.*
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

data class SharedPlaybackState(val app: String?, val peer: String, val recording: Boolean,
    val needsAudioScope: Boolean, val grantId: Long, val ready: Boolean, val requestedVolume: Int, val sentVolume: Int?,
    val silenced: Boolean = false)
data class PlaybackCaptureSource(val app: String, val uid: Int, val signer: String, val updatedAt: Long, val label: String = app) {
    fun sameIdentity(other: PlaybackCaptureSource?): Boolean =
        other != null && app == other.app && uid == other.uid && signer == other.signer && updatedAt == other.updatedAt
}

/** One local projection and one authenticated computer. Unknown video scope never enables an AudioRecord. */
class SharedPlaybackCapture internal constructor(private val context: Context, private val volumeChanged: () -> Unit,
                                                private val changed: () -> Unit) {
    private class Grant(val id: Long, val peer: String, val session: String, val token: MediaProjection,
                        val volume: CaptureSendVolume, val ownsToken: Boolean = true) {
        var source: PlaybackCaptureSource? = null
        var deviceMedia = false
        var needsAudioScope = false
        var scopeReader: AutoCloseable? = null
        val ready get() = source != null || deviceMedia
        val app get() = source?.app
        var callback: MediaProjection.Callback? = null
        var reader: PlaybackCapture? = null
        @Volatile var silenced = false
    }
    private val main = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { task -> main.post(task) }
    private var generation = 0L
    @Volatile private var grant: Grant? = null
    private val packageEvents = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.data?.schemeSpecificPart == grant?.app && grant != null) stop()
        }
    }
    private var listeningForPackage = false
    private val expire = Runnable { if (grant?.reader == null) stop() }
    val state get() = grant?.let { SharedPlaybackState(it.app, it.peer, it.reader != null, it.needsAudioScope, it.id,
        it.ready, it.volume.requestedPercent, it.volume.sentPercent, it.silenced) }

    fun setVolume(id: Long, percent: Int): Boolean {
        val g = grant?.takeIf { it.id == id && it.ready } ?: return false
        if (percent !in 0..100) return false
        if (g.volume.requestedPercent != percent) {
            g.volume.request(percent)
            // An authorized stream waiting for a reader has no PCM callback to notify either UI.
            if (g.reader == null) volumeChanged()
        }
        return true
    }
    fun belongsTo(id: Long, session: String) = grant?.let { it.id == id && it.session == session } == true
    fun granted(session: String, peer: String) = grant?.let { it.ready && it.peer == peer && it.session == session } == true
    fun capability(deviceMedia: Boolean): CapabilityEntry = grant?.takeIf { it.ready && it.deviceMedia == deviceMedia }?.let {
        val limits = buildMap {
            put("pcm", SrapPcmInput.FORMAT)
            put("mode", "playback_capture")
            put("grant", generation.toString())
            put("autoplay", "pc_output_v1")
            if (!deviceMedia) {
                sanitizeWireLabel(it.source?.label, 128)?.let { label ->
                    put("label", label)
                }
            }
        }
        CapabilityEntry(CapabilityStatus.AVAILABLE, scope = if (deviceMedia) "device_media" else "other_app:${it.app}",
            limits = limits)
    } ?: CapabilityEntry(CapabilityStatus.NEEDS_AUTHORIZATION, reason = "local_playback_capture_consent")

    @Suppress("DEPRECATION")
    fun source(app: String, expectedUid: Int): PlaybackCaptureSource? = runCatching {
        val pm = context.packageManager
        val info = pm.getPackageInfo(app, 0)
        val appInfo = info.applicationInfo ?: return null
        val uid = appInfo.uid
        if (uid != expectedUid || uid == Process.myUid() || UserHandle.getUserHandleForUid(uid) != Process.myUserHandle() ||
            uid % 100000 < 10000 || pm.getLaunchIntentForPackage(app) == null || pm.getPackagesForUid(uid)?.singleOrNull() != app) return null
        PlaybackCaptureSource(app, uid, NativeAppRoutingIdentity.packageSigner(context, app), info.lastUpdateTime,
            resolvePackageLabel(pm, app, appInfo))
    }.getOrNull()

    fun begin(selected: PlaybackCaptureSource?, backend: Backend, peer: String, session: String, resultCode: Int, data: Intent): Boolean {
        if (selected != null && !selected.sameIdentity(source(selected.app, selected.uid))) return false
        if (resultCode != android.app.Activity.RESULT_OK || grant != null ||
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ||
            !SonicRouteConnectionService.promoteProjection(this)) return false
        var projection: MediaProjection? = null
        return try {
            val token = context.getSystemService(MediaProjectionManager::class.java).getMediaProjection(resultCode, data)
                ?: throw IllegalStateException("projection_refused")
            projection = token
            val id = ++generation
            val volume = CaptureSendVolume { main.post { if (grant?.id == id) volumeChanged() } }
            val next = Grant(id, peer, session, token, volume)
            val callback = object : MediaProjection.Callback() {
                override fun onStop() { if (grant === next) stop() }
            }
            next.callback = callback
            token.registerCallback(callback, main)
            grant = next
            main.postDelayed(expire, 90_000)
            when {
                selected != null -> authorize(next, selected)
                android.os.Build.VERSION.SDK_INT < 34 -> {
                    // Android 10-13 system consent does not expose an app picker; let the user pick
                    // a single app UID or whole-device media before opening AudioRecord.
                    next.needsAudioScope = true
                    changed()
                }
                else -> {
                    val handle = ProjectionScopeReader.resolve(context, backend, token, data) { scope ->
                        if (grant !== next) return@resolve
                        applyProjectionScope(next, scope)
                    }
                    if (grant === next) next.scopeReader = handle else handle.close()
                    changed()
                }
            }
            grant === next
        } catch (_: RuntimeException) {
            if (grant != null) stop() else {
                runCatching { projection?.stop() }
                SonicRouteConnectionService.endProjection(this)
            }
            false
        }
    }

    private fun applyProjectionScope(g: Grant, scope: ProjectionScopeReader.Scope) {
        when (scope) {
            ProjectionScopeReader.Scope.WholeDevice -> authorize(g, null)
            is ProjectionScopeReader.Scope.SingleApp -> {
                val name = runCatching { context.packageManager.getPackagesForUid(scope.uid)?.singleOrNull() }.getOrNull()
                val target = name?.let { source(it, scope.uid) }
                if (target != null) authorize(g, target) else stop()
            }
            ProjectionScopeReader.Scope.Unknown -> { g.needsAudioScope = true; changed() }
        }
    }

    fun attachToSharedProjection(peer: String, session: String, token: MediaProjection, scope: ProjectionScopeReader.Scope): Boolean {
        if (grant != null ||
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return false
        val id = ++generation
        val volume = CaptureSendVolume { main.post { if (grant?.id == id) volumeChanged() } }
        val next = Grant(id, peer, session, token, volume, ownsToken = false)
        grant = next
        main.postDelayed(expire, 90_000)
        applyProjectionScope(next, scope)
        return grant === next
    }

    fun stopIfBorrowed(token: MediaProjection) {
        if (grant?.let { !it.ownsToken && it.token === token } == true) stop()
    }

    fun chooseAudioScope(id: Long, target: PlaybackCaptureSource?): Boolean {
        val g = grant?.takeIf { it.id == id && it.needsAudioScope } ?: return false
        if (target != null && !target.sameIdentity(source(target.app, target.uid))) return false
        return authorize(g, target)
    }

    private fun authorize(g: Grant, target: PlaybackCaptureSource?): Boolean {
        if (target != null) {
            val changes = IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_REMOVED); addAction(Intent.ACTION_PACKAGE_REPLACED)
                addAction(Intent.ACTION_PACKAGE_CHANGED); addDataScheme("package")
            }
            try {
                if (android.os.Build.VERSION.SDK_INT >= 33) context.registerReceiver(packageEvents, changes, Context.RECEIVER_NOT_EXPORTED)
                else @Suppress("DEPRECATION") context.registerReceiver(packageEvents, changes)
            } catch (_: RuntimeException) {
                stop()
                return false
            }
            listeningForPackage = true
        }
        g.source = target
        g.deviceMedia = target == null
        g.needsAudioScope = false
        changed()
        return true
    }

    @android.annotation.SuppressLint("MissingPermission")
    fun open(session: String, peer: String, app: String?): OperationResult<PlaybackCapture> {
        val g = grant?.takeIf { it.ready && it.app == app && it.peer == peer && it.session == session } ?: return OperationResult.Failure(ProtocolError.PERMISSION_REQUIRED)
        if (g.reader != null) return OperationResult.Failure(ProtocolError.BUSY)
        if (g.source?.let { !it.sameIdentity(source(it.app, it.uid)) } == true || context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            stop()
            return OperationResult.Failure(ProtocolError.PERMISSION_LOST)
        }
        var allocated: AudioRecord? = null
        return try {
            val config = AudioPlaybackCaptureConfiguration.Builder(g.token).apply {
                addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                addMatchingUsage(AudioAttributes.USAGE_GAME)
                addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                val source = g.source
                if (source != null) addMatchingUid(source.uid)
                else {
                    excludeUid(Process.myUid())
                    excludeUid(Process.SHELL_UID)
                }
            }.build()
            var mono = false
            val audio = try {
                startRecorder(config, AudioFormat.CHANNEL_IN_STEREO)
            } catch (failure: RuntimeException) {
                if (failure !is IllegalStateException && failure !is IllegalArgumentException) throw failure
                mono = true
                startRecorder(config, AudioFormat.CHANNEL_IN_MONO)
            }
            allocated = audio
            g.silenced = false
            val sessionId = audio.audioSessionId
            val recordingCallback = object : AudioManager.AudioRecordingCallback() {
                override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
                    if (grant !== g) return
                    val silencedNow = configs?.any { it.clientAudioSessionId == sessionId && it.isClientSilenced } == true
                    if (g.silenced != silencedNow) {
                        g.silenced = silencedNow
                        if (silencedNow) {
                            compatibilityEvents.record(CompatibilityEventLog.Feature.CAPTURE, CompatibilityEventLog.Result.SILENCED)
                        }
                        changed()
                    }
                }
            }
            val callbackRegistered = runCatching {
                audio.registerAudioRecordingCallback(mainExecutor, recordingCallback)
                true
            }.getOrDefault(false)
            val reader = object : PlaybackCapture {
                private val closed = AtomicBoolean()
                override val sendVolume = g.volume
                override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
                    if (closed.get()) return -1
                    val stereoBytes = count and 3.inv()
                    if (stereoBytes <= 0) return 0
                    if (!mono) {
                        var attempt = 0
                        while (!closed.get()) {
                            val read = audio.read(buffer, offset, stereoBytes, AudioRecord.READ_BLOCKING)
                            if (read != 0 || ++attempt >= 4) return read
                        }
                        return -1
                    }
                    val monoBytes = (stereoBytes / 2) and 1.inv()
                    if (monoBytes <= 0) return 0
                    var input = 0
                    var attempt = 0
                    while (!closed.get()) {
                        input = audio.read(buffer, offset, monoBytes, AudioRecord.READ_BLOCKING)
                        if (input != 0 || ++attempt >= 4) break
                    }
                    if (input <= 0) return input
                    val frames = input / 2
                    for (i in frames - 1 downTo 0) {
                        val lo = buffer[offset + 2 * i]
                        val hi = buffer[offset + 2 * i + 1]
                        val index = offset + 4 * i
                        buffer[index] = lo
                        buffer[index + 1] = hi
                        buffer[index + 2] = lo
                        buffer[index + 3] = hi
                    }
                    return frames * 4
                }
                override fun close() {
                    if (!closed.compareAndSet(false, true)) return
                    if (callbackRegistered) runCatching { audio.unregisterAudioRecordingCallback(recordingCallback) }
                    runCatching { audio.stop() }
                    runCatching { audio.release() }
                    main.post { if (grant === g) stop() }
                }
            }
            g.reader = reader
            allocated = null
            main.removeCallbacks(expire)
            compatibilityEvents.record(CompatibilityEventLog.Feature.CAPTURE,
                if (mono) CompatibilityEventLog.Result.MONO else CompatibilityEventLog.Result.STARTED)
            changed()
            OperationResult.Done(reader)
        } catch (error: RuntimeException) {
            runCatching { allocated?.release() }
            stop()
            val denied = error is SecurityException
            compatibilityEvents.record(CompatibilityEventLog.Feature.CAPTURE,
                if (denied) CompatibilityEventLog.Result.DENIED else CompatibilityEventLog.Result.UNAVAILABLE)
            if (denied) OperationResult.Failure(ProtocolError.PERMISSION_LOST)
            else OperationResult.Failure(ProtocolError.TARGET_UNAVAILABLE, "playback_capture_unavailable")
        }
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun startRecorder(config: AudioPlaybackCaptureConfiguration, channels: Int): AudioRecord {
        val min = AudioRecord.getMinBufferSize(48000, channels, AudioFormat.ENCODING_PCM_16BIT)
        check(min > 0)
        val format = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(48000)
            .setChannelMask(channels).build()
        val recorder = AudioRecord.Builder().setAudioFormat(format).setAudioPlaybackCaptureConfig(config)
            .setBufferSizeInBytes(maxOf(min * 2, 7680)).build()
        try {
            check(recorder.state == AudioRecord.STATE_INITIALIZED)
            recorder.startRecording()
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            if (runCatching { recorder.activeRecordingConfiguration?.isClientSilenced }.getOrNull() == true)
                throw SecurityException("capture_silenced")
            return recorder
        } catch (error: RuntimeException) {
            runCatching { recorder.release() }
            throw error
        }
    }

    fun endSession(session: String) { if (grant?.session == session) stop() }
    fun checkPeers(peers: List<TrustedPeer>) { if (grant?.let { g -> peers.none { it.fingerprintSha256 == g.peer } } == true) stop() }
    fun stop() {
        val g = grant ?: return
        grant = null
        runCatching { g.scopeReader?.close() }
        detachPackageListener()
        generation++
        main.removeCallbacks(expire)
        if (g.ownsToken) g.callback?.let { runCatching { g.token.unregisterCallback(it) } }
        runCatching { g.reader?.close() }
        if (g.ownsToken) {
            runCatching { g.token.stop() }
            SonicRouteConnectionService.endProjection(this)
        }
        compatibilityEvents.record(CompatibilityEventLog.Feature.CAPTURE, CompatibilityEventLog.Result.STOPPED)
        changed()
    }

    private fun detachPackageListener() {
        if (!listeningForPackage) return
        listeningForPackage = false
        runCatching { context.unregisterReceiver(packageEvents) }
    }
}
