package org.sonicroute.app.test

import android.app.Activity
import android.app.Instrumentation
import android.content.res.Configuration
import android.graphics.Point
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.RadioGroup
import android.widget.TextView
import org.sonicroute.app.R
import org.sonicroute.platform.AppAppearance
import org.sonicroute.platform.SonicRouteRuntime

/** Drives the product's transport buttons for a muted WAV playlist owned by this test. */
internal class MediaSessionInterop(private val instrument: Instrumentation, private val evidence: String? = null) {
    private fun <T> ui(action: () -> T): T = instrument.onMain(action)

    private fun <T : Any> awaitValue(read: () -> T?): T {
        val end = SystemClock.elapsedRealtime() + 6000
        do {
            read()?.let { return it }
            SystemClock.sleep(70)
        } while (SystemClock.elapsedRealtime() < end)
        error("media_state_timeout")
    }

    private fun tap(page: Activity, label: Int, button: () -> View?) {
        val point = awaitValue {
            ui {
                val target = button() ?: return@ui null
                if (!page.hasWindowFocus() || !target.isShown || !target.isEnabled || !target.isClickable) return@ui null
                if (!target.isLaidOut || target.width == 0 || target.height == 0) return@ui null
                val minimum = page.resources.getDimensionPixelSize(R.dimen.touch_min_height)
                check(target.width >= minimum && target.height >= minimum) { "transport_touch_target_too_small" }
                check(target.contentDescription.toString().startsWith(page.getString(label) + " · "))
                val center = Point(target.width / 2, target.height / 2)
                val visible = Rect()
                if (!target.getLocalVisibleRect(visible) || !visible.contains(center.x, center.y)) {
                    target.requestRectangleOnScreen(Rect(0, 0, target.width, target.height), true)
                    return@ui null
                }
                val xy = IntArray(2)
                target.getLocationOnScreen(xy)
                Point(xy[0] + center.x, xy[1] + center.y)
            }
        }
        val down = SystemClock.uptimeMillis()
        for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, point.x.toFloat(), point.y.toFloat(), 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { instrument.sendPointerSync(event) } finally { event.recycle() }
        }
    }

    fun run() {
        val pages = InteropActivity(instrument)
        val context = instrument.targetContext
        val result = Bundle()
        var step = "host-launch"
        var code = Activity.RESULT_CANCELED
        val owned = OwnedWavSession(instrument)
        var restoreMediaShare: Pair<SonicRouteRuntime, Boolean>? = null
        try {
            val page = pages.launch()
            val gallery = evidence?.let { PhoneUiEvidence(instrument, it) }
            val runtime = ui {
                page.findViewById<RadioGroup>(R.id.navigation).check(R.id.nav_audio)
                SonicRouteRuntime.getInstance(context).also {
                    restoreMediaShare = it to it.publishedMediaEnabled
                    if (!it.publishedMediaEnabled) it.setPublishedMediaEnabled(true)
                    it.refreshForeground()
                }
            }
            step = "notification-access"
            check(ui { runtime.currentSnapshot().media.accessGranted })
            step = "wav-playlist"
            owned.prepare(playlistLanguage = page.resources.configuration.locales[0].language)
            fun own() = runtime.currentSnapshot().media.players.singleOrNull(owned::owns)
            val key = awaitValue { ui { own()?.sessionKey } }
            fun card(playing: Boolean) = if (own()?.sessionKey == key) mediaCard(page, runtime, owned, playing) else null
            fun frame(name: String, playing: Boolean) {
                if (gallery == null) return
                gallery.saveMediaCard(name, page) { card(playing) }
                val bounds = ui {
                    val view = requireNotNull(card(playing))
                    val xy = IntArray(2)
                    view.getLocationOnScreen(xy)
                    listOf(xy[0], xy[1], xy[0] + view.width, xy[1] + view.height).joinToString(",")
                }
                result.putString("${name}_screen_bounds", bounds)
            }
            fun observe(track: Int, playing: Boolean): View = awaitValue { ui {
                val view = card(playing) ?: return@ui null
                if (owned.trackIndex != track || own()?.durationMs != owned.duration.toLong()) return@ui null
                fun offers(id: Int) = view.findViewById<View>(id)?.let { it.isShown && it.isEnabled && it.isClickable } == true
                if (offers(R.id.media_player_previous) != (track > 0) ||
                    offers(R.id.media_player_next) != (track < 2) || !offers(R.id.media_player_toggle)) return@ui null
                view
            } }
            fun press(id: Int, label: Int, playing: Boolean) = tap(page, label) { card(playing)?.findViewById(id) }
            observe(1, false)
            step = "play-button"
            press(R.id.media_player_toggle, R.string.media_play, false)
            observe(1, true)
            val first = ui { owned.position }
            val moving = awaitValue {
                ui { owned.position.takeIf { it - first >= 500 && owned.playing && owned.plays == 1 } }
            }
            frame("owned-wav-playing", true)
            step = "previous-button"
            press(R.id.media_player_previous, R.string.media_previous, true)
            observe(0, true)
            step = "next-button"
            press(R.id.media_player_next, R.string.media_next, true)
            observe(1, true)
            press(R.id.media_player_next, R.string.media_next, true)
            observe(2, true)
            press(R.id.media_player_previous, R.string.media_previous, true)
            observe(1, true)
            step = "pause-button"
            press(R.id.media_player_toggle, R.string.media_pause, true)
            observe(1, false)
            val stopped = ui { owned.position }
            SystemClock.sleep(500)
            check(ui { owned.position == stopped && !owned.playing && owned.plays == 1 && owned.pauses == 1 })
            frame("owned-wav-paused", false)
            step = "missing-track-text"
            val before = observe(1, false)
            val source = ui { requireNotNull(own()).appLabel.ifBlank { context.packageName } }
            owned.clearTrackText()
            awaitValue { ui {
                val current = runtime.currentSnapshot().media.players.singleOrNull { it.packageName == context.packageName && it.sessionKey == key }
                val ready = current != null && current.title.isEmpty() && current.artist.isEmpty() && !current.playing &&
                    before.isAttachedToWindow && visibleLabels(before) == listOf(source)
                Unit.takeIf { ready }
            } }
            result.putString("media_session", "passed-owned-wav-play-pause")
            result.putString("transport", "touchscreen; playlist 2 -> 1 -> 2 -> 3 -> 2; both unavailable ends checked")
            result.putString("metadata", "track title and artist; no redundant source or status text; same session displays only its app name when track text is cleared")
            result.putString("playhead_ms", "$first -> $moving playing, $stopped -> $stopped paused")
            result.putString("app_language", page.resources.configuration.locales[0].toLanguageTag())
            result.putString("accent", AppAppearance.accent(page).name)
            result.putString("nav_ink", Integer.toHexString(ui { page.findViewById<TextView>(R.id.nav_audio).currentTextColor }))
            result.putFloat("font_scale", page.resources.configuration.fontScale)
            result.putBoolean("dark", page.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES)
            code = Activity.RESULT_OK
        } catch (e: Exception) {
            result.putString("media_session", "failed-$step-${e.javaClass.simpleName}")
        } finally {
            restoreMediaShare?.let { (rt, original) -> runCatching { ui { rt.setPublishedMediaEnabled(original) } } }
            owned.close()
            pages.close()
            instrument.finish(code, result)
        }
    }
}

private fun visibleLabels(view: View): List<String> {
    if (!view.isShown) return emptyList()
    if (view is TextView) return listOf(view.text.toString()).filter { it.isNotBlank() }
    if (view is ViewGroup) return (0 until view.childCount).flatMap { visibleLabels(view.getChildAt(it)) }
    return emptyList()
}

internal fun mediaCard(page: Activity, runtime: SonicRouteRuntime, owned: OwnedWavSession, playing: Boolean): View? {
    val player = runtime.currentSnapshot().media.players.singleOrNull(owned::owns) ?: return null
    if (owned.playing != playing || player.playing != playing) return null
    val state = page.getString(if (playing) R.string.media_playing else R.string.media_paused)
    val source = player.appLabel.ifBlank { player.packageName }
    val action = page.getString(if (playing) R.string.media_pause else R.string.media_play) + " · " + source
    for (id in listOf(R.id.media_sessions, R.id.media_other_sessions)) {
        val rows = page.findViewById<ViewGroup>(id)
        if (!rows.isShown) continue
        for (index in 0 until rows.childCount) {
            val card = rows.getChildAt(index)
            if (card.id != R.id.media_player_card || !card.isShown) continue
            fun text(id: Int) = card.findViewById<TextView>(id)?.takeIf { it.isShown }?.text?.toString()
            if (text(R.id.media_player_title) != player.title || text(R.id.media_player_artist).orEmpty() != player.artist) continue
            val labels = visibleLabels(card)
            if (state in labels || source in labels && source != player.title && source != player.artist) continue
            val toggle = card.findViewById<View>(R.id.media_player_toggle)
            if (toggle?.isShown == true && toggle.contentDescription == action) return card
        }
    }
    return null
}
