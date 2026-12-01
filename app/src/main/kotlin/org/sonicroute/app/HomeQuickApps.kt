package org.sonicroute.app

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.FrameLayout
import android.widget.Toast
import org.sonicroute.core.AppCatalogEntry
import org.sonicroute.core.AppCatalogSnapshot
import org.sonicroute.core.AudioOutputKind
import org.sonicroute.core.AudioOutputSink
import org.sonicroute.platform.HomeQuickAppPin
import org.sonicroute.platform.HomeQuickAppStore
import org.sonicroute.platform.LauncherCatalogState
import org.sonicroute.platform.NativeAppOutput
import org.sonicroute.platform.NativeAppRoutingState
import org.sonicroute.platform.SonicRouteRuntime
import org.sonicroute.platform.SonicRouteRuntimeSnapshot
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal class HomeQuickApps(
    private val activity: Activity,
    private val runtime: SonicRouteRuntime,
    saved: Bundle?,
    private val showAccess: () -> Unit,
    private val requestNotification: () -> Unit,
    private val manageActiveOutput: () -> Unit
) : AutoCloseable {
    private data class Entry(val pin: HomeQuickAppPin, val app: AppCatalogEntry?, val routable: Boolean)
    private data class Switch(val entry: Entry, val output: NativeAppOutput, val generation: Long)
    private data class CopySwitch(val entry: Entry, val targets: List<NativeAppOutput>, val generation: Long)
    private data class Read(val entry: Entry, val generation: Long, val outputs: List<NativeAppOutput>,
                            val systemOutputs: List<AudioOutputSink>, val playingSession: String?)

    private val store = HomeQuickAppStore(activity)
    private val icons = InstalledAppIcons(activity)
    private val main = Handler(Looper.getMainLooper())
    private val panel = HomeQuickAppsPanel(activity, icons, ::openPicker, ::expand, ::selectOutput,
        ::toggleCopyOutput, ::setVolume, ::toggleMute, ::action, ::confirmRemove)
    private var entries = emptyList<Entry>()
    private var visible = false
    private var closed = false
    private var routeDialogOpen = false
    private var loadVersion = 0
    private var loading = false
    private var packagesRevision = -1L
    private var picker: InstalledAppPicker? = null
    private var removeDialog: AlertDialog? = null
    private var removingPackage: String? = null
    private var pickerCatalog: AppCatalogSnapshot? = null
    private var pickerLoaded = false
    private var pinnedNames = emptySet<String>()
    private var restorePicker = saved?.getBundle("add")
    private var restoreExpansion = saved?.getString("expanded")
    private var restoreRemovePackage = saved?.getString("removePkg")
    private var outputsFor: List<AudioOutputSink>? = null
    private var outputs = emptyList<NativeAppOutput>()
    private var read: Read? = null
    private var switching: Switch? = null
    private var copySwitching: CopySwitch? = null
    private var revealAfterLoad: String? = null

    init { activity.findViewById<FrameLayout>(R.id.home_quick_apps_host).addView(panel) }

    fun save() = Bundle().apply {
        putString("expanded", panel.expandedPackage ?: restoreExpansion)
        val pendingRemove = removingPackage?.takeIf { removeDialog?.isShowing == true } ?: restoreRemovePackage
        if (pendingRemove != null) putString("removePkg", pendingRemove)
        val add = picker?.let { Bundle().apply { putString("query", it.query); putInt("position", it.position) } } ?: restorePicker
        if (add != null) putBundle("add", add)
    }

    fun setVisible(value: Boolean) {
        if (visible == value) return
        visible = value
        if (value) {
            packagesRevision = runtime.currentSnapshot().audio.installedAppsRevision
            reload()
            restorePicker?.let { draft -> restorePicker = null; openPicker(draft.getString("query").orEmpty(), draft.getInt("position")) }
        } else {
            loadVersion++
            switching = null
            copySwitching = null
            dismissRemoveDialog()
            val dialog = picker
            if (dialog != null) {
                closePicker(dialog)
                dialog.dialog.dismiss()
            }
            outputsFor = null
            read = null
            if (!routeDialogOpen) runtime.cancelNativeAppOutputRead()
        }
    }

    fun routeDialogChanged(open: Boolean) {
        routeDialogOpen = open
        switching = null
        copySwitching = null
        dismissRemoveDialog()
        read = null
        if (open) runtime.cancelNativeAppOutputRead()
        else if (visible) main.post { if (visible && !closed) render(runtime.currentSnapshot()) }
    }

    private fun reload() {
        loadVersion++
        if (!visible || loading) return
        val version = loadVersion
        loading = true
        worker.execute {
            val result = store.pins().map { pin ->
                val app = store.resolve(pin)
                Entry(pin, app, app != null && store.canRoute(app))
            }
            main.post {
                loading = false
                if (!visible || closed) return@post
                if (version != loadVersion) { reload(); return@post }
                entries = result
                val names = result.mapTo(mutableSetOf()) { it.pin.packageName }
                if (pinnedNames != names) {
                    pinnedNames = names
                    pickerCatalog = null
                }
                val expanded = restoreExpansion ?: panel.expandedPackage
                restoreExpansion = null
                panel.expandedPackage = expanded?.takeIf { name -> entries.any { it.pin.packageName == name } }
                render(runtime.currentSnapshot())
                val removePkg = restoreRemovePackage
                restoreRemovePackage = null
                if (removePkg != null) {
                    entries.singleOrNull { it.pin.packageName == removePkg }?.let { entry ->
                        confirmRemove(removePkg, entry.app?.label ?: entry.pin.label)
                    }
                }
                revealAfterLoad?.let(panel::reveal)
                revealAfterLoad = null
            }
        }
    }

    private fun openPicker() = openPicker("", 0)

    private fun openPicker(query: String, position: Int) {
        if (!visible || picker != null || routeDialogOpen) return
        dismissRemoveDialog()
        lateinit var window: InstalledAppPicker
        window = InstalledAppPicker(activity, R.string.home_quick_add_app, emptyList(), query, icons,
            selected = { app -> editPins(app.packageName, adding = true) { store.add(app) } },
            dismissed = { closePicker(window) })
        picker = window
        read = null
        runtime.cancelNativeAppOutputRead()
        window.setEmptyCatalogMessage(R.string.app_catalog_loading)
        window.show(position)
        runtime.setAppPickerOpen(window, true)
        updatePicker(runtime.currentSnapshot())
    }

    private fun closePicker(window: InstalledAppPicker) {
        if (picker !== window) return
        picker = null
        pickerCatalog = null
        pickerLoaded = false
        read = null
        runtime.setAppPickerOpen(window, false)
        if (visible && !closed) {
            panel.refreshIcons()
            render(runtime.currentSnapshot())
        }
    }

    private fun updatePicker(snapshot: SonicRouteRuntimeSnapshot) {
        val window = picker ?: return
        val audio = snapshot.audio
        window.setEmptyCatalogMessage(when (audio.catalogState) {
            LauncherCatalogState.READY -> R.string.quick_no_more_apps
            LauncherCatalogState.FAILED -> R.string.app_catalog_failed
            else -> R.string.app_catalog_loading
        })
        val loaded = audio.catalogState == LauncherCatalogState.READY
        if (pickerCatalog === audio.appCatalog && pickerLoaded == loaded) return
        pickerCatalog = audio.appCatalog
        pickerLoaded = loaded
        window.update(if (loaded) audio.appCatalog.entries.filterNot { it.isSelf || it.packageName in pinnedNames } else emptyList(),
            invalidateIcons = false)
    }

    private fun editPins(name: String, adding: Boolean, edit: () -> Boolean) {
        worker.execute {
            val ok = edit()
            main.post {
                if (closed) return@post
                if (ok && adding) revealAfterLoad = name
                if (!ok && visible) toast(R.string.native_route_ident)
                reload()
            }
        }
    }

    private fun confirmRemove(packageName: String, label: String) {
        if (!visible || closed || picker != null || routeDialogOpen || activity.isFinishing || activity.isDestroyed) return
        if (entries.none { it.pin.packageName == packageName }) return
        dismissRemoveDialog()
        val display = label.ifBlank { packageName }
        removingPackage = packageName
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.home_quick_remove_title)
            .setMessage(activity.getString(R.string.home_quick_remove_confirm_message, display))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.home_quick_remove_confirm_action) { _, _ ->
                remove(packageName)
            }
            .create()
        removeDialog = dialog
        dialog.setOnDismissListener {
            if (removeDialog === dialog) {
                removeDialog = null
                removingPackage = null
            }
        }
        dialog.show()
    }

    private fun dismissRemoveDialog() {
        val dialog = removeDialog
        removeDialog = null
        removingPackage = null
        dialog?.dismiss()
    }

    private fun remove(name: String) {
        if (panel.expandedPackage == name) { panel.expandedPackage = null; expand(null) }
        editPins(name, adding = false) { store.remove(name) }
    }

    private fun expand(name: String?) {
        switching = null
        copySwitching = null
        read = null
        if (name == null) outputsFor = null
        runtime.cancelNativeAppOutputRead()
        render(runtime.currentSnapshot())
    }

    fun render(snapshot: SonicRouteRuntimeSnapshot) {
        if (!visible || closed) return
        if (packagesRevision != snapshot.audio.installedAppsRevision) {
            packagesRevision = snapshot.audio.installedAppsRevision
            read = null
            icons.invalidate()
            panel.refreshIcons()
            reload()
        }
        updatePicker(snapshot)
        val expanded = entries.firstOrNull { it.pin.packageName == panel.expandedPackage }
        val route = snapshot.nativeAppRoute
        if ((expanded != null || route.active && route.packageName in pinnedNames) && outputsFor !== snapshot.audio.outputs) {
            outputsFor = snapshot.audio.outputs
            outputs = runtime.nativeAppOutputs().mediaFirst()
        }
        val nextExclusive = switching
        if (nextExclusive != null && !route.active) {
            switching = null
            if (!routeDialogOpen && nextExclusive.entry == expanded && route.packageName == nextExclusive.entry.pin.packageName &&
                (route.phase == "restored" || route.phase == "released") &&
                nextExclusive.generation == snapshot.permissions.generation && nextExclusive.output in outputs) {
                nextExclusive.entry.app?.let { selectOutput(it, nextExclusive.output) }
                return
            }
        }
        val nextCopy = copySwitching
        if (nextCopy != null && !route.active) {
            copySwitching = null
            if (!routeDialogOpen && nextCopy.entry == expanded && route.packageName == nextCopy.entry.pin.packageName &&
                (route.phase == "restored" || route.phase == "released") &&
                nextCopy.generation == snapshot.permissions.generation) {
                val validTargets = nextCopy.targets.filter { it in outputs }
                if (validTargets.isNotEmpty() && nextCopy.entry.app != null) {
                    startCopyOutputs(nextCopy.entry, nextCopy.entry.app, validTargets, snapshot)
                    return
                }
            }
        }
        panel.render(entries.map { row(it, snapshot) }, outputs)
        if (!snapshot.nativeRouteReady()) read = null
        if (expanded?.app == null || !expanded.routable || route.active || !snapshot.nativeRouteReady() ||
            routeDialogOpen || picker != null) return
        if (route.packageName == expanded.pin.packageName && route.canRecheckAfterRelease() && read != null) return
        val request = observation(expanded, snapshot)
        if (request == read) return
        read = request
        main.post {
            if (!visible || closed || read !== request || panel.expandedPackage != expanded.pin.packageName) return@post
            if (routeDialogOpen || picker != null || runtime.currentSnapshot().nativeAppRoute !== route) {
                read = null
                render(runtime.currentSnapshot())
            } else if (!runtime.readPinnedAppOutput(expanded.pin, expanded.app)) read = null
        }
    }

    private fun observation(entry: Entry, snapshot: SonicRouteRuntimeSnapshot) =
        Read(entry, snapshot.permissions.generation, outputs, snapshot.audio.outputs,
            snapshot.media.players.firstOrNull { it.playing && it.packageName == entry.pin.packageName }?.sessionKey)

    private fun row(entry: Entry, snap: SonicRouteRuntimeSnapshot): HomeQuickAppRow {
        val pkg = entry.pin.packageName
        val app = entry.app
        val label = app?.label ?: entry.pin.label
        if (app == null) return HomeQuickAppRow(pkg, label, outputsEnabled = false, status = activity.getString(R.string.quick_app_unavailable))
        val route = snap.nativeAppRoute
        val own = route.takeIf { it.packageName == pkg }
        val ready = snap.nativeRouteReady()
        val otherActive = route.active && own == null
        val confirmedCopy = own?.confirmedCopyTarget()?.takeIf { ready && own.actualDeviceIds.all { id -> outputs.any { it.id == id } } }
        val activeCopyIds = when {
            copySwitching?.entry == entry -> copySwitching?.targets?.map { it.id }.orEmpty()
            own?.isLocalCopy == true && own.active -> {
                if (own.phase == "copy_verified") own.actualDeviceIds
                else own.targetIds
            }
            else -> emptyList()
        }
        val verified = when {
            !ready -> emptyList()
            own?.isLocalCopy == true && own.phase == "copy_verified" -> own.originalDeviceIds
            else -> own?.confirmedAppOutputs().orEmpty()
        }
        val base = HomeQuickAppRow(
            packageName = pkg,
            label = label,
            app = app,
            verifiedOutputIds = verified,
            outputsEnabled = false,
            copySelectedIds = activeCopyIds,
            copyOutputsEnabled = false,
            copyTarget = confirmedCopy,
            copyTargetIds = if (confirmedCopy != null) own.actualDeviceIds else emptyList(),
            volumePercent = own?.copyGainPercent?.takeIf { confirmedCopy != null },
            volumePending = own?.copyGainPending == true
        )
        if (panel.expandedPackage != pkg) return base

        val confirmedOnTarget = own != null && (own.phase == "verified" || own.reason == "already_on_output") &&
            verified.singleOrNull() == own.targetId && outputs.any { it.id == own.targetId }
        val nextExclusive = switching
        val message = when {
            !entry.routable -> activity.getString(R.string.quick_shared_identity)
            otherActive -> activity.getString(R.string.quick_other_route)
            nextExclusive != null && own?.phase == "restoring" ->
                activity.getString(R.string.native_route_switch_to, activity.nativeOutputName(nextExclusive.output))
            copySwitching != null && own?.phase == "restoring" ->
                activity.getString(R.string.native_copy_starting)
            confirmedOnTarget -> null
            else -> activity.nativeRouteStatus(own, snap.permissions.active, outputs, copyVolumeVisible = base.volumePercent != null)
                ?: when {
                    !ready && route.reason == "platform_routing_permission_denied" -> activity.nativeRouteStatus(route, snap.permissions.active, outputs)
                    !ready -> activity.getString(R.string.native_route_needs_backend)
                    outputs.isEmpty() -> activity.getString(R.string.audio_outputs_empty)
                    else -> null
                }
        }
        val contextAction = when {
            otherActive -> R.string.quick_manage_active
            entry.routable && !ready -> R.string.access_method
            own?.canRecheckAfterRelease() == true -> R.string.native_route_recheck
            else -> null
        }
        val guide = entry.routable && ready && !route.active && (own == null || own.phase == "observed" ||
            own.reason == "already_on_output") && snap.audio.outputs.any { it.kind == AudioOutputKind.BLUETOOTH && it.isDefault }
        val status = if (guide) listOfNotNull(message, activity.getString(R.string.home_quick_default_bt_hint)).joinToString("\n") else message
        val stop = when {
            own?.active != true -> null
            own.isLocalCopy -> R.string.native_copy_stop
            own.phase == "applying" || own.phase == "waiting_playback" -> R.string.native_route_cancel
            else -> R.string.native_route_restore
        }
        val exclusiveEnabled = entry.routable && ready && (!route.active || own?.phase == "verified")
        val copyEnabled = entry.routable && ready && (!route.active || own?.isLocalCopy == true || own?.phase == "verified")
        return base.copy(
            outputsEnabled = exclusiveEnabled,
            copyOutputsEnabled = copyEnabled,
            showLaunchAction = true,
            showVendorVolume = hasVendorAppVolumeSettings(),
            stopLabel = stop,
            stopEnabled = stop != null && own?.phase != "restoring",
            status = status,
            contextAction = contextAction
        )
    }

    private fun selectOutput(app: AppCatalogEntry, output: NativeAppOutput?) {
        if (!visible || panel.expandedPackage != app.packageName || routeDialogOpen) return
        val entry = entries.singleOrNull { it.app == app && it.routable } ?: return
        val snap = runtime.currentSnapshot()
        val route = snap.nativeAppRoute
        if (route.active && route.packageName != app.packageName) return
        if (output == null) {
            switching = null
            copySwitching = null
            if (route.active && route.phase != "restoring") runtime.restoreLocalAppRoute()
            return
        }
        if (!snap.nativeRouteReady() || output !in runtime.nativeAppOutputs()) {
            outputsFor = null
            render(snap)
            toast(if (snap.nativeRouteReady()) R.string.native_route_no_target else R.string.native_route_needs_backend)
            return
        }
        copySwitching = null
        if (route.active) {
            if (route.phase == "verified" && route.targetId != output.id) {
                switching = Switch(entry, output, snap.permissions.generation)
                runtime.restoreLocalAppRoute()
            }
            return
        }
        // Invalidate an observation queued on the UI thread before this explicit write.
        read = observation(entry, snap)
        if (runtime.routePinnedApp(entry.pin, app, output, copy = false)) requestNotification()
        else toast(R.string.native_route_ident)
    }

    private fun toggleCopyOutput(app: AppCatalogEntry, device: NativeAppOutput) {
        if (!visible || panel.expandedPackage != app.packageName || routeDialogOpen || picker != null) return
        val entry = entries.singleOrNull { it.app == app && it.routable } ?: return
        val snap = runtime.currentSnapshot()
        val route = snap.nativeAppRoute
        if (route.active && route.packageName != app.packageName) return
        val physical = runtime.nativeAppOutputs().mediaFirst()
        if (!snap.nativeRouteReady() || device !in physical) {
            outputsFor = null
            render(snap)
            toast(if (snap.nativeRouteReady()) R.string.native_route_no_target else R.string.native_route_needs_backend)
            return
        }
        switching = null

        val currentSelected: List<NativeAppOutput> = when {
            copySwitching?.entry == entry -> copySwitching!!.targets.filter { it in physical }
            route.active && route.packageName == app.packageName && route.isLocalCopy ->
                route.targetIds.mapNotNull { id -> physical.firstOrNull { it.id == id } }
            else -> emptyList()
        }
        val alreadySelected = currentSelected.any { it.id == device.id }
        val nextTargets = if (alreadySelected) {
            currentSelected.filterNot { it.id == device.id }
        } else {
            val own = route.takeIf { it.packageName == app.packageName }
            val knownOriginals = when {
                own?.isLocalCopy == true && own.active -> own.originalDeviceIds
                !route.active && own != null -> own.confirmedAppOutputs()
                else -> emptyList()
            }
            if (device.id in knownOriginals) {
                toast(R.string.native_copy_same_output)
                return
            }
            (currentSelected + device).distinctBy { it.id }
        }

        if (nextTargets.isEmpty()) {
            copySwitching = null
            if (route.active && route.phase != "restoring") runtime.restoreLocalAppRoute()
            else render(snap)
            return
        }

        if (route.active) {
            copySwitching = CopySwitch(entry, nextTargets, snap.permissions.generation)
            if (route.phase != "restoring") runtime.restoreLocalAppRoute()
            else render(snap)
            return
        }
        startCopyOutputs(entry, app, nextTargets, snap)
    }

    private fun startCopyOutputs(entry: Entry, app: AppCatalogEntry, targets: List<NativeAppOutput>, snap: SonicRouteRuntimeSnapshot) {
        read = observation(entry, snap)
        if (runtime.routePinnedAppCopy(entry.pin, app, targets)) requestNotification()
        else toast(R.string.native_route_ident)
    }

    private fun action(app: AppCatalogEntry, id: Int) {
        if (!visible || panel.expandedPackage != app.packageName || routeDialogOpen) return
        when (id) {
            R.string.access_method -> showAccess()
            R.string.quick_manage_active -> manageActiveOutput()
            R.string.native_route_vendor_volume -> activity.openVendorAppVolumeSettings()
            R.string.native_route_recheck -> {
                val entry = entries.singleOrNull { it.app == app && it.routable } ?: return
                val snapshot = runtime.currentSnapshot()
                if (!snapshot.nativeRouteReady() || snapshot.nativeAppRoute.packageName != app.packageName ||
                    !snapshot.nativeAppRoute.canRecheckAfterRelease()) return
                read = observation(entry, snapshot)
                if (!runtime.readPinnedAppOutput(entry.pin, app)) toast(R.string.native_route_ident)
            }
            R.string.quick_launch_app -> {
                val pin = entries.singleOrNull { it.app == app }?.pin ?: return
                val revision = packagesRevision
                worker.execute {
                    val launch = store.resolve(pin)?.takeIf { it.uid == app.uid }?.let {
                        activity.packageManager.getLaunchIntentForPackage(it.packageName)
                    }
                    main.post {
                        if (!visible || closed || picker != null || routeDialogOpen || revision != packagesRevision ||
                            panel.expandedPackage != app.packageName || entries.none { it.pin == pin && it.app == app }) return@post
                        if (launch == null || runCatching { activity.startActivity(launch) }.isFailure) {
                            toast(R.string.quick_app_unavailable)
                            reload()
                        }
                    }
                }
            }
        }
    }

    private fun setVolume(target: LocalCopyTarget, percent: Int) {
        val route = runtime.currentSnapshot().nativeAppRoute
        if (visible && route.confirmedCopyTarget() == target && !runtime.setLocalCopyGain(target.packageName, percent)) {
            render(runtime.currentSnapshot())
            toast(R.string.quick_gain_unavailable)
        }
    }

    private fun toggleMute(target: LocalCopyTarget) {
        val route = runtime.currentSnapshot().nativeAppRoute
        val current = route.copyGainPercent?.takeIf { route.confirmedCopyTarget() == target } ?: return
        if (visible && !runtime.changeLocalCopyMute(target.packageName, target.deviceId, current)) {
            render(runtime.currentSnapshot())
            toast(R.string.quick_gain_unavailable)
        }
    }

    private fun toast(message: Int) = Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()

    override fun close() {
        setVisible(false)
        closed = true
        icons.close()
        main.removeCallbacksAndMessages(null)
    }

    internal companion object {
        // Edits remain ordered across Activity recreation. The worker retires after the last lookup.
        val worker = ThreadPoolExecutor(0, 1, 5, TimeUnit.SECONDS, LinkedBlockingQueue()) { task ->
            Thread(task, "SonicRoute-pinned-apps").apply { isDaemon = true }
        }
    }
}
