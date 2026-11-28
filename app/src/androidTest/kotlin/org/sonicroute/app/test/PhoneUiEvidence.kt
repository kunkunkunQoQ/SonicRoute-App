package org.sonicroute.app.test

import android.app.Activity
import android.app.Instrumentation
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inspector.WindowInspector
import android.widget.TextView
import org.sonicroute.app.R
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.math.abs

internal class PhoneUiEvidence(private val instrument: Instrumentation, token: String) {
    private val folder: File
    init {
        require(token.matches(Regex("[a-f0-9]{32}")))
        folder = File(instrument.targetContext.cacheDir, "ui-$token").also { check(it.mkdir()) }
    }

    fun save(name: String) {
        require(name.matches(Regex("[a-z][a-z0-9_-]{0,60}")))
        instrument.waitForIdleSync()
        val root = activeProductWindow()
        check(root.findAccessibilityNodeInfosByText("sonicroute://").isEmpty())
        val snapshot = stableImage()
        if (!name.startsWith("route-") && !name.startsWith("rule-")) { write(name, snapshot); return }
        var retained = false
        try {
            val active = activeProductWindow()
            check(active.packageName == root.packageName && active.windowId == root.windowId)
            val panels = active.findAccessibilityNodeInfosByViewId("android:id/parentPanel")
            val bounds = Rect().also { (panels.singleOrNull() ?: active).getBoundsInScreen(it) }
            val screen = if (android.os.Build.VERSION.SDK_INT >= 30) instrument.onMain {
                val window = WindowInspector.getGlobalWindowViews().first { it.hasWindowFocus() }
                val inset = requireNotNull(window.rootWindowInsets).getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                Rect(inset.left, inset.top, snapshot.width - inset.right, snapshot.height - inset.bottom)
            } else Rect(0, 0, snapshot.width, snapshot.height)
            check(bounds.intersect(screen) && bounds.width() > 0 && bounds.height() > 0)
            val appWindow = Bitmap.createBitmap(snapshot, bounds.left, bounds.top, bounds.width(), bounds.height())
            retained = appWindow === snapshot
            write(name, appWindow)
        } finally { if (!retained) snapshot.recycle() }
    }

    private fun activeProductWindow(): AccessibilityNodeInfo {
        val limit = SystemClock.elapsedRealtime() + 4000
        do {
            instrument.uiAutomation.rootInActiveWindow?.takeIf { it.packageName == instrument.targetContext.packageName }?.let { return it }
            SystemClock.sleep(70)
        } while (SystemClock.elapsedRealtime() < limit)
        error("no_active_product_window_for_screenshot")
    }

    /** Read the foreground product window directly when an external accessibility dump is unavailable. */
    fun saveActivity(name: String, page: Activity, anchor: () -> View?) {
        capture(name, page) { anchor()?.let { Target(it) } }
    }

    /** Request only the owned title, status and action row from the window compositor. */
    fun saveMediaCard(name: String, page: Activity, card: () -> Pair<View, View>?) {
        capture(name, page) { card()?.let { (first, last) -> Target(first, last) } }
    }

    private data class Target(val first: View, val last: View? = null)
    private data class Geometry(val first: View, val last: View?, val source: Rect, val ink: Rect)

    private fun capture(name: String, page: Activity, target: () -> Target?) {
        require(name.matches(Regex("[a-z][a-z0-9_-]{0,60}")))
        var reason = "anchor_not_ready"
        fun geometry(): Geometry? {
            if (page.isDestroyed || page.isFinishing || !page.hasWindowFocus() ||
                page.packageName != instrument.targetContext.packageName) { reason = "activity_not_focused"; return null }
            val (first, last) = target() ?: run { reason = "semantic_anchor_missing"; return null }
            val visiblePanel = listOf(R.id.panel_audio, R.id.panel_devices, R.id.panel_pc, R.id.panel_rules, R.id.panel_settings)
                .mapNotNull { page.findViewById<View>(it) }.firstOrNull { it.isShown }
            if (visiblePanel == null || visiblePanel.alpha < 1f) { reason = "page_fade"; return null }
            fun bounds(v: View): Rect {
                val xy = IntArray(2)
                v.getLocationInWindow(xy)
                return Rect(xy[0], xy[1], xy[0] + v.width, xy[1] + v.height)
            }
            val anchor = bounds(first)
            val area = Rect(anchor)
            if (last != null) {
                if (last.parent !== first.parent) { reason = "card_replaced"; return null }
                area.union(bounds(last))
            }
            if (listOfNotNull(first, last).any { v ->
                    val visible = Rect()
                    !v.isShown || v.alpha < .99f || !v.getLocalVisibleRect(visible) ||
                        visible.height() + 1 < v.height * (if (last == null) .8 else 1.0) || visible.width() + 1 < v.width * .9
                }) {
                val relative = Rect(area).also { it.offset(-anchor.left, -anchor.top) }
                if (first.isShown) first.requestRectangleOnScreen(relative, true)
                reason = "anchor_outside_viewport"
                return null
            }
            fun hasInvitation(v: View): Boolean = v.isShown && (v is TextView && v.text.contains("sonicroute://", true) ||
                v is ViewGroup && (0 until v.childCount).any { hasInvitation(v.getChildAt(it)) })
            val decor = page.window.decorView
            if (hasInvitation(decor)) { reason = "invitation_visible"; return null }
            val source = Rect(0, 0, decor.width, decor.height)
            if (last != null && !source.intersect(area)) { reason = "card_outside_window"; return null }
            if (!anchor.intersect(source)) { reason = "anchor_outside_window"; return null }
            anchor.offset(-source.left, -source.top)
            return Geometry(first, last, source, anchor)
        }
        val deadline = SystemClock.elapsedRealtime() + 14000
        while (SystemClock.elapsedRealtime() < deadline) {
            val before = instrument.onMain { geometry() }
            if (before == null) { SystemClock.sleep(140); continue }
            val decor = page.window.decorView
            val committed = CompletableFuture<Unit>()
            val hardware = instrument.onMain { decor.isHardwareAccelerated }
            val commit = Runnable { committed.complete(Unit) }
            val draw = ViewTreeObserver.OnDrawListener { decor.post(commit) }
            val painted = try {
                instrument.onMain {
                    if (hardware) decor.viewTreeObserver.registerFrameCommitCallback(commit)
                    else decor.viewTreeObserver.addOnDrawListener(draw)
                    decor.postInvalidateOnAnimation()
                }
                committed.get(1500, TimeUnit.MILLISECONDS)
                true
            } catch (_: TimeoutException) { false } finally {
                instrument.onMain {
                    if (decor.viewTreeObserver.isAlive) {
                        if (hardware) decor.viewTreeObserver.unregisterFrameCommitCallback(commit)
                        else decor.viewTreeObserver.removeOnDrawListener(draw)
                    }
                }
            }
            if (!painted) { reason = "draw_commit_timeout"; continue }
            if (instrument.onMain { geometry() } != before) continue
            val frame = Bitmap.createBitmap(before.source.width(), before.source.height(), Bitmap.Config.ARGB_8888)
            val response = CompletableFuture<Int>()
            var deferredRelease = false
            try {
                instrument.onMain {
                    if (page.isDestroyed || !page.hasWindowFocus()) response.complete(PixelCopy.ERROR_SOURCE_INVALID)
                    else PixelCopy.request(page.window, Rect(before.source), frame, { response.complete(it) }, Handler(Looper.getMainLooper()))
                }
                val code = try { response.get(3, TimeUnit.SECONDS) } catch (_: TimeoutException) {
                    deferredRelease = true
                    response.whenComplete { _, _ -> frame.recycle() }
                    PixelCopy.ERROR_TIMEOUT
                }
                if (code != PixelCopy.SUCCESS) reason = "pixelcopy_$code"
                else if (!hasInk(frame, before.ink)) reason = "blank_anchor_pixels"
                else if (instrument.onMain { geometry() } == before) {
                    write(name, frame)
                    return
                } else reason = "anchor_changed_after_copy"
            } finally { if (!deferredRelease && !frame.isRecycled) frame.recycle() }
            SystemClock.sleep(140)
        }
        val failure = "$name-$reason"
        instrument.sendStatus(1, Bundle().apply { putString("capture_failure", failure) })
        error("foreground_frame_timeout_$failure")
    }

    /** Look for the rendered anchor against its own background; a two-tone title is sufficient. */
    private fun hasInk(frame: Bitmap, area: Rect): Boolean {
        if (area.isEmpty) return false
        var low = 255
        var high = 0
        val step = maxOf(1, minOf(area.width(), area.height()) / 70)
        val row = IntArray(area.width())
        for (y in area.top until area.bottom step step) {
            frame.getPixels(row, 0, row.size, area.left, y, row.size, 1)
            for (x in row.indices step step) {
                val color = row[x]
                val light = (Color.red(color) * 3 + Color.green(color) * 6 + Color.blue(color)) / 10
                low = minOf(low, light)
                high = maxOf(high, light)
                if (high - low >= 12) return true
            }
        }
        return false
    }

    private fun write(name: String, image: Bitmap) {
        val file = File(folder, "$name.png")
        val temp = File(folder, "$name.part")
        try { temp.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }; check(temp.renameTo(file)) }
        finally { temp.delete(); image.recycle() }
        instrument.sendStatus(1, Bundle().apply { putString("image", file.name) })
    }

    fun discardLiveFrames() {
        for (name in listOf("connected-peer", "connected-owned-wav"))
            for (ext in listOf("png", "part")) File(folder, "$name.$ext").delete()
        folder.delete()
    }

    private fun stableImage(): Bitmap {
        val resolver = instrument.targetContext.contentResolver
        val scale = maxOf(Settings.Global.getFloat(resolver, Settings.Global.WINDOW_ANIMATION_SCALE, 1f),
            Settings.Global.getFloat(resolver, Settings.Global.TRANSITION_ANIMATION_SCALE, 1f))
        SystemClock.sleep((450 * scale.coerceIn(0f, 10f)).toLong() + 100)
        var previous: IntArray? = null
        repeat(8) {
            val raw = requireNotNull(instrument.uiAutomation.takeScreenshot())
            val frame = if (raw.config == Bitmap.Config.HARDWARE) raw.copy(Bitmap.Config.ARGB_8888, false).also { raw.recycle() } else raw
            val sample = IntArray(336) { index ->
                frame.getPixel(frame.width * (index % 16 + 1) / 17, frame.height * (index / 16 + 2) / 24)
            }
            val old = previous
            if (old != null && sample.indices.count { i ->
                    abs(Color.red(old[i]) - Color.red(sample[i])) + abs(Color.green(old[i]) - Color.green(sample[i])) +
                        abs(Color.blue(old[i]) - Color.blue(sample[i])) > 12
                } <= 2) return frame
            frame.recycle()
            previous = sample
            SystemClock.sleep(140)
        }
        error("visible_window_did_not_settle")
    }
}
