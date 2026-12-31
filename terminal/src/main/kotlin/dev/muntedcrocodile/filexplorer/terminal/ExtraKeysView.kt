// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * The two-row extra-key strip: ESC / - HOME ↑ END PGUP, then TAB CTRL ALT ← ↓ → PGDN.
 * Beside the terminal it is a block of two rows of five larger keys instead, see [standBeside] and [KeySide].
 *
 * Keys are not focusable, so tapping them never takes focus from the [TerminalView] or
 * hides the soft keyboard. CTRL/ALT latch for the next key from any source (tap), or lock
 * until tapped again (long press); their state is shown and announced. Arrow and page
 * keys repeat while held. Keys are encoded for the terminal's current modes at send time.
 */
@SuppressLint("ViewConstructor")
class ExtraKeysView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : LinearLayout(context, attrs) {

    var terminalView: TerminalView? = null
        set(value) {
            field = value
            value?.modifiers = latch
        }

    /** Shared with the attached [TerminalView]. */
    val latch = ModifierLatch()

    private val density = resources.displayMetrics.density

    /** How many rows of keys show. A single one is the lower row, with TAB, CTRL, ALT and the arrows. */
    var rows = TerminalKeys.Extra.ROWS.size
        set(value) {
            if (field == value) return
            field = value
            showRows()
        }

    private fun showRows() {
        val shown = if (side == null) rows else childCount
        for (i in 0 until childCount) getChildAt(i).visibility = if (i >= childCount - shown) VISIBLE else GONE
        visibility = if (shown > 0) VISIBLE else GONE
    }

    /** The side of the terminal on which the keys stand, or null for the strip below it. */
    var side: KeySide? = null
        private set

    /** Whether the block beside the terminal shows its second keys. */
    private var more = false

    /**
     * Puts the keys on [side] of the terminal in [height] pixels, [edge] pixels away from the edge of the screen,
     * or back into the strip with null. CTRL and ALT keep their state.
     */
    fun standBeside(side: KeySide?, edge: Int = 0, height: Int = 0) {
        if (side != this.side) {
            this.side = side
            more = false
            arrange()
        }
        if (side == null) return
        setPadding(if (side == KeySide.LEFT) edge else 0, 0, if (side == KeySide.RIGHT) edge else 0, 0)
        val line = minOf((SIDE_KEY_HIGHEST_DP * density).roundToInt(), height / childCount)
        for (i in 0 until childCount) getChildAt(i).let {
            if (it.layoutParams.height != line) it.layoutParams = it.layoutParams.apply { this.height = line }
        }
    }

    /** What the block takes beside the terminal in pixels. */
    fun widthBeside(edge: Int): Int = edge + KeySide.RIGHT.rows[0].size * (SIDE_KEY_DP * density).roundToInt()

    /** The least height of the block: its keys are never lower than those of the strip. */
    val leastHeightBeside: Int get() = KeySide.RIGHT.rows.size * ((KEY_DP * density).roundToInt() + 2 * (1 * density).roundToInt())

    /** What [rows] rows of keys take in pixels. */
    fun heightOf(rows: Int): Int =
        if (rows == 0) 0 else rows * ((KEY_DP * density).roundToInt() + 2 * (1 * density).roundToInt()) + 2 * (3 * density).roundToInt()

    private val keyViews = HashMap<TerminalKeys.Extra, TextView>()
    private val onLatchChanged: () -> Unit = { refreshModifiers() }

    init {
        orientation = VERTICAL
        isFocusable = false
        setBackgroundColor(TerminalTheme.PANEL)
        for (key in TerminalKeys.Extra.entries) keyViews[key] = makeKey(key)
        arrange()
        refreshModifiers()
    }

    /** Puts the same keys into new rows, for the strip or for the block. */
    private fun arrange() {
        for (i in 0 until childCount) (getChildAt(i) as LinearLayout).removeAllViews() // Also ends a touch on a key.
        removeAllViews()
        fun line() = LinearLayout(context).apply { orientation = HORIZONTAL; isFocusable = false }
        val beside = side
        if (beside == null) {
            gravity = Gravity.TOP or Gravity.START
            val p = (3 * density).roundToInt()
            setPadding((4 * density).roundToInt(), p, (4 * density).roundToInt(), p)
            for (row in TerminalKeys.Extra.ROWS) {
                val line = line()
                for (key in row) line.addView(keyViews.getValue(key).apply { visibility = VISIBLE }, keyParams())
                addView(line, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            }
            menuKey?.let { (getChildAt(childCount - 1) as LinearLayout).addView(it, keyParams()) }
        } else {
            gravity = Gravity.CENTER_VERTICAL
            for (row in beside.rows) {
                val line = line().apply { isBaselineAligned = false }
                for (place in row) when (place) {
                    SideKey.MORE -> line.addView(moreKey, sideKeyParams())
                    SideKey.MENU -> line.addView(menuKey ?: Space(context), sideKeyParams())
                    else -> for (key in listOfNotNull(place.key, place.second)) line.addView(keyViews.getValue(key), sideKeyParams())
                }
                addView(line, LayoutParams(LayoutParams.WRAP_CONTENT, 0))
            }
            showPage()
        }
        showMenuPlace()
        showRows()
    }

    /** Only changes which keys are visible, so that a screen reader stays on the key that was tapped. */
    private fun showPage() {
        for (place in SideKey.entries) for (key in listOfNotNull(place.key, place.second)) {
            keyViews.getValue(key).visibility = if (key == place.shown(more)) VISIBLE else GONE
        }
        moreKey.background = keyBackground(if (more) ModifierLatch.State.ONCE else ModifierLatch.State.OFF)
        moreKey.setTextColor(if (more) TerminalTheme.FOCUS else TerminalTheme.ACCENT_TEXT)
        moreKey.stateDescription = if (more) "on" else "off"
    }

    private val moreKey: TextView by lazy {
        plainKey(MORE_KEY).apply {
            contentDescription = "More keys"
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                more = !more
                showPage()
            }
        }
    }

    /** A key of the app at the end of the lower row, or null if it was never shown. */
    var menuKey: TextView? = null
        private set
    private var menuShown = false

    /** Without the menu key its place in the block stays empty, so that the arrows keep theirs. */
    private fun showMenuPlace() {
        menuKey?.visibility = if (menuShown) VISIBLE else if (side == null) GONE else INVISIBLE
    }

    /** Shows the key for a menu of the app in [color], read to screen readers as [description], or takes it away with null. */
    fun showMenuKey(description: String?, color: Int, onTap: () -> Unit) {
        menuShown = description != null
        if (description == null) return showMenuPlace()
        val key = menuKey ?: plainKey(MENU_KEY).apply {
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
        }.also { menuKey = it; arrange() }
        showMenuPlace()
        key.setTextColor(color)
        key.contentDescription = description
        key.setOnClickListener { it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP); onTap() }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        latch.addListener(onLatchChanged)
        refreshModifiers()
    }

    override fun onDetachedFromWindow() {
        latch.removeListener(onLatchChanged)
        super.onDetachedFromWindow()
    }

    private fun keyParams() = LayoutParams(0, (KEY_DP * density).roundToInt(), 1f).apply {
        val m = (1 * density).roundToInt()
        setMargins(m, m, m, m)
    }

    private fun sideKeyParams() = LayoutParams((SIDE_KEY_DP * density).roundToInt() - 2 * (1 * density).roundToInt(), LayoutParams.MATCH_PARENT).apply {
        val m = (1 * density).roundToInt()
        setMargins(m, m, m, m)
    }

    private fun plainKey(label: String): TextView = TextView(context).apply {
        text = label
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        // At large font sizes "HOME" would wrap and lose a letter in a key of fixed size.
        maxLines = 1
        setAutoSizeTextTypeUniformWithConfiguration(6, 11, 1, TypedValue.COMPLEX_UNIT_SP)
        typeface = Typeface.MONOSPACE
        setTextColor(TerminalTheme.FG)
        isFocusable = false
        isFocusableInTouchMode = false
        isClickable = true
        isSoundEffectsEnabled = false
        background = keyBackground(ModifierLatch.State.OFF)
        accessibilityDelegate = object : AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: android.view.View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = android.widget.Button::class.java.name
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun makeKey(key: TerminalKeys.Extra): TextView = plainKey(key.label).apply {
        contentDescription = key.description
        isLongClickable = key.isModifier
        accessibilityDelegate = object : AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: android.view.View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = android.widget.Button::class.java.name
                if (key.isModifier) {
                    info.isCheckable = true
                    info.isChecked = state(key) != ModifierLatch.State.OFF
                }
            }
        }
        if (key.isModifier) {
            setOnClickListener { latch.tap(key); performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP) }
            setOnLongClickListener {
                latch.lock(key)
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                true
            }
        } else {
            setOnTouchListener(RepeatingTouch(key))
            // Accessibility services activate via performClick.
            setOnClickListener { press(key) }
        }
    }

    private fun press(key: TerminalKeys.Extra) {
        terminalView?.sendExtraKey(key)
    }

    /** Fires on touch-down (and repeats for arrows/pages) instead of on release, like a keyboard. */
    private inner class RepeatingTouch(private val key: TerminalKeys.Extra) : OnTouchListener {
        private var repeating: Runnable? = null

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouch(v: android.view.View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    press(key)
                    if (key.repeats) {
                        val r = object : Runnable {
                            override fun run() { press(key); v.postDelayed(this, REPEAT_INTERVAL_MS) }
                        }
                        repeating = r
                        v.postDelayed(r, ViewConfiguration.getLongPressTimeout().toLong())
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    repeating?.let { v.removeCallbacks(it) }
                    repeating = null
                }
            }
            return true
        }
    }

    private fun state(key: TerminalKeys.Extra) = if (key == TerminalKeys.Extra.CTRL) latch.ctrl else latch.alt

    private fun refreshModifiers() {
        for (key in listOf(TerminalKeys.Extra.CTRL, TerminalKeys.Extra.ALT)) {
            val v = keyViews[key] ?: continue
            val s = state(key)
            v.background = keyBackground(s)
            v.setTextColor(if (s == ModifierLatch.State.OFF) TerminalTheme.FG else TerminalTheme.FOCUS)
            v.setTypeface(Typeface.MONOSPACE, if (s == ModifierLatch.State.LOCKED) Typeface.BOLD else Typeface.NORMAL)
            v.stateDescription = when (s) {
                ModifierLatch.State.OFF -> "off"
                ModifierLatch.State.ONCE -> "on for next key"
                ModifierLatch.State.LOCKED -> "locked on"
            }
        }
    }

    /** Off: outlined; armed for the next key: accent tint; locked: strong fill + focus outline. */
    private fun keyBackground(state: ModifierLatch.State) = GradientDrawable().apply {
        cornerRadius = 5 * density
        val stroke = (1 * density).roundToInt().coerceAtLeast(1)
        when (state) {
            ModifierLatch.State.OFF -> { setColor(TerminalTheme.BG); setStroke(stroke, TerminalTheme.BORDER) }
            ModifierLatch.State.ONCE -> { setColor(blend(TerminalTheme.BG, TerminalTheme.ACCENT, 0.25f)); setStroke(stroke, TerminalTheme.ACCENT) }
            ModifierLatch.State.LOCKED -> { setColor(blend(TerminalTheme.BG, TerminalTheme.ACCENT, 0.55f)); setStroke(2 * stroke, TerminalTheme.FOCUS) }
        }
    }

    private fun blend(a: Int, b: Int, t: Float): Int {
        fun ch(shift: Int) = (((a shr shift) and 0xff) * (1 - t) + ((b shr shift) and 0xff) * t).roundToInt()
        return (0xff shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    companion object {
        const val MENU_KEY = ">_"
        const val MORE_KEY = "•••"
        const val SIDE_KEY_DP = 48
        private const val SIDE_KEY_HIGHEST_DP = 52
        private const val REPEAT_INTERVAL_MS = 60L
        private const val KEY_DP = 32
    }
}
