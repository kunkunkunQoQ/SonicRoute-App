package org.sonicroute.platform

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import org.json.JSONArray
import org.json.JSONObject
import org.sonicroute.core.AppCatalogEntry
import org.sonicroute.core.NativeAppRoutingPipe

data class HomeQuickAppPin(val packageName: String, val label: String, val signer: String, val userSerial: Long)

/** Ordered, phone-local choices. UIDs and package availability are always read from the current profile. */
class HomeQuickAppStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("home_quick_apps", Context.MODE_PRIVATE)
    private val userSerial by lazy {
        runCatching { appContext.getSystemService(UserManager::class.java).getSerialNumberForUser(Process.myUserHandle()) }.getOrDefault(-1L)
    }
    private var lastEncoded: String? = null
    private var cached = emptyList<HomeQuickAppPin>()

    fun registerOnChange(listener: SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs.registerOnSharedPreferenceChangeListener(listener)

    fun unregisterOnChange(listener: SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs.unregisterOnSharedPreferenceChangeListener(listener)

    fun pins(): List<HomeQuickAppPin> = synchronized(lock) {
        val encoded = prefs.getString(PINS, null)
        if (encoded != lastEncoded) {
            val rows = encoded?.let { runCatching { JSONArray(it) }.getOrNull() } ?: JSONArray()
            val seen = HashSet<String>()
            cached = buildList {
                for (index in 0 until rows.length()) {
                    val row = rows.optJSONObject(index) ?: continue
                    val name = row.optString("package")
                    val signer = row.optString("signer")
                    val serial = row.optLong("user", -1)
                    if (NativeAppRoutingPipe.validPackage(name) && signerPattern.matches(signer) && serial >= 0 && seen.add(name)) {
                        add(HomeQuickAppPin(name, row.optString("label").ifBlank { name }, signer, serial))
                    }
                }
            }
            lastEncoded = encoded
        }
        cached
    }

    /** A duplicate is already satisfied. Replacing a different signer requires removing the old pin first. */
    fun add(app: AppCatalogEntry): Boolean {
        if (app.isSelf || userSerial < 0) return false
        val (installed, signer) = installed(app.packageName) ?: return false
        if (app.uid != installed.uid) return false
        return synchronized(lock) {
            val current = pins()
            val previous = current.firstOrNull { it.packageName == app.packageName }
            if (previous != null) previous.signer == signer && previous.userSerial == userSerial
            else {
                write(current + HomeQuickAppPin(installed.packageName, installed.label.take(160), signer, userSerial))
                true
            }
        }
    }

    fun remove(packageName: String): Boolean = synchronized(lock) {
        val current = pins()
        val next = current.filterNot { it.packageName == packageName }
        if (next.size == current.size) false else {
            write(next)
            true
        }
    }

    /** Query one launcher even when the full catalog is closed. A missing or changed installation stays removable. */
    fun resolve(pin: HomeQuickAppPin): AppCatalogEntry? {
        if (pin.userSerial != userSerial || pin !in pins()) return null
        val (app, signer) = installed(pin.packageName) ?: return null
        return app.takeIf { signer == pin.signer }
    }

    fun canRoute(app: AppCatalogEntry): Boolean {
        val uid = app.uid
        if (app.isSelf || app.packageName == appContext.packageName || uid == Process.myUid() ||
            UserHandle.getUserHandleForUid(uid) != Process.myUserHandle() ||
            uid % 100000 !in Process.FIRST_APPLICATION_UID..Process.LAST_APPLICATION_UID) return false
        return runCatching { appContext.packageManager.getPackagesForUid(uid)?.singleOrNull() == app.packageName }.getOrDefault(false)
    }

    @Suppress("DEPRECATION")
    private fun installed(packageName: String): Pair<AppCatalogEntry, String>? {
        if (packageName == appContext.packageName || !NativeAppRoutingPipe.validPackage(packageName)) return null
        val pm = appContext.packageManager
        return runCatching {
            val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(packageName)
            val launcher = pm.queryIntentActivities(query, 0).firstOrNull { it.activityInfo?.packageName == packageName } ?: return null
            val uid = launcher.activityInfo.applicationInfo.uid
            if (uid == Process.myUid() || UserHandle.getUserHandleForUid(uid) != Process.myUserHandle()) return null
            val signer = NativeAppRoutingIdentity.packageSigner(appContext, packageName)
            val label = runCatching { launcher.loadLabel(pm).toString().trim() }.getOrDefault("").ifEmpty { packageName }
            AppCatalogEntry(packageName, label, uid) to signer
        }.getOrNull()
    }

    private fun write(next: List<HomeQuickAppPin>) {
        val rows = JSONArray()
        for (pin in next) rows.put(JSONObject().put("package", pin.packageName).put("label", pin.label)
            .put("signer", pin.signer).put("user", pin.userSerial))
        val encoded = rows.toString()
        prefs.edit().putString(PINS, encoded).apply()
        lastEncoded = encoded
        cached = next
    }

    private companion object {
        const val PINS = "pins"
        val lock = Any() // Serialize edits across overlapping Activity instances.
        val signerPattern = Regex("[0-9a-f]{64}")
    }
}
