package org.sonicroute.platform

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.os.Build
import android.os.Handler
import org.sonicroute.core.HotspotDiscovery
import org.sonicroute.core.LanListenerAddress
import java.lang.reflect.Proxy
import java.net.*
import java.util.concurrent.Executor
import kotlin.concurrent.thread

/** A downstream AP has an interface but usually no ConnectivityManager Network. */
internal class HotspotMonitor(
    private val context: Context, private val main: Handler, private val worker: Executor,
    private val changed: (LanListenerAddress?) -> Unit
) : AutoCloseable {
    private var registered = false
    private var unregister: (() -> Unit)? = null
    private var tethered: Set<String>? = null
    private var enabled: Boolean? = null
    private var revision = 0L
    private val retry = Runnable { inspect() }
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!registered || intent.action != AP_STATE) return
            // A broadcast alone is never sufficient to authorize an address.
            enabled = when (intent.getIntExtra("wifi_state", -1)) {
                10, 11, 14 -> false
                13 -> true
                else -> null
            }
            refresh()
        }
    }

    fun start() {
        registered = true
        if (Build.VERSION.SDK_INT >= 36) registerTethering()
        if (unregister == null) runCatching {
            val filter = IntentFilter(AP_STATE)
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else context.registerReceiver(receiver, filter)
        }
        refresh()
    }

    // Public API 36, resolved only on supported devices to retain the SDK 35 build.
    private fun registerTethering() {
        runCatching {
            val type = Class.forName("android.net.TetheringManager")
            val callback = Class.forName("android.net.TetheringManager\$TetheringEventCallback")
            val iface = Class.forName("android.net.TetheringInterface")
            val manager = context.getSystemService(type) ?: return
            val wifi = type.getField("TETHERING_WIFI").getInt(null)
            val proxy = Proxy.newProxyInstance(context.classLoader, arrayOf(callback)) { obj, method, args ->
                when (method.name) {
                    "hashCode" -> System.identityHashCode(obj)
                    "equals" -> obj === args?.firstOrNull()
                    "toString" -> "SonicRoute hotspot callback"
                    "onTetheredInterfacesChanged" -> {
                        if (registered) {
                            tethered = runCatching {
                                (args!![0] as Set<*>).filter { iface.getMethod("getType").invoke(it) == wifi }
                                    .map { iface.getMethod("getInterface").invoke(it) as String }.toSet()
                            }.getOrNull()
                            refresh()
                        }
                        null
                    }
                    else -> null
                }
            }
            type.getMethod("registerTetheringEventCallback", Executor::class.java, callback)
                .invoke(manager, context.mainExecutor, proxy)
            unregister = { type.getMethod("unregisterTetheringEventCallback", callback).invoke(manager, proxy) }
        }
    }

    fun refresh() {
        if (!registered) return
        main.removeCallbacks(retry)
        inspect()
        // An AP-up event can precede its IPv4 assignment.
        if (enabled != false && tethered?.isEmpty() != true) main.postDelayed(retry, 1500)
    }

    @Suppress("DEPRECATION")
    private fun inspect() {
        val id = ++revision
        val names = tethered
        val on = enabled
        worker.execute {
            val found = runCatching {
                val cm = context.getSystemService(ConnectivityManager::class.java) ?: return@runCatching null
                val managed = cm.allNetworks.mapNotNull { cm.getLinkProperties(it)?.interfaceName }.toSet()
                NetworkInterface.getNetworkInterfaces()?.asSequence()?.filter {
                    HotspotDiscovery.candidate(it.name, it.name in managed, names, on) &&
                        it.isUp && !it.isLoopback && !it.isPointToPoint
                }?.mapNotNull { nic ->
                    val link = nic.interfaceAddresses.firstOrNull {
                        it.address is Inet4Address && it.address.isSiteLocalAddress && it.networkPrefixLength in 8..30
                    } ?: return@mapNotNull null
                    LanListenerAddress(link.address.hostAddress!!, nic.name, link.networkPrefixLength.toInt())
                }?.firstOrNull()
            }.getOrNull()
            main.post { if (registered && id == revision) changed(found) }
        }
    }

    override fun close() {
        registered = false
        ++revision
        main.removeCallbacks(retry)
        runCatching { unregister?.invoke() ?: context.unregisterReceiver(receiver) }
        unregister = null
    }

    private companion object { const val AP_STATE = "android.net.wifi.WIFI_AP_STATE_CHANGED" }
}

/** Passive, scoped to the exact downstream address. A blocked receive is interrupted by close(). */
internal class HotspotResponder(private val address: LanListenerAddress, private val instance: String,
                               private val port: Int, pairing: Boolean) : AutoCloseable {
    @Volatile var open = pairing
    @Volatile var closed = false
        private set
    @Volatile private var socket: DatagramSocket? = null

    init {
        thread(isDaemon = true, name = "SonicRoute-hotspot") {
            try {
                val local = InetAddress.getByName(address.ipv4)
                DatagramSocket(HotspotDiscovery.PORT, local).use { udp ->
                    socket = udp
                    val buffer = ByteArray(128)
                    while (!closed) {
                        val packet = DatagramPacket(buffer, buffer.size)
                        udp.receive(packet)
                        if (packet.length != 72 || packet.port < 1024 ||
                            !HotspotDiscovery.sameSubnet(local, packet.address, address.hotspotPrefix)) continue
                        val reply = HotspotDiscovery.reply(String(buffer, 0, packet.length, Charsets.US_ASCII),
                            instance, port, open)?.toByteArray(Charsets.US_ASCII) ?: continue
                        if (!closed) runCatching { udp.send(DatagramPacket(reply, reply.size, packet.socketAddress)) }
                    }
                }
            } catch (_: java.io.IOException) {
                // Manual IP:port pairing still works if the discovery port is unavailable.
            } catch (_: SecurityException) { }
            finally { closed = true } // Let the next discovery request retry a failed bind or receive.
        }
    }

    override fun close() {
        closed = true
        socket?.close()
    }
}
