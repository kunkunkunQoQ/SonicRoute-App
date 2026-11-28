package org.sonicroute.core

internal fun checkLegacyPolicyPlayback() {
    // The controlled API 29 sample appeared in both client tables on output 13, port 9, session 17.
    val uid = 10118
    val speaker = LegacyPolicyPlayback.Device(0x2, "")
    val bluetooth = LegacyPolicyPlayback.Device(0x80, "00:11:22:33:44:55")
    val active = """
        Client 2:
        - Port Id: 9 Session Id: 17 UID: 10118
        - Format: 00000001 Sampling rate: 8000 Channels: 00000001
        - Attributes: { Content type: AUDIO_CONTENT_TYPE_MUSIC Usage: AUDIO_USAGE_MEDIA Source: -1 Flags: 0x800 Tags:  }
        - Preferred Device Id: 00000000
        - State: Active
        - Stream: 3 flags: 00000000
        - Refcount: 1
    """.trimIndent()
    val descriptor = "- Output 13 dump:\n Devices: {type:0x2,@:}\n AudioTrack Clients:\n"
    val foreign = active.replace("Port Id: 9", "Port Id: 30").replace("UID: 10118", "UID: 10119")
    val inactive = active.replace("Port Id: 9", "Port Id: 8").replace("State: Active", "State: Inactive")
    val repeated = "Outputs dump:\n$descriptor$foreign\n$inactive\n$active\n AudioTrack active (stream) clients:\n$active"
    val inputs = "\nInputs dump:\n$descriptor" + active.replace("Port Id: 9", "Port Id: 77")
    val track = LegacyPolicyPlayback.Track(17, 1, setOf(speaker), true)
    check(LegacyPolicyPlayback.read((repeated + inputs).reader(), setOf(uid, 10119)) ==
        mapOf(uid to mapOf(9 to track), 10119 to mapOf(30 to track)))
    check(LegacyPolicyPlayback.read((repeated + inputs).reader(), setOf(uid), includeInactive = true)[uid] ==
        mapOf(9 to track, 8 to track.copy(active = false)))

    val external = "\n- Output 22 dump:\n Devices: {type:0x80,@:${bluetooth.address}}\n AudioTrack Clients:\n"
    val echoed = LegacyPolicyPlayback.read((repeated + external + active + inputs).reader(), setOf(uid)).getValue(uid)
    check(echoed == mapOf(9 to track.copy(devices = setOf(speaker, bluetooth))))
    val physicalIds = mapOf(speaker to 3, bluetooth to 22)
    val outputs = echoed.mapValues { (_, row) -> row.devices.map(physicalIds::getValue).toSet() }
    val route = NativeAppRouteEvidence(mapOf(9 to setOf(3)), 22)
    check(!route.isOnTarget(outputs))
    val conflict = active.replace("Session Id: 17", "Session Id: 18")
    check(LegacyPolicyPlayback.read((repeated + external + conflict).reader(), setOf(uid)).isEmpty())
    val unknown = "\n- Output 22 dump:\n Devices: {}\n AudioTrack Clients:\n$active"
    check(LegacyPolicyPlayback.read((repeated + unknown).reader(), setOf(uid))[uid]?.get(9)?.devices.isNullOrEmpty())

    for (deny in listOf("0xc00", "0x1800")) {
        val blocked = active.replace("Flags: 0x800 Tags:", "Flags: $deny Tags: Flags: 0x800")
        val evidence = LegacyPolicyPlayback.read((repeated + external + blocked).reader(), setOf(uid)).getValue(uid)
        check(evidence[9]?.captureAllowed == false)
    }
}
