package org.sonicroute.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.media.AudioDeviceInfo
import android.os.Build
import android.os.Bundle
import android.provider.Settings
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
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import org.sonicroute.core.AppCatalogEntry
import org.sonicroute.core.AppCatalogSnapshot
import org.sonicroute.core.AudioOutputSink
import org.sonicroute.core.Backend
import org.sonicroute.core.BackendStatus
import org.sonicroute.core.NativeSavedRoute
import org.sonicroute.platform.LauncherCatalogState
import org.sonicroute.platform.LocalMediaState
import org.sonicroute.platform.NativeAppOutput
import org.sonicroute.platform.NativeAppRoutingState
import org.sonicroute.platform.SonicRouteRuntime
import org.sonicroute.platform.SonicRouteRuntimeSnapshot

internal class NativeAppRouteDialog(private val activity: Activity, private val runtime: SonicRouteRuntime,
    private val openPermissions: () -> Unit) {
    private var session: RouteDialogSession? = null
    private var permissionDraft: Bundle? = null

    fun show(saved: Bundle? = null) {
        if (session != null) return
        val draft = saved ?: permissionDraft
        permissionDraft = null
        val opened = RouteDialogSession(activity, runtime, { selection ->
            permissionDraft = selection
            openPermissions()
        }, { session = null })
        session = opened
        opened.show(draft)
    }

    fun dismiss() { session?.dismiss() }
    fun saveState() = session?.saveState()
    fun render(snapshot: SonicRouteRuntimeSnapshot) { session?.render(snapshot) }
}

private class RouteDialogSession(private val activity: Activity, private val runtime: SonicRouteRuntime,
    private val openPermissions: (Bundle?) -> Unit, private val closed: () -> Unit) {
    private var dialog: AlertDialog? = null
    private lateinit var search: RouteAppSearch
    private val icons = InstalledAppIcons(activity)
    private lateinit var appPicker: View
    private lateinit var targetPicker: View
    private lateinit var chosenApp: Button
    private lateinit var outputs: LinearLayout
    private lateinit var outputHeading: TextView
    private lateinit var copyAction: Button
    private lateinit var status: TextView
    private lateinit var openPlayer: Button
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
    private var observedCatalog: AppCatalogSnapshot? = null
    private var observedRoute: NativeAppRoutingState? = null
    private var ignoredOutcome: NativeAppRoutingState? = null
    private var selectedOutputRemoved = false
    private var switchAfterRestore: NativeAppOutput? = null
    private var moreExpanded = false
    private var chooseCopyOutput = false
    private var savedRules = emptyList<NativeSavedRoute>()
    private val hasVendorSettings = listOf(Build.MANUFACTURER, Build.BRAND).any {
        it.lowercase() in setOf("xiaomi", "redmi", "poco")
    }

    fun show(saved: Bundle?) {
        val snapshot = runtime.currentSnapshot()
        val route = snapshot.nativeAppRoute
        observedRoute = route
        observedOutputs = snapshot.audio.outputs
        devices = runtime.nativeAppOutputs()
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
        chooseCopyOutput = !route.active && saved?.getBoolean("chooseCopyOutput") == true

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
        outputs = view.findViewById(R.id.route_output)
        outputHeading = view.findViewById(R.id.route_output_heading)
        copyAction = view.findViewById<Button>(R.id.route_copy).apply {
            setOnClickListener {
                if (runtime.currentSnapshot().nativeAppRoute.active) return@setOnClickListener
                val device = selectedOutput
                if (!chooseCopyOutput && device != null) startCopy(device)
                else {
                    chooseCopyOutput = !chooseCopyOutput
                    moreExpanded = false
                    render(runtime.currentSnapshot())
                }
            }
        }
        rebuildOutputs()
        status = view.findViewById(R.id.route_result)
        observedDevices = view.findViewById(R.id.route_observed)
        openPlayer = view.findViewById<Button>(R.id.route_open_player).apply {
            setOnClickListener {
                val active = runtime.currentSnapshot().nativeAppRoute
                val app = selectedApp ?: return@setOnClickListener
                if (active.phase != "waiting_playback" || active.packageName != app.packageName) return@setOnClickListener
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
        runtime.setAppPickerOpen(true)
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
                if (runtime.saveNativeRouteRule(app.packageName, app.uid, target, deviceName(target))) {
                    rules.setSelection(savedRules.indexOfFirst { it.packageName == app.packageName }.coerceAtLeast(0))
                } else Toast.makeText(activity, R.string.native_rule_unavailable, Toast.LENGTH_LONG).show()
            }
        }
        useRule.setOnClickListener {
            val selected = savedRules.getOrNull(rules.selectedItemPosition) ?: return@setOnClickListener
            if (!runtime.useNativeRouteRule(selected.packageName)) {
                Toast.makeText(activity, R.string.native_route_platform, Toast.LENGTH_SHORT).show()
            }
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
                setOnClickListener {
                    try { activity.startActivity(Intent(Settings.ACTION_SOUND_SETTINGS)) }
                    catch (_: ActivityNotFoundException) { Toast.makeText(activity, R.string.settings_unavailable, Toast.LENGTH_SHORT).show() }
                    catch (_: SecurityException) { Toast.makeText(activity, R.string.settings_unavailable, Toast.LENGTH_SHORT).show() }
                }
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
        icons.close()
        closed()
        runtime.setAppPickerOpen(false)
    }

    fun saveState(): Bundle? {
        if (dialog?.isShowing != true) return null
        return Bundle().apply {
            search.save(this)
            putString("app", appPackage)
            putInt("uid", appUid ?: -1)
            putBoolean("more", moreExpanded)
            putBoolean("chooseCopyOutput", chooseCopyOutput)
            putBoolean("ignoreOutcome", ignoredOutcome === runtime.currentSnapshot().nativeAppRoute)
            putBoolean("outputRemoved", selectedOutputRemoved)
            selectedOutput?.let { putInt("output", it.id); putInt("type", it.type); putString("address", it.address) }
        }
    }

    private fun changeApp(app: AppCatalogEntry?) {
        val snapshot = runtime.currentSnapshot()
        if (snapshot.nativeAppRoute.active) return
        selectedApp = app
        appPackage = app?.packageName
        appUid = app?.uid
        selectedOutput = null
        chooseCopyOutput = false
        selectedOutputRemoved = false
        ignoredOutcome = snapshot.nativeAppRoute
        render(snapshot)
        if (app != null) runtime.readNativeAppOutput(app) else runtime.cancelNativeAppOutputRead()
    }

    fun render(snapshot: SonicRouteRuntimeSnapshot) {
        val window = dialog?.takeIf { it.isShowing } ?: return
        val route = snapshot.nativeAppRoute
        val audio = snapshot.audio
        val nextOutput = switchAfterRestore
        if (nextOutput != null && !route.active) {
            switchAfterRestore = null
            if (route.phase == "restored" && route.packageName == appPackage) {
                selectOutput(nextOutput)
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
        val permissions = snapshot.permissions
        val systemDenied = route.reason == "platform_routing_permission_denied"
        val ready = !systemDenied && when (permissions.active) {
            Backend.STANDARD -> false
            Backend.SHIZUKU_SHELL, Backend.SHIZUKU_ROOT, Backend.DIRECT_ROOT -> permissions.backends[permissions.active]?.status == BackendStatus.READY
        }
        val choices = selectedApp != null && selectedOutput != null
        val relevant = route.packageName == appPackage && route !== ignoredOutcome
        val knownOutput = route.actualDeviceIds.distinct().singleOrNull().takeIf {
            relevant && !route.isLocalCopy && !chooseCopyOutput && route.phase != "restoring" && route.phase != "applying"
        }
        outputHeading.setText(if (chooseCopyOutput) R.string.native_copy_choose_output else R.string.native_route_output)
        val canTryCopy = !route.active && selectedApp != null && ready
        val routeDidNotSwitch = relevant && !route.isLocalCopy && route.phase in setOf("error", "released") &&
            selectedOutput != null && route.reason in setOf("target_readback_failed", "device_readback_unavailable",
                "policy_registration_refused", "platform_route_unavailable", "no_active_media")
        copyAction.visibility = if (canTryCopy && (chooseCopyOutput || moreExpanded || routeDidNotSwitch)) View.VISIBLE else View.GONE
        if (copyAction.visibility == View.VISIBLE) copyAction.text = when {
            chooseCopyOutput -> activity.getString(R.string.native_copy_back)
            selectedOutput == null -> activity.getString(R.string.native_copy_choose_action)
            else -> activity.getString(R.string.native_copy_action, deviceName(checkNotNull(selectedOutput)))
        }
        for (i in 0 until outputs.childCount) {
            (outputs.getChildAt(i) as RadioButton).apply {
                val device = tag as NativeAppOutput
                isEnabled = ready && selectedApp != null && (!route.active || route.phase == "verified")
                isChecked = device.id == knownOutput
            }
        }
        observedDevices.visibility = if (relevant && !route.isLocalCopy && route.targetId != 0 && route.originalDeviceIds.isNotEmpty()) View.VISIBLE else View.GONE
        if (observedDevices.visibility == View.VISIBLE) observedDevices.text = activity.getString(
            R.string.native_route_observed, route.targetId.toString(), route.originalDeviceIds.joinToString(),
            route.actualDeviceIds.joinToString().ifEmpty { "—" })
        permissionsAction.visibility = if (!ready && !route.active) View.VISIBLE else View.GONE
        val waitingApp = selectedApp?.takeIf { relevant && route.phase == "waiting_playback" }
        if (openPlayer.tag != waitingApp) {
            openPlayer.tag = waitingApp
            openPlayer.visibility = if (waitingApp == null ||
                activity.packageManager.getLaunchIntentForPackage(waitingApp.packageName) == null) View.GONE else View.VISIBLE
            if (waitingApp != null) openPlayer.text = activity.getString(R.string.native_route_open_player, waitingApp.label)
        }
        renderOptions(snapshot, ready, choices && !chooseCopyOutput && !(relevant && route.isLocalCopy))
        window.getButton(AlertDialog.BUTTON_POSITIVE).apply {
            visibility = if (route.active) View.VISIBLE else View.GONE
            setText(if (route.isLocalCopy) R.string.native_copy_stop else R.string.native_route_restore)
            isEnabled = route.phase != "restoring"
        }
        val message = message(snapshot, ready)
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
        val hasOptions = selectedApp != null && ready || choices || appPackage != null && hasVendorSettings || savedRules.isNotEmpty() || observedDevices.visibility == View.VISIBLE
        more.visibility = if (hasOptions) View.VISIBLE else View.GONE
        val expanded = hasOptions && moreExpanded
        if (more.tag != expanded) {
            more.tag = expanded
            more.setDisclosureExpanded(morePanel, expanded)
        }
    }

    private fun message(snapshot: SonicRouteRuntimeSnapshot, ready: Boolean): String {
        val route = snapshot.nativeAppRoute
        val relevant = route.active || route.packageName == appPackage && route !== ignoredOutcome
        val reason = route.reason.takeIf { relevant }
        val phase = route.phase.takeIf { relevant }
        if (chooseCopyOutput) return activity.getString(R.string.native_copy_hint)
        if (phase == "copy_verified") {
            val output = devices.singleOrNull { it.id == route.targetId }?.let(::deviceName)
            if (output == null) return activity.getString(R.string.native_route_no_target)
            val playing = activity.getString(R.string.native_copy_playing, output)
            return if (snapshot.permissions.active == Backend.DIRECT_ROOT)
                playing + "\n" + activity.getString(R.string.native_copy_root_lease) else playing
        }
        if (reason == "target_readback_failed") {
            val actual = route.actualDeviceIds.distinct().singleOrNull()
            val previous = route.originalDeviceIds.distinct().singleOrNull()
            val device = devices.singleOrNull { it.id == actual }
            if (device != null && actual == previous && actual != route.targetId)
                return activity.getString(R.string.native_route_output_unchanged, deviceName(device))
        }
        val text = when {
            phase == "copying" -> R.string.native_copy_starting
            phase == "waiting_playback" && route.isLocalCopy -> R.string.native_copy_waiting
            phase == "restoring" && route.isLocalCopy -> R.string.native_copy_stopping
            reason == "local_copy_stopped" -> R.string.native_copy_stopped
            reason == "copy_same_output" -> R.string.native_copy_same_output
            reason == "copy_source_changed" -> R.string.native_copy_source_changed
            reason == "copy_audio_interrupted" -> R.string.native_copy_interrupted
            reason == "source_capture_blocked" -> R.string.native_copy_source_blocked
            reason == "capture_access_denied" || reason == "capture_policy_unavailable" -> R.string.native_copy_access
            reason == "capture_silent" -> R.string.native_copy_silent
            reason == "copy_output_unverified" || reason == "copy_stream_failed" -> R.string.native_copy_failed
            phase == "waiting_playback" -> R.string.native_route_wait_playback
            phase == "applying" -> R.string.native_route_checking
            phase == "restoring" -> R.string.native_route_restoring
            selectedOutputRemoved -> R.string.route_choose_replacement
            phase == "verified" -> R.string.native_route_verified
            phase == "restored" -> R.string.native_route_restored
            reason == "already_on_output" -> R.string.native_route_already
            reason == "no_active_media" -> R.string.native_route_playback_missing
            reason in setOf("ambiguous_app_identity", "app_removed") -> R.string.native_route_ident
            reason in setOf("unverified_caller", "direct_peer_identity_unverified", "backend_connection_timed_out") -> R.string.native_route_root_identity
            reason == "target_disconnected" -> R.string.native_route_no_target
            reason == "policy_release_failed" -> R.string.native_route_release_failed
            reason == "direct_lease_expired" -> R.string.native_route_root_expired
            reason == "platform_routing_permission_denied" -> if (snapshot.permissions.active == Backend.SHIZUKU_SHELL)
                R.string.native_route_shell_permission else R.string.native_route_system_permission
            reason in setOf("device_readback_unavailable", "target_readback_failed") -> R.string.native_route_no_readback
            reason in setOf("policy_released_readback_changed", "release_readback_unavailable") -> R.string.native_route_changed
            reason == "routing_permission_required" -> R.string.native_route_needs_backend
            phase == "error" -> R.string.native_route_platform
            phase == "released" -> R.string.native_route_released
            snapshot.nativeRouteRules.armed != null -> R.string.native_rule_waiting
            snapshot.audio.catalogState == LauncherCatalogState.FAILED -> R.string.app_catalog_failed
            snapshot.audio.catalogState != LauncherCatalogState.READY -> R.string.app_catalog_loading
            appPackage != null && devices.isEmpty() -> R.string.audio_outputs_empty
            !ready && selectedApp != null -> R.string.native_route_needs_backend
            else -> return ""
        }
        return buildString {
            append(activity.getString(text))
            if (phase == "verified" && snapshot.permissions.active == Backend.DIRECT_ROOT) {
                append('\n')
                append(activity.getString(R.string.native_route_root_lease))
            }
        }
    }

    private fun rebuildOutputs() {
        outputs.removeAllViews()
        val names = devices.map(::deviceName)
        val counts = names.groupingBy { it }.eachCount()
        devices.forEachIndexed { index, device ->
            outputs.addView(RadioButton(activity).apply {
                val name = names[index]
                text = if (counts[name] == 1) name else activity.getString(R.string.native_route_target, name, device.id)
                minimumHeight = resources.getDimensionPixelSize(R.dimen.touch_min_height)
                tag = device
                setOnClickListener { selectOutput(device) }
            })
        }
    }

    private fun selectOutput(device: NativeAppOutput) {
        val app = selectedApp ?: return
        val snapshot = runtime.currentSnapshot()
        val route = snapshot.nativeAppRoute
        if (route.active && route.phase != "verified") return
        if (chooseCopyOutput) { startCopy(device); return }
        if (route.phase == "verified" && route.packageName == app.packageName && route.targetId == device.id) {
            render(snapshot)
            return
        }
        selectedOutput = device
        selectedOutputRemoved = false
        if (outputForSubmission() == null) return
        if (route.phase == "verified") {
            switchAfterRestore = device
            runtime.restoreLocalAppRoute()
        } else if (!runtime.routeLocalApp(app.packageName, app.uid, device)) {
            status.setText(R.string.native_route_ident)
            status.visibility = View.VISIBLE
        }
    }

    private fun startCopy(device: NativeAppOutput) {
        val app = selectedApp ?: return
        if (runtime.currentSnapshot().nativeAppRoute.active) return
        selectedOutput = device
        selectedOutputRemoved = false
        if (outputForSubmission() == null) return
        chooseCopyOutput = false
        moreExpanded = false
        if (!runtime.copyLocalAppAudio(app.packageName, app.uid, device)) {
            render(runtime.currentSnapshot())
            Toast.makeText(activity, R.string.native_copy_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun refreshOutputs() {
        val current = runtime.nativeAppOutputs()
        if (devices == current) return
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
        render(runtime.currentSnapshot())
        return selectedOutput?.takeIf { it.id == chosen.id && it.type == chosen.type && it.address == chosen.address }
    }

    private fun deviceName(device: NativeAppOutput): String = when (device.type) {
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> activity.getString(R.string.native_route_earpiece)
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> activity.getString(R.string.native_route_speaker)
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> activity.getString(R.string.native_route_wired)
        else -> device.name.ifBlank { activity.getString(R.string.native_route_external) }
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

internal fun Activity.appChoiceLabel(app: AppCatalogEntry): CharSequence {
    if (app.label.isBlank() || app.label == app.packageName) return app.packageName
    return SpannableStringBuilder(app.label).apply {
        append('\n')
        val start = length
        append(app.packageName)
        setSpan(RelativeSizeSpan(.84f), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        setSpan(ForegroundColorSpan(getColor(R.color.sonic_secondary)), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
}
