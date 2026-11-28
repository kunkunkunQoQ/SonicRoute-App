package org.sonicroute.app

import android.os.Build
import android.view.View
import android.widget.SeekBar
import android.widget.TextView

/** A drag belongs to one playback session. Between gestures, display the last acknowledged gain. */
internal class ConfirmedVolumeSlider<Owner : Any>(
    private val line: View,
    private val slider: SeekBar,
    private val value: TextView,
    private val onChange: (Owner, Int) -> Unit
) : SeekBar.OnSeekBarChangeListener {
    private var owner: Owner? = null
    private var dragOwner: Owner? = null
    private var touching = false
    private var confirmed: Int? = null
    private var requested: Int? = null
    private var pending = false

    init { slider.setOnSeekBarChangeListener(this) }

    fun bind(owner: Owner?, label: String, confirmedPercent: Int?, requestedPercent: Int? = null, pending: Boolean = false) {
        if (this.owner != owner) dragOwner = null
        this.owner = owner
        line.visibility = if (owner == null) View.GONE else View.VISIBLE
        if (owner == null) return
        confirmed = confirmedPercent
        requested = requestedPercent
        this.pending = pending || confirmed == null
        if (slider.contentDescription != label) slider.contentDescription = label
        if (Build.VERSION.SDK_INT >= 30) {
            val description = if (this.pending) line.context.getString(R.string.home_quick_setting_volume) else null
            if (slider.stateDescription != description) slider.stateDescription = description
        }
        if (dragOwner == null) showConfirmed()
    }

    private fun percent(number: Int): String = line.context.getString(R.string.volume_percent, number)

    private fun showConfirmed() {
        if (owner == null) return
        val displayed = confirmed ?: requested
        if (slider.progress != (displayed ?: 0)) slider.progress = displayed ?: 0
        val text = when {
            displayed == null -> "…"
            pending -> line.context.getString(R.string.home_quick_pending_percent, percent(displayed))
            else -> percent(displayed)
        }
        if (value.text.toString() != text) value.text = text
    }

    override fun onStartTrackingTouch(seekBar: SeekBar) {
        touching = true
        dragOwner = owner
    }

    override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
        val current = owner ?: return
        if (!fromUser || !line.isShown || touching && dragOwner != current) return
        if (touching) value.text = percent(progress)
        onChange(current, progress)
        if (!touching) showConfirmed()
    }

    override fun onStopTrackingTouch(seekBar: SeekBar) {
        touching = false
        dragOwner = null
        showConfirmed()
    }
}
