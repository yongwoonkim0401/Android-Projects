package com.steadyplayer.app

import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Bundle
import android.os.HandlerThread
import android.os.Process
import android.provider.OpenableColumns
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.steadyplayer.app.databinding.ActivityVideoBinding

/**
 * Simple full-screen video player. Opening it takes audio focus, so background music pauses
 * automatically and resumes control from the notification afterwards.
 */
class VideoActivity : AppCompatActivity() {

    private lateinit var b: ActivityVideoBinding
    private var player: ExoPlayer? = null
    private var playbackThread: HandlerThread? = null

    private var uri: Uri? = null
    private var resumePosition = 0L
    private var resumePlayWhenReady = true
    private var orientationLocked = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityVideoBinding.inflate(layoutInflater)
        setContentView(b.root)

        uri = intent.data
        if (uri == null) {
            finish()
            return
        }
        b.videoTitle.text = intent.getStringExtra(EXTRA_TITLE) ?: queryDisplayName(uri!!) ?: uri!!.lastPathSegment

        savedInstanceState?.let {
            resumePosition = it.getLong(KEY_POS, 0L)
            resumePlayWhenReady = it.getBoolean(KEY_PWR, true)
        }

        b.playerView.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility ->
            b.videoTitle.visibility = visibility
            if (visibility == View.VISIBLE) showSystemBars() else hideSystemBars()
        })
        hideSystemBars()
    }

    override fun onStart() {
        super.onStart()
        initPlayer()
    }

    override fun onStop() {
        releasePlayer()
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        player?.let {
            resumePosition = it.currentPosition
            resumePlayWhenReady = it.playWhenReady
        }
        outState.putLong(KEY_POS, resumePosition)
        outState.putBoolean(KEY_PWR, resumePlayWhenReady)
    }

    private fun initPlayer() {
        val u = uri ?: return
        if (player != null) return
        val thread = HandlerThread("SteadyVideo", Process.THREAD_PRIORITY_AUDIO).apply { start() }
        playbackThread = thread
        val p = PlayerFactory.buildVideoPlayer(this, thread.looper)
        p.addListener(object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) = lockOrientationFor(videoSize)

            // Keep the screen on only while the video is actually playing; paused, it may time out.
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                b.playerView.keepScreenOn = isPlaying
            }
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED) b.playerView.showController()
            }
            override fun onPlayerError(error: PlaybackException) {
                b.videoTitle.visibility = View.VISIBLE
                b.videoTitle.text = getString(R.string.app_name) + ": " + error.errorCodeName
            }
        })
        p.setMediaItem(MediaItem.fromUri(u))
        p.seekTo(resumePosition)
        p.playWhenReady = resumePlayWhenReady
        p.prepare()
        b.playerView.player = p
        player = p
    }

    private fun releasePlayer() {
        player?.let {
            resumePosition = it.currentPosition
            resumePlayWhenReady = it.playWhenReady
            b.playerView.player = null
            b.playerView.keepScreenOn = false
            it.release()
        }
        player = null
        playbackThread?.quitSafely()
        playbackThread = null
    }

    /** Landscape video -> landscape screen, portrait video -> portrait. Done once per open. */
    private fun lockOrientationFor(size: VideoSize) {
        if (orientationLocked || size.width == 0 || size.height == 0) return
        orientationLocked = true
        val w = size.width * size.pixelWidthHeightRatio
        val h = size.height.toFloat()
        // unappliedRotationDegrees: some phone recordings are stored sideways with a rotation flag.
        val rotated = size.unappliedRotationDegrees % 180 != 0
        val landscape = if (rotated) h > w else w > h
        requestedOrientation = if (landscape) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        }
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun showSystemBars() {
        WindowInsetsControllerCompat(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
    }

    private fun queryDisplayName(u: Uri): String? = runCatching {
        contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    companion object {
        const val EXTRA_TITLE = "title"
        private const val KEY_POS = "pos"
        private const val KEY_PWR = "pwr"
    }
}
