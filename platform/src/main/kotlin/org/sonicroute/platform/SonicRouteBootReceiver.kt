package org.sonicroute.platform

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Disabled by default in AndroidManifest. Enabled via PackageManager only when the user turns on
 * the boot auto-start switch in Settings, keeping boot overhead strictly zero when off.
 */
class SonicRouteBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val prefs = context.applicationContext.getSharedPreferences(
            SonicRouteRuntime.STARTUP_PREFS_NAME,
            Context.MODE_PRIVATE
        )
        if (!prefs.getBoolean(SonicRouteRuntime.KEY_BOOT_START, false)) return
        SonicRouteRuntime.getInstance(context).onBootOrUpdateCompleted()
    }
}
