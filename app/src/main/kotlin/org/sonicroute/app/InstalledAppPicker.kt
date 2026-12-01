package org.sonicroute.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.InsetDrawable
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import org.sonicroute.core.AppCatalogEntry
import org.sonicroute.platform.catalogIconBitmap
import java.util.concurrent.Executors
import kotlin.math.roundToInt

internal fun List<AppCatalogEntry>.matchingApps(text: String): List<AppCatalogEntry> {
    val query = text.trim()
    return if (query.isEmpty()) this else filter {
        it.label.contains(query, ignoreCase = true) || it.packageName.contains(query, ignoreCase = true)
    }
}

/** Only visible rows ask PackageManager for an icon. A recycled row replaces its queued request. */
internal class InstalledAppIcons(context: Context, iconSizeDp: Int = 36) : AutoCloseable {
    private val packages = context.applicationContext.packageManager
    private val size = (iconSizeDp * context.resources.displayMetrics.density).roundToInt().coerceIn(1, 192)
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "SonicRoute-app-icons").apply { isDaemon = true } }
    private val pending = LinkedHashMap<TextView, AppCatalogEntry>()
    private val cache = object : LruCache<AppCatalogEntry, Bitmap>(2 * 1024 * 1024) {
        override fun sizeOf(key: AppCatalogEntry, value: Bitmap) = value.allocationByteCount
    }
    private var draining = false
    @Volatile private var closed = false
    @Volatile private var generation = 0L
    val revision get() = generation

    fun bind(row: TextView, app: AppCatalogEntry) {
        row.setTag(R.id.app_picker_list, app)
        val cached = cache.get(app)
        draw(row, cached)
        synchronized(pending) {
            pending.remove(row)
            if (cached != null || closed) return
            if (pending.size >= 64) pending.remove(pending.keys.first())
            pending[row] = app
            if (draining) return
            draining = true
            worker.execute(::drain)
        }
    }

    private fun drain() {
        while (true) {
            val (row, app, epoch) = synchronized(pending) {
                val first = pending.entries.firstOrNull()
                if (closed || first == null) { draining = false; return }
                val next = Triple(first.key, first.value, generation)
                pending.remove(first.key)
                next
            }
            val bitmap = cache.get(app) ?: catalogIconBitmap(packages, app, size) ?: continue
            main.post {
                if (!closed && epoch == generation) {
                    cache.put(app, bitmap)
                    if (row.getTag(R.id.app_picker_list) == app) draw(row, bitmap)
                }
            }
        }
    }

    private fun draw(row: TextView, bitmap: Bitmap?) {
        val icon = bitmap?.let { BitmapDrawable(row.resources, it) } ?: ColorDrawable(android.graphics.Color.TRANSPARENT)
        icon.setBounds(0, 0, size, size)
        row.compoundDrawableTintList = null
        row.compoundDrawablePadding = (12 * row.resources.displayMetrics.density).roundToInt()
        row.setCompoundDrawablesRelative(icon, null, row.compoundDrawablesRelative[2], null)
    }

    fun invalidate() { synchronized(pending) { generation++; pending.clear(); cache.evictAll() } }
    override fun close() { closed = true; invalidate(); worker.shutdownNow() }
}

internal class InstalledAppPicker(private val activity: Activity, title: Int, initial: List<AppCatalogEntry>,
    initialQuery: String = "", sharedIcons: InstalledAppIcons? = null, private val selected: (AppCatalogEntry) -> Unit,
    private val canceled: () -> Unit = {},
    private val dismissed: () -> Unit = {}) {
    private val view = activity.layoutInflater.inflate(R.layout.installed_app_picker, null)
    private val compact = activity.resources.configuration.let {
        it.orientation == Configuration.ORIENTATION_LANDSCAPE && it.screenHeightDp in 1..400
    }
    private val search = view.findViewById<EditText>(R.id.app_picker_query)
    private val clear = view.findViewById<View>(R.id.app_picker_clear)
    private val empty = view.findViewById<TextView>(R.id.app_picker_empty)
    private var emptyCatalogMessage = R.string.route_search_empty
    private val list = view.findViewById<ListView>(R.id.app_picker_list)
    private val searchEndPadding = search.paddingEnd
    private val icons = sharedIcons ?: InstalledAppIcons(activity)
    private var all = initial
    private var matches = initial.matchingApps(initialQuery)
    private val adapter = object : BaseAdapter() {
        override fun getCount() = matches.size
        override fun getItem(position: Int) = matches[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, recycled: View?, parent: ViewGroup): View {
            val row = recycled as? TextView ?: activity.layoutInflater.inflate(R.layout.route_app_option, parent, false) as TextView
            val app = getItem(position)
            row.text = activity.appChoiceLabel(app)
            icons.bind(row, app)
            return row
        }
    }
    val dialog: AlertDialog = AlertDialog.Builder(activity).setView(view).apply {
        if (!compact) {
            setTitle(title)
            setNegativeButton(android.R.string.cancel) { picker, _ -> picker.cancel() }
        }
    }.create()
    val query get() = search.text.toString()
    private var pendingPosition = 0
    val position get() = if (pendingPosition > 0) pendingPosition else list.firstVisiblePosition

    init {
        if (compact) {
            view.accessibilityPaneTitle = activity.getString(title)
            view.findViewById<View>(R.id.app_picker_cancel_inline).apply {
                visibility = View.VISIBLE
                setOnClickListener { dialog.cancel() }
            }
            val bar = view.findViewById<View>(R.id.app_picker_bar)
            (bar.layoutParams as ViewGroup.MarginLayoutParams).apply {
                topMargin = 0
                bottomMargin = 0
            }
        }
        search.setText(initialQuery)
        search.setSelection(search.length())
        list.adapter = adapter
        list.setOnItemClickListener { _, _, index, _ -> matches.getOrNull(index)?.let(::choose) }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) { pendingPosition = 0; refresh(); list.setSelection(0) }
        })
        search.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_SEARCH) return@setOnEditorActionListener false
            activity.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(search.windowToken, 0)
            true
        }
        clear.setOnClickListener { search.text.clear() }
        dialog.setOnCancelListener { canceled() }
        dialog.setOnDismissListener { if (sharedIcons == null) icons.close(); dismissed() }
        refresh()
    }

    private fun choose(app: AppCatalogEntry) {
        dialog.dismiss()
        selected(app)
    }

    private fun refresh() {
        matches = all.matchingApps(query)
        empty.setText(if (all.isEmpty()) emptyCatalogMessage else R.string.route_search_empty)
        val hasQuery = query.isNotEmpty()
        clear.visibility = if (hasQuery) View.VISIBLE else View.GONE
        val endPadding = searchEndPadding + if (hasQuery) clear.layoutParams.width else 0
        if (search.paddingEnd != endPadding) search.setPaddingRelative(search.paddingStart, search.paddingTop, endPadding, search.paddingBottom)
        empty.visibility = if (matches.isEmpty()) View.VISIBLE else View.GONE
        list.visibility = if (matches.isEmpty()) View.GONE else View.VISIBLE
        adapter.notifyDataSetChanged()
    }

    fun update(entries: List<AppCatalogEntry>, invalidateIcons: Boolean = true) {
        if (entries === all) return
        all = entries
        if (invalidateIcons) icons.invalidate()
        refresh()
        restorePosition()
    }

    fun setEmptyCatalogMessage(message: Int) {
        if (emptyCatalogMessage == message) return
        emptyCatalogMessage = message
        if (all.isEmpty()) empty.setText(message)
    }

    fun show(position: Int = 0) {
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        dialog.window?.setGravity(Gravity.TOP or Gravity.CENTER_HORIZONTAL)
        dialog.show()
        if (compact) dialog.window?.let { window ->
            val resources = activity.resources
            val density = resources.displayMetrics.density
            // Keep the search, a full app row and Cancel usable above a short landscape keyboard.
            (window.decorView.background as? InsetDrawable)?.drawable?.let(window::setBackgroundDrawable)
            val width = (resources.configuration.screenWidthDp.coerceAtMost(560) * density).roundToInt()
            window.setLayout(width - 2 * resources.getDimensionPixelSize(R.dimen.screen_padding), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        pendingPosition = position
        restorePosition()
    }

    private fun restorePosition() {
        if (pendingPosition <= 0 || matches.isEmpty()) return
        list.setSelection(pendingPosition.coerceAtMost(matches.lastIndex))
        pendingPosition = 0
    }
}
