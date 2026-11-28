package org.sonicroute.app.test

import android.app.Instrumentation
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import org.sonicroute.app.MainActivity
import org.sonicroute.app.R
import org.sonicroute.platform.HomeQuickAppStore
import org.sonicroute.platform.NativeAppOutput
import org.sonicroute.platform.SonicRouteRuntime

/** Operates the copy controls that a user sees after selecting the app. */
internal class CopyEntryScreen(private val instrument: Instrumentation, private val runtime: SonicRouteRuntime,
    private val page: MainActivity, private val pkg: String, val home: Boolean) {
    private val panel = HomeQuickAppsScreen(instrument) { page }
    private val pinsBefore = HomeQuickAppStore(page).pins().map { it.packageName }
    val sliderId = if (home) R.id.home_quick_volume else R.id.route_copy_volume
    val valueId = if (home) R.id.home_quick_volume_value else R.id.route_copy_volume_value
    private val actionId = if (home) R.id.home_quick_copy_outputs else R.id.route_copy

    fun view(id: Int): View? = if (home) panel.row(pkg)?.findViewById<View>(id)?.takeIf { it.isShown }
        else WindowInspector.getGlobalWindowViews().asReversed().firstNotNullOfOrNull { it.findViewById<View>(id)?.takeIf(View::isShown) }

    fun requireUnpinned() = check(pkg !in pinsBefore) { "the app-output test requires an unpinned source" }

    fun selectDialogSource() {
        panel.awaitUi("app search did not open") { view(R.id.route_app_search) != null }
        instrument.onMain { (view(R.id.route_app_search) as EditText).setText(pkg) }
        fun choice(): View? {
            val rows = view(R.id.route_app_results) as? LinearLayout ?: return null
            return (0 until rows.childCount).map { rows.getChildAt(it) }.filterIsInstance<Button>().singleOrNull {
                it.text.toString().substringAfterLast('\n') == pkg
            }
        }
        tap(::choice)
    }

    fun pin(uid: Int) {
        requireUnpinned()
        panel.openPicker()
        panel.query(pkg)
        panel.awaitUi("source missing from quick app picker") { panel.choices().any { it.packageName == pkg && it.uid == uid } }
        panel.choose(instrument.onMain { panel.choices().single { it.packageName == pkg && it.uid == uid } })
        panel.expand(pkg)
    }

    fun close() {
        if (pkg in panel.added && instrument.onMain { panel.row(pkg) != null }) panel.remove(pkg)
        check(HomeQuickAppStore(page).pins().map { it.packageName } == pinsBefore) { "copy test changed unrelated pins" }
    }

    private fun reveal(get: () -> View?) {
        panel.awaitUi("control not visible") { get()?.let { it.isShown && it.width > 0 && it.height > 0 } == true }
        instrument.onMain { checkNotNull(get()).let { it.requestRectangleOnScreen(Rect(0, 0, it.width, it.height), true) } }
        panel.awaitUi("control outside the visible viewport") {
            get()?.let { item -> Rect().let { visible -> item.getGlobalVisibleRect(visible) && visible.height() >= item.height * .8 } } == true
        }
    }

    private fun tap(get: () -> View?) {
        reveal(get)
        panel.click(get)
    }

    private fun listIn(view: View): ListView? {
        if (view is ListView && view.isShown) return view
        if (view !is ViewGroup) return null
        return (0 until view.childCount).firstNotNullOfOrNull { listIn(view.getChildAt(it)) }
    }

    private fun picker() = WindowInspector.getGlobalWindowViews().lastOrNull { root ->
        root.findViewById<View>(android.R.id.button2)?.isShown == true && listIn(root) != null
    }

    fun start(target: NativeAppOutput, sourcePort: Int, requireObserved: Boolean,
              gallery: PhoneUiEvidence?): String {
        if (requireObserved) panel.awaitUi("original physical output was not read back", 15000) {
            runtime.currentSnapshot().nativeAppRoute.let { it.phase == "observed" && it.packageName == pkg && it.actualDeviceIds == listOf(sourcePort) }
        }
        reveal { view(actionId) }
        check(instrument.onMain {
            (home || view(R.id.route_more_panel) == null) &&
                view(sliderId) == null && !runtime.currentSnapshot().nativeAppRoute.active
        }) { "copy requires More or gain is visible before verification" }
        if (home) {
            val chip: () -> View? = {
                (view(R.id.home_quick_copy_outputs) as? ViewGroup)?.findViewWithTag(target)
            }
            if (gallery != null) gallery.saveActivity("home-quick-copy-start", page) { chip() }
            tap(chip)
            panel.awaitUi("inline copy chip did not start simultaneous playback") {
                runtime.currentSnapshot().nativeAppRoute.let { it.isLocalCopy && target.id in it.targetIds }
            }
            return "inline copy chip"
        }
        val ports = instrument.onMain { runtime.nativeAppOutputs() }
        val candidates = ports.filter { it.id != sourcePort }
        val targetLabel = instrument.onMain {
            val root = if (home) panel.row(pkg) else view(R.id.route_output)
            (root?.findViewWithTag<View>(target) as TextView).text.toString()
        }
        val takesOneTap = requireObserved && candidates.singleOrNull()?.id == target.id
        if (home) gallery?.saveActivity("home-quick-copy-start", page) { view(actionId) } else gallery?.save("route-copy-start")
        tap { view(actionId) }
        panel.awaitUi("first-level action did not start a copy or show its device choices") {
            picker() != null || runtime.currentSnapshot().nativeAppRoute.let { it.isLocalCopy && it.targetId == target.id }
        }
        if (takesOneTap) {
            check(instrument.onMain { picker() == null && runtime.currentSnapshot().nativeAppRoute.isLocalCopy }) {
                "one confirmed additional output still required a chooser"
            }
            return "one tap"
        }
        if (instrument.onMain { picker() != null }) {
            val labels = instrument.onMain { listIn(checkNotNull(picker()))!!.let { l -> (0 until l.count).map { l.getItemAtPosition(it).toString() } } }
            if (requireObserved) check(labels.size == candidates.size && labels.size > 1) { "unexpected additional-output choices: $labels" }
            tap { picker()?.findViewById(android.R.id.button2) }
            panel.awaitUi("canceling the chooser started playback") { picker() == null && !runtime.currentSnapshot().nativeAppRoute.active }
            tap { view(actionId) }
            panel.awaitUi("could not reopen the device chooser") { picker() != null }
            instrument.onMain {
                val list = checkNotNull(listIn(checkNotNull(picker())))
                val i = (0 until list.count).single { list.getItemAtPosition(it).toString() == targetLabel }
                check(list.performItemClick(list.getChildAt(i - list.firstVisiblePosition), i, list.getItemIdAtPosition(i)))
            }
            return "chose from ${labels.size} visible devices after cancel"
        }
        check(!requireObserved) { "multiple available outputs started without a choice" }
        return "one tap"
    }

    fun revealSlider() = reveal { view(sliderId) }
    fun tapMute() = tap { view(R.id.home_quick_mute) }
    fun requireNativeChoicesHidden() {
        panel.awaitUi("verified copy state mismatch") {
            view(sliderId) != null && if (home) {
                val outputs = view(R.id.home_quick_outputs) as? ViewGroup
                outputs != null && (0 until outputs.childCount).none { outputs.getChildAt(it).isEnabled }
            } else {
                view(R.id.route_output_choices) == null && view(R.id.route_output) == null
            }
        }
    }

    fun requireNativeChoicesRestored(sourcePort: Int, targetPort: Int, gallery: PhoneUiEvidence?) {
        val groupId = if (home) R.id.home_quick_outputs else R.id.route_output
        panel.awaitUi("native output choices did not return after stopping the copy") {
            val choices = view(groupId) as? ViewGroup
            val ports = choices?.let { group -> (0 until group.childCount).mapNotNull { index ->
                group.getChildAt(index).takeIf { it.isShown && it.isEnabled }?.let { (it.tag as? NativeAppOutput)?.id }
            } }.orEmpty()
            view(sliderId) == null && sourcePort in ports && targetPort in ports
        }
        reveal { view(groupId) }
        if (home) gallery?.saveActivity("home-quick-copy-stopped", page) { view(groupId) } else gallery?.save("route-copy-stopped")
    }

    fun saveGain(gallery: PhoneUiEvidence?) {
        if (home) gallery?.saveActivity("home-quick-copy-gain", page) { view(sliderId) } else gallery?.save("route-copy-gain")
    }
    fun stop() {
        val id = if (home) R.id.home_quick_default else android.R.id.button1
        tap { (view(id) as? Button)?.takeIf { it.text == page.getText(R.string.native_copy_stop) } }
    }

    fun cancelWithoutSource(): Int {
        if (home) {
            tap { panel.row(pkg)?.findViewById(R.id.home_quick_toggle) }
            panel.awaitUi("quick row did not collapse") { !panel.expanded(pkg) }
            panel.expand(pkg)
        } else {
            tap { view(R.id.route_selected_app) }
            selectDialogSource()
        }
        panel.awaitUi("idle source did not receive a fresh readback", 15000) {
            runtime.currentSnapshot().nativeAppRoute.let { !it.active && it.packageName == pkg && it.targetId == 0 && it.reason == "no_active_media" }
        }
        if (home) {
            val count = instrument.onMain { (view(R.id.home_quick_copy_outputs) as? ViewGroup)?.childCount ?: 0 }
            check(count == instrument.onMain { runtime.nativeAppOutputs().size } && count >= 2)
            return count
        }
        tap { view(actionId) }
        panel.awaitUi("unconfirmed source did not offer the available devices") { picker() != null }
        val count = instrument.onMain { checkNotNull(listIn(checkNotNull(picker()))).count }
        check(count == instrument.onMain { runtime.nativeAppOutputs().size } && count >= 2)
        tap { picker()?.findViewById(android.R.id.button2) }
        panel.awaitUi("cancel changed the idle app or started a copy") {
            picker() == null && !runtime.currentSnapshot().nativeAppRoute.active && view(sliderId) == null
        }
        return count
    }
}
