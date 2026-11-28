package org.sonicroute.app

import android.app.Activity
import android.os.Build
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
