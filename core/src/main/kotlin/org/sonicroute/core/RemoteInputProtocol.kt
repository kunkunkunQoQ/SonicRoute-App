package org.sonicroute.core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * Compact binary protocol ("input_v1" / "input_v2") carried inside SRAP DATA frames on a dedicated odd streamId.
 * All coordinates are normalized 0..65535 over the active display content rectangle so rotation and
 * aspect-ratio canvas alignment never introduce pointer drift.
 *
 * input_v2 extends input_v1 with:
 * - OP_BATCH (0x08): packs multiple events (e.g. MOVE + UP) into a single SRAP DATA frame / TLS record
 * - TOUCH_HOVER_MOVE (4), actionButton, and isMouse flag on 15-byte v2 OP_TOUCH packets
 * - buttons mask on 12-byte v2 OP_SCROLL packets
 */
object RemoteInputProtocol {
    const val PROTOCOL_VERSION: Int = 1
    const val PROTOCOL_VERSION_V2: Int = 2
    const val PROTOCOL_ID: String = "input_v1"
    const val PROTOCOL_ID_V2: String = "input_v2"
    const val MAX_POINTERS: Int = 10
    const val MAX_TEXT_UTF8_BYTES: Int = 2048
    const val MAX_PAYLOAD_BYTES: Int = 4096
    const val MAX_BATCH_ITEMS: Int = 32

    const val OP_TOUCH: Int = 0x01
    const val OP_SCROLL: Int = 0x02
    const val OP_NAV_ACTION: Int = 0x03
    const val OP_KEY_EVENT: Int = 0x04
    const val OP_TEXT_COMMIT: Int = 0x05
    const val OP_PINCH_GESTURE: Int = 0x06
    const val OP_POINTER_RESET: Int = 0x07
    const val OP_BATCH: Int = 0x08

    const val TOUCH_DOWN: Int = 0
    const val TOUCH_UP: Int = 1
    const val TOUCH_MOVE: Int = 2
    const val TOUCH_CANCEL: Int = 3
    const val TOUCH_HOVER_MOVE: Int = 4

    const val TOUCH_FLAG_MOUSE: Int = 1

    const val KEY_DOWN: Int = 0
    const val KEY_UP: Int = 1

    const val NAV_BACK: Int = 1
    const val NAV_HOME: Int = 2
    const val NAV_RECENTS: Int = 3
    const val NAV_NOTIFICATIONS: Int = 4
    const val NAV_QUICK_SETTINGS: Int = 5
    const val NAV_LOCK_SCREEN: Int = 6
    const val NAV_WAKE_SCREEN: Int = 7
    const val NAV_POWER_DIALOG: Int = 8
    const val NAV_VOLUME_UP: Int = 9
    const val NAV_VOLUME_DOWN: Int = 10

    const val TEXT_FLAG_REPLACE_SELECTION: Int = 1
    const val TEXT_FLAG_SUBMIT_IME: Int = 2

    sealed interface Command {
        data class Touch(
            val action: Int,
            val pointerId: Int,
            val normX: Int,
            val normY: Int,
            val pressure: Int,
            val buttons: Int,
            val actionButton: Int = 0,
            val isMouse: Boolean = false
        ) : Command

        data class Scroll(
            val normX: Int,
            val normY: Int,
            val hDelta: Int,
            val vDelta: Int,
            val buttons: Int = 0
        ) : Command

        data class NavAction(val navCode: Int) : Command

        data class KeyEvent(
            val action: Int,
            val keyCode: Int,
            val repeat: Int,
            val metaState: Int
        ) : Command

        data class TextCommit(
            val flags: Int,
            val text: String
        ) : Command

        data class PinchGesture(
            val centerX: Int,
            val centerY: Int,
            val startSpan: Int,
            val endSpan: Int,
            val durationMs: Int
        ) : Command

        data object PointerReset : Command
    }

    /** Decodes either a single v1/v2 command or a v2 OP_BATCH frame containing 1..MAX_BATCH_ITEMS commands. */
    fun decodeBatch(payload: ByteArray): List<Command>? {
        if (payload.size < 2 || payload.size > MAX_PAYLOAD_BYTES) return null
        val ver = payload[0].toInt() and 0xFF
        val op = payload[1].toInt() and 0xFF
        if (ver == PROTOCOL_VERSION_V2 && op == OP_BATCH) {
            if (payload.size < 5) return null
            val count = payload[2].toInt() and 0xFF
            if (count !in 1..MAX_BATCH_ITEMS) return null
            val out = ArrayList<Command>(count)
            var offset = 3
            repeat(count) {
                if (offset + 2 > payload.size) return null
                val itemLen = ((payload[offset].toInt() and 0xFF) shl 8) or (payload[offset + 1].toInt() and 0xFF)
                offset += 2
                if (itemLen < 2 || offset + itemLen > payload.size) return null
                val item = payload.copyOfRange(offset, offset + itemLen)
                offset += itemLen
                if ((item[1].toInt() and 0xFF) == OP_BATCH) return null // disallow nested batches
                val decoded = decode(item) ?: return null
                out.add(decoded)
            }
            if (offset != payload.size) return null
            return out
        }
        val single = decode(payload) ?: return null
        return listOf(single)
    }

    fun decode(payload: ByteArray): Command? {
        if (payload.size < 2 || payload.size > MAX_PAYLOAD_BYTES) return null
        val ver = payload[0].toInt() and 0xFF
        if (ver != PROTOCOL_VERSION && ver != PROTOCOL_VERSION_V2) return null
        val op = payload[1].toInt() and 0xFF
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        buf.position(2)
        return when (op) {
            OP_TOUCH -> {
                if (ver == PROTOCOL_VERSION) {
                    if (payload.size != 12) return null
                    val action = buf.get().toInt() and 0xFF
                    val pointerId = buf.get().toInt() and 0xFF
                    val normX = buf.short.toInt() and 0xFFFF
                    val normY = buf.short.toInt() and 0xFFFF
                    val pressure = buf.short.toInt() and 0xFFFF
                    val buttons = buf.short.toInt() and 0xFFFF
                    if (action !in TOUCH_DOWN..TOUCH_CANCEL || pointerId !in 0 until MAX_POINTERS) return null
                    Command.Touch(action, pointerId, normX, normY, pressure, buttons)
                } else {
                    if (payload.size != 15) return null
                    val action = buf.get().toInt() and 0xFF
                    val pointerId = buf.get().toInt() and 0xFF
                    val normX = buf.short.toInt() and 0xFFFF
                    val normY = buf.short.toInt() and 0xFFFF
                    val pressure = buf.short.toInt() and 0xFFFF
                    val actionButton = buf.short.toInt() and 0xFFFF
                    val buttons = buf.short.toInt() and 0xFFFF
                    val flags = buf.get().toInt() and 0xFF
                    if (action !in TOUCH_DOWN..TOUCH_HOVER_MOVE || pointerId !in 0 until MAX_POINTERS) return null
                    Command.Touch(
                        action = action,
                        pointerId = pointerId,
                        normX = normX,
                        normY = normY,
                        pressure = pressure,
                        buttons = buttons,
                        actionButton = actionButton,
                        isMouse = (flags and TOUCH_FLAG_MOUSE) != 0
                    )
                }
            }
            OP_SCROLL -> {
                if (ver == PROTOCOL_VERSION) {
                    if (payload.size != 10) return null
                    val normX = buf.short.toInt() and 0xFFFF
                    val normY = buf.short.toInt() and 0xFFFF
                    val hDelta = buf.short.toInt()
                    val vDelta = buf.short.toInt()
                    if (hDelta !in -32000..32000 || vDelta !in -32000..32000) return null
                    if (hDelta == 0 && vDelta == 0) return null
                    Command.Scroll(normX, normY, hDelta, vDelta)
                } else {
                    if (payload.size != 12) return null
                    val normX = buf.short.toInt() and 0xFFFF
                    val normY = buf.short.toInt() and 0xFFFF
                    val hDelta = buf.short.toInt()
                    val vDelta = buf.short.toInt()
                    val buttons = buf.short.toInt() and 0xFFFF
                    if (hDelta !in -32000..32000 || vDelta !in -32000..32000) return null
                    if (hDelta == 0 && vDelta == 0) return null
                    Command.Scroll(normX, normY, hDelta, vDelta, buttons)
                }
            }
            OP_NAV_ACTION -> {
                if (payload.size != 3) return null
                val navCode = buf.get().toInt() and 0xFF
                if (navCode !in NAV_BACK..NAV_VOLUME_DOWN) return null
                Command.NavAction(navCode)
            }
            OP_KEY_EVENT -> {
                if (payload.size != 10) return null
                val action = buf.get().toInt() and 0xFF
                val keyCode = buf.short.toInt() and 0xFFFF
                val repeat = buf.get().toInt() and 0xFF
                val metaState = buf.int
                if (action !in KEY_DOWN..KEY_UP || keyCode !in 1..1023) return null
                Command.KeyEvent(action, keyCode, repeat, metaState)
            }
            OP_TEXT_COMMIT -> {
                if (payload.size < 6) return null
                val flags = buf.get().toInt() and 0xFF
                val len = buf.short.toInt() and 0xFFFF
                if (len !in 1..MAX_TEXT_UTF8_BYTES || payload.size != 5 + len) return null
                val decoder = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                val text = try {
                    decoder.decode(ByteBuffer.wrap(payload, 5, len)).toString()
                } catch (_: Exception) {
                    return null
                }
                if (text.isEmpty() || text.indexOf('\u0000') >= 0) return null
                Command.TextCommit(flags, text)
            }
            OP_PINCH_GESTURE -> {
                if (payload.size != 12) return null
                val centerX = buf.short.toInt() and 0xFFFF
                val centerY = buf.short.toInt() and 0xFFFF
                val startSpan = buf.short.toInt() and 0xFFFF
                val endSpan = buf.short.toInt() and 0xFFFF
                val durationMs = buf.short.toInt() and 0xFFFF
                if (startSpan < 1 || endSpan < 1 || durationMs !in 50..1000) return null
                Command.PinchGesture(centerX, centerY, startSpan, endSpan, durationMs)
            }
            OP_POINTER_RESET -> {
                if (payload.size != 2) return null
                Command.PointerReset
            }
            else -> null
        }
    }

    fun encode(command: Command, version: Int = PROTOCOL_VERSION): ByteArray = when (command) {
        is Command.Touch -> if (version >= PROTOCOL_VERSION_V2) {
            ByteBuffer.allocate(15).order(ByteOrder.BIG_ENDIAN).apply {
                put(PROTOCOL_VERSION_V2.toByte())
                put(OP_TOUCH.toByte())
                put(command.action.toByte())
                put(command.pointerId.toByte())
                putShort(command.normX.coerceIn(0, 65535).toShort())
                putShort(command.normY.coerceIn(0, 65535).toShort())
                putShort(command.pressure.coerceIn(0, 65535).toShort())
                putShort(command.actionButton.toShort())
                putShort(command.buttons.toShort())
                put((if (command.isMouse) TOUCH_FLAG_MOUSE else 0).toByte())
            }.array()
        } else {
            ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN).apply {
                put(PROTOCOL_VERSION.toByte())
                put(OP_TOUCH.toByte())
                put(command.action.toByte())
                put(command.pointerId.toByte())
                putShort(command.normX.coerceIn(0, 65535).toShort())
                putShort(command.normY.coerceIn(0, 65535).toShort())
                putShort(command.pressure.coerceIn(0, 65535).toShort())
                putShort(command.buttons.toShort())
            }.array()
        }

        is Command.Scroll -> if (version >= PROTOCOL_VERSION_V2) {
            ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN).apply {
                put(PROTOCOL_VERSION_V2.toByte())
                put(OP_SCROLL.toByte())
                putShort(command.normX.coerceIn(0, 65535).toShort())
                putShort(command.normY.coerceIn(0, 65535).toShort())
                putShort(command.hDelta.coerceIn(-32000, 32000).toShort())
                putShort(command.vDelta.coerceIn(-32000, 32000).toShort())
                putShort(command.buttons.toShort())
            }.array()
        } else {
            ByteBuffer.allocate(10).order(ByteOrder.BIG_ENDIAN).apply {
                put(PROTOCOL_VERSION.toByte())
                put(OP_SCROLL.toByte())
                putShort(command.normX.coerceIn(0, 65535).toShort())
                putShort(command.normY.coerceIn(0, 65535).toShort())
                putShort(command.hDelta.coerceIn(-32000, 32000).toShort())
                putShort(command.vDelta.coerceIn(-32000, 32000).toShort())
            }.array()
        }

        is Command.NavAction -> byteArrayOf(
            version.coerceIn(PROTOCOL_VERSION, PROTOCOL_VERSION_V2).toByte(),
            OP_NAV_ACTION.toByte(),
            command.navCode.toByte()
        )

        is Command.KeyEvent -> ByteBuffer.allocate(10).order(ByteOrder.BIG_ENDIAN).apply {
            put(version.coerceIn(PROTOCOL_VERSION, PROTOCOL_VERSION_V2).toByte())
            put(OP_KEY_EVENT.toByte())
            put(command.action.toByte())
            putShort(command.keyCode.coerceIn(1, 1023).toShort())
            put(command.repeat.coerceIn(0, 255).toByte())
            putInt(command.metaState)
        }.array()

        is Command.TextCommit -> {
            val bytes = command.text.toByteArray(StandardCharsets.UTF_8)
            require(bytes.size in 1..MAX_TEXT_UTF8_BYTES)
            ByteBuffer.allocate(5 + bytes.size).order(ByteOrder.BIG_ENDIAN).apply {
                put(version.coerceIn(PROTOCOL_VERSION, PROTOCOL_VERSION_V2).toByte())
                put(OP_TEXT_COMMIT.toByte())
                put(command.flags.toByte())
                putShort(bytes.size.toShort())
                put(bytes)
            }.array()
        }

        is Command.PinchGesture -> ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN).apply {
            put(version.coerceIn(PROTOCOL_VERSION, PROTOCOL_VERSION_V2).toByte())
            put(OP_PINCH_GESTURE.toByte())
            putShort(command.centerX.coerceIn(0, 65535).toShort())
            putShort(command.centerY.coerceIn(0, 65535).toShort())
            putShort(command.startSpan.coerceIn(1, 65535).toShort())
            putShort(command.endSpan.coerceIn(1, 65535).toShort())
            putShort(command.durationMs.coerceIn(50, 1000).toShort())
        }.array()

        Command.PointerReset -> byteArrayOf(
            version.coerceIn(PROTOCOL_VERSION, PROTOCOL_VERSION_V2).toByte(),
            OP_POINTER_RESET.toByte()
        )
    }

    fun encodeBatch(items: List<ByteArray>): ByteArray {
        require(items.size in 1..MAX_BATCH_ITEMS)
        val total = 3 + items.sumOf { 2 + it.size }
        require(total <= MAX_PAYLOAD_BYTES)
        val buf = ByteBuffer.allocate(total).order(ByteOrder.BIG_ENDIAN)
        buf.put(PROTOCOL_VERSION_V2.toByte())
        buf.put(OP_BATCH.toByte())
        buf.put(items.size.toByte())
        for (item in items) {
            buf.putShort(item.size.toShort())
            buf.put(item)
        }
        return buf.array()
    }

    fun mapNormalizedToPixel(norm: Int, displayExtent: Int): Float {
        if (displayExtent <= 1) return 0f
        val clamped = norm.coerceIn(0, 65535)
        return (clamped.toFloat() / 65535f) * (displayExtent - 1).toFloat()
    }
}
