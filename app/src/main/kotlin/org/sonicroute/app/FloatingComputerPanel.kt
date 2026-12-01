package org.sonicroute.app

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import org.sonicroute.core.AppCatalogEntry
import org.sonicroute.core.AppCatalogSnapshot
import org.sonicroute.core.LanServicePhase
import org.sonicroute.core.LanStopReason
import org.sonicroute.core.MediaPlayerSnapshot
import org.sonicroute.core.PcAudioOffer
import org.sonicroute.platform.LanServerState
import org.sonicroute.platform.LauncherCatalogState
import org.sonicroute.platform.R as PlatformR
import org.sonicroute.platform.SharedPlaybackState
import org.sonicroute.platform.SharedScreenState
import org.sonicroute.platform.SonicRouteRuntime
import org.sonicroute.platform.SonicRouteRuntimeSnapshot

internal class FloatingComputerPanel(
    private val context: Context,
    private val runtime: SonicRouteRuntime,
    private val open: (String) -> Unit,
    private val onFocusableChanged: (Boolean) -> Unit
) {
    private val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    val view: View get() = column
    private val names = PairedComputerNames(context)
    private val trust = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private var consents: ComputerConsentView? = null
    private val sharing = ComputerSharingRequests(context, runtime, names) { open("sharing:${it.localId}") }

    private val statusCard = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundResource(R.drawable.notice_panel)
        val padH = context.floatingDp(10)
        val padV = context.floatingDp(8)
        setPadding(padH, padV, padH, padV)
    }
    private val statusRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val identityColumn = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
    }
    private val titleRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val statusDot = View(context)
    private val titleText = TextView(context).apply {
        textSize = 13.5f
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        setTextColor(context.getColor(R.color.sonic_ink))
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
    }
    private val peerChevron = ImageView(context).apply {
        visibility = View.GONE
        scaleType = ImageView.ScaleType.CENTER_INSIDE
    }
    private val subtitleText = TextView(context).apply {
        textSize = 12f
        setTextColor(context.getColor(R.color.sonic_secondary))
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
        visibility = View.GONE
    }
    private val receiverToggle = context.rowButton(R.style.SonicRoute_ActionButton).apply {
        textSize = 12.5f
        isSingleLine = true
        minHeight = context.floatingDp(32)
        minimumHeight = context.floatingDp(32)
        minWidth = 0
        minimumWidth = 0
        setPadding(context.floatingDp(10), context.floatingDp(5), context.floatingDp(10), context.floatingDp(5))
        filterTouchesWhenObscured = true
    }

    private val peers = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
    }
    private val scopeBox = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
    }
    private val detail = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
    }
    private val footerDivider = context.floatingDivider(topDp = 4, bottomDp = 4)
    private val footerRow = context.rowButton().apply {
        setText(R.string.floating_manage_computers)
        textSize = 13.5f
        val h = context.floatingDp(36)
        minHeight = h
        minimumHeight = h
        setPadding(context.floatingDp(6), context.floatingDp(6), context.floatingDp(6), context.floatingDp(6))
        compoundDrawablePadding = context.floatingDp(8)
        val accent = context.themeColor(R.attr.sonicAccentColor)
        setCompoundDrawablesRelative(
            context.floatingIcon(R.drawable.ic_pc, 16, accent),
            null,
            context.floatingIcon(R.drawable.ic_next, 16, accent),
            null
        )
        setOnClickListener { open("computer") }
    }

    private var selectedPeer: String? = null
    private var peersExpanded = false
    private var previous: LanServerState? = null
    private var phase: LanServicePhase? = null
    private var stop: LanStopReason? = null
    private var enabled = false
    private var canPlay = false
    private var canShare = false
    private var playbackSharing: SharedPlaybackState? = null
    private var screenSharing: SharedScreenState? = null
    private var lastCatalogState: LauncherCatalogState? = null
    private var lastCatalog: AppCatalogSnapshot? = null
    private var lastPlayers: List<MediaPlayerSnapshot>? = null

    private var scopeIcons: InstalledAppIcons? = null
    private var inlineAppPicker: InlineScopeAppPicker? = null
    private var pickingAppGrantId: Long? = null

    init {
        val dotSize = context.floatingDp(7)
        titleRow.addView(statusDot, LinearLayout.LayoutParams(dotSize, dotSize).apply {
            marginEnd = context.floatingDp(6)
        })
        titleRow.addView(titleText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        titleRow.addView(peerChevron, LinearLayout.LayoutParams(context.floatingDp(16), context.floatingDp(16)).apply {
            marginStart = context.floatingDp(2)
        })
        identityColumn.addView(titleRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        identityColumn.addView(subtitleText, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.floatingDp(2)
        })
        statusRow.addView(identityColumn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        statusRow.addView(receiverToggle, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginStart = context.floatingDp(8)
        })
        statusCard.addView(statusRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        column.addView(trust)
        column.addView(sharing.view)
        column.addView(statusCard)
        column.addView(peers, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.floatingDp(6)
        })
        column.addView(scopeBox, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.floatingDp(6)
        })
        column.addView(detail, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.floatingDp(4)
        })
        column.addView(footerDivider)
        column.addView(footerRow)
    }

    fun render(snap: SonicRouteRuntimeSnapshot) {
        val lan = snap.lan
        if (consents == null && (lan.pendingPairing != null || lan.approvedNearbyPairing != null || lan.aliasBinding != null)) {
            val card = LayoutInflater.from(context).inflate(R.layout.route_pc_consents, trust, false)
            trust.addView(card)
            consents = ComputerConsentView(card, runtime) { open("computer") }
        }
        consents?.render(snap)
        sharing.render(snap)
        val pcm = canPlayPcAudio(snap)
        val share = snap.screenSharing == null && snap.playbackSharing == null && floatingPendingCount(snap) == 0
        val scopeNeedsCatalog = snap.playbackSharing?.needsAudioScope == true
        val catalogChanged = scopeNeedsCatalog && (lastCatalogState != snap.audio.catalogState ||
            lastCatalog !== snap.audio.appCatalog || lastPlayers != snap.media.players)
        if (previous === lan && phase == snap.lifecycle.phase && stop == snap.lifecycle.lastStopReason &&
            enabled == snap.lifecycle.lanEnabled && canPlay == pcm && canShare == share &&
            playbackSharing == snap.playbackSharing && screenSharing == snap.screenSharing && !catalogChanged) return
        previous = lan
        phase = snap.lifecycle.phase
        stop = snap.lifecycle.lastStopReason
        enabled = snap.lifecycle.lanEnabled
        canPlay = pcm
        canShare = share
        playbackSharing = snap.playbackSharing
        screenSharing = snap.screenSharing
        if (scopeNeedsCatalog) {
            lastCatalogState = snap.audio.catalogState
            lastCatalog = snap.audio.appCatalog
            lastPlayers = snap.media.players
        } else {
            lastCatalogState = null
            lastCatalog = null
            lastPlayers = null
        }
        renderBody(snap)
    }

    fun handleBack(): Boolean {
        if (pickingAppGrantId == null) return false
        exitAppPicker()
        renderBody(runtime.currentSnapshot())
        return true
    }

    private fun renderBody(snap: SonicRouteRuntimeSnapshot) {
        val lan = snap.lan
        val trusted = lan.trustedPeers
        val onlineList = lan.connectedPeers.distinctBy { it.fingerprintSha256 }
        val online = onlineList.mapTo(mutableSetOf()) { it.fingerprintSha256 }
        val pendingScope = snap.playbackSharing?.takeIf { it.needsAudioScope }
        if (pendingScope == null || pickingAppGrantId != pendingScope.grantId) {
            exitAppPicker()
        }
        if (pendingScope != null && trusted.any { it.fingerprintSha256 == pendingScope.peer }) {
            selectedPeer = pendingScope.peer
            peersExpanded = false
        } else {
            selectedPeer = selectedPeer?.takeIf { pin -> trusted.any { it.fingerprintSha256 == pin } }
                ?: onlineList.firstOrNull()?.fingerprintSha256
                ?: trusted.singleOrNull()?.fingerprintSha256
        }
        if (trusted.size <= 1) peersExpanded = false

        // When the inline searchable app list is open, devote the floating panel to search + list
        // without rebuilding the EditText so the keyboard and query stay uninterrupted.
        if (pendingScope != null && pickingAppGrantId == pendingScope.grantId) {
            statusCard.visibility = View.GONE
            peers.visibility = View.GONE
            detail.visibility = View.GONE
            footerDivider.visibility = View.GONE
            footerRow.visibility = View.GONE
            scopeBox.visibility = View.VISIBLE
            (scopeBox.layoutParams as LinearLayout.LayoutParams).topMargin = 0
            val choices = playbackScopeChoices(snap)
            val existing = inlineAppPicker
            if (existing != null && existing.grantId == pendingScope.grantId) {
                existing.update(choices)
            } else {
                scopeBox.removeAllViews()
                val icons = ensureScopeIcons()
                val picker = InlineScopeAppPicker(
                    context = context,
                    grantId = pendingScope.grantId,
                    initial = choices,
                    icons = icons,
                    onBack = {
                        exitAppPicker()
                        renderBody(runtime.currentSnapshot())
                    },
                    onCancel = {
                        exitAppPicker()
                        if (runtime.currentSnapshot().playbackSharing?.grantId == pendingScope.grantId) {
                            runtime.stopSharingPlayback()
                        }
                    },
                    onSelected = { app ->
                        exitAppPicker()
                        context.applyPlaybackScopeChoice(runtime, pendingScope.grantId, app)
                    }
                )
                inlineAppPicker = picker
                scopeBox.addView(picker.view)
                onFocusableChanged(true)
            }
            return
        }

        statusCard.visibility = View.VISIBLE
        footerDivider.visibility = View.VISIBLE
        footerRow.visibility = View.VISIBLE
        (scopeBox.layoutParams as LinearLayout.LayoutParams).topMargin = context.floatingDp(6)

        val accent = context.themeColor(R.attr.sonicAccentColor)
        val ink = context.getColor(R.color.sonic_ink)
        val secondary = context.getColor(R.color.sonic_secondary)
        val disabled = context.getColor(R.color.sonic_disabled)

        val pin = selectedPeer
        val peerOnline = pin != null && pin in online
        val sid = pin?.let { runtime.captureSessionForPeer(it) }
        val peerName = pin?.let { names.label(lan, it) }

        val dotColor = when {
            peerOnline -> accent
            enabled -> secondary
            else -> disabled
        }
        statusDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(dotColor)
        }

        if (peerOnline && peerName != null) {
            titleText.text = peerName
            val selection = lan.pcListening.selection
            val scoped = sid?.let { session -> selection?.takeIf { it.source.peer == pin && it.source.session == session } }
            val pb = snap.playbackSharing?.takeIf { it.peer == pin }
            val sc = snap.screenSharing?.takeIf { it.peer == pin }
            val activeText = when {
                pb != null -> playbackStatusText(snap, pb, peerName)
                scoped != null -> context.pcListeningDetail(scoped, peerName)
                sc != null -> context.getString(
                    if (sc.connected) PlatformR.string.notification_screen_sending
                    else PlatformR.string.notification_screen_waiting,
                    peerName
                )
                else -> context.getString(R.string.lan_peer_online)
            }
            subtitleText.text = activeText
            subtitleText.setTextColor(accent)
            subtitleText.visibility = View.VISIBLE
        } else {
            titleText.text = context.computerConnectionSummary(snap, onlineList, names)
            if (peerName != null) {
                subtitleText.text = context.getString(
                    R.string.floating_computer_state,
                    peerName,
                    context.getString(R.string.lan_peer_offline)
                )
                subtitleText.setTextColor(secondary)
                subtitleText.visibility = View.VISIBLE
            } else if (trusted.size > 1) {
                subtitleText.setText(R.string.floating_choose_computer)
                subtitleText.setTextColor(accent)
                subtitleText.visibility = View.VISIBLE
            } else {
                subtitleText.visibility = View.GONE
            }
        }

        if (trusted.size > 1 && pendingScope == null) {
            peerChevron.visibility = View.VISIBLE
            peerChevron.setImageDrawable(context.floatingIcon(if (peersExpanded) R.drawable.ic_down else R.drawable.ic_next, 14, secondary))
            identityColumn.setBackgroundResource(R.drawable.row_surface)
            identityColumn.isClickable = true
            identityColumn.setOnClickListener {
                peersExpanded = !peersExpanded
                renderBody(runtime.currentSnapshot())
            }
        } else {
            peerChevron.visibility = View.GONE
            identityColumn.background = null
            identityColumn.setOnClickListener(null)
            identityColumn.isClickable = false
        }

        receiverToggle.setText(if (enabled) R.string.action_lan_stop else R.string.action_lan_start)
        if (enabled) {
            receiverToggle.setBackgroundResource(R.drawable.home_quick_output_chip)
            val h = context.floatingDp(40)
            receiverToggle.minHeight = h
            receiverToggle.minimumHeight = h
            receiverToggle.setPadding(context.floatingDp(10), context.floatingDp(8), context.floatingDp(10), context.floatingDp(8))
            receiverToggle.setTextColor(ink)
        } else {
            receiverToggle.setBackgroundResource(R.drawable.primary_action)
            val h = context.floatingDp(32)
            receiverToggle.minHeight = h
            receiverToggle.minimumHeight = h
            receiverToggle.setPadding(context.floatingDp(12), context.floatingDp(6), context.floatingDp(12), context.floatingDp(6))
            receiverToggle.setTextColor(Color.WHITE)
        }
        receiverToggle.setOnClickListener {
            val current = runtime.currentSnapshot()
            if (current.lifecycle.lanEnabled) runtime.stopLanByUser()
            else runtime.startLanByUser(openPairing = false)
        }

        peers.removeAllViews()
        peers.visibility = if (peersExpanded && trusted.size > 1) View.VISIBLE else View.GONE
        if (peersExpanded && trusted.size > 1) {
            for (peer in trusted.sortedByDescending { it.fingerprintSha256 in online }) {
                val targetPin = peer.fingerprintSha256
                val isSelected = targetPin == selectedPeer
                val isOnline = targetPin in online
                peers.addView(context.rowButton().apply {
                    val stateLabel = context.getString(if (isOnline) R.string.lan_peer_online else R.string.lan_peer_offline)
                    text = context.getString(R.string.floating_computer_state, names.label(lan, targetPin), stateLabel)
                    textSize = 13f
                    val h = context.floatingDp(36)
                    minHeight = h
                    minimumHeight = h
                    setPadding(context.floatingDp(10), context.floatingDp(4), context.floatingDp(10), context.floatingDp(4))
                    this.isSelected = isSelected
                    isActivated = isSelected
                    setCompoundDrawablesRelative(
                        null, null,
                        if (isSelected) context.floatingIcon(R.drawable.ic_check, 15, accent) else null,
                        null
                    )
                    setOnClickListener {
                        selectedPeer = targetPin
                        peersExpanded = false
                        renderBody(runtime.currentSnapshot())
                    }
                })
            }
        }

        if (pendingScope != null) {
            renderInlineScopeChoices(snap, pendingScope)
            detail.removeAllViews()
            detail.visibility = View.GONE
            return
        }

        clearScopeBox()
        detail.removeAllViews()
        if (peersExpanded) {
            detail.visibility = View.GONE
            return
        }

        if (pin != null && pin in online) {
            if (sid == null) {
                detail.addView(hintLabel(R.string.pc_listen_multiple))
            } else {
                val selection = lan.pcListening.selection
                val scoped = selection?.takeIf { it.source.peer == pin && it.source.session == sid }
                val token = scoped?.request
                val source = availablePcAudioSources(lan.pcListening.sources).firstOrNull { it.peer == pin && it.session == sid }
                val audioHere = snap.playbackSharing?.takeIf { it.peer == pin }
                val screenHere = snap.screenSharing?.takeIf { it.peer == pin }

                val tiles = mutableListOf<Button>()
                var needsAuthHint = false
                if (token != null) {
                    tiles += tile(PlatformR.string.notification_pc_stop, R.drawable.ic_headphones, active = true) {
                        if (!runtime.stopPcAudio(sid, token)) changed()
                    }
                } else if (canPlay && selection?.request == null && source != null) {
                    tiles += tile(PlatformR.string.notification_pc_start, R.drawable.ic_headphones) {
                        if (!runtime.requestPcAudio(sid, pin)) changed()
                    }
                    needsAuthHint = source.offer == PcAudioOffer.NEEDS_AUTHORIZATION
                }

                if (audioHere != null) {
                    tiles += tile(PlatformR.string.notification_audio_stop, R.drawable.ic_music, active = true) {
                        runtime.stopSharingPlayback()
                    }
                } else if (canShare) {
                    tiles += tile(PlatformR.string.notification_audio_start, R.drawable.ic_music) { open("audio:$sid") }
                }

                if (screenHere != null) {
                    tiles += tile(PlatformR.string.notification_screen_stop, R.drawable.ic_screen, active = true) {
                        runtime.stopSharingScreen()
                    }
                } else if (canShare) {
                    tiles += tile(PlatformR.string.notification_screen_start, R.drawable.ic_screen) { open("screen:$sid") }
                }

                tiles += tile(R.string.floating_end_session, R.drawable.ic_clear, secondaryTone = true) {
                    runtime.disconnectPeerSession(pin, sid)
                }

                addTileGrid(tiles)
                if (needsAuthHint) detail.addView(hintLabel(R.string.pc_listen_permission))
            }
        } else if (enabled && trusted.isNotEmpty() && (lan.listening || lan.lastError != null)) {
            detail.addView(tile(R.string.floating_retry_connection, R.drawable.ic_pc) {
                runtime.retryReceiver()
                Toast.makeText(context, R.string.pc_reconnect_instructions, Toast.LENGTH_LONG).show()
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        detail.visibility = if (detail.childCount > 0) View.VISIBLE else View.GONE
    }

    private fun playbackStatusText(snap: SonicRouteRuntimeSnapshot, state: SharedPlaybackState, peerName: String): String {
        val app = state.app?.let { pkg -> snap.audio.appCatalog.entries.find { it.packageName == pkg }?.label ?: pkg }
        return when {
            state.needsAudioScope -> context.getString(R.string.capture_scope_action)
            !state.ready -> context.getString(R.string.capture_resolving)
            state.recording && state.silenced -> context.getString(R.string.capture_silenced, app ?: context.getString(R.string.capture_device))
            state.recording -> context.getString(PlatformR.string.notification_audio_sending, peerName)
            else -> context.getString(PlatformR.string.notification_audio_waiting, peerName)
        }
    }

    private fun renderInlineScopeChoices(snap: SonicRouteRuntimeSnapshot, state: SharedPlaybackState) {
        scopeBox.removeAllViews()
        scopeBox.visibility = View.VISIBLE
        val accent = context.themeColor(R.attr.sonicAccentColor)
        val ink = context.getColor(R.color.sonic_ink)
        val secondary = context.getColor(R.color.sonic_secondary)

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = context.floatingDp(14).toFloat()
                setColor(context.getColor(R.color.sonic_surface))
                setStroke(context.floatingDp(1), context.getColor(R.color.sonic_line))
            }
            val padH = context.floatingDp(10)
            val padV = context.floatingDp(8)
            setPadding(padH, padV, padH, padV)
        }
        card.addView(TextView(context).apply {
            setText(R.string.capture_scope_action)
            textSize = 13.5f
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            setTextColor(ink)
        })
        card.addView(TextView(context, null, 0, R.style.SonicRoute_RowDetail).apply {
            setText(when {
                !canChoosePlaybackScope(snap) -> R.string.app_catalog_loading
                Build.VERSION.SDK_INT < 34 -> R.string.capture_scope_choose
                else -> R.string.capture_scope_needed
            })
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.floatingDp(2)
                bottomMargin = context.floatingDp(4)
            }
        })

        fun scopeRow(label: String, iconRes: Int? = null, trailingRes: Int = 0, app: AppCatalogEntry? = null, click: () -> Unit) {
            card.addView(context.rowButton().apply {
                text = label
                textSize = 13f
                val h = context.floatingDp(40)
                minHeight = h
                minimumHeight = h
                setPadding(context.floatingDp(8), context.floatingDp(6), context.floatingDp(8), context.floatingDp(6))
                compoundDrawablePadding = context.floatingDp(8)
                setTextColor(ink)
                val endIcon = if (trailingRes != 0) context.floatingIcon(trailingRes, 15, accent) else null
                if (app != null) {
                    setCompoundDrawablesRelative(null, null, endIcon, null)
                    ensureScopeIcons().bind(this, app)
                } else {
                    val startIcon = iconRes?.let { context.floatingIcon(it, 16, accent) }
                    compoundDrawableTintList = ColorStateList.valueOf(accent)
                    setCompoundDrawablesRelative(startIcon, null, endIcon, null)
                }
                filterTouchesWhenObscured = true
                setOnClickListener { click() }
            })
        }

        if (canChoosePlaybackScope(snap)) {
            val choices = playbackScopeChoices(snap)
            val recent = playbackScopeRecentApps(snap, choices)
            for (app in recent) {
                scopeRow(context.getString(R.string.capture_one_app, app.label), app = app) {
                    context.applyPlaybackScopeChoice(runtime, state.grantId, app)
                }
            }
            if (snap.audio.catalogState == LauncherCatalogState.FAILED) {
                scopeRow(context.getString(R.string.capture_retry_apps), iconRes = R.drawable.ic_search) {
                    runtime.retryAppCatalogIfFailed()
                }
            }
            if (choices.isNotEmpty()) {
                scopeRow(context.getString(R.string.capture_other_app), iconRes = R.drawable.ic_search, trailingRes = R.drawable.ic_next) {
                    pickingAppGrantId = state.grantId
                    renderBody(runtime.currentSnapshot())
                }
            }
            scopeRow(context.getString(R.string.capture_device_action), iconRes = R.drawable.ic_music) {
                context.applyPlaybackScopeChoice(runtime, state.grantId, null)
            }
        }

        card.addView(context.rowButton(R.style.SonicRoute_ActionButton).apply {
            setText(android.R.string.cancel)
            textSize = 12.5f
            val h = context.floatingDp(36)
            minHeight = h
            minimumHeight = h
            minWidth = 0
            minimumWidth = 0
            setPadding(context.floatingDp(12), context.floatingDp(4), context.floatingDp(12), context.floatingDp(4))
            setTextColor(secondary)
            filterTouchesWhenObscured = true
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.END
                topMargin = context.floatingDp(2)
            }
            setOnClickListener {
                if (runtime.currentSnapshot().playbackSharing?.grantId == state.grantId) runtime.stopSharingPlayback()
            }
        })
        scopeBox.addView(card)
    }

    private fun ensureScopeIcons(): InstalledAppIcons =
        scopeIcons ?: InstalledAppIcons(context, iconSizeDp = 24).also { scopeIcons = it }

    private fun exitAppPicker() {
        val hadPicker = pickingAppGrantId != null || inlineAppPicker != null
        pickingAppGrantId = null
        inlineAppPicker?.close()
        inlineAppPicker = null
        if (hadPicker) onFocusableChanged(false)
    }

    private fun clearScopeBox() {
        exitAppPicker()
        scopeBox.removeAllViews()
        scopeBox.visibility = View.GONE
        scopeIcons?.close()
        scopeIcons = null
    }

    private fun addTileGrid(tiles: List<Button>) {
        val gap = context.floatingDp(6)
        var index = 0
        while (index < tiles.size) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val first = tiles[index]
            if (index + 1 < tiles.size) {
                val second = tiles[index + 1]
                row.addView(first, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                    marginEnd = gap / 2
                })
                row.addView(second, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                    marginStart = gap / 2
                })
                index += 2
            } else {
                row.addView(first, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                index += 1
            }
            detail.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
    }

    private fun tile(
        labelId: Int,
        iconId: Int,
        active: Boolean = false,
        secondaryTone: Boolean = false,
        click: () -> Unit
    ): Button = context.rowButton(R.style.SonicRoute_ActionButton).apply {
        val accent = context.themeColor(R.attr.sonicAccentColor)
        val ink = context.getColor(R.color.sonic_ink)
        val secondary = context.getColor(R.color.sonic_secondary)
        setText(labelId)
        textSize = 12.5f
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        val h = context.floatingDp(46)
        minHeight = h
        minimumHeight = h
        minWidth = 0
        minimumWidth = 0
        setPadding(context.floatingDp(10), context.floatingDp(8), context.floatingDp(10), context.floatingDp(8))
        compoundDrawablePadding = context.floatingDp(6)
        setBackgroundResource(R.drawable.home_quick_output_chip)
        isActivated = active
        isSelected = active
        val textColor = when {
            active -> accent
            secondaryTone -> secondary
            else -> ink
        }
        val iconColor = when {
            active -> accent
            secondaryTone -> secondary
            else -> accent
        }
        setTextColor(textColor)
        compoundDrawableTintList = ColorStateList.valueOf(iconColor)
        setCompoundDrawablesRelative(context.floatingIcon(iconId, 16, iconColor), null, null, null)
        filterTouchesWhenObscured = true
        setOnClickListener { click() }
    }

    private fun hintLabel(id: Int) = TextView(context, null, 0, R.style.SonicRoute_RowDetail).apply {
        setText(id)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.floatingDp(6)
        }
    }

    private fun changed() { Toast.makeText(context, R.string.pc_listen_changed, Toast.LENGTH_SHORT).show() }

    fun close() {
        clearScopeBox()
        column.removeAllViews()
    }
}

/** Reuses R.layout.installed_app_picker, route_app_option, matchingApps and InstalledAppIcons inside the floating panel. */
@SuppressLint("ClickableViewAccessibility")
private class InlineScopeAppPicker(
    private val context: Context,
    val grantId: Long,
    initial: List<AppCatalogEntry>,
    private val icons: InstalledAppIcons,
    private val onBack: () -> Unit,
    private val onCancel: () -> Unit,
    private val onSelected: (AppCatalogEntry) -> Unit
) {
    val view: LinearLayout = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val inflater = LayoutInflater.from(context)
    private val pickerRoot = inflater.inflate(R.layout.installed_app_picker, view, false)
    private val search = pickerRoot.findViewById<EditText>(R.id.app_picker_query)
    private val clear = pickerRoot.findViewById<View>(R.id.app_picker_clear)
    private val empty = pickerRoot.findViewById<TextView>(R.id.app_picker_empty)
    private val list = pickerRoot.findViewById<ListView>(R.id.app_picker_list)
    private val searchEndPadding = search.paddingEnd
    private var all = initial
    private var matches = initial
    private val adapter = object : BaseAdapter() {
        override fun getCount() = matches.size
        override fun getItem(position: Int) = matches[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, recycled: View?, parent: ViewGroup): View {
            val row = recycled as? TextView ?: (inflater.inflate(R.layout.route_app_option, parent, false) as TextView).apply {
                textSize = 13.5f
                val h = context.floatingDp(42)
                minHeight = h
                minimumHeight = h
                setPadding(context.floatingDp(6), context.floatingDp(5), context.floatingDp(6), context.floatingDp(5))
            }
            val app = getItem(position)
            row.text = context.appChoiceLabel(app)
            icons.bind(row, app)
            return row
        }
    }

    init {
        val accent = context.themeColor(R.attr.sonicAccentColor)
        val ink = context.getColor(R.color.sonic_ink)
        val secondary = context.getColor(R.color.sonic_secondary)

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val back = ImageButton(context).apply {
            setImageDrawable(context.floatingIcon(R.drawable.ic_back, 18, accent))
            setBackgroundResource(R.drawable.row_surface)
            contentDescription = context.getString(R.string.page_go_back)
            setOnClickListener { hideKeyboard(); onBack() }
        }
        header.addView(back, LinearLayout.LayoutParams(context.floatingDp(36), context.floatingDp(36)))
        header.addView(TextView(context).apply {
            setText(R.string.capture_other_app)
            textSize = 13.5f
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            setTextColor(ink)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = context.floatingDp(4)
        })
        header.addView(context.rowButton(R.style.SonicRoute_ActionButton).apply {
            setText(android.R.string.cancel)
            textSize = 12.5f
            val h = context.floatingDp(34)
            minHeight = h
            minimumHeight = h
            minWidth = 0
            minimumWidth = 0
            setPadding(context.floatingDp(8), context.floatingDp(4), context.floatingDp(8), context.floatingDp(4))
            setTextColor(secondary)
            setOnClickListener { hideKeyboard(); onCancel() }
        })
        view.addView(header)

        // Tighten inherited dialog margins inside the compact floating card.
        val bar = pickerRoot.findViewById<View>(R.id.app_picker_bar)
        (bar.layoutParams as ViewGroup.MarginLayoutParams).apply {
            marginStart = 0
            marginEnd = 0
            topMargin = context.floatingDp(4)
            bottomMargin = context.floatingDp(4)
        }
        search.textSize = 14f
        val searchH = context.floatingDp(40)
        search.minHeight = searchH
        search.minimumHeight = searchH
        clear.layoutParams = clear.layoutParams.apply {
            width = searchH
            height = searchH
        }
        empty.setPadding(context.floatingDp(6), context.floatingDp(10), context.floatingDp(6), context.floatingDp(10))
        list.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, context.floatingDp(196))
        list.setOnTouchListener { v, _ ->
            v.parent?.requestDisallowInterceptTouchEvent(true)
            false
        }

        list.adapter = adapter
        list.setOnItemClickListener { _, _, index, _ ->
            matches.getOrNull(index)?.let { app ->
                hideKeyboard()
                onSelected(app)
            }
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) { refresh(); list.setSelection(0) }
        })
        search.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_SEARCH) return@setOnEditorActionListener false
            hideKeyboard()
            true
        }
        clear.setOnClickListener { search.text.clear() }
        view.addView(pickerRoot)
        refresh()
    }

    fun update(entries: List<AppCatalogEntry>) {
        if (entries === all) return
        all = entries
        icons.invalidate()
        refresh()
    }

    private fun refresh() {
        val query = search.text.toString()
        matches = all.matchingApps(query)
        val hasQuery = query.isNotEmpty()
        clear.visibility = if (hasQuery) View.VISIBLE else View.GONE
        val endPadding = searchEndPadding + if (hasQuery) clear.layoutParams.width else 0
        if (search.paddingEnd != endPadding) search.setPaddingRelative(search.paddingStart, search.paddingTop, endPadding, search.paddingBottom)
        empty.visibility = if (matches.isEmpty()) View.VISIBLE else View.GONE
        list.visibility = if (matches.isEmpty()) View.GONE else View.VISIBLE
        adapter.notifyDataSetChanged()
    }

    private fun hideKeyboard() {
        context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(search.windowToken, 0)
    }

    fun close() {
        hideKeyboard()
    }
}
