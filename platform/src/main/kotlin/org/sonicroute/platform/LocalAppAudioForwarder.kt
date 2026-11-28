package org.sonicroute.platform

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.AudioRouting
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import org.sonicroute.core.LocalCopyGain
import org.sonicroute.core.LocalCopyGainReadback
import org.sonicroute.core.LocalCopyPcmEvidence
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.Executor

/** All policy, lifecycle and routing changes run on the service handler. Only the bounded PCM pump blocks. */
internal class LocalAppAudioForwarder(
    private val handler: Handler, private val audio: AudioManager, private val target: AudioDeviceInfo,
    initialGain: LocalCopyGain, private val gainApplied: (LocalAppAudioForwarder, LocalCopyGain) -> Unit,
    private val requestReadback: (LocalAppAudioForwarder) -> Unit, private val failure: (LocalAppAudioForwarder, String) -> Unit
) : AutoCloseable {
    private var policy: LocalAppAudioPolicy? = null
    private var sourceSessions = emptySet<Int>()
    private var capture: LocalAppAudioPolicy.Capture? = null
    private var track: AudioTrack? = null
    private var removeModeListener: (() -> Unit)? = null
    private val executor = Executor { task -> handler.post(task) }
    private val outputChanged = AudioRouting.OnRoutingChangedListener { refreshOutput() }
    private val inputChanged = AudioRouting.OnRoutingChangedListener { checkInput() }
    private var sourceCheckPending = false
    private val recording = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) = checkInput()
    }
    @Volatile private var closed = false
    @Volatile private var onTarget = false
    @Volatile var requestedGain = initialGain
        internal set
    var appliedGain: LocalCopyGain? = null
        private set
    @Volatile var consumedSignal = false
        private set
    @Volatile var sawSignal = false
        private set
    @Volatile var receivedFrames = false
        private set

    fun start(ctx: Context, uid: Int, usages: Set<Int>, sessions: Set<Int>) {
        if (audio.mode != AudioManager.MODE_NORMAL) throw AppRouteDenied("copy_audio_interrupted")
        val mix = checked("capture_policy_unavailable") {
            LocalAppAudioPolicy.copy(ctx, audio, handler.looper, uid, usages, sessions)
        }
        policy = mix
        sourceSessions = sessions.toSet()
        val input = checked("capture_policy_unavailable") { mix.openCapture(ctx) }
        capture = input
        val record = input.record
        if (record.audioSource != MediaRecorder.AudioSource.REMOTE_SUBMIX) throw AppRouteDenied("capture_policy_unavailable")
        val out = checked("copy_output_unverified") {
            val min = AudioTrack.getMinBufferSize(LocalAppAudioPolicy.RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            if (min <= 0) throw AppRouteDenied("copy_output_unverified")
            val builder = AudioTrack.Builder().setAudioAttributes(ownedMediaAttributes()).setAudioFormat(LocalAppAudioPolicy.pcmFormat())
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY).setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(maxOf(min, 2 * CHUNK_SAMPLES * Short.SIZE_BYTES))
            if (Build.VERSION.SDK_INT >= 34) LocalAppAudioPolicy.shellAudioContext(ctx)?.let { builder.setContext(it) }
            builder.build()
        }
        track = out
        checked("copy_output_unverified") {
            if (out.state != AudioTrack.STATE_INITIALIZED || out.setVolume(0f) != AudioTrack.SUCCESS ||
                !out.setPreferredDevice(target)) throw AppRouteDenied("copy_output_unverified")
            out.addOnRoutingChangedListener(outputChanged, handler)
        }
        checked("capture_policy_unavailable") {
            record.addOnRoutingChangedListener(inputChanged, handler)
            record.registerAudioRecordingCallback(executor, recording)
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw AppRouteDenied("capture_access_denied")
            validateInput(input)
        }
        if (Build.VERSION.SDK_INT >= 31) {
            val mode = AudioManager.OnModeChangedListener { next ->
                if (!closed && next != AudioManager.MODE_NORMAL) stopWith("copy_audio_interrupted")
            }
            audio.addOnModeChangedListener(executor, mode)
            removeModeListener = { audio.removeOnModeChangedListener(mode) }
        }
        // The source player owns audio focus. Taking focus for its copy can duck or pause that source.
        checked("copy_output_unverified") {
            out.play()
            if (out.playState != AudioTrack.PLAYSTATE_PLAYING) throw AppRouteDenied("copy_output_unverified")
        }
        refreshOutput()
        if (!closed) Thread({ pump(record, out) }, "SonicRoute-local-app-audio").start()
    }

    fun covers(usage: Int, session: Int): Boolean = policy?.let {
        usage in it.usages && (it.sessions.isEmpty() || session in it.sessions)
    } == true

    fun hasSourceSession(session: Int) = session in sourceSessions

    private fun validateInput(input: LocalAppAudioPolicy.Capture) {
        if (input.record.activeRecordingConfiguration?.isClientSilenced == true) throw AppRouteDenied("capture_access_denied")
        val address = input.requiredInputAddress ?: return
        val port = input.record.routedDevice
        if (port == null || !port.isSource || port.type != AudioDeviceInfo.TYPE_REMOTE_SUBMIX || port.address != address)
            throw AppRouteDenied("capture_policy_unavailable")
    }

    private fun checkInput() {
        if (closed) return
        val input = capture ?: return
        try { validateInput(input) } catch (e: Exception) { stopWith((e as? AppRouteDenied)?.reason ?: "capture_access_denied") }
    }

    private fun routedTarget(out: AudioTrack): AudioDeviceInfo? {
        if (out.playState != AudioTrack.PLAYSTATE_PLAYING) return null
        val port = if (Build.VERSION.SDK_INT >= 36) {
            // The project builds with API 35. Newer Android exposes every simultaneous hardware port.
            (out.javaClass.getMethod("getRoutedDevices").invoke(out) as? List<*>)?.singleOrNull() as? AudioDeviceInfo
        } else out.routedDevice
        return port?.takeIf { it.isSink && it.id == target.id && it.type == target.type && it.address == target.address }
    }

    fun refreshOutput(sourceReadBack: Boolean = false): AudioDeviceInfo? {
        if (closed) return null
        val out = track ?: return null
        val port = runCatching { routedTarget(out) }.getOrNull()
        if (port != null && !onTarget) {
            if (!sourceReadBack) {
                // Selecting a hardware device for our track can move another track on a shared
                // OEM output. Read the source again after this output actually starts routing.
                if (!sourceCheckPending) {
                    sourceCheckPending = true
                    handler.post { sourceCheckPending = false; if (!closed) requestReadback(this) }
                }
                return null
            }
            if (out.setVolume(1f) != AudioTrack.SUCCESS) { stopWith("copy_output_unverified"); return null }
            onTarget = true
        } else if (port == null && onTarget) {
            stopWith("copy_output_unverified")
        }
        return port
    }

    private fun pump(record: AudioRecord, out: AudioTrack) {
        // 20 ms of stereo PCM16, reused until stop. Partial writes account for exactly the samples accepted.
        val pcm = ShortArray(CHUNK_SAMPLES)
        val silence = ShortArray(CHUNK_SAMPLES)
        val scaled = ShortArray(CHUNK_SAMPLES)
        val proof = LocalCopyPcmEvidence()
        val gainProof = LocalCopyGainReadback()
        var firstWrite = true
        try {
            while (!closed) {
                val count = record.read(pcm, 0, pcm.size, AudioRecord.READ_BLOCKING)
                if (closed) return
                if (count <= 0 || count % 2 != 0) throw AppRouteDenied("copy_stream_failed")
                if (!receivedFrames) receivedFrames = true
                if (!sawSignal && !onTarget) {
                    for (i in 0 until count) if (pcm[i] != 0.toShort()) { sawSignal = true; break }
                }
                val gain = requestedGain
                val rendered = gain.render(pcm, count, scaled, silence)
                var offset = 0
                while (!closed && offset < count) {
                    val audible = onTarget
                    // Clock a silent buffer until Android reports the hardware port. Muted
                    // source PCM must not remain queued on a default output during warmup.
                    val samples = if (audible) rendered else silence
                    val n = out.write(samples, offset, count - offset, AudioTrack.WRITE_BLOCKING)
                    if (closed) return
                    if (n <= 0 || n % 2 != 0 || n > count - offset) throw AppRouteDenied("copy_stream_failed")
                    val reachedTarget = audible && onTarget
                    gainProof.written(if (reachedTarget) gain else null, n)
                    if (!consumedSignal) {
                        // An explicitly muted copy still needs real, capturable source PCM on resume.
                        proof.written(if (reachedTarget) pcm else silence, offset, n, reachedTarget)
                        if (!sawSignal && proof.sawSignal) sawSignal = true
                        if (onTarget && proof.consumed(out.playbackHeadPosition)) {
                            consumedSignal = true
                            handler.post { if (!closed) requestReadback(this) }
                        }
                    }
                    if (reachedTarget && gainProof.pending) {
                        gainProof.consumed(out.playbackHeadPosition)?.let { confirmed ->
                            handler.post {
                                if (!closed && onTarget && confirmed == requestedGain) {
                                    appliedGain = confirmed
                                    gainApplied(this, confirmed)
                                }
                            }
                        }
                    }
                    offset += n
                    if (firstWrite) {
                        firstWrite = false
                        handler.post { if (!closed) refreshOutput() }
                    }
                }
            }
        } catch (e: Exception) {
            handler.post { if (!closed) stopWith((e as? AppRouteDenied)?.reason ?: "copy_stream_failed") }
        }
    }

    private fun stopWith(reason: String) {
        if (closed) return
        onTarget = false
        runCatching { track?.setVolume(0f) }
        failure(this, reason)
    }

    override fun close() {
        if (closed) return
        closed = true
        onTarget = false
        val out = track
        track = null
        val record = capture?.record
        capture = null
        // Muting, pause and stop interrupt blocked I/O. Policy release runs even on a dead track.
        runCatching { out?.setVolume(0f) }
        runCatching { out?.removeOnRoutingChangedListener(outputChanged) }
        runCatching { out?.pause() }
        runCatching { out?.flush() }
        runCatching { record?.removeOnRoutingChangedListener(inputChanged) }
        runCatching { record?.unregisterAudioRecordingCallback(recording) }
        runCatching { record?.stop() }
        runCatching { removeModeListener?.invoke() }
        removeModeListener = null
        val trackRelease = runCatching { out?.release() }
        val recordRelease = runCatching { record?.release() }
        val mix = policy
        policy = null
        mix?.close()
        trackRelease.getOrThrow()
        recordRelease.getOrThrow()
    }

    private inline fun <T> checked(reason: String, operation: () -> T): T = try {
        operation()
    } catch (e: Exception) {
        val cause = if (e is InvocationTargetException) e.cause ?: e else e
        throw when (cause) {
            is AppRouteDenied -> cause
            is SecurityException -> AppRouteDenied(if (reason == "copy_output_unverified") reason else "capture_access_denied", cause)
            else -> AppRouteDenied(reason, cause)
        }
    } catch (e: LinkageError) { throw AppRouteDenied(reason, e) }

    companion object {
        private const val CHUNK_SAMPLES = 960 * 2
    }
}
