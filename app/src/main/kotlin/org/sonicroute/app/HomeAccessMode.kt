package org.sonicroute.app

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import org.sonicroute.core.Backend
import org.sonicroute.core.BackendStatus
import org.sonicroute.core.PermissionSnapshot

/** Render the saved choice explicitly, including while an authorization dialog is open. */
internal class AccessSegment(context: Context, attrs: AttributeSet) : RadioButton(context, attrs) {
    override fun toggle() = Unit
}

/** Fit four, two, or one segments per line using their translated labels at the current font scale. */
internal class AccessSegments(context: Context, attrs: AttributeSet) : ViewGroup(context, attrs) {
    private val pill = SlidingPillPainter(this, radiusDp = 7.5f)
    private var columns = 1
    private val cellWidths = IntArray(4)
    private val rowHeights = IntArray(4)

    fun selectIndex(index: Int, animate: Boolean = true) = pill.selectIndex(index, animate)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val available = (width - paddingLeft - paddingRight).coerceAtLeast(0)
        val unspecified = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        for (i in 0 until childCount) getChildAt(i).measure(unspecified, unspecified)

        columns = childCount
        while (true) {
            cellWidths.fill(0)
            for (i in 0 until childCount) {
                val c = i % columns
                cellWidths[c] = maxOf(cellWidths[c], getChildAt(i).measuredWidth)
            }
            if (cellWidths.sum() <= available || columns == 1) break
            columns /= 2
        }
        if (columns == 1) cellWidths[0] = available
        val extra = available - cellWidths.sum()
        for (c in 0 until columns) cellWidths[c] += extra / columns + if (c < extra % columns) 1 else 0

        rowHeights.fill(0)
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            child.measure(MeasureSpec.makeMeasureSpec(cellWidths[i % columns], MeasureSpec.EXACTLY), unspecified)
            rowHeights[i / columns] = maxOf(rowHeights[i / columns], child.measuredHeight)
        }
        setMeasuredDimension(width, resolveSize(paddingTop + rowHeights.sum() + paddingBottom, heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        var x = 0
        var y = paddingTop
        for (i in 0 until childCount) {
            val c = i % columns
            val width = cellWidths[c]
            val height = rowHeights[i / columns]
            val childLeft = if (layoutDirection == LAYOUT_DIRECTION_RTL) right - left - paddingRight - x - width
                else paddingLeft + x
            getChildAt(i).layout(childLeft, y, childLeft + width, y + height)
            x += width
            if (c == columns - 1) { x = 0; y += height }
        }
        pill.syncAfterLayout()
    }

    override fun dispatchDraw(canvas: Canvas) {
        pill.draw(canvas)
        super.dispatchDraw(canvas)
    }

    override fun onDetachedFromWindow() {
        pill.cancel()
        super.onDetachedFromWindow()
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.collectionInfo = AccessibilityNodeInfo.CollectionInfo.obtain(
            (childCount + columns - 1) / columns, columns, false, AccessibilityNodeInfo.CollectionInfo.SELECTION_MODE_SINGLE)
    }
}

internal class HomeAccessMode(
    private val activity: Activity,
    private val select: (Backend) -> Unit
) {
    private val track = activity.findViewById<AccessSegments>(R.id.backend_list)
    private val modes = mapOf(
        Backend.STANDARD to activity.findViewById<AccessSegment>(R.id.backend_standard),
        Backend.SHIZUKU_SHELL to activity.findViewById<AccessSegment>(R.id.backend_shizuku_shell),
        Backend.SHIZUKU_ROOT to activity.findViewById<AccessSegment>(R.id.backend_shizuku_root),
        Backend.DIRECT_ROOT to activity.findViewById<AccessSegment>(R.id.backend_direct_root)
    )
    private val status = activity.findViewById<TextView>(R.id.active_backend)
    private var state: PermissionSnapshot? = null
    private var preferred = Backend.STANDARD
    private var showGuide = false

    init {
        for ((mode, segment) in modes) segment.setOnClickListener {
            showGuide = false
            select(mode)
            showStatus()
        }
    }

    fun render(snapshot: PermissionSnapshot, savedMode: Backend) {
        val previous = state
        state = snapshot
        if (preferred == savedMode && previous != null && previous.active == snapshot.active && previous.backends == snapshot.backends) return
        preferred = savedMode
        var selectedIdx = -1
        for ((mode, segment) in modes) {
            val chosen = mode == savedMode
            if (chosen) selectedIdx = track.indexOfChild(segment)
            segment.isChecked = chosen
            segment.isActivated = chosen
            segment.isSelected = chosen
            segment.setTypeface(null, if (chosen) Typeface.BOLD else Typeface.NORMAL)
            segment.setTextColor(when {
                chosen -> activity.getColor(R.color.sonic_ink)
                canSelect(mode, snapshot) -> activity.getColor(R.color.sonic_secondary)
                else -> activity.getColor(R.color.sonic_disabled)
            })
            val name = segment.text.toString()
            val description = if (mode == snapshot.active) name else detail(mode, snapshot)
            segment.contentDescription = if (name in description) description
                else activity.getString(R.string.home_access_detail, name, description)
        }
        track.selectIndex(selectedIdx, animate = previous != null)
        showStatus()
    }

    fun reveal() {
        showGuide = true
        showStatus()
        val scroll = activity.findViewById<ScrollView>(R.id.content_scroll)
        scroll.post {
            if (!status.isShown && !modes.getValue(Backend.STANDARD).isShown) return@post
            scroll.smoothScrollTo(0, 0)
            val selected = modes.getValue(preferred)
            if (!selected.isInTouchMode) selected.requestFocus()
        }
    }

    private fun showStatus() {
        val snapshot = state ?: return
        val message = when {
            preferred != snapshot.active -> {
                val reading = snapshot.backends.getValue(preferred)
                val current = modes.getValue(snapshot.active).text
                val shizuku = preferred == Backend.SHIZUKU_SHELL || preferred == Backend.SHIZUKU_ROOT
                when {
                    reading.status == BackendStatus.NEEDS_AUTHORIZATION ->
                        activity.getString(R.string.home_access_authorize, current, modes.getValue(preferred).text)
                    reading.status == BackendStatus.VERIFYING || shizuku && reading.status in serviceLimitations ->
                        activity.getString(R.string.home_access_status, current, detail(preferred, snapshot))
                    else -> activity.getString(R.string.home_access_retry, current, detail(preferred, snapshot))
                }
            }
            showGuide && snapshot.active == Backend.STANDARD -> activity.getString(R.string.native_route_needs_backend)
            else -> ""
        }
        if (status.text.toString() != message) status.text = message
        status.visibility = if (message.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun canSelect(mode: Backend, snapshot: PermissionSnapshot) = when (snapshot.backends.getValue(mode).status) {
        BackendStatus.VERIFYING, BackendStatus.INCOMPATIBLE -> false
        BackendStatus.UNCHECKED, BackendStatus.UNAVAILABLE, BackendStatus.LOST -> mode == Backend.DIRECT_ROOT
        else -> true
    }

    private fun detail(mode: Backend, snapshot: PermissionSnapshot): String {
        val name = modes.getValue(mode).text
        val reading = snapshot.backends.getValue(mode)
        if (mode == Backend.SHIZUKU_SHELL || mode == Backend.SHIZUKU_ROOT) {
            val other = if (mode == Backend.SHIZUKU_SHELL) Backend.SHIZUKU_ROOT else Backend.SHIZUKU_SHELL
            when (reading.status) {
                BackendStatus.UNAVAILABLE, BackendStatus.LOST -> return if (snapshot.backends.getValue(other).uid != null)
                    activity.getString(R.string.home_access_other, modes.getValue(other).text)
                else activity.getString(R.string.home_access_stopped, name)
                BackendStatus.INCOMPATIBLE -> return activity.getString(R.string.home_access_incompatible)
                BackendStatus.UNCHECKED -> return activity.getString(R.string.home_access_unknown)
                else -> Unit
            }
        }
        val label = when (reading.status) {
            BackendStatus.UNCHECKED -> R.string.state_unchecked
            BackendStatus.UNAVAILABLE -> R.string.state_unavailable
            BackendStatus.INCOMPATIBLE -> R.string.state_incompatible
            BackendStatus.NEEDS_AUTHORIZATION -> R.string.state_needs_auth
            BackendStatus.VERIFYING -> R.string.state_verifying
            BackendStatus.READY -> R.string.state_ready
            BackendStatus.DENIED -> R.string.state_denied
            BackendStatus.LOST -> R.string.state_lost
            BackendStatus.FAILED -> R.string.state_failed
            BackendStatus.TIMED_OUT -> R.string.state_timed_out
        }
        return activity.getString(R.string.home_access_detail, name, activity.getString(label))
    }

    private companion object {
        val serviceLimitations = setOf(BackendStatus.UNAVAILABLE, BackendStatus.LOST, BackendStatus.INCOMPATIBLE, BackendStatus.UNCHECKED)
    }
}
