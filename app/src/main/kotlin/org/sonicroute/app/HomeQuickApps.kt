package org.sonicroute.app

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.FrameLayout
import android.widget.Toast
import org.sonicroute.core.AppCatalogEntry
import org.sonicroute.core.AppCatalogSnapshot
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
    private val manageActiveOutput: () -> Unit
) : AutoCloseable {
    private data class Entry(val pin: HomeQuickAppPin, val app: AppCatalogEntry?, val routable: Boolean)
    private data class Switch(val entry: Entry, val output: NativeAppOutput, val generation: Long)
    private data class Read(val entry: Entry, val generation: Long, val outputs: List<NativeAppOutput>)

    private val store = HomeQuickAppStore(activity)
    private val icons = InstalledAppIcons(activity)
    private val main = Handler(Looper.getMainLooper())
    private val panel = HomeQuickAppsPanel(activity, icons, ::openPicker, ::expand, ::selectOutput,
        ::setVolume, ::toggleMute, ::action, ::remove)
    private var entries = emptyList<Entry>()
    private var visible = false
    private var closed = false
    private var routeDialogOpen = false
    private var loadVersion = 0
    private var loading = false
    private var packagesRevision = -1L
    private var picker: InstalledAppPicker? = null
    private var pickerCatalog: AppCatalogSnapshot? = null
    private var pickerLoaded = false
    private var pinnedNames = emptySet<String>()
    private var restorePicker = saved?.getBundle("add")
    private var restoreExpansion = saved?.getString("expanded")
    private var outputsFor: List<AudioOutputSink>? = null
    private var outputs = emptyList<NativeAppOutput>()
    private var read: Read? = null
    private var switching: Switch? = null
    private var choosingCopy: String? = null
    private var revealAfterLoad: String? = null
    private var gainPackage = saved?.getString("gainPackage")
    private var gainTarget = saved?.getInt("gainTarget") ?: 0
    private var unmutedGain = saved?.getInt("unmutedGain", 100) ?: 100

    init { activity.findViewById<FrameLayout>(R.id.home_quick_apps_host).addView(panel) }

    fun save() = Bundle().apply {
        putString("expanded", panel.expandedPackage ?: restoreExpansion)
        putString("gainPackage", gainPackage)
        putInt("gainTarget", gainTarget)
        putInt("unmutedGain", unmutedGain)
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
            choosingCopy = null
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
        choosingCopy = null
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
                revealAfterLoad?.let(panel::reveal)
                revealAfterLoad = null
            }
        }
    }

    private fun openPicker() = openPicker("", 0)

    private fun openPicker(query: String, position: Int) {
        if (!visible || picker != null || routeDialogOpen) return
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

    private fun remove(name: String) {
        if (panel.expandedPackage == name) { panel.expandedPackage = null; expand(null) }
        editPins(name, adding = false) { store.remove(name) }
    }

    private fun expand(name: String?) {
        switching = null
        choosingCopy = null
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
            outputs = runtime.nativeAppOutputs()
        }
        rememberGain(route)
        val next = switching
        if (next != null && !route.active) {
            switching = null
            if (!routeDialogOpen && next.entry == expanded && route.packageName == next.entry.pin.packageName &&
                route.phase == "restored" && next.generation == snapshot.permissions.generation && next.output in outputs) {
                next.entry.app?.let { selectOutput(it, next.output) }
                return
            }
        }
        panel.render(entries.map { row(it, snapshot) }, outputs)
        if (!snapshot.nativeRouteReady()) read = null
        if (expanded?.app == null || !expanded.routable || route.active || !snapshot.nativeRouteReady() ||
            routeDialogOpen || picker != null) return
        val request = Read(expanded, snapshot.permissions.generation, outputs)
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

    private fun row(entry: Entry, snap: SonicRouteRuntimeSnapshot): HomeQuickAppRow {
        val pkg = entry.pin.packageName
        val app = entry.app
        val label = app?.label ?: entry.pin.label
        if (app == null) return HomeQuickAppRow(pkg, label, outputsEnabled = false, status = activity.getString(R.string.quick_app_unavailable))
        val route = snap.nativeAppRoute
        val own = route.takeIf { it.packageName == pkg }
        val gain = own?.takeIf { it.phase == "copy_verified" }?.copyGainPercent
        val ready = snap.nativeRouteReady()
        val otherActive = route.active && own == null
        val copyMode = choosingCopy == pkg && !route.active
        val defaultConfirmed = ready && own?.phase == "restored"
        val verified = when {
            !ready || own == null || copyMode || defaultConfirmed -> emptySet()
            own.phase == "copy_verified" -> setOf(own.targetId)
            !own.isLocalCopy && own.phase in setOf("observed", "verified", "released", "error") -> own.actualDeviceIds.toSet()
            else -> emptySet()
        }
        val base = HomeQuickAppRow(pkg, label, app, verifiedOutputIds = verified, defaultSelected = defaultConfirmed,
            outputsEnabled = false, volumePercent = gain, volumePending = own?.copyGainPending == true,
            volumeLabel = if (gain == null) null else activity.getString(R.string.home_quick_copy_volume))
        if (panel.expandedPackage != pkg) return base
        val status = when {
            !entry.routable -> activity.getString(R.string.quick_shared_identity)
            otherActive -> activity.getString(R.string.quick_other_route)
            copyMode -> activity.getString(R.string.native_copy_hint)
            else -> activity.nativeRouteStatus(own, snap.permissions.active, outputs)
                ?: when {
                    !ready && route.reason == "platform_routing_permission_denied" -> activity.nativeRouteStatus(route, snap.permissions.active, outputs)
                    !ready -> activity.getString(R.string.native_route_needs_backend)
                    outputs.isEmpty() -> activity.getString(R.string.audio_outputs_empty)
                    else -> null
                }
        }
        val actions = buildList {
            if (otherActive) add(R.string.quick_manage_active)
            else if (entry.routable && !ready) add(R.string.access_method)
            else if (ready && entry.routable && !route.active && outputs.size > 1)
                add(if (copyMode) R.string.native_copy_back else R.string.native_copy_choose_action)
            if (hasVendorAppVolumeSettings()) add(R.string.native_route_vendor_volume)
            add(R.string.quick_launch_app)
        }
        return base.copy(outputsEnabled = entry.routable && ready && (!route.active || own?.phase == "verified"),
            defaultEnabled = own?.active == true && own.phase != "restoring",
            status = status, actions = actions, choosingCopyOutput = copyMode)
    }

    private fun selectOutput(app: AppCatalogEntry, output: NativeAppOutput?) {
        if (!visible || panel.expandedPackage != app.packageName || routeDialogOpen) return
        val entry = entries.singleOrNull { it.app == app && it.routable } ?: return
        val snap = runtime.currentSnapshot()
        val route = snap.nativeAppRoute
        if (route.active && route.packageName != app.packageName) return
        if (output == null) {
            switching = null
            choosingCopy = null
            if (route.active && route.phase != "restoring") runtime.restoreLocalAppRoute()
            return
        }
        if (!snap.nativeRouteReady() || output !in runtime.nativeAppOutputs()) {
            outputsFor = null
            render(snap)
            return
        }
        if (route.active) {
            if (route.phase == "verified" && route.targetId != output.id) {
                switching = Switch(entry, output, snap.permissions.generation)
                runtime.restoreLocalAppRoute()
            }
            return
        }
        val copy = choosingCopy == app.packageName
        choosingCopy = null
        // Invalidate an observation queued on the UI thread before this explicit write.
        read = Read(entry, snap.permissions.generation, outputs)
        if (!runtime.routePinnedApp(entry.pin, app, output, copy)) toast(R.string.native_route_ident)
    }

    private fun action(app: AppCatalogEntry, id: Int) {
        if (!visible || panel.expandedPackage != app.packageName) return
        when (id) {
            R.string.access_method -> showAccess()
            R.string.quick_manage_active -> manageActiveOutput()
            R.string.native_route_vendor_volume -> activity.openVendorAppVolumeSettings()
            R.string.native_copy_back, R.string.native_copy_choose_action -> {
                choosingCopy = if (id == R.string.native_copy_back) null else app.packageName
                render(runtime.currentSnapshot())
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

    private fun rememberGain(route: NativeAppRoutingState) {
        val gain = route.copyGainPercent?.takeIf { route.phase == "copy_verified" } ?: return
        if (gainPackage != route.packageName || gainTarget != route.targetId) unmutedGain = 100
        gainPackage = route.packageName
        gainTarget = route.targetId
        if (gain > 0) unmutedGain = gain
    }

    private fun setVolume(app: AppCatalogEntry, percent: Int) {
        if (visible && !runtime.setLocalCopyGain(app.packageName, percent)) {
            render(runtime.currentSnapshot())
            toast(R.string.quick_gain_unavailable)
        }
    }

    private fun toggleMute(app: AppCatalogEntry) {
        val route = runtime.currentSnapshot().nativeAppRoute
        val current = route.copyGainPercent?.takeIf { route.packageName == app.packageName && route.phase == "copy_verified" } ?: return
        if (current > 0) unmutedGain = current
        setVolume(app, if (current > 0) 0 else unmutedGain)
    }

    private fun toast(message: Int) = Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()

    override fun close() {
        setVisible(false)
        closed = true
        icons.close()
        main.removeCallbacksAndMessages(null)
    }

    private companion object {
        // Edits remain ordered across Activity recreation. The worker retires after the last lookup.
        val worker = ThreadPoolExecutor(0, 1, 5, TimeUnit.SECONDS, LinkedBlockingQueue()) { task ->
            Thread(task, "SonicRoute-pinned-apps").apply { isDaemon = true }
        }
    }
}
