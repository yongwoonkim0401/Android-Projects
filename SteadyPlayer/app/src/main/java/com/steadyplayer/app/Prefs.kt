package com.steadyplayer.app

import android.content.Context

object Prefs {
    private const val FILE = "steady_prefs"
    private const val KEY_RAM_MB = "ram_cache_mb"
    const val DEFAULT_RAM_MB = 64

    val RAM_CHOICES_MB = intArrayOf(32, 64, 128, 256)

    const val KEY_OFFLOAD = "audio_offload"

    fun prefs(context: Context) = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** Hardware (DSP) MP3 decoding: CPU can sleep while music plays. On by default. */
    fun offloadEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_OFFLOAD, true)

    fun setOffloadEnabled(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_OFFLOAD, on).apply()
    }

    // --- UI position: which tab and which folder was open, kept across app restarts ---
    private const val KEY_UI_TAB = "ui_tab"
    private const val KEY_UI_AUDIO_FOLDER = "ui_audio_folder"
    private const val KEY_UI_VIDEO_FOLDER = "ui_video_folder"

    fun uiTab(context: Context): Int = prefs(context).getInt(KEY_UI_TAB, 0)
    fun uiAudioFolder(context: Context): String? = prefs(context).getString(KEY_UI_AUDIO_FOLDER, null)
    fun uiVideoFolder(context: Context): String? = prefs(context).getString(KEY_UI_VIDEO_FOLDER, null)

    fun saveUi(context: Context, tab: Int, audioFolder: String?, videoFolder: String?) {
        prefs(context).edit()
            .putInt(KEY_UI_TAB, tab)
            .putString(KEY_UI_AUDIO_FOLDER, audioFolder)
            .putString(KEY_UI_VIDEO_FOLDER, videoFolder)
            .apply()
    }

    fun ramCacheMb(context: Context): Int =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getInt(KEY_RAM_MB, DEFAULT_RAM_MB)

    fun setRamCacheMb(context: Context, mb: Int) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putInt(KEY_RAM_MB, mb).apply()
    }
}
