package org.sonicroute.platform

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Looper
import android.os.Process
import org.sonicroute.core.NativeAppRoutingPipe
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import kotlin.system.exitProcess

/**
 * Authenticated UID-0 app_process entry for direct-root remote screen input during an active SRAP mirror session.
 * Accepts only structured binary input opcodes from the owning SonicRoute APK UID and exits immediately on close.
 * Uses buffered binary socket reads and inline synchronous injection (zero extra HandlerThread hop, matching ADB InputController).
 */
object DirectRootInputHelper {
    const val ENTRY = "org.sonicroute.platform.DirectRootInputHelper"
    const val MAGIC = 0x5352494E // "SRIN"

    const val CMD_PROBE = 1
    const val CMD_TOUCH = 2
    const val CMD_SCROLL = 3
    const val CMD_KEY = 4
    const val CMD_NAV = 5
    const val CMD_TEXT = 6
    const val CMD_RESET = 7
    const val CMD_STOP = 8
    const val CMD_TOUCH_V2 = 9
    const val CMD_SCROLL_V2 = 10

    const val REPLY_PROBE = 1
    const val REPLY_DENIED = 2

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.isNotEmpty() || Process.myUid() != 0) exitProcess(1)
        val result = runCatching { run() }
        exitProcess(if (result.isSuccess) 0 else 1)
    }

    private fun run() {
        val wire = NativeAppRoutingPipe
        val boot = DataInputStream(System.`in`)
        require(boot.readInt() == MAGIC)
        val address = wire.text(boot)
        require(address.matches(Regex("sonicroute-input-[a-f0-9]{64}")))
        val nonce = ByteArray(32).also(boot::readFully)
        val expectedSigners = ByteArray(32).also(boot::readFully)
        require(boot.read() == -1)

        LocalSocket().use { socket ->
            socket.connect(LocalSocketAddress(address, LocalSocketAddress.Namespace.ABSTRACT))
            socket.soTimeout = 5000
            val owner = socket.peerCredentials.uid
            require(owner % 100000 in Process.FIRST_APPLICATION_UID..Process.LAST_APPLICATION_UID)
            if (Looper.myLooper() == null) Looper.prepareMainLooper()
            val context = ownerContext(owner)
            val actualApk = NativeAppRoutingIdentity.apk(context)
            require(actualApk == System.getenv("CLASSPATH"))
            val signers = NativeAppRoutingIdentity.signers(context, actualApk)
            require(MessageDigest.isEqual(signers, expectedSigners))

            val input = DataInputStream(BufferedInputStream(socket.inputStream, 4096))
            val out = DataOutputStream(socket.outputStream)
            out.writeInt(MAGIC)
            out.write(nonce)
            out.write(signers)
            out.flush()
            nonce.fill(0)
            socket.soTimeout = 0

            val service = PrivilegedInputService(context, directInline = true)
            var notifiedDenied = false
            try {
                while (true) {
                    when (input.read()) {
                        -1, CMD_STOP -> break
                        CMD_PROBE -> {
                            val ok = service.probe()
                            out.writeByte(REPLY_PROBE)
                            out.writeByte(if (ok) 1 else 0)
                            out.flush()
                            if (!ok) break
                        }
                        CMD_TOUCH -> {
                            val action = input.readUnsignedByte()
                            val ptr = input.readUnsignedByte()
                            val x = input.readFloat()
                            val y = input.readFloat()
                            val p = input.readFloat()
                            val buttons = input.readInt()
                            service.injectTouch(action, ptr, x, y, p, buttons)
                        }
                        CMD_TOUCH_V2 -> {
                            val action = input.readUnsignedByte()
                            val ptr = input.readUnsignedByte()
                            val x = input.readFloat()
                            val y = input.readFloat()
                            val p = input.readFloat()
                            val actionButton = input.readInt()
                            val buttons = input.readInt()
                            val flags = input.readUnsignedByte()
                            service.injectTouchV2(action, ptr, x, y, p, actionButton, buttons, (flags and 1) != 0)
                        }
                        CMD_SCROLL -> {
                            val x = input.readFloat()
                            val y = input.readFloat()
                            val h = input.readFloat()
                            val v = input.readFloat()
                            service.injectScroll(x, y, h, v)
                        }
                        CMD_SCROLL_V2 -> {
                            val x = input.readFloat()
                            val y = input.readFloat()
                            val h = input.readFloat()
                            val v = input.readFloat()
                            val buttons = input.readInt()
                            service.injectScrollV2(x, y, h, v, buttons)
                        }
                        CMD_KEY -> {
                            val action = input.readUnsignedByte()
                            val keyCode = input.readInt()
                            val repeat = input.readUnsignedByte()
                            val meta = input.readInt()
                            service.injectKey(action, keyCode, repeat, meta)
                        }
                        CMD_NAV -> {
                            val nav = input.readUnsignedByte()
                            service.injectNav(nav)
                        }
                        CMD_TEXT -> {
                            val flags = input.readUnsignedByte()
                            val len = input.readUnsignedShort()
                            require(len in 1..2048)
                            val bytes = ByteArray(len)
                            input.readFully(bytes)
                            service.injectText(String(bytes, Charsets.UTF_8), flags)
                        }
                        CMD_RESET -> service.resetAll()
                        else -> break
                    }
                    if (!notifiedDenied && service.lastInjectionDenied()) {
                        notifiedDenied = true
                        out.writeByte(REPLY_DENIED)
                        out.flush()
                    }
                }
            } finally {
                service.resetAll()
            }
        }
    }

    private fun ownerContext(uid: Int): Context {
        val framework = Class.forName("android.app.ActivityThread")
        val thread = framework.getMethod("systemMain").invoke(null)
        val system = framework.getMethod("getSystemContext").invoke(thread) as Context
        val user = android.os.UserHandle.getUserHandleForUid(uid)
        val ctx = runCatching {
            Context::class.java.getMethod(
                "createPackageContextAsUser",
                String::class.java,
                Int::class.javaPrimitiveType,
                android.os.UserHandle::class.java
            ).invoke(system, NativeAppRoutingPipe.OWNER, 0, user) as Context
        }.getOrElse { system.createPackageContext(NativeAppRoutingPipe.OWNER, 0) }
        val pm = ctx.packageManager
        require(pm.getPackageUid(NativeAppRoutingPipe.OWNER, 0) == uid &&
            pm.getPackagesForUid(uid)?.singleOrNull() == NativeAppRoutingPipe.OWNER)
        return ctx
    }
}
