package org.sonicroute.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import org.sonicroute.core.AppCatalogEntry
import org.sonicroute.core.CaptureTargetSelection
import org.sonicroute.platform.LauncherCatalogState
import org.sonicroute.platform.SharedPlaybackState
import org.sonicroute.platform.SonicRouteRuntime
import org.sonicroute.platform.SonicRouteRuntimeSnapshot
import kotlin.math.roundToInt

/**
 * Self-tinted circular checkbox drawable (filled accent circle + white check when checked,
 * crisp hollow ring when unchecked). Immune to TextView.compoundDrawableTintList = null.
 */
internal fun Context.selectionCheckIcon(checked: Boolean, sizeDp: Int = 22): Drawable {
    val px = floatingDp(sizeDp).coerceAtLeast(1)
    if (!checked) {
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.TRANSPARENT)
            setStroke((resources.displayMetrics.density * 1.5f).roundToInt().coerceAtLeast(1), getColor(R.color.sonic_disabled))
            setSize(px, px)
            setBounds(0, 0, px, px)
        }
    }
    val circle = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(themeColor(R.attr.sonicAccentColor))
        setSize(px, px)
    }
    val check = getDrawable(R.drawable.ic_check)?.mutate()?.apply {
        setTint(Color.WHITE)
    }
    if (check == null) {
        circle.setBounds(0, 0, px, px)
        return circle
    }
    val inset = (px * 0.18f).roundToInt().coerceAtLeast(2)
    return LayerDrawable(arrayOf(circle, check)).apply {
        setLayerInset(1, inset, inset, inset, inset)
        setBounds(0, 0, px, px)
    }
}

internal fun Activity.createProjectionConsentIntent(): Intent {
    val manager = getSystemService(MediaProjectionManager::class.java)
    if (Build.VERSION.SDK_INT >= 34) {
        val direct = runCatching {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        }.getOrNull()
        if (direct != null) return direct
    }
    return manager.createScreenCaptureIntent()
}

@Suppress("DEPRECATION")
internal fun Context.projectionDisplaySize(): Pair<Int, Int> {
    val wm = getSystemService(WindowManager::class.java)
    if (Build.VERSION.SDK_INT >= 30 && wm != null) {
        val bounds = runCatching { wm.maximumWindowMetrics.bounds }.getOrNull()
        if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
            return bounds.width() to bounds.height()
        }
    }
    if (wm != null) {
        val metrics = DisplayMetrics()
        runCatching { wm.defaultDisplay.getRealMetrics(metrics) }
        if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
            return metrics.widthPixels to metrics.heightPixels
        }
    }
    val dm = resources.displayMetrics
    return dm.widthPixels.coerceAtLeast(720) to dm.heightPixels.coerceAtLeast(1280)
}

internal fun playbackScopeChoices(snap: SonicRouteRuntimeSnapshot): List<AppCatalogEntry> =
    snap.audio.appCatalog.entries.filter { !it.isSelf && it.uid % 100000 >= 10000 }

internal fun playbackTargetSummary(context: Context, snap: SonicRouteRuntimeSnapshot, state: SharedPlaybackState): String {
    if (state.deviceMedia || state.apps.isEmpty()) return context.getString(R.string.capture_device)
    val labels = state.apps.mapIndexed { idx, pkg ->
        state.appLabels.getOrNull(idx)?.takeIf { it.isNotBlank() }
            ?: snap.audio.appCatalog.entries.find { it.packageName == pkg }?.label
            ?: pkg
    }
    return if (labels.size == 1) labels.first() else "${labels.first()} +${labels.size - 1}"
}

/** Optional runtime audio-target switcher (All Audio or 1..N apps). Never auto-opened after consent. */
private class PlaybackTargetsDialog(
    private val activity: Activity,
    private val runtime: SonicRouteRuntime
) {
    private var dialog: AlertDialog? = null
    private var icons: InstalledAppIcons? = null
    private var all: List<AppCatalogEntry> = emptyList()
    private var matches: List<AppCatalogEntry> = emptyList()
    private var selectedPackages = LinkedHashSet<String>()
    private var adapter: BaseAdapter? = null
    private var searchView: EditText? = null
    private var clearView: View? = null
    private var emptyView: TextView? = null
    private var listView: ListView? = null
    private var deviceRow: Button? = null
    private var okButton: Button? = null
    private var lastCatalogState: LauncherCatalogState? = null
    private var dialogGrant: Long? = null

    fun sync(snap: SonicRouteRuntimeSnapshot) {
        val current = snap.playbackSharing
        if (dialog == null) return
        if (current == null || (dialogGrant != null && dialogGrant != current.grantId)) {
            dismiss()
            return
        }
        val choices = playbackScopeChoices(snap)
        if (choices !== all || lastCatalogState != snap.audio.catalogState) {
            all = choices
            lastCatalogState = snap.audio.catalogState
            icons?.invalidate()
            refreshList()
        }
    }

    fun show(snap: SonicRouteRuntimeSnapshot, state: SharedPlaybackState) {
        if (dialog != null) return
        runtime.setAppPickerOpen(this, true)
        dialogGrant = state.grantId
        selectedPackages = LinkedHashSet(if (state.deviceMedia) emptyList() else state.apps)
        all = playbackScopeChoices(snap)
        lastCatalogState = snap.audio.catalogState
        val iconLoader = InstalledAppIcons(activity)
        icons = iconLoader

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        val pad = activity.resources.getDimensionPixelSize(R.dimen.screen_padding)
        val innerPad = activity.floatingDp(10)
        val rowGap = activity.floatingDp(4)
        val accent = activity.themeColor(R.attr.sonicAccentColor)
        val deviceAction = activity.rowButton().apply {
            setText(R.string.capture_device_action)
            setBackgroundResource(R.drawable.row_surface)
            setPaddingRelative(innerPad, paddingTop, innerPad, paddingBottom)
            compoundDrawablePadding = activity.floatingDp(12)
            compoundDrawableTintList = null
            val hasApps = selectedPackages.isNotEmpty()
            isActivated = !hasApps
            isSelected = !hasApps
            setCompoundDrawablesRelative(
                activity.floatingIcon(R.drawable.ic_music, 20, accent),
                null,
                activity.selectionCheckIcon(!hasApps),
                null
            )
            setOnClickListener {
                if (!runtime.updatePlaybackTargets(CaptureTargetSelection.DEVICE_MEDIA)) {
                    Toast.makeText(activity, R.string.capture_refused, Toast.LENGTH_LONG).show()
                }
                dismiss()
            }
        }
        deviceRow = deviceAction
        container.addView(
            deviceAction,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = pad
                marginEnd = pad
                topMargin = activity.floatingDp(6)
            }
        )

        val pickerView = activity.layoutInflater.inflate(R.layout.installed_app_picker, container, false)
        val search = pickerView.findViewById<EditText>(R.id.app_picker_query)
        val clear = pickerView.findViewById<View>(R.id.app_picker_clear)
        val empty = pickerView.findViewById<TextView>(R.id.app_picker_empty)
        val list = pickerView.findViewById<ListView>(R.id.app_picker_list)
        list.isFastScrollEnabled = false
        list.isVerticalScrollBarEnabled = true
        list.scrollBarStyle = View.SCROLLBARS_OUTSIDE_OVERLAY
        list.setPaddingRelative(pad, 0, pad + activity.floatingDp(4), activity.floatingDp(6))
        list.clipToPadding = false
        list.divider = ColorDrawable(Color.TRANSPARENT)
        list.dividerHeight = rowGap
        val searchEndPadding = search.paddingEnd
        searchView = search
        clearView = clear
        emptyView = empty
        listView = list

        val listAdapter = object : BaseAdapter() {
            override fun getCount() = matches.size
            override fun getItem(position: Int) = matches[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, recycled: View?, parent: ViewGroup): View {
                val row = recycled as? TextView
                    ?: (activity.layoutInflater.inflate(R.layout.route_app_option, parent, false) as TextView).apply {
                        setBackgroundResource(R.drawable.row_surface)
                        setPaddingRelative(innerPad, paddingTop, innerPad, paddingBottom)
                    }
                val app = getItem(position)
                val checked = app.packageName in selectedPackages
                row.text = activity.appChoiceLabel(app)
                row.isActivated = checked
                row.isSelected = checked
                row.setCompoundDrawablesRelative(null, null, activity.selectionCheckIcon(checked), null)
                iconLoader.bind(row, app)
                return row
            }
        }
        adapter = listAdapter
        list.adapter = listAdapter
        list.setOnItemClickListener { _, _, index, _ ->
            val app = matches.getOrNull(index) ?: return@setOnItemClickListener
            if (!selectedPackages.remove(app.packageName)) {
                if (selectedPackages.size < CaptureTargetSelection.MAX_APPS) {
                    selectedPackages.add(app.packageName)
                }
            }
            updateOkState()
            listAdapter.notifyDataSetChanged()
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val hasQuery = !s.isNullOrEmpty()
                val endPadding = searchEndPadding + if (hasQuery) clear.layoutParams.width else 0
                if (search.paddingEnd != endPadding) {
                    search.setPaddingRelative(search.paddingStart, search.paddingTop, endPadding, search.paddingBottom)
                }
                refreshList()
            }
        })
        search.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_SEARCH) return@setOnEditorActionListener false
            activity.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(search.windowToken, 0)
            true
        }
        clear.setOnClickListener { search.text.clear() }
        container.addView(pickerView)

        val created = AlertDialog.Builder(activity)
            .setTitle(R.string.capture_scope_action)
            .setView(container)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val selection = if (selectedPackages.isEmpty()) {
                    CaptureTargetSelection.DEVICE_MEDIA
                } else {
                    CaptureTargetSelection.apps(selectedPackages.toList())
                }
                val applied = runtime.updatePlaybackTargets(selection)
                if (!applied) Toast.makeText(activity, R.string.capture_refused, Toast.LENGTH_LONG).show()
            }
            .create()
        created.setOnDismissListener {
            runtime.setAppPickerOpen(this, false)
            icons?.close()
            icons = null
            if (dialog === created) {
                dialog = null
                dialogGrant = null
                adapter = null
                searchView = null
                clearView = null
                emptyView = null
                listView = null
                deviceRow = null
                okButton = null
            }
        }
        dialog = created
        created.window?.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
        )
        created.window?.setGravity(Gravity.TOP or Gravity.CENTER_HORIZONTAL)
        refreshList()
        created.show()
        okButton = created.getButton(AlertDialog.BUTTON_POSITIVE)
        updateOkState()
    }

    private fun refreshList() {
        val query = searchView?.text?.toString().orEmpty()
        matches = all.matchingApps(query)
        clearView?.visibility = if (query.isNotEmpty()) View.VISIBLE else View.GONE
        emptyView?.setText(
            if (all.isEmpty() && lastCatalogState != LauncherCatalogState.READY) R.string.app_catalog_loading
            else R.string.route_search_empty
        )
        emptyView?.visibility = if (matches.isEmpty()) View.VISIBLE else View.GONE
        listView?.visibility = if (matches.isEmpty()) View.GONE else View.VISIBLE
        adapter?.notifyDataSetChanged()
    }

    private fun updateOkState() {
        val hasApps = selectedPackages.isNotEmpty()
        okButton?.isEnabled = true
        val accent = activity.themeColor(R.attr.sonicAccentColor)
        deviceRow?.apply {
            isActivated = !hasApps
            isSelected = !hasApps
            compoundDrawableTintList = null
            setCompoundDrawablesRelative(
                activity.floatingIcon(R.drawable.ic_music, 20, accent),
                null,
                activity.selectionCheckIcon(!hasApps),
                null
            )
        }
    }

    fun dismiss() {
        val old = dialog
        dialog = null
        dialogGrant = null
        old?.dismiss()
    }
}

internal class PlaybackSharingPage(
    private val page: Activity,
    private val runtime: SonicRouteRuntime,
    saved: Bundle?,
    private val peerNames: PairedComputerNames
) {
    private val button = page.findViewById<Button>(R.id.capture_playback)
    private val status = page.findViewById<TextView>(R.id.capture_playback_status)
    private val targetsButton = page.findViewById<Button>(R.id.capture_playback_targets)
    private val volume = CaptureSendVolumeControl(page.findViewById(R.id.capture_volume_row), runtime)
    private val targetsDialog = PlaybackTargetsDialog(page, runtime)
    private var peer = saved?.getString("capturePeer")
    private var session = saved?.getString("captureSession")
    private var reviewId = saved?.getString("captureReview")
    private var pendingTargets: CaptureTargetSelection? = restoreTargets(saved)
    private var peerPicker: AlertDialog? = null

    init {
        button.setOnClickListener {
            val snap = runtime.currentSnapshot()
            when {
                snap.playbackSharing != null -> runtime.stopSharingPlayback()
                session == null -> startFromButton(snap)
            }
        }
        targetsButton.setOnClickListener {
            val snap = runtime.currentSnapshot()
            val sharing = snap.playbackSharing ?: return@setOnClickListener
            targetsDialog.show(snap, sharing)
        }
    }

    private fun startFromButton(snap: SonicRouteRuntimeSnapshot) {
        val reusablePeer = snap.reusableProjectionPeer
        if (reusablePeer != null) {
            val sid = runtime.captureSessionForPeer(reusablePeer)
            if (sid != null) {
                request(reusablePeer, sid)
                return
            }
        }
        peerPicker = chooseProjectionPeer(
            page, runtime, snap, peerNames,
            R.string.capture_peer, R.string.capture_description,
            { pin, sid -> request(pin, sid) }
        )
    }

    fun render(snap: SonicRouteRuntimeSnapshot) {
        val sharing = snap.playbackSharing
        volume.render(sharing)
        targetsDialog.sync(snap)
        val detail = sharing?.let {
            val target = peerNames.label(snap.lan, sharing.peer)
            val sourceSummary = playbackTargetSummary(page, snap, it)
            when {
                !it.ready -> page.getString(R.string.capture_resolving)
                it.recording && it.silenced -> page.getString(R.string.capture_silenced, sourceSummary)
                it.recording -> page.getString(R.string.capture_active, sourceSummary, target)
                else -> page.getString(R.string.capture_waiting, sourceSummary, target)
            }
        }
        val available = snap.lan.connectedPeers.isNotEmpty() &&
            (snap.reusableProjectionPeer == null || snap.lan.connectedPeers.any { it.fingerprintSha256 == snap.reusableProjectionPeer })
        renderSharingAction(
            button, status, available, detail,
            R.string.capture_title, R.string.capture_stop, R.drawable.ic_music
        )
        targetsButton.visibility = if (sharing != null && sharing.ready) View.VISIBLE else View.GONE
    }

    fun request(pin: String, sid: String, review: String? = null, targets: CaptureTargetSelection? = null) {
        if (session != null) return
        dismissPicker()
        reviewId = review
        pendingTargets = targets
        if (!currentTarget(pin, sid)) { clear(); show(R.string.capture_expired); return }
        peer = pin
        session = sid
        if (page.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            activateOrProject()
        } else {
            page.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), RECORD)
        }
    }

    private fun activateOrProject() {
        val pin = peer
        val sid = session
        if (pin == null || sid == null || !currentTarget(pin, sid)) { clear(); show(R.string.capture_expired); return }
        if (runtime.hasReusableProjection(sid, pin)) {
            val reused = runtime.reusePlayback(sid, pin, pendingTargets)
            clear(granted = reused)
            if (!reused) show(R.string.capture_refused)
            return
        }
        runCatching {
            page.startActivityForResult(page.createProjectionConsentIntent(), PROJECT)
        }.onFailure { clear(); show(R.string.capture_refused) }
    }

    fun dismissPicker() {
        val old = peerPicker
        peerPicker = null
        old?.dismiss()
        targetsDialog.dismiss()
    }

    fun permissionResult(code: Int, granted: Boolean) {
        if (code == RECORD) {
            if (granted) activateOrProject() else { clear(); show(R.string.capture_permission) }
        }
    }

    fun activityResult(code: Int, result: Int, data: Intent?) {
        if (code != PROJECT) return
        val pin = peer
        val sid = session
        val requestedTargets = pendingTargets
        var granted = false
        try {
            if (result == Activity.RESULT_OK && data != null) {
                granted = pin != null && sid != null && currentTarget(pin, sid) &&
                    runtime.sharePlayback(requestedTargets, pin, sid, result, data)
                if (!granted) show(R.string.capture_refused)
            }
        } finally { clear(granted = granted) }
    }

    fun save(bundle: Bundle) {
        bundle.putString("capturePeer", peer)
        bundle.putString("captureSession", session)
        bundle.putString("captureReview", reviewId)
        val targets = pendingTargets
        if (targets != null) {
            bundle.putBoolean("captureTargetDevice", targets.deviceMedia)
            bundle.putStringArrayList("captureTargetApps", ArrayList(targets.appKeys))
        }
    }

    val pending get() = session != null

    private fun currentTarget(pin: String, sid: String) = runtime.captureSessionForPeer(pin) == sid &&
        reviewId?.let { runtime.canCompleteSharingReview(it, sid, pin, "audio") } != false

    private fun clear(granted: Boolean = false) {
        val finished = reviewId
        peer = null
        session = null
        reviewId = null
        pendingTargets = null
        runtime.finishSharingReview(finished, granted = granted)
    }

    private fun show(id: Int) { Toast.makeText(page, id, Toast.LENGTH_LONG).show() }

    private companion object {
        const val RECORD = 1401
        const val PROJECT = 1402

        fun restoreTargets(saved: Bundle?): CaptureTargetSelection? {
            if (saved == null || !saved.containsKey("captureTargetDevice")) return null
            if (saved.getBoolean("captureTargetDevice", true)) return CaptureTargetSelection.DEVICE_MEDIA
            val apps = saved.getStringArrayList("captureTargetApps")?.takeIf { it.isNotEmpty() } ?: return null
            return runCatching { CaptureTargetSelection.apps(apps) }.getOrNull()
        }
    }
}
