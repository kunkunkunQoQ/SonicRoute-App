package org.sonicroute.platform

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.SparseLongArray
import android.view.Display
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import org.sonicroute.core.RemoteInputProtocol
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/**
 * Privileged input injection service (runs in Shizuku UID 2000/0 UserService or Direct Root UID 0
 * app_process helper). Strictly whitelists structured touch, mouse, scroll, key, nav, and text
 * actions targeting Display.DEFAULT_DISPLAY — never exposes arbitrary shell execution.
 *
 * Parity with ADB InputController + PointersState:
 * - Zero per-event PointerProperties/PointerCoords allocations
 * - Direct synchronous injection in DirectRoot mode (no extra HandlerThread hop)
 * - Separate touch (TOOL_TYPE_FINGER) and mouse (TOOL_TYPE_MOUSE + HOVER_MOVE + BUTTON_PRESS/RELEASE) tracking
 * - Preserved key downTime via SparseLongArray for accurate long-press handling
 */
class PrivilegedInputService(
    private val context: Context?,
    private val directInline: Boolean = false
) : IPrivilegedInput.Stub() {
    constructor() : this(null, false)

    private val thread: HandlerThread? = if (directInline) null else HandlerThread("SonicRoute-priv-input").apply { start() }
    private val handler: Handler? = thread?.let { Handler(it.looper) }
    private val denied = AtomicBoolean(false)
    private val destroyed = AtomicBoolean(false)

    private class PointerSlot(var id: Int, var x: Float, var y: Float, var pressure: Float)
    private val touchPointers = ArrayList<PointerSlot>(RemoteInputProtocol.MAX_POINTERS)
    private val mousePointers = ArrayList<PointerSlot>(2)
    private val pointerProps = Array(RemoteInputProtocol.MAX_POINTERS) { MotionEvent.PointerProperties() }
    private val pointerCoords = Array(RemoteInputProtocol.MAX_POINTERS) { MotionEvent.PointerCoords() }
    private val scrollProps = arrayOf(MotionEvent.PointerProperties().apply {
        id = 0
        toolType = MotionEvent.TOOL_TYPE_MOUSE
    })
    private val scrollCoords = arrayOf(MotionEvent.PointerCoords())

    private var touchDownTimeMs = 0L
    private var mouseDownTimeMs = 0L
    private val pressedKeys = SparseLongArray()

    private var cachedInputManager: Any? = null
    private var cachedInjectMethod: Method? = null
    private var cachedSetDisplayId: Method? = null
    private var cachedSetActionButton: Method? = null
    private var resolvedActionButtonMethod = false
    private val keyCharMap: KeyCharacterMap by lazy { KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD) }

    private inline fun runSerialized(crossinline action: () -> Unit) {
        val h = handler
        if (h == null) action()
        else h.post { action() }
    }

    override fun destroy() {
        if (!destroyed.compareAndSet(false, true)) return
        resetAll()
        val h = handler
        if (h != null) {
            h.post {
                thread?.quitSafely()
                if (context == null || Process.myUid() in setOf(0, 2000)) {
                    exitProcess(0)
                }
            }
        }
    }

    override fun lastInjectionDenied(): Boolean = denied.get()

    override fun probe(): Boolean {
        val uid = Process.myUid()
        if (uid !in setOf(0, 2000)) {
            denied.set(true)
            return false
        }
        val (im, method) = resolveInputManager() ?: run {
            denied.set(true)
            return false
        }
        val now = SystemClock.uptimeMillis()
        val ev = KeyEvent(
            now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_UNKNOWN, 0, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD
        )
        setDisplayId(ev, Display.DEFAULT_DISPLAY)
        return try {
            method.invoke(im, ev, INJECT_MODE_ASYNC)
            denied.set(false)
            true
        } catch (e: Exception) {
            val cause = e.cause ?: e
            if (cause is SecurityException) {
                denied.set(true)
                false
            } else if (uid == 0) {
                denied.set(false)
                true
            } else {
                denied.set(true)
                false
            }
        }
    }

    override fun injectTouch(action: Int, pointerId: Int, x: Float, y: Float, pressure: Float, buttons: Int) {
        injectTouchV2(action, pointerId, x, y, pressure, 0, buttons, false)
    }

    override fun injectTouchV2(
        action: Int,
        pointerId: Int,
        x: Float,
        y: Float,
        pressure: Float,
        actionButton: Int,
        buttons: Int,
        isMouse: Boolean
    ) {
        if (!verifyCaller() || destroyed.get() || denied.get()) return
        runSerialized { handleTouchOnLooper(action, pointerId, x, y, pressure, actionButton, buttons, isMouse) }
    }

    override fun injectScroll(x: Float, y: Float, hScroll: Float, vScroll: Float) {
        injectScrollV2(x, y, hScroll, vScroll, 0)
    }

    override fun injectScrollV2(x: Float, y: Float, hScroll: Float, vScroll: Float, buttons: Int) {
        if (!verifyCaller() || destroyed.get() || denied.get()) return
        runSerialized { handleScrollOnLooper(x, y, hScroll, vScroll, buttons) }
    }

    override fun injectKey(action: Int, keyCode: Int, repeat: Int, metaState: Int) {
        if (!verifyCaller() || destroyed.get() || denied.get()) return
        if (keyCode !in 1..1023) return
        runSerialized { handleKeyOnLooper(action, keyCode, repeat, metaState) }
    }

    override fun injectNav(navCode: Int) {
        if (!verifyCaller() || destroyed.get() || denied.get()) return
        runSerialized { handleNavOnLooper(navCode) }
    }

    override fun injectText(text: String?, flags: Int) {
        if (!verifyCaller() || destroyed.get() || denied.get()) return
        if (text.isNullOrEmpty() || text.length > 2048) return
        runSerialized { handleTextOnLooper(text, flags) }
    }

    override fun resetAll() {
        if (!verifyCaller()) return
        runSerialized { resetAllOnLooper() }
    }

    private fun verifyCaller(): Boolean {
        if (directInline) return true
        val uid = Binder.getCallingUid()
        if (uid == Process.myUid()) return true
        val ctx = context ?: return true
        return ctx.packageManager.getPackagesForUid(uid)?.singleOrNull() == ctx.packageName
    }

    private fun handleTouchOnLooper(
        action: Int,
        pointerId: Int,
        x: Float,
        y: Float,
        pressure: Float,
        actionButton: Int,
        buttons: Int,
        isMouse: Boolean
    ) {
        val now = SystemClock.uptimeMillis()
        val p = pressure.coerceIn(0f, 1f)
        if (isMouse) {
            handleMouseOnLooper(action, pointerId, x, y, p, actionButton, buttons, now)
            return
        }
        when (action) {
            RemoteInputProtocol.TOUCH_DOWN -> {
                val existingIdx = touchPointers.indexOfFirst { it.id == pointerId }
                if (existingIdx >= 0) {
                    val slot = touchPointers[existingIdx]
                    slot.x = x
                    slot.y = y
                    slot.pressure = p
                    dispatchTouchMotion(MotionEvent.ACTION_MOVE, now)
                    return
                }
                if (touchPointers.size >= RemoteInputProtocol.MAX_POINTERS) return
                if (touchPointers.isEmpty()) touchDownTimeMs = now
                touchPointers.add(PointerSlot(pointerId, x, y, p))
                val idx = touchPointers.lastIndex
                val motionAction = if (touchPointers.size == 1) MotionEvent.ACTION_DOWN
                else MotionEvent.ACTION_POINTER_DOWN or (idx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                if (!dispatchTouchMotion(motionAction, now) && motionAction == MotionEvent.ACTION_DOWN) {
                    touchPointers.clear()
                }
            }
            RemoteInputProtocol.TOUCH_MOVE -> {
                val slot = touchPointers.firstOrNull { it.id == pointerId } ?: return
                slot.x = x
                slot.y = y
                slot.pressure = p
                dispatchTouchMotion(MotionEvent.ACTION_MOVE, now)
            }
            RemoteInputProtocol.TOUCH_UP, RemoteInputProtocol.TOUCH_CANCEL -> {
                val idx = touchPointers.indexOfFirst { it.id == pointerId }
                if (idx < 0) return
                val slot = touchPointers[idx]
                slot.x = x
                slot.y = y
                slot.pressure = 0f
                val motionAction = when {
                    action == RemoteInputProtocol.TOUCH_CANCEL && touchPointers.size == 1 -> MotionEvent.ACTION_CANCEL
                    touchPointers.size == 1 -> MotionEvent.ACTION_UP
                    else -> MotionEvent.ACTION_POINTER_UP or (idx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                }
                dispatchTouchMotion(motionAction, now)
                touchPointers.removeAt(idx)
            }
        }
    }

    /** Matches ADB InputController mouse state machine: ACTION_HOVER_MOVE, ACTION_DOWN + ACTION_BUTTON_PRESS, ACTION_BUTTON_RELEASE + ACTION_UP. */
    private fun handleMouseOnLooper(
        action: Int,
        pointerId: Int,
        x: Float,
        y: Float,
        pressure: Float,
        actionButton: Int,
        buttons: Int,
        now: Long
    ) {
        if (action == RemoteInputProtocol.TOUCH_CANCEL) {
            if (mousePointers.isNotEmpty() && mouseDownTimeMs > 0L) {
                populatePointerArrays(mousePointers, MotionEvent.TOOL_TYPE_MOUSE)
                val ev = MotionEvent.obtain(
                    mouseDownTimeMs, now, MotionEvent.ACTION_CANCEL, mousePointers.size,
                    pointerProps, pointerCoords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0
                )
                injectMotionRecycling(ev)
            }
            mousePointers.clear()
            mouseDownTimeMs = 0L
            return
        }
        val slot = mousePointers.firstOrNull { it.id == pointerId } ?: run {
            if (action != RemoteInputProtocol.TOUCH_DOWN && action != RemoteInputProtocol.TOUCH_HOVER_MOVE) return
            PointerSlot(pointerId, x, y, pressure).also { mousePointers.add(it) }
        }
        slot.x = x
        slot.y = y
        slot.pressure = pressure
        val count = populatePointerArrays(mousePointers, MotionEvent.TOOL_TYPE_MOUSE)
        if (action == RemoteInputProtocol.TOUCH_HOVER_MOVE) {
            val ev = MotionEvent.obtain(
                now, now, MotionEvent.ACTION_HOVER_MOVE, count,
                pointerProps, pointerCoords, 0, buttons, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0
            )
            injectMotionRecycling(ev)
            if (buttons == 0) mousePointers.clear()
            return
        }
        if (action == RemoteInputProtocol.TOUCH_DOWN) {
            val firstButton = actionButton == 0 || actionButton == buttons
            if (firstButton) {
                mouseDownTimeMs = now
                val down = MotionEvent.obtain(
                    mouseDownTimeMs, now, MotionEvent.ACTION_DOWN, count,
                    pointerProps, pointerCoords, 0, buttons, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0
                )
                if (!injectMotionRecycling(down)) {
                    mousePointers.clear()
                    return
                }
            }
            val downTime = if (mouseDownTimeMs > 0L) mouseDownTimeMs else now
            if (actionButton != 0) {
                val press = MotionEvent.obtain(
                    downTime, now, MotionEvent.ACTION_BUTTON_PRESS, count,
                    pointerProps, pointerCoords, 0, buttons, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0
                )
                if (setActionButton(press, actionButton)) injectMotionRecycling(press) else press.recycle()
            }
            return
        }
        if (action == RemoteInputProtocol.TOUCH_UP) {
            val downTime = if (mouseDownTimeMs > 0L) mouseDownTimeMs else now
            if (actionButton != 0) {
                val release = MotionEvent.obtain(
                    downTime, now, MotionEvent.ACTION_BUTTON_RELEASE, count,
                    pointerProps, pointerCoords, 0, buttons, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0
                )
                if (setActionButton(release, actionButton)) injectMotionRecycling(release) else release.recycle()
            }
            if (buttons == 0) {
                val up = MotionEvent.obtain(
                    downTime, now, MotionEvent.ACTION_UP, count,
                    pointerProps, pointerCoords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0
                )
                injectMotionRecycling(up)
                mousePointers.clear()
            }
            return
        }
        // TOUCH_MOVE while mouse button held
        val downTime = if (mouseDownTimeMs > 0L) mouseDownTimeMs else now
        val move = MotionEvent.obtain(
            downTime, now, MotionEvent.ACTION_MOVE, count,
            pointerProps, pointerCoords, 0, buttons, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0
        )
        injectMotionRecycling(move)
    }

    private fun populatePointerArrays(list: List<PointerSlot>, toolType: Int): Int {
        val count = list.size.coerceAtMost(RemoteInputProtocol.MAX_POINTERS)
        for (i in 0 until count) {
            val p = list[i]
            val prop = pointerProps[i]
            prop.clear()
            prop.id = p.id
            prop.toolType = toolType

            val coord = pointerCoords[i]
            coord.clear()
            coord.x = p.x
            coord.y = p.y
            coord.pressure = p.pressure
            coord.size = 1f
        }
        return count
    }

    private fun dispatchTouchMotion(motionAction: Int, eventTime: Long): Boolean {
        if (touchPointers.isEmpty()) return false
        val count = populatePointerArrays(touchPointers, MotionEvent.TOOL_TYPE_FINGER)
        val ev = MotionEvent.obtain(
            touchDownTimeMs,
            eventTime,
            motionAction,
            count,
            pointerProps,
            pointerCoords,
            0,
            0,
            1f,
            1f,
            0,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            0
        )
        return injectMotionRecycling(ev)
    }

    private fun injectMotionRecycling(ev: MotionEvent): Boolean {
        return try {
            injectEvent(ev)
        } finally {
            ev.recycle()
        }
    }

    private fun handleScrollOnLooper(x: Float, y: Float, hScroll: Float, vScroll: Float, buttons: Int) {
        val now = SystemClock.uptimeMillis()
        scrollProps[0].clear()
        scrollProps[0].id = 0
        scrollProps[0].toolType = MotionEvent.TOOL_TYPE_MOUSE
        scrollCoords[0].clear()
        scrollCoords[0].x = x
        scrollCoords[0].y = y
        scrollCoords[0].setAxisValue(MotionEvent.AXIS_HSCROLL, hScroll)
        scrollCoords[0].setAxisValue(MotionEvent.AXIS_VSCROLL, vScroll)
        val downTime = if (touchDownTimeMs > 0L) touchDownTimeMs else now
        val ev = MotionEvent.obtain(
            downTime, now, MotionEvent.ACTION_SCROLL, 1, scrollProps, scrollCoords,
            0, buttons, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0
        )
        injectMotionRecycling(ev)
    }

    private fun handleKeyOnLooper(action: Int, keyCode: Int, repeat: Int, metaState: Int) {
        val keyAction = if (action == RemoteInputProtocol.KEY_DOWN) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP
        val now = SystemClock.uptimeMillis()
        val downTime = pressedKeys.get(keyCode, now)
        val ev = KeyEvent(
            downTime, now, keyAction, keyCode, repeat, metaState,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD
        )
        val accepted = injectEvent(ev)
        if (keyAction == KeyEvent.ACTION_UP) {
            pressedKeys.delete(keyCode)
        } else if (accepted) {
            pressedKeys.put(keyCode, downTime)
        }
    }

    private fun handleNavOnLooper(navCode: Int) {
        when (navCode) {
            RemoteInputProtocol.NAV_BACK -> tapKey(KeyEvent.KEYCODE_BACK)
            RemoteInputProtocol.NAV_HOME -> tapKey(KeyEvent.KEYCODE_HOME)
            RemoteInputProtocol.NAV_RECENTS -> tapKey(KeyEvent.KEYCODE_APP_SWITCH)
            RemoteInputProtocol.NAV_LOCK_SCREEN -> tapKey(KeyEvent.KEYCODE_SLEEP)
            RemoteInputProtocol.NAV_WAKE_SCREEN -> tapKey(KeyEvent.KEYCODE_WAKEUP)
            RemoteInputProtocol.NAV_POWER_DIALOG -> {
                val now = SystemClock.uptimeMillis()
                injectEvent(
                    KeyEvent(
                        now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_POWER, 0, 0,
                        KeyCharacterMap.VIRTUAL_KEYBOARD, 0, KeyEvent.FLAG_LONG_PRESS, InputDevice.SOURCE_KEYBOARD
                    )
                )
                injectEvent(
                    KeyEvent(
                        now, now + 600L, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_POWER, 0, 0,
                        KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD
                    )
                )
            }
            RemoteInputProtocol.NAV_VOLUME_UP -> tapKey(KeyEvent.KEYCODE_VOLUME_UP)
            RemoteInputProtocol.NAV_VOLUME_DOWN -> tapKey(KeyEvent.KEYCODE_VOLUME_DOWN)
            RemoteInputProtocol.NAV_NOTIFICATIONS -> expandStatusBar(settings = false)
            RemoteInputProtocol.NAV_QUICK_SETTINGS -> expandStatusBar(settings = true)
        }
    }

    private fun tapKey(keyCode: Int) {
        val now = SystemClock.uptimeMillis()
        injectEvent(
            KeyEvent(
                now, now, KeyEvent.ACTION_DOWN, keyCode, 0, 0,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD
            )
        )
        injectEvent(
            KeyEvent(
                now, now, KeyEvent.ACTION_UP, keyCode, 0, 0,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD
            )
        )
    }

    private fun expandStatusBar(settings: Boolean) {
        runCatching {
            val sm = Class.forName("android.os.ServiceManager")
            val getService = sm.getMethod("getService", String::class.java)
            val binder = getService.invoke(null, "statusbar") ?: return
            val stub = Class.forName("com.android.internal.statusbar.IStatusBarService\$Stub")
            val svc = stub.getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder) ?: return
            val methodName = if (settings) "expandSettingsPanel" else "expandNotificationsPanel"
            val m = svc.javaClass.methods.firstOrNull { it.name == methodName } ?: return
            when (m.parameterCount) {
                0 -> m.invoke(svc)
                1 -> m.invoke(svc, null)
            }
        }
    }

    private fun handleTextOnLooper(text: String, flags: Int) {
        val ascii = text.all { it.code in 0x20..0x7E || it == '\n' }
        if (ascii) {
            val events = keyCharMap.getEvents(text.toCharArray())
            if (events != null) {
                for (ev in events) injectEvent(ev)
                if ((flags and RemoteInputProtocol.TEXT_FLAG_SUBMIT_IME) != 0) tapKey(KeyEvent.KEYCODE_ENTER)
                return
            }
        }
        if (!setClipboardPrivileged(text)) {
            val ctx = context
            if (ctx != null) {
                runCatching {
                    val cm = ctx.getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText("SonicRoute", text))
                }
            }
        }
        val now = SystemClock.uptimeMillis()
        val meta = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        injectEvent(
            KeyEvent(
                now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_V, 0, meta,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD
            )
        )
        injectEvent(
            KeyEvent(
                now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_V, 0, meta,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD
            )
        )
        if ((flags and RemoteInputProtocol.TEXT_FLAG_SUBMIT_IME) != 0) tapKey(KeyEvent.KEYCODE_ENTER)
    }

    private fun setClipboardPrivileged(text: String): Boolean {
        return runCatching {
            val sm = Class.forName("android.os.ServiceManager")
            val binder = sm.getMethod("getService", String::class.java).invoke(null, "clipboard") as? android.os.IBinder
                ?: return false
            val stub = Class.forName("android.content.IClipboard\$Stub")
            val svc = stub.getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder) ?: return false
            val clip = ClipData.newPlainText("SonicRoute", text)
            val pkg = "com.android.shell"
            val methods = svc.javaClass.methods.filter { it.name == "setPrimaryClip" }
            for (m in methods) {
                val p = m.parameterTypes
                val args: Array<Any?>? = when (p.size) {
                    2 -> if (p[0] == ClipData::class.java && p[1] == String::class.java) arrayOf(clip, pkg) else null
                    3 -> if (p[0] == ClipData::class.java && p[1] == String::class.java && p[2] == Int::class.javaPrimitiveType)
                        arrayOf(clip, pkg, 0) else null
                    4 -> if (p[0] == ClipData::class.java && p[1] == String::class.java && p[2] == String::class.java && p[3] == Int::class.javaPrimitiveType)
                        arrayOf(clip, pkg, null, 0) else null
                    5 -> if (p[0] == ClipData::class.java && p[1] == String::class.java && p[2] == String::class.java && p[3] == Int::class.javaPrimitiveType && p[4] == Int::class.javaPrimitiveType)
                        arrayOf(clip, pkg, null, 0, 0) else null
                    6 -> if (p[0] == ClipData::class.java && p[1] == String::class.java && p[2] == String::class.java && p[3] == Int::class.javaPrimitiveType && p[4] == Int::class.javaPrimitiveType && p[5] == Boolean::class.javaPrimitiveType)
                        arrayOf(clip, pkg, null, 0, 0, true) else null
                    else -> null
                }
                if (args != null) {
                    m.invoke(svc, *args)
                    return true
                }
            }
            false
        }.getOrDefault(false)
    }

    private fun resetAllOnLooper() {
        val now = SystemClock.uptimeMillis()
        if (touchPointers.isNotEmpty()) {
            dispatchTouchMotion(MotionEvent.ACTION_CANCEL, now)
            touchPointers.clear()
        }
        if (mousePointers.isNotEmpty()) {
            if (mouseDownTimeMs > 0L) {
                populatePointerArrays(mousePointers, MotionEvent.TOOL_TYPE_MOUSE)
                val ev = MotionEvent.obtain(
                    mouseDownTimeMs, now, MotionEvent.ACTION_CANCEL, mousePointers.size,
                    pointerProps, pointerCoords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0
                )
                injectMotionRecycling(ev)
            }
            mousePointers.clear()
        }
        touchDownTimeMs = 0L
        mouseDownTimeMs = 0L
        for (i in 0 until pressedKeys.size()) {
            val keyCode = pressedKeys.keyAt(i)
            val downTime = pressedKeys.valueAt(i)
            injectEvent(
                KeyEvent(
                    downTime, now, KeyEvent.ACTION_UP, keyCode, 0, 0,
                    KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD
                )
            )
        }
        pressedKeys.clear()
    }

    private fun injectEvent(event: InputEvent): Boolean {
        val (im, method) = resolveInputManager() ?: return false
        setDisplayId(event, Display.DEFAULT_DISPLAY)
        return try {
            (method.invoke(im, event, INJECT_MODE_ASYNC) as? Boolean) ?: true
        } catch (e: Exception) {
            val cause = e.cause ?: e
            if (cause is SecurityException) denied.set(true)
            false
        }
    }

    private fun setActionButton(event: MotionEvent, button: Int): Boolean {
        if (!resolvedActionButtonMethod) {
            resolvedActionButtonMethod = true
            cachedSetActionButton = runCatching {
                MotionEvent::class.java.getMethod("setActionButton", Int::class.javaPrimitiveType)
            }.getOrNull()
        }
        val m = cachedSetActionButton ?: return false
        return runCatching { m.invoke(event, button); true }.getOrDefault(false)
    }

    private fun setDisplayId(event: InputEvent, displayId: Int) {
        val m = cachedSetDisplayId ?: runCatching {
            InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
        }.getOrNull().also { cachedSetDisplayId = it }
        if (m != null) runCatching { m.invoke(event, displayId) }
    }

    private fun resolveInputManager(): Pair<Any, Method>? {
        val im = cachedInputManager
        val method = cachedInjectMethod
        if (im != null && method != null) return im to method
        val candidates = if (Build.VERSION.SDK_INT >= 34) {
            listOf("android.hardware.input.InputManagerGlobal", "android.hardware.input.InputManager")
        } else {
            listOf("android.hardware.input.InputManager", "android.hardware.input.InputManagerGlobal")
        }
        for (className in candidates) {
            val found = runCatching {
                val cls = Class.forName(className)
                val inst = cls.getMethod("getInstance").invoke(null) ?: return@runCatching null
                val inject = cls.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
                inst to inject
            }.getOrNull()
            if (found != null) {
                cachedInputManager = found.first
                cachedInjectMethod = found.second
                return found
            }
        }
        return null
    }

    companion object {
        private const val INJECT_MODE_ASYNC = 0
    }
}
