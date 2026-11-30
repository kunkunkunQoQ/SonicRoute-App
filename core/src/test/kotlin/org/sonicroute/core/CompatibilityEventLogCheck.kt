package org.sonicroute.core

fun main() {
    var seconds = 0L
    var clockReads = 0
    val events = CompatibilityEventLog { clockReads++; seconds }
    fun record() = events.record(CompatibilityEventLog.Feature.SCREEN, CompatibilityEventLog.Result.STARTED)
    fun export() = buildString { events.appendTo(this) }

    record()
    check(export().trim() == "eventRecording=false" && clockReads == 0)
    events.setEnabled(true)
    repeat(25) { seconds = it.toLong(); record() }
    events.setEnabled(true)
    val lines = export().trim().lines()
    check(lines.size == 25 && lines.first() == "eventRecording=true")
    check(lines[1] == "23s ago SCREEN STARTED" && lines.last() == "0s ago SCREEN STARTED")
    events.setEnabled(false)
    val readsBefore = clockReads
    record()
    check(export().trim() == "eventRecording=false" && clockReads == readsBefore)
    events.setEnabled(true)
    check(export().trim() == "eventRecording=true" && clockReads == readsBefore)
}
