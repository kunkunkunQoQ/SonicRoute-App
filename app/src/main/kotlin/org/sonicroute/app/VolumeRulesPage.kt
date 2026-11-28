package org.sonicroute.app

import android.app.Activity
import android.app.AlertDialog
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.TextAppearanceSpan
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import org.sonicroute.core.LocalVolumeRule
import org.sonicroute.core.OutputEvent
import org.sonicroute.core.RuleResult
import org.sonicroute.platform.SonicRouteRuntime
import java.text.DateFormat
import java.util.Date

internal class VolumeRulesPage(private val activity: Activity, private val runtime: SonicRouteRuntime) {
    private val container = activity.findViewById<LinearLayout>(R.id.rule_list)
    private val add = activity.findViewById<Button>(R.id.add_rule)
    private val empty = activity.findViewById<TextView>(R.id.rules_empty)
    private val scope = activity.findViewById<TextView>(R.id.rules_scope)
    private var last: List<LocalVolumeRule>? = null
    init { add.setOnClickListener { edit(null) } }

    fun render(rules: List<LocalVolumeRule>) {
        if (last == rules) return
        last = rules
        container.removeAllViews()
        empty.visibility = if (rules.isEmpty()) View.VISIBLE else View.GONE
        container.visibility = if (rules.isEmpty()) View.GONE else View.VISIBLE
        scope.visibility = if (rules.isEmpty()) View.GONE else View.VISIBLE
        add.visibility = if (rules.size < OutputEvent.entries.size) View.VISIBLE else View.GONE
        for (rule in rules) {
            val row = activity.layoutInflater.inflate(R.layout.volume_rule_row, container, false)
            val title = eventName(rule.event)
            row.findViewById<Button>(R.id.edit_volume_rule).apply {
                text = SpannableStringBuilder(title).append('\n').append(activity.getString(R.string.rule_output_volume, rule.percent),
                    TextAppearanceSpan(activity, R.style.SonicRoute_RowDetail), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setOnClickListener { edit(rule) }
            }
            row.findViewById<Switch>(R.id.enable_volume_rule).apply {
                contentDescription = title
                isChecked = rule.enabled
                setOnCheckedChangeListener { _, enabled -> runtime.saveVolumeRule(rule.copy(enabled = enabled)) }
            }
            container.addView(row)
            rule.lastResult?.let { result ->
                container.addView(TextView(activity).apply {
                    setTextAppearance(R.style.SonicRoute_Body)
                    text = activity.getString(R.string.rule_history, DateFormat.getDateTimeInstance(
                        DateFormat.SHORT, DateFormat.SHORT, activity.resources.configuration.locales[0]).format(Date(rule.lastRunMillis)), activity.getString(resultLabel(result)))
                })
            }
        }
    }

    private fun edit(existing: LocalVolumeRule?) {
        val events = if (existing != null) listOf(existing.event)
            else OutputEvent.entries - runtime.currentSnapshot().volumeRules.map { it.event }.toSet()
        if (events.isEmpty()) return
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val pad = resources.getDimensionPixelSize(R.dimen.screen_padding)
            setPadding(pad, pad / 2, pad, 0)
        }
        val trigger = Spinner(activity).apply {
            id = View.generateViewId()
            adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, events.map(::eventName))
            isEnabled = existing == null
        }
        if (existing == null) {
            body.addView(TextView(activity).apply { setText(R.string.rule_event); labelFor = trigger.id })
            trigger.minimumHeight = activity.resources.getDimensionPixelSize(R.dimen.touch_min_height)
            body.addView(trigger)
        }
        val label = TextView(activity)
        val gain = SeekBar(activity).apply {
            id = View.generateViewId()
            label.labelFor = id
            max = 100
            progress = existing?.percent ?: runtime.currentSnapshot().audio.volume.percent
            label.text = activity.getString(R.string.rule_level, progress)
            minimumHeight = resources.getDimensionPixelSize(R.dimen.touch_min_height)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                    label.text = activity.getString(R.string.rule_level, value)
                }
                override fun onStartTrackingTouch(bar: SeekBar) = Unit
                override fun onStopTrackingTouch(bar: SeekBar) = Unit
            })
        }
        body.addView(label)
        body.addView(gain)
        val dialog = AlertDialog.Builder(activity).setTitle(existing?.let { eventName(it.event) } ?: activity.getString(R.string.rule_add))
            .setView(ScrollView(activity).apply { addView(body) }).setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.rule_save) { _, _ ->
                val current = runtime.currentSnapshot().volumeRules
                if (existing != null) current.find { it.event == existing.event }?.let { runtime.saveVolumeRule(it.copy(percent = gain.progress)) }
                else events.getOrNull(trigger.selectedItemPosition)?.takeIf { event -> current.none { it.event == event } }
                    ?.let { runtime.saveVolumeRule(LocalVolumeRule(it, gain.progress)) }
            }
        if (existing != null) dialog.setNeutralButton(R.string.rule_remove) { _, _ ->
            AlertDialog.Builder(activity).setMessage(activity.getString(R.string.rule_delete_confirm, eventName(existing.event)))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.rule_remove) { _, _ -> runtime.removeVolumeRule(existing.event) }.show()
        }
        dialog.show()
    }

    private fun eventName(event: OutputEvent) = activity.getString(when (event) {
        OutputEvent.BLUETOOTH_CONNECTED -> R.string.rule_bluetooth_on
        OutputEvent.BLUETOOTH_DISCONNECTED -> R.string.rule_bluetooth_off
        OutputEvent.WIRED_CONNECTED -> R.string.rule_wired_on
        OutputEvent.WIRED_DISCONNECTED -> R.string.rule_wired_off
        OutputEvent.USB_CONNECTED -> R.string.rule_usb_on
        OutputEvent.USB_DISCONNECTED -> R.string.rule_usb_off
    })

    private fun resultLabel(result: RuleResult) = when (result) {
        RuleResult.APPLIED -> R.string.rule_applied
        RuleResult.ALREADY_SET -> R.string.rule_already_set
        RuleResult.CONFLICT -> R.string.rule_conflict
        RuleResult.PERMISSION -> R.string.rule_permission
        RuleResult.FIXED -> R.string.rule_fixed
        RuleResult.REJECTED -> R.string.rule_rejected
    }
}
