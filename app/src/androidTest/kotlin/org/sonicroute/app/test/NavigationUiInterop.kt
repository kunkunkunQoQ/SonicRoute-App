package org.sonicroute.app.test

import android.app.Activity
import android.app.Dialog
import android.app.Instrumentation
import android.content.Context
import android.graphics.Rect
import android.media.AudioDeviceInfo
import android.os.Bundle
import android.os.SystemClock
import android.text.BidiFormatter
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.RadioButton
import android.widget.RadioGroup
import org.sonicroute.app.AdditionalOutputs
import org.sonicroute.app.MainActivity
import org.sonicroute.app.PairedComputerNames
import org.sonicroute.app.R
import org.sonicroute.app.bindAdditionalOutputs
import org.sonicroute.core.AppCatalogEntry
import org.sonicroute.core.Backend
import org.sonicroute.core.TrustedPeer
import org.sonicroute.platform.LanServerState
import org.sonicroute.platform.NativeAppOutput
import org.sonicroute.platform.SonicRouteRuntime

internal fun soundBackendButton(backend: Backend): Int = when (backend) {
    Backend.STANDARD -> R.id.backend_standard
    Backend.SHIZUKU_SHELL -> R.id.backend_shizuku_shell
    Backend.SHIZUKU_ROOT -> R.id.backend_shizuku_root
    Backend.DIRECT_ROOT -> R.id.backend_direct_root
}

internal fun soundAccessVisible(page: Activity, preferred: Backend): Boolean {
    if (page.findViewById<RadioGroup>(R.id.navigation).checkedRadioButtonId != R.id.nav_audio) return false
    val panel = page.findViewById<View>(R.id.panel_audio)
    val group = panel.findViewById<View>(R.id.backend_list) ?: return false
    val visible = Rect()
    if (!group.isShown || !group.getGlobalVisibleRect(visible) || visible.height() + 1 < group.height) return false
    return Backend.entries.all { backend ->
        val button = group.findViewById<RadioButton>(soundBackendButton(backend))
        button?.isShown == true && button.isChecked == (backend == preferred)
    }
}

internal class NavigationUiInterop(private val instrument: Instrumentation, private val evidence: String?) {
    fun run() {
        val pages = InteropActivity(instrument)
        val receipt = Bundle()
        var code = Activity.RESULT_CANCELED
        try {
            val page = pages.launch()
            checkPairedComputerNames(page)
            receipt.putString("paired_computer_names", "local fixture passed for clean, colliding and offline labels")
            checkAdditionalOutputGesture(instrument, page)
            receipt.putString("additional_output_gesture", "rebound touch canceled, fresh touch and accessibility clicks accepted")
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

private fun checkPairedComputerNames(context: Context) {
    val first = TrustedPeer("1234ABCD" + "5".repeat(56), "  Stu\u0007dio\u202e  ", "", 0L)
    val second = first.copy(fingerprintSha256 = "1234ABCD" + "E".repeat(56), displayName = "studio")
    val names = PairedComputerNames(context)
    val alone = LanServerState(trustedPeers = listOf(first), connectedPeers = listOf(first))
    val clean = BidiFormatter.getInstance().unicodeWrap("Studio")
    check(names.label(alone, first.fingerprintSha256) == clean) { "A unique peer should show its clean name" }

    val paired = alone.copy(trustedPeers = listOf(first, second))
    val firstLabel = context.getString(R.string.pc_named_device, clean, "1234 ABCD 5")
    val secondLabel = context.getString(R.string.pc_named_device, BidiFormatter.getInstance().unicodeWrap("studio"), "1234 ABCD E")
    for (state in listOf(paired, paired.copy(connectedPeers = listOf(second)), paired.copy(connectedPeers = emptyList()))) {
        check(names.label(state, first.fingerprintSha256) == firstLabel &&
            names.label(state, second.fingerprintSha256) == secondLabel) { "Same-name peers need distinct labels even while offline" }
    }
    check(names.label(alone, first.fingerprintSha256) == clean) { "Removing the duplicate should restore the clean name" }
}

private fun checkAdditionalOutputGesture(instrument: Instrumentation, page: Activity) {
    val speaker = NativeAppOutput(1, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, "", "Speaker")
    val a = NativeAppOutput(2, AudioDeviceInfo.TYPE_USB_DEVICE, "test-a", "Output A")
    val b = NativeAppOutput(3, AudioDeviceInfo.TYPE_USB_DEVICE, "test-b", "Output B")
    val app = AppCatalogEntry("org.sonicroute.fixture.gesture", "Gesture fixture", 10_001)
    val first = AdditionalOutputs(app, listOf(speaker, a), listOf(speaker.id), 1L)
    val second = first.copy(devices = listOf(speaker, b))
    val chosen = mutableListOf<NativeAppOutput>()
    val button = instrument.onMain {
        Button(page).apply {
            bindAdditionalOutputs(first)
            setOnClickListener { chosen += checkNotNull((tag as AdditionalOutputs).onlyTarget) }
        }
    }
    val window = instrument.onMain { Dialog(page).apply { setContentView(button); show() } }
    fun touch(action: Int, down: Long) {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, button.width / 2f, button.height / 2f, 0)
        try { check(button.dispatchTouchEvent(event)) } finally { event.recycle() }
    }
    try {
        instrument.waitForIdleSync()
        instrument.onMain {
            check(button.isShown && button.width > 0 && button.height > 0)
            val down = SystemClock.uptimeMillis()
            touch(MotionEvent.ACTION_DOWN, down)
            button.bindAdditionalOutputs(second)
            touch(MotionEvent.ACTION_UP, down)
        }
        instrument.waitForIdleSync()
        instrument.onMain {
            check(chosen.isEmpty()) { "Releasing the old press started a different output" }
            val down = SystemClock.uptimeMillis()
            touch(MotionEvent.ACTION_DOWN, down)
            touch(MotionEvent.ACTION_UP, down)
        }
        instrument.waitForIdleSync()
        instrument.onMain {
            check(chosen == listOf(b)) { "A fresh tap did not select the current output exactly once" }
            check(button.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            check(chosen == listOf(b, b)) { "The accessibility click did not select the current output exactly once" }
        }
    } finally { instrument.onMain { window.dismiss() } }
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
        soundAccessVisible(current(), SonicRouteRuntime.getInstance(current()).currentSnapshot().preferredBackend)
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
