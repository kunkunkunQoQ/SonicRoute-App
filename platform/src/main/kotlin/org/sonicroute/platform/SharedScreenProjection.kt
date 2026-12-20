package org.sonicroute.platform

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import org.sonicroute.core.*
import java.nio.ByteBuffer

data class SharedScreenState(
    val peer: String,
    val connected: Boolean,
    val fullDisplayOnly: Boolean = true,
    val reusable: Boolean = true
)

/** Measure the default display size and density without requiring an Activity window. */
@Suppress("DEPRECATION")
internal fun defaultDisplayGeometry(context: Context): Triple<Int, Int, Int> {
    val dpi = context.resources.displayMetrics.densityDpi.coerceAtLeast(160)
    if (Build.VERSION.SDK_INT >= 30) {
        val bounds = runCatching { context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds }.getOrNull()
        if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
            return Triple(bounds.width(), bounds.height(), dpi)
        }
    }
    val dm = context.getSystemService(DisplayManager::class.java)
    val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
    if (display != null) {
        val real = Point()
        runCatching { display.getRealSize(real) }
        if (real.x > 0 && real.y > 0) return Triple(real.x, real.y, dpi)
    }
    val metrics = context.resources.displayMetrics
    return Triple(metrics.widthPixels.coerceAtLeast(720), metrics.heightPixels.coerceAtLeast(1280), dpi)
}

/**
 * Screen mirroring controller backed by SharedProjectionSession.
 *
 * Uses lazy VirtualDisplay creation and surface-detach parking so switching between screen
 * mirroring and audio sharing reuses the active MediaProjection without repeated system consent.
 */
class SharedScreenProjection internal constructor(
    private val context: Context,
    private val projectionSession: SharedProjectionSession,
    private val changed: () -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private var screenGeneration = 0L
    private var grantProjectionId = 0L
    private var geometry: Triple<Int, Int, Int>? = null
    private var autoview = false
    private var pending = false
    @Volatile private var activeEncoder: ScreenEncoder? = null
    private var activeProjectionId = 0L
    private val pendingExpire = Runnable {
        if (!pending || activeEncoder != null) return@Runnable
        val lease = projectionSession.currentLease()
        pending = false
        if (autoview) {
            autoview = false
            screenGeneration++
        }
        if (lease != null) {
            projectionSession.updateScreenUsage(lease.id, streaming = false, pending = false)
            projectionSession.stopIfUnused(lease.id)
        }
        changed()
    }

    val isStreaming: Boolean get() = activeEncoder != null
    val isPending: Boolean get() = pending
    val state: SharedScreenState?
        get() {
            val lease = projectionSession.currentLease() ?: return null
            if (activeEncoder == null && !pending) return null
            return SharedScreenState(
                peer = lease.peer,
                connected = activeEncoder != null,
                fullDisplayOnly = true,
                reusable = projectionSession.canReuseScreen()
            )
        }

    fun granted(session: String, peer: String): Boolean =
        projectionSession.isOwnedBy(session, peer) && projectionSession.canReuseScreen()

    fun capability(): CapabilityEntry {
        val lease = projectionSession.currentLease()
        if (lease == null || !projectionSession.canReuseScreen()) {
            return CapabilityEntry(
                CapabilityStatus.NEEDS_AUTHORIZATION,
                reason = "local_screen_consent",
                scope = "one_projection"
            )
        }
        if (grantProjectionId != lease.id) {
            grantProjectionId = lease.id
            screenGeneration++
        }
        val limits = buildMap {
            put("codec", "h264")
            put("maxUnit", ScreenFrames.MAX_UNIT.toString())
            put("grant", screenGeneration.toString())
            put("reusable", "1")
            if (autoview) put("autoview", "pc_viewer_v1")
        }
        return CapabilityEntry(CapabilityStatus.AVAILABLE, scope = "one_projection", limits = limits)
    }

    fun begin(session: String, peer: String, result: Int, data: Intent, width: Int, height: Int, dpi: Int): Boolean {
        if (result != Activity.RESULT_OK || width <= 0 || height <= 0 || dpi <= 0) return false
        val lease = projectionSession.acquire(session, peer, result, data, notify = false) ?: return false
        return activateScreen(lease, width, height, dpi)
    }

    fun reuseForPeer(session: String, peer: String, width: Int, height: Int, dpi: Int): Boolean {
        if (width <= 0 || height <= 0 || dpi <= 0) return false
        val lease = projectionSession.leaseFor(session, peer) ?: return false
        if (!projectionSession.canReuseScreen() || activeEncoder != null) return false
        return activateScreen(lease, width, height, dpi)
    }

    private fun activateScreen(lease: SharedProjectionSession.Lease, width: Int, height: Int, dpi: Int): Boolean {
        val (fitW, fitH) = ScreenFrames.fitSize(width, height)
        geometry = Triple(fitW, fitH, dpi)
        grantProjectionId = lease.id
        screenGeneration++
        autoview = true
        pending = true
        main.removeCallbacks(pendingExpire)
        main.postDelayed(pendingExpire, PENDING_TIMEOUT_MS)
        projectionSession.updateScreenUsage(lease.id, streaming = false, pending = true)
        changed()
        return true
    }

    fun open(session: String, peer: String): OperationResult<ScreenFrames> {
        val lease = projectionSession.leaseFor(session, peer)
            ?: return OperationResult.Failure(ProtocolError.PERMISSION_REQUIRED)
        if (!projectionSession.canReuseScreen()) {
            return OperationResult.Failure(ProtocolError.PERMISSION_REQUIRED)
        }
        if (activeEncoder != null) return OperationResult.Failure(ProtocolError.BUSY)
        val measured = geometry ?: defaultDisplayGeometry(context).let { (w, h, dpi) ->
            val (fitW, fitH) = ScreenFrames.fitSize(w, h)
            Triple(fitW, fitH, dpi)
        }
        val (width, height) = projectionSession.lastCapturedSize?.let { (w, h) ->
            ScreenFrames.fitSize(w, h)
        } ?: (measured.first to measured.second)
        val dpi = measured.third
        var encoderRef: ScreenEncoder? = null
        val frames = ScreenFrames(width, height) {
            main.post { encoderRef?.let { onEncoderClosed(lease.id, it) } }
        }
        return try {
            val encoder = ScreenEncoder(context, projectionSession, lease.id, dpi, frames)
            encoderRef = encoder
            activeEncoder = encoder
            activeProjectionId = lease.id
            pending = false
            main.removeCallbacks(pendingExpire)
            encoder.start()
            projectionSession.updateScreenUsage(lease.id, streaming = true, pending = false)
            changed()
            OperationResult.Done(frames)
        } catch (_: RuntimeException) {
            activeEncoder = null
            activeProjectionId = 0L
            frames.close()
            projectionSession.updateScreenUsage(lease.id, streaming = false, pending = false)
            changed()
            OperationResult.Failure(ProtocolError.TARGET_UNAVAILABLE, "screen_encoder_unavailable")
        }
    }

    internal fun onContentResized(projectionId: Long, width: Int, height: Int) {
        if (activeProjectionId == projectionId) {
            activeEncoder?.resize(width, height)
        }
    }

    private fun onEncoderClosed(projectionId: Long, encoder: ScreenEncoder) {
        if (activeEncoder !== encoder) return
        activeEncoder = null
        activeProjectionId = 0L
        encoder.close(forceReleaseDisplay = false)
        pending = false
        main.removeCallbacks(pendingExpire)
        if (autoview) {
            autoview = false
            screenGeneration++
        }
        projectionSession.updateScreenUsage(projectionId, streaming = false, pending = false)
        changed()
    }

    /** Explicit phone stop: stops screen mirroring; tears down projection only if audio is also inactive. */
    fun stop() {
        val lease = projectionSession.currentLease()
        val encoder = activeEncoder
        val hadState = encoder != null || pending || autoview
        activeEncoder = null
        activeProjectionId = 0L
        pending = false
        main.removeCallbacks(pendingExpire)
        if (autoview) {
            autoview = false
            screenGeneration++
        }
        if (lease != null) {
            projectionSession.updateScreenUsage(lease.id, streaming = false, pending = false)
            val willTeardown = !projectionSession.isInUseOrPending() &&
                projectionSession.keepAliveMode == ProjectionKeepAliveMode.ONE_MINUTE
            encoder?.close(forceReleaseDisplay = willTeardown)
            if (willTeardown) {
                projectionSession.stop()
                return
            }
        } else {
            encoder?.close(forceReleaseDisplay = true)
        }
        if (hadState) changed()
    }

    internal fun onProjectionStopped(projectionId: Long) {
        val encoder = activeEncoder
        activeEncoder = null
        activeProjectionId = 0L
        pending = false
        autoview = false
        geometry = null
        main.removeCallbacks(pendingExpire)
        if (grantProjectionId == projectionId || encoder != null) {
            screenGeneration++
        }
        encoder?.close(forceReleaseDisplay = true)
    }

    private companion object {
        const val PENDING_TIMEOUT_MS = 90_000L
    }
}

private class ScreenEncoder(
    context: Context,
    private val projectionSession: SharedProjectionSession,
    private val projectionId: Long,
    private val dpi: Int,
    private val frames: ScreenFrames
) {
    private val thread = HandlerThread("SonicRoute screen encoder")
    private val displayManager = context.getSystemService(DisplayManager::class.java)
    private val displayHoldLock = Any()
    private lateinit var handler: Handler
    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private var display: VirtualDisplay? = null
    private var size: Pair<Int, Int>? = null
    private var watchingDefaultDisplay = false
    @Volatile private var closed = false
    private var formatConfig: ByteArray? = null

    fun start() {
        thread.start()
        handler = Handler(thread.looper)
        handler.post {
            if (closed) return@post
            watchingDefaultDisplay = runCatching {
                displayManager.registerDisplayListener(displayListener, handler)
            }.isSuccess
            val initial = defaultDisplaySize()
            configure(initial ?: (frames.width to frames.height))
        }
    }

    fun resize(width: Int, height: Int) {
        if (!closed && width > 0 && height > 0 && ::handler.isInitialized) {
            handler.post { configure(ScreenFrames.fitSize(width, height)) }
        }
    }

    @Suppress("DEPRECATION")
    private fun defaultDisplaySize(): Pair<Int, Int>? {
        val disp = displayManager.getDisplay(Display.DEFAULT_DISPLAY) ?: return null
        val measured = Point().also(disp::getRealSize)
        return if (measured.x > 0 && measured.y > 0) ScreenFrames.fitSize(measured.x, measured.y) else null
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) frames.close()
        }
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) defaultDisplaySize()?.let(::configure)
        }
    }

    private fun configure(next: Pair<Int, Int>) {
        if (closed || size == next) return
        try {
            val (width, height) = next
            val hadDisplay = synchronized(displayHoldLock) {
                display?.let { runCatching { it.surface = null } }
                display != null
            }
            releaseCodec()
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, 2_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 20)
                setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, 20f)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec = encoder
            encoder.setCallback(callback, handler)
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val inputSurface = encoder.createInputSurface()
            surface = inputSurface
            encoder.start()
            synchronized(displayHoldLock) {
                if (closed) {
                    releaseCodec()
                    return
                }
                val acquired = projectionSession.acquireVirtualDisplay(projectionId, width, height, dpi, inputSurface)
                display = acquired.display
            }
            size = next
            compatibilityEvents.record(
                CompatibilityEventLog.Feature.SCREEN,
                if (hadDisplay) CompatibilityEventLog.Result.RESIZED else CompatibilityEventLog.Result.STARTED
            )
        } catch (error: Exception) {
            compatibilityEvents.record(
                CompatibilityEventLog.Feature.SCREEN,
                if (error is SecurityException) CompatibilityEventLog.Result.DENIED
                else CompatibilityEventLog.Result.UNAVAILABLE
            )
            frames.close()
        }
    }

    private val callback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit
        override fun onError(codec: MediaCodec, error: MediaCodec.CodecException) {
            if (codec === this@ScreenEncoder.codec) frames.close()
        }
        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            if (closed || codec !== this@ScreenEncoder.codec) return
            try {
                val items = listOfNotNull(format.getByteBuffer("csd-0"), format.getByteBuffer("csd-1"))
                    .map { AnnexB.from(it.duplicate(), true) }
                if (items.isNotEmpty()) {
                    val bytes = items.reduce(ByteArray::plus)
                    require(bytes.size <= 65536)
                    formatConfig = bytes
                    frames.offer(ScreenUnit(bytes, 0, config = true, key = false))
                }
            } catch (_: RuntimeException) { frames.close() }
        }
        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            if (closed || codec !== this@ScreenEncoder.codec) return
            try {
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) { frames.close(); return }
                if (info.size == 0) return
                require(info.size in 1..ScreenFrames.MAX_UNIT && info.flags and MediaCodec.BUFFER_FLAG_PARTIAL_FRAME == 0)
                val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                if (config && formatConfig != null) return
                val buf = requireNotNull(codec.getOutputBuffer(index)).duplicate()
                buf.position(info.offset)
                buf.limit(info.offset + info.size)
                val bytes = AnnexB.from(buf, config)
                val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                if (frames.offer(ScreenUnit(bytes, info.presentationTimeUs.coerceAtLeast(0L), config, key))) {
                    codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
                }
            } catch (_: RuntimeException) { frames.close() }
            finally { runCatching { codec.releaseOutputBuffer(index, false) } }
        }
    }

    fun close(forceReleaseDisplay: Boolean) {
        val toReturn: VirtualDisplay? = synchronized(displayHoldLock) {
            if (closed && display == null) return
            closed = true
            val current = display
            display = null
            current
        }
        frames.close()
        if (toReturn != null) {
            projectionSession.releaseOrParkVirtualDisplay(projectionId, toReturn, forceReleaseDisplay)
        }
        if (!::handler.isInitialized) return
        handler.post {
            if (watchingDefaultDisplay) {
                watchingDefaultDisplay = false
                runCatching { displayManager.unregisterDisplayListener(displayListener) }
            }
            releaseCodec()
            thread.quitSafely()
        }
    }

    private fun releaseCodec() {
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        runCatching { surface?.release() }
        codec = null
        surface = null
        formatConfig = null
    }
}

private object AnnexB {
    fun from(buffer: ByteBuffer, config: Boolean): ByteArray {
        require(buffer.remaining() in 1..if (config) 65536 else ScreenFrames.MAX_UNIT)
        val bytes = ByteArray(buffer.remaining()).also { buffer.get(it) }
        if (bytes.size >= 4 && bytes[0] == 0.toByte() && bytes[1] == 0.toByte() &&
            (bytes[2] == 1.toByte() || bytes[2] == 0.toByte() && bytes[3] == 1.toByte())) return bytes
        if (config && bytes[0].toInt() and 31 in 7..8) return byteArrayOf(0, 0, 0, 1) + bytes
        val src = ByteBuffer.wrap(bytes)
        while (src.hasRemaining()) {
            require(src.remaining() >= 5)
            val pos = src.position()
            val size = src.int
            require(size in 1..src.remaining())
            src.putInt(pos, 1)
            src.position(src.position() + size)
        }
        return bytes
    }
}
