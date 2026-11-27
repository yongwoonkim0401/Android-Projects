package com.example.bigspacekeyboard

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.util.SparseArray
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Draws and drives the whole keyboard. Everything is painted by hand rather than using the
 * deprecated framework KeyboardView because that one gives every key in a row the same height —
 * which makes an over-sized space bar impossible.
 */
class KeyboardView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    interface OnKeyboardActionListener {
        /** [output] is the text to commit for printable keys, null for commands. */
        fun onKey(code: Int, output: String?)

        /** Horizontal swipe over the space bar; [steps] is negative for left. */
        fun onCursorMove(steps: Int)

        /** The on-keyboard settings panel changed something; the host persists it. */
        fun onConfigChange(newConfig: KeyboardConfig)
    }

    var actionListener: OnKeyboardActionListener? = null

    var config: KeyboardConfig = KeyboardConfig()
        set(value) {
            field = value
            rebuild()
            requestLayout()
        }

    var layer: Layer = Layer.LETTERS
        set(value) {
            if (field == value) return
            field = value
            if (value != Layer.LETTERS) shiftState = ShiftState.OFF
            rebuild()
            invalidate()
        }

    /** Which text layer the "ABC" / "한글" key returns to. */
    var textLayer: Layer = Layer.LETTERS
        set(value) {
            if (field == value) return
            field = value
            rebuild()
            invalidate()
        }

    /** Clipboard text offered on the toolbar paste button. null leaves the button empty. */
    var clipboardText: CharSequence? = null
        set(value) {
            if (field?.toString() == value?.toString()) return
            field = value
            rebuild()
            requestLayout()
            invalidate()
        }

    /**
     * A one-time code that just arrived by text. While it is set it takes over the paste strip,
     * because for the minute or two it lasts it is the only thing anyone wants from that strip.
     */
    var verificationCode: String? = null
        set(value) {
            if (field == value) return
            field = value
            rebuild()
            requestLayout()
            invalidate()
        }

    /** Lazily built once each: characters the device has no glyph for are dropped. */
    private val symbolPages: List<SymbolCatalog.Page> by lazy {
        SymbolCatalog.pages(Paint(), SymbolCatalog.Kind.SYMBOL)
    }
    private val emojiPages: List<SymbolCatalog.Page> by lazy {
        SymbolCatalog.pages(Paint(), SymbolCatalog.Kind.EMOJI)
    }

    private var symbolIndex = 0
    private var emojiIndex = 0

    /** How far the current category is scrolled, in whole grid rows. */
    private var padScrollRow = 0

    /** Which page of the settings panel is showing. */
    private var settingsPage = 0

    private fun pagesFor(layer: Layer) =
        if (layer == Layer.EMOJI_PAD) emojiPages else symbolPages

    /** Which symbol category is showing. Saved between sessions. */
    var symbolPage: Int
        get() = symbolIndex
        set(value) {
            val clamped = clampPage(symbolPages, value) ?: return
            if (clamped == symbolIndex) return
            symbolIndex = clamped
            onPageChanged(Layer.SYMBOL_PAD)
        }

    /** Which emoji category is showing. Saved between sessions. */
    var emojiPage: Int
        get() = emojiIndex
        set(value) {
            val clamped = clampPage(emojiPages, value) ?: return
            if (clamped == emojiIndex) return
            emojiIndex = clamped
            onPageChanged(Layer.EMOJI_PAD)
        }

    private fun clampPage(pages: List<SymbolCatalog.Page>, value: Int) =
        if (pages.isEmpty()) null else value.coerceIn(0, pages.size - 1)

    /** A new category always starts at its top, and only redraws if it is the one on screen. */
    private fun onPageChanged(pad: Layer) {
        padScrollRow = 0
        if (layer != pad) return
        rebuild()
        invalidate()
    }

    /** Rows of the current category that sit below the visible window. */
    private fun maxScrollRow(): Int {
        val page = currentPage() ?: return 0
        return (page.rowCount - SymbolCatalog.ROWS).coerceAtLeast(0)
    }

    private fun scrollPad(rows: Int) {
        val target = (padScrollRow + rows).coerceIn(0, maxScrollRow())
        if (target == padScrollRow) return
        padScrollRow = target
        rebuild()
        invalidate()
    }

    private fun currentPage(): SymbolCatalog.Page? = when (layer) {
        Layer.SYMBOL_PAD -> symbolPages.getOrNull(symbolIndex)
        Layer.EMOJI_PAD -> emojiPages.getOrNull(emojiIndex)
        else -> null
    }

    var shiftState: ShiftState = ShiftState.OFF
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    /** True when Shift was armed by auto-capitalisation rather than by the user. */
    var shiftIsAutomatic: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    private var rows: List<KeyRow> = emptyList()
    private val placed = mutableListOf<PlacedKey>()

    /** One finger on the keyboard. [handled] means a repeat or long press already fired for it. */
    private class Touch(var placed: PlacedKey, var anchorX: Float, var anchorY: Float) {
        var swiped = false
        var handled = false

        /** Set once the finger has committed to scrolling the symbol grid. */
        var scrolling = false
    }

    private val touches = SparseArray<Touch>()

    /** Whose key the preview bubble shows — the finger that landed most recently. */
    private var previewPointerId = -1

    private val scrollSlop = dp(6f)

    /** How far a finger must wander off a key before it is taken to mean a different key. */
    private val retargetSlop = dp(10f)
    private val keyGap = dp(3f)
    private val keyRadius = dp(8f)
    private val strokeWidth = dp(2f)

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    // TextPaint rather than Paint so TextUtils.ellipsize can measure the clipboard preview.
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    // onDraw runs twice per keystroke over every key, so its shapes are reused rather than
    // allocated. Each is filled in and handed straight to canvas — never held across a call.
    private val iconPath = Path()
    private val scratchRect = RectF()

    private val colBackground = color(R.color.kb_background)
    private val colKey = color(R.color.key_bg)
    private val colKeyPressed = color(R.color.key_bg_pressed)
    private val colFn = color(R.color.key_fn_bg)
    private val colFnPressed = color(R.color.key_fn_bg_pressed)
    private val colSpace = color(R.color.key_space_bg)
    private val colSpacePressed = color(R.color.key_space_bg_pressed)
    private val colAccent = color(R.color.key_accent_bg)
    private val colAccentPressed = color(R.color.key_accent_bg_pressed)
    private val colText = color(R.color.key_text)
    private val colTextMuted = color(R.color.key_text_muted)
    private val colTextOnAccent = color(R.color.key_text_on_accent)
    private val colPreview = color(R.color.preview_bg)
    private val colClip = color(R.color.clip_bg)
    private val colClipPressed = color(R.color.clip_bg_pressed)

    private val vibrator: Vibrator? by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)
                ?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }

    private val handler = Handler(Looper.getMainLooper())

    /** Repeat (backspace) and long-press share one slot: no key ever does both. */
    private var holdRunnable: Runnable? = null
    private var holdPointerId = -1

    /**
     * The space-bar drag has two distances, and they pull in opposite directions.
     *
     * [swipeSlop] is how far the finger must travel before the drag counts as a drag at all. It is
     * deliberately large: this keyboard exists because the space bar gets hit imprecisely, and a
     * thumb that skids a few millimetres while tapping it must still produce a space.
     *
     * [swipeStep] is the distance per character once the gesture has been recognised, and it is
     * small, because by then the intent is not in doubt and the drag should track the finger.
     */
    private val swipeSlop = dp(26f)
    private val swipeStep = dp(11f)

    /** Vertical extent of the scrollable symbol grid, filled in by [place]. */
    private var gridTop = 0f
    private var gridBottom = 0f
    private var gridRowHeight = 0f

    init {
        setBackgroundColor(colBackground)
        isHapticFeedbackEnabled = true
        rebuild()
    }

    private fun dp(value: Float) = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics
    )

    private fun color(id: Int) = ContextCompat.getColor(context, id)

    private fun rebuild() {
        rows = KeyboardLayouts.rowsFor(
            layer, config, textLayer, currentPage(), clipboardText, padScrollRow, settingsPage,
            verificationCode,
        )
        if (width > 0) place()
    }

    /** ◀ / ▶ mean the category on a palette and the page in the settings panel. */
    private fun movePage(step: Int) {
        if (layer == Layer.SETTINGS) {
            val count = KeyboardSettings.pageCount
            settingsPage = (settingsPage + step + count) % count
            rebuild()
            invalidate()
            return
        }
        val pages = pagesFor(layer)
        if (pages.isEmpty()) return
        val next = { current: Int -> (current + step + pages.size) % pages.size }
        if (layer == Layer.EMOJI_PAD) emojiPage = next(emojiIndex) else symbolPage = next(symbolIndex)
    }

    /**
     * A − or + in the settings panel. The change is applied to this view at once — the space bar
     * really does grow under the finger that is growing it — and handed to the host to persist.
     */
    private fun adjustSetting(code: Int) {
        val spec = KeyboardSettings.SPECS.getOrNull(KeyCode.settingIndex(code)) ?: return
        val next = spec.stepped(config, KeyCode.settingSteps(code))
        if (next == config) return
        config = next
        actionListener?.onConfigChange(next)
    }

    // ---------------------------------------------------------------- layout

    /**
     * Keys are square: their height comes from their width, not from a dp constant. That is what
     * keeps the keyboard short even with the number row added.
     *
     * The cap matters on wide screens (tablets, landscape) where a square key would be enormous —
     * there the keyboard stops growing at a fraction of the display height and keys go wide-and-flat
     * instead.
     */
    private fun keyHeight(availableWidth: Float): Float {
        val square = availableWidth / KeyboardLayouts.STANDARD_UNITS * config.keyHeightRatio
        val totalWeight = rows.sumOf { it.heightWeight.toDouble() }.toFloat()
        if (totalWeight <= 0f) return square
        val cap =
            resources.displayMetrics.heightPixels * KeyboardLayouts.MAX_SCREEN_FRACTION / totalWeight
        return min(square, cap)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val totalWeight = rows.sumOf { it.heightWeight.toDouble() }.toFloat()
        val available = (w - paddingLeft - paddingRight).toFloat()
        val h = keyHeight(available) * totalWeight + paddingTop + paddingBottom
        setMeasuredDimension(w, h.toInt())
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        place()
    }

    private fun place() {
        placed.clear()
        if (width == 0 || rows.isEmpty()) return

        val availableWidth = (width - paddingLeft - paddingRight).toFloat()
        val keyHeight = keyHeight(availableWidth)
        var top = paddingTop.toFloat()

        // The grid is every row between the toolbar strip (always row 0) and the space bar row.
        val firstGridRow = 1
        val lastGridRow = rows.size - 2
        gridRowHeight = keyHeight

        for ((rowIndex, row) in rows.withIndex()) {
            val rowHeight = keyHeight * row.heightWeight
            if (rowIndex == firstGridRow) gridTop = top
            if (rowIndex == lastGridRow) gridBottom = top + rowHeight
            val unit = availableWidth / row.units
            var x = paddingLeft + row.sideGap * unit
            val first = placed.size
            var columnLeft = x
            var columnRight = x

            for (key in row.keys) {
                // subRow 1 continues the column its partner opened instead of starting a new one.
                if (key.subRow != 1) {
                    columnLeft = x
                    columnRight = x + key.width * unit
                    x = columnRight
                }

                // The upper tier (⇧ … ⌫) takes the configured share, the lower one the rest.
                val upper = rowHeight * config.flankTopRatio
                val bandHeight = when (key.subRow) {
                    null -> rowHeight
                    0 -> upper
                    else -> rowHeight - upper
                }
                val bandTop = top + if (key.subRow == 1) upper else 0f
                // Stacked keys sit closer together than full-height keys do.
                val verticalGap = if (key.subRow == null) keyGap else keyGap * 0.5f

                placed.add(
                    PlacedKey(
                        key,
                        RectF(columnLeft, bandTop, columnRight, bandTop + bandHeight),
                        RectF(
                            columnLeft + keyGap, bandTop + verticalGap,
                            columnRight - keyGap, bandTop + bandHeight - verticalGap
                        )
                    )
                )
            }

            // Stretch the outermost touch targets to the screen edges so no tap is wasted. Both
            // halves of an edge column need it, so this goes by column rather than by key.
            val rowKeys = placed.subList(first, placed.size)
            val leftEdge = rowKeys.first().hit.left
            val rightEdge = rowKeys.last().hit.right
            rowKeys.forEach {
                if (it.hit.left == leftEdge) it.hit.left = 0f
                if (it.hit.right == rightEdge) it.hit.right = width.toFloat()
                if (rowIndex == 0) it.hit.top = 0f
                // Only the keys actually touching the bottom reach for the screen edge.
                if (rowIndex == rows.size - 1 && it.key.subRow != 0) it.hit.bottom = height.toFloat()
            }
            top += rowHeight
        }

    }

    // ----------------------------------------------------------------- touch

    /**
     * Every pointer is tracked separately. Typing at speed means the next finger lands before the
     * last one lifts, and those arrive as ACTION_POINTER_DOWN / ACTION_POINTER_UP — handling only
     * ACTION_DOWN / ACTION_UP silently drops every overlapping key.
     */
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val index = event.actionIndex
                beginTouch(event.getPointerId(index), event.getX(index), event.getY(index))
            }

            MotionEvent.ACTION_MOVE -> {
                for (index in 0 until event.pointerCount) {
                    moveTouch(event.getPointerId(index), event.getX(index), event.getY(index))
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP ->
                endTouch(event.getPointerId(event.actionIndex))

            MotionEvent.ACTION_CANCEL -> {
                cancelHold()
                touches.clear()
                invalidate()
            }
        }
        return true
    }

    private fun beginTouch(pointerId: Int, x: Float, y: Float) {
        val target = keyAt(x, y) ?: return
        if (target.key.isInert) return
        // An empty clipboard button has nothing to give; pressing it should not even light up.
        if (target.key.code == KeyCode.PASTE && target.key.label.isEmpty()) return

        commitEarlierTouches()
        touches.put(pointerId, Touch(target, x, y))
        previewPointerId = pointerId
        invalidate()
        feedback(target.key)

        // Only one key can be held at a time; the newest finger takes the timer over.
        cancelHold()
        when {
            target.key.repeatable -> startRepeat(pointerId, target.key)
            target.key.longPress != null -> startLongPress(pointerId, target.key)
        }
    }

    /**
     * A new finger landing settles whatever the fingers already down were resting on.
     *
     * Keys normally type on release so a slightly-off press can be dragged onto the right key,
     * but with two fingers down that would order the output by *lift* — press ㅂ, press ㅈ, lift ㅈ,
     * lift ㅂ and you get "ㅈㅂ". Committing the older key here keeps the output in press order,
     * and makes fast typing feel more immediate as a side effect.
     */
    private fun commitEarlierTouches() {
        for (index in 0 until touches.size()) {
            val earlier = touches.valueAt(index)
            if (earlier.handled || earlier.swiped) continue
            earlier.handled = true
            emit(earlier.placed.key)
        }
    }

    private fun moveTouch(pointerId: Int, x: Float, y: Float) {
        val touch = touches.get(pointerId) ?: return
        val key = touch.placed.key

        if (scrollGrid(pointerId, touch, y)) return

        if (key.code == KeyCode.SPACE && config.spaceCursorSwipe) {
            if (!touch.swiped) {
                if (abs(x - touch.anchorX) < swipeSlop) return
                touch.swiped = true
                // Counting restarts where the gesture was recognised, one step back, so crossing
                // the slop moves exactly one character instead of a whole slop's worth at once.
                touch.anchorX = x - if (x > touch.anchorX) swipeStep else -swipeStep
            }
            var delta = x - touch.anchorX
            while (abs(delta) >= swipeStep) {
                val steps = if (delta > 0) 1 else -1
                actionListener?.onCursorMove(steps)
                touch.anchorX += swipeStep * steps
                delta = x - touch.anchorX
            }
            return
        }

        // Sliding onto a different key re-targets, so a slightly-off press can be saved by
        // dragging before lifting the finger.
        if (touch.handled || key.repeatable || touch.placed.hit.contains(x, y)) return

        // A finger held still is never perfectly still. Re-targeting on the first pixel outside
        // the key would take any pending long press with it (cancelHold below) — and on a short
        // key like the toolbar strip, a few millimetres of drift is enough to leave the rect
        // before the hold has had time to fire. Below the slop, the finger has not gone anywhere.
        if (abs(x - touch.anchorX) < retargetSlop && abs(y - touch.anchorY) < retargetSlop) return

        val next = keyAt(x, y) ?: return
        if (next === touch.placed || next.key.isInert) return
        if (holdPointerId == pointerId) cancelHold()
        touch.placed = next
        touch.anchorX = x
        touch.anchorY = y
        invalidate()
    }

    /**
     * Dragging up or down inside the symbol grid scrolls the category instead of typing.
     * Returns true once the finger has committed to scrolling, so it stops being a key press.
     *
     * A category is one page however long it is — 180-odd emoji would otherwise be five pages to
     * click through — so this is what keeps the palette at one page per category.
     */
    private fun scrollGrid(pointerId: Int, touch: Touch, y: Float): Boolean {
        if (!layer.isPad) return false
        if (!touch.scrolling) {
            if (touch.anchorY < gridTop || touch.anchorY > gridBottom) return false
            if (maxScrollRow() == 0) return false
            if (abs(y - touch.anchorY) < scrollSlop) return false
            touch.scrolling = true
            touch.swiped = true // released without typing
            if (holdPointerId == pointerId) cancelHold()
        }

        val step = gridRowHeight
        if (step <= 0f) return true
        // Dragging down reveals earlier rows, the way a scrolling list behaves.
        while (y - touch.anchorY >= step) {
            scrollPad(-1)
            touch.anchorY += step
        }
        while (y - touch.anchorY <= -step) {
            scrollPad(1)
            touch.anchorY -= step
        }
        return true
    }

    private fun endTouch(pointerId: Int) {
        // Released before the touch lookup: a repeat that outlived its key must still be stopped.
        if (holdPointerId == pointerId) cancelHold()
        val touch = touches.get(pointerId) ?: return
        touches.remove(pointerId)
        invalidate()
        if (!touch.swiped && !touch.handled) emit(touch.placed.key)
    }

    private fun isPressed(candidate: PlacedKey): Boolean {
        for (index in 0 until touches.size()) {
            if (touches.valueAt(index).placed === candidate) return true
        }
        return false
    }

    /** Falls back to the nearest key so a tap in a gap still types something sensible. */
    private fun keyAt(x: Float, y: Float): PlacedKey? {
        placed.firstOrNull { it.hit.contains(x, y) }?.let { return it }
        return placed.minByOrNull { p ->
            val dx = x - p.hit.centerX()
            val dy = y - p.hit.centerY()
            dx * dx + dy * dy
        }
    }

    private fun emit(key: Key) {
        // Paging and the settings panel are the view's own business, so they never reach the
        // service as key presses — a settings change goes back as a whole config instead.
        if (key.isInert) return
        when (key.code) {
            KeyCode.PAGE_PREV -> return movePage(-1)
            KeyCode.PAGE_NEXT -> return movePage(1)
        }
        if (key.code <= KeyCode.SETTING_BASE) return adjustSetting(key.code)
        actionListener?.onKey(key.code, if (key.isPrintable) outputOf(key) else null)
    }

    private fun outputOf(key: Key): String {
        val shifted = shiftState != ShiftState.OFF &&
            (key.respondsToAutoShift || !shiftIsAutomatic)
        if (shifted) {
            key.shiftOutput?.let { return it }
            // Emoji live outside the BMP and have no upper case, so only plain chars are folded.
            if (!Character.isSupplementaryCodePoint(key.code)) {
                return key.code.toChar().uppercaseChar().toString()
            }
        }
        return codePointText(key.code)
    }

    private fun codePointText(code: Int): String =
        if (Character.isSupplementaryCodePoint(code)) String(Character.toChars(code))
        else code.toChar().toString()

    /** Holding backspace (or a page key) fires repeatedly, accelerating to a floor. */
    private fun startRepeat(pointerId: Int, key: Key) {
        val speed = config.repeatSpeed.coerceAtLeast(0.1f)
        val floor = (REPEAT_FLOOR_MS / speed).toLong().coerceAtLeast(15L)
        var delay = (REPEAT_START_MS / speed).toLong()
        val runnable = object : Runnable {
            override fun run() {
                touches.get(pointerId)?.handled = true
                emit(key)
                feedback(key)
                delay = (delay * 0.75f).toLong().coerceAtLeast(floor)
                handler.postDelayed(this, delay)
            }
        }
        holdPointerId = pointerId
        holdRunnable = runnable
        handler.postDelayed(runnable, delay)
    }

    /**
     * Holding a key past the configured delay types its corner symbol instead of the key — or,
     * on a function key, runs the command its corner stands for.
     */
    private fun startLongPress(pointerId: Int, key: Key) {
        val symbol = key.longPress ?: return
        val code = key.longPressCode ?: symbol[0].code
        val runnable = Runnable {
            touches.get(pointerId)?.handled = true
            if (code >= 0) actionListener?.onKey(code, symbol) else actionListener?.onKey(code, null)
            feedback(key)
            invalidate() // the preview bubble switches to the symbol
        }
        holdPointerId = pointerId
        holdRunnable = runnable
        handler.postDelayed(runnable, config.longPressMs.toLong())
    }

    private fun cancelHold() {
        holdRunnable?.let { handler.removeCallbacks(it) }
        holdRunnable = null
        holdPointerId = -1
    }

    private fun feedback(key: Key) {
        vibrate()
        playClick(key)
    }

    /**
     * Driven through [Vibrator] rather than `performHapticFeedback` because that one offers no
     * strength control. Devices with amplitude control get a fixed short pulse at the requested
     * amplitude; the rest can only be made stronger by pulsing longer.
     */
    private fun vibrate() {
        val strength = config.vibrateStrength
        if (strength <= 0f) return
        val device = vibrator ?: return
        if (!device.hasVibrator()) return

        val scaledDuration = (8f + strength * 32f).toLong()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val hasAmplitude = device.hasAmplitudeControl()
            val effect = if (hasAmplitude) {
                VibrationEffect.createOneShot(
                    18L, (strength * 255f).roundToInt().coerceIn(1, 255)
                )
            } else {
                VibrationEffect.createOneShot(scaledDuration, VibrationEffect.DEFAULT_AMPLITUDE)
            }
            device.vibrate(effect)
        } else {
            @Suppress("DEPRECATION")
            device.vibrate(scaledDuration)
        }
    }

    private fun playClick(key: Key) {
        if (config.soundVolume <= 0f) return
        // The setting is halved on the way out. The whole slider was too loud — its lowest step
        // was already more than a keypress wants — so the range was rescaled rather than the
        // stops renumbered, which keeps 100% meaning "as loud as this keyboard goes".
        val volume = config.soundVolume * SOUND_SCALE
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val effect = when (key.code) {
            KeyCode.SPACE -> AudioManager.FX_KEYPRESS_SPACEBAR
            KeyCode.BACKSPACE -> AudioManager.FX_KEYPRESS_DELETE
            KeyCode.ENTER -> AudioManager.FX_KEYPRESS_RETURN
            else -> AudioManager.FX_KEYPRESS_STANDARD
        }
        audio.playSoundEffect(effect, volume)
    }

    override fun onDetachedFromWindow() {
        cancelHold()
        touches.clear()
        super.onDetachedFromWindow()
    }

    // ------------------------------------------------------------------ draw

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        for (p in placed) drawKey(canvas, p, isPressed(p))
        drawGridScrollbar(canvas)
        touches.get(previewPointerId)?.let { drawPreview(canvas, it) }
    }

    /** Shows how far into the category the grid is scrolled. Absent when it all fits. */
    private fun drawGridScrollbar(canvas: Canvas) {
        if (!layer.isPad) return
        val page = currentPage() ?: return
        val maxScroll = maxScrollRow()
        if (maxScroll <= 0) return

        val inset = dp(3f)
        val barWidth = dp(3f)
        val trackTop = gridTop + inset
        val trackHeight = gridBottom - gridTop - inset * 2f
        if (trackHeight <= 0f) return
        val right = width - inset
        val radius = barWidth / 2f

        fillPaint.color = colTextMuted
        fillPaint.alpha = 45
        scratchRect.set(right - barWidth, trackTop, right, trackTop + trackHeight)
        canvas.drawRoundRect(scratchRect, radius, radius, fillPaint)

        val thumbHeight = max(
            trackHeight * SymbolCatalog.ROWS / page.rowCount.toFloat(), dp(18f)
        )
        val thumbTop = trackTop + (trackHeight - thumbHeight) * padScrollRow / maxScroll
        fillPaint.color = colTextMuted
        scratchRect.set(right - barWidth, thumbTop, right, thumbTop + thumbHeight)
        canvas.drawRoundRect(scratchRect, radius, radius, fillPaint)
    }

    private fun drawKey(canvas: Canvas, p: PlacedKey, isPressed: Boolean) {
        val key = p.key
        if (key.code == KeyCode.NONE) return
        if (key.code == KeyCode.LABEL) return drawSettingLabel(canvas, p)
        fillPaint.color = when (key.style) {
            KeyStyle.NORMAL -> if (isPressed) colKeyPressed else colKey
            KeyStyle.FUNCTION -> if (isPressed) colFnPressed else colFn
            KeyStyle.SPACE -> if (isPressed) colSpacePressed else colSpace
            KeyStyle.ACCENT -> if (isPressed) colAccentPressed else colAccent
            KeyStyle.CLIP -> if (isPressed) colClipPressed else colClip
            KeyStyle.CODE -> if (isPressed) colAccentPressed else colAccent
        }
        if (key.code == KeyCode.PASTE) return drawClip(canvas, p)
        if (key.code == KeyCode.PASTE_CODE) return drawCode(canvas, p)
        // The shift key lights up while it is armed so the caps state is never a guess.
        if (key.code == KeyCode.SHIFT && shiftState != ShiftState.OFF) {
            fillPaint.color = if (isPressed) colAccentPressed else colAccent
        }
        canvas.drawRoundRect(p.draw, keyRadius, keyRadius, fillPaint)

        val onAccent = fillPaint.color == colAccent || fillPaint.color == colAccentPressed
        val foreground = if (onAccent) colTextOnAccent else colText

        when (key.code) {
            KeyCode.SHIFT -> drawShift(canvas, p.draw, foreground, shiftState == ShiftState.LOCKED)
            KeyCode.BACKSPACE -> drawBackspace(canvas, p.draw, foreground)
            KeyCode.ENTER -> drawEnter(canvas, p.draw, foreground)
            KeyCode.SPACE -> drawSpaceHint(canvas, p.draw)
            else -> drawLabel(canvas, p, foreground)
        }
        drawLongPressHint(canvas, p)
    }

    /**
     * The paste strip: a pill with a clipboard mark and the start of the clipboard text, cut off
     * with an ellipsis. Seeing what is about to be pasted is the whole point, so the text gets
     * every pixel left over after the icon.
     */
    private fun drawClip(canvas: Canvas, p: PlacedKey) {
        val r = p.draw
        canvas.drawRoundRect(r, r.height() / 2f, r.height() / 2f, fillPaint)

        val iconSize = r.height() * 0.46f
        // With nothing to paste the button is just the mark, centred, so it reads as "empty"
        // rather than as a button someone forgot to label.
        if (p.key.label.isEmpty()) {
            drawClipboardIcon(canvas, r.centerX(), r.centerY(), iconSize)
            return
        }

        val iconCentre = r.left + r.height() * 0.62f
        drawClipboardIcon(canvas, iconCentre, r.centerY(), iconSize)

        val textLeft = iconCentre + iconSize * 0.5f + dp(7f)
        val available = r.right - dp(12f) - textLeft
        if (available <= 0f) return

        textPaint.color = colText
        textPaint.textSize = r.height() * 0.52f
        textPaint.textAlign = Paint.Align.LEFT
        val shown = TextUtils.ellipsize(
            p.key.label, textPaint, available, TextUtils.TruncateAt.END
        )
        val fm = textPaint.fontMetrics
        canvas.drawText(
            shown, 0, shown.length, textLeft, r.centerY() - (fm.ascent + fm.descent) / 2f, textPaint
        )
        textPaint.textAlign = Paint.Align.CENTER // every other label is centred
    }

    private fun drawClipboardIcon(canvas: Canvas, cx: Float, cy: Float, size: Float) {
        iconPaint.color = colTextMuted
        iconPaint.style = Paint.Style.STROKE
        iconPaint.strokeWidth = strokeWidth * 0.75f
        val halfWidth = size * 0.36f
        val halfHeight = size * 0.5f
        scratchRect.set(cx - halfWidth, cy - halfHeight, cx + halfWidth, cy + halfHeight)
        canvas.drawRoundRect(scratchRect, size * 0.16f, size * 0.16f, iconPaint)
        iconPaint.style = Paint.Style.FILL
        scratchRect.set(
            cx - halfWidth * 0.55f, cy - halfHeight * 1.2f,
            cx + halfWidth * 0.55f, cy - halfHeight * 0.7f
        )
        canvas.drawRoundRect(scratchRect, size * 0.09f, size * 0.09f, iconPaint)
    }

    /**
     * The verification-code strip. Same pill as the clipboard, filled with the accent colour so
     * that it cannot be mistaken for the paste button that was there a moment ago — the digits
     * arrived on their own and are about to disappear on their own, and nothing else on the
     * keyboard behaves like that.
     *
     * The digits are drawn large, spaced out and bold because they are also being read off the
     * screen by hand as often as they are tapped.
     */
    private fun drawCode(canvas: Canvas, p: PlacedKey) {
        val r = p.draw
        canvas.drawRoundRect(r, r.height() / 2f, r.height() / 2f, fillPaint)

        val iconSize = r.height() * 0.46f
        val iconCentre = r.left + r.height() * 0.62f
        drawMessageIcon(canvas, iconCentre, r.centerY(), iconSize)

        var x = iconCentre + iconSize * 0.5f + dp(7f)
        val baseline = { size: Float ->
            textPaint.textSize = size
            val fm = textPaint.fontMetrics
            r.centerY() - (fm.ascent + fm.descent) / 2f
        }

        textPaint.textAlign = Paint.Align.LEFT
        textPaint.color = colTextOnAccent
        textPaint.alpha = 170
        val caption = context.getString(R.string.code_caption)
        canvas.drawText(caption, x, baseline(r.height() * 0.38f), textPaint)
        x += textPaint.measureText(caption) + dp(9f)

        textPaint.alpha = 255
        val typeface = textPaint.typeface
        textPaint.typeface = Typeface.DEFAULT_BOLD
        textPaint.letterSpacing = 0.14f
        canvas.drawText(p.key.label, x, baseline(r.height() * 0.58f), textPaint)

        textPaint.letterSpacing = 0f
        textPaint.typeface = typeface
        textPaint.textAlign = Paint.Align.CENTER // every other label is centred
    }

    /** A speech bubble: the code came from a message, and that is the only hint anyone needs. */
    private fun drawMessageIcon(canvas: Canvas, cx: Float, cy: Float, size: Float) {
        iconPaint.color = colTextOnAccent
        iconPaint.style = Paint.Style.FILL
        val halfWidth = size * 0.52f
        val halfHeight = size * 0.4f
        scratchRect.set(cx - halfWidth, cy - halfHeight, cx + halfWidth, cy + halfHeight * 0.6f)
        canvas.drawRoundRect(scratchRect, size * 0.2f, size * 0.2f, iconPaint)
        // The tail, as a small square tucked under the left of the bubble.
        scratchRect.set(
            cx - halfWidth * 0.7f, cy,
            cx - halfWidth * 0.2f, cy + halfHeight * 1.1f
        )
        canvas.drawRect(scratchRect, iconPaint)
    }

    /**
     * A settings row's text. No key is drawn behind it: it is not something to press, and the
     * only pressable things on the row should look like the only pressable things on the row.
     */
    private fun drawSettingLabel(canvas: Canvas, p: PlacedKey) {
        val r = p.draw
        val size = min(r.height() * 0.38f, dp(17f))
        val fm = textPaint.let { it.textSize = size; it.fontMetrics }
        val baseline = r.centerY() - (fm.ascent + fm.descent) / 2f

        textPaint.textAlign = Paint.Align.LEFT
        textPaint.color = colTextMuted
        canvas.drawText(p.key.label, r.left + dp(4f), baseline, textPaint)

        p.key.trailing?.let { value ->
            textPaint.textAlign = Paint.Align.RIGHT
            textPaint.color = colText
            canvas.drawText(value, r.right - dp(4f), baseline, textPaint)
        }
        textPaint.textAlign = Paint.Align.CENTER // every other label is centred
    }

    /** The small symbol in the top-right corner, shown so the hold targets are discoverable. */
    private fun drawLongPressHint(canvas: Canvas, p: PlacedKey) {
        val symbol = p.key.longPress ?: return
        if (config.hintSizeRatio <= 0f) return
        // The settings button holds a second gear; drawing it in its own corner says nothing.
        if (symbol == p.key.label) return

        textPaint.color = colTextMuted
        textPaint.textSize = p.draw.height() * config.hintSizeRatio
        // Positioned off the measured glyph so a wide one (₩, …) cannot spill over the key edge
        // however large the hint is set.
        val inset = dp(2f)
        val fm = textPaint.fontMetrics
        canvas.drawText(
            symbol,
            p.draw.right - textPaint.measureText(symbol) / 2f - inset,
            p.draw.top + inset - fm.ascent,
            textPaint
        )
    }

    private fun drawLabel(canvas: Canvas, p: PlacedKey, foreground: Int) {
        val key = p.key
        val label = if (key.isPrintable) outputOf(key) else key.label
        if (label.isEmpty()) return

        // The corner hint claims a band across the top of the key; the main label centres itself
        // in whatever is left, and shrinks once the hint is set large enough to squeeze it. That
        // keeps the two from colliding at any hint size.
        val height = p.draw.height()
        val hintBand = if (key.longPress != null) height * config.hintSizeRatio * 0.85f else 0f
        val remaining = height - hintBand

        // Emoji carry their detail in the glyph rather than in a letterform, so they get drawn
        // bigger than a letter would at the same key size. Judged from the label, not the code:
        // the toolbar's emoji button is a command key whose face happens to be an emoji.
        val emoji = Character.isSupplementaryCodePoint(label.codePointAt(0))
        val base = when {
            key.style == KeyStyle.FUNCTION -> height * 0.34f
            emoji -> min(height * 0.62f, remaining * 0.8f)
            else -> min(height * 0.44f, remaining * 0.62f)
        }
        textPaint.color = foreground
        textPaint.textSize = fitTextSize(label, p.draw.width() * 0.8f, base)

        val centre = p.draw.top + hintBand + remaining / 2f
        val fm = textPaint.fontMetrics
        canvas.drawText(label, p.draw.centerX(), centre - (fm.ascent + fm.descent) / 2f, textPaint)
    }

    private fun fitTextSize(label: String, maxWidth: Float, desired: Float): Float {
        textPaint.textSize = desired
        val measured = textPaint.measureText(label)
        return if (measured <= maxWidth) desired else desired * maxWidth / measured
    }

    /**
     * A muted centre line — enough to identify the space bar without shouting. In the symbol pad
     * the same space doubles as the page indicator, which costs no layout width.
     */
    private fun drawSpaceHint(canvas: Canvas, r: RectF) {
        val caption = currentPage()?.label
            ?: if (layer == Layer.SETTINGS) KeyboardSettings.pageName(settingsPage) else null
        if (caption != null) {
            textPaint.color = colTextMuted
            textPaint.textSize = fitTextSize(caption, r.width() * 0.8f, r.height() * 0.3f)
            val fm = textPaint.fontMetrics
            canvas.drawText(caption, r.centerX(), r.centerY() - (fm.ascent + fm.descent) / 2f, textPaint)
            return
        }
        fillPaint.color = colTextMuted
        val halfWidth = min(r.width() * 0.18f, dp(56f))
        val thickness = dp(2f)
        scratchRect.set(
            r.centerX() - halfWidth, r.centerY() - thickness / 2f,
            r.centerX() + halfWidth, r.centerY() + thickness / 2f
        )
        canvas.drawRoundRect(scratchRect, thickness, thickness, fillPaint)
    }

    private fun drawShift(canvas: Canvas, r: RectF, tint: Int, locked: Boolean) {
        val s = min(r.width(), r.height()) * 0.36f
        val cx = r.centerX()
        val cy = r.centerY() - if (locked) s * 0.12f else 0f
        iconPaint.color = tint
        iconPaint.style = Paint.Style.FILL
        iconPath.reset()
        iconPath.moveTo(cx, cy - s)
        iconPath.lineTo(cx + s, cy + s * 0.1f)
        iconPath.lineTo(cx + s * 0.45f, cy + s * 0.1f)
        iconPath.lineTo(cx + s * 0.45f, cy + s * 0.8f)
        iconPath.lineTo(cx - s * 0.45f, cy + s * 0.8f)
        iconPath.lineTo(cx - s * 0.45f, cy + s * 0.1f)
        iconPath.lineTo(cx - s, cy + s * 0.1f)
        iconPath.close()
        canvas.drawPath(iconPath, iconPaint)
        if (locked) {
            canvas.drawRect(cx - s * 0.45f, cy + s, cx + s * 0.45f, cy + s * 1.25f, iconPaint)
        }
    }

    private fun drawBackspace(canvas: Canvas, r: RectF, tint: Int) {
        val h = min(r.width(), r.height()) * 0.5f
        val w = h * 1.5f
        val cx = r.centerX()
        val cy = r.centerY()
        iconPaint.color = tint
        iconPaint.style = Paint.Style.STROKE
        iconPaint.strokeWidth = strokeWidth
        iconPaint.strokeJoin = Paint.Join.ROUND
        iconPath.reset()
        iconPath.moveTo(cx - w / 2f, cy)
        iconPath.lineTo(cx - w / 2f + h * 0.55f, cy - h / 2f)
        iconPath.lineTo(cx + w / 2f, cy - h / 2f)
        iconPath.lineTo(cx + w / 2f, cy + h / 2f)
        iconPath.lineTo(cx - w / 2f + h * 0.55f, cy + h / 2f)
        iconPath.close()
        canvas.drawPath(iconPath, iconPaint)
        val x = h * 0.2f
        canvas.drawLine(cx + x * 0.2f - x, cy - x, cx + x * 0.2f + x, cy + x, iconPaint)
        canvas.drawLine(cx + x * 0.2f - x, cy + x, cx + x * 0.2f + x, cy - x, iconPaint)
    }

    private fun drawEnter(canvas: Canvas, r: RectF, tint: Int) {
        val s = min(r.width(), r.height()) * 0.5f
        val cx = r.centerX()
        val cy = r.centerY()
        iconPaint.color = tint
        iconPaint.style = Paint.Style.STROKE
        iconPaint.strokeWidth = strokeWidth
        iconPaint.strokeJoin = Paint.Join.ROUND
        iconPath.reset()
        iconPath.moveTo(cx + s * 0.5f, cy - s * 0.5f)
        iconPath.lineTo(cx + s * 0.5f, cy + s * 0.25f)
        iconPath.lineTo(cx - s * 0.5f, cy + s * 0.25f)
        iconPath.moveTo(cx - s * 0.15f, cy - s * 0.1f)
        iconPath.lineTo(cx - s * 0.55f, cy + s * 0.25f)
        iconPath.lineTo(cx - s * 0.15f, cy + s * 0.6f)
        canvas.drawPath(iconPath, iconPaint)
    }

    /** Magnified bubble above the pressed key, clamped inside the view. */
    private fun drawPreview(canvas: Canvas, touch: Touch) {
        if (!config.previewEnabled) return
        val p = touch.placed
        val key = p.key
        if (!key.isPrintable || key.code == KeyCode.SPACE) return

        val label = if (touch.handled) key.longPress ?: outputOf(key) else outputOf(key)
        val bubbleWidth = maxOf(p.draw.width() * 1.25f, dp(44f))
        val bubbleHeight = p.draw.height() * 1.1f
        var left = p.draw.centerX() - bubbleWidth / 2f
        left = left.coerceIn(dp(2f), width - bubbleWidth - dp(2f))
        var top = p.draw.top - bubbleHeight - dp(6f)
        if (top < dp(2f)) top = p.draw.bottom + dp(6f)
        scratchRect.set(left, top, left + bubbleWidth, top + bubbleHeight)

        fillPaint.color = colPreview
        canvas.drawRoundRect(scratchRect, keyRadius, keyRadius, fillPaint)

        textPaint.color = colText
        textPaint.textSize = scratchRect.height() * 0.55f
        val fm = textPaint.fontMetrics
        canvas.drawText(
            label,
            scratchRect.centerX(),
            scratchRect.centerY() - (fm.ascent + fm.descent) / 2f,
            textPaint
        )
    }

    private companion object {
        /** Repeat cadence at speed 1.0: first fire after this, accelerating down to the floor. */
        const val REPEAT_START_MS = 400f
        const val REPEAT_FLOOR_MS = 45f

        /** What the key-sound setting is worth at the speaker. See [playClick]. */
        const val SOUND_SCALE = 0.5f
    }
}
