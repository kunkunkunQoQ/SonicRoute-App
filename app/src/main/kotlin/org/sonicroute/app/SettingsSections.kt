package org.sonicroute.app

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button

internal fun Activity.setSectionExpanded(toggleId: Int, contentId: Int, expanded: Boolean) {
    findViewById<Button>(toggleId).setDisclosureExpanded(findViewById(contentId), expanded)
}

internal fun Button.setDisclosureExpanded(content: View, expanded: Boolean) {
    content.visibility = if (expanded) View.VISIBLE else View.GONE
    val drawables = compoundDrawablesRelative
    val arrow = context.getDrawable(if (expanded) R.drawable.ic_down else R.drawable.ic_next)
    setCompoundDrawablesRelativeWithIntrinsicBounds(drawables[0], drawables[1], arrow, drawables[3])
    if (Build.VERSION.SDK_INT >= 30) {
        stateDescription = context.getString(if (expanded) R.string.disclosure_expanded else R.string.disclosure_collapsed)
    }
}

internal class PageDisclosure(
    private val activity: Activity,
    private val toggleId: Int,
    private val contentId: Int,
    expanded: Boolean,
    onExpand: () -> Unit = {}
) {
    var expanded = expanded
        private set

    init {
        show(expanded)
        activity.findViewById<Button>(toggleId).setOnClickListener {
            show(!this.expanded)
            if (this.expanded) onExpand()
        }
    }

    fun show(value: Boolean) {
        expanded = value
        activity.setSectionExpanded(toggleId, contentId, value)
    }
}

internal class SettingsSections(activity: Activity, saved: Bundle?) {
    private val playback = PageDisclosure(activity, R.id.settings_playback_toggle, R.id.settings_playback_panel,
        saved?.getBoolean("playbackSettingsExpanded") == true)
    private val sharing = PageDisclosure(activity, R.id.settings_sharing_toggle, R.id.settings_sharing_panel,
        saved?.getBoolean("sharingSettingsExpanded") == true)
    private val permissions = PageDisclosure(activity, R.id.backend_options, R.id.backend_list,
        saved?.getBoolean("backendExpanded") == true)

    fun openPermissions() = permissions.show(true)

    fun save(out: Bundle) {
        out.putBoolean("playbackSettingsExpanded", playback.expanded)
        out.putBoolean("sharingSettingsExpanded", sharing.expanded)
        out.putBoolean("backendExpanded", permissions.expanded)
    }
}
