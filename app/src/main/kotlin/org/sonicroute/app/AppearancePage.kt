package org.sonicroute.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.SpannableString
import android.text.Spanned
import android.text.style.TextAppearanceSpan
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckedTextView
import org.sonicroute.platform.AppAccent
import org.sonicroute.platform.AppAppearance
import org.sonicroute.platform.AppLanguage
import org.sonicroute.platform.AppTheme

private data class AccentOption(val value: AppAccent, val label: Int, val sample: Int, val overlay: Int)

private val accents = listOf(
    AccentOption(AppAccent.BLUE, R.string.accent_blue, R.color.sonic_accent, 0),
    AccentOption(AppAccent.CYAN, R.string.accent_cyan, R.color.sonic_cyan_accent, R.style.SonicPaletteCyan),
    AccentOption(AppAccent.TEAL, R.string.accent_teal, R.color.sonic_teal_accent, R.style.SonicPaletteTeal),
    AccentOption(AppAccent.VIOLET, R.string.accent_violet, R.color.sonic_violet_accent, R.style.SonicPaletteViolet),
    AccentOption(AppAccent.CLAY, R.string.accent_clay, R.color.sonic_clay_accent, R.style.SonicPaletteClay)
)

private fun selectedAccent(context: Context): AccentOption {
    val saved = AppAppearance.accent(context)
    return accents.first { it.value == saved }
}

internal fun Context.applyAccentTheme() {
    val overlay = selectedAccent(this).overlay
    if (overlay != 0) theme.applyStyle(overlay, true)
}

internal fun Context.themeColor(attribute: Int): Int {
    val result = TypedValue()
    check(theme.resolveAttribute(attribute, result, true))
    return if (result.resourceId == 0) result.data else getColor(result.resourceId)
}

internal class AppearancePage(private val activity: Activity, private val languageChanged: () -> Unit) {
    private val theme = activity.findViewById<Button>(R.id.appearance_theme)
    private val accent = activity.findViewById<Button>(R.id.appearance_accent)
    private var renderedAccent: AppAccent? = null
    private val language = activity.findViewById<Button>(R.id.appearance_language)
    private val languages get() = arrayOf(
        activity.getString(R.string.appearance_system),
        activity.getString(R.string.appearance_chinese),
        activity.getString(R.string.appearance_traditional_chinese),
        activity.getString(R.string.appearance_english),
        activity.getString(R.string.appearance_japanese),
        activity.getString(R.string.appearance_korean),
        activity.getString(R.string.appearance_german),
        activity.getString(R.string.appearance_french),
        activity.getString(R.string.appearance_spanish),
        activity.getString(R.string.appearance_russian)
    )
    private val themes get() = arrayOf(activity.getString(R.string.appearance_system), activity.getString(R.string.appearance_light),
        activity.getString(R.string.appearance_dark))
    init {
        accent.setOnClickListener { chooseAccent() }
        theme.setOnClickListener {
            val current = AppAppearance.theme(activity)
            choose(R.string.appearance_theme, themes, current.ordinal) { index ->
                AppAppearance.setTheme(activity, AppTheme.entries[index])
                activity.recreate()
            }
        }
        language.setOnClickListener {
            val current = AppAppearance.language(activity)
            choose(R.string.appearance_language, languages, current.ordinal) { index ->
                AppAppearance.setLanguage(activity, AppLanguage.entries[index])
                languageChanged()
                if (Build.VERSION.SDK_INT < 33) activity.recreate()
                else render()
            }
        }
        render()
    }
    fun render() {
        showCurrent(theme, R.string.appearance_theme, themes[AppAppearance.theme(activity).ordinal])
        val palette = selectedAccent(activity)
        if (renderedAccent != palette.value) {
            showCurrent(accent, R.string.appearance_accent, activity.getString(palette.label))
            accent.setCompoundDrawablesRelativeWithIntrinsicBounds(swatch(palette), null, activity.getDrawable(R.drawable.ic_next), null)
            renderedAccent = palette.value
        }
        showCurrent(language, R.string.appearance_language, languages[AppAppearance.language(activity).ordinal])
    }

    private fun showCurrent(button: Button, label: Int, value: String) {
        val text = activity.getString(R.string.appearance_value, activity.getString(label), value)
        if (button.text.toString() == text) return
        button.text = SpannableString(text).apply {
            val start = text.lastIndexOf(value)
            if (start >= 0) setSpan(TextAppearanceSpan(activity, R.style.SonicRoute_RowDetail),
                start, start + value.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    private fun choose(title: Int, values: Array<String>, current: Int, selected: (Int) -> Unit) {
        AlertDialog.Builder(activity).setTitle(title).setSingleChoiceItems(values, current) { dialog, index ->
            dialog.dismiss()
            if (index != current) selected(index)
        }.setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun swatch(option: AccentOption) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        val size = activity.resources.getDimensionPixelSize(R.dimen.accent_sample)
        setSize(size, size)
        setColor(activity.getColor(option.sample))
        setStroke((activity.resources.displayMetrics.density).toInt().coerceAtLeast(1), activity.getColor(R.color.sonic_line))
    }

    private fun chooseAccent() {
        val current = selectedAccent(activity)
        val builder = AlertDialog.Builder(activity)
        val names = accents.map { activity.getString(it.label) }
        val adapter = object : ArrayAdapter<String>(builder.context, android.R.layout.select_dialog_singlechoice, names) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = super.getView(position, convertView, parent) as CheckedTextView
                row.compoundDrawableTintList = null
                row.setCompoundDrawablesRelativeWithIntrinsicBounds(swatch(accents[position]), null, null, null)
                row.compoundDrawablePadding = activity.resources.getDimensionPixelSize(R.dimen.accent_sample_gap)
                return row
            }
        }
        builder.setTitle(R.string.appearance_accent).setSingleChoiceItems(adapter, accents.indexOf(current)) { dialog, index ->
            dialog.dismiss()
            val selection = accents[index].value
            if (selection != current.value) {
                AppAppearance.setAccent(activity, selection)
                activity.recreate()
            }
        }.setNegativeButton(android.R.string.cancel, null).show()
    }
}
