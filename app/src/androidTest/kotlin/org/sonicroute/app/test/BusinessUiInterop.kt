package org.sonicroute.app.test

import android.app.Activity
import android.app.Instrumentation
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import org.sonicroute.app.R
import org.sonicroute.core.OutputEvent
import org.sonicroute.platform.SonicRouteRuntime

/** Drives the visible application picker and one new device rule. All pre-existing rules are preserved. */
internal class BusinessUiInterop(private val instrument: Instrumentation, private val evidence: String?) {
    private val pages = InteropActivity(instrument)
    private val product = "org.sonicroute.app"
    private val root get() = instrument.uiAutomation.rootInActiveWindow?.takeIf { it.packageName == product }
    private fun find(id: String) = root?.findAccessibilityNodeInfosByViewId(id)?.firstOrNull()
    private fun appId(name: String) = "$product:id/$name"

    private fun await(description: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 9000
        do { if (condition()) return; SystemClock.sleep(90) } while (SystemClock.elapsedRealtime() < deadline)
        error(description)
    }
    private fun tap(node: AccessibilityNodeInfo?) {
        var target = requireNotNull(node)
        while (!target.isClickable && target.parent != null) target = target.parent
        check(target.isEnabled && target.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        instrument.waitForIdleSync()
    }
    private fun textLabel(text: String) = root?.findAccessibilityNodeInfosByText(text)?.firstOrNull { it.text?.toString() == text }

    fun run() {
        val receipt = Bundle()
        var code = Activity.RESULT_CANCELED
        var stage = "launch"
        var restore: (() -> Unit)? = null
        try {
            val page = pages.launch()
            val gallery = evidence?.let { PhoneUiEvidence(instrument, it) }
            val runtime = instrument.onMain { SonicRouteRuntime.getInstance(instrument.targetContext) }
            fun press(id: Int) = instrument.onMain { page.findViewById<View>(id).let { check(it.isShown && it.isEnabled && it.performClick()) } }
            fun query(value: String, field: String = "route_app_search") {
                val input = requireNotNull(find(appId(field)))
                check(input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
                }))
                await("query_not_committed") { find(appId(field))?.text?.toString() == value }
            }
            stage = "application-picker"
            press(R.id.nav_audio)
            val originalRoute = instrument.onMain { runtime.currentSnapshot() }
            check(!originalRoute.nativeAppRoute.active && originalRoute.nativeRouteRules.armed == null) { "existing_app_route" }
            press(R.id.native_app_route)
            await("route_dialog_missing") { find(appId("route_app_search")) != null }
            await("catalog_unavailable") { find(appId("route_browse_apps")) != null }
            val packageName = instrument.onMain {
                val available = runtime.currentSnapshot().audio.appCatalog.entries.filterNot { it.isSelf }
                (available.firstOrNull { it.packageName == "bin.mt.plus" } ?: available.first()).packageName
            }
            fun match() = root?.findAccessibilityNodeInfosByText(packageName)?.firstOrNull {
                it.isClickable && it.viewIdResourceName != appId("route_app_search") && it.text?.toString()?.substringAfterLast('\n') == packageName
            }
            check(find(appId("route_selected_app")) == null) { "unexpected_preselected_app" }
            gallery?.save("route-dialog")
            stage = "search-inside-app-list"
            tap(find(appId("route_browse_apps")))
            await("picker_search_missing") { find(appId("app_picker_query")) != null }
            fun searchBounds() = Rect().also { bounds ->
                requireNotNull(find(appId("app_picker_query"))).getBoundsInScreen(bounds)
            }
            fun realIcon(pkg: String?): Boolean = instrument.onMain {
                val list = android.view.inspector.WindowInspector.getGlobalWindowViews().asSequence()
                    .mapNotNull { it.findViewById<android.widget.ListView>(R.id.app_picker_list) }.firstOrNull { it.isShown }
                    ?: return@onMain false
                (0 until list.childCount).any { index ->
                    val row = list.getChildAt(index) as? android.widget.TextView ?: return@any false
                    val shown = (row.compoundDrawablesRelative[0] as? android.graphics.drawable.BitmapDrawable)?.bitmap ?: return@any false
                    val app = row.getTag(R.id.app_picker_list) as? org.sonicroute.core.AppCatalogEntry ?: return@any false
                    (pkg == null || app.packageName == pkg) &&
                        org.sonicroute.platform.catalogIconBitmap(page.packageManager, app, shown.width)?.let { reference ->
                            try { shown.sameAs(reference) } finally { reference.recycle() }
                        } == true
                }
            }
            await("visible_icon_missing") { realIcon(null) }
            gallery?.save("route-app-list")
            val originalSearchBounds = searchBounds()
            query(packageName, "app_picker_query")
            await("filtered_icon_missing") { realIcon(packageName) }
            gallery?.save("route-app-filtered")
            check(searchBounds() == originalSearchBounds) { "filtered_search_field_moved" }
            query("zz.sonicroute.no.such.installed.package", "app_picker_query")
            await("list_empty_missing") { find(appId("app_picker_empty"))?.isVisibleToUser == true }
            check(searchBounds() == originalSearchBounds) { "empty_search_field_moved" }
            tap(find(appId("app_picker_clear")))
            await("visible_list_not_restored") { realIcon(null) }
            tap(find(appId("app_picker_cancel_inline"))?.takeIf { it.isVisibleToUser } ?: find("android:id/button2"))
            await("cancel_selected_an_app") { find(appId("route_app_search")) != null && find(appId("route_selected_app")) == null }
            receipt.putString("picker_icons", "visible package icon pixels matched the installed launcher before and after filtering; clear and cancel preserved selection")
            receipt.putString("picker_search", "search field kept the same bounds across the full catalog, a package match and no matches")
            stage = "search-real-package"
            query(packageName)
            await("known_package_missing") { match() != null }
            gallery?.save(if (packageName == "bin.mt.plus") "route-search-mt" else "route-search-package")
            stage = "empty-search"
            query("zz.sonicroute.no.such.installed.package")
            await("empty_state_missing") { find(appId("route_search_empty")) != null }
            gallery?.save("route-search-empty")
            tap(find(appId("route_search_clear")))
            await("clear_did_not_restore_catalog") { find(appId("route_browse_apps")) != null && find(appId("route_search_clear")) == null }
            stage = "physical-output-picker"
            query(packageName)
            await("known_package_missing") { match() != null }
            tap(match())
            val speaker = page.getString(R.string.native_route_speaker)
            await("speaker_not_offered") { textLabel(speaker)?.isCheckable == true }
            gallery?.save("route-output-options")
            check(instrument.onMain { runtime.currentSnapshot().let {
                !it.nativeAppRoute.active && it.nativeRouteRules == originalRoute.nativeRouteRules &&
                    it.permissions.active == originalRoute.permissions.active
            } }) { "opening_output_choices_changed_routing" }
            check(find("android:id/button1")?.isVisibleToUser != true) { "redundant_apply_button_visible" }
            val accessEntry = find(appId("route_permissions"))
            if (accessEntry != null && accessEntry.isVisibleToUser) {
                check(find(appId("route_copy"))?.isVisibleToUser != true && textLabel(speaker)?.isEnabled == false) {
                    "app_output_controls_enabled_without_routing_access"
                }
                tap(accessEntry)
                await("sound_permission_selector_did_not_open") { find(appId("route_permissions")) == null &&
                    instrument.onMain { page.hasWindowFocus() && soundAccessVisible(page, originalRoute.permissions.active) &&
                        runtime.currentSnapshot().permissions.generation == originalRoute.permissions.generation } }
                gallery?.save("route-permission-entry")
                receipt.putString("route_permissions", "returned to the four Sound permission modes without switching backend")
            } else {
                tap(textLabel(page.getString(R.string.audio_close)))
                await("route_dialog_did_not_close") { find(appId("native_app_route")) != null }
            }
            stage = "new-rule"
            press(R.id.nav_settings)
            press(R.id.open_rules)
            val original = instrument.onMain { runtime.currentSnapshot().volumeRules.toList() }
            val unused = OutputEvent.entries.firstOrNull { event -> original.none { it.event == event } }
                ?: error("all_rule_slots_in_use")
            val percent = instrument.onMain { runtime.currentSnapshot().audio.volume.percent }
            press(R.id.add_rule)
            await("rule_editor_missing") { find("android:id/button1") != null }
            gallery?.save("rule-editor")
            // The editor defaults to the first unused event and the current volume.
            restore = { instrument.onMain {
                if (runtime.currentSnapshot().volumeRules.any { it.event == unused && it.percent == percent })
                    runtime.removeVolumeRule(unused)
            } }
            tap(find("android:id/button1"))
            fun rule() = instrument.onMain { runtime.currentSnapshot().volumeRules.firstOrNull { it.event == unused } }
            await("new_rule_not_saved") { rule()?.let { it.percent == percent && it.enabled } == true }
            gallery?.save("rule-saved")
            fun ruleLabel() = instrument.onMain { page.findViewById<android.widget.LinearLayout>(R.id.rule_list).let { rows ->
                val eventLabel = page.getString(when (unused) {
                    OutputEvent.BLUETOOTH_CONNECTED -> R.string.rule_bluetooth_on
                    OutputEvent.BLUETOOTH_DISCONNECTED -> R.string.rule_bluetooth_off
                    OutputEvent.WIRED_CONNECTED -> R.string.rule_wired_on
                    OutputEvent.WIRED_DISCONNECTED -> R.string.rule_wired_off
                    OutputEvent.USB_CONNECTED -> R.string.rule_usb_on
                    OutputEvent.USB_DISCONNECTED -> R.string.rule_usb_off
                })
                (0 until rows.childCount).mapNotNull { (rows.getChildAt(it) as? android.widget.Button)?.text?.toString() }.single { it.contains(eventLabel) }
            } }
            stage = "open-saved-rule"
            await("saved_rule_not_visible") { textLabel(ruleLabel()) != null }
            tap(textLabel(ruleLabel()))
            await("rule_menu_missing") { textLabel(page.getString(R.string.rule_disable)) != null }
            gallery?.save("rule-menu")
            stage = "pause-rule"
            tap(textLabel(page.getString(R.string.rule_disable)))
            await("pause_not_saved") { rule()?.enabled == false }
            stage = "open-paused-rule"
            await("paused_rule_not_visible") { textLabel(ruleLabel()) != null }
            tap(textLabel(ruleLabel()))
            stage = "delete-rule"
            await("delete_action_missing") { textLabel(page.getString(R.string.rule_remove)) != null }
            tap(textLabel(page.getString(R.string.rule_remove)))
            await("delete_confirmation_missing") { find("android:id/button1") != null }
            tap(find("android:id/button1"))
            await("rule_not_deleted") { rule() == null }
            check(instrument.onMain { runtime.currentSnapshot().volumeRules == original })
            restore = null
            receipt.putString("business_ui", "direct package search, empty/clear and explicit physical selection with unchanged route, preferences and backend; rule create/pause/delete and original rules restored")
            code = Activity.RESULT_OK
        } catch (e: Exception) {
            val problem = e.cause ?: e
            val line = problem.stackTrace.firstOrNull { it.className.contains("BusinessUiInterop") }?.lineNumber
            receipt.putString("failure", "$stage ${problem.message ?: problem.javaClass.simpleName} line=$line")
        }
        finally {
            try { restore?.invoke() } finally { pages.close(); instrument.finish(code, receipt) }
        }
    }
}
