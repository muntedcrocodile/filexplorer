// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.text.Selection
import android.util.AttributeSet
import android.util.TypedValue
import android.view.ActionMode
import android.view.GestureDetector
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.OverScroller
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TextStyle
import com.termux.view.TerminalRenderer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Renders a [TerminalSession] and sends all typing directly to it: there is no command
 * field. Text is never echoed locally; what appears is what the program echoes.
 *
 * Gestures: drag/fling scrolls the scrollback (or sends wheel/arrow events to full-screen
 * programs), pinch changes the font size, tap focuses and shows the keyboard, long-press
 * selects (drag to extend, then Copy/Paste from the floating toolbar).
 *
 * Screen readers get the visible text, actions for the gestures and announcements of new
 * output. All of that is read from the emulator's screen, and only while a service is on.
 */
class TerminalView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    var session: TerminalSession? = null
        private set

    /** Latching Ctrl/Alt from the extra-key strip; consumed by the next key from any source. */
    var modifiers: ModifierLatch? = null

    /** Shows the user that programs changed the clipboard this many times. Without it they can't change it. */
    var onProgramCopy: ((changes: Int) -> Unit)? = null

    private val inputMethodManager get() = context.getSystemService(InputMethodManager::class.java)
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val density = resources.displayMetrics.density
    private var textSizePx: Int = prefs.getInt(PREF_TEXT_SIZE, -1).takeIf { it > 0 }
        ?: TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, DEFAULT_TEXT_SP, resources.displayMetrics).roundToInt()
    private var renderer = TerminalRenderer(textSizePx, Typeface.MONOSPACE)
    private val pad = (4 * density).roundToInt()

    /** First visible row: 0 shows the live screen, negative values look back into the transcript. */
    private var topRow = 0
    private var scrollRemainder = 0f
    private val scroller = OverScroller(context)
    private var flingLastY = 0
    private var combiningAccent = 0

    private var chosen: TextSelection? = null
    private val selection get() = chosen?.takeIf { it.isCurrent(emulator) }
    private var selecting = false
    private var draggingSelection = false
    private var dragCancelled = false
    private var actionMode: ActionMode? = null

    private var inputConnection: TerminalInputConnection? = null
    private fun resetInput(restart: Boolean = true) {
        inputConnection?.cancel()
        combiningAccent = 0
        if (restart && isAttachedToWindow && hasFocus()) inputMethodManager.restartInput(this)
    }

    private fun stopFling() {
        removeCallbacks(flingStep)
        scroller.forceFinished(true)
        scrollRemainder = 0f
    }

    private val listener = object : TerminalViewListener({ session?.isRunning == true }) {
        override fun onScreenUpdated() = this@TerminalView.onScreenUpdated()
        override fun onCopyToClipboard(text: String) = programClipboard.set(text)
        override fun onEmulatorReplaced() = forgetEmulator()
        override fun onStopped() {
            stopFling()
            resetInput(false)
            invalidate()
        }
        override fun onStarted() = startOver()
    }

    /** The input connection, the selection and what the screen reader has read belong to the old emulator. */
    private fun forgetEmulator() {
        resetInput()
        clearSelection()
        restartAnnouncer()
        resetReading()
    }

    /** Another program shows now. */
    private fun startOver() {
        stopFling()
        modifiers?.clear()
        topRow = 0
        forgetEmulator()
        invalidate()
    }

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        isHapticFeedbackEnabled = true
        contentDescription = "Terminal"
        setBackgroundColor(TerminalTheme.BG)
    }

    /** Shows [newSession] in this view (and resizes it to the view). */
    fun attach(newSession: TerminalSession) {
        if (session === newSession) return
        if (isAttachedToWindow) session?.removeListener(listener)
        session = newSession
        startOver()
        newSession.emulator.clearScrollCounter() // counted while no view was looking
        if (isAttachedToWindow) newSession.addListener(listener)
        updateSize()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        session?.addListener(listener)
        onScreenUpdated()
        accessibility.addTouchExplorationStateChangeListener(touchExplorationListener)
        updateAnnouncer(attached = true)
    }

    override fun onDetachedFromWindow() {
        // Sessions outlive views (and activities): never leave a listener behind.
        session?.removeListener(listener)
        accessibility.removeTouchExplorationStateChangeListener(touchExplorationListener)
        updateAnnouncer(attached = false)
        removeCallbacks(reportText)
        reportPending = false
        stopFling()
        resetInput(false)
        clearSelection()
        super.onDetachedFromWindow()
    }

    /** The height in which [lines] lines of text fit, in pixels, at the current text size. */
    fun heightOf(lines: Int): Int = lines * renderer.fontLineSpacing + 2 * pad

    /** How many characters fit side by side into [width] pixels at the current text size. */
    fun columnsIn(width: Int): Int = ((width - 2 * pad) / renderer.fontWidth).toInt()

    /** Called after a pinch changed the text size. */
    var onTextSize: (() -> Unit)? = null

    private val emulator: TerminalEmulator? get() = session?.emulator

    // ------------------------------------------------------------------ size and drawing

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateSize()
    }

    private fun updateSize() {
        val s = session ?: return
        if (width <= 0 || height <= 0) return
        val cols = columnsIn(width)
        val rows = (height - 2 * pad) / renderer.fontLineSpacing
        if (cols <= 0 || rows <= 0) return
        announcer?.collect(s.emulator) // resizing rearranges the rows
        s.resize(cols, rows)
        announcer?.skipToNow(s.emulator)
        topRow = topRow.coerceIn(-(s.emulator.screen.activeTranscriptRows), 0)
        invalidate()
    }

    private fun setTextSize(px: Int) {
        val clamped = px.coerceIn((MIN_TEXT_DP * density).roundToInt(), (MAX_TEXT_DP * density).roundToInt())
        if (clamped == textSizePx) return
        textSizePx = clamped
        renderer = TerminalRenderer(clamped, Typeface.MONOSPACE)
        prefs.edit().putInt(PREF_TEXT_SIZE, clamped).apply()
        updateSize()
        onTextSize?.invoke()
    }

    private fun onScreenUpdated() {
        val emu = emulator ?: return
        if (chosen != null && selection == null) clearSelection()
        val scrolled = emu.scrollCounter
        emu.clearScrollCounter()
        // Keep looking at the same transcript content while new output scrolls in.
        val minTop = -emu.screen.activeTranscriptRows
        if (topRow != 0) topRow = (topRow - scrolled).coerceIn(minTop, 0)
        selection?.let {
            it.scroll(scrolled)
            if (it.last.row < minTop) clearSelection()
        }
        invalidate()
        textChanged()
        announcer?.let {
            it.onOutput(emu, scrolled)
            scheduleAnnouncement()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val emu = emulator
        if (emu == null) {
            canvas.drawColor(TerminalTheme.BG)
            return
        }
        canvas.drawColor(emu.mColors.mCurrentColors[TextStyle.COLOR_INDEX_BACKGROUND])
        canvas.save()
        canvas.translate(pad.toFloat(), pad.toFloat())
        val (first, last) = selection?.run { first to last } ?: (NO_CELL to NO_CELL)
        renderer.render(emu, canvas, topRow, first.row, last.row, first.column, last.column)
        canvas.restore()
    }

    // ------------------------------------------------------------------ touch

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            scroller.forceFinished(true)
            return true
        }

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (selection != null) { clearSelection(); return true }
            if (e.isFromSource(InputDevice.SOURCE_MOUSE) && sendMouseClick(e)) return true
            showKeyboard()
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (selecting || draggingSelection) return true
            scrollByPixels(dy)
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (selecting || draggingSelection) return true
            flingLastY = 0
            scroller.fling(0, 0, 0, -vy.toInt(), 0, 0, Int.MIN_VALUE / 2, Int.MAX_VALUE / 2)
            postOnAnimation(flingStep)
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            if (scale.isInProgress || emulator == null) return
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            startSelection(e.x, e.y)
        }
    })

    private val flingStep = object : Runnable {
        override fun run() {
            if (!scroller.computeScrollOffset()) return
            val y = scroller.currY
            scrollByPixels((y - flingLastY).toFloat())
            flingLastY = y
            if (!scroller.isFinished) postOnAnimation(this)
        }
    }

    private val scale = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val f = detector.scaleFactor
            if (abs(f - 1f) < 0.04f) return false // accumulate until a visible step
            setTextSize((textSizePx * f).roundToInt())
            return true
        }
    })

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (emulator == null) return super.onTouchEvent(event)
        scale.onTouchEvent(event)
        if (scale.isInProgress) return true
        // The rest of a cancelled selection drag must not scroll, tap or send keys.
        if (event.actionMasked == MotionEvent.ACTION_DOWN) dragCancelled = false
        if (dragCancelled) return true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                draggingSelection = grabSelectionEnd(event.x, event.y)
                if (draggingSelection) { parent?.requestDisallowInterceptTouchEvent(true); return true }
            }
            MotionEvent.ACTION_MOVE -> if (selecting || draggingSelection) {
                extendSelection(event.x, event.y)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (selecting || draggingSelection) {
                selecting = false
                draggingSelection = false
                showSelectionToolbar()
                return true
            }
        }
        gestures.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_DOWN) parent?.requestDisallowInterceptTouchEvent(true)
        return true
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.isFromSource(InputDevice.SOURCE_CLASS_POINTER) && event.actionMasked == MotionEvent.ACTION_SCROLL) {
            val v = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
            if (v != 0f) scrollByRows(-(v * WHEEL_ROWS).roundToInt())
            return true
        }
        return super.onGenericMotionEvent(event)
    }

    private fun scrollByPixels(dy: Float) {
        scrollRemainder += dy
        val rows = (scrollRemainder / renderer.fontLineSpacing).toInt()
        if (rows == 0) return
        scrollRemainder -= rows * renderer.fontLineSpacing
        scrollByRows(rows)
    }

    /** Positive [rows] moves towards newer output. */
    private fun scrollByRows(rows: Int) {
        val emu = emulator ?: return
        if (rows == 0) return
        when {
            emu.isMouseTrackingActive -> {
                val button = if (rows < 0) TerminalEmulator.MOUSE_WHEELUP_BUTTON else TerminalEmulator.MOUSE_WHEELDOWN_BUTTON
                repeat(abs(rows)) { emu.sendMouseEvent(button, emu.cursorCol + 1, emu.cursorRow + 1, true) }
            }
            emu.isAlternateBufferActive -> {
                // Full-screen programs without mouse support (less, man): send arrow keys.
                val key = if (rows < 0) KeyEvent.KEYCODE_DPAD_UP else KeyEvent.KEYCODE_DPAD_DOWN
                emu.encode(key)?.let { session?.write(it.repeat(abs(rows))) }
            }
            else -> {
                val newTop = (topRow + rows).coerceIn(-emu.screen.activeTranscriptRows, 0)
                if (newTop != topRow) { topRow = newTop; invalidate(); textChanged() }
            }
        }
    }

    private fun cellAt(x: Float, y: Float): Cell {
        val emu = emulator!!
        val col = ((x - pad) / renderer.fontWidth).toInt().coerceIn(0, emu.mColumns - 1)
        val row = (((y - pad) / renderer.fontLineSpacing).toInt() + topRow)
            .coerceIn(-emu.screen.activeTranscriptRows, emu.mRows - 1)
        return Cell(col, row)
    }

    private fun sendMouseClick(e: MotionEvent): Boolean {
        val emu = emulator ?: return false
        if (!emu.isMouseTrackingActive) return false
        val (col, row) = cellAt(e.x, e.y)
        emu.sendMouseEvent(TerminalEmulator.MOUSE_LEFT_BUTTON, col + 1, row - topRow + 1, true)
        emu.sendMouseEvent(TerminalEmulator.MOUSE_LEFT_BUTTON, col + 1, row - topRow + 1, false)
        return true
    }

    // ------------------------------------------------------------------ selection

    private fun startSelection(x: Float, y: Float) {
        val emu = emulator ?: return
        actionMode?.finish()
        val (col, row) = cellAt(x, y)
        fun blank(column: Int) = emu.screen.getSelectedText(column, row, column, row).isBlank()
        // Start with the word under the finger, if any.
        var start = col
        var end = col
        if (!blank(col)) {
            while (start > 0 && !blank(start - 1)) start--
            while (end < emu.mColumns - 1 && !blank(end + 1)) end++
        }
        chosen = TextSelection(emu, Cell(start, row), Cell(end, row))
        emu.clearScrollCounter() // rows that scrolled while no view was looking
        selecting = true
        parent?.requestDisallowInterceptTouchEvent(true)
        invalidate()
    }

    /** If the touch is near a selection end, make the other end the anchor and drag this one. */
    private fun grabSelectionEnd(x: Float, y: Float): Boolean {
        val s = selection ?: return false
        val (col, row) = cellAt(x, y)
        fun near(end: Cell) = abs(end.column - col) <= GRAB_CELLS && abs(end.row - row) <= 1
        s.anchor = if (near(s.last)) s.first else if (near(s.first)) s.last else return false
        actionMode?.finish()
        return true
    }

    private fun extendSelection(x: Float, y: Float) {
        val cell = cellAt(x, y)
        // Drag past the edges to scroll the transcript.
        if (y < pad) scrollByRows(-1) else if (y > height - pad) scrollByRows(1)
        chosen?.moving = cell
        invalidate()
    }

    private fun copySelection() {
        selection?.run { emulator?.getSelectedText(first.column, first.row, last.column, last.row) }?.let(::copyToClipboard)
        clearSelection()
    }

    fun clearSelection() {
        val had = chosen != null
        chosen = null
        if (selecting || draggingSelection) dragCancelled = true
        selecting = false
        draggingSelection = false
        actionMode?.finish()
        if (had) invalidate()
    }

    private fun showSelectionToolbar() {
        if (selection == null) return
        actionMode?.finish()
        actionMode = startActionMode(object : ActionMode.Callback2() {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                menu.add(Menu.NONE, MENU_COPY, 0, android.R.string.copy)
                menu.add(Menu.NONE, MENU_PASTE, 1, android.R.string.paste)
                menu.add(Menu.NONE, MENU_SELECT_ALL, 2, android.R.string.selectAll)
                return true
            }

            override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
                menu.findItem(MENU_PASTE)?.isEnabled = clipboard()?.hasPrimaryClip() == true
                return true
            }

            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                when (item.itemId) {
                    MENU_COPY -> copySelection()
                    MENU_PASTE -> { clearSelection(); pasteFromClipboard() }
                    MENU_SELECT_ALL -> {
                        val emu = emulator ?: return true
                        chosen?.anchor = Cell(0, -emu.screen.activeTranscriptRows)
                        chosen?.moving = Cell(emu.mColumns - 1, emu.mRows - 1)
                        invalidate()
                        mode.invalidateContentRect()
                    }
                }
                return true
            }

            override fun onDestroyActionMode(mode: ActionMode) {
                if (actionMode === mode) actionMode = null
            }

            override fun onGetContentRect(mode: ActionMode, view: View, outRect: Rect) {
                val s = selection ?: return outRect.set(0, 0, width, height)
                fun edge(row: Int) = ((row - topRow) * renderer.fontLineSpacing + pad).coerceIn(0, height)
                val top = edge(s.first.row)
                val bottom = edge(s.last.row + 1)
                outRect.set(pad, top, width - pad, max(bottom, top + 1))
            }
        }, ActionMode.TYPE_FLOATING)
    }

    // ------------------------------------------------------------------ clipboard

    private fun clipboard(): ClipboardManager? = context.getSystemService(ClipboardManager::class.java)

    // The main handler also runs when the view is gone, so the last notice still comes.
    private val programClipboard = ProgramClipboard(
        onScreen = { onProgramCopy != null && isAttachedToWindow && isShown && windowVisibility == VISIBLE },
        write = ::copyToClipboard,
        tell = { onProgramCopy?.invoke(it) },
        post = { task, delay -> Handler(Looper.getMainLooper()).postDelayed(task, delay) },
    )

    private fun copyToClipboard(text: String) {
        clipboard()?.setPrimaryClip(ClipData.newPlainText("Terminal", text))
    }

    /** Pastes the clipboard's text (bracketed if the program enabled bracketed paste). */
    fun pasteFromClipboard() {
        val clip = clipboard()?.primaryClip ?: return
        if (clip.itemCount == 0) return
        val text = clip.getItemAt(0).coerceToText(context)?.toString() ?: return
        if (text.isEmpty()) return
        scrollToBottom()
        announcer?.onInput()
        hurryAnnouncement()
        session?.paste(text)
    }

    // ------------------------------------------------------------------ accessibility

    private val accessibility = context.getSystemService(AccessibilityManager::class.java)
    private val touchExplorationListener =
        AccessibilityManager.TouchExplorationStateChangeListener { updateAnnouncer(attached = true) }

    /** Present only while touch exploration is on. Without window focus it counts output but says nothing. */
    private var announcer: OutputAnnouncer? = null
    private val pacer = AnnouncementPacer()
    private var announcementPending = false
    private var reportPending = false
    /** Where reading by character, word or line has got to in the visible text; -1 before the first step. */
    private var readPosition = -1
    /** The text that [readPosition] refers to; empty before the first step. */
    private var readText = ""

    // Deprecated in favour of live regions, which would read the whole screen again on every change.
    @Suppress("DEPRECATION")
    private val announce = Runnable {
        announcementPending = false
        if (!hasWindowFocus()) return@Runnable
        val emu = emulator
        val text = if (emu == null) null else announcer?.run { collect(emu); take() }
        pacer.announced(SystemClock.uptimeMillis(), text?.length ?: 0)
        if (text != null && isShown) announceForAccessibility(text)
    }

    /**
     * Screen readers cache the node, so tell them that it is out of date. The event names no kind
     * of change: for a text change, TalkBack reads the whole node aloud while it has focus.
     */
    private val reportText = Runnable {
        reportPending = false
        sendAccessibility(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {}
    }

    private fun updateAnnouncer(attached: Boolean) {
        val wanted = attached && accessibility.isEnabled && accessibility.isTouchExplorationEnabled
        if (wanted == (announcer != null)) return
        removeCallbacks(announce)
        announcementPending = false
        announcer = if (wanted) OutputAnnouncer() else null
        restartAnnouncer()
    }

    private fun restartAnnouncer() {
        val emu = emulator ?: return
        announcer?.start(emu)
    }

    private fun scheduleAnnouncement() {
        if (announcementPending || !hasWindowFocus()) return
        announcementPending = true
        postDelayed(announce, pacer.delay(SystemClock.uptimeMillis()))
    }

    private fun hurryAnnouncement() {
        if (announcer == null || !pacer.hurry() || !announcementPending) return
        removeCallbacks(announce)
        announcementPending = false
        scheduleAnnouncement()
    }

    private fun textChanged() {
        if (reportPending || !isAttachedToWindow || !accessibility.isEnabled) return
        reportPending = true
        postDelayed(reportText, REPORT_INTERVAL_MS)
    }

    private inline fun sendAccessibility(type: Int, fill: (AccessibilityEvent) -> Unit) {
        if (!accessibility.isEnabled) return
        val event = AccessibilityEvent(type)
        onInitializeAccessibilityEvent(event)
        fill(event)
        parent?.requestSendAccessibilityEvent(this, event)
    }

    private fun scrollRange(emu: TerminalEmulator) = ScrollRange(
        topRow, emu.screen.activeTranscriptRows, emu.isMouseTrackingActive || emu.isAlternateBufferActive,
    )

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        val emu = emulator ?: return
        info.isClickable = true
        info.addAction(AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, "show keyboard"))
        info.addAction(AccessibilityAction(R.id.terminal_show_keyboard, "Show keyboard"))
        if (session?.isRunning == true) info.addAction(AccessibilityAction(R.id.terminal_paste, "Paste"))
        val scroll = scrollRange(emu)
        info.isScrollable = scroll.back || scroll.forward
        if (scroll.back) info.addAction(AccessibilityAction.ACTION_SCROLL_BACKWARD)
        if (scroll.forward) info.addAction(AccessibilityAction.ACTION_SCROLL_FORWARD)
        val visible = emu.visibleText(topRow)
        if (visible.isEmpty()) return
        info.addAction(AccessibilityAction(R.id.terminal_copy_visible, "Copy visible text"))
        // A content description would be read instead of the text, so the name becomes the role.
        info.contentDescription = null
        info.text = visible
        info.extras.putCharSequence(ROLE_DESCRIPTION, "Terminal")
        info.addAction(AccessibilityAction.ACTION_NEXT_AT_MOVEMENT_GRANULARITY)
        info.addAction(AccessibilityAction.ACTION_PREVIOUS_AT_MOVEMENT_GRANULARITY)
        info.removeAction(AccessibilityAction.ACTION_SET_SELECTION)
        info.movementGranularities = AccessibilityNodeInfo.MOVEMENT_GRANULARITY_CHARACTER or
            AccessibilityNodeInfo.MOVEMENT_GRANULARITY_WORD or AccessibilityNodeInfo.MOVEMENT_GRANULARITY_LINE or
            AccessibilityNodeInfo.MOVEMENT_GRANULARITY_PARAGRAPH
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        when (action) {
            AccessibilityNodeInfo.ACTION_CLICK, R.id.terminal_show_keyboard -> { showKeyboard(); return true }
            R.id.terminal_paste -> {
                if (session?.isRunning != true || clipboard()?.hasPrimaryClip() != true) return false
                pasteFromClipboard()
                return true
            }
            R.id.terminal_copy_visible -> {
                val visible = emulator?.visibleText(topRow).orEmpty()
                if (visible.isEmpty()) return false
                copyToClipboard(visible)
                return true
            }
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> return scrollPage(forward = false)
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> return scrollPage(forward = true)
            AccessibilityNodeInfo.ACTION_NEXT_AT_MOVEMENT_GRANULARITY -> return readStep(action, arguments)
            AccessibilityNodeInfo.ACTION_PREVIOUS_AT_MOVEMENT_GRANULARITY -> return readStep(action, arguments)
            AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS -> resetReading()
        }
        return super.performAccessibilityAction(action, arguments)
    }

    /** Scrolls the transcript by a page, keeping one row in view. */
    private fun scrollPage(forward: Boolean): Boolean {
        val emu = emulator ?: return false
        val range = scrollRange(emu)
        val possible = if (forward) range.forward else range.back
        if (!possible) return false
        stopFling()
        val before = topRow
        val page = max(1, emu.mRows - 1)
        scrollByRows(if (forward) page else -page)
        resetReading()
        val history = emu.screen.activeTranscriptRows
        sendAccessibility(AccessibilityEvent.TYPE_VIEW_SCROLLED) { event ->
            event.scrollY = (history + topRow) * renderer.fontLineSpacing
            event.maxScrollY = history * renderer.fontLineSpacing
            event.scrollDeltaY = (topRow - before) * renderer.fontLineSpacing
        }
        return true
    }

    private fun resetReading() {
        readPosition = -1
        readText = ""
    }

    private fun readStep(step: Int, arguments: Bundle?): Boolean {
        val granularity = arguments?.getInt(AccessibilityNodeInfo.ACTION_ARGUMENT_MOVEMENT_GRANULARITY_INT) ?: return false
        val visible = emulator?.visibleText(topRow) ?: return false
        val forward = step == AccessibilityNodeInfo.ACTION_NEXT_AT_MOVEMENT_GRANULARITY
        val known = if (readPosition < 0) -1 else TextSteps.follow(readText, readPosition, visible)
        val from = if (known >= 0) known else if (forward) 0 else visible.length
        val piece = TextSteps.step(visible, granularity, from, forward) ?: return false
        readPosition = if (forward) piece.last + 1 else piece.first
        readText = visible
        sendAccessibility(AccessibilityEvent.TYPE_VIEW_TEXT_TRAVERSED_AT_MOVEMENT_GRANULARITY) { event ->
            event.contentDescription = null // the positions below refer to the text
            event.text.add(visible)
            event.fromIndex = piece.first
            event.toIndex = piece.last + 1
            event.movementGranularity = granularity
            event.action = step
        }
        return true
    }

    // ------------------------------------------------------------------ keyboard

    fun showKeyboard() {
        if (!hasFocus()) requestFocus()
        inputMethodManager.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun scrollToBottom() {
        if (topRow != 0) { topRow = 0; invalidate(); textChanged() }
        if (selection != null) clearSelection()
    }

    private fun TerminalEmulator.encode(keyCode: Int, ctrl: Boolean = false, alt: Boolean = false, shift: Boolean = false) =
        TerminalKeys.encodeKey(keyCode, ctrl, alt, shift, isCursorKeysApplicationMode, isKeypadApplicationMode)

    /** Sends already-encoded input to the program (used by keys and the extra-key strip). */
    fun sendInput(text: String) {
        val s = session ?: return
        if (text.isEmpty() || !s.isRunning) return
        scrollToBottom()
        announcer?.onInput(text)
        hurryAnnouncement()
        s.write(text)
    }

    /** Sends an extra-strip key after any pending word; the latched modifiers apply only to the key. */
    fun sendExtraKey(key: TerminalKeys.Extra) {
        if (key.isModifier) return
        val emu = emulator ?: return
        val current = inputConnection
        sendAfterComposition(
            composing = current?.takeIf { it.hasComposition() }?.composition,
            modifiers = modifiers,
            encodeKey = { ctrl, alt ->
                TerminalKeys.encodeExtra(key, ctrl, alt, emu.isCursorKeysApplicationMode, emu.isKeypadApplicationMode)
            },
            send = { if (emulator === emu) sendInput(it) },
            restart = { if (inputConnection === current) resetInput() },
        )
    }

    /** Only ordinary IME commits use the latch on the first character. */
    private fun sendCommittedText(text: CharSequence) {
        if (text.isEmpty()) return
        val (ctrl, alt) = modifiers?.consume() ?: (false to false)
        sendInput(TerminalKeys.encodeText(text, ctrl, alt))
    }

    private fun sendDelete(count: Int) {
        if (count <= 0) return
        val (ctrl, alt) = modifiers?.consume() ?: (false to false)
        val emu = emulator ?: return
        val one = emu.encode(KeyEvent.KEYCODE_DEL, ctrl, alt) ?: "\u007f"
        sendInput(one.repeat(count))
    }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        // As a visible password: no autocorrect, suggestions or learning.
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_ENTER_ACTION or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or
            EditorInfo.IME_ACTION_NONE
        outAttrs.initialSelStart = 0
        outAttrs.initialSelEnd = 0
        resetInput(false)
        return TerminalInputConnection().also { inputConnection = it }
    }

    // Each connection belongs to one binding and one transport generation.
    // Never draw candidates locally: the peer may have disabled tty echo.
    private inner class TerminalInputConnection : BaseInputConnection(this@TerminalView, true) {
        private val generation = emulator
        private fun active() = inputConnection === this && generation === emulator &&
            isAttachedToWindow && hasFocus() && hasWindowFocus() && session?.isRunning == true

        val composition = TerminalComposition(
            active = ::active,
            text = { editable },
            clear = {
                super.finishComposingText()
                editable?.clear()
            },
            send = this@TerminalView::sendCommittedText,
        )

        fun hasComposition() = editable?.isNotEmpty() == true

        fun cancel() {
            if (inputConnection === this) inputConnection = null
            composition.cancel()
        }

        override fun commitText(text: CharSequence?, newCursorPosition: Int) =
            composition.commit(text ?: "")

        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean =
            active() && super.setComposingText(text, newCursorPosition)

        override fun finishComposingText() = composition.commit()

        // BaseInputConnection would queue this event for delivery to a future binding.
        override fun sendKeyEvent(event: KeyEvent): Boolean =
            active() && this@TerminalView.dispatchKeyEvent(event)

        /** The part of the pending word before its cursor. */
        private fun pending() = editable?.run { substring(0, max(0, Selection.getSelectionStart(this))) }.orEmpty()

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int) =
            delete(beforeLength, pending().length) { super.deleteSurroundingText(it, 0) }

        override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int) =
            delete(beforeLength, pending().run { codePointCount(0, length) }) { super.deleteSurroundingTextInCodePoints(it, 0) }

        /** Deletes in the word that is [pending] first, and the rest in the program. */
        private fun delete(count: Int, pending: Int, inWord: (Int) -> Unit): Boolean {
            if (!active()) return false
            val local = min(count, pending)
            if (local > 0) inWord(local)
            sendDelete(count - local)
            invalidate()
            return true
        }

        override fun performEditorAction(actionCode: Int): Boolean =
            sendAfterComposition(composition, null, { _, _ -> "\r" }, this@TerminalView::sendInput) {}

        override fun closeConnection() {
            cancel()
            super.closeConnection()
        }
    }

    override fun onKeyMultiple(keyCode: Int, repeatCount: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_UNKNOWN && event.characters != null) {
            sendCommittedText(event.characters)
            return true
        }
        return super.onKeyMultiple(keyCode, repeatCount, event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val emu = emulator ?: return super.onKeyDown(keyCode, event)
        if (keyCode == KeyEvent.KEYCODE_BACK || event.isSystem && keyCode != KeyEvent.KEYCODE_ENTER) {
            return super.onKeyDown(keyCode, event)
        }
        if (KeyEvent.isModifierKey(keyCode)) return super.onKeyDown(keyCode, event)
        // Terminal clipboard shortcuts.
        if (event.isCtrlPressed && event.isShiftPressed) {
            when (keyCode) {
                KeyEvent.KEYCODE_V -> { pasteFromClipboard(); return true }
                KeyEvent.KEYCODE_C -> { copySelection(); return true }
            }
        }
        if (event.isShiftPressed && keyCode == KeyEvent.KEYCODE_INSERT) { pasteFromClipboard(); return true }

        val meta = event.metaState
        // Right Alt is AltGr (produces characters on many layouts); left Alt is Meta.
        val leftAlt = meta and KeyEvent.META_ALT_LEFT_ON != 0
        val shift = event.isShiftPressed
        val composing = inputConnection?.takeIf { it.hasComposition() }?.composition
        if (composing != null && (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER)) {
            val sent = sendAfterComposition(composing, modifiers, { latchCtrl, latchAlt ->
                emu.encode(keyCode, event.isCtrlPressed || latchCtrl, leftAlt || latchAlt, shift)
            }, ::sendInput) {}
            if (sent) return true
        }
        val ctrl = event.isCtrlPressed || modifiers?.ctrlActive == true
        val alt = leftAlt || modifiers?.altActive == true

        emu.encode(keyCode, ctrl, alt, shift)?.let {
            modifiers?.consume()
            sendInput(it)
            return true
        }

        var charMeta = meta and (KeyEvent.META_CTRL_MASK or KeyEvent.META_META_MASK).inv()
        if (leftAlt) charMeta = charMeta and (KeyEvent.META_ALT_LEFT_ON or KeyEvent.META_ALT_ON).inv()
        val uc = event.getUnicodeChar(charMeta)
        if (uc == 0) return super.onKeyDown(keyCode, event)
        if (uc and KeyCharacterMap.COMBINING_ACCENT != 0) {
            combiningAccent = uc and KeyCharacterMap.COMBINING_ACCENT_MASK
            return true
        }
        var cp = uc
        if (combiningAccent != 0) {
            val combined = KeyCharacterMap.getDeadChar(combiningAccent, cp)
            if (combined != 0) cp = combined
            combiningAccent = 0
        }
        modifiers?.consume()
        sendInput(TerminalKeys.encodeCodePoint(cp, ctrl, alt))
        return true
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        if (!gainFocus) resetInput(false)
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        resetInput(restart = hasWindowFocus)
        if (hasWindowFocus && announcer != null) scheduleAnnouncement() // output that arrived meanwhile
    }

    private companion object {
        const val PREFS = "filexplorer_terminal_view"
        const val PREF_TEXT_SIZE = "text_size_px"
        const val DEFAULT_TEXT_SP = 13f
        const val MIN_TEXT_DP = 6f
        const val MAX_TEXT_DP = 36f
        const val WHEEL_ROWS = 3f
        const val GRAB_CELLS = 2
        val NO_CELL = Cell(-1, -1)
        const val REPORT_INTERVAL_MS = 100L
        /** androidx's key for a role description; the platform has no setter. */
        const val ROLE_DESCRIPTION = "AccessibilityNodeInfo.roleDescription"
        const val MENU_COPY = 1
        const val MENU_PASTE = 2
        const val MENU_SELECT_ALL = 3
    }
}

/** A preceding listener can reattach synchronously and recreate the focused editor
 * before the old exit notification reaches the view. */
internal abstract class TerminalViewListener(private val running: () -> Boolean) : TerminalSession.Listener {
    final override fun onExit(code: Int) {
        if (!running()) onStopped()
    }

    abstract fun onStopped()
}

/**
 * Sends the pending word and the key that ends it as one write, so the input queue admits
 * both or neither. The word bypasses [modifiers]; Ctrl/Alt apply only to the key. The word
 * is committed before [restart] resynchronises the IME. A stale composition sends nothing,
 * keeps the latch and returns false.
 */
internal inline fun sendAfterComposition(
    composing: TerminalComposition?,
    modifiers: ModifierLatch?,
    encodeKey: (ctrl: Boolean, alt: Boolean) -> String?,
    send: (String) -> Unit,
    restart: () -> Unit,
): Boolean {
    val word = if (composing == null) "" else composing.finish() ?: return false
    val (ctrl, alt) = modifiers?.consume() ?: (false to false)
    val out = TerminalKeys.encodeText(word) + encodeKey(ctrl, alt).orEmpty()
    if (out.isNotEmpty()) send(out)
    if (word.isNotEmpty()) restart()
    return true
}

/** One connection's editable. A lifecycle cancellation must never flush pending text. */
internal class TerminalComposition(
    private val active: () -> Boolean,
    private val text: () -> CharSequence?,
    private val clear: () -> Unit,
    private val send: (String) -> Unit,
) {
    fun cancel() = clear()

    fun finish(replacement: CharSequence? = null): String? {
        if (!active()) return null
        // Snapshot before clearing, including when the IME passes the editable itself.
        val value = (replacement ?: text())?.toString().orEmpty()
        clear()
        return value
    }

    fun commit(replacement: CharSequence? = null): Boolean {
        val value = finish(replacement) ?: return false
        if (value.isNotEmpty()) send(value)
        return true
    }
}
