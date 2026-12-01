package org.sonicroute.app

import android.app.AppOpsManager
import android.app.Application
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import org.sonicroute.platform.AppAppearance
import org.sonicroute.platform.FloatingWindowHost
import org.sonicroute.platform.SonicRouteConnectionService
import org.sonicroute.platform.SonicRouteRuntime
import java.util.UUID

/** The connection service is the sole window owner. No work is started by Application.onCreate. */
class SonicRouteApplication : Application(), FloatingWindowHost {
    private val preferences by lazy { FloatingBallPreferences(this) }
    private var service: Service? = null
    private var window: FloatingBallWindow? = null
    private var taskRemoved = false
    private var consentInProgress = false
    private var watchingPermission = false
    private val main = Handler(Looper.getMainLooper())
    private val permissionChanged = AppOpsManager.OnOpChangedListener { _, pkg ->
        if (pkg == null || pkg == packageName) main.post {
            if (watchingPermission && !Settings.canDrawOverlays(this)) {
                preferences.enabled = false
                syncWindow()
            }
        }
    }
    private data class Navigation(val ticket: String, val destination: String, val issued: Long)
    private var navigation: Navigation? = null

    internal fun syncFromActivity() {
        taskRemoved = false
        syncWindow()
        window?.refreshAppearance()
    }

    override fun wantsStandaloneWindow() = !taskRemoved && preferences.enabled &&
        !preferences.onlyWhenConnected && Settings.canDrawOverlays(this)

    override fun onWindowServiceReady(service: Service) {
        this.service = service
        updateOwner()
    }

    override fun onWindowServiceDestroyed(service: Service) {
        if (this.service !== service) return
        this.service = null
        updateOwner()
    }

    override fun onWindowTaskRemoved() {
        taskRemoved = true
        consentInProgress = false
        navigation = null
        syncWindow()
    }

    private fun syncWindow() {
        SonicRouteRuntime.getInstance(this).setStandaloneWindow(wantsStandaloneWindow())
        updateOwner()
    }

    private fun updateOwner() {
        val owner = service
        val wanted = owner != null && !taskRemoved && preferences.enabled && Settings.canDrawOverlays(this)
        if (wanted != watchingPermission) {
            val ops = getSystemService(AppOpsManager::class.java)
            if (wanted) ops.startWatchingMode(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, packageName, permissionChanged)
            else ops.stopWatchingMode(permissionChanged)
            watchingPermission = wanted
        }
        if (!wanted) {
            val retired = window
            window = null
            retired?.close()
            return
        }
        if (window == null && owner != null) {
            val next = FloatingBallWindow(owner, preferences, SonicRouteRuntime.getInstance(this), ::openFromWindow) {
                // A failed WindowManager operation must not tear down existing LAN/audio work.
                main.post { if (window === it) onFloatingWindowDenied() }
            }
            window = next
            next.start(consentInProgress)
        } else window?.applyOptions()
    }

    internal fun setConsentInProgress(value: Boolean) {
        if (consentInProgress == value) return
        consentInProgress = value
        window?.setSuppressed(value)
    }

    override fun onFloatingWindowDenied() {
        preferences.enabled = false
        syncWindow()
        Toast.makeText(AppAppearance.forStrings(this), R.string.floating_ball_unavailable, Toast.LENGTH_LONG).show()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        window?.refreshAppearance()
    }

    private fun openFromWindow(destination: String) {
        val ticket = UUID.randomUUID().toString()
        navigation = Navigation(ticket, destination, SystemClock.elapsedRealtime())
        val intent = Intent(this, MainActivity::class.java).setAction(ACTION_NAVIGATE)
            .putExtra(EXTRA_TICKET, ticket).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        runCatching { startActivity(intent) }.onFailure {
            navigation = null
            Toast.makeText(AppAppearance.forStrings(this), R.string.settings_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    internal fun takeDestination(intent: Intent?): String? {
        if (intent?.action != ACTION_NAVIGATE) return null
        val current = navigation ?: return null
        if (intent.getStringExtra(EXTRA_TICKET) != current.ticket) return null
        navigation = null
        return current.destination.takeIf { SystemClock.elapsedRealtime() - current.issued < 30_000 }
    }

    override fun standaloneWindowNotification(service: Service): Notification {
        val words = AppAppearance.forStrings(service)
        val open = Intent(this, MainActivity::class.java).setAction(ACTION_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return Notification.Builder(service, SonicRouteConnectionService.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_audio)
            .setContentTitle(words.getText(R.string.floating_ball_notification_title))
            .setContentText(words.getText(R.string.floating_ball_notification_text))
            .setContentIntent(PendingIntent.getActivity(service, 210, open, PendingIntent.FLAG_IMMUTABLE))
            .setOnlyAlertOnce(true).setOngoing(true).setShowWhen(false).build()
    }

    internal companion object {
        const val ACTION_SETTINGS = "org.sonicroute.app.FLOATING_SETTINGS"
        private const val ACTION_NAVIGATE = "org.sonicroute.app.FLOATING_NAVIGATE"
        private const val EXTRA_TICKET = "window_ticket"
        fun isWindowAction(intent: Intent) = intent.action == ACTION_SETTINGS || intent.action == ACTION_NAVIGATE
    }
}
