package org.sonicroute.platform

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.sonicroute.core.RemoteInputProtocol
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.hypot

/**
 * Zero-idle-CPU AccessibilityService engine for remote phone control during active SRAP screen mirroring.
 * Subscribes to no AccessibilityEvents (eventTypes=0); only performs gestures, global actions, and
 * focused-node text insertion when explicitly invoked by an authenticated mirror control session.
 */
class RemoteControlAccessibilityService : AccessibilityService(), RemoteInputEngine {
    private val main = Handler(Looper.getMainLooper())
    private val gestureLock = Any()

    // Single-pointer streaming stroke state (API 26+ continueStroke)
    private var primaryActive = false
    private var primaryPointerId = -1
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var downTimeMs = 0L
    private var streamingStroke: GestureDescription.StrokeDescription? = null
    private var inputEpoch = 0L
    private val pendingTaps = ArrayDeque<GestureDescription.StrokeDescription>()
    private var activeTap: GestureDescription.StrokeDescription? = null
    private val tapDeadline = Runnable { synchronized(gestureLock) { clearTapsLocked() } }
    private data class TimedPoint(val x: Float, val y: Float, val timeMs: Long)
    private var pendingPoints = ArrayList<Pair<Float, Float>>()
    private val recentSamples = ArrayList<TimedPoint>(8)
    private var consecutiveContinueCancels = 0
    private var fallbackFullPathMode = false
    private var lastGeometry = DisplayGeometry(1080, 2400, 0)

    // Scroll coalescing (zero-delay first tick, burst coalesce for rapid follow-ups)
    private var scrollAccumH = 0f
    private var scrollAccumV = 0f
    private var scrollAnchorX = 540f
    private var scrollAnchorY = 1200f
    private var scrollFlushScheduled = false
    private var lastScrollDispatchMs = 0L

    private val promoteHoldRunnable = Runnable {
        synchronized(gestureLock) {
            if (primaryActive && streamingStroke == null && !fallbackFullPathMode) {
                startStreamingStrokeLocked()
            }
        }
    }

    private val strokeTickRunnable = Runnable {
        synchronized(gestureLock) {
            if (primaryActive && streamingStroke != null) {
                continueStreamingStrokeLocked(finalSegment = false)
            }
        }
    }

    private val scrollFlushRunnable = Runnable {
        val x: Float
        val y: Float
        val h: Float
        val v: Float
        val geom: DisplayGeometry
        synchronized(gestureLock) {
            scrollFlushScheduled = false
            x = scrollAnchorX
            y = scrollAnchorY
            h = scrollAccumH
            v = scrollAccumV
            geom = lastGeometry
            scrollAccumH = 0f
            scrollAccumV = 0f
            if (primaryActive || (h == 0f && v == 0f)) return@Runnable
            lastScrollDispatchMs = android.os.SystemClock.uptimeMillis()
        }
        dispatchScrollGesture(x, y, h, v, geom)
    }

    override val kind: RemoteInputEngineKind = RemoteInputEngineKind.ACCESSIBILITY
    override val maxPointers: Int = 2
    override val keysMode: String = "nav"
    override val supportsWake: Boolean = false
    override val isReady: Boolean get() = activeInstance === this

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeInstance = this
        notifyAvailabilityChanged()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Intentionally empty: zero background event processing.
    }

    override fun onInterrupt() {
        resetAll()
    }

    override fun onDestroy() {
        resetAll()
        if (activeInstance === this) {
            activeInstance = null
            notifyAvailabilityChanged()
        }
        super.onDestroy()
    }

    override fun dispatch(command: RemoteInputProtocol.Command, geometry: DisplayGeometry): Boolean {
        if (!isReady) return false
        val epoch = synchronized(gestureLock) { lastGeometry = geometry; inputEpoch }
        fun enqueue(action: () -> Unit) {
            main.post { if (isReady && synchronized(gestureLock) { inputEpoch == epoch }) action() }
        }
        return when (command) {
            is RemoteInputProtocol.Command.Touch -> {
                enqueue { handleTouch(command, geometry) }
                true
            }
            is RemoteInputProtocol.Command.Scroll -> {
                enqueue { handleScroll(command, geometry) }
                true
            }
            is RemoteInputProtocol.Command.NavAction -> {
                enqueue { handleNav(command.navCode) }
                true
            }
            is RemoteInputProtocol.Command.KeyEvent -> {
                enqueue { handleKey(command) }
                true
            }
            is RemoteInputProtocol.Command.TextCommit -> {
                enqueue { handleTextCommit(command) }
                true
            }
            is RemoteInputProtocol.Command.PinchGesture -> {
                enqueue { handlePinch(command, geometry) }
                true
            }
            RemoteInputProtocol.Command.PointerReset -> {
                resetAll()
                true
            }
        }
    }

    override fun releasePointer(pointerId: Int, normX: Int, normY: Int, geometry: DisplayGeometry) {
        main.post {
            synchronized(gestureLock) {
                if (primaryActive && primaryPointerId == pointerId) {
                    finishPrimaryLocked(
                        RemoteInputProtocol.mapNormalizedToPixel(normX, geometry.width),
                        RemoteInputProtocol.mapNormalizedToPixel(normY, geometry.height),
                        canceled = true
                    )
                }
            }
        }
    }

    override fun releaseKey(keyCode: Int, metaState: Int) {
        // Accessibility engine handles discrete key actions only.
    }

    override fun resetAll() {
        synchronized(gestureLock) { inputEpoch++ }
        main.post {
            synchronized(gestureLock) {
                clearTapsLocked()
                main.removeCallbacks(promoteHoldRunnable)
                main.removeCallbacks(strokeTickRunnable)
                main.removeCallbacks(scrollFlushRunnable)
                scrollFlushScheduled = false
                scrollAccumH = 0f
                scrollAccumV = 0f
                if (primaryActive) {
                    finishPrimaryLocked(lastX, lastY, canceled = true)
                }
            }
        }
    }

    private fun handleTouch(cmd: RemoteInputProtocol.Command.Touch, geometry: DisplayGeometry) {
        if (cmd.action == RemoteInputProtocol.TOUCH_HOVER_MOVE) return
        val x = RemoteInputProtocol.mapNormalizedToPixel(cmd.normX, geometry.width).coerceIn(1f, (geometry.width - 2).coerceAtLeast(1).toFloat())
        val y = RemoteInputProtocol.mapNormalizedToPixel(cmd.normY, geometry.height).coerceIn(1f, (geometry.height - 2).coerceAtLeast(1).toFloat())
        val slopPx = resources.displayMetrics.density * 8f
        val nowMs = android.os.SystemClock.uptimeMillis()
        synchronized(gestureLock) {
            when (cmd.action) {
                RemoteInputProtocol.TOUCH_DOWN -> {
                    if (primaryActive && primaryPointerId != cmd.pointerId) {
                        // Ignore secondary pointer in continuous single-finger drag; pinch uses PINCH_GESTURE
                        return
                    }
                    if (scrollFlushScheduled) {
                        main.removeCallbacks(scrollFlushRunnable)
                        scrollFlushScheduled = false
                        scrollAccumH = 0f
                        scrollAccumV = 0f
                    }
                    main.removeCallbacks(promoteHoldRunnable)
                    main.removeCallbacks(strokeTickRunnable)
                    primaryActive = true
                    primaryPointerId = cmd.pointerId
                    downX = x
                    downY = y
                    lastX = x
                    lastY = y
                    downTimeMs = nowMs
                    streamingStroke = null
                    pendingPoints.clear()
                    pendingPoints.add(x to y)
                    recentSamples.clear()
                    recentSamples.add(TimedPoint(x, y, nowMs))
                    if (!fallbackFullPathMode) {
                        main.postDelayed(promoteHoldRunnable, HOLD_PROMOTE_MS)
                    }
                }
                RemoteInputProtocol.TOUCH_MOVE -> {
                    if (!primaryActive || primaryPointerId != cmd.pointerId) return
                    lastX = x
                    lastY = y
                    if (pendingPoints.size < MAX_PATH_POINTS) {
                        pendingPoints.add(x to y)
                    } else {
                        pendingPoints[pendingPoints.lastIndex] = x to y
                    }
                    if (recentSamples.size >= 8) recentSamples.removeAt(0)
                    recentSamples.add(TimedPoint(x, y, nowMs))
                    if (!fallbackFullPathMode && streamingStroke == null) {
                        if (hypot((x - downX).toDouble(), (y - downY).toDouble()) >= slopPx) {
                            main.removeCallbacks(promoteHoldRunnable)
                            // A MOVE and UP arriving in the same batch make one complete swipe.
                            main.post(promoteHoldRunnable)
                        }
                    }
                }
                RemoteInputProtocol.TOUCH_UP, RemoteInputProtocol.TOUCH_CANCEL -> {
                    if (!primaryActive || primaryPointerId != cmd.pointerId) return
                    if (recentSamples.size >= 8) recentSamples.removeAt(0)
                    recentSamples.add(TimedPoint(x, y, nowMs))
                    finishPrimaryLocked(x, y, canceled = cmd.action == RemoteInputProtocol.TOUCH_CANCEL, nowMs = nowMs)
                }
            }
        }
    }

    private fun startStreamingStrokeLocked() {
        clearTapsLocked()
        val path = Path().apply {
            moveTo(downX, downY)
            if (pendingPoints.size > 1) {
                for (i in 1 until pendingPoints.size) {
                    val (px, py) = pendingPoints[i]
                    lineTo(px, py)
                }
            }
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, STROKE_STEP_MS, true)
        streamingStroke = stroke
        val prevEnd = pendingPoints.lastOrNull() ?: (downX to downY)
        pendingPoints.clear()
        pendingPoints.add(prevEnd)
        val ok = runCatching {
            dispatchGesture(
                GestureDescription.Builder().addStroke(stroke).build(),
                object : GestureResultCallback() {
                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        synchronized(gestureLock) {
                            if (streamingStroke === stroke) {
                                consecutiveContinueCancels++
                                if (consecutiveContinueCancels >= 2) {
                                    fallbackFullPathMode = true
                                }
                            }
                        }
                    }

                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        synchronized(gestureLock) {
                            consecutiveContinueCancels = 0
                        }
                    }
                },
                main
            )
        }.getOrDefault(false)
        if (ok) {
            main.postDelayed(strokeTickRunnable, STROKE_STEP_MS)
        } else {
            streamingStroke = null
            fallbackFullPathMode = true
        }
    }

    private fun continueStreamingStrokeLocked(finalSegment: Boolean) {
        val prev = streamingStroke ?: return
        main.removeCallbacks(strokeTickRunnable)
        val start = pendingPoints.firstOrNull() ?: (lastX to lastY)
        val path = Path().apply {
            moveTo(start.first, start.second)
            if (pendingPoints.size > 1) {
                for (i in 1 until pendingPoints.size) {
                    val (px, py) = pendingPoints[i]
                    lineTo(px, py)
                }
            } else {
                lineTo(lastX, lastY)
            }
        }
        val duration = if (finalSegment) FINAL_STEP_MS else STROKE_STEP_MS
        val next = runCatching { prev.continueStroke(path, 0L, duration, !finalSegment) }.getOrNull()
        if (next == null) {
            streamingStroke = null
            return
        }
        streamingStroke = if (finalSegment) null else next
        pendingPoints.clear()
        pendingPoints.add(lastX to lastY)
        val dispatched = runCatching {
            dispatchGesture(GestureDescription.Builder().addStroke(next).build(), null, main)
        }.getOrDefault(false)
        if (!finalSegment && dispatched) {
            main.postDelayed(strokeTickRunnable, STROKE_STEP_MS)
        } else if (!dispatched) {
            streamingStroke = null
        }
    }

    private fun finishPrimaryLocked(
        endX: Float,
        endY: Float,
        canceled: Boolean,
        nowMs: Long = android.os.SystemClock.uptimeMillis()
    ) {
        main.removeCallbacks(promoteHoldRunnable)
        main.removeCallbacks(strokeTickRunnable)
        lastX = endX
        lastY = endY
        pendingPoints.add(endX to endY)
        val activeStream = streamingStroke
        primaryActive = false
        primaryPointerId = -1

        if (activeStream != null) {
            if (!canceled) appendFlingExitPointLocked(endX, endY, nowMs)
            continueStreamingStrokeLocked(finalSegment = true)
            pendingPoints.clear()
            recentSamples.clear()
            return
        }
        recentSamples.clear()
        if (canceled) {
            pendingPoints.clear()
            return
        }
        val elapsed = (nowMs - downTimeMs).coerceAtLeast(10L)
        val dist = hypot((endX - downX).toDouble(), (endY - downY).toDouble())
        val slopPx = resources.displayMetrics.density * 8f
        val path = Path()
        val durationMs: Long
        if (dist < slopPx) {
            path.moveTo(endX, endY)
            durationMs = if (elapsed >= HOLD_PROMOTE_MS) elapsed.coerceAtMost(2000L) else TAP_DURATION_MS
        } else {
            path.moveTo(downX, downY)
            for (i in 1 until pendingPoints.size) {
                val (px, py) = pendingPoints[i]
                path.lineTo(px, py)
            }
            durationMs = elapsed.coerceIn(45L, 700L)
        }
        pendingPoints.clear()
        runCatching {
            val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
            if (durationMs == TAP_DURATION_MS) {
                // Android cancels the previous gesture when another is dispatched.
                if (pendingTaps.size < 6) pendingTaps.addLast(stroke)
                dispatchNextTapLocked()
            } else {
                clearTapsLocked()
                dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, main)
            }
        }
    }

    private fun clearTapsLocked() {
        main.removeCallbacks(tapDeadline)
        pendingTaps.clear()
        activeTap = null
    }

    private fun dispatchNextTapLocked() {
        if (activeTap != null) return
        val stroke = pendingTaps.removeFirstOrNull() ?: return
        activeTap = stroke
        val callback = object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                synchronized(gestureLock) {
                    if (activeTap !== stroke) return
                    main.removeCallbacks(tapDeadline)
                    activeTap = null
                    dispatchNextTapLocked()
                }
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                synchronized(gestureLock) { if (activeTap === stroke) clearTapsLocked() }
            }
        }
        val ok = runCatching {
            dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), callback, main)
        }.getOrDefault(false)
        if (ok) main.postDelayed(tapDeadline, 180L) else clearTapsLocked()
    }

    /** Preserves tangential release velocity for natural list flings in Accessibility mode. */
    private fun appendFlingExitPointLocked(endX: Float, endY: Float, nowMs: Long) {
        if (recentSamples.size < 2) return
        val windowStart = nowMs - 70L
        val oldest = recentSamples.firstOrNull { it.timeMs >= windowStart } ?: recentSamples[recentSamples.size - 2]
        val dtMs = (nowMs - oldest.timeMs).coerceAtLeast(8L)
        if (dtMs > 120L) return
        val vx = (endX - oldest.x) * 1000f / dtMs.toFloat()
        val vy = (endY - oldest.y) * 1000f / dtMs.toFloat()
        val speed = hypot(vx.toDouble(), vy.toDouble())
        if (speed < 350.0) return
        val maxW = (lastGeometry.width - 2).coerceAtLeast(1).toFloat()
        val maxH = (lastGeometry.height - 2).coerceAtLeast(1).toFloat()
        val extSec = (FINAL_STEP_MS / 1000f) * 1.15f
        val tx = (endX + vx * extSec).coerceIn(1f, maxW)
        val ty = (endY + vy * extSec).coerceIn(1f, maxH)
        lastX = tx
        lastY = ty
        pendingPoints.add(tx to ty)
    }

    private fun handleScroll(cmd: RemoteInputProtocol.Command.Scroll, geometry: DisplayGeometry) {
        val x = RemoteInputProtocol.mapNormalizedToPixel(cmd.normX, geometry.width)
        val y = RemoteInputProtocol.mapNormalizedToPixel(cmd.normY, geometry.height)
        synchronized(gestureLock) {
            scrollAnchorX = x
            scrollAnchorY = y
            scrollAccumH = (scrollAccumH + cmd.hDelta / 1000f).coerceIn(-6f, 6f)
            scrollAccumV = (scrollAccumV + cmd.vDelta / 1000f).coerceIn(-6f, 6f)
            if (!scrollFlushScheduled) {
                // A new dispatchGesture cancels the previous swipe. Keep the first tick
                // immediate, then combine wheel deltas until the current gesture ends.
                scrollFlushScheduled = true
                val remaining = lastScrollDispatchMs + SCROLL_DURATION_MS - android.os.SystemClock.uptimeMillis()
                main.postDelayed(scrollFlushRunnable, remaining.coerceAtLeast(0L))
            }
        }
    }

    private fun dispatchScrollGesture(x: Float, y: Float, hSteps: Float, vSteps: Float, geometry: DisplayGeometry) {
        val maxW = (geometry.width - 2).coerceAtLeast(1).toFloat()
        val maxH = (geometry.height - 2).coerceAtLeast(1).toFloat()
        val startX = x.coerceIn(16f, (maxW - 16f).coerceAtLeast(16f))
        val startY = y.coerceIn(16f, (maxH - 16f).coerceAtLeast(16f))
        val boost = (1f + (hypot(hSteps.toDouble(), vSteps.toDouble()).toFloat() - 1f).coerceIn(0f, 3f) * 0.22f)
        val stepPxY = (geometry.height * 0.15f * boost).coerceIn(120f, 480f)
        val stepPxX = (geometry.width * 0.16f * boost).coerceIn(100f, 360f)
        // Positive vSteps = wheel up = swipe content downward (finger moves down)
        val endX = (startX + hSteps * stepPxX).coerceIn(4f, maxW)
        val endY = (startY + vSteps * stepPxY).coerceIn(4f, maxH)
        if (hypot((endX - startX).toDouble(), (endY - startY).toDouble()) < 8.0) return
        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        runCatching {
            val stroke = GestureDescription.StrokeDescription(path, 0L, SCROLL_DURATION_MS)
            dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, main)
        }
    }

    private fun handlePinch(cmd: RemoteInputProtocol.Command.PinchGesture, geometry: DisplayGeometry) {
        val maxW = (geometry.width - 2).coerceAtLeast(1).toFloat()
        val maxH = (geometry.height - 2).coerceAtLeast(1).toFloat()
        val cx = RemoteInputProtocol.mapNormalizedToPixel(cmd.centerX, geometry.width).coerceIn(24f, (maxW - 24f).coerceAtLeast(24f))
        val cy = RemoteInputProtocol.mapNormalizedToPixel(cmd.centerY, geometry.height).coerceIn(24f, (maxH - 24f).coerceAtLeast(24f))
        val minExtent = minOf(geometry.width, geometry.height).toFloat()
        val halfStart = (cmd.startSpan.toFloat() / 65535f * minExtent * 0.5f).coerceIn(18f, minExtent * 0.42f)
        val halfEnd = (cmd.endSpan.toFloat() / 65535f * minExtent * 0.5f).coerceIn(18f, minExtent * 0.42f)

        val p1 = Path().apply {
            moveTo((cx - halfStart * 0.707f).coerceIn(2f, maxW), (cy - halfStart * 0.707f).coerceIn(2f, maxH))
            lineTo((cx - halfEnd * 0.707f).coerceIn(2f, maxW), (cy - halfEnd * 0.707f).coerceIn(2f, maxH))
        }
        val p2 = Path().apply {
            moveTo((cx + halfStart * 0.707f).coerceIn(2f, maxW), (cy + halfStart * 0.707f).coerceIn(2f, maxH))
            lineTo((cx + halfEnd * 0.707f).coerceIn(2f, maxW), (cy + halfEnd * 0.707f).coerceIn(2f, maxH))
        }
        val dur = cmd.durationMs.toLong().coerceIn(80L, 600L)
        runCatching {
            val builder = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(p1, 0L, dur))
                .addStroke(GestureDescription.StrokeDescription(p2, 0L, dur))
            dispatchGesture(builder.build(), null, main)
        }
    }

    private fun handleNav(navCode: Int) {
        when (navCode) {
            RemoteInputProtocol.NAV_BACK -> performGlobalAction(GLOBAL_ACTION_BACK)
            RemoteInputProtocol.NAV_HOME -> performGlobalAction(GLOBAL_ACTION_HOME)
            RemoteInputProtocol.NAV_RECENTS -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            RemoteInputProtocol.NAV_NOTIFICATIONS -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            RemoteInputProtocol.NAV_QUICK_SETTINGS -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
            RemoteInputProtocol.NAV_LOCK_SCREEN -> performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
            RemoteInputProtocol.NAV_POWER_DIALOG -> performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)
            RemoteInputProtocol.NAV_VOLUME_UP -> adjustMediaVolume(AudioManager.ADJUST_RAISE)
            RemoteInputProtocol.NAV_VOLUME_DOWN -> adjustMediaVolume(AudioManager.ADJUST_LOWER)
        }
    }

    private fun adjustMediaVolume(direction: Int) {
        runCatching {
            val audio = getSystemService(AudioManager::class.java)
            audio?.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
        }
    }

    private fun handleKey(cmd: RemoteInputProtocol.Command.KeyEvent) {
        if (cmd.action != RemoteInputProtocol.KEY_DOWN) return
        when (cmd.keyCode) {
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> performGlobalAction(GLOBAL_ACTION_BACK)
            KeyEvent.KEYCODE_HOME -> performGlobalAction(GLOBAL_ACTION_HOME)
            KeyEvent.KEYCODE_APP_SWITCH -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            KeyEvent.KEYCODE_VOLUME_UP -> adjustMediaVolume(AudioManager.ADJUST_RAISE)
            KeyEvent.KEYCODE_VOLUME_DOWN -> adjustMediaVolume(AudioManager.ADJUST_LOWER)
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                val node = findEditableFocus() ?: return
                try {
                    if (Build.VERSION.SDK_INT >= 30) {
                        if (!node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) {
                            commitTextToNode(node, "\n", replaceSelection = false, submitIme = false)
                        }
                    } else {
                        commitTextToNode(node, "\n", replaceSelection = false, submitIme = false)
                    }
                } finally {
                    @Suppress("DEPRECATION")
                    node.recycle()
                }
            }
            KeyEvent.KEYCODE_DEL -> {
                val node = findEditableFocus() ?: return
                try {
                    deleteBeforeCursor(node)
                } finally {
                    @Suppress("DEPRECATION")
                    node.recycle()
                }
            }
            KeyEvent.KEYCODE_FORWARD_DEL -> {
                val node = findEditableFocus() ?: return
                try {
                    deleteAfterCursor(node)
                } finally {
                    @Suppress("DEPRECATION")
                    node.recycle()
                }
            }
        }
    }

    private fun handleTextCommit(cmd: RemoteInputProtocol.Command.TextCommit) {
        val node = findEditableFocus()
        val replace = (cmd.flags and RemoteInputProtocol.TEXT_FLAG_REPLACE_SELECTION) != 0
        val submit = (cmd.flags and RemoteInputProtocol.TEXT_FLAG_SUBMIT_IME) != 0
        if (node != null) {
            try {
                if (commitTextToNode(node, cmd.text, replace, submit)) return
            } finally {
                @Suppress("DEPRECATION")
                node.recycle()
            }
        }
        // Fallback: temporary clipboard + ACTION_PASTE for WebView / custom editors
        pasteFallback(cmd.text)
    }

    private fun findEditableFocus(): AccessibilityNodeInfo? {
        val focused = runCatching { findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull() ?: return null
        if (focused.isEditable) return focused
        @Suppress("DEPRECATION")
        focused.recycle()
        return null
    }

    private fun commitTextToNode(node: AccessibilityNodeInfo, text: String, replaceSelection: Boolean, submitIme: Boolean): Boolean {
        val existing = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
        val selStart = node.textSelectionStart
        val selEnd = node.textSelectionEnd
        val updated: String
        val newCursor: Int
        if (replaceSelection && existing.isNotEmpty() && selStart < 0) {
            updated = text
            newCursor = text.length
        } else if (selStart in 0..existing.length && selEnd in 0..existing.length) {
            val from = minOf(selStart, selEnd)
            val to = maxOf(selStart, selEnd)
            updated = existing.substring(0, from) + text + existing.substring(to)
            newCursor = from + text.length
        } else {
            updated = existing + text
            newCursor = updated.length
        }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, updated)
        }
        val applied = runCatching { node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }.getOrDefault(false)
        if (!applied) return false
        runCatching {
            val sel = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, newCursor)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, newCursor)
            }
            node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel)
        }
        if (submitIme && Build.VERSION.SDK_INT >= 30) {
            runCatching { node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) }
        }
        return true
    }

    private fun deleteBeforeCursor(node: AccessibilityNodeInfo) {
        val existing = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
        if (existing.isEmpty()) return
        val selStart = node.textSelectionStart
        val selEnd = node.textSelectionEnd
        val updated: String
        val cursor: Int
        if (selStart in 0..existing.length && selEnd in 0..existing.length) {
            val from = minOf(selStart, selEnd)
            val to = maxOf(selStart, selEnd)
            if (to > from) {
                updated = existing.substring(0, from) + existing.substring(to)
                cursor = from
            } else if (from > 0) {
                val delStart = Character.offsetByCodePoints(existing, from, -1)
                updated = existing.substring(0, delStart) + existing.substring(from)
                cursor = delStart
            } else return
        } else {
            val delStart = Character.offsetByCodePoints(existing, existing.length, -1)
            updated = existing.substring(0, delStart)
            cursor = delStart
        }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, updated)
        }
        if (runCatching { node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }.getOrDefault(false)) {
            runCatching {
                val sel = Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursor)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursor)
                }
                node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel)
            }
        }
    }

    private fun deleteAfterCursor(node: AccessibilityNodeInfo) {
        val existing = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
        if (existing.isEmpty()) return
        val selStart = node.textSelectionStart
        val selEnd = node.textSelectionEnd
        if (selStart !in 0..existing.length || selEnd !in 0..existing.length) return
        val from = minOf(selStart, selEnd)
        val to = maxOf(selStart, selEnd)
        val updated: String
        if (to > from) {
            updated = existing.substring(0, from) + existing.substring(to)
        } else if (from < existing.length) {
            val delEnd = Character.offsetByCodePoints(existing, from, 1)
            updated = existing.substring(0, from) + existing.substring(delEnd)
        } else return
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, updated)
        }
        if (runCatching { node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }.getOrDefault(false)) {
            runCatching {
                val sel = Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, from)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, from)
                }
                node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel)
            }
        }
    }

    private fun pasteFallback(text: String) {
        val focused = runCatching { findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull() ?: return
        try {
            val cm = getSystemService(ClipboardManager::class.java) ?: return
            cm.setPrimaryClip(ClipData.newPlainText("SonicRoute", text))
            focused.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        } catch (_: RuntimeException) {
            // Clipboard or paste blocked by target window policy
        } finally {
            @Suppress("DEPRECATION")
            focused.recycle()
        }
    }

    companion object {
        private const val TAP_DURATION_MS = 10L
        private const val HOLD_PROMOTE_MS = 100L
        private const val STROKE_STEP_MS = 18L
        private const val FINAL_STEP_MS = 16L
        private const val SCROLL_DURATION_MS = 95L
        private const val MAX_PATH_POINTS = 64

        @Volatile
        private var activeInstance: RemoteControlAccessibilityService? = null
        private val listeners = CopyOnWriteArrayList<() -> Unit>()

        fun active(): RemoteControlAccessibilityService? = activeInstance

        fun isConnected(): Boolean = activeInstance != null

        fun isEnabledInSettings(context: Context): Boolean {
            if (activeInstance != null) return true
            val enabled = runCatching {
                Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            }.getOrNull().orEmpty()
            val expected = ComponentName(context.packageName, RemoteControlAccessibilityService::class.java.name)
            return enabled.split(':').any { entry ->
                val cn = ComponentName.unflattenFromString(entry.trim())
                cn == expected
            }
        }

        fun addAvailabilityListener(listener: () -> Unit) {
            listeners.add(listener)
        }

        fun removeAvailabilityListener(listener: () -> Unit) {
            listeners.remove(listener)
        }

        private fun notifyAvailabilityChanged() {
            listeners.forEach { runCatching { it() } }
        }
    }
}
