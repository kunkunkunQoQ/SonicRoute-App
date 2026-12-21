package org.sonicroute.core

/**
 * Pure-JVM state tracker and stuck-pointer/key watchdog for remote input sessions.
 * Ensures disconnect, screen lock, rotation, or stalled MOVE packets always release active
 * pointers/keys cleanly so the phone never gets stuck in a pressed/dragging state.
 */
class RemoteInputStateMachine(
    private val watchdogTimeoutMs: Long = DEFAULT_WATCHDOG_MS
) {
    data class ActivePointer(val pointerId: Int, val normX: Int, val normY: Int, val lastUpdateMs: Long)
    data class ActiveKey(val keyCode: Int, val metaState: Int, val lastUpdateMs: Long)
    data class ReleaseBatch(
        val pointers: List<ActivePointer>,
        val keys: List<ActiveKey>
    ) {
        val isEmpty: Boolean get() = pointers.isEmpty() && keys.isEmpty()
    }

    private val lock = Any()
    private val pointers = LinkedHashMap<Int, ActivePointer>()
    private val keys = LinkedHashMap<Int, ActiveKey>()
    private var eventWindowStartMs = -1L
    private var eventCountInWindow = 0
    private var motionBudget = RemoteInputProtocol.MAX_BATCH_ITEMS
    private var motionRefillMs = 0L

    val hasActiveInputs: Boolean
        get() = synchronized(lock) { pointers.isNotEmpty() || keys.isNotEmpty() }

    /**
     * Records an incoming command and returns false if the command is malformed in sequence
     * (e.g., MOVE/UP for an unknown pointer) or violates the anti-flood cap.
     */
    fun accept(command: RemoteInputProtocol.Command, nowMs: Long): Boolean = synchronized(lock) {
        if (nowMs - eventWindowStartMs >= 1000L || eventWindowStartMs < 0L) {
            eventWindowStartMs = nowMs
            eventCountInWindow = 0
        }
        val critical = command is RemoteInputProtocol.Command.PointerReset ||
            (command is RemoteInputProtocol.Command.Touch &&
                command.action != RemoteInputProtocol.TOUCH_MOVE &&
                command.action != RemoteInputProtocol.TOUCH_HOVER_MOVE) ||
            (command is RemoteInputProtocol.Command.KeyEvent && command.action == RemoteInputProtocol.KEY_UP)
        if (!critical && eventCountInWindow >= MAX_EVENTS_PER_SECOND) return false
        if (!critical && command is RemoteInputProtocol.Command.Touch) {
            // Admit a full input_v2 batch, then replenish throughout the second. This leaves
            // room for keys/scroll even during a continuous high-polling-rate mouse drag.
            val refill = (nowMs - motionRefillMs) / MOTION_INTERVAL_MS
            if (refill > 0) {
                motionBudget = minOf(motionBudget + refill, RemoteInputProtocol.MAX_BATCH_ITEMS.toLong()).toInt()
                motionRefillMs += refill * MOTION_INTERVAL_MS
            }
            if (motionBudget == 0) return false
            motionBudget--
        }
        eventCountInWindow++

        when (command) {
            is RemoteInputProtocol.Command.Touch -> when (command.action) {
                RemoteInputProtocol.TOUCH_DOWN -> {
                    if (pointers.size >= RemoteInputProtocol.MAX_POINTERS && !pointers.containsKey(command.pointerId)) {
                        return false
                    }
                    pointers[command.pointerId] = ActivePointer(command.pointerId, command.normX, command.normY, nowMs)
                    true
                }
                RemoteInputProtocol.TOUCH_MOVE -> {
                    if (!pointers.containsKey(command.pointerId)) return false
                    pointers[command.pointerId] = ActivePointer(command.pointerId, command.normX, command.normY, nowMs)
                    true
                }
                RemoteInputProtocol.TOUCH_HOVER_MOVE -> true
                RemoteInputProtocol.TOUCH_UP -> {
                    if (command.isMouse && command.buttons != 0) {
                        if (!pointers.containsKey(command.pointerId)) return false
                        pointers[command.pointerId] = ActivePointer(command.pointerId, command.normX, command.normY, nowMs)
                        true
                    } else {
                        pointers.remove(command.pointerId) != null
                    }
                }
                RemoteInputProtocol.TOUCH_CANCEL -> {
                    pointers.remove(command.pointerId) != null
                }
                else -> false
            }
            is RemoteInputProtocol.Command.KeyEvent -> when (command.action) {
                RemoteInputProtocol.KEY_DOWN -> {
                    if (keys.size >= MAX_ACTIVE_KEYS && !keys.containsKey(command.keyCode)) return false
                    keys[command.keyCode] = ActiveKey(command.keyCode, command.metaState, nowMs)
                    true
                }
                RemoteInputProtocol.KEY_UP -> {
                    keys.remove(command.keyCode) != null
                }
                else -> false
            }
            RemoteInputProtocol.Command.PointerReset -> {
                pointers.clear()
                keys.clear()
                true
            }
            else -> true
        }
    }

    /** Returns any pointers/keys whose last update exceeded watchdogTimeoutMs and removes them. */
    fun collectExpired(nowMs: Long): ReleaseBatch = synchronized(lock) {
        val expiredPointers = ArrayList<ActivePointer>()
        val pIt = pointers.values.iterator()
        while (pIt.hasNext()) {
            val p = pIt.next()
            if (nowMs - p.lastUpdateMs >= watchdogTimeoutMs) {
                expiredPointers.add(p)
                pIt.remove()
            }
        }
        val expiredKeys = ArrayList<ActiveKey>()
        val kIt = keys.values.iterator()
        while (kIt.hasNext()) {
            val k = kIt.next()
            if (nowMs - k.lastUpdateMs >= watchdogTimeoutMs * 4L) {
                expiredKeys.add(k)
                kIt.remove()
            }
        }
        ReleaseBatch(expiredPointers, expiredKeys)
    }

    /** Drains all currently active pointers and keys (called on reset/disconnect/lock/rotation). */
    fun drainAll(): ReleaseBatch = synchronized(lock) {
        val batch = ReleaseBatch(pointers.values.toList(), keys.values.toList())
        pointers.clear()
        keys.clear()
        batch
    }

    companion object {
        const val DEFAULT_WATCHDOG_MS: Long = 500L
        const val MAX_EVENTS_PER_SECOND: Int = 600
        private const val MOTION_INTERVAL_MS = 2L
        const val MAX_ACTIVE_KEYS: Int = 16
    }
}
