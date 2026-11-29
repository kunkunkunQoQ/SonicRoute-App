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
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor

/**
 * All policy, lifecycle and routing changes run on the service handler.
 * Supports one or multiple physical copy targets from a single REMOTE_SUBMIX capture.
 */
internal class LocalAppAudioForwarder(
    private val handler: Handler,
    private val audio: AudioManager,
    private val targets: List<AudioDeviceInfo>,
    initialGain: LocalCopyGain,
    private val gainApplied: (LocalAppAudioForwarder, LocalCopyGain) -> Unit,
    private val requestReadback: (LocalAppAudioForwarder) -> Unit,
    private val failure: (LocalAppAudioForwarder, String) -> Unit
) : AutoCloseable {
    private data class Frame(val raw: ShortArray, val rendered: ShortArray, val count: Int, val gain: LocalCopyGain)

    private inner class Sink(val target: AudioDeviceInfo, val track: AudioTrack) {
        val outputChanged = AudioRouting.OnRoutingChangedListener { refreshOutput() }
        val proof = LocalCopyPcmEvidence()
        val gainProof = LocalCopyGainReadback()
        val queue = ArrayBlockingQueue<Frame>(4)
        var worker: Thread? = null
        @Volatile var onTarget = false
        @Volatile var consumedSignal = false
        @Volatile var sawSignal = false
        @Volatile var appliedGain: LocalCopyGain? = null
    }

    init {
        require(targets.isNotEmpty()) { "At least one copy output target is required" }
    }

    private var policy: LocalAppAudioPolicy? = null
    private var sourceSessions = emptySet<Int>()
    private var capture: LocalAppAudioPolicy.Capture? = null
    private var sinks: List<Sink> = emptyList()
    private var removeModeListener: (() -> Unit)? = null
    private val executor = Executor { task -> handler.post(task) }
    private val inputChanged = AudioRouting.OnRoutingChangedListener { checkInput() }
    private var sourceCheckPending = false
    private val recording = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) = checkInput()
    }
    @Volatile private var closed = false
    @Volatile var requestedGain = initialGain
        internal set
    var appliedGain: LocalCopyGain? = null
        private set
    val consumedSignal: Boolean get() = sinks.isNotEmpty() && sinks.all { it.consumedSignal }
    val sawSignal: Boolean get() = sinks.any { it.sawSignal }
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

        val builtSinks = ArrayList<Sink>(targets.size)
        try {
            val min = AudioTrack.getMinBufferSize(LocalAppAudioPolicy.RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            if (min <= 0) throw AppRouteDenied("copy_output_unverified")
            val bufferSize = maxOf(min, 2 * CHUNK_SAMPLES * Short.SIZE_BYTES)
            for (target in targets) {
                val out = checked("copy_output_unverified") {
                    fun buildTrack(performanceMode: Int): AudioTrack {
                        val builder = AudioTrack.Builder()
                            .setAudioAttributes(ownedMediaAttributes())
                            .setAudioFormat(LocalAppAudioPolicy.pcmFormat())
                            .setPerformanceMode(performanceMode)
                            .setTransferMode(AudioTrack.MODE_STREAM)
                            .setBufferSizeInBytes(bufferSize)
                        if (Build.VERSION.SDK_INT >= 34) LocalAppAudioPolicy.shellAudioContext(ctx)?.let { builder.setContext(it) }
                        return builder.build()
                    }
                    val fast = runCatching { buildTrack(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY) }.getOrNull()
                    if (fast != null && fast.state == AudioTrack.STATE_INITIALIZED) fast
                    else {
                        runCatching { fast?.release() }
                        buildTrack(AudioTrack.PERFORMANCE_MODE_NONE)
                    }
                }
                val sink = Sink(target, out)
                builtSinks += sink
                checked("copy_output_unverified") {
                    if (out.state != AudioTrack.STATE_INITIALIZED || out.setVolume(0f) != AudioTrack.SUCCESS ||
                        !out.setPreferredDevice(target)) throw AppRouteDenied("copy_output_unverified")
                    out.addOnRoutingChangedListener(sink.outputChanged, handler)
                }
            }
        } catch (e: Throwable) {
            for (sink in builtSinks) {
                runCatching { sink.track.removeOnRoutingChangedListener(sink.outputChanged) }
                runCatching { sink.track.release() }
            }
            throw e
        }
        sinks = builtSinks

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
            for (sink in builtSinks) {
                sink.track.play()
                if (sink.track.playState != AudioTrack.PLAYSTATE_PLAYING) throw AppRouteDenied("copy_output_unverified")
            }
        }
        refreshOutput()
        if (!closed) {
            if (builtSinks.size == 1) {
                Thread({ pumpSingle(record, builtSinks.single()) }, "SonicRoute-local-app-audio").start()
            } else {
                for (sink in builtSinks) {
                    val writer = Thread({ pumpSink(sink) }, "SonicRoute-local-app-sink-${sink.target.id}")
                    writer.isDaemon = true
                    sink.worker = writer
                    writer.start()
                }
                Thread({ pumpMulti(record, builtSinks) }, "SonicRoute-local-app-audio").start()
            }
        }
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

    private fun routedTarget(sink: Sink): AudioDeviceInfo? {
        val out = sink.track
        if (out.playState != AudioTrack.PLAYSTATE_PLAYING) return null
        val port = if (Build.VERSION.SDK_INT >= 36) {
            // The project builds with API 35. Newer Android exposes every simultaneous hardware port.
            (out.javaClass.getMethod("getRoutedDevices").invoke(out) as? List<*>)?.singleOrNull() as? AudioDeviceInfo
        } else out.routedDevice
        val target = sink.target
        return port?.takeIf { it.isSink && it.id == target.id && it.type == target.type && it.address == target.address }
    }

    fun refreshOutput(sourceReadBack: Boolean = false): List<AudioDeviceInfo>? {
        if (closed || sinks.isEmpty()) return null
        val verified = ArrayList<AudioDeviceInfo>(sinks.size)
        var needsSourceReadback = false
        for (sink in sinks) {
            val port = runCatching { routedTarget(sink) }.getOrNull()
            if (port != null && !sink.onTarget) {
                if (!sourceReadBack) {
                    needsSourceReadback = true
                } else {
                    if (sink.track.setVolume(1f) != AudioTrack.SUCCESS) {
                        stopWith("copy_output_unverified")
                        return null
                    }
                    sink.onTarget = true
                    verified += port
                }
            } else if (port == null && sink.onTarget) {
                stopWith("copy_output_unverified")
                return null
            } else if (port != null) {
                verified += port
            }
        }
        if (needsSourceReadback && !sourceCheckPending) {
            // Selecting a hardware device for our track can move another track on a shared
            // OEM output. Read the source again after this output actually starts routing.
            sourceCheckPending = true
            handler.post { sourceCheckPending = false; if (!closed) requestReadback(this) }
        }
        return if (verified.size == sinks.size && sinks.all { it.onTarget }) verified else null
    }

    private fun writeToSink(
        sink: Sink,
        raw: ShortArray,
        rendered: ShortArray,
        silence: ShortArray,
        count: Int,
        gain: LocalCopyGain,
        firstWrite: Boolean
    ): Boolean {
        val out = sink.track
        var offset = 0
        var didFirst = firstWrite
        while (!closed && offset < count) {
            val audible = sink.onTarget
            // Clock a silent buffer until Android reports the hardware port. Muted
            // source PCM must not remain queued on a default output during warmup.
            val samples = if (audible) rendered else silence
            val n = out.write(samples, offset, count - offset, AudioTrack.WRITE_BLOCKING)
            if (closed) return didFirst
            if (n <= 0 || n % 2 != 0 || n > count - offset) throw AppRouteDenied("copy_stream_failed")
            val reachedTarget = audible && sink.onTarget
            sink.gainProof.written(if (reachedTarget) gain else null, n)
            if (!sink.consumedSignal) {
                // An explicitly muted copy still needs real, capturable source PCM on resume.
                sink.proof.written(if (reachedTarget) raw else silence, offset, n, reachedTarget)
                if (!sink.sawSignal && sink.proof.sawSignal) sink.sawSignal = true
                if (sink.onTarget && sink.proof.consumed(out.playbackHeadPosition)) {
                    sink.consumedSignal = true
                    handler.post { if (!closed) requestReadback(this) }
                }
            }
            if (reachedTarget && sink.gainProof.pending) {
                sink.gainProof.consumed(out.playbackHeadPosition)?.let { confirmed ->
                    handler.post {
                        if (!closed && sink.onTarget && confirmed == requestedGain) {
                            sink.appliedGain = confirmed
                            if (sinks.all { it.onTarget && it.appliedGain == confirmed }) {
                                appliedGain = confirmed
                                gainApplied(this, confirmed)
                            }
                        }
                    }
                }
            }
            offset += n
            if (didFirst) {
                didFirst = false
                handler.post { if (!closed) refreshOutput() }
            }
        }
        return didFirst
    }

    private fun pumpSingle(record: AudioRecord, sink: Sink) {
        // 20 ms of stereo PCM16, reused until stop. Partial writes account for exactly the samples accepted.
        val pcm = ShortArray(CHUNK_SAMPLES)
        val silence = ShortArray(CHUNK_SAMPLES)
        val scaled = ShortArray(CHUNK_SAMPLES)
        var firstWrite = true
        try {
            while (!closed) {
                val count = record.read(pcm, 0, pcm.size, AudioRecord.READ_BLOCKING)
                if (closed) return
                if (count <= 0 || count % 2 != 0) throw AppRouteDenied("copy_stream_failed")
                if (!receivedFrames) receivedFrames = true
                if (!sink.sawSignal && !sink.onTarget) {
                    for (i in 0 until count) if (pcm[i] != 0.toShort()) { sink.sawSignal = true; break }
                }
                val gain = requestedGain
                val rendered = gain.render(pcm, count, scaled, silence)
                firstWrite = writeToSink(sink, pcm, rendered, silence, count, gain, firstWrite)
            }
        } catch (e: Exception) {
            handler.post { if (!closed) stopWith((e as? AppRouteDenied)?.reason ?: "copy_stream_failed") }
        }
    }

    private fun pumpMulti(record: AudioRecord, targets: List<Sink>) {
        val pcm = ShortArray(CHUNK_SAMPLES)
        val silence = ShortArray(CHUNK_SAMPLES)
        val scaled = ShortArray(CHUNK_SAMPLES)
        try {
            while (!closed) {
                val count = record.read(pcm, 0, pcm.size, AudioRecord.READ_BLOCKING)
                if (closed) return
                if (count <= 0 || count % 2 != 0) throw AppRouteDenied("copy_stream_failed")
                if (!receivedFrames) receivedFrames = true
                val gain = requestedGain
                val rendered = gain.render(pcm, count, scaled, silence)
                val rawCopy = pcm.copyOf(count)
                val renderedCopy = if (rendered === pcm) rawCopy else rendered.copyOf(count)
                val frame = Frame(rawCopy, renderedCopy, count, gain)
                for (sink in targets) {
                    if (!sink.sawSignal && !sink.onTarget) {
                        for (i in 0 until count) if (rawCopy[i] != 0.toShort()) { sink.sawSignal = true; break }
                    }
                    if (!sink.queue.offer(frame)) {
                        sink.queue.poll()
                        sink.queue.offer(frame)
                    }
                }
            }
        } catch (e: Exception) {
            handler.post { if (!closed) stopWith((e as? AppRouteDenied)?.reason ?: "copy_stream_failed") }
        }
    }

    private fun pumpSink(sink: Sink) {
        val silence = ShortArray(CHUNK_SAMPLES)
        var firstWrite = true
        try {
            while (!closed) {
                val frame = sink.queue.take()
                if (closed) return
                firstWrite = writeToSink(sink, frame.raw, frame.rendered, silence, frame.count, frame.gain, firstWrite)
            }
        } catch (_: InterruptedException) {
            // Normal shutdown
        } catch (e: Exception) {
            handler.post { if (!closed) stopWith((e as? AppRouteDenied)?.reason ?: "copy_stream_failed") }
        }
    }

    private fun stopWith(reason: String) {
        if (closed) return
        for (sink in sinks) {
            sink.onTarget = false
            runCatching { sink.track.setVolume(0f) }
        }
        failure(this, reason)
    }

    override fun close() {
        if (closed) return
        closed = true
        val activeSinks = sinks
        sinks = emptyList()
        for (sink in activeSinks) {
            sink.onTarget = false
            sink.queue.clear()
            sink.worker?.interrupt()
            sink.worker = null
            runCatching { sink.track.setVolume(0f) }
            runCatching { sink.track.removeOnRoutingChangedListener(sink.outputChanged) }
            runCatching { sink.track.pause() }
            runCatching { sink.track.flush() }
        }
        val record = capture?.record
        capture = null
        // Muting, pause and stop interrupt blocked I/O. Policy release runs even on a dead track.
        runCatching { record?.removeOnRoutingChangedListener(inputChanged) }
        runCatching { record?.unregisterAudioRecordingCallback(recording) }
        runCatching { record?.stop() }
        runCatching { removeModeListener?.invoke() }
        removeModeListener = null
        var releaseFailure: Throwable? = null
        for (sink in activeSinks) {
            runCatching { sink.track.release() }.onFailure { if (releaseFailure == null) releaseFailure = it }
        }
        val recordRelease = runCatching { record?.release() }
        val mix = policy
        policy = null
        mix?.close()
        releaseFailure?.let { throw it }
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
