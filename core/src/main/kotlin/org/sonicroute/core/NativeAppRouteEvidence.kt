package org.sonicroute.core

/** Actual framework player IDs and the physical output IDs recorded for each active MEDIA track. */
class NativeAppRouteEvidence(val original: Map<Int, Set<Int>>, val target: Int) {
    init {
        require(target > 0 && original.isNotEmpty() && original.keys.all { it > 0 } &&
            original.values.all { it.isNotEmpty() && it.all { id -> id > 0 } })
    }

    fun hasOriginalPlayer(now: Map<Int, Set<Int>>) = original.keys.any { it in now }
    fun isOnTarget(now: Map<Int, Set<Int>>): Boolean = hasOriginalPlayer(now) && now.values.all { it == setOf(target) }
    fun isRestored(now: Map<Int, Set<Int>>): Boolean {
        val remaining = original.keys.intersect(now.keys)
        return remaining.isNotEmpty() && remaining.size == now.size && remaining.all { now[it] == original[it] }
    }
}

/** A replacement player needs an observed break or the same audio session and an active native mixer. */
class NativePlaybackContinuity(private val originalPlayers: Set<Int>, private val originalSessions: Set<Int>) {
    private var sawGap = false
    private var verifiedPlayers = emptySet<Int>()

    fun matches(players: Map<Int, Pair<Int, Boolean>>): Boolean {
        if (players.isEmpty()) { sawGap = true; return false }
        if (players.keys.any { it in originalPlayers || it in verifiedPlayers }) return true
        return players.values.all { (session, nativeOutput) ->
            nativeOutput && (originalPlayers.isEmpty() || sawGap || session > 0 && session in originalSessions)
        }
    }

    fun verified(players: Set<Int>) { verifiedPlayers = players.toSet() }
}

/** Other applications can share the hardware thread selected by a UID render mix. */
data class OtherMediaPlayer(val uid: Int, val player: Int, val session: Int, val outputs: Set<Int>)

class NativeRouteIsolation(private val baseline: List<OtherMediaPlayer>, private val target: Int,
                           private val initialDefault: Set<Int>) {
    private var previous = baseline

    fun check(active: List<OtherMediaPlayer>): String? {
        val known = (baseline + previous).groupBy { it.uid }
        for (p in active) {
            if (p.outputs.isEmpty()) return "other_output_unverified"
            val uidPlayers = known[p.uid].orEmpty()
            val samePlayer = uidPlayers.firstOrNull { it.player == p.player }
            val sameSession = uidPlayers.filter { p.session > 0 && it.session == p.session }
            val expected = samePlayer?.outputs ?: sameSession.map { it.outputs }.distinct().singleOrNull()
                ?: uidPlayers.map { it.outputs }.distinct().singleOrNull()
            if (expected != null) {
                if (p.outputs != expected) return "other_output_changed"
            } else if (target in p.outputs) {
                // A new UID has no earlier player to compare. The selected output is credible
                // for it only if that device was already the independently observed media default.
                if (uidPlayers.isNotEmpty() || p.outputs != initialDefault) return "other_output_unverified"
            }
        }
        previous = active
        return null
    }
}

/** AOSP anonymizes the first four Bluetooth address octets in unprivileged port lists. */
object NativeBluetoothPort {
    private val full = Regex("(?i)(?:[0-9a-f]{2}:){5}[0-9a-f]{2}")
    private val masked = Regex("(?i)(?:xx:){4}[0-9a-f]{2}:[0-9a-f]{2}")

    fun matches(first: String, second: String): Boolean {
        if (first.equals(second, ignoreCase = true)) return true
        return ((masked.matches(first) && full.matches(second)) || (full.matches(first) && masked.matches(second))) &&
            first.takeLast(5).equals(second.takeLast(5), ignoreCase = true)
    }

    fun address(selected: String, live: String): String? {
        if (!matches(selected, live)) return null
        val result = if (masked.matches(live)) selected else live
        return result.takeIf { full.matches(it) && it != "02:00:00:00:00:00" && it != "00:00:00:00:00:00" }
    }
}

/** One physical device accepts a single primary mix. Different rule kinds intersect within it. */
data class NativeMediaMixRule(val usages: Set<Int>, val sessions: Set<Int>) {
    fun covers(usage: Int, session: Int) = usage in usages && (sessions.isEmpty() || session in sessions)

    companion object {
        private const val UNKNOWN = 0
        private val media = setOf(1, 14) // AudioAttributes.USAGE_MEDIA and USAGE_GAME

        fun forPlayback(tracks: List<Pair<Int, Int>>): NativeMediaMixRule? {
            if (tracks.isEmpty() || tracks.any { (usage, _) -> usage !in media && usage != UNKNOWN }) return null
            if (tracks.none { it.first == UNKNOWN }) return NativeMediaMixRule(media, emptySet())
            if (tracks.any { it.second <= 0 }) return null
            return NativeMediaMixRule(media + UNKNOWN, tracks.map { it.second }.toSet())
        }
    }
}
