package com.example.bigspacekeyboard

import android.content.Context

/** SharedPreferences-backed [KeyboardConfig]; the IME reloads it every time it is shown. */
object KeyPrefs {

    private const val FILE = "keyboard_prefs"
    private const val KEY_HEIGHT = "key_height_ratio"
    private const val SPACE_WIDTH = "space_width_units"
    private const val SPACE_HEIGHT = "space_height_weight"
    private const val FLANK_TOP = "flank_top_ratio"
    private const val HINT_SIZE = "hint_size_ratio"
    private const val PREVIEW = "preview_enabled"
    private const val SOUND = "sound_volume"
    private const val VIBRATE = "vibrate_strength"
    private const val SWIPE = "space_cursor_swipe"
    private const val HANGUL = "text_layer_hangul"
    private const val DOUBLE_TAP = "double_tap_jamo"
    private const val AUTO_CAPS = "auto_capitalize"
    private const val REPEAT_SPEED = "repeat_speed"
    private const val LONG_PRESS = "long_press_ms"
    private const val SYMBOL_PAGE = "symbol_page"
    private const val EMOJI_PAGE = "emoji_page"
    private const val SMS_ASKED = "sms_permission_asked"

    private fun prefs(context: Context) =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun load(context: Context): KeyboardConfig {
        val p = prefs(context)
        val defaults = KeyboardConfig()
        return KeyboardConfig(
            keyHeightRatio = p.getFloat(KEY_HEIGHT, defaults.keyHeightRatio),
            spaceWidthUnits = p.getFloat(SPACE_WIDTH, defaults.spaceWidthUnits),
            spaceHeightWeight = p.getFloat(SPACE_HEIGHT, defaults.spaceHeightWeight),
            flankTopRatio = p.getFloat(FLANK_TOP, defaults.flankTopRatio),
            hintSizeRatio = p.getFloat(HINT_SIZE, defaults.hintSizeRatio),
            previewEnabled = p.getBoolean(PREVIEW, defaults.previewEnabled),
            soundVolume = p.getFloat(SOUND, defaults.soundVolume),
            vibrateStrength = p.getFloat(VIBRATE, defaults.vibrateStrength),
            spaceCursorSwipe = p.getBoolean(SWIPE, defaults.spaceCursorSwipe),
            doubleTapJamo = p.getBoolean(DOUBLE_TAP, defaults.doubleTapJamo),
            autoCapitalize = p.getBoolean(AUTO_CAPS, defaults.autoCapitalize),
            repeatSpeed = p.getFloat(REPEAT_SPEED, defaults.repeatSpeed),
            longPressMs = p.getInt(LONG_PRESS, defaults.longPressMs),
        )
    }

    fun save(context: Context, config: KeyboardConfig) {
        prefs(context).edit()
            .putFloat(KEY_HEIGHT, config.keyHeightRatio)
            .putFloat(SPACE_WIDTH, config.spaceWidthUnits)
            .putFloat(SPACE_HEIGHT, config.spaceHeightWeight)
            .putFloat(FLANK_TOP, config.flankTopRatio)
            .putFloat(HINT_SIZE, config.hintSizeRatio)
            .putBoolean(PREVIEW, config.previewEnabled)
            .putFloat(SOUND, config.soundVolume)
            .putFloat(VIBRATE, config.vibrateStrength)
            .putBoolean(SWIPE, config.spaceCursorSwipe)
            .putBoolean(DOUBLE_TAP, config.doubleTapJamo)
            .putBoolean(AUTO_CAPS, config.autoCapitalize)
            .putFloat(REPEAT_SPEED, config.repeatSpeed)
            .putInt(LONG_PRESS, config.longPressMs)
            .apply()
    }

    /** Which of the two text layers the keyboard should come up in. */
    fun loadTextLayer(context: Context): Layer =
        if (prefs(context).getBoolean(HANGUL, false)) Layer.HANGUL else Layer.LETTERS

    fun saveTextLayer(context: Context, layer: Layer) {
        prefs(context).edit().putBoolean(HANGUL, layer == Layer.HANGUL).apply()
    }

    /** Each palette has a dozen categories, so both reopen where they were left. */
    fun loadEmojiPage(context: Context) = prefs(context).getInt(EMOJI_PAGE, 0)

    fun saveEmojiPage(context: Context, page: Int) {
        prefs(context).edit().putInt(EMOJI_PAGE, page).apply()
    }

    /**
     * Whether the SMS permission dialog has ever been put up. Android reports "never asked" and
     * "don't ask again" the same way, so the settings screen has to remember the difference to
     * know when to send the user to the app info page instead.
     */
    fun loadSmsAsked(context: Context) = prefs(context).getBoolean(SMS_ASKED, false)

    fun saveSmsAsked(context: Context) {
        prefs(context).edit().putBoolean(SMS_ASKED, true).apply()
    }

    fun loadSymbolPage(context: Context) = prefs(context).getInt(SYMBOL_PAGE, 0)

    fun saveSymbolPage(context: Context, page: Int) {
        prefs(context).edit().putInt(SYMBOL_PAGE, page).apply()
    }
}
