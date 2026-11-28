package org.sonicroute.app

import android.content.Context
import android.text.BidiFormatter
import org.sonicroute.core.TrustedPeer
import org.sonicroute.platform.LanServerState
import java.util.Locale

private fun Context.cleanComputerName(name: String): String = name.filterNot {
    it.isISOControl() || it in '\u2028'..'\u202e' || it in '\u2066'..'\u2069'
}.trim().ifEmpty { getString(R.string.nav_pc) }

internal fun Context.computerDisplayName(name: String): String =
    BidiFormatter.getInstance().unicodeWrap(cleanComputerName(name))

internal class PairedComputerNames(private val context: Context) {
    private var trusted: List<TrustedPeer>? = null
    private var connected: List<TrustedPeer>? = null
    private var labels = emptyMap<String, String>()

    fun label(state: LanServerState, fingerprint: String): String {
        if (trusted !== state.trustedPeers || connected !== state.connectedPeers) {
            trusted = state.trustedPeers
            connected = state.connectedPeers
            val names = LinkedHashMap<String, String>()
            for (peer in state.trustedPeers + state.connectedPeers) {
                names.putIfAbsent(peer.fingerprintSha256.uppercase(Locale.ROOT), context.cleanComputerName(peer.displayName))
            }
            val byName = names.entries.groupBy { it.value.lowercase(Locale.ROOT) }
            val bidi = BidiFormatter.getInstance()
            labels = names.mapValues { (pin, name) ->
                val matches = byName.getValue(name.lowercase(Locale.ROOT))
                val displayName = bidi.unicodeWrap(name)
                if (matches.size == 1) displayName else {
                    val common = matches.asSequence().filter { it.key != pin }.maxOf { pin.commonPrefixWith(it.key).length }
                    val shortKey = pin.take(maxOf(8, common + 1)).chunked(4).joinToString(" ")
                    context.getString(R.string.pc_named_device, displayName, shortKey)
                }
            }
        }
        return labels[fingerprint.uppercase(Locale.ROOT)] ?: fingerprint.take(12)
    }
}
