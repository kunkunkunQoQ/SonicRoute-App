package org.sonicroute.core

import java.io.File
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

fun main(args: Array<String>) {
    checkOwnedTrackFocus()
    checkCaptureSendVolume()
    val work = ArrayDeque<Runnable>()
    val executor = Executor { work.add(it) }
    val credits = mutableListOf<Long>()
    val input = SrapPcmInput(executor, credits::add)
    val packets = File(args[0]).readLines().filter { it.isNotBlank() && !it.startsWith("#") }.map { row ->
        val fields = row.split('|')
        val wire = fields.last().chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val frame = checkNotNull(SrapCodec.readFrame(wire.inputStream()))
        check(frame.type == SrapFrameType.DATA && frame.streamId == 1L)
        check(frame.payload.size == SrapPcmInput.HEADER + fields[2].toInt() * 4)
        frame.payload
    }
    fun packet(seq: Int, pos: Long) = ByteBuffer.allocate(16).putInt(seq).putLong(pos).putInt(1).array()
    check(!input.receive(packets[1]))
    check(input.receive(packets[0]) && !input.receive(packets[0]) && input.receive(packets[1]))
    check(!input.receive(packet(2, 0)) && !input.receive(ByteArray(3856)) && !input.receive(ByteArray(13)))
    check(input.receive(packet(2, 3)) && input.receive(packet(3, 4)) && !input.receive(packet(4, 5)))
    check(input.take() === packets[0] && credits.isEmpty() && !input.receive(packet(4, 5)))
    input.written()
    check(input.take() === packets[1])
    input.written()
    check(work.size == 1)
    work.removeFirst().run()
    check(credits == listOf(2L) && input.receive(packet(4, 5)))
    repeat(3) { check(input.take() != null); input.written() }
    val waiting = CompletableFuture.supplyAsync { input.take() }
    input.close()
    check(waiting.get(1, TimeUnit.SECONDS) == null && !input.receive(packet(5, 6)))

    val base = TestOperationBridge()
    val uid = UUID.randomUUID().toString()
    val player = MediaPlayerSnapshot(uid, "example.music", "Music", "Track", "", false, 2, 6, 0, 2000, 1.0)
    var activePlayers = listOf(player)
    val initial = base.currentPermissionSnapshot()
    var snapshot = initial.copy(capabilityEntries = initial.capabilityEntries + mapOf(
        Capability.MEDIA_CONTROL to CapabilityEntry(CapabilityStatus.AVAILABLE, scope = "active_media", limits = mapOf("packageState" to "1")),
        Capability.CAPTURE_APP to CapabilityEntry(CapabilityStatus.AVAILABLE, scope = "other_app:example.music")))
    var completion: ((OperationResult<MediaPlayerSnapshot>) -> Unit)? = null
    var cancelCount = 0
    var captureClosed = 0
    var openedScope: String? = null
    var catalogReads = 0
    var packageReads = 0
    val sentLevels = mutableListOf<Int>()
    lateinit var volume: CaptureSendVolume
    fun reader(scope: String): OperationResult<PlaybackCapture> {
        openedScope = scope
        volume = CaptureSendVolume { sentLevels += volume.sentPercent!! }
        return OperationResult.Done(object : PlaybackCapture {
            override val sendVolume = volume
            override fun read(buffer: ByteArray, offset: Int, count: Int): Int { buffer[offset] = 7; return 4 }
            override fun close() { captureClosed++ }
        })
    }
    val ops = object : SrapOperationBridge by base {
        override fun currentPermissionSnapshot() = snapshot
        override fun readMedia(sessionId: String, revision: Long): OperationResult<List<MediaPlayerSnapshot>> {
            catalogReads++
            return OperationResult.Done(activePlayers)
        }
        override fun readMediaPackageState(sessionId: String, revision: Long, packageName: String): OperationResult<Boolean> {
            packageReads++
            return when (packageName) {
                "org.sonicroute.app" -> OperationResult.Done(true)
                "bin.mt.plus" -> OperationResult.Done(false)
                "example.multi" -> OperationResult.Failure(ProtocolError.BUSY)
                else -> OperationResult.Failure(ProtocolError.TARGET_UNAVAILABLE)
            }
        }
        override fun controlMedia(sessionId: String, revision: Long, key: String, action: String, position: Long?,
            completed: (OperationResult<MediaPlayerSnapshot>) -> Unit): OperationResult<AutoCloseable> {
            completion = completed
            return OperationResult.Done(AutoCloseable { cancelCount++ })
        }
        override fun grantsCapture(session: String, peer: String) = session == "session" && peer == "peer"
        override fun openCapture(session: String, revision: Long, peer: String, app: String) = reader("other_app:$app")
        override fun openDeviceCapture(session: String, revision: Long, peer: String) = reader("device_media")
    }
    val media = SrapMediaRequests(ops)
    val replies = mutableListOf<OperationResult<JsonObject>>()
    val watch = StrictJson.obj("watchId" to StrictJson.str(UUID.randomUUID().toString()))
    fun readState(params: JsonObject): OperationResult<JsonObject> {
        media.execute("session", "state", "media.get", snapshot.capabilityRevision, params, replies::add)
        return replies.removeLast()
    }
    fun stateOf(pkg: String) = StrictJson.obj("packageName" to StrictJson.str(pkg), "fields" to StrictJson.str("state"))
    val checkedPackages = mutableSetOf<String>()
    for (row in File(args[1]).readLines(Charsets.UTF_8).filter { it.isNotBlank() && !it.startsWith("#") }) {
        val fields = row.split('|')
        check(fields.size == 3 && checkedPackages.add(fields[0]))
        val params = StrictJson.parse(fields[1]) as JsonObject
        check(params == stateOf(fields[0]))
        val actual = (readState(params) as OperationResult.Done).value
        check(actual == StrictJson.parse(fields[2]) && actual.fields.keys == setOf("packageName", "playing"))
    }
    check(checkedPackages == setOf("org.sonicroute.app", "bin.mt.plus"))
    check((readState(stateOf("example.missing")) as OperationResult.Failure).error == ProtocolError.TARGET_UNAVAILABLE)
    check((readState(stateOf("example.multi")) as OperationResult.Failure).error == ProtocolError.BUSY)
    for (invalid in listOf(stateOf("*"), JsonObject(stateOf("example.music").fields + watch.fields),
        StrictJson.obj("packageName" to StrictJson.str("example.music"), "fields" to StrictJson.str("title")))) {
        check((readState(invalid) as OperationResult.Failure).error == ProtocolError.INVALID_ARGUMENT)
    }
    val withState = snapshot
    snapshot = snapshot.copy(capabilityEntries = snapshot.capabilityEntries +
        (Capability.MEDIA_CONTROL to CapabilityEntry(CapabilityStatus.AVAILABLE, scope = "active_media")))
    check((readState(stateOf("example.music")) as OperationResult.Failure).error == ProtocolError.UNSUPPORTED)
    snapshot = withState
    check(packageReads == 4 && catalogReads == 0 && !media.isWatching())
    media.execute("session", "get", "media.get", snapshot.capabilityRevision, watch, replies::add)
    check(replies.removeLast() is OperationResult.Done && media.isWatching())
    for (count in listOf(16, 17)) {
        activePlayers = List(count) { player.copy(sessionKey = UUID.randomUUID().toString()) }
        media.execute("session", "get", "media.get", snapshot.capabilityRevision, StrictJson.obj(), replies::add)
        val limit = (replies.removeLast() as OperationResult.Done).value
        check(limit["truncated"] == JsonBool(count > 16))
        val sent = (limit["players"] as JsonArray).items.map { SrapCodec.requiredText(it as JsonObject, "sessionKey") }
        check(sent == activePlayers.take(16).map { it.sessionKey })
    }
    val command = StrictJson.obj("sessionKey" to StrictJson.str(uid), "action" to StrictJson.str("play"))
    media.execute("session", "change", "media.control", snapshot.capabilityRevision, command, replies::add)
    check(replies.isEmpty())
    media.execute("session", "other", "media.control", snapshot.capabilityRevision, command, replies::add)
    check((replies.removeLast() as OperationResult.Failure).error == ProtocolError.BUSY)
    media.cancel("change")
    completion!!(OperationResult.Done(player))
    check(cancelCount == 1 && (replies.single() as OperationResult.Failure).error == ProtocolError.CANCELED)
    replies.clear()
    media.update(initial)
    check(!media.isWatching())

    val received = mutableListOf<ByteArray>()
    val capture = SrapCapture(ops, executor, { 2L }, { true }, { _, data -> received += data; true }, { _, _ -> })
    val params = StrictJson.obj("appKey" to StrictJson.str("example.music"), "encoding" to StrictJson.str(SrapPcmInput.FORMAT),
        "keepPhoneAudio" to StrictJson.bool(true))
    check(capture.open("wrong", "peer", snapshot.capabilityRevision, params) is OperationResult.Failure)
    check(capture.open("session", "peer", snapshot.capabilityRevision, params) is OperationResult.Done)
    check(received.isEmpty())
    fun credit(n: Int) = capture.credit(StrictJson.obj("streamId" to StrictJson.num(2), "consumedPackets" to StrictJson.num(n)))
    check(credit(1) is OperationResult.Failure && credit(0) is OperationResult.Done)
    while (work.isNotEmpty()) work.removeFirst().run()
    check(received.size == 4 && received.withIndex().all { (i, bytes) ->
        val header = ByteBuffer.wrap(bytes)
        header.int == i && header.long == i.toLong() && bytes[12] == 7.toByte()
    })
    check(sentLevels == listOf(100))
    volume.request(50)
    check(volume.sentPercent == 100 && credit(5) is OperationResult.Failure && credit(2) is OperationResult.Done)
    work.removeFirst().run()
    check(received.size == 6 && received.takeLast(2).all { it[12] == 3.toByte() })
    volume.request(0)
    check(credit(6) is OperationResult.Done)
    work.removeFirst().run()
    check(received.size == 10 && received.takeLast(4).all { bytes -> bytes.drop(12).all { it == 0.toByte() } })
    check(sentLevels == listOf(100, 50, 0))
    snapshot = initial
    capture.revalidate()
    check(captureClosed == 1 && credit(2) is OperationResult.Failure)
    val vectorFile = File(args[0]).resolveSibling("srap-capture-v1.txt")
    val captureVectors = vectorFile.readLines(Charsets.UTF_8).filter { it.isNotBlank() && !it.startsWith("#") }.map { it.split('|') }
    check(captureVectors.map { it.first() }.toSet() == setOf("audio.capture.app", "audio.capture.device") && captureVectors.size == 2)
    val blocked = CapabilityEntry(CapabilityStatus.NEEDS_AUTHORIZATION, reason = "local_playback_capture_consent")
    val ungranted = initial.capabilityEntries + mapOf(Capability.CAPTURE_APP to blocked, Capability.CAPTURE_DEVICE to blocked)
    for ((index, row) in captureVectors.withIndex()) {
        check(row.size == 5)
        val deviceMedia = row[0] == "audio.capture.device"
        val capability = if (deviceMedia) Capability.CAPTURE_DEVICE else Capability.CAPTURE_APP
        val scope = if (deviceMedia) "device_media" else "other_app:example.music"
        val limits = (StrictJson.parse(row[2]) as JsonObject).fields.mapValues { (_, value) -> (value as JsonString).value }
        check(row[1] == scope && limits == mapOf("pcm" to SrapPcmInput.FORMAT, "mode" to "playback_capture",
            "grant" to if (deviceMedia) "8" else "7", "autoplay" to "pc_output_v1"))
        val request = StrictJson.parse(row[3]) as JsonObject
        val other = StrictJson.parse(captureVectors[1 - index][3]) as JsonObject
        val revision = initial.capabilityRevision + index + 1L
        snapshot = initial.copy(capabilityRevision = revision, capabilityEntries = ungranted)
        openedScope = null
        check(capture.open("session", "peer", revision, request) is OperationResult.Failure)
        snapshot = snapshot.copy(capabilityEntries = ungranted + (capability to CapabilityEntry(CapabilityStatus.AVAILABLE, scope = scope, limits = limits)))
        check(capture.open("other-session", "peer", revision, request) is OperationResult.Failure)
        check(capture.open("session", "other-peer", revision, request) is OperationResult.Failure)
        check(capture.open("session", "peer", revision - 1, request) is OperationResult.Failure)
        check(capture.open("session", "peer", revision, other) is OperationResult.Failure)
        val mixed = JsonObject(request.fields + other.fields)
        check(capture.open("session", "peer", revision, mixed) is OperationResult.Failure)
        check(openedScope == null)
        val response = (capture.open("session", "peer", revision, request) as OperationResult.Done).value
        check(response == StrictJson.parse(row[4]) && openedScope == scope)
        check(volume.requestedPercent == 100 && volume.sentPercent == null)
        snapshot = snapshot.copy(capabilityEntries = ungranted)
        capture.revalidate()
        check(captureClosed == index + 2 && credit(0) is OperationResult.Failure)
    }
    media.close()
    capture.close()
    checkDynamicMultiAppCapture()
    println("PASS owned-track focus, PCM, isolated app/device capture grants and revocation, dynamic multi-app hot-swap & continuity, media commands, 16-player boundary and package-state vectors")
}

private fun checkDynamicMultiAppCapture() {
    val work = ArrayDeque<Runnable>()
    val executor = Executor { work.add(it) }
    val base = TestOperationBridge()
    val initial = base.currentPermissionSnapshot()
    val blocked = CapabilityEntry(CapabilityStatus.NEEDS_AUTHORIZATION, reason = "local_playback_capture_consent")
    val dynamicLimits = mapOf(
        "pcm" to SrapPcmInput.FORMAT,
        "mode" to "playback_capture",
        "grant" to "12",
        "targets" to CaptureTargetSelection.DYNAMIC_TARGETS_LIMIT,
        "reusable" to "1"
    )
    var snapshot = initial.copy(
        capabilityRevision = initial.capabilityRevision + 1,
        capabilityEntries = initial.capabilityEntries + mapOf(
            Capability.CAPTURE_APP to blocked,
            Capability.CAPTURE_DEVICE to CapabilityEntry(CapabilityStatus.AVAILABLE, scope = CaptureTargetSelection.MODE_DEVICE, limits = dynamicLimits)
        )
    )
    var currentTargets = CaptureTargetSelection.DEVICE_MEDIA
    var currentPayloadByte: Byte = 11
    var closedCount = 0
    val sentLevels = mutableListOf<Int>()
    lateinit var volume: CaptureSendVolume
    volume = CaptureSendVolume { sentLevels += volume.sentPercent!! }
    val ops = object : SrapOperationBridge by base {
        override fun currentPermissionSnapshot() = snapshot
        override fun grantsCapture(session: String, peer: String) = session == "session" && peer == "peer"
        override fun openDeviceCapture(session: String, revision: Long, peer: String): OperationResult<PlaybackCapture> {
            currentTargets = CaptureTargetSelection.DEVICE_MEDIA
            currentPayloadByte = 11
            return OperationResult.Done(object : PlaybackCapture {
                override val sendVolume = volume
                override fun read(buffer: ByteArray, offset: Int, count: Int): Int { buffer[offset] = currentPayloadByte; return 4 }
                override fun close() { closedCount++ }
            })
        }
        override fun openAppsCapture(session: String, revision: Long, peer: String, appKeys: List<String>): OperationResult<PlaybackCapture> {
            currentTargets = CaptureTargetSelection.apps(appKeys)
            currentPayloadByte = 22
            return OperationResult.Done(object : PlaybackCapture {
                override val sendVolume = volume
                override fun read(buffer: ByteArray, offset: Int, count: Int): Int { buffer[offset] = currentPayloadByte; return 4 }
                override fun close() { closedCount++ }
            })
        }
        override fun readCaptureTargets(session: String, peer: String) = OperationResult.Done(currentTargets)
        override fun updateCaptureTargets(
            session: String,
            revision: Long,
            peer: String,
            mode: String,
            action: String,
            appKeys: List<String>
        ): OperationResult<CaptureTargetSelection> {
            currentTargets = when (mode) {
                CaptureTargetSelection.MODE_DEVICE -> CaptureTargetSelection.DEVICE_MEDIA
                CaptureTargetSelection.MODE_APPS -> when (action) {
                    CaptureTargetSelection.ACTION_REPLACE -> CaptureTargetSelection.apps(appKeys)
                    CaptureTargetSelection.ACTION_ADD -> CaptureTargetSelection.apps((currentTargets.appKeys + appKeys).distinct())
                    CaptureTargetSelection.ACTION_REMOVE -> {
                        val remaining = currentTargets.appKeys.filterNot { it in appKeys }
                        if (remaining.isEmpty()) return OperationResult.Failure(ProtocolError.INVALID_ARGUMENT, "empty_targets")
                        CaptureTargetSelection.apps(remaining)
                    }
                    else -> return OperationResult.Failure(ProtocolError.INVALID_ARGUMENT)
                }
                else -> return OperationResult.Failure(ProtocolError.INVALID_ARGUMENT)
            }
            currentPayloadByte = if (currentTargets.deviceMedia) 33 else (40 + currentTargets.appKeys.size).toByte()
            return OperationResult.Done(currentTargets)
        }
    }
    val received = mutableListOf<ByteArray>()
    val endedReasons = mutableListOf<ProtocolError>()
    val capture = SrapCapture(ops, executor, { 4L }, { true }, { _, data -> received += data; true }, { _, err -> endedReasons += err })
    val rev = snapshot.capabilityRevision

    // Invalid multi-app requests rejected cleanly
    check(capture.open("session", "peer", rev, StrictJson.obj(
        "appKeys" to StrictJson.arr(emptyList()), "encoding" to StrictJson.str(SrapPcmInput.FORMAT), "keepPhoneAudio" to StrictJson.bool(true)
    )) is OperationResult.Failure)
    check(capture.open("session", "peer", rev, StrictJson.obj(
        "appKeys" to StrictJson.arr(listOf(StrictJson.str("not valid pkg"))), "encoding" to StrictJson.str(SrapPcmInput.FORMAT), "keepPhoneAudio" to StrictJson.bool(true)
    )) is OperationResult.Failure)
    check(capture.open("session", "peer", rev, StrictJson.obj(
        "scope" to StrictJson.str("device_media"), "appKeys" to StrictJson.arr(listOf(StrictJson.str("example.a"))),
        "encoding" to StrictJson.str(SrapPcmInput.FORMAT), "keepPhoneAudio" to StrictJson.bool(true)
    )) is OperationResult.Failure)

    // Open with multi-app appKeys under CAPTURE_DEVICE (CAPTURE_APP stays NEEDS_AUTHORIZATION!)
    val opened = (capture.open("session", "peer", rev, StrictJson.obj(
        "appKeys" to StrictJson.arr(listOf(StrictJson.str("example.a"), StrictJson.str("example.b"))),
        "encoding" to StrictJson.str(SrapPcmInput.FORMAT),
        "keepPhoneAudio" to StrictJson.bool(true)
    )) as OperationResult.Done).value
    check(opened == StrictJson.obj("streamId" to StrictJson.num(4), "encoding" to StrictJson.str(SrapPcmInput.FORMAT), "credit" to StrictJson.num(4)))
    check((capture.readTargets("session", "peer", rev, StrictJson.obj()) as OperationResult.Done).value ==
        CaptureTargetSelection.apps(listOf("example.a", "example.b")).toJson(4L))

    // Pump initial 4 packets (seq 0..3, payload 22)
    check(capture.credit(StrictJson.obj("streamId" to StrictJson.num(4), "consumedPackets" to StrictJson.num(0))) is OperationResult.Done)
    while (work.isNotEmpty()) work.removeFirst().run()
    check(received.size == 4 && received.all { it[12] == 22.toByte() })

    // Live add third app -> seq/position stay continuous, capture never closes!
    val added = (capture.updateTargets("session", "peer", rev, StrictJson.obj(
        "mode" to StrictJson.str("apps"), "action" to StrictJson.str("add"),
        "appKeys" to StrictJson.arr(listOf(StrictJson.str("example.c")))
    )) as OperationResult.Done).value
    check(added == CaptureTargetSelection.apps(listOf("example.a", "example.b", "example.c")).toJson(4L))
    check(closedCount == 0)
    check(capture.credit(StrictJson.obj("streamId" to StrictJson.num(4), "consumedPackets" to StrictJson.num(2))) is OperationResult.Done)
    while (work.isNotEmpty()) work.removeFirst().run()
    check(received.size == 6 && received.takeLast(2).all { it[12] == 43.toByte() })

    // Live remove one app, then reject removing all remaining apps, reject uid field
    val removed = (capture.updateTargets("session", "peer", rev, StrictJson.obj(
        "mode" to StrictJson.str("apps"), "action" to StrictJson.str("remove"),
        "appKeys" to StrictJson.arr(listOf(StrictJson.str("example.a")))
    )) as OperationResult.Done).value
    check(removed == CaptureTargetSelection.apps(listOf("example.b", "example.c")).toJson(4L))
    check((capture.updateTargets("session", "peer", rev, StrictJson.obj(
        "mode" to StrictJson.str("apps"), "action" to StrictJson.str("remove"),
        "appKeys" to StrictJson.arr(listOf(StrictJson.str("example.b"), StrictJson.str("example.c")))
    )) as OperationResult.Failure).error == ProtocolError.INVALID_ARGUMENT)
    check((capture.updateTargets("session", "peer", rev, StrictJson.obj(
        "mode" to StrictJson.str("apps"), "uid" to StrictJson.num(10258),
        "appKeys" to StrictJson.arr(listOf(StrictJson.str("example.b")))
    )) as OperationResult.Failure).error == ProtocolError.INVALID_ARGUMENT)

    // Live switch to whole-device media while streaming
    val toDevice = (capture.updateTargets("session", "peer", rev, StrictJson.obj(
        "mode" to StrictJson.str("device_media"), "action" to StrictJson.str("replace")
    )) as OperationResult.Done).value
    check(toDevice == CaptureTargetSelection.DEVICE_MEDIA.toJson(4L))
    check(capture.credit(StrictJson.obj("streamId" to StrictJson.num(4), "consumedPackets" to StrictJson.num(4))) is OperationResult.Done)
    while (work.isNotEmpty()) work.removeFirst().run()
    check(received.size == 8 && received.takeLast(2).all { it[12] == 33.toByte() })
    // Verify unbroken seq (0..7) and position (0..7) across every live target switch!
    for ((i, bytes) in received.withIndex()) {
        val header = ByteBuffer.wrap(bytes)
        check(header.int == i && header.long == i.toLong()) { "PCM discontinuity at packet $i" }
    }
    check(closedCount == 0 && endedReasons.isEmpty())

    // Revoking CAPTURE_DEVICE closes stream cleanly and blocks further target updates
    snapshot = snapshot.copy(capabilityRevision = rev + 1, capabilityEntries = snapshot.capabilityEntries + (Capability.CAPTURE_DEVICE to blocked))
    capture.revalidate()
    check(closedCount == 1 && endedReasons == listOf(ProtocolError.PERMISSION_LOST))
    check(capture.readTargets("session", "peer", rev + 1, StrictJson.obj()) is OperationResult.Failure)
    check(capture.updateTargets("session", "peer", rev + 1, StrictJson.obj("mode" to StrictJson.str("device_media"))) is OperationResult.Failure)
    capture.close()
}

private fun checkCaptureSendVolume() {
    val volume = CaptureSendVolume { error("Packing a block must not confirm transmission") }
    val full = byteArrayOf(9, 0, -128, -1, 127, -1, -1, 1, 0, 8)
    check(volume.applyTo(full, 1, 8) == 100 && volume.sentPercent == null)
    volume.request(50)
    check(volume.applyTo(full, 1, 8) == 50)
    check(full.contentEquals(byteArrayOf(9, 0, -64, -1, 63, 0, 0, 0, 0, 8)))
    volume.request(0)
    check(volume.applyTo(full, 1, 4) == 0 && full.contentEquals(byteArrayOf(9, 0, 0, 0, 0, 0, 0, 0, 0, 8)))
    check(runCatching { volume.request(101) }.isFailure && runCatching { volume.request(-1) }.isFailure)
    check(runCatching { volume.applyTo(full, 1, 3) }.isFailure && runCatching { volume.applyTo(full, 8, 4) }.isFailure)
}
