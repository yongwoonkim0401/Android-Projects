package com.steadyplayer.app

import android.content.Context
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.DefaultAudioTrackBufferSizeProvider
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultAllocator

/**
 * Builds ExoPlayer instances tuned to survive CPU / I/O load without audible dropouts.
 *
 * Three layers of buffering, from the disk down to the speaker:
 *  1. File   -> RAM      : [RamPreloadDataSource] holds the whole MP3 (current + next) in memory.
 *  2. RAM    -> samples  : a big LoadControl buffer (minutes of compressed audio) carved out of a
 *                          pre-allocated pool, so the GC never has to find fresh memory mid-song.
 *  3. Decoder-> AudioTrack: a 1~2 s PCM buffer in the audio HAL instead of the default ~250 ms,
 *                          so a busy CPU that delays the decoder for a second is still inaudible.
 * Plus the playback thread itself runs at THREAD_PRIORITY_AUDIO (see PlaybackService).
 */
object PlayerFactory {

    // --- Audio ---
    private const val AUDIO_MIN_BUFFER_MS = 120_000         // always keep >= 2 min decoded-ready
    private const val AUDIO_MAX_BUFFER_MS = 600_000         // read up to 10 min ahead
    private const val AUDIO_START_MS = 1_000
    private const val AUDIO_REBUFFER_MS = 3_000
    private const val AUDIO_TARGET_BYTES = 32 * 1024 * 1024
    private const val AUDIO_PREALLOC_SEGMENTS = 256        // 256 x 64 KB = 16 MB reserved up front
    private const val PCM_MIN_BUFFER_US = 1_000_000L       // AudioTrack buffer: 1 s ...
    private const val PCM_MAX_BUFFER_US = 2_000_000L       // ... up to 2 s

    // --- Video ---
    private const val VIDEO_MIN_BUFFER_MS = 30_000
    private const val VIDEO_MAX_BUFFER_MS = 90_000
    private const val VIDEO_START_MS = 1_000
    private const val VIDEO_REBUFFER_MS = 2_500
    private const val VIDEO_TARGET_BYTES = 64 * 1024 * 1024
    private const val VIDEO_PREALLOC_SEGMENTS = 128        // 8 MB reserved up front

    fun buildAudioPlayer(context: Context, playbackLooper: Looper?): ExoPlayer {
        val loadControl = DefaultLoadControl.Builder()
            .setAllocator(DefaultAllocator(false, C.DEFAULT_BUFFER_SEGMENT_SIZE, AUDIO_PREALLOC_SEGMENTS))
            .setBufferDurationsMs(AUDIO_MIN_BUFFER_MS, AUDIO_MAX_BUFFER_MS, AUDIO_START_MS, AUDIO_REBUFFER_MS)
            .setTargetBufferBytes(AUDIO_TARGET_BYTES)
            .setPrioritizeTimeOverSizeThresholds(true)
            .setBackBuffer(30_000, true)
            .build()

        val builder = ExoPlayer.Builder(context, BigPcmBufferRenderersFactory(context))
            .setLoadControl(loadControl)
            .setMediaSourceFactory(DefaultMediaSourceFactory(RamPreloadDataSource.Factory(context)))
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
        playbackLooper?.let { builder.setPlaybackLooper(it) }
        // Offload starts off; PlaybackService's OffloadGuard turns it on only for outputs that
        // support it (speaker / wired), never for Android Auto or Bluetooth.
        return builder.build()
    }

    /**
     * Audio offload: the compressed MP3 goes straight to the phone's audio DSP, which decodes it
     * while the main CPU sleeps. ExoPlayer then fills a large DSP buffer (tens of seconds) in one
     * burst and stops waking up every 10 ms. This is the single biggest battery saving for
     * screen-off music, and it also makes playback independent of CPU load.
     * Devices/formats that can't offload silently fall back to the normal PCM path.
     */
    fun applyOffload(player: ExoPlayer, enabled: Boolean) {
        val prefs = TrackSelectionParameters.AudioOffloadPreferences.Builder()
            .setAudioOffloadMode(
                if (enabled) TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED
                else TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED
            )
            // Offload only where the DSP can hand over between songs seamlessly; otherwise the
            // normal path is used, so track changes never leave a gap.
            .setIsGaplessSupportRequired(true)
            .setIsSpeedChangeSupportRequired(false)
            .build()
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setAudioOffloadPreferences(prefs)
            .build()
    }

    fun buildVideoPlayer(context: Context, playbackLooper: Looper?): ExoPlayer {
        // Video bitrates vary wildly (1~50 Mbps), so cap by bytes rather than time to avoid OOM.
        val loadControl = DefaultLoadControl.Builder()
            .setAllocator(DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE, VIDEO_PREALLOC_SEGMENTS))
            .setBufferDurationsMs(VIDEO_MIN_BUFFER_MS, VIDEO_MAX_BUFFER_MS, VIDEO_START_MS, VIDEO_REBUFFER_MS)
            .setTargetBufferBytes(VIDEO_TARGET_BYTES)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()

        val renderers = DefaultRenderersFactory(context).setEnableDecoderFallback(true)
        val builder = ExoPlayer.Builder(context, renderers)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(context)))
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
        playbackLooper?.let { builder.setPlaybackLooper(it) }
        return builder.build()
    }

    /** Renderers factory whose AudioSink keeps 1~2 s of PCM queued in the AudioTrack. */
    private class BigPcmBufferRenderersFactory(context: Context) : DefaultRenderersFactory(context) {
        init {
            setEnableDecoderFallback(true)
        }

        override fun buildAudioSink(
            context: Context,
            enableFloatOutput: Boolean,
            enableAudioTrackPlaybackParams: Boolean,
        ): AudioSink =
            DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .setAudioTrackBufferSizeProvider(
                    DefaultAudioTrackBufferSizeProvider.Builder()
                        .setMinPcmBufferDurationUs(PCM_MIN_BUFFER_US.toInt())
                        .setMaxPcmBufferDurationUs(PCM_MAX_BUFFER_US.toInt())
                        .build()
                )
                .build()
    }
}
