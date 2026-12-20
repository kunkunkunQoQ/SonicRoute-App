package org.sonicroute.platform

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import org.sonicroute.core.Backend
import org.sonicroute.core.NativeAppRoutingPipe
import org.sonicroute.core.RemoteInputProtocol
import rikka.shizuku.Shizuku
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * On-demand privileged RemoteInputEngine backed by either Shizuku UserService (UID 2000/0)
 * or Direct Root helper process (UID 0). Created only while an active SRAP remote-input session
 * is running and torn down immediately on close — zero idle background daemon processes.
 *
 * Optimizations:
 * - Single-syscall packed binary writes to DirectRoot LocalSocket (replaces 7 DataOutputStream writes)
 * - Pure oneway Binder calls on Shizuku hot path (eliminates per-move synchronous lastInjectionDenied IPC)
 * - Stateful continuous smooth pinch animation for Ctrl+Wheel zoom (prevents pointer collisions)
 */
internal class PrivilegedInputBridge(
    private val context: Context,
    private val backend: Backend,
    private val onDeniedOrLost: (reason: String) -> Unit
) : RemoteInputEngine, AutoCloseable {
    private val lock = Any()
    private val main = Handler(Looper.getMainLooper())
    private val closed = AtomicBoolean(false)
    private val deniedReported = AtomicBoolean(false)
    private val shizukuFirstTouchChecked = AtomicBoolean(false)

    // Shizuku path
    private var shizukuArgs: Shizuku.UserServiceArgs? = null
    private var shizukuConn: ServiceConnection? = null
    @Volatile private var shizukuService: IPrivilegedInput? = null

    // Direct root path (single-syscall pre-allocated packet buffer guarded by lock)
    private var rootServer: LocalServerSocket? = null
    private var rootSocket: LocalSocket? = null
    private var rootProcess: java.lang.Process? = null
    @Volatile private var rootOut: OutputStream? = null
    private val rootPacketBytes = ByteArray(32)
    private val rootPacketBuf = ByteBuffer.wrap(rootPacketBytes).order(ByteOrder.BIG_ENDIAN)

    // Stateful smooth continuous pinch (zero idle timers — only active during Ctrl+Wheel zoom)
    private val pinchLock = Any()
    private var pinchActive = false
    private var pinchCenterX = 0f
    private var pinchCenterY = 0f
    private var pinchCurrentHalf = 0f
    private var pinchTargetHalf = 0f
    private var pinchMinHalf = 18f
    private var pinchMaxHalf = 400f
    private var pinchLastWheelMs = 0L
    private var pinchTickScheduled = false

    private val pinchTickRunnable = object : Runnable {
        override fun run() {
            val stepAction: Int // 0 = stop, 1 = move, 2 = release
            val cx: Float
            val cy: Float
            val half: Float
            synchronized(pinchLock) {
                pinchTickScheduled = false
                if (!pinchActive || !isReady) {
                    pinchActive = false
                    return
                }
                val now = SystemClock.uptimeMillis()
                val diff = pinchTargetHalf - pinchCurrentHalf
                if (abs(diff) > 1.5f) {
                    pinchCurrentHalf += diff * 0.42f
                    if (abs(pinchTargetHalf - pinchCurrentHalf) <= 1.5f) {
                        pinchCurrentHalf = pinchTargetHalf
                    }
                    cx = pinchCenterX
                    cy = pinchCenterY
                    half = pinchCurrentHalf
                    stepAction = 1
                    pinchTickScheduled = true
                    main.postDelayed(this, PINCH_STEP_MS)
                } else if (now - pinchLastWheelMs >= PINCH_IDLE_RELEASE_MS) {
                    pinchActive = false
                    cx = pinchCenterX
                    cy = pinchCenterY
                    half = pinchCurrentHalf
                    stepAction = 2
                } else {
                    val waitMs = (PINCH_IDLE_RELEASE_MS - (now - pinchLastWheelMs)).coerceIn(12L, PINCH_IDLE_RELEASE_MS)
                    pinchTickScheduled = true
                    main.postDelayed(this, waitMs)
                    return
                }
            }
            val dx = half * 0.707f
            val dy = half * 0.707f
            if (stepAction == 1) {
                sendTouch(RemoteInputProtocol.TOUCH_MOVE, PINCH_P1, cx - dx, cy - dy, 1f, 0, 0, false)
                sendTouch(RemoteInputProtocol.TOUCH_MOVE, PINCH_P2, cx + dx, cy + dy, 1f, 0, 0, false)
            } else if (stepAction == 2) {
                sendTouch(RemoteInputProtocol.TOUCH_UP, PINCH_P2, cx + dx, cy + dy, 0f, 0, 0, false)
                sendTouch(RemoteInputProtocol.TOUCH_UP, PINCH_P1, cx - dx, cy - dy, 0f, 0, 0, false)
            }
        }
    }

    @Volatile private var readyFlag = false

    override val kind: RemoteInputEngineKind = RemoteInputEngineKind.PRIVILEGED
    override val maxPointers: Int = RemoteInputProtocol.MAX_POINTERS
    override val keysMode: String = "full"
    override val supportsWake: Boolean = true
    override val isReady: Boolean get() = readyFlag && !closed.get() && !deniedReported.get()

    /** Synchronously binds and probes the privileged input backend (bounded to 3.5s). Returns reason on failure or null on success. */
    fun connectAndProbe(): String? {
        if (closed.get()) return "closed"
        return when (backend) {
            Backend.SHIZUKU_SHELL, Backend.SHIZUKU_ROOT -> connectShizuku()
            Backend.DIRECT_ROOT -> connectDirectRoot()
            Backend.STANDARD -> "backend_not_privileged"
        }
    }

    private fun connectShizuku(): String? {
        if (Shizuku.getBinder()?.isBinderAlive != true) return "shizuku_unavailable"
        val latch = CountDownLatch(1)
        var connectedSvc: IPrivilegedInput? = null
        val args = Shizuku.UserServiceArgs(ComponentName(context, PrivilegedInputService::class.java))
            .daemon(false)
            .processNameSuffix("input")
            .debuggable(false)
            .version(2)
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val iface = service?.let(IPrivilegedInput.Stub::asInterface)
                connectedSvc = iface
                shizukuService = iface
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                shizukuService = null
                readyFlag = false
                reportLoss("shizuku_disconnected")
            }
        }
        synchronized(lock) {
            if (closed.get()) return "closed"
            shizukuArgs = args
            shizukuConn = conn
        }
        val bound = runCatching { Shizuku.bindUserService(args, conn); true }.getOrDefault(false)
        if (!bound) {
            close()
            return "shizuku_bind_failed"
        }
        if (!latch.await(3500L, TimeUnit.MILLISECONDS)) {
            close()
            return "shizuku_bind_timeout"
        }
        val svc = connectedSvc ?: run {
            close()
            return "shizuku_service_null"
        }
        val ok = runCatching { svc.probe() }.getOrDefault(false)
        if (!ok) {
            close()
            return if (backend == Backend.SHIZUKU_SHELL) "miui_security_input_disabled" else "privileged_input_denied"
        }
        readyFlag = true
        return null
    }

    private fun connectDirectRoot(): String? {
        val wire = NativeAppRoutingPipe
        val apk = runCatching { NativeAppRoutingIdentity.apk(context) }.getOrNull() ?: return "apk_path_unavailable"
        val signers = runCatching { NativeAppRoutingIdentity.signers(context, apk) }.getOrNull() ?: return "apk_signer_unavailable"
        val address = with(wire) { "sonicroute-input-" + random().hex() }
        val nonce = wire.random()
        val acceptDone = AtomicBoolean(false)
        try {
            val listener = synchronized(lock) {
                if (closed.get()) return "closed"
                LocalServerSocket(address).also { rootServer = it }
            }
            val child = ProcessBuilder("su", "-c", "CLASSPATH=$apk exec /system/bin/app_process /system/bin ${DirectRootInputHelper.ENTRY}")
                .redirectOutput(File("/dev/null"))
                .redirectError(File("/dev/null"))
                .start()
            synchronized(lock) {
                if (closed.get()) {
                    child.destroyForcibly()
                    return "closed"
                }
                rootProcess = child
            }
            thread(name = "SonicRoute-root-input-accept-guard", isDaemon = true) {
                val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(4000L)
                while (!acceptDone.get() && !closed.get()) {
                    if (!child.isAlive || System.nanoTime() >= deadline) {
                        if (acceptDone.compareAndSet(false, true)) {
                            runCatching { Os.shutdown(listener.fileDescriptor, OsConstants.SHUT_RDWR) }
                            runCatching { listener.close() }
                        }
                        break
                    }
                    try { Thread.sleep(25L) } catch (_: InterruptedException) { break }
                }
            }
            DataOutputStream(child.outputStream).use { boot ->
                boot.writeInt(DirectRootInputHelper.MAGIC)
                wire.text(boot, address)
                boot.write(nonce)
                boot.write(signers)
                boot.flush()
            }
            val channel = listener.accept()
            acceptDone.set(true)
            synchronized(lock) {
                if (closed.get()) {
                    channel.close()
                    return "closed"
                }
                rootSocket = channel
                rootServer = null
                runCatching { listener.close() }
            }
            channel.soTimeout = 3500
            if (channel.peerCredentials.uid != 0) {
                close()
                return "root_uid_unverified"
            }
            val input = DataInputStream(channel.inputStream)
            if (input.readInt() != DirectRootInputHelper.MAGIC) {
                close()
                return "root_magic_mismatch"
            }
            val echoedNonce = ByteArray(32).also(input::readFully)
            val echoedSigners = ByteArray(32).also(input::readFully)
            if (!wire.rootProof(0, nonce, echoedNonce, signers, echoedSigners)) {
                close()
                return "root_proof_failed"
            }
            val rawOut = channel.outputStream
            rawOut.write(DirectRootInputHelper.CMD_PROBE)
            rawOut.flush()
            val replyType = input.read()
            val probeOk = replyType == DirectRootInputHelper.REPLY_PROBE && input.read() == 1
            if (!probeOk) {
                close()
                return "privileged_input_denied"
            }
            channel.soTimeout = 0
            rootOut = rawOut
            readyFlag = true
            thread(name = "SonicRoute-root-input-watch", isDaemon = true) {
                try {
                    while (!closed.get()) {
                        val b = input.read()
                        if (b == DirectRootInputHelper.REPLY_DENIED) {
                            reportLoss("miui_input_denied")
                            break
                        }
                        if (b == -1) {
                            reportLoss("root_input_closed")
                            break
                        }
                    }
                } catch (_: Exception) {
                    reportLoss("root_input_closed")
                }
            }
            return null
        } catch (_: Exception) {
            acceptDone.set(true)
            close()
            return "root_input_start_failed"
        } finally {
            acceptDone.set(true)
            nonce.fill(0)
        }
    }

    override fun dispatch(command: RemoteInputProtocol.Command, geometry: DisplayGeometry): Boolean {
        if (!isReady) return false
        return when (command) {
            is RemoteInputProtocol.Command.Touch -> {
                val x = RemoteInputProtocol.mapNormalizedToPixel(command.normX, geometry.width)
                val y = RemoteInputProtocol.mapNormalizedToPixel(command.normY, geometry.height)
                val p = command.pressure / 65535f
                sendTouch(
                    command.action,
                    command.pointerId,
                    x,
                    y,
                    p,
                    command.actionButton,
                    command.buttons,
                    command.isMouse
                )
            }
            is RemoteInputProtocol.Command.Scroll -> {
                val x = RemoteInputProtocol.mapNormalizedToPixel(command.normX, geometry.width)
                val y = RemoteInputProtocol.mapNormalizedToPixel(command.normY, geometry.height)
                sendScroll(x, y, command.hDelta / 1000f, command.vDelta / 1000f, command.buttons)
            }
            is RemoteInputProtocol.Command.NavAction -> sendNav(command.navCode)
            is RemoteInputProtocol.Command.KeyEvent -> sendKey(command.action, command.keyCode, command.repeat, command.metaState)
            is RemoteInputProtocol.Command.TextCommit -> sendText(command.text, command.flags)
            is RemoteInputProtocol.Command.PinchGesture -> {
                dispatchContinuousPinch(command, geometry)
                true
            }
            RemoteInputProtocol.Command.PointerReset -> {
                cancelActivePinch()
                resetAll()
                true
            }
        }
    }

    private fun dispatchContinuousPinch(cmd: RemoteInputProtocol.Command.PinchGesture, geometry: DisplayGeometry) {
        val cx = RemoteInputProtocol.mapNormalizedToPixel(cmd.centerX, geometry.width)
        val cy = RemoteInputProtocol.mapNormalizedToPixel(cmd.centerY, geometry.height)
        val minExtent = minOf(geometry.width, geometry.height).toFloat().coerceAtLeast(100f)
        val minHalf = 22f
        val maxHalf = (minExtent * 0.44f).coerceAtLeast(minHalf + 40f)
        val halfStart = (cmd.startSpan.toFloat() / 65535f * minExtent * 0.5f).coerceIn(minHalf, maxHalf)
        val halfEnd = (cmd.endSpan.toFloat() / 65535f * minExtent * 0.5f).coerceIn(minHalf, maxHalf)
        val delta = halfEnd - halfStart
        val now = SystemClock.uptimeMillis()

        var needDown = false
        val downCx: Float
        val downCy: Float
        val downHalf: Float
        synchronized(pinchLock) {
            pinchMinHalf = minHalf
            pinchMaxHalf = maxHalf
            pinchLastWheelMs = now
            if (!pinchActive) {
                pinchActive = true
                pinchCenterX = cx
                pinchCenterY = cy
                pinchCurrentHalf = halfStart
                pinchTargetHalf = halfEnd
                needDown = true
            } else {
                // Smoothly extend active two-finger pinch without lifting/re-pressing pointers
                pinchTargetHalf = (pinchTargetHalf + delta * 0.65f).coerceIn(pinchMinHalf, pinchMaxHalf)
            }
            downCx = pinchCenterX
            downCy = pinchCenterY
            downHalf = pinchCurrentHalf
            if (!pinchTickScheduled) {
                pinchTickScheduled = true
                main.postDelayed(pinchTickRunnable, PINCH_STEP_MS)
            }
        }
        if (needDown) {
            val dx = downHalf * 0.707f
            val dy = downHalf * 0.707f
            sendTouch(RemoteInputProtocol.TOUCH_DOWN, PINCH_P1, downCx - dx, downCy - dy, 1f, 0, 0, false)
            sendTouch(RemoteInputProtocol.TOUCH_DOWN, PINCH_P2, downCx + dx, downCy + dy, 1f, 0, 0, false)
        }
    }

    private fun cancelActivePinch() {
        val wasActive: Boolean
        val cx: Float
        val cy: Float
        val half: Float
        synchronized(pinchLock) {
            wasActive = pinchActive
            pinchActive = false
            pinchTickScheduled = false
            cx = pinchCenterX
            cy = pinchCenterY
            half = pinchCurrentHalf
        }
        main.removeCallbacks(pinchTickRunnable)
        if (wasActive && isReady) {
            val dx = half * 0.707f
            val dy = half * 0.707f
            sendTouch(RemoteInputProtocol.TOUCH_CANCEL, PINCH_P2, cx + dx, cy + dy, 0f, 0, 0, false)
            sendTouch(RemoteInputProtocol.TOUCH_CANCEL, PINCH_P1, cx - dx, cy - dy, 0f, 0, 0, false)
        }
    }

    override fun releasePointer(pointerId: Int, normX: Int, normY: Int, geometry: DisplayGeometry) {
        if (!isReady) return
        sendTouch(
            RemoteInputProtocol.TOUCH_CANCEL,
            pointerId,
            RemoteInputProtocol.mapNormalizedToPixel(normX, geometry.width),
            RemoteInputProtocol.mapNormalizedToPixel(normY, geometry.height),
            0f,
            0,
            0,
            false
        )
    }

    override fun releaseKey(keyCode: Int, metaState: Int) {
        if (!isReady) return
        sendKey(RemoteInputProtocol.KEY_UP, keyCode, 0, metaState)
    }

    override fun resetAll() {
        cancelActivePinch()
        val svc = shizukuService
        if (svc != null) {
            runCatching { svc.resetAll() }
            return
        }
        writeRootPacket(1) { it.put(DirectRootInputHelper.CMD_RESET.toByte()) }
    }

    private fun sendTouch(
        action: Int,
        pointerId: Int,
        x: Float,
        y: Float,
        pressure: Float,
        actionButton: Int,
        buttons: Int,
        isMouse: Boolean
    ): Boolean {
        val svc = shizukuService
        if (svc != null) {
            val checkDeniedOnce = action == RemoteInputProtocol.TOUCH_DOWN && shizukuFirstTouchChecked.compareAndSet(false, true)
            return callShizuku(checkDeniedAfter = checkDeniedOnce) {
                svc.injectTouchV2(action, pointerId, x, y, pressure, actionButton, buttons, isMouse)
            }
        }
        return writeRootPacket(24) { buf ->
            buf.put(DirectRootInputHelper.CMD_TOUCH_V2.toByte())
            buf.put(action.toByte())
            buf.put(pointerId.toByte())
            buf.putFloat(x)
            buf.putFloat(y)
            buf.putFloat(pressure)
            buf.putInt(actionButton)
            buf.putInt(buttons)
            buf.put((if (isMouse) 1 else 0).toByte())
        }
    }

    private fun sendScroll(x: Float, y: Float, h: Float, v: Float, buttons: Int): Boolean {
        val svc = shizukuService
        if (svc != null) {
            return callShizuku(checkDeniedAfter = false) { svc.injectScrollV2(x, y, h, v, buttons) }
        }
        return writeRootPacket(21) { buf ->
            buf.put(DirectRootInputHelper.CMD_SCROLL_V2.toByte())
            buf.putFloat(x)
            buf.putFloat(y)
            buf.putFloat(h)
            buf.putFloat(v)
            buf.putInt(buttons)
        }
    }

    private fun sendKey(action: Int, keyCode: Int, repeat: Int, metaState: Int): Boolean {
        val svc = shizukuService
        if (svc != null) {
            return callShizuku(checkDeniedAfter = false) { svc.injectKey(action, keyCode, repeat, metaState) }
        }
        return writeRootPacket(11) { buf ->
            buf.put(DirectRootInputHelper.CMD_KEY.toByte())
            buf.put(action.toByte())
            buf.putInt(keyCode)
            buf.put(repeat.toByte())
            buf.putInt(metaState)
        }
    }

    private fun sendNav(navCode: Int): Boolean {
        val svc = shizukuService
        if (svc != null) {
            return callShizuku(checkDeniedAfter = false) { svc.injectNav(navCode) }
        }
        return writeRootPacket(2) { buf ->
            buf.put(DirectRootInputHelper.CMD_NAV.toByte())
            buf.put(navCode.toByte())
        }
    }

    private fun sendText(text: String, flags: Int): Boolean {
        val svc = shizukuService
        if (svc != null) {
            return callShizuku(checkDeniedAfter = false) { svc.injectText(text, flags) }
        }
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size !in 1..2048) return false
        val packet = ByteArray(4 + bytes.size)
        packet[0] = DirectRootInputHelper.CMD_TEXT.toByte()
        packet[1] = flags.toByte()
        packet[2] = ((bytes.size ushr 8) and 0xFF).toByte()
        packet[3] = (bytes.size and 0xFF).toByte()
        System.arraycopy(bytes, 0, packet, 4, bytes.size)
        return synchronized(lock) {
            val out = rootOut ?: return false
            try {
                out.write(packet, 0, packet.size)
                true
            } catch (_: Exception) {
                reportLoss("root_io_error")
                false
            }
        }
    }

    private inline fun callShizuku(checkDeniedAfter: Boolean, block: () -> Unit): Boolean {
        val svc = shizukuService ?: return false
        return try {
            block()
            if (checkDeniedAfter && svc.lastInjectionDenied()) {
                reportLoss("miui_input_denied")
                return false
            }
            true
        } catch (_: Exception) {
            reportLoss("shizuku_error")
            false
        }
    }

    private inline fun writeRootPacket(length: Int, fill: (ByteBuffer) -> Unit): Boolean = synchronized(lock) {
        val out = rootOut ?: return false
        try {
            rootPacketBuf.clear()
            fill(rootPacketBuf)
            out.write(rootPacketBytes, 0, length)
            true
        } catch (_: Exception) {
            reportLoss("root_io_error")
            false
        }
    }

    private fun reportLoss(reason: String) {
        if (!closed.get() && deniedReported.compareAndSet(false, true)) {
            readyFlag = false
            main.post { onDeniedOrLost(reason) }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        readyFlag = false
        synchronized(pinchLock) {
            pinchActive = false
            pinchTickScheduled = false
        }
        main.removeCallbacks(pinchTickRunnable)
        val args: Shizuku.UserServiceArgs?
        val conn: ServiceConnection?
        val svc: IPrivilegedInput?
        synchronized(lock) {
            args = shizukuArgs
            conn = shizukuConn
            svc = shizukuService
            shizukuArgs = null
            shizukuConn = null
            shizukuService = null
            rootOut?.let { out ->
                runCatching {
                    out.write(DirectRootInputHelper.CMD_STOP)
                    out.flush()
                }
            }
            rootOut = null
            runCatching { rootSocket?.close() }
            rootSocket = null
            runCatching { rootServer?.close() }
            rootServer = null
            val proc = rootProcess
            rootProcess = null
            if (proc != null) {
                runCatching {
                    if (!proc.waitFor(250L, TimeUnit.MILLISECONDS)) {
                        proc.destroyForcibly()
                    }
                }
            }
        }
        runCatching { svc?.resetAll() }
        if (args != null && conn != null) {
            runCatching { Shizuku.unbindUserService(args, conn, true) }
        }
    }

    private companion object {
        const val PINCH_P1 = 8
        const val PINCH_P2 = 9
        const val PINCH_STEP_MS = 12L
        const val PINCH_IDLE_RELEASE_MS = 160L
    }
}
