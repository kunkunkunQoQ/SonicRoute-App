package org.sonicroute.app

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.sonicroute.platform.R as PlatformR
import org.sonicroute.platform.SonicRouteRuntime
import org.sonicroute.platform.SonicRouteRuntimeSnapshot
import kotlin.math.roundToInt

internal fun Context.floatingDp(dp: Int) = (resources.displayMetrics.density * dp).roundToInt()

internal fun Context.floatingIcon(id: Int, sizeDp: Int, tint: Int): Drawable? =
    getDrawable(id)?.mutate()?.apply {
        val px = floatingDp(sizeDp)
        setBounds(0, 0, px, px)
        setTint(tint)
    }

internal fun Context.floatingDivider(topDp: Int = 6, bottomDp: Int = 6): View = View(this).apply {
    setBackgroundColor(getColor(R.color.sonic_line))
    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, floatingDp(1).coerceAtLeast(1)).apply {
        topMargin = floatingDp(topDp)
        bottomMargin = floatingDp(bottomDp)
    }
}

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
        glyph.setImageResource(PlatformR.drawable.brand_mark)
        glyph.imageTintList = ColorStateList.valueOf(Color.WHITE)
        glyph.scaleType = ImageView.ScaleType.FIT_CENTER
        glyph.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(glyph, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER))
        badge.gravity = Gravity.CENTER
        badge.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 10f)
        badge.setTypeface(null, Typeface.BOLD)
        badge.includeFontPadding = false
        badge.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(badge, LayoutParams(context.floatingDp(16), context.floatingDp(16), Gravity.END or Gravity.BOTTOM))
        isClickable = true
        isFocusable = true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val diameter = minOf(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec))
        if (diameter > 0) {
            val inset = (diameter * .21f).roundToInt()
            if (glyph.paddingLeft != inset) glyph.setPadding(inset, inset, inset, inset)
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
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
    private val open: (String) -> Unit,
    private val onFocusableChanged: (Boolean) -> Unit,
    private val outside: (Long) -> Unit
) : LinearLayout(context) {
    private val scroll = ScrollView(context).apply {
        isVerticalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_IF_CONTENT_SCROLLS
    }
    private val track = LinearLayout(context).apply {
        orientation = HORIZONTAL
        setBackgroundResource(R.drawable.home_access_track)
        val inset = context.floatingDp(2)
        setPadding(inset, inset, inset, inset)
    }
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
            cornerRadius = context.floatingDp(18).toFloat()
            setColor(context.getColor(R.color.sonic_surface))
            setStroke(context.floatingDp(1), context.getColor(R.color.sonic_line))
        }
        clipToOutline = true
        val padH = context.floatingDp(10)
        setPadding(padH, context.floatingDp(8), padH, context.floatingDp(10))

        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(track, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        val settings = ImageButton(context).apply {
            setImageResource(R.drawable.ic_settings)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            val pad = context.floatingDp(8)
            setPadding(pad, pad, pad, pad)
            imageTintList = ColorStateList.valueOf(context.themeColor(R.attr.sonicAccentColor))
            setBackgroundResource(R.drawable.row_surface)
            contentDescription = context.getText(R.string.nav_settings)
            setOnClickListener { open("settings") }
        }
        header.addView(settings, LayoutParams(context.floatingDp(38), context.floatingDp(38)).apply {
            marginStart = context.floatingDp(6)
        })
        addView(header, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.floatingDp(8)
        })
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        audioTab.setOnClickListener { if (computers) select(false) }
        computerTab.setOnClickListener { if (!computers) select(true) }
        select(showComputers)
    }

    private fun tab(label: Int) = context.rowButton(R.style.SonicRoute_ActionButton).also {
        it.setText(label)
        it.textSize = 13.5f
        it.isSingleLine = true
        it.ellipsize = TextUtils.TruncateAt.END
        val h = context.floatingDp(36)
        it.minHeight = h
        it.minimumHeight = h
        it.minWidth = 0
        it.minimumWidth = 0
        it.setPadding(context.floatingDp(8), context.floatingDp(5), context.floatingDp(8), context.floatingDp(5))
        track.addView(it, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
    }

    fun showTab(computers: Boolean) {
        if (this.computers != computers) select(computers)
    }

    private fun select(showComputers: Boolean) {
        close()
        computers = showComputers
        val accent = context.themeColor(R.attr.sonicAccentColor)
        val secondary = context.getColor(R.color.sonic_secondary)
        for ((button, selected) in listOf(audioTab to !computers, computerTab to computers)) {
            button.isSelected = selected
            button.setTextColor(if (selected) accent else secondary)
            if (selected) button.background = GradientDrawable().apply {
                cornerRadius = context.floatingDp(11).toFloat()
                setColor(context.themeColor(R.attr.sonicSelectionColor))
            } else button.setBackgroundResource(R.drawable.row_surface)
        }
        val content = if (computers) FloatingComputerPanel(context, runtime, open, onFocusableChanged).also { computer = it }.view
            else FloatingAudioPanel(context, runtime) { outside(-1L) }.also { audio = it }.view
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
        onFocusableChanged(false)
        scroll.removeAllViews()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
            if (computer?.handleBack() == true) return true
            outside(-1L)
            return true
        }
        return super.dispatchKeyEvent(event)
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
