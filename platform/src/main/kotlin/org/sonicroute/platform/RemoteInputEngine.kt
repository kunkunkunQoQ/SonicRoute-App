package org.sonicroute.platform

import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import org.sonicroute.core.RemoteInputProtocol

data class DisplayGeometry(
    val width: Int,
    val height: Int,
    val rotationDegrees: Int
)

enum class RemoteInputEngineKind(val wireId: String) {
    ACCESSIBILITY("a11y"),
    PRIVILEGED("privileged")
}

interface RemoteInputEngine {
    val kind: RemoteInputEngineKind
    val maxPointers: Int
    val keysMode: String
    val supportsWake: Boolean
    val isReady: Boolean

    fun dispatch(command: RemoteInputProtocol.Command, geometry: DisplayGeometry): Boolean
    fun releasePointer(pointerId: Int, normX: Int, normY: Int, geometry: DisplayGeometry)
    fun releaseKey(keyCode: Int, metaState: Int)
    fun resetAll()
}

@Suppress("DEPRECATION")
internal fun readDefaultDisplayGeometry(context: Context): DisplayGeometry {
    val dm = context.getSystemService(DisplayManager::class.java)
    val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
    val rotationDegrees = when (display?.rotation) {
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> 0
    }
    if (Build.VERSION.SDK_INT >= 30) {
        val bounds = runCatching {
            context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        }.getOrNull()
        if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
            return DisplayGeometry(bounds.width(), bounds.height(), rotationDegrees)
        }
    }
    if (display != null) {
        val real = Point()
        runCatching { display.getRealSize(real) }
        if (real.x > 0 && real.y > 0) {
            return DisplayGeometry(real.x, real.y, rotationDegrees)
        }
    }
    val dmMetrics = context.resources.displayMetrics
    return DisplayGeometry(
        dmMetrics.widthPixels.coerceAtLeast(720),
        dmMetrics.heightPixels.coerceAtLeast(1280),
        rotationDegrees
    )
}
