package org.sonicroute.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

fun main() {
    val baseline = mapOf(21 to setOf(4), 22 to setOf(7, 8))
    val route = NativeAppRouteEvidence(baseline, 1)
    check(!route.isOnTarget(baseline))
    check(route.isOnTarget(mapOf(21 to setOf(1), 22 to setOf(1), 23 to setOf(1))))
    check(!route.isOnTarget(mapOf(21 to setOf(1), 22 to setOf(7))))
    check(!route.isOnTarget(mapOf(21 to setOf(1, 4))))
    check(!route.isOnTarget(mapOf(22 to emptySet())))
    check(!route.isOnTarget(mapOf(35 to setOf(1))))
    check(!route.isOnTarget(emptyMap()))
    check(route.isRestored(baseline))
    check(route.isRestored(mapOf(22 to setOf(8, 7))))
    check(!route.isRestored(mapOf(22 to setOf(7))))
    check(!route.isRestored(mapOf(21 to setOf(1))))
    check(!route.isRestored(mapOf(35 to setOf(4))))
    check(!route.isRestored(mapOf(21 to setOf(4), 35 to setOf(1))))
    check(runCatching { NativeAppRouteEvidence(mapOf(21 to setOf(0)), 1) }.isFailure)
    check(runCatching { NativeAppRouteEvidence(mapOf(0 to setOf(1)), 1) }.isFailure)
    val wire = NativeAppRoutingPipe
    check(wire.isCopyOperation(wire.COPY) && wire.isCopyOperation(wire.COPY_MULTI) && !wire.isCopyOperation(wire.APPLY))
    check(wire.acceptsResult(wire.COPY_MULTI, "copy_verified") && wire.acceptsResult(wire.COPY_MULTI, "waiting_playback") &&
        !wire.acceptsResult(wire.COPY_MULTI, "verified"))
    val apk = "/data/app/~~_x1=-/org.sonicroute.app-Q123==/base.apk"
    check(wire.validApk(apk, apk))
    for (bad in listOf("/sdcard/base.apk", "/data/app/a b/base.apk", "/data/app/../x/base.apk",
        "/data/app/a\nB/base.apk", "/data/app/a;B/base.apk", "/data/app/a\$B/base.apk")) {
        check(!wire.validApk(bad, bad))
    }
    check(!wire.validApk(apk, "/data/app/something/base.apk"))
    check(wire.validPackage("com.example.music") && !wire.validPackage("com.example music"))
    val nonce = wire.random()
    val signers = wire.random()
    check(wire.rootProof(0, nonce, nonce, signers, signers))
    check(!wire.rootProof(2000, nonce, nonce, signers, signers))
    check(!wire.rootProof(0, nonce, signers, signers, signers))
    check(!wire.rootProof(0, nonce, nonce, signers, nonce))
    val body = ByteArrayOutputStream()
    DataOutputStream(body).use { wire.text(it, "output 好"); wire.ids(it, intArrayOf(1, 7)) }
    DataInputStream(ByteArrayInputStream(body.toByteArray())).use {
        check(wire.text(it) == "output 好" && wire.ids(it).contentEquals(intArrayOf(1, 7)) && it.read() == -1)
    }
    fun source(vararg bytes: Int) = DataInputStream(ByteArrayInputStream(bytes.map(Int::toByte).toByteArray()))
    for (bad in listOf(source(2, 1), source(0, 1, 0), source(0, 1, 255), source(0, 4, 65))) {
        check(runCatching { wire.text(bad) }.isFailure)
    }
    check(runCatching { wire.ids(source(33)) }.isFailure)
    check(runCatching { wire.ids(source(1, 0, 0, 0, 0)) }.isFailure)
    val address = "00:11:22:33:44:55"
    val key = checkNotNull(NativeSavedRoute.bondedOutput(8, address) { true })
    check(!key.contains(address) && NativeSavedRoute.bondedOutput(8, address) { false } == null)
    check(NativeSavedRoute.bondedOutput(8, "02:00:00:00:00:00") { true } == null)
    check(NativeSavedRoute.bondedOutput(8, "") { true } == null)
    val rule = NativeSavedRoute("com.sample.media", "Media", "Wireless", 8, "signed", key)
    check(rule.matches("com.sample.media", 8, "signed"))
    check(!rule.matches("com.sample.media", 8, "changed") && !rule.matches("com.sample.media", 9, "signed"))
    check(!rule.matches("com.other.media", 8, "signed"))
    check(rule.resolve(listOf(13 to key, 15 to "elsewhere")) { it.second }?.first == 13)
    check(rule.resolve(listOf(26 to key)) { it.second }?.first == 26)
    check(rule.resolve(listOf(1 to key, 2 to key)) { it.second } == null)
    check(rule.resolve(emptyList<Pair<Int, String>>()) { it.second } == null)
    val heading = "Type     Id Active Client(pid/uid) Session Port Id S  Flags   Format Chn mask  SRate ST Usg CT  G db  L dB  R dB  VS dB  PortVol dB  PortMuted"
    val legacyRow = "319    yes   1107/  10777 60801   245 A  0x000 00000001 00000001  22050  3   1  0    -3     0     0     0           -3      false"
    val lines = listOf("Output thread 0xf0, name AudioOut_A, tid 741, type 0 (MIXER):", " Standby: no",
        " Output devices: 0x80 (AUDIO_DEVICE_OUT_BLUETOOTH_A2DP)", "  2 Tracks of which 1 are active", heading, legacyRow,
        legacyRow.replace("10777", "10778"), legacyRow.replace(" yes ", " no "), "Input thread 0xbe, name AudioIn_D, tid 1942, type 1 (RECORD):", heading, legacyRow)
    val sourceSession = NativeAudioSession(10777, 60801)
    val sourceSessions = setOf(sourceSession)
    val physical = NativeFlingerTrack.read(lines.asSequence(), sourceSessions)
    val a2dp = setOf("AUDIO_DEVICE_OUT_BLUETOOTH_A2DP")
    val speaker = setOf("AUDIO_DEVICE_OUT_SPEAKER")
    check(physical[sourceSession] == listOf(NativeFlingerTrack(3, 1, a2dp, 245, true)))
    val foreignSession = sourceSession.copy(uid = 10778)
    check(NativeFlingerTrack.read(lines.asSequence(), sourceSessions + foreignSession).keys == setOf(sourceSession, foreignSession))
    val otherRow = legacyRow.replace("10777", "10778")
    fun mixer(device: String, vararg tracks: String) = listOf(lines.first(), "Standby: no", "Output devices: ($device)", heading) + tracks
    fun bothUids(lines: List<String>) = NativeFlingerTrack.read(lines.asSequence(), sourceSessions + foreignSession).mapValues {
        (_, tracks) -> tracks.flatMap { it.physicalOutputs }.toSet()
    }
    val onSpeaker = "AUDIO_DEVICE_OUT_SPEAKER"
    val onHeadset = "AUDIO_DEVICE_OUT_BLUETOOTH_A2DP"
    check(bothUids(mixer(onSpeaker, legacyRow, otherRow)) == mapOf(sourceSession to speaker, foreignSession to speaker))
    check(bothUids(mixer(onSpeaker, otherRow) + mixer(onHeadset, legacyRow)) == mapOf(sourceSession to a2dp, foreignSession to speaker))
    check(bothUids(mixer(onHeadset, legacyRow, otherRow)) == mapOf(sourceSession to a2dp, foreignSession to a2dp))
    val dump = lines.joinToString("\n")
    check(NativeFlingerTrack.read(dump.reader(), sourceSessions) == physical)
    val gameDump = dump.replace("  3   1  0", "  3   e  0")
    check(NativeFlingerTrack.read(gameDump.reader(), sourceSessions)[sourceSession]?.single()?.usage == 14)
    check(NativeFlingerTrack.read((dump + "\n" + "z".repeat(65537)).reader(), sourceSessions).isEmpty())
    check(NativeFlingerTrack.confirmOutputs(setOf(5), setOf(7), true).isEmpty())
    check(NativeFlingerTrack.confirmOutputs(setOf(5), emptySet(), true).isEmpty())
    check(NativeFlingerTrack.confirmOutputs(setOf(5), emptySet(), false) == setOf(5))
    check(NativeFlingerTrack.confirmOutputs(emptySet(), setOf(7), true) == setOf(7))
    check(NativeFlingerTrack.confirmOutputs(setOf(5, 7), setOf(7), true).isEmpty())
    check(NativeFlingerTrack.confirmOutputs(setOf(24195), setOf(3), true, policyMatchesMixer = true) == setOf(3))
    check(NativeFlingerTrack.read(lines.map { it.replace("Standby: no", "Standby: yes") }.asSequence(), sourceSessions).isEmpty())
    check(NativeFlingerTrack.read(lines.asSequence(), setOf(sourceSession.copy(session = 60802))).isEmpty())
    val dormant = NativeFlingerTrack.read(lines.map { it.replace("Standby: no", "Standby: yes") }.asSequence(), sourceSessions, includeInactive = true)
    check(dormant[sourceSession]?.isNotEmpty() == true && dormant[sourceSession]!!.none { it.active })
    val policyDump = """1. Port ID: 9; I/O handle: 37
            Devices: AUDIO_DEVICE_OUT_BLUETOOTH_A2DP
            1. Port ID: 24152; Session ID: 9068785; uid 10258; State: Inactive
            2. Port ID: 24151; Session ID: 9068777; uid 10258; Active
        2. Port ID: 12; I/O handle: 45
            Devices: AUDIO_DEVICE_OUT_SPEAKER
            1. Port ID: 24153; Session ID: 9068785; uid 10258; State: Active
            2. Port ID: 24154; Session ID: 9068785; uid 10257; Active
        Inputs:
            3. Port ID: 24155; Session ID: 9068785; uid 10258; Active"""
    val policySession = NativeAudioSession(10258, 9068785)
    val secondSession = policySession.copy(session = 9068777)
    val foreignPolicy = policySession.copy(uid = 10257)
    check(NativePolicyTrack.read(policyDump.reader(), setOf(policySession, foreignPolicy)) ==
        mapOf((policySession to 24153) to speaker, (foreignPolicy to 24154) to speaker))
    check(NativePolicyTrack.read(policyDump.reader(), setOf(secondSession)) == mapOf((secondSession to 24151) to a2dp))
    check(NativePolicyTrack.read((policyDump + "\n" + "z".repeat(65537)).reader(), setOf(policySession)).isEmpty())
    val handover = NativePlaybackContinuity(setOf(9004247), setOf(9068785))
    check(handover.matches(mapOf(9004247 to (9068785 to false))))
    check(!handover.matches(mapOf(11 to (12 to true))))
    check(!handover.matches(mapOf(11 to (9068785 to false))))
    check(handover.matches(mapOf(11 to (9068785 to true))))
    check(!handover.matches(emptyMap()))
    check(!handover.matches(mapOf(11 to (12 to false))))
    check(handover.matches(mapOf(11 to (12 to true))))
    handover.verified(setOf(11))
    check(handover.matches(mapOf(11 to (12 to false))))
    val waiting = NativePlaybackContinuity(emptySet(), emptySet())
    check(!waiting.matches(emptyMap()) && !waiting.matches(mapOf(1 to (2 to false))))
    check(waiting.matches(mapOf(1 to (2 to true))))
    check(wire.ongoing("waiting_playback") && wire.ongoing("verified") && !wire.ongoing("observed") && !wire.ongoing("released"))
    val calls = mutableListOf<String>()
    fun checkProbe(reg: () -> Int, drop: (() -> Boolean)?, sample: (Int) -> String = { "sample:$it" }) =
        runCatching { NativeProbePolicy.inspect({ calls += "register"; reg() },
            drop?.let { release -> { calls += "release"; release() } }, { status -> calls += "sample"; sample(status) }) }
    check(checkProbe({ 0 }, null).exceptionOrNull() is NativeProbePolicy.ReleaseFailure && calls.isEmpty())
    check(checkProbe({ 0 }, { true }).getOrThrow() == "sample:0" && calls == listOf("register", "sample", "release"))
    calls.clear()
    check(checkProbe({ -1 }, { true }).getOrThrow() == "sample:-1" && calls == listOf("register", "sample"))
    calls.clear()
    check(checkProbe({ error("registration reply lost") }, { true }).isFailure && calls == listOf("register", "release"))
    calls.clear()
    check(checkProbe({ 0 }, { true }) { error("read failed") }.isFailure && calls == listOf("register", "sample", "release"))
    for (release in listOf<() -> Boolean>({ false }, { error("backend died") })) {
        calls.clear()
        check(checkProbe({ 0 }, release).exceptionOrNull() is NativeProbePolicy.ReleaseFailure)
        check(calls == listOf("register", "sample", "release"))
    }
    checkDirectPlaybackLease()
    checkLocalCopyEvidence()
    checkLegacyPolicyPlayback()
    checkExclusiveMediaOutput()
    println("Native app route checks passed, including two-UID output isolation, scoped IPC, direct-root renewal and local copy evidence.")
}

private fun checkDirectPlaybackLease() {
    val start = 11_000L
    val checkAt = start + DirectPlaybackLease.CHECK_AFTER_MS
    val expires = start + DirectPlaybackLease.WINDOW_MS
    val denied = DirectPlaybackLease(start)
    check(!denied.confirm(1, start) && denied.request(checkAt - 1) == null)
    check(denied.nextDelay(checkAt - 1) == 1L)
    val first = checkNotNull(denied.request(checkAt))
    check(denied.request(checkAt) == null && denied.nextDelay(checkAt) == 30_000L)
    check(!denied.confirm(first + 1, checkAt) && !denied.confirm(first, checkAt - 1))
    check(!denied.expired(expires - 1) && denied.expired(expires))
    check(!denied.confirm(first, expires) && !denied.confirm(first, expires + 1))
    check(denied.request(expires + 1) == null)

    val paused = DirectPlaybackLease(start)
    check(paused.nextDelay(checkAt, playing = false) == 30_000L)
    val inFlight = checkNotNull(paused.request(checkAt))
    check(paused.confirm(inFlight, checkAt + 100L, playing = false))
    check(paused.nextDelay(checkAt + 100L, playing = false) == 29_900L)
    check(!paused.confirm(inFlight, checkAt + 101L))
    val resumed = checkNotNull(paused.request(expires - 1000L))
    check(paused.confirm(resumed, expires - 1L) && !paused.expired(expires))

    val playing = DirectPlaybackLease(start)
    var challengeTime = checkAt
    var previous = 0L
    repeat(96) {
        val ticket = checkNotNull(playing.request(challengeTime))
        check(ticket == previous + 1 && !playing.confirm(previous, challengeTime))
        check(playing.confirm(ticket, challengeTime + 29_999L))
        check(!playing.confirm(ticket, challengeTime + 29_999L))
        check(playing.nextDelay(challengeTime + 30_000L) == DirectPlaybackLease.CHECK_AFTER_MS - 30_000L)
        previous = ticket
        challengeTime += DirectPlaybackLease.CHECK_AFTER_MS
    }
    val expiredWithoutReply = challengeTime - DirectPlaybackLease.CHECK_AFTER_MS + DirectPlaybackLease.WINDOW_MS
    check(playing.expired(expiredWithoutReply) && playing.request(expiredWithoutReply) == null)
}

private fun checkExclusiveMediaOutput() {
    val speaker = setOf(2)
    val bluetooth = setOf(31)
    val other = OtherMediaPlayer(10119, 41, 217, speaker)
    val guard = NativeRouteIsolation(listOf(other), 31, speaker)
    check(guard.check(listOf(other)) == null)
    check(guard.check(listOf(other.copy(outputs = speaker + bluetooth))) == "other_output_changed")
    check(guard.check(listOf(other.copy(outputs = bluetooth))) == "other_output_changed")
    check(guard.check(listOf(other.copy(outputs = emptySet()))) == "other_output_unverified")
    check(guard.check(emptyList()) == null)
    check(guard.check(listOf(other.copy(player = 42))) == null)
    check(guard.check(listOf(other.copy(player = 43, session = 888, outputs = bluetooth))) == "other_output_changed")
    val newcomer = other.copy(uid = 10121, player = 44)
    check(guard.check(listOf(newcomer.copy(outputs = bluetooth))) == "other_output_unverified")
    check(guard.check(listOf(newcomer)) == null)
    check(guard.check(listOf(newcomer.copy(outputs = bluetooth))) == "other_output_changed")
    check(NativeRouteIsolation(emptyList(), 31, bluetooth).check(listOf(newcomer.copy(outputs = bluetooth))) == null)

    val full = "00:11:22:33:44:55"
    val masked = "XX:XX:XX:XX:44:55"
    check(NativeBluetoothPort.address(masked, full) == full && NativeBluetoothPort.address(full, masked) == full)
    check(NativeBluetoothPort.address(masked, masked) == null)
    check(!NativeBluetoothPort.matches(masked, full.replace("44", "45")))
    check(!NativeBluetoothPort.matches(full, "FF:EE:DD:CC:44:55"))
    check(!NativeBluetoothPort.matches("", full))
    val standard = checkNotNull(NativeMediaMixRule.forPlayback(listOf(1 to 0)))
    check(standard.covers(14, 818) && !standard.covers(0, 818) && !standard.covers(4, 818))
    val mixed = checkNotNull(NativeMediaMixRule.forPlayback(listOf(1 to 41, 0 to 89)))
    check(mixed.covers(1, 41) && mixed.covers(0, 89) && !mixed.covers(0, 90) && !mixed.covers(2, 41))
    check(NativeMediaMixRule.forPlayback(listOf(0 to 0)) == null)
    check(NativeMediaMixRule.forPlayback(listOf(1 to 0, 0 to 89)) == null)
}
