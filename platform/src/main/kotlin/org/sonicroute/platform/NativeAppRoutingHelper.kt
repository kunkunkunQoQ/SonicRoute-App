package org.sonicroute.platform

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.os.UserHandle
import org.sonicroute.core.DirectPlaybackLease
import org.sonicroute.core.LocalCopyGain
import org.sonicroute.core.NativeAppRoutingPipe
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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
            require(operation == wire.APPLY || operation == wire.OBSERVE || operation == wire.COPY || operation == wire.COPY_MULTI)
            val pkg = wire.text(input)
            val uid = input.readInt()
            val signer = wire.text(input)
            require(wire.validPackage(pkg) && signer.matches(Regex("[0-9a-f]{64}")))
            val outputs = when (operation) {
                wire.OBSERVE -> emptyList()
                wire.COPY_MULTI -> {
                    val count = input.readUnsignedByte()
                    require(count in 1..wire.MAX_COPY_TARGETS)
                    List(count) {
                        val id = input.readInt()
                        val type = input.readInt()
                        require(id > 0 && type > 0)
                        NativeAppOutput(id, type, wire.text(input), "")
                    }
                }
                else -> {
                    val id = input.readInt()
                    val type = input.readInt()
                    require(id > 0 && type > 0)
                    listOf(NativeAppOutput(id, type, wire.text(input), ""))
                }
            }
            val primaryOutput = outputs.firstOrNull()
            socket.soTimeout = 0
            val lease = DirectPlaybackLease(SystemClock.elapsedRealtime())
            val service = NativeAppRoutingService(context, if (primaryOutput != null) lease else null)
            val stop = CountDownLatch(1)
            val deadline = Handler(service.callbackLooper)
            val closing = AtomicBoolean(false)
            val checkAccess = object : Runnable {
                override fun run() {
                    if (closing.get()) return
                    val now = SystemClock.elapsedRealtime()
                    if (lease.expired(now)) {
                        service.expireDirectLease()
                        return
                    }
                    val playing = service.canContinueDirectPlayback()
                    val ticket = if (playing) lease.request(now) else null
                    if (ticket != null) {
                        try {
                            synchronized(out) {
                                out.writeByte(wire.REQUEST_ROOT_CHECK)
                                out.writeLong(ticket)
                                out.flush()
                            }
                        } catch (_: java.io.IOException) {
                            service.expireDirectLease()
                            return
                        }
                    }
                    deadline.postDelayed(this, lease.nextDelay(SystemClock.elapsedRealtime(), playing))
                }
            }
            val observer = object : INativeAppRouteObserver.Stub() {
                override fun routeState(phase: String, reason: String, originalDeviceIds: IntArray, actualDeviceIds: IntArray) {
                    runCatching { synchronized(out) {
                        require(wire.acceptsResult(operation, phase))
                        out.writeByte(wire.STATE); wire.text(out, phase); wire.text(out, reason)
                        wire.ids(out, originalDeviceIds); wire.ids(out, actualDeviceIds); out.flush()
                    } }
                    if (phase == "verified" || phase == "copy_verified") {
                        deadline.removeCallbacks(checkAccess)
                        deadline.post(checkAccess)
                    }
                    if (!wire.ongoing(phase)) runCatching { socket.shutdownInput() }
                }
                override fun copyGainApplied(targetDeviceId: Int, requestId: Long, percent: Int) {
                    if (!wire.isCopyOperation(operation) || targetDeviceId != primaryOutput?.id) return
                    runCatching { synchronized(out) {
                        out.writeByte(wire.COPY_GAIN_APPLIED)
                        wire.copyGain(out, targetDeviceId, LocalCopyGain(requestId, percent))
                        out.flush()
                    } }
                }
            }
            if (primaryOutput != null) deadline.postDelayed(checkAccess, DirectPlaybackLease.WINDOW_MS)
            try {
                if (primaryOutput == null) service.readOwned(owner, pkg, uid, signer, observer)
                else if (operation == wire.COPY_MULTI) service.applyCopyMultiOwned(owner, pkg, uid, signer, outputs, observer)
                else if (operation == wire.COPY) service.applyCopyOwned(owner, pkg, uid, signer, primaryOutput.id, primaryOutput.type, primaryOutput.address, observer)
                else service.applyOwned(owner, pkg, uid, signer, primaryOutput.id, primaryOutput.type, primaryOutput.address, observer)
                while (true) {
                    when (input.read()) {
                        -1 -> break
                        wire.RESTORE -> {
                            require(primaryOutput != null)
                            service.restoreOwned(owner, observer)
                            require(input.read() == -1)
                            break
                        }
                        wire.SET_COPY_GAIN -> {
                            val (target, gain) = wire.copyGain(input)
                            require(wire.isCopyOperation(operation) && target == primaryOutput?.id && gain.requestId > 0)
                            service.setCopyGainOwned(owner, pkg, target, gain, observer)
                        }
                        wire.ROOT_CHECK_PASSED -> {
                            require(primaryOutput != null)
                            val ticket = input.readLong()
                            require(ticket > 0)
                            deadline.post {
                                if (closing.get()) return@post
                                val now = SystemClock.elapsedRealtime()
                                val playing = service.canContinueDirectPlayback()
                                if (!lease.confirm(ticket, now, playing)) {
                                    service.expireDirectLease()
                                    return@post
                                }
                                deadline.removeCallbacks(checkAccess)
                                deadline.postDelayed(checkAccess, lease.nextDelay(now, playing))
                            }
                        }
                        else -> error("Unknown route instruction")
                    }
                }
            } finally {
                closing.set(true)
                deadline.removeCallbacksAndMessages(null)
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
