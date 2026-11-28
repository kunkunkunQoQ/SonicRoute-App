package org.sonicroute.app

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Rect
import android.media.AudioDeviceInfo
import android.os.Build
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.TextAppearanceSpan
import android.view.View
import android.view.ViewTreeObserver
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import org.sonicroute.core.AppCatalogEntry
import org.sonicroute.platform.NativeAppOutput

internal data class HomeQuickAppRow(
    val packageName: String,
    val label: String,
    val app: AppCatalogEntry? = null,
    val verifiedOutputIds: List<Int> = emptyList(),
    val outputsEnabled: Boolean = true,
    val copySelectedIds: List<Int> = emptyList(),
    val copyOutputsEnabled: Boolean = false,
    val showLaunchAction: Boolean = false,
    val showVendorVolume: Boolean = false,
    val stopLabel: Int? = null,
    val stopEnabled: Boolean = false,
    val copyTarget: LocalCopyTarget? = null,
    val copyTargetIds: List<Int> = emptyList(),
    val volumePercent: Int? = null,
    val volumePending: Boolean = false,
    val status: String? = null,
    val contextAction: Int? = null
)

/** Instantiated by the Sound page with its action handlers and shared icon loader. */
@SuppressLint("ViewConstructor")
internal class HomeQuickAppsPanel(
    private val activity: Activity,
    private val icons: InstalledAppIcons,
    onAdd: () -> Unit,
    private val onExpand: (String?) -> Unit,
    private val onSelectOutput: (AppCatalogEntry, NativeAppOutput?) -> Unit,
    private val onToggleCopyOutput: (AppCatalogEntry, NativeAppOutput) -> Unit,
    private val onSetVolume: (LocalCopyTarget, Int) -> Unit,
    private val onToggleMute: (LocalCopyTarget) -> Unit,
    private val onAction: (AppCatalogEntry, Int) -> Unit,
    private val onRequestRemove: (String, String) -> Unit
) : LinearLayout(activity) {
    private val list: LinearLayout
    private val empty: TextView
    private val items = mutableMapOf<String, Item>()
    private var previous = emptyList<HomeQuickAppRow>()
    private var devices = emptyList<NativeAppOutput>()
    private var choices = emptyList<Pair<NativeAppOutput, String>>()
    private val viewport = Rect()
    private val onScroll = ViewTreeObserver.OnScrollChangedListener { bindVisibleIcons() }
    private var watchingScroll = false

    var expandedPackage: String? = null
        set(value) {
            if (field == value) return
            val was = field
            field = value
            items[was]?.showExpansion(false)
            items[value]?.showExpansion(true)
        }

    init {
        orientation = VERTICAL
        activity.layoutInflater.inflate(R.layout.home_quick_apps, this, true)
        list = findViewById(R.id.home_quick_rows)
        empty = findViewById(R.id.home_quick_empty)
        findViewById<Button>(R.id.home_quick_add).setOnClickListener { onAdd() }
    }

    fun render(rows: List<HomeQuickAppRow>, outputs: List<NativeAppOutput>) {
        val devicesChanged = devices != outputs
        if (!devicesChanged && previous == rows) return
        if (devicesChanged) {
            devices = outputs
            choices = outputs.zip(activity.nativeOutputLabels(outputs))
        }
        if (previous.size != rows.size || rows.indices.any { rows[it].packageName != previous[it].packageName }) {
            val keep = rows.mapTo(HashSet()) { it.packageName }
            for (name in items.keys - keep) {
                if (expandedPackage == name) expandedPackage = null
                items.remove(name)?.let { list.removeView(it.view) }
            }
            rows.forEachIndexed { index, row ->
                val item = items.getOrPut(row.packageName) { Item(row.packageName) }
                if (list.getChildAt(index) !== item.view) {
                    if (item.view.parent === list) list.removeView(item.view)
                    list.addView(item.view, index)
                }
            }
        }
        for (row in rows) items.getValue(row.packageName).bind(row, devicesChanged)
        previous = rows
        empty.visibility = if (rows.isEmpty()) VISIBLE else GONE
        bindVisibleIcons()
    }

    fun reveal(packageName: String) {
        val row = items[packageName]?.view ?: return
        val header = row.findViewById<View>(R.id.home_quick_toggle)
        if (row.isLaidOut && !row.isLayoutRequested) {
            header.requestRectangleOnScreen(Rect(0, 0, header.width, header.height))
        } else {
            row.addOnLayoutChangeListener(object : OnLayoutChangeListener {
                override fun onLayoutChange(v: View, l: Int, t: Int, r: Int, b: Int, ol: Int, ot: Int, or: Int, ob: Int) {
                    v.removeOnLayoutChangeListener(this)
                    header.requestRectangleOnScreen(Rect(0, 0, header.width, header.height))
                }
            })
        }
    }

    fun refreshIcons() = bindVisibleIcons()

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (watchingScroll == isVisible) return
        watchingScroll = isVisible
        if (isVisible) {
            viewTreeObserver.addOnScrollChangedListener(onScroll)
            bindVisibleIcons()
        } else if (viewTreeObserver.isAlive) viewTreeObserver.removeOnScrollChangedListener(onScroll)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        bindVisibleIcons()
    }

    private fun bindVisibleIcons() {
        if (!watchingScroll || !list.getLocalVisibleRect(viewport)) return
        var start = 0
        var end = list.childCount
        while (start < end) {
            val middle = (start + end) / 2
            if (list.getChildAt(middle).bottom <= viewport.top) start = middle + 1 else end = middle
        }
        for (i in start until list.childCount) {
            val child = list.getChildAt(i)
            if (child.top >= viewport.bottom) break
            items[child.tag as String]?.bindIcon()
        }
    }

    private inner class Item(private val packageName: String) {
        val view = activity.layoutInflater.inflate(R.layout.home_quick_row, list, false).apply { tag = packageName }
        private val toggle = view.findViewById<Button>(R.id.home_quick_toggle)
        private val icon = view.findViewById<TextView>(R.id.home_quick_icon)
        private val mute = view.findViewById<ImageButton>(R.id.home_quick_mute)
        private val mutedBadge = view.findViewById<View>(R.id.home_quick_muted_badge)
        private val volumeLine = view.findViewById<View>(R.id.home_quick_volume_line)
        private val volume = ConfirmedVolumeSlider(volumeLine, view.findViewById<SeekBar>(R.id.home_quick_volume),
            view.findViewById(R.id.home_quick_volume_value), onSetVolume)
        private val details = view.findViewById<View>(R.id.home_quick_details)
        private val heading = view.findViewById<TextView>(R.id.home_quick_output_heading)
        private val outputs = view.findViewById<ActionStrip>(R.id.home_quick_outputs)
        private val copyHeading = view.findViewById<TextView>(R.id.home_quick_copy_heading)
        private val copyOutputs = view.findViewById<ActionStrip>(R.id.home_quick_copy_outputs)
        private val controls = view.findViewById<ActionStrip>(R.id.home_quick_controls)
        private val launchAction = view.findViewById<Button>(R.id.home_quick_launch)
        private val stop = view.findViewById<Button>(R.id.home_quick_default)
        private val contextAction = view.findViewById<Button>(R.id.home_quick_context_action)
        private val vendorVolume = view.findViewById<Button>(R.id.home_quick_vendor_volume)
        private val status = view.findViewById<TextView>(R.id.home_quick_status)
        private var model = HomeQuickAppRow(packageName, packageName)
        private var rendered = false
        private var boundIcon: AppCatalogEntry? = null
        private var boundRevision = -1L
        private var shownOutputChoices: List<Pair<NativeAppOutput, String>>? = null
        private var shownCopyChoices: List<Pair<NativeAppOutput, String>>? = null
        private var displayedTitle: String? = null
        private var displayedSubtitle: String? = null

        init {
            toggle.setOnClickListener {
                expandedPackage = if (expandedPackage == packageName) null else packageName
                onExpand(expandedPackage)
            }
            toggle.setOnLongClickListener {
                onRequestRemove(packageName, model.label.ifBlank { packageName })
                true
            }
            mute.setOnClickListener { if (model.volumePercent != null && !model.volumePending) model.copyTarget?.let(onToggleMute) }
            launchAction.setOnClickListener { model.app?.let { onAction(it, R.string.quick_launch_app) } }
            stop.setOnClickListener { model.app?.let { onSelectOutput(it, null) } }
            contextAction.setOnClickListener { model.contextAction?.let { id -> model.app?.let { onAction(it, id) } } }
            vendorVolume.setOnClickListener { model.app?.let { onAction(it, R.string.native_route_vendor_volume) } }
            toggle.accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.addAction(
                        AccessibilityNodeInfo.AccessibilityAction(
                            AccessibilityNodeInfo.ACTION_LONG_CLICK,
                            activity.getString(R.string.home_quick_long_press_remove)
                        )
                    )
                    if (Build.VERSION.SDK_INT < 30) {
                        info.addAction(
                            if (toggle.tag == true) AccessibilityNodeInfo.AccessibilityAction.ACTION_COLLAPSE
                            else AccessibilityNodeInfo.AccessibilityAction.ACTION_EXPAND
                        )
                    }
                }
                override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                    if (Build.VERSION.SDK_INT < 30 &&
                        (action == AccessibilityNodeInfo.ACTION_EXPAND && toggle.tag != true ||
                            action == AccessibilityNodeInfo.ACTION_COLLAPSE && toggle.tag == true)
                    ) return host.performClick()
                    return super.performAccessibilityAction(host, action, args)
                }
            }
        }

        fun bind(next: HomeQuickAppRow, devicesChanged: Boolean) {
            if (rendered && model == next && !devicesChanged) return
            rendered = true
            if (model.app != next.app || next.app == null && icon.compoundDrawablesRelative[0] == null) {
                boundIcon = null
                icon.setTag(R.id.app_picker_list, null)
                icon.compoundDrawableTintList = activity.getColorStateList(R.color.row_icon)
                icon.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_music, 0, 0, 0)
            }
            model = next
            val title = next.label.ifBlank { next.packageName }
            val volumeName = activity.getString(R.string.home_quick_copy_volume)
            val currentOutput = if (next.verifiedOutputIds.isEmpty()) null else choices
                .filter { it.first.id in next.verifiedOutputIds }.joinToString(" · ") { it.second }.ifEmpty { null }
            val copyOutput = if (next.copyTarget == null) null else choices
                .filter { it.first.id in next.copyTargetIds }.joinToString(" · ") { it.second }.ifEmpty { null }
            val volumeLabel = if (copyOutput == null) volumeName else activity.getString(R.string.home_quick_volume_named, volumeName, copyOutput)
            val subtitle = when {
                next.app == null -> activity.getString(R.string.home_quick_app_unavailable)
                copyOutput != null -> volumeLabel
                else -> currentOutput
            }
            if (title != displayedTitle || subtitle != displayedSubtitle) {
                displayedTitle = title
                displayedSubtitle = subtitle
                toggle.text = if (subtitle == null) title else SpannableStringBuilder(title).apply {
                    append('\n')
                    val start = length
                    append(subtitle)
                    setSpan(TextAppearanceSpan(activity, R.style.SonicRoute_RowDetail), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            val known = next.volumePercent
            val volumeOwner = next.copyTarget?.takeIf { known != null }
            volume.bind(volumeOwner, activity.getString(R.string.home_quick_volume_named, title, volumeLabel), known, pending = next.volumePending)
            mute.visibility = volumeLine.visibility
            mutedBadge.visibility = if (known == 0) VISIBLE else GONE
            if (known != null) {
                mute.isEnabled = !model.volumePending
                val description = activity.getString(
                    if (known == 0) R.string.home_quick_unmute_named else R.string.home_quick_mute_named,
                    title,
                    volumeLabel
                )
                if (mute.contentDescription != description) {
                    mute.contentDescription = description
                    mute.tooltipText = description
                }
            }
            showExpansion(expandedPackage == next.packageName)
        }

        fun bindIcon() {
            val app = model.app ?: return
            if (app == boundIcon && boundRevision == icons.revision) return
            boundIcon = app
            boundRevision = icons.revision
            icons.bind(icon, app)
        }

        fun showExpansion(expanded: Boolean) {
            if (toggle.tag != expanded) {
                toggle.tag = expanded
                toggle.setDisclosureExpanded(details, expanded)
                toggle.compoundDrawablesRelative[2]?.isAutoMirrored = true
            }
            if (!expanded) return
            val resolved = model.app != null
            val showExclusiveOutputs = resolved && choices.isNotEmpty()
            val showCopyOutputs = resolved && choices.isNotEmpty()

            heading.visibility = if (showExclusiveOutputs) VISIBLE else GONE
            outputs.visibility = heading.visibility
            if (showExclusiveOutputs) {
                if (shownOutputChoices !== choices) {
                    outputs.removeAllViews()
                    for ((device, label) in choices) {
                        outputs.addView(createChip(R.id.home_quick_output, device, label) {
                            model.app?.let { onSelectOutput(it, device) }
                        })
                    }
                    shownOutputChoices = choices
                }
                updateChips(outputs, model.verifiedOutputIds, model.outputsEnabled)
            }

            copyHeading.visibility = if (showCopyOutputs) VISIBLE else GONE
            copyOutputs.visibility = copyHeading.visibility
            if (showCopyOutputs) {
                if (shownCopyChoices !== choices) {
                    copyOutputs.removeAllViews()
                    for ((device, label) in choices) {
                        copyOutputs.addView(createChip(R.id.home_quick_copy_output, device, label) {
                            model.app?.let { onToggleCopyOutput(it, device) }
                        })
                    }
                    shownCopyChoices = choices
                }
                updateChips(copyOutputs, model.copySelectedIds, model.copyOutputsEnabled)
            }

            launchAction.visibility = if (resolved && model.showLaunchAction) VISIBLE else GONE
            stop.visibility = if (model.stopLabel == null) GONE else VISIBLE
            model.stopLabel?.let { if (stop.tag != it) { stop.tag = it; stop.setText(it) } }
            stop.isEnabled = model.stopEnabled
            contextAction.visibility = if (model.contextAction == null) GONE else VISIBLE
            model.contextAction?.let { if (contextAction.tag != it) { contextAction.tag = it; contextAction.setText(it) } }
            vendorVolume.visibility = if (resolved && model.showVendorVolume) VISIBLE else GONE
            controls.visibility = if (launchAction.visibility == VISIBLE || stop.visibility == VISIBLE ||
                contextAction.visibility == VISIBLE || vendorVolume.visibility == VISIBLE) VISIBLE else GONE

            val message = model.status?.takeIf { it.isNotBlank() } ?: when {
                !resolved -> null
                devices.isEmpty() -> activity.getString(R.string.audio_outputs_empty)
                else -> null
            }
            status.visibility = if (message == null) GONE else VISIBLE
            if (message != null && status.text.toString() != message) status.text = message
        }

        private fun createChip(chipId: Int, device: NativeAppOutput, label: String, onClick: () -> Unit): Button =
            activity.rowButton(R.style.SonicRoute_ActionButton).apply {
                id = chipId
                tag = device
                text = label
                setBackgroundResource(R.drawable.home_quick_output_chip)
                setTextColor(activity.getColorStateList(R.color.action_ink))
                compoundDrawableTintList = activity.getColorStateList(R.color.row_icon)
                setOnClickListener { if (isEnabled && isShown) onClick() }
            }

        private fun updateChips(container: ActionStrip, selectedIds: List<Int>, enabled: Boolean) {
            for (i in 0 until container.childCount) {
                val chip = container.getChildAt(i) as Button
                val device = chip.tag as NativeAppOutput
                val selected = device.id in selectedIds
                chip.isEnabled = enabled
                if (chip.isActivated != selected || chip.compoundDrawablesRelative[0] == null) {
                    chip.isActivated = selected
                    chip.isSelected = selected
                    val symbol = if (selected) R.drawable.ic_check else deviceIcon(device.type)
                    chip.setCompoundDrawablesRelativeWithIntrinsicBounds(symbol, 0, 0, 0)
                }
            }
        }

        private fun deviceIcon(type: Int): Int = when (type) {
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> R.drawable.ic_speaker
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_HEARING_AID -> R.drawable.ic_bt
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET -> R.drawable.ic_headphones
            else -> R.drawable.ic_devices
        }
    }
}
