package org.sonicroute.app.test

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.os.LocaleList
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.Switch
import android.widget.TextView
import org.sonicroute.app.R
import org.sonicroute.app.bindCompatibilityReport
import org.sonicroute.platform.SonicRouteRuntime
import java.io.File
import java.util.Locale

internal class CompatibilityReportInterop(private val instrument: Instrumentation) {
    private val labels = mapOf(
        "zh-CN" to ("兼容性报告" to "导出兼容性日志"),
        "zh-TW" to ("相容性報告" to "匯出相容性記錄"),
        "en" to ("Compatibility report" to "Export compatibility log"),
        "ja" to ("互換性レポート" to "互換性ログをエクスポート"),
        "ko" to ("호환성 보고서" to "호환성 로그 내보내기"),
        "de" to ("Kompatibilitätsbericht" to "Kompatibilitätsprotokoll exportieren"),
        "fr" to ("Rapport de compatibilité" to "Exporter le journal de compatibilité"),
        "es" to ("Informe de compatibilidad" to "Exportar registro de compatibilidad"),
        "ru" to ("Отчёт о совместимости" to "Экспорт журнала совместимости")
    )

    fun run() {
        val context = instrument.targetContext
        val runtime = instrument.onMain { SonicRouteRuntime.getInstance(context) }
        val wasEnabled = runtime.compatibilityReportingEnabled
        val receipt = Bundle()
        val directory = File(context.cacheDir, "compatibility-report-ui")
        var code = Activity.RESULT_CANCELED
        try {
            check(directory.isDirectory || directory.mkdir())
            for ((tag, expected) in labels) {
                val result = instrument.onMain { render(context, runtime, tag, expected, directory) }
                receipt.putString(tag, result)
            }
            code = Activity.RESULT_OK
        } catch (ex: Exception) {
            val cause = ex.cause ?: ex
            receipt.putString("failure", "${cause.message} at ${cause.stackTrace.firstOrNull()}")
        } finally {
            instrument.onMain { runtime.compatibilityReportingEnabled = wasEnabled }
            // Instrumentation exits the process immediately. Wait for preceding preference writes.
            check(context.getSharedPreferences("compatibility", Context.MODE_PRIVATE).edit().commit())
            instrument.finish(code, receipt)
        }
    }

    private fun render(context: Context, runtime: SonicRouteRuntime, tag: String,
                       expected: Pair<String, String>, directory: File): String {
        val configuration = Configuration(context.resources.configuration).apply {
            setLocales(LocaleList(Locale.forLanguageTag(tag)))
        }
        val themed = ContextThemeWrapper(context.createConfigurationContext(configuration), R.style.Theme_SonicRoute)
        val panel = LayoutInflater.from(themed).inflate(R.layout.route_settings_page, null)
        val group = panel.findViewById<ViewGroup>(R.id.about_section)
        val toggle = group.findViewById<Switch>(R.id.about_compatibility_report)
        val export = group.findViewById<Button>(R.id.about_export_compatibility)
        check(group.indexOfChild(toggle) + 1 == group.indexOfChild(export))
        check(toggle.text.toString() == expected.first && export.text.toString() == expected.second) { "$tag resource fallback" }
        runtime.compatibilityReportingEnabled = false
        toggle.bindCompatibilityReport(runtime)
        val width = minOf((360 * themed.resources.displayMetrics.density).toInt(),
            themed.resources.displayMetrics.widthPixels) - 2 * themed.resources.getDimensionPixelSize(R.dimen.screen_padding)
        group.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        group.layout(0, 0, width, group.measuredHeight)
        check(toggle.bottom <= export.top)
        for (view in listOf<TextView>(toggle, export)) {
            val layout = requireNotNull(view.layout)
            check(layout.lineCount > 0 && layout.getLineEnd(layout.lineCount - 1) == view.text.length)
            check((0 until layout.lineCount).all { layout.getEllipsisCount(it) == 0 &&
                layout.getLineWidth(it) <= layout.width + 1 }) { "$tag label clipped" }
            check(layout.height <= view.height - view.compoundPaddingTop - view.compoundPaddingBottom + 1)
        }
        val height = export.bottom - toggle.top
        val image = Bitmap.createBitmap(width, height * 2, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(image)
            for ((index, on) in listOf(false, true).withIndex()) {
                if (on) toggle.performClick()
                check(toggle.isChecked == on && runtime.compatibilityReportingEnabled == on)
                check(context.getSharedPreferences("compatibility", Context.MODE_PRIVATE).getBoolean("report_enabled", false) == on)
                val report = runtime.compatibilityReport()
                check(report.lineSequence().any { it.startsWith("backend=") } && "eventRecording=$on" in report)
                toggle.jumpDrawablesToCurrentState()
                canvas.save()
                canvas.clipRect(0, index * height, width, (index + 1) * height)
                canvas.translate(0f, (index * height - toggle.top).toFloat())
                group.draw(canvas)
                canvas.restore()
            }
            File(directory, "$tag.png").outputStream().use {
                check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            image.recycle()
        }
        return "off/on, snapshot export, adjacent rows, complete labels; ${width}x${height}px per state"
    }
}
