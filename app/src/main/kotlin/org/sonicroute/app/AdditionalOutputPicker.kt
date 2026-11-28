package org.sonicroute.app

import android.app.Activity
import android.app.AlertDialog
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import org.sonicroute.core.AppCatalogEntry
import org.sonicroute.platform.NativeAppOutput
import org.sonicroute.platform.SonicRouteRuntimeSnapshot

internal data class AdditionalOutputs(val app: AppCatalogEntry, val devices: List<NativeAppOutput>,
    val sourceIds: List<Int>, val generation: Long) {
    val targets = if (sourceIds.isEmpty()) devices else devices.filterNot { it.id in sourceIds }
    val onlyTarget = targets.singleOrNull()?.takeIf {
        sourceIds.isNotEmpty() && sourceIds.all { id -> devices.any { it.id == id } }
    }

    fun stillAllows(device: NativeAppOutput, shown: AdditionalOutputs, shortcut: Boolean) =
        app == shown.app && generation == shown.generation && device in targets &&
            (!shortcut || onlyTarget == device && devices == shown.devices && sourceIds == shown.sourceIds)
}

internal fun SonicRouteRuntimeSnapshot.additionalOutputs(app: AppCatalogEntry?, devices: List<NativeAppOutput>,
    useReadback: Boolean): AdditionalOutputs? {
    if (app == null || nativeAppRoute.active || !nativeRouteReady() || devices.isEmpty()) return null
    val source = if (useReadback && nativeAppRoute.packageName == app.packageName) nativeAppRoute.confirmedAppOutputs() else emptyList()
    return AdditionalOutputs(app, devices, source, permissions.generation)
}

internal fun Button.bindAdditionalOutputs(options: AdditionalOutputs?) {
    if (options == tag) return
    if (tag != null) {
        // A finger or a queued click may still belong to the destination that was on screen.
        val now = SystemClock.uptimeMillis()
        val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
        dispatchTouchEvent(cancel)
        cancel.recycle()
        cancelPendingInputEvents()
    }
    tag = options
    visibility = if (options != null && options.targets.isNotEmpty()) View.VISIBLE else View.GONE
    if (visibility != View.VISIBLE || options == null) return
    val target = options.onlyTarget
    text = if (target == null) context.getString(R.string.native_copy_choose_action) else {
        val label = context.nativeOutputLabels(options.devices)[options.devices.indexOf(target)]
        context.getString(R.string.native_copy_named_action, label)
    }
}

/** Only a tap on a named destination qualifies for the shortcut. Restoring a chooser never starts capture. */
internal class AdditionalOutputPicker(private val activity: Activity) {
    private var dialog: AlertDialog? = null
    private var shown: AdditionalOutputs? = null
    val showingPackage: String? get() = shown?.app?.packageName?.takeIf { dialog?.isShowing == true }

    fun choose(options: AdditionalOutputs, restorePicker: Boolean, choose: (NativeAppOutput, Boolean) -> Unit) {
        if (dialog != null || options.targets.isEmpty()) return
        if (!restorePicker) options.onlyTarget?.let { choose(it, true); return }
        shown = options
        val labels = activity.nativeOutputLabels(options.devices)
        val targetLabels = options.devices.mapIndexedNotNull { index, device -> labels[index].takeIf { device in options.targets } }
        val window = AlertDialog.Builder(activity)
            .setTitle(R.string.native_copy_picker_title)
            .setItems(targetLabels.toTypedArray()) { source, index ->
                if (dialog === source) choose(options.targets[index], false)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog = window
        window.setOnDismissListener { if (dialog === window) dialog = null }
        window.show()
    }

    fun update(options: AdditionalOutputs?) {
        if (dialog != null && options != shown) dismiss()
    }

    fun dismiss() {
        val window = dialog ?: return
        dialog = null
        window.dismiss()
    }
}
