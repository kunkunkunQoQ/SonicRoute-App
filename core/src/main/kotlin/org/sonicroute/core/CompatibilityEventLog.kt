package org.sonicroute.core

class CompatibilityEventLog(private val elapsedSeconds: () -> Long) {
    enum class Feature { SCREEN, CAPTURE, ROUTE, VOLUME }
    enum class Result { STARTED, RESIZED, MONO, SILENCED, UNAVAILABLE, DENIED, READBACK_MISMATCH, STOPPED }

    private data class Entry(val seconds: Long, val feature: Feature, val result: Result)
    @Volatile private var entries: ArrayDeque<Entry>? = null

    val enabled: Boolean get() = entries != null

    @Synchronized
    fun setEnabled(value: Boolean) {
        if (value != enabled) entries = if (value) ArrayDeque(24) else null
    }

    fun record(feature: Feature, result: Result) {
        val active = entries ?: return
        synchronized(this) {
            if (entries !== active) return
            if (active.size == 24) active.removeFirst()
            active.addLast(Entry(elapsedSeconds(), feature, result))
        }
    }

    @Synchronized
    fun appendTo(out: StringBuilder) {
        val active = entries
        out.appendLine("eventRecording=${active != null}")
        if (active.isNullOrEmpty()) return
        val now = elapsedSeconds()
        for (entry in active)
            out.appendLine("${now - entry.seconds}s ago ${entry.feature.name} ${entry.result.name}")
    }
}
