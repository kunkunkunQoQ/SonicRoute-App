package org.sonicroute.app.test

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.ProgressBar
import android.widget.RadioGroup
import android.widget.TextView
import org.sonicroute.app.AboutSection
import org.sonicroute.app.R
import org.sonicroute.app.resolveInstalledVersionName
import org.sonicroute.core.SonicRouteRepository
import org.sonicroute.platform.AppUpdateTransport
import org.sonicroute.platform.HttpUpdateResponse
import org.sonicroute.platform.SonicRouteRuntime
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies dynamic version readout, GitHub intent launch, duplicate-request guard,
 * update dialog, up-to-date notification, and all error states in the real Settings UI.
 */
internal class AboutUpdatesInterop(private val instrument: Instrumentation, private val evidence: String?) {
    private val pages = InteropActivity(instrument)
    private val product = "org.sonicroute.app"
    private val root get() = instrument.uiAutomation.rootInActiveWindow?.takeIf { it.packageName == product }
    private fun appId(name: String) = "$product:id/$name"
    private fun find(id: String) = root?.findAccessibilityNodeInfosByViewId(id)?.firstOrNull()

    private fun await(label: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        do {
            if (condition()) return
            SystemClock.sleep(80)
        } while (SystemClock.elapsedRealtime() < deadline)
        error(label)
    }

    fun run() {
        val receipt = Bundle()
        var code = Activity.RESULT_CANCELED
        var stage = "launch"
        val runtime = instrument.onMain { SonicRouteRuntime.getInstance(instrument.targetContext) }
        val capturedIntents = mutableListOf<Intent>()
        try {
            AboutSection.externalLinkInterceptorForTesting = { intent ->
                synchronized(capturedIntents) { capturedIntents += intent }
            }
            val page = pages.launch()
            val gallery = evidence?.let { PhoneUiEvidence(instrument, it) }

            stage = "open-settings"
            instrument.onMain {
                page.findViewById<RadioGroup>(R.id.navigation).check(R.id.nav_settings)
            }
            await("settings_not_visible") {
                instrument.onMain { page.findViewById<View>(R.id.panel_settings).isShown }
            }

            // 1. Dynamic version readout (must match PackageInfo versionName == "1.4")
            stage = "version-display"
            val installedVersion = instrument.onMain { resolveInstalledVersionName(page) }
            check(installedVersion == "1.4") { "Expected dynamic versionName 1.4, got $installedVersion" }
            val versionText = instrument.onMain { page.findViewById<TextView>(R.id.about_version).text.toString() }
            check(versionText.contains(installedVersion)) { "Version view missing $installedVersion: $versionText" }
            gallery?.saveActivity("about-settings", page) { page.findViewById(R.id.about_section) }

            // 2. GitHub & Support external intent jumps (no WebView, unified allowlisted URLs)
            stage = "github-intent"
            synchronized(capturedIntents) { capturedIntents.clear() }
            instrument.onMain { check(page.findViewById<Button>(R.id.about_github).performClick()) }
            val ghIntent = synchronized(capturedIntents) { capturedIntents.singleOrNull() }
            check(ghIntent != null) { "GitHub click did not trigger external intent" }
            check(ghIntent.action == Intent.ACTION_VIEW) { "Unexpected action: ${ghIntent.action}" }
            check(ghIntent.hasCategory(Intent.CATEGORY_BROWSABLE)) { "Missing CATEGORY_BROWSABLE" }
            check(ghIntent.dataString == SonicRouteRepository.GITHUB_URL) { "Unexpected URL: ${ghIntent.dataString}" }

            stage = "support-intent"
            synchronized(capturedIntents) { capturedIntents.clear() }
            instrument.onMain { check(page.findViewById<Button>(R.id.about_support).performClick()) }
            val supportIntent = synchronized(capturedIntents) { capturedIntents.singleOrNull() }
            check(supportIntent != null) { "Support click did not trigger external intent" }
            check(supportIntent.action == Intent.ACTION_VIEW) { "Unexpected action: ${supportIntent.action}" }
            check(supportIntent.hasCategory(Intent.CATEGORY_BROWSABLE)) { "Missing CATEGORY_BROWSABLE" }
            check(supportIntent.dataString == SonicRouteRepository.SUPPORT_URL) { "Unexpected URL: ${supportIntent.dataString}" }

            // 3. Loading state + duplicate request guard + Update Available dialog + Download intent
            stage = "loading-and-update-available"
            val startedLatch = CountDownLatch(1)
            val releaseLatch = CountDownLatch(1)
            val callCount = AtomicInteger(0)
            val updateJson = """
                [
                  {
                    "tag_name": "v2.00",
                    "name": "v2.00",
                    "draft": false,
                    "prerelease": false,
                    "html_url": "https://github.com/kunkunkunQoQ/SonicRoute/releases/tag/v2.00",
                    "body": "Windows release",
                    "assets": [
                      {"name": "SonicRoute-v2.00-x64.exe", "state": "uploaded", "size": 1000, "browser_download_url": "https://github.com/kunkunkunQoQ/SonicRoute/releases/download/v2.00/SonicRoute-v2.00-x64.exe"}
                    ]
                  },
                  {
                    "tag_name": "v1.5",
                    "name": "SonicRoute 安卓版 1.5",
                    "draft": false,
                    "prerelease": false,
                    "html_url": "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/tag/v1.5",
                    "body": "## 新特性\n- 测试更新说明",
                    "assets": [
                      {"name": "SonicRoute-Android-v1.5.apk", "state": "uploaded", "size": 3600000, "browser_download_url": "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/download/v1.5/SonicRoute-Android-v1.5.apk"}
                    ]
                  }
                ]
            """.trimIndent().toByteArray(Charsets.UTF_8)
            runtime.appUpdates.setTransportForTesting(AppUpdateTransport { _, _, _ ->
                callCount.incrementAndGet()
                startedLatch.countDown()
                check(releaseLatch.await(8, TimeUnit.SECONDS))
                HttpUpdateResponse(200, emptyMap(), updateJson)
            })
            instrument.onMain { check(page.findViewById<Button>(R.id.about_check_update).performClick()) }
            check(startedLatch.await(5, TimeUnit.SECONDS)) { "Update check did not start" }
            await("loading_indicator_missing") {
                instrument.onMain {
                    val btn = page.findViewById<Button>(R.id.about_check_update)
                    val bar = page.findViewById<ProgressBar>(R.id.about_update_progress)
                    !btn.isEnabled && bar.visibility == View.VISIBLE && !runtime.appUpdates.checkNow()
                }
            }
            check(callCount.get() == 1) { "Duplicate update request was allowed: ${callCount.get()}" }
            releaseLatch.countDown()

            await("update_dialog_missing") {
                find(appId("update_dialog_versions")) != null && find(appId("update_dialog_notes")) != null
            }
            val dialogVersions = requireNotNull(find(appId("update_dialog_versions"))?.text?.toString())
            val dialogNotes = requireNotNull(find(appId("update_dialog_notes"))?.text?.toString())
            check(dialogVersions.contains("1.4") && dialogVersions.contains("1.5")) { "Bad dialog versions: $dialogVersions" }
            check(dialogNotes.contains("测试更新说明")) { "Missing release notes: $dialogNotes" }
            gallery?.save("about-update-dialog")

            synchronized(capturedIntents) { capturedIntents.clear() }
            val downloadBtn = requireNotNull(find("android:id/button1"))
            check(downloadBtn.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            await("download_intent_missing") {
                synchronized(capturedIntents) { capturedIntents.isNotEmpty() }
            }
            val dlIntent = synchronized(capturedIntents) { capturedIntents.single() }
            check(dlIntent.dataString == "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/tag/v1.5") {
                "Unexpected download page URL: ${dlIntent.dataString}"
            }
            await("inline_update_status_missing") {
                instrument.onMain {
                    val status = page.findViewById<TextView>(R.id.about_update_status)
                    val reopen = page.findViewById<Button>(R.id.about_view_update)
                    status.visibility == View.VISIBLE && status.text.contains("1.5") && reopen.visibility == View.VISIBLE
                }
            }

            // 4. Up to date (ignoring newer Windows release & prerelease)
            stage = "up-to-date"
            val upToDateJson = """
                [
                  {
                    "tag_name": "v1.6-beta.1",
                    "name": "SonicRoute android 1.6 beta",
                    "draft": false,
                    "prerelease": true,
                    "html_url": "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/tag/v1.6-beta.1",
                    "body": "Beta",
                    "assets": [
                      {"name": "SonicRoute-Android-v1.6-beta.1.apk", "state": "uploaded", "size": 1000, "browser_download_url": "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/download/v1.6-beta.1/SonicRoute-Android-v1.6-beta.1.apk"}
                    ]
                  },
                  {
                    "tag_name": "v1.3",
                    "name": "SonicRoute android 1.3",
                    "draft": false,
                    "prerelease": false,
                    "html_url": "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/tag/v1.3",
                    "body": "Previous",
                    "assets": [
                      {"name": "SonicRoute-Android-v1.3.apk", "state": "uploaded", "size": 4142742, "browser_download_url": "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/download/v1.3/SonicRoute-Android-v1.3.apk"}
                    ]
                  }
                ]
            """.trimIndent().toByteArray(Charsets.UTF_8)
            runtime.appUpdates.setTransportForTesting { _, _, _ -> HttpUpdateResponse(200, emptyMap(), upToDateJson) }
            instrument.onMain { check(page.findViewById<Button>(R.id.about_check_update).performClick()) }
            val expectedUpToDate = instrument.onMain { page.getString(R.string.about_update_up_to_date, "1.4") }
            await("up_to_date_status_missing") {
                instrument.onMain {
                    page.findViewById<TextView>(R.id.about_update_status).text.toString() == expectedUpToDate &&
                        page.findViewById<Button>(R.id.about_view_update).visibility == View.GONE
                }
            }

            // 5. Error scenarios must NEVER claim up-to-date
            fun assertError(label: String, expectedRes: Int, transport: AppUpdateTransport) {
                stage = "error-$label"
                runtime.appUpdates.setTransportForTesting(transport)
                instrument.onMain { check(page.findViewById<Button>(R.id.about_check_update).performClick()) }
                val expected = instrument.onMain { page.getString(expectedRes) }
                await("error_missing_$label") {
                    instrument.onMain {
                        val txt = page.findViewById<TextView>(R.id.about_update_status).text.toString()
                        txt == expected && txt != expectedUpToDate
                    }
                }
            }

            assertError("network", R.string.about_update_error_network) { _, _, _ ->
                throw IOException("simulated offline")
            }
            assertError("rate-limit", R.string.about_update_error_rate_limit) { _, _, _ ->
                HttpUpdateResponse(403, mapOf("X-RateLimit-Remaining" to "0"), """{"message":"API rate limit exceeded"}""".toByteArray())
            }
            assertError("no-android-release", R.string.about_update_error_no_android_release) { _, _, _ ->
                HttpUpdateResponse(200, emptyMap(), "[]".toByteArray())
            }
            assertError("no-apk", R.string.about_update_error_no_apk) { _, _, _ ->
                HttpUpdateResponse(
                    200,
                    emptyMap(),
                    """[{"tag_name":"v1.5","name":"SonicRoute android 1.5","draft":false,"prerelease":false,"html_url":"https://github.com/kunkunkunQoQ/SonicRoute-App/releases/tag/v1.5","body":"","assets":[{"name":"SHA256SUMS.txt","state":"uploaded","size":94,"browser_download_url":"https://github.com/kunkunkunQoQ/SonicRoute-App/releases/download/v1.5/SHA256SUMS.txt"}]}]""".toByteArray()
                )
            }

            receipt.putString("about_updates", "version=1.4, github & support intents, duplicate-request guard, update dialog, up-to-date and 4 error states passed")
            code = Activity.RESULT_OK
        } catch (e: Exception) {
            val problem = e.cause ?: e
            receipt.putString("failure", "$stage-${problem.javaClass.simpleName}-${problem.message}")
        } finally {
            AboutSection.externalLinkInterceptorForTesting = null
            runtime.appUpdates.setTransportForTesting(null)
            pages.close()
            instrument.finish(code, receipt)
        }
    }
}
