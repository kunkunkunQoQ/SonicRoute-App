package org.sonicroute.core

import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

fun validMirrorText(text: String) = text.length in 1..4096 && '\u0000' !in text && text.encodeToByteArray().size <= 4096

data class ScreenUnit(val bytes: ByteArray, val ptsUs: Long, val config: Boolean, val key: Boolean) {
    val encodedNs = System.nanoTime()
}

data class DisplayOpenOptions(
    val codec: String = "h264",
    val maxFps: Int = 20,
    val bitRate: Int = 2_000_000,
    val maxSide: Int = 1280,
    val creditFlow: Boolean = false,
    val mediaChannelFlow: Boolean = false,
    val initialCredit: Int = 4,
    val abrEnabled: Boolean = true
)

data class RemoteInputSessionInfo(
    val engine: String,
    val displayWidth: Int,
    val displayHeight: Int,
    val rotation: Int,
    val maxPointers: Int,
    val keysMode: String
)

interface RemoteInputSink : Closeable {
    fun onCommand(command: RemoteInputProtocol.Command): Boolean
}

/**
 * Single-use ticket authorizing one same-port dedicated mTLS video channel ("media_v2")
 * bound strictly to an active authenticated session, peer certificate fingerprint, and display streamId.
 */
internal data class MediaAttachTicket(
    val token: String,
    val sessionId: String,
    val peerFingerprint: String,
    val streamId: Long,
    val expiresAtNs: Long,
    val runStream: (OutputStream, () -> Unit) -> Unit
)

/** The codec never waits for the network. A slow reader resumes at an independently decodable frame. */
class ScreenFrames(
    val width: Int,
    val height: Int,
    val displayWidth: Int = width,
    val displayHeight: Int = height,
    val rotation: Int = 0,
    val codec: String = "h264",
    private val maxQueue: Int = 4,
    private val onSyncRequest: () -> Unit = {},
    private val onCreditTakeover: () -> Unit = {},
    internal val choosePreset: ((String) -> Boolean)? = null,
    private val onPacketFeedback: ((packetBytes: Int, writeDurationNs: Long, ptsUs: Long, isKeyFrame: Boolean, isConfig: Boolean, nowNs: Long) -> Unit)? = null,
    private val stopCapture: () -> Unit
) : Closeable {
    private val lock = Object()
    private val queue = ArrayDeque<ScreenUnit>()
    private var videoFrames = 0
    private var hasConsumerRead = false
    private var config: ScreenUnit? = null
    private var needKey = true
    private var ended = false
    private var creditTakeover = false
    private val receiverLagUs = java.util.concurrent.atomic.AtomicLong()
    fun takeReceiverLagUs() = receiverLagUs.getAndSet(0)
    internal fun reportLag(lag: Long) = receiverLagUs.set(lag)
    private val measurements = LongArray(3)
    internal fun timing() = synchronized(lock) { measurements.clone() }
    internal fun recordTiming(frame: ScreenUnit, startNs: Long, endNs: Long) {
        if (frame.config) return
        synchronized(lock) {
            measurements[0] = (frame.encodedNs / 1000 - frame.ptsUs).takeIf { it in 0..2_000_000L } ?: -1L
            measurements[1] = (startNs - frame.encodedNs) / 1000
            measurements[2] = (endNs - startNs) / 1000
        }
    }

    internal fun switchToCredit() {
        synchronized(lock) {
            if (ended || creditTakeover) return
            creditTakeover = true
            queue.clear()
            videoFrames = 0
            needKey = true
            lock.notifyAll()
        }
        onCreditTakeover()
    }

    internal fun hasQueuedFrame(): Boolean = synchronized(lock) { videoFrames > 0 }

    /** Returns true when backlog loss or missing keyframe requires the encoder to produce a new sync frame. */
    fun offer(unit: ScreenUnit): Boolean = synchronized(lock) {
        if (ended || unit.bytes.isEmpty() || unit.bytes.size > MAX_UNIT) return false
        if (unit.config) {
            config = unit
            needKey = true
            queue.clear()
            videoFrames = 0
            return false
        }
        if (unit.key && config != null) {
            // A new random access point supersedes unsent video. Keep pending codec data,
            // but don't force the decoder to restart at every periodic keyframe.
            val sendConfig = needKey || queue.firstOrNull()?.config == true
            queue.clear()
            videoFrames = 0
            if (sendConfig) queue.addLast(config!!)
            needKey = false
        } else if (needKey) {
            return hasConsumerRead || videoFrames > 0
        } else if (videoFrames >= maxQueue.coerceAtLeast(1)) {
            // Keep the decodable startup prefix for a static screen. Once a delta is
            // missing, draining the queue must not make later deltas valid again.
            if (hasConsumerRead) {
                queue.clear()
                videoFrames = 0
            }
            needKey = true
            return true
        }
        queue.addLast(unit)
        videoFrames++
        lock.notifyAll()
        false
    }

    fun requestSyncFrame() {
        val active = synchronized(lock) { !ended }
        if (active) runCatching { onSyncRequest() }
    }

    fun reportPacketWritten(
        packetBytes: Int,
        writeDurationNs: Long,
        ptsUs: Long,
        isKeyFrame: Boolean,
        isConfig: Boolean,
        nowNs: Long
    ) {
        onPacketFeedback?.invoke(packetBytes, writeDurationNs, ptsUs, isKeyFrame, isConfig, nowNs)
    }

    internal fun read(media: Boolean = false): ScreenUnit? = synchronized(lock) {
        hasConsumerRead = true
        while (!ended && !(media && creditTakeover) && queue.isEmpty()) lock.wait()
        if (ended || (media && creditTakeover)) null else {
            val next = queue.removeFirst()
            if (!next.config && videoFrames > 0) videoFrames--
            next
        }
    }

    override fun close() {
        synchronized(lock) {
            if (ended) return
            ended = true
            queue.clear()
            videoFrames = 0
            config = null
            lock.notifyAll()
        }
        stopCapture()
    }

    companion object {
        const val CREDIT_MAX_BIT_RATE = 12_000_000

        fun encoderRates(maxFps: Int, bitRate: Int) = buildList {
            add(maxFps to bitRate)
            for (fps in listOf(60, 30, 20)) {
                if (fps >= maxFps) continue
                // A frame-rate limit alone does not require giving up the selected quality.
                add(fps to bitRate)
                if (bitRate > 4_000_000) add(fps to 4_000_000)
            }
        }

        const val MAX_UNIT = 2 * 1024 * 1024
        const val CHUNK = 32768
        const val FLOW_PULL = "pull_v1"
        const val FLOW_CREDIT = "credit_v1"
        const val FLOW_MEDIA_V2 = "media_v2"

        const val PACKET_FLAG_CONFIG = 1L shl 63
        const val PACKET_FLAG_KEY_FRAME = 1L shl 62
        const val PACKET_PTS_MASK = PACKET_FLAG_KEY_FRAME - 1L

        fun fitSize(width: Int, height: Int, maxSide: Int = 1280): Pair<Int, Int> {
            require(width > 0 && height > 0)
            val scale = minOf(1.0, maxSide.coerceIn(480, 1280).toDouble() / maxOf(width, height), 720.0 / minOf(width, height))
            fun align(value: Int) = ((value * scale).toInt() / 16 * 16).coerceAtLeast(16)
            return align(width) to align(height)
        }

        /** ADB-parity 8-pixel aligned scaling up to maxSide (e.g. 1920 for 1080p). */
        fun fitSizeForMaxSide(width: Int, height: Int, maxSide: Int): Pair<Int, Int> {
            require(width > 0 && height > 0)
            val capped = maxSide.coerceIn(320, 2560)
            val major = maxOf(width, height)
            val scale = if (major > capped) capped.toDouble() / major.toDouble() else 1.0
            fun round8(value: Int): Int {
                val scaled = kotlin.math.round(value * scale).toInt()
                return (((scaled + 4) / 8) * 8).coerceAtLeast(16)
            }
            var w = round8(width)
            var h = round8(height)
            while (maxOf(w, h) > capped && minOf(w, h) > 16) {
                w = (w - 8).coerceAtLeast(16)
                h = (h - 8).coerceAtLeast(16)
            }
            return w to h
        }
    }
}

interface SrapDisplayBridge {
    fun clipboard(session: String, peer: String, revision: Long, frames: ScreenFrames, text: String?): OperationResult<JsonObject> =
        OperationResult.Failure(ProtocolError.UNSUPPORTED)
    fun grantsDisplay(session: String, peer: String): Boolean = false
    fun openDisplay(session: String, peer: String, revision: Long): OperationResult<ScreenFrames> =
        OperationResult.Failure(ProtocolError.NOT_IMPLEMENTED)
    fun openDisplay(session: String, peer: String, revision: Long, options: DisplayOpenOptions): OperationResult<ScreenFrames> =
        openDisplay(session, peer, revision)
    fun openRemoteInput(
        session: String,
        peer: String,
        revision: Long,
        displayStreamId: Long,
        inputStreamId: Long
    ): OperationResult<Pair<RemoteInputSessionInfo, RemoteInputSink>> =
        OperationResult.Failure(ProtocolError.UNSUPPORTED, "remote_input_unsupported")
    fun promptRemoteInput(session: String, peer: String, revision: Long): OperationResult<String> =
        OperationResult.Failure(ProtocolError.UNSUPPORTED, "remote_input_unsupported")
}

internal class SrapDisplay(
    private val bridge: SrapOperationBridge,
    private val current: () -> Boolean,
    private val allocate: () -> Long,
    private val send: (Long, ByteArray) -> Boolean,
    private val sendFrameEvent: (Long, Long, Int, Long, Boolean, Boolean) -> Unit = { _, _, _, _, _, _ -> },
    private val onStopped: (Long, Boolean) -> Unit = { _, _ -> },
    private val registerMediaTicket: ((MediaAttachTicket) -> Unit)? = null,
    private val revokeMediaTickets: ((sessionId: String, streamId: Long) -> Unit)? = null
) : Closeable {
    private class Active(
        val id: Long,
        val session: String,
        val peer: String,
        val lease: OperationLease,
        val frames: ScreenFrames,
        var opening: String?,
        @Volatile var creditFlow: Boolean,
        val mediaChannelFlow: Boolean,
        val creditWindow: Int,
        val recoverable: Boolean
    ) {
        val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "SRAP screen sender").apply { isDaemon = true } }
        val creditLock = Object()
        var seq = 0L
        var sentFrames = 0L
        var consumedFrames = 0L
        var creditArmed = false
        var mediaAttached = false
        @Volatile var closeMediaSocket: (() -> Unit)? = null
        var request: String? = null
        var lastResponse = System.nanoTime()
        var deadline: java.util.concurrent.ScheduledFuture<*>? = null
        @Volatile var stopped = false
    }

    private val lock = Any()
    private var active: Active? = null
    private var closed = false

    fun activeStreamId(): Long? = synchronized(lock) { active?.id }

    fun open(session: String, peer: String, rev: Long, params: JsonObject, request: String): OperationResult<JsonObject> {
        val allowedKeys = setOf("codec", "flow", "maxFps", "bitRate", "credit", "maxSide", "abr", "recover")
        if (params.fields.keys.any { it !in allowedKeys }) return failure(ProtocolError.INVALID_ARGUMENT)
        val requestedCodec = SrapCodec.requiredText(params, "codec")
        if (requestedCodec != "h264" && requestedCodec != "h265") return failure(ProtocolError.INVALID_ARGUMENT)
        val flow = SrapCodec.optionalText(params, "flow") ?: ScreenFrames.FLOW_PULL
        if (flow != ScreenFrames.FLOW_PULL && flow != ScreenFrames.FLOW_CREDIT && flow != ScreenFrames.FLOW_MEDIA_V2) {
            return failure(ProtocolError.INVALID_ARGUMENT)
        }
        val maxFps = if (params.has("maxFps")) {
            val v = SrapCodec.requiredLong(params, "maxFps")
            if (v !in 15L..120L) return failure(ProtocolError.INVALID_ARGUMENT)
            v.toInt()
        } else 20
        val bitRate = if (params.has("bitRate")) {
            val v = SrapCodec.requiredLong(params, "bitRate")
            if (v !in 500_000L..25_000_000L) return failure(ProtocolError.INVALID_ARGUMENT)
            v.toInt()
        } else 2_000_000
        val maxSide = if (params.has("maxSide")) {
            val v = SrapCodec.requiredLong(params, "maxSide")
            if (v !in 480L..2560L) return failure(ProtocolError.INVALID_ARGUMENT)
            v.toInt()
        } else 1280
        val initialCredit = if (params.has("credit")) {
            val v = SrapCodec.requiredLong(params, "credit")
            if (v !in 1L..8L) return failure(ProtocolError.INVALID_ARGUMENT)
            v.toInt()
        } else 4
        val abrEnabled = if (params.has("abr")) {
            (params["abr"] as? JsonBool)?.value ?: return failure(ProtocolError.INVALID_ARGUMENT)
        } else true

        if (!current() || !bridge.grantsDisplay(session, peer)) return failure(ProtocolError.PERMISSION_REQUIRED)
        val lease = bridge.currentPermissionSnapshot().acquireLease(Capability.MIRROR_DISPLAY, "one_projection", rev)
        if (lease !is OperationResult.Done) return lease as OperationResult.Failure
        val limits = lease.value.authorizedLimits
        val creditMode = flow == ScreenFrames.FLOW_CREDIT
        val mediaMode = flow == ScreenFrames.FLOW_MEDIA_V2
        val recover = params.has("recover")
        if (recover && (params["recover"] != JsonBool(true) || !mediaMode || limits["recover"] != "1" ||
                limits["flow"] != ScreenFrames.FLOW_CREDIT)) return failure(ProtocolError.INVALID_ARGUMENT)
        if (creditMode && limits["flow"] != ScreenFrames.FLOW_CREDIT &&
            limits["flows"]?.split(',')?.contains(ScreenFrames.FLOW_CREDIT) != true
        ) {
            return failure(ProtocolError.INVALID_ARGUMENT)
        }
        if (mediaMode && (registerMediaTicket == null ||
                limits["flows"]?.split(',')?.contains(ScreenFrames.FLOW_MEDIA_V2) != true)
        ) {
            return failure(ProtocolError.INVALID_ARGUMENT)
        }
        if (requestedCodec == "h265" && limits["codecs"]?.split(',')?.contains("h265") != true) {
            return failure(ProtocolError.INVALID_ARGUMENT)
        }
        synchronized(lock) { if (closed || active != null) return failure(ProtocolError.BUSY) }
        val id = allocate()
        val opts = DisplayOpenOptions(
            codec = requestedCodec,
            maxFps = maxFps,
            bitRate = if (creditMode) minOf(bitRate, ScreenFrames.CREDIT_MAX_BIT_RATE) else bitRate,
            maxSide = maxSide,
            creditFlow = creditMode,
            mediaChannelFlow = mediaMode,
            initialCredit = initialCredit,
            abrEnabled = abrEnabled
        )
        val opened = if (opts == DisplayOpenOptions()) {
            bridge.openDisplay(session, peer, rev)
        } else {
            val withOpts = bridge.openDisplay(session, peer, rev, opts)
            if (withOpts is OperationResult.Failure && withOpts.error == ProtocolError.NOT_IMPLEMENTED) {
                bridge.openDisplay(session, peer, rev)
            } else withOpts
        }
        if (opened !is OperationResult.Done) return opened as? OperationResult.Failure ?: failure(ProtocolError.IO_FAILURE)
        val a = Active(id, session, peer, lease.value, opened.value, request, creditMode, mediaMode, initialCredit, recover)
        val mediaToken = if (mediaMode) SrapCrypto.toHexUpper(SrapCrypto.randomBytes(32)).lowercase() else null
        synchronized(lock) {
            if (closed || active != null || !authorized(a)) {
                a.stopped = true
                a.frames.close()
                a.worker.shutdown()
                return failure(ProtocolError.STALE_SESSION)
            }
            active = a
            if (mediaMode && mediaToken != null) {
                armMediaAttachDeadline(a)
                registerMediaTicket?.invoke(
                    MediaAttachTicket(
                        token = mediaToken,
                        sessionId = session,
                        peerFingerprint = peer,
                        streamId = id,
                        expiresAtNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(10),
                        runStream = { out, closeTransport -> runMediaV2Loop(a, out, closeTransport) }
                    )
                )
            } else {
                arm(a)
            }
        }
        val body = buildList<Pair<String, JsonValue?>> {
            add("streamId" to StrictJson.num(id))
            add("width" to StrictJson.num(a.frames.width))
            add("height" to StrictJson.num(a.frames.height))
            add("codec" to StrictJson.str(a.frames.codec))
            if (creditMode) {
                add("flow" to StrictJson.str(ScreenFrames.FLOW_CREDIT))
                add("credit" to StrictJson.num(initialCredit))
                add("displayWidth" to StrictJson.num(a.frames.displayWidth))
                add("displayHeight" to StrictJson.num(a.frames.displayHeight))
                add("rotation" to StrictJson.num(a.frames.rotation))
            } else if (mediaMode && mediaToken != null) {
                add("flow" to StrictJson.str(ScreenFrames.FLOW_MEDIA_V2))
                add("mediaToken" to StrictJson.str(mediaToken))
                add("displayWidth" to StrictJson.num(a.frames.displayWidth))
                add("displayHeight" to StrictJson.num(a.frames.displayHeight))
                add("rotation" to StrictJson.num(a.frames.rotation))
            }
        }
        return OperationResult.Done(StrictJson.obj(*body.toTypedArray()))
    }

    /**
     * Dedicated binary video loop running directly on the accepted media_v2 TLS socket thread.
     * Matches ADB PacketWriter 12-byte header ([8B ptsFlags][4B size][payload]) with zero JSON,
     * zero SRAP chunking copies, and direct TCP backpressure timing into AdaptiveBitrateController.
     */
    private fun runMediaV2Loop(a: Active, rawOutput: OutputStream, closeTransport: () -> Unit) {
        val admitted = synchronized(lock) {
            if (active !== a || a.stopped || a.mediaAttached || a.creditFlow || !authorized(a)) false
            else {
                a.mediaAttached = true
                a.closeMediaSocket = closeTransport
                a.deadline?.cancel(false)
                a.deadline = null
                true
            }
        }
        if (!admitted) {
            runCatching { closeTransport() }
            return
        }
        if (!a.frames.hasQueuedFrame()) a.frames.requestSyncFrame()
        val buffered = BufferedOutputStream(rawOutput, 65536)
        val header = ByteArray(12)
        val headerBuf = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        try {
            while (!a.stopped && !a.creditFlow && live(a)) {
                val frame = a.frames.read(media = true) ?: break
                if (a.stopped || a.creditFlow || !live(a)) break
                val ptsAndFlags = if (frame.config) {
                    ScreenFrames.PACKET_FLAG_CONFIG
                } else {
                    var v = frame.ptsUs and ScreenFrames.PACKET_PTS_MASK
                    if (frame.key) v = v or ScreenFrames.PACKET_FLAG_KEY_FRAME
                    v
                }
                headerBuf.clear()
                headerBuf.putLong(ptsAndFlags)
                headerBuf.putInt(frame.bytes.size)
                val writeStartNs = System.nanoTime()
                buffered.write(header, 0, 12)
                buffered.write(frame.bytes, 0, frame.bytes.size)
                buffered.flush()
                val nowNs = System.nanoTime()
                a.frames.recordTiming(frame, writeStartNs, nowNs)
                a.frames.reportPacketWritten(
                    packetBytes = frame.bytes.size + 12,
                    writeDurationNs = (nowNs - writeStartNs).coerceAtLeast(0L),
                    ptsUs = frame.ptsUs,
                    isKeyFrame = frame.key,
                    isConfig = frame.config,
                    nowNs = nowNs
                )
            }
        } catch (_: IOException) {
            synchronized(lock) {
                if (active === a && a.recoverable && !a.creditFlow && authorized(a)) {
                    a.closeMediaSocket = null
                    a.deadline = deadlines.schedule({
                        stop(a.id, notifyClient = true, mediaOnly = true)
                    }, 8, TimeUnit.SECONDS)
                    return
                }
            }
        } finally {
            runCatching { closeTransport() }
            if (synchronized(lock) { active === a && !a.creditFlow && a.deadline == null }) {
                stop(a.id, notifyClient = true, mediaOnly = true)
            }
        }
    }

    private fun startCreditPushLoop(a: Active) {
        val worker = a.worker
        try {
            worker.execute {
                try {
                    if (!a.frames.hasQueuedFrame()) a.frames.requestSyncFrame()
                    while (!a.stopped && live(a)) {
                        var stalled = false
                        synchronized(a.creditLock) {
                            var waitStart = 0L
                            while (!a.stopped && live(a) && (a.sentFrames - a.consumedFrames) >= a.creditWindow) {
                                if (waitStart == 0L) waitStart = System.nanoTime()
                                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - waitStart)
                                val remainingMs = 30_000L - elapsedMs
                                if (remainingMs <= 0L) {
                                    stalled = true
                                    break
                                }
                                a.creditLock.wait(minOf(remainingMs, 1000L))
                            }
                        }
                        if (stalled || a.stopped || !live(a)) {
                            stop(a.id, notifyClient = true)
                            return@execute
                        }
                        val frame = runCatching { a.frames.read() }.getOrNull()
                        if (frame == null || a.stopped || !live(a)) {
                            stop(a.id, notifyClient = true)
                            return@execute
                        }
                        val writeStartNs = System.nanoTime()
                        var offset = 0
                        while (offset < frame.bytes.size && !a.stopped && live(a)) {
                            val end = minOf(offset + ScreenFrames.CHUNK, frame.bytes.size)
                            val bytes = if (offset == 0 && end == frame.bytes.size) frame.bytes else frame.bytes.copyOfRange(offset, end)
                            if (!synchronized(a) { !a.stopped && live(a) && send(a.id, bytes) }) break
                            offset = end
                        }
                        if (offset != frame.bytes.size || a.stopped || !live(a)) {
                            stop(a.id, notifyClient = true)
                            return@execute
                        }
                        val frameSeq: Long
                        synchronized(a.creditLock) {
                            frameSeq = a.seq++
                            a.sentFrames++
                            a.lastResponse = System.nanoTime()
                        }
                        sendFrameEvent(a.id, frameSeq, offset, frame.ptsUs, frame.config, frame.key)
                        val nowNs = System.nanoTime()
                        a.frames.recordTiming(frame, writeStartNs, nowNs)
                        a.frames.reportPacketWritten(
                            packetBytes = offset,
                            writeDurationNs = (nowNs - writeStartNs).coerceAtLeast(0L),
                            ptsUs = frame.ptsUs,
                            isKeyFrame = frame.key,
                            isConfig = frame.config,
                            nowNs = nowNs
                        )
                    }
                } finally {
                    if (synchronized(lock) { active === a }) stop(a.id, notifyClient = true)
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            stop(a.id, notifyClient = true)
        }
    }

    fun control(op: String, params: JsonObject, rev: Long, audio: () -> LongArray?): OperationResult<JsonObject> {
        val id = SrapCodec.requiredLong(params, "streamId")
        val a = synchronized(lock) { active?.takeIf { it.id == id } } ?: return failure(ProtocolError.STALE_SESSION)
        if (!live(a)) return failure(ProtocolError.PERMISSION_LOST)
        val limits = a.lease.authorizedLimits
        when (op) {
            "display.recover" -> {
                if (params.fields.size != 1 || !a.recoverable) return failure(ProtocolError.INVALID_ARGUMENT)
                val close = synchronized(lock) {
                    if (active !== a || a.creditFlow) return failure(ProtocolError.STALE_SESSION)
                    a.creditFlow = true
                    a.deadline?.cancel(false)
                    a.lastResponse = System.nanoTime()
                    arm(a)
                    a.closeMediaSocket.also { a.closeMediaSocket = null }
                }
                revokeMediaTickets?.invoke(a.session, id)
                a.frames.switchToCredit()
                runCatching { close?.invoke() }
                a.frames.requestSyncFrame()
                return OperationResult.Done(StrictJson.obj("streamId" to StrictJson.num(id),
                    "flow" to StrictJson.str(ScreenFrames.FLOW_CREDIT)))
            }
            "display.timing" -> {
                if (params.fields.size != 2 || limits["timing"] != "1") return failure(ProtocolError.INVALID_ARGUMENT)
                val lag = SrapCodec.requiredLong(params, "lagUs")
                if (lag !in 0..2_000_000L) return failure(ProtocolError.INVALID_ARGUMENT)
                a.frames.reportLag(lag)
                val video = a.frames.timing()
                val pcm = audio()
                return OperationResult.Done(StrictJson.obj("streamId" to StrictJson.num(id),
                    "nowUs" to StrictJson.num(System.nanoTime() / 1000),
                    "encodeUs" to StrictJson.num(video[0]),
                    "queueUs" to StrictJson.num(video[1]),
                    "writeUs" to StrictJson.num(video[2]),
                    "audioId" to pcm?.get(0)?.let(StrictJson::num),
                    "audioFrame" to pcm?.get(1)?.let(StrictJson::num),
                    "audioUs" to pcm?.get(2)?.let(StrictJson::num)))
            }
            "display.preset" -> {
                val preset = SrapCodec.requiredText(params, "preset")
                if (params.fields.size != 2 || limits["presets"] != "1" || preset !in listOf("fast", "balanced", "hd"))
                    return failure(ProtocolError.INVALID_ARGUMENT)
                if (a.frames.choosePreset?.invoke(preset) != true) return failure(ProtocolError.BUSY)
                return OperationResult.Done(StrictJson.obj("preset" to StrictJson.str(preset)))
            }
            "display.clipboard" -> {
                if (limits["clipboard"] != "foreground_text" || params.fields.keys.any { it != "streamId" && it != "text" })
                    return failure(ProtocolError.INVALID_ARGUMENT)
                val text = (params["text"] as? JsonString)?.value
                if (params.has("text") && (text == null || !validMirrorText(text))) return failure(ProtocolError.INVALID_ARGUMENT)
                return bridge.clipboard(a.session, a.peer, rev, a.frames, text)
            }
            else -> return failure(ProtocolError.UNSUPPORTED)
        }
    }

    fun sync(params: JsonObject): OperationResult<JsonObject> {
        if (params.fields.size != 1) return failure(ProtocolError.INVALID_ARGUMENT)
        val id = SrapCodec.requiredLong(params, "streamId")
        val a = synchronized(lock) { active?.takeIf { it.id == id } } ?: return failure(ProtocolError.STALE_SESSION)
        if (!live(a)) {
            stop(a.id, notifyClient = true)
            return failure(ProtocolError.PERMISSION_LOST)
        }
        a.frames.requestSyncFrame()
        return OperationResult.Done(StrictJson.obj("streamId" to StrictJson.num(id), "requested" to StrictJson.bool(true)))
    }

    fun credit(params: JsonObject): OperationResult<JsonObject> {
        if (params.fields.size != 2) return failure(ProtocolError.INVALID_ARGUMENT)
        val id = SrapCodec.requiredLong(params, "streamId")
        val consumed = SrapCodec.requiredLong(params, "consumedFrames")
        val a = synchronized(lock) { active?.takeIf { it.id == id } } ?: return failure(ProtocolError.STALE_SESSION)
        if (!a.creditFlow) return failure(ProtocolError.INVALID_ARGUMENT)
        if (!live(a)) {
            stop(a.id, notifyClient = true)
            return failure(ProtocolError.PERMISSION_LOST)
        }
        val shouldStartLoop: Boolean
        val effectiveConsumed: Long
        synchronized(a.creditLock) {
            if (consumed < 0L || consumed > a.sentFrames) return failure(ProtocolError.INVALID_ARGUMENT)
            if (consumed > a.consumedFrames) {
                a.consumedFrames = consumed
            }
            effectiveConsumed = a.consumedFrames
            a.lastResponse = System.nanoTime()
            shouldStartLoop = !a.creditArmed
            a.creditArmed = true
            a.creditLock.notifyAll()
        }
        if (shouldStartLoop) {
            synchronized(lock) { a.deadline?.cancel(false); a.deadline = null }
            startCreditPushLoop(a)
        }
        return OperationResult.Done(
            StrictJson.obj("streamId" to StrictJson.num(id), "consumedFrames" to StrictJson.num(effectiveConsumed))
        )
    }

    fun next(request: String, params: JsonObject, result: (OperationResult<JsonObject>) -> Unit) {
        val id = SrapCodec.requiredLong(params, "streamId")
        val seq = SrapCodec.requiredLong(params, "seq")
        val a = synchronized(lock) {
            val candidate = active?.takeIf { it.id == id } ?: return result(failure(ProtocolError.STALE_SESSION))
            if (candidate.creditFlow || candidate.mediaChannelFlow || params.fields.size != 2 || seq != candidate.seq) {
                return result(failure(ProtocolError.INVALID_ARGUMENT))
            }
            if (candidate.request != null) return result(failure(ProtocolError.BUSY))
            candidate.opening = null
            candidate.request = request
            candidate
        }
        val worker = a.worker
        try {
            worker.execute {
                val frame = runCatching { a.frames.read() }.getOrNull()
                var offset = 0
                while (frame != null && offset < frame.bytes.size && live(a)) {
                    val end = minOf(offset + ScreenFrames.CHUNK, frame.bytes.size)
                    val bytes = if (offset == 0 && end == frame.bytes.size) frame.bytes else frame.bytes.copyOfRange(offset, end)
                    if (!synchronized(a) { live(a) && send(id, bytes) }) break
                    offset = end
                }
                if (frame == null || offset != frame.bytes.size || !live(a)) {
                    stop(id)
                    result(failure(ProtocolError.PERMISSION_LOST))
                } else {
                    synchronized(lock) {
                        a.request = null
                        a.seq++
                        a.lastResponse = System.nanoTime()
                        if (active === a && a.deadline == null) arm(a)
                    }
                    result(OperationResult.Done(StrictJson.obj("streamId" to StrictJson.num(id), "seq" to StrictJson.num(seq),
                        "size" to StrictJson.num(offset), "ptsUs" to StrictJson.num(frame.ptsUs),
                        "config" to StrictJson.bool(frame.config), "key" to StrictJson.bool(frame.key))))
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) { result(failure(ProtocolError.STALE_SESSION)) }
    }

    private fun authorized(a: Active) = current() && bridge.grantsDisplay(a.session, a.peer) &&
        a.lease.isValidFor(bridge.currentPermissionSnapshot(), requireExactCapabilityRevision = false)
    private fun live(a: Active) = synchronized(lock) { active === a } && authorized(a)

    private fun armMediaAttachDeadline(a: Active) {
        a.deadline = deadlines.schedule({
            stop(a.id, notifyClient = true, mediaOnly = true, unattachedOnly = true)
        }, 10, TimeUnit.SECONDS)
    }

    private fun arm(a: Active) {
        a.deadline = deadlines.schedule({
            val abandoned = synchronized(lock) {
                if (a !== active) return@schedule
                val abandoned = a.request == null && System.nanoTime() - a.lastResponse >= TimeUnit.SECONDS.toNanos(30)
                if (!abandoned && a.request == null) arm(a)
                else if (!abandoned) a.deadline = null
                abandoned
            }
            if (abandoned) stop(a.id)
        }, 30, TimeUnit.SECONDS)
    }
    fun revalidate() { val a = synchronized(lock) { active } ?: return; if (!authorized(a)) stop(a.id, notifyClient = true) }
    fun cancelRequest(id: String) { synchronized(lock) { active?.takeIf { it.request == id || it.opening == id }?.id }?.let { stop(it, notifyClient = false) } }
    fun stop(id: Long, notifyClient: Boolean = false, mediaOnly: Boolean = false, unattachedOnly: Boolean = false): Boolean {
        val a = synchronized(lock) {
            val a = active?.takeIf { it.id == id } ?: return false
            if ((mediaOnly && a.creditFlow) || (unattachedOnly && a.mediaAttached)) return false
            active = null
            a.stopped = true
            a.deadline?.cancel(false)
            a
        }
        revokeMediaTickets?.invoke(a.session, a.id)
        synchronized(a.creditLock) { a.creditLock.notifyAll() }
        runCatching { a.closeMediaSocket?.invoke() }
        synchronized(a) { a.frames.close() }
        a.worker.shutdown()
        onStopped(id, notifyClient && (a.creditFlow || a.mediaChannelFlow))
        return true
    }
    override fun close() {
        synchronized(lock) { closed = true; active?.id }?.let { stop(it, notifyClient = false) }
    }
    private fun failure(error: ProtocolError) = OperationResult.Failure(error)
    private companion object {
        val deadlines = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "SRAP screen deadline").apply { isDaemon = true } }
            .apply { removeOnCancelPolicy = true; setKeepAliveTime(5, TimeUnit.SECONDS); allowCoreThreadTimeOut(true) }
    }
}

/**
 * Manages the active remote input binary DATA stream bound to a single authenticated session's
 * active mirror display stream. Supports both input_v1 and input_v2 (batched + mouse hover/buttons).
 */
internal class SrapRemoteInput(
    private val bridge: SrapOperationBridge,
    private val current: () -> Boolean,
    private val activeDisplayStreamId: () -> Long?,
    private val isStreamIdReserved: (Long) -> Boolean,
    private val onRevoked: (Long, String) -> Unit
) : Closeable {
    private class Active(
        val inputStreamId: Long,
        val displayStreamId: Long,
        val lease: OperationLease,
        val sink: RemoteInputSink,
        val protocol: String
    )

    private val lock = Any()
    private var active: Active? = null
    private val retiredInputIds = LinkedHashSet<Long>()
    private var closed = false

    fun activeInputStreamId(): Long? = synchronized(lock) { active?.inputStreamId }

    fun open(session: String, peer: String, rev: Long, params: JsonObject): OperationResult<JsonObject> {
        if (params.fields.size != 3) return OperationResult.Failure(ProtocolError.INVALID_ARGUMENT)
        val displayStreamId = SrapCodec.requiredLong(params, "displayStreamId")
        val inputStreamId = SrapCodec.requiredLong(params, "inputStreamId")
        val protocol = SrapCodec.requiredText(params, "protocol")
        if (protocol != RemoteInputProtocol.PROTOCOL_ID && protocol != RemoteInputProtocol.PROTOCOL_ID_V2) {
            return OperationResult.Failure(ProtocolError.INVALID_ARGUMENT)
        }
        if (inputStreamId <= 0L || inputStreamId > 0xffffffffL || (inputStreamId and 1L) != 1L) {
            return OperationResult.Failure(ProtocolError.INVALID_ARGUMENT, "invalid_input_stream_id")
        }
        if (!current()) return OperationResult.Failure(ProtocolError.PERMISSION_REQUIRED)
        val liveDisplay = activeDisplayStreamId()
        if (liveDisplay == null || liveDisplay != displayStreamId) {
            return OperationResult.Failure(ProtocolError.STALE_SESSION, "mirror_stream_not_active")
        }
        val lease = bridge.currentPermissionSnapshot().acquireLease(Capability.REMOTE_INPUT, "mirror_display", rev)
        if (lease !is OperationResult.Done) return lease as OperationResult.Failure
        if (protocol == RemoteInputProtocol.PROTOCOL_ID_V2 &&
            lease.value.authorizedLimits["protos"]?.split(',')?.contains(RemoteInputProtocol.PROTOCOL_ID_V2) != true
        ) {
            return OperationResult.Failure(ProtocolError.INVALID_ARGUMENT)
        }
        synchronized(lock) {
            if (closed) return OperationResult.Failure(ProtocolError.STALE_SESSION)
            if (active != null || isStreamIdReserved(inputStreamId)) return OperationResult.Failure(ProtocolError.BUSY)
        }
        val opened = bridge.openRemoteInput(session, peer, rev, displayStreamId, inputStreamId)
        if (opened !is OperationResult.Done) return opened as? OperationResult.Failure ?: OperationResult.Failure(ProtocolError.IO_FAILURE)
        val (info, sink) = opened.value
        synchronized(lock) {
            if (closed || active != null || !current() || activeDisplayStreamId() != displayStreamId) {
                runCatching { sink.close() }
                return OperationResult.Failure(ProtocolError.STALE_SESSION)
            }
            active = Active(inputStreamId, displayStreamId, lease.value, sink, protocol)
        }
        return OperationResult.Done(
            StrictJson.obj(
                "inputStreamId" to StrictJson.num(inputStreamId),
                "engine" to StrictJson.str(info.engine),
                "displayWidth" to StrictJson.num(info.displayWidth),
                "displayHeight" to StrictJson.num(info.displayHeight),
                "rotation" to StrictJson.num(info.rotation),
                "maxPointers" to StrictJson.num(info.maxPointers),
                "keys" to StrictJson.str(info.keysMode),
                "protocol" to StrictJson.str(protocol)
            )
        )
    }

    fun handleData(streamId: Long, payload: ByteArray, snapshot: PermissionSnapshot): Boolean? {
        val currentActive = synchronized(lock) {
            val cur = active?.takeIf { it.inputStreamId == streamId }
            if (cur == null) {
                return if (streamId in retiredInputIds) true else null
            }
            cur
        }
        if (!current() || activeDisplayStreamId() != currentActive.displayStreamId ||
            !currentActive.lease.isValidFor(snapshot, requireExactCapabilityRevision = false)
        ) {
            stop(streamId, notify = true, reason = "lease_invalidated")
            return true
        }
        val commands = if (currentActive.protocol == RemoteInputProtocol.PROTOCOL_ID_V2) {
            RemoteInputProtocol.decodeBatch(payload) ?: return false
        } else {
            val single = RemoteInputProtocol.decode(payload) ?: return false
            listOf(single)
        }
        for (command in commands) {
            // Local control can be revoked while a valid batch is already being delivered.
            // Retire only this input stream, keeping the display and audio session alive.
            if (!currentActive.sink.onCommand(command)) {
                stop(streamId, notify = true, reason = "input_unavailable")
                break
            }
        }
        return true
    }

    fun revalidate(snapshot: PermissionSnapshot) {
        val currentActive = synchronized(lock) { active } ?: return
        val stillValid = current() &&
            activeDisplayStreamId() == currentActive.displayStreamId &&
            currentActive.lease.isValidFor(snapshot, requireExactCapabilityRevision = false)
        if (!stillValid) {
            stop(currentActive.inputStreamId, notify = true, reason = snapshot.entry(Capability.REMOTE_INPUT).reason ?: "permission_lost")
        }
    }

    fun onDisplayStopped(displayStreamId: Long) {
        val target = synchronized(lock) { active?.takeIf { it.displayStreamId == displayStreamId }?.inputStreamId } ?: return
        stop(target, notify = true, reason = "mirror_stopped")
    }

    fun stop(inputStreamId: Long, notify: Boolean = false, reason: String = "stopped"): Boolean {
        val prev = synchronized(lock) {
            val a = active?.takeIf { it.inputStreamId == inputStreamId } ?: return false
            active = null
            if (retiredInputIds.size >= 8) retiredInputIds.remove(retiredInputIds.first())
            retiredInputIds.add(inputStreamId)
            a
        }
        runCatching { prev.sink.close() }
        if (notify) onRevoked(prev.inputStreamId, reason)
        return true
    }

    override fun close() {
        val prev = synchronized(lock) {
            closed = true
            active.also { active = null }
        }
        prev?.let { runCatching { it.sink.close() } }
    }
}
