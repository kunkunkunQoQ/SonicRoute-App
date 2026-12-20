package org.sonicroute.core

/** Address hint only. Pairing and trusted reconnect always authenticate the TLS peer. */
object HotspotDiscovery {
    const val PORT = 41077
    private val query = Regex("SRAP-H1[?]([0-9a-f]{32})[.]{32}")
    private val wifi = Regex("(?:wlan|swlan|softap|wifi|ap|sap|bridge|br[-_]?ap|ap_br_wlan)[0-9_]*", RegexOption.IGNORE_CASE)

    fun candidate(name: String, managed: Boolean, tethered: Set<String>?, apEnabled: Boolean?): Boolean =
        !managed && if (tethered != null) name in tethered
        else apEnabled != false && wifi.matches(name) && (!name.startsWith("bridge") || apEnabled == true)

    fun sameSubnet(local: java.net.InetAddress, remote: java.net.InetAddress, prefix: Int): Boolean {
        if (local !is java.net.Inet4Address || remote !is java.net.Inet4Address || prefix !in 8..30 ||
            !local.isSiteLocalAddress || !remote.isSiteLocalAddress || local == remote) return false
        val mask = -1 shl (32 - prefix)
        fun network(ip: java.net.Inet4Address) = java.nio.ByteBuffer.wrap(ip.address).int and mask
        return network(local) == network(remote)
    }

    fun reply(request: String, instance: String, port: Int, pairing: Boolean): String? {
        if (port !in 1..65535) return null
        val nonce = query.matchEntire(request)?.groupValues?.get(1) ?: return null
        return "SRAP-H1!$nonce:$instance:$port:" + if (pairing) "1" else "0"
    }
}
