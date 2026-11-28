package org.sonicroute.app.test

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import java.io.File
import java.security.MessageDigest
import org.json.JSONObject

/** Read only the launcher component of the package requested for this physical regression. */
internal object SingleLauncherInterop {
    private const val PACKAGE = "com.tencent.qqmusic"

    fun write(context: Context, run: String) {
        require(run.matches(Regex("[a-f0-9]{32}")))
        val pm = context.packageManager
        val component = requireNotNull(pm.getLaunchIntentForPackage(PACKAGE)?.component)
        check(component.packageName == PACKAGE)
        @Suppress("DEPRECATION") val info = pm.getActivityInfo(component, 0)
        val label = info.loadLabel(pm).toString()
        check(label.isNotBlank() && label.length <= 64 && label.none(Char::isISOControl))
        val icon = pm.getActivityIcon(component).mutate()
        val bitmap = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)
        val file = File(context.cacheDir, "interop-$run.qq.png")
        try {
            icon.setBounds(0, 0, 48, 48)
            icon.draw(Canvas(bitmap))
            file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
        val hash = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02X".format(it) }
        File(context.cacheDir, "interop-$run.qq.json").writeText(JSONObject().apply {
            put("package", PACKAGE); put("label", label); put("width", 48); put("height", 48); put("sha256", hash)
        }.toString())
    }
}
