package org.sonicroute.core

import java.io.Reader

/** Android 10/11 AudioPolicyManager output descriptors, before playback configurations exposed a session and device. */
object LegacyPolicyPlayback {
    data class Device(val type: Int, val address: String)
    data class Track(val session: Int, val usage: Int, val devices: Set<Device>, val captureAllowed: Boolean, val active: Boolean = true)
    private val output = Regex("""- Output \d+ dump:""")
    private val client = Regex("""Client \d+:""")
    private val identity = Regex("""- Port Id: (\d+) Session Id: (\d+) UID: (\d+)""")
    private val usage = Regex("""\bUsage:\s+AUDIO_USAGE_(\w+)\b""")
    private val flags = Regex("""\bFlags:\s+0[xX]([0-9a-fA-F]+)\b""")
    private val stream = Regex("""- Stream: (\d+) flags: [0-9a-fA-F]+""")
    private val nextDevice = Regex(""";(?=type:0x)""")
    private val device = Regex("""type:0x([0-9a-fA-F]+),@:([^{}]{0,256})""")

    fun read(reader: Reader, uids: Set<Int>, includeInactive: Boolean = false): Map<Int, Map<Int, Track>> = NativeFlingerTrack.bounded(reader, emptyMap()) { lines ->
        val result = mutableMapOf<Int, MutableMap<Int, Track>>()
        var inOutputs = false
        var inOutput = false
        var clients = false
        var ports = emptySet<Device>()
        var port = 0
        var uid = -1
        var session = 0
        var sourceUsage: String? = null
        var attributes: Int? = null
        var active = false
        for (raw in lines) {
            val line = raw.trim()
            when {
                line == "Outputs dump:" -> inOutputs = true
                !inOutputs -> Unit
                line == "Inputs dump:" || line == "Audio Patches:" -> inOutputs = false
                output.matches(line) -> { inOutput = true; clients = false; ports = emptySet(); port = 0 }
                !inOutput -> Unit
                line.startsWith("Devices:") -> ports = deviceSet(line.substringAfter(':').trim())
                line == "AudioTrack Clients:" || line == "AudioTrack active (stream) clients:" -> { clients = true; port = 0 }
                !clients -> Unit
                client.matches(line) -> { port = 0; session = 0; sourceUsage = null; attributes = null; active = false }
                line.startsWith("- Port Id:") -> {
                    val ids = identity.matchEntire(line)?.groupValues
                    uid = ids?.get(3)?.toIntOrNull() ?: -1
                    port = if (uid in uids) ids?.get(1)?.toIntOrNull() ?: 0 else 0
                    session = ids?.get(2)?.toIntOrNull() ?: 0
                }
                port <= 0 -> Unit
                line.startsWith("- Attributes:") -> {
                    // Tags are free-form player text. Parse only the preceding framework fields.
                    val known = line.substringBefore("Tags:")
                    sourceUsage = usage.find(known)?.groupValues?.get(1)
                    attributes = flags.find(known)?.groupValues?.get(1)?.toIntOrNull(16)
                }
                line.startsWith("- State:") -> active = line == "- State: Active"
                line.startsWith("- Stream:") -> {
                    val music = stream.matchEntire(line)?.groupValues?.get(1)?.toIntOrNull() == 3
                    if ((active || includeInactive) && music && session > 0) {
                        val code = when (sourceUsage) { "MEDIA" -> 1; "GAME" -> 14; "UNKNOWN" -> 0; else -> null }
                        if (code != null) {
                            val bits = attributes ?: return@bounded emptyMap()
                            val tracks = result.getOrPut(uid) { mutableMapOf() }
                            val previous = tracks[port]?.takeIf { it.active == active }
                            if (previous != null && (previous.session != session || previous.usage != code)) return@bounded emptyMap()
                            val captureAllowed = bits and (0x400 or 0x1000) == 0 && previous?.captureAllowed != false
                            if (active || tracks[port]?.active != true) {
                                val devices = when {
                                    previous == null -> ports
                                    ports.isEmpty() || previous.devices.isEmpty() -> emptySet()
                                    else -> previous.devices + ports
                                }
                                tracks[port] = Track(session, code, devices, captureAllowed, active)
                            }
                        }
                    }
                    port = 0
                }
            }
        }
        result
    }

    private fun deviceSet(value: String): Set<Device> {
        if (!value.startsWith('{') || !value.endsWith('}')) return emptySet()
        return value.substring(1, value.lastIndex).split(nextDevice).map { part ->
            val match = device.matchEntire(part) ?: return emptySet()
            Device(match.groupValues[1].toIntOrNull(16) ?: return emptySet(), match.groupValues[2])
        }.toSet()
    }
}
