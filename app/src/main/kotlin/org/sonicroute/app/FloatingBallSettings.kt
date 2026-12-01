package org.sonicroute.app

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.provider.Settings
import android.view.View
import android.view.ViewStub
import android.widget.Button
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

internal class FloatingBallSettings(private val activity: Activity, private val onChanged: () -> Unit) {
    private val prefs = FloatingBallPreferences(activity)
    private val toggle = activity.findViewById<Button>(R.id.floating_ball_settings_toggle)
    private val stub = activity.findViewById<ViewStub>(R.id.floating_ball_settings_stub)
    private var controls: Controls? = null
    private var allowed = false
    private var started = false
    private var observing = false
    var expanded = false
        private set

    private val preferenceChanged = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key != FloatingBallPreferences.POSITION) {
            if (key == FloatingBallPreferences.ENABLED) allowed = Settings.canDrawOverlays(activity)
            controls?.render()
        }
    }

    init {
        toggle.setDisclosureExpanded(stub, false)
        toggle.setOnClickListener { show(!expanded) }
    }

    fun expand() = show(true)

    private fun show(value: Boolean) {
        if (expanded == value) return
        expanded = value
        if (value) {
            allowed = Settings.canDrawOverlays(activity)
            val content = controls ?: Controls(stub.inflate()).also { controls = it }
            toggle.setDisclosureExpanded(content.root, true)
            content.render()
        } else {
            controls?.let { toggle.setDisclosureExpanded(it.root, false) }
        }
        updateObserver()
    }

    fun onStart() {
        started = true
        updateObserver()
    }

    fun onStop() {
        started = false
        updateObserver()
    }

    private fun updateObserver() {
        val observe = started && expanded
        if (observe == observing) return
        observing = observe
        if (observe) prefs.store.registerOnSharedPreferenceChangeListener(preferenceChanged)
        else prefs.store.unregisterOnSharedPreferenceChangeListener(preferenceChanged)
    }

    fun onResume() {
        val enabled = prefs.enabled
        if (!enabled && !expanded) return
        allowed = Settings.canDrawOverlays(activity)
        if (enabled && !allowed) prefs.enabled = false
        if (expanded) controls?.render()
        if (enabled) onChanged()
    }

    fun onActivityResult(requestCode: Int): Boolean {
        if (requestCode != OVERLAY_ACCESS) return false
        // Special access has no meaningful resultCode. Android owns the grant and restores
        // the pending Activity result if our process was reclaimed in Settings.
        allowed = Settings.canDrawOverlays(activity)
        prefs.enabled = allowed
        if (!allowed) Toast.makeText(activity, R.string.floating_ball_permission, Toast.LENGTH_LONG).show()
        if (expanded) controls?.render()
        // onResume synchronizes the service once the activity is in the foreground.
        return true
    }

    private fun changeEnabled(value: Boolean) {
        allowed = Settings.canDrawOverlays(activity)
        if (!value || allowed) {
            prefs.enabled = value
            onChanged()
        } else {
            controls?.render()
            val settings = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
            val app = Uri.fromParts("package", activity.packageName, null)
            if (!openSettings(Intent(settings).setData(app)) && !openSettings(settings)) {
                Toast.makeText(activity, R.string.settings_unavailable, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun openSettings(intent: Intent): Boolean = try {
        activity.startActivityForResult(intent, OVERLAY_ACCESS)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }

    private inner class Controls(val root: View) {
        private var rendering = false
        private val enabled = bindSwitch(R.id.floating_ball_enabled, ::changeEnabled)
        private val snap = bindSwitch(R.id.floating_ball_snap) { prefs.snapToEdge = it }
        private val fade = bindSwitch(R.id.floating_ball_fade) { prefs.fadeWhenIdle = it }
        private val alerts = bindSwitch(R.id.floating_ball_alerts) { prefs.requestAlerts = it }
        private val connected = bindSwitch(R.id.floating_ball_connected_only) {
            prefs.onlyWhenConnected = it
            if (prefs.enabled) onChanged()
        }
        private val permission = root.findViewById<TextView>(R.id.floating_ball_permission_hint)
        private val size = SettingSlider(root, R.id.floating_ball_size, R.id.floating_ball_size_label,
            R.string.floating_ball_size_value, FloatingBallPreferences.SIZE_RANGE) { prefs.sizeDp = it }
        private val opacity = SettingSlider(root, R.id.floating_ball_opacity, R.id.floating_ball_opacity_label,
            R.string.floating_ball_opacity_value, FloatingBallPreferences.OPACITY_RANGE) { prefs.opacityPercent = it }

        init {
            root.findViewById<Button>(R.id.floating_ball_reset_position).setOnClickListener {
                prefs.resetPosition()
                Toast.makeText(activity, R.string.floating_ball_position_reset, Toast.LENGTH_SHORT).show()
            }
        }

        private fun bindSwitch(id: Int, onChange: (Boolean) -> Unit): Switch =
            root.findViewById<Switch>(id).apply {
                setOnCheckedChangeListener { _, checked -> if (!rendering) onChange(checked) }
            }

        fun render() {
            rendering = true
            enabled.isChecked = allowed && prefs.enabled
            permission.visibility = if (allowed) View.GONE else View.VISIBLE
            snap.isChecked = prefs.snapToEdge
            fade.isChecked = prefs.fadeWhenIdle
            connected.isChecked = prefs.onlyWhenConnected
            alerts.isChecked = prefs.requestAlerts
            size.show(prefs.sizeDp)
            opacity.show(prefs.opacityPercent)
            rendering = false
        }
    }

    private class SettingSlider(
        root: View, sliderId: Int, labelId: Int, private val format: Int, range: IntRange,
        private val save: (Int) -> Unit
    ) : SeekBar.OnSeekBarChangeListener {
        private val slider = root.findViewById<SeekBar>(sliderId)
        private val label = root.findViewById<TextView>(labelId)
        private var dragging = false
        private var valueShown: Int? = null
        private var saved: Int? = null

        init {
            slider.min = range.first
            slider.max = range.last
            slider.setOnSeekBarChangeListener(this)
        }

        fun show(value: Int) {
            saved = value
            if (dragging) return
            if (slider.progress != value) slider.progress = value
            label(value)
        }

        private fun label(value: Int) {
            if (valueShown == value) return
            valueShown = value
            label.text = label.context.getString(format, value)
        }

        override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
            if (!fromUser) return
            label(value)
            if (!dragging && saved != value) save(value)
        }
        override fun onStartTrackingTouch(bar: SeekBar) { dragging = true }
        override fun onStopTrackingTouch(bar: SeekBar) {
            dragging = false
            if (saved != bar.progress) save(bar.progress)
        }
    }

    private companion object {
        const val OVERLAY_ACCESS = 4821
    }
}
