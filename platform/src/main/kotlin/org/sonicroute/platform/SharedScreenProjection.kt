package org.sonicroute.platform

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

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
 * Hardware encoder tuning, capability clamping, low-latency keys, on-demand sync frames, and
 * Wi-Fi ABR mirror the ADB VideoEncoderConfig / VideoEncoderRunner / AdaptiveBitrateController design.
 */
class SharedScreenProjection internal constructor(
    private val context: Context,
    private val projectionSession: SharedProjectionSession,
    private val onGeometryChanged: (session: String, geometry: DisplayGeometry) -> Unit = { _, _ -> },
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
    var clipboardEnabled: Boolean
        get() = activeEncoder?.allowClipboard == true
        set(value) { activeEncoder?.allowClipboard = value }

    fun allowsClipboard(frames: ScreenFrames) = activeEncoder?.let { it.allowClipboard && it.owns(frames) } == true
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
        val codecs = if (hardwareHevcSupported) "h264,h265" else "h264"
        val limits = buildMap {
            put("codec", "h264")
            put("codecs", codecs)
            put("maxUnit", ScreenFrames.MAX_UNIT.toString())
            put("grant", screenGeneration.toString())
            put("reusable", "1")
            put("fpsMax", "120")
            put("maxSide", DEFAULT_HIGH_RES_MAX_SIDE.toString())
            put("flow", ScreenFrames.FLOW_CREDIT)
            put("flows", "${ScreenFrames.FLOW_MEDIA_V2},${ScreenFrames.FLOW_CREDIT},${ScreenFrames.FLOW_PULL}")
            put("sync", "1")
            put("abr", "1")
            put("recover", "1")
            put("timing", "1")
            put("presets", "1")
            put("clipboard", "foreground_text")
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
        geometry = Triple(width, height, dpi)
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

    fun open(session: String, peer: String, options: DisplayOpenOptions = DisplayOpenOptions()): OperationResult<ScreenFrames> {
        val lease = projectionSession.leaseFor(session, peer)
            ?: return OperationResult.Failure(ProtocolError.PERMISSION_REQUIRED)
        if (!projectionSession.canReuseScreen()) {
            return OperationResult.Failure(ProtocolError.PERMISSION_REQUIRED)
        }
        if (activeEncoder != null) return OperationResult.Failure(ProtocolError.BUSY)
        val physGeom = readDefaultDisplayGeometry(context)
        val rawGeom = geometry ?: defaultDisplayGeometry(context)
        val rawW = projectionSession.lastCapturedSize?.first ?: rawGeom.first
        val rawH = projectionSession.lastCapturedSize?.second ?: rawGeom.second
        val dpi = rawGeom.third
        val useLegacyFit = !options.mediaChannelFlow && options.maxSide <= 1280
        val (targetW, targetH) = if (useLegacyFit) {
            ScreenFrames.fitSize(rawW, rawH, options.maxSide)
        } else {
            ScreenFrames.fitSizeForMaxSide(rawW, rawH, options.maxSide)
        }
        val requestedCodec = if (options.codec == "h265" && hardwareHevcSupported) "h265" else "h264"
        var encoderRef: ScreenEncoder? = null
        val encoder = ScreenEncoder(
            context = context,
            projectionSession = projectionSession,
            projectionId = lease.id,
            dpi = dpi,
            requestedCodec = requestedCodec,
            maxFps = options.maxFps.coerceIn(15, 120),
            bitRate = options.bitRate.coerceIn(500_000, 25_000_000),
            maxSide = options.maxSide.coerceIn(480, 2560),
            useLegacyFit = useLegacyFit,
            abrEnabled = options.abrEnabled,
            initialTargetSize = targetW to targetH,
            onGeometryChanged = { geom -> onGeometryChanged(session, geom) }
        )
        encoderRef = encoder
        return try {
            val started = encoder.startAndAwaitInitial(
                displayWidth = physGeom.width,
                displayHeight = physGeom.height,
                rotation = physGeom.rotationDegrees,
                stopCapture = { main.post { encoderRef?.let { onEncoderClosed(lease.id, it) } } }
            ) ?: throw IllegalStateException("screen_encoder_unavailable")
            activeEncoder = encoder
            activeProjectionId = lease.id
            pending = false
            main.removeCallbacks(pendingExpire)
            projectionSession.updateScreenUsage(lease.id, streaming = true, pending = false)
            changed()
            OperationResult.Done(started)
        } catch (_: RuntimeException) {
            activeEncoder = null
            activeProjectionId = 0L
            runCatching { encoder.close(forceReleaseDisplay = false) }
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
        const val DEFAULT_HIGH_RES_MAX_SIDE = 1920

        val hardwareHevcSupported: Boolean by lazy {
            runCatching {
                val list = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                list.any { info ->
                    if (!info.isEncoder) return@any false
                    if (!info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) }) {
                        return@any false
                    }
                    if (Build.VERSION.SDK_INT >= 29) {
                        info.isHardwareAccelerated
                    } else {
                        val name = info.name.lowercase()
                        !name.startsWith("omx.google.") && !name.startsWith("c2.android.") && !name.contains(".sw.")
                    }
                }
            }.getOrDefault(false)
        }
    }
}

private class ScreenEncoder(
    private val context: Context,
    private val projectionSession: SharedProjectionSession,
    private val projectionId: Long,
    private val dpi: Int,
    private val requestedCodec: String,
    private var maxFps: Int,
    private var bitRate: Int,
    private var maxSide: Int,
    private var useLegacyFit: Boolean,
    private val abrEnabled: Boolean,
    private val initialTargetSize: Pair<Int, Int>,
    private val onGeometryChanged: (DisplayGeometry) -> Unit
) {
    private val thread = HandlerThread("SonicRoute screen encoder")
    private val displayManager = context.getSystemService(DisplayManager::class.java)
    private val displayHoldLock = Any()
    private val codecLock = Any()
    private val syncRequestGate = SyncRequestGate()
    private val clockTracker = StreamClockTracker()
    private val abr = AdaptiveBitrateController(enabled = abrEnabled)

    private lateinit var handler: Handler
    @Volatile private var frames: ScreenFrames? = null
    var allowClipboard = false
    fun owns(candidate: ScreenFrames) = !closed && frames === candidate
    @Volatile private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private var display: VirtualDisplay? = null
    private var size: Pair<Int, Int>? = null
    @Volatile private var activeCodecName: String = requestedCodec
    private var watchingDefaultDisplay = false
    @Volatile private var closed = false
    private var formatConfig: ByteArray? = null

    private data class ResolvedEncoderParams(
        val effectiveFps: Float,
        val frameRateInt: Int,
        val clampedBitRate: Int,
        val minSupportedBitRate: Int,
        val maxSupportedBitRate: Int,
        val iFrameIntervalSec: Int,
        val repeatAfterUs: Long,
        val useLowLatency: Boolean,
        val useRealtimePriority: Boolean,
        val useZeroBFrames: Boolean,
        val operatingRateFps: Int
    ) {
        val hasEnhancements: Boolean
            get() = useLowLatency || useRealtimePriority || useZeroBFrames || operatingRateFps > 0

        fun withoutEnhancements() = copy(
            useLowLatency = false,
            useRealtimePriority = false,
            useZeroBFrames = false,
            operatingRateFps = 0
        )
    }

    private data class ConfiguredCodec(
        val encoder: MediaCodec,
        val inputSurface: Surface,
        val width: Int,
        val height: Int,
        val codecName: String,
        val params: ResolvedEncoderParams
    )

    fun startAndAwaitInitial(
        displayWidth: Int,
        displayHeight: Int,
        rotation: Int,
        stopCapture: () -> Unit
    ): ScreenFrames? {
        thread.start()
        handler = Handler(thread.looper)
        val latch = CountDownLatch(1)
        var createdFrames: ScreenFrames? = null
        handler.post {
            try {
                if (closed) return@post
                lastGeometry = DisplayGeometry(displayWidth, displayHeight, rotation)
                watchingDefaultDisplay = runCatching {
                    displayManager.registerDisplayListener(displayListener, handler)
                }.isSuccess
                val initialRaw = defaultDisplayRawSize() ?: initialTargetSize
                val initial = fitDisplaySize(initialRaw.first, initialRaw.second)
                val configured = configureInitial(initial, displayWidth, displayHeight, rotation, stopCapture)
                createdFrames = configured
            } finally {
                latch.countDown()
            }
        }
        val completed = runCatching { latch.await(3500L, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (!completed || createdFrames == null) {
            close(forceReleaseDisplay = false)
            return null
        }
        return createdFrames
    }

    private var pendingSize: Pair<Int, Int>? = null
    private var lastGeometry: DisplayGeometry? = null
    private val applyResize = Runnable {
        pendingSize?.let { configure(it) }
        pendingSize = null
    }

    fun resize(width: Int, height: Int) {
        if (!closed && width > 0 && height > 0 && ::handler.isInitialized) {
            handler.post {
                if (closed) return@post
                val next = fitDisplaySize(width, height)
                if (pendingSize == next) return@post
                // DisplayListener and MediaProjection can both report intermediate sizes.
                handler.removeCallbacks(applyResize)
                pendingSize = next.takeUnless { it == size }
                if (pendingSize != null) handler.postDelayed(applyResize, 45L)
            }
        }
    }

    private var lastPresetMs = -1000L
    @Synchronized private fun choosePreset(preset: String): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        if (closed || now - lastPresetMs < 1000L) return false
        lastPresetMs = now
        return handler.post {
            if (closed) return@post
            val raw = defaultDisplayRawSize() ?: initialTargetSize
            val side = when (preset) { "fast" -> 1280; "hd" -> 1920; else -> 1600 }
            val rate = when (preset) { "fast" -> 4_000_000; "hd" -> 12_000_000; else -> 6_000_000 }
            if (!useLegacyFit && maxSide == side && bitRate == rate && maxFps == 60) return@post
            handler.removeCallbacks(applyResize)
            pendingSize = null
            maxFps = 60
            maxSide = side
            bitRate = rate
            useLegacyFit = false
            configure(fitDisplaySize(raw.first, raw.second), force = true)
        }
    }

    fun requestSyncFrame(bypassGate: Boolean = false) {
        val target = synchronized(codecLock) {
            if (closed) return
            val c = codec ?: return
            if (!bypassGate && !syncRequestGate.tryAcquire(System.nanoTime())) return
            c
        }
        runCatching {
            target.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        }
    }

    fun onPacketWritten(
        packetBytes: Int,
        writeDurationNs: Long,
        ptsUs: Long,
        isKeyFrame: Boolean,
        isConfig: Boolean,
        nowNs: Long
    ) {
        if (!abrEnabled || closed) return
        val writeStartNs = (nowNs - writeDurationNs).coerceAtLeast(0L)
        val frameAgeUs = clockTracker.updateAndComputeFrameAgeUs(ptsUs, writeStartNs, nowNs, isConfig)
        val lag = if (isConfig) 0L else frames?.takeReceiverLagUs() ?: 0L
        abr.onPacketSent(packetBytes, writeDurationNs, max(frameAgeUs, lag), isKeyFrame, isConfig, nowNs)
    }

    private fun fitDisplaySize(width: Int, height: Int): Pair<Int, Int> =
        if (useLegacyFit) ScreenFrames.fitSize(width, height, maxSide)
        else ScreenFrames.fitSizeForMaxSide(width, height, maxSide)

    @Suppress("DEPRECATION")
    private fun defaultDisplayRawSize(): Pair<Int, Int>? {
        val disp = displayManager.getDisplay(Display.DEFAULT_DISPLAY) ?: return null
        val measured = Point().also(disp::getRealSize)
        return if (measured.x > 0 && measured.y > 0) measured.x to measured.y else null
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) frames?.close()
        }
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) {
                val geom = readDefaultDisplayGeometry(context)
                if (lastGeometry == geom) return
                lastGeometry = geom
                onGeometryChanged(geom)
                resize(geom.width, geom.height)
            }
        }
    }

    private fun configureInitial(
        target: Pair<Int, Int>,
        displayWidth: Int,
        displayHeight: Int,
        rotation: Int,
        stopCapture: () -> Unit
    ): ScreenFrames? {
        return try {
            val configured = openBestEncoder(target.first, target.second, allowCodecFallback = true)
            val created = ScreenFrames(
                width = configured.width,
                height = configured.height,
                displayWidth = displayWidth,
                displayHeight = displayHeight,
                rotation = rotation,
                stopCapture = stopCapture,
                codec = configured.codecName,
                maxQueue = 3,
                choosePreset = ::choosePreset,
                onCreditTakeover = {
                    handler.post {
                        if (closed || bitRate <= ScreenFrames.CREDIT_MAX_BIT_RATE) return@post
                        bitRate = ScreenFrames.CREDIT_MAX_BIT_RATE
                        if (!abr.limitBitRate(bitRate)) size?.let { configure(it, force = true) }
                    }
                },
                onSyncRequest = { requestSyncFrame(bypassGate = false) },
                onPacketFeedback = ::onPacketWritten
            )
            frames = created
            activateConfiguredEncoder(configured, hadDisplay = false)
            created
        } catch (error: Exception) {
            compatibilityEvents.record(
                CompatibilityEventLog.Feature.SCREEN,
                if (error is SecurityException) CompatibilityEventLog.Result.DENIED
                else CompatibilityEventLog.Result.UNAVAILABLE
            )
            null
        }
    }

    private fun configure(next: Pair<Int, Int>, force: Boolean = false) {
        if (closed || !force && size == next) return
        try {
            val (width, height) = next
            val hadDisplay = synchronized(displayHoldLock) {
                display?.let { runCatching { it.surface = null } }
                display != null
            }
            releaseCodec()
            val configured = openBestEncoder(width, height, allowCodecFallback = false)
            activateConfiguredEncoder(configured, hadDisplay = hadDisplay)
        } catch (error: Exception) {
            compatibilityEvents.record(
                CompatibilityEventLog.Feature.SCREEN,
                if (error is SecurityException) CompatibilityEventLog.Result.DENIED
                else CompatibilityEventLog.Result.UNAVAILABLE
            )
            frames?.close()
        }
    }

    private fun activateConfiguredEncoder(configured: ConfiguredCodec, hadDisplay: Boolean) {
        synchronized(displayHoldLock) {
            if (closed) {
                runCatching { configured.encoder.stop() }
                runCatching { configured.encoder.release() }
                runCatching { configured.inputSurface.release() }
                return
            }
            // Own both resources before binding. A revoked projection or a failed resize
            // can throw before the display gets a chance to adopt the new Surface.
            synchronized(codecLock) {
                codec = configured.encoder
                surface = configured.inputSurface
                activeCodecName = configured.codecName
                syncRequestGate.reset()
            }
            try {
                display = projectionSession.acquireVirtualDisplay(
                    projectionId, configured.width, configured.height, dpi, configured.inputSurface
                ).display
            } catch (error: Exception) {
                releaseCodec()
                throw error
            }
        }
        size = configured.width to configured.height
        clockTracker.reset()
        val sessionCodec = configured.encoder
        abr.resetSession(
            initialBitRateBps = configured.params.clampedBitRate,
            minSupportedBps = configured.params.minSupportedBitRate,
            maxSupportedBps = configured.params.maxSupportedBitRate,
            effectiveFps = configured.params.effectiveFps,
            applier = { bps -> applyRuntimeBitrate(sessionCodec, bps) }
        )
        configured.encoder.start()
        // Kick the initial IDR without consuming SyncRequestGate's 250ms cooldown so immediate
        // recovery requests after consumer attach are never throttled.
        requestSyncFrame(bypassGate = true)
        compatibilityEvents.record(
            CompatibilityEventLog.Feature.SCREEN,
            if (hadDisplay) CompatibilityEventLog.Result.RESIZED else CompatibilityEventLog.Result.STARTED
        )
    }

    private fun openBestEncoder(width: Int, height: Int, allowCodecFallback: Boolean): ConfiguredCodec {
        val codecOrder = buildList {
            add(activeCodecName)
            if (allowCodecFallback && activeCodecName == "h265") add("h264")
        }
        val downsizeTargets = buildList {
            add(width to height)
            val currentMajor = maxOf(width, height)
            for (limit in DOWNSIZE_FALLBACKS) {
                if (limit < currentMajor) {
                    val candidate = if (useLegacyFit) ScreenFrames.fitSize(width, height, limit)
                    else ScreenFrames.fitSizeForMaxSide(width, height, limit)
                    if (candidate !in this) add(candidate)
                }
            }
        }
        val rates = ScreenFrames.encoderRates(maxFps, bitRate)
        var lastError: Exception? = null
        for (codecName in codecOrder) {
            val mime = if (codecName == "h265") MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
            for ((candW, candH) in downsizeTargets) {
                for ((targetFps, targetBitRate) in rates) {
                    val attempt = tryConfigureSingle(mime, codecName, candW, candH, targetFps.toFloat(), targetBitRate)
                    if (attempt.isSuccess) return attempt.getOrThrow()
                    lastError = attempt.exceptionOrNull() as? Exception
                }
            }
        }
        throw lastError ?: IllegalStateException("screen_encoder_unavailable")
    }

    private fun tryConfigureSingle(
        mime: String,
        codecName: String,
        width: Int,
        height: Int,
        targetFps: Float,
        targetBitRate: Int
    ): Result<ConfiguredCodec> {
        var candidate: MediaCodec? = null
        var candidateSurface: Surface? = null
        try {
            candidate = MediaCodec.createEncoderByType(mime)
            val caps = runCatching { candidate.codecInfo.getCapabilitiesForType(mime) }.getOrNull()
            val videoCaps = caps?.videoCapabilities
            if (videoCaps != null && !runCatching { videoCaps.isSizeSupported(width, height) }.getOrDefault(true)) {
                runCatching { candidate.release() }
                return Result.failure(IllegalArgumentException("Unsupported size ${width}x${height} for $mime"))
            }
            val resolved = resolveParams(caps, width, height, targetFps, targetBitRate)
            candidate.setCallback(callback, handler)
            val configuredParams = try {
                val fmt = buildMediaFormat(mime, width, height, resolved)
                candidate.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                candidateSurface = candidate.createInputSurface()
                resolved
            } catch (enhancedErr: Exception) {
                if (!resolved.hasEnhancements) throw enhancedErr
                runCatching { candidateSurface?.release() }
                candidateSurface = null
                val resetOk = runCatching { candidate!!.reset(); true }.getOrDefault(false)
                if (!resetOk) {
                    runCatching { candidate?.release() }
                    candidate = MediaCodec.createEncoderByType(mime)
                }
                val retryCodec = candidate!!
                retryCodec.setCallback(callback, handler)
                val baseParams = resolved.withoutEnhancements()
                val baseFmt = buildMediaFormat(mime, width, height, baseParams)
                retryCodec.configure(baseFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                candidateSurface = retryCodec.createInputSurface()
                baseParams
            }
            return Result.success(
                ConfiguredCodec(
                    encoder = candidate!!,
                    inputSurface = candidateSurface!!,
                    width = width,
                    height = height,
                    codecName = codecName,
                    params = configuredParams
                )
            )
        } catch (err: Exception) {
            runCatching { candidate?.stop() }
            runCatching { candidate?.release() }
            runCatching { candidateSurface?.release() }
            return Result.failure(err)
        }
    }

    private fun resolveParams(
        caps: MediaCodecInfo.CodecCapabilities?,
        width: Int,
        height: Int,
        requestedFps: Float,
        requestedBitRate: Int
    ): ResolvedEncoderParams {
        val videoCaps = caps?.videoCapabilities
        var effectiveFps = requestedFps.coerceIn(15f, 120f)
        var supportedMaxFps = 0.0
        var minBitRate = 100_000
        var maxBitRate = max(requestedBitRate, 25_000_000)
        if (videoCaps != null) {
            val rateRange = runCatching { videoCaps.getSupportedFrameRatesFor(width, height) }.getOrNull()
            if (rateRange != null) {
                supportedMaxFps = rateRange.upper
                if (effectiveFps > rateRange.upper) effectiveFps = rateRange.upper.toFloat()
                if (effectiveFps < rateRange.lower && rateRange.lower <= rateRange.upper) {
                    effectiveFps = rateRange.lower.toFloat()
                }
            } else {
                val globalRates = videoCaps.supportedFrameRates
                if (globalRates != null) {
                    supportedMaxFps = globalRates.upper.toDouble()
                    if (effectiveFps > globalRates.upper) effectiveFps = globalRates.upper.toFloat()
                }
            }
            videoCaps.bitrateRange?.let { br ->
                minBitRate = max(1, br.lower)
                maxBitRate = max(minBitRate, br.upper)
            }
        }
        val frameRateInt = effectiveFps.roundToInt().coerceAtLeast(1).let { rounded ->
            if (supportedMaxFps >= 1.0 && rounded > supportedMaxFps) floor(supportedMaxFps).toInt().coerceAtLeast(1)
            else rounded
        }
        val clampedBitRate = requestedBitRate.coerceIn(minBitRate, maxBitRate)
        val iFrameIntervalSec = if (effectiveFps < 24f) 3 else 2
        val repeatAfterUs = max(100_000L, (1_000_000L / effectiveFps).toLong() * 2L)
        val lowLatencySupported = caps != null && Build.VERSION.SDK_INT >= 30 &&
            runCatching { caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency) }.getOrDefault(false)
        val operatingRate = if (Build.VERSION.SDK_INT >= 23 && effectiveFps > 60f) effectiveFps.roundToInt().coerceAtLeast(1) else 0
        return ResolvedEncoderParams(
            effectiveFps = effectiveFps,
            frameRateInt = frameRateInt,
            clampedBitRate = clampedBitRate,
            minSupportedBitRate = minBitRate,
            maxSupportedBitRate = maxBitRate,
            iFrameIntervalSec = iFrameIntervalSec,
            repeatAfterUs = repeatAfterUs,
            useLowLatency = lowLatencySupported,
            useRealtimePriority = Build.VERSION.SDK_INT >= 23,
            useZeroBFrames = Build.VERSION.SDK_INT >= 29,
            operatingRateFps = operatingRate
        )
    }

    private fun buildMediaFormat(mime: String, width: Int, height: Int, p: ResolvedEncoderParams): MediaFormat {
        return MediaFormat.createVideoFormat(mime, width, height).apply {
            if (mime == MediaFormat.MIMETYPE_VIDEO_HEVC) {
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain)
            }
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            if (Build.VERSION.SDK_INT >= 24) {
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            }
            setInteger(MediaFormat.KEY_BIT_RATE, p.clampedBitRate)
            setInteger(MediaFormat.KEY_FRAME_RATE, p.frameRateInt)
            setFloat(KEY_MAX_FPS_TO_ENCODER, p.effectiveFps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, p.iFrameIntervalSec)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, p.repeatAfterUs)
            if (p.useLowLatency) setInteger(KEY_LOW_LATENCY, 1)
            if (p.useRealtimePriority) setInteger(KEY_PRIORITY, 0)
            if (p.useZeroBFrames) setInteger(KEY_MAX_B_FRAMES, 0)
            if (p.operatingRateFps > 0) setInteger(KEY_OPERATING_RATE, p.operatingRateFps)
        }
    }

    private fun applyRuntimeBitrate(targetCodec: MediaCodec, bps: Int): Boolean {
        if (bps <= 0) return false
        synchronized(codecLock) {
            if (closed || codec !== targetCodec) return false
            return runCatching {
                targetCodec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bps) })
                true
            }.getOrDefault(false)
        }
    }

    private val callback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit
        override fun onError(codec: MediaCodec, error: MediaCodec.CodecException) {
            if (codec === this@ScreenEncoder.codec) frames?.close()
        }
        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            if (closed || codec !== this@ScreenEncoder.codec) return
            val sink = frames ?: return
            val isHevc = activeCodecName == "h265"
            try {
                val items = listOfNotNull(format.getByteBuffer("csd-0"), format.getByteBuffer("csd-1"), format.getByteBuffer("csd-2"))
                    .map { AnnexB.from(it.duplicate(), config = true, isHevc = isHevc) }
                if (items.isNotEmpty()) {
                    val bytes = items.reduce(ByteArray::plus)
                    require(bytes.size <= 65536)
                    formatConfig = bytes
                    sink.offer(ScreenUnit(bytes, 0, config = true, key = false))
                }
            } catch (_: RuntimeException) { sink.close() }
        }
        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            if (closed || codec !== this@ScreenEncoder.codec) {
                runCatching { codec.releaseOutputBuffer(index, false) }
                return
            }
            val sink = frames ?: run {
                runCatching { codec.releaseOutputBuffer(index, false) }
                return
            }
            try {
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) { sink.close(); return }
                if (info.size == 0) return
                require(info.size in 1..ScreenFrames.MAX_UNIT && info.flags and MediaCodec.BUFFER_FLAG_PARTIAL_FRAME == 0)
                val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                if (config && formatConfig != null) return
                val buf = requireNotNull(codec.getOutputBuffer(index)).duplicate()
                buf.position(info.offset)
                buf.limit(info.offset + info.size)
                val bytes = AnnexB.from(buf, config = config, isHevc = activeCodecName == "h265")
                val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                if (sink.offer(ScreenUnit(bytes, info.presentationTimeUs.coerceAtLeast(0L), config, key))) {
                    requestSyncFrame()
                }
            } catch (_: RuntimeException) { sink.close() }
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
        frames?.close()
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
        val c: MediaCodec?
        val s: Surface?
        synchronized(codecLock) {
            c = codec
            s = surface
            codec = null
            surface = null
            formatConfig = null
        }
        runCatching { c?.stop() }
        runCatching { c?.release() }
        runCatching { s?.release() }
    }

    private companion object {
        const val KEY_MAX_FPS_TO_ENCODER = "max-fps-to-encoder"
        const val KEY_LOW_LATENCY = "low-latency"
        const val KEY_PRIORITY = "priority"
        const val KEY_MAX_B_FRAMES = "max-bframes"
        const val KEY_OPERATING_RATE = "operating-rate"
        val DOWNSIZE_FALLBACKS = intArrayOf(1920, 1600, 1280, 1024, 800)
    }
}

private object AnnexB {
    fun from(buffer: ByteBuffer, config: Boolean, isHevc: Boolean = false): ByteArray {
        require(buffer.remaining() in 1..if (config) 65536 else ScreenFrames.MAX_UNIT)
        val bytes = ByteArray(buffer.remaining()).also { buffer.get(it) }
        if (bytes.size >= 4 && bytes[0] == 0.toByte() && bytes[1] == 0.toByte() &&
            (bytes[2] == 1.toByte() || bytes[2] == 0.toByte() && bytes[3] == 1.toByte())) return bytes
        if (config) {
            if (isHevc) {
                val nalType = (bytes[0].toInt() shr 1) and 0x3F
                if (nalType in 32..34) return byteArrayOf(0, 0, 0, 1) + bytes
            } else if (bytes[0].toInt() and 31 in 7..8) {
                return byteArrayOf(0, 0, 0, 1) + bytes
            }
        }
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
