package org.sonicroute.app

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.media.session.PlaybackState
import android.os.Build
import android.provider.Settings
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.sonicroute.core.MediaPlayerSnapshot
import org.sonicroute.core.OperationResult
import org.sonicroute.core.ProtocolError
import org.sonicroute.platform.LocalMediaState
import org.sonicroute.platform.MediaAccessService
import org.sonicroute.platform.SonicRouteRuntime
import java.util.concurrent.CompletableFuture

internal class MediaPlayersPage(private val activity: Activity, private val runtime: SonicRouteRuntime) {
    private val panel = activity.findViewById<View>(R.id.panel_audio)
    private val status = activity.findViewById<TextView>(R.id.media_status)
    private val access = activity.findViewById<Button>(R.id.media_access)
    private val rows = activity.findViewById<LinearLayout>(R.id.media_sessions)
    private val otherRows = activity.findViewById<LinearLayout>(R.id.media_other_sessions)
    private val cards = mutableMapOf<String, PlayerCard>()
    private val icons = mutableMapOf<String, CompletableFuture<Bitmap?>>()
    private var lastInput: LocalMediaState? = null
    private var lastEnabled: Boolean? = null

    init { access.setOnClickListener { openSettings() } }

    fun openSettings() {
        if (Build.VERSION.SDK_INT >= 30) {
            val detail = Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).putExtra(
                Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                ComponentName(activity, MediaAccessService::class.java).flattenToString())
            if (runCatching { activity.startActivity(detail) }.isSuccess) return
        }
        if (runCatching { activity.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }.isFailure) {
            Toast.makeText(activity, R.string.settings_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    fun render(current: LocalMediaState, enabled: Boolean) {
        val previous = lastInput
        val wasEnabled = lastEnabled
        if (current === previous && wasEnabled == enabled) return
        lastInput = current
        lastEnabled = enabled
        if (!enabled) {
            access.visibility = View.GONE
            status.visibility = View.GONE
            rows.visibility = View.GONE
            otherRows.visibility = View.GONE
            if (cards.isNotEmpty()) {
                for (card in cards.values) (card.view.parent as? ViewGroup)?.removeView(card.view)
                cards.clear()
            }
            icons.clear()
            return
        }
        if (wasEnabled == true && previous != null && current.accessGranted == previous.accessGranted &&
            current.unavailable == previous.unavailable && current.truncated == previous.truncated &&
            current.players.size == previous.players.size &&
            current.players.indices.all { current.players[it].sameCard(previous.players[it]) }) return

        val available = current.accessGranted && !current.unavailable
        val players = if (available) current.players.sortedByDescending { it.playing } else emptyList()
        access.visibility = if (available) View.GONE else View.VISIBLE
        status.visibility = if (players.isEmpty() || current.truncated) View.VISIBLE else View.GONE
        status.setText(when {
            !current.accessGranted -> R.string.audio_players_access
            current.unavailable -> R.string.media_unavailable
            current.truncated -> R.string.media_truncated
            else -> R.string.audio_players_empty
        })
        rows.visibility = if (players.isEmpty()) View.GONE else View.VISIBLE
        otherRows.visibility = if (players.size > 1) View.VISIBLE else View.GONE

        val activeKeys = players.mapTo(mutableSetOf()) { it.sessionKey }
        for (key in cards.keys - activeKeys) {
            val view = cards.remove(key)!!.view
            (view.parent as? ViewGroup)?.removeView(view)
        }
        icons.keys.retainAll(players.mapTo(mutableSetOf()) { it.packageName })
        players.forEachIndexed { index, player ->
            val container = if (index == 0) rows else otherRows
            val slot = if (index == 0) 0 else index - 1
            val card = cards.getOrPut(player.sessionKey) { PlayerCard(container) }
            if (container.getChildAt(slot) !== card.view) {
                (card.view.parent as? ViewGroup)?.removeView(card.view)
                container.addView(card.view, slot)
            }
            card.bind(player)
        }
    }

    private inner class PlayerCard(parent: ViewGroup) {
        val view: View = activity.layoutInflater.inflate(R.layout.media_player_card, parent, false)
        private val icon = view.findViewById<ImageView>(R.id.media_player_icon)
        private val title = view.findViewById<TextView>(R.id.media_player_title)
        private val artist = view.findViewById<TextView>(R.id.media_player_artist)
        private val controls = view.findViewById<View>(R.id.media_player_controls)
        private val previous = view.findViewById<ImageButton>(R.id.media_player_previous)
        private val toggle = view.findViewById<ImageButton>(R.id.media_player_toggle)
        private val next = view.findViewById<ImageButton>(R.id.media_player_next)
        private var player: MediaPlayerSnapshot? = null

        init {
            previous.setOnClickListener { player?.let { control(it.sessionKey, "previous") } }
            next.setOnClickListener { player?.let { control(it.sessionKey, "next") } }
            toggle.setOnClickListener { player?.let { control(it.sessionKey, if (it.playing) "pause" else "play") } }
        }

        fun bind(current: MediaPlayerSnapshot) {
            val old = player
            if (old != null && current.sameCard(old)) return
            player = current
            val app = current.appLabel.ifBlank { current.packageName }
            val track = current.title.ifBlank { app }
            title.text = track
            val sourceLabel = if (track == app) app else activity.getString(R.string.media_action_source, track, app)
            title.contentDescription = activity.getString(R.string.media_action_source, sourceLabel, activity.getString(stateLabel(current.state)))
            icon.tooltipText = app
            val status = when (current.state) {
                PlaybackState.STATE_NONE, PlaybackState.STATE_PAUSED, PlaybackState.STATE_PLAYING -> null
                else -> activity.getString(stateLabel(current.state))
            }
            artist.text = status ?: current.artist
            artist.visibility = if (artist.text.isEmpty()) View.GONE else View.VISIBLE
            if (old?.packageName != current.packageName) bindIcon(current)
            if (old?.playing != current.playing) {
                toggle.setImageResource(if (current.playing) R.drawable.ic_pause else R.drawable.ic_play)
            }
            val playOrPause = if (current.playing) PlaybackState.ACTION_PAUSE else PlaybackState.ACTION_PLAY
            fun bindAction(button: ImageButton, label: Int, flags: Long) {
                button.visibility = if (current.actions and flags != 0L) View.VISIBLE else View.GONE
                val text = activity.getString(label)
                button.contentDescription = activity.getString(R.string.media_action_source, text, app)
                button.tooltipText = text
            }
            bindAction(previous, R.string.media_previous, PlaybackState.ACTION_SKIP_TO_PREVIOUS)
            bindAction(toggle, if (current.playing) R.string.media_pause else R.string.media_play,
                playOrPause or PlaybackState.ACTION_PLAY_PAUSE)
            bindAction(next, R.string.media_next, PlaybackState.ACTION_SKIP_TO_NEXT)
            val hasControls = previous.visibility == View.VISIBLE || toggle.visibility == View.VISIBLE || next.visibility == View.VISIBLE
            controls.visibility = if (hasControls) View.VISIBLE else View.GONE
        }

        private fun bindIcon(current: MediaPlayerSnapshot) {
            icon.imageTintList = activity.getColorStateList(R.color.sonic_secondary)
            icon.setImageResource(R.drawable.ic_music)
            val packageName = current.packageName
            val future = icons.getOrPut(packageName) {
                val packages = activity.applicationContext.packageManager
                val size = activity.resources.getDimensionPixelSize(R.dimen.media_player_icon_size).coerceIn(1, 192)
                CompletableFuture.supplyAsync { appIcon(packages, packageName, size) }
            }
            future.thenAcceptAsync({ bitmap ->
                if (bitmap != null && cards[current.sessionKey] === this && player?.packageName == packageName) {
                    icon.imageTintList = null
                    icon.setImageBitmap(bitmap)
                }
            }, activity.mainExecutor)
        }
    }

    private fun control(key: String, action: String) {
        runtime.controlLocalMedia(key, action) { result ->
            if (result !is OperationResult.Failure || result.error == ProtocolError.CANCELED ||
                !panel.isShown || panel.windowVisibility != View.VISIBLE) return@controlLocalMedia
            val message = when (result.error) {
                ProtocolError.PERMISSION_LOST, ProtocolError.PERMISSION_REQUIRED -> R.string.audio_players_access
                ProtocolError.TARGET_UNAVAILABLE, ProtocolError.STALE_SESSION -> R.string.media_player_gone
                ProtocolError.BUSY -> R.string.media_action_busy
                ProtocolError.UNSUPPORTED -> R.string.media_action_gone
                else -> R.string.media_not_confirmed
            }
            Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
        }
    }
}

private fun MediaPlayerSnapshot.sameCard(other: MediaPlayerSnapshot) =
    sessionKey == other.sessionKey && packageName == other.packageName && appLabel == other.appLabel &&
        title == other.title && artist == other.artist && playing == other.playing && state == other.state && actions == other.actions

private fun stateLabel(state: Int) = when (state) {
    PlaybackState.STATE_PLAYING -> R.string.media_playing
    PlaybackState.STATE_PAUSED -> R.string.media_paused
    PlaybackState.STATE_STOPPED -> R.string.media_stopped
    PlaybackState.STATE_BUFFERING -> R.string.media_preparing
    PlaybackState.STATE_CONNECTING -> R.string.media_connecting
    PlaybackState.STATE_FAST_FORWARDING -> R.string.media_fast_forwarding
    PlaybackState.STATE_REWINDING -> R.string.media_rewinding
    PlaybackState.STATE_SKIPPING_TO_NEXT, PlaybackState.STATE_SKIPPING_TO_PREVIOUS,
    PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM -> R.string.media_changing_track
    PlaybackState.STATE_ERROR -> R.string.media_error
    else -> R.string.media_idle
}

private fun appIcon(packages: PackageManager, packageName: String, size: Int): Bitmap? = try {
    val drawable = packages.getApplicationIcon(packageName).mutate()
    Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also { bitmap ->
        drawable.setBounds(0, 0, size, size)
        drawable.draw(Canvas(bitmap))
    }
} catch (_: PackageManager.NameNotFoundException) {
    null
} catch (_: RuntimeException) {
    null
}

/** Keep transport targets together. Give the track its own line when it would lose its reading width. */
internal class MediaPlayerBody(context: Context, attrs: AttributeSet) : LinearLayout(context, attrs) {
    private val metadata by lazy { findViewById<View>(R.id.media_player_metadata) }
    private val controls by lazy { findViewById<LinearLayout>(R.id.media_player_controls) }
    private val title by lazy { findViewById<TextView>(R.id.media_player_title) }
    private val gap = resources.getDimensionPixelSize(R.dimen.media_player_column_gap)
    private val iconSpace = resources.getDimensionPixelSize(R.dimen.media_player_icon_size) +
        resources.getDimensionPixelSize(R.dimen.media_player_icon_gap)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val unspecified = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        if (controls.visibility == VISIBLE) controls.measure(unspecified, unspecified)
        val width = MeasureSpec.getSize(widthMeasureSpec) - paddingStart - paddingEnd
        val stack = controls.visibility == VISIBLE && width - controls.measuredWidth - gap - iconSpace < title.textSize * 5
        val direction = if (stack) VERTICAL else HORIZONTAL
        if (orientation != direction) {
            orientation = direction
            (metadata.layoutParams as LayoutParams).apply {
                this.width = if (stack) LayoutParams.MATCH_PARENT else 0
                weight = if (stack) 0f else 1f
            }
            (controls.layoutParams as LayoutParams).apply {
                gravity = if (stack) Gravity.END else Gravity.CENTER_VERTICAL
                marginStart = if (stack) 0 else gap
                topMargin = if (stack) gap else 0
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
