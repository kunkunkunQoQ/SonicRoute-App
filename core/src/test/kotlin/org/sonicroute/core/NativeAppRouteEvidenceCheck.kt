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
    val physical = NativeFlingerTrack.read(lines.asSequence(), 10777, setOf(60801))
    val a2dp = setOf("AUDIO_DEVICE_OUT_BLUETOOTH_A2DP")
    val speaker = setOf("AUDIO_DEVICE_OUT_SPEAKER")
    check(physical[60801] == listOf(NativeFlingerTrack(3, 1, a2dp, 245, true)))
    val dump = lines.joinToString("\n")
    check(NativeFlingerTrack.read(dump.reader(), 10777, setOf(60801)) == physical)
    val gameDump = dump.replace("  3   1  0", "  3   e  0")
    check(NativeFlingerTrack.read(gameDump.reader(), 10777, setOf(60801))[60801]?.single()?.usage == 14)
    check(NativeFlingerTrack.read((dump + "\n" + "z".repeat(65537)).reader(), 10777, setOf(60801)).isEmpty())
    check(NativeFlingerTrack.confirmOutputs(setOf(5), setOf(7), true).isEmpty())
    check(NativeFlingerTrack.confirmOutputs(setOf(5), emptySet(), true).isEmpty())
    check(NativeFlingerTrack.confirmOutputs(setOf(5), emptySet(), false) == setOf(5))
    check(NativeFlingerTrack.confirmOutputs(emptySet(), setOf(7), true) == setOf(7))
    check(NativeFlingerTrack.confirmOutputs(setOf(5, 7), setOf(7), true).isEmpty())
    check(NativeFlingerTrack.confirmOutputs(setOf(24195), setOf(3), true, policyMatchesMixer = true) == setOf(3))
    check(NativeFlingerTrack.read(lines.map { it.replace("Standby: no", "Standby: yes") }.asSequence(), 10777, setOf(60801)).isEmpty())
    check(NativeFlingerTrack.read(lines.asSequence(), 10777, setOf(60802)).isEmpty())
    val dormant = NativeFlingerTrack.read(lines.map { it.replace("Standby: no", "Standby: yes") }.asSequence(), 10777, setOf(60801), includeInactive = true)
    check(dormant[60801]?.isNotEmpty() == true && dormant[60801]!!.none { it.active })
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
    check(NativePolicyTrack.read(policyDump.reader(), 10258, setOf(9068785)) == mapOf((9068785 to 24153) to speaker))
    check(NativePolicyTrack.read(policyDump.reader(), 10258, setOf(9068777)) == mapOf((9068777 to 24151) to a2dp))
    check(NativePolicyTrack.read((policyDump + "\n" + "z".repeat(65537)).reader(), 10258, setOf(9068785)).isEmpty())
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
    checkLocalCopyEvidence()
    checkLegacyPolicyPlayback()
    println("Native app route checks passed, including player identity, route and restore, the signed root endpoint, bounded IPC, policy release and local copy evidence fixtures.")
}
