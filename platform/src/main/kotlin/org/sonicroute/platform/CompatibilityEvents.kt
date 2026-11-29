package org.sonicroute.platform

import android.os.SystemClock

internal object CompatibilityEvents {
    enum class Feature { SCREEN, CAPTURE, ROUTE, VOLUME }
    enum class Result { STARTED, RESIZED, MONO, SILENCED, UNAVAILABLE, DENIED, READBACK_MISMATCH, STOPPED }

    private data class Entry(val seconds: Long, val feature: Feature, val result: Result)
    private val entries = ArrayDeque<Entry>(24)

    fun record(feature: Feature, result: Result) = synchronized(entries) {
        if (entries.size == 24) entries.removeFirst()
        entries.addLast(Entry(SystemClock.elapsedRealtime() / 1000, feature, result))
    }

    fun appendTo(out: StringBuilder) {
        val snapshot = synchronized(entries) { entries.toList() }
        val now = SystemClock.elapsedRealtime() / 1000
        for (entry in snapshot)
            out.appendLine("${now - entry.seconds}s ago ${entry.feature.name} ${entry.result.name}")
    }
}
