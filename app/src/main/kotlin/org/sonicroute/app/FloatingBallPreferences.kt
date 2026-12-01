package org.sonicroute.app

import android.content.Context
import android.content.SharedPreferences
import android.graphics.PointF
import kotlin.math.roundToInt

internal class FloatingBallPreferences(context: Context) {
    val store: SharedPreferences = context.getSharedPreferences("floating_ball", Context.MODE_PRIVATE)

    var enabled: Boolean
        get() = store.getBoolean(ENABLED, false)
        set(value) = store.edit().putBoolean(ENABLED, value).apply()

    var sizeDp: Int
        get() = store.getInt(SIZE, 52).coerceIn(SIZE_RANGE)
        set(value) = store.edit().putInt(SIZE, value.coerceIn(SIZE_RANGE)).apply()

    var opacityPercent: Int
        get() = store.getInt(OPACITY, 90).coerceIn(OPACITY_RANGE)
        set(value) = store.edit().putInt(OPACITY, value.coerceIn(OPACITY_RANGE)).apply()

    var snapToEdge: Boolean
        get() = store.getBoolean(SNAP, true)
        set(value) = store.edit().putBoolean(SNAP, value).apply()

    var fadeWhenIdle: Boolean
        get() = store.getBoolean(FADE, true)
        set(value) = store.edit().putBoolean(FADE, value).apply()

    var onlyWhenConnected: Boolean
        get() = store.getBoolean(ONLY_WHEN_CONNECTED, false)
        set(value) = store.edit().putBoolean(ONLY_WHEN_CONNECTED, value).apply()

    var requestAlerts: Boolean
        get() = store.getBoolean(ALERTS, true)
        set(value) = store.edit().putBoolean(ALERTS, value).apply()

    // Both coordinates describe one drop within the usable area, across rotations and displays.
    val position: PointF
        get() {
            val packed = store.getLong(POSITION, -1L)
            if (packed < 0) return PointF(1f, .5f)
            return PointF((packed ushr 32).toInt() / POSITION_SCALE, packed.toInt() / POSITION_SCALE)
        }

    fun savePosition(x: Float, y: Float) {
        if (!x.isFinite() || !y.isFinite()) return
        val horizontal = (x.coerceIn(0f, 1f) * POSITION_SCALE).roundToInt()
        val vertical = (y.coerceIn(0f, 1f) * POSITION_SCALE).roundToInt()
        store.edit().putLong(POSITION, (horizontal.toLong() shl 32) or vertical.toLong()).apply()
    }

    fun resetPosition() = store.edit().remove(POSITION).apply()

    companion object {
        val SIZE_RANGE = 40..72
        val OPACITY_RANGE = 35..100
        const val ENABLED = "enabled"
        const val ONLY_WHEN_CONNECTED = "only_when_connected"
        const val POSITION = "position"
        private const val SIZE = "size_dp"
        private const val OPACITY = "opacity_percent"
        private const val SNAP = "snap_to_edge"
        private const val FADE = "fade_when_idle"
        private const val ALERTS = "request_alerts"
        private const val POSITION_SCALE = 10000f
    }
}
