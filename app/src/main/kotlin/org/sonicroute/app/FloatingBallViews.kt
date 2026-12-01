package org.sonicroute.app

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.sonicroute.platform.SonicRouteRuntime
import org.sonicroute.platform.SonicRouteRuntimeSnapshot
import kotlin.math.roundToInt

internal fun Context.floatingDp(dp: Int) = (resources.displayMetrics.density * dp).roundToInt()

internal enum class BallConnection(val label: Int) {
    OFF(R.string.lan_peer_offline), STARTING(R.string.pc_starting), WAIT_WIFI(R.string.pc_wait_wifi),
    READY(R.string.pc_ready), PAIRING(R.string.pc_pairing), ONLINE(R.string.lan_peer_online)
}

internal class FloatingButton(context: Context) : FrameLayout(context) {
    private val accent = context.themeColor(R.attr.sonicAccentColor)
    private val surface = context.getColor(R.color.sonic_surface)
    private val badge = TextView(context)
    private val glyph = ImageView(context)
    private var drawn: Triple<BallConnection, Int, Boolean>? = null

    init {
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(context.themeColor(R.attr.sonicButtonColor))
            setStroke(context.floatingDp(1), context.themeColor(R.attr.sonicSelectionColor))
        }
        glyph.setImageResource(R.drawable.ic_audio)
        glyph.scaleType = ImageView.ScaleType.FIT_CENTER
        glyph.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(glyph, LayoutParams(1, 1, Gravity.CENTER))
        badge.gravity = Gravity.CENTER
        badge.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 10f)
        badge.setTypeface(null, Typeface.BOLD)
        badge.includeFontPadding = false
        badge.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(badge, LayoutParams(context.floatingDp(16), context.floatingDp(16), Gravity.RIGHT or Gravity.BOTTOM))
        isClickable = true
        isFocusable = true
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val iconSize = (minOf(w, h) * .55f).roundToInt()
        glyph.layoutParams = LayoutParams(iconSize, iconSize, Gravity.CENTER)
    }

    override fun getAccessibilityClassName(): CharSequence = Button::class.java.name

    fun showStatus(state: BallConnection, requests: Int, expanded: Boolean) {
        val key = Triple(state, requests, expanded)
        if (drawn == key) return
        drawn = key
        val ink = context.getColor(R.color.sonic_ink)
        val pending = requests > 0
        val mark = when {
            pending -> "!"
            state == BallConnection.ONLINE -> "✓"
            state == BallConnection.OFF -> "−"
            else -> "…"
        }
        badge.text = mark
        badge.setTextColor(if (pending || state == BallConnection.ONLINE) accent else ink)
        badge.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(surface)
            setStroke(context.floatingDp(1), if (pending || state == BallConnection.ONLINE) accent else context.getColor(R.color.sonic_line))
        }
        contentDescription = listOfNotNull(context.getString(if (expanded) R.string.floating_ball_collapse else R.string.floating_ball_expand),
            context.getString(state.label), if (pending) resources.getQuantityString(R.plurals.floating_ball_requests, requests, requests) else null)
            .joinToString(" · ")
    }
}

/** Only the visible tab owns controls and their observation demand. */
internal class FloatingQuickPanel(
    context: Context, private val runtime: SonicRouteRuntime, showComputers: Boolean,
    private val open: (String) -> Unit, private val outside: (Long) -> Unit
) : LinearLayout(context) {
    private val scroll = ScrollView(context)
    private val tabs = LinearLayout(context)
    private val audioTab = tab(R.string.nav_audio)
    private val computerTab = tab(R.string.nav_pc)
    private var audio: FloatingAudioPanel? = null
    private var computer: FloatingComputerPanel? = null
    var computers = showComputers
        private set
    var heightLimit = Int.MAX_VALUE
        set(value) { if (field != value) { field = value; requestLayout() } }

    init {
        orientation = VERTICAL
        background = GradientDrawable().apply {
            cornerRadius = context.floatingDp(20).toFloat()
            setColor(context.getColor(R.color.sonic_surface))
            setStroke(context.floatingDp(1), context.getColor(R.color.sonic_line))
        }
        clipToOutline = true
        val padding = context.floatingDp(8)
        setPadding(padding, padding, padding, padding)
        val settings = ImageButton(context).apply {
            setImageResource(R.drawable.ic_settings)
            imageTintList = android.content.res.ColorStateList.valueOf(context.themeColor(R.attr.sonicAccentColor))
            setBackgroundResource(R.drawable.row_surface)
            contentDescription = context.getText(R.string.nav_settings)
            setOnClickListener { open("settings") }
        }
        tabs.gravity = Gravity.CENTER_VERTICAL
        tabs.addView(settings, LayoutParams(context.floatingDp(48), context.floatingDp(48)))
        addView(tabs, LayoutParams(-1, -2))
        addView(scroll, LayoutParams(-1, -2))
        audioTab.setOnClickListener { if (computers) select(false) }
        computerTab.setOnClickListener { if (!computers) select(true) }
        select(showComputers)
    }

    private fun tab(label: Int) = context.rowButton(R.style.SonicRoute_ActionButton).also {
        it.setText(label)
        tabs.addView(it, LayoutParams(0, -2, 1f))
    }

    private fun select(showComputers: Boolean) {
        close()
        computers = showComputers
        for ((button, selected) in listOf(audioTab to !computers, computerTab to computers)) {
            button.isSelected = selected
            if (selected) button.background = GradientDrawable().apply {
                cornerRadius = context.floatingDp(16).toFloat()
                setColor(context.themeColor(R.attr.sonicSelectionColor))
            } else button.setBackgroundResource(R.drawable.row_surface)
        }
        val content = if (computers) FloatingComputerPanel(context, runtime, open).also { computer = it }.view
            else FloatingAudioPanel(context, runtime, open).also { audio = it }.view
        scroll.addView(content)
        scroll.scrollTo(0, 0)
        render(runtime.currentSnapshot())
    }

    fun render(snap: SonicRouteRuntimeSnapshot) {
        computer?.render(snap)
        audio?.render(snap)
    }

    fun close() {
        val previous = audio
        audio = null
        previous?.close()
        computer?.close()
        computer = null
        scroll.removeAllViews()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val max = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) heightLimit
            else minOf(MeasureSpec.getSize(heightMeasureSpec), heightLimit)
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(max, MeasureSpec.AT_MOST))
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked != MotionEvent.ACTION_OUTSIDE) return super.dispatchTouchEvent(event)
        outside(event.downTime)
        return true
    }
}
