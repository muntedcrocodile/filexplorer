// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import android.content.Context
import android.graphics.Typeface
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.compose.ui.graphics.toArgb
import dev.muntedcrocodile.filexplorer.ui.Fx
import io.github.rosemoe.sora.widget.compositionBounds
import io.github.rosemoe.sora.widget.pasteConnection
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import io.github.rosemoe.sora.lang.EmptyLanguage
import io.github.rosemoe.sora.lang.Language
import io.github.rosemoe.sora.lang.analysis.AnalyzeManager
import io.github.rosemoe.sora.lang.analysis.AsyncIncrementalAnalyzeManager
import io.github.rosemoe.sora.lang.analysis.IncrementalAnalyzeManager.LineTokenizeResult
import io.github.rosemoe.sora.lang.completion.CompletionPublisher
import io.github.rosemoe.sora.lang.format.Formatter
import io.github.rosemoe.sora.lang.smartEnter.NewlineHandler
import io.github.rosemoe.sora.lang.styling.CodeBlock
import io.github.rosemoe.sora.lang.styling.Span
import io.github.rosemoe.sora.lang.styling.SpanFactory
import io.github.rosemoe.sora.lang.styling.TextStyle
import io.github.rosemoe.sora.text.CharPosition
import io.github.rosemoe.sora.text.Content
import io.github.rosemoe.sora.text.ContentReference
import io.github.rosemoe.sora.widget.CodeEditor
import io.github.rosemoe.sora.widget.SymbolPairMatch
import io.github.rosemoe.sora.widget.component.EditorAutoCompletion
import io.github.rosemoe.sora.widget.schemes.EditorColorScheme

/** Disable a broken grammar for this editor. Cancellation and VM failures must propagate. */
internal class HighlightSession(
    private val tokenize: (CharSequence, Int) -> LineTokens,
    private val warn: (Throwable) -> Unit,
) {
    private val failed = AtomicBoolean()
    private val plain = LineTokens(emptyList(), 0)

    fun line(text: CharSequence, state: Int): LineTokens {
        if (failed.get()) return plain
        return try {
            tokenize(text, state)
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            disable(e)
        } catch (e: LinkageError) {
            disable(e)
        }
    }

    private fun disable(e: Throwable): LineTokens {
        if (failed.compareAndSet(false, true)) warn(e)
        return plain
    }
}

/** Connects the line lexer in [Syntax] to sora-editor's incremental, background highlighter. */
internal class SyntaxLanguage(private val syntax: Syntax) : Language {
    private val manager = Analyzer(syntax)

    override fun getAnalyzeManager(): AnalyzeManager = manager
    override fun getInterruptionLevel() = Language.INTERRUPTION_LEVEL_STRONG
    override fun requireAutoComplete(content: ContentReference, position: CharPosition, publisher: CompletionPublisher, extraArguments: Bundle) = Unit
    override fun getIndentAdvance(content: ContentReference, line: Int, column: Int) = 0
    override fun useTab() = false
    override fun getFormatter(): Formatter = EmptyLanguage.EmptyFormatter.INSTANCE
    override fun getSymbolPairs(): SymbolPairMatch = EmptyLanguage.EMPTY_SYMBOL_PAIRS
    override fun getNewlineHandlers(): Array<NewlineHandler> = emptyArray()
    override fun destroy() = manager.destroy()

    private class Analyzer(private val syntax: Syntax) : AsyncIncrementalAnalyzeManager<Int, Token>() {
        private val highlighter = HighlightSession(syntax::tokenize) {
            android.util.Log.w("FXEditor", "Highlighter disabled: ${it.javaClass.simpleName}")
        }

        override fun getInitialState() = 0
        override fun stateEquals(state: Int?, another: Int?) = state == another
        override fun tokenizeLine(line: CharSequence, state: Int, lineIndex: Int): LineTokenizeResult<Int, Token> {
            val r = highlighter.line(line, state)
            return LineTokenizeResult(r.endState, r.tokens)
        }

        override fun generateSpansForLine(tokens: LineTokenizeResult<Int, Token>): List<Span> =
            (tokens.tokens ?: emptyList()).map { SpanFactory.obtain(it.column, styleOf(it.kind)) }.ifEmpty {
                listOf(SpanFactory.obtain(0, styleOf(Tok.PLAIN)))
            }

        override fun computeBlocks(text: Content, delegate: CodeBlockAnalyzeDelegate): List<CodeBlock> = emptyList()
        override fun onAbandonState(state: Int?) = Unit
        override fun onAddState(state: Int?) = Unit
    }

    companion object {
        private fun styleOf(kind: Tok): Long = when (kind) {
            Tok.PLAIN -> TextStyle.makeStyle(EditorColorScheme.TEXT_NORMAL)
            Tok.KEYWORD -> TextStyle.makeStyle(EditorColorScheme.KEYWORD, 0, true, false, false)
            Tok.TYPE -> TextStyle.makeStyle(EditorColorScheme.IDENTIFIER_NAME)
            Tok.LITERAL, Tok.NUMBER -> TextStyle.makeStyle(EditorColorScheme.LITERAL)
            Tok.STRING -> TextStyle.makeStyle(EditorColorScheme.ATTRIBUTE_VALUE)
            Tok.COMMENT -> TextStyle.makeStyle(EditorColorScheme.COMMENT, 0, false, true, false)
            Tok.META -> TextStyle.makeStyle(EditorColorScheme.ANNOTATION)
            Tok.FUNCTION -> TextStyle.makeStyle(EditorColorScheme.FUNCTION_NAME)
            Tok.TAG -> TextStyle.makeStyle(EditorColorScheme.HTML_TAG)
            Tok.ATTR -> TextStyle.makeStyle(EditorColorScheme.ATTRIBUTE_NAME)
            Tok.KEY -> TextStyle.makeStyle(EditorColorScheme.IDENTIFIER_VAR)
            Tok.HEADING -> TextStyle.makeStyle(EditorColorScheme.KEYWORD, 0, true, false, false)
            Tok.VARIABLE -> TextStyle.makeStyle(EditorColorScheme.ANNOTATION)
        }
    }
}

/** Ledger dark/green editor palette. */
internal class LedgerScheme : EditorColorScheme(true) {
    override fun applyDefault() {
        super.applyDefault()
        val bg = 0xFF0F1418.toInt()
        val panel = 0xFF161D23.toInt()
        val fg = 0xFFE2E8EE.toInt()
        val muted = Fx.muted.toArgb()
        val accent = 0xFF34D399.toInt()
        setColor(WHOLE_BACKGROUND, bg)
        setColor(TEXT_NORMAL, fg)
        setColor(LINE_NUMBER_BACKGROUND, panel)
        setColor(LINE_NUMBER_PANEL, panel)
        setColor(LINE_NUMBER_PANEL_TEXT, fg)
        setColor(LINE_NUMBER, muted)
        setColor(LINE_NUMBER_CURRENT, accent)
        setColor(LINE_DIVIDER, 0xFF28333D.toInt())
        setColor(CURRENT_LINE, 0xFF161D23.toInt())
        setColor(SELECTION_INSERT, accent)
        setColor(SELECTION_HANDLE, accent)
        setColor(SELECTED_TEXT_BACKGROUND, 0x66059669)
        setColor(MATCHED_TEXT_BACKGROUND, 0x55F59E0B)
        setColor(UNDERLINE, accent)
        setColor(SCROLL_BAR_THUMB, 0x667C8B98)
        setColor(SCROLL_BAR_THUMB_PRESSED, accent)
        setColor(BLOCK_LINE, 0xFF28333D.toInt())
        setColor(BLOCK_LINE_CURRENT, 0xFF3A4753.toInt())
        setColor(NON_PRINTABLE_CHAR, 0xFF3A4753.toInt())
        setColor(HIGHLIGHTED_DELIMITERS_FOREGROUND, accent)
        setColor(TEXT_ACTION_WINDOW_BACKGROUND, panel)
        setColor(TEXT_ACTION_WINDOW_ICON_COLOR, fg)
        setColor(KEYWORD, accent)
        setColor(IDENTIFIER_NAME, 0xFF67E8F9.toInt())
        setColor(LITERAL, 0xFFFCA5A5.toInt())
        setColor(ATTRIBUTE_VALUE, 0xFFFCD34D.toInt())
        setColor(COMMENT, Fx.codeComment.toArgb())
        setColor(ANNOTATION, 0xFFC4B5FD.toInt())
        setColor(FUNCTION_NAME, 0xFF93C5FD.toInt())
        setColor(HTML_TAG, accent)
        setColor(ATTRIBUTE_NAME, 0xFF67E8F9.toInt())
        setColor(IDENTIFIER_VAR, 0xFF93C5FD.toInt())
        setColor(OPERATOR, fg)
    }
}

internal open class BudgetCodeEditor(context: Context?) : CodeEditor(context) {
    private fun budgetConnection(target: InputConnection): BudgetInputConnection? {
        val content = text as? BoundedContent ?: return null
        return BudgetInputConnection(target, content, { isEditable && text === content },
            { cursor.left to cursor.right }, { compositionBounds() })
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? =
        super.onCreateInputConnection(outAttrs)?.let { budgetConnection(it) }

    // Sora's clipboard action commits through its private connection directly.
    override fun pasteText(value: CharSequence?) {
        if (value != null && budgetConnection(pasteConnection() ?: return)?.permitsPaste(value) == true) super.pasteText(value)
    }

    // Sora's default accessibility action replaces the Content object, bypassing both
    // the memory budget and the normal unsaved-change event.
    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        if (action != AccessibilityNodeInfo.ACTION_SET_TEXT) return super.performAccessibilityAction(action, arguments)
        val content = text as? BoundedContent ?: return false
        if (!isEditable) return false
        val value = arguments?.getCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE) ?: ""
        return content.replaceDocument(value)
    }
}

internal fun createCodeEditor(context: Context): CodeEditor = BudgetCodeEditor(context).apply {
    isEditable = false
    colorScheme = LedgerScheme()
    typefaceText = Typeface.MONOSPACE
    typefaceLineNumber = Typeface.MONOSPACE
    setTextSize(13f)
    isLineNumberEnabled = true
    isWordwrap = false
    tabWidth = 4
    isHighlightCurrentLine = true
    setPinLineNumber(true)
    // No completion popup or automatic bracket insertion: keystrokes produce exactly what was typed.
    getComponent(EditorAutoCompletion::class.java).isEnabled = false
    props.symbolPairAutoCompletion = false
}
