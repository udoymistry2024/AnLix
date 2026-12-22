package com.anlix.shell.ui.media

import android.content.pm.ActivityInfo
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.anlix.shell.R
import com.anlix.shell.files.MediaSupport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Full-screen music / video player page for the File Manager.
 *
 * The player lives in this activity only. AnLix is a developer app, not a
 * media player, so there is deliberately NO background playback: pressing
 * back (or the top-bar back arrow) stops and releases the player, and
 * hiding the page (home, app switch, screen off) pauses it. No service,
 * no notification. Rotation/fullscreen are config changes this activity
 * handles itself, so playback continues across them. The playlist is the
 * other audio/video files of the same folder.
 */
class MediaPlayerActivity : AppCompatActivity() {

    private var player: ExoPlayer? = null
    private var paths: List<String> = emptyList()
    private var startIndex: Int = 0
    private var isVideo: Boolean = false
    private var landscape: Boolean = false

    private lateinit var titleView: TextView
    private lateinit var subtitleView: TextView
    private var playerView: PlayerView? = null
    private var artworkView: ImageView? = null
    private var playButton: ImageButton? = null
    private var seekBar: SeekBar? = null
    private var positionView: TextView? = null
    private var durationView: TextView? = null
    private var seeking = false

    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            updateProgress()
            handler.postDelayed(this, 500)
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            playButton?.setImageResource(
                if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play
            )
            playButton?.contentDescription = if (isPlaying) "Pause" else "Play"
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            updateNowPlaying()
        }

        override fun onPlaybackStateChanged(state: Int) {
            updateNowPlaying()
            updateProgress()
        }

        override fun onPlayerError(error: PlaybackException) {
            val name = player?.currentMediaItem?.mediaMetadata?.title ?: "This file"
            toast(
                "Could not play \"$name\". Its codec may not be supported " +
                    "on this phone, or the file is damaged."
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        paths = intent.getStringArrayListExtra(MediaIntents.EXTRA_PATHS) ?: emptyList()
        startIndex = intent.getIntExtra(MediaIntents.EXTRA_INDEX, 0)
        isVideo = intent.getStringExtra(MediaIntents.EXTRA_KIND) == MediaIntents.KIND_VIDEO
        if (isVideo) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        setContentView(if (isVideo) buildVideoUi() else buildAudioUi())
        player = ExoPlayer.Builder(this)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                /* handleAudioFocus = */ true
            )
            .setHandleAudioBecomingNoisy(true)
            .build()
            .also { exo ->
                exo.addListener(playerListener)
                playerView?.player = exo
            }
        if (paths.isNotEmpty()) startPlaylist()
        handler.post(ticker)
    }

    // ── UI ────────────────────────────────────────────────────────────────

    private fun topBar(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        bar.addView(iconButton(R.drawable.ic_arrow_back, "Back", 48) { finish() })
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        titleView = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.WHITE)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        }
        subtitleView = TextView(this).apply {
            textSize = 12f
            setTextColor(0xFFB0BEC5.toInt())
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        titles.addView(titleView)
        titles.addView(subtitleView)
        bar.addView(titles)
        if (isVideo) {
            bar.addView(iconButton(R.drawable.ic_fullscreen, "Fullscreen", 48) {
                landscape = !landscape
                requestedOrientation = if (landscape) {
                    ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                } else {
                    ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                }
            })
        }
        return bar
    }

    private fun buildVideoUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }
        val bar = topBar()
        root.addView(bar)
        playerView = PlayerView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
            useController = true
        }
        root.addView(playerView)
        applyTopInsets(root, bar)
        return root
    }

    private fun buildAudioUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(
                ContextCompat.getColor(this@MediaPlayerActivity, R.color.terminal_bg)
            )
        }
        val bar = topBar()
        root.addView(bar)

        val artFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
            setPadding(dp(32), dp(16), dp(32), dp(16))
        }
        artworkView = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageResource(R.drawable.ic_file_media)
            contentDescription = "Album art"
        }
        artFrame.addView(artworkView)
        root.addView(artFrame)

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(28))
        }
        seekBar = SeekBar(this).apply {
            max = 1000
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    bar: SeekBar, progress: Int, fromUser: Boolean
                ) {
                    if (fromUser) {
                        val duration = player?.duration ?: 0
                        if (duration > 0) {
                            positionView?.text =
                                MediaSupport.formatPlaybackTime(duration * progress / 1000)
                        }
                    }
                }

                override fun onStartTrackingTouch(bar: SeekBar) {
                    seeking = true
                }

                override fun onStopTrackingTouch(bar: SeekBar) {
                    seeking = false
                    val duration = player?.duration ?: 0
                    if (duration > 0) {
                        player?.seekTo(duration * bar.progress / 1000)
                    }
                }
            })
        }
        controls.addView(seekBar)

        val times = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        positionView = TextView(this).apply {
            text = "0:00"
            textSize = 12.5f
            setTextColor(0xFFB0BEC5.toInt())
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        durationView = TextView(this).apply {
            text = "0:00"
            textSize = 12.5f
            setTextColor(0xFFB0BEC5.toInt())
        }
        times.addView(positionView)
        times.addView(durationView)
        controls.addView(times)

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, 0)
        }
        buttons.addView(iconButton(R.drawable.ic_skip_previous, "Previous", 64) {
            player?.seekToPreviousMediaItem()
        })
        playButton = iconButton(R.drawable.ic_play, "Play", 80) {
            player?.let { if (it.isPlaying) it.pause() else it.play() }
        }
        buttons.addView(playButton)
        buttons.addView(iconButton(R.drawable.ic_skip_next, "Next", 64) {
            player?.seekToNextMediaItem()
        })
        controls.addView(buttons)
        root.addView(controls)

        applyTopInsets(root, bar)
        return root
    }

    private fun applyTopInsets(root: View, bar: View) {
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            bar.setPadding(dp(4), bars.top + dp(4), dp(4), dp(4))
            root.setPadding(0, 0, 0, bars.bottom)
            insets
        }
    }

    private fun iconButton(
        iconRes: Int,
        description: String,
        sizeDp: Int,
        action: () -> Unit
    ) = ImageButton(this).apply {
        setImageResource(iconRes)
        setColorFilter(Color.WHITE)
        contentDescription = description
        background = null
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
        val pad = dp(sizeDp / 4)
        setPadding(pad, pad, pad, pad)
        setOnClickListener { action() }
    }

    // ── Playback ──────────────────────────────────────────────────────────

    private fun startPlaylist() {
        val exo = player ?: return
        lifecycleScope.launch {
            val items = withContext(Dispatchers.IO) {
                paths.map { path -> mediaItemFor(File(path)) }
            }
            // The user may have pressed back while metadata was read; the
            // player is released by then and nothing must start playing.
            if (isFinishing || isDestroyed || player !== exo) return@launch
            exo.setMediaItems(
                items,
                startIndex.coerceIn(0, maxOf(0, items.size - 1)),
                0L
            )
            exo.prepare()
            exo.play()
            updateNowPlaying()
        }
    }

    /** MediaItem with title/artist/album art read from the file's tags. */
    private fun mediaItemFor(file: File): MediaItem {
        var title = file.name
        var artist: String? = null
        var artwork: ByteArray? = null
        runCatching {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.absolutePath)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                    ?.takeIf { it.isNotBlank() }?.let { title = it }
                artist = retriever
                    .extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                    ?.takeIf { it.isNotBlank() }
                artwork = retriever.embeddedPicture
            } finally {
                runCatching { retriever.release() }
            }
        }
        val metadata = MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(artist)
            .apply {
                artwork?.let {
                    setArtworkData(it, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                }
            }
            .build()
        return MediaItem.Builder()
            .setUri(Uri.fromFile(file))
            .setMediaId(file.absolutePath)
            .setMediaMetadata(metadata)
            .build()
    }

    private fun updateNowPlaying() {
        val item = player?.currentMediaItem ?: return
        val metadata = item.mediaMetadata
        titleView.text = metadata.title ?: File(item.mediaId).name
        val count = player?.mediaItemCount ?: 0
        val position = (player?.currentMediaItemIndex ?: 0) + 1
        subtitleView.text = listOfNotNull(
            metadata.artist?.toString(),
            if (count > 1) "$position / $count" else null
        ).joinToString(" · ")
        val artwork = metadata.artworkData
        if (artwork != null && artworkView != null) {
            val bitmap = BitmapFactory.decodeByteArray(artwork, 0, artwork.size)
            if (bitmap != null) artworkView?.setImageBitmap(bitmap)
            else artworkView?.setImageResource(R.drawable.ic_file_media)
        } else {
            artworkView?.setImageResource(R.drawable.ic_file_media)
        }
    }

    private fun updateProgress() {
        val exo = player ?: return
        if (seeking) return
        val duration = exo.duration
        val position = exo.currentPosition
        positionView?.text = MediaSupport.formatPlaybackTime(position)
        durationView?.text =
            if (duration > 0) MediaSupport.formatPlaybackTime(duration) else "0:00"
        if (duration > 0) {
            seekBar?.progress = (position * 1000 / duration).toInt().coerceIn(0, 1000)
        }
    }

    override fun onStop() {
        super.onStop()
        // No background playback, ever: back/exit stops and releases,
        // hiding the page (home, app switch, screen off) pauses.
        when (MediaSupport.playbackActionOnStop(isFinishing)) {
            MediaSupport.PlaybackStopAction.STOP_AND_RELEASE -> releasePlayer()
            MediaSupport.PlaybackStopAction.PAUSE -> player?.pause()
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        releasePlayer()
        super.onDestroy()
    }

    private fun releasePlayer() {
        val exo = player ?: return
        player = null
        handler.removeCallbacks(ticker)
        exo.removeListener(playerListener)
        playerView?.player = null
        exo.stop()
        exo.clearMediaItems()
        exo.release()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }
}
