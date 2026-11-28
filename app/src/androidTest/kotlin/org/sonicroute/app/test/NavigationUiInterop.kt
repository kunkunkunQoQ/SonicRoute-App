package org.sonicroute.app.test

import android.app.Activity
import android.app.Instrumentation
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.widget.RadioButton
import android.widget.RadioGroup
import org.sonicroute.app.MainActivity
import org.sonicroute.app.R
import org.sonicroute.core.Backend
import org.sonicroute.platform.SonicRouteRuntime

internal fun soundBackendButton(backend: Backend): Int = when (backend) {
    Backend.STANDARD -> R.id.backend_standard
    Backend.SHIZUKU_SHELL -> R.id.backend_shizuku_shell
    Backend.SHIZUKU_ROOT -> R.id.backend_shizuku_root
    Backend.DIRECT_ROOT -> R.id.backend_direct_root
}

internal fun soundAccessVisible(page: Activity, active: Backend): Boolean {
    if (page.findViewById<RadioGroup>(R.id.navigation).checkedRadioButtonId != R.id.nav_audio) return false
    val panel = page.findViewById<View>(R.id.panel_audio)
    val group = panel.findViewById<View>(R.id.backend_list) ?: return false
    val visible = Rect()
    if (!group.isShown || !group.getGlobalVisibleRect(visible) || visible.height() + 1 < group.height) return false
    return Backend.entries.all { backend ->
        val button = group.findViewById<RadioButton>(soundBackendButton(backend))
        button?.isShown == true && button.isChecked == (backend == active)
    }
}

internal class NavigationUiInterop(private val instrument: Instrumentation, private val evidence: String?) {
    fun run() {
        val pages = InteropActivity(instrument)
        val receipt = Bundle()
        var code = Activity.RESULT_CANCELED
        try {
            pages.launch()
            val gallery = evidence?.let { PhoneUiEvidence(instrument, it) }
            photographNavigation(instrument, pages, gallery, "", verifyRestore = true)
            receipt.putString("navigation_ui", "three tabs, five real pages, toolbar and system Back, reselect and recreation passed")
            code = Activity.RESULT_OK
        } catch (failure: Exception) {
            val error = failure.cause ?: failure
            receipt.putString("navigation_ui", "failed-${error.javaClass.simpleName}-${error.message?.take(100)}")
        } finally {
            pages.close()
            instrument.finish(code, receipt)
        }
    }
}

internal fun photographNavigation(
    instrument: Instrumentation, pages: InteropActivity, gallery: PhoneUiEvidence?, prefix: String, verifyRestore: Boolean = false
) {
    fun current() = requireNotNull(pages.current)
    fun tap(id: Int) = instrument.onMain {
        current().findViewById<View>(id).let { check(it.isShown && it.isEnabled && it.performClick()) { "tap-$id" } }
    }
    fun waitPage(panel: Int, tab: Int, detail: Boolean): MainActivity {
        val end = SystemClock.elapsedRealtime() + 8000
        do {
            val page = instrument.onMain {
                pages.current?.takeIf {
                    val nav = it.findViewById<RadioGroup>(R.id.navigation)
                    it.hasWindowFocus() && nav.childCount == 3 && nav.checkedRadioButtonId == tab &&
                        it.findViewById<View>(panel).isShown && it.findViewById<View>(R.id.page_back).isShown == detail
                }
            }
            if (page != null) return page
            SystemClock.sleep(70)
        } while (SystemClock.elapsedRealtime() < end)
        error("page-$panel-tab-$tab-detail-$detail")
    }
    fun photograph(panel: Int, tab: Int, detail: Boolean, name: String) {
        val page = waitPage(panel, tab, detail)
        gallery?.saveActivity(prefix + name, page) { page.findViewById<View>(R.id.page_title) }
    }
    tap(R.id.nav_audio)
    photograph(R.id.panel_audio, R.id.nav_audio, false, "nav_audio")
    if (verifyRestore) check(instrument.onMain {
        soundAccessVisible(current(), SonicRouteRuntime.getInstance(current()).currentSnapshot().permissions.active)
    }) { "four permission modes missing from top of Sound" }
    tap(R.id.open_devices)
    photograph(R.id.panel_devices, R.id.nav_audio, true, "nav_devices")
    if (verifyRestore) {
        pages.recreate(current())
        waitPage(R.id.panel_devices, R.id.nav_audio, true)
        instrument.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
    } else tap(R.id.page_back)
    waitPage(R.id.panel_audio, R.id.nav_audio, false)
    tap(R.id.nav_pc)
    photograph(R.id.panel_pc, R.id.nav_pc, false, "nav_pc")
    tap(R.id.nav_settings)
    photograph(R.id.panel_settings, R.id.nav_settings, false, "nav_settings")
    if (verifyRestore) check(instrument.onMain {
        val settings = current().findViewById<View>(R.id.panel_settings)
        settings.findViewById<View>(R.id.owned_audio_focus)?.isShown == true &&
            settings.findViewById<View>(R.id.media_share)?.isShown == true && settings.findViewById<View>(R.id.backend_list) == null
    }) { "Settings controls require an extra disclosure" }
    tap(R.id.open_rules)
    photograph(R.id.panel_rules, R.id.nav_settings, true, "nav_rules")
    tap(R.id.page_back)
    waitPage(R.id.panel_settings, R.id.nav_settings, false)
    if (verifyRestore) {
        tap(R.id.open_rules)
        tap(R.id.nav_settings)
        waitPage(R.id.panel_settings, R.id.nav_settings, false)
    }
}
