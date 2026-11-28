package org.sonicroute.platform

import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import org.sonicroute.core.AppCatalogEntry
import java.io.ByteArrayOutputStream

/** Render only the current launcher's icon for an admitted catalog entry. */
@Suppress("DEPRECATION")
fun catalogIconBitmap(packages: PackageManager, entry: AppCatalogEntry, size: Int): Bitmap? {
    require(size in 1..192)
    return try {
        val info = packages.getApplicationInfo(entry.packageName, 0)
        if (info.uid != entry.uid) return null
        val launcher = packages.getLaunchIntentForPackage(entry.packageName) ?: return null
        val component = launcher.component ?: return null
        if (component.packageName != entry.packageName) return null
        val icon = packages.getActivityIcon(component).mutate()
        Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also {
            icon.setBounds(0, 0, size, size)
            icon.draw(Canvas(it))
        }
    } catch (_: PackageManager.NameNotFoundException) { null }
    catch (_: RuntimeException) { null }
}

internal fun catalogIconPng(packages: PackageManager, entry: AppCatalogEntry): ByteArray? {
    val bitmap = catalogIconBitmap(packages, entry, 48) ?: return null
    return try {
        val bytes = ByteArrayOutputStream()
        if (bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes)) bytes.toByteArray() else null
    } finally { bitmap.recycle() }
}
