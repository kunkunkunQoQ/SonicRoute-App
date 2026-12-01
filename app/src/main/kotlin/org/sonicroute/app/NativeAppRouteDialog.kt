package org.sonicroute.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.os.Bundle
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import org.sonicroute.core.AppCatalogEntry
import org.sonicroute.core.AppCatalogSnapshot
import org.sonicroute.core.AudioOutputSink
import org.sonicroute.core.NativeSavedRoute
import org.sonicroute.platform.LauncherCatalogState
import org.sonicroute.platform.LocalMediaState
import org.sonicroute.platform.NativeAppOutput
import org.sonicroute.platform.NativeAppRoutingState
import org.sonicroute.platform.SonicRouteRuntime
import org.sonicroute.platform.SonicRouteRuntimeSnapshot

internal class NativeAppRouteDialog(private val activity: Activity, private val runtime: SonicRouteRuntime,
    private val visibilityChanged: (Boolean) -> Unit, private val openPermissions: () -> Unit,
    private val requestNotification: () -> Unit) {
    private var session: RouteDialogSession? = null
    private var permissionDraft: Bundle? = null

    fun show(saved: Bundle? = null) {
        if (session != null) return
        val draft = saved ?: permissionDraft
        permissionDraft = null
        val opened = RouteDialogSession(activity, runtime, { selection ->
            permissionDraft = selection
            openPermissions()
        }, requestNotification, { session = null; visibilityChanged(false) })
        session = opened
        visibilityChanged(true)
        opened.show(draft)
    }

    fun dismiss() { session?.dismiss() }
    fun saveState() = session?.saveState()
    fun render(snapshot: SonicRouteRuntimeSnapshot) { session?.render(snapshot) }
}

private class RouteDialogSession(private val activity: Activity, private val runtime: SonicRouteRuntime,
    private val openPermissions: (Bundle?) -> Unit, private val requestNotification: () -> Unit, private val closed: () -> Unit) {
    private var dialog: AlertDialog? = null
    private lateinit var search: RouteAppSearch
    private val icons = InstalledAppIcons(activity)
    private lateinit var appPicker: View
    private lateinit var targetPicker: View
    private lateinit var chosenApp: Button
    private lateinit var outputChoices: View
    private lateinit var outputs: LinearLayout
    private lateinit var copyAction: Button
    private lateinit var copyVolume: ConfirmedVolumeSlider<LocalCopyTarget>
    private lateinit var copyVolumeLabel: TextView
    private val additionalOutput = AdditionalOutputPicker(activity)
    private lateinit var status: TextView
    private lateinit var openPlayer: Button
    private lateinit var recheck: Button
    private lateinit var observedDevices: TextView
    private lateinit var permissionsAction: Button
    private lateinit var more: Button
    private lateinit var morePanel: View
    private lateinit var rules: Spinner
    private lateinit var ruleControls: View
    private lateinit var useRule: Button
    private lateinit var saveRule: Button
    private var appPackage: String? = null
    private var appUid: Int? = null
    private var selectedApp: AppCatalogEntry? = null
    private var selectedOutput: NativeAppOutput? = null
    private var devices = emptyList<NativeAppOutput>()
    private var observedOutputs: List<AudioOutputSink>? = null
    private var observedPlayer: String? = null
    private var observedGeneration = -1L
    private var readRestoredApp = false
    private var observedCatalog: AppCatalogSnapshot? = null
    private var observedRoute: NativeAppRoutingState? = null
    private var ignoredOutcome: NativeAppRoutingState? = null
    private var staleReadback: NativeAppRoutingState? = null
    private var selectedOutputRemoved = false
    private data class Switch(val app: AppCatalogEntry, val output: NativeAppOutput, val generation: Long)
    private var switchAfterRestore: Switch? = null
    private var moreExpanded = false
    private var restoreCopyFor: String? = null
    private var savedRules = emptyList<NativeSavedRoute>()
    private val hasVendorSettings = hasVendorAppVolumeSettings()

    fun show(saved: Bundle?) {
        val snapshot = runtime.currentSnapshot()
        val route = snapshot.nativeAppRoute
        observedRoute = route
        observedOutputs = snapshot.audio.outputs
        observedGeneration = snapshot.permissions.generation
        readRestoredApp = !route.active && saved?.getString("app") != null
        devices = runtime.nativeAppOutputs().mediaFirst()
        appPackage = if (route.active) route.packageName else saved?.getString("app")
        appUid = saved?.takeIf { it.getString("app") == appPackage }?.getInt("uid", -1)?.takeIf { it >= 0 }
        val rememberedId = saved?.getInt("output", 0) ?: 0
        val rememberedType = saved?.getInt("type")
        val rememberedAddress = saved?.getString("address")
        val sameApp = !route.active || saved?.getString("app") == route.packageName
        val restoreTarget = saved != null && sameApp && rememberedId != 0 && (!route.active || rememberedId == route.targetId)
        selectedOutputRemoved = sameApp && saved?.getBoolean("outputRemoved") == true
        selectedOutput = when {
            selectedOutputRemoved -> null
            restoreTarget -> devices.firstOrNull {
                it.id == rememberedId && it.type == rememberedType && it.address == rememberedAddress
            }
            route.active -> devices.firstOrNull { it.id == route.targetId }
            else -> null
        }
        if (selectedOutput == null && (restoreTarget || route.active)) selectedOutputRemoved = true
        ignoredOutcome = route.takeIf { !it.active && (saved == null || saved.getBoolean("ignoreOutcome")) }
        moreExpanded = saved?.getBoolean("more") == true
        restoreCopyFor = saved?.takeIf { it.getBoolean("chooseCopyOutput") }?.getString("app")

        val view = activity.layoutInflater.inflate(R.layout.native_app_route_dialog, null)
        appPicker = view.findViewById(R.id.route_app_picker)
        targetPicker = view.findViewById(R.id.route_target_picker)
        chosenApp = view.findViewById(R.id.route_selected_app)
        chosenApp.setOnClickListener { changeApp(null) }
        search = RouteAppSearch(activity, view, saved, icons) { requested ->
            val current = runtime.currentSnapshot().audio.appCatalog.entries.singleOrNull {
                !it.isSelf && it.packageName == requested.packageName && it.uid == requested.uid
            }
            if (current == null) Toast.makeText(activity, R.string.native_route_ident, Toast.LENGTH_SHORT).show()
            else changeApp(current)
        }
        outputChoices = view.findViewById(R.id.route_output_choices)
        outputs = view.findViewById(R.id.route_output)
        copyAction = view.findViewById<Button>(R.id.route_copy).apply {
            setOnClickListener {
                val options = tag as? AdditionalOutputs ?: return@setOnClickListener
                chooseAdditionalOutput(options, restorePicker = false)
            }
        }
        copyVolumeLabel = view.findViewById(R.id.route_copy_volume_label)
        copyVolume = ConfirmedVolumeSlider(view.findViewById(R.id.route_copy_volume_line), view.findViewById<SeekBar>(R.id.route_copy_volume),
            view.findViewById(R.id.route_copy_volume_value)) { owner, percent ->
            val current = runtime.currentSnapshot().nativeAppRoute
            if (dialog?.isShowing == true && current.confirmedCopyTarget() == owner && !runtime.setLocalCopyGain(owner.packageName, percent)) {
                Toast.makeText(activity, R.string.quick_gain_unavailable, Toast.LENGTH_SHORT).show()
                render(runtime.currentSnapshot())
            }
        }
        rebuildOutputs()
        status = view.findViewById(R.id.route_result)
        observedDevices = view.findViewById(R.id.route_observed)
        openPlayer = view.findViewById<Button>(R.id.route_open_player).apply {
            setOnClickListener {
                val active = runtime.currentSnapshot().nativeAppRoute
                val app = selectedApp ?: return@setOnClickListener
                if (active.packageName != app.packageName || active.phase != "waiting_playback" && active.reason != "no_active_media") return@setOnClickListener
                val launch = activity.packageManager.getLaunchIntentForPackage(app.packageName) ?: return@setOnClickListener
                try { activity.startActivity(launch) }
                catch (_: ActivityNotFoundException) { visibility = View.GONE }
                catch (_: SecurityException) { visibility = View.GONE }
            }
        }
        permissionsAction = view.findViewById<Button>(R.id.route_permissions).apply {
            setOnClickListener {
                val draft = saveState()
                dismiss()
                openPermissions(draft)
            }
        }
        recheck = view.findViewById<Button>(R.id.route_recheck).apply {
            setOnClickListener {
                val app = selectedApp ?: return@setOnClickListener
                val current = runtime.currentSnapshot()
                if (current.nativeRouteReady() && current.nativeAppRoute.packageName == app.packageName &&
                    current.nativeAppRoute.canRecheckAfterRelease()) {
                    selectedOutputRemoved = false
                    runtime.readNativeAppOutput(app)
                }
            }
        }
        bindOptions(view)

        val window = AlertDialog.Builder(activity).setTitle(R.string.audio_app_output).setView(view)
            .setPositiveButton(R.string.native_route_restore, null)
            .setNegativeButton(R.string.audio_close, null).create()
        dialog = window
        window.setOnDismissListener { finish(window) }
        window.show()
        window.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (runtime.currentSnapshot().nativeAppRoute.active) runtime.restoreLocalAppRoute()
        }
        runtime.setAppPickerOpen(this, true)
        render(runtime.currentSnapshot())
    }

    private fun bindOptions(view: View) {
        more = view.findViewById(R.id.route_more_options)
        morePanel = view.findViewById(R.id.route_more_panel)
        more.setOnClickListener {
            moreExpanded = !moreExpanded
            render(runtime.currentSnapshot())
        }
        rules = view.findViewById(R.id.route_rules_list)
        ruleControls = view.findViewById(R.id.route_rule_controls)
        useRule = view.findViewById(R.id.route_rule_use)
        saveRule = view.findViewById<Button>(R.id.route_rule_save).apply {
            setOnClickListener {
                val app = selectedApp ?: return@setOnClickListener
                val target = outputForSubmission() ?: return@setOnClickListener
                if (runtime.saveNativeRouteRule(app.packageName, app.uid, target, activity.nativeOutputName(target))) {
                    rules.setSelection(savedRules.indexOfFirst { it.packageName == app.packageName }.coerceAtLeast(0))
                } else Toast.makeText(activity, R.string.native_rule_unavailable, Toast.LENGTH_LONG).show()
            }
        }
        useRule.setOnClickListener {
            val selected = savedRules.getOrNull(rules.selectedItemPosition) ?: return@setOnClickListener
            if (!runtime.useNativeRouteRule(selected.packageName)) {
                Toast.makeText(activity, R.string.native_route_platform, Toast.LENGTH_SHORT).show()
            } else if (runtime.currentSnapshot().nativeRouteRules.armed == selected.packageName) requestNotification()
        }
        rules.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            override fun onItemSelected(parent: AdapterView<*>?, row: View?, position: Int, id: Long) {
                render(runtime.currentSnapshot())
            }
        }
        view.findViewById<Button>(R.id.route_rule_delete).setOnClickListener {
            savedRules.getOrNull(rules.selectedItemPosition)?.let { runtime.removeNativeRouteRule(it.packageName) }
        }
        if (hasVendorSettings) {
            view.findViewById<Button>(R.id.route_vendor_volume).apply {
                visibility = View.VISIBLE
                setOnClickListener { activity.openVendorAppVolumeSettings() }
            }
        }
    }

    fun dismiss() {
        val window = dialog ?: return
        window.setOnDismissListener(null)
        window.dismiss()
        // Activity recreation can open the next picker before a queued dialog callback runs.
        finish(window)
    }

    private fun finish(window: AlertDialog) {
        if (dialog !== window) return
        dialog = null
        switchAfterRestore = null
        runtime.cancelNativeAppOutputRead()
        search.dismiss()
        additionalOutput.dismiss()
        icons.close()
        runtime.setAppPickerOpen(this, false)
        closed()
    }

    fun saveState(): Bundle? {
        if (dialog?.isShowing != true) return null
        return Bundle().apply {
            search.save(this)
            putString("app", appPackage)
            putInt("uid", appUid ?: -1)
            putBoolean("more", moreExpanded)
            putBoolean("chooseCopyOutput", additionalOutput.showingPackage != null || restoreCopyFor != null)
            putBoolean("ignoreOutcome", ignoredOutcome === runtime.currentSnapshot().nativeAppRoute)
            putBoolean("outputRemoved", selectedOutputRemoved)
            selectedOutput?.let { putInt("output", it.id); putInt("type", it.type); putString("address", it.address) }
        }
    }

    private fun changeApp(app: AppCatalogEntry?) {
        val snapshot = runtime.currentSnapshot()
        if (snapshot.nativeAppRoute.active) return
        selectedApp = app
        restoreCopyFor = null
        readRestoredApp = false
        appPackage = app?.packageName
        appUid = app?.uid
        selectedOutput = null
        selectedOutputRemoved = false
        ignoredOutcome = snapshot.nativeAppRoute
        render(snapshot)
        if (app != null) runtime.readNativeAppOutput(app) else runtime.cancelNativeAppOutputRead()
    }

    fun render(snapshot: SonicRouteRuntimeSnapshot) {
        val window = dialog?.takeIf { it.isShowing } ?: return
        val route = snapshot.nativeAppRoute
        val audio = snapshot.audio
        val outputsChanged = observedOutputs !== audio.outputs && observedOutputs != audio.outputs
        val nextOutput = switchAfterRestore
        if (nextOutput != null && !route.active) {
            switchAfterRestore = null
            if (route.phase == "restored" && route.packageName == appPackage && selectedApp == nextOutput.app &&
                snapshot.permissions.generation == nextOutput.generation && snapshot.nativeRouteReady()) {
                selectOutput(nextOutput.output)
                return
            }
        }
        if (observedOutputs !== audio.outputs) {
            observedOutputs = audio.outputs
            refreshOutputs()
        }
        val switchedApp = route.active && appPackage != route.packageName
        val nextActiveTarget = route.active && (observedRoute?.active != true ||
            route.packageName != observedRoute?.packageName || route.targetId != observedRoute?.targetId)
        observedRoute = route
        if (switchedApp) {
            appPackage = route.packageName
            appUid = null
        }
        if (nextActiveTarget) {
            selectedOutput = devices.firstOrNull { it.id == route.targetId }
            selectedOutputRemoved = selectedOutput == null
        }
        if (observedCatalog !== audio.appCatalog || switchedApp) {
            observedCatalog = audio.appCatalog
            selectedApp = audio.appCatalog.entries.singleOrNull {
                !it.isSelf && it.packageName == appPackage && (appUid == null || it.uid == appUid)
            }
            if (selectedApp != null) appUid = selectedApp?.uid
            else if (appPackage != null && audio.catalogState == LauncherCatalogState.READY && !route.active) {
                appPackage = null
                appUid = null
                selectedOutput = null
                selectedOutputRemoved = false
                Toast.makeText(activity, R.string.native_route_ident, Toast.LENGTH_SHORT).show()
            }
        }
        val choosing = appPackage == null
        appPicker.visibility = if (choosing) View.VISIBLE else View.GONE
        targetPicker.visibility = if (choosing) View.GONE else View.VISIBLE
        search.update(audio.appCatalog, audio.catalogState, snapshot.media, choosing)
        val identity = selectedApp ?: appPackage
        if (!choosing && (chosenApp.tag != identity || chosenApp.isEnabled == route.active)) {
            val label = selectedApp?.label?.takeIf { it.isNotBlank() } ?: appPackage.orEmpty()
            chosenApp.tag = identity
            chosenApp.text = label
            chosenApp.isEnabled = !route.active
            chosenApp.contentDescription = if (route.active) label else activity.getString(R.string.audio_change_app) + " · " + label
            chosenApp.setTag(R.id.app_picker_list, null)
            chosenApp.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, if (route.active) 0 else R.drawable.ic_next, 0)
            selectedApp?.let { icons.bind(chosenApp, it) }
        }
        val ready = snapshot.nativeRouteReady()
        val playingSession = snapshot.media.players.firstOrNull { it.playing && it.packageName == appPackage }?.sessionKey
        val observationChanged = outputsChanged || playingSession != observedPlayer || observedGeneration != snapshot.permissions.generation
        observedPlayer = playingSession
        observedGeneration = snapshot.permissions.generation
        val app = selectedApp
        if (app != null && ready && !route.active && route.phase != "reading" && (readRestoredApp || observationChanged) &&
            !(route.packageName == app.packageName && route.canRecheckAfterRelease())) {
            readRestoredApp = false
            staleReadback = route
            status.post {
                val now = runtime.currentSnapshot()
                if (dialog === window && window.isShowing && selectedApp == app && now.nativeAppRoute === route &&
                    now.permissions.generation == snapshot.permissions.generation && now.nativeRouteReady()) runtime.readNativeAppOutput(app)
            }
        }
        val choices = selectedApp != null && selectedOutput != null
        val relevant = route.packageName == appPackage && route !== ignoredOutcome
        val known = if (ready && relevant) route.confirmedAppOutputs() else emptyList()
        val additional = additionalChoices(snapshot)
        copyAction.bindAdditionalOutputs(additional)
        additionalOutput.update(additional)
        if (restoreCopyFor != null && audio.catalogState == LauncherCatalogState.READY) {
            val restore = restoreCopyFor == appPackage
            restoreCopyFor = null
            if (restore && additional != null) chooseAdditionalOutput(additional, restorePicker = true)
        }
        val copy = route.confirmedCopyTarget()?.takeIf { ready && relevant && devices.any { device -> device.id == it.deviceId } }
        val gain = route.copyGainPercent?.takeIf { copy != null }
        outputChoices.visibility = if (gain == null) View.VISIBLE else View.GONE
        val label = activity.getString(R.string.home_quick_copy_volume)
        val outputName = copy?.let { current -> devices.singleOrNull { it.id == current.deviceId }?.let(activity::nativeOutputName) }
        val volumeLabel = if (outputName == null) label else activity.getString(R.string.home_quick_volume_named, label, outputName)
        if (copyVolumeLabel.text.toString() != volumeLabel) copyVolumeLabel.text = volumeLabel
        copyVolume.bind(copy?.takeIf { gain != null }, volumeLabel, gain, pending = route.copyGainPending)
        for (i in 0 until outputs.childCount) {
            (outputs.getChildAt(i) as RadioButton).apply {
                val device = tag as NativeAppOutput
                isEnabled = ready && selectedApp != null && (!route.active || route.phase == "verified")
                isChecked = device.id in known
            }
        }
        observedDevices.visibility = if (relevant && !route.isLocalCopy && route.targetId != 0 && route.originalDeviceIds.isNotEmpty()) View.VISIBLE else View.GONE
        if (observedDevices.visibility == View.VISIBLE) observedDevices.text = activity.getString(
            R.string.native_route_observed, route.targetId.toString(), route.originalDeviceIds.joinToString(),
            route.actualDeviceIds.joinToString().ifEmpty { "—" })
        permissionsAction.visibility = if (!ready && !route.active) View.VISIBLE else View.GONE
        recheck.visibility = if (ready && relevant && selectedApp != null && route.canRecheckAfterRelease()) View.VISIBLE else View.GONE
        val waitingApp = selectedApp?.takeIf { relevant && (route.phase == "waiting_playback" || route.reason == "no_active_media") }
        if (openPlayer.tag != waitingApp) {
            openPlayer.tag = waitingApp
            openPlayer.visibility = if (waitingApp == null ||
                activity.packageManager.getLaunchIntentForPackage(waitingApp.packageName) == null) View.GONE else View.VISIBLE
            if (waitingApp != null) openPlayer.text = activity.getString(R.string.native_route_open_player, waitingApp.label)
        }
        renderOptions(snapshot, ready, choices && !(relevant && route.isLocalCopy))
        window.getButton(AlertDialog.BUTTON_POSITIVE).apply {
            visibility = if (route.active) View.VISIBLE else View.GONE
            setText(when {
                route.isLocalCopy -> R.string.native_copy_stop
                route.phase == "waiting_playback" || route.phase == "applying" -> R.string.native_route_cancel
                else -> R.string.native_route_restore
            })
            isEnabled = route.phase != "restoring"
        }
        val message = message(snapshot, ready, copyVolumeVisible = gain != null).ifEmpty {
            if (additional?.targets?.isEmpty() == true) activity.getString(R.string.native_copy_connect_output) else ""
        }
        if (status.text.toString() != message) status.text = message
        status.visibility = if (message.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun renderOptions(snapshot: SonicRouteRuntimeSnapshot, ready: Boolean, choices: Boolean) {
        val preference = snapshot.nativeRouteRules
        if (savedRules != preference.saved) {
            val previous = savedRules.getOrNull(rules.selectedItemPosition)?.packageName
            savedRules = preference.saved
            rules.adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_item,
                savedRules.map { it.appLabel + " (" + it.packageName + ") → " + it.outputLabel }).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            rules.setSelection(savedRules.indexOfFirst { it.packageName == (preference.armed ?: previous) }.coerceAtLeast(0))
        }
        ruleControls.visibility = if (savedRules.isEmpty()) View.GONE else View.VISIBLE
        val selected = savedRules.getOrNull(rules.selectedItemPosition)?.packageName
        val watching = selected != null && selected == preference.armed
        useRule.setText(if (watching) R.string.native_rule_pause else R.string.native_rule_use)
        useRule.isEnabled = watching || ready && !snapshot.nativeAppRoute.active && selected != null
        saveRule.visibility = if (choices) View.VISIBLE else View.GONE
        val hasOptions = choices || appPackage != null && hasVendorSettings ||
            savedRules.isNotEmpty() || observedDevices.visibility == View.VISIBLE
        more.visibility = if (hasOptions) View.VISIBLE else View.GONE
        val expanded = hasOptions && moreExpanded
        if (more.tag != expanded) {
            more.tag = expanded
            more.setDisclosureExpanded(morePanel, expanded)
        }
    }

    private fun message(snapshot: SonicRouteRuntimeSnapshot, ready: Boolean, copyVolumeVisible: Boolean): String {
        val route = snapshot.nativeAppRoute
        switchAfterRestore?.takeIf { route.phase == "restoring" }?.let {
            return activity.getString(R.string.native_route_switch_to, activity.nativeOutputName(it.output))
        }
        val relevant = route.active || route.packageName == appPackage && route !== ignoredOutcome
        val outcome = activity.nativeRouteStatus(route.takeIf { relevant }, snapshot.permissions.active, devices, selectedOutputRemoved, copyVolumeVisible)
        if (outcome != null) return outcome
        val hint = when {
            snapshot.nativeRouteRules.armed != null -> R.string.native_rule_waiting
            snapshot.audio.catalogState == LauncherCatalogState.FAILED -> R.string.app_catalog_failed
            snapshot.audio.catalogState != LauncherCatalogState.READY -> R.string.app_catalog_loading
            appPackage != null && devices.isEmpty() -> R.string.audio_outputs_empty
            !ready && selectedApp != null -> R.string.native_route_needs_backend
            else -> return ""
        }
        return activity.getString(hint)
    }

    private fun rebuildOutputs() {
        outputs.removeAllViews()
        val names = activity.nativeOutputLabels(devices)
        devices.forEachIndexed { index, device ->
            outputs.addView(RadioButton(activity).apply {
                text = names[index]
                minimumHeight = resources.getDimensionPixelSize(R.dimen.touch_min_height)
                tag = device
                setOnClickListener { selectOutput(device) }
            })
        }
    }

    private fun selectOutput(device: NativeAppOutput) {
        if (additionalOutput.showingPackage != null) return
        val app = selectedApp ?: return
        val snapshot = runtime.currentSnapshot()
        val route = snapshot.nativeAppRoute
        if (!snapshot.nativeRouteReady() || route.active && (route.phase != "verified" || route.packageName != app.packageName)) {
            render(snapshot)
            return
        }
        if (route.phase == "verified" && route.packageName == app.packageName && route.targetId == device.id) {
            render(snapshot)
            return
        }
        selectedOutput = device
        selectedOutputRemoved = false
        val target = outputForSubmission() ?: return
        if (route.phase == "verified") {
            switchAfterRestore = Switch(app, target, snapshot.permissions.generation)
            runtime.restoreLocalAppRoute()
        } else if (!runtime.routeLocalApp(app.packageName, app.uid, target)) {
            status.setText(R.string.native_route_ident)
            status.visibility = View.VISIBLE
        } else requestNotification()
    }

    private fun additionalChoices(snapshot: SonicRouteRuntimeSnapshot): AdditionalOutputs? {
        val session = snapshot.media.players.firstOrNull { it.playing && it.packageName == appPackage }?.sessionKey
        return snapshot.additionalOutputs(selectedApp, devices, useReadback = snapshot.nativeAppRoute !== ignoredOutcome &&
            snapshot.nativeAppRoute !== staleReadback && observedOutputs == snapshot.audio.outputs &&
            observedGeneration == snapshot.permissions.generation && observedPlayer == session)
    }

    private fun chooseAdditionalOutput(displayed: AdditionalOutputs, restorePicker: Boolean) {
        val app = selectedApp ?: return
        val snapshot = runtime.currentSnapshot()
        val options = additionalChoices(snapshot) ?: return
        if (options != displayed) { render(snapshot); return }
        additionalOutput.choose(options, restorePicker) { device, shortcut ->
            if (dialog?.isShowing != true || selectedApp != app) return@choose
            refreshOutputs()
            val now = runtime.currentSnapshot()
            if (additionalChoices(now)?.stillAllows(device, options, shortcut) != true) {
                render(now)
                if (device !in devices) Toast.makeText(activity, R.string.native_route_no_target, Toast.LENGTH_SHORT).show()
                return@choose
            }
            selectedOutput = device
            selectedOutputRemoved = false
            moreExpanded = false
            if (!runtime.copyLocalAppAudio(app.packageName, app.uid, device)) {
                render(runtime.currentSnapshot())
                Toast.makeText(activity, R.string.native_copy_failed, Toast.LENGTH_SHORT).show()
            } else requestNotification()
        }
    }

    private fun refreshOutputs() {
        val current = runtime.nativeAppOutputs().mediaFirst()
        if (devices == current) return
        staleReadback = runtime.currentSnapshot().nativeAppRoute
        selectedOutput?.let { old ->
            selectedOutput = current.firstOrNull { it.id == old.id && it.type == old.type && it.address == old.address }
            if (selectedOutput == null) selectedOutputRemoved = true
        }
        devices = current
        rebuildOutputs()
    }

    private fun outputForSubmission(): NativeAppOutput? {
        val chosen = selectedOutput ?: return null
        refreshOutputs()
        selectedOutput = devices.singleOrNull { it.id == chosen.id && it.type == chosen.type && it.address == chosen.address }
        selectedOutputRemoved = selectedOutput == null
        render(runtime.currentSnapshot())
        return selectedOutput
    }


}

/** Direct matches use the existing catalog. The full list recycles rows when the user opens it. */
private class RouteAppSearch(private val activity: Activity, view: View, saved: Bundle?, private val icons: InstalledAppIcons,
    private val choose: (AppCatalogEntry) -> Unit) {
    private val input = view.findViewById<EditText>(R.id.route_app_search)
    private val clear = view.findViewById<View>(R.id.route_search_clear)
    private val results = view.findViewById<LinearLayout>(R.id.route_app_results)
    private val empty = view.findViewById<TextView>(R.id.route_search_empty)
    private val browse = view.findViewById<Button>(R.id.route_browse_apps)
    private var catalog: AppCatalogSnapshot? = null
    private var media: LocalMediaState? = null
    private var catalogState = LauncherCatalogState.IDLE
    private var apps = emptyList<AppCatalogEntry>()
    private var playingPackages = emptyList<String>()
    private var matches = emptyList<AppCatalogEntry>()
    private var choosing = false
    private var list: InstalledAppPicker? = null
    private var restoreList = saved?.getInt("browsePosition", -1) ?: -1
    private var restoreQuery = saved?.getString("browseQuery")

    init {
        input.setText(saved?.getString("query").orEmpty())
        clear.setOnClickListener { input.text.clear() }
        browse.setOnClickListener { showList() }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) { if (choosing) filter() }
        })
        input.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_SEARCH) return@setOnEditorActionListener false
            hideKeyboard()
            if (input.text.isNotBlank() && matches.size == 1) choose(matches.single())
            else if (matches.size > INLINE_LIMIT || input.text.isBlank()) showList()
            true
        }
    }

    fun update(current: AppCatalogSnapshot, state: LauncherCatalogState, players: LocalMediaState, show: Boolean) {
        if (!show) {
            if (choosing) dismiss()
            choosing = false
            return
        }
        var changed = !choosing || state != catalogState
        choosing = true
        catalogState = state
        if (current !== catalog) {
            catalog = current
            apps = current.entries.filterNot { it.isSelf }
            icons.invalidate()
            list?.update(apps)
            changed = true
        }
        if (players !== media) {
            media = players
            val packages = players.players.filter { it.playing }.map { it.packageName }.distinct()
            if (packages != playingPackages) {
                playingPackages = packages
                changed = true
            }
        }
        if (changed) filter()
        if (restoreList >= 0 && state == LauncherCatalogState.READY) {
            val position = restoreList
            restoreList = -1
            showList(position)
        }
    }

    private fun filter() {
        val query = input.text.toString().trim()
        clear.visibility = if (input.text.isNotEmpty()) View.VISIBLE else View.GONE
        matches = apps.matchingApps(query)
        val inline = if (query.isBlank()) playingPackages.mapNotNull { pkg -> apps.singleOrNull { it.packageName == pkg } }
            .take(INLINE_LIMIT) else matches.take(INLINE_LIMIT)
        results.removeAllViews()
        for (app in inline) {
            val row = activity.rowButton().apply {
                text = activity.appChoiceLabel(app)
                icons.bind(this, app)
                setOnClickListener { hideKeyboard(); choose(app) }
            }
            results.addView(row)
        }
        empty.setText(if (query.isEmpty()) R.string.audio_catalog_empty else R.string.route_search_empty)
        empty.visibility = if (catalogState == LauncherCatalogState.READY && matches.isEmpty()) View.VISIBLE else View.GONE
        browse.text = if (query.isEmpty()) activity.getString(R.string.audio_browse_apps)
            else activity.getString(R.string.audio_all_matches, matches.size)
        browse.visibility = if (matches.isNotEmpty() && (query.isBlank() || matches.size > INLINE_LIMIT)) View.VISIBLE else View.GONE
    }

    private fun showList(position: Int = 0) {
        if (matches.isEmpty() || list != null || !choosing) return
        hideKeyboard()
        val picker = InstalledAppPicker(activity, R.string.native_route_app, apps, restoreQuery ?: input.text.toString(), icons,
            selected = choose, dismissed = { list = null })
        restoreQuery = null
        list = picker
        picker.show(position)
    }

    private fun hideKeyboard() {
        activity.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(input.windowToken, 0)
    }

    fun save(state: Bundle) {
        state.putString("query", input.text.toString())
        list?.takeIf { it.dialog.isShowing }?.let {
            state.putInt("browsePosition", it.position)
            state.putString("browseQuery", it.query)
        }
    }

    fun dismiss() {
        list?.dialog?.dismiss()
        list = null
    }

    private companion object { const val INLINE_LIMIT = 3 }
}

internal fun Context.appChoiceLabel(app: AppCatalogEntry): CharSequence {
    if (app.label.isBlank() || app.label == app.packageName) return app.packageName
    return SpannableStringBuilder(app.label).apply {
        append('\n')
        val start = length
        append(app.packageName)
        setSpan(RelativeSizeSpan(.84f), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        setSpan(ForegroundColorSpan(getColor(R.color.sonic_secondary)), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
}
