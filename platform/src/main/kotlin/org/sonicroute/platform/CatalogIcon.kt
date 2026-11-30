package org.sonicroute.platform

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.util.LruCache
import org.sonicroute.core.AppCatalogEntry
import java.io.ByteArrayOutputStream

private val iconPngCache = object : LruCache<String, ByteArray>(256 * 1024) {
    override fun sizeOf(key: String, value: ByteArray): Int = value.size
}
private var iconGeneration = 0L

internal fun invalidateCatalogIcons(packages: Set<String>) {
    synchronized(iconPngCache) {
        iconGeneration++
        if (packages.isEmpty()) {
            iconPngCache.evictAll()
            return
        }
        val keys = iconPngCache.snapshot().keys
        for (key in keys) {
            val sep = key.indexOf(':')
            if (sep > 0 && key.substring(0, sep) in packages) {
                iconPngCache.remove(key)
            }
        }
    }
}

internal fun clearCatalogIconCache() {
    invalidateCatalogIcons(emptySet())
}

/** Resolve the localized user-facing label via PackageManager, falling back to package name only on failure. */
@Suppress("DEPRECATION")
internal fun resolvePackageLabel(packages: PackageManager, packageName: String, appInfo: ApplicationInfo? = null): String {
    val launcherLabel = runCatching {
        val launchIntent = packages.getLaunchIntentForPackage(packageName) ?: return@runCatching null
        val resolved = if (Build.VERSION.SDK_INT >= 33) {
            packages.resolveActivity(launchIntent, PackageManager.ResolveInfoFlags.of(0))
        } else {
            packages.resolveActivity(launchIntent, 0)
        }
        resolved?.loadLabel(packages)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
    }.getOrNull()
    if (launcherLabel != null) return launcherLabel
    val applicationLabel = runCatching {
        val info = appInfo ?: packages.getApplicationInfo(packageName, 0)
        packages.getApplicationLabel(info).toString().trim().takeIf { it.isNotEmpty() }
    }.getOrNull()
    return applicationLabel ?: packageName
}

/** Resolve a single visible package's metadata without bypassing Android package visibility rules. */
@Suppress("DEPRECATION")
internal fun resolvePackageAppEntry(packages: PackageManager, selfPackage: String, packageName: String): AppCatalogEntry? =
    runCatching {
        val info = packages.getApplicationInfo(packageName, 0)
        AppCatalogEntry(packageName, resolvePackageLabel(packages, packageName, info), info.uid, packageName == selfPackage)
    }.getOrNull()

/** Render the launcher activity icon (or application icon fallback) for a visible catalog entry. */
@Suppress("DEPRECATION")
fun catalogIconBitmap(packages: PackageManager, entry: AppCatalogEntry, size: Int): Bitmap? {
    require(size in 1..192)
    return try {
        val info = packages.getApplicationInfo(entry.packageName, 0)
        if (entry.uid > 0 && info.uid != entry.uid) return null
        val launcherIcon = runCatching {
            val component = packages.getLaunchIntentForPackage(entry.packageName)?.component ?: return@runCatching null
            if (component.packageName != entry.packageName) return@runCatching null
            packages.getActivityIcon(component)
        }.getOrNull()
        val drawable = (launcherIcon ?: packages.getApplicationIcon(info)).mutate()
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        try {
            drawable.setBounds(0, 0, size, size)
            drawable.draw(Canvas(bitmap))
            bitmap
        } catch (error: RuntimeException) {
            bitmap.recycle()
            throw error
        }
    } catch (_: PackageManager.NameNotFoundException) { null }
    catch (_: RuntimeException) { null }
}

@Suppress("DEPRECATION")
internal fun catalogIconPng(packages: PackageManager, entry: AppCatalogEntry): ByteArray? {
    val generation = synchronized(iconPngCache) { iconGeneration }
    val pkgInfo = runCatching { packages.getPackageInfo(entry.packageName, 0) }.getOrNull() ?: return null
    val info = pkgInfo.applicationInfo ?: return null
    if (entry.uid > 0 && info.uid != entry.uid) return null
    val cacheKey = "${entry.packageName}:${info.uid}:${info.sourceDir.orEmpty()}:${pkgInfo.lastUpdateTime}"
    synchronized(iconPngCache) {
        if (generation != iconGeneration) return null
        iconPngCache.get(cacheKey)?.let { return it }
    }
    val bitmap = catalogIconBitmap(packages, entry, 48) ?: return null
    val png = try {
        val bytes = ByteArrayOutputStream()
        if (bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes)) bytes.toByteArray() else null
    } finally { bitmap.recycle() }
    if (png != null && png.size in 24..16384) {
        synchronized(iconPngCache) {
            if (generation != iconGeneration) return null
            iconPngCache.put(cacheKey, png)
        }
    }
    return png
}
