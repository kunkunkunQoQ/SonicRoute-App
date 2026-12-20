package org.sonicroute.app

import android.animation.ValueAnimator
import android.app.KeyguardManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.ContextThemeWrapper
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import org.sonicroute.platform.AppAccent
import org.sonicroute.platform.AppAppearance
import org.sonicroute.platform.AppLanguage
import org.sonicroute.platform.AppTheme
import org.sonicroute.platform.LocalSharingRequest
import org.sonicroute.platform.R as PlatformR
import org.sonicroute.platform.SonicRouteRuntime
import org.sonicroute.platform.SonicRouteRuntimeSnapshot
import kotlin.math.abs
import kotlin.math.roundToInt

/** A pair of bounded, non-modal native windows. Only the button exists while collapsed. */
internal class FloatingBallWindow(
    private val service: Service, private val prefs: FloatingBallPreferences,
    private val runtime: SonicRouteRuntime, private val navigate: (String) -> Unit,
    private val failed: (FloatingBallWindow) -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private val displays = service.getSystemService(DisplayManager::class.java)
    private val keyguard = service.getSystemService(KeyguardManager::class.java)
    private val power = service.getSystemService(PowerManager::class.java)
    private var wm: WindowManager? = null
    private var button: FloatingButton? = null
    private var buttonParams: WindowManager.LayoutParams? = null
    private var panel: FloatingQuickPanel? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var alertBanner: View? = null
    private var alertBannerParams: WindowManager.LayoutParams? = null
    private var alertRequestId: String? = null
    private var controlEdgeBar: View? = null
    private val dismissAlert = Runnable { hideAlertBanner() }
    private var subscription: AutoCloseable? = null
    private var closed = false
    private var suppressed = false
    private var unlocked = false
    private var connectedOnly = false
    private var drag = false
    private var tracking = false
    private var rawX = 0f
    private var rawY = 0f
    private var startX = 0
    private var startY = 0
    private var closeOnTap = false
    private var outsideDown = -1L
    private var state = BallConnection.OFF
    private var pendingCount = 0
    private var pendingKeys = emptySet<String>()
    private var lastTabComputers = false
    private var panelFocusable = false
    private var appearance: Appearance? = null
    private val safe = Rect()
    private var displayHeight = 0
    private val update = Runnable { if (!closed) render(runtime.currentSnapshot()) }
    private val relayout = Runnable { if (button != null) layoutWindows() }
    private val fade = Runnable {
        if (!tracking && panel == null && prefs.fadeWhenIdle && !(prefs.requestAlerts && pendingCount > 0))
            button?.alpha = prefs.opacityPercent / 100f * .55f
    }
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayChanged(id: Int) {
            if (id == Display.DEFAULT_DISPLAY) scheduleLayout()
        }
        override fun onDisplayAdded(id: Int) = Unit
        override fun onDisplayRemoved(id: Int) = Unit
    }
    private val options = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (!closed && key != FloatingBallPreferences.ENABLED && key != FloatingBallPreferences.ONLY_WHEN_CONNECTED) applyOptions()
    }
    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            unlocked = intent?.action != Intent.ACTION_SCREEN_OFF && canInteract()
            if (unlocked) runtime.expireSharingRequests()
            render(runtime.currentSnapshot())
        }
    }

    private fun canInteract() = power.isInteractive && !keyguard.isKeyguardLocked && !keyguard.isDeviceLocked

    fun start(suppress: Boolean) {
        suppressed = suppress
        unlocked = canInteract()
        connectedOnly = prefs.onlyWhenConnected
        val actions = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= 33) service.registerReceiver(screen, actions, Context.RECEIVER_NOT_EXPORTED)
        else service.registerReceiver(screen, actions)
        prefs.store.registerOnSharedPreferenceChangeListener(options)
        // Several shared controllers can publish in the same call stack. Draw the latest snapshot once.
        subscription = runtime.observeFloatingWindow { if (!closed && !main.hasCallbacks(update)) main.post(update) }
        render(runtime.currentSnapshot())
    }

    fun setSuppressed(value: Boolean) {
        suppressed = value
        if (!closed) render(runtime.currentSnapshot())
    }

    fun applyOptions() {
        if (closed) return
        connectedOnly = prefs.onlyWhenConnected
        render(runtime.currentSnapshot())
        if (button != null) {
            layoutWindows()
            wakeButton()
        }
    }

    private data class Appearance(val config: Configuration, val theme: AppTheme, val accent: AppAccent, val language: AppLanguage)
    private fun appearanceNow() = Appearance(Configuration(service.resources.configuration), AppAppearance.theme(service),
        AppAppearance.accent(service), AppAppearance.language(service))

    fun refreshAppearance() {
        if (closed || button == null || appearance == appearanceNow()) return
        val wasShowing = panel != null
        removeWindows()
        render(runtime.currentSnapshot())
        if (wasShowing && button != null) expand(lastTabComputers)
    }

    private fun render(snap: SonicRouteRuntimeSnapshot) {
        if (closed) return
        val online = snap.lan.connectedPeers.isNotEmpty()
        if (!unlocked || suppressed || connectedOnly && !online) {
            removeWindows()
            return
        }
        state = when {
            online -> BallConnection.ONLINE
            !snap.lifecycle.lanEnabled -> BallConnection.OFF
            snap.lan.waitingForLan || !snap.lifecycle.lanAvailable -> BallConnection.WAIT_WIFI
            !snap.lan.listening -> BallConnection.STARTING
            snap.lan.activeInvite != null -> BallConnection.PAIRING
            else -> BallConnection.READY
        }
        val before = pendingCount
        pendingCount = floatingPendingCount(snap)
        val keys = if (pendingCount == 0) emptySet() else floatingPendingKeys(snap)
        val alert = keys.isNotEmpty() && keys.any { it !in pendingKeys }
        pendingKeys = keys
        if (button == null && !addButton()) return
        button?.showStatus(state, pendingCount, panel != null)
        if (prefs.requestAlerts && alert) {
            remind()
            val pendingReq = snap.sharingRequests.firstOrNull { it.localId != snap.reviewingSharingRequest }
            if (panel == null && pendingReq != null) showAlertBanner(snap, pendingReq)
        } else if (before > 0 && pendingCount == 0) {
            hideAlertBanner()
            wakeButton()
        } else if (alertRequestId != null && snap.sharingRequests.none { it.localId == alertRequestId && it.localId != snap.reviewingSharingRequest }) {
            hideAlertBanner()
        }
        syncControlEdgeBar(snap.remoteInput.active && !snap.remoteInput.pausedForLock)
        panel?.render(snap)
    }

    private fun syncControlEdgeBar(active: Boolean) {
        if (!active) {
            controlEdgeBar?.let {
                controlEdgeBar = null
                remove(it)
            }
            return
        }
        if (controlEdgeBar != null || wm == null) return
        val ctx = button?.context ?: return
        val bar = View(ctx).apply {
            setBackgroundColor(ctx.themeColor(R.attr.sonicAccentColor))
            alpha = 0.85f
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            ctx.floatingDp(2).coerceAtLeast(2),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
        }
        if (add(bar, lp)) {
            controlEdgeBar = bar
        }
    }

    private fun addButton(): Boolean {
        val display = displays.getDisplay(Display.DEFAULT_DISPLAY) ?: return false
        val displayContext = service.createDisplayContext(display)
        val base = if (Build.VERSION.SDK_INT >= 30) displayContext.createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
            else displayContext
        wm = base.getSystemService(WindowManager::class.java)
        val themed = ContextThemeWrapper(base, R.style.Theme_SonicRoute)
        AppAppearance.activityOverride(base)?.let(themed::applyOverrideConfiguration)
        themed.applyAccentTheme()
        appearance = appearanceNow()
        val next = FloatingButton(themed)
        next.filterTouchesWhenObscured = true
        button = next
        buttonParams = windowParams(outside = false)
        next.setOnClickListener {
            if (canInteract()) {
                if (panel == null) expand(pendingCount > 0 || lastTabComputers) else collapse()
            }
        }
        next.setOnTouchListener { _, event -> touchButton(event) }
        next.setOnApplyWindowInsetsListener { _, insets -> scheduleLayout(); insets }
        layoutWindows(attaching = true)
        if (!add(next, buttonParams!!)) return false
        displays.registerDisplayListener(displayListener, main)
        wakeButton()
        return true
    }

    private fun touchButton(e: MotionEvent): Boolean {
        val lp = buttonParams ?: return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!canInteract()) return true
                tracking = true
                drag = false
                rawX = e.rawX
                rawY = e.rawY
                startX = lp.x
                startY = lp.y
                closeOnTap = panel != null
                wakeButton()
            }
            MotionEvent.ACTION_MOVE -> if (tracking) {
                val dx = e.rawX - rawX
                val dy = e.rawY - rawY
                val slop = ViewConfiguration.get(button!!.context).scaledTouchSlop
                if (!drag && (abs(dx) > slop || abs(dy) > slop)) {
                    drag = true
                    hideAlertBanner()
                    collapse()
                }
                if (drag) moveButton(startX + dx.roundToInt(), startY + dy.roundToInt())
            }
            MotionEvent.ACTION_UP -> if (tracking) {
                tracking = false
                if (drag) {
                    val travelX = (safe.width() - lp.width).coerceAtLeast(0)
                    val travelY = (safe.height() - lp.height).coerceAtLeast(0)
                    val x = if (travelX == 0) 0f else (lp.x - safe.left).toFloat() / travelX
                    val y = if (travelY == 0) 0f else (lp.y - safe.top).toFloat() / travelY
                    drag = false
                    prefs.savePosition(if (prefs.snapToEdge) (if (x < .5f) 0f else 1f) else x, y)
                    layoutWindows()
                } else if (closeOnTap || outsideDown == e.downTime) collapse()
                else button?.performClick()
                wakeButton()
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                tracking = false
                drag = false
                layoutWindows()
                wakeButton()
            }
        }
        return true
    }

    private fun wakeButton() {
        main.removeCallbacks(fade)
        val view = button ?: return
        view.alpha = prefs.opacityPercent / 100f
        if (panel == null && !tracking && prefs.fadeWhenIdle && !(prefs.requestAlerts && pendingCount > 0))
            main.postDelayed(fade, 3500)
    }

    private fun remind() {
        wakeButton()
        val view = button ?: return
        if (panel != null || !ValueAnimator.areAnimatorsEnabled()) return
        // One short pulse on arrival. Keep the badge static for the rest of the request lifetime.
        view.animate().cancel()
        view.scaleX = .87f
        view.scaleY = .87f
        view.animate().scaleX(1f).scaleY(1f).setDuration(240).start()
    }

    private fun showAlertBanner(snap: SonicRouteRuntimeSnapshot, request: LocalSharingRequest) {
        val anchor = button ?: return
        val ball = buttonParams ?: return
        hideAlertBanner()
        val ctx = anchor.context
        val names = PairedComputerNames(ctx)
        val peerName = names.label(snap.lan, request.peer)
        val targetLabel = runtime.sharingTargetLabel(request)
        val message = when {
            request.kind == "screen" -> ctx.getString(R.string.screen_request_from, peerName)
            targetLabel != null -> ctx.getString(R.string.audio_app_request_from, peerName, targetLabel)
            else -> ctx.getString(R.string.audio_request_from, peerName)
        }
        val pad = ctx.floatingDp(10)
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.notice_panel)
            elevation = ctx.floatingDp(6).toFloat()
            setPadding(pad, ctx.floatingDp(8), pad, ctx.floatingDp(8))
            filterTouchesWhenObscured = true
            addView(TextView(ctx, null, 0, R.style.SonicRoute_Body).apply {
                text = message
                textSize = 12.5f
                maxLines = 2
            })
            val actions = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                val top = ctx.floatingDp(6)
                setPadding(0, top, 0, 0)
                addView(ctx.rowButton(R.style.SonicRoute_ActionButton).apply {
                    setText(R.string.action_pair_reject)
                    textSize = 12f
                    minHeight = ctx.floatingDp(32)
                    minimumHeight = ctx.floatingDp(32)
                    setPadding(ctx.floatingDp(10), ctx.floatingDp(4), ctx.floatingDp(10), ctx.floatingDp(4))
                    filterTouchesWhenObscured = true
                    setOnClickListener {
                        hideAlertBanner()
                        runtime.dismissSharingRequest(request)
                    }
                })
                addView(ctx.rowButton(R.style.SonicRoute_ActionButton).apply {
                    val canReuse = snap.reusableProjectionPeer == request.peer
                    setText(if (canReuse) R.string.sharing_start_now else PlatformR.string.notification_allow_sharing)
                    textSize = 12f
                    minHeight = ctx.floatingDp(32)
                    minimumHeight = ctx.floatingDp(32)
                    setPadding(ctx.floatingDp(10), ctx.floatingDp(4), ctx.floatingDp(10), ctx.floatingDp(4))
                    setTextColor(ctx.themeColor(R.attr.sonicAccentColor))
                    filterTouchesWhenObscured = true
                    setOnClickListener {
                        hideAlertBanner()
                        if (canInteract()) navigate("sharing:${request.localId}")
                    }
                }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = ctx.floatingDp(6)
                })
            }
            addView(actions)
        }
        val gap = ctx.floatingDp(6)
        val leftSpace = ball.x - gap - safe.left
        val rightSpace = safe.right - ball.x - ball.width - gap
        val width = minOf(ctx.floatingDp(240), maxOf(leftSpace, rightSpace, ctx.floatingDp(180))).coerceAtMost(safe.width()).coerceAtLeast(1)
        val x = if (rightSpace >= width) ball.x + ball.width + gap
            else if (leftSpace >= width) ball.x - gap - width
            else ball.x.coerceIn(safe.left, maxOf(safe.left, safe.right - width))
        val y = ball.y.coerceIn(safe.top, maxOf(safe.top, safe.bottom - ctx.floatingDp(96)))
        val lp = windowParams(outside = false).apply {
            this.width = width
            this.x = x
            this.y = y
        }
        if (add(card, lp)) {
            alertBanner = card
            alertBannerParams = lp
            alertRequestId = request.localId
            main.removeCallbacks(dismissAlert)
            main.postDelayed(dismissAlert, 10_000L)
        }
    }

    private fun hideAlertBanner() {
        main.removeCallbacks(dismissAlert)
        alertRequestId = null
        val old = alertBanner ?: return
        alertBanner = null
        alertBannerParams = null
        remove(old)
    }

    private fun expand(computers: Boolean) {
        hideAlertBanner()
        val anchor = button ?: return
        if (panel != null) return
        val next = FloatingQuickPanel(anchor.context, runtime, computers, { destination ->
            if (canInteract()) {
                // Launch while overlay windows are still visible so Android/OEM BAL allows the activity start.
                navigate(destination)
                collapse()
            }
        }, ::setPanelFocusable) { down ->
            outsideDown = down
            collapse()
        }
        next.filterTouchesWhenObscured = true
        panel = next
        panelFocusable = false
        panelParams = windowParams(outside = true)
        positionPanel(attaching = true)
        if (add(next, panelParams!!)) {
            anchor.showStatus(state, pendingCount, true)
            wakeButton()
        }
    }

    private fun setPanelFocusable(focusable: Boolean) {
        if (panelFocusable == focusable) return
        panelFocusable = focusable
        val view = panel ?: return
        val lp = panelParams ?: return
        if (focusable) {
            lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN
        } else {
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        updateLayout(view, lp)
    }

    private fun collapse() {
        val old = panel ?: return
        panel = null
        panelParams = null
        panelFocusable = false
        lastTabComputers = old.computers
        old.close()
        remove(old)
        button?.showStatus(state, pendingCount, false)
        wakeButton()
    }

    private fun windowParams(outside: Boolean) = WindowManager.LayoutParams(-2, -2,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            (if (outside) WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH else 0),
        PixelFormat.TRANSLUCENT).apply {
        gravity = Gravity.TOP or Gravity.LEFT
        if (Build.VERSION.SDK_INT >= 30) {
            setFitInsetsTypes(0)
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
    }

    private fun scheduleLayout() {
        if (!closed && !main.hasCallbacks(relayout)) main.post(relayout)
    }

    @Suppress("DEPRECATION")
    private fun readSafeBounds(view: View, manager: WindowManager) {
        val gap = view.context.floatingDp(4)
        if (Build.VERSION.SDK_INT >= 30) {
            val metrics = manager.currentWindowMetrics
            val inset = metrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or
                WindowInsets.Type.displayCutout() or WindowInsets.Type.systemGestures())
            displayHeight = metrics.bounds.height()
            safe.set(inset.left, inset.top, metrics.bounds.width() - inset.right, displayHeight - inset.bottom)
        } else {
            val display = manager.defaultDisplay
            val size = Point().also(display::getRealSize)
            displayHeight = size.y
            val frame = Rect().also(view::getWindowVisibleDisplayFrame)
            val cutout = display.cutout
            val gestures = view.rootWindowInsets?.systemGestureInsets
            safe.set(maxOf(frame.left.coerceIn(0, size.x), gestures?.left ?: 0, cutout?.safeInsetLeft ?: 0),
                maxOf(frame.top.coerceIn(0, size.y), gestures?.top ?: 0, cutout?.safeInsetTop ?: 0),
                minOf(frame.right.takeIf { it in 1..size.x } ?: size.x, size.x - maxOf(gestures?.right ?: 0, cutout?.safeInsetRight ?: 0)),
                minOf(frame.bottom.takeIf { it in 1..size.y } ?: size.y, size.y - maxOf(gestures?.bottom ?: 0, cutout?.safeInsetBottom ?: 0)))
        }
        if (safe.width() > 2 * gap && safe.height() > 2 * gap) safe.inset(gap, gap)
    }

    private fun layoutWindows(attaching: Boolean = false) {
        val view = button ?: return
        val lp = buttonParams ?: return
        readSafeBounds(view, wm ?: return)
        val size = minOf(view.context.floatingDp(prefs.sizeDp), safe.width(), safe.height()).coerceAtLeast(1)
        val pos = prefs.position
        val fraction = if (prefs.snapToEdge) (if (pos.x < .5f) 0f else 1f) else pos.x
        val x = if (drag) lp.x else safe.left + ((safe.width() - size) * fraction).roundToInt()
        val y = if (drag) lp.y else safe.top + ((safe.height() - size) * pos.y).roundToInt()
        val resized = lp.width != size
        lp.width = size
        lp.height = size
        moveButton(x, y, attaching, resized)
        positionPanel()
    }

    private fun moveButton(x: Int, y: Int, attaching: Boolean = false, resized: Boolean = false) {
        val lp = buttonParams ?: return
        val left = x.coerceIn(safe.left, maxOf(safe.left, safe.right - lp.width))
        val top = y.coerceIn(safe.top, maxOf(safe.top, safe.bottom - lp.height))
        if (!resized && left == lp.x && top == lp.y) return
        lp.x = left
        lp.y = top
        if (!attaching) button?.let { updateLayout(it, lp) }
    }

    private fun positionPanel(attaching: Boolean = false) {
        val view = panel ?: return
        val lp = panelParams ?: return
        val ball = buttonParams ?: return
        val gap = view.context.floatingDp(5)
        val leftSpace = ball.x - gap - safe.left
        val rightSpace = safe.right - ball.x - ball.width - gap
        val side = maxOf(leftSpace, rightSpace) >= view.context.floatingDp(232)
        val width = minOf(view.context.floatingDp(304), if (side) maxOf(leftSpace, rightSpace) else safe.width()).coerceAtLeast(1)
        val above = ball.y - gap - safe.top
        val below = safe.bottom - ball.y - ball.height - gap
        val limit = minOf(view.context.floatingDp(396), if (side) safe.height() else maxOf(above, below)).coerceAtLeast(1)
        val bottom = !side && above > below
        val gravity = Gravity.LEFT or if (bottom) Gravity.BOTTOM else Gravity.TOP
        val x = if (side) (if (rightSpace >= leftSpace) ball.x + ball.width + gap else ball.x - gap - width)
            else ball.x.coerceIn(safe.left, maxOf(safe.left, safe.right - width))
        val y = when {
            bottom -> displayHeight - ball.y + gap
            side -> ball.y.coerceIn(safe.top, maxOf(safe.top, safe.bottom - limit))
            else -> ball.y + ball.height + gap
        }
        view.heightLimit = limit
        if (!attaching && lp.x == x && lp.y == y && lp.width == width && lp.gravity == gravity) return
        lp.x = x
        lp.y = y
        lp.gravity = gravity
        lp.width = width
        if (!attaching) updateLayout(view, lp)
    }

    private fun add(view: View, params: WindowManager.LayoutParams): Boolean = try {
        requireNotNull(wm).addView(view, params)
        true
    } catch (_: WindowManager.BadTokenException) { failed(this); false }
      catch (_: WindowManager.InvalidDisplayException) { failed(this); false }
      catch (_: SecurityException) { failed(this); false }

    private fun updateLayout(view: View, params: WindowManager.LayoutParams) {
        try { wm?.updateViewLayout(view, params) }
        catch (_: IllegalArgumentException) { failed(this) }
        catch (_: SecurityException) { failed(this) }
        catch (_: WindowManager.BadTokenException) { failed(this) }
        catch (_: WindowManager.InvalidDisplayException) { failed(this) }
    }

    private fun remove(view: View) {
        try { wm?.removeViewImmediate(view) } catch (_: IllegalArgumentException) { /* Already removed by Android. */ }
    }

    private fun removeWindows() {
        val view = button ?: return
        hideAlertBanner()
        syncControlEdgeBar(false)
        collapse()
        button = null
        buttonParams = null
        drag = false
        tracking = false
        displays.unregisterDisplayListener(displayListener)
        main.removeCallbacks(relayout)
        main.removeCallbacks(fade)
        view.animate().cancel()
        remove(view)
        wm = null
    }

    fun close() {
        if (closed) return
        closed = true
        subscription?.close()
        subscription = null
        prefs.store.unregisterOnSharedPreferenceChangeListener(options)
        service.unregisterReceiver(screen)
        main.removeCallbacks(update)
        removeWindows()
    }
}
