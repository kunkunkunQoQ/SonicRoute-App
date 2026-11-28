package org.sonicroute.platform

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.UserHandle
import org.sonicroute.core.LocalCopyGain
import org.sonicroute.core.NativeAppRoutingPipe
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/** Fixed app_process entry for one local MEDIA selection, its copy gain and release. */
object NativeAppRoutingHelper {
    @JvmStatic fun main(args: Array<String>) {
        if (args.isNotEmpty() || Process.myUid() != 0) exitProcess(1)
        val result = runCatching { run() }
        exitProcess(if (result.isSuccess) 0 else 1)
    }

    private fun run() {
        val wire = NativeAppRoutingPipe
        val boot = DataInputStream(System.`in`)
        require(boot.readInt() == wire.MAGIC)
        val address = wire.text(boot)
        require(address.matches(Regex("sonicroute-route-[a-f0-9]{64}")))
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
            val input = DataInputStream(socket.inputStream)
            val out = DataOutputStream(socket.outputStream)
            out.writeInt(wire.MAGIC); out.write(nonce); out.write(signers); out.flush()
            nonce.fill(0)
            val operation = input.readUnsignedByte()
            require(operation == wire.APPLY || operation == wire.OBSERVE || operation == wire.COPY)
            val pkg = wire.text(input)
            val uid = input.readInt()
            val signer = wire.text(input)
            require(wire.validPackage(pkg) && signer.matches(Regex("[0-9a-f]{64}")))
            val output = if (operation != wire.OBSERVE) {
                val id = input.readInt()
                val type = input.readInt()
                require(id > 0 && type > 0)
                NativeAppOutput(id, type, wire.text(input), "")
            } else null
            socket.soTimeout = 0
            val service = NativeAppRoutingService(context)
            val stop = CountDownLatch(1)
            val observer = object : INativeAppRouteObserver.Stub() {
                override fun routeState(phase: String, reason: String, originalDeviceIds: IntArray, actualDeviceIds: IntArray) {
                    runCatching { synchronized(out) {
                        require(wire.acceptsResult(operation, phase))
                        out.writeByte(wire.STATE); wire.text(out, phase); wire.text(out, reason)
                        wire.ids(out, originalDeviceIds); wire.ids(out, actualDeviceIds); out.flush()
                    } }
                    if (!wire.ongoing(phase)) runCatching { socket.shutdownInput() }
                }
                override fun copyGainApplied(targetDeviceId: Int, requestId: Long, percent: Int) {
                    if (operation != wire.COPY || targetDeviceId != output?.id) return
                    runCatching { synchronized(out) {
                        out.writeByte(wire.COPY_GAIN_APPLIED)
                        wire.copyGain(out, targetDeviceId, LocalCopyGain(requestId, percent))
                        out.flush()
                    } }
                }
            }
            val deadline = Handler(service.callbackLooper)
            val expire = Runnable { service.expireDirectLease() }
            deadline.postDelayed(expire, wire.LEASE_MS)
            try {
                if (output == null) service.readOwned(owner, pkg, uid, signer, observer)
                else if (operation == wire.COPY) service.applyCopyOwned(owner, pkg, uid, signer, output.id, output.type, output.address, observer)
                else service.applyOwned(owner, pkg, uid, signer, output.id, output.type, output.address, observer)
                while (true) {
                    when (input.read()) {
                        -1 -> break
                        wire.RESTORE -> {
                            require(output != null)
                            service.restoreOwned(owner, observer)
                            require(input.read() == -1)
                            break
                        }
                        wire.SET_COPY_GAIN -> {
                            val (target, gain) = wire.copyGain(input)
                            require(operation == wire.COPY && target == output?.id && gain.requestId > 0)
                            service.setCopyGainOwned(owner, pkg, target, gain, observer)
                        }
                        else -> error("Unknown route instruction")
                    }
                }
            } finally {
                deadline.removeCallbacks(expire)
                service.shutdown(stop::countDown)
                stop.await(3, TimeUnit.SECONDS)
            }
        }
    }

    private fun ownerContext(owner: Int): Context {
        // Standalone app_process has no Application. Bootstrap framework access as the real process
        // UID and resolve only the signed app belonging to our kernel-authenticated socket peer.
        val framework = Class.forName("android.app.ActivityThread")
        val thread = framework.getMethod("systemMain").invoke(null)
        val system = framework.getMethod("getSystemContext").invoke(thread) as Context
        val user = UserHandle.getUserHandleForUid(owner)
        val ctx = runCatching {
            Context::class.java.getMethod("createPackageContextAsUser", String::class.java, Int::class.javaPrimitiveType, UserHandle::class.java)
                .invoke(system, NativeAppRoutingPipe.OWNER, 0, user) as Context
        }.getOrElse { system.createPackageContext(NativeAppRoutingPipe.OWNER, 0) }
        val pm = ctx.packageManager
        require(pm.getPackageUid(NativeAppRoutingPipe.OWNER, 0) == owner && pm.getPackagesForUid(owner)?.singleOrNull() == NativeAppRoutingPipe.OWNER)
        return ctx
    }
}
