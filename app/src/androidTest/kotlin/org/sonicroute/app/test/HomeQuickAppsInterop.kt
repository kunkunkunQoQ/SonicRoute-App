package org.sonicroute.app.test

import android.app.Activity
import android.app.Instrumentation
import android.media.AudioManager
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inspector.WindowInspector
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import org.sonicroute.app.MainActivity
import org.sonicroute.app.R
import org.sonicroute.core.AppCatalogEntry
import org.sonicroute.core.Backend
import org.sonicroute.core.BackendStatus
import org.sonicroute.platform.HomeQuickAppStore
import org.sonicroute.platform.SonicRouteRuntime
import java.io.File

/** Optional seed/verify invocations share only the identity of a pin this test added. */
internal class HomeQuickAppsInterop(private val instrument: Instrumentation, private val args: Bundle) {
    private val pages = InteropActivity(instrument)
    private val panel = HomeQuickAppsScreen(instrument) { checkNotNull(pages.current) }

    fun run() = with(panel) {
        val result = Bundle()
        var passed = false
        try {
            pages.launch()
            click { page.findViewById(R.id.nav_audio) }
            awaitUi("quick panel missing") { page.findViewById<View>(R.id.home_quick_add)?.isShown == true }
            val phase = args.getString("quickPhase") ?: "all"
            require(phase in setOf("all", "seed", "verify"))
            val marker = if (phase == "all") null else {
                val token = requireNotNull(args.getString("run"))
                require(token.matches(Regex("[a-f0-9]{32}")))
                File(instrument.targetContext.cacheDir, "quick-apps-$token")
            }
            val runtime = instrument.onMain { SonicRouteRuntime.getInstance(instrument.targetContext) }
            val initial = instrument.onMain { runtime.currentSnapshot() }
            check(!initial.nativeAppRoute.active && initial.nativeRouteRules.armed == null) { "existing app route" }
            val audio = instrument.targetContext.getSystemService(AudioManager::class.java)
            val originalVolume = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
            val gallery = args.getString("evidence")?.let { PhoneUiEvidence(instrument, it) }
            if (phase == "verify") {
                val record = checkNotNull(marker).readLines()
                check(record.size == 2 && record.first().toInt() != Process.myPid()) { "a new process is required" }
                val restored = record[1]
                added += restored
                awaitUi("missing pin after process restart") { row(restored) != null }
                val remaining = instrument.onMain { pins().filterNot { it == restored } }
                remove(restored)
                pages.recreate(page)
                awaitUi("removed pin returned") { pins() == remaining }
                check(marker.delete())
                result.putString("restart", "new process restored pin; removal survived recreation")
            } else {
                check(marker?.exists() != true) { "this test token is already in use" }
                val before = HomeQuickAppStore(instrument.targetContext).pins().map { it.packageName }
                awaitUi("previous pins missing") { pins() == before }
                val first = exercisePicker(before, gallery)
                openPicker()
                awaitUi("remaining app list did not load") { choices().isNotEmpty() }
                query(first.packageName)
                awaitUi("duplicate remained in picker") { choices().none { it.packageName == first.packageName } }
                click { picker()?.findViewById(R.id.app_picker_clear) }
                val second = routableOptions(before + first.packageName).first()
                choose(second)
                check(instrument.onMain { pins() == before + listOf(first.packageName, second.packageName) }) { "pin order" }
                expand(first.packageName)
                gallery?.saveActivity("home-quick-expanded", page) { row(first.packageName)?.findViewById(R.id.home_quick_outputs) }
                expand(second.packageName)
                check(instrument.onMain { !expanded(first.packageName) }) { "two expanded rows" }
                if (initial.permissions.active == Backend.STANDARD) checkStandardControls(second.packageName, runtime, result)
                remove(second.packageName)
                pages.recreate(page)
                awaitUi("pins lost or removal undone on recreation") { pins() == before + first.packageName }
                if (marker == null) {
                    remove(first.packageName)
                    check(instrument.onMain { pins() == before }) { "previous pins changed" }
                } else {
                    marker.writeText("${Process.myPid()}\n${first.packageName}\n")
                    added.remove(first.packageName)
                    result.putString("restart", "test pin saved for verify")
                }
                result.putString("quick_apps", "package and label search, empty result, duplicate exclusion, pins, exclusive expansion and removal passed")
            }
            val after = instrument.onMain { runtime.currentSnapshot() }
            check(after.permissions.active == initial.permissions.active && !after.nativeAppRoute.active &&
                after.nativeRouteRules == initial.nativeRouteRules && audio.getStreamVolume(AudioManager.STREAM_MUSIC) == originalVolume) {
                "quick panel changed routing, access, rules or system volume"
            }
            passed = true
        } catch (failure: Exception) {
            val cause = failure.cause ?: failure
            result.putString("failure", "${cause.message ?: cause.javaClass.simpleName} at " +
                cause.stackTrace.firstOrNull { it.className.contains("HomeQuickAppsInterop") }?.lineNumber)
        } finally {
            try {
                if (!passed && added.isNotEmpty() && pages.current != null) {
                    if (instrument.onMain { picker() != null }) cancelPicker()
                    click { page.findViewById(R.id.nav_audio) }
                    added.toList().asReversed().forEach { if (instrument.onMain { row(it) != null }) remove(it) }
                }
            } catch (cleanup: Exception) {
                result.putString("cleanup", cleanup.cause?.message ?: cleanup.message)
            } finally {
                pages.close()
                instrument.finish(if (passed) Activity.RESULT_OK else Activity.RESULT_CANCELED, result)
            }
        }
    }

    private fun HomeQuickAppsScreen.exercisePicker(before: List<String>, gallery: PhoneUiEvidence?): AppCatalogEntry {
        openPicker()
        awaitUi("available apps did not load") { choices().isNotEmpty() }
        val candidates = routableOptions(before)
        check(candidates.size >= 2) { "two unpinned apps with distinct audio UIDs required" }
        val first = candidates.first()
        query("zz.sonicroute.no.such.installed.package")
        awaitUi("empty result missing") { picker()?.findViewById<View>(R.id.app_picker_empty)?.isShown == true }
        query(first.label)
        awaitUi("label search missed app") { choices().any { it.packageName == first.packageName } }
        query(first.packageName)
        gallery?.save("home-quick-search")
        choose(first)
        gallery?.saveActivity("home-quick-pinned", page) { row(first.packageName)?.findViewById(R.id.home_quick_toggle) }
        return first
    }
}

internal class HomeQuickAppsScreen(private val instrument: Instrumentation, private val currentPage: () -> MainActivity) {
    val page get() = currentPage()
    val added = linkedSetOf<String>()

    fun openPicker() {
        click { page.findViewById(R.id.home_quick_add) }
        awaitUi("searchable app picker missing") { picker() != null }
    }

    fun cancelPicker() {
        click {
            picker()?.findViewById<View>(R.id.app_picker_cancel_inline)?.takeIf { it.isShown }
                ?: picker()?.findViewById(android.R.id.button2)
        }
        awaitUi("app picker did not close") { picker() == null && page.hasWindowFocus() }
    }

    fun picker(): View? = WindowInspector.getGlobalWindowViews().firstOrNull {
        it.findViewById<View>(R.id.app_picker_query)?.isShown == true
    }

    private fun list() = picker()?.findViewById<ListView>(R.id.app_picker_list)
    fun routableOptions(excluded: List<String>): List<AppCatalogEntry> {
        val store = HomeQuickAppStore(instrument.targetContext)
        val installed = instrument.onMain { choices() }
        return installed.filter { it.packageName !in excluded && store.canRoute(it) }
    }

    fun choices(): List<AppCatalogEntry> {
        val adapter = list()?.adapter ?: return emptyList()
        return (0 until adapter.count).map { adapter.getItem(it) as AppCatalogEntry }
    }

    fun query(text: String) = instrument.onMain {
        val field = checkNotNull(picker()?.findViewById<EditText>(R.id.app_picker_query))
        check(field.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        })) { "could not search picker" }
    }

    fun choose(app: AppCatalogEntry) {
        query(app.packageName)
        awaitUi("filtered app row missing") { list()?.let { list ->
            (0 until list.childCount).any { child ->
                (list.getItemAtPosition(list.firstVisiblePosition + child) as? AppCatalogEntry)?.packageName == app.packageName
            }
        } == true }
        added += app.packageName
        instrument.onMain {
            val list = checkNotNull(list())
            val index = choices().indexOfFirst { it.packageName == app.packageName }
            check(list.performItemClick(list.getChildAt(index - list.firstVisiblePosition), index, list.getItemIdAtPosition(index)))
        }
        awaitUi("pin missing or unexpectedly expanded") { picker() == null && row(app.packageName) != null && !expanded(app.packageName) }
    }

    private fun rows(): List<View> {
        val list = page.findViewById<ViewGroup>(R.id.home_quick_rows) ?: return emptyList()
        return (0 until list.childCount).map { list.getChildAt(it) }.filter { it.id == R.id.home_quick_row }
    }
    fun pins() = rows().map { it.tag as String }
    fun row(pkg: String) = rows().singleOrNull { it.tag == pkg }
    fun expanded(pkg: String) = row(pkg)?.findViewById<View>(R.id.home_quick_outputs)?.isShown == true

    fun expand(pkg: String) {
        if (!instrument.onMain { expanded(pkg) }) click { row(pkg)?.findViewById(R.id.home_quick_toggle) }
        awaitUi("output choices missing") { expanded(pkg) }
    }
    fun remove(pkg: String) {
        instrument.onMain {
            val header = checkNotNull(row(pkg)?.findViewById<View>(R.id.home_quick_toggle))
            check(header.isShown && header.performLongClick()) { "could not long-click quick row" }
        }
        awaitUi("remove confirmation dialog missing") { confirmRemoveButton() != null }
        click { confirmRemoveButton() }
        awaitUi("pin not removed") { row(pkg) == null }
        added.remove(pkg)
    }

    private fun confirmRemoveButton(): View? = WindowInspector.getGlobalWindowViews().lastOrNull { root ->
        val message = root.findViewById<TextView>(android.R.id.message)?.text?.toString()
        val positive = root.findViewById<View>(android.R.id.button1)
        positive?.isShown == true && !message.isNullOrBlank()
    }?.findViewById(android.R.id.button1)

    fun checkStandardControls(pkg: String, runtime: SonicRouteRuntime, result: Bundle) {
        instrument.onMain {
            val app = checkNotNull(row(pkg))
            check(app.findViewById<View>(R.id.home_quick_volume)?.isShown != true &&
                app.findViewById<View>(R.id.home_quick_mute)?.isShown != true) { "unavailable gain shown" }
            val outputs = app.findViewById<ViewGroup>(R.id.home_quick_outputs)
            val chips = (0 until outputs.childCount).map { outputs.getChildAt(it) }.filter { it.id == R.id.home_quick_output }
            check(chips.isNotEmpty() && chips.none { it.isEnabled || it.isSelected }) { "unverified output state" }
            val copyOutputs = app.findViewById<ViewGroup>(R.id.home_quick_copy_outputs)
            val copyChips = (0 until copyOutputs.childCount).map { copyOutputs.getChildAt(it) }.filter { it.id == R.id.home_quick_copy_output }
            check(copyChips.size == chips.size && copyChips.none { it.isEnabled || it.isSelected }) { "unverified copy output state" }
            val controls = app.findViewById<View>(R.id.home_quick_controls)
            val launch = app.findViewById<View>(R.id.home_quick_launch)
            check(launch.isShown && controls.top >= copyOutputs.bottom) { "launch button must sit below copy outputs" }
        }
        val initial = instrument.onMain { runtime.currentSnapshot() }
        val permission = initial.permissions
        click { row(pkg)?.findViewWithTag(R.string.access_method) }
        awaitUi("permission action did not show the Sound selector") {
            soundAccessVisible(page, initial.preferredBackend) && runtime.currentSnapshot().permissions.generation == permission.generation
        }
        val unavailable = permission.backends[Backend.SHIZUKU_SHELL]?.status
        if (initial.preferredBackend == Backend.STANDARD &&
            unavailable in setOf(BackendStatus.UNAVAILABLE, BackendStatus.LOST, BackendStatus.INCOMPATIBLE)) {
            val reason = instrument.onMain { page.findViewById<View>(R.id.backend_shizuku_shell).contentDescription?.toString() }
            check(!reason.isNullOrBlank()) { "Shizuku availability missing from its segment" }
            try {
                repeat(2) {
                    click { page.findViewById(R.id.backend_shizuku_shell) }
                    awaitUi("saved Shizuku lacks its Standard fallback") {
                        val feedback = page.findViewById<TextView>(R.id.active_backend)
                        val standard = page.findViewById<TextView>(R.id.backend_standard).text
                        val current = runtime.currentSnapshot()
                        feedback.isShown && standard in feedback.text && soundAccessVisible(page, Backend.SHIZUKU_SHELL) &&
                            current.preferredBackend == Backend.SHIZUKU_SHELL && current.permissions.active == Backend.STANDARD &&
                            current.permissions.generation == permission.generation
                    }
                }
            } finally {
                click { page.findViewById(R.id.backend_standard) }
            }
            awaitUi("Standard selection was not saved") {
                soundAccessVisible(page, Backend.STANDARD) && runtime.currentSnapshot().preferredBackend == Backend.STANDARD &&
                    !page.findViewById<View>(R.id.active_backend).isShown
            }
            result.putString("unavailable_shizuku", "saved Shell showed Standard fallback; retry and reset to Standard passed")
        }
    }

    fun click(target: () -> View?) = instrument.onMain {
        val view = checkNotNull(target()) { "button missing" }
        check(view.isShown && view.isEnabled && view.performClick()) { "button unavailable: ${view.resources.getResourceEntryName(view.id)}" }
    }

    fun awaitUi(message: String, timeoutMs: Long = 8000, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        do {
            if (instrument.onMain(condition)) return
            SystemClock.sleep(70)
        } while (SystemClock.elapsedRealtime() < deadline)
        error(message)
    }
}
