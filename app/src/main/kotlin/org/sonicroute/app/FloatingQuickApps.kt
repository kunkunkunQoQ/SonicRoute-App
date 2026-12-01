package org.sonicroute.app

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.sonicroute.core.AppCatalogEntry
import org.sonicroute.core.AudioOutputSink
import org.sonicroute.platform.HomeQuickAppPin
import org.sonicroute.platform.HomeQuickAppStore
import org.sonicroute.platform.NativeAppOutput
import org.sonicroute.platform.SonicRouteRuntime
import org.sonicroute.platform.SonicRouteRuntimeSnapshot

/**
 * Compact quick-apps controller embedded inside the floating Audio tab.
 * Reuses HomeQuickAppStore, InstalledAppIcons, NativeRoutePresentation and SonicRouteRuntime's
 * native app routing / simultaneous copy commands, with uniform equal-size device buttons and
 * long-press-to-launch instead of add-app / access-method buttons.
 */
internal class FloatingQuickApps(
    private val context: Context,
    private val runtime: SonicRouteRuntime,
    private val list: LinearLayout,
    private val empty: TextView,
    private val onCollapse: () -> Unit
) : AutoCloseable {
    private data class Entry(val pin: HomeQuickAppPin, val app: AppCatalogEntry?, val routable: Boolean)
    private data class Switch(val entry: Entry, val output: NativeAppOutput, val generation: Long)
    private data class CopySwitch(val entry: Entry, val targets: List<NativeAppOutput>, val generation: Long)
    private data class Read(
        val entry: Entry,
        val generation: Long,
        val outputs: List<NativeAppOutput>,
        val systemOutputs: List<AudioOutputSink>,
        val playingSession: String?
    )
    private data class RowModel(
        val packageName: String,
        val label: String,
        val app: AppCatalogEntry?,
        val subtitle: String?,
        val subtitleAccent: Boolean,
        val verifiedOutputIds: List<Int>,
        val outputsEnabled: Boolean,
        val copySelectedIds: List<Int>,
        val copyOutputsEnabled: Boolean,
        val stopLabel: Int?,
        val stopEnabled: Boolean,
        val showRecheck: Boolean,
        val status: String?
    )

    private val store = HomeQuickAppStore(context)
    private val icons = InstalledAppIcons(context, iconSizeDp = 24)
    private val main = Handler(Looper.getMainLooper())
    private val items = linkedMapOf<String, Item>()
    private var entries = emptyList<Entry>()
    private var pinnedNames = emptySet<String>()
    private var outputsFor: List<AudioOutputSink>? = null
    private var outputs = emptyList<NativeAppOutput>()
    private var choices = emptyList<Pair<NativeAppOutput, String>>()
    private var expandedPackage: String? = null
    private var read: Read? = null
    private var switching: Switch? = null
    private var copySwitching: CopySwitch? = null
    private var packagesRevision = -1L
    private var loadVersion = 0
    private var loading = false
    private var active = false
    private var closed = false
    private var watchingPins = false

    private val pinsChanged = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        if (active && !closed) main.post { if (active && !closed) reload() }
    }

    fun setActive(value: Boolean) {
        if (closed || active == value) return
        active = value
        if (value) {
            if (!watchingPins) {
                store.registerOnChange(pinsChanged)
                watchingPins = true
            }
            packagesRevision = runtime.currentSnapshot().audio.installedAppsRevision
            reload()
        } else {
            if (watchingPins) {
                store.unregisterOnChange(pinsChanged)
                watchingPins = false
            }
            loadVersion++
            switching = null
            copySwitching = null
            outputsFor = null
            read = null
        }
    }

    private fun reload() {
        loadVersion++
        if (!active || closed || loading) return
        val version = loadVersion
        loading = true
        HomeQuickApps.worker.execute {
            val result = store.pins().map { pin ->
                val app = store.resolve(pin)
                Entry(pin, app, app != null && store.canRoute(app))
            }
            main.post {
                loading = false
                if (!active || closed) return@post
                if (version != loadVersion) { reload(); return@post }
                entries = result
                pinnedNames = result.mapTo(mutableSetOf()) { it.pin.packageName }
                expandedPackage = expandedPackage?.takeIf { name -> entries.any { it.pin.packageName == name } }
                render(runtime.currentSnapshot())
            }
        }
    }

    fun render(snap: SonicRouteRuntimeSnapshot) {
        if (!active || closed) return
        if (packagesRevision != snap.audio.installedAppsRevision) {
            packagesRevision = snap.audio.installedAppsRevision
            read = null
            icons.invalidate()
            reload()
        }
        val expanded = entries.firstOrNull { it.pin.packageName == expandedPackage }
        val route = snap.nativeAppRoute
        val needOutputs = expanded != null || (route.active && route.packageName in pinnedNames)
        var devicesChanged = false
        if (needOutputs && (outputsFor !== snap.audio.outputs || outputs.isEmpty())) {
            val next = runtime.nativeAppOutputs().mediaFirst()
            outputsFor = snap.audio.outputs
            if (next != outputs) {
                outputs = next
                choices = next.zip(context.nativeOutputLabels(next))
                devicesChanged = true
            }
        }

        val nextExclusive = switching
        if (nextExclusive != null && !route.active) {
            switching = null
            if (nextExclusive.entry == expanded && route.packageName == nextExclusive.entry.pin.packageName &&
                (route.phase == "restored" || route.phase == "released") &&
                nextExclusive.generation == snap.permissions.generation && nextExclusive.output in outputs) {
                nextExclusive.entry.app?.let { selectOutput(it, nextExclusive.output) }
                return
            }
        }
        val nextCopy = copySwitching
        if (nextCopy != null && !route.active) {
            copySwitching = null
            if (nextCopy.entry == expanded && route.packageName == nextCopy.entry.pin.packageName &&
                (route.phase == "restored" || route.phase == "released") &&
                nextCopy.generation == snap.permissions.generation) {
                val validTargets = nextCopy.targets.filter { it in outputs }
                if (validTargets.isNotEmpty() && nextCopy.entry.app != null) {
                    startCopyOutputs(nextCopy.entry, nextCopy.entry.app, validTargets, snap)
                    return
                }
            }
        }

        val models = entries.map { buildRow(it, snap) }
        syncRows(models, devicesChanged)

        if (!snap.nativeRouteReady()) read = null
        if (expanded?.app == null || !expanded.routable || route.active || !snap.nativeRouteReady()) return
        if (route.packageName == expanded.pin.packageName && route.canRecheckAfterRelease() && read != null) return
        val request = observation(expanded, snap)
        if (request == read) return
        read = request
        main.post {
            if (!active || closed || read !== request || expandedPackage != expanded.pin.packageName) return@post
            if (runtime.currentSnapshot().nativeAppRoute !== route) {
                read = null
                render(runtime.currentSnapshot())
            } else if (!runtime.readPinnedAppOutput(expanded.pin, expanded.app)) {
                read = null
            }
        }
    }

    private fun syncRows(models: List<RowModel>, devicesChanged: Boolean) {
        val keep = models.mapTo(HashSet()) { it.packageName }
        for (name in items.keys - keep) {
            if (expandedPackage == name) expandedPackage = null
            items.remove(name)?.let { list.removeView(it.root) }
        }
        models.forEachIndexed { index, model ->
            val item = items.getOrPut(model.packageName) { Item(model.packageName) }
            if (list.getChildAt(index) !== item.root) {
                if (item.root.parent === list) list.removeView(item.root)
                list.addView(item.root, index)
            }
            item.bind(model, devicesChanged)
        }
        empty.visibility = if (models.isEmpty()) View.VISIBLE else View.GONE
        list.visibility = if (models.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun observation(entry: Entry, snap: SonicRouteRuntimeSnapshot) =
        Read(
            entry, snap.permissions.generation, outputs, snap.audio.outputs,
            snap.media.players.firstOrNull { it.playing && it.packageName == entry.pin.packageName }?.sessionKey
        )

    private fun buildRow(entry: Entry, snap: SonicRouteRuntimeSnapshot): RowModel {
        val pkg = entry.pin.packageName
        val app = entry.app
        val label = app?.label ?: entry.pin.label
        if (app == null) {
            return RowModel(
                packageName = pkg, label = label, app = null,
                subtitle = context.getString(R.string.home_quick_app_unavailable), subtitleAccent = false,
                verifiedOutputIds = emptyList(), outputsEnabled = false,
                copySelectedIds = emptyList(), copyOutputsEnabled = false,
                stopLabel = null, stopEnabled = false, showRecheck = false,
                status = context.getString(R.string.quick_app_unavailable)
            )
        }
        val route = snap.nativeAppRoute
        val own = route.takeIf { it.packageName == pkg }
        val ready = snap.nativeRouteReady()
        val otherActive = route.active && own == null
        val confirmedCopy = own?.confirmedCopyTarget()?.takeIf { ready && own.actualDeviceIds.all { id -> outputs.any { it.id == id } } }
        val activeCopyIds = when {
            copySwitching?.entry == entry -> copySwitching?.targets?.map { it.id }.orEmpty()
            own?.isLocalCopy == true && own.active -> if (own.phase == "copy_verified") own.actualDeviceIds else own.targetIds
            else -> emptyList()
        }
        val verified = when {
            !ready -> emptyList()
            own?.isLocalCopy == true && own.phase == "copy_verified" -> own.originalDeviceIds
            else -> own?.confirmedAppOutputs().orEmpty()
        }
        val currentOutput = if (verified.isEmpty()) null else choices
            .filter { it.first.id in verified }.joinToString(" · ") { it.second }.ifEmpty { null }
        val copyOutput = if (confirmedCopy == null) null else choices
            .filter { it.first.id in own.actualDeviceIds }.joinToString(" · ") { it.second }.ifEmpty { null }
        val subtitle = copyOutput?.let { context.getString(R.string.home_quick_volume_named, context.getString(R.string.home_quick_copy_heading), it) }
            ?: currentOutput
        val subtitleAccent = copyOutput != null || (own?.active == true && own.phase == "verified")

        if (expandedPackage != pkg) {
            return RowModel(
                packageName = pkg, label = label, app = app,
                subtitle = subtitle, subtitleAccent = subtitleAccent,
                verifiedOutputIds = verified, outputsEnabled = false,
                copySelectedIds = activeCopyIds, copyOutputsEnabled = false,
                stopLabel = null, stopEnabled = false, showRecheck = false, status = null
            )
        }

        val confirmedOnTarget = own != null && (own.phase == "verified" || own.reason == "already_on_output") &&
            verified.singleOrNull() == own.targetId && outputs.any { it.id == own.targetId }
        val nextExclusive = switching
        val status = when {
            !entry.routable -> context.getString(R.string.quick_shared_identity)
            otherActive -> context.getString(R.string.quick_other_route)
            nextExclusive != null && own?.phase == "restoring" ->
                context.getString(R.string.native_route_switch_to, context.nativeOutputName(nextExclusive.output))
            copySwitching != null && own?.phase == "restoring" ->
                context.getString(R.string.native_copy_starting)
            confirmedOnTarget -> null
            else -> context.nativeRouteStatus(own, snap.permissions.active, outputs, copyVolumeVisible = confirmedCopy != null)
                ?: when {
                    !ready && route.reason == "platform_routing_permission_denied" ->
                        context.nativeRouteStatus(route, snap.permissions.active, outputs)
                    !ready -> context.getString(R.string.native_route_needs_backend)
                    outputs.isEmpty() -> context.getString(R.string.audio_outputs_empty)
                    else -> null
                }
        }
        val stop = when {
            own?.active != true -> null
            own.isLocalCopy -> R.string.native_copy_stop
            own.phase == "applying" || own.phase == "waiting_playback" -> R.string.native_route_cancel
            else -> R.string.native_route_restore
        }
        val exclusiveEnabled = entry.routable && ready && (!route.active || own?.phase == "verified")
        val copyEnabled = entry.routable && ready && (!route.active || own?.isLocalCopy == true || own?.phase == "verified")
        return RowModel(
            packageName = pkg, label = label, app = app,
            subtitle = subtitle, subtitleAccent = subtitleAccent,
            verifiedOutputIds = verified, outputsEnabled = exclusiveEnabled,
            copySelectedIds = activeCopyIds, copyOutputsEnabled = copyEnabled,
            stopLabel = stop, stopEnabled = stop != null && own?.phase != "restoring",
            showRecheck = !otherActive && entry.routable && ready && own?.canRecheckAfterRelease() == true,
            status = status
        )
    }

    private fun toggleExpand(pkg: String) {
        val next = if (expandedPackage == pkg) null else pkg
        expandedPackage = next
        switching = null
        copySwitching = null
        read = null
        if (next == null) outputsFor = null
        runtime.cancelNativeAppOutputRead()
        render(runtime.currentSnapshot())
    }

    private fun selectOutput(app: AppCatalogEntry, output: NativeAppOutput?) {
        if (!active || expandedPackage != app.packageName) return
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
        read = observation(entry, snap)
        if (!runtime.routePinnedApp(entry.pin, app, output, copy = false)) toast(R.string.native_route_ident)
    }

    private fun toggleCopyOutput(app: AppCatalogEntry, device: NativeAppOutput) {
        if (!active || expandedPackage != app.packageName) return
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
        if (!runtime.routePinnedAppCopy(entry.pin, app, targets)) toast(R.string.native_route_ident)
    }

    private fun recheckOutput(app: AppCatalogEntry) {
        if (!active || expandedPackage != app.packageName) return
        val entry = entries.singleOrNull { it.app == app && it.routable } ?: return
        val snap = runtime.currentSnapshot()
        if (!snap.nativeRouteReady() || snap.nativeAppRoute.packageName != app.packageName ||
            !snap.nativeAppRoute.canRecheckAfterRelease()) return
        read = observation(entry, snap)
        if (!runtime.readPinnedAppOutput(entry.pin, app)) toast(R.string.native_route_ident)
    }

    private fun launchApp(pkg: String) {
        val entry = entries.singleOrNull { it.pin.packageName == pkg } ?: return
        val app = entry.app ?: run { toast(R.string.quick_app_unavailable); return }
        val revision = packagesRevision
        HomeQuickApps.worker.execute {
            val launch = store.resolve(entry.pin)?.takeIf { it.uid == app.uid }?.let {
                context.packageManager.getLaunchIntentForPackage(it.packageName)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            main.post {
                if (!active || closed || revision != packagesRevision || entries.none { it.pin == entry.pin && it.app == app }) return@post
                if (launch != null && runCatching { context.startActivity(launch) }.isSuccess) {
                    onCollapse()
                } else {
                    toast(R.string.quick_app_unavailable)
                    reload()
                }
            }
        }
    }

    private fun toast(message: Int) = Toast.makeText(context, message, Toast.LENGTH_SHORT).show()

    override fun close() {
        if (closed) return
        setActive(false)
        closed = true
        icons.close()
        main.removeCallbacksAndMessages(null)
        items.clear()
        list.removeAllViews()
    }

    private inner class Item(private val packageName: String) {
        val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        private val header = context.rowButton().apply {
            textSize = 13.5f
            val h = context.floatingDp(40)
            minHeight = h
            minimumHeight = h
            setPadding(context.floatingDp(4), context.floatingDp(5), context.floatingDp(4), context.floatingDp(5))
            compoundDrawablePadding = context.floatingDp(8)
            compoundDrawableTintList = null
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        private val details = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.floatingDp(2), 0, context.floatingDp(2), context.floatingDp(4))
            visibility = View.GONE
        }
        private val exclusiveHeading = sectionLabel(R.string.native_route_app_output, topDp = 2)
        private val exclusiveGrid = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        private val copyHeading = sectionLabel(R.string.home_quick_copy_heading, topDp = 4)
        private val copyGrid = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        private val actionRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            visibility = View.GONE
        }
        private val stopButton = compactActionButton()
        private val recheckButton = compactActionButton().apply { setText(R.string.native_route_recheck) }
        private val statusText = TextView(context, null, 0, R.style.SonicRoute_RowDetail).apply {
            textSize = 11.5f
            visibility = View.GONE
        }

        private val exclusiveChips = mutableListOf<Button>()
        private val copyChips = mutableListOf<Button>()
        private var model: RowModel? = null
        private var shownChoices: List<Pair<NativeAppOutput, String>>? = null
        private var boundIcon: AppCatalogEntry? = null
        private var boundRevision = -1L
        private var isExpanded = false

        init {
            root.addView(header)
            details.addView(exclusiveHeading)
            details.addView(exclusiveGrid)
            details.addView(copyHeading)
            details.addView(copyGrid)
            actionRow.addView(recheckButton)
            actionRow.addView(stopButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = context.floatingDp(6)
            })
            details.addView(actionRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.floatingDp(2)
            })
            details.addView(statusText, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.floatingDp(2)
            })
            root.addView(details)

            header.setOnClickListener { toggleExpand(packageName) }
            header.setOnLongClickListener {
                launchApp(packageName)
                true
            }
            header.accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.addAction(
                        AccessibilityNodeInfo.AccessibilityAction(
                            AccessibilityNodeInfo.ACTION_LONG_CLICK,
                            context.getString(R.string.quick_launch_app)
                        )
                    )
                }
            }
            stopButton.setOnClickListener { model?.app?.let { selectOutput(it, null) } }
            recheckButton.setOnClickListener { model?.app?.let(::recheckOutput) }
        }

        fun bind(next: RowModel, devicesChanged: Boolean) {
            val expandedNow = expandedPackage == packageName
            if (model == next && isExpanded == expandedNow && !devicesChanged) return
            val prevApp = model?.app
            model = next

            val title = next.label.ifBlank { next.packageName }
            val sub = next.subtitle
            header.text = if (sub == null) title else SpannableStringBuilder(title).apply {
                append('\n')
                val start = length
                append(sub)
                setSpan(RelativeSizeSpan(.82f), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                val color = if (next.subtitleAccent) context.themeColor(R.attr.sonicAccentColor) else context.getColor(R.color.sonic_secondary)
                setSpan(ForegroundColorSpan(color), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }

            val chevron = context.floatingIcon(
                if (expandedNow) R.drawable.ic_down else R.drawable.ic_next,
                15,
                context.getColor(R.color.sonic_secondary)
            )
            if (next.app == null) {
                boundIcon = null
                header.setTag(R.id.app_picker_list, null)
                header.compoundDrawableTintList = null
                header.setCompoundDrawablesRelative(
                    context.floatingIcon(R.drawable.ic_music, 22, context.getColor(R.color.sonic_disabled)),
                    null, chevron, null
                )
            } else {
                val needIcon = prevApp != next.app || boundIcon != next.app || boundRevision != icons.revision
                header.setCompoundDrawablesRelative(header.compoundDrawablesRelative[0], null, chevron, null)
                if (needIcon) {
                    boundIcon = next.app
                    boundRevision = icons.revision
                    icons.bind(header, next.app)
                }
            }

            isExpanded = expandedNow
            details.visibility = if (expandedNow) View.VISIBLE else View.GONE
            if (!expandedNow) return

            val showDevices = next.app != null && choices.isNotEmpty()
            exclusiveHeading.visibility = if (showDevices) View.VISIBLE else View.GONE
            exclusiveGrid.visibility = exclusiveHeading.visibility
            copyHeading.visibility = if (showDevices) View.VISIBLE else View.GONE
            copyGrid.visibility = copyHeading.visibility

            if (showDevices) {
                if (shownChoices !== choices) {
                    rebuildUniformGrid(exclusiveGrid, exclusiveChips, choices) { device ->
                        model?.app?.let { selectOutput(it, device) }
                    }
                    rebuildUniformGrid(copyGrid, copyChips, choices) { device ->
                        model?.app?.let { toggleCopyOutput(it, device) }
                    }
                    shownChoices = choices
                }
                updateUniformChips(exclusiveChips, next.verifiedOutputIds, next.outputsEnabled)
                updateUniformChips(copyChips, next.copySelectedIds, next.copyOutputsEnabled)
            }

            stopButton.visibility = if (next.stopLabel != null) View.VISIBLE else View.GONE
            next.stopLabel?.let { stopButton.setText(it) }
            stopButton.isEnabled = next.stopEnabled
            recheckButton.visibility = if (next.showRecheck) View.VISIBLE else View.GONE
            actionRow.visibility = if (stopButton.visibility == View.VISIBLE || recheckButton.visibility == View.VISIBLE) View.VISIBLE else View.GONE

            val msg = next.status?.takeIf { it.isNotBlank() }
            statusText.visibility = if (msg != null) View.VISIBLE else View.GONE
            if (msg != null && statusText.text.toString() != msg) statusText.text = msg
        }

        private fun rebuildUniformGrid(
            container: LinearLayout,
            chips: MutableList<Button>,
            devices: List<Pair<NativeAppOutput, String>>,
            onClick: (NativeAppOutput) -> Unit
        ) {
            container.removeAllViews()
            chips.clear()
            val gap = context.floatingDp(6)
            var index = 0
            while (index < devices.size) {
                val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                val first = createUniformChip(devices[index].first, devices[index].second, onClick)
                chips += first
                row.addView(first, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                    marginEnd = gap / 2
                })
                if (index + 1 < devices.size) {
                    val second = createUniformChip(devices[index + 1].first, devices[index + 1].second, onClick)
                    chips += second
                    row.addView(second, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                        marginStart = gap / 2
                    })
                } else {
                    // Keep the lone last-row option the exact same width as every other device chip.
                    row.addView(View(context), LinearLayout.LayoutParams(0, 0, 1f).apply {
                        marginStart = gap / 2
                    })
                }
                container.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                index += 2
            }
        }

        private fun createUniformChip(
            device: NativeAppOutput,
            label: String,
            onClick: (NativeAppOutput) -> Unit
        ): Button = context.rowButton(R.style.SonicRoute_ActionButton).apply {
            tag = device
            text = label
            textSize = 12f
            isSingleLine = true
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            val h = context.floatingDp(40)
            minHeight = h
            minimumHeight = h
            minWidth = 0
            minimumWidth = 0
            setPadding(context.floatingDp(8), context.floatingDp(6), context.floatingDp(8), context.floatingDp(6))
            compoundDrawablePadding = context.floatingDp(5)
            setBackgroundResource(R.drawable.home_quick_output_chip)
            setOnClickListener { if (isEnabled && isShown) onClick(device) }
        }

        private fun updateUniformChips(chips: List<Button>, selectedIds: List<Int>, enabled: Boolean) {
            val accent = context.themeColor(R.attr.sonicAccentColor)
            val ink = context.getColor(R.color.sonic_ink)
            val disabled = context.getColor(R.color.sonic_disabled)
            for (chip in chips) {
                val device = chip.tag as NativeAppOutput
                val selected = device.id in selectedIds
                chip.isEnabled = enabled
                chip.isActivated = selected
                chip.isSelected = selected
                val textColor = when {
                    !enabled -> disabled
                    selected -> accent
                    else -> ink
                }
                val iconColor = when {
                    !enabled -> disabled
                    else -> accent
                }
                chip.setTextColor(textColor)
                chip.compoundDrawableTintList = ColorStateList.valueOf(iconColor)
                val symbol = if (selected) R.drawable.ic_check else nativeDeviceIcon(device.type)
                chip.setCompoundDrawablesRelative(context.floatingIcon(symbol, 15, iconColor), null, null, null)
            }
        }

        private fun sectionLabel(textRes: Int, topDp: Int) = TextView(context).apply {
            setText(textRes)
            textSize = 11.5f
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            setTextColor(context.getColor(R.color.sonic_secondary))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.floatingDp(topDp)
            }
        }

        private fun compactActionButton() = context.rowButton(R.style.SonicRoute_ActionButton).apply {
            textSize = 12f
            val h = context.floatingDp(36)
            minHeight = h
            minimumHeight = h
            minWidth = 0
            minimumWidth = 0
            setPadding(context.floatingDp(10), context.floatingDp(6), context.floatingDp(10), context.floatingDp(6))
            setBackgroundResource(R.drawable.home_quick_output_chip)
            setTextColor(context.themeColor(R.attr.sonicAccentColor))
            visibility = View.GONE
        }
    }
}
