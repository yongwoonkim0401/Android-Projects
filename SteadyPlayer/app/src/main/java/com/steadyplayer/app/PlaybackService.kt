package com.steadyplayer.app

import android.app.PendingIntent
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import kotlin.math.abs
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Background music playback. Runs as a foreground mediaPlayback service (notification + lock
 * screen controls come from Media3 automatically), so the OS won't kill or throttle it.
 *
 * Battery:
 *  - Hardware audio offload (see [PlayerFactory.applyOffload]) lets the CPU sleep during playback.
 *  - The partial wake lock is held only while playing (also during offload — see the listener).
 *  - After [IDLE_RELEASE_MS] paused/ended, decoder + AudioTrack + RAM cache are released so the
 *    playback thread stops polling entirely. The queue and position are kept; pressing play
 *    re-prepares from where it stopped.
 */
class PlaybackService : MediaSessionService() {

    private var session: MediaSession? = null
    private lateinit var player: ExoPlayer
    private lateinit var playbackThread: HandlerThread
    private lateinit var preloader: ExecutorService
    private lateinit var notificationProvider: DefaultMediaNotificationProvider
    private val main = Handler(Looper.getMainLooper())
    private val storeWriter: ExecutorService = Executors.newSingleThreadExecutor()

    private val releaseWhenIdle = Runnable {
        if (!player.isPlaying && player.playbackState != Player.STATE_IDLE) {
            player.stop() // keeps playlist + position, frees codec, AudioTrack and sample buffers
            RamAudioCache.get(this).clear()
            offloadGuard.reset() // a past offload failure doesn't outlive the listening session
        }
    }

    // Kept as a field: SharedPreferences only holds listeners weakly.
    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == Prefs.KEY_OFFLOAD) offloadGuard.reset() // user toggled: re-decide from scratch
    }

    /** Turns hardware offload on only for outputs that support it (not Android Auto / Bluetooth). */
    private lateinit var offloadGuard: OffloadGuard

    override fun onCreate() {
        super.onCreate()

        // ExoPlayer's internal render/decode loop runs on this thread. AUDIO priority (-16) lets it
        // pre-empt normal app threads when the phone is busy.
        playbackThread = HandlerThread("SteadyPlayback", Process.THREAD_PRIORITY_AUDIO).apply { start() }

        preloader = Executors.newSingleThreadExecutor { r ->
            // Normal (not background) priority: under heavy load a background-priority thread can
            // be starved for seconds, and the player may need this file at the track change.
            Thread(r, "RamPreloader")
        }

        player = PlayerFactory.buildAudioPlayer(this, playbackThread.looper)

        notificationProvider = DefaultMediaNotificationProvider.Builder(this).build()
            .apply { setSmallIcon(R.drawable.ic_stat_stopped) }
        setMediaNotificationProvider(notificationProvider)

        player.addListener(object : Player.Listener {
            // State callbacks fire here first; Media3 rebuilds the notification right after
            // (via its internal controller), so it picks up the icon we just set.
            override fun onPlaybackStateChanged(playbackState: Int) = updateStatusIcon()
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                updateStatusIcon()
                if (!playWhenReady && (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS ||
                        reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY)
                ) {
                    focusPausedAt = SystemClock.elapsedRealtime()
                    maybeResumeForCar()
                } else if (playWhenReady) {
                    focusPausedAt = 0L
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                offloadGuard.update() // the output may have changed without a device event
                preloadAhead()
                saveState()
            }
            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                preloadAhead()
                if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) saveQueue()
            }
            override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                preloadAhead()
                saveState()
            }
            override fun onRepeatModeChanged(repeatMode: Int) {
                preloadAhead()
                saveState()
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) offloadGuard.update()
                updateStatusIcon()
                main.removeCallbacks(releaseWhenIdle)
                main.removeCallbacks(periodicSave)
                if (isPlaying) {
                    main.postDelayed(periodicSave, SAVE_INTERVAL_MS)
                } else {
                    saveState()
                    main.postDelayed(releaseWhenIdle, IDLE_RELEASE_MS)
                }
            }
        })
        player.addAudioOffloadListener(object : ExoPlayer.AudioOffloadListener {
            override fun onOffloadedPlayback(offloadedPlayback: Boolean) {
                // The wake lock stays held during offload too. Dropping it let the CPU suspend,
                // and on some phones it woke too late to refill the DSP -> audible gaps.
                // Not stuttering matters more than the last bit of battery.
                PlaybackStatus.offloaded = offloadedPlayback
            }
        })
        // The dropout recorder was removed (2026-12-22); delete the file it left behind.
        java.io.File(filesDir, "dropouts.log").delete()
        offloadGuard = OffloadGuard(this, player)
        offloadGuard.onRouteChanged = { toCar ->
            carConnectedAt = if (toCar) SystemClock.elapsedRealtime() else 0L
            if (toCar) maybeResumeForCar()
        }
        player.addAnalyticsListener(offloadGuard)
        offloadGuard.start() // decide offload for the current output before anything plays
        Prefs.prefs(this).registerOnSharedPreferenceChangeListener(prefListener)

        restoreLastSession()

        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        session = MediaSession.Builder(this, player)
            .setSessionActivity(openApp)
            .setCallback(object : MediaSession.Callback {
                // MediaItems sent from a controller arrive without their URI (it isn't parcelled),
                // so the UI stashes it in requestMetadata and we restore it here.
                override fun onAddMediaItems(
                    mediaSession: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    mediaItems: MutableList<MediaItem>,
                ): ListenableFuture<MutableList<MediaItem>> =
                    Futures.immediateFuture(mediaItems.map { item ->
                        val uri = item.requestMetadata.mediaUri
                        if (uri != null) item.buildUpon().setUri(uri).build() else item
                    }.toMutableList())
            })
            .build()
    }

    // ---------------------------------------------------------------- Android Auto connect

    /**
     * When the player was paused by the system — another app took audio focus, or "audio becoming
     * noisy" (a Bluetooth output went away) — and not by the user. 0 = not paused that way.
     */
    private var focusPausedAt = 0L
    /** When media output last switched to the car (0 = not in the car). */
    private var carConnectedAt = 0L

    /**
     * Getting into the car pauses the music twice, and the user had to press play again:
     *  1. the car's Bluetooth connects first, then hands media over to wireless Android Auto;
     *     Android announces that hand-over as "audio becoming noisy" -> pause (seen 12-18 18:38:59)
     *  2. Android Auto connects and takes audio focus -> pause (12-16, 12-17, 12-18 at connect).
     * If such a system pause and the switch to the car output happen within
     * [CAR_RESUME_WINDOW_MS] of each other, resume once. Leaving the car still pauses: only a
     * switch *to* the car resumes.
     */
    private fun maybeResumeForCar() {
        if (focusPausedAt == 0L || carConnectedAt == 0L) return
        if (abs(focusPausedAt - carConnectedAt) > CAR_RESUME_WINDOW_MS) return
        focusPausedAt = 0L
        main.postDelayed({
            // Android Auto settles its own focus first; then take it back for the user's music.
            if (!player.playWhenReady && player.mediaItemCount > 0) {
                if (player.playbackState == Player.STATE_IDLE) player.prepare()
                player.play()
            }
        }, CAR_RESUME_DELAY_MS)
    }

    // ---------------------------------------------------------------- remember across restarts

    /** While playing, save the position now and then so a crash/kill loses at most this much. */
    private val periodicSave = object : Runnable {
        override fun run() {
            saveState()
            if (player.isPlaying) main.postDelayed(this, SAVE_INTERVAL_MS)
        }
    }

    private fun saveState() = PlaybackStore.saveState(this, player)

    private fun saveQueue() {
        val snapshot = PlaybackStore.snapshotQueue(player) // main thread: reads the player
        storeWriter.execute { PlaybackStore.writeQueue(this, snapshot) }
        saveState()
    }

    /**
     * Put back the last queue, song, position, shuffle and repeat — paused, ready to press play.
     * Runs when the service starts (the UI connecting, or a notification/headset button).
     */
    private fun restoreLastSession() {
        val saved = PlaybackStore.load(this)
        if (saved == null) {
            // No queue yet, but shuffle/repeat may have been set: restore those.
            val (shuffle, repeat) = PlaybackStore.loadModes(this)
            player.shuffleModeEnabled = shuffle
            player.repeatMode = repeat
            return
        }
        player.setMediaItems(saved.items, saved.index, saved.positionMs)
        player.shuffleModeEnabled = saved.shuffle
        player.repeatMode = saved.repeatMode
        player.playWhenReady = false
        player.prepare()
        // Nothing is playing, so onIsPlayingChanged won't fire: schedule the idle release here.
        main.postDelayed(releaseWhenIdle, IDLE_RELEASE_MS)
    }

    /**
     * Status-bar icon per state: ▶ + waves = playing, ❚❚ = paused, ■ = stopped / finished.
     * (Media3's default is one music-note icon for every state.)
     */
    private fun updateStatusIcon() {
        val icon = when {
            player.playbackState == Player.STATE_IDLE ||
                player.playbackState == Player.STATE_ENDED ||
                player.mediaItemCount == 0 -> R.drawable.ic_stat_stopped
            // Also "playing" while briefly buffering with play pressed, so it doesn't flicker.
            player.isPlaying || player.playWhenReady -> R.drawable.ic_stat_playing
            else -> R.drawable.ic_stat_paused
        }
        notificationProvider.setSmallIcon(icon)
    }

    /** Pull the *next* track into RAM in the background so the track change never touches disk. */
    private fun preloadAhead() {
        if (player.playbackState == Player.STATE_IDLE) return
        val next = player.nextMediaItemIndex
        if (next == C.INDEX_UNSET || next >= player.mediaItemCount) return
        val uri = player.getMediaItemAt(next).localConfiguration?.uri ?: return
        val cache = RamAudioCache.get(this)
        if (cache.peek(uri) != null) return
        preloader.execute { cache.getOrLoad(uri) }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        saveState()
        // Swiped away from recents: keep playing if music is on, otherwise shut down completely.
        if (!player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        saveState()
        main.removeCallbacks(releaseWhenIdle)
        main.removeCallbacks(periodicSave)
        storeWriter.shutdown() // let a pending queue write finish
        Prefs.prefs(this).unregisterOnSharedPreferenceChangeListener(prefListener)
        offloadGuard.stop()
        session?.run {
            player.release()
            release()
        }
        session = null
        PlaybackStatus.offloaded = false
        preloader.shutdownNow()
        playbackThread.quitSafely()
        RamAudioCache.get(this).clear()
        super.onDestroy()
    }

    companion object {
        /** Paused / finished this long -> release decoder, audio output and RAM cache. */
        private const val IDLE_RELEASE_MS = 5 * 60 * 1000L
        private const val SAVE_INTERVAL_MS = 20_000L
        private const val CAR_RESUME_WINDOW_MS = 15_000L
        private const val CAR_RESUME_DELAY_MS = 1_500L
    }
}

/** Small cross-component status (service and UI live in the same process). */
object PlaybackStatus {
    @Volatile var offloaded: Boolean = false
    /** Why offload is off although the user enabled it (shown in the status line), or null. */
    @Volatile var offloadNote: String? = null
}
