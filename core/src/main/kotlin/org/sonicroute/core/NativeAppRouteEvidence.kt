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
