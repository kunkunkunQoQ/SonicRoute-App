package org.sonicroute.core

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

fun main(args: Array<String>) {
    val portrait = ScreenFrames.fitSize(1080, 2400)
    check(portrait == (576 to 1280))
    check(ScreenFrames.fitSize(2400, 1080) == (portrait.second to portrait.first))
    check(ScreenFrames.fitSize(600, 400) == (592 to 400))
    val vector = readBusinessVectors(args.single()).getValue("display.annexb")
    val base = TestOperationBridge()
    val initial = base.currentPermissionSnapshot()
    val snapshot = initial.copy(capabilityEntries = initial.capabilityEntries +
        (Capability.MIRROR_DISPLAY to CapabilityEntry(CapabilityStatus.AVAILABLE, scope = "one_projection")))
    val stopped = AtomicInteger()
    var grant = true
    lateinit var frames: ScreenFrames
    val ops = object : SrapOperationBridge by base {
        override fun currentPermissionSnapshot() = snapshot
        override fun grantsDisplay(session: String, peer: String) = grant && session == "chosen" && peer == "pin"
        override fun openDisplay(session: String, peer: String, revision: Long): OperationResult<ScreenFrames> {
            frames = ScreenFrames(720, 1280) { stopped.incrementAndGet() }
            return OperationResult.Done(frames)
        }
    }
    val chunks = CopyOnWriteArrayList<ByteArray>()
    var id = 0L
    val manager = SrapDisplay(ops, { true }, { id += 2; id }, { _, bytes -> chunks += bytes; true })
    val codec = StrictJson.obj("codec" to StrictJson.str("h264"))
    fun open(session: String = "chosen") = manager.open(session, "pin", snapshot.capabilityRevision, codec, "start")
    fun next(seq: Long, request: String = "next"): CompletableFuture<OperationResult<JsonObject>> {
        val result = CompletableFuture<OperationResult<JsonObject>>()
        manager.next(request, StrictJson.obj("streamId" to StrictJson.num(id), "seq" to StrictJson.num(seq)), result::complete)
        return result
    }
    fun ok(f: CompletableFuture<OperationResult<JsonObject>>) = (f.get(3, TimeUnit.SECONDS) as OperationResult.Done).value
    val config = ScreenUnit(vector.frame.payload, SrapCodec.requiredLong(vector.metadata, "ptsUs"),
        (vector.metadata["config"] as JsonBool).value, (vector.metadata["key"] as JsonBool).value)
    val key = ScreenUnit(ByteArray(40_000) { 8 }, 700, false, true)
    val delta = ScreenUnit(byteArrayOf(2,3), 900, false, false)
    try {
        check(open("another") is OperationResult.Failure)
        check(SrapCodec.requiredLong((open() as OperationResult.Done).value, "streamId") == 2L)
        check(open() is OperationResult.Failure && chunks.isEmpty())
        val pending = next(SrapCodec.requiredLong(vector.metadata, "seq"))
        check(!pending.isDone && (next(0, "other").get() as OperationResult.Failure).error == ProtocolError.BUSY)
        frames.offer(config); frames.offer(delta)
        check(!pending.isDone && chunks.isEmpty())
        frames.offer(key)
        check(ok(pending).fields == vector.metadata.fields && chunks.single().contentEquals(vector.frame.payload))
        check(ok(next(1))["key"] == JsonBool(true) && chunks.map { it.size } == listOf(config.bytes.size,32768,7232))
        check(next(1).get() is OperationResult.Failure)
        repeat(4) { check(!frames.offer(delta)) }
        check(frames.offer(delta))
        val recovering = next(2)
        check(!recovering.isDone)
        frames.offer(key)
        check(ok(recovering)["config"] == JsonBool(true) && ok(next(3))["key"] == JsonBool(true))
        val revoked = next(4)
        grant = false
        manager.revalidate()
        check(revoked.get(3, TimeUnit.SECONDS) is OperationResult.Failure && stopped.get() == 1)
        grant = true
        check(open() is OperationResult.Done)
        manager.cancelRequest("start")
        check(stopped.get() == 2)
        check(open() is OperationResult.Done)
        val canceled = next(0)
        manager.cancelRequest("next")
        check(canceled.get(3, TimeUnit.SECONDS) is OperationResult.Failure && stopped.get() == 3)
        println("Screen protocol fixture passed: session grant, even DATA, frame-driven waits, bounded chunks, keyframe recovery, cancellation")
    } finally { manager.close() }
    checkRemoteInputProtocolAndStateMachine()
    checkCreditFlowAndRemoteInput()
}

private fun checkRemoteInputProtocolAndStateMachine() {
    val samples = listOf(
        RemoteInputProtocol.Command.Touch(RemoteInputProtocol.TOUCH_DOWN, 0, 32768, 65535, 65535, 1),
        RemoteInputProtocol.Command.Touch(RemoteInputProtocol.TOUCH_MOVE, 3, 1000, 2000, 32000, 1),
        RemoteInputProtocol.Command.Scroll(12345, 54321, -1500, 2000),
        RemoteInputProtocol.Command.NavAction(RemoteInputProtocol.NAV_BACK),
        RemoteInputProtocol.Command.NavAction(RemoteInputProtocol.NAV_VOLUME_UP),
        RemoteInputProtocol.Command.KeyEvent(RemoteInputProtocol.KEY_DOWN, 66, 0, 0x1000),
        RemoteInputProtocol.Command.TextCommit(RemoteInputProtocol.TEXT_FLAG_SUBMIT_IME, "你好 SonicRoute 123"),
        RemoteInputProtocol.Command.PinchGesture(32768, 32768, 12000, 26000, 160),
        RemoteInputProtocol.Command.PointerReset
    )
    for (cmd in samples) {
        val wire = RemoteInputProtocol.encode(cmd)
        val decoded = RemoteInputProtocol.decode(wire)
        check(decoded == cmd) { "Round-trip mismatch for $cmd -> $decoded" }
    }
    // Malformed payloads must fail closed
    check(RemoteInputProtocol.decode(byteArrayOf()) == null)
    check(RemoteInputProtocol.decode(byteArrayOf(2, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)) == null) // bad version
    check(RemoteInputProtocol.decode(byteArrayOf(1, 1, 0, 10, 0, 0, 0, 0, 0, 0, 0, 0)) == null) // pointerId=10 out of range
    check(RemoteInputProtocol.decode(byteArrayOf(1, 5, 0, 0, 3, 'a'.code.toByte(), 0, 'b'.code.toByte())) == null) // NUL in text
    check(RemoteInputProtocol.decode(byteArrayOf(1, 3, 99)) == null) // unknown nav code
    check(RemoteInputProtocol.mapNormalizedToPixel(0, 1080) == 0f)
    check(RemoteInputProtocol.mapNormalizedToPixel(65535, 1080) == 1079f)

    // State machine pointer tracking + watchdog + flood control + drainAll
    val sm = RemoteInputStateMachine(watchdogTimeoutMs = 500L)
    check(sm.accept(RemoteInputProtocol.Command.Touch(RemoteInputProtocol.TOUCH_DOWN, 0, 100, 200, 65535, 1), 1000L))
    check(!sm.accept(RemoteInputProtocol.Command.Touch(RemoteInputProtocol.TOUCH_MOVE, 1, 100, 200, 65535, 1), 1010L)) // unknown pointer
    check(sm.accept(RemoteInputProtocol.Command.Touch(RemoteInputProtocol.TOUCH_MOVE, 0, 150, 250, 65535, 1), 1020L))
    check(sm.hasActiveInputs)
    check(sm.collectExpired(1400L).isEmpty)
    val expired = sm.collectExpired(1600L)
    check(expired.pointers.single().pointerId == 0 && !sm.hasActiveInputs)

    check(sm.accept(RemoteInputProtocol.Command.Touch(RemoteInputProtocol.TOUCH_DOWN, 2, 10, 20, 65535, 1), 2000L))
    check(sm.accept(RemoteInputProtocol.Command.KeyEvent(RemoteInputProtocol.KEY_DOWN, 66, 0, 0), 2000L))
    val drained = sm.drainAll()
    check(drained.pointers.size == 1 && drained.keys.size == 1 && !sm.hasActiveInputs)
    println("PASS RemoteInputProtocol (7 opcodes + rejection) and RemoteInputStateMachine (watchdog + drain)")
}

private fun checkCreditFlowAndRemoteInput() {
    val base = TestOperationBridge()
    val initial = base.currentPermissionSnapshot()
    val snapshot = initial.copy(
        capabilityEntries = initial.capabilityEntries +
            (Capability.MIRROR_DISPLAY to CapabilityEntry(
                CapabilityStatus.AVAILABLE,
                scope = "one_projection",
                limits = mapOf("codec" to "h264", "flow" to ScreenFrames.FLOW_CREDIT, "fpsMax" to "60", "grant" to "7")
            )) +
            (Capability.REMOTE_INPUT to CapabilityEntry(
                CapabilityStatus.AVAILABLE,
                scope = "mirror_display",
                limits = mapOf("engine" to "a11y", "grant" to "7", "proto" to RemoteInputProtocol.PROTOCOL_ID)
            ))
    )
    lateinit var frames: ScreenFrames
    val receivedCommands = CopyOnWriteArrayList<RemoteInputProtocol.Command>()
    val sinkClosed = AtomicInteger()
    var lastOpts: DisplayOpenOptions? = null
    val ops = object : SrapOperationBridge by base {
        override fun currentPermissionSnapshot() = snapshot
        override fun grantsDisplay(session: String, peer: String) = session == "s1" && peer == "p1"
        override fun openDisplay(session: String, peer: String, revision: Long, options: DisplayOpenOptions): OperationResult<ScreenFrames> {
            lastOpts = options
            frames = ScreenFrames(720, 1280, displayWidth = 1080, displayHeight = 2400, rotation = 0) {}
            return OperationResult.Done(frames)
        }
        override fun openRemoteInput(
            session: String, peer: String, revision: Long, displayStreamId: Long, inputStreamId: Long
        ): OperationResult<Pair<RemoteInputSessionInfo, RemoteInputSink>> {
            val info = RemoteInputSessionInfo("a11y", 1080, 2400, 0, 2, "nav")
            val sink = object : RemoteInputSink {
                override fun onCommand(command: RemoteInputProtocol.Command): Boolean {
                    receivedCommands.add(command)
                    return true
                }
                override fun close() { sinkClosed.incrementAndGet() }
            }
            return OperationResult.Done(info to sink)
        }
    }

    val pushedEvents = CopyOnWriteArrayList<Long>()
    val pushedLatch = java.util.concurrent.CountDownLatch(2)
    val revokedReasons = CopyOnWriteArrayList<String>()
    var evenId = 0L
    lateinit var inputMgr: SrapRemoteInput
    val displayMgr = SrapDisplay(
        bridge = ops,
        current = { true },
        allocate = { evenId += 2; evenId },
        send = { _, _ -> true },
        sendFrameEvent = { _, seq, _, _, _, _ ->
            pushedEvents.add(seq)
            pushedLatch.countDown()
        },
        onStopped = { dispId, _ -> inputMgr.onDisplayStopped(dispId) }
    )
    inputMgr = SrapRemoteInput(
        bridge = ops,
        current = { true },
        activeDisplayStreamId = { displayMgr.activeStreamId() },
        isStreamIdReserved = { false },
        onRevoked = { _, reason -> revokedReasons.add(reason) }
    )
    try {
        // Opening remote input BEFORE mirror stream starts must fail with STALE_SESSION
        val premature = inputMgr.open("s1", "p1", snapshot.capabilityRevision, StrictJson.obj(
            "displayStreamId" to StrictJson.num(2),
            "inputStreamId" to StrictJson.num(1),
            "protocol" to StrictJson.str(RemoteInputProtocol.PROTOCOL_ID)
        ))
        check(premature is OperationResult.Failure && premature.error == ProtocolError.STALE_SESSION)

        // Open credit_v1 display stream at 60fps
        val opened = displayMgr.open("s1", "p1", snapshot.capabilityRevision, StrictJson.obj(
            "codec" to StrictJson.str("h264"),
            "flow" to StrictJson.str(ScreenFrames.FLOW_CREDIT),
            "maxFps" to StrictJson.num(60),
            "bitRate" to StrictJson.num(6_000_000),
            "credit" to StrictJson.num(4)
        ), "req-open") as OperationResult.Done
        check(SrapCodec.requiredText(opened.value, "flow") == ScreenFrames.FLOW_CREDIT && lastOpts?.maxFps == 60)
        val dispId = SrapCodec.requiredLong(opened.value, "streamId")

        // Offer config + key frame BEFORE credit(0): nothing pushed yet (race-free!)
        frames.offer(ScreenUnit(byteArrayOf(0, 0, 0, 1, 0x67, 0x42), 0, config = true, key = false))
        frames.offer(ScreenUnit(byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte()), 100, config = false, key = true))
        Thread.sleep(50)
        check(pushedEvents.isEmpty())

        // Client grants initial credit(0) -> server pushes config(seq=0) + key(seq=1)
        check(displayMgr.credit(StrictJson.obj("streamId" to StrictJson.num(dispId), "consumedFrames" to StrictJson.num(0))) is OperationResult.Done)
        check(pushedLatch.await(3, TimeUnit.SECONDS))
        check(pushedEvents.toList() == listOf(0L, 1L))

        // Open remote input bound to active mirror stream
        val inputOpen = inputMgr.open("s1", "p1", snapshot.capabilityRevision, StrictJson.obj(
            "displayStreamId" to StrictJson.num(dispId),
            "inputStreamId" to StrictJson.num(1),
            "protocol" to StrictJson.str(RemoteInputProtocol.PROTOCOL_ID)
        )) as OperationResult.Done
        check(SrapCodec.requiredText(inputOpen.value, "engine") == "a11y")

        val tapCmd = RemoteInputProtocol.Command.Touch(RemoteInputProtocol.TOUCH_DOWN, 0, 1000, 2000, 65535, 1)
        check(inputMgr.handleData(1L, RemoteInputProtocol.encode(tapCmd), snapshot) == true)
        check(receivedCommands.single() == tapCmd)
        check(inputMgr.handleData(1L, byteArrayOf(9, 9), snapshot) == false) // malformed rejected

        // Out-of-order / duplicate credit ACK stays idempotent instead of erroring
        check(displayMgr.credit(StrictJson.obj("streamId" to StrictJson.num(dispId), "consumedFrames" to StrictJson.num(2))) is OperationResult.Done)
        check(displayMgr.credit(StrictJson.obj("streamId" to StrictJson.num(dispId), "consumedFrames" to StrictJson.num(1))) is OperationResult.Done)

        // Stopping display automatically revokes and closes remote input sink
        displayMgr.stop(dispId)
        check(sinkClosed.get() == 1 && revokedReasons.single() == "mirror_stopped")
        // Late in-flight input DATA after revoke drains cleanly (returns true) instead of killing the TLS session
        check(inputMgr.handleData(1L, RemoteInputProtocol.encode(tapCmd), snapshot) == true)
        println("PASS credit_v1 race-free push flow and SrapRemoteInput mirror-bound lifecycle")
    } finally {
        inputMgr.close()
        displayMgr.close()
    }
    checkLatencyAndFeelUpgrades()
}

private fun checkLatencyAndFeelUpgrades() {
    // 1. 8px-aligned maxSide scaling (1080p)
    val highRes = ScreenFrames.fitSizeForMaxSide(1080, 2400, 1920)
    check(highRes.first % 8 == 0 && highRes.second % 8 == 0 && maxOf(highRes.first, highRes.second) <= 1920)
    check(highRes == (864 to 1920))

    // 2. SyncRequestGate rate-limiting (250ms)
    val gate = SyncRequestGate(250_000_000L)
    check(gate.tryAcquire(1_000_000_000L))
    check(!gate.tryAcquire(1_100_000_000L))
    check(gate.tryAcquire(1_260_000_000L))

    // 3. StreamClockTracker + AdaptiveBitrateController (Wi-Fi congestion downshift + stable recovery)
    val clock = StreamClockTracker()
    check(clock.updateAndComputeFrameAgeUs(1000L, 1_000_000_000L, 1_002_000_000L, isConfig = false) == 2000L)
    val appliedBitrates = ArrayList<Int>()
    val abr = AdaptiveBitrateController(enabled = true)
    abr.resetSession(6_000_000, 300_000, 20_000_000, 60f) { bps -> appliedBitrates.add(bps); true }
    // Emergency write > 90ms triggers immediate downshift
    abr.onPacketSent(40_000, 120_000_000L, 100_000L, isKeyFrame = false, isConfig = false, nowNs = 1_000_000_000L)
    check(abr.downshiftCount() == 1 && abr.currentBitRateBps() < 6_000_000)
    val lowered = abr.currentBitRateBps()
    // Sustained low-pressure samples trigger recovery upshift from the lowest congested bitrate
    var t = 2_000_000_000L
    var lowest = lowered
    repeat(45) {
        abr.onPacketSent(10_000, 1_000_000L, 4_000L, isKeyFrame = false, isConfig = false, nowNs = t)
        if (abr.upshiftCount() == 0) lowest = minOf(lowest, abr.currentBitRateBps())
        t += 200_000_000L
    }
    check(abr.upshiftCount() >= 1 && abr.currentBitRateBps() > lowest) {
        "Expected ABR recovery upshift: upshifts=${abr.upshiftCount()}, lowest=$lowest, current=${abr.currentBitRateBps()}"
    }

    // 4. input_v2 Touch (mouse + hover + actionButton), Scroll (buttons), and OP_BATCH round-trip
    val v2Hover = RemoteInputProtocol.Command.Touch(
        RemoteInputProtocol.TOUCH_HOVER_MOVE, 0, 12000, 34000, 0, 0, actionButton = 0, isMouse = true
    )
    val v2Down = RemoteInputProtocol.Command.Touch(
        RemoteInputProtocol.TOUCH_DOWN, 0, 12000, 34000, 65535, buttons = 1, actionButton = 1, isMouse = true
    )
    val v2Scroll = RemoteInputProtocol.Command.Scroll(20000, 30000, 0, -1000, buttons = 1)
    check(RemoteInputProtocol.decode(RemoteInputProtocol.encode(v2Hover, RemoteInputProtocol.PROTOCOL_VERSION_V2)) == v2Hover)
    check(RemoteInputProtocol.decode(RemoteInputProtocol.encode(v2Down, RemoteInputProtocol.PROTOCOL_VERSION_V2)) == v2Down)
    check(RemoteInputProtocol.decode(RemoteInputProtocol.encode(v2Scroll, RemoteInputProtocol.PROTOCOL_VERSION_V2)) == v2Scroll)
    val batchWire = RemoteInputProtocol.encodeBatch(
        listOf(
            RemoteInputProtocol.encode(v2Hover, RemoteInputProtocol.PROTOCOL_VERSION_V2),
            RemoteInputProtocol.encode(v2Down, RemoteInputProtocol.PROTOCOL_VERSION_V2),
            RemoteInputProtocol.encode(v2Scroll, RemoteInputProtocol.PROTOCOL_VERSION_V2)
        )
    )
    check(RemoteInputProtocol.decodeBatch(batchWire) == listOf(v2Hover, v2Down, v2Scroll))

    // Hover must be accepted by RemoteInputStateMachine without creating an active pointer
    val sm = RemoteInputStateMachine()
    check(sm.accept(v2Hover, 100L) && !sm.hasActiveInputs)

    // 5. media_v2 ticket issuance, binary 12-byte frame framing, display.sync, and ABR feedback
    val base = TestOperationBridge()
    val initial = base.currentPermissionSnapshot()
    val snapshot = initial.copy(
        capabilityEntries = initial.capabilityEntries +
            (Capability.MIRROR_DISPLAY to CapabilityEntry(
                CapabilityStatus.AVAILABLE,
                scope = "one_projection",
                limits = mapOf(
                    "codec" to "h264",
                    "codecs" to "h264,h265",
                    "flow" to ScreenFrames.FLOW_CREDIT,
                    "flows" to "media_v2,credit_v1,pull_v1",
                    "sync" to "1",
                    "abr" to "1",
                    "maxSide" to "1920",
                    "grant" to "9"
                )
            ))
    )
    val syncCount = AtomicInteger()
    val abrReports = AtomicInteger()
    lateinit var frames: ScreenFrames
    val ops = object : SrapOperationBridge by base {
        override fun currentPermissionSnapshot() = snapshot
        override fun grantsDisplay(session: String, peer: String) = session == "s2" && peer == "p2"
        override fun openDisplay(session: String, peer: String, revision: Long, options: DisplayOpenOptions): OperationResult<ScreenFrames> {
            check(options.mediaChannelFlow && options.maxSide == 1920 && options.maxFps == 60)
            frames = ScreenFrames(
                width = 864, height = 1920, stopCapture = {}, codec = options.codec, maxQueue = 2,
                onSyncRequest = { syncCount.incrementAndGet() },
                onPacketFeedback = { _, _, _, _, _, _ -> abrReports.incrementAndGet() }
            )
            return OperationResult.Done(frames)
        }
    }
    var capturedTicket: MediaAttachTicket? = null
    var evenId = 0L
    val disp = SrapDisplay(
        bridge = ops,
        current = { true },
        allocate = { evenId += 2; evenId },
        send = { _, _ -> true },
        registerMediaTicket = { capturedTicket = it },
        revokeMediaTickets = { _, _ -> }
    )
    try {
        val opened = disp.open("s2", "p2", snapshot.capabilityRevision, StrictJson.obj(
            "codec" to StrictJson.str("h264"),
            "flow" to StrictJson.str(ScreenFrames.FLOW_MEDIA_V2),
            "maxFps" to StrictJson.num(60),
            "bitRate" to StrictJson.num(6_000_000),
            "maxSide" to StrictJson.num(1920),
            "abr" to StrictJson.bool(true)
        ), "req-v2") as OperationResult.Done
        val sid = SrapCodec.requiredLong(opened.value, "streamId")
        val token = SrapCodec.requiredText(opened.value, "mediaToken")
        check(SrapCodec.requiredText(opened.value, "flow") == ScreenFrames.FLOW_MEDIA_V2)
        check(capturedTicket != null && capturedTicket!!.token == token && capturedTicket!!.streamId == sid)

        // display.sync RPC invokes onSyncRequest
        check(disp.sync(StrictJson.obj("streamId" to StrictJson.num(sid))) is OperationResult.Done)
        check(syncCount.get() == 1)

        // Offer config + key frame PLUS multiple startup P-frames BEFORE consumer attaches:
        // startup [config, key] MUST be preserved (never wiped by repeated P-frames on a static screen).
        val cfgBytes = byteArrayOf(0, 0, 0, 1, 0x67, 0x42)
        val keyBytes = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 0x11)
        val pBytes = byteArrayOf(0, 0, 0, 1, 0x41, 0x22)
        frames.offer(ScreenUnit(cfgBytes, 0L, config = true, key = false))
        frames.offer(ScreenUnit(keyBytes, 12345L, config = false, key = true))
        check(!frames.offer(ScreenUnit(pBytes, 22345L, config = false, key = false)))
        check(!frames.offer(ScreenUnit(pBytes, 32345L, config = false, key = false)))
        check(!frames.offer(ScreenUnit(pBytes, 42345L, config = false, key = false)))
        val out = java.io.ByteArrayOutputStream()
        val doneLatch = java.util.concurrent.CountDownLatch(1)
        Thread {
            capturedTicket!!.runStream(out) {}
            doneLatch.countDown()
        }.start()
        Thread.sleep(80)
        disp.stop(sid)
        check(doneLatch.await(3, TimeUnit.SECONDS))
        val wire = out.toByteArray()
        check(wire.size == (12 + cfgBytes.size) + (12 + keyBytes.size) + (12 + pBytes.size))
        val bb = java.nio.ByteBuffer.wrap(wire).order(java.nio.ByteOrder.BIG_ENDIAN)
        check(bb.long == ScreenFrames.PACKET_FLAG_CONFIG && bb.int == cfgBytes.size)
        bb.position(12 + cfgBytes.size)
        check(bb.long == (ScreenFrames.PACKET_FLAG_KEY_FRAME or 12345L) && bb.int == keyBytes.size)
        bb.position((12 + cfgBytes.size) + (12 + keyBytes.size))
        check(bb.long == 22345L && bb.int == pBytes.size)
        check(abrReports.get() == 3)

        // Post-consumer [config, key] + P-frame must NOT self-overrun even with maxQueue = 2
        val postFrames = ScreenFrames(720, 1280, maxQueue = 2) {}
        postFrames.offer(ScreenUnit(cfgBytes, 0L, config = true, key = false))
        postFrames.offer(ScreenUnit(keyBytes, 100L, config = false, key = true))
        check(postFrames.read()?.config == true)
        check(postFrames.read()?.key == true)
        // Now consumer has read; inject a fresh config+key followed by 1 P-frame -> must NOT overrun
        check(!postFrames.offer(ScreenUnit(cfgBytes, 0L, config = true, key = false)))
        check(!postFrames.offer(ScreenUnit(keyBytes, 200L, config = false, key = true)))
        check(!postFrames.offer(ScreenUnit(pBytes, 216L, config = false, key = false)))
        // 3rd video frame triggers overrun and subsequent P-frames keep requesting sync
        check(postFrames.offer(ScreenUnit(pBytes, 232L, config = false, key = false)))
        check(postFrames.offer(ScreenUnit(pBytes, 248L, config = false, key = false)))
        postFrames.close()
        println("PASS ABR, SyncRequestGate, input_v2 batch/hover, display.sync, startup queue preservation, and media_v2 12B binary framing")
    } finally {
        disp.close()
    }
}
