package org.sonicroute.app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.LinearLayout
import android.widget.RadioGroup

/**
 * Shared PC-style segmented switch indicator (180ms ease-out sliding pill with accent-tinted fill
 * and 1dp accent border). Zero background work when idle; snaps immediately if animators are off.
 */
internal class SlidingPillPainter(
    private val host: ViewGroup,
    radiusDp: Float = 7.5f,
    insetHDp: Float = 0f,
    insetVDp: Float = 0f
) {
    private val density = host.resources.displayMetrics.density
    private val radius = radiusDp * density
    private val insetH = insetHDp * density
    private val insetV = insetVDp * density
    private val strokeWidth = (1f * density).coerceAtLeast(1f)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = host.context.themeColor(R.attr.sonicSelectionColor)
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = this@SlidingPillPainter.strokeWidth
        color = host.context.themeColor(R.attr.sonicAccentBorderColor)
    }
    private val current = RectF()
    private val start = RectF()
    private val target = RectF()
    private val strokeRect = RectF()
    private var selectedIndex = -1
    private var hasBounds = false
    private var animator: ValueAnimator? = null

    val hasSelection: Boolean get() = selectedIndex >= 0 && hasBounds

    fun selectIndex(index: Int, animate: Boolean = true) {
        val child = if (index in 0 until host.childCount) host.getChildAt(index) else null
        if (child == null || child.visibility == View.GONE) {
            cancel()
            selectedIndex = -1
            hasBounds = false
            host.invalidate()
            return
        }
        val previousIndex = selectedIndex
        selectedIndex = index
        if (!host.isLaidOut || child.width <= 0 || child.height <= 0) {
            hasBounds = false
            return
        }
        val next = childBounds(child)
        if (!hasBounds || previousIndex < 0 || !animate || !host.isAttachedToWindow || !host.isShown ||
            !ValueAnimator.areAnimatorsEnabled() || current == next) {
            cancel()
            current.set(next)
            target.set(next)
            hasBounds = true
            host.invalidate()
            return
        }
        start.set(current)
        target.set(next)
        animator?.cancel()
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = SLIDE_DURATION_MS
            interpolator = EASE_OUT
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                current.set(
                    start.left + (target.left - start.left) * t,
                    start.top + (target.top - start.top) * t,
                    start.right + (target.right - start.right) * t,
                    start.bottom + (target.bottom - start.bottom) * t
                )
                host.invalidate()
            }
            start()
        }
    }

    fun syncAfterLayout() {
        val child = if (selectedIndex in 0 until host.childCount) host.getChildAt(selectedIndex) else null
        if (child == null || child.visibility == View.GONE || child.width <= 0 || child.height <= 0) {
            hasBounds = false
            return
        }
        val next = childBounds(child)
        if (animator?.isRunning == true) {
            target.set(next)
        } else {
            current.set(next)
            target.set(next)
            hasBounds = true
        }
    }

    fun draw(canvas: Canvas) {
        if (!hasBounds || current.width() <= 0f || current.height() <= 0f) return
        canvas.drawRoundRect(current, radius, radius, fillPaint)
        val half = strokeWidth * 0.5f
        strokeRect.set(current.left + half, current.top + half, current.right - half, current.bottom - half)
        canvas.drawRoundRect(strokeRect, (radius - half).coerceAtLeast(0f), (radius - half).coerceAtLeast(0f), strokePaint)
    }

    fun cancel() {
        animator?.cancel()
        animator = null
    }

    private fun childBounds(child: View) = RectF(
        child.left + insetH,
        child.top + insetV,
        child.right - insetH,
        child.bottom - insetV
    )

    private companion object {
        const val SLIDE_DURATION_MS = 180L
        val EASE_OUT = PathInterpolator(0.16f, 1f, 0.3f, 1f)
    }
}

/** Horizontal PC-style segmented switch track with sliding active pill (used by FloatingQuickPanel). */
internal class SlidingSegmentTrack(context: Context, attrs: AttributeSet? = null) : LinearLayout(context, attrs) {
    private val pill = SlidingPillPainter(this, radiusDp = 7.5f)

    init {
        orientation = HORIZONTAL
        setBackgroundResource(R.drawable.home_access_track)
        val inset = context.floatingDp(3)
        setPadding(inset, inset, inset, inset)
    }

    fun selectIndex(index: Int, animate: Boolean = true) = pill.selectIndex(index, animate)

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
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
}

/** Bottom navigation bar RadioGroup with PC-style sliding rounded-rect active highlight. */
internal class SlidingNavigationBar(context: Context, attrs: AttributeSet? = null) : RadioGroup(context, attrs) {
    private val pill = SlidingPillPainter(this, radiusDp = 8f, insetHDp = 6f, insetVDp = 5f)

    fun syncChecked(checkedId: Int, animate: Boolean = true) {
        var index = -1
        for (i in 0 until childCount) {
            if (getChildAt(i).id == checkedId) {
                index = i
                break
            }
        }
        pill.selectIndex(index, animate)
    }

    override fun check(id: Int) {
        super.check(id)
        syncChecked(id, animate = isLaidOut)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        if (!pill.hasSelection) {
            val current = checkedRadioButtonId
            if (current != NO_ID) syncChecked(current, animate = false)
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
}
