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
    val verifiedOutputIds: Set<Int> = emptySet(),
    val outputsEnabled: Boolean = true,
    val defaultEnabled: Boolean = false,
    val defaultSelected: Boolean = false,
    val volumePercent: Int? = null,
    val volumePending: Boolean = false,
    val volumeLabel: String? = null,
    val status: String? = null,
    val actions: List<Int> = emptyList(),
    val choosingCopyOutput: Boolean = false
)

/** Instantiated by the Sound page with its action handlers and shared icon loader. */
@SuppressLint("ViewConstructor")
internal class HomeQuickAppsPanel(
    private val activity: Activity,
    private val icons: InstalledAppIcons,
    onAdd: () -> Unit,
    private val onExpand: (String?) -> Unit,
    private val onSelectOutput: (AppCatalogEntry, NativeAppOutput?) -> Unit,
    private val onSetVolume: (AppCatalogEntry, Int) -> Unit,
    private val onToggleMute: (AppCatalogEntry) -> Unit,
    private val onAction: (AppCatalogEntry, Int) -> Unit,
    private val onRemove: (String) -> Unit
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
            val names = outputs.map { activity.nativeOutputName(it) }
            val counts = names.groupingBy { it }.eachCount()
            choices = outputs.mapIndexed { index, output ->
                val name = names[index]
                output to if (counts[name] == 1) name else activity.getString(R.string.native_route_target, name, output.id)
            }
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

    private inner class Item(packageName: String) : SeekBar.OnSeekBarChangeListener {
        val view = activity.layoutInflater.inflate(R.layout.home_quick_row, list, false).apply { tag = packageName }
        private val toggle = view.findViewById<Button>(R.id.home_quick_toggle)
        private val icon = view.findViewById<TextView>(R.id.home_quick_icon)
        private val mute = view.findViewById<ImageButton>(R.id.home_quick_mute)
        private val mutedBadge = view.findViewById<View>(R.id.home_quick_muted_badge)
        private val volumeLine = view.findViewById<View>(R.id.home_quick_volume_line)
        private val slider = view.findViewById<SeekBar>(R.id.home_quick_volume)
        private val percent = view.findViewById<TextView>(R.id.home_quick_volume_value)
        private val details = view.findViewById<View>(R.id.home_quick_details)
        private val heading = view.findViewById<TextView>(R.id.home_quick_output_heading)
        private val outputs = view.findViewById<ActionStrip>(R.id.home_quick_outputs)
        private val status = view.findViewById<TextView>(R.id.home_quick_status)
        private val actions = view.findViewById<ActionStrip>(R.id.home_quick_actions)
        private val remove = view.findViewById<Button>(R.id.home_quick_remove)
        private var model = HomeQuickAppRow(packageName, packageName)
        private var rendered = false
        private var boundIcon: AppCatalogEntry? = null
        private var boundRevision = -1L
        private var shownChoices: List<Pair<NativeAppOutput, String>>? = null
        private var shownActions = emptyList<Int>()
        private var actionAppLabel: String? = null
        private var displayedTitle: String? = null
        private var displayedSubtitle: String? = null
        private var touching = false
        private var dragOwner: AppCatalogEntry? = null
        private val gain: Int? get() = model.volumePercent?.takeIf { model.app != null && it in 0..100 }

        init {
            toggle.setOnClickListener {
                expandedPackage = if (expandedPackage == packageName) null else packageName
                onExpand(expandedPackage)
            }
            mute.setOnClickListener { if (gain != null && !model.volumePending) model.app?.let(onToggleMute) }
            remove.setOnClickListener { onRemove(packageName) }
            slider.setOnSeekBarChangeListener(this)
            if (Build.VERSION.SDK_INT < 30) toggle.accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.addAction(if (toggle.tag == true) AccessibilityNodeInfo.AccessibilityAction.ACTION_COLLAPSE
                        else AccessibilityNodeInfo.AccessibilityAction.ACTION_EXPAND)
                }
                override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                    if (action == AccessibilityNodeInfo.ACTION_EXPAND && toggle.tag != true ||
                        action == AccessibilityNodeInfo.ACTION_COLLAPSE && toggle.tag == true) return host.performClick()
                    return super.performAccessibilityAction(host, action, args)
                }
            }
        }

        fun bind(next: HomeQuickAppRow, devicesChanged: Boolean) {
            if (rendered && model == next && !devicesChanged) return
            rendered = true
            val before = model
            val previousGain = gain
            if (model.app != next.app || next.app == null && icon.compoundDrawablesRelative[0] == null) {
                boundIcon = null
                icon.setTag(R.id.app_picker_list, null)
                icon.compoundDrawableTintList = activity.getColorStateList(R.color.row_icon)
                icon.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_music, 0, 0, 0)
            }
            model = next
            val title = next.label.ifBlank { next.packageName }
            val volumeName = next.volumeLabel ?: activity.getString(R.string.home_quick_copy_volume)
            val currentOutput = if (next.verifiedOutputIds.isEmpty()) null else choices
                .filter { it.first.id in next.verifiedOutputIds }.joinToString(" · ") { it.second }.ifEmpty { null }
            val volumeNameChanged = previousGain == null || before.volumeLabel != next.volumeLabel || displayedTitle != title
            val subtitle = when {
                next.app == null -> activity.getString(R.string.home_quick_app_unavailable)
                gain != null && currentOutput != null -> activity.getString(R.string.home_quick_volume_named, volumeName, currentOutput)
                gain != null -> volumeName
                currentOutput != null -> currentOutput
                next.defaultSelected -> activity.getString(R.string.home_quick_system_default)
                else -> null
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
                remove.contentDescription = activity.getString(R.string.home_quick_remove_named, title)
            }
            val known = gain
            if (known == null || dragOwner != model.app) dragOwner = null
            volumeLine.visibility = if (known == null) GONE else VISIBLE
            mute.visibility = volumeLine.visibility
            mutedBadge.visibility = if (known == 0) VISIBLE else GONE
            if (known != null) {
                mute.isEnabled = !model.volumePending
                if (volumeNameChanged) slider.contentDescription = activity.getString(R.string.home_quick_volume_named, title, volumeName)
                if (Build.VERSION.SDK_INT >= 30 && (previousGain == null || before.volumePending != next.volumePending)) {
                    slider.stateDescription = if (model.volumePending) activity.getString(R.string.home_quick_setting_volume) else null
                }
                if (volumeNameChanged || (known == 0) != (previousGain == 0)) {
                    mute.contentDescription = activity.getString(
                        if (known == 0) R.string.home_quick_unmute_named else R.string.home_quick_mute_named, title, volumeName)
                    mute.tooltipText = mute.contentDescription
                }
                if (dragOwner == null) showConfirmedGain()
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
            heading.visibility = if (resolved) VISIBLE else GONE
            outputs.visibility = heading.visibility
            if (resolved) bindOutputs()
            val message = model.status?.takeIf { it.isNotBlank() } ?: when {
                !resolved -> null
                devices.isEmpty() -> activity.getString(R.string.audio_outputs_empty)
                else -> null
            }
            status.visibility = if (message == null) GONE else VISIBLE
            if (message != null && status.text.toString() != message) status.text = message
            val requested = if (resolved) model.actions else emptyList()
            if (shownActions != requested || actionAppLabel != displayedTitle) {
                while (actions.childCount > 1) actions.removeViewAt(0)
                requested.forEachIndexed { index, label ->
                    val button = activity.rowButton(R.style.SonicRoute_ActionButton).apply {
                        id = R.id.home_quick_action
                        tag = label
                        text = activity.getString(label, displayedTitle)
                        setOnClickListener { if (label in model.actions) model.app?.let { onAction(it, label) } }
                    }
                    actions.addView(button, index)
                }
                shownActions = requested
                actionAppLabel = displayedTitle
            }
        }

        private fun bindOutputs() {
            if (heading.tag != model.choosingCopyOutput) {
                heading.tag = model.choosingCopyOutput
                heading.setText(if (model.choosingCopyOutput) R.string.native_copy_choose_output else R.string.native_route_output)
            }
            if (shownChoices !== choices) {
                outputs.removeAllViews()
                addChip(null, activity.getString(R.string.home_quick_system_default))
                for ((device, label) in choices) addChip(device, label)
                shownChoices = choices
            }
            for (i in 0 until outputs.childCount) {
                val chip = outputs.getChildAt(i) as Button
                val device = chip.tag as? NativeAppOutput
                val selected = if (device == null) model.defaultSelected else device.id in model.verifiedOutputIds
                chip.visibility = if (device == null && model.choosingCopyOutput) GONE else VISIBLE
                chip.isEnabled = if (device == null) model.defaultEnabled else model.outputsEnabled
                if (chip.isActivated != selected || chip.compoundDrawablesRelative[0] == null) {
                    chip.isActivated = selected
                    chip.isSelected = selected
                    val symbol = if (selected) R.drawable.ic_check else when (device?.type) {
                        null -> R.drawable.ic_route
                        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> R.drawable.ic_speaker
                        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET,
                        AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_BLE_BROADCAST -> R.drawable.ic_bt
                        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                        AudioDeviceInfo.TYPE_USB_HEADSET -> R.drawable.ic_headphones
                        else -> R.drawable.ic_devices
                    }
                    chip.setCompoundDrawablesRelativeWithIntrinsicBounds(symbol, 0, 0, 0)
                }
            }
        }

        private fun addChip(device: NativeAppOutput?, label: String) {
            val chip = activity.rowButton(R.style.SonicRoute_ActionButton).apply {
                id = if (device == null) R.id.home_quick_default else R.id.home_quick_output
                tag = device
                text = label
                setBackgroundResource(R.drawable.home_quick_output_chip)
                setTextColor(activity.getColorStateList(R.color.action_ink))
                compoundDrawableTintList = activity.getColorStateList(R.color.row_icon)
                setOnClickListener {
                    if (isEnabled && isShown) model.app?.let { onSelectOutput(it, device) }
                }
            }
            outputs.addView(chip)
        }

        private fun showConfirmedGain() {
            val actual = gain ?: return
            if (slider.progress != actual) slider.progress = actual
            val value = activity.getString(R.string.volume_percent, actual)
            percent.text = if (model.volumePending) activity.getString(R.string.home_quick_pending_percent, value) else value
        }

        override fun onStartTrackingTouch(seekBar: SeekBar) {
            touching = true
            dragOwner = model.app.takeIf { gain != null }
        }

        override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
            val owner = model.app ?: return
            if (!fromUser || gain == null || !isShown || touching && dragOwner != owner) return
            if (touching) {
                percent.text = activity.getString(R.string.volume_percent, progress)
            }
            // The active copy coalesces fast moves while its previous command awaits real playback.
            onSetVolume(owner, progress)
            if (!touching) showConfirmedGain()
        }

        override fun onStopTrackingTouch(seekBar: SeekBar) {
            dragOwner = null
            touching = false
            showConfirmedGain()
        }
    }
}
