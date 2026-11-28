package org.sonicroute.app.test

import android.app.Instrumentation
import android.app.Activity
import android.media.projection.MediaProjectionManager
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inspector.WindowInspector
import android.widget.Button
import org.sonicroute.app.R
import org.sonicroute.platform.SonicRouteRuntime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.io.File

/** Only selects exact entries in SonicRoute-owned dialogs. System grants remain with the user. */
internal class CaptureDialogInterop(private val instrument: Instrumentation) {
    fun observeChooser(run: String, open: () -> Boolean, notify: (String) -> Unit) {
        require(run.matches(Regex("[a-f0-9]{32}")))
        val target = instrument.targetContext
        val request = target.getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent()
        val component = requireNotNull(request.component ?: request.resolveActivity(target.packageManager))
        val seen = CountDownLatch(1)
        val automation = instrument.uiAutomation
        automation.setOnAccessibilityEventListener { event ->
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                val cls = event.className?.toString().orEmpty()
                val pkg = event.packageName?.toString()
                if (pkg == component.packageName && (cls == component.className ||
                        cls.contains("MediaProjectionPermission") || cls.contains("MediaProjectionAppSelector"))) seen.countDown()
                if (pkg?.endsWith("permissioncontroller") == true) notify("audio_runtime_permission_required")
            }
        }
        try {
            val readyBy = SystemClock.elapsedRealtime() + 12_000
            while (!open()) { check(SystemClock.elapsedRealtime() < readyBy) { "peer_or_foreground_unavailable" }; SystemClock.sleep(140) }
            val deadline = SystemClock.elapsedRealtime() + 14_000
            while (seen.count > 0 && SystemClock.elapsedRealtime() < deadline) {
                val root = automation.rootInActiveWindow
                if (root != null && root.packageName == component.packageName && ownsProjectionControls(root)) break
                seen.await(200, TimeUnit.MILLISECONDS)
            }
            val root = automation.rootInActiveWindow
            check((seen.count == 0L || root != null && ownsProjectionControls(root)) &&
                root?.packageName == component.packageName) { "focused_system_projection_not_observed" }
            notify("system_consent_focused")
            if (root != null && runCatching { saveDialog(root, component.packageName, run, "chooser") { node ->
                    ownsProjectionControls(node) || node.findAccessibilityNodeInfosByViewId("android:id/button1").isNotEmpty()
                } }.getOrDefault(false))
                notify("system_chooser_png")
            notify("system_consent_required")
        } finally { automation.setOnAccessibilityEventListener(null) }
    }

    fun selectPeer(pin: String, current: () -> Boolean): Boolean {
        val owner = instrument.targetContext.packageName
        val deadline = SystemClock.elapsedRealtime() + 14000
        do {
            if (!current()) return false
            val selected = instrument.onMain {
                val dialog = WindowInspector.getGlobalWindowViews().singleOrNull { it.hasWindowFocus() && it.context.packageName == owner }
                val row = dialog?.findViewWithTag<Button>(pin)
                row != null && row.isShown && row.isEnabled && row.performClick()
            }
            if (selected) return true
            SystemClock.sleep(120)
        } while (SystemClock.elapsedRealtime() < deadline)
        return false
    }

    private fun saveDialog(root: AccessibilityNodeInfo, owner: String, run: String, kind: String,
                           matches: (AccessibilityNodeInfo) -> Boolean): Boolean {
        if (root.packageName != owner) return false
        fun findContainer(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            val id = node.viewIdResourceName?.substringAfter(":id/")
            if (id in setOf("parentPanel", "screen_share_dialog", "screen_share_dialog_container",
                    "media_projection_permission_dialog", "alert_dialog")) return node
            for (i in 0 until node.childCount) node.getChild(i)?.let(::findContainer)?.let { return it }
            return null
        }
        val expectedWindow = root.windowId
        fun currentConsent(): AccessibilityNodeInfo? {
            val active = instrument.uiAutomation.rootInActiveWindow ?: return null
            if (active.packageName != owner || active.windowId != expectedWindow) return null
            return active.takeIf(matches)
        }
        fun frame(): Bitmap? {
            val active = currentConsent() ?: return null
            val bounds = Rect().also { (findContainer(active) ?: active).getBoundsInScreen(it) }
            val image = instrument.uiAutomation.takeScreenshot() ?: return null
            var retained = false
            try {
                if (!bounds.intersect(0, 0, image.width, image.height) || bounds.width() < 120 ||
                    bounds.height() < 110 || bounds.height() > image.height * 0.87 || currentConsent() == null) return null
                return Bitmap.createBitmap(image, bounds.left, bounds.top, bounds.width(), bounds.height()).also { retained = it === image }
            } finally { if (!retained) image.recycle() }
        }
        SystemClock.sleep(650)
        val deadline = SystemClock.elapsedRealtime() + 2100
        var previous: Bitmap? = null
        try {
            do {
                val panel = frame() ?: return false
                val prior = previous
                previous = panel
                try {
                    if (prior != null && prior.width == panel.width && prior.height == panel.height) {
                        val reference = panel.getPixel(panel.width / 2, 5)
                        var samples = 0; var changed = 0; var varied = 0
                        for (y in 5 until panel.height step 16) for (x in 5 until panel.width step 16) {
                            val pixel = panel.getPixel(x, y)
                            if (pixel != reference) varied++
                            if (pixel != prior.getPixel(x, y)) changed++
                            samples++
                        }
                        if (varied > samples / 100 && changed <= samples / 1000 && currentConsent() != null) {
                            val file = File(instrument.targetContext.cacheDir, "interop-$run.$kind.png")
                            file.outputStream().use { return panel.compress(Bitmap.CompressFormat.PNG, 100, it) }
                        }
                    }
                } finally { prior?.recycle() }
                SystemClock.sleep(130)
            } while (SystemClock.elapsedRealtime() < deadline)
            return false
        } finally { previous?.recycle() }
    }

    private fun ownsProjectionControls(node: AccessibilityNodeInfo): Boolean {
        val resource = node.viewIdResourceName?.substringAfter(":id/").orEmpty()
        if (resource.startsWith("screen_share_dialog") || resource.startsWith("media_projection_") ||
            resource == "screen_share_mode_spinner") return true
        for (i in 0 until node.childCount) if (node.getChild(i)?.let(::ownsProjectionControls) == true) return true
        return false
    }

    fun chooseApprovedSource(page: Activity, runtime: SonicRouteRuntime, pin: String, source: String, grantId: Long,
                             run: String) {
        require(source in setOf("bin.mt.plus", "cn.wenyu.bodian"))
        require(run.matches(Regex("[a-f0-9]{32}")))
        fun authorized() = instrument.onMain { runtime.currentSnapshot().let { snap ->
            snap.lan.connectedPeers.count { it.fingerprintSha256 == pin } == 1 &&
                snap.playbackSharing?.let { it.peer == pin && it.grantId == grantId && it.needsAudioScope } == true } }
        check(authorized())
        val label = instrument.onMain {
            val entries = runtime.currentSnapshot().audio.appCatalog.entries.filter { !it.isSelf && it.uid % 100000 >= 10000 }
            val chosen = requireNotNull(entries.singleOrNull { it.packageName == source })
            if (chosen.label.isBlank() || chosen.label == source) source else "${chosen.label}\n$source"
        }
        val other = page.getString(R.string.capture_other_app)
        check(select(other, false, ::authorized) { it == other })
        val owner = instrument.targetContext.packageName
        val queryId = "$owner:id/app_picker_query"
        val listId = "$owner:id/app_picker_list"
        val deadline = SystemClock.elapsedRealtime() + 6500
        var filtered: AccessibilityNodeInfo? = null
        fun matches(root: AccessibilityNodeInfo): Boolean {
            if (root.packageName != owner || root.findAccessibilityNodeInfosByViewId(queryId).singleOrNull()?.text?.toString() != source) return false
            val rows = root.findAccessibilityNodeInfosByViewId(listId).singleOrNull() ?: return false
            return rows.childCount == 1 && rows.getChild(0)?.text?.toString() == label
        }
        do {
            val active = instrument.uiAutomation.rootInActiveWindow
            if (active != null && active.packageName == owner && authorized()) {
                if (matches(active)) { filtered = active; break }
                val query = active.findAccessibilityNodeInfosByViewId(queryId).singleOrNull()
                if (query != null && query.text?.toString() != source) query.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,
                    Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, source) })
            }
            SystemClock.sleep(120)
        } while (SystemClock.elapsedRealtime() < deadline)
        checkNotNull(filtered) { "dedicated_search_result_not_found" }
        saveDialog(filtered, owner, run, "source", ::matches)
        check(select(label, true, ::authorized) { it == label })
    }

    private fun select(key: String, scroll: Boolean, authorized: () -> Boolean, matches: (String) -> Boolean): Boolean {
        val automation = instrument.uiAutomation
        val end = SystemClock.elapsedRealtime() + 14000
        do {
            val root = automation.rootInActiveWindow
            if (root != null && root.packageName == instrument.targetContext.packageName) {
                var node = root.findAccessibilityNodeInfosByText(key).singleOrNull { matches(it.text?.toString().orEmpty()) }
                if (node != null) {
                    while (node != null) {
                        if (node.isClickable && authorized() && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                        node = node.parent
                    }
                } else if (scroll) {
                    findScrollable(root)?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                }
            }
            SystemClock.sleep(180)
        } while (SystemClock.elapsedRealtime() < end)
        return false
    }

    private fun findScrollable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isScrollable) return node
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            findScrollable(child)?.let { return it }
        }
        return null
    }
}
