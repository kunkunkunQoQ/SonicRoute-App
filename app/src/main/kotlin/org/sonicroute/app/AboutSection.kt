package org.sonicroute.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.style.TextAppearanceSpan
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import org.sonicroute.core.SonicRouteRepository
import org.sonicroute.core.UpdateCheckOutcome
import org.sonicroute.platform.AppUpdateState
import org.sonicroute.platform.SonicRouteRuntime
import java.util.UUID

internal fun resolveInstalledVersionName(context: Context): String {
    val fromPackage = runCatching {
        if (Build.VERSION.SDK_INT >= 33) {
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(0)
            ).versionName
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }
    }.getOrNull()?.trim()
    return if (!fromPackage.isNullOrEmpty()) fromPackage else BuildConfig.VERSION_NAME
}

internal fun buildGitHubExternalIntent(url: String): Intent {
    require(SonicRouteRepository.isSafeGitHubPageUrl(url)) {
        "Refusing to open non-GitHub or non-HTTPS URL"
    }
    return Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
        addCategory(Intent.CATEGORY_BROWSABLE)
    }
}

internal fun buildSupportExternalIntent(url: String): Intent {
    require(SonicRouteRepository.isSafeSupportUrl(url)) {
        "Refusing to open non-Afdian or non-HTTPS support URL"
    }
    return Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
        addCategory(Intent.CATEGORY_BROWSABLE)
    }
}

internal fun openGitHubExternalUrl(activity: Activity, url: String): Boolean =
    openValidatedExternalIntent(activity) { buildGitHubExternalIntent(url) }

internal fun openSupportExternalUrl(activity: Activity, url: String): Boolean =
    openValidatedExternalIntent(activity) { buildSupportExternalIntent(url) }

private fun openValidatedExternalIntent(activity: Activity, build: () -> Intent): Boolean {
    val intent = runCatching(build).getOrElse {
        Toast.makeText(activity, R.string.about_link_unavailable, Toast.LENGTH_SHORT).show()
        return false
    }
    return try {
        activity.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(activity, R.string.about_link_unavailable, Toast.LENGTH_SHORT).show()
        false
    } catch (_: SecurityException) {
        Toast.makeText(activity, R.string.about_link_unavailable, Toast.LENGTH_SHORT).show()
        false
    }
}

internal fun Switch.bindCompatibilityReport(runtime: SonicRouteRuntime) {
    isChecked = runtime.compatibilityReportingEnabled
    setOnCheckedChangeListener { _, enabled -> runtime.compatibilityReportingEnabled = enabled }
}

internal class AboutSection(
    private val activity: Activity,
    private val runtime: SonicRouteRuntime,
    savedInstanceState: Bundle?
) {
    private val versionView = activity.findViewById<TextView>(R.id.about_version)
    private val checkButton = activity.findViewById<Button>(R.id.about_check_update)
    private val progressView = activity.findViewById<ProgressBar>(R.id.about_update_progress)
    private val statusView = activity.findViewById<TextView>(R.id.about_update_status)
    private val viewUpdateButton = activity.findViewById<Button>(R.id.about_view_update)
    private val githubButton = activity.findViewById<Button>(R.id.about_github)
    private val supportButton = activity.findViewById<Button>(R.id.about_support)

    private val restoredState = savedInstanceState?.takeIf { it.getString(KEY_PROCESS_EPOCH) == processEpoch }
    private var lastPresentedCheckId = restoredState?.getLong(KEY_PRESENTED_CHECK_ID, 0L) ?: 0L
    private var reopenDialogAfterRestore = restoredState?.getBoolean(KEY_DIALOG_OPEN, false) == true
    private var updateDialog: AlertDialog? = null
    private var lastRenderedState: AppUpdateState? = null
    private var started = false

    private val defaultCheckPaddingEnd = checkButton.paddingEnd
    private val checkingPaddingEnd = (44 * activity.resources.displayMetrics.density).toInt()
    private val updateListener: (AppUpdateState) -> Unit = ::onUpdateState

    init {
        checkButton.setOnClickListener {
            runtime.appUpdates.checkNow(includePrerelease = false)
        }
        viewUpdateButton.setOnClickListener {
            val outcome = runtime.appUpdates.currentState().outcome
            if (outcome is UpdateCheckOutcome.UpdateAvailable) {
                showUpdateDialog(outcome)
            }
        }
        githubButton.setOnClickListener {
            openExternal(SonicRouteRepository.GITHUB_URL)
        }
        supportButton.setOnClickListener {
            openSupportExternal(SonicRouteRepository.SUPPORT_URL)
        }
        activity.findViewById<Switch>(R.id.about_compatibility_report).bindCompatibilityReport(runtime)
        activity.findViewById<Button>(R.id.about_export_compatibility).setOnClickListener {
            val destination = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                type = "text/plain"
                addCategory(Intent.CATEGORY_OPENABLE)
                putExtra(Intent.EXTRA_TITLE, "SonicRoute-Android-compatibility.txt")
            }
            runCatching { activity.startActivityForResult(destination, COMPATIBILITY_EXPORT) }
                .onFailure { showCompatibilityResult(false) }
        }
        renderStatic()
    }

    fun activityResult(code: Int, result: Int, data: Intent?) {
        if (code != COMPATIBILITY_EXPORT || result != Activity.RESULT_OK) return
        val uri = data?.data ?: return
        val report = runtime.compatibilityReport()
        kotlin.concurrent.thread(name = "SonicRoute compatibility export") {
            val saved = runCatching {
                requireNotNull(activity.contentResolver.openOutputStream(uri, "wt")).bufferedWriter().use { it.write(report) }
            }.isSuccess
            activity.runOnUiThread { if (!activity.isDestroyed) showCompatibilityResult(saved) }
        }
    }

    private fun showCompatibilityResult(saved: Boolean) {
        Toast.makeText(activity, if (saved) R.string.about_compatibility_saved else R.string.about_compatibility_failed,
            Toast.LENGTH_SHORT).show()
    }

    private val COMPATIBILITY_EXPORT = 1404

    fun start() {
        started = true
        renderStatic()
        runtime.appUpdates.addListener(updateListener)
        val currentOutcome = runtime.appUpdates.currentState().outcome
        if (reopenDialogAfterRestore && currentOutcome is UpdateCheckOutcome.UpdateAvailable) {
            reopenDialogAfterRestore = false
            showUpdateDialog(currentOutcome)
        } else {
            reopenDialogAfterRestore = false
        }
    }

    fun stop(changingConfigurations: Boolean) {
        started = false
        reopenDialogAfterRestore = changingConfigurations && updateDialog?.isShowing == true
        dismissDialog()
        runtime.appUpdates.removeListener(updateListener)
    }

    fun save(outState: Bundle) {
        outState.putString(KEY_PROCESS_EPOCH, processEpoch)
        outState.putLong(KEY_PRESENTED_CHECK_ID, lastPresentedCheckId)
        outState.putBoolean(KEY_DIALOG_OPEN, reopenDialogAfterRestore || updateDialog?.isShowing == true)
    }

    fun renderStatic() {
        val version = resolveInstalledVersionName(activity)
        applyLabelWithDetail(versionView, R.string.about_version_label, version)
        applyLabelWithDetail(githubButton, R.string.about_github, SonicRouteRepository.DISPLAY_REPO)
        applyLabelWithDetail(supportButton, R.string.about_support, activity.getString(R.string.about_support_platform))
        lastRenderedState?.let(::renderStateViews)
    }

    private fun onUpdateState(state: AppUpdateState) {
        lastRenderedState = state
        renderStateViews(state)
        if (!started || activity.isFinishing || activity.isDestroyed) return
        if (state.checking || state.outcome == null || state.checkId <= lastPresentedCheckId) return

        lastPresentedCheckId = state.checkId
        when (val outcome = state.outcome) {
            is UpdateCheckOutcome.UpdateAvailable -> showUpdateDialog(outcome)
            is UpdateCheckOutcome.UpToDate -> {
                Toast.makeText(
                    activity,
                    activity.getString(R.string.about_update_up_to_date, outcome.currentVersion),
                    Toast.LENGTH_SHORT
                ).show()
            }
            else -> {
                val message = formatStatusText(outcome)
                if (message != null) {
                    Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun renderStateViews(state: AppUpdateState) {
        checkButton.isEnabled = !state.checking
        checkButton.setText(if (state.checking) R.string.about_checking_update else R.string.about_check_update)
        val leading = activity.getDrawable(R.drawable.ic_update)
        val trailing = if (state.checking) null else activity.getDrawable(R.drawable.ic_next)
        checkButton.setCompoundDrawablesRelativeWithIntrinsicBounds(leading, null, trailing, null)
        checkButton.setPaddingRelative(
            checkButton.paddingStart,
            checkButton.paddingTop,
            if (state.checking) checkingPaddingEnd else defaultCheckPaddingEnd,
            checkButton.paddingBottom
        )
        progressView.visibility = if (state.checking) View.VISIBLE else View.GONE

        val statusText = if (state.checking) null else formatStatusText(state.outcome)
        statusView.text = statusText
        statusView.visibility = if (statusText.isNullOrEmpty()) View.GONE else View.VISIBLE
        viewUpdateButton.visibility = if (!state.checking && state.outcome is UpdateCheckOutcome.UpdateAvailable) {
            View.VISIBLE
        } else {
            View.GONE
        }
    }

    private fun formatStatusText(outcome: UpdateCheckOutcome?): String? = when (outcome) {
        null -> null
        is UpdateCheckOutcome.UpToDate ->
            activity.getString(R.string.about_update_up_to_date, outcome.currentVersion)
        is UpdateCheckOutcome.UpdateAvailable ->
            activity.getString(R.string.about_update_available_inline, outcome.release.version.normalized)
        UpdateCheckOutcome.NetworkError ->
            activity.getString(R.string.about_update_error_network)
        is UpdateCheckOutcome.RateLimited ->
            activity.getString(R.string.about_update_error_rate_limit)
        UpdateCheckOutcome.NoAndroidRelease ->
            activity.getString(R.string.about_update_error_no_android_release)
        is UpdateCheckOutcome.NoMatchingApk ->
            activity.getString(R.string.about_update_error_no_apk)
        is UpdateCheckOutcome.ServerError ->
            activity.getString(R.string.about_update_error_server, outcome.statusCode)
        UpdateCheckOutcome.InvalidResponse ->
            activity.getString(R.string.about_update_error_invalid_response)
    }

    private fun showUpdateDialog(outcome: UpdateCheckOutcome.UpdateAvailable) {
        if (activity.isFinishing || activity.isDestroyed) return
        dismissDialog()

        val release = outcome.release
        val pad = activity.resources.getDimensionPixelSize(R.dimen.screen_padding)
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        content.addView(TextView(activity).apply {
            id = R.id.update_dialog_versions
            setTextAppearance(R.style.SonicRoute_Body)
            setTextColor(activity.getColor(R.color.sonic_ink))
            text = activity.getString(
                R.string.about_update_versions,
                outcome.currentVersion,
                release.version.normalized
            )
        })
        content.addView(TextView(activity).apply {
            id = R.id.update_dialog_apk
            setTextAppearance(R.style.SonicRoute_RowDetail)
            setPadding(0, pad / 3, 0, 0)
            text = activity.getString(R.string.about_update_apk, release.apkAsset.name)
        })
        content.addView(TextView(activity).apply {
            setTextAppearance(R.style.SonicRoute_SectionTitle)
            textSize = 15f
            setPadding(0, pad / 2, 0, pad / 4)
            setText(R.string.about_update_notes_heading)
        })
        content.addView(TextView(activity).apply {
            id = R.id.update_dialog_notes
            setTextAppearance(R.style.SonicRoute_Body)
            setTextIsSelectable(true)
            text = release.releaseNotes.ifBlank { activity.getString(R.string.about_update_notes_empty) }
        })

        val scroll = ScrollView(activity).apply { addView(content) }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.about_update_dialog_title)
            .setView(scroll)
            .setNegativeButton(R.string.about_update_close, null)
            .setPositiveButton(R.string.about_update_download) { _, _ ->
                openExternal(release.downloadPageUrl)
            }
            .create()
        updateDialog = dialog
        dialog.setOnDismissListener {
            if (updateDialog === dialog) updateDialog = null
        }
        dialog.show()
    }

    private fun dismissDialog() {
        val current = updateDialog
        updateDialog = null
        current?.dismiss()
    }

    private fun openExternal(url: String) {
        val interceptor = externalLinkInterceptorForTesting
        if (interceptor != null) {
            interceptor(buildGitHubExternalIntent(url))
            return
        }
        openGitHubExternalUrl(activity, url)
    }

    private fun openSupportExternal(url: String) {
        val interceptor = externalLinkInterceptorForTesting
        if (interceptor != null) {
            interceptor(buildSupportExternalIntent(url))
            return
        }
        openSupportExternalUrl(activity, url)
    }

    private fun applyLabelWithDetail(view: TextView, labelRes: Int, value: String) {
        val text = activity.getString(R.string.appearance_value, activity.getString(labelRes), value)
        if (view.text.toString() == text) return
        view.text = SpannableString(text).apply {
            val start = text.lastIndexOf(value)
            if (start >= 0) {
                setSpan(
                    TextAppearanceSpan(activity, R.style.SonicRoute_RowDetail),
                    start,
                    start + value.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }
    }

    internal companion object {
        private val processEpoch = UUID.randomUUID().toString()
        private const val KEY_PROCESS_EPOCH = "about_process_epoch"
        private const val KEY_PRESENTED_CHECK_ID = "about_presented_check_id"
        private const val KEY_DIALOG_OPEN = "about_update_dialog_open"

        @Volatile
        internal var externalLinkInterceptorForTesting: ((Intent) -> Unit)? = null
    }
}
