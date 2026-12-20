package org.sonicroute.platform

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.UserHandle
import org.sonicroute.core.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class SharedPlaybackState(
    val apps: List<String>,
    val appLabels: List<String>,
    val deviceMedia: Boolean,
    val peer: String,
    val recording: Boolean,
    val grantId: Long,
    val ready: Boolean,
    val requestedVolume: Int,
    val sentVolume: Int?,
    val silenced: Boolean = false,
    val reusable: Boolean = true
) {
    val app: String? get() = apps.singleOrNull()
    val selection: CaptureTargetSelection
        get() = if (deviceMedia || apps.isEmpty()) CaptureTargetSelection.DEVICE_MEDIA
        else CaptureTargetSelection.apps(apps)
}

data class PlaybackCaptureSource(
    val app: String,
    val uid: Int,
    val signer: String,
    val updatedAt: Long,
    val label: String = app
) {
    fun sameIdentity(other: PlaybackCaptureSource?): Boolean =
        other != null && app == other.app && uid == other.uid && signer == other.signer && updatedAt == other.updatedAt
}

/**
 * Playback audio capture backed by SharedProjectionSession.
 *
 * - Never creates a VirtualDisplay for audio-only sharing.
 * - Supports whole-device capture (excluding SonicRoute & shell) and 1..N app capture via
 *   AudioPlaybackCaptureConfiguration.Builder.addMatchingUid().
 * - Supports live atomic AudioRecord hot-swapping on the same MediaProjection so PC or phone
 *   can switch between all-audio and single/multi-app targets without breaking PCM continuity
 *   or prompting for MediaProjection consent again.
 */
class SharedPlaybackCapture internal constructor(
    private val context: Context,
    private val projectionSession: SharedProjectionSession,
    private val volumeChanged: () -> Unit,
    private val onTargetsChanged: (session: String, selection: CaptureTargetSelection) -> Unit,
    private val onSilencedChanged: (session: String, silenced: Boolean) -> Unit = { _, _ -> },
    private val changed: () -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { task -> main.post(task) }
    private var audioGeneration = 0L
    private var grantProjectionId = 0L
    private var volume = CaptureSendVolume {}
    private var autoplay = false
    private var pending = false
    private var deviceMedia = true
    private var sources: List<PlaybackCaptureSource> = emptyList()
    @Volatile private var silenced = false
    @Volatile private var activeReader: LiveAudioCapture? = null
    private var activeProjectionId = 0L
    private var listeningForPackage = false

    private val packageEvents = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val changedPkg = intent?.data?.schemeSpecificPart ?: return
            if (deviceMedia || sources.none { it.app == changedPkg }) return
            val lease = projectionSession.currentLease() ?: return
            val surviving = sources.filter { existing ->
                val resolved = resolveSource(existing.app, existing.uid)
                existing.sameIdentity(resolved)
            }
            if (surviving.size == sources.size) return
            if (surviving.isEmpty()) {
                stopAudioInternal(explicitUserStop = false)
                return
            }
            val nextSelection = CaptureTargetSelection.apps(surviving.map { it.app })
            when (applyTargetsInternal(lease, nextSelection)) {
                is OperationResult.Done -> Unit
                else -> stopAudioInternal(explicitUserStop = false)
            }
        }
    }

    private val pendingExpire = Runnable {
        if (!pending || activeReader != null) return@Runnable
        val lease = projectionSession.currentLease()
        pending = false
        if (autoplay) {
            autoplay = false
            audioGeneration++
        }
        if (lease != null) {
            projectionSession.updateAudioUsage(lease.id, recording = false, pending = false)
            projectionSession.stopIfUnused(lease.id)
        }
        changed()
    }

    val isRecording: Boolean get() = activeReader != null
    val isPending: Boolean get() = pending

    val state: SharedPlaybackState?
        get() {
            val lease = projectionSession.currentLease() ?: return null
            if (activeReader == null && !pending) return null
            if (grantProjectionId != lease.id) syncProjection(lease.id)
            return SharedPlaybackState(
                apps = if (deviceMedia) emptyList() else sources.map { it.app },
                appLabels = if (deviceMedia) emptyList() else sources.map { it.label },
                deviceMedia = deviceMedia,
                peer = lease.peer,
                recording = activeReader != null,
                grantId = audioGeneration,
                ready = true,
                requestedVolume = volume.requestedPercent,
                sentVolume = volume.sentPercent,
                silenced = silenced,
                reusable = hasRecordAudioPermission()
            )
        }

    fun hasRecordAudioPermission(): Boolean =
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun currentSelection(): CaptureTargetSelection =
        if (deviceMedia || sources.isEmpty()) CaptureTargetSelection.DEVICE_MEDIA
        else CaptureTargetSelection.apps(sources.map { it.app })

    fun setVolume(id: Long, percent: Int): Boolean {
        val lease = projectionSession.currentLease() ?: return false
        if ((activeReader == null && !pending) || audioGeneration != id) return false
        if (percent !in 0..100) return false
        if (volume.requestedPercent != percent) {
            volume.request(percent)
            if (activeReader == null) volumeChanged()
        }
        return true
    }

    fun belongsTo(id: Long, session: String): Boolean =
        projectionSession.currentLease()?.let { it.session == session && audioGeneration == id } == true &&
            (activeReader != null || pending)

    fun granted(session: String, peer: String): Boolean =
        projectionSession.isOwnedBy(session, peer) && hasRecordAudioPermission()

    /**
     * Advertises CAPTURE_DEVICE with targets="dynamic_multi_v1" and reusable="1" whenever a live
     * MediaProjection + RECORD_AUDIO permission are available. CAPTURE_APP remains
     * NEEDS_AUTHORIZATION so older Windows v2.02 clients (which reject simultaneous
     * CAPTURE_DEVICE + CAPTURE_APP availability) stay backward-compatible.
     */
    fun capability(deviceMediaCap: Boolean): CapabilityEntry {
        if (!deviceMediaCap) {
            return CapabilityEntry(CapabilityStatus.NEEDS_AUTHORIZATION, reason = "local_playback_capture_consent")
        }
        val lease = projectionSession.currentLease()
        if (lease == null || !hasRecordAudioPermission()) {
            return CapabilityEntry(
                CapabilityStatus.NEEDS_AUTHORIZATION,
                reason = if (lease != null) "record_audio_permission" else "local_playback_capture_consent"
            )
        }
        if (grantProjectionId != lease.id) syncProjection(lease.id)
        val limits = buildMap {
            put("pcm", SrapPcmInput.FORMAT)
            put("mode", "playback_capture")
            put("grant", audioGeneration.toString())
            put("targets", CaptureTargetSelection.DYNAMIC_TARGETS_LIMIT)
            put("reusable", "1")
            if (autoplay) put("autoplay", "pc_output_v1")
        }
        return CapabilityEntry(
            CapabilityStatus.AVAILABLE,
            scope = CaptureTargetSelection.MODE_DEVICE,
            limits = limits
        )
    }

    fun source(app: String, expectedUid: Int): PlaybackCaptureSource? = resolveSource(app, expectedUid)

    @Suppress("DEPRECATION")
    fun resolveSource(app: String, expectedUid: Int? = null): PlaybackCaptureSource? = runCatching {
        if (!NativeAppRoutingPipe.validPackage(app)) return null
        val pm = context.packageManager
        val info = pm.getPackageInfo(app, 0)
        val appInfo = info.applicationInfo ?: return null
        val uid = appInfo.uid
        if (expectedUid != null && uid != expectedUid) return null
        if (uid == Process.myUid() || uid == Process.SHELL_UID ||
            UserHandle.getUserHandleForUid(uid) != Process.myUserHandle() ||
            uid % 100000 < 10000
        ) return null
        val uidPackages = pm.getPackagesForUid(uid) ?: return null
        if (!uidPackages.contains(app)) return null
        PlaybackCaptureSource(
            app = app,
            uid = uid,
            signer = NativeAppRoutingIdentity.packageSigner(context, app),
            updatedAt = info.lastUpdateTime,
            label = resolvePackageLabel(pm, app, appInfo)
        )
    }.getOrNull()

    private fun resolveSelection(selection: CaptureTargetSelection): Pair<Boolean, List<PlaybackCaptureSource>>? {
        if (selection.deviceMedia) return true to emptyList()
        val resolved = ArrayList<PlaybackCaptureSource>(selection.appKeys.size)
        for (pkg in selection.appKeys.distinct()) {
            val item = resolveSource(pkg) ?: return null
            resolved += item
        }
        if (resolved.isEmpty()) return null
        return false to resolved
    }

    fun begin(
        initialTargets: CaptureTargetSelection?,
        peer: String,
        session: String,
        resultCode: Int,
        data: Intent
    ): Boolean {
        if (resultCode != Activity.RESULT_OK || !hasRecordAudioPermission()) return false
        val selection = initialTargets ?: CaptureTargetSelection.DEVICE_MEDIA
        val resolved = resolveSelection(selection) ?: return false
        val lease = projectionSession.acquire(session, peer, resultCode, data, notify = false) ?: return false
        return activateAudio(lease, resolved.first, resolved.second)
    }

    fun reuseForPeer(session: String, peer: String, targets: CaptureTargetSelection? = null): Boolean {
        if (!hasRecordAudioPermission() || activeReader != null) return false
        val lease = projectionSession.leaseFor(session, peer) ?: return false
        val selection = targets ?: CaptureTargetSelection.DEVICE_MEDIA
        val resolved = resolveSelection(selection) ?: return false
        return activateAudio(lease, resolved.first, resolved.second)
    }

    private fun activateAudio(
        lease: SharedProjectionSession.Lease,
        nextDeviceMedia: Boolean,
        nextSources: List<PlaybackCaptureSource>
    ): Boolean {
        if (grantProjectionId != lease.id) {
            syncProjection(lease.id)
        } else {
            audioGeneration++
        }
        if (!applyTargetState(nextDeviceMedia, nextSources)) {
            projectionSession.stopIfUnused(lease.id)
            return false
        }
        silenced = false
        autoplay = true
        pending = true
        main.removeCallbacks(pendingExpire)
        main.postDelayed(pendingExpire, PENDING_TIMEOUT_MS)
        projectionSession.updateAudioUsage(lease.id, recording = false, pending = true)
        changed()
        onTargetsChanged(lease.session, currentSelection())
        return true
    }

    private fun syncProjection(projectionId: Long) {
        grantProjectionId = projectionId
        audioGeneration++
        val id = audioGeneration
        volume = CaptureSendVolume {
            main.post { if (grantProjectionId == projectionId && audioGeneration == id) volumeChanged() }
        }
        deviceMedia = true
        sources = emptyList()
        silenced = false
        autoplay = false
        pending = false
        detachPackageListener()
    }

    private fun applyTargetState(nextDeviceMedia: Boolean, nextSources: List<PlaybackCaptureSource>): Boolean {
        if (!nextDeviceMedia && nextSources.isNotEmpty()) {
            if (!ensurePackageListener()) return false
        } else {
            detachPackageListener()
        }
        deviceMedia = nextDeviceMedia
        sources = if (nextDeviceMedia) emptyList() else nextSources
        return true
    }

    private fun ensurePackageListener(): Boolean {
        if (listeningForPackage) return true
        val changes = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addDataScheme("package")
        }
        return try {
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(packageEvents, changes, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                context.registerReceiver(packageEvents, changes)
            }
            listeningForPackage = true
            true
        } catch (_: RuntimeException) {
            false
        }
    }

    @SuppressLint("MissingPermission")
    fun open(session: String, peer: String, selection: CaptureTargetSelection): OperationResult<PlaybackCapture> {
        val lease = projectionSession.leaseFor(session, peer)
            ?: return OperationResult.Failure(ProtocolError.PERMISSION_REQUIRED)
        if (activeReader != null) return OperationResult.Failure(ProtocolError.BUSY)
        if (!hasRecordAudioPermission()) {
            projectionSession.stop()
            return OperationResult.Failure(ProtocolError.PERMISSION_LOST)
        }
        if (grantProjectionId != lease.id) syncProjection(lease.id)
        val resolved = resolveSelection(selection)
            ?: return OperationResult.Failure(ProtocolError.TARGET_UNAVAILABLE, "playback_capture_target_unavailable")
        if (!applyTargetState(resolved.first, resolved.second)) {
            return OperationResult.Failure(ProtocolError.TARGET_UNAVAILABLE, "playback_capture_unavailable")
        }
        return try {
            var readerRef: LiveAudioCapture? = null
            val initialSlot = createRecorderSlot(lease.id, lease.token, resolved.first, resolved.second)
            val reader = LiveAudioCapture(
                sendVolume = volume,
                initialSlot = initialSlot,
                onClosed = { main.post { readerRef?.let { onReaderClosed(lease.id, it) } } }
            )
            readerRef = reader
            activeReader = reader
            activeProjectionId = lease.id
            silenced = false
            pending = false
            main.removeCallbacks(pendingExpire)
            projectionSession.updateAudioUsage(lease.id, recording = true, pending = false)
            compatibilityEvents.record(
                CompatibilityEventLog.Feature.CAPTURE,
                if (initialSlot.mono) CompatibilityEventLog.Result.MONO else CompatibilityEventLog.Result.STARTED
            )
            changed()
            onTargetsChanged(lease.session, currentSelection())
            OperationResult.Done(reader)
        } catch (error: RuntimeException) {
            val denied = error is SecurityException
            compatibilityEvents.record(
                CompatibilityEventLog.Feature.CAPTURE,
                if (denied) CompatibilityEventLog.Result.DENIED else CompatibilityEventLog.Result.UNAVAILABLE
            )
            if (denied) {
                projectionSession.stop()
                OperationResult.Failure(ProtocolError.PERMISSION_LOST)
            } else {
                projectionSession.updateAudioUsage(lease.id, recording = false, pending = false)
                changed()
                OperationResult.Failure(ProtocolError.TARGET_UNAVAILABLE, "playback_capture_unavailable")
            }
        }
    }

    fun readTargets(session: String, peer: String): OperationResult<CaptureTargetSelection> {
        if (!granted(session, peer)) return OperationResult.Failure(ProtocolError.PERMISSION_REQUIRED)
        return OperationResult.Done(currentSelection())
    }

    fun updateTargets(
        session: String,
        peer: String,
        mode: String,
        action: String,
        appKeys: List<String>
    ): OperationResult<CaptureTargetSelection> {
        val lease = projectionSession.leaseFor(session, peer)
            ?: return OperationResult.Failure(ProtocolError.PERMISSION_REQUIRED)
        if (!hasRecordAudioPermission()) {
            projectionSession.stop()
            return OperationResult.Failure(ProtocolError.PERMISSION_LOST)
        }
        val nextSelection = when (mode) {
            CaptureTargetSelection.MODE_DEVICE -> {
                if (action != CaptureTargetSelection.ACTION_REPLACE) {
                    return OperationResult.Failure(ProtocolError.INVALID_ARGUMENT)
                }
                CaptureTargetSelection.DEVICE_MEDIA
            }
            CaptureTargetSelection.MODE_APPS -> when (action) {
                CaptureTargetSelection.ACTION_REPLACE -> CaptureTargetSelection.apps(appKeys)
                CaptureTargetSelection.ACTION_ADD -> {
                    val existing = if (deviceMedia) emptyList() else sources.map { it.app }
                    val combined = (existing + appKeys).distinct()
                    if (combined.isEmpty() || combined.size > CaptureTargetSelection.MAX_APPS) {
                        return OperationResult.Failure(ProtocolError.INVALID_ARGUMENT, "too_many_apps")
                    }
                    CaptureTargetSelection.apps(combined)
                }
                CaptureTargetSelection.ACTION_REMOVE -> {
                    if (deviceMedia) return OperationResult.Failure(ProtocolError.INVALID_ARGUMENT, "not_in_app_mode")
                    val removeSet = appKeys.toSet()
                    val remaining = sources.map { it.app }.filterNot { it in removeSet }
                    if (remaining.isEmpty()) {
                        return OperationResult.Failure(ProtocolError.INVALID_ARGUMENT, "empty_targets")
                    }
                    CaptureTargetSelection.apps(remaining)
                }
                else -> return OperationResult.Failure(ProtocolError.INVALID_ARGUMENT)
            }
            else -> return OperationResult.Failure(ProtocolError.INVALID_ARGUMENT)
        }
        return applyTargetsInternal(lease, nextSelection)
    }

    fun applyTargets(session: String, peer: String, selection: CaptureTargetSelection): OperationResult<CaptureTargetSelection> {
        val lease = projectionSession.leaseFor(session, peer)
            ?: return OperationResult.Failure(ProtocolError.PERMISSION_REQUIRED)
        if (!hasRecordAudioPermission()) {
            projectionSession.stop()
            return OperationResult.Failure(ProtocolError.PERMISSION_LOST)
        }
        return applyTargetsInternal(lease, selection)
    }

    private fun applyTargetsInternal(
        lease: SharedProjectionSession.Lease,
        nextSelection: CaptureTargetSelection
    ): OperationResult<CaptureTargetSelection> {
        val resolved = resolveSelection(nextSelection)
            ?: return OperationResult.Failure(ProtocolError.TARGET_UNAVAILABLE, "playback_capture_target_unavailable")
        val nextDeviceMedia = resolved.first
        val nextSources = resolved.second
        val prevDeviceMedia = deviceMedia
        val prevSources = sources
        val reader = activeReader
        val sameTargetSet = prevDeviceMedia == nextDeviceMedia &&
            (prevDeviceMedia || prevSources.map { it.app } == nextSources.map { it.app } &&
                prevSources.map { it.uid } == nextSources.map { it.uid })
        if (sameTargetSet) {
            if (!applyTargetState(nextDeviceMedia, nextSources)) {
                return OperationResult.Failure(ProtocolError.TARGET_UNAVAILABLE, "playback_capture_unavailable")
            }
            changed()
            return OperationResult.Done(currentSelection())
        }
        if (reader != null) {
            val swapResult = reader.reconfigure(
                createNext = { createRecorderSlot(lease.id, lease.token, nextDeviceMedia, nextSources) },
                createRollback = { createRecorderSlot(lease.id, lease.token, prevDeviceMedia, prevSources) }
            )
            when (swapResult) {
                SwapOutcome.SWAPPED -> {
                    silenced = false
                    if (!applyTargetState(nextDeviceMedia, nextSources)) {
                        stopAudioInternal(explicitUserStop = false)
                        return OperationResult.Failure(ProtocolError.TARGET_UNAVAILABLE, "playback_capture_unavailable")
                    }
                    changed()
                    onTargetsChanged(lease.session, currentSelection())
                    return OperationResult.Done(currentSelection())
                }
                SwapOutcome.ROLLED_BACK -> {
                    compatibilityEvents.record(CompatibilityEventLog.Feature.CAPTURE, CompatibilityEventLog.Result.UNAVAILABLE)
                    return OperationResult.Failure(ProtocolError.TARGET_UNAVAILABLE, "playback_capture_unavailable")
                }
                SwapOutcome.SECURITY_DENIED -> {
                    compatibilityEvents.record(CompatibilityEventLog.Feature.CAPTURE, CompatibilityEventLog.Result.DENIED)
                    projectionSession.stop()
                    return OperationResult.Failure(ProtocolError.PERMISSION_LOST)
                }
                SwapOutcome.CLOSED -> {
                    return OperationResult.Failure(ProtocolError.STALE_SESSION)
                }
                SwapOutcome.FAILED -> {
                    compatibilityEvents.record(CompatibilityEventLog.Feature.CAPTURE, CompatibilityEventLog.Result.UNAVAILABLE)
                    stopAudioInternal(explicitUserStop = false)
                    return OperationResult.Failure(ProtocolError.TARGET_UNAVAILABLE, "playback_capture_unavailable")
                }
            }
        }
        if (!applyTargetState(nextDeviceMedia, nextSources)) {
            return OperationResult.Failure(ProtocolError.TARGET_UNAVAILABLE, "playback_capture_unavailable")
        }
        changed()
        onTargetsChanged(lease.session, currentSelection())
        return OperationResult.Done(currentSelection())
    }

    @SuppressLint("MissingPermission")
    private fun createRecorderSlot(
        projectionId: Long,
        token: MediaProjection,
        useDeviceMedia: Boolean,
        targetSources: List<PlaybackCaptureSource>
    ): RecorderSlot {
        val config = AudioPlaybackCaptureConfiguration.Builder(token).apply {
            addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            addMatchingUsage(AudioAttributes.USAGE_GAME)
            addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            if (useDeviceMedia || targetSources.isEmpty()) {
                excludeUid(Process.myUid())
                excludeUid(Process.SHELL_UID)
            } else {
                // addMatchingUid() and excludeUid() are mutually exclusive on the same Builder.
                for (uid in targetSources.map { it.uid }.distinct()) {
                    addMatchingUid(uid)
                }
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
        val audioSessionId = audio.audioSessionId
        val recordingCallback = object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
                if (activeProjectionId != projectionId || activeReader == null) return
                val silencedNow = configs?.any { it.clientAudioSessionId == audioSessionId && it.isClientSilenced } == true
                if (silenced != silencedNow) {
                    silenced = silencedNow
                    if (silencedNow) {
                        compatibilityEvents.record(
                            CompatibilityEventLog.Feature.CAPTURE,
                            CompatibilityEventLog.Result.SILENCED
                        )
                    }
                    projectionSession.activeSession?.let { onSilencedChanged(it, silencedNow) }
                    changed()
                }
            }
        }
        val callbackRegistered = runCatching {
            audio.registerAudioRecordingCallback(mainExecutor, recordingCallback)
            true
        }.getOrDefault(false)
        return RecorderSlot(audio, mono, recordingCallback, callbackRegistered)
    }

    @SuppressLint("MissingPermission")
    private fun startRecorder(config: AudioPlaybackCaptureConfiguration, channels: Int): AudioRecord {
        val min = AudioRecord.getMinBufferSize(48000, channels, AudioFormat.ENCODING_PCM_16BIT)
        check(min > 0)
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(48000)
            .setChannelMask(channels)
            .build()
        val recorder = AudioRecord.Builder()
            .setAudioFormat(format)
            .setAudioPlaybackCaptureConfig(config)
            .setBufferSizeInBytes(maxOf(min * 2, 7680))
            .build()
        try {
            check(recorder.state == AudioRecord.STATE_INITIALIZED)
            recorder.startRecording()
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            if (runCatching { recorder.activeRecordingConfiguration?.isClientSilenced }.getOrNull() == true) {
                throw SecurityException("capture_silenced")
            }
            return recorder
        } catch (error: RuntimeException) {
            runCatching { recorder.release() }
            throw error
        }
    }

    private fun onReaderClosed(projectionId: Long, reader: LiveAudioCapture) {
        if (activeReader !== reader) return
        val wasSilenced = silenced
        activeReader = null
        activeProjectionId = 0L
        pending = false
        silenced = false
        main.removeCallbacks(pendingExpire)
        if (wasSilenced) projectionSession.activeSession?.let { onSilencedChanged(it, false) }
        if (autoplay) {
            autoplay = false
            audioGeneration++
        }
        projectionSession.updateAudioUsage(projectionId, recording = false, pending = false)
        compatibilityEvents.record(CompatibilityEventLog.Feature.CAPTURE, CompatibilityEventLog.Result.STOPPED)
        changed()
    }

    /** Explicit phone stop: stops audio capture; tears down projection only if screen is also inactive. */
    fun stop() = stopAudioInternal(explicitUserStop = true)

    private fun stopAudioInternal(explicitUserStop: Boolean) {
        val lease = projectionSession.currentLease()
        val reader = activeReader
        val hadState = reader != null || pending || autoplay
        val wasSilenced = silenced
        activeReader = null
        activeProjectionId = 0L
        pending = false
        silenced = false
        main.removeCallbacks(pendingExpire)
        if (wasSilenced && lease != null) onSilencedChanged(lease.session, false)
        if (autoplay || hadState) {
            autoplay = false
            audioGeneration++
        }
        detachPackageListener()
        deviceMedia = true
        sources = emptyList()
        runCatching { reader?.close() }
        if (hadState) {
            compatibilityEvents.record(CompatibilityEventLog.Feature.CAPTURE, CompatibilityEventLog.Result.STOPPED)
        }
        if (lease != null) {
            projectionSession.updateAudioUsage(lease.id, recording = false, pending = false)
            if (explicitUserStop && !projectionSession.isInUseOrPending() &&
                projectionSession.keepAliveMode == ProjectionKeepAliveMode.ONE_MINUTE) {
                projectionSession.stop()
                return
            }
        }
        if (hadState) changed()
    }

    internal fun onProjectionStopped(projectionId: Long) {
        val reader = activeReader
        val hadState = reader != null || pending || autoplay || grantProjectionId == projectionId
        activeReader = null
        activeProjectionId = 0L
        pending = false
        autoplay = false
        silenced = false
        deviceMedia = true
        sources = emptyList()
        main.removeCallbacks(pendingExpire)
        detachPackageListener()
        if (hadState) audioGeneration++
        runCatching { reader?.close() }
        if (reader != null) {
            compatibilityEvents.record(CompatibilityEventLog.Feature.CAPTURE, CompatibilityEventLog.Result.STOPPED)
        }
    }

    private fun detachPackageListener() {
        if (!listeningForPackage) return
        listeningForPackage = false
        runCatching { context.unregisterReceiver(packageEvents) }
    }

    private enum class SwapOutcome { SWAPPED, ROLLED_BACK, SECURITY_DENIED, CLOSED, FAILED }

    private class RecorderSlot(
        val record: AudioRecord,
        val mono: Boolean,
        private val callback: AudioManager.AudioRecordingCallback,
        private val callbackRegistered: Boolean
    ) {
        private val activeReaders = AtomicInteger(0)
        private val retiring = AtomicBoolean(false)
        private val released = AtomicBoolean(false)
        private val releasedLatch = CountDownLatch(1)
        @Volatile var retired = false

        fun acquireReader(): Boolean {
            while (true) {
                val n = activeReaders.get()
                if (n < 0 || retired) return false
                if (activeReaders.compareAndSet(n, n + 1)) return true
            }
        }

        fun releaseReader() {
            if (activeReaders.decrementAndGet() == Int.MIN_VALUE) {
                finishRelease()
            }
        }

        fun retire() {
            if (!retiring.compareAndSet(false, true)) return
            retired = true
            if (callbackRegistered) {
                runCatching { record.unregisterAudioRecordingCallback(callback) }
            }
            runCatching { record.stop() }
            if (activeReaders.addAndGet(Int.MIN_VALUE) == Int.MIN_VALUE) {
                finishRelease()
            }
        }

        fun awaitReleased(timeoutMs: Long): Boolean =
            runCatching { releasedLatch.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)

        private fun finishRelease() {
            if (released.compareAndSet(false, true)) {
                runCatching { record.release() }
                releasedLatch.countDown()
            }
        }
    }

    private class LiveAudioCapture(
        override val sendVolume: CaptureSendVolume,
        initialSlot: RecorderSlot,
        private val onClosed: () -> Unit
    ) : PlaybackCapture {
        private val swapLock = Object()
        private var activeSlot: RecorderSlot? = initialSlot
        @Volatile private var closed = false

        fun reconfigure(createNext: () -> RecorderSlot, createRollback: () -> RecorderSlot): SwapOutcome {
            val oldSlot: RecorderSlot? = synchronized(swapLock) {
                if (closed) return SwapOutcome.CLOSED
                val prev = activeSlot
                activeSlot = null
                prev
            }
            if (oldSlot != null) {
                oldSlot.retire()
                oldSlot.awaitReleased(500L)
            }
            val nextSlot = try {
                createNext()
            } catch (error: RuntimeException) {
                if (error is SecurityException) {
                    close()
                    return SwapOutcome.SECURITY_DENIED
                }
                val restored = runCatching { createRollback() }.getOrNull()
                if (restored != null) {
                    val installRestored = synchronized(swapLock) {
                        if (closed) false else {
                            activeSlot = restored
                            swapLock.notifyAll()
                            true
                        }
                    }
                    if (installRestored) return SwapOutcome.ROLLED_BACK
                    restored.retire()
                    return SwapOutcome.CLOSED
                }
                close()
                return SwapOutcome.FAILED
            }
            val installed = synchronized(swapLock) {
                if (closed) false else {
                    activeSlot = nextSlot
                    swapLock.notifyAll()
                    true
                }
            }
            if (!installed) {
                nextSlot.retire()
                return SwapOutcome.CLOSED
            }
            return SwapOutcome.SWAPPED
        }

        override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
            val stereoBytes = count and 3.inv()
            if (stereoBytes <= 0) return 0
            while (true) {
                val slot = synchronized(swapLock) {
                    while (!closed && activeSlot == null) {
                        try {
                            swapLock.wait(200L)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            return -1
                        }
                    }
                    if (closed) return -1
                    activeSlot
                } ?: return -1
                if (!slot.acquireReader()) continue
                val bytesRead = try {
                    readFromSlot(slot, buffer, offset, stereoBytes)
                } finally {
                    slot.releaseReader()
                }
                if (bytesRead > 0) return bytesRead
                if (closed) return -1
                if (slot.retired) continue
                return bytesRead
            }
        }

        private fun readFromSlot(slot: RecorderSlot, buffer: ByteArray, offset: Int, stereoBytes: Int): Int {
            if (!slot.mono) {
                var attempt = 0
                while (!closed && !slot.retired) {
                    val read = slot.record.read(buffer, offset, stereoBytes, AudioRecord.READ_BLOCKING)
                    if (read != 0 || ++attempt >= 4) return read
                }
                return 0
            }
            val monoBytes = (stereoBytes / 2) and 1.inv()
            if (monoBytes <= 0) return 0
            var input = 0
            var attempt = 0
            while (!closed && !slot.retired) {
                input = slot.record.read(buffer, offset, monoBytes, AudioRecord.READ_BLOCKING)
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
            val toRetire: RecorderSlot? = synchronized(swapLock) {
                if (closed) return
                closed = true
                val prev = activeSlot
                activeSlot = null
                swapLock.notifyAll()
                prev
            }
            toRetire?.retire()
            onClosed()
        }
    }

    private companion object {
        const val PENDING_TIMEOUT_MS = 90_000L
    }
}
