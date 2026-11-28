package org.sonicroute.app.test

import android.app.Instrumentation
import android.media.AudioAttributes
import android.media.MediaMetadata
import android.media.MediaPlayer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import org.sonicroute.core.MediaPlayerSnapshot
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/** A muted, local WAV source. Only this session's transport callbacks can control it. */
internal class OwnedWavSession(private val instrument: Instrumentation) : AutoCloseable {
    private val context = instrument.targetContext
    private val marker = "SonicRoute-test-${UUID.randomUUID()}"
    private data class Track(val file: File, val title: String)
    private val tracks = mutableListOf<Track>()
    private var artist = ""
    private var player: MediaPlayer? = null
    private var mediaSession: MediaSession? = null
    private var closed = false
    var trackIndex = 0
        private set
    var plays = 0
        private set
    var pauses = 0
        private set
    val playing get() = player?.isPlaying == true
    val position get() = requireNotNull(player).currentPosition
    val duration get() = requireNotNull(player).duration

    fun owns(snapshot: MediaPlayerSnapshot) = snapshot.packageName == context.packageName &&
        snapshot.title == tracks.getOrNull(trackIndex)?.title && snapshot.artist == artist

    fun clearTrackText() = instrument.onMain {
        requireNotNull(mediaSession).setMetadata(MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_MEDIA_ID, "$marker-$trackIndex")
            .putLong(MediaMetadata.METADATA_KEY_DURATION, duration.toLong()).build())
    }

    fun prepare(startPlaying: Boolean = false, playlistLanguage: String? = null) {
        check(!closed && tracks.isEmpty())
        val titles = when (playlistLanguage) {
            null -> listOf(marker)
            "zh" -> listOf("初光", "蓝色时刻", "夜航")
            else -> listOf("First Light", "Blue Hour", "Night Flight")
        }
        if (playlistLanguage != null) {
            artist = if (playlistLanguage == "zh") "SonicRoute 音频实验室" else "SonicRoute Audio Lab"
            trackIndex = 1
        }
        titles.forEachIndexed { index, title ->
            val wav = File.createTempFile("srap-media-", ".wav", context.cacheDir)
            tracks.add(Track(wav, title))
            writeWav(wav, if (playlistLanguage == null) 1 else 8 + index * 2, 40 - index * 8)
        }
        val playback = MediaPlayer()
        player = playback
        fun loadTrack() {
            playback.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            playback.setDataSource(tracks[trackIndex].file.absolutePath)
            playback.setVolume(0f, 0f)
            playback.isLooping = true
            playback.prepare()
            check(playback.duration >= 950)
        }
        loadTrack()
        instrument.onMain {
            val session = MediaSession(context, marker)
            mediaSession = session
            fun publishTrack() {
                session.setMetadata(MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_MEDIA_ID, "$marker-$trackIndex")
                    .putString(MediaMetadata.METADATA_KEY_TITLE, tracks[trackIndex].title)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, playback.duration.toLong()).build())
            }
            fun readback() {
                val active = playback.isPlaying
                var actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE
                if (trackIndex > 0) actions = actions or PlaybackState.ACTION_SKIP_TO_PREVIOUS
                if (trackIndex < tracks.lastIndex) actions = actions or PlaybackState.ACTION_SKIP_TO_NEXT
                session.setPlaybackState(PlaybackState.Builder().setActions(actions)
                    .setState(if (active) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                        playback.currentPosition.toLong(), if (active) 1f else 0f).build())
            }
            fun move(by: Int) {
                if (closed || trackIndex + by !in tracks.indices) return
                val resume = playback.isPlaying
                trackIndex += by
                playback.reset()
                loadTrack()
                if (resume) playback.start()
                publishTrack()
                readback()
            }
            session.setCallback(object : MediaSession.Callback() {
                override fun onPlay() { if (!closed) { plays++; playback.start(); readback() } }
                override fun onPause() { if (!closed) { pauses++; playback.pause(); readback() } }
                override fun onSkipToNext() = move(1)
                override fun onSkipToPrevious() = move(-1)
            }, Handler(Looper.getMainLooper()))
            if (startPlaying) playback.start()
            publishTrack()
            readback()
            session.isActive = true
        }
    }

    private fun writeWav(target: File, seconds: Int, halfPeriod: Int) {
        val rate = 16000
        val dataBytes = 2 * rate * seconds
        val wav = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        fun tag(value: String) { wav.put(value.toByteArray(Charsets.US_ASCII)) }
        tag("RIFF"); wav.putInt(36 + dataBytes); tag("WAVE"); tag("fmt ")
        wav.putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        tag("data"); wav.putInt(dataBytes)
        repeat(rate * seconds) { sample -> wav.putShort(if (sample % (halfPeriod * 2) < halfPeriod) 512 else -512) }
        target.writeBytes(wav.array())
    }

    override fun close() {
        try {
            instrument.onMain {
                closed = true
                try { mediaSession?.let { it.isActive = false; it.setCallback(null); it.release() } }
                finally { player?.release() }
            }
        } finally {
            tracks.forEach { it.file.delete() }
            tracks.clear()
        }
    }
}
