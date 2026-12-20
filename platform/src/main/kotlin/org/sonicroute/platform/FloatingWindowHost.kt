package org.sonicroute.platform

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent

/** The app supplies its windows. The existing service owns their background lifetime. */
interface FloatingWindowHost {
    fun wantsStandaloneWindow(): Boolean
    fun onWindowServiceReady(service: Service)
    fun onWindowServiceDestroyed(service: Service)
    fun onWindowTaskRemoved()
    fun onFloatingWindowDenied()
    fun standaloneWindowNotification(service: Service): Notification
    fun createSharingConsentIntent(context: Context, localId: String): Intent? = null
}
