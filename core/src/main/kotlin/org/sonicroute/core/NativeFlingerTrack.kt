package org.sonicroute.core

import java.io.Reader

data class NativeAudioSession(val uid: Int, val session: Int)

/** One platform track from a known playback-thread table. Other UIDs and unrelated sessions are dropped. */
data class NativeFlingerTrack(val streamType: Int, val usage: Int, val physicalOutputs: Set<String>, val port: Int, val active: Boolean) {
    companion object {
        private val whitespace = Regex("\\s+")
        private val devices = Regex("AUDIO_DEVICE_OUT_[A-Z0-9_]+")
        private val row = Regex("^\\s*(?:[^\\s]+\\s+)?[0-9]+\\s+(yes|no)\\s+[0-9]+\\s*/\\s*([0-9]+)\\s+([0-9]+)\\s+(.*)$")
        private const val header = "Type Id Active Client(pid/uid) Session Port Id S Flags Format Chn mask SRate ST Usg CT"
        private const val lineLimit = 65536
        private const val dumpLimit = 4 * 1024 * 1024
        private class DumpLimit : Exception()

        fun confirmOutputs(framework: Set<Int>, mixer: Set<Int>, requireMixer: Boolean, policyMatchesMixer: Boolean = false): Set<Int> = when {
            mixer.isEmpty() -> if (requireMixer) emptySet() else framework
            framework.isEmpty() || framework == mixer || policyMatchesMixer -> mixer
            else -> emptySet()
        }

        internal fun <T> bounded(reader: Reader, fallback: T, parse: (Sequence<String>) -> T): T = try {
            val lines = sequence {
                val buffer = CharArray(8192)
                val line = StringBuilder()
                var total = 0
                while (true) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > dumpLimit) throw DumpLimit()
                    for (index in 0 until count) {
                        if (buffer[index] == '\n') { yield(line.toString()); line.setLength(0) }
                        else {
                            if (line.length >= lineLimit) throw DumpLimit()
                            line.append(buffer[index])
                        }
                    }
                }
                if (line.isNotEmpty()) yield(line.toString())
            }
            parse(lines)
        } catch (_: DumpLimit) { fallback }

        fun read(reader: Reader, sessions: Set<NativeAudioSession>, includeInactive: Boolean = false): Map<NativeAudioSession, List<NativeFlingerTrack>> =
            bounded(reader, emptyMap()) { lines -> read(lines, sessions, includeInactive) }

        fun read(lines: Sequence<String>, sessions: Set<NativeAudioSession>, includeInactive: Boolean = false): Map<NativeAudioSession, List<NativeFlingerTrack>> {
            val found = mutableMapOf<NativeAudioSession, MutableList<NativeFlingerTrack>>()
            var output = false
            var running = false
            var table = false
            var ports = emptySet<String>()
            var chars = 0
            for (line in lines) {
                chars += line.length + 1
                if (chars > dumpLimit || line.length > lineLimit) return emptyMap()
                val trimmed = line.trim()
                when {
                    trimmed.startsWith("Output thread ") || trimmed.startsWith("Input thread ") -> {
                        output = trimmed.startsWith("Output thread "); running = false; table = false; ports = emptySet()
                    }
                    !output -> Unit
                    trimmed.startsWith("Standby:") -> running = trimmed.substringAfter(':').trim() == "no"
                    trimmed.startsWith("Output devices:") -> ports = devices.findAll(trimmed).map { it.value }.toSet()
                    trimmed.startsWith("Type ") -> table = trimmed.replace(whitespace, " ").startsWith(header)
                    table && (running || includeInactive) && ports.isNotEmpty() -> {
                        val cols = row.matchEntire(line)
                        if (cols == null) { table = false; continue }
                        val active = running && cols.groupValues[1] == "yes"
                        if (!active && !includeInactive) continue
                        val uid = cols.groupValues[2].toIntOrNull() ?: continue
                        val session = NativeAudioSession(uid, cols.groupValues[3].toIntOrNull() ?: continue)
                        if (session !in sessions) continue
                        val fields = cols.groupValues[4].split(whitespace, 10)
                        val port = fields.firstOrNull()?.toIntOrNull()?.takeIf { it > 0 } ?: return emptyMap()
                        val streamType = fields.getOrNull(6)?.toIntOrNull() ?: return emptyMap()
                        // AudioFlinger prints ST in decimal and Usg in hexadecimal (GAME is "e").
                        val usage = fields.getOrNull(7)?.toIntOrNull(16) ?: return emptyMap()
                        found.getOrPut(session) { mutableListOf() }.add(NativeFlingerTrack(streamType, usage, ports, port, active))
                    }
                }
            }
            return found
        }
    }
}

/** Confirms a physical mixer readback only through the same active policy client port, UID and session. */
object NativePolicyTrack {
    private val output = Regex("""^(?:\d+\.\s*)?Port ID:\s*\d+;\s*I/O handle:\s*\d+\b.*$""", RegexOption.IGNORE_CASE)
    private val client = Regex("""^(?:\d+\.\s*)?Port ID:\s*(\d+);\s*Session ID:\s*(\d+);\s*uid\s*[:=]?\s*(\d+)\s*;\s*(?:State:\s*)?(Active|Inactive)\b.*$""", RegexOption.IGNORE_CASE)
    private val devices = Regex("""\bAUDIO_DEVICE_OUT_[A-Z0-9_]+\b""")

    fun read(reader: Reader, sessions: Set<NativeAudioSession>): Map<Pair<NativeAudioSession, Int>, Set<String>> =
        NativeFlingerTrack.bounded(reader, emptyMap()) { lines ->
            val found = mutableMapOf<Pair<NativeAudioSession, Int>, Set<String>>()
            var ports = emptySet<String>()
            var inOutput = false
            for (raw in lines) {
                val line = raw.trim()
                when {
                    output.matches(line) -> { inOutput = true; ports = emptySet() }
                    line.startsWith("Inputs:") || line.startsWith("Audio Patches:") -> { inOutput = false; ports = emptySet() }
                    inOutput && line.startsWith("Devices:") -> ports = devices.findAll(line).map { it.value }.toSet()
                    inOutput && ports.isNotEmpty() -> {
                        val match = client.matchEntire(line) ?: continue
                        val uid = match.groupValues[3].toIntOrNull() ?: continue
                        val session = NativeAudioSession(uid, match.groupValues[2].toIntOrNull() ?: continue)
                        val port = match.groupValues[1].toIntOrNull() ?: continue
                        if (session !in sessions || !match.groupValues[4].equals("Active", ignoreCase = true)) continue
                        val key = session to port
                        found[key] = found[key].orEmpty() + ports
                    }
                }
            }
            found
        }
}
