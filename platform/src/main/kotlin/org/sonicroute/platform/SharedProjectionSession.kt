package org.sonicroute.platform

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Surface
import org.sonicroute.core.TrustedPeer

enum class ProjectionKeepAliveMode(val prefValue: String, val idleTimeoutMs: Long) {
    ONE_MINUTE("60s", 60_000L),
    FIFTEEN_MINUTES("15m", 15 * 60_000L),
    SESSION("session", -1L);

    companion object {
        fun fromPref(raw: String?): ProjectionKeepAliveMode =
            entries.firstOrNull { it.prefValue == raw } ?: SESSION
    }
}

/**
 * Single process-wide owner of the active Android MediaProjection, its foreground-service
 * mediaProjection promotion, and at most one lazily created VirtualDisplay.
 *
 * Design invariants:
 * - Audio-only capture never creates a VirtualDisplay.
 * - Android 14+ (API 34+) forbids calling MediaProjection.createVirtualDisplay() more than once
 *   per projection instance. Stopping screen mirroring while the projection remains alive (parallel
 *   audio or bounded idle reuse) detaches the Surface and parks the VirtualDisplay for reuse.
 * - Strictly bound to one authenticated (session, peer) pair; session end, peer disconnect/revoke,
 *   LAN stop, explicit user stop, or MediaProjection.Callback.onStop() tears everything down.
 */
internal class SharedProjectionSession(
    private val context: Context,
    private val onStopped: (projectionId: Long) -> Unit,
    private val onContentResized: (projectionId: Long, width: Int, height: Int) -> Unit,
    private val onStateChanged: () -> Unit
) {
    internal data class Lease(val id: Long, val session: String, val peer: String, val token: MediaProjection)
    internal data class AcquiredDisplay(val display: VirtualDisplay, val reused: Boolean)

    private class Active(
        val id: Long,
        val session: String,
        val peer: String,
        val token: MediaProjection
    ) {
        val displayLock = Any()
        lateinit var callback: MediaProjection.Callback
        var virtualDisplayCreated = false
        var activeDisplay: VirtualDisplay? = null
        var parkedDisplay: VirtualDisplay? = null
        @Volatile var screenReuseDegraded = false
        @Volatile var lastCapturedSize: Pair<Int, Int>? = null
        var screenActive = false
        var screenPending = false
        var audioActive = false
        var audioPending = false
        @Volatile var stopped = false

        val inUseOrPending: Boolean get() = screenActive || screenPending || audioActive || audioPending
    }

    private val main = Handler(Looper.getMainLooper())
    private var generation = 0L
    @Volatile private var active: Active? = null
    @Volatile var keepAliveMode: ProjectionKeepAliveMode = ProjectionKeepAliveMode.SESSION
        private set
    private val idleExpire = Runnable {
        val current = active ?: return@Runnable
        if (!current.inUseOrPending) stop()
    }

    fun setKeepAliveMode(mode: ProjectionKeepAliveMode) {
        if (keepAliveMode == mode) return
        keepAliveMode = mode
        active?.let(::scheduleIdleCheck)
    }

    val isActive: Boolean get() = active != null
    val activePeer: String? get() = active?.peer
    val activeSession: String? get() = active?.session
    val activeId: Long? get() = active?.id
    val lastCapturedSize: Pair<Int, Int>? get() = active?.lastCapturedSize

    fun isOwnedBy(session: String, peer: String): Boolean =
        active?.let { !it.stopped && it.session == session && it.peer == peer } == true

    fun leaseFor(session: String, peer: String): Lease? =
        active?.takeIf { !it.stopped && it.session == session && it.peer == peer }
            ?.let { Lease(it.id, it.session, it.peer, it.token) }

    fun currentLease(): Lease? =
        active?.takeIf { !it.stopped }?.let { Lease(it.id, it.session, it.peer, it.token) }

    fun canReuseScreen(): Boolean = active?.let { !it.stopped && !it.screenReuseDegraded } == true

    fun isInUseOrPending(): Boolean = active?.inUseOrPending == true

    /**
     * Acquires a fresh MediaProjection for (session, peer). If an older projection exists for the
     * same (session, peer) (for instance after screen reuse degradation on an OEM ROM), it is
     * cleanly replaced; a projection owned by a different peer/session is never silently stolen.
     */
    fun acquire(session: String, peer: String, resultCode: Int, data: Intent, notify: Boolean = true): Lease? {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (resultCode != Activity.RESULT_OK) return null
        val existing = active
        if (existing != null) {
            if (existing.session == session && existing.peer == peer) stop()
            else return null
        }
        if (!SonicRouteConnectionService.promoteProjection(this)) return null
        var projection: MediaProjection? = null
        return try {
            val token = context.getSystemService(MediaProjectionManager::class.java)
                .getMediaProjection(resultCode, data) ?: throw IllegalStateException("projection_refused")
            projection = token
            val id = ++generation
            val next = Active(id, session, peer, token)
            next.callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    if (active === next) stop()
                }
                override fun onCapturedContentResize(width: Int, height: Int) {
                    if (active === next && width > 0 && height > 0) {
                        next.lastCapturedSize = width to height
                        onContentResized(next.id, width, height)
                    }
                }
            }
            token.registerCallback(next.callback, main)
            active = next
            scheduleIdleCheck(next)
            if (notify) onStateChanged()
            Lease(next.id, next.session, next.peer, next.token)
        } catch (_: RuntimeException) {
            if (active != null) stop() else {
                runCatching { projection?.stop() }
                SonicRouteConnectionService.endProjection(this)
            }
            null
        }
    }

    fun updateScreenUsage(id: Long, streaming: Boolean, pending: Boolean) {
        val current = active?.takeIf { it.id == id && !it.stopped } ?: return
        current.screenActive = streaming
        current.screenPending = pending
        scheduleIdleCheck(current)
    }

    fun updateAudioUsage(id: Long, recording: Boolean, pending: Boolean) {
        val current = active?.takeIf { it.id == id && !it.stopped } ?: return
        current.audioActive = recording
        current.audioPending = pending
        scheduleIdleCheck(current)
    }

    fun stopIfUnused(id: Long) {
        val current = active?.takeIf { it.id == id && !it.stopped } ?: return
        if (!current.inUseOrPending) stop()
    }

    /**
     * Lazily creates the single VirtualDisplay or reuses the parked VirtualDisplay.
     * Safe to call from the ScreenEncoder HandlerThread; serialized against parking/teardown.
     */
    fun acquireVirtualDisplay(
        id: Long,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface
    ): AcquiredDisplay {
        val current = active?.takeIf { it.id == id && !it.stopped }
            ?: throw SecurityException("projection_inactive")
        synchronized(current.displayLock) {
            if (current.stopped || active !== current) throw SecurityException("projection_inactive")
            current.activeDisplay?.let { existing ->
                existing.resize(width, height, dpi)
                existing.surface = surface
                return AcquiredDisplay(existing, reused = true)
            }
            val parked = current.parkedDisplay
            if (parked != null) {
                current.parkedDisplay = null
                try {
                    parked.resize(width, height, dpi)
                    parked.surface = surface
                    current.activeDisplay = parked
                    return AcquiredDisplay(parked, reused = true)
                } catch (error: RuntimeException) {
                    runCatching { parked.release() }
                    if (Build.VERSION.SDK_INT >= 34) {
                        current.screenReuseDegraded = true
                        main.post { if (active === current) onStateChanged() }
                        throw error
                    }
                    current.virtualDisplayCreated = false
                }
            }
            if (current.virtualDisplayCreated && Build.VERSION.SDK_INT >= 34) {
                current.screenReuseDegraded = true
                main.post { if (active === current) onStateChanged() }
                throw SecurityException("virtual_display_already_used")
            }
            val created = current.token.createVirtualDisplay(
                "SonicRoute",
                width,
                height,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                main
            ) ?: throw IllegalStateException("display_unavailable")
            current.virtualDisplayCreated = true
            current.activeDisplay = created
            return AcquiredDisplay(created, reused = false)
        }
    }

    /**
     * Detaches the encoder Surface and either parks the VirtualDisplay for zero-consent reuse
     * or releases it permanently if the projection is shutting down.
     */
    fun releaseOrParkVirtualDisplay(id: Long, display: VirtualDisplay, forceRelease: Boolean) {
        val current = active?.takeIf { it.id == id }
        if (current == null) {
            runCatching { display.surface = null }
            runCatching { display.release() }
            return
        }
        synchronized(current.displayLock) {
            if (current.activeDisplay === display) current.activeDisplay = null
            runCatching { display.surface = null }
            if (forceRelease || current.stopped || active !== current) {
                if (current.parkedDisplay === display) current.parkedDisplay = null
                runCatching { display.release() }
            } else {
                current.parkedDisplay = display
            }
        }
    }

    fun endSession(session: String) {
        if (active?.session == session) stop()
    }

    fun checkSession(isCurrent: (String) -> Boolean) {
        active?.let { if (!isCurrent(it.session)) stop() }
    }

    fun checkPeers(peers: List<TrustedPeer>) {
        if (active?.let { a -> peers.none { it.fingerprintSha256 == a.peer } } == true) stop()
    }

    fun stop() {
        check(Looper.myLooper() == Looper.getMainLooper())
        val current = active ?: return
        active = null
        current.stopped = true
        main.removeCallbacks(idleExpire)
        onStopped(current.id)
        synchronized(current.displayLock) {
            runCatching { current.activeDisplay?.surface = null }
            runCatching { current.activeDisplay?.release() }
            current.activeDisplay = null
            runCatching { current.parkedDisplay?.surface = null }
            runCatching { current.parkedDisplay?.release() }
            current.parkedDisplay = null
        }
        runCatching { current.token.unregisterCallback(current.callback) }
        runCatching { current.token.stop() }
        SonicRouteConnectionService.endProjection(this)
        onStateChanged()
    }

    private fun scheduleIdleCheck(current: Active) {
        main.removeCallbacks(idleExpire)
        if (!current.stopped && active === current && !current.inUseOrPending) {
            val timeoutMs = keepAliveMode.idleTimeoutMs
            if (timeoutMs > 0L) main.postDelayed(idleExpire, timeoutMs)
        }
    }

    companion object {
        const val IDLE_REUSE_MS = 60_000L
    }
}
