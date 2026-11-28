package org.sonicroute.platform

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Process
import android.system.Os
import android.system.OsConstants
import org.sonicroute.core.AppCatalogEntry
import org.sonicroute.core.BackendReading
import org.sonicroute.core.BackendStatus
import org.sonicroute.core.LocalCopyGain
import org.sonicroute.core.NativeAppRoutingPipe
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

internal class NativeDirectAppRouting(private val context: Context, private val app: AppCatalogEntry, private val signer: String, private val outputs: List<NativeAppOutput>,
                                      private val operation: Int,
                                      private val observer: INativeAppRouteObserver, private val connected: () -> Unit,
                                      private val authorizationLost: (BackendReading) -> Unit,
                                      private val disconnected: () -> Unit) : AutoCloseable {
    private val primaryOutput: NativeAppOutput? get() = outputs.firstOrNull()
    private val lock = Any()
    private val closed = AtomicBoolean()
    private var server: LocalServerSocket? = null
    private var socket: LocalSocket? = null
    private var process: java.lang.Process? = null
    private var writer: DataOutputStream? = null
    private var accessProbe: DirectRootProbe? = null
    private var restoreRequested = false
    private var failureReason = "unverified_caller"

    fun start() { thread(name = "SonicRoute-owned-root-route") {
        try { connect() } catch (_: Exception) {
            if (!closed.get()) observer.routeState("error", failureReason, intArrayOf(), intArrayOf())
        } finally { close(); disconnected() }
    } }

    private fun connect() {
        val wire = NativeAppRoutingPipe
        require(context.packageName == wire.OWNER && context.packageManager.getPackagesForUid(Process.myUid())?.singleOrNull() == wire.OWNER)
        require(wire.validPackage(app.packageName))
        val apk = NativeAppRoutingIdentity.apk(context)
        val signers = NativeAppRoutingIdentity.signers(context, apk)
        failureReason = "backend_unavailable"
        val address = with(wire) { "sonicroute-route-" + random().hex() }
        val nonce = wire.random()
        try {
            val listener = synchronized(lock) {
                if (closed.get()) return
                LocalServerSocket(address).also { server = it }
            }
            // The only substituted value is the canonical PackageManager install path, restricted
            // to /data/app/.../base.apk and a shell-safe alphabet. All selections stay on the socket.
            val child = ProcessBuilder("su", "-c", "CLASSPATH=$apk exec /system/bin/app_process /system/bin ${wire.ENTRY}")
                .redirectOutput(File("/dev/null")).redirectError(File("/dev/null")).start()
            synchronized(lock) {
                if (closed.get()) { child.destroyForcibly(); return }
                process = child
            }
            DataOutputStream(child.outputStream).use { out ->
                out.writeInt(wire.MAGIC); wire.text(out, address); out.write(nonce); out.write(signers); out.flush()
            }
            val channel = listener.accept()
            synchronized(lock) {
                if (closed.get()) { channel.close(); return }
                socket = channel
                server = null
                listener.close()
            }
            channel.soTimeout = 5000
            failureReason = "direct_peer_identity_unverified"
            require(channel.peerCredentials.uid == 0)
            val input = DataInputStream(channel.inputStream)
            require(input.readInt() == wire.MAGIC)
            require(wire.rootProof(channel.peerCredentials.uid, nonce, ByteArray(32).also(input::readFully), signers,
                ByteArray(32).also(input::readFully)))
            val out = DataOutputStream(channel.outputStream)
            connected()
            failureReason = "backend_closed"
            synchronized(lock) {
                if (closed.get() || restoreRequested) return
                out.writeByte(operation)
                wire.text(out, app.packageName); out.writeInt(app.uid); wire.text(out, signer)
                if (operation == wire.COPY_MULTI) {
                    out.writeByte(outputs.size)
                    for (item in outputs) { out.writeInt(item.id); out.writeInt(item.type); wire.text(out, item.address) }
                } else primaryOutput?.let { out.writeInt(it.id); out.writeInt(it.type); wire.text(out, it.address) }
                out.flush()
                writer = out
            }
            channel.soTimeout = 0
            var lastCheck = 0L
            while (!closed.get()) {
                when (input.read()) {
                    wire.STATE -> {
                        val phase = wire.text(input)
                        require(wire.acceptsResult(operation, phase))
                        val reason = wire.text(input)
                        val original = wire.ids(input)
                        val actual = wire.ids(input)
                        observer.routeState(phase, reason, original, actual)
                        if (!wire.ongoing(phase)) return
                    }
                    wire.COPY_GAIN_APPLIED -> {
                        val (target, gain) = wire.copyGain(input)
                        require(wire.isCopyOperation(operation) && target == primaryOutput?.id)
                        observer.copyGainApplied(target, gain.requestId, gain.percent)
                    }
                    wire.REQUEST_ROOT_CHECK -> {
                        val ticket = input.readLong()
                        require(primaryOutput != null && ticket > 0 && ticket == lastCheck + 1)
                        lastCheck = ticket
                        checkAccess(ticket)
                    }
                    -1 -> return
                    else -> error("Unknown route reply")
                }
            }
        } finally { nonce.fill(0) }
    }

    private fun checkAccess(ticket: Long) {
        synchronized(lock) {
            if (closed.get() || restoreRequested) return
            check(accessProbe == null)
            accessProbe = DirectRootProbe { reading ->
                val allowed = reading.status == BackendStatus.READY && reading.uid == 0
                try {
                    synchronized(lock) {
                        accessProbe = null
                        if (closed.get() || restoreRequested) return@DirectRootProbe
                        if (allowed) {
                            val out = writer ?: return@DirectRootProbe
                            out.writeByte(NativeAppRoutingPipe.ROOT_CHECK_PASSED)
                            out.writeLong(ticket)
                            out.flush()
                        }
                    }
                } catch (_: java.io.IOException) {
                    close()
                    return@DirectRootProbe
                }
                if (!allowed) authorizationLost(reading)
            }.also { it.start() }
        }
    }

    fun setCopyGain(gain: LocalCopyGain): Boolean = synchronized(lock) {
        val out = writer ?: return false
        val target = primaryOutput ?: return false
        if (!NativeAppRoutingPipe.isCopyOperation(operation) || closed.get() || restoreRequested || gain.requestId <= 0) return false
        out.writeByte(NativeAppRoutingPipe.SET_COPY_GAIN)
        NativeAppRoutingPipe.copyGain(out, target.id, gain)
        out.flush()
        true
    }

    fun restore() {
        try {
            synchronized(lock) {
                if (restoreRequested || closed.get()) return
                restoreRequested = true
                accessProbe?.close()
                accessProbe = null
                val pending = writer
                if (pending != null) {
                    pending.writeByte(NativeAppRoutingPipe.RESTORE)
                    pending.flush()
                    return
                }
            }
        } catch (_: Exception) {
            // Closing the owner channel releases the operation if the restore byte could not reach it.
        }
        close()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(lock) {
            accessProbe?.close()
            accessProbe = null
            writer = null
            server?.let {
                runCatching { Os.shutdown(it.fileDescriptor, OsConstants.SHUT_RDWR) }
                runCatching { it.close() }
            }
            server = null
            socket?.let {
                runCatching { it.shutdownInput() }; runCatching { it.shutdownOutput() }; runCatching { it.close() }
            }
            socket = null
            process?.let {
                runCatching { it.outputStream.close() }; runCatching { it.inputStream.close() }; runCatching { it.errorStream.close() }
                runCatching { it.destroy() }
            }
            process = null
        }
    }
}
